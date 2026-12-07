package com.patbaumgartner.socialcrossposter.platform;

import java.util.Map;
import java.util.Set;

import org.springframework.boot.json.JsonParser;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * Mastodon probe (UC-02 second slice, ADR-001/ADR-006): validates a pasted
 * {@code <instance-host> <access-token>} pair through the documented read-only
 * {@code GET /api/v1/accounts/verify_credentials} endpoint of that instance and returns
 * the verified principal as the full {@code acct} ({@code user@instance}). The instance
 * host is user input, so it is validated with the shared SsrfHostRules (same policy as
 * the outbound webhook guard, arc42 section 8): no userinfo/path, hard-denied metadata
 * names, fresh DNS resolution checked before the call (DNS-rebinding safe), and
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
		return Set.of("pasted", "oauth");
	}

	@Override
	public boolean oauthSupported() {
		return true;
	}

	@Override
	public ProbeResult probe(String mode, String credential) {
		// pasted: the owner pastes '<instance-host> <access-token>'; oauth: the same
		// pair after the authorization-code callback completed (UC-02 third slice)
		if (!"pasted".equals(mode) && !"oauth".equals(mode)) {
			throw new ProbeException("Mastodon credentials are pasted as '<instance-host> <access-token>'.");
		}
		// shared parser: format + SSRF host validation with fresh DNS resolution
		MastodonCredentials.Parsed parsed = MastodonCredentials.parse(credential,
				this.properties.allowedInternalHosts());
		String token = parsed.token();
		String hostLower = parsed.hostLower();
		try {
			String json = this.restClientBuilder.clone()
				.requestFactory(requestFactory())
				.build()
				.get()
				.uri(parsed.baseUrl() + "/api/v1/accounts/verify_credentials")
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
		catch (RuntimeException ex) {
			throw new ProbeException("Mastodon instance returned an unreadable identity response.", ex);
		}
	}

	private org.springframework.http.client.ClientHttpRequestFactory requestFactory() {
		org.springframework.http.client.SimpleClientHttpRequestFactory factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(this.properties.probeTimeoutMs());
		factory.setReadTimeout(this.properties.probeTimeoutMs());
		return factory;
	}

}
