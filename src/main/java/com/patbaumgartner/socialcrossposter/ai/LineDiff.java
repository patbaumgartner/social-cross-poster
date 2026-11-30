package com.patbaumgartner.socialcrossposter.ai;

import java.util.ArrayList;
import java.util.List;

/**
 * Small line-based diff (UC-16 step 4) for rendering a suggestion beside the original.
 * LCS over lines with a size guard: beyond {@link #MAX_LCS_LINES} per side the diff
 * degenerates to a whole-block replacement (the input is bounded to
 * {@link AiDispatchService#MAX_INPUT_CHARS} anyway), so memory stays bounded.
 */
public final class LineDiff {

	public enum Type {

		SAME, ADDED, REMOVED

	}

	public record DiffLine(Type type, String text) {
	}

	private static final int MAX_LCS_LINES = 1500;

	private LineDiff() {
	}

	public static List<DiffLine> of(String original, String suggestion) {
		String[] a = original == null ? new String[0] : original.split("\r?\n", -1);
		String[] b = suggestion == null ? new String[0] : suggestion.split("\r?\n", -1);
		List<DiffLine> out = new ArrayList<>();
		if (a.length > MAX_LCS_LINES || b.length > MAX_LCS_LINES) {
			for (String line : a) {
				out.add(new DiffLine(Type.REMOVED, line));
			}
			for (String line : b) {
				out.add(new DiffLine(Type.ADDED, line));
			}
			return out;
		}
		int n = a.length;
		int m = b.length;
		int[][] lcs = new int[n + 1][m + 1];
		for (int i = n - 1; i >= 0; i--) {
			for (int j = m - 1; j >= 0; j--) {
				lcs[i][j] = a[i].equals(b[j]) ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
			}
		}
		int i = 0;
		int j = 0;
		while (i < n && j < m) {
			if (a[i].equals(b[j])) {
				out.add(new DiffLine(Type.SAME, a[i]));
				i++;
				j++;
			}
			else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
				out.add(new DiffLine(Type.REMOVED, a[i]));
				i++;
			}
			else {
				out.add(new DiffLine(Type.ADDED, b[j]));
				j++;
			}
		}
		while (i < n) {
			out.add(new DiffLine(Type.REMOVED, a[i++]));
		}
		while (j < m) {
			out.add(new DiffLine(Type.ADDED, b[j++]));
		}
		return out;
	}

}
