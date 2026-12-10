package com.patbaumgartner.socialcrossposter.platform;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link BlueskyMentionContract} (UC-05 Bluesky slice, ADR-003 point 6): a
 * Bluesky handle identity yields a NATIVE {@code @handle} mention (DID facet resolved at
 * publish time by the publisher); anything else falls back to the display name and never
 * invents an identifier.
 */
class BlueskyMentionContractTest {

	private final BlueskyMentionContract contract = new BlueskyMentionContract();

	@Test
	void handleIdentityYieldsNativeMention() {
		MentionResolution resolution = this.contract.resolve(
				new MentionCandidate("alice.bsky.social", "", "handle", "alice.bsky.social", false), "Alice Example");
		assertThat(resolution.status()).isEqualTo(MentionStatus.NATIVE);
		assertThat(resolution.text()).isEqualTo("@alice.bsky.social");
		assertThat(resolution.note()).contains("DID facet");
	}

	@Test
	void atPrefixedHandleIsNormalized() {
		MentionResolution resolution = this.contract
			.resolve(new MentionCandidate("@alice.bsky.social", "", "none", null, false), "Alice Example");
		assertThat(resolution.status()).isEqualTo(MentionStatus.NATIVE);
		assertThat(resolution.text()).isEqualTo("@alice.bsky.social");
	}

	@Test
	void nonHandleIdentitiesFallBackToDisplayName() {
		MentionResolution resolution = this.contract.resolve(
				new MentionCandidate("alice@example.org", "", "email", "alice@example.org", true), "Alice Example");
		assertThat(resolution.status()).isEqualTo(MentionStatus.FALLBACK);
		assertThat(resolution.text()).isEqualTo("Alice Example");
		assertThat(resolution.note()).contains("not a Bluesky handle");
	}

}
