package com.patbaumgartner.socialcrossposter.platform;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * Bluesky remote actor (UC-08 second slice, ADR-001, ADR-015; docs/platforms/README.md):
 * verified edit/delete of an already published post record on the actor's own PDS,
 * resolved from the stored pasted {@code <handle> <app-password>} credential through the
 * shared {@link BlueskyAtproto} helper (every host SSRF-validated, arc42 §8). The remote
 * post is addressed by the delivery's confirmed external ref
 * ({@code at://<did>/app.bsky.feed.post/<rkey>}); EDIT replaces the whole record via
 * {@code com.atproto.repo.putRecord} with the same rkey — the replacement text gets the
 * same mention facets as a fresh publish ({@link BlueskyPublisher#facetsOf}) — and DELETE
 * removes it via {@code com.atproto.repo.deleteRecord}. The app password travels only in
 * the Authorization header of the write and never in logs or details (ADR-007). HTTP 4xx
 * is a confirmed FAILED, 5xx / transport is UNKNOWN (the write may have happened —
 * reconcile, never a blind repeat or a replacement create-post). The bean is stateless
 * (PlatformRemoteActor contract).
 */
@Component
public class BlueskyRemoteActor implements PlatformRemoteActor {

	public static final String PLATFORM = BlueskyProbe.PLATFORM;

	private static final String COLLECTION = "app.bsky.feed.post";

	private final BlueskyAtproto atproto;

	public BlueskyRemoteActor(BlueskyAtproto atproto) {
		this.atproto = atproto;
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
		String credential = context.credential();
		if (credential == null || credential.isBlank()) {
			return PublishResult.failed("No Bluesky credential available.");
		}
		String[] parts = credential.trim().split("\\s+");
		if (parts.length != 2) {
			return PublishResult.failed("Bluesky credentials must be '<handle> <app-password>'.");
		}
		String[] ref = parseAtRef(context.externalRef());
		if (ref == null) {
			return PublishResult.failed("The confirmed external reference is not a usable at:// post uri.");
		}
		boolean edit = ACTION_EDIT.equals(context.action());
		if (!edit && !ACTION_DELETE.equals(context.action())) {
			return PublishResult.failed("Unsupported remote action for bluesky.");
		}
		if (edit && (context.text() == null || context.text().isBlank())) {
			return PublishResult.failed("The replacement text must not be empty.");
		}
		final BlueskyAtproto.Pds pds;
		final String appPassword = parts[1];
		try {
			String hostPart = this.atproto.validateHandle(parts[0]);
			pds = this.atproto.resolvePds(hostPart);
		}
		catch (ProbeException ex) {
			return PublishResult.failed(ex.getMessage());
		}
		if (!pds.did().equals(ref[0])) {
			return PublishResult.failed("The confirmed external reference belongs to a different Bluesky account.");
		}
		String endpoint = edit ? "com.atproto.repo.putRecord" : "com.atproto.repo.deleteRecord";
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("repo", pds.did());
		body.put("collection", COLLECTION);
		body.put("rkey", ref[2]);
		if (edit) {
			String text = context.text();
			Map<String, Object> record = new LinkedHashMap<>();
			record.put("$type", COLLECTION);
			record.put("text", text);
			record.put("createdAt", Instant.now().toString());
			List<Object> facets = BlueskyPublisher.facetsOf(this.atproto, text);
			if (!facets.isEmpty()) {
				record.put("facets", facets);
			}
			body.put("record", record);
		}
		BlueskyAtproto.RawResponse response;
		try {
			response = this.atproto.postJson(pds.pdsBaseUrl() + "/xrpc/" + endpoint, appPassword,
					this.atproto.toJson(body));
		}
		catch (ProbeException ex) {
			return PublishResult.unknown(ex.getMessage());
		}
		String action = edit ? "edit" : "delete";
		if (response.status() == 200) {
			return PublishResult.success(context.externalRef());
		}
		if (response.status() >= 400 && response.status() < 500) {
			return PublishResult.failed("Bluesky PDS rejected the " + action + " (HTTP " + response.status() + ").");
		}
		return PublishResult.unknown("Bluesky " + action + " could not be confirmed (HTTP " + response.status() + ").");
	}

	/**
	 * Parses {@code at://<did>/app.bsky.feed.post/<rkey>} into {@code [did, collection,
	 * rkey]}; {@code null} when the ref is not a post uri of the expected collection.
	 */
	static String[] parseAtRef(String externalRef) {
		if (externalRef == null || !externalRef.startsWith("at://")) {
			return null;
		}
		String[] segments = externalRef.substring("at://".length()).split("/");
		if (segments.length != 3 || segments[0].isBlank() || !COLLECTION.equals(segments[1])
				|| !segments[2].matches("[A-Za-z0-9._~:-]+")) {
			return null;
		}
		return segments;
	}

}
