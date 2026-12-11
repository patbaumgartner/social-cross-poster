package com.patbaumgartner.socialcrossposter.platform;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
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

/**
 * Mastodon OAuth 2.0 authorization-code flow (UC-02 third slice, ADR-006): registers a
 * client app on the instance ({@code POST /api/v1/apps}), builds the
 * {@code /oauth/authorize} URL, and exchanges the returned code at {@code POST
 * /oauth/token}. Every method re-validates the user-supplied instance host with the
 * shared SSRF rules and a fresh DNS resolution (DNS-rebinding safe, arc42 section 8),
 * uses bounded timeouts, sends secrets only in the request body/headers of the one call
 * that needs them, and throws sanitized {@link ProbeException}s that never contain
 * tokens, codes or response bodies (ADR-007). The bean is stateless ({@link OAuthFlow}
 * contract).
 */
@Component
public class MastodonOAuth implements OAuthFlow {

	public static final String SCOPES = "read write";

	private static final String CLIENT_NAME = "Social Cross-Poster";

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	private final OauthProperties oauthProperties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public MastodonOAuth(RestClient.Builder restClientBuilder, PlatformProperties properties,
			OauthProperties oauthProperties) {
		this.restClientBuilder = restClientBuilder;
		this.properties = properties;
		this.oauthProperties = oauthProperties;
	}

	@Override
	public String platform() {
		return MastodonProbe.PLATFORM;
	}

	@Override
	public ClientRegistration registerApp(String host, String redirectUri) {
		MastodonCredentials.ValidatedHost instance = MastodonCredentials.validateHost(host,
				this.properties.allowedInternalHosts());
		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("client_name", CLIENT_NAME);
		form.add("redirect_uris", redirectUri);
		form.add("scopes", SCOPES);
		form.add("website", this.oauthProperties.publicBaseUrl());
		Map<String, Object> body = postForm(instance.baseUrl() + "/api/v1/apps", form, "app registration");
		Object clientId = body.get("client_id");
		Object clientSecret = body.get("client_secret");
		if (!(clientId instanceof String id) || id.isBlank() || !(clientSecret instanceof String secret)
				|| secret.isBlank()) {
			throw new ProbeException("Mastodon instance returned an incomplete app registration.");
		}
		return new ClientRegistration(id, secret);
	}

	@Override
	public String authorizeUrl(String host, String clientId, String redirectUri, String state) {
		MastodonCredentials.ValidatedHost instance = MastodonCredentials.validateHost(host,
				this.properties.allowedInternalHosts());
		return instance.baseUrl() + "/oauth/authorize?response_type=code" + "&client_id=" + enc(clientId)
				+ "&redirect_uri=" + enc(redirectUri) + "&scope=" + enc(SCOPES) + "&state=" + enc(state);
	}

	@Override
	public boolean supportsRefresh() {
		return true;
	}

	@Override
	public TokenExchange exchangeCode(String host, String clientId, String clientSecret, String code,
			String redirectUri) {
		MastodonCredentials.ValidatedHost instance = MastodonCredentials.validateHost(host,
				this.properties.allowedInternalHosts());
		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("grant_type", "authorization_code");
		form.add("code", code);
		form.add("client_id", clientId);
		form.add("client_secret", clientSecret);
		form.add("redirect_uri", redirectUri);
		form.add("scope", SCOPES);
		return tokenExchange(postForm(instance.baseUrl() + "/oauth/token", form, "token exchange"));
	}

	/**
	 * UC-02 fifth slice: refreshes an expired access token via
	 * {@code grant_type=refresh_token}; the provider may rotate the refresh token, in
	 * which case the new one is returned (the caller persists it).
	 */
	@Override
	public TokenExchange refreshAccessToken(String host, String clientId, String clientSecret, String refreshToken) {
		MastodonCredentials.ValidatedHost instance = MastodonCredentials.validateHost(host,
				this.properties.allowedInternalHosts());
		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("grant_type", "refresh_token");
		form.add("refresh_token", refreshToken);
		form.add("client_id", clientId);
		form.add("client_secret", clientSecret);
		form.add("scope", SCOPES);
		return tokenExchange(postForm(instance.baseUrl() + "/oauth/token", form, "token refresh"));
	}

	private static TokenExchange tokenExchange(Map<String, Object> body) {
		Object token = body.get("access_token");
		if (!(token instanceof String access) || access.isBlank()) {
			throw new ProbeException("Mastodon instance returned no access token.");
		}
		Object refresh = body.get("refresh_token");
		return new TokenExchange(access, refresh instanceof String r && !r.isBlank() ? r : null);
	}

	private Map<String, Object> postForm(String url, MultiValueMap<String, String> form, String what) {
		try {
			String json = this.restClientBuilder.clone()
				.requestFactory(requestFactory())
				.build()
				.post()
				.uri(url)
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(form)
				.retrieve()
				.body(String.class);
			Map<String, Object> body = json == null ? null : this.jsonParser.parseMap(json);
			if (body == null) {
				throw new ProbeException("Mastodon instance returned an unreadable response for the " + what + ".");
			}
			return body;
		}
		catch (ProbeException ex) {
			throw ex;
		}
		catch (RestClientResponseException ex) {
			// sanitized: never the body, never the secret/code (ADR-007)
			throw new ProbeException(
					"Mastodon instance rejected the " + what + " (HTTP " + ex.getStatusCode().value() + ").", ex);
		}
		catch (ResourceAccessException ex) {
			throw new ProbeException("Mastodon instance was unreachable or timed out.", ex);
		}
		catch (RuntimeException ex) {
			throw new ProbeException("Mastodon instance returned an unreadable response for the " + what + ".", ex);
		}
	}

	private org.springframework.http.client.ClientHttpRequestFactory requestFactory() {
		org.springframework.http.client.SimpleClientHttpRequestFactory factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(this.properties.probeTimeoutMs());
		factory.setReadTimeout(this.properties.probeTimeoutMs());
		return factory;
	}

	private static String enc(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

}
