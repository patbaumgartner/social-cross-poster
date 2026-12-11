package com.patbaumgartner.socialcrossposter.platform;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.springframework.boot.json.JsonParser;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.patbaumgartner.socialcrossposter.notify.NotificationException;

/**
 * LinkedIn reconciler (UC-07 LinkedIn slice, ADR-001, ADR-015; docs/platforms/README.md).
 * The UGC Posts API has no idempotency key, so a replayed write would duplicate — this
 * reconciler therefore never replays and never returns NOT_CONFIRMED on a full page: it
 * performs a read-only check of the author's own posts ({@code GET
 * {api-base}/v2/ugcPosts?q=authors&author=<author-urn>&count=100}) and confirms the
 * UNKNOWN write only when one of the returned posts carries exactly the frozen payload
 * text (CONFIRMED with {@code linkedin:share:<element-id>}). When the page is not full
 * (fewer than {@value #PAGE_COUNT} elements came back, so the read covers all of the
 * author's posts) and no post matches, the write definitely did not happen →
 * NOT_CONFIRMED, which permits repeating the exact frozen payload. When the page is full,
 * the match could lie beyond it → INCONCLUSIVE, so the delivery becomes NEEDS_ATTENTION
 * and is never blindly repeated. For a media-attached frozen payload (UC-13) the
 * read-back cannot verify the image bytes, so a match requires the exact text AND an
 * IMAGE-category post. The API base host is re-validated with the shared SSRF rules +
 * fresh DNS on every call via {@link LinkedInProbe#validatedBase} (arc42 §8), the token
 * travels only in the Authorization header of the one read call, and all failures are
 * INCONCLUSIVE with sanitized details — never the token, never a provider body (ADR-007).
 * The bean is stateless (PlatformReconciler contract).
 */
@Component
public class LinkedInReconciler implements PlatformReconciler {

	public static final String PLATFORM = LinkedInProbe.PLATFORM;

	/**
	 * Page size of the author's-post read; a full page means the match may lie beyond it.
	 */
	public static final int PAGE_COUNT = 100;

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public LinkedInReconciler(RestClient.Builder restClientBuilder, PlatformProperties properties) {
		this.restClientBuilder = restClientBuilder;
		this.properties = properties;
	}

	@Override
	public String platform() {
		return PLATFORM;
	}

	@Override
	public ReconcileResult reconcile(ReconcileContext context) {
		String token;
		try {
			token = LinkedInProbe.parseToken(context.credential());
		}
		catch (ProbeException ex) {
			return ReconcileResult.inconclusive(ex.getMessage());
		}
		String author = context.targetId() == null ? "" : context.targetId().trim();
		if (!LinkedInPublisher.AUTHOR_URN.matcher(author).matches()) {
			return ReconcileResult.inconclusive(
					"LinkedIn destinations use the author URN 'urn:li:person:<id>' or 'urn:li:organization:<id>'.");
		}
		String text = context.text() == null ? "" : context.text();
		if (text.isBlank()) {
			return ReconcileResult.inconclusive("The frozen payload text is empty — it cannot be matched read-back.");
		}
		boolean withMedia = !context.media().isEmpty();
		String base;
		try {
			base = LinkedInProbe.validatedBase(this.properties);
		}
		catch (NotificationException ex) {
			return ReconcileResult.inconclusive(ex.getMessage());
		}
		String authorParam = URLEncoder.encode(author, StandardCharsets.UTF_8);
		URI uri = URI.create(base + "/v2/ugcPosts?q=authors&author=" + authorParam + "&count=" + PAGE_COUNT);
		Map<String, Object> page;
		try {
			String body = this.restClientBuilder.clone()
				.requestFactory(LinkedInProbe.requestFactory(this.properties))
				.build()
				.get()
				.uri(uri)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.retrieve()
				.body(String.class);
			page = body == null ? null : this.jsonParser.parseMap(body);
		}
		catch (RestClientResponseException ex) {
			// sanitized: never the body, never the token (ADR-007)
			return ReconcileResult
				.inconclusive("LinkedIn rejected the read-back (HTTP " + ex.getStatusCode().value() + ").");
		}
		catch (ResourceAccessException ex) {
			return ReconcileResult.inconclusive("LinkedIn API could not be reached or did not answer in time.");
		}
		catch (RuntimeException ex) {
			return ReconcileResult.inconclusive("LinkedIn API returned an unreadable response.");
		}
		Object elementsObj = page == null ? null : page.get("elements");
		if (!(elementsObj instanceof List<?> elements)) {
			return ReconcileResult.inconclusive("LinkedIn API returned no post list.");
		}
		for (Object element : elements) {
			String match = commentaryTextOf(element);
			String id = elementIdOf(element);
			// UC-13: for a media-attached frozen payload the read-back cannot verify the
			// image bytes, so a match needs the exact text AND an IMAGE-category post
			boolean categoryOk = !withMedia || "IMAGE".equals(mediaCategoryOf(element));
			if (match != null && match.equals(text) && id != null && categoryOk) {
				return ReconcileResult.confirmed("linkedin:share:" + id);
			}
		}
		if (elements.size() < PAGE_COUNT) {
			// the page is not full, so the read covered all of the author's posts: the
			// write definitely did not happen and the frozen payload may be repeated
			return ReconcileResult.notConfirmed("No post with the frozen payload text among the author's "
					+ elements.size() + " existing posts — the write did not happen.");
		}
		return ReconcileResult.inconclusive("No match within the " + PAGE_COUNT
				+ " most recent posts (page full — the post may lie beyond it); the write can be neither confirmed "
				+ "nor safely repeated, so the delivery is never blindly repeated.");
	}

	/**
	 * Extracts
	 * {@code specificContent.com.linkedin.ugc.ShareContent.shareCommentary.text}.
	 */
	private String commentaryTextOf(Object element) {
		if (!(element instanceof Map<?, ?> elementMap)) {
			return null;
		}
		Object specific = elementMap.get("specificContent");
		if (!(specific instanceof Map<?, ?> specificMap)) {
			return null;
		}
		Object share = specificMap.get("com.linkedin.ugc.ShareContent");
		if (!(share instanceof Map<?, ?> shareMap)) {
			return null;
		}
		Object commentary = shareMap.get("shareCommentary");
		if (!(commentary instanceof Map<?, ?> commentaryMap)) {
			return null;
		}
		return commentaryMap.get("text") instanceof String t ? t : null;
	}

	/**
	 * Extracts {@code specificContent.com.linkedin.ugc.ShareContent.shareMediaCategory}.
	 */
	private static String mediaCategoryOf(Object element) {
		if (!(element instanceof Map<?, ?> elementMap)) {
			return null;
		}
		Object specific = elementMap.get("specificContent");
		if (!(specific instanceof Map<?, ?> specificMap)) {
			return null;
		}
		Object share = specificMap.get("com.linkedin.ugc.ShareContent");
		if (!(share instanceof Map<?, ?> shareMap)) {
			return null;
		}
		return shareMap.get("shareMediaCategory") instanceof String c ? c : null;
	}

	private static String elementIdOf(Object element) {
		return element instanceof Map<?, ?> elementMap && elementMap.get("id") instanceof String id && !id.isBlank()
				? id : null;
	}

}
