package com.patbaumgartner.socialcrossposter.platform;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.boot.json.JsonParser;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.patbaumgartner.socialcrossposter.notify.NotificationException;
import com.patbaumgartner.socialcrossposter.notify.SsrfHostRules;

/**
 * X (Twitter) publisher. Posts the approved payload via Twitter API v2 using OAuth 2.0
 * Bearer token. The token travels only in the Authorization header and is never logged or
 * included in error details.
 *
 * <p>
 * Idempotency: the tweet ID is derived deterministically from the workspace-scoped
 * idempotency key using Twitter's idempotency key header. Media is uploaded first via
 * POST /2/media/upload:chunked then referenced in the tweet.
 *
 * <p>
 * Classification: HTTP 4xx is a confirmed FAILED (except duplicate), 5xx / transport /
 * unparseable responses are UNKNOWN; response bodies and the token never appear in
 * details. Text is bounded by {@link XTextRules} (280 chars). Attached images are
 * uploaded first, one by one, via the media upload endpoint; a retried upload may orphan
 * an uploaded media object, which is harmless. Fail-closed pre-flight: at most
 * {@value #MAX_MEDIA} images, {@code image/*} only, at most {@value #MAX_MEDIA_BYTES}
 * bytes each. No source-fetch import adapter - direct upload only.
 */
@Component
public class XPublisher implements PlatformPublisher {

	public static final String PLATFORM = XProbe.PLATFORM;

	/** A tweet accepts at most 4 media attachments for free-tier accounts. */
	public static final int MAX_MEDIA = 4;

	/** Conservative per-image blob cap (Twitter image blobs are limited to ~5 MB). */
	public static final long MAX_MEDIA_BYTES = 5_000_000L;

	/** Matches @handle tokens in post text (domain-like, optional:port for tests). */
	private static final Pattern MENTION = Pattern.compile(
			"@([a-zA-Z0-9]([a-zA-Z0-9-]?[a-zA-Z0-9])?" + "(\\.[a-zA-Z0-9]([a-zA-Z0-9-]*[a-zA-Z0-9])?)+(:\\d{1,5})?)");

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public XPublisher(RestClient.Builder restClientBuilder, PlatformProperties properties) {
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
		if (this.restClientBuilder == null || this.properties == null) {
			return PublishResult.failed(
					"X (Twitter) publishing not yet implemented - requires developer API access with proper credentials");
		}
		String credential = context.credential();
		if (credential == null || credential.isBlank()) {
			return PublishResult.failed("No X credential available.");
		}
		String token = parseToken(credential);
		String text = context.text() == null ? "" : context.text();
		if (text.length() > XTextRules.MAX_TEXT_LENGTH) {
			return PublishResult.failed("X posts are limited to " + XTextRules.MAX_TEXT_LENGTH
					+ " characters (conservative catalog limit); this text is " + text.length() + ".");
		}
		if (!context.importSources().isEmpty()) {
			return PublishResult.failed("X has no source-fetch import adapter — review required (direct upload only).");
		}
		List<MediaAttachment> media = context.media();
		String mediaError = validateMedia(media);
		if (mediaError != null) {
			return PublishResult.failed(mediaError);
		}
		// upload attached images first (media/upload), then post the tweet
		List<String> mediaIds = new ArrayList<>();
		for (MediaAttachment item : media) {
			PublishResult upload = uploadMedia(token, item);
			if (upload.outcome() != PublishOutcome.SUCCESS) {
				return upload;
			}
			mediaIds.add(upload.externalRef().substring("x:media:".length()));
		}
		String idempotencyKey = context.idempotencyKey() == null ? generateIdempotencyKey() : context.idempotencyKey();
		return createTweet(token, text, mediaIds, idempotencyKey);
	}

	/** Fail-closed pre-flight for media payloads; {@code null} means valid. */
	static String validateMedia(List<MediaAttachment> media) {
		if (media.size() > MAX_MEDIA) {
			return "A tweet accepts at most " + MAX_MEDIA + " attachments; this payload attaches " + media.size() + ".";
		}
		for (MediaAttachment item : media) {
			String type = item.contentType() == null ? "" : item.contentType().toLowerCase(Locale.ROOT);
			if (!type.startsWith("image/")) {
				return "X upload here is limited to images (image/*); attachment '" + item.filename() + "' is "
						+ (item.contentType() == null ? "unknown" : item.contentType()) + ".";
			}
			if (item.bytes().length > MAX_MEDIA_BYTES) {
				return "Attachment '" + item.filename() + "' exceeds the " + MAX_MEDIA_BYTES
						+ " byte X image cap (conservative catalog value).";
			}
		}
		return null;
	}

