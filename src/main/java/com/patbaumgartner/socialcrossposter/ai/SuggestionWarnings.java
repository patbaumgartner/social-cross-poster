package com.patbaumgartner.socialcrossposter.ai;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Anchor-change warnings for an AI suggestion (UC-16 step 4, ADR-014 step 3): URLs, dates
 * and mention tokens are extracted from the original and the suggestion and any
 * added/removed/changed anchor is listed, plus mention tokens in the suggestion that do
 * not resolve to a workspace contact (UNKNOWN_TOKEN keeps raw text — a person is never
 * silently dropped). Purely heuristic: it flags candidates for human review, it never
 * certifies factual correctness.
 */
public final class SuggestionWarnings {

	private static final Pattern URL = Pattern.compile("https?://\\S+");

	private static final Pattern DATE = Pattern
		.compile("\\b(?:\\d{4}-\\d{2}-\\d{2}|\\d{1,2}\\.\\d{1,2}\\.\\d{2,4})\\b");

	private static final Pattern MENTION = Pattern.compile("\\{\\{contact:([0-9a-fA-F-]{36})\\}\\}");

	private SuggestionWarnings() {
	}

	/**
	 * Builds the human-readable warning list comparing {@code original} (the base
	 * revision text; null when no base draft is bound) with the suggestion.
	 * @param knownMentionTokens the workspace's valid raw tokens
	 * ({@code {{contact:uuid>}}})
	 */
	public static List<String> of(String original, String suggestion, Set<String> knownMentionTokens) {
		List<String> warnings = new ArrayList<>();
		if (original == null) {
			warnings.add("No base draft is bound to this suggestion — review it manually before copying.");
			return warnings;
		}
		compare(warnings, "URL", tokens(URL, original), tokens(URL, suggestion));
		compare(warnings, "date", tokens(DATE, original), tokens(DATE, suggestion));
		Set<String> originalMentions = tokens(MENTION, original);
		Set<String> suggestionMentions = tokens(MENTION, suggestion);
		compare(warnings, "mention token", originalMentions, suggestionMentions);
		for (String token : suggestionMentions) {
			if (!knownMentionTokens.contains(token)) {
				warnings.add("Mention token " + token + " does not resolve to a contact of this workspace.");
			}
		}
		return warnings;
	}

	private static void compare(List<String> warnings, String kind, Set<String> before, Set<String> after) {
		for (String v : before) {
			if (!after.contains(v)) {
				warnings.add(kind + " removed or altered: " + v);
			}
		}
		for (String v : after) {
			if (!before.contains(v)) {
				warnings.add(kind + " added: " + v);
			}
		}
	}

	private static Set<String> tokens(Pattern pattern, String text) {
		Set<String> out = new LinkedHashSet<>();
		Matcher matcher = pattern.matcher(text == null ? "" : text);
		while (matcher.find()) {
			out.add(matcher.group());
		}
		return out;
	}

}
