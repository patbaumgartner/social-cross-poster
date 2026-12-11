package com.patbaumgartner.socialcrossposter.platform;

import java.net.URI;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriUtils;

import com.patbaumgartner.socialcrossposter.notify.NotificationException;

import java.nio.charset.StandardCharsets;

/**
 * LinkedIn remote actor (UC-08 third + fourth slices, ADR-001, ADR-015;
 * docs/platforms/README.md): verified EDIT and DELETE of an already published post on the
 * fixed LinkedIn REST API base, addressed by the delivery's confirmed external ref
 * ({@code linkedin:share:<urn>}). The API base host is re-validated with the shared SSRF
 * rules + fresh DNS on every call via {@link LinkedInProbe#validatedBase} (arc42 §8) and
 * the pasted access token travels only in the Authorization header of the one write call.
 *
 * <p>
 * DELETE uses {@code DELETE {api-base}/v2/ugcPosts/{url-encoded share|ugcPost urn}} with
 * {@code X-Restli-Protocol-Version: 2.0.0}. Deletion is idempotent provider-side (204
 * also for an already-deleted post), so 2xx and 404 both confirm SUCCESS with the
 * unchanged external ref.
 *
 * <p>
 * EDIT (fourth slice) uses the newer Posts API because the {@code /v2/ugcPosts} contract
 * used for create/delete has no commentary update: {@code POST
 * {api-base}/rest/posts/{url-encoded urn}} with {@code X-RestLi-Method:
 * PARTIAL_UPDATE}, {@code Linkedin-Version: 202612} and the JSON patch body
 * {@code {"patch":{"$set":{"commentary": <new text>}}}} — only the commentary is
 * replaced, media attachments of the original post are untouched. The replacement text is
 * bounded by {@link LinkedInTextRules} (3000 chars, conservative catalog value) and must
 * not be blank; both fail closed before any remote write.
 *
 * <p>
 * Classification (ADR-015): 2xx confirms SUCCESS with the unchanged external ref, other
 * 4xx is a confirmed FAILED, 5xx / transport is UNKNOWN (reconcile, never a blind repeat
 * or a replacement create-post), and details never contain the token or a provider body
 * (ADR-007). The bean is stateless (PlatformRemoteActor contract).
 */
@Component
public class LinkedInRemoteActor implements PlatformRemoteActor {

	public static final String PLATFORM = LinkedInProbe.PLATFORM;

	/**
	 * External ref prefix written by
	 * {@link LinkedInPublisher}/{@link LinkedInReconciler}.
	 */
	public static final String REF_PREFIX = "linkedin:share:";

	/** Share/ugcPost URN accepted after the ref prefix. */
	private static final Pattern SHARE_URN = Pattern.compile("^urn:li:(share|ugcPost):[A-Za-z0-9_-]+$");

	/**
	 * Pinned API version header for the {@code /rest/posts} endpoint (YYYYMM; the version
	 * lives ~12 months per LinkedIn's versioning policy).
	 */
	static final String LINKEDIN_VERSION = "202612";

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	public LinkedInRemoteActor(RestClient.Builder restClientBuilder, PlatformProperties properties) {
		this.restClientBuilder = restClientBuilder;
		this.properties = properties;
	}

	@Override
	public String platform() {
		return PLATFORM;
	}

	@Override
	public Set<String> supportedActions() {
		return Set.of(ACTION_EDIT, ACTION_DELETE);
	}

	@Override
	public PublishResult execute(RemoteActionContext context) {
		boolean edit = ACTION_EDIT.equals(context.action());
		if (!edit && !ACTION_DELETE.equals(context.action())) {
			return PublishResult.failed("Unsupported remote action for linkedin.");
		}
		String token;
		try {
			token = LinkedInProbe.parseToken(context.credential());
		}
		catch (ProbeException ex) {
			return PublishResult.failed(ex.getMessage());
		}
		String shareUrn = shareUrnOf(context.externalRef());
		if (shareUrn == null) {
			return PublishResult.failed("The confirmed external reference is not a usable linkedin share urn.");
		}
		String text = context.text();
		if (edit) {
			if (text == null || text.isBlank()) {
				return PublishResult.failed("The replacement text must not be empty.");
			}
			if (text.length() > LinkedInTextRules.MAX_TEXT_LENGTH) {
				return PublishResult.failed("LinkedIn posts are limited to " + LinkedInTextRules.MAX_TEXT_LENGTH
						+ " characters (conservative catalog limit); this text is " + text.length() + ".");
			}
		}
		String base;
		try {
			base = LinkedInProbe.validatedBase(this.properties);
		}
		catch (NotificationException ex) {
			return PublishResult.failed(ex.getMessage());
		}
		// the URN must be URL-encoded in the path (urn:li:... -> urn%3Ali%3A...), so
		// encode all reserved characters, not just path-illegal ones
		String encoded = UriUtils.encode(shareUrn, StandardCharsets.UTF_8);
		if (edit) {
			return executeEdit(base, token, encoded, text, context.externalRef());
		}
		return executeDelete(base, token, encoded, context.externalRef());
	}

