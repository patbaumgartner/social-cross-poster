package com.patbaumgartner.socialcrossposter.platform;

import org.springframework.stereotype.Component;

/**
 * Mastodon reconciler (UC-07 Mastodon slice, ADR-001, ADR-015). Mastodon deduplicates
 * {@code POST /api/v1/statuses} by the {@code Idempotency-Key} header: a replay with the
 * same workspace-scoped key returns the originally created status (same id) instead of
 * writing a duplicate. Reconciliation therefore re-issues the exact frozen payload — text
 * plus the approved images, re-uploaded via {@code /api/v2/media} when attached (a
 * re-upload may orphan a media object, harmless) — through {@link MastodonPublisher} with
 * the same idempotency key. This is never a blind retry: the provider guarantees
 * at-most-once semantics for the key. A confirmed write (HTTP 200 with a status id, the
 * original or the replay) maps to CONFIRMED with {@code mastodon:status:<id>}; any
 * rejection, 5xx or transport failure maps to INCONCLUSIVE with the publisher's sanitized
 * detail (never the token, never a provider body, ADR-007), so the delivery becomes
 * NEEDS_ATTENTION and is never blindly repeated. The instance host is re-validated with
 * the shared SSRF host rules on every call (arc42 §8). The bean is stateless
 * (PlatformReconciler contract).
 */
@Component
public class MastodonReconciler implements PlatformReconciler {

	public static final String PLATFORM = MastodonProbe.PLATFORM;

	private final MastodonPublisher publisher;

	public MastodonReconciler(MastodonPublisher publisher) {
		this.publisher = publisher;
	}

	@Override
	public String platform() {
		return PLATFORM;
	}

	@Override
	public ReconcileResult reconcile(ReconcileContext context) {
		PublishResult replay = this.publisher.publish(new PublishContext(context.credential(), context.targetId(),
				context.text(), context.idempotencyKey(), context.media()));
		return switch (replay.outcome()) {
			case SUCCESS -> ReconcileResult.confirmed(replay.externalRef());
			case FAILED -> ReconcileResult.inconclusive(
					"Mastodon rejected the frozen-payload replay (the write can be neither confirmed nor safely "
							+ "repeated): " + replay.detail());
			case UNKNOWN ->
				ReconcileResult.inconclusive("Mastodon could not confirm the write on replay: " + replay.detail());
		};
	}

}
