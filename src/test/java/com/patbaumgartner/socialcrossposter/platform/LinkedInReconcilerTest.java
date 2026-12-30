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
 * Tests for {@link LinkedInReconciler} against a real local {@link HttpServer} on
 * 127.0.0.1 (allow-listed, API base pointed via
 * {@code PlatformProperties.linkedinApiBase}, same pattern as {@link LinkedInProbeTest}).
 * The UGC Posts API has no idempotency key, so reconciliation is a read-only check of the
 * author's own posts ({@code GET /v2/ugcPosts?q=authors&author=<urn>&count=100}): an
 * exact commentary-text match CONFIRMS with {@code linkedin:share:<id>}; no match on a
 * non-full page means the write did not happen (NOT_CONFIRMED, repeat of the frozen
 * payload allowed); no match on a full page is INCONCLUSIVE (never a blind repeat). Token
 * only in the Authorization header; 4xx/5xx/transport are INCONCLUSIVE with sanitized
 * details; malformed credential, non-URN target, blank text and media payloads fail
 * closed with zero HTTP calls.
 */
class LinkedInReconcilerTest {

	private record Captured(String method, String path, String rawQuery, String authorization) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Integer> status = new AtomicReference<>(200);

	private final AtomicReference<String> pageBody = new AtomicReference<>(
			page(List.of("{\"id\": \"urn:li:ugcPost:1\", \"specificContent\": {\"com.linkedin.ugc.ShareContent\":"
					+ " {\"shareCommentary\": {\"text\": \"hello world\"}, \"shareMediaCategory\": \"NONE\"}}}")));

	private LinkedInReconciler reconciler;

