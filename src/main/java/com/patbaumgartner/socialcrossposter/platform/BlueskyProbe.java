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
 * Bluesky verification gate (UC-02 fourth slice, ADR-001/ADR-006): validates a pasted
 * {@code <handle> <app-password>} pair through documented, read-only AT Protocol calls
 * and returns the stable DID as the provider principal. Resolution chain: the handle's
 * {@code /.well-known/atproto-did} (HTTPS fallback of the DNS TXT record) yields the DID,
 * the DID document ({@code did:web} → {@code https://<handle>/did.json}, {@code did:plc}
 * → {@code https://plc.directory/<did>}) yields the personal data server (PDS) endpoint,
 * and {@code GET <pds>/xrpc/app.bsky.actor.getProfile?actor=<handle>} with the app
 * password as Bearer verifies identity and rights — no post is ever created. Every host
 * is user- or DID-doc-controlled input, so each is validated with the shared
 * {@link SsrfHostRules} (hard-denied metadata names, fresh DNS resolution before the
 * call, private/loopback/link-local/CGNAT denied unless on the operator allow-list
 * {@code app.platforms.allowed-internal-hosts}, plain http only for allow-listed hosts,
 * arc42 section 8) — the PDS endpoint from the DID document is third-party-controlled and
 * checked the same way. The app password travels only in the Authorization header of the
 * one getProfile call, is never logged or returned, and all failures are sanitized
 * (ADR-007). The bean is stateless (PlatformProbe contract). Publishing/mentions are
 * separate later slices — without a wired {@link PlatformPublisher} a destination fails
 * closed at publish time.
 */
@Component
public class BlueskyProbe implements PlatformProbe {

	public static final String PLATFORM = "bluesky";

	private static final Pattern HANDLE = Pattern
		.compile("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+(:\\d{1,5})?");

	private static final String PLC_DIRECTORY = "https://plc.directory/";

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public BlueskyProbe(RestClient.Builder restClientBuilder, PlatformProperties properties) {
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
		if (!"pasted".equals(mode)) {
			throw new ProbeException("Bluesky credentials are pasted as '<handle> <app-password>'.");
		}
		if (credential == null || credential.isBlank()) {
			throw new ProbeException("Bluesky credentials are pasted as '<handle> <app-password>'.");
		}
		String[] parts = credential.trim().split("\\s+");
		if (parts.length != 2) {
			throw new ProbeException(
					"Bluesky credentials must be '<handle> <app-password>' (exactly two parts, space-separated).");
		}
		String hostPart = parts[0].toLowerCase(Locale.ROOT);
		if (!HANDLE.matcher(hostPart).matches()) {
			throw new ProbeException("Bluesky handle is not a valid '<handle>' (domain, optionally :port).");
		}
		String appPassword = parts[1];
		boolean allowListed = isAllowListed(hostPart);
		assertHostAllowed(hostPart, allowListed);
		String baseUrl = (allowListed ? "http" : "https") + "://" + hostPart;

		// 1. resolve the handle to its DID via the documented well-known endpoint
		String did = getText(baseUrl + "/.well-known/atproto-did", null, "handle resolution").trim();
		if (!did.startsWith("did:plc:") && !did.startsWith("did:web:")) {
			throw new ProbeException("Bluesky handle resolved to an unsupported DID.");
		}

		// 2. resolve the DID document to the PDS endpoint
		String didDocUrl;
		if (did.startsWith("did:web:")) {
			String webHost = did.substring("did:web:".length());
			boolean webAllowListed = isAllowListed(webHost);
			assertHostAllowed(webHost, webAllowListed);
			didDocUrl = (webAllowListed ? "http" : "https") + "://" + webHost + "/did.json";
		}
		else {
			didDocUrl = PLC_DIRECTORY + did.substring("did:plc:".length());
		}
		Map<String, Object> didDoc = getJson(didDocUrl, null, "DID document");
		Object services = didDoc.get("service");
		String pds = null;
		if (services instanceof List<?> list) {
			for (Object s : list) {
				if (s instanceof Map<?, ?> svc && "AtprotoPersonalDataServer".equals(svc.get("type"))
						&& svc.get("serviceEndpoint") instanceof String endpoint) {
					pds = endpoint;
					break;
				}
			}
		}
		if (pds == null) {
			throw new ProbeException("The Bluesky DID document exposes no personal data server.");
		}
		// the PDS endpoint comes from the DID document — third-party-controlled,
		// SSRF-checked
		String pdsHost = hostOf(pds);
		assertHostAllowed(pdsHost, isAllowListed(pdsHost));

		// 3. read-only identity/rights check against the PDS with the app password as
		// Bearer
		Map<String, Object> profile = getJson(
				pds + (pds.endsWith("/") ? "" : "/") + "xrpc/app.bsky.actor.getProfile?actor=" + hostPart, appPassword,
				"profile verification");
		Object profileDid = profile.get("did");
		Object profileHandle = profile.get("handle");
		if (!(profileDid instanceof String did2) || !did2.equals(did)) {
			throw new ProbeException("Bluesky profile DID does not match the resolved DID — credential rejected.");
		}
		String handle = profileHandle instanceof String h && !h.isBlank() ? h : hostPart;
		return new ProbeResult(did, handle + " (" + did + ")");
	}

	private boolean isAllowListed(String hostPart) {
		String hostLower = hostOf(hostPart);
		List<String> allowed = this.properties.allowedInternalHosts() == null ? List.of()
				: this.properties.allowedInternalHosts().stream().map((h) -> h.toLowerCase(Locale.ROOT)).toList();
		return SsrfHostRules.isAllowListed(allowed, hostLower);
	}

	private void assertHostAllowed(String hostPart, boolean allowListed) {
		String hostLower = hostOf(hostPart);
		try {
			SsrfHostRules.assertHostNameAllowed(hostLower);
			InetAddress[] addresses = SsrfHostRules.resolve(hostLower);
			SsrfHostRules.assertAddressesAllowed(addresses, allowListed);
		}
		catch (NotificationException ex) {
			throw new ProbeException(ex.getMessage(), ex);
		}
	}

	private static String hostOf(String hostOrUrl) {
		String s = hostOrUrl;
		if (s.contains("://")) {
			try {
				s = URI.create(s).getHost();
			}
			catch (IllegalArgumentException ex) {
				throw new ProbeException("URL is not valid.");
			}
		}
		if (s == null) {
			throw new ProbeException("URL is not valid.");
		}
		int colon = s.lastIndexOf(':');
		return (colon > 0 ? s.substring(0, colon) : s).toLowerCase(Locale.ROOT);
	}

	private String getText(String url, String bearer, String what) {
		try {
			RestClient.RequestHeadersSpec<?> spec = this.restClientBuilder.clone()
				.requestFactory(requestFactory())
				.build()
				.get()
				.uri(url);
			if (bearer != null) {
				spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer);
			}
			return spec.retrieve().body(String.class);
		}
		catch (RestClientResponseException ex) {
			throw new ProbeException("Bluesky " + what + " was rejected (HTTP " + ex.getStatusCode().value() + ").",
					ex);
		}
		catch (ResourceAccessException ex) {
			throw new ProbeException("Bluesky host for " + what + " was unreachable or timed out.", ex);
		}
		catch (RuntimeException ex) {
			throw new ProbeException("Bluesky " + what + " returned an unreadable response.", ex);
		}
	}

	private Map<String, Object> getJson(String url, String bearer, String what) {
		String body = getText(url, bearer, what);
		Map<String, Object> json = body == null ? null : this.jsonParser.parseMap(body);
		if (json == null) {
			throw new ProbeException("Bluesky " + what + " returned an unreadable response.");
		}
		return json;
	}

	private org.springframework.http.client.ClientHttpRequestFactory requestFactory() {
		org.springframework.http.client.SimpleClientHttpRequestFactory factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(this.properties.probeTimeoutMs());
		factory.setReadTimeout(this.properties.probeTimeoutMs());
		return factory;
	}

}
