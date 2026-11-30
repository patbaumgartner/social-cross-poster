package com.patbaumgartner.socialcrossposter.ai;

/**
 * One bounded assistant call handed to the {@link AiProvider} (ADR-014 editing contract
 * step 2): only the selected content plus minimal workspace context — never secrets,
 * connection metadata, unrelated drafts, contact notes or another workspace's data.
 * Text-only v1: no images. The selected text is bounded by
 * {@link AiDispatchService#MAX_INPUT_CHARS} before this record is built.
 */
public record AiCall(AiAction action, String language, String selectedText, String brandVoice, String eventFacts) {
}
