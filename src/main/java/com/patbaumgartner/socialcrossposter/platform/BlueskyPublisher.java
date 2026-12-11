package com.patbaumgartner.socialcrossposter.platform;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Locale;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/**
 * Bluesky publisher (UC-05 continuation of the UC-02 fourth slice, ADR-001, ADR-015;
 * docs/platforms/README.md). Posts the approved payload as an {@code app.bsky.feed.post}
 * record via {@code POST <pds>/xrpc/com.atproto.repo.createRecord} on the actor's own PDS
 * (resolved from the pasted {@code <handle> <app-password>} credential through the shared
 * {@link BlueskyAtproto}, every host SSRF-validated, arc42 section 8). The app password
 * travels only in the Authorization header; it is never logged or included in error
 * details (ADR-007).
 *
 * <p>
 * Idempotency (ADR-015): the record key is derived deterministically from the
 * workspace-scoped idempotency key, so a retried UNKNOWN write hits the same rkey — the
 * PDS rejects a duplicate with HTTP 400 "already exists", which is classified as SUCCESS
 * with the existing {@code at://} URI. {@code @handle} tokens in the text become
 * {@code app.bsky.richtext.facet#mention} facets with the DID resolved per handle (a
 * handle that fails to resolve stays plain text — readable, never a fabricated link).
 *
 * <p>
 * Classification: HTTP 4xx is a confirmed FAILED (except the duplicate-rkey case), 5xx /
 * transport / unparseable responses are UNKNOWN (the write may have happened); response
 * bodies and the password never appear in details. Text is bounded by
 * {@link BlueskyTextRules} (300 chars, conservative). Attached images are uploaded first,
 * one by one, via {@code POST <pds>/xrpc/com.atproto.repo.uploadBlob} (raw bytes with the
 * attachment content type — the private, metadata-stripped derivative, never a public
 * URL, ADR-008) and embedded as an {@code app.bsky.embed.images} block with the local alt
 * text; a retried upload may orphan a blob, which is harmless, while the post itself
 * still dedupes via the deterministic rkey. Fail-closed pre-flight (UC-13): at most
 * {@value #MAX_MEDIA} images, {@code image/*} only, at most {@value #MAX_MEDIA_BYTES}
 * bytes each (conservative catalog value). No source-fetch import adapter, so
 * import-grant payloads are still rejected before any remote write.
 */
@Component
public class BlueskyPublisher implements PlatformPublisher {

	public static final String PLATFORM = BlueskyProbe.PLATFORM;

	private static final String COLLECTION = "app.bsky.feed.post";

	/** A Bluesky post embeds at most 4 images. */
	public static final int MAX_MEDIA = 4;

	/** Conservative per-image blob cap (Bluesky image blobs are limited to ~1 MB). */
	public static final long MAX_MEDIA_BYTES = 1_000_000L;

	/** Matches @handle tokens in post text (domain-like, optional :port for tests). */
	private static final Pattern MENTION = Pattern.compile(
			"@([a-zA-Z0-9]([a-zA-Z0-9-]*[a-zA-Z0-9])?" + "(\\.[a-zA-Z0-9]([a-zA-Z0-9-]*[a-zA-Z0-9])?)+(:\\d{1,5})?)");

	private final BlueskyAtproto atproto;

