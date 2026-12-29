package com.patbaumgartner.socialcrossposter.platform;

import java.net.InetAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.boot.json.JsonParser;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.http.HttpHeaders;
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
 * X (Twitter) OAuth 2.0 authorization-code flow. The owner registers a project in the X
 * Developer Portal (redirect URL {@code <publicBaseUrl>/oauth/callback}) and configures
 * its client credentials via {@code app.oauth.x.client-id} / {@code client-secret}
 * ({@link OauthProperties.X}); without them the start fails closed. The authorize URL is
 * built on the fixed OAuth base ({@code app.oauth.x.base-url} default
 * {@code https://twitter.com}) and the returned code is exchanged at {@code POST
 * {base}/2/oauth2/token}. That base host is validated with the shared
 * {@link SsrfHostRules} (fresh DNS per call, metadata/private/loopback denied unless
 * allow-listed; arc42 section 8).
 *
 * <p>
 * Scope {@code tweet.read tweet.write users.read offline.access}: {@code tweet.write} is
 * required to post, {@code offline.access} for refresh tokens. The bean is stateless
 * ({@link OAuthFlow} contract).
 */
@Component
public class XOAuth implements OAuthFlow {

	public static final String SCOPES = "tweet.read tweet.write users.read offline.access";

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	private final OauthProperties oauthProperties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public XOAuth(RestClient.Builder restClientBuilder, PlatformProperties properties,
			OauthProperties oauthProperties) {
		this.restClientBuilder = restClientBuilder;
		this.properties = properties;
		this.oauthProperties = oauthProperties;
	}

	@Override
	public String platform() {
		return XProbe.PLATFORM;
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
			String expected = XProbe.hostOf(base);
			if (!expected.equalsIgnoreCase(host.trim())) {
				throw new ProbeException("X OAuth uses the fixed host '" + expected
						+ "' — leave the host field empty or enter " + expected + ".");
			}
		}
		String clientId = this.oauthProperties.x().clientId();
		String clientSecret = this.oauthProperties.x().clientSecret();
		if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isBlank()) {
			throw new ProbeException(
					"X OAuth needs a registered app: set app.oauth.x.client-id and app.oauth.x.client-secret (create the app in the X Developer Portal with redirect URL "
							+ redirectUri + ").");
		}
		return new ClientRegistration(clientId, clientSecret);
	}

	@Override
	public String authorizeUrl(String host, String clientId, String redirectUri, String state) {
		return validatedOauthBase() + "/oauth2/authorize?response_type=code" + "&client_id=" + enc(clientId)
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
		Map<String, Object> body = postForm(validatedOauthBase() + "/2/oauth2/token", form, "token exchange");
		Object token = body.get("access_token");
		Object refreshToken = body.get("refresh_token");
		if (!(token instanceof String access) || access.isBlank()) {
			throw new ProbeException("X returned no access token for the authorization code.");
		}
		String refreshTokenStr = refreshToken instanceof String rt ? rt : null;
		return new TokenExchange(access, refreshTokenStr);
	}

	/**
	 * X stores a bare access token (no host prefix) — the post-callback probe expects
	 * exactly the pasted shape.
	 */
	@Override
	public String credentialForGrant(String host, String accessToken) {
		return accessToken;
	}

	/**
	 * X supports refresh tokens.
	 */
	@Override
	public boolean supportsRefresh() {
		return true;
	}

	@Override
	public TokenExchange refreshAccessToken(String host, String clientId, String clientSecret, String refreshToken) {
		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("grant_type", "refresh_token");
		form.add("refresh_token", refreshToken);
		form.add("client_id", clientId);
		form.add("client_secret", clientSecret);
		Map<String, Object> body = postForm(validatedOauthBase() + "/2/oauth2/token", form, "token refresh");
		Object token = body.get("access_token");
		Object newRefreshToken = body.get("refresh_token");
		if (!(token instanceof String access) || access.isBlank()) {
			throw new ProbeException("X returned no access token for token refresh.");
		}
		String refreshTokenStr = newRefreshToken instanceof String rt ? rt : refreshToken;
		return new TokenExchange(access, refreshTokenStr);
	}

	/**
	 * Validates the configured OAuth base with the shared {@link SsrfHostRules} (fresh
	 * DNS per call) and returns the usable {@code scheme://host[:port]} prefix — plain
	 * http only for allow-listed hosts (arc42 section 8).
	 */
	private String validatedOauthBase() {
		String raw = this.oauthProperties.x().baseUrl().replaceAll("/+$", "");
		String host = XProbe.hostOf(raw);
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
				.build()
				.post()
				.uri(url)
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(form)
				.retrieve()
				.body(String.class);
			Map<String, Object> body = json == null ? null : this.jsonParser.parseMap(json);
			if (body == null) {
				throw new ProbeException("X returned an unreadable response for the " + what + ".");
			}
			return body;
		}
		catch (ProbeException ex) {
			throw ex;
		}
		catch (RestClientResponseException ex) {
			// sanitized: never the body, never the client secret/code
			throw new ProbeException("X rejected the " + what + " (HTTP " + ex.getStatusCode().value() + ").", ex);
		}
		catch (ResourceAccessException ex) {
			throw new ProbeException("X OAuth host was unreachable or timed out.", ex);
		}
		catch (RuntimeException ex) {
			throw new ProbeException("X returned an unreadable response for the " + what + ".", ex);
		}
	}

	private static String enc(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

}