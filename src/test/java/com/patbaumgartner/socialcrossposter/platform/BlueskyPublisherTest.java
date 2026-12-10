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
 * Tests for {@link BlueskyPublisher} (UC-05 Bluesky slice) against a real local
 * {@link HttpServer} on 127.0.0.1 (allow-listed via
 * {@code app.platforms.allowed-internal-hosts}, same pattern as
 * {@link BlueskyProbeTest}): the post is created via
 * {@code POST /xrpc/com.atproto.repo.createRecord} with the deterministic rkey from the
 * idempotency key (retried writes dedupe provider-side), {@code @handle} tokens become
 * mention facets with the resolved DID and UTF-8 byte offsets, the app password travels
 * only in the Authorization header of the write, media/import payloads fail closed before
 * any remote write, and outcomes are classified SUCCESS / FAILED / UNKNOWN per ADR-015
 * with sanitized details (ADR-007).
 */
class BlueskyPublisherTest {

	private record Captured(String method, String path, String authorization, String body) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Integer> createStatus = new AtomicReference<>(200);

	private final AtomicReference<String> createBody = new AtomicReference<>(
			"{\"uri\": \"at://DID/app.bsky.feed.post/RKEY\", \"cid\": \"bafy\"}");

	private BlueskyPublisher publisher;

	private BlueskyAtproto atproto;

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
		this.atproto = new BlueskyAtproto(RestClient.builder(), new PlatformProperties(List.of("127.0.0.1"), 3000));
		this.publisher = new BlueskyPublisher(this.atproto);
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	private String credential() {
		return "127.0.0.1:" + this.port + " app-password-123";
	}

	private PublishContext context(String text) {
		return new PublishContext(credential(), "did:web:127.0.0.1:" + this.port, text, "ws-submission-key-1");
	}

	@Test
	void createsPostRecordWithDeterministicRkeyMentionFacetAndBearerOnlyOnWrite() {
		String rkey = BlueskyPublisher.rkeyOf("ws-submission-key-1");
		this.createBody.set("{\"uri\": \"at://" + this.did + "/app.bsky.feed.post/" + rkey + "\", \"cid\": \"bafy\"}");
		// mention handle points at the local allow-listed server, so DID resolution stays
		// hermetic (no real network) and resolves to this.did
		String mention = "@127.0.0.1:" + this.port;
		String text = "hello " + mention + "!";

		PublishResult result = this.publisher.publish(context(text));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		// externalRef comes from the confirmed createRecord response uri
		assertThat(result.externalRef()).isEqualTo("at://" + this.did + "/app.bsky.feed.post/" + rkey);

		Captured write = this.captured.stream()
			.filter((c) -> c.path().equals("/xrpc/com.atproto.repo.createRecord"))
			.findFirst()
			.orElseThrow();
		assertThat(write.method()).isEqualTo("POST");
		assertThat(write.authorization()).isEqualTo("Bearer app-password-123");
		// resolution calls carry no credential
		assertThat(this.captured.stream().filter((c) -> !c.path().contains("createRecord")))
			.allMatch((c) -> c.authorization() == null);
		assertThat(write.body()).contains("\"repo\":\"" + this.did + "\"")
			.contains("\"collection\":\"app.bsky.feed.post\"")
			.contains("\"rkey\":\"" + BlueskyPublisher.rkeyOf("ws-submission-key-1") + "\"")
			.contains("\"text\":\"" + text + "\"")
			// mention facet: DID resolved locally, UTF-8 byte offsets over the @handle
			// span
			.contains("\"$type\":\"app.bsky.richtext.facet#mention\"")
			.contains("\"did\":\"" + this.did + "\"")
			.contains("\"byteStart\":6")
			.contains("\"byteEnd\":" + (6 + mention.length()));
	}

	@Test
	void retriedWriteWithSameRkeyIsDedupedAsSuccess() {
		this.createStatus.set(400);
		this.createBody.set("{\"error\": \"InvalidRequest\", \"message\": \"Record already exists\"}");

		PublishResult result = this.publisher.publish(context("dup"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(result.externalRef())
			.isEqualTo("at://" + this.did + "/app.bsky.feed.post/" + BlueskyPublisher.rkeyOf("ws-submission-key-1"));
		assertThat(result.detail()).isNull();
	}

	@Test
	void http4xxIsFailed5xxAndTransportAreUnknownAndDetailsStaySanitized() {
		this.createStatus.set(401);
		this.createBody.set("{\"error\": \"ExpiredToken\", \"pw\": \"app-password-123\"}");
		PublishResult unauthorized = this.publisher.publish(context("x"));
		assertThat(unauthorized.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(unauthorized.detail()).contains("HTTP 401")
			.doesNotContain("app-password-123")
			.doesNotContain("ExpiredToken");

		this.createStatus.set(500);
		this.createBody.set("{\"error\": \"InternalServerError\"}");
		PublishResult serverError = this.publisher.publish(context("x"));
		assertThat(serverError.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(serverError.detail()).contains("HTTP 500").doesNotContain("InternalServerError");
	}

	@Test
	void mediaAndImportPayloadsFailClosedBeforeAnyRemoteWrite() {
		MediaAttachment media = new MediaAttachment("a.png", "image/png", new byte[] { 1, 2, 3 }, null);
		PublishResult withMedia = this.publisher
			.publish(new PublishContext(credential(), "did", "text", "k1", List.of(media)));
		assertThat(withMedia.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(withMedia.detail()).contains("no wired media upload");

		PublishResult withImport = this.publisher.publish(new PublishContext(credential(), "did", "text", "k2",
				List.of(), List.of(new ImportSource("sig", "https://grant.example/x", null))));
		assertThat(withImport.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(withImport.detail()).contains("no source-fetch import");

		String tooLong = "x".repeat(BlueskyTextRules.MAX_TEXT_LENGTH + 1);
		PublishResult longText = this.publisher.publish(context(tooLong));
		assertThat(longText.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(longText.detail()).contains("300");
		// none of these reached the PDS write endpoint
		assertThat(this.captured).noneMatch((c) -> c.path().contains("createRecord"));
	}

	@Test
	void rkeyIsDeterministicAndKeyShaped() {
		assertThat(BlueskyPublisher.rkeyOf("k")).isEqualTo(BlueskyPublisher.rkeyOf("k")).hasSize(13);
		assertThat(BlueskyPublisher.rkeyOf("k")).isNotEqualTo(BlueskyPublisher.rkeyOf("other"));
		assertThat(BlueskyPublisher.rkeyOf("k")).matches("[0-9a-f]{13}");
	}

}
