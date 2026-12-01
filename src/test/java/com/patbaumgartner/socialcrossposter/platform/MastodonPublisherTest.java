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
 * Tests for {@link MastodonPublisher} (UC-05 Mastodon slice) against a real local
 * {@link HttpServer} on 127.0.0.1 (allow-listed in test config): the status is POSTed
 * form-urlencoded to {@code /api/v1/statuses} with the token only in the Authorization
 * header plus the workspace-scoped {@code Idempotency-Key}, the external ref is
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

	private MastodonPublisher publisher;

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
		this.publisher = new MastodonPublisher(RestClient.builder(),
				new PlatformProperties(List.of("127.0.0.1"), 3000));
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	private PublishContext context(String text) {
		return new PublishContext("127.0.0.1:" + this.port + " secret-token-123", "alice@127.0.0.1", text, "pub:del:1");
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
		MastodonPublisher dead = new MastodonPublisher(RestClient.builder(),
				new PlatformProperties(List.of("127.0.0.1"), 500));
		PublishResult result = dead.publish(new PublishContext("127.0.0.1:1 tok", "a@b", "hi", "k"));
		assertThat(result.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(result.detail()).doesNotContain("tok");
	}

	@Test
	void blankCredentialOverLimitTextAndMediaFailClosed() {
		assertThat(this.publisher.publish(new PublishContext("", "a@b", "hi", "k")).outcome())
			.isEqualTo(PublishOutcome.FAILED);
		assertThat(this.publisher.publish(context("x".repeat(501))).outcome()).isEqualTo(PublishOutcome.FAILED);
		PublishContext withMedia = new PublishContext("127.0.0.1:" + this.port + " tok", "a@b", "hi", "k",
				List.of(new MediaAttachment("f.png", "image/png", new byte[] { 1 }, "alt")));
		assertThat(this.publisher.publish(withMedia).outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(this.captured).isEmpty();
	}

	@Test
	void hostileInstanceHostIsRejectedBySsrfRulesWithoutHttp() {
		PublishResult result = this.publisher.publish(new PublishContext("10.0.0.5 tok", "a@b", "hi", "k"));
		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("denied").doesNotContain("tok");
		assertThat(this.captured).isEmpty();
	}

}
