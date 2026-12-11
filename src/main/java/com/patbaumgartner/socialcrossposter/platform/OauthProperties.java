package com.patbaumgartner.socialcrossposter.platform;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * OAuth deployment settings (UC-02 third slice, UC-02 seventh slice — LinkedIn OAuth).
 * {@code publicBaseUrl} is the public base URL of this deployment as reachable by the
 * owner's browser and the provider — the OAuth redirect URI is {@code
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
 */
@ConfigurationProperties(prefix = "app.oauth")
public record OauthProperties(String publicBaseUrl, Duration grantTtl, Linkedin linkedin) {

	/**
	 * Pre-registered LinkedIn app credentials + fixed OAuth base (UC-02 seventh slice).
	 */
	public record Linkedin(String clientId, String clientSecret, String baseUrl) {

		public Linkedin {
			if (baseUrl == null || baseUrl.isBlank()) {
				baseUrl = "https://www.linkedin.com";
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
	}

}
