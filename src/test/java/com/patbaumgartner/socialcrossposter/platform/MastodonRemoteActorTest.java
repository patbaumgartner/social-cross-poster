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
 * Tests for {@link MastodonRemoteActor} (UC-08 second slice) against a real local
 * {@link HttpServer} on 127.0.0.1 acting as the instance (allow-listed, plain http — same
 * pattern as {@link MastodonPublisherTest}): EDIT is {@code PUT /api/v1/statuses/{id}}
 * with form {@code status} and DELETE is {@code DELETE /api/v1/statuses/{id}}, both with
 * the token only in the Authorization header; the external ref
 * {@code mastodon:status:<id>} addresses the post. 4xx = FAILED, 5xx/transport = UNKNOWN,
 * and neither the token nor the response body ever appears in details (ADR-007).
 * Fail-closed without any HTTP call: malformed credential, a non-status external ref,
 * empty replacement text.
 */
class MastodonRemoteActorTest {

	private record Captured(String method, String path, String authorization, String body) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Integer> status = new AtomicReference<>(200);

	private MastodonRemoteActor actor;

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			this.captured.add(new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
					exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION), requestBody));
			byte[] out = "{\"id\": \"55\"}".getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
			exchange.sendResponseHeaders(this.status.get(), out.length);
			exchange.getResponseBody().write(out);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		this.actor = new MastodonRemoteActor(RestClient.builder(),
				new PlatformProperties(List.of("127.0.0.1"), 3000, "https://api.linkedin.com"));
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	private RemoteActionContext context(String action, String text) {
		return new RemoteActionContext("127.0.0.1:" + this.port + " tok-secret", "acct", action, text,
				"mastodon:status:55");
	}

	@Test
	void editPutsStatusAndKeepsExternalRef() {
		PublishResult result = this.actor.execute(context(PlatformRemoteActor.ACTION_EDIT, "edited text"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(result.externalRef()).isEqualTo("mastodon:status:55");
		Captured call = this.captured.get(0);
		assertThat(call.method()).isEqualTo("PUT");
		assertThat(call.path()).isEqualTo("/api/v1/statuses/55");
		assertThat(call.authorization()).isEqualTo("Bearer tok-secret");
		assertThat(call.body()).contains("status=edited+text").doesNotContain("tok-secret");
	}

	@Test
	void deleteCallsDeleteEndpoint() {
		PublishResult result = this.actor.execute(context(PlatformRemoteActor.ACTION_DELETE, null));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		Captured call = this.captured.get(0);
		assertThat(call.method()).isEqualTo("DELETE");
		assertThat(call.path()).isEqualTo("/api/v1/statuses/55");
		assertThat(call.authorization()).isEqualTo("Bearer tok-secret");
	}

	@Test
	void clientErrorIsFailedAndNeverLeaksTokenOrBody() {
		this.status.set(403);

		PublishResult result = this.actor.execute(context(PlatformRemoteActor.ACTION_EDIT, "x"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("HTTP 403").doesNotContain("tok-secret");
	}

	@Test
	void serverErrorIsUnknown() {
		this.status.set(500);

		PublishResult result = this.actor.execute(context(PlatformRemoteActor.ACTION_DELETE, null));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(result.detail()).contains("HTTP 500").doesNotContain("tok-secret");
	}

	@Test
	void unreachableInstanceIsUnknown() throws IOException {
		this.server.stop(0);

		PublishResult result = this.actor.execute(context(PlatformRemoteActor.ACTION_DELETE, null));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(result.detail()).doesNotContain("tok-secret");
	}

	@Test
	void nonStatusRefFailsClosedWithoutHttpCall() {
		PublishResult result = this.actor.execute(new RemoteActionContext("127.0.0.1:" + this.port + " tok", "acct",
				PlatformRemoteActor.ACTION_DELETE, null, "telegram:message:1"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(this.captured).isEmpty();
	}

	@Test
	void malformedCredentialAndEmptyTextFailClosedWithoutHttpCall() {
		PublishResult badCred = this.actor.execute(new RemoteActionContext("only-token", "acct",
				PlatformRemoteActor.ACTION_DELETE, null, "mastodon:status:55"));
		PublishResult emptyText = this.actor.execute(context(PlatformRemoteActor.ACTION_EDIT, "  "));

		assertThat(badCred.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(emptyText.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(this.captured).isEmpty();
	}

}
