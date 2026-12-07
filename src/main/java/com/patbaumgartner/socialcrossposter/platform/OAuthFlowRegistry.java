package com.patbaumgartner.socialcrossposter.platform;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import org.springframework.stereotype.Component;

/**
 * Registry of the available {@link OAuthFlow}s, keyed by platform — the OAuth twin of
 * {@link PlatformRegistry}. Only platforms with a verified OAuth adapter are offered in
 * the UI (ADR-006).
 */
@Component
public class OAuthFlowRegistry {

	private final List<OAuthFlow> flows;

	public OAuthFlowRegistry(List<OAuthFlow> flows) {
		this.flows = List.copyOf(flows);
	}

	public Map<String, OAuthFlow> all() {
		Map<String, OAuthFlow> byPlatform = new TreeMap<>();
		for (OAuthFlow flow : this.flows) {
			if (flow.platform() == null || flow.platform().isBlank()) {
				continue;
			}
			if (byPlatform.put(flow.platform(), flow) != null) {
				throw new IllegalStateException("Duplicate OAuthFlow for platform " + flow.platform());
			}
		}
		return byPlatform;
	}

	public Optional<OAuthFlow> find(String platform) {
		return Optional.ofNullable(all().get(platform));
	}

}
