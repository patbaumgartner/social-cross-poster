package com.patbaumgartner.socialcrossposter.platform;

import org.springframework.stereotype.Component;

/**
 * LinkedIn text rules (UC-04, ADR-003 point 2, docs/platforms/README.md): LinkedIn UGC
 * posts are limited to 3000 characters, so the conservative catalog value 3000 is used
 * and counted with {@link String#length()}. The same rules drive preview counting and
 * blocking validation so they can never disagree.
 */
@Component
public class LinkedInTextRules implements TextRules {

	public static final String PLATFORM = "linkedin";

	/** Conservative LinkedIn post limit in characters (docs/platforms/README.md). */
	public static final int MAX_TEXT_LENGTH = 3000;

	@Override
	public String platform() {
		return PLATFORM;
	}

	@Override
	public int maxTextLength() {
		return MAX_TEXT_LENGTH;
	}

}
