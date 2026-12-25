package com.patbaumgartner.socialcrossposter.platform;

import org.springframework.stereotype.Component;

/**
 * PROOF OF CONCEPT - NOT YET IMPLEMENTED.
 *
 * Publisher for Instagram. Requires: - Facebook Developer App with Instagram Basic
 * Display API - Login Product approval - Proper OAuth 2.0 credentials - Business/Creator
 * account access
 *
 * This is a stub that fails closed until properly implemented.
 */
@Component
public class InstagramPublisher implements PlatformPublisher {

	@Override
	public String platform() {
		return "instagram";
	}

	@Override
	public PublishResult publish(PublishContext context) {
		return new PublishResult(PublishOutcome.FAILED, null,
				"Instagram publishing not yet implemented - requires Facebook Developer app with Instagram Basic Display API access");
	}

}