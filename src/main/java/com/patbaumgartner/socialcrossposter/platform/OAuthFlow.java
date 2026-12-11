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
	 * Exchanges the authorization {@code code} for tokens (documented
	 * {@code POST /oauth/token} for Mastodon).
	 * @return the access token (handled as a secret from here on, ADR-007) plus the
	 * refresh token when the grant issues one (UC-02 fifth slice)
	 * @throws ProbeException sanitized when the exchange is rejected
	 */
	TokenExchange exchangeCode(String host, String clientId, String clientSecret, String code, String redirectUri);

	/**
	 * The stored credential shape for a completed grant (UC-02 seventh slice): the
	 * default is {@code "<host> <access-token>"} (Mastodon); platforms whose pasted
	 * credential is a bare token (LinkedIn) override this to return only the access
	 * token, so the post-callback probe sees exactly the pasted shape.
	 */
	default String credentialForGrant(String host, String accessToken) {
		return (host == null ? "" : host) + " " + accessToken;
	}

	/**
	 * Whether this flow can refresh an expired access token (UC-02 alternative flow 2).
	 * Defaults to {@code false} — platforms without a refresh grant reconnect manually.
	 */
	default boolean supportsRefresh() {
		return false;
	}

	/**
	 * Refreshes an expired access token via the stored refresh token
	 * ({@code grant_type=refresh_token}); only wired when {@link #supportsRefresh()}.
	 * @return the new access token plus the replacement refresh token when the provider
	 * rotates it (otherwise the stored one stays valid)
	 * @throws ProbeException sanitized when the refresh is rejected
	 */
	default TokenExchange refreshAccessToken(String host, String clientId, String clientSecret, String refreshToken) {
		throw new ProbeException("Platform '" + platform() + "' does not support token refresh — reconnect instead.");
	}

	/** App registration credentials of one instance (client secret is a secret). */
	record ClientRegistration(String clientId, String clientSecret) {
	}

	/** Tokens returned by {@link #exchangeCode} / {@link #refreshAccessToken}. */
	record TokenExchange(String accessToken, String refreshToken) {
	}

}
