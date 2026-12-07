package com.patbaumgartner.socialcrossposter.platform;

/**
 * Server-side OAuth 2.0 authorization-code flow for one platform (UC-02 third slice,
 * ADR-006). Implementations are stateless beans: every method takes the instance
 * {@code host} as user input and validates it with the shared SSRF host rules on every
 * call (fresh DNS resolution — DNS-rebinding safe, arc42 section 8), never log secrets,
 * and throw sanitized {@link ProbeException}s that never contain tokens or response
 * bodies. The grant state itself (state token, workspace binding, single-use claim) is
 * owned by the accounts layer — this interface only speaks to the provider.
 */
public interface OAuthFlow {

	/** Platform key, e.g. {@code mastodon}. */
	String platform();

	/**
	 * Registers a client application on the instance (documented
	 * {@code POST /api/v1/apps} for Mastodon) and returns the client credentials.
	 * @throws ProbeException sanitized when the host is rejected or the instance refuses
	 * the registration
	 */
	ClientRegistration registerApp(String host, String redirectUri);

	/** Builds the provider authorize URL the owner's browser is sent to. */
	String authorizeUrl(String host, String clientId, String redirectUri, String state);

	/**
	 * Exchanges the authorization {@code code} for an access token (documented
	 * {@code POST /oauth/token} for Mastodon).
	 * @return the access token (handled as a secret from here on, ADR-007)
	 * @throws ProbeException sanitized when the exchange is rejected
	 */
	String exchangeCode(String host, String clientId, String clientSecret, String code, String redirectUri);

	/** App registration credentials of one instance (client secret is a secret). */
	record ClientRegistration(String clientId, String clientSecret) {
	}

}
