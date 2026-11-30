package com.patbaumgartner.socialcrossposter.ai;

import java.util.List;
import java.util.Map;

import org.springframework.boot.json.JsonParser;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/**
 * Initial {@link AiProvider} implementation (ADR-014): OpenAI Responses API, foreground
 * stateless requests with {@code store: false} (not a zero-retention promise — provider
 * abuse-monitoring and model policies still apply). The endpoint is deployment-configured
 * only ({@link AiProperties#endpoint()}, arc42 section 8 — never user input), the API key
 * travels solely in the Authorization header of this one call and never appears in
 * exceptions or logs, and input/output size plus duration are bounded
 * ({@link AiDispatchService#MAX_INPUT_CHARS}, {@link AiProperties#maxOutputTokens()},
 * {@link AiProperties#timeoutMs()}). JSON is hand-rolled for the request and parsed via
 * spring-boot's dependency-free BasicJsonParser — the app deliberately carries no JSON
 * library (same pattern as the webhook payloads). HTTP 4xx is a clear rejection (FAILED,
 * no charge assumed); timeouts/5xx/unparseable responses are UNKNOWN and keep the
 * reservation.
 */
@Component
public class ResponsesAiProvider implements AiProvider {

	private final RestClient restClient;

	private final AiProperties properties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public ResponsesAiProvider(RestClient.Builder builder, AiProperties properties) {
		this.properties = properties;
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(properties.timeoutMs());
		factory.setReadTimeout(properties.timeoutMs());
		this.restClient = builder.clone().requestFactory(factory).build();
	}

	@Override
	public AiProviderResult dispatch(String endpoint, String apiKey, String model, AiCall call) {
		String url = endpoint + "/v1/responses";
		String body = requestJson(model, call);
		final String json;
		try {
			json = this.restClient.post()
				.uri(url)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
				.contentType(MediaType.APPLICATION_JSON)
				.body(body)
				.retrieve()
				.body(String.class);
		}
		catch (HttpClientErrorException ex) {
			// clear 4xx rejection: sanitized, no key/body/provider detail
			throw new AiProviderException(AiProviderException.Kind.REJECTED,
					"the provider rejected the request (HTTP " + ex.getStatusCode().value() + ")");
		}
		catch (HttpServerErrorException ex) {
			throw new AiProviderException(AiProviderException.Kind.UNKNOWN,
					"the provider returned HTTP " + ex.getStatusCode().value());
		}
		catch (ResourceAccessException ex) {
			throw new AiProviderException(AiProviderException.Kind.UNKNOWN,
					"the provider was unreachable or timed out");
		}
		catch (RuntimeException ex) {
			throw new AiProviderException(AiProviderException.Kind.UNKNOWN, "the provider response could not be read");
		}
		return parse(json);
	}

	/**
	 * Prompt template v1 (ADR-014 editing contract step 2): only selected content plus
	 * minimal workspace context; never secrets, connection metadata or other workspaces.
	 */
	private static String systemInstructions(AiCall call) {
		StringBuilder sb = new StringBuilder();
		sb.append("You are a text assistant for social-media posts. Action: ")
			.append(call.action().label())
			.append(". Target language: ")
			.append(call.language())
			.append(". ");
		if (call.brandVoice() != null && !call.brandVoice().isBlank()) {
			sb.append("Brand voice: ").append(call.brandVoice()).append(". ");
		}
		if (call.eventFacts() != null && !call.eventFacts().isBlank()) {
			sb.append("Protected event facts (authoritative anchors — never alter dates, names or URLs): ")
				.append(call.eventFacts())
				.append(". ");
		}
		sb.append("Return only the resulting text, no commentary. Text-only: do not invent facts, links, "
				+ "mentions or claims, and do not alter factual anchors.");
		return sb.toString();
	}

	private String requestJson(String model, AiCall call) {
		StringBuilder json = new StringBuilder(1024);
		json.append('{');
		field(json, "model", model).append(',');
		json.append("\"input\":[");
		message(json, "system", systemInstructions(call)).append(',');
		message(json, "user", call.selectedText());
		json.append("],");
		json.append("\"store\":false,");
		json.append("\"max_output_tokens\":").append(this.properties.maxOutputTokens());
		json.append('}');
		return json.toString();
	}

	private static StringBuilder message(StringBuilder json, String role, String content) {
		return json.append("{\"role\":\"")
			.append(role)
			.append("\",\"content\":\"")
			.append(escape(content))
			.append("\"}");
	}

	private static StringBuilder field(StringBuilder json, String name, String value) {
		return json.append('"').append(name).append("\":\"").append(escape(value)).append('"');
	}

	/** JSON string escaping (same rules as the webhook payload writer). */
	private static String escape(String s) {
		StringBuilder out = new StringBuilder(s.length() + 8);
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			switch (c) {
				case '"' -> out.append("\\\"");
				case '\\' -> out.append("\\\\");
				case '\n' -> out.append("\\n");
				case '\r' -> out.append("\\r");
				case '\t' -> out.append("\\t");
				default -> {
					if (c < 0x20) {
						out.append(String.format("\\u%04x", (int) c));
					}
					else {
						out.append(c);
					}
				}
			}
		}
		return out.toString();
	}

	private AiProviderResult parse(String json) {
		final Map<String, Object> root;
		try {
			root = this.jsonParser.parseMap(json == null ? "" : json);
		}
		catch (Exception ex) {
			throw new AiProviderException(AiProviderException.Kind.UNKNOWN,
					"the provider response could not be parsed");
		}
		Object textObj = root.get("output_text");
		String text = textObj instanceof String s ? s : null;
		if (text == null && root.get("output") instanceof List<?> output) {
			StringBuilder sb = new StringBuilder();
			for (Object block : output) {
				if (block instanceof Map<?, ?> blockMap && blockMap.get("content") instanceof List<?> content) {
					for (Object part : content) {
						if (part instanceof Map<?, ?> partMap && partMap.get("text") instanceof String t) {
							sb.append(t);
						}
					}
				}
			}
			text = sb.toString();
		}
		if (text == null || text.isBlank()) {
			throw new AiProviderException(AiProviderException.Kind.UNKNOWN, "the provider returned an empty response");
		}
		long inputTokens = -1;
		long outputTokens = -1;
		if (root.get("usage") instanceof Map<?, ?> usage) {
			inputTokens = number(usage.get("input_tokens"));
			outputTokens = number(usage.get("output_tokens"));
		}
		if (inputTokens < 0 || outputTokens < 0) {
			// usage not reported: caller reconciles conservatively against the
			// reservation
			inputTokens = -1;
			outputTokens = -1;
		}
		return new AiProviderResult(text, inputTokens, outputTokens);
	}

	private static long number(Object value) {
		return value instanceof Number n ? n.longValue() : -1;
	}

}
