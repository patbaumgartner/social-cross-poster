package com.patbaumgartner.socialcrossposter.platform;

import org.springframework.stereotype.Component;

/**
 * Mastodon text rules (UC-04, ADR-003 point 2, docs/platforms/README.md): the default
 * Mastodon status limit is 500 characters (instance-configurable, some instances allow
 * more), so the conservative catalog value 500 is used and counted with
 * {@link String#length()} — Mastodon's own weighted counting (URLs as 23 chars) can only
 * make a text shorter than this estimate, never over the wire longer. The same rules
 * drive preview counting and blocking validation so they can never disagree.
 */
@Component
public class MastodonTextRules implements TextRules {

	public static final String PLATFORM = "mastodon";

	/** Conservative default Mastodon status limit (docs/platforms/README.md). */
	public static final int MAX_TEXT_LENGTH = 500;

	@Override
	public String platform() {
		return PLATFORM;
	}

	@Override
	public int maxTextLength() {
		return MAX_TEXT_LENGTH;
	}

}
