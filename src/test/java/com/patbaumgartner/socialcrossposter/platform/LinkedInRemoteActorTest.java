package com.patbaumgartner.socialcrossposter.platform;

import java.io.IOException;
import java.net.InetSocketAddress;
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
 * Tests for {@link LinkedInRemoteActor} (UC-08 third slice) against a real local
 * {@link HttpServer} on 127.0.0.1 (allow-listed API base, same pattern as
 * {@link LinkedInProbeTest}): DELETE goes to {@code DELETE /v2/ugcPosts/{encoded urn}}
 * with the token only in the Authorization header plus the Restli protocol header; 2xx
 * confirms SUCCESS with the unchanged external ref, 404 also confirms (deletion is
 * idempotent), other 4xx is FAILED, 5xx/transport is UNKNOWN, and details never contain
 * the token or a body (ADR-007). EDIT is not a supported action and fails closed without
 * any HTTP call, as do a malformed credential, a non-share external ref and a
 * non-allow-listed private base.
 */
class LinkedInRemoteActorTest {

	private record Captured(String method, String path, String authorization, String restliVersion) {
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
			this.captured.add(new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
					exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION),
					exchange.getRequestHeaders().getFirst("X-Restli-Protocol-Version")));
			exchange.sendResponseHeaders(this.status.get(), -1);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		this.actor = new LinkedInRemoteActor(RestClient.builder(),
				new PlatformProperties(List.of("127.0.0.1"), 3000, "http://127.0.0.1:" + this.port));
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

	@Test
	void editIsUnsupportedAndFailsClosedWithoutHttpCall() {
		PublishResult result = this.actor.execute(new RemoteActionContext("li-token-secret", "urn:li:person:abc123",
				PlatformRemoteActor.ACTION_EDIT, "new text", "linkedin:share:urn:li:share:123"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("not supported");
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
				new PlatformProperties(List.of("127.0.0.1"), 3000, "http://10.0.0.5"));

		PublishResult result = hostile.execute(deleteContext("linkedin:share:urn:li:share:123"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).doesNotContain("li-token-secret");
		assertThat(this.captured).isEmpty();
	}

}
