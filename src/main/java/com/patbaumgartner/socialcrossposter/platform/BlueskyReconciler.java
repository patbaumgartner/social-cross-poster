package com.patbaumgartner.socialcrossposter.platform;

import org.springframework.stereotype.Component;

/**
 * Bluesky reconciler (UC-07 Bluesky slice, ADR-001, ADR-015). The publisher derives the
 * record key deterministically from the workspace-scoped idempotency key, so replaying
 * the exact frozen payload — text plus the approved images, re-uploaded via
 * {@code com.atproto.repo.uploadBlob} when attached (a re-upload may orphan a blob,
 * harmless) — through {@link BlueskyPublisher} with the SAME idempotency key hits the
 * same rkey: the PDS answers the duplicate {@code createRecord} with HTTP 400 "already
 * exists", which the publisher classifies as deduplicated SUCCESS. Reconciliation is
 * therefore a provider-side idempotent replay, never a blind retry. SUCCESS (original 200
 * or duplicate-rkey 400) maps to CONFIRMED with the {@code at://} ref; any other
 * rejection, 5xx or transport failure maps to INCONCLUSIVE with the publisher's sanitized
 * detail (never the app password, never a provider body, ADR-007), so the delivery
 * becomes NEEDS_ATTENTION and is never blindly repeated. Every host is re-validated with
 * the shared SSRF host rules on each call (arc42 §8). The bean is stateless
 * (PlatformReconciler contract).
 */
@Component
public class BlueskyReconciler implements PlatformReconciler {

	public static final String PLATFORM = BlueskyProbe.PLATFORM;

	private final BlueskyPublisher publisher;

	public BlueskyReconciler(BlueskyPublisher publisher) {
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
					"Bluesky rejected the frozen-payload replay (the write can be neither confirmed nor safely "
							+ "repeated): " + replay.detail());
			case UNKNOWN ->
				ReconcileResult.inconclusive("Bluesky could not confirm the write on replay: " + replay.detail());
		};
	}

}
