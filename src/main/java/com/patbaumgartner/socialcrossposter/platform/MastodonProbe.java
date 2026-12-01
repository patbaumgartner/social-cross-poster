package com.patbaumgartner.socialcrossposter.platform;

import java.net.InetAddress;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.boot.json.JsonParser;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.patbaumgartner.socialcrossposter.notify.NotificationException;
import com.patbaumgartner.socialcrossposter.notify.SsrfHostRules;

/**
 * Mastodon probe (UC-02 second slice, ADR-001/ADR-006): validates a pasted
 * {@code <instance-host> <access-token>} pair through the documented read-only
 * {@code GET /api/v1/accounts/verify_credentials} endpoint of that instance and returns
 * the verified principal as the full {@code acct} ({@code user@instance}). The instance
 * host is user input, so it is validated with the shared {@link SsrfHostRules} (same
 * policy as the outbound webhook guard, arc42 section 8): no userinfo/path, hard-denied
 * metadata names, fresh DNS resolution checked before the call (DNS-rebinding safe), and
 * private/loopback/link-local/CGNAT addresses denied unless the host is on the operator
 * allow-list {@code app.platforms.allowed-internal-hosts} (https only outside it). The
 * token travels solely in the Authorization header of this one call, is never logged or
 * returned, and failures are sanitized. The bean is stateless (PlatformProbe contract).
 * Publishing/mentions for Mastodon are separate later slices — without a wired
 * {@link PlatformPublisher} a destination fails closed at publish time.
 */
@Component
public class MastodonProbe implements PlatformProbe {

	public static final String PLATFORM = "mastodon";

	private static final Pattern HOST_PORT = Pattern.compile("[a-zA-Z0-9]([a-zA-Z0-9.-]*[a-zA-Z0-9])?(:\\d{1,5})?");

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public MastodonProbe(RestClient.Builder restClientBuilder, PlatformProperties properties) {
		this.restClientBuilder = restClientBuilder;
		this.properties = properties;
	}

	@Override
	public String platform() {
		return PLATFORM;
	}

	@Override
	public Set<String> supportedModes() {
		return Set.of("pasted");
	}

	@Override
	public ProbeResult probe(String mode, String credential) {
		if (!"pasted".equals(mode) || credential == null || credential.isBlank()) {
			throw new ProbeException("Mastodon credentials are pasted as '<instance-host> <access-token>'.");
		}
		String[] parts = credential.trim().split("\\s+");
		if (parts.length != 2) {
			throw new ProbeException(
					"Mastodon credentials must be '<instance-host> <access-token>' (exactly two parts, space-separated).");
		}
		String hostPart = normalizeHostPart(parts[0]);
		String token = parts[1];
		String hostLower = hostOf(hostPart);
		boolean allowListed = SsrfHostRules.isAllowListed(this.properties.allowedInternalHosts() == null ? List.of()
				: this.properties.allowedInternalHosts().stream().map((h) -> h.toLowerCase(Locale.ROOT)).toList(),
				hostLower);
		// validate the host name and resolve fresh — checked again right before the call
		assertHostAllowed(hostLower, allowListed);
		String scheme = allowListed ? "http" : "https";
		String baseUrl = scheme + "://" + hostPart;
		try {
			String json = this.restClientBuilder.clone()
				.requestFactory(requestFactory())
				.build()
				.get()
				.uri(baseUrl + "/api/v1/accounts/verify_credentials")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.retrieve()
				.body(String.class);
			Map<String, Object> body = json == null ? null : this.jsonParser.parseMap(json);
			if (body == null) {
				throw new ProbeException("Mastodon instance returned an unreadable identity response.");
			}
			Object username = body.get("username");
			Object acct = body.get("acct");
			Object id = body.get("id");
			if (!(username instanceof String user) || !(id != null)) {
				throw new ProbeException("Mastodon verify_credentials returned an incomplete account identity.");
			}
			String acctString = acct instanceof String a && a.contains("@") ? a : user + "@" + hostLower;
			return new ProbeResult(acctString, acctString + " (id " + id + ")");
		}
		catch (ProbeException ex) {
			throw ex;
		}
		catch (RestClientResponseException ex) {
			// sanitized: never the body, never the token (ADR-007)
			throw new ProbeException(
					"Mastodon instance rejected the access token (HTTP " + ex.getStatusCode().value() + ").", ex);
		}
		catch (ResourceAccessException ex) {
			throw new ProbeException("Mastodon instance was unreachable or timed out.", ex);
		}
		catch (NotificationException ex) {
			throw new ProbeException(ex.getMessage(), ex);
		}
		catch (RuntimeException ex) {
			throw new ProbeException("Mastodon instance returned an unreadable identity response.", ex);
		}
	}

	private static String normalizeHostPart(String raw) {
		String hostPart = raw.trim();
		if (hostPart.contains("://")) {
			try {
				URI uri = URI.create(hostPart);
				if (uri.getUserInfo() != null || uri.getPath() != null && !uri.getPath().isBlank()
						|| uri.getQuery() != null || uri.getFragment() != null) {
					throw new ProbeException(
							"Instance host must be a bare host[:port] — no credentials, path or query.");
				}
				String host = uri.getHost();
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
	private static void assertHostAllowed(String hostLower, boolean allowListed) {
		try {
			SsrfHostRules.assertHostNameAllowed(hostLower);
			InetAddress[] addresses = SsrfHostRules.resolve(hostLower);
			SsrfHostRules.assertAddressesAllowed(addresses, allowListed);
		}
		catch (NotificationException ex) {
			throw new ProbeException(ex.getMessage(), ex);
		}
	}

	private org.springframework.http.client.ClientHttpRequestFactory requestFactory() {
		org.springframework.http.client.SimpleClientHttpRequestFactory factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(this.properties.probeTimeoutMs());
		factory.setReadTimeout(this.properties.probeTimeoutMs());
		return factory;
	}

}
