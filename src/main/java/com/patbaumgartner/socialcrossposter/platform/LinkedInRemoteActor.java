package com.patbaumgartner.socialcrossposter.platform;

import java.net.URI;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.patbaumgartner.socialcrossposter.notify.NotificationException;

import java.nio.charset.StandardCharsets;

/**
 * LinkedIn remote actor (UC-08 third slice, ADR-001, ADR-015; docs/platforms/README.md):
 * verified DELETE of an already published post via {@code DELETE
 * {api-base}/v2/ugcPosts/{url-encoded share|ugcPost urn}} on the fixed LinkedIn REST API
 * base, addressed by the delivery's confirmed external ref
 * ({@code linkedin:share:<urn>}). The API base host is re-validated with the shared SSRF
 * rules + fresh DNS on every call via {@link LinkedInProbe#validatedBase} (arc42 §8) and
 * the pasted access token travels only in the Authorization header of the one write call.
 * Deletion is idempotent provider-side (204 also for an already-deleted post), so 2xx and
 * 404 both confirm SUCCESS with the unchanged external ref; other 4xx is a confirmed
 * FAILED, 5xx / transport is UNKNOWN (reconcile, never a blind repeat or a replacement
 * create-post), and details never contain the token or a provider body (ADR-007).
 *
 * <p>
 * EDIT is intentionally not in {@link #supportedActions()}: the {@code /v2/ugcPosts}
 * contract used for create/delete has no commentary update — edits exist only on the
 * newer {@code /rest/posts} PARTIAL_UPDATE endpoint, which is a separate migration slice.
 * The UI disables Edit for LinkedIn with that explanation (UC-08 step 1) instead of
 * attempting it. The bean is stateless (PlatformRemoteActor contract).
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
		// DELETE only: /v2/ugcPosts has no commentary update (see class javadoc)
		return Set.of(ACTION_DELETE);
	}

	@Override
	public PublishResult execute(RemoteActionContext context) {
		if (!ACTION_DELETE.equals(context.action())) {
			return PublishResult.failed(
					"LinkedIn remote edit is not supported — commentary updates need the newer /rest/posts endpoint (separate slice); delete is supported.");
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
		String base;
		try {
			base = LinkedInProbe.validatedBase(this.properties);
		}
		catch (NotificationException ex) {
			return PublishResult.failed(ex.getMessage());
		}
		// the URN must be URL-encoded in the path (urn:li:... -> urn%3Ali%3A...), so
		// encode
		// all reserved characters, not just path-illegal ones
		String encoded = UriUtils.encode(shareUrn, StandardCharsets.UTF_8);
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
			return PublishResult.success(context.externalRef());
		}
		catch (RestClientResponseException ex) {
			// sanitized: never the body, never the token (ADR-007)
			int status = ex.getStatusCode().value();
			if (status == 404) {
				// deletion is idempotent — a 404 means the post is already gone
				return PublishResult.success(context.externalRef());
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
