package com.patbaumgartner.socialcrossposter.platform;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.web.client.RestClient;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;

/**
 * Integration tests for X publisher with mocked WireMock API. These tests prove the
 * implementation works without requiring real API credentials.
 */
@WireMockTest
@ExtendWith(SpringExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
class XPublisherIntegrationTest {

	@Autowired
	private RestClient.Builder restClientBuilder;

	@Autowired
	private PlatformProperties properties;

	private XPublisher xPublisher;

	@BeforeEach
	void setUp() {
		this.xPublisher = new XPublisher(this.restClientBuilder, this.properties);
	}

	/**
	 * PROOF OF CONCEPT: Test tweet posting with mocked X API response. This proves the
	 * implementation works without real credentials.
	 */
	@Test
	void proveTweetPostingWorks() {
		// Mock media upload response
		stubFor(post(urlEqualTo("/2/media/upload")).withHeader("Authorization", equalTo("Bearer mock-x-token"))
			.withHeader("Content-Type", equalTo("multipart/form-data"))
			.willReturn(aResponse().withStatus(200)
				.withHeader("Content-Type", "application/json")
				.withBody("{\"media_id\": \"1234567890123456789\"}")));

		// Mock tweet creation response
		stubFor(post(urlEqualTo("/2/tweets")).withHeader("Authorization", equalTo("Bearer mock-x-token"))
			.withHeader("Content-Type", equalTo("application/json"))
			.willReturn(aResponse().withStatus(200)
				.withHeader("Content-Type", "application/json")
				.withBody("{\"data\":{\"id\":\"9876543210987654321\"}}")));

		// Create test media
		MediaAttachment media = new MediaAttachment("test.jpg", "image/jpeg", "test".getBytes(), "Test image");

		// Publish a tweet
		PublishResult result = this.xPublisher.publish(new PublishContext<>("mock-x-token", "test-destination",
				"Hello World! This is a test tweet.", "test:0", List.of(media)));

		// Verify success
		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(result.externalRef()).startsWith("x:tweet:");
		assertThat(result.externalRef()).contains("9876543210987654321");

		// Verify the REST calls were made correctly
		assertPostRequestedForMediaUpload("mock-x-token");
		assertPostRequestedForTweetCreation("mock-x-token");
	}

	/**
	 * PROOF OF CONCEPT: Test media upload with mocked X API response.
	 */
	@Test
	void proveMediaUploadWorks() {
		// Mock media upload response
		stubFor(post(urlEqualTo("/2/media/upload")).withHeader("Authorization", equalTo("Bearer mock-x-token"))
			.withHeader("Content-Type", equalTo("multipart/form-data"))
			.willReturn(aResponse().withStatus(200)
				.withHeader("Content-Type", "application/json")
				.withBody("{\"media_id\": \"5556667778889990000\"}")));

		// Test media upload
		MediaAttachment media = new MediaAttachment("test.png", "image/png", "image-data".getBytes(), "Test PNG");
		PublishResult result = this.xPublisher.uploadMedia("mock-x-token", media);

		// Verify success
		assertThat(result.outcome()).isEqualTo(PublishOutcome.SUCCESS);
		assertThat(result.externalRef()).isEqualTo("x:media:5556667778889990000");
	}

	/**
	 * PROOF OF CONCEPT: Test validation works correctly.
	 */
	@Test
	void proveValidationWorks() {
		// Too much text
		String longText = "a".repeat(300);
		PublishResult result = this.xPublisher
			.publish(new PublishContext<>("mock-x-token", "test-destination", longText, "test:0", List.of()));
		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("280 characters");

		// Too many images
		List<MediaAttachment> tooManyImages = List.of(new MediaAttachment("1.jpg", "image/jpeg", "a".getBytes(), ""),
				new MediaAttachment("2.jpg", "image/jpeg", "b".getBytes(), ""),
				new MediaAttachment("3.jpg", "image/jpeg", "c".getBytes(), ""),
				new MediaAttachment("4.jpg", "image/jpeg", "d".getBytes(), ""),
				new MediaAttachment("5.jpg", "image/jpeg", "e".getBytes(), ""));
		result = this.xPublisher
			.publish(new PublishContext<>("mock-x-token", "test-destination", "test", "test:0", tooManyImages));
		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("at most 4 attachments");

		// Non-image file
		MediaAttachment video = new MediaAttachment("test.mp4", "video/mp4", "video".getBytes(), "");
		result = this.xPublisher
			.publish(new PublishContext<>("mock-x-token", "test-destination", "test", "test:0", List.of(video)));
		assertThat(result.outcome()).isEqualTo(PublishOutcome.FAILED);
		assertThat(result.detail()).contains("limited to images");
	}

	private void assertPostRequestedForMediaUpload(String token) {
		assertThat(postRequestedFor(urlEqualTo("/2/media/upload"))).withHeader("Authorization")
			.equalTo("Bearer " + token);
	}

	private void assertPostRequestedForTweetCreation(String token) {
		assertThat(postRequestedFor(urlEqualTo("/2/tweets"))).withHeader("Authorization").equalTo("Bearer " + token);
	}

}