package com.patbaumgartner.socialcrossposter.platform;

import java.net.InetAddress;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.boot.json.JsonParser;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.patbaumgartner.socialcrossposter.notify.NotificationException;
import com.patbaumgartner.socialcrossposter.notify.SsrfHostRules;

/**
 * Shared, stateless AT Protocol resolution + HTTP helpers for the Bluesky probe and
 * publisher (UC-02 fourth slice / UC-05 Bluesky slice, arc42 section 8). Every host is
 * user- or DID-doc-controlled input and is validated with the shared
 * {@link SsrfHostRules}: hard-denied metadata names, fresh DNS resolution before each
 * call (DNS-rebinding safe), private/loopback/link-local/CGNAT denied unless the host is
 * on the operator allow-list {@code app.platforms.allowed-internal-hosts} (plain http
 * only for allow-listed hosts; https otherwise). Resolution chain: handle →
 * {@code /.well-known/atproto-did} → DID document ({@code did:web} →
 * {@code https://<handle>/did.json}, {@code did:plc} →
 * {@code https://plc.directory/<did>}, fixed trusted host) → PDS {@code serviceEndpoint}
 * (third-party-controlled, SSRF-checked the same way). All failures are sanitized
 * {@link ProbeException}s that never contain credentials or response bodies (ADR-007).
 */
@Component
public class BlueskyAtproto {

	static final Pattern HANDLE = Pattern
		.compile("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+(:\\d{1,5})?");

	static final String PLC_DIRECTORY = "https://plc.directory/";

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public BlueskyAtproto(RestClient.Builder restClientBuilder, PlatformProperties properties) {
		this.restClientBuilder = restClientBuilder;
		this.properties = properties;
	}

	/** A resolved handle + its personal data server. */
	public record Pds(String did, String pdsBaseUrl) {
	}

	/**
	 * Validates and normalizes a Bluesky handle ({@code host[:port]}, lowercased, domain
	 * syntax) with the shared SSRF host rules. Returns the host part.
	 */
	public String validateHandle(String raw) {
		if (raw == null || raw.isBlank()) {
			throw new ProbeException("Bluesky handle is missing.");
		}
		String hostPart = raw.trim().toLowerCase(Locale.ROOT);
		if (!HANDLE.matcher(hostPart).matches()) {
			throw new ProbeException("Bluesky handle is not a valid '<handle>' (domain, optionally :port).");
		}
		assertHostAllowed(hostPart, isAllowListed(hostPart));
		return hostPart;
	}

	public boolean isAllowListed(String hostPart) {
		List<String> allowed = this.properties.allowedInternalHosts() == null ? List.of()
				: this.properties.allowedInternalHosts().stream().map((h) -> h.toLowerCase(Locale.ROOT)).toList();
		return SsrfHostRules.isAllowListed(allowed, hostOf(hostPart));
	}

