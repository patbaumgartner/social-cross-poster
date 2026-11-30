package com.patbaumgartner.socialcrossposter.ai;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for {@link ResponsesAiProvider} (UC-16 second slice, ADR-014) against a real
 * local {@link HttpServer} on 127.0.0.1: the request is a stateless bounded Responses
 * call (POST {endpoint}/v1/responses, Bearer auth, {@code store:false},
 * {@code max_output_tokens}, escaped JSON body, never logging the key), the reply is
 * parsed from {@code output_text} (fallback: output blocks) plus reported usage, and
 * 4xx/5xx/unparseable/empty responses map to the sanitized REJECTED/UNKNOWN kinds.
 */
class ResponsesAiProviderTest {

	private record Captured(String method, String path, String authorization, String body) {
	}

	private record Stub(int status, String body) {
	}

	private HttpServer server;

	private int port;

	private final List<Captured> captured = new CopyOnWriteArrayList<>();

	private final AtomicReference<Stub> next = new AtomicReference<>(new Stub(200, "{}"));

	private ResponsesAiProvider provider;

	@BeforeEach
	void setUp() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.server.createContext("/", (exchange) -> {
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			this.captured.add(new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
					exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION), body));
			Stub stub = this.next.get();
			byte[] out = stub.body().getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
			exchange.sendResponseHeaders(stub.status(), out.length);
			exchange.getResponseBody().write(out);
			exchange.close();
		});
		this.server.start();
		this.port = this.server.getAddress().getPort();
		this.provider = new ResponsesAiProvider(RestClient.builder(),
				new AiProperties("http://127.0.0.1:" + this.port, "", 5000, 512, 7));
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
	}

	@Test
	void sendsStatelessBoundedRequestAndParsesOutputTextAndUsage() {
		this.next.set(new Stub(200,
				"{\"output_text\":\"Hello \\\"world\\\"\",\"usage\":{\"input_tokens\":1000,\"output_tokens\":500}}"));

		AiProvider.AiProviderResult result = this.provider.dispatch("http://127.0.0.1:" + this.port, "sk-test",
				"gpt-5.1", new AiCall(AiAction.REVIEW, "en", "text with \"quotes\"\nand newline", "Friendly.", null));

		assertThat(result.text()).isEqualTo("Hello \"world\"");
		assertThat(result.inputTokens()).isEqualTo(1000);
		assertThat(result.outputTokens()).isEqualTo(500);
		assertThat(this.captured).hasSize(1);
		Captured request = this.captured.get(0);
		assertThat(request.method()).isEqualTo("POST");
		assertThat(request.path()).isEqualTo("/v1/responses");
		assertThat(request.authorization()).isEqualTo("Bearer sk-test");
		assertThat(request.body()).contains("\"model\":\"gpt-5.1\"")
			.contains("\"store\":false")
			.contains("\"max_output_tokens\":512")
			.contains("\\\"quotes\\\"")
			.contains("\\nand newline")
			.contains("Friendly.");
	}

	@Test
	void fallsBackToOutputBlocksWhenOutputTextIsMissing() {
		this.next.set(new Stub(200,
				"{\"output\":[{\"content\":[{\"text\":\"A\"},{\"text\":\"B\"}]}],\"usage\":{\"input_tokens\":1,\"output_tokens\":2}}"));

		AiProvider.AiProviderResult result = this.provider.dispatch("http://127.0.0.1:" + this.port, "sk-test",
				"gpt-5.1", new AiCall(AiAction.TRANSLATE, "de", "Hello", null, null));

		assertThat(result.text()).isEqualTo("AB");
		assertThat(result.inputTokens()).isEqualTo(1);
		assertThat(result.outputTokens()).isEqualTo(2);
	}

	@Test
	void missingUsageIsReportedAsUnknownTokens() {
		this.next.set(new Stub(200, "{\"output_text\":\"ok\"}"));

		AiProvider.AiProviderResult result = this.provider.dispatch("http://127.0.0.1:" + this.port, "sk-test",
				"gpt-5.1", new AiCall(AiAction.SHORTEN, "en", "Hello", null, null));

		assertThat(result.inputTokens()).isEqualTo(-1);
		assertThat(result.outputTokens()).isEqualTo(-1);
	}

	@Test
	void http4xxIsAClearSanitizedRejection() {
		this.next.set(new Stub(400, "{\"error\":{\"message\":\"bad model\"}}"));

		assertThatThrownBy(() -> this.provider.dispatch("http://127.0.0.1:" + this.port, "sk-secret-key", "gpt-5.1",
				new AiCall(AiAction.REVIEW, "en", "Hello", null, null)))
			.isInstanceOf(AiProviderException.class)
			.hasMessageContaining("rejected")
			.hasMessageContaining("400")
			.satisfies(ex -> assertThat(((AiProviderException) ex).kind()).isEqualTo(AiProviderException.Kind.REJECTED))
			.satisfies(ex -> assertThat(ex.getMessage()).doesNotContain("sk-secret-key").doesNotContain("bad model"));
	}

	@Test
	void http5xxUnparseableAndEmptyResponsesAreUnknown() {
		this.next.set(new Stub(500, "boom"));
		assertThatThrownBy(() -> this.provider.dispatch("http://127.0.0.1:" + this.port, "sk-test", "gpt-5.1",
				new AiCall(AiAction.REVIEW, "en", "Hello", null, null)))
			.isInstanceOf(AiProviderException.class)
			.satisfies(ex -> assertThat(((AiProviderException) ex).kind()).isEqualTo(AiProviderException.Kind.UNKNOWN));

		this.next.set(new Stub(200, "this is not json"));
		assertThatThrownBy(() -> this.provider.dispatch("http://127.0.0.1:" + this.port, "sk-test", "gpt-5.1",
				new AiCall(AiAction.REVIEW, "en", "Hello", null, null)))
			.isInstanceOf(AiProviderException.class)
			.hasMessageContaining("parsed")
			.satisfies(ex -> assertThat(((AiProviderException) ex).kind()).isEqualTo(AiProviderException.Kind.UNKNOWN));

		this.next.set(new Stub(200, "{\"output_text\":\"   \"}"));
		assertThatThrownBy(() -> this.provider.dispatch("http://127.0.0.1:" + this.port, "sk-test", "gpt-5.1",
				new AiCall(AiAction.REVIEW, "en", "Hello", null, null)))
			.isInstanceOf(AiProviderException.class)
			.hasMessageContaining("empty")
			.satisfies(ex -> assertThat(((AiProviderException) ex).kind()).isEqualTo(AiProviderException.Kind.UNKNOWN));
	}

}
