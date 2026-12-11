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
 * Tests for {@link LinkedInPublisher} (UC-05 third slice + UC-13 LinkedIn media slice)
 * against a real local {@link HttpServer} on 127.0.0.1: the API base is pointed at the
 * local server via {@code PlatformProperties.linkedinApiBase} (127.0.0.1 is allow-listed,
 * so plain http is used — the same mechanism as {@link LinkedInProbeTest}). The post goes
 * to {@code POST /v2/ugcPosts} with the token only in the Authorization header plus the
 * Restli protocol header, and the destination's author URN as {@code author}; the
 * {@code x-restli-id} response header becomes the {@code linkedin:share:} external ref.
 * Attached images are registered via {@code POST /v2/images?action=registerUpload} and
 * PUT to the returned signed upload URL (no token there; host SSRF-validated), then
 * referenced as IMAGE media with alt text. 4xx is FAILED, 5xx/transport is UNKNOWN, and
 * neither the token nor a response body ever appears in details (ADR-007). Fail-closed
 * pre-flight (no HTTP call at all): malformed credential, a provider account id that is
 * not an author URN, over-limit text, more than {@link LinkedInPublisher#MAX_MEDIA}
 * images, non-image or oversize attachments, over-limit alt text, import grants, and a
 * non-allow-listed private API base rejected by the shared SSRF rules (arc42 §8).
 */
class LinkedInPublisherTest {

	private record Captured(String method, String path, String authorization, String contentType, String body) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Integer> ugcStatus = new AtomicReference<>(201);

	private final AtomicReference<Integer> registerStatus = new AtomicReference<>(200);

	private final AtomicReference<String> registerBody = new AtomicReference<>();

	private final AtomicReference<Integer> uploadStatus = new AtomicReference<>(201);

	private final AtomicReference<String> shareId = new AtomicReference<>("urn:li:share:123456");

	private LinkedInPublisher publisher;

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			String path = exchange.getRequestURI().getPath();
			String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			this.captured.add(new Captured(exchange.getRequestMethod(), path,
					exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION),
					exchange.getRequestHeaders().getFirst(HttpHeaders.CONTENT_TYPE), requestBody));
			int status;
			String out;
			if (path.equals("/v2/images")) {
				status = this.registerStatus.get();
				out = this.registerBody.get();
			}
			else if (path.startsWith("/upload/")) {
				status = this.uploadStatus.get();
				out = "";
			}
			else if (path.equals("/v2/ugcPosts")) {
				status = this.ugcStatus.get();
				out = "";
				if (this.shareId.get() != null) {
					exchange.getResponseHeaders().set("x-restli-id", this.shareId.get());
				}
			}
			else {
				status = 404;
				out = "{}";
			}
			byte[] bytes = out.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
			if (bytes.length > 0) {
				exchange.getResponseBody().write(bytes);
			}
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		this.registerBody.set("{\"value\":{\"asset\":\"urn:li:digitalmediaAsset:A1\","
				+ "\"uploadMechanism\":\"MULTIPART_UPLOAD\",\"uploadInstructions\":[{\"uploadUrl\":\"http://127.0.0.1:"
				+ this.port + "/upload/xyz\",\"firstByte\":0,\"lastByte\":2}]}}");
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

	private List<Captured> callsTo(String pathPrefix) {
		return this.captured.stream().filter((c) -> c.path().startsWith(pathPrefix)).toList();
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
			.doesNotContain("\"media\":")
			.contains("\"com.linkedin.ugc.MemberNetworkVisibility\":\"PUBLIC\"");
	}

	@Test
	void personalAuthorUrnIsAccepted() {
		PublishResult result = this.publisher.publish(context("li-token-123", "urn:li:person:abc123", "hi"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(this.captured.get(0).body()).contains("\"author\":\"urn:li:person:abc123\"");
	}

	@Test
	void imageIsRegisteredUploadedAndReferencedWithAltText() {
		MediaAttachment image = new MediaAttachment("a.png", "image/png", new byte[] { 1, 2, 3 }, "a cat");
		PublishResult result = this.publisher.publish(new PublishContext("li-token-123", "urn:li:person:abc123",
				"with image", "pub-1:delivery-2", List.of(image)));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(result.externalRef()).isEqualTo("linkedin:share:urn:li:share:123456");

		Captured register = callsTo("/v2/images").get(0);
		assertThat(register.method()).isEqualTo("POST");
		assertThat(register.authorization()).isEqualTo("Bearer li-token-123");
		assertThat(register.body()).contains("\"owner\":\"urn:li:person:abc123\"")
			.contains("urn:li:digitalmediaRecipe:feedshare-image");

		Captured upload = callsTo("/upload/").get(0);
		assertThat(upload.method()).isEqualTo("PUT");
		assertThat(upload.path()).isEqualTo("/upload/xyz");
		assertThat(upload.contentType()).contains("image/png");
		// the signed upload URL is a bearer capability — no token is sent to it
		assertThat(upload.authorization()).isNull();
		assertThat(upload.body()).hasSize(3);

		Captured post = callsTo("/v2/ugcPosts").get(0);
		assertThat(post.body()).contains("\"shareMediaCategory\":\"IMAGE\"")
			.contains("\"media\":[{\"media\":\"urn:li:digitalmediaAsset:A1\",\"altText\":\"a cat\"}]");
	}

	@Test
	void rejectedImageRegistrationIsFailedAndSkipsUploadAndPost() {
		this.registerStatus.set(400);
		MediaAttachment image = new MediaAttachment("a.png", "image/png", new byte[] { 1, 2, 3 }, null);

		PublishResult result = this.publisher
			.publish(new PublishContext("li-secret-token", "urn:li:person:abc123", "with image", "k", List.of(image)));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("HTTP 400").doesNotContain("li-secret-token");
		assertThat(callsTo("/upload/")).isEmpty();
		assertThat(callsTo("/v2/ugcPosts")).isEmpty();
	}

	@Test
	void failedImageUploadIsUnknown() {
		this.uploadStatus.set(500);
		MediaAttachment image = new MediaAttachment("a.png", "image/png", new byte[] { 1, 2, 3 }, null);

		PublishResult result = this.publisher
			.publish(new PublishContext("li-token-123", "urn:li:person:abc123", "with image", "k", List.of(image)));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(result.detail()).contains("HTTP 500").doesNotContain("li-token-123");
		assertThat(callsTo("/v2/ugcPosts")).isEmpty();
	}

	@Test
	void multiPartUploadInstructionsAreUnknownForReview() {
		this.registerBody.set("{\"value\":{\"asset\":\"urn:li:digitalmediaAsset:A1\",\"uploadInstructions\":["
				+ "{\"uploadUrl\":\"http://127.0.0.1:" + this.port + "/upload/a\",\"firstByte\":0,\"lastByte\":1},"
				+ "{\"uploadUrl\":\"http://127.0.0.1:" + this.port + "/upload/b\",\"firstByte\":2,\"lastByte\":2}]}}");
		MediaAttachment image = new MediaAttachment("a.png", "image/png", new byte[] { 1, 2, 3 }, null);

		PublishResult result = this.publisher
			.publish(new PublishContext("li-token-123", "urn:li:person:abc123", "with image", "k", List.of(image)));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(result.detail()).contains("multi-part");
		assertThat(callsTo("/upload/")).isEmpty();
	}

	@Test
	void clientErrorIsFailedAndNeverLeaksTokenOrBody() {
		this.ugcStatus.set(403);
		this.shareId.set(null);

		PublishResult result = this.publisher.publish(context("li-secret-token", "urn:li:person:abc123", "hi"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("HTTP 403").doesNotContain("li-secret-token");
	}

	@Test
	void serverErrorIsUnknown() {
		this.ugcStatus.set(500);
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
	void invalidMediaFailsClosedWithoutHttpCall() {
		MediaAttachment five = new MediaAttachment("a.png", "image/png", new byte[] { 1 }, null);
		PublishResult tooMany = this.publisher.publish(new PublishContext("li-token-123", "urn:li:person:abc123", "hi",
				"k", List.of(five, five, five, five, five)));
		PublishResult notImage = this.publisher.publish(new PublishContext("li-token-123", "urn:li:person:abc123", "hi",
				"k", List.of(new MediaAttachment("a.pdf", "application/pdf", new byte[] { 1 }, null))));
		PublishResult oversize = this.publisher.publish(new PublishContext("li-token-123", "urn:li:person:abc123", "hi",
				"k", List.of(new MediaAttachment("big.png", "image/png",
						new byte[(int) LinkedInPublisher.MAX_MEDIA_BYTES + 1], null))));
		PublishResult longAlt = this.publisher.publish(new PublishContext("li-token-123", "urn:li:person:abc123", "hi",
				"k", List.of(new MediaAttachment("a.png", "image/png", new byte[] { 1 },
						"x".repeat(LinkedInPublisher.MAX_ALT_TEXT + 1)))));

		assertThat(tooMany.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(tooMany.detail()).contains("at most 4");
		assertThat(notImage.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(notImage.detail()).contains("image/*");
		assertThat(oversize.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(oversize.detail()).contains("byte LinkedIn image cap");
		assertThat(longAlt.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(longAlt.detail()).contains("alt-text limit");
		assertThat(this.captured).isEmpty();
	}

	@Test
	void importPayloadsAndMalformedCredentialsFailClosedWithoutHttpCall() {
		PublishResult imports = this.publisher.publish(new PublishContext("li-token-123", "urn:li:person:abc123", "hi",
				"k", List.of(), List.of(new ImportSource("aa", "https://example.invalid/grant", "alt"))));
		PublishResult badCred = this.publisher.publish(context("two parts", "urn:li:person:abc123", "hi"));

		assertThat(imports.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(imports.detail()).contains("no source-fetch import adapter");
		assertThat(badCred.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(badCred.detail()).contains("<access-token>");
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
