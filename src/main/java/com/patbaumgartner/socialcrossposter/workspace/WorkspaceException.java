package com.patbaumgartner.socialcrossposter.workspace;

/**
 * workspace lifecycle: sanitized, user-presentable validation failure for workspace
 * create/update operations. Never carries secrets.
 */
public class WorkspaceException extends RuntimeException {

	public WorkspaceException(String message) {
		super(message);
	}

}
