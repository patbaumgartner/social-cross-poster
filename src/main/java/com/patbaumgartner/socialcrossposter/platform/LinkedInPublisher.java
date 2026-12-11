package com.patbaumgartner.socialcrossposter.platform;

import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.boot.json.JsonParser;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.patbaumgartner.socialcrossposter.notify.NotificationException;
import com.patbaumgartner.socialcrossposter.notify.SsrfHostRules;

/**
 * LinkedIn publisher (UC-05 continuation of the UC-02 sixth slice, UC-13 LinkedIn media
 * slice, ADR-001, ADR-008, ADR-015; docs/platforms/README.md). Posts the approved payload
 * as a UGC post via {@code POST {api-base}/v2/ugcPosts} on the fixed LinkedIn REST API
 * base ({@code app.platforms.linkedin-api-base}, default
 * {@code https://api.linkedin.com}) with the pasted access token only in the
 * Authorization header and {@code X-Restli-Protocol-Version: 2.0.0}. The author is the
 * destination's provider account id, which for LinkedIn is the author URN
 * ({@code urn:li:person:<member-id>} or {@code urn:li:organization:<page-id>}); anything
 * else fails closed before any remote write. The API base host is re-validated with the
 * shared SSRF rules + fresh DNS on every call via {@link LinkedInProbe#validatedBase}, so
 * the LinkedIn-scoped token is only ever sent there (arc42 section 8).
 *
 * <p>
 * Media (UC-13, ADR-008): attached images are uploaded first, one by one, via the Images
 * API — {@code POST {base}/v2/images?action=registerUpload} (recipe
 * {@code urn:li:digitalmediaRecipe:feedshare-image}, owner = author URN) returns an asset
 * URN plus a signed single-part {@code uploadUrl}, to which the private image bytes are
 * PUT (the signed upload URL is a bearer capability: no token is sent there, and its host
 * is SSRF-validated like every other host, arc42 section 8) — and then referenced in the
 * post as {@code shareMediaCategory: "IMAGE"} with {@code media: [{"media": <assetUrn>,
 * "altText": …}]} (the private, metadata-stripped derivative, never a public URL). A
 * retried upload may orphan an asset, which is harmless. Fail-closed pre-flight: at most
 * {@value #MAX_MEDIA} images, {@code image/*} only, at most {@value #MAX_MEDIA_BYTES}
 * bytes each and alt text at most {@value #MAX_ALT_TEXT} chars (provider limit 4086);
 * multi-part upload instructions are not used (single-instruction uploads only — anything
 * else is UNKNOWN for review). No source-fetch import adapter.
 *
 * <p>
 * Classification (ADR-015): HTTP 4xx is a confirmed FAILED, 5xx / transport / unparseable
 * is UNKNOWN (the write may have happened); response bodies and the token never appear in
 * details (ADR-007). The UGC Posts API has no idempotency-key header, so a retried
 * UNKNOWN write may create a duplicate post — mitigated by the UC-07 LinkedIn reconciler
 * (read-only author-post check, never a blind repeat). On success the {@code x-restli-id}
 * response header carries the share URN and becomes the external ref
 * {@code linkedin:share:<urn>}. Text is bounded by {@link LinkedInTextRules} (3000 chars,
 * conservative catalog value).
 */
@Component
public class LinkedInPublisher implements PlatformPublisher {

	public static final String PLATFORM = LinkedInProbe.PLATFORM;

	/**
	 * Author URNs accepted as the destination's provider account id (shared with the
	 * reconciler).
	 */
	static final Pattern AUTHOR_URN = Pattern.compile("^urn:li:(person|organization):[A-Za-z0-9_-]+$");

	/** A LinkedIn feed post accepts at most 4 images. */
	public static final int MAX_MEDIA = 4;

	/**
	 * Conservative per-image cap (catalog value; the private library default is lower).
	 */
	public static final long MAX_MEDIA_BYTES = 8L * 1024 * 1024;

	/** Provider alt-text limit (screen-reader accessibility, ShareMedia.altText). */
	public static final int MAX_ALT_TEXT = 4086;

	private static final String IMAGE_RECIPE = "urn:li:digitalmediaRecipe:feedshare-image";

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public LinkedInPublisher(RestClient.Builder restClientBuilder, PlatformProperties properties) {
		this.restClientBuilder = restClientBuilder;
		this.properties = properties;
	}

	@Override
	public String platform() {
		return PLATFORM;
	}

