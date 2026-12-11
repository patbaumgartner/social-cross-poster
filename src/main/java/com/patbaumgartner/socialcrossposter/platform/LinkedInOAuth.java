package com.patbaumgartner.socialcrossposter.platform;

import java.net.InetAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.boot.json.JsonParser;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.patbaumgartner.socialcrossposter.notify.NotificationException;
import com.patbaumgartner.socialcrossposter.notify.SsrfHostRules;

/**
 * LinkedIn OAuth 2.0 authorization-code flow (UC-02 seventh slice, ADR-006): LinkedIn has
 * no dynamic client registration, so the owner registers one app in the LinkedIn
 * Developer Portal (redirect URL {@code <publicBaseUrl>/oauth/callback}) and configures
 * its client id and secret via {@code app.oauth.linkedin.client-id} /
 * {@code client-secret} ({@link OauthProperties.Linkedin}); without them
 * {@link #registerApp} fails closed. The authorize URL is built on the fixed OAuth base
 * ({@code app.oauth.linkedin.base-url}, default {@code https://www.linkedin.com}) and the
 * returned code is exchanged at {@code POST {base}/oauth/v2/accessToken}. That base host
 * is validated with the shared {@link SsrfHostRules} (fresh DNS per call,
 * metadata/private/loopback denied unless allow-listed — plain http only for allow-listed
 * hosts, which is how tests point the flow at a local server; arc42 section 8), uses
 * bounded timeouts, sends the client secret only in the body of the one exchange call,
 * and throws sanitized {@link ProbeException}s that never contain tokens, codes, secrets
 * or response bodies (ADR-007).
 *
 * <p>
 * Scope {@code openid profile w_member_social}: {@code w_member_social} is required to
 * publish via the UGC/Posts APIs; {@code openid profile} lets the post-callback probe
 * verify the member on {@code GET /v2/me}. LinkedIn issues no refresh token in this flow
 * (access tokens are long-lived), so {@link #supportsRefresh()} stays {@code false} — an
 * expired token means reconnecting. The bean is stateless ({@link OAuthFlow} contract).
 */
@Component
public class LinkedInOAuth implements OAuthFlow {

	public static final String SCOPES = "openid profile w_member_social";

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	private final OauthProperties oauthProperties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public LinkedInOAuth(RestClient.Builder restClientBuilder, PlatformProperties properties,
			OauthProperties oauthProperties) {
		this.restClientBuilder = restClientBuilder;
		this.properties = properties;
		this.oauthProperties = oauthProperties;
	}

	@Override
	public String platform() {
		return LinkedInProbe.PLATFORM;
	}

	/**
	 * No dynamic registration exists — returns the configured, pre-registered app
	 * credentials; fails closed when they are not configured or when a non-blank host was
	 * entered that does not match the fixed OAuth base.
	 */
	@Override
	public ClientRegistration registerApp(String host, String redirectUri) {
		String base = validatedOauthBase();
		if (host != null && !host.isBlank()) {
			String expected = LinkedInProbe.hostOf(base);
			if (!expected.equalsIgnoreCase(host.trim())) {
				throw new ProbeException("LinkedIn OAuth uses the fixed host '" + expected
						+ "' — leave the host field empty or enter " + expected + ".");
			}
		}
		String clientId = this.oauthProperties.linkedin().clientId();
		String clientSecret = this.oauthProperties.linkedin().clientSecret();
		if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isBlank()) {
			throw new ProbeException("LinkedIn OAuth needs a registered app: set app.oauth.linkedin.client-id and "
					+ "app.oauth.linkedin.client-secret (create the app in the LinkedIn Developer Portal with redirect URL "
					+ redirectUri + ").");
		}
		return new ClientRegistration(clientId, clientSecret);
	}

	@Override
	public String authorizeUrl(String host, String clientId, String redirectUri, String state) {
		return validatedOauthBase() + "/oauth/v2/authorization?response_type=code" + "&client_id=" + enc(clientId)
				+ "&redirect_uri=" + enc(redirectUri) + "&scope=" + enc(SCOPES) + "&state=" + enc(state);
	}

	@Override
	public TokenExchange exchangeCode(String host, String clientId, String clientSecret, String code,
			String redirectUri) {
		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("grant_type", "authorization_code");
		form.add("code", code);
		form.add("redirect_uri", redirectUri);
		form.add("client_id", clientId);
		form.add("client_secret", clientSecret);
		Map<String, Object> body = postForm(validatedOauthBase() + "/oauth/v2/accessToken", form, "token exchange");
		Object token = body.get("access_token");
		if (!(token instanceof String access) || access.isBlank()) {
			throw new ProbeException("LinkedIn returned no access token for the authorization code.");
		}
		// LinkedIn issues no refresh token here — supportsRefresh() stays false
		return new TokenExchange(access, null);
	}

	/**
	 * LinkedIn stores a bare access token (no host prefix) — the post-callback probe
	 * expects exactly the pasted shape.
	 */
	@Override
	public String credentialForGrant(String host, String accessToken) {
		return accessToken;
	}

	/**
	 * Validates the configured OAuth base with the shared {@link SsrfHostRules} (fresh
	 * DNS per call) and returns the usable {@code scheme://host[:port]} prefix — plain
	 * http only for allow-listed hosts (arc42 section 8).
	 */
	private String validatedOauthBase() {
		String raw = this.oauthProperties.linkedin().baseUrl().replaceAll("/+$", "");
		String host = LinkedInProbe.hostOf(raw);
		List<String> allowed = this.properties.allowedInternalHosts() == null ? List.of()
				: this.properties.allowedInternalHosts().stream().map((h) -> h.toLowerCase(Locale.ROOT)).toList();
		boolean allowListed = SsrfHostRules.isAllowListed(allowed, host);
		try {
			SsrfHostRules.assertHostNameAllowed(host);
			InetAddress[] addresses = SsrfHostRules.resolve(host);
			SsrfHostRules.assertAddressesAllowed(addresses, allowListed);
		}
		catch (NotificationException ex) {
			throw new ProbeException(ex.getMessage(), ex);
		}
		String scheme = allowListed ? "http" : "https";
		String s = raw.contains("://") ? raw.substring(raw.indexOf("://") + 3) : raw;
		int slash = s.indexOf('/');
		String hostPort = slash > 0 ? s.substring(0, slash) : s;
		return scheme + "://" + hostPort;
	}

	private Map<String, Object> postForm(String url, MultiValueMap<String, String> form, String what) {
		try {
			String json = this.restClientBuilder.clone()
				.requestFactory(LinkedInProbe.requestFactory(this.properties))
				.build()
				.post()
				.uri(url)
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(form)
				.retrieve()
				.body(String.class);
			Map<String, Object> body = json == null ? null : this.jsonParser.parseMap(json);
			if (body == null) {
				throw new ProbeException("LinkedIn returned an unreadable response for the " + what + ".");
			}
			return body;
		}
		catch (ProbeException ex) {
			throw ex;
		}
		catch (RestClientResponseException ex) {
			// sanitized: never the body, never the secret/code (ADR-007)
			throw new ProbeException("LinkedIn rejected the " + what + " (HTTP " + ex.getStatusCode().value() + ").",
					ex);
		}
		catch (ResourceAccessException ex) {
			throw new ProbeException("LinkedIn OAuth host was unreachable or timed out.", ex);
		}
		catch (RuntimeException ex) {
			throw new ProbeException("LinkedIn returned an unreadable response for the " + what + ".", ex);
		}
	}

	private static String enc(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

}
