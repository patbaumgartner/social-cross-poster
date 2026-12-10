package com.patbaumgartner.socialcrossposter.platform;

import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * Bluesky verification gate (UC-02 fourth slice, ADR-001/ADR-006): validates a pasted
 * {@code <handle> <app-password>} pair through documented, read-only AT Protocol calls
 * and returns the stable DID as the provider principal — well-known DID resolution → DID
 * document → PDS {@code app.bsky.actor.getProfile} with the app password as Bearer (no
 * post is ever created). All host validation (incl. the DID-doc-controlled PDS endpoint)
 * lives in the shared {@link BlueskyAtproto} (arc42 section 8); the app password travels
 * only in the Authorization header of the one getProfile call, is never logged or
 * returned, and all failures are sanitized (ADR-007). The bean is stateless
 * (PlatformProbe contract). Publishing is wired separately ({@link BlueskyPublisher},
 * UC-05 Bluesky slice).
 */
@Component
public class BlueskyProbe implements PlatformProbe {

	public static final String PLATFORM = "bluesky";

	private final BlueskyAtproto atproto;

	public BlueskyProbe(BlueskyAtproto atproto) {
		this.atproto = atproto;
	}

	@Override
	public String platform() {
		return PLATFORM;
	}

	@Override
	public Set<String> supportedModes() {
		return Set.of("pasted");
	}

	@Override
	public ProbeResult probe(String mode, String credential) {
		if (!"pasted".equals(mode)) {
			throw new ProbeException("Bluesky credentials are pasted as '<handle> <app-password>'.");
		}
		if (credential == null || credential.isBlank()) {
			throw new ProbeException("Bluesky credentials are pasted as '<handle> <app-password>'.");
		}
		String[] parts = credential.trim().split("\\s+");
		if (parts.length != 2) {
			throw new ProbeException(
					"Bluesky credentials must be '<handle> <app-password>' (exactly two parts, space-separated).");
		}
		String hostPart = this.atproto.validateHandle(parts[0]);
		String appPassword = parts[1];
		BlueskyAtproto.Pds pds = this.atproto.resolvePds(hostPart);
		Map<String, Object> profile = this.atproto.getJson(
				pds.pdsBaseUrl() + "/xrpc/app.bsky.actor.getProfile?actor=" + hostPart, appPassword,
				"profile verification");
		Object profileDid = profile.get("did");
		Object profileHandle = profile.get("handle");
		if (!(profileDid instanceof String did) || !did.equals(pds.did())) {
			throw new ProbeException("Bluesky profile DID does not match the resolved DID — credential rejected.");
		}
		String handle = profileHandle instanceof String h && !h.isBlank() ? h : hostPart;
		return new ProbeResult(pds.did(), handle + " (" + pds.did() + ")");
	}

}
