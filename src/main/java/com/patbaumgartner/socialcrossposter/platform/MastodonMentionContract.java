package com.patbaumgartner.socialcrossposter.platform;

import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/**
 * Mastodon mention contract (ADR-003 point 6, UC-05 Mastodon slice): Mastodon natively
 * resolves {@code @user@instance} mentions in status text, so a contact identity that is
 * a full {@code user@instance} handle (in the handle itself or as handle + host) is a
 * NATIVE mention rendered exactly as entered — the contract never invents an identifier.
 * Any other identity kind falls back to the display name with an explanatory note.
 */
@Component
public class MastodonMentionContract implements MentionContract {

	public static final String PLATFORM = "mastodon";

	/** Mastodon usernames: 1-30 chars, letters/digits/underscore (no leading @ here). */
	private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{1,30}");

	/** Instance host: hostname chars, optional port (no scheme, no path). */
	private static final Pattern HOST = Pattern.compile("[a-zA-Z0-9]([a-zA-Z0-9.-]*[a-zA-Z0-9])?(:\\d{1,5})?");

	@Override
	public String platform() {
		return PLATFORM;
	}

	@Override
	public MentionResolution resolve(MentionCandidate candidate, String displayName) {
		String kind = candidate.identityKind() == null ? "none" : candidate.identityKind();
		String handle = candidate.handle() == null ? "" : candidate.handle().trim();
		String host = candidate.host() == null ? "" : candidate.host().trim();
		boolean handleIdentity = "none".equals(kind) || "handle".equals(kind);
		String withoutAt = handle.startsWith("@") ? handle.substring(1) : handle;
		// full form: user@instance inside the handle
		int at = withoutAt.indexOf('@');
		if (handleIdentity && at > 0) {
			String user = withoutAt.substring(0, at);
			String instance = withoutAt.substring(at + 1);
			if (USERNAME.matcher(user).matches() && HOST.matcher(instance).matches()) {
				return new MentionResolution(MentionStatus.NATIVE, "@" + user + "@" + instance,
						"Mastodon resolves @user@instance natively in status text.");
			}
		}
		// split form: handle is the local user, host carries the instance
		if (handleIdentity && !handle.isEmpty() && !host.isEmpty() && USERNAME.matcher(withoutAt).matches()
				&& HOST.matcher(host).matches()) {
			return new MentionResolution(MentionStatus.NATIVE, "@" + withoutAt + "@" + host,
					"Mastodon resolves @user@instance natively in status text.");
		}
		return MentionResolution.fallback(displayName,
				"This identity is not a Mastodon user@instance handle, so no native mention is possible; "
						+ "the preview shows the display name only and no notification is claimed (ADR-003).");
	}

}
