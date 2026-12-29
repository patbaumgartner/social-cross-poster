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
 * Threads (Meta) OAuth 2.0 authorization-code flow. Threads uses Meta's Graph API which
 * requires a Meta Developer app with Threads product access. The owner registers an app
 * in the Meta Developer Portal (redirect URL {@code <publicBaseUrl>/oauth/callback}) and
 * configures its client credentials via {@code app.oauth.threads.client-id} /
 * {@code client-secret}.
 *
 * <p>
 * Scope {@code pages_show_list pages_manage_posts pages_read_engagement}: Requires
 * pages_show_list and pages_manage_posts for posting. The bean is stateless
 * ({@link OAuthFlow} contract).
 */
@Component
public class ThreadsOAuth implements OAuthFlow {

	public static final String SCOPES = "pages_show_list pages_manage_posts pages_read_engagement";

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	private final OauthProperties oauthProperties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public ThreadsOAuth(RestClient.Builder restClientBuilder, PlatformProperties properties,
			OauthProperties oauthProperties) {
		this.restClientBuilder = restClientBuilder;
		this.properties = properties;
		this.oauthProperties = oauthProperties;
	}

	@Override
	public String platform() {
		return ThreadsProbe.PLATFORM;
	}

	/**
	 * No dynamic registration exists — returns the configured, pre-registered app
	 * credentials; fails closed when they are not configured or when a non-blank host was
	 * entered that does not match the fixed OAuth base.
	 */
	@Override
	public ClientRegistration registerApp(String host, String redirectUri) {
		String base = "https://graph.facebook.com";
		if (host != null && !host.isBlank()) {
			String expected = ThreadsProbe.hostOf(base);
			if (!expected.equalsIgnoreCase(host.trim())) {
				throw new ProbeException("Threads OAuth uses the fixed host '" + expected
						+ "' — leave the host field empty or enter " + expected + ".");
			}
		}
		String clientId = this.oauthProperties.threads().clientId();
		String clientSecret = this.oauthProperties.threads().clientSecret();
		if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isBlank()) {
			throw new ProbeException(
					"Threads OAuth needs a registered app: set app.oauth.threads.client-id and app.oauth.threads.client-secret (create the app in the Meta Developer Portal with redirect URL "
							+ redirectUri + ").");
		}
		return new ClientRegistration(clientId, clientSecret);
	}

	@Override
	public String authorizeUrl(String host, String clientId, String redirectUri, String state) {
		return "https://www.facebook.com/v20.0/dialog/oauth?response_type=code" + "&client_id=" + enc(clientId)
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
		Map<String, Object> body = postForm("https://graph.facebook.com/v20.0/oauth/access_token", form,
				"token exchange");
		Object token = body.get("access_token");
		Object refreshToken = body.get("refresh_token");
		if (!(token instanceof String access) || access.isBlank()) {
			throw new ProbeException("Threads returned no access token for the authorization code.");
		}
		String refreshTokenStr = refreshToken instanceof String rt ? rt : null;
		return new TokenExchange(access, refreshTokenStr);
	}

	/**
	 * Threads stores a bare access token (no host prefix) — the post-callback probe
	 * expects exactly the pasted shape.
	 */
	@Override
	public String credentialForGrant(String host, String accessToken) {
		return accessToken;
	}

	/**
	 * Threads supports refresh tokens.
	 */
	@Override
	public boolean supportsRefresh() {
		return true;
	}

	@Override
	public TokenExchange refreshAccessToken(String host, String clientId, String clientSecret, String refreshToken) {
		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("grant_type", "fb_exchange_token");
		form.add("client_id", clientId);
		form.add("client_secret", clientSecret);
		form.add("fb_exchange_token", refreshToken);
		Map<String, Object> body = postForm("https://graph.facebook.com/v20.0/oauth/access_token", form,
				"token refresh");
		Object token = body.get("access_token");
		Object newRefreshToken = body.get("refresh_token");
		if (!(token instanceof String access) || access.isBlank()) {
			throw new ProbeException("Threads returned no access token for token refresh.");
		}
		String refreshTokenStr = newRefreshToken instanceof String rt ? rt : refreshToken;
		return new TokenExchange(access, refreshTokenStr);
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
				throw new ProbeException("Threads returned an unreadable response for the " + what + ".");
			}
			return body;
		}
		catch (ProbeException ex) {
			throw ex;
		}
		catch (RestClientResponseException ex) {
			throw new ProbeException("Threads rejected the " + what + " (HTTP " + ex.getStatusCode().value() + ").",
					ex);
		}
		catch (ResourceAccessException ex) {
			throw new ProbeException("Threads OAuth host was unreachable or timed out.", ex);
		}
		catch (RuntimeException ex) {
			throw new ProbeException("Threads returned an unreadable response for the " + what + ".", ex);
		}
	}

	private static String enc(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

}