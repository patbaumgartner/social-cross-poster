package com.patbaumgartner.socialcrossposter.ai;

import java.util.List;

import com.patbaumgartner.socialcrossposter.content.Post;

/**
 * Render-ready view of one {@link AiSuggestion} (UC-16 step 4): the suggestion, the base
 * post and the original base-revision text it was computed against (null when the run was
 * standalone), the line diff, the anchor-change warnings, and whether the suggestion can
 * still be decided (PENDING, not expired, base draft bound).
 */
public record SuggestionView(AiSuggestion suggestion, Post post, String originalText, List<LineDiff.DiffLine> diffLines,
		List<String> warnings, boolean actionable) {
}
