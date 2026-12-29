package com.patbaumgartner.socialcrossposter.platform;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * OAuth deployment settings. {@code publicBaseUrl} is the public base URL of this
 * deployment as reachable by the owner's browser and the provider — the OAuth redirect
 * URI is {@code
 * <publicBaseUrl>/oauth/callback}. {@code grantTtl} bounds how long a started grant stays
 * valid (default 10 minutes).
 *
 * <p>
 * {@code linkedin} holds the pre-registered LinkedIn app credentials: LinkedIn has no
 * dynamic client registration, so the owner registers one app in the LinkedIn Developer
 * Portal (redirect URL {@code <publicBaseUrl>/oauth/callback}) and configures its client
 * id and secret here ({@code app.oauth.linkedin.client-id} / {@code client-secret}).
 * Without them the LinkedIn OAuth start fails closed. {@code baseUrl} is the fixed OAuth
 * host (default {@code https://www.linkedin.com}), SSRF-validated like every other host
 * (arc42 §8).
 *
 * <p>
 * {@code x} holds the pre-registered X (Twitter) app credentials: X has no dynamic client
 * registration, so the owner registers one app in the X Developer Portal (redirect URL
 * {@code <publicBaseUrl>/oauth/callback}) and configures its client id and secret here.
 * Without them the X OAuth start fails closed. {@code baseUrl} is the fixed OAuth host
 * (default {@code https://twitter.com}), SSRF-validated like every other host.
 *
 * <p>
 * {@code threads} holds the pre-registered Threads app credentials: Threads uses Meta's
 * Graph API which requires a Meta Developer app with Threads product access. The owner
 * registers one app in the Meta Developer Portal (redirect URL
 * {@code <publicBaseUrl>/oauth/callback}) and configures its client id and secret.
 * Without them the Threads OAuth start fails closed. {@code baseUrl} is the fixed OAuth
 * host (default {@code https://graph.facebook.com}).
 */
@ConfigurationProperties(prefix = "app.oauth")
public record OauthProperties(String publicBaseUrl, Duration grantTtl, Linkedin linkedin, X x, Threads threads) {

	/**
	 * Pre-registered LinkedIn app credentials + fixed OAuth base.
	 */
	public record Linkedin(String clientId, String clientSecret, String baseUrl) {

		public Linkedin {
			if (baseUrl == null || baseUrl.isBlank()) {
				baseUrl = "https://www.linkedin.com";
			}
		}

	}

	/**
	 * Pre-registered X (Twitter) app credentials + fixed OAuth base.
	 */
	public record X(String clientId, String clientSecret, String baseUrl) {

		public X {
			if (baseUrl == null || baseUrl.isBlank()) {
				baseUrl = "https://twitter.com";
			}
		}

	}

	/**
	 * Pre-registered Threads app credentials + fixed OAuth base.
	 */
	public record Threads(String clientId, String clientSecret, String baseUrl) {

		public Threads {
			if (baseUrl == null || baseUrl.isBlank()) {
				baseUrl = "https://graph.facebook.com";
			}
		}

	}

	public OauthProperties {
		if (publicBaseUrl == null || publicBaseUrl.isBlank()) {
			publicBaseUrl = "http://localhost:8080";
		}
		if (grantTtl == null || grantTtl.isNegative() || grantTtl.isZero()) {
			grantTtl = Duration.ofMinutes(10);
		}
		if (linkedin == null) {
			linkedin = new Linkedin(null, null, null);
		}
		if (x == null) {
			x = new X(null, null, null);
		}
		if (threads == null) {
			threads = new Threads(null, null, null);
		}
	}

	/**
	 * Legacy constructor for backward compatibility without X and Threads support.
	 */
	public OauthProperties(String publicBaseUrl, Duration grantTtl, Linkedin linkedin) {
		this(publicBaseUrl, grantTtl, linkedin, new X(null, null, null), new Threads(null, null, null));
	}

}