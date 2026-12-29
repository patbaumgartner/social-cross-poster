package com.patbaumgartner.socialcrossposter.platform;

import java.util.Locale;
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

	public static final String PLATFORM = "threads";

	@Override
	public String platform() {
		return PLATFORM;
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

	/**
	 * Host (without port) of a URL — shared with the publisher for API calls.
	 */
	static String hostOf(String url) {
		String s = url.contains("://") ? url.substring(url.indexOf("://") + 3) : url;
		int slash = s.indexOf('/');
		s = slash > 0 ? s.substring(0, slash) : s;
		int colon = s.lastIndexOf(':');
		return (colon > 0 ? s.substring(0, colon) : s).toLowerCase(Locale.ROOT);
	}

}