	@Override
	public boolean supportsMediaUpload() {
		return true;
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
		if (!context.importSources().isEmpty()) {
			return PublishResult
				.failed("LinkedIn has no source-fetch import adapter — review required (direct upload only).");
		}
		List<MediaAttachment> media = context.media();
		String mediaError = validateMedia(media);
		if (mediaError != null) {
			return PublishResult.failed(mediaError);
		}
		String base;
		try {
			base = LinkedInProbe.validatedBase(this.properties);
		}
		catch (NotificationException ex) {
			return PublishResult.failed(ex.getMessage());
		}
		// UC-13: upload attached images first (registerUpload + PUT to the signed upload
		// URL), then reference the returned asset URNs in the post
		List<String[]> mediaEntries = new ArrayList<>(); // [assetUrn, altText]
		for (MediaAttachment item : media) {
			PublishResult upload = uploadImage(base, token, author, item);
			if (upload.outcome() != PublishOutcome.SUCCESS) {
				return upload;
			}
			mediaEntries.add(new String[] { upload.externalRef().substring("linkedin:asset:".length()),
					item.altText() == null ? "" : item.altText() });
		}
		try {
			var entity = this.restClientBuilder.clone()
				.requestFactory(LinkedInProbe.requestFactory(this.properties))
				.build()
				.post()
				.uri(URI.create(base + "/v2/ugcPosts"))
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.header("X-Restli-Protocol-Version", "2.0.0")
				.contentType(MediaType.APPLICATION_JSON)
				.body(ugcPostJson(author, text, mediaEntries))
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

	/** Fail-closed pre-flight for media payloads (UC-13); {@code null} means valid. */
	private static String validateMedia(List<MediaAttachment> media) {
		if (media.size() > MAX_MEDIA) {
			return "A LinkedIn post accepts at most " + MAX_MEDIA + " images; this payload attaches " + media.size()
					+ ".";
		}
		for (MediaAttachment item : media) {
			String type = item.contentType() == null ? "" : item.contentType().toLowerCase(Locale.ROOT);
			if (!type.startsWith("image/")) {
				return "LinkedIn upload here is limited to images (image/*); attachment '" + item.filename() + "' is "
						+ (item.contentType() == null ? "unknown" : item.contentType()) + ".";
			}
			if (item.bytes().length > MAX_MEDIA_BYTES) {
				return "Attachment '" + item.filename() + "' exceeds the " + MAX_MEDIA_BYTES
						+ " byte LinkedIn image cap (conservative catalog value).";
			}
			if (item.altText() != null && item.altText().length() > MAX_ALT_TEXT) {
				return "Alt text of attachment '" + item.filename() + "' exceeds the " + MAX_ALT_TEXT
						+ " character LinkedIn alt-text limit.";
			}
		}
		return null;
	}

	/**
	 * Registers one image upload ({@code POST /v2/images?action=registerUpload}) and PUTs
	 * the private bytes to the returned signed single-part upload URL. Success ref is
	 * {@code linkedin:asset:<assetUrn>}. The upload URL is a bearer capability: no token
	 * is sent to it, and its host is SSRF-validated like every other host (arc42 §8). A
	 * retried upload may orphan an asset — harmless.
	 */
	private PublishResult uploadImage(String base, String token, String author, MediaAttachment item) {
		String registerBody = "{\"registerUploadRequest\":{\"owner\":" + jsonString(author) + ",\"recipes\":["
				+ jsonString(IMAGE_RECIPE) + "]}}";
		Map<String, Object> register;
		try {
			String json = this.restClientBuilder.clone()
				.requestFactory(LinkedInProbe.requestFactory(this.properties))
				.build()
				.post()
				.uri(URI.create(base + "/v2/images?action=registerUpload"))
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.header("X-Restli-Protocol-Version", "2.0.0")
				.contentType(MediaType.APPLICATION_JSON)
				.body(registerBody)
				.retrieve()
				.body(String.class);
			register = json == null ? null : this.jsonParser.parseMap(json);
		}
		catch (RestClientResponseException ex) {
			int status = ex.getStatusCode().value();
			if (status >= 400 && status < 500) {
				return PublishResult.failed("LinkedIn rejected the image registration (HTTP " + status + ").");
			}
			return PublishResult.unknown("LinkedIn image registration could not be confirmed (HTTP " + status + ").");
		}
		catch (ResourceAccessException ex) {
			return PublishResult.unknown("LinkedIn API could not be reached or did not answer in time.");
		}
		catch (RuntimeException ex) {
			return PublishResult.unknown("LinkedIn API returned an unreadable registration response.");
		}
		Object value = register == null ? null : register.get("value");
		Object asset = value instanceof Map<?, ?> v ? v.get("asset") : null;
		Object instructions = value instanceof Map<?, ?> v ? v.get("uploadInstructions") : null;
		if (!(asset instanceof String assetUrn) || assetUrn.isBlank()) {
			return PublishResult.unknown("LinkedIn returned no asset URN for the image registration.");
		}
		if (!(instructions instanceof List<?> list) || list.size() != 1 || !(list.get(0) instanceof Map<?, ?> ins)) {
			return PublishResult.unknown(
					"LinkedIn requested a multi-part upload — not used by this adapter (single-part only); review required.");
		}
		Object uploadUrl = ins.get("uploadUrl");
		Object firstByte = ins.get("firstByte");
		Object lastByte = ins.get("lastByte");
		byte[] bytes = item.bytes();
		if (!(uploadUrl instanceof String url) || url.isBlank() || !(firstByte instanceof Number f)
				|| !(lastByte instanceof Number l) || f.longValue() != 0L || l.longValue() != bytes.length - 1L) {
			return PublishResult.unknown(
					"LinkedIn requested a ranged upload — not used by this adapter (single-part only); review required.");
		}
		// the signed upload URL is provider-issued: validate its host before sending
		// bytes
		try {
			String host = LinkedInProbe.hostOf(url);
			List<String> allowed = this.properties.allowedInternalHosts() == null ? List.of()
					: this.properties.allowedInternalHosts().stream().map((h) -> h.toLowerCase(Locale.ROOT)).toList();
			boolean allowListed = SsrfHostRules.isAllowListed(allowed, host);
			SsrfHostRules.assertHostNameAllowed(host);
			InetAddress[] addresses = SsrfHostRules.resolve(host);
			SsrfHostRules.assertAddressesAllowed(addresses, allowListed);
		}
		catch (NotificationException ex) {
			return PublishResult.failed(ex.getMessage());
		}
		try {
			this.restClientBuilder.clone()
				.requestFactory(LinkedInProbe.requestFactory(this.properties))
				.build()
				.put()
				.uri(URI.create(url))
				.contentType(MediaType
					.parseMediaType(item.contentType() == null ? "application/octet-stream" : item.contentType()))
				.body(bytes)
				.retrieve()
				.toBodilessEntity();
			return PublishResult.success("linkedin:asset:" + assetUrn);
		}
		catch (RestClientResponseException ex) {
			int status = ex.getStatusCode().value();
			if (status >= 400 && status < 500) {
				return PublishResult.failed("LinkedIn rejected the image upload (HTTP " + status + ").");
			}
			return PublishResult.unknown("LinkedIn image upload could not be confirmed (HTTP " + status + ").");
		}
		catch (ResourceAccessException ex) {
			return PublishResult.unknown("LinkedIn upload host could not be reached or did not answer in time.");
		}
		catch (RuntimeException ex) {
			return PublishResult.unknown("LinkedIn upload host returned an unreadable response.");
		}
	}

	/**
	 * Minimal JSON serializer for the fixed-shape UGC post body (no Jackson on the
	 * classpath by decision) with proper string escaping. {@code mediaEntries} are
	 * {@code [assetUrn, altText]} pairs.
	 */
	private static String ugcPostJson(String author, String text, List<String[]> mediaEntries) {
		StringBuilder mediaJson = new StringBuilder();
		for (String[] entry : mediaEntries) {
			if (mediaJson.length() > 0) {
				mediaJson.append(',');
			}
			mediaJson.append("{\"media\":").append(jsonString(entry[0]));
			if (entry[1] != null && !entry[1].isBlank()) {
				mediaJson.append(",\"altText\":").append(jsonString(entry[1]));
			}
			mediaJson.append('}');
		}
		String category = mediaEntries.isEmpty() ? "NONE" : "IMAGE";
		return "{\"author\":" + jsonString(author) + ",\"lifecycleState\":\"PUBLISHED\","
				+ "\"specificContent\":{\"com.linkedin.ugc.ShareContent\":{\"shareCommentary\":{\"text\":"
				+ jsonString(text) + "},\"shareMediaCategory\":\"" + category + "\""
				+ (mediaEntries.isEmpty() ? "" : ",\"media\":[" + mediaJson + "]") + "}},"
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
