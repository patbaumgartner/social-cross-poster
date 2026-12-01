package com.patbaumgartner.socialcrossposter.platform;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Platform-adapter deployment settings. {@code allowedInternalHosts} is the operator
 * allow-list for instance-based platforms (e.g. Mastodon): plain http is accepted only
 * for these hosts, and private/loopback addresses are otherwise denied by the shared
 * {@code SsrfHostRules} — the same policy as the outbound webhook guard (arc42 section
 * 8). Used by tests with 127.0.0.1.
 */
@ConfigurationProperties(prefix = "app.platforms")
public record PlatformProperties(List<String> allowedInternalHosts, int probeTimeoutMs) {

}
