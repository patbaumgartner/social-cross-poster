package com.patbaumgartner.socialcrossposter.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Deployment configuration for the AI provider (ADR-014, arc42 section 8): bound from the
 * environment as APP_AI_ENDPOINT / APP_AI_REGION / APP_AI_TIMEOUT_MS /
 * APP_AI_MAX_OUTPUT_TOKENS. The endpoint is operator-configured only — never user or
 * workspace input — so no SSRF surface is introduced. {@code region} pins the provider's
 * data-residency region; when set, a workspace whose configured processing region differs
 * is rejected fail-closed (ADR-016). Empty means not pinned.
 */
@ConfigurationProperties(prefix = "app.ai")
public record AiProperties(String endpoint, String region, int timeoutMs, int maxOutputTokens, int suggestionTtlDays) {

}
