package com.patbaumgartner.socialcrossposter.platform;

import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * PROOF OF CONCEPT - NOT YET IMPLEMENTED.
 *
 * Probe stub for Facebook Pages. Requires: - Facebook Developer App with Pages API access
 * - pages_manage_posts, pages_read_engagement permissions
 *
 * This is a stub that fails closed until properly implemented.
 */
@Component
public class FacebookProbe implements PlatformProbe {

	@Override
	public String platform() {
		return "facebook";
	}

	@Override
	public Set<String> supportedModes() {
		return Set.of("oauth", "access_token");
	}

	@Override
	public boolean oauthSupported() {
		return true;
	}

	@Override
	public ProbeResult probe(String mode, String credential) {
		throw new ProbeException(
				"Facebook Pages probe not yet implemented - requires Facebook Developer app with Pages API access");
	}

}