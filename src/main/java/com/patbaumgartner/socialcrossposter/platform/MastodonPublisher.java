package com.patbaumgartner.socialcrossposter.platform;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.boot.json.JsonParser;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * Mastodon publisher (UC-05 continuation of the UC-02 second slice, UC-13 Mastodon media
 * slice, ADR-001, ADR-008, ADR-015; docs/platforms/README.md). Posts the approved payload
 * as a status via {@code POST /api/v1/statuses} (form-urlencoded {@code status} plus
 * repeated {@code media_ids[]} when images are attached) on the destination's instance,
 * with the access token solely in the Authorization header and the workspace-scoped
 * idempotency key in Mastodon's {@code Idempotency-Key} header, so a retried UNKNOWN
 * write is deduplicated provider-side. Attached images are uploaded first, one by one,
 * via {@code POST /api/v2/media} (multipart {@code file} part carrying the private source
 * bytes — never a public URL, ADR-008 — plus the local alt text as {@code description});
 * a retried upload may orphan an uploaded media object, which is harmless, while the
 * status write itself stays idempotent. The instance host and token are parsed from the
 * stored pasted credential and re-validated with the shared SSRF host rules (arc42 §8) on
 * every call. HTTP 4xx is a confirmed FAILED, 5xx/transport/unparseable responses are
 * UNKNOWN (the write may have happened); response bodies and the token never appear in
 * details (ADR-007). Fail-closed pre-flight (UC-13): at most {@value #MAX_MEDIA} images
 * (Mastodon status limit), {@code image/*} content types only, at most
 * {@value #MAX_MEDIA_BYTES} bytes each (conservative catalog value; the private library
 * is capped lower by default) — and no source-fetch import (no grant support). Text is
 * bounded by {@link MastodonTextRules} (500 chars, conservative catalog value).
 */
@Component
public class MastodonPublisher implements PlatformPublisher {

	public static final String PLATFORM = MastodonProbe.PLATFORM;

	/** A Mastodon status accepts at most 4 media attachments. */
	public static final int MAX_MEDIA = 4;

	/** Conservative per-image cap (catalog value; the library default is lower). */
	public static final long MAX_MEDIA_BYTES = 16L * 1024 * 1024;

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public MastodonPublisher(RestClient.Builder restClientBuilder, PlatformProperties properties) {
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
		MastodonCredentials.Parsed parsed;
		try {
			parsed = MastodonCredentials.parse(context.credential(), this.properties.allowedInternalHosts());
		}
		catch (ProbeException ex) {
			return PublishResult.failed(ex.getMessage());
		}
		String text = context.text() == null ? "" : context.text();
		if (text.length() > MastodonTextRules.MAX_TEXT_LENGTH) {
			return PublishResult.failed("Mastodon statuses are limited to " + MastodonTextRules.MAX_TEXT_LENGTH
					+ " characters (conservative catalog limit); this text is " + text.length() + ".");
		}
		if (!context.importSources().isEmpty()) {
			return PublishResult
				.failed("Mastodon has no source-fetch import adapter — review required (direct upload only).");
		}
		List<MediaAttachment> media = context.media();
		String mediaError = validateMedia(media);
		if (mediaError != null) {
			return PublishResult.failed(mediaError);
		}
		// UC-13: upload attached images first (POST /api/v2/media), then reference them
		List<String> mediaIds = new ArrayList<>();
		for (MediaAttachment item : media) {
			PublishResult upload = uploadMedia(parsed, item);
			if (upload.outcome() != PublishOutcome.SUCCESS) {
				return upload;
			}
			mediaIds.add(upload.externalRef().substring("mastodon:media:".length()));
		}
		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("status", text);
		for (String mediaId : mediaIds) {
			form.add("media_ids[]", mediaId);
		}
		try {
			String json = this.restClientBuilder.clone()
				.requestFactory(requestFactory())
				.build()
				.post()
				.uri(parsed.baseUrl() + "/api/v1/statuses")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + parsed.token())
				.header("Idempotency-Key", context.idempotencyKey() == null ? "" : context.idempotencyKey())
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(form)
				.retrieve()
				.body(String.class);
			Map<String, Object> body = json == null ? null : this.jsonParser.parseMap(json);
			Object id = body == null ? null : body.get("id");
			if (id == null) {
				return PublishResult.unknown("Mastodon did not return a status id.");
			}
			return PublishResult.success("mastodon:status:" + id);
		}
		catch (RestClientResponseException ex) {
			// sanitized: never the body, never the token (ADR-007)
			int status = ex.getStatusCode().value();
			if (status >= 400 && status < 500) {
				return PublishResult.failed("Mastodon instance rejected the status (HTTP " + status + ").");
			}
			return PublishResult.unknown("Mastodon write could not be confirmed (HTTP " + status + ").");
		}
		catch (ResourceAccessException ex) {
			return PublishResult.unknown("Mastodon instance could not be reached or did not answer in time.");
		}
		catch (RuntimeException ex) {
			return PublishResult.unknown("Mastodon instance returned an unreadable response.");
		}
	}

	/** Fail-closed pre-flight for media payloads (UC-13); {@code null} means valid. */
	private static String validateMedia(List<MediaAttachment> media) {
		if (media.size() > MAX_MEDIA) {
			return "A Mastodon status accepts at most " + MAX_MEDIA + " attachments; this payload attaches "
					+ media.size() + ".";
		}
		for (MediaAttachment item : media) {
			String type = item.contentType() == null ? "" : item.contentType().toLowerCase();
			if (!type.startsWith("image/")) {
				return "Mastodon upload here is limited to images (image/*); attachment '" + item.filename() + "' is "
						+ (item.contentType() == null ? "unknown" : item.contentType()) + ".";
			}
			if (item.bytes().length > MAX_MEDIA_BYTES) {
				return "Attachment '" + item.filename() + "' exceeds the " + MAX_MEDIA_BYTES
						+ " byte Mastodon media cap (conservative catalog value).";
			}
		}
		return null;
	}

	/**
	 * Uploads one image via {@code POST /api/v2/media}; success ref is
	 * {@code mastodon:media:<id>}.
	 */
	private PublishResult uploadMedia(MastodonCredentials.Parsed parsed, MediaAttachment item) {
		MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
		form.add("file", filePart("file", item));
		if (item.altText() != null && !item.altText().isBlank()) {
			form.add("description", item.altText());
		}
		try {
			String json = this.restClientBuilder.clone()
				.requestFactory(requestFactory())
				.build()
				.post()
				.uri(parsed.baseUrl() + "/api/v2/media")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + parsed.token())
				.contentType(MediaType.MULTIPART_FORM_DATA)
				.body(form)
				.retrieve()
				.body(String.class);
			Map<String, Object> body = json == null ? null : this.jsonParser.parseMap(json);
			Object id = body == null ? null : body.get("id");
			if (id == null) {
				return PublishResult.unknown("Mastodon did not return a media id for an upload.");
			}
			return PublishResult.success("mastodon:media:" + id);
		}
		catch (RestClientResponseException ex) {
			// sanitized: never the body, never the token (ADR-007)
			int status = ex.getStatusCode().value();
			if (status >= 400 && status < 500) {
				return PublishResult.failed("Mastodon instance rejected the media upload (HTTP " + status + ").");
			}
			return PublishResult.unknown("Mastodon media upload could not be confirmed (HTTP " + status + ").");
		}
		catch (ResourceAccessException ex) {
			return PublishResult.unknown("Mastodon instance could not be reached or did not answer in time.");
		}
		catch (RuntimeException ex) {
			return PublishResult.unknown("Mastodon instance returned an unreadable media response.");
		}
	}

	private static HttpEntity<ByteArrayResource> filePart(String partName, MediaAttachment media) {
		ByteArrayResource resource = new ByteArrayResource(media.bytes()) {
			@Override
			public String getFilename() {
				return media.filename();
			}
		};
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.parseMediaType(media.contentType()));
		headers.setContentDispositionFormData(partName, media.filename());
		return new HttpEntity<>(resource, headers);
	}

	private org.springframework.http.client.ClientHttpRequestFactory requestFactory() {
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(this.properties.probeTimeoutMs());
		factory.setReadTimeout(this.properties.probeTimeoutMs());
		return factory;
	}

}
