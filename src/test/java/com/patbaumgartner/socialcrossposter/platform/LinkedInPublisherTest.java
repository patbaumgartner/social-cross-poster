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
 * Tests for {@link LinkedInPublisher} (UC-05 continuation of the UC-02 sixth slice)
 * against a real local {@link HttpServer} on 127.0.0.1: the API base is pointed at the
 * local server via {@code PlatformProperties.linkedinApiBase} (127.0.0.1 is allow-listed,
 * so plain http is used — the same mechanism as {@link LinkedInProbeTest}). The post goes
 * to {@code POST /v2/ugcPosts} with the token only in the Authorization header and the
 * destination's author URN as {@code author}; the {@code x-restli-id} response header
 * becomes the {@code linkedin:share:} external ref. 4xx is FAILED, 5xx/transport is
 * UNKNOWN, and neither the token nor the response body ever appears in details (ADR-007).
 * Fail-closed pre-flight (no HTTP call at all): malformed credential, a provider account
 * id that is not an author URN, over-limit text, attached media, import grants, and a
 * non-allow-listed private API base rejected by the shared SSRF rules (arc42 §8).
 */
class LinkedInPublisherTest {

	private record Captured(String method, String path, String authorization, String contentType, String body) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Integer> status = new AtomicReference<>(201);

	private final AtomicReference<String> shareId = new AtomicReference<>("urn:li:share:123456");

	private LinkedInPublisher publisher;

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			this.captured.add(new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
					exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION),
					exchange.getRequestHeaders().getFirst(HttpHeaders.CONTENT_TYPE), requestBody));
			if (this.shareId.get() != null) {
				exchange.getResponseHeaders().set("x-restli-id", this.shareId.get());
			}
			exchange.sendResponseHeaders(this.status.get(), -1);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		this.publisher = new LinkedInPublisher(RestClient.builder(),
				new PlatformProperties(List.of("127.0.0.1"), 3000, "http://127.0.0.1:" + this.port));
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	private PublishContext context(String credential, String targetId, String text) {
		return new PublishContext(credential, targetId, text, "pub-1:delivery-2");
	}

	@Test
	void postsUgcPostWithAuthorUrnAndTokenOnlyInHeader() {
		PublishResult result = this.publisher
			.publish(context("li-token-123", "urn:li:organization:42talents", "Hello \"LinkedIn\"\nline2"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(result.externalRef()).isEqualTo("linkedin:share:urn:li:share:123456");
		assertThat(this.captured).hasSize(1);
		Captured call = this.captured.get(0);
		assertThat(call.method()).isEqualTo("POST");
		assertThat(call.path()).isEqualTo("/v2/ugcPosts");
		assertThat(call.authorization()).isEqualTo("Bearer li-token-123");
		assertThat(call.contentType()).contains("application/json");
		assertThat(call.body()).contains("\"author\":\"urn:li:organization:42talents\"")
			.contains("\"lifecycleState\":\"PUBLISHED\"")
			.contains("\"shareCommentary\":{\"text\":\"Hello \\\"LinkedIn\\\"\\nline2\"}")
			.contains("\"shareMediaCategory\":\"NONE\"")
			.contains("\"com.linkedin.ugc.MemberNetworkVisibility\":\"PUBLIC\"");
	}

	@Test
	void personalAuthorUrnIsAccepted() {
		PublishResult result = this.publisher.publish(context("li-token-123", "urn:li:person:abc123", "hi"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(this.captured.get(0).body()).contains("\"author\":\"urn:li:person:abc123\"");
	}

	@Test
	void clientErrorIsFailedAndNeverLeaksTokenOrBody() {
		this.status.set(403);
		this.shareId.set(null);

		PublishResult result = this.publisher.publish(context("li-secret-token", "urn:li:person:abc123", "hi"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("HTTP 403").doesNotContain("li-secret-token");
	}

	@Test
	void serverErrorIsUnknown() {
		this.status.set(500);
		this.shareId.set(null);

		PublishResult result = this.publisher.publish(context("li-token-123", "urn:li:person:abc123", "hi"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(result.detail()).contains("HTTP 500").doesNotContain("li-token-123");
	}

	@Test
	void acceptedWithoutShareIdIsUnknown() {
		this.shareId.set(null);

		PublishResult result = this.publisher.publish(context("li-token-123", "urn:li:person:abc123", "hi"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(result.detail()).contains("no share id");
	}

	@Test
	void unreachableApiIsUnknown() throws IOException {
		this.server.stop(0);

		PublishResult result = this.publisher.publish(context("li-token-123", "urn:li:person:abc123", "hi"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(result.detail()).doesNotContain("li-token-123");
	}

	@Test
	void nonUrnTargetFailsClosedWithoutHttpCall() {
		PublishResult result = this.publisher.publish(context("li-token-123", "abc123", "hi"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("urn:li:person:<id>");
		assertThat(this.captured).isEmpty();
	}

	@Test
	void overLimitTextFailsClosedWithoutHttpCall() {
		String longText = "x".repeat(LinkedInTextRules.MAX_TEXT_LENGTH + 1);

		PublishResult result = this.publisher.publish(context("li-token-123", "urn:li:person:abc123", longText));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("3000").doesNotContain(longText);
		assertThat(this.captured).isEmpty();
	}

	@Test
	void mediaAndImportPayloadsFailClosedWithoutHttpCall() {
		MediaAttachment image = new MediaAttachment("a.png", "image/png", new byte[] { 1, 2 }, "alt");
		PublishResult media = this.publisher
			.publish(new PublishContext("li-token-123", "urn:li:person:abc123", "hi", "k", List.of(image)));
		PublishResult imports = this.publisher.publish(new PublishContext("li-token-123", "urn:li:person:abc123", "hi",
				"k", List.of(), List.of(new ImportSource("aa", "https://example.invalid/grant", "alt"))));

		assertThat(media.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(media.detail()).contains("media upload is not wired yet");
		assertThat(imports.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(imports.detail()).contains("no source-fetch import adapter");
		assertThat(this.captured).isEmpty();
	}

	@Test
	void malformedCredentialFailsClosedWithoutHttpCall() {
		PublishResult result = this.publisher.publish(context("two parts", "urn:li:person:abc123", "hi"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("<access-token>");
		assertThat(this.captured).isEmpty();
	}

	@Test
	void nonAllowListedPrivateApiBaseIsRejectedWithoutHttpCall() {
		LinkedInPublisher hostile = new LinkedInPublisher(RestClient.builder(),
				new PlatformProperties(List.of("127.0.0.1"), 3000, "http://10.0.0.5"));

		PublishResult result = hostile.publish(context("li-secret-token", "urn:li:person:abc123", "hi"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).doesNotContain("li-secret-token");
		assertThat(this.captured).isEmpty();
	}

}
