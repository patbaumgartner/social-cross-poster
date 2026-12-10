package com.patbaumgartner.socialcrossposter.platform;

import org.springframework.stereotype.Component;

/**
 * Bluesky text rules (UC-04/UC-05 Bluesky slice, ADR-003 point 2): a post
 * ({@code app.bsky.feed.post}) is limited to 300 grapheme clusters; conservatively
 * counted as UTF-16 code units here, matching the shared default. The same rule drives
 * the preview counter and the publish-time check — preview and execution never disagree.
 */
@Component
public class BlueskyTextRules implements TextRules {

	public static final int MAX_TEXT_LENGTH = 300;

	@Override
	public String platform() {
		return BlueskyProbe.PLATFORM;
	}

	@Override
	public int maxTextLength() {
		return MAX_TEXT_LENGTH;
	}

}
