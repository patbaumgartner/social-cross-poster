package com.patbaumgartner.socialcrossposter.platform;

import org.springframework.stereotype.Component;

/**
 * PROOF OF CONCEPT - NOT YET IMPLEMENTED.
 *
 * Publisher for Facebook Pages. Requires: - Facebook Developer App with Pages API access
 * - pages_manage_posts, pages_read_engagement permissions - Proper OAuth 2.0 credentials
 * - Page Access Token with appropriate scopes
 *
 * This is a stub that fails closed until properly implemented.
 */
@Component
public class FacebookPublisher implements PlatformPublisher {

	@Override
	public String platform() {
		return "facebook";
	}

	@Override
	public PublishResult publish(PublishContext context) {
		return new PublishResult(PublishOutcome.FAILED, null,
				"Facebook Pages publishing not yet implemented - requires Facebook Developer app with Pages API access");
	}

}