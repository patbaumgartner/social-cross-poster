package com.patbaumgartner.socialcrossposter.platform;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link MastodonPublisher} against a real local {@link HttpServer} on
 * 127.0.0.1 (allow-listed in test config): the status is POSTed form-urlencoded to
 * {@code /api/v1/statuses} with the token only in the Authorization header plus the
 * workspace-scoped {@code Idempotency-Key}, the external ref is
 * {@code mastodon:status:<id>}, 4xx is FAILED and 5xx/transport is UNKNOWN with sanitized
 * details that never contain the token, over-limit text and media fail closed, and a
 * hostile instance host is rejected by the shared SSRF rules without any HTTP call.
 */
class MastodonPublisherTest {

	private record Captured(String method, String path, String authorization, String idempotencyKey, String body) {
	}

	private record Stub(int status, String body) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Stub> next = new AtomicReference<>(new Stub(200, "{}"));

	private final AtomicReference<Stub> mediaNext = new AtomicReference<>(new Stub(200, "{}"));

	private final AtomicInteger mediaCounter = new AtomicInteger();

	private MastodonPublisher publisher;

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			this.captured.add(new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
					exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION),
					exchange.getRequestHeaders().getFirst("Idempotency-Key"), body));
			Stub stub;
			if (exchange.getRequestURI().getPath().startsWith("/api/v2/media")) {
				Stub configured = this.mediaNext.get();
				// give each upload a distinct id so media_ids can be checked
				stub = configured.status() == 200
						? new Stub(200, "{\"id\": " + (100 + this.mediaCounter.incrementAndGet()) + "}") : configured;
			}
			else {
				stub = this.next.get();
			}
			byte[] out = stub.body().getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
			exchange.sendResponseHeaders(stub.status(), out.length);
			exchange.getResponseBody().write(out);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		this.publisher = new MastodonPublisher(RestClient.builder(), new PlatformProperties(List.of("127.0.0.1"), 3000,
				"https://api.linkedin.com", "https://api.twitter.com"));
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	private String credential() {
		return "127.0.0.1:" + this.port + " secret-token-123";
	}

	private PublishContext context(String text) {
		return new PublishContext(credential(), "alice@127.0.0.1", text, "pub:del:1");
	}

	@Test
	void postsStatusWithBearerAndIdempotencyKeyAndReturnsStatusRef() {
		this.next.set(new Stub(200, "{\"id\": 123, \"url\": \"https://x.example/@alice/123\"}"));

		PublishResult result = this.publisher.publish(context("hello fediverse"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(result.externalRef()).isEqualTo("mastodon:status:123");
		assertThat(this.captured).hasSize(1);
		Captured request = this.captured.get(0);
		assertThat(request.method()).isEqualTo("POST");
		assertThat(request.path()).isEqualTo("/api/v1/statuses");
		assertThat(request.authorization()).isEqualTo("Bearer secret-token-123");
		assertThat(request.idempotencyKey()).isEqualTo("pub:del:1");
		assertThat(request.body()).contains("status=hello+fediverse").doesNotContain("secret-token-123");
	}

	@Test
	void http4xxIsFailedAndHttp5xxIsUnknownWithoutLeakingTheToken() {
		this.next.set(new Stub(422, "{\"error\":\"Validation failed\"}"));
		PublishResult failed = this.publisher.publish(context("hi"));
		assertThat(failed.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(failed.detail()).contains("HTTP 422")
			.doesNotContain("secret-token-123")
			.doesNotContain("Validation");

		this.next.set(new Stub(500, "boom"));
		PublishResult unknown = this.publisher.publish(context("hi"));
		assertThat(unknown.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(unknown.detail()).contains("HTTP 500").doesNotContain("secret-token-123");
	}

	@Test
	void unreachableInstanceIsUnknown() {
		MastodonPublisher dead = new MastodonPublisher(RestClient.builder(), new PlatformProperties(
				List.of("127.0.0.1"), 500, "https://api.linkedin.com", "https://api.twitter.com"));
		PublishResult result = dead.publish(new PublishContext("127.0.0.1:1 tok", "a@b", "hi", "k"));
		assertThat(result.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(result.detail()).doesNotContain("tok");
	}

	@Test
	void blankCredentialAndOverLimitTextFailClosed() {
		assertThat(this.publisher.publish(new PublishContext("", "a@b", "hi", "k")).outcome())
			.isEqualTo(PublishOutcome.FAILED);
		assertThat(this.publisher.publish(context("x".repeat(501))).outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(this.captured).isEmpty();
	}

	@Test
	void hostileInstanceHostIsRejectedBySsrfRulesWithoutHttp() {
		PublishResult result = this.publisher.publish(new PublishContext("10.0.0.5 tok", "a@b", "hi", "k"));
		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("denied").doesNotContain("tok");
		assertThat(this.captured).isEmpty();
	}

	@Test
	void attachedImagesAreUploadedFirstThenReferencedAsMediaIds() {
		this.next.set(new Stub(200, "{\"id\": 123}"));
		PublishContext context = new PublishContext(credential(), "alice@127.0.0.1", "with pics", "pub:del:9",
				List.of(new MediaAttachment("a.png", "image/png", "img-a-bytes".getBytes(), "first alt"),
						new MediaAttachment("b.png", "image/png", "img-b-bytes".getBytes(), "second alt")));

		PublishResult result = this.publisher.publish(context);

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(result.externalRef()).isEqualTo("mastodon:status:123");
		// two uploads + one status POST
		assertThat(this.captured).hasSize(3);
		Captured upload1 = this.captured.get(0);
		Captured upload2 = this.captured.get(1);
		Captured status = this.captured.get(2);
		assertThat(upload1.path()).isEqualTo("/api/v2/media");
		assertThat(upload1.method()).isEqualTo("POST");
		assertThat(upload1.authorization()).isEqualTo("Bearer secret-token-123");
		assertThat(upload1.body()).contains("a.png")
			.contains("img-a-bytes")
			.contains("first alt")
			.doesNotContain("secret-token-123");
		assertThat(upload2.body()).contains("b.png").contains("second alt");
		assertThat(status.path()).isEqualTo("/api/v1/statuses");
		assertThat(status.idempotencyKey()).isEqualTo("pub:del:9");
		assertThat(status.body()).contains("status=with+pics")
			.contains("media_ids%5B%5D=101")
			.contains("media_ids%5B%5D=102");
	}

	@Test
	void mediaPreFlightFailsClosedWithoutHttp() {
		// more than 4 attachments
		PublishContext five = new PublishContext(credential(), "a@b", "hi", "k",
				List.of(new MediaAttachment("1.png", "image/png", new byte[] { 1 }, "x"),
						new MediaAttachment("2.png", "image/png", new byte[] { 1 }, "x"),
						new MediaAttachment("3.png", "image/png", new byte[] { 1 }, "x"),
						new MediaAttachment("4.png", "image/png", new byte[] { 1 }, "x"),
						new MediaAttachment("5.png", "image/png", new byte[] { 1 }, "x")));
		assertThat(this.publisher.publish(five).outcome()).isEqualTo(PublishOutcome.FAILED);
		// non-image content type
		PublishContext video = new PublishContext(credential(), "a@b", "hi", "k",
				List.of(new MediaAttachment("v.mp4", "video/mp4", new byte[] { 1 }, "x")));
		assertThat(this.publisher.publish(video).outcome()).isEqualTo(PublishOutcome.FAILED);
		// source-fetch import is not supported
		PublishContext importSrc = new PublishContext(credential(), "a@b", "hi", "k", List.of(),
				List.of(new ImportSource("a".repeat(64), "http://localhost:8080/media/grants/1?exp=1&sig=x", "alt")));
		PublishResult imported = this.publisher.publish(importSrc);
		assertThat(imported.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(imported.detail()).contains("no source-fetch import");
		assertThat(this.captured).isEmpty();
	}

	@Test
	void mediaUpload4xxFailsAnd5xxIsUnknownWithoutIssuingTheStatus() {
		MediaAttachment img = new MediaAttachment("a.png", "image/png", "img".getBytes(), "alt");
		this.mediaNext.set(new Stub(422, "{\"error\":\"unprocessable\"}"));
		PublishResult failed = this.publisher.publish(new PublishContext(credential(), "a@b", "hi", "k", List.of(img)));
		assertThat(failed.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(failed.detail()).contains("media upload").contains("HTTP 422").doesNotContain("secret-token-123");

		this.mediaNext.set(new Stub(500, "boom"));
		PublishResult unknown = this.publisher
			.publish(new PublishContext(credential(), "a@b", "hi", "k", List.of(img)));
		assertThat(unknown.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		// only the upload calls happened — the status POST was never issued
		assertThat(this.captured).allSatisfy((c) -> assertThat(c.path()).isEqualTo("/api/v2/media"));
	}

}