	private static String page(List<String> elements) {
		return "{\"paging\": {\"count\": " + elements.size() + ", \"total\": " + elements.size()
				+ ", \"start\": 0}, \"elements\": [" + String.join(",", elements) + "]}";
	}

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			this.captured.add(new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
					exchange.getRequestURI().getRawQuery(),
					exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION)));
			byte[] out = this.pageBody.get().getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
			exchange.sendResponseHeaders(this.status.get(), out.length);
			exchange.getResponseBody().write(out);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		this.reconciler = new LinkedInReconciler(RestClient.builder(), new PlatformProperties(List.of("127.0.0.1"),
				3000, "http://127.0.0.1:" + this.port, "https://api.twitter.com"));
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	private ReconcileContext context(String text) {
		return new ReconcileContext("li-token-secret", "urn:li:person:abc123", text, "pub-1:delivery-2");
	}

	@Test
	void exactTextMatchConfirmsWithShareRef() {
		ReconcileResult result = this.reconciler.reconcile(context("hello world"));

		assertThat(result.outcome()).isEqualTo(ReconcileOutcome.CONFIRMED);
		assertThat(result.externalRef()).isEqualTo("linkedin:share:urn:li:ugcPost:1");
		Captured call = this.captured.get(0);
		assertThat(call.method()).isEqualTo("GET");
		assertThat(call.path()).isEqualTo("/v2/ugcPosts");
		assertThat(call.rawQuery()).contains("q=authors")
			.contains("author=urn%3Ali%3Aperson%3Aabc123")
			.contains("count=" + LinkedInReconciler.PAGE_COUNT);
		assertThat(call.authorization()).isEqualTo("Bearer li-token-secret");
	}

	@Test
	void noMatchOnNonFullPageIsNotConfirmedSoTheFrozenPayloadMayRepeat() {
		this.pageBody
			.set(page(List.of("{\"id\": \"urn:li:ugcPost:9\", \"specificContent\": {\"com.linkedin.ugc.ShareContent\":"
					+ " {\"shareCommentary\": {\"text\": \"something else\"}}}}")));

		ReconcileResult result = this.reconciler.reconcile(context("hello world"));

		assertThat(result.outcome()).isEqualTo(ReconcileOutcome.NOT_CONFIRMED);
		assertThat(result.detail()).contains("did not happen");
	}

	@Test
	void noMatchOnFullPageIsInconclusiveNeverABlindRepeat() {
		java.util.List<String> many = new java.util.ArrayList<>();
		for (int i = 0; i < LinkedInReconciler.PAGE_COUNT; i++) {
			many.add("{\"id\": \"urn:li:ugcPost:" + i + "\", \"specificContent\": {\"com.linkedin.ugc.ShareContent\":"
					+ " {\"shareCommentary\": {\"text\": \"post " + i + "\"}}}}");
		}
		this.pageBody.set(page(many));

		ReconcileResult result = this.reconciler.reconcile(context("hello world"));

		assertThat(result.outcome()).isEqualTo(ReconcileOutcome.INCONCLUSIVE);
		assertThat(result.detail()).contains("never").contains("repeated");
	}

	@Test
	void clientErrorIsInconclusiveAndNeverLeaksToken() {
		this.status.set(401);

		ReconcileResult result = this.reconciler.reconcile(context("hello world"));

		assertThat(result.outcome()).isEqualTo(ReconcileOutcome.INCONCLUSIVE);
		assertThat(result.detail()).contains("HTTP 401").doesNotContain("li-token-secret");
	}

	@Test
	void serverErrorIsInconclusive() {
		this.status.set(500);

		ReconcileResult result = this.reconciler.reconcile(context("hello world"));

		assertThat(result.outcome()).isEqualTo(ReconcileOutcome.INCONCLUSIVE);
		assertThat(result.detail()).contains("HTTP 500").doesNotContain("li-token-secret");
	}

	@Test
	void mediaPayloadMatchesOnlyAnImageCategoryPostWithTheExactText() {
		this.pageBody
			.set(page(List.of("{\"id\": \"urn:li:ugcPost:2\", \"specificContent\": {\"com.linkedin.ugc.ShareContent\":"
					+ " {\"shareCommentary\": {\"text\": \"hello world\"}, \"shareMediaCategory\": \"IMAGE\","
					+ " \"media\": [{\"media\": \"urn:li:digitalmediaAsset:A1\"}]}}}")));
		ReconcileContext withMedia = new ReconcileContext("li-token-secret", "urn:li:person:abc123", "hello world", "k",
				List.of(new MediaAttachment("a.png", "image/png", new byte[] { 1 }, "alt")));

		ReconcileResult result = this.reconciler.reconcile(withMedia);

		assertThat(result.outcome()).isEqualTo(ReconcileOutcome.CONFIRMED);
		assertThat(result.externalRef()).isEqualTo("linkedin:share:urn:li:ugcPost:2");
	}

	@Test
	void mediaPayloadDoesNotMatchATextOnlyPost() {
		// default page: one NONE-category post with the same text — a media delivery
		// cannot
		// be confirmed by it (the read-back cannot verify image bytes)
		ReconcileContext withMedia = new ReconcileContext("li-token-secret", "urn:li:person:abc123", "hello world", "k",
				List.of(new MediaAttachment("a.png", "image/png", new byte[] { 1 }, "alt")));

		ReconcileResult result = this.reconciler.reconcile(withMedia);

		assertThat(result.outcome()).isEqualTo(ReconcileOutcome.NOT_CONFIRMED);
	}

	@Test
	void nonUrnTargetAndBlankTextFailClosedWithoutHttpCall() {
		ReconcileResult badTarget = this.reconciler
			.reconcile(new ReconcileContext("li-token-secret", "abc123", "hello world", "k"));
		ReconcileResult blankText = this.reconciler.reconcile(context(" "));

		assertThat(badTarget.outcome()).isEqualTo(ReconcileOutcome.INCONCLUSIVE);
		assertThat(blankText.outcome()).isEqualTo(ReconcileOutcome.INCONCLUSIVE);
		assertThat(this.captured).isEmpty();
	}

	@Test
	void nonAllowListedPrivateApiBaseIsRejectedWithoutHttpCall() {
		LinkedInReconciler hostile = new LinkedInReconciler(RestClient.builder(),
				new PlatformProperties(List.of("127.0.0.1"), 3000, "http://10.0.0.5", "https://api.twitter.com"));

		ReconcileResult result = hostile.reconcile(context("hello world"));

		assertThat(result.outcome()).isEqualTo(ReconcileOutcome.INCONCLUSIVE);
		assertThat(result.detail()).doesNotContain("li-token-secret");
		assertThat(this.captured).isEmpty();
	}

}
