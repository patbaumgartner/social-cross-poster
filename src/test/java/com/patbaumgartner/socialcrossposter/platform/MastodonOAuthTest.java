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

import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for {@link MastodonOAuth} against a real local {@link HttpServer} on 127.0.0.1
 * (allow-listed via {@code app.platforms.allowed-internal-hosts} in the test config, same
 * pattern as {@link MastodonProbeTest}): app registration posts to {@code /api/v1/apps}
 * the authorize URL carries the encoded parameters, the code exchange posts to
 * {@code /oauth/token}, secrets travel only in the body of the one call that needs them
 * failures are sanitized (never the code/secret/body), and the instance host is
 * SSRF-validated with fresh DNS on every call.
 */
class MastodonOAuthTest {

	private record Captured(String method, String path, String body) {
	}

	private record Stub(int status, String body) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Stub> next = new AtomicReference<>(new Stub(200, "{}"));

	private MastodonOAuth oauth;

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			this.captured.add(new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), body));
			Stub stub = this.next.get();
			byte[] out = stub.body().getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
			exchange.sendResponseHeaders(stub.status(), out.length);
			exchange.getResponseBody().write(out);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		this.oauth = new MastodonOAuth(RestClient.builder(),
				new PlatformProperties(List.of("127.0.0.1"), 3000, "https://api.linkedin.com",
						"https://api.twitter.com"),
				new OauthProperties("http://localhost:8080", Duration.ofMinutes(10), null,
						new OauthProperties.X(null, null, null), null));
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	private String host() {
		return "127.0.0.1:" + this.port;
	}

	@Test
	void registerAppPostsToAppsEndpointAndReturnsClientCredentials() {
		this.next.set(new Stub(200, "{\"client_id\": \"cid-1\", \"client_secret\": \"csec-1\"}"));

		OAuthFlow.ClientRegistration reg = this.oauth.registerApp(host(), "http://localhost:8080/oauth/callback");

		assertThat(reg.clientId()).isEqualTo("cid-1");
		assertThat(reg.clientSecret()).isEqualTo("csec-1");
		Captured request = this.captured.get(0);
		assertThat(request.method()).isEqualTo("POST");
		assertThat(request.path()).isEqualTo("/api/v1/apps");
		assertThat(request.body()).contains("client_name=Social+Cross-Poster")
			.contains("redirect_uris=http%3A%2F%2Flocalhost%3A8080%2Foauth%2Fcallback")
			.contains("scopes=read+write");
	}

	@Test
	void authorizeUrlCarriesEncodedParamsAndState() {
		String url = this.oauth.authorizeUrl(host(), "cid-1", "http://localhost:8080/oauth/callback", "st ate+1");

		assertThat(url).startsWith("http://" + host() + "/oauth/authorize?")
			.contains("response_type=code")
			.contains("client_id=cid-1")
			.contains("redirect_uri=http%3A%2F%2Flocalhost%3A8080%2Foauth%2Fcallback")
			.contains("scope=read+write")
			.contains("state=st+ate%2B1");
		// authorizing never talks to the instance
		assertThat(this.captured).isEmpty();
	}

	@Test
	void exchangeCodePostsToTokenEndpointAndReturnsTokens() {
		this.next.set(new Stub(200,
				"{\"access_token\": \"tok-123\", \"refresh_token\": \"rt-9\", \"token_type\": \"Bearer\"}"));

		OAuthFlow.TokenExchange tokens = this.oauth.exchangeCode(host(), "cid-1", "csec-1", "code-9",
				"http://localhost:8080/oauth/callback");

		assertThat(tokens.accessToken()).isEqualTo("tok-123");
		assertThat(tokens.refreshToken()).isEqualTo("rt-9");
		Captured request = this.captured.get(0);
		assertThat(request.method()).isEqualTo("POST");
		assertThat(request.path()).isEqualTo("/oauth/token");
		assertThat(request.body()).contains("grant_type=authorization_code")
			.contains("code=code-9")
			.contains("client_id=cid-1")
			.contains("client_secret=csec-1");
	}

	@Test
	void refreshAccessTokenUsesRefreshTokenGrantAndReturnsRotatedToken() {
		this.next.set(new Stub(200,
				"{\"access_token\": \"tok-new\", \"refresh_token\": \"rt-new\", \"token_type\": \"Bearer\"}"));

		OAuthFlow.TokenExchange tokens = this.oauth.refreshAccessToken(host(), "cid-1", "csec-1", "rt-old");

		assertThat(tokens.accessToken()).isEqualTo("tok-new");
		assertThat(tokens.refreshToken()).isEqualTo("rt-new");
		Captured request = this.captured.get(0);
		assertThat(request.path()).isEqualTo("/oauth/token");
		assertThat(request.body()).contains("grant_type=refresh_token")
			.contains("refresh_token=rt-old")
			.contains("client_id=cid-1")
			.contains("client_secret=csec-1")
			.doesNotContain("code=");
	}

	@Test
	void rejectedExchangeIsSanitizedAndNeverLeaksCodeOrSecret() {
		this.next.set(new Stub(400, "{\"error\": \"invalid_grant\", \"code\": \"code-9\", \"secret\": \"csec-1\"}"));

		assertThatThrownBy(() -> this.oauth.exchangeCode(host(), "cid-1", "csec-1", "code-9",
				"http://localhost:8080/oauth/callback"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("HTTP 400")
			.satisfies((ex) -> assertThat(ex.getMessage()).doesNotContain("code-9")
				.doesNotContain("csec-1")
				.doesNotContain("invalid_grant"));
		// same for a rejected refresh — the refresh token never leaks
		assertThatThrownBy(() -> this.oauth.refreshAccessToken(host(), "cid-1", "csec-1", "rt-secret"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("HTTP 400")
			.satisfies((ex) -> assertThat(ex.getMessage()).doesNotContain("rt-secret").doesNotContain("csec-1"));
	}

	@Test
	void instanceHostIsSsrfValidatedOnEveryCall() {
		// loopback literal not on the allow-list (only 127.0.0.1 is allow-listed here)
		assertThatThrownBy(() -> this.oauth.authorizeUrl("localhost", "cid", "http://x/", "s"))
			.isInstanceOf(ProbeException.class);
		// path smuggled into the host is rejected
		assertThatThrownBy(() -> this.oauth.registerApp("127.0.0.1:" + this.port + "/evil", "http://x/"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("host[:port]");
		// no outbound call happened for the rejected hosts
		assertThat(this.captured).isEmpty();
	}

}
