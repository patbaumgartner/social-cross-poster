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
 * Tests for {@link LinkedInRemoteActor} against a real local {@link HttpServer} on
 * 127.0.0.1 (allow-listed API base, same pattern as {@link LinkedInProbeTest}): DELETE
 * goes to {@code DELETE /v2/ugcPosts/{encoded urn}} and EDIT to {@code POST
 * /rest/posts/{encoded urn}} with {@code X-RestLi-Method:
 * PARTIAL_UPDATE} + {@code Linkedin-Version}, in both cases with the token only in the
 * Authorization header; 2xx confirms SUCCESS with the unchanged external ref, 404 also
 * confirms the delete (idempotent), other 4xx is FAILED, 5xx/transport is UNKNOWN, and
 * details never contain the token, a body or the replacement text. Blank or over-limit
 * replacement text fails closed without any HTTP call, as do a malformed credential, a
 * non-share external ref and a non-allow-listed private base.
 */
class LinkedInRemoteActorTest {

	private record Captured(String method, String path, String authorization, String restliVersion, String restliMethod,
			String linkedinVersion, String body) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Integer> status = new AtomicReference<>(204);

	private LinkedInRemoteActor actor;

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			this.captured.add(new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
					exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION),
					exchange.getRequestHeaders().getFirst("X-Restli-Protocol-Version"),
					exchange.getRequestHeaders().getFirst("X-RestLi-Method"),
					exchange.getRequestHeaders().getFirst("Linkedin-Version"), requestBody));
			exchange.sendResponseHeaders(this.status.get(), -1);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		this.actor = new LinkedInRemoteActor(RestClient.builder(), new PlatformProperties(List.of("127.0.0.1"), 3000,
				"http://127.0.0.1:" + this.port, "https://api.twitter.com"));
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	private RemoteActionContext deleteContext(String ref) {
		return new RemoteActionContext("li-token-secret", "urn:li:person:abc123", PlatformRemoteActor.ACTION_DELETE,
				null, ref);
	}

	@Test
	void deleteHitsEncodedUrnPathWithBearerAndRestliHeader() {
		PublishResult result = this.actor.execute(deleteContext("linkedin:share:urn:li:share:123"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(result.externalRef()).isEqualTo("linkedin:share:urn:li:share:123");
		Captured call = this.captured.get(0);
		assertThat(call.method()).isEqualTo("DELETE");
		assertThat(call.path()).isEqualTo("/v2/ugcPosts/urn%3Ali%3Ashare%3A123");
		assertThat(call.authorization()).isEqualTo("Bearer li-token-secret");
		assertThat(call.restliVersion()).isEqualTo("2.0.0");
	}

	@Test
	void ugcPostUrnRefIsAcceptedToo() {
		PublishResult result = this.actor.execute(deleteContext("linkedin:share:urn:li:ugcPost:987"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(this.captured.get(0).path()).isEqualTo("/v2/ugcPosts/urn%3Ali%3AugcPost%3A987");
	}

	@Test
	void notFoundAlsoConfirmsBecauseDeletionIsIdempotent() {
		this.status.set(404);

		PublishResult result = this.actor.execute(deleteContext("linkedin:share:urn:li:share:123"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
	}

	@Test
	void clientErrorIsFailedAndNeverLeaksToken() {
		this.status.set(403);

		PublishResult result = this.actor.execute(deleteContext("linkedin:share:urn:li:share:123"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("HTTP 403").doesNotContain("li-token-secret");
	}

	@Test
	void serverErrorIsUnknown() {
		this.status.set(500);

		PublishResult result = this.actor.execute(deleteContext("linkedin:share:urn:li:share:123"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(result.detail()).contains("HTTP 500").doesNotContain("li-token-secret");
	}

	private RemoteActionContext editContext(String text) {
		return new RemoteActionContext("li-token-secret", "urn:li:person:abc123", PlatformRemoteActor.ACTION_EDIT, text,
				"linkedin:share:urn:li:share:123");
	}

	@Test
	void editPatchesCommentaryViaRestPostsPartialUpdate() {
		PublishResult result = this.actor.execute(editContext("edited \"text\"\nline2"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(result.externalRef()).isEqualTo("linkedin:share:urn:li:share:123");
		Captured call = this.captured.get(0);
		assertThat(call.method()).isEqualTo("POST");
		assertThat(call.path()).isEqualTo("/rest/posts/urn%3Ali%3Ashare%3A123");
		assertThat(call.authorization()).isEqualTo("Bearer li-token-secret");
		assertThat(call.restliVersion()).isEqualTo("2.0.0");
		assertThat(call.restliMethod()).isEqualTo("PARTIAL_UPDATE");
		assertThat(call.linkedinVersion()).isEqualTo(LinkedInRemoteActor.LINKEDIN_VERSION);
		assertThat(call.body()).isEqualTo("{\"patch\":{\"$set\":{\"commentary\":\"edited \\\"text\\\"\\nline2\"}}}");
	}

	@Test
	void editClientErrorIsFailedAndNeverLeaksTokenOrText() {
		this.status.set(422);

		PublishResult result = this.actor.execute(editContext("secret replacement text"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("HTTP 422")
			.doesNotContain("li-token-secret")
			.doesNotContain("secret replacement text");
	}

	@Test
	void editServerErrorIsUnknown() {
		this.status.set(503);

		PublishResult result = this.actor.execute(editContext("new text"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(result.detail()).contains("HTTP 503").doesNotContain("li-token-secret");
	}

	@Test
	void blankAndOverLimitEditTextFailClosedWithoutHttpCall() {
		PublishResult blank = this.actor.execute(editContext("  "));
		PublishResult overLimit = this.actor.execute(editContext("x".repeat(LinkedInTextRules.MAX_TEXT_LENGTH + 1)));

		assertThat(blank.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(blank.detail()).contains("must not be empty");
		assertThat(overLimit.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(overLimit.detail()).contains("3000");
		assertThat(this.captured).isEmpty();
	}

	@Test
	void badRefAndBadCredentialFailClosedWithoutHttpCall() {
		PublishResult badRef = this.actor.execute(deleteContext("mastodon:status:55"));
		PublishResult badCred = this.actor.execute(new RemoteActionContext("two parts", "urn:li:person:abc123",
				PlatformRemoteActor.ACTION_DELETE, null, "linkedin:share:urn:li:share:123"));

		assertThat(badRef.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(badCred.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(this.captured).isEmpty();
	}

	@Test
	void nonAllowListedPrivateApiBaseIsRejectedWithoutHttpCall() {
		LinkedInRemoteActor hostile = new LinkedInRemoteActor(RestClient.builder(),
				new PlatformProperties(List.of("127.0.0.1"), 3000, "http://10.0.0.5", "https://api.twitter.com"));

		PublishResult result = hostile.execute(deleteContext("linkedin:share:urn:li:share:123"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).doesNotContain("li-token-secret");
		assertThat(this.captured).isEmpty();
	}

}
