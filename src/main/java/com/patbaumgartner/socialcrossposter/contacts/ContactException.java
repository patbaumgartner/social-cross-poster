package com.patbaumgartner.socialcrossposter.contacts;

/**
 * Sanitized, user-presentable contacts error. Messages must never contain secrets, raw
 * provider responses or another workspace's data — unknown/foreign ids fail closed with a
 * generic message.
 */
public class ContactException extends RuntimeException {

	public ContactException(String message) {
		super(message);
	}

}
