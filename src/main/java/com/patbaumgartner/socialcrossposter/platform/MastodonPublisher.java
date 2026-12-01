package com.patbaumgartner.socialcrossposter.platform;

import java.util.Map;

import org.springframework.boot.json.JsonParser;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * Mastodon text publisher (UC-05 continuation of the UC-02 second slice, ADR-001,
 * ADR-015; docs/platforms/README.md). Posts the approved payload as a status via
 * {@code POST /api/v1/statuses} (form-urlencoded {@code status}) on the destination's
 * instance, with the access token solely in the Authorization header and the
 * workspace-scoped idempotency key in Mastodon's {@code Idempotency-Key} header, so a
 * retried UNKNOWN write is deduplicated provider-side. The instance host and token are
 * parsed from the stored pasted credential and re-validated with the shared SSRF host
 * rules (arc42 §8) on every publish. HTTP 4xx is a confirmed FAILED, 5xx/transport/
 * unparseable responses are UNKNOWN (the write may have happened); response bodies and
 * the token never appear in details (ADR-007). Media is not supported yet: the platform
 * reports {@code supportsMediaUpload() == false} and has no import grants, so media
 * deliveries stop at NEEDS_REVIEW before this publisher runs (fail-closed, ADR-008). Text
 * is bounded by {@link MastodonTextRules} (500 chars, conservative catalog value).
 */
@Component
public class MastodonPublisher implements PlatformPublisher {

	public static final String PLATFORM = MastodonProbe.PLATFORM;

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public MastodonPublisher(RestClient.Builder restClientBuilder, PlatformProperties properties) {
		this.restClientBuilder = restClientBuilder;
		this.properties = properties;
	}

	@Override
	public String platform() {
		return PLATFORM;
	}

	@Override
	public boolean supportsMediaUpload() {
		return false;
	}

	@Override
	public PublishResult publish(PublishContext context) {
		MastodonCredentials.Parsed parsed;
		try {
			parsed = MastodonCredentials.parse(context.credential(), this.properties.allowedInternalHosts());
		}
		catch (ProbeException ex) {
			return PublishResult.failed(ex.getMessage());
		}
		String text = context.text() == null ? "" : context.text();
		if (text.length() > MastodonTextRules.MAX_TEXT_LENGTH) {
			return PublishResult.failed("Mastodon statuses are limited to " + MastodonTextRules.MAX_TEXT_LENGTH
					+ " characters (conservative catalog limit); this text is " + text.length() + ".");
		}
		if (!context.media().isEmpty() || !context.importSources().isEmpty()) {
			return PublishResult
				.failed("Mastodon media is not wired yet — review required (no upload/import adapter).");
		}
		MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
		form.add("status", text);
		try {
			String json = this.restClientBuilder.clone()
				.requestFactory(requestFactory())
				.build()
				.post()
				.uri(parsed.baseUrl() + "/api/v1/statuses")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + parsed.token())
				.header("Idempotency-Key", context.idempotencyKey() == null ? "" : context.idempotencyKey())
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(form)
				.retrieve()
				.body(String.class);
			Map<String, Object> body = json == null ? null : this.jsonParser.parseMap(json);
			Object id = body == null ? null : body.get("id");
			if (id == null) {
				return PublishResult.unknown("Mastodon did not return a status id.");
			}
			return PublishResult.success("mastodon:status:" + id);
		}
		catch (RestClientResponseException ex) {
			// sanitized: never the body, never the token (ADR-007)
			int status = ex.getStatusCode().value();
			if (status >= 400 && status < 500) {
				return PublishResult.failed("Mastodon instance rejected the status (HTTP " + status + ").");
			}
			return PublishResult.unknown("Mastodon write could not be confirmed (HTTP " + status + ").");
		}
		catch (ResourceAccessException ex) {
			return PublishResult.unknown("Mastodon instance could not be reached or did not answer in time.");
		}
		catch (RuntimeException ex) {
			return PublishResult.unknown("Mastodon instance returned an unreadable response.");
		}
	}

	private org.springframework.http.client.ClientHttpRequestFactory requestFactory() {
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(this.properties.probeTimeoutMs());
		factory.setReadTimeout(this.properties.probeTimeoutMs());
		return factory;
	}

}
