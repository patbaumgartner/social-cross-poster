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
 * Tests for {@link BlueskyRemoteActor} (UC-08 second slice) against a real local
 * {@link HttpServer} on 127.0.0.1 playing well-known DID, DID document and PDS (same
 * pattern as {@link BlueskyPublisherTest}): EDIT replaces the record via
 * {@code com.atproto.repo.putRecord} with the same rkey and the same mention facets as a
 * fresh publish, DELETE removes it via {@code com.atproto.repo.deleteRecord}; the post is
 * addressed by the confirmed {@code at://<did>/app.bsky.feed.post/<rkey>} external ref
 * and the app password travels only in the Authorization header. 4xx = FAILED,
 * 5xx/transport = UNKNOWN, sanitized details (ADR-007). Fail-closed: malformed
 * credential, a non-post external ref, an external ref of another account (no write
 * call), empty replacement text.
 */
class BlueskyRemoteActorTest {

	private record Captured(String method, String path, String authorization, String body) {
	}

	private HttpServer server;

	private int port;

	private String did;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Integer> xrpcStatus = new AtomicReference<>(200);

	private BlueskyRemoteActor actor;

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			String path = exchange.getRequestURI().getPath();
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			this.captured.add(new Captured(exchange.getRequestMethod(), path,
					exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION), body));
			int status;
			String out;
			if (path.equals("/.well-known/atproto-did")) {
				status = 200;
				out = this.did;
			}
			else if (path.equals("/did.json")) {
				status = 200;
				out = "{\"service\": [{\"id\": \"#atproto_pds\", \"type\": \"AtprotoPersonalDataServer\","
						+ " \"serviceEndpoint\": \"http://127.0.0.1:" + this.port + "\"}]}";
			}
			else if (path.startsWith("/xrpc/")) {
				status = this.xrpcStatus.get();
				out = "{\"uri\": \"" + this.did + "/app.bsky.feed.post/rkey1\"}";
			}
			else {
				status = 404;
				out = "{}";
			}
			byte[] bytes = out.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
			exchange.sendResponseHeaders(status, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		this.did = "did:web:127.0.0.1:" + this.port;
		BlueskyAtproto atproto = new BlueskyAtproto(RestClient.builder(),
				new PlatformProperties(List.of("127.0.0.1"), 3000, "https://api.linkedin.com"));
		this.actor = new BlueskyRemoteActor(atproto);
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	private String credential() {
		return "127.0.0.1:" + this.port + " app-password-secret";
	}

	private String ref() {
		return "at://" + this.did + "/app.bsky.feed.post/rkey1";
	}

	private RemoteActionContext context(String action, String text) {
		return new RemoteActionContext(credential(), "did", action, text, ref());
	}

	private List<Captured> xrpcCalls() {
		return this.captured.stream().filter((c) -> c.path().startsWith("/xrpc/")).toList();
	}

	@Test
	void editReplacesRecordViaPutRecordWithMentionFacets() {
		String mention = "@127.0.0.1:" + this.port;
		PublishResult result = this.actor.execute(context(PlatformRemoteActor.ACTION_EDIT, "edited " + mention));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(result.externalRef()).isEqualTo(ref());
		Captured call = xrpcCalls().get(0);
		assertThat(call.method()).isEqualTo("POST");
		assertThat(call.path()).isEqualTo("/xrpc/com.atproto.repo.putRecord");
		assertThat(call.authorization()).isEqualTo("Bearer app-password-secret");
		assertThat(call.body()).contains("\"repo\":\"" + this.did + "\"")
			.contains("\"collection\":\"app.bsky.feed.post\"")
			.contains("\"rkey\":\"rkey1\"")
			.contains("\"text\":\"edited " + mention + "\"")
			.contains("app.bsky.richtext.facet#mention")
			.doesNotContain("app-password-secret");
	}

	@Test
	void deleteRemovesRecordViaDeleteRecord() {
		PublishResult result = this.actor.execute(context(PlatformRemoteActor.ACTION_DELETE, null));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		Captured call = xrpcCalls().get(0);
		assertThat(call.path()).isEqualTo("/xrpc/com.atproto.repo.deleteRecord");
		assertThat(call.body()).contains("\"rkey\":\"rkey1\"").doesNotContain("\"record\"");
	}

	@Test
	void clientErrorIsFailedAndNeverLeaksPasswordOrBody() {
		this.xrpcStatus.set(404);

		PublishResult result = this.actor.execute(context(PlatformRemoteActor.ACTION_DELETE, null));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("HTTP 404").doesNotContain("app-password-secret");
	}

	@Test
	void serverErrorIsUnknown() {
		this.xrpcStatus.set(500);

		PublishResult result = this.actor.execute(context(PlatformRemoteActor.ACTION_EDIT, "x"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(result.detail()).contains("HTTP 500").doesNotContain("app-password-secret");
	}

	@Test
	void foreignAccountRefFailsClosedWithoutWriteCall() {
		PublishResult result = this.actor.execute(new RemoteActionContext(credential(), "did",
				PlatformRemoteActor.ACTION_DELETE, null, "at://did:plc:someoneelse/app.bsky.feed.post/rkey1"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("different Bluesky account");
		assertThat(xrpcCalls()).isEmpty();
	}

	@Test
	void nonPostRefAndBadCredentialFailClosedWithoutAnyCall() {
		PublishResult badRef = this.actor.execute(new RemoteActionContext(credential(), "did",
				PlatformRemoteActor.ACTION_DELETE, null, "mastodon:status:55"));
		PublishResult badCred = this.actor
			.execute(new RemoteActionContext("only-token", "did", PlatformRemoteActor.ACTION_DELETE, null, ref()));
		PublishResult emptyText = this.actor.execute(context(PlatformRemoteActor.ACTION_EDIT, " "));

		assertThat(badRef.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(badCred.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(emptyText.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(this.captured).isEmpty();
	}

}
