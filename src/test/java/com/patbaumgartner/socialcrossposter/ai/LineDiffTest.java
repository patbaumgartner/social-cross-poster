package com.patbaumgartner.socialcrossposter.ai;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for the line-based {@link LineDiff} used by the UC-16 suggestion preview
 * (step 4): SAME/ADDED/REMOVED lines, CRLF normalization, and the bounded whole-block
 * fallback for oversized inputs.
 */
class LineDiffTest {

	@Test
	void identicalTextsProduceOnlySameLines() {
		assertThat(LineDiff.of("a\nb", "a\nb")).extracting(LineDiff.DiffLine::type)
			.containsExactly(LineDiff.Type.SAME, LineDiff.Type.SAME);
	}

	@Test
	void addedRemovedAndSameLinesAreMarked() {
		var diff = LineDiff.of("keep\nold\ntail", "keep\nnew\ntail");
		assertThat(diff).extracting(LineDiff.DiffLine::type, LineDiff.DiffLine::text)
			.containsExactly(org.assertj.core.groups.Tuple.tuple(LineDiff.Type.SAME, "keep"),
					org.assertj.core.groups.Tuple.tuple(LineDiff.Type.REMOVED, "old"),
					org.assertj.core.groups.Tuple.tuple(LineDiff.Type.ADDED, "new"),
					org.assertj.core.groups.Tuple.tuple(LineDiff.Type.SAME, "tail"));
	}

	@Test
	void crlfIsNormalizedAndNullsAreSafe() {
		assertThat(LineDiff.of("a\r\nb", "a\nb")).extracting(LineDiff.DiffLine::type)
			.containsExactly(LineDiff.Type.SAME, LineDiff.Type.SAME);
		assertThat(LineDiff.of(null, "x")).extracting(LineDiff.DiffLine::type, LineDiff.DiffLine::text)
			.containsExactly(org.assertj.core.groups.Tuple.tuple(LineDiff.Type.ADDED, "x"));
	}

	@Test
	void oversizedInputFallsBackToWholeBlockReplacement() {
		String big = "x".repeat(100) + "\n";
		StringBuilder a = new StringBuilder();
		StringBuilder b = new StringBuilder();
		for (int i = 0; i < 1600; i++) {
			a.append(big);
			b.append(big);
		}
		var diff = LineDiff.of(a.toString(), b.toString() + "extra\n");
		// beyond the LCS guard: all original lines REMOVED, all suggestion lines ADDED
		assertThat(diff).allMatch((l) -> l.type() != LineDiff.Type.SAME);
		assertThat(diff).anyMatch((l) -> l.type() == LineDiff.Type.REMOVED);
		assertThat(diff).anyMatch((l) -> l.type() == LineDiff.Type.ADDED && l.text().equals("extra"));
	}

}
