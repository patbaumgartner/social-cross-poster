package com.patbaumgartner.socialcrossposter.web;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.patbaumgartner.socialcrossposter.ai.AiCall;
import com.patbaumgartner.socialcrossposter.ai.AiProvider;
import com.patbaumgartner.socialcrossposter.ai.AiProviderException;
import com.patbaumgartner.socialcrossposter.ai.AiRequest;
import com.patbaumgartner.socialcrossposter.ai.AiRequestRepository;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.response.SecurityMockMvcResultMatchers.authenticated;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * UC-16 second slice end-to-end through the security filter chain (ADR-005/ADR-013): the
 * assistant page and {@code POST /w/{slug}/ai/run} behind owner login + CSRF, with the
 * {@link AiProvider} port mocked — no network. Fail-closed guards (unknown slug, AI not
 * enabled, archived workspace, provider failure) flash sanitized errors and persist
 * nothing but the provenance row; a successful run renders the suggestion as untrusted
 * text with provenance and never renders the API key.
 */
@SpringBootTest
@AutoConfigureMockMvc
class AiFlowTest {

	@Autowired
	MockMvc mockMvc;

	@Autowired
	WorkspaceRepository workspaces;

	@Autowired
	AiRequestRepository aiRequests;

	@MockitoBean
	AiProvider provider;

	@BeforeEach
	@AfterEach
	void resetState() {
		this.aiRequests.deleteByWorkspaceSlug("acme");
		this.workspaces.deleteBySlug("acme");
	}

	@Test
	void aiRoutesRequireLoginAndCsrfAndKnownSlug() throws Exception {
		this.mockMvc.perform(get("/w/private/ai"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/login"));
		this.mockMvc.perform(post("/w/private/ai/run").with(csrf()).param("action", "REVIEW").param("text", "Hello"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/login"));
		MockHttpSession session = login();
		this.mockMvc.perform(post("/w/private/ai/run").session(session).param("action", "REVIEW").param("text", "Hi"))
			.andExpect(status().isForbidden());
		this.mockMvc.perform(get("/w/ghost/ai").session(session))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/"));
		this.mockMvc
			.perform(
					post("/w/ghost/ai/run").with(csrf()).session(session).param("action", "REVIEW").param("text", "Hi"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/"));
		verify(this.provider, never()).dispatch(anyString(), anyString(), anyString(), any(AiCall.class));
	}

	@Test
	void runFailsClosedWhenAiIsNotEnabledForTheWorkspace() throws Exception {
		MockHttpSession session = login();
		createWorkspace(session, "acme");

		this.mockMvc
			.perform(post("/w/acme/ai/run").with(csrf())
				.session(session)
				.param("action", "REVIEW")
				.param("language", "en")
				.param("text", "Hello world"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/w/acme/ai"))
			.andExpect(flash().attribute("error", containsString("not enabled")));
		verify(this.provider, never()).dispatch(anyString(), anyString(), anyString(), any(AiCall.class));
		assertThat(rowsOf("acme")).isEmpty();
	}

	@Test
	void runSucceedsWhenEnabledAndRendersUntrustedSuggestionWithProvenance() throws Exception {
		MockHttpSession session = login();
		createWorkspace(session, "acme");
		enableAi(session, "acme");
		given(this.provider.dispatch(anyString(), eq("sk-flow-key-1"), eq("gpt-5.1"), any(AiCall.class)))
			.willReturn(new AiProvider.AiProviderResult("Suggested text.", 1000, 500));

		this.mockMvc
			.perform(post("/w/acme/ai/run").with(csrf())
				.session(session)
				.param("action", "REVIEW")
				.param("language", "en")
				.param("text", "Hello world"))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("Suggested text.")))
			.andExpect(content().string(containsString("gpt-5.1")))
			.andExpect(content().string(containsString("v1")))
			.andExpect(content().string(containsString("not provider billing")))
			.andExpect(content().string(containsString("Untrusted AI output")))
			.andExpect(content().string(not(containsString("sk-flow-key-1"))));

		List<AiRequest> rows = rowsOf("acme");
		assertThat(rows).hasSize(1);
		AiRequest row = rows.get(0);
		assertThat(row.status()).isEqualTo("COMPLETED");
		assertThat(row.action()).isEqualTo("REVIEW");
		assertThat(row.model()).isEqualTo("gpt-5.1");
		assertThat(row.promptTemplateVersion()).isEqualTo("v1");
		assertThat(row.reservedCents()).isEqualTo(31); // 3 input + 512 max output tokens,
														// 60c/1k
		assertThat(row.actualCents()).isEqualTo(90); // 1500 reported tokens
	}

	@Test
	void providerFailureFlashesSanitizedErrorAndKeepsTheReservation() throws Exception {
		MockHttpSession session = login();
		createWorkspace(session, "acme");
		enableAi(session, "acme");
		given(this.provider.dispatch(anyString(), anyString(), anyString(), any(AiCall.class))).willThrow(
				new AiProviderException(AiProviderException.Kind.UNKNOWN, "the provider was unreachable or timed out"));

		this.mockMvc
			.perform(post("/w/acme/ai/run").with(csrf())
				.session(session)
				.param("action", "REVIEW")
				.param("text", "Hello world"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/w/acme/ai"))
			.andExpect(flash().attribute("error", containsString("did not complete")))
			.andExpect(flash().attribute("error", containsString("unchanged")));

		List<AiRequest> rows = rowsOf("acme");
		assertThat(rows).hasSize(1);
		assertThat(rows.get(0).status()).isEqualTo("UNKNOWN");
		assertThat(rows.get(0).actualCents()).isNull();
	}

	@Test
	void archivedWorkspaceCannotRunAi() throws Exception {
		MockHttpSession session = login();
		createWorkspace(session, "acme");
		enableAi(session, "acme");
		this.mockMvc.perform(post("/w/acme/archive").with(csrf()).session(session))
			.andExpect(status().is3xxRedirection());

		this.mockMvc
			.perform(post("/w/acme/ai/run").with(csrf())
				.session(session)
				.param("action", "REVIEW")
				.param("text", "Hello world"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/w/acme/ai"))
			.andExpect(flash().attribute("error", containsString("archived")));
		verify(this.provider, never()).dispatch(anyString(), anyString(), anyString(), any(AiCall.class));
		assertThat(rowsOf("acme")).isEmpty();
	}

	private void createWorkspace(MockHttpSession session, String slug) throws Exception {
		this.mockMvc
			.perform(post("/workspaces").with(csrf()).session(session).param("slug", slug).param("label", "Acme"))
			.andExpect(status().is3xxRedirection());
	}

	private void enableAi(MockHttpSession session, String slug) throws Exception {
		this.mockMvc
			.perform(post("/w/" + slug + "/settings/ai").with(csrf())
				.session(session)
				.param("enabled", "on")
				.param("model", "gpt-5.1")
				.param("region", "eu-central")
				.param("budgetCents", "100000")
				.param("apiKey", "sk-flow-key-1"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/w/" + slug + "/settings"));
	}

	private List<AiRequest> rowsOf(String slug) {
		return this.workspaces.findBySlug(slug)
			.map((w) -> this.aiRequests.findAllByWorkspaceId(w.id()))
			.orElse(List.of());
	}

	private MockHttpSession login() throws Exception {
		MvcResult result = this.mockMvc.perform(formLogin().user("owner").password("test-password"))
			.andExpect(authenticated())
			.andReturn();
		return (MockHttpSession) result.getRequest().getSession();
	}

}
