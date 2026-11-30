package com.patbaumgartner.socialcrossposter.ai;

/**
 * UC-16 supported assistant actions (ADR-014 decision list). Each action pins the
 * prompt-template version recorded on the {@code ai_request} row, so later template
 * changes never silently rewrite the meaning of a stored request.
 */
public enum AiAction {

	DRAFT_FROM_BRIEF("Write from brief"), SPELLING_GRAMMAR("Correct spelling/grammar"), REVIEW("Review"),
	TONE_CLARITY("Improve clarity/tone"), SHORTEN("Shorten"), TRANSLATE("Translate"), VARIANTS("Suggest variants");

	private final String label;

	AiAction(String label) {
		this.label = label;
	}

	public String label() {
		return this.label;
	}

	/** Prompt template version for this action (ADR-014 provenance). */
	public String promptTemplateVersion() {
		return "v1";
	}

	/**
	 * Parses the form value fail-closed; anything unknown is rejected, never defaulted.
	 * @throws AiException on an unknown/blank action
	 */
	public static AiAction fromString(String value) {
		if (value == null || value.isBlank()) {
			throw new AiException("Choose an AI action first.");
		}
		try {
			return valueOf(value.trim().toUpperCase().replace(' ', '_').replace('/', '_'));
		}
		catch (IllegalArgumentException ex) {
			throw new AiException("Unknown AI action.");
		}
	}

}
