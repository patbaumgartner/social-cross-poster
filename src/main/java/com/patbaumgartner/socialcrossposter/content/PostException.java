package com.patbaumgartner.socialcrossposter.content;

/**
 * Sanitized, user-presentable post/draft error. Messages must never contain another
 * workspace's data — unknown/foreign ids fail closed with a generic message.
 */
public class PostException extends RuntimeException {

	public PostException(String message) {
		super(message);
	}

}
