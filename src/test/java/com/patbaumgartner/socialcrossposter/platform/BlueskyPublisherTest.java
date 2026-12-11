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
 * Tests for {@link BlueskyPublisher} (UC-05 Bluesky slice) against a real local
 * {@link HttpServer} on 127.0.0.1 (allow-listed via
 * {@code app.platforms.allowed-internal-hosts}, same pattern as
 * {@link BlueskyProbeTest}): the post is created via
 * {@code POST /xrpc/com.atproto.repo.createRecord} with the deterministic rkey from the
 * idempotency key (retried writes dedupe provider-side), {@code @handle} tokens become
 * mention facets with the resolved DID and UTF-8 byte offsets, the app password travels
 * only in the Authorization header of the calls, attached images are uploaded via
 * {@code com.atproto.repo.uploadBlob} and embedded as {@code app.bsky.embed.images} with
 * alt text (UC-13), import payloads and invalid media fail closed before any remote
 * write, and outcomes are classified SUCCESS / FAILED / UNKNOWN per ADR-015 with
 * sanitized details (ADR-007).
 */
class BlueskyPublisherTest {

	private record Captured(String method, String path, String authorization, String contentType, String body) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Integer> createStatus = new AtomicReference<>(200);

	private final AtomicReference<String> createBody = new AtomicReference<>(
			"{\"uri\": \"at://DID/app.bsky.feed.post/RKEY\", \"cid\": \"bafy\"}");

	private final AtomicReference<Integer> uploadStatus = new AtomicReference<>(200);

	private final AtomicReference<String> uploadBody = new AtomicReference<>(
			"{\"blob\": {\"$type\": \"blob\", \"ref\": {\"$link\": \"bafy123\"}, \"mimeType\": \"image/png\","
					+ " \"size\": 3}}");

	private BlueskyPublisher publisher;

	private BlueskyAtproto atproto;

