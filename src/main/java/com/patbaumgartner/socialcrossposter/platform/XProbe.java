package com.patbaumgartner.socialcrossposter.platform;

import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * PROOF OF CONCEPT - NOT YET IMPLEMENTED.
 *
 * Probe stub for X (Twitter). Requires: - Twitter Developer API v2 access - Elevated API
 * access for read operations
 *
 * This is a stub that fails closed until properly implemented.
 */
@Component
public class XProbe implements PlatformProbe {

	@Override
	public String platform() {
		return "x";
	}

	@Override
	public Set<String> supportedModes() {
		return Set.of("oauth", "bearer");
	}

	@Override
	public boolean oauthSupported() {
		return true;
	}

	@Override
	public ProbeResult probe(String mode, String credential) {
		throw new ProbeException(
				"X (Twitter) probe not yet implemented - requires developer API access with proper credentials");
	}

}