	public BlueskyPublisher(BlueskyAtproto atproto) {
		this.atproto = atproto;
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
		String credential = context.credential();
		if (credential == null || credential.isBlank()) {
			return PublishResult.failed("No Bluesky credential available.");
		}
		String[] parts = credential.trim().split("\\s+");
		if (parts.length != 2) {
			return PublishResult.failed("Bluesky credentials must be '<handle> <app-password>'.");
		}
		final BlueskyAtproto.Pds pds;
		final String appPassword;
		try {
			String hostPart = this.atproto.validateHandle(parts[0]);
			pds = this.atproto.resolvePds(hostPart);
			appPassword = parts[1];
		}
		catch (ProbeException ex) {
			return PublishResult.failed(ex.getMessage());
		}
		String text = context.text() == null ? "" : context.text();
		if (text.length() > BlueskyTextRules.MAX_TEXT_LENGTH) {
			return PublishResult.failed("Bluesky posts are limited to " + BlueskyTextRules.MAX_TEXT_LENGTH
					+ " characters (conservative catalog limit); this text is " + text.length() + ".");
		}
		if (!context.importSources().isEmpty()) {
			return PublishResult.failed("Bluesky has no source-fetch import adapter — review required.");
		}
		List<MediaAttachment> media = context.media();
		String mediaError = validateMedia(media);
		if (mediaError != null) {
			return PublishResult.failed(mediaError);
		}
		// UC-13: upload attached images first (uploadBlob), then embed the returned blobs
		List<Map<String, Object>> blobs = new ArrayList<>();
		for (MediaAttachment item : media) {
			PublishResult upload = uploadBlob(pds, appPassword, item);
			if (upload.outcome() != PublishOutcome.SUCCESS) {
				return upload;
			}
			Map<String, Object> blob = this.atproto.parseJson(upload.externalRef());
			if (blob == null) {
				return PublishResult.unknown("Bluesky did not return a blob reference for an upload.");
			}
			blobs.add(blob);
		}

		String rkey = rkeyOf(context.idempotencyKey());
		Map<String, Object> record = new LinkedHashMap<>();
		record.put("$type", COLLECTION);
		record.put("text", text);
		record.put("createdAt", Instant.now().toString());
		List<Object> facets = facetsOf(this.atproto, text);
		if (!facets.isEmpty()) {
			record.put("facets", facets);
		}
		if (!blobs.isEmpty()) {
			List<Object> images = new ArrayList<>();
			for (int i = 0; i < media.size(); i++) {
				MediaAttachment item = media.get(i);
				Map<String, Object> image = new LinkedHashMap<>();
				image.put("alt", item.altText() == null ? "" : item.altText());
				image.put("image", blobs.get(i));
				images.add(image);
			}
			Map<String, Object> embed = new LinkedHashMap<>();
			embed.put("$type", "app.bsky.embed.images");
			embed.put("images", images);
			record.put("embed", embed);
		}
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("repo", pds.did());
		body.put("collection", COLLECTION);
		body.put("rkey", rkey);
		body.put("record", record);

		BlueskyAtproto.RawResponse response;
		try {
			response = this.atproto.postJson(pds.pdsBaseUrl() + "/xrpc/com.atproto.repo.createRecord", appPassword,
					this.atproto.toJson(body));
		}
		catch (ProbeException ex) {
			return PublishResult.unknown(ex.getMessage());
		}
		if (response.status() == 200) {
			Map<String, Object> json = this.atproto.parseJson(response.body());
			Object uri = json == null ? null : json.get("uri");
			if (uri instanceof String atUri && !atUri.isBlank()) {
				return PublishResult.success(atUri);
			}
			return PublishResult.success("at://" + pds.did() + "/" + COLLECTION + "/" + rkey);
		}
		if (response.status() >= 400 && response.status() < 500) {
			// duplicate rkey on a retried write: the record already exists → deduped
			// SUCCESS
			if (isDuplicateRkey(response)) {
				return PublishResult.success("at://" + pds.did() + "/" + COLLECTION + "/" + rkey);
			}
			return PublishResult.failed("Bluesky PDS rejected the post (HTTP " + response.status() + ").");
		}
		return PublishResult.unknown("Bluesky write could not be confirmed (HTTP " + response.status() + ").");
	}

	/** Fail-closed pre-flight for media payloads (UC-13); {@code null} means valid. */
	private static String validateMedia(List<MediaAttachment> media) {
		if (media.size() > MAX_MEDIA) {
			return "A Bluesky post embeds at most " + MAX_MEDIA + " images; this payload attaches " + media.size()
					+ ".";
		}
		for (MediaAttachment item : media) {
			String type = item.contentType() == null ? "" : item.contentType().toLowerCase(Locale.ROOT);
			if (!type.startsWith("image/")) {
				return "Bluesky upload here is limited to images (image/*); attachment '" + item.filename() + "' is "
						+ (item.contentType() == null ? "unknown" : item.contentType()) + ".";
			}
			if (item.bytes().length > MAX_MEDIA_BYTES) {
				return "Attachment '" + item.filename() + "' exceeds the " + MAX_MEDIA_BYTES
						+ " byte Bluesky image cap (conservative catalog value).";
			}
		}
		return null;
	}

