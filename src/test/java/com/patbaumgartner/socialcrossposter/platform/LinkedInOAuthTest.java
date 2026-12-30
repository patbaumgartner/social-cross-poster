package com.patbaumgartner.socialcrossposter.platform;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for {@link LinkedInOAuth} against a real local {@link HttpServer} on 127.0.0.1:
 * the OAuth base is pointed at the local server via
 * {@code OauthProperties.Linkedin.baseUrl} (127.0.0.1 is allow-listed, so plain http is
 * used — the same mechanism as {@link LinkedInProbeTest}). LinkedIn has no dynamic client
 * registration, so {@code registerApp} returns the configured client id/secret and fails
 * closed when they are missing or when a non-blank host does not match the fixed base.
 * The authorize URL carries the encoded redirect URI, the
 * {@code openid profile w_member_social} scope and the state; the code exchange posts the
 * form (grant_type/code/redirect_uri/ client_id/client_secret — the secret only in the
 * body of that one call) to {@code /oauth/v2/accessToken} and returns the access token
 * without a refresh token ({@code supportsRefresh} stays false). 4xx/transport are
 * sanitized and never leak the secret, code, token or body; a non-allow-listed private
 * base is rejected with zero HTTP calls (arc42 §8). The stored grant credential is the
 * bare token ({@code credentialForGrant}).
 */
class LinkedInOAuthTest {

	private record Captured(String method, String path, String body) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Integer> status = new AtomicReference<>(200);

	private final AtomicReference<String> body = new AtomicReference<>(
			"{\"access_token\": \"li-exchanged-token\", \"expires_in\": 5184000, \"token_type\": \"Bearer\"}");

	private LinkedInOAuth flow;

	private OauthProperties properties() {
		return new OauthProperties("http://localhost:8080", Duration.ofMinutes(10),
				new OauthProperties.Linkedin("li-client-id", "li-client-secret", "http://127.0.0.1:" + this.port), null,
				null);
	}

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			this.captured
				.add(new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), requestBody));
			byte[] out = this.body.get().getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(this.status.get(), out.length);
			exchange.getResponseBody().write(out);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		this.flow = new LinkedInOAuth(RestClient.builder(), new PlatformProperties(List.of("127.0.0.1"), 3000,
				"http://127.0.0.1:" + this.port, "https://api.twitter.com"), properties());
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	@Test
	void registerAppReturnsTheConfiguredPreRegisteredCredentials() {
		OAuthFlow.ClientRegistration registration = this.flow.registerApp("", "http://localhost:8080/oauth/callback");

		assertThat(registration.clientId()).isEqualTo("li-client-id");
		assertThat(registration.clientSecret()).isEqualTo("li-client-secret");
		assertThat(this.captured).isEmpty();
	}

	@Test
	void registerAppAcceptsTheFixedHostAndFailsClosedOtherwiseOrWhenUnconfigured() {
		assertThat(this.flow.registerApp("127.0.0.1", "http://localhost:8080/oauth/callback").clientId())
			.isEqualTo("li-client-id");

		assertThatThrownBy(() -> this.flow.registerApp("evil.example", "http://localhost:8080/oauth/callback"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("fixed host");

		LinkedInOAuth unconfigured = new LinkedInOAuth(RestClient.builder(),
				new PlatformProperties(List.of("127.0.0.1"), 3000, "http://127.0.0.1:" + this.port,
						"https://api.twitter.com"),
				new OauthProperties("http://localhost:8080", Duration.ofMinutes(10),
						new OauthProperties.Linkedin(null, null, "http://127.0.0.1:" + this.port), null, null));
		assertThatThrownBy(() -> unconfigured.registerApp("", "http://localhost:8080/oauth/callback"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("app.oauth.linkedin.client-id");
		assertThat(this.captured).isEmpty();
	}

	@Test
	void authorizeUrlCarriesEncodedRedirectScopeAndState() {
		String url = this.flow.authorizeUrl("", "li-client-id", "http://localhost:8080/oauth/callback", "state-123");

		assertThat(url).startsWith("http://127.0.0.1:" + this.port + "/oauth/v2/authorization?")
			.contains("response_type=code")
			.contains("client_id=li-client-id")
			.contains("redirect_uri=http%3A%2F%2Flocalhost%3A8080%2Foauth%2Fcallback")
			.contains("scope=openid+profile+w_member_social")
			.contains("state=state-123");
	}

	@Test
	void exchangeCodePostsTheFormAndReturnsTheAccessTokenWithoutRefresh() {
		OAuthFlow.TokenExchange exchange = this.flow.exchangeCode("", "li-client-id", "li-client-secret", "code-9",
				"http://localhost:8080/oauth/callback");

		assertThat(exchange.accessToken()).isEqualTo("li-exchanged-token");
		assertThat(exchange.refreshToken()).isNull();
		assertThat(this.flow.supportsRefresh()).isFalse();
		Captured call = this.captured.get(0);
		assertThat(call.method()).isEqualTo("POST");
		assertThat(call.path()).isEqualTo("/oauth/v2/accessToken");
		assertThat(call.body()).contains("grant_type=authorization_code")
			.contains("code=code-9")
			.contains("client_id=li-client-id")
			.contains("client_secret=li-client-secret")
			.contains("redirect_uri=http%3A%2F%2Flocalhost%3A8080%2Foauth%2Fcallback");
	}

	@Test
	void rejectedExchangeIsSanitizedAndNeverLeaksSecretCodeOrBody() {
		this.status.set(400);
		this.body.set("{\"error\": \"invalid_grant\", \"error_description\": \"code code-9 secret li-client-secret\"}");

		assertThatThrownBy(
				() -> this.flow.exchangeCode("", "li-client-id", "li-client-secret", "code-9", "http://x/cb"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("HTTP 400")
			.satisfies((ex) -> assertThat(ex.getMessage()).doesNotContain("li-client-secret")
				.doesNotContain("code-9")
				.doesNotContain("invalid_grant"));
	}

	@Test
	void unreachableOauthHostIsSanitized() throws IOException {
		this.server.stop(0);

		assertThatThrownBy(
				() -> this.flow.exchangeCode("", "li-client-id", "li-client-secret", "code-9", "http://x/cb"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("unreachable")
			.satisfies((ex) -> assertThat(ex.getMessage()).doesNotContain("li-client-secret"));
	}

	@Test
	void nonAllowListedPrivateOauthBaseIsRejectedWithoutHttpCall() {
		LinkedInOAuth hostile = new LinkedInOAuth(RestClient.builder(),
				new PlatformProperties(List.of("127.0.0.1"), 3000, "http://127.0.0.1:" + this.port,
						"https://api.twitter.com"),
				new OauthProperties("http://localhost:8080", Duration.ofMinutes(10),
						new OauthProperties.Linkedin("li-client-id", "li-client-secret", "http://10.0.0.5"), null,
						null));

		assertThatThrownBy(() -> hostile.authorizeUrl("", "li-client-id", "http://x/cb", "s"))
			.isInstanceOf(ProbeException.class)
			.satisfies((ex) -> assertThat(ex.getMessage()).doesNotContain("li-client-secret"));
		assertThat(this.captured).isEmpty();
	}

	@Test
	void grantCredentialIsTheBareAccessToken() {
		assertThat(this.flow.credentialForGrant("www.linkedin.com", "li-exchanged-token"))
			.isEqualTo("li-exchanged-token");
	}

}
