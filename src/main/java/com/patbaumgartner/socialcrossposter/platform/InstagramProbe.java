package com.patbaumgartner.socialcrossposter.platform;

import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * PROOF OF CONCEPT - NOT YET IMPLEMENTED.
 *
 * Probe stub for Instagram. Requires: - Facebook Developer App with Instagram Basic
 * Display API - Login Product approval
 *
 * This is a stub that fails closed until properly implemented.
 */
@Component
public class InstagramProbe implements PlatformProbe {

	@Override
	public String platform() {
		return "instagram";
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
				"Instagram probe not yet implemented - requires Facebook Developer app with Instagram Basic Display API");
	}

}