package com.patbaumgartner.socialcrossposter.publish;

/**
 * Sanitized, user-presentable publication error. Messages must never contain another
 * workspace's data or any credential — unknown/foreign ids fail closed with a generic
 * message and provider errors stay redacted.
 */
public class PublicationException extends RuntimeException {

	public PublicationException(String message) {
		super(message);
	}

}