	public void assertHostAllowed(String hostPart, boolean allowListed) {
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

	public String baseUrlOf(String hostPart, boolean allowListed) {
		return (allowListed ? "http" : "https") + "://" + hostPart;
	}

	/** Resolves a handle to its DID via the documented well-known endpoint. */
	public String resolveDid(String hostPart) {
		boolean allowListed = isAllowListed(hostPart);
		String did = getText(baseUrlOf(hostPart, allowListed) + "/.well-known/atproto-did", null, "handle resolution")
			.trim();
		if (!did.startsWith("did:plc:") && !did.startsWith("did:web:")) {
			throw new ProbeException("Bluesky handle resolved to an unsupported DID.");
		}
		return did;
	}

	/**
	 * Resolves a handle to its DID and PDS endpoint (well-known → DID document →
	 * {@code service[]} entry of type {@code AtprotoPersonalDataServer}). The PDS
	 * endpoint comes from the DID document — third-party-controlled — and is SSRF-checked
	 * like any user input.
	 */
	public Pds resolvePds(String hostPart) {
		boolean allowListed = isAllowListed(hostPart);
		String did = resolveDid(hostPart);
		String didDocUrl;
		if (did.startsWith("did:web:")) {
			String webHost = did.substring("did:web:".length());
			boolean webAllowListed = isAllowListed(webHost);
			assertHostAllowed(webHost, webAllowListed);
			didDocUrl = baseUrlOf(webHost, webAllowListed) + "/did.json";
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
		String pdsHost = hostOf(pds);
		assertHostAllowed(pdsHost, isAllowListed(pdsHost));
		String pdsBase = pds.endsWith("/") ? pds.substring(0, pds.length() - 1) : pds;
		return new Pds(did, pdsBase);
	}

	/** GET returning the raw body; sanitized errors. */
	public String getText(String url, String bearer, String what) {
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

	/** GET returning a parsed JSON object; sanitized errors. */
	public Map<String, Object> getJson(String url, String bearer, String what) {
		String body = getText(url, bearer, what);
		Map<String, Object> json = body == null ? null : this.jsonParser.parseMap(body);
		if (json == null) {
			throw new ProbeException("Bluesky " + what + " returned an unreadable response.");
		}
		return json;
	}

	/**
	 * POST a JSON body and return the raw response body together with the HTTP status, so
	 * the caller can classify the outcome (ADR-015) without leaking the body (ADR-007).
	 */
	public record RawResponse(int status, String body) {
	}

	public RawResponse postJson(String url, String bearer, String jsonBody) {
		try {
			RestClient.ResponseSpec spec = this.restClientBuilder.clone()
				.requestFactory(requestFactory())
				.build()
				.post()
				.uri(url)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
				.header(HttpHeaders.CONTENT_TYPE, "application/json")
				.body(jsonBody)
				.retrieve();
			return new RawResponse(200, spec.body(String.class));
		}
		catch (RestClientResponseException ex) {
			// the body is kept for internal classification only (e.g. duplicate-rkey
			// detection) — callers must never put it into result details (ADR-007)
			return new RawResponse(ex.getStatusCode().value(), ex.getResponseBodyAsString());
		}
		catch (ResourceAccessException ex) {
			throw new ProbeException("Bluesky host was unreachable or timed out.", ex);
		}
	}

	/**
	 * Minimal JSON serializer for the small, fully controlled request bodies (no Jackson
	 * on the classpath by decision): handles maps, lists, strings, numbers, booleans and
	 * null with proper string escaping.
	 */
	public String toJson(Object value) {
		StringBuilder sb = new StringBuilder();
		writeJson(value, sb);
		return sb.toString();
	}

	@SuppressWarnings("unchecked")
	private static void writeJson(Object value, StringBuilder sb) {
		if (value == null) {
			sb.append("null");
		}
		else if (value instanceof String s) {
			sb.append('"');
			for (int i = 0; i < s.length(); i++) {
				char c = s.charAt(i);
				switch (c) {
					case '"' -> sb.append("\\\"");
					case '\\' -> sb.append("\\\\");
					case '\n' -> sb.append("\\n");
					case '\r' -> sb.append("\\r");
					case '\t' -> sb.append("\\t");
					default -> {
						if (c < 0x20) {
							sb.append(String.format("\\u%04x", (int) c));
						}
						else {
							sb.append(c);
						}
					}
				}
			}
			sb.append('"');
		}
		else if (value instanceof Number || value instanceof Boolean) {
			sb.append(value);
		}
		else if (value instanceof Map<?, ?> map) {
			sb.append('{');
			boolean first = true;
			for (Map.Entry<?, ?> e : map.entrySet()) {
				if (!first) {
					sb.append(',');
				}
				first = false;
				writeJson(String.valueOf(e.getKey()), sb);
				sb.append(':');
				writeJson(e.getValue(), sb);
			}
			sb.append('}');
		}
		else if (value instanceof List<?> list) {
			sb.append('[');
			boolean first = true;
			for (Object item : list) {
				if (!first) {
					sb.append(',');
				}
				first = false;
				writeJson(item, sb);
			}
			sb.append(']');
		}
		else {
			throw new IllegalArgumentException("Unsupported JSON value: " + value.getClass());
		}
	}

	/**
	 * POST raw bytes (e.g. an image blob for {@code com.atproto.repo.uploadBlob}) and
	 * return status + body like {@link #postJson(String, String, String)}; same
	 * sanitized-error and internal-body-only rules.
	 */
	public RawResponse postBinary(String url, String bearer, String contentType, byte[] bytes) {
		try {
			RestClient.ResponseSpec spec = this.restClientBuilder.clone()
				.requestFactory(requestFactory())
				.build()
				.post()
				.uri(url)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
				.header(HttpHeaders.CONTENT_TYPE, contentType)
				.body(bytes)
				.retrieve();
			return new RawResponse(200, spec.body(String.class));
		}
		catch (RestClientResponseException ex) {
			return new RawResponse(ex.getStatusCode().value(), ex.getResponseBodyAsString());
		}
		catch (ResourceAccessException ex) {
			throw new ProbeException("Bluesky host was unreachable or timed out.", ex);
		}
	}

	public Map<String, Object> parseJson(String body) {
		return body == null ? null : this.jsonParser.parseMap(body);
	}

	private ClientHttpRequestFactory requestFactory() {
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(this.properties.probeTimeoutMs());
		factory.setReadTimeout(this.properties.probeTimeoutMs());
		return factory;
	}

	static String hostOf(String hostOrUrl) {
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

}
