package com.patbaumgartner.socialcrossposter.platform;

import java.util.List;

/**
 * Explicit execution context for one provider write: the decrypted credential, the
 * destination's provider resource id (e.g. telegram chat id), the approved payload text
 * the workspace-scoped idempotency key, — second slice — the approved attached images
 * resolved from the private library for direct upload, and — fourth slice — the approved
 * images as short-lived revocable signed import URLs for source-fetch platforms (exactly
 * one of the two lists is non-empty, per platform capability). Implementations must be
 * stateless — no workspace, token or session state in the bean; grant URLs are bearer
 * capabilities and must never be logged.
 */
public record PublishContext(String credential, String targetId, String text, String idempotencyKey,
		List<MediaAttachment> media, List<ImportSource> importSources) {

	public PublishContext {
		media = media == null ? List.of() : List.copyOf(media);
		importSources = importSources == null ? List.of() : List.copyOf(importSources);
	}

	/**
	 * Text-only payload; media-carrying payloads use the 5-arg constructor ( direct
	 * upload) or the 6-arg constructor.
	 */
	public PublishContext(String credential, String targetId, String text, String idempotencyKey) {
		this(credential, targetId, text, idempotencyKey, List.of(), List.of());
	}

	/** Direct-upload media payload. */
	public PublishContext(String credential, String targetId, String text, String idempotencyKey,
			List<MediaAttachment> media) {
		this(credential, targetId, text, idempotencyKey, media, List.of());
	}

}
