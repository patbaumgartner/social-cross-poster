package com.patbaumgartner.socialcrossposter.platform;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Platform-adapter deployment settings. {@code allowedInternalHosts} is the operator
 * allow-list for instance-based platforms (e.g. Mastodon): plain http is accepted only
 * for these hosts, and private/loopback addresses are otherwise denied by the shared
 * {@code SsrfHostRules} — the same policy as the outbound webhook guard (arc42 section
 * 8). Used by tests with 127.0.0.1. {@code linkedinApiBase} is the fixed LinkedIn REST
 * API base (a LinkedIn-scoped token must only ever be sent there); tests override it to a
 * local allow-listed server. {@code xApiBase} is the fixed X REST API base; tests
 * override it to a local allow-listed server.
 */
@ConfigurationProperties(prefix = "app.platforms")
public record PlatformProperties(List<String> allowedInternalHosts, int probeTimeoutMs,
		@DefaultValue("https://api.linkedin.com") String linkedinApiBase,
		@DefaultValue("https://api.twitter.com") String xApiBase) {

}
