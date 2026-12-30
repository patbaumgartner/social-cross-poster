package com.patbaumgartner.socialcrossposter.platform;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link BlueskyReconciler} against a real local {@link HttpServer} on
 * 127.0.0.1 (allow-listed in test config, ATProto resolution endpoints included):
 * reconciliation replays the exact frozen payload with the SAME idempotency key, so the
 * deterministic rkey makes the PDS answer the duplicate createRecord with 400 "already
 * exists" — CONFIRMED with the {@code at://} ref (never a blind retry); a 200 with a uri
 * is CONFIRMED too, other 4xx/5xx are INCONCLUSIVE with sanitized details (never the app
 * password or a provider body), a media delivery re-uploads then replays with the embed
 * and a hostile host is rejected by the shared SSRF rules without any HTTP call.
 */
class BlueskyReconcilerTest {

	private record Captured(String method, String path, String authorization, String body) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Integer> createStatus = new AtomicReference<>(400);

	private final AtomicReference<String> createBody = new AtomicReference<>(
			"{\"error\": \"InvalidRequest\", \"message\": \"Record already exists\"}");

	private BlueskyReconciler reconciler;

	private String did;

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			String path = exchange.getRequestURI().getPath();
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			String auth = exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION);
			this.captured.add(new Captured(exchange.getRequestMethod(), path, auth, body));
			int status;
			String out;
			if (path.equals("/.well-known/atproto-did")) {
				status = 200;
				out = this.did;
			}
			else if (path.equals("/did.json")) {
				status = 200;
				out = "{\"service\": [{\"id\": \"#atproto_pds\", \"type\": \"AtprotoPersonalDataServer\","
						+ " \"serviceEndpoint\": \"http://127.0.0.1:" + this.port + "\"}]}";
			}
			else if (path.equals("/xrpc/com.atproto.repo.uploadBlob")) {
				status = 200;
				out = "{\"blob\": {\"$type\": \"blob\", \"ref\": {\"$link\": \"bafy123\"}, \"mimeType\": \"image/png\","
						+ " \"size\": 3}}";
			}
			else if (path.equals("/xrpc/com.atproto.repo.createRecord")) {
				status = this.createStatus.get();
				out = this.createBody.get();
			}
			else {
				status = 404;
				out = "{}";
			}
			byte[] bytes = out.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
			exchange.sendResponseHeaders(status, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		this.did = "did:web:127.0.0.1:" + this.port;
		BlueskyAtproto atproto = new BlueskyAtproto(RestClient.builder(), new PlatformProperties(List.of("127.0.0.1"),
				3000, "https://api.linkedin.com", "https://api.twitter.com"));
		this.reconciler = new BlueskyReconciler(new BlueskyPublisher(atproto));
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	private String credential() {
		return "127.0.0.1:" + this.port + " app-password-123";
	}

	private ReconcileContext context() {
		return new ReconcileContext(credential(), this.did, "frozen text", "pub:del:7");
	}

	@Test
	void duplicateRkeyReplayConfirmsWithAtRefAndSameRkey() {
		ReconcileResult result = this.reconciler.reconcile(context());

		assertThat(result.outcome()).isEqualTo(ReconcileOutcome.CONFIRMED);
		assertThat(result.externalRef())
			.isEqualTo("at://" + this.did + "/app.bsky.feed.post/" + BlueskyPublisher.rkeyOf("pub:del:7"));
		Captured write = this.captured.stream()
			.filter((c) -> c.path().equals("/xrpc/com.atproto.repo.createRecord"))
			.findFirst()
			.orElseThrow();
		assertThat(write.authorization()).isEqualTo("Bearer app-password-123");
		// the replay carries the SAME idempotency key — the rkey is identical, so the
		// PDS deduplicates provider-side (never a blind retry)
		assertThat(write.body()).contains("\"rkey\":\"" + BlueskyPublisher.rkeyOf("pub:del:7") + "\"")
			.contains("\"text\":\"frozen text\"")
			.doesNotContain("app-password-123");
	}

	@Test
	void freshWriteOnReplayConfirmsWithResponseUri() {
		this.createStatus.set(200);
		this.createBody.set("{\"uri\": \"at://" + this.did + "/app.bsky.feed.post/abc\"}");

		ReconcileResult result = this.reconciler.reconcile(context());

		assertThat(result.outcome()).isEqualTo(ReconcileOutcome.CONFIRMED);
		assertThat(result.externalRef()).isEqualTo("at://" + this.did + "/app.bsky.feed.post/abc");
	}

	@Test
	void rejectionAndServerErrorAreInconclusiveAndSanitized() {
		this.createStatus.set(401);
		this.createBody.set("{\"error\": \"ExpiredToken\", \"pw\": \"app-password-123\"}");
		ReconcileResult rejected = this.reconciler.reconcile(context());
		assertThat(rejected.outcome()).isEqualTo(ReconcileOutcome.INCONCLUSIVE);
		assertThat(rejected.externalRef()).isNull();
		assertThat(rejected.detail()).doesNotContain("app-password-123").doesNotContain("ExpiredToken");

		this.createStatus.set(500);
		this.createBody.set("{\"error\": \"InternalServerError\"}");
		ReconcileResult unknown = this.reconciler.reconcile(context());
		assertThat(unknown.outcome()).isEqualTo(ReconcileOutcome.INCONCLUSIVE);
		assertThat(unknown.detail()).doesNotContain("app-password-123").doesNotContain("InternalServerError");
	}

	@Test
	void mediaDeliveryReuploadsThenReplaysWithEmbed() {
		ReconcileResult result = this.reconciler.reconcile(new ReconcileContext(credential(), this.did, "with pic",
				"pub:del:9", List.of(new MediaAttachment("a.png", "image/png", new byte[] { 1, 2, 3 }, "alt"))));

		assertThat(result.outcome()).isEqualTo(ReconcileOutcome.CONFIRMED);
		assertThat(this.captured.stream().map(Captured::path).toList()).contains("/xrpc/com.atproto.repo.uploadBlob",
				"/xrpc/com.atproto.repo.createRecord");
		Captured write = this.captured.stream()
			.filter((c) -> c.path().equals("/xrpc/com.atproto.repo.createRecord"))
			.findFirst()
			.orElseThrow();
		assertThat(write.body()).contains("\"embed\":{\"$type\":\"app.bsky.embed.images\"").contains("\"alt\":\"alt\"");
	}

	@Test
	void hostileHostIsInconclusiveWithoutAnyHttpCall() {
		ReconcileResult hostile = this.reconciler
			.reconcile(new ReconcileContext("10.0.0.5 app-password-123", "did:x", "hi", "k"));
		assertThat(hostile.outcome()).isEqualTo(ReconcileOutcome.INCONCLUSIVE);
		assertThat(hostile.detail()).doesNotContain("app-password-123");
		assertThat(this.captured).isEmpty();
	}

}
