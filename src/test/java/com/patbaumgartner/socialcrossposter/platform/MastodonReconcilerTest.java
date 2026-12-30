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
 * Tests for {@link MastodonReconciler} against a real local {@link HttpServer} on
 * 127.0.0.1 (allow-listed in test config): reconciliation replays the exact frozen
 * payload with the SAME {@code Idempotency-Key} (Mastodon deduplicates by it, so this is
 * never a blind retry), a 200 with a status id is CONFIRMED as
 * {@code mastodon:status:<id>}, rejections/5xx/transport are INCONCLUSIVE with sanitized
 * details (never the token), media deliveries re-upload then replay, and a hostile
 * instance host is rejected by the shared SSRF rules without any HTTP call.
 */
class MastodonReconcilerTest {

	private record Captured(String method, String path, String authorization, String idempotencyKey, String body) {
	}

	private record Stub(int status, String body) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Stub> next = new AtomicReference<>(new Stub(200, "{}"));

	private MastodonReconciler reconciler;

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			this.captured.add(new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
					exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION),
					exchange.getRequestHeaders().getFirst("Idempotency-Key"), body));
			Stub stub = this.next.get();
			byte[] out = stub.body().getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
			exchange.sendResponseHeaders(stub.status(), out.length);
			exchange.getResponseBody().write(out);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		MastodonPublisher publisher = new MastodonPublisher(RestClient.builder(), new PlatformProperties(
				List.of("127.0.0.1"), 3000, "https://api.linkedin.com", "https://api.twitter.com"));
		this.reconciler = new MastodonReconciler(publisher);
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	private String credential() {
		return "127.0.0.1:" + this.port + " secret-token-123";
	}

	@Test
	void replayWithSameIdempotencyKeyConfirmsWithStatusRef() {
		this.next.set(new Stub(200, "{\"id\": 555}"));

		ReconcileResult result = this.reconciler
			.reconcile(new ReconcileContext(credential(), "alice@127.0.0.1", "frozen text", "pub:del:7"));

		assertThat(result.outcome()).isEqualTo(ReconcileOutcome.CONFIRMED);
		assertThat(result.externalRef()).isEqualTo("mastodon:status:555");
		assertThat(this.captured).hasSize(1);
		Captured request = this.captured.get(0);
		assertThat(request.method()).isEqualTo("POST");
		assertThat(request.path()).isEqualTo("/api/v1/statuses");
		assertThat(request.authorization()).isEqualTo("Bearer secret-token-123");
		// the replay carries the SAME idempotency key — deduplicated provider-side
		assertThat(request.idempotencyKey()).isEqualTo("pub:del:7");
		assertThat(request.body()).contains("status=frozen+text").doesNotContain("secret-token-123");
	}

	@Test
	void mediaDeliveryReuploadsThenReplaysWithMediaIds() {
		this.next.set(new Stub(200, "{\"id\": 777}"));

		ReconcileResult result = this.reconciler.reconcile(new ReconcileContext(credential(), "a@b", "with pic", "k",
				List.of(new MediaAttachment("a.png", "image/png", "img".getBytes(), "alt"))));

		assertThat(result.outcome()).isEqualTo(ReconcileOutcome.CONFIRMED);
		assertThat(result.externalRef()).isEqualTo("mastodon:status:777");
		assertThat(this.captured).hasSize(2);
		assertThat(this.captured.get(0).path()).isEqualTo("/api/v2/media");
		assertThat(this.captured.get(1).path()).isEqualTo("/api/v1/statuses");
		assertThat(this.captured.get(1).body()).contains("media_ids%5B%5D=");
	}

	@Test
	void rejectionAndServerErrorAreInconclusiveAndSanitized() {
		this.next.set(new Stub(422, "{\"error\":\"bad\"}"));
		ReconcileResult rejected = this.reconciler.reconcile(new ReconcileContext(credential(), "a@b", "hi", "k"));
		assertThat(rejected.outcome()).isEqualTo(ReconcileOutcome.INCONCLUSIVE);
		assertThat(rejected.externalRef()).isNull();
		assertThat(rejected.detail()).doesNotContain("secret-token-123").doesNotContain("bad");

		this.next.set(new Stub(503, "down"));
		ReconcileResult unknown = this.reconciler.reconcile(new ReconcileContext(credential(), "a@b", "hi", "k"));
		assertThat(unknown.outcome()).isEqualTo(ReconcileOutcome.INCONCLUSIVE);
		assertThat(unknown.detail()).doesNotContain("secret-token-123");
	}

	@Test
	void unreachableInstanceAndHostileHostAreInconclusiveWithoutLeakingTheToken() {
		MastodonReconciler dead = new MastodonReconciler(
				new MastodonPublisher(RestClient.builder(), new PlatformProperties(List.of("127.0.0.1"), 500,
						"https://api.linkedin.com", "https://api.twitter.com")));
		ReconcileResult unreachable = dead.reconcile(new ReconcileContext("127.0.0.1:1 tok", "a@b", "hi", "k"));
		assertThat(unreachable.outcome()).isEqualTo(ReconcileOutcome.INCONCLUSIVE);
		assertThat(unreachable.detail()).doesNotContain("tok");

		ReconcileResult hostile = this.reconciler.reconcile(new ReconcileContext("10.0.0.5 tok", "a@b", "hi", "k"));
		assertThat(hostile.outcome()).isEqualTo(ReconcileOutcome.INCONCLUSIVE);
		assertThat(hostile.detail()).doesNotContain("tok");
		// no HTTP call for the hostile host (the 127.0.0.1:1 case did try and fail)
		assertThat(this.captured).isEmpty();
	}

}
