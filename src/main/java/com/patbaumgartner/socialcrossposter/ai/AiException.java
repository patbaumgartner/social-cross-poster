package com.patbaumgartner.socialcrossposter.ai;

/**
 * UC-16 AI assistance: sanitized, user-presentable failure (ADR-014). Never carries the
 * API key, prompt/response bodies or provider error details (ADR-007).
 */
public class AiException extends RuntimeException {

	public AiException(String message) {
		super(message);
	}

}
