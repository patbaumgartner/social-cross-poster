package com.patbaumgartner.socialcrossposter.platform;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class XPublisherTest {

	private final XPublisher xPublisher = new XPublisher();

	@Test
	void platform() {
		assertThat(xPublisher.platform()).isEqualTo("x");
	}

	@Test
	void publishFailsClosed() {
		PublishResult result = xPublisher
			.publish(new PublishContext("test-credential", "test-target", "test text", "test:0", List.of()));
		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("X (Twitter) publishing not yet implemented");
		assertThat(result.externalRef()).isNull();
	}

}