	private String did;

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			String path = exchange.getRequestURI().getPath();
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			String auth = exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION);
			String contentType = exchange.getRequestHeaders().getFirst(HttpHeaders.CONTENT_TYPE);
			this.captured.add(new Captured(exchange.getRequestMethod(), path, auth, contentType, body));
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
			else if (path.equals("/xrpc/com.atproto.repo.uploadBlob")) {
				status = this.uploadStatus.get();
				out = this.uploadBody.get();
			}
			else if (path.equals("/xrpc/com.atproto.repo.createRecord")) {
				status = this.createStatus.get();
				out = this.createBody.get();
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
		this.atproto = new BlueskyAtproto(RestClient.builder(),
				new PlatformProperties(List.of("127.0.0.1"), 3000, "https://api.linkedin.com"));
		this.publisher = new BlueskyPublisher(this.atproto);
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	private String credential() {
		return "127.0.0.1:" + this.port + " app-password-123";
	}

	private PublishContext context(String text) {
		return new PublishContext(credential(), "did:web:127.0.0.1:" + this.port, text, "ws-submission-key-1");
	}

	@Test
	void createsPostRecordWithDeterministicRkeyMentionFacetAndBearerOnlyOnWrite() {
		String rkey = BlueskyPublisher.rkeyOf("ws-submission-key-1");
		this.createBody.set("{\"uri\": \"at://" + this.did + "/app.bsky.feed.post/" + rkey + "\", \"cid\": \"bafy\"}");
		// mention handle points at the local allow-listed server, so DID resolution stays
		// hermetic (no real network) and resolves to this.did
		String mention = "@127.0.0.1:" + this.port;
		String text = "hello " + mention + "!";

		PublishResult result = this.publisher.publish(context(text));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		// externalRef comes from the confirmed createRecord response uri
		assertThat(result.externalRef()).isEqualTo("at://" + this.did + "/app.bsky.feed.post/" + rkey);

		Captured write = this.captured.stream()
			.filter((c) -> c.path().equals("/xrpc/com.atproto.repo.createRecord"))
			.findFirst()
			.orElseThrow();
		assertThat(write.method()).isEqualTo("POST");
		assertThat(write.authorization()).isEqualTo("Bearer app-password-123");
		// resolution calls carry no credential
		assertThat(this.captured.stream().filter((c) -> !c.path().contains("createRecord")))
			.allMatch((c) -> c.authorization() == null);
		assertThat(write.body()).contains("\"repo\":\"" + this.did + "\"")
			.contains("\"collection\":\"app.bsky.feed.post\"")
			.contains("\"rkey\":\"" + BlueskyPublisher.rkeyOf("ws-submission-key-1") + "\"")
			.contains("\"text\":\"" + text + "\"")
			// mention facet: DID resolved locally, UTF-8 byte offsets over the @handle
			// span
			.contains("\"$type\":\"app.bsky.richtext.facet#mention\"")
			.contains("\"did\":\"" + this.did + "\"")
			.contains("\"byteStart\":6")
			.contains("\"byteEnd\":" + (6 + mention.length()));
	}

	@Test
	void retriedWriteWithSameRkeyIsDedupedAsSuccess() {
		this.createStatus.set(400);
		this.createBody.set("{\"error\": \"InvalidRequest\", \"message\": \"Record already exists\"}");

		PublishResult result = this.publisher.publish(context("dup"));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(result.externalRef())
			.isEqualTo("at://" + this.did + "/app.bsky.feed.post/" + BlueskyPublisher.rkeyOf("ws-submission-key-1"));
		assertThat(result.detail()).isNull();
	}

	@Test
	void http4xxIsFailed5xxAndTransportAreUnknownAndDetailsStaySanitized() {
		this.createStatus.set(401);
		this.createBody.set("{\"error\": \"ExpiredToken\", \"pw\": \"app-password-123\"}");
		PublishResult unauthorized = this.publisher.publish(context("x"));
		assertThat(unauthorized.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(unauthorized.detail()).contains("HTTP 401")
			.doesNotContain("app-password-123")
			.doesNotContain("ExpiredToken");

		this.createStatus.set(500);
		this.createBody.set("{\"error\": \"InternalServerError\"}");
		PublishResult serverError = this.publisher.publish(context("x"));
		assertThat(serverError.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(serverError.detail()).contains("HTTP 500").doesNotContain("InternalServerError");
	}

	@Test
	void mediaIsUploadedViaUploadBlobThenEmbeddedWithAltText() {
		String rkey = BlueskyPublisher.rkeyOf("ws-submission-key-1");
		this.createBody.set("{\"uri\": \"at://" + this.did + "/app.bsky.feed.post/" + rkey + "\"}");
		MediaAttachment image = new MediaAttachment("chart.png", "image/png", new byte[] { 1, 2, 3 }, "Sales chart");
		PublishResult result = this.publisher
			.publish(new PublishContext(credential(), "did", "look", "ws-submission-key-1", List.of(image)));

		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);

		Captured upload = this.captured.stream()
			.filter((c) -> c.path().equals("/xrpc/com.atproto.repo.uploadBlob"))
			.findFirst()
			.orElseThrow();
		assertThat(upload.method()).isEqualTo("POST");
		assertThat(upload.authorization()).isEqualTo("Bearer app-password-123");
		assertThat(upload.contentType()).isEqualTo("image/png");
		assertThat(upload.body()).isEqualTo(new String(new byte[] { 1, 2, 3 }, StandardCharsets.UTF_8));

		Captured write = this.captured.stream()
			.filter((c) -> c.path().equals("/xrpc/com.atproto.repo.createRecord"))
			.findFirst()
			.orElseThrow();
		assertThat(write.body()).contains("\"embed\":{\"$type\":\"app.bsky.embed.images\"")
			.contains("\"alt\":\"Sales chart\"")
			.contains("\"$link\":\"bafy123\"")
			.contains("\"text\":\"look\"");
	}

	@Test
	void mediaPreFlightFailsClosedBeforeAnyRemoteWrite() {
		List<MediaAttachment> five = java.util.stream.IntStream.range(0, 5)
			.mapToObj((i) -> new MediaAttachment("i" + i + ".png", "image/png", new byte[] { 1 }, null))
			.toList();
		PublishResult tooMany = this.publisher.publish(new PublishContext(credential(), "did", "text", "k1", five));
		assertThat(tooMany.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(tooMany.detail()).contains("at most 4");

		PublishResult notImage = this.publisher.publish(new PublishContext(credential(), "did", "text", "k2",
				List.of(new MediaAttachment("doc.pdf", "application/pdf", new byte[] { 1 }, null))));
		assertThat(notImage.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(notImage.detail()).contains("image/*");

		PublishResult oversize = this.publisher
			.publish(new PublishContext(credential(), "did", "text", "k3", List.of(new MediaAttachment("big.png",
					"image/png", new byte[(int) BlueskyPublisher.MAX_MEDIA_BYTES + 1], null))));
		assertThat(oversize.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(oversize.detail()).contains("byte Bluesky image cap");

		// pre-flight failures never reach the PDS
		assertThat(this.captured).noneMatch((c) -> c.path().contains("xrpc"));
	}

	@Test
	void uploadFailureStopsBeforeCreateRecord() {
		MediaAttachment image = new MediaAttachment("chart.png", "image/png", new byte[] { 1, 2, 3 }, null);
		this.uploadStatus.set(400);
		this.uploadBody.set("{\"error\": \"InvalidRequest\", \"pw\": \"app-password-123\"}");
		PublishResult rejected = this.publisher
			.publish(new PublishContext(credential(), "did", "text", "k1", List.of(image)));
		assertThat(rejected.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(rejected.detail()).contains("HTTP 400").doesNotContain("app-password-123");

		this.uploadStatus.set(500);
		this.uploadBody.set("{\"error\": \"InternalServerError\"}");
		PublishResult unconfirmed = this.publisher
			.publish(new PublishContext(credential(), "did", "text", "k2", List.of(image)));
		assertThat(unconfirmed.outcome()).isEqualTo(PublishOutcome.UNKNOWN);
		assertThat(unconfirmed.detail()).contains("HTTP 500").doesNotContain("InternalServerError");

		// the post was never created after a failed/unknown upload
		assertThat(this.captured).noneMatch((c) -> c.path().contains("createRecord"));
	}

	@Test
	void importPayloadsAndOverLimitTextStillFailClosedBeforeAnyRemoteWrite() {
		PublishResult withImport = this.publisher.publish(new PublishContext(credential(), "did", "text", "k2",
				List.of(), List.of(new ImportSource("sig", "https://grant.example/x", null))));
		assertThat(withImport.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(withImport.detail()).contains("no source-fetch import");

		String tooLong = "x".repeat(BlueskyTextRules.MAX_TEXT_LENGTH + 1);
		PublishResult longText = this.publisher.publish(context(tooLong));
		assertThat(longText.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(longText.detail()).contains("300");
		// none of these reached the PDS write endpoint
		assertThat(this.captured).noneMatch((c) -> c.path().contains("xrpc"));
	}

	@Test
	void rkeyIsDeterministicAndKeyShaped() {
		assertThat(BlueskyPublisher.rkeyOf("k")).isEqualTo(BlueskyPublisher.rkeyOf("k")).hasSize(13);
		assertThat(BlueskyPublisher.rkeyOf("k")).isNotEqualTo(BlueskyPublisher.rkeyOf("other"));
		assertThat(BlueskyPublisher.rkeyOf("k")).matches("[0-9a-f]{13}");
	}

}
