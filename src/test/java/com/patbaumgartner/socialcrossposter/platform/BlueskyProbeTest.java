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
 * Tests for {@link BlueskyProbe} against a real local {@link HttpServer} on 127.0.0.1
 * (allow-listed via {@code app.platforms.allowed-internal-hosts} in the test config, same
 * pattern as {@link MastodonProbeTest}): the pasted {@code <handle> <app-password>} pair
 * is verified through the documented read-only AT Protocol chain —
 * {@code /.well-known/atproto-did} → DID document → PDS {@code app.bsky.actor.getProfile}
 * — with the app password only in the Authorization header of the getProfile call, the
 * stable DID as principal, every host SSRF-validated with fresh DNS (incl. the
 * DID-doc-controlled PDS endpoint), and failures sanitized (never the password, never
 * response bodies).
 */
class BlueskyProbeTest {

	private record Captured(String path, String authorization) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<String> wellKnown = new AtomicReference<>();

	private final AtomicReference<String> didDoc = new AtomicReference<>();

	private final AtomicReference<Stub> profile = new AtomicReference<>();

	private record Stub(int status, String body) {
	}

	private BlueskyProbe probe;

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			String path = exchange.getRequestURI().getPath();
			String auth = exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION);
			this.captured.add(new Captured(path, auth));
			String body;
			int status;
			if (path.equals("/.well-known/atproto-did")) {
				status = 200;
				body = this.wellKnown.get();
			}
			else if (path.equals("/did.json")) {
				status = 200;
				body = this.didDoc.get();
			}
			else if (path.equals("/xrpc/app.bsky.actor.getProfile")) {
				Stub stub = this.profile.get();
				status = stub.status();
				body = stub.body();
			}
			else {
				status = 404;
				body = "{}";
			}
			byte[] out = body.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
			exchange.sendResponseHeaders(status, out.length);
			exchange.getResponseBody().write(out);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		String did = "did:web:127.0.0.1:" + this.port;
		this.wellKnown.set(did);
		this.didDoc.set("{\"service\": [{\"id\": \"#atproto_pds\", \"type\": \"AtprotoPersonalDataServer\","
				+ " \"serviceEndpoint\": \"http://127.0.0.1:" + this.port + "\"}]}");
		this.profile.set(new Stub(200, "{\"did\": \"" + did + "\", \"handle\": \"alice.test\"}"));
		this.probe = new BlueskyProbe(new BlueskyAtproto(RestClient.builder(), new PlatformProperties(
				List.of("127.0.0.1"), 3000, "https://api.linkedin.com", "https://api.twitter.com")));
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	private String credential() {
		return "127.0.0.1:" + this.port + " app-password-123";
	}

	@Test
	void verifiesHandleThroughReadOnlyAtProtoChainAndReturnsDid() {
		ProbeResult result = this.probe.probe("pasted", credential());

		assertThat(result.principal()).isEqualTo("did:web:127.0.0.1:" + this.port);
		assertThat(result.displayName()).contains("alice.test").contains("did:web:127.0.0.1:" + this.port);
		assertThat(this.captured).extracting(Captured::path)
			.containsExactly("/.well-known/atproto-did", "/did.json", "/xrpc/app.bsky.actor.getProfile");
		// the app password travels only in the Authorization header of the getProfile
		// call
		assertThat(this.captured.get(0).authorization()).isNull();
		assertThat(this.captured.get(1).authorization()).isNull();
		assertThat(this.captured.get(2).authorization()).isEqualTo("Bearer app-password-123");
	}

	@Test
	void rejectedProfileIsSanitizedAndNeverLeaksThePassword() {
		this.profile.set(new Stub(401, "{\"error\": \"ExpiredToken\", \"pw\": \"app-password-123\"}"));

		assertThatThrownBy(() -> this.probe.probe("pasted", credential())).isInstanceOf(ProbeException.class)
			.hasMessageContaining("HTTP 401")
			.satisfies((ex) -> assertThat(ex.getMessage()).doesNotContain("app-password-123")
				.doesNotContain("ExpiredToken"));
	}

	@Test
	void didMismatchIsRejected() {
		this.profile.set(new Stub(200, "{\"did\": \"did:plc:someoneelse\", \"handle\": \"eve.test\"}"));

		assertThatThrownBy(() -> this.probe.probe("pasted", credential())).isInstanceOf(ProbeException.class)
			.hasMessageContaining("does not match");
	}

	@Test
	void malformedHandlesAreRejectedWithoutAnyOutboundCall() {
		assertThatThrownBy(() -> this.probe.probe("pasted", "127.0.0.1:" + this.port + "/evil pw"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("handle");
		assertThatThrownBy(() -> this.probe.probe("pasted", "localhost pw")).isInstanceOf(ProbeException.class);
		assertThatThrownBy(() -> this.probe.probe("pasted", "only-one-part")).isInstanceOf(ProbeException.class)
			.hasMessageContaining("exactly two parts");
		assertThat(this.captured).isEmpty();
	}

	@Test
	void didDocumentControlledPdsEndpointIsSsrfChecked() {
		this.didDoc.set("{\"service\": [{\"type\": \"AtprotoPersonalDataServer\","
				+ " \"serviceEndpoint\": \"http://169.254.169.254/latest\"}]}");

		assertThatThrownBy(() -> this.probe.probe("pasted", credential())).isInstanceOf(ProbeException.class);
		// the profile endpoint was never called
		assertThat(this.captured).extracting(Captured::path).containsExactly("/.well-known/atproto-did", "/did.json");
	}

	@Test
	void unsupportedDidIsRejected() {
		this.wellKnown.set("did:key:abc");

		assertThatThrownBy(() -> this.probe.probe("pasted", credential())).isInstanceOf(ProbeException.class)
			.hasMessageContaining("unsupported DID");
	}

}
