package com.patbaumgartner.socialcrossposter.platform;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link MastodonMentionContract} (UC-05 Mastodon slice, ADR-003 point 6): a
 * full {@code user@instance} handle (or handle + host split form) is a NATIVE
 * {@code @user@instance} mention; anything else falls back to the display name with a
 * note, and no identifier is ever invented.
 */
class MastodonMentionContractTest {

	private final MastodonMentionContract contract = new MastodonMentionContract();

	@Test
	void fullHandleInOneFieldIsNative() {
		MentionResolution r = this.contract
			.resolve(new MentionCandidate("alice@mastodon.social", "", "handle", null, false), "Alice");
		assertThat(r.status()).isEqualTo(MentionStatus.NATIVE);
		assertThat(r.text()).isEqualTo("@alice@mastodon.social");
	}

	@Test
	void leadingAtAndSplitHandlePlusHostAreNative() {
		assertThat(this.contract.resolve(new MentionCandidate("@bob", "fosstodon.org", "handle", null, false), "Bob")
			.text()).isEqualTo("@bob@fosstodon.org");
	}

	@Test
	void nonHandleIdentityOrInvalidShapeFallsBackToDisplayName() {
		MentionResolution r = this.contract
			.resolve(new MentionCandidate("urn:li:person:123", "", "urn", "urn:li:person:123", true), "Alice");
		assertThat(r.status()).isEqualTo(MentionStatus.FALLBACK);
		assertThat(r.text()).isEqualTo("Alice");
		assertThat(r.note()).contains("no native mention");
		MentionResolution badHost = this.contract
			.resolve(new MentionCandidate("alice", "not a host!!", "handle", null, false), "Alice");
		assertThat(badHost.status()).isEqualTo(MentionStatus.FALLBACK);
	}

}
