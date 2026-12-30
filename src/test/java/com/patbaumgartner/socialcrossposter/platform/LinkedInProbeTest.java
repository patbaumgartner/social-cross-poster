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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for {@link LinkedInProbe} against a real local {@link HttpServer} on 127.0.0.1:
 * the API base is pointed at the local server via
 * {@code PlatformProperties.linkedinApiBase} (127.0.0.1 is allow-listed, so plain http is
 * used — the same mechanism as the other probes). A pasted {@code <access-token>} is
 * verified read-only via {@code GET /v2/me} with the token only in the Authorization
 * header; the stable member id becomes the principal; 401/transport/unreadable responses
 * are sanitized and never leak the token; a non-allow-listed private API base is rejected
 * by the shared SSRF rules without any HTTP call (arc42 §8).
 */
class LinkedInProbeTest {

	private record Captured(String method, String path, String authorization, String body) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Integer> status = new AtomicReference<>(200);

	private final AtomicReference<String> body = new AtomicReference<>(
			"{\"id\": \"abc123\", \"localizedFirstName\": \"Alice\", \"localizedLastName\": \"Example\"}");

	private LinkedInProbe probe;

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			this.captured.add(new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
					exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION), requestBody));
			byte[] out = this.body.get().getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
			exchange.sendResponseHeaders(this.status.get(), out.length);
			exchange.getResponseBody().write(out);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		this.probe = new LinkedInProbe(RestClient.builder(), new PlatformProperties(List.of("127.0.0.1"), 3000,
				"http://127.0.0.1:" + this.port, "https://api.twitter.com"));
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	@Test
	void oauthModeVerifiesTheBareAccessTokenTheSameWay() {
		// After the authorization-code callback the credential is a
		// bare access token, verified with the same read-only GET /v2/me
		ProbeResult result = this.probe.probe("oauth", "li-oauth-token");

		assertThat(result.principal()).isEqualTo("abc123");
		assertThat(this.captured.get(0).authorization()).isEqualTo("Bearer li-oauth-token");
		assertThat(this.probe.oauthSupported()).isTrue();
		assertThat(this.probe.supportedModes()).containsExactlyInAnyOrder("pasted", "oauth");
	}

	@Test
	void pastedTokenIsVerifiedReadOnlyAndMemberIdBecomesPrincipal() {
		ProbeResult result = this.probe.probe("pasted", "li-token-123");

		assertThat(result.principal()).isEqualTo("abc123");
		assertThat(result.displayName()).isEqualTo("Alice Example (abc123)");
		assertThat(this.captured).hasSize(1);
		Captured call = this.captured.get(0);
		assertThat(call.method()).isEqualTo("GET");
		assertThat(call.path()).isEqualTo("/v2/me");
		assertThat(call.authorization()).isEqualTo("Bearer li-token-123");
	}

	@Test
	void rejectedTokenIsSanitizedAndNeverLeaksIt() {
		this.status.set(401);
		this.body.set("{\"message\": \"token was li-token-123\", \"status\": 401}");

		assertThatThrownBy(() -> this.probe.probe("pasted", "li-token-123")).isInstanceOf(ProbeException.class)
			.hasMessageContaining("HTTP 401")
			.satisfies((ex) -> assertThat(ex.getMessage()).doesNotContain("li-token-123"));
	}

	@Test
	void malformedCredentialsFailClosedWithoutAnyHttpCall() {
		assertThatThrownBy(() -> this.probe.probe("pasted", "")).isInstanceOf(ProbeException.class)
			.hasMessageContaining("<access-token>");
		assertThatThrownBy(() -> this.probe.probe("pasted", "two parts")).isInstanceOf(ProbeException.class)
			.hasMessageContaining("single");
		assertThatThrownBy(() -> this.probe.probe("pairing", "x")).isInstanceOf(ProbeException.class)
			.hasMessageContaining("pasted");
		assertThat(this.captured).isEmpty();
	}

	@Test
	void nonAllowListedPrivateApiBaseIsRejectedWithoutHttpCall() {
		LinkedInProbe hostile = new LinkedInProbe(RestClient.builder(),
				new PlatformProperties(List.of("127.0.0.1"), 3000, "http://10.0.0.5", "https://api.twitter.com"));

		assertThatThrownBy(() -> hostile.probe("pasted", "li-token-123")).isInstanceOf(ProbeException.class)
			.satisfies((ex) -> assertThat(ex.getMessage()).doesNotContain("li-token-123"));
		assertThat(this.captured).isEmpty();
	}

	@Test
	void unreadableResponseIsSanitized() {
		this.body.set("not-json");

		assertThatThrownBy(() -> this.probe.probe("pasted", "li-token-123")).isInstanceOf(ProbeException.class)
			.hasMessageContaining("unreadable");
	}

}
