package com.patbaumgartner.socialcrossposter.platform;

import java.util.regex.Pattern;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.patbaumgartner.socialcrossposter.notify.NotificationException;

/**
 * LinkedIn publisher (UC-05 continuation of the UC-02 sixth slice, ADR-001, ADR-015;
 * docs/platforms/README.md). Posts the approved payload text as a UGC post via
 * {@code POST {api-base}/v2/ugcPosts} on the fixed LinkedIn REST API base
 * ({@code app.platforms.linkedin-api-base}, default {@code https://api.linkedin.com})
 * with the pasted access token only in the Authorization header. The author is the
 * destination's provider account id, which for LinkedIn is the author URN
 * ({@code urn:li:person:<member-id>} or {@code urn:li:organization:<page-id>}); anything
 * else fails closed before any remote write. The API base host is re-validated with the
 * shared SSRF rules + fresh DNS on every call via {@link LinkedInProbe#validatedBase}, so
 * the LinkedIn-scoped token is only ever sent there (arc42 section 8).
 *
 * <p>
 * Classification (ADR-015): HTTP 4xx is a confirmed FAILED, 5xx / transport / unparseable
 * is UNKNOWN (the write may have happened); response bodies and the token never appear in
 * details (ADR-007). The UGC Posts API has no idempotency-key header, so a retried
 * UNKNOWN write may create a duplicate post — LinkedIn UNKNOWN reconciliation is a later
 * UC-07 slice. On success the {@code x-restli-id} response header carries the share URN
 * and becomes the external ref {@code linkedin:share:<urn>}. Text is bounded by
 * {@link LinkedInTextRules} (3000 chars, conservative catalog value). Media is not wired
 * yet: {@code supportsMediaUpload()}/{@code supportsMediaImport()} stay {@code false}, so
 * media-carrying deliveries stop at NEEDS_REVIEW fail-closed in dispatch (ADR-008) and
 * import-grant payloads are rejected here before any remote write.
 */
@Component
public class LinkedInPublisher implements PlatformPublisher {

	public static final String PLATFORM = LinkedInProbe.PLATFORM;

	/**
	 * Author URNs accepted as the destination's provider account id (shared with the
	 * reconciler).
	 */
	static final Pattern AUTHOR_URN = Pattern.compile("^urn:li:(person|organization):[A-Za-z0-9_-]+$");

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	public LinkedInPublisher(RestClient.Builder restClientBuilder, PlatformProperties properties) {
		this.restClientBuilder = restClientBuilder;
		this.properties = properties;
	}

	@Override
	public String platform() {
		return PLATFORM;
	}

	@Override
	public PublishResult publish(PublishContext context) {
		String token;
		try {
			token = LinkedInProbe.parseToken(context.credential());
		}
		catch (ProbeException ex) {
			return PublishResult.failed(ex.getMessage());
		}
		String author = context.targetId() == null ? "" : context.targetId().trim();
		if (!AUTHOR_URN.matcher(author).matches()) {
			return PublishResult.failed(
					"LinkedIn destinations use the author URN 'urn:li:person:<id>' or 'urn:li:organization:<id>' as the provider account id.");
		}
		String text = context.text() == null ? "" : context.text();
		if (text.length() > LinkedInTextRules.MAX_TEXT_LENGTH) {
			return PublishResult.failed("LinkedIn posts are limited to " + LinkedInTextRules.MAX_TEXT_LENGTH
					+ " characters (conservative catalog limit); this text is " + text.length() + ".");
		}
		if (!context.media().isEmpty()) {
			return PublishResult.failed("LinkedIn media upload is not wired yet — review required (text-only).");
		}
		if (!context.importSources().isEmpty()) {
			return PublishResult.failed("LinkedIn has no source-fetch import adapter — review required (text-only).");
		}
		String base;
		try {
			base = LinkedInProbe.validatedBase(this.properties);
		}
		catch (NotificationException ex) {
			return PublishResult.failed(ex.getMessage());
		}
		try {
			var entity = this.restClientBuilder.clone()
				.requestFactory(LinkedInProbe.requestFactory(this.properties))
				.build()
				.post()
				.uri(base + "/v2/ugcPosts")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.contentType(MediaType.APPLICATION_JSON)
				.body(ugcPostJson(author, text))
				.retrieve()
				.toBodilessEntity();
			String shareUrn = entity.getHeaders().getFirst("x-restli-id");
			if (shareUrn == null || shareUrn.isBlank()) {
				return PublishResult.unknown("LinkedIn accepted the post but returned no share id.");
			}
			return PublishResult.success("linkedin:share:" + shareUrn);
		}
		catch (RestClientResponseException ex) {
			// sanitized: never the body, never the token (ADR-007)
			int status = ex.getStatusCode().value();
			if (status >= 400 && status < 500) {
				return PublishResult.failed("LinkedIn rejected the post (HTTP " + status + ").");
			}
			return PublishResult.unknown("LinkedIn write could not be confirmed (HTTP " + status + ").");
		}
		catch (ResourceAccessException ex) {
			return PublishResult.unknown("LinkedIn API could not be reached or did not answer in time.");
		}
		catch (RuntimeException ex) {
			return PublishResult.unknown("LinkedIn API returned an unreadable response.");
		}
	}

	/**
	 * Minimal JSON serializer for the fixed-shape UGC post body (no Jackson on the
	 * classpath by decision) with proper string escaping.
	 */
	private static String ugcPostJson(String author, String text) {
		return "{\"author\":" + jsonString(author) + ",\"lifecycleState\":\"PUBLISHED\","
				+ "\"specificContent\":{\"com.linkedin.ugc.ShareContent\":{\"shareCommentary\":{\"text\":"
				+ jsonString(text) + "},\"shareMediaCategory\":\"NONE\"}},"
				+ "\"visibility\":{\"com.linkedin.ugc.MemberNetworkVisibility\":\"PUBLIC\"}}";
	}

	private static String jsonString(String value) {
		StringBuilder sb = new StringBuilder("\"");
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			switch (c) {
				case '"' -> sb.append("\\\"");
				case '\\' -> sb.append("\\\\");
				case '\n' -> sb.append("\\n");
				case '\r' -> sb.append("\\r");
				case '\t' -> sb.append("\\t");
				default -> {
					if (c < 0x20) {
						sb.append(String.format("\\u%04x", (int) c));
					}
					else {
						sb.append(c);
					}
				}
			}
		}
		return sb.append('"').toString();
	}

}
