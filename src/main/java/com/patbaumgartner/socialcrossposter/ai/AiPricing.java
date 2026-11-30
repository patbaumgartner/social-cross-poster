package com.patbaumgartner.socialcrossposter.ai;

import org.springframework.stereotype.Component;

/**
 * UC-16 usage pricing (ADR-014/ADR-016): reserves an estimated maximum cost before
 * dispatch and reconciles reported token usage afterwards. The price assumption is
 * explicit and dated — estimates are NOT provider billing (the UI must say so):
 * conservative blended USD 0.60 per 1k tokens = 60 cents per 1k tokens, ~4 chars/token
 * (assumption date 2026-11-30, single-owner baseline; provider-side controls supplement
 * the local budget).
 */
@Component
public class AiPricing {

	/** Assumed cents per 1k tokens (see class javadoc for the assumption date). */
	public static final int ASSUMED_CENTS_PER_1K_TOKENS = 60;

	/** Rough chars-per-token divisor used for input estimates. */
	public static final int CHARS_PER_TOKEN = 4;

	/** Estimated maximum cost of a call: input chars + bounded max output tokens. */
	public int estimateCents(int inputChars, int maxOutputTokens) {
		long tokens = (long) Math.ceil(inputChars / (double) CHARS_PER_TOKEN) + maxOutputTokens;
		return Math.max(1, (int) Math.ceil(tokens * ASSUMED_CENTS_PER_1K_TOKENS / 1000.0));
	}

	/** Reconciled cost from reported token usage. */
	public int actualCents(long inputTokens, long outputTokens) {
		long tokens = Math.max(0, inputTokens) + Math.max(0, outputTokens);
		return (int) Math.ceil(tokens * ASSUMED_CENTS_PER_1K_TOKENS / 1000.0);
	}

}
