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
 * {@link BlueskyTextRules} (300 chars, conservative). Media is fail-closed: no direct
 * upload or source-fetch import yet (UC-13 continuation), so media-carrying payloads are
 * rejected before any remote write.
 */
@Component
public class BlueskyPublisher implements PlatformPublisher {

	public static final String PLATFORM = BlueskyProbe.PLATFORM;

	private static final String COLLECTION = "app.bsky.feed.post";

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
		if (!context.media().isEmpty()) {
			return PublishResult.failed(
					"Bluesky has no wired media upload yet — review required (text-only for now, UC-13 fails closed).");
		}
		if (!context.importSources().isEmpty()) {
			return PublishResult.failed("Bluesky has no source-fetch import adapter — review required.");
		}

		String rkey = rkeyOf(context.idempotencyKey());
		Map<String, Object> record = new LinkedHashMap<>();
		record.put("$type", COLLECTION);
		record.put("text", text);
		record.put("createdAt", Instant.now().toString());
		List<Object> facets = facetsOf(text);
		if (!facets.isEmpty()) {
			record.put("facets", facets);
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
	 * {@code @handle} span. Unresolvable handles stay plain text.
	 */
	private List<Object> facetsOf(String text) {
		List<Object> facets = new ArrayList<>();
		Matcher m = MENTION.matcher(text);
		while (m.find()) {
			String handle = m.group(1);
			String did;
			try {
				did = this.atproto.resolveDid(handle);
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