	/**
	 * Uploads one image via {@code POST <pds>/xrpc/com.atproto.repo.uploadBlob} (raw
	 * bytes, attachment content type, Bearer app password — the only place the password
	 * is used for the upload). On success the external ref carries the returned
	 * {@code blob} object as JSON, which the caller embeds; 4xx = FAILED, 5xx/transport =
	 * UNKNOWN (the blob may have been stored — an orphaned blob is harmless). Details
	 * stay sanitized (ADR-007).
	 */
	private PublishResult uploadBlob(BlueskyAtproto.Pds pds, String appPassword, MediaAttachment item) {
		BlueskyAtproto.RawResponse response;
		try {
			response = this.atproto.postBinary(pds.pdsBaseUrl() + "/xrpc/com.atproto.repo.uploadBlob", appPassword,
					item.contentType() == null ? "application/octet-stream" : item.contentType(), item.bytes());
		}
		catch (ProbeException ex) {
			return PublishResult.unknown(ex.getMessage());
		}
		if (response.status() == 200) {
			Map<String, Object> json = this.atproto.parseJson(response.body());
			Object blob = json == null ? null : json.get("blob");
			if (blob instanceof Map<?, ?> blobMap) {
				return PublishResult.success(this.atproto.toJson(blobMap));
			}
			return PublishResult.unknown("Bluesky did not return a blob reference for an upload.");
		}
		if (response.status() >= 400 && response.status() < 500) {
			return PublishResult.failed("Bluesky PDS rejected the image upload (HTTP " + response.status() + ").");
		}
		return PublishResult.unknown("Bluesky image upload could not be confirmed (HTTP " + response.status() + ").");
	}

	/**
	 * A retried write with the same deterministic rkey is recognized via the PDS 400
	 * body.
	 */
	private boolean isDuplicateRkey(BlueskyAtproto.RawResponse response) {
		if (response.status() != 400 || response.body() == null) {
			return false;
		}
		// classified internally only — the body is never included in result details
		// (ADR-007)
		return response.body().toLowerCase(Locale.ROOT).contains("already exists");
	}

	/**
	 * Deterministic record key from the workspace-scoped idempotency key: first 13 hex
	 * chars of the SHA-256 (valid rkey characters), so a replayed write dedupes
	 * provider-side (ADR-015).
	 */
	static String rkeyOf(String idempotencyKey) {
		try {
			String hex = HexFormat.of()
				.formatHex(MessageDigest.getInstance("SHA-256")
					.digest((idempotencyKey == null ? "" : idempotencyKey).getBytes(StandardCharsets.UTF_8)));
			return hex.substring(0, 13);
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

	/**
	 * Builds mention facets for {@code @handle} tokens: each resolvable handle becomes an
	 * {@code app.bsky.richtext.facet#mention} feature with byte offsets (UTF-8) over the
	 * {@code @handle} span. Unresolvable handles stay plain text. Shared with
	 * {@link BlueskyRemoteActor} so an edited post keeps the same mention rendering as
	 * the original publish.
	 */
	static List<Object> facetsOf(BlueskyAtproto atproto, String text) {
		List<Object> facets = new ArrayList<>();
		Matcher m = MENTION.matcher(text);
		while (m.find()) {
			String handle = m.group(1);
			String did;
			try {
				did = atproto.resolveDid(handle);
			}
			catch (ProbeException ex) {
				continue; // plain text, never a fabricated link
			}
			int byteStart = text.substring(0, m.start()).getBytes(StandardCharsets.UTF_8).length;
			int byteEnd = text.substring(0, m.end()).getBytes(StandardCharsets.UTF_8).length;
			Map<String, Object> index = new LinkedHashMap<>();
			index.put("byteStart", byteStart);
			index.put("byteEnd", byteEnd);
			Map<String, Object> feature = new LinkedHashMap<>();
			feature.put("$type", "app.bsky.richtext.facet#mention");
			feature.put("did", did);
			Map<String, Object> facet = new LinkedHashMap<>();
			facet.put("index", index);
			facet.put("features", List.of(feature));
			facets.add(facet);
		}
		return facets;
	}

}
