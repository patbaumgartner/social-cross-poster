package com.patbaumgartner.socialcrossposter.platform;

import org.springframework.stereotype.Component;

/**
 * PROOF OF CONCEPT - NOT YET IMPLEMENTED.
 *
 * Publisher for Threads. Requires: - Meta Facebook App with Threads API access - Proper
 * OAuth 2.0 credentials - Pages API access with instagram_content_publish permission
 *
 * This is a stub that fails closed until properly implemented.
 */
@Component
public class ThreadsPublisher implements PlatformPublisher {

	@Override
	public String platform() {
		return "threads";
	}

	@Override
	public PublishResult publish(PublishContext context) {
		return new PublishResult(PublishOutcome.FAILED, null,
				"Threads publishing not yet implemented - requires Meta app with Threads API access");
	}

}