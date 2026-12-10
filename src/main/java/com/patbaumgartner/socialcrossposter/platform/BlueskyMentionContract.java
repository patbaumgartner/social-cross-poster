package com.patbaumgartner.socialcrossposter.platform;

import org.springframework.stereotype.Component;

/**
 * Bluesky mention contract (ADR-003 point 6, UC-05 Bluesky slice): a contact identity
 * that is a Bluesky handle yields a NATIVE mention rendered as {@code @handle}; the
 * publisher resolves the handle to its DID at publish time and embeds an
 * {@code app.bsky.richtext.facet#mention} facet, so the mention really links and
 * notifies. The contract never invents an identifier — any other identity kind falls back
 * to the display name with an explanatory note.
 */
@Component
public class BlueskyMentionContract implements MentionContract {

	@Override
	public String platform() {
		return BlueskyProbe.PLATFORM;
	}

	@Override
	public MentionResolution resolve(MentionCandidate candidate, String displayName) {
		String kind = candidate.identityKind() == null ? "none" : candidate.identityKind();
		String handle = candidate.handle() == null ? "" : candidate.handle().trim();
		String withoutAt = handle.startsWith("@") ? handle.substring(1) : handle;
		if (("none".equals(kind) || "handle".equals(kind)) && BlueskyAtproto.HANDLE.matcher(withoutAt).matches()) {
			return new MentionResolution(MentionStatus.NATIVE, "@" + withoutAt,
					"Bluesky links @handle mentions via a DID facet resolved at publish time.");
		}
		return MentionResolution.fallback(displayName,
				"This identity is not a Bluesky handle, so no native mention is possible; the preview shows "
						+ "the display name only and no notification is claimed (ADR-003).");
	}

}
