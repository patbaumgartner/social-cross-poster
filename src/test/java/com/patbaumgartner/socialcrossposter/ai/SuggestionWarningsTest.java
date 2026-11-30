package com.patbaumgartner.socialcrossposter.ai;

import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link SuggestionWarnings} (UC-16 step 4, ADR-014 step 3): URLs, dates
 * and mention tokens are compared between the base revision and the suggestion; unknown
 * mention tokens in the suggestion are flagged; no base draft yields a manual-review
 * hint.
 */
class SuggestionWarningsTest {

	private static final String KNOWN = "{{contact:123e4567-e89b-12d3-a456-426614174000}}";

	@Test
	void unchangedAnchorsProduceNoWarnings() {
		String original = "Join us 2026-12-05 at https://voxxed.example " + KNOWN;
		assertThat(SuggestionWarnings.of(original, original, Set.of(KNOWN))).isEmpty();
	}

	@Test
	void alteredDateUrlAndMentionAreFlagged() {
		String original = "Join us 2026-12-05 at https://voxxed.example " + KNOWN;
		String suggestion = "Join us 2026-12-06 at https://other.example {{contact:00000000-0000-0000-0000-000000000000}}";
		var warnings = SuggestionWarnings.of(original, suggestion, Set.of(KNOWN));
		assertThat(warnings).anyMatch((w) -> w.contains("date") && w.contains("2026-12-05"))
			.anyMatch((w) -> w.contains("date") && w.contains("2026-12-06"))
			.anyMatch((w) -> w.contains("URL") && w.contains("https://voxxed.example"))
			.anyMatch((w) -> w.contains("URL") && w.contains("https://other.example"))
			.anyMatch((w) -> w.contains("mention token") && w.contains(KNOWN))
			// the unknown suggestion token is additionally flagged as unresolvable
			.anyMatch((w) -> w.contains("does not resolve to a contact"));
	}

	@Test
	void noBaseDraftAsksForManualReview() {
		assertThat(SuggestionWarnings.of(null, "anything", Set.of())).hasSize(1)
			.first()
			.asString()
			.contains("manually");
	}

}
