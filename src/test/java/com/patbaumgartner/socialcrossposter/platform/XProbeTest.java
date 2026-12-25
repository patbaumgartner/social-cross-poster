package com.patbaumgartner.socialcrossposter.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

class XProbeTest {

	private final XProbe xProbe = new XProbe();

	@Test
	void platform() {
		assertThat(xProbe.platform()).isEqualTo("x");
	}

	@Test
	void supportedModes() {
		assertThat(xProbe.supportedModes()).containsExactlyInAnyOrder("oauth", "bearer");
	}

	@Test
	void oauthSupported() {
		assertThat(xProbe.oauthSupported()).isTrue();
	}

	@Test
	void probeFailsClosed() {
		assertThatThrownBy(() -> xProbe.probe("oauth", "test-token")).isInstanceOf(ProbeException.class)
			.hasMessageContaining("X (Twitter) probe not yet implemented");
	}

}