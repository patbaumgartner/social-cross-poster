package com.patbaumgartner.socialcrossposter.platform;

import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * PROOF OF CONCEPT - NOT YET IMPLEMENTED.
 *
 * Probe stub for Threads. Requires: - Meta Facebook App with Threads API access - Pages
 * API access with instagram_content_publish permission
 *
 * This is a stub that fails closed until properly implemented.
 */
@Component
public class ThreadsProbe implements PlatformProbe {

	@Override
	public String platform() {
		return "threads";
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
		throw new ProbeException("Threads probe not yet implemented - requires Meta app with Threads API access");
	}

}