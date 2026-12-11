package com.patbaumgartner.socialcrossposter.platform;

import java.net.InetAddress;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.boot.json.JsonParser;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.patbaumgartner.socialcrossposter.notify.NotificationException;
import com.patbaumgartner.socialcrossposter.notify.SsrfHostRules;

/**
 * LinkedIn verification gate (UC-02 sixth slice, ADR-001/ADR-006): validates a pasted
 * LinkedIn access token through the documented read-only {@code GET /v2/me} on the fixed
 * LinkedIn REST API base and returns the stable member id as the provider principal — no
 * post is ever created. Because the token is LinkedIn-scoped, it is only ever sent to the
 * configured API base; that host is validated with the shared {@link SsrfHostRules}
 * (fresh DNS per call, metadata/private/loopback denied unless allow-listed via
 * {@code app.platforms.allowed-internal-hosts} — plain http only for allow-listed hosts,
 * which is how tests point the probe at a local server; arc42 section 8). The token
 * travels only in the Authorization header of the one read call, is never logged or
 * returned, and all failures are sanitized {@link ProbeException}s (ADR-007). The bean is
 * stateless (PlatformProbe contract). Publishing is wired by {@link LinkedInPublisher}
 * (UC-05 continuation), which reuses the {@link #validatedBase} SSRF validation so the
 * LinkedIn-scoped token is only ever sent to the configured API base.
 */
@Component
public class LinkedInProbe implements PlatformProbe {

	public static final String PLATFORM = "linkedin";

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public LinkedInProbe(RestClient.Builder restClientBuilder, PlatformProperties properties) {
		this.restClientBuilder = restClientBuilder;
		this.properties = properties;
	}

	@Override
	public String platform() {
		return PLATFORM;
	}

	@Override
	public Set<String> supportedModes() {
		// pasted: the owner pastes '<access-token>'; oauth: the bare access token after
		// the authorization-code callback completed (UC-02 seventh slice) — same
		// verification, because the LinkedIn credential shape is always a single token
		return Set.of("pasted", "oauth");
	}

	@Override
	public boolean oauthSupported() {
		return true;
	}

	@Override
	public ProbeResult probe(String mode, String credential) {
		if (!"pasted".equals(mode) && !"oauth".equals(mode)) {
			throw new ProbeException("LinkedIn credentials are pasted as '<access-token>'.");
		}
		String token = parseToken(credential);
		String base;
		try {
			base = validatedBase(this.properties);
		}
		catch (NotificationException ex) {
			throw new ProbeException(ex.getMessage(), ex);
		}
		String url = base + "/v2/me";
		Map<String, Object> me;
		try {
			String body = this.restClientBuilder.clone()
				.requestFactory(requestFactory(this.properties))
				.build()
				.get()
				.uri(url)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.retrieve()
				.body(String.class);
			me = body == null ? null : this.jsonParser.parseMap(body);
		}
		catch (RestClientResponseException ex) {
			throw new ProbeException("LinkedIn rejected the access token (HTTP " + ex.getStatusCode().value() + ").",
					ex);
		}
		catch (ResourceAccessException ex) {
			throw new ProbeException("LinkedIn API was unreachable or timed out.", ex);
		}
		catch (RuntimeException ex) {
			throw new ProbeException("LinkedIn API returned an unreadable response.", ex);
		}
		Object id = me == null ? null : me.get("id");
		if (!(id instanceof String memberId) || memberId.isBlank()) {
			throw new ProbeException("LinkedIn API returned no member id — credential rejected.");
		}
		String first = me.get("localizedFirstName") instanceof String f ? f : "";
		String last = me.get("localizedLastName") instanceof String l ? l : "";
		String name = (first + " " + last).trim();
		return new ProbeResult(memberId, (name.isBlank() ? "LinkedIn member " : name + " (") + memberId + ")");
	}

	/**
	 * Validates the pasted credential shape and returns the bare token (a single
	 * whitespace-free {@code <access-token>}).
	 */
	static String parseToken(String credential) {
		if (credential == null || credential.isBlank()) {
			throw new ProbeException("LinkedIn credentials are pasted as '<access-token>'.");
		}
		String token = credential.trim();
		if (token.chars().anyMatch(Character::isWhitespace)) {
			throw new ProbeException("LinkedIn credentials are a single '<access-token>' (no spaces).");
		}
		return token;
	}

	/**
	 * Validates the configured API base with the shared {@link SsrfHostRules} (fresh DNS
	 * per call, metadata/private/loopback denied unless allow-listed) and returns the
	 * usable {@code scheme://host[:port]} prefix — plain http only for allow-listed
	 * hosts, which is how tests point the API at a local server (arc42 section 8). Shared
	 * with {@link LinkedInPublisher} so the token is only ever sent to this validated
	 * base.
	 */
	static String validatedBase(PlatformProperties properties) {
		String raw = properties.linkedinApiBase() == null ? "https://api.linkedin.com"
				: properties.linkedinApiBase().replaceAll("/+$", "");
		String host = hostOf(raw);
		List<String> allowed = properties.allowedInternalHosts() == null ? List.of()
				: properties.allowedInternalHosts().stream().map((h) -> h.toLowerCase(Locale.ROOT)).toList();
		boolean allowListed = SsrfHostRules.isAllowListed(allowed, host);
		SsrfHostRules.assertHostNameAllowed(host);
		InetAddress[] addresses = SsrfHostRules.resolve(host);
		SsrfHostRules.assertAddressesAllowed(addresses, allowListed);
		String scheme = allowListed ? "http" : "https";
		return scheme + "://" + hostAndPort(raw);
	}

	static SimpleClientHttpRequestFactory requestFactory(PlatformProperties properties) {
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(properties.probeTimeoutMs());
		factory.setReadTimeout(properties.probeTimeoutMs());
		return factory;
	}

	/**
	 * Host (without port) of a URL — shared with the publisher/remote actor for upload
	 * URLs.
	 */
	static String hostOf(String url) {
		String s = url.contains("://") ? url.substring(url.indexOf("://") + 3) : url;
		int slash = s.indexOf('/');
		s = slash > 0 ? s.substring(0, slash) : s;
		int colon = s.lastIndexOf(':');
		return (colon > 0 ? s.substring(0, colon) : s).toLowerCase(Locale.ROOT);
	}

	private static String hostAndPort(String url) {
		String s = url.contains("://") ? url.substring(url.indexOf("://") + 3) : url;
		int slash = s.indexOf('/');
		return slash > 0 ? s.substring(0, slash) : s;
	}

}
