package com.patbaumgartner.socialcrossposter.platform;

import java.util.Locale;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * PROOF OF CONCEPT - NOT YET IMPLEMENTED.
 *
 * Probe stub for X (Twitter). Requires: - X Developer API v2 access - OAuth 2.0 app
 * credentials
 *
 * This is a stub that fails closed until properly implemented.
 */
@Component
public class XProbe implements PlatformProbe {

	public static final String PLATFORM = "x";

	@Override
	public String platform() {
		return PLATFORM;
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