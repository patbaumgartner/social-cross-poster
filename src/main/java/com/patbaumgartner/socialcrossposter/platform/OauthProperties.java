package com.patbaumgartner.socialcrossposter.platform;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * OAuth deployment settings (UC-02 third slice). {@code publicBaseUrl} is the public base
 * URL of this deployment as reachable by the owner's browser and the provider — the OAuth
 * redirect URI is {@code <publicBaseUrl>/oauth/callback}. {@code
 * grantTtl} bounds how long a started grant stays valid (default 10 minutes).
 */
@ConfigurationProperties(prefix = "app.oauth")
public record OauthProperties(String publicBaseUrl, Duration grantTtl) {

	public OauthProperties {
		if (publicBaseUrl == null || publicBaseUrl.isBlank()) {
			publicBaseUrl = "http://localhost:8080";
		}
		if (grantTtl == null || grantTtl.isNegative() || grantTtl.isZero()) {
			grantTtl = Duration.ofMinutes(10);
		}
	}

}