	/** DELETE via the {@code /v2/ugcPosts} contract (idempotent provider-side). */
	private PublishResult executeDelete(String base, String token, String encoded, String externalRef) {
		URI uri = URI.create(base + "/v2/ugcPosts/" + encoded);
		try {
			this.restClientBuilder.clone()
				.requestFactory(LinkedInProbe.requestFactory(this.properties))
				.build()
				.delete()
				.uri(uri)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.header("X-Restli-Protocol-Version", "2.0.0")
				.retrieve()
				.toBodilessEntity();
			return PublishResult.success(externalRef);
		}
		catch (RestClientResponseException ex) {
			// sanitized: never the body, never the token (ADR-007)
			int status = ex.getStatusCode().value();
			if (status == 404) {
				// deletion is idempotent — a 404 means the post is already gone
				return PublishResult.success(externalRef);
			}
			if (status >= 400 && status < 500) {
				return PublishResult.failed("LinkedIn rejected the delete (HTTP " + status + ").");
			}
			return PublishResult.unknown("LinkedIn delete could not be confirmed (HTTP " + status + ").");
		}
		catch (ResourceAccessException ex) {
			return PublishResult.unknown("LinkedIn API could not be reached or did not answer in time.");
		}
		catch (RuntimeException ex) {
			return PublishResult.unknown("LinkedIn API returned an unreadable response.");
		}
	}

	/**
	 * EDIT via the {@code /rest/posts} PARTIAL_UPDATE endpoint — only the commentary is
	 * replaced ({@code {"patch":{"$set":{"commentary": …}}}}), media stays untouched.
	 */
	private PublishResult executeEdit(String base, String token, String encoded, String text, String externalRef) {
		URI uri = URI.create(base + "/rest/posts/" + encoded);
		String body = "{\"patch\":{\"$set\":{\"commentary\":" + jsonString(text) + "}}}";
		try {
			this.restClientBuilder.clone()
				.requestFactory(LinkedInProbe.requestFactory(this.properties))
				.build()
				.post()
				.uri(uri)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.header("X-Restli-Protocol-Version", "2.0.0")
				.header("X-RestLi-Method", "PARTIAL_UPDATE")
				.header("Linkedin-Version", LINKEDIN_VERSION)
				.contentType(MediaType.APPLICATION_JSON)
				.body(body)
				.retrieve()
				.toBodilessEntity();
			return PublishResult.success(externalRef);
		}
		catch (RestClientResponseException ex) {
			// sanitized: never the body, never the token, never the replacement text
			// (ADR-007)
			int status = ex.getStatusCode().value();
			if (status >= 400 && status < 500) {
				return PublishResult.failed("LinkedIn rejected the edit (HTTP " + status + ").");
			}
			return PublishResult.unknown("LinkedIn edit could not be confirmed (HTTP " + status + ").");
		}
		catch (ResourceAccessException ex) {
			return PublishResult.unknown("LinkedIn API could not be reached or did not answer in time.");
		}
		catch (RuntimeException ex) {
			return PublishResult.unknown("LinkedIn API returned an unreadable response.");
		}
	}

	/**
	 * Minimal JSON string escaping for the fixed-shape patch body (no Jackson by
	 * decision).
	 */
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

	/**
	 * Extracts the {@code urn:li:share:…}/{@code urn:li:ugcPost:…} from a
	 * {@code linkedin:share:<urn>} ref.
	 */
	static String shareUrnOf(String externalRef) {
		if (externalRef == null || !externalRef.startsWith(REF_PREFIX)) {
			return null;
		}
		String urn = externalRef.substring(REF_PREFIX.length());
		return SHARE_URN.matcher(urn).matches() ? urn : null;
	}

}
