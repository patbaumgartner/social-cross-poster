package com.patbaumgartner.socialcrossposter.platform;

import java.util.Map;
import java.util.Set;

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
 * Mastodon remote actor (UC-08 second slice, ADR-001, ADR-015; docs/platforms/README.md):
 * verified edit/delete of an already published status through the instance API {@code PUT
 * /api/v1/statuses/{id}} (form {@code status}) and {@code DELETE /api/v1/statuses/{id}}.
 * The remote post is addressed by the delivery's confirmed external ref
 * ({@code mastodon:status:<id>}); the instance host + token are parsed from the stored
 * pasted credential and re-validated with the shared SSRF host rules on every call
 * ({@link MastodonCredentials}, arc42 §8), and the token travels only in the
 * Authorization header. HTTP 4xx is a confirmed FAILED, 5xx / transport is UNKNOWN (the
 * write may have happened — reconcile, never a blind repeat or a replacement
 * create-post), and response bodies and the token never appear in details (ADR-007). The
 * bean is stateless (PlatformRemoteActor contract).
 */
@Component
public class MastodonRemoteActor implements PlatformRemoteActor {

	public static final String PLATFORM = MastodonProbe.PLATFORM;

	/** External ref prefix written by {@link MastodonPublisher} on confirmed sends. */
	public static final String REF_PREFIX = "mastodon:status:";

	private final RestClient.Builder restClientBuilder;

	private final PlatformProperties properties;

	private final JsonParser jsonParser = JsonParserFactory.getJsonParser();

	public MastodonRemoteActor(RestClient.Builder restClientBuilder, PlatformProperties properties) {
		this.restClientBuilder = restClientBuilder;
		this.properties = properties;
	}

	@Override
	public String platform() {
		return PLATFORM;
	}

	@Override
	public Set<String> supportedActions() {
		return Set.of(ACTION_EDIT, ACTION_DELETE);
	}

	@Override
	public PublishResult execute(RemoteActionContext context) {
		MastodonCredentials.Parsed parsed;
		try {
			parsed = MastodonCredentials.parse(context.credential(), this.properties.allowedInternalHosts());
		}
		catch (ProbeException ex) {
			return PublishResult.failed(ex.getMessage());
		}
		String statusId = statusIdOf(context.externalRef());
		if (statusId == null) {
			return PublishResult.failed("The confirmed external reference is not a usable mastodon status id.");
		}
		boolean edit = ACTION_EDIT.equals(context.action());
		if (!edit && !ACTION_DELETE.equals(context.action())) {
			return PublishResult.failed("Unsupported remote action for mastodon.");
		}
		if (edit && (context.text() == null || context.text().isBlank())) {
			return PublishResult.failed("The replacement text must not be empty.");
		}
		String url = parsed.baseUrl() + "/api/v1/statuses/" + statusId;
		try {
			if (edit) {
				MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
				form.add("status", context.text());
				String json = this.restClientBuilder.clone()
					.requestFactory(requestFactory())
					.build()
					.put()
					.uri(url)
					.header(HttpHeaders.AUTHORIZATION, "Bearer " + parsed.token())
					.contentType(MediaType.APPLICATION_FORM_URLENCODED)
					.body(form)
					.retrieve()
					.body(String.class);
				Map<String, Object> body = json == null ? null : this.jsonParser.parseMap(json);
				Object id = body == null ? null : body.get("id");
				if (id == null) {
					return PublishResult.unknown("Mastodon did not return the edited status id.");
				}
			}
			else {
				this.restClientBuilder.clone()
					.requestFactory(requestFactory())
					.build()
					.delete()
					.uri(url)
					.header(HttpHeaders.AUTHORIZATION, "Bearer " + parsed.token())
					.retrieve()
					.toBodilessEntity();
			}
			return PublishResult.success(context.externalRef());
		}
		catch (RestClientResponseException ex) {
			// sanitized: never the body, never the token (ADR-007)
			int status = ex.getStatusCode().value();
			String action = edit ? "edit" : "delete";
			if (status >= 400 && status < 500) {
				return PublishResult.failed("Mastodon instance rejected the " + action + " (HTTP " + status + ").");
			}
			return PublishResult.unknown("Mastodon " + action + " could not be confirmed (HTTP " + status + ").");
		}
		catch (ResourceAccessException ex) {
			return PublishResult.unknown("Mastodon instance could not be reached or did not answer in time.");
		}
		catch (RuntimeException ex) {
			return PublishResult.unknown("Mastodon instance returned an unreadable response.");
		}
	}

	/** Extracts the status id from a {@code mastodon:status:<id>} external ref. */
	static String statusIdOf(String externalRef) {
		if (externalRef == null || !externalRef.startsWith(REF_PREFIX)) {
			return null;
		}
		String id = externalRef.substring(REF_PREFIX.length());
		return id.matches("[A-Za-z0-9]+") ? id : null;
	}

	private SimpleClientHttpRequestFactory requestFactory() {
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(this.properties.probeTimeoutMs());
		factory.setReadTimeout(this.properties.probeTimeoutMs());
		return factory;
	}

}
