package com.patbaumgartner.socialcrossposter.ai;

/**
 * UC-16 provider port (ADR-014): provider abstraction with an initial OpenAI Responses
 * API implementation ({@link ResponsesAiProvider}); further providers plug in here.
 * Implementations must be stateless ({@code store: false}), foreground, bounded, and must
 * never leak the API key or bodies into exceptions or logs.
 */
public interface AiProvider {

	/**
	 * Sends one bounded request to the provider.
	 * @param endpoint deployment-configured base URL (arc42 section 8: never user input)
	 * @param apiKey the workspace's decrypted key — used for the call only, never logged
	 * @param model the workspace-configured model id
	 * @param call the bounded selected content + minimal context
	 * @throws AiProviderException with a sanitized message and a reconciliation
	 * {@link Kind}
	 */
	AiProviderResult dispatch(String endpoint, String apiKey, String model, AiCall call);

	/**
	 * Provider reply. {@code inputTokens}/{@code outputTokens} are the reported usage; a
	 * negative value means the provider did not report usage (reconciled conservatively
	 * against the reservation by the caller).
	 */
	record AiProviderResult(String text, long inputTokens, long outputTokens) {
	}

}