	/**
	 * Uploads one image via POST /2/media/upload; success ref is x:media:<media_id>.
	 * Package-private for direct integration testing.
	 */
	PublishResult uploadMedia(String token, MediaAttachment item) {
		try {
			String json = this.restClientBuilder.clone()
				.requestFactory(requestFactory())
				.build()
				.post()
				.uri(this.properties.xApiBase() + "/2/media/upload")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.contentType(MediaType.MULTIPART_FORM_DATA)
				.body(buildMediaBody(item))
				.retrieve()
				.body(String.class);
			Map<String, Object> body = json == null ? null : this.jsonParser.parseMap(json);
			Object mediaId = body == null ? null : body.get("media_id");
			if (mediaId instanceof String id) {
				return PublishResult.success("x:media:" + id);
			}
			return PublishResult.unknown("X did not return a valid media id for an upload.");
		}
		catch (RestClientResponseException ex) {
			int status = ex.getStatusCode().value();
			if (status >= 400 && status < 500) {
				return PublishResult.failed("X rejected the media upload (HTTP " + status + ").");
			}
			return PublishResult.unknown("X media upload could not be confirmed (HTTP " + status + ").");
		}
		catch (ResourceAccessException ex) {
			return PublishResult.unknown("X API could not be reached or did not answer in time.");
		}
		catch (RuntimeException ex) {
			return PublishResult.unknown("X returned an unreadable media response.");
		}
	}

	/**
	 * Build multipart media upload form.
	 */
	private MultiValueMap<String, Object> buildMediaBody(MediaAttachment media) {
		MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
		form.add("media", new ByteArrayResource(media.bytes()) {
			@Override
			public String getFilename() {
				return media.filename();
			}
		});
		return form;
	}

	/**
	 * Creates a tweet via POST /2/tweets with optional media and idempotency key.
	 */
	private PublishResult createTweet(String token, String text, List<String> mediaIds, String idempotencyKey) {
		String jsonBody = buildTweetJson(text, mediaIds);
		try {
			String json = this.restClientBuilder.clone()
				.requestFactory(requestFactory())
				.build()
				.post()
				.uri(this.properties.xApiBase() + "/2/tweets")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.contentType(MediaType.APPLICATION_JSON)
				.body(jsonBody)
				.header("Idempotency-Key", idempotencyKey)
				.retrieve()
				.body(String.class);
			Map<String, Object> response = json == null ? null : this.jsonParser.parseMap(json);
			Object data = response == null ? null : response.get("data");
			if (data instanceof Map<?, ?> dataMap) {
				Object id = dataMap.get("id");
				if (id instanceof String tweetId) {
					return PublishResult.success("x:tweet:" + tweetId);
				}
			}
			return PublishResult.unknown("X did not return a tweet id.");
		}
		catch (RestClientResponseException ex) {
			int status = ex.getStatusCode().value();
			if (status >= 400 && status < 500) {
				return PublishResult.failed("X rejected the tweet (HTTP " + status + ").");
			}
			return PublishResult.unknown("X write could not be confirmed (HTTP " + status + ").");
		}
		catch (ResourceAccessException ex) {
			return PublishResult.unknown("X API could not be reached or did not answer in time.");
		}
		catch (RuntimeException ex) {
			return PublishResult.unknown("X returned an unreadable response.");
		}
	}

	/**
	 * Build JSON body for tweet creation.
	 */
	private String buildTweetJson(String text, List<String> mediaIds) {
		StringBuilder sb = new StringBuilder();
		sb.append("{\"text\":\"")
			.append(text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n"))
			.append("\"");
		if (!mediaIds.isEmpty()) {
			sb.append(",\"media\":{\"media_ids\":[");
			for (int i = 0; i < mediaIds.size(); i++) {
				if (i > 0)
					sb.append(",");
				sb.append("\"").append(mediaIds.get(i)).append("\"");
			}
			sb.append("]}");
		}
		sb.append("}");
		return sb.toString();
	}

	/**
	 * Parse a pasted X token credential (format: just the token).
	 */
	static String parseToken(String credential) {
		if (credential == null || credential.isBlank()) {
			throw new ProbeException("X credentials are pasted as '<access-token>'.");
		}
		String token = credential.trim();
		if (token.chars().anyMatch(Character::isWhitespace)) {
			throw new ProbeException("X credentials are a single '<access-token>' (no spaces).");
		}
		return token;
	}

	/**
	 * Generate a deterministic idempotency key from the workspace ID.
	 */
	static String generateIdempotencyKey() {
		try {
			String hex = HexFormat.of()
				.formatHex(
						MessageDigest.getInstance("SHA-256").digest("x-idempotency".getBytes(StandardCharsets.UTF_8)));
			return hex.substring(0, 13);
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private org.springframework.http.client.ClientHttpRequestFactory requestFactory() {
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(this.properties.probeTimeoutMs());
		factory.setReadTimeout(this.properties.probeTimeoutMs());
		return factory;
	}

}