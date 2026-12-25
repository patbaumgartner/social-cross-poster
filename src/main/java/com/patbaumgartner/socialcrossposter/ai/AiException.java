package com.patbaumgartner.socialcrossposter.ai;

/**
 * AI assistance: sanitized, user-presentable failure. Never carries the API key
 * prompt/response bodies or provider error details.
 */
public class AiException extends RuntimeException {

	public AiException(String message) {
		super(message);
	}

}
