package com.patbaumgartner.socialcrossposter.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.patbaumgartner.socialcrossposter.platform.PublishContext;
import com.patbaumgartner.socialcrossposter.platform.PublishOutcome;
import com.patbaumgartner.socialcrossposter.platform.PublishResult;

/**
 * Tests for X publisher stub implementation.
 */
class XPublisherTest {

	private final XPublisher xPublisher = new XPublisher(null, null);

	@Test
	void platform() {
		assertThat(xPublisher.platform()).isEqualTo("x");
	}

	@Test
	void supportsMediaUpload() {
		assertThat(xPublisher.supportsMediaUpload()).isTrue();
	}

	@Test
	void publishFailsClosed() {
		PublishResult result = xPublisher
			.publish(new PublishContext("test-credential", "test-target", "test text", "test:0", List.of()));
		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains(
				"X (Twitter) publishing not yet implemented - requires developer API access with proper credentials");
		assertThat(result.externalRef()).isNull();
	}

	@Test
	void parseTokenAcceptsValidToken() {
		assertThat(XPublisher.parseToken("valid-token")).isEqualTo("valid-token");
	}

	@Test
	void parseTokenRejectsEmptyToken() {
		assertThatThrownBy(() -> XPublisher.parseToken("")).isInstanceOf(ProbeException.class)
			.hasMessageContaining("<access-token>");
	}

	@Test
	void parseTokenRejectsNullToken() {
		assertThatThrownBy(() -> XPublisher.parseToken(null)).isInstanceOf(ProbeException.class)
			.hasMessageContaining("<access-token>");
	}

	@Test
	void parseTokenRejectsTokenWithSpaces() {
		assertThatThrownBy(() -> XPublisher.parseToken("token with spaces")).isInstanceOf(ProbeException.class)
			.hasMessageContaining("<access-token>");
	}

	@Test
	void generateIdempotencyKey() {
		String key1 = XPublisher.generateIdempotencyKey();
		String key2 = XPublisher.generateIdempotencyKey();
		assertThat(key1).isNotEmpty();
		assertThat(key1).hasSize(13);
		assertThat(key1).isEqualTo(key2); // Deterministic
	}

	@Test
	void validateMediaAcceptsValidImages() {
		List<MediaAttachment> validMedia = List
			.of(new MediaAttachment("test.jpg", "image/jpeg", "test".getBytes(), "Test image"));
		assertThat(xPublisher.validateMedia(validMedia)).isNull();
	}

	@Test
	void validateMediaRejectsTooManyImages() {
		List<MediaAttachment> tooManyMedia = List.of(new MediaAttachment("1.jpg", "image/jpeg", "a".getBytes(), ""),
				new MediaAttachment("2.jpg", "image/jpeg", "b".getBytes(), ""),
				new MediaAttachment("3.jpg", "image/jpeg", "c".getBytes(), ""),
				new MediaAttachment("4.jpg", "image/jpeg", "d".getBytes(), ""),
				new MediaAttachment("5.jpg", "image/jpeg", "e".getBytes(), ""));
		assertThat(xPublisher.validateMedia(tooManyMedia)).contains("at most 4 attachments");
	}

	@Test
	void validateMediaRejectsNonImage() {
		List<MediaAttachment> videoMedia = List.of(new MediaAttachment("test.mp4", "video/mp4", "test".getBytes(), ""));
		assertThat(xPublisher.validateMedia(videoMedia)).contains("limited to images");
	}

}