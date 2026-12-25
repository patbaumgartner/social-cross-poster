package com.patbaumgartner.socialcrossposter.platform;

import org.springframework.stereotype.Component;

/**
 * PROOF OF CONCEPT - NOT YET IMPLEMENTED.
 *
 * Publisher for X (Twitter). Requires: - Twitter Developer API v2 access - Elevated API
 * access for write operations - Proper OAuth 1.0a or OAuth 2.0 credentials
 *
 * This is a stub that fails closed until properly implemented.
 */
@Component
public class XPublisher implements PlatformPublisher {

	@Override
	public String platform() {
		return "x";
	}

	@Override
	public PublishResult publish(PublishContext context) {
		return new PublishResult(PublishOutcome.FAILED, null,
				"X (Twitter) publishing not yet implemented - requires developer API access with proper credentials");
	}

}