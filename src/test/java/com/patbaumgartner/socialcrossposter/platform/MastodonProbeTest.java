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
 * Tests for {@link MastodonProbe} against a real local {@link HttpServer} on 127.0.0.1
 * (allow-listed via {@code app.platforms.allowed-internal-hosts} in the test config, same
 * pattern as the webhook tests): the pasted {@code <instance-host> <access-token>} pair
 * is verified through the read-only {@code /api/v1/accounts/verify_credentials} with the
 * token only in the Authorization header, the principal is the full {@code acct} failures
 * are sanitized and never leak the token, and instance hosts are validated with the
 * shared SSRF host rules (metadata names, loopback/private literals, unresolvable hosts
 * denied; http only for allow-listed hosts).
 */
class MastodonProbeTest {

	private record Captured(String method, String path, String authorization) {
	}

	private record Stub(int status, String body) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Stub> next = new AtomicReference<>(new Stub(200, "{}"));

	private MastodonProbe probe;

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			this.captured.add(new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
					exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION)));
			Stub stub = this.next.get();
			byte[] out = stub.body().getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
			exchange.sendResponseHeaders(stub.status(), out.length);
			exchange.getResponseBody().write(out);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		this.probe = new MastodonProbe(RestClient.builder(), new PlatformProperties(List.of("127.0.0.1"), 3000,
				"https://api.linkedin.com", "https://api.twitter.com"));
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	private String credential() {
		return "127.0.0.1:" + this.port + " secret-token-123";
	}

	@Test
	void verifiesTokenThroughReadOnlyEndpointAndReturnsFullAcct() {
		this.next.set(new Stub(200, "{\"id\": 7, \"username\": \"alice\", \"acct\": \"alice\"}"));

		ProbeResult result = this.probe.probe("pasted", credential());

		assertThat(result.principal()).isEqualTo("alice@127.0.0.1");
		assertThat(result.displayName()).contains("alice@127.0.0.1").contains("7");
		assertThat(this.captured).hasSize(1);
		Captured request = this.captured.get(0);
		assertThat(request.method()).isEqualTo("GET");
		assertThat(request.path()).isEqualTo("/api/v1/accounts/verify_credentials");
		assertThat(request.authorization()).isEqualTo("Bearer secret-token-123");
	}

	@Test
	void oauthModeVerifiesTheSameHostTokenPair() {
		// After the authorization-code callback the access token is
		// probed with mode "oauth" and the same '<instance-host> <access-token>' shape
		this.next.set(new Stub(200, "{\"id\": 7, \"username\": \"alice\", \"acct\": \"alice\"}"));

		ProbeResult result = this.probe.probe("oauth", credential());

		assertThat(result.principal()).isEqualTo("alice@127.0.0.1");
		assertThat(this.captured.get(0).authorization()).isEqualTo("Bearer secret-token-123");
	}

	@Test
	void remoteAcctIsKeptAsIs() {
		this.next.set(new Stub(200, "{\"id\": 8, \"username\": \"bob\", \"acct\": \"bob@remote.example\"}"));

		ProbeResult result = this.probe.probe("pasted", credential());

		assertThat(result.principal()).isEqualTo("bob@remote.example");
	}

	@Test
	void http401IsASanitizedRejectionThatNeverLeaksTheToken() {
		this.next.set(new Stub(401, "{\"error\":\"The access token is invalid\"}"));

		assertThatThrownBy(() -> this.probe.probe("pasted", credential())).isInstanceOf(ProbeException.class)
			.hasMessageContaining("HTTP 401")
			.satisfies(
					(ex) -> assertThat(ex.getMessage()).doesNotContain("secret-token-123").doesNotContain("invalid"));
	}

	@Test
	void malformedCredentialAndUnsupportedModeFailClosed() {
		assertThatThrownBy(() -> this.probe.probe("pasted", "only-one-part")).isInstanceOf(ProbeException.class)
			.hasMessageContaining("exactly two parts");
		assertThatThrownBy(() -> this.probe.probe("sms", credential())).isInstanceOf(ProbeException.class)
			.hasMessageContaining("pasted");
		assertThat(this.captured).isEmpty();
	}

	@Test
	void ssrfHostRulesAreEnforcedOnTheInstanceHost() {
		// hard-denied metadata surface
		assertThatThrownBy(() -> this.probe.probe("pasted", "metadata.google.internal tok"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("denied");
		assertThatThrownBy(() -> this.probe.probe("pasted", "169.254.169.254 tok")).isInstanceOf(ProbeException.class)
			.hasMessageContaining("metadata");
		// localhost and private literals
		assertThatThrownBy(() -> this.probe.probe("pasted", "localhost tok")).isInstanceOf(ProbeException.class);
		assertThatThrownBy(() -> this.probe.probe("pasted", "10.0.0.5 tok")).isInstanceOf(ProbeException.class)
			.hasMessageContaining("private/loopback");
		// unresolvable host (RFC 2606.invalid)
		assertThatThrownBy(() -> this.probe.probe("pasted", "no-such-instance.invalid tok"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("resolved");
		// userinfo / path in the host part
		assertThatThrownBy(() -> this.probe.probe("pasted", "https://user:pw@127.0.0.1:" + this.port + " tok"))
			.isInstanceOf(ProbeException.class);
		assertThat(this.captured).isEmpty();
	}

	@Test
	void unreachableInstanceIsASanitizedTimeoutOrConnectionError() {
		// allow-listed but nothing listens on this port
		MastodonProbe dead = new MastodonProbe(RestClient.builder(), new PlatformProperties(List.of("127.0.0.1"), 500,
				"https://api.linkedin.com", "https://api.twitter.com"));

		assertThatThrownBy(() -> dead.probe("pasted", "127.0.0.1:1 tok")).isInstanceOf(ProbeException.class)
			.hasMessageContaining("unreachable")
			.satisfies((ex) -> assertThat(ex.getMessage()).doesNotContain("tok"));
	}

}
