package com.patbaumgartner.socialcrossposter.platform;

import java.net.InetAddress;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import com.patbaumgartner.socialcrossposter.notify.NotificationException;
import com.patbaumgartner.socialcrossposter.notify.SsrfHostRules;

/**
 * Shared parsing + SSRF validation of a pasted Mastodon credential
 * {@code <instance-host> <access-token>} (UC-02 second slice, UC-05 Mastodon slice, arc42
 * §8). The host must be a bare {@code host[:port]} (an optional scheme is stripped,
 * userinfo/path/query are rejected) and is checked with the shared {@link SsrfHostRules}:
 * hard-denied metadata names, {@code localhost} denied, and a fresh DNS resolution whose
 * addresses must not be private/loopback/link-local/multicast/ CGNAT unless the host is
 * on the operator allow-list (plain http only then; https otherwise). All rejections are
 * sanitized {@link ProbeException}s that never contain the token.
 */
final class MastodonCredentials {

	private static final Pattern HOST_PORT = Pattern.compile("[a-zA-Z0-9]([a-zA-Z0-9.-]*[a-zA-Z0-9])?(:\\d{1,5})?");

	private MastodonCredentials() {
	}

	record Parsed(String hostPart, String hostLower, String token, boolean allowListed) {

		String baseUrl() {
			return (this.allowListed ? "http" : "https") + "://" + this.hostPart;
		}

	}

	/** A validated instance host (UC-02 OAuth slice): bare host[:port], SSRF-checked. */
	record ValidatedHost(String hostPart, String hostLower, boolean allowListed) {

		String baseUrl() {
			return (this.allowListed ? "http" : "https") + "://" + this.hostPart;
		}

	}

	static Parsed parse(String credential, List<String> allowedInternalHosts) {
		if (credential == null || credential.isBlank()) {
			throw new ProbeException("Mastodon credentials are pasted as '<instance-host> <access-token>'.");
		}
		String[] parts = credential.trim().split("\\s+");
		if (parts.length != 2) {
			throw new ProbeException(
					"Mastodon credentials must be '<instance-host> <access-token>' (exactly two parts, space-separated).");
		}
		ValidatedHost host = validateHost(parts[0], allowedInternalHosts);
		return new Parsed(host.hostPart(), host.hostLower(), parts[1], host.allowListed());
	}

	/**
	 * Validates a bare instance {@code host[:port]} with the shared SSRF host rules
	 * (fresh DNS resolution, arc42 section 8) — used by the OAuth flow on every call.
	 */
	static ValidatedHost validateHost(String raw, List<String> allowedInternalHosts) {
		if (raw == null || raw.isBlank()) {
			throw new ProbeException("Instance host must be a bare host[:port].");
		}
		String hostPart = normalizeHostPart(raw);
		String hostLower = hostOf(hostPart);
		boolean allowListed = SsrfHostRules.isAllowListed(allowedInternalHosts == null ? List.of()
				: allowedInternalHosts.stream().map((h) -> h.toLowerCase(Locale.ROOT)).toList(), hostLower);
		assertHostAllowed(hostLower, allowListed);
		return new ValidatedHost(hostPart, hostLower, allowListed);
	}

	private static String normalizeHostPart(String raw) {
		String hostPart = raw.trim();
		if (hostPart.contains("://")) {
			try {
				URI uri = URI.create(hostPart);
				if (uri.getUserInfo() != null || (uri.getPath() != null && !uri.getPath().isBlank())
						|| uri.getQuery() != null || uri.getFragment() != null) {
					throw new ProbeException(
							"Instance host must be a bare host[:port] — no credentials, path or query.");
				}
				String host = uri.getHost();
				if (host == null) {
					throw new ProbeException("Instance host is not a valid host[:port].");
				}
				hostPart = uri.getPort() > 0 ? host + ":" + uri.getPort() : host;
			}
			catch (IllegalArgumentException ex) {
				throw new ProbeException("Instance host is not a valid host[:port].", ex);
			}
		}
		if (!HOST_PORT.matcher(hostPart).matches()) {
			throw new ProbeException("Instance host is not a valid host[:port].");
		}
		return hostPart;
	}

	private static String hostOf(String hostPart) {
		int colon = hostPart.lastIndexOf(':');
		return (colon > 0 ? hostPart.substring(0, colon) : hostPart).toLowerCase(Locale.ROOT);
	}

	/**
	 * Host-name rules plus a fresh DNS resolution with address checks (SSRF, arc42 §8).
	 */
	static void assertHostAllowed(String hostLower, boolean allowListed) {
		try {
			SsrfHostRules.assertHostNameAllowed(hostLower);
			InetAddress[] addresses = SsrfHostRules.resolve(hostLower);
			SsrfHostRules.assertAddressesAllowed(addresses, allowListed);
		}
		catch (NotificationException ex) {
			throw new ProbeException(ex.getMessage(), ex);
		}
	}

}
