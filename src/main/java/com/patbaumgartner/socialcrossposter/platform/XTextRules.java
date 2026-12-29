package com.patbaumgartner.socialcrossposter.platform;

/**
 * X (Twitter) text rules: a tweet accepts at most 280 characters for regular posts.
 * Threads, polls, and other features have different limits, but we use the conservative
 * 280 character limit for all posts.
 */
public class XTextRules {

	/** Maximum text length for a tweet (conservative catalog value). */
	public static final int MAX_TEXT_LENGTH = 280;

}