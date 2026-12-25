package com.patbaumgartner.socialcrossposter.export;

/**
 * step 5 (secret-free export): sanitized, user-presentable failure when the export
 * archive cannot be built. Never carries secrets or internal details.
 */
public class WorkspaceExportException extends RuntimeException {

	public WorkspaceExportException(String message) {
		super(message);
	}

	public WorkspaceExportException(String message, Throwable cause) {
		super(message, cause);
	}

}
