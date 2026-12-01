package com.patbaumgartner.socialcrossposter.web;

import java.time.OffsetDateTime;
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
import com.patbaumgartner.socialcrossposter.accounts.AccountDestination;
import com.patbaumgartner.socialcrossposter.accounts.AccountRepository;
import com.patbaumgartner.socialcrossposter.accounts.Connection;
import com.patbaumgartner.socialcrossposter.accounts.ConnectionRepository;
import com.patbaumgartner.socialcrossposter.accounts.SecretCipher;
import com.patbaumgartner.socialcrossposter.ai.AiSuggestion;
import com.patbaumgartner.socialcrossposter.ai.AiSuggestionRepository;
import com.patbaumgartner.socialcrossposter.content.Post;
import com.patbaumgartner.socialcrossposter.content.PostRepository;
import com.patbaumgartner.socialcrossposter.content.PostRevision;
import com.patbaumgartner.socialcrossposter.content.PostRevisionRepository;
import com.patbaumgartner.socialcrossposter.content.RevisionDestinationRepository;
import com.patbaumgartner.socialcrossposter.content.RevisionOverrideRepository;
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

	@Autowired
	AiSuggestionRepository aiSuggestions;

	@Autowired
	PostRepository posts;

	@Autowired
	PostRevisionRepository postRevisions;

	@Autowired
	RevisionDestinationRepository destinations;

	@Autowired
	RevisionOverrideRepository overrides;

	@Autowired
	SecretCipher secrets;

	@Autowired
	ConnectionRepository connections;

	@Autowired
	AccountRepository accounts;

	@MockitoBean
	AiProvider provider;

	@BeforeEach
	@AfterEach
	void resetState() {
		// FK-safe order: suggestions/requests, then revision links, then posts, then
		// destinations/connections, then the workspace
		this.aiSuggestions.deleteByWorkspaceSlug("acme");
		this.aiRequests.deleteByWorkspaceSlug("acme");
		this.overrides.deleteAll();
		this.destinations.deleteAll();
		this.posts.clearCurrentRevisionPointers();
		this.postRevisions.deleteAll();
		this.posts.deleteAll();
		this.accounts.deleteAll();
		this.connections.deleteAll();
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

	@Test
	void runWithBasePostPersistsSuggestionAndAcceptCreatesNewRevision() throws Exception {
		MockHttpSession session = login();
		createWorkspace(session, "acme");
		enableAi(session, "acme");
		long destinationId = seedDestination("acme");
		long postId = createPost(session, "acme", "Draft text with https://a.example 2026-12-05", destinationId);
		given(this.provider.dispatch(anyString(), eq("sk-flow-key-1"), eq("gpt-5.1"), any(AiCall.class)))
			.willReturn(new AiProvider.AiProviderResult("Improved text https://a.example 2026-12-05.", 1000, 500));

		MvcResult run = this.mockMvc
			.perform(post("/w/acme/ai/run").with(csrf())
				.session(session)
				.param("action", "REVIEW")
				.param("text", "Draft text with https://a.example 2026-12-05")
				.param("basePostId", String.valueOf(postId))
				.param("baseVersion", "1"))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("Improved text")))
			.andReturn();

		// suggestion persisted as PENDING with the base post/version
		List<AiSuggestion> suggestions = suggestionsOf("acme");
		assertThat(suggestions).hasSize(1);
		AiSuggestion s = suggestions.get(0);
		assertThat(s.status()).isEqualTo("PENDING");
		assertThat(s.basePostId()).isEqualTo(postId);
		assertThat(s.baseVersion()).isEqualTo(1L);
		assertThat(run.getResponse().getContentAsString()).contains("/w/acme/ai/suggestions/" + s.id());

		// preview page: diff + provenance, never the key
		this.mockMvc.perform(get("/w/acme/ai/suggestions/" + s.id()).session(session))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("Improved text")))
			.andExpect(content().string(containsString("Diff against the base revision")))
			.andExpect(content().string(containsString("Untrusted AI output")))
			.andExpect(content().string(not(containsString("sk-flow-key-1"))));

		// accept -> new immutable revision, redirect to the post page with aiAccepted
		// (UC-16 step 6)
		this.mockMvc.perform(post("/w/acme/ai/suggestions/" + s.id() + "/accept").with(csrf()).session(session))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/w/acme/posts/" + postId + "?aiAccepted=" + s.id()))
			.andExpect(flash().attribute("notice", containsString("new immutable revision")));

		Post updated = this.posts.findByIdAndWorkspaceId(postId, workspaceId("acme")).orElseThrow();
		assertThat(updated.version()).isEqualTo(2L);
		PostRevision rev2 = this.postRevisions.findByPostIdAndRevisionNo(postId, 2).orElseThrow();
		assertThat(rev2.defaultText()).isEqualTo("Improved text https://a.example 2026-12-05.");
		assertThat(suggestionsOf("acme").get(0).status()).isEqualTo("ACCEPTED");
		assertThat(suggestionsOf("acme").get(0).newRevisionId()).isEqualTo(rev2.id());

		// UC-16 step 6: the post page re-runs the destination previews for the new
		// revision
		// and shows the explicit notice; without aiAccepted no notice is shown
		this.mockMvc
			.perform(get("/w/acme/posts/" + postId).session(session).param("aiAccepted", String.valueOf(s.id())))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("destination previews re-run for revision #2")))
			.andExpect(content().string(containsString("separate human confirmation")))
			.andExpect(content().string(containsString("Improved text https://a.example 2026-12-05.")));
		this.mockMvc.perform(get("/w/acme/posts/" + postId).session(session))
			.andExpect(status().isOk())
			.andExpect(content().string(not(containsString("destination previews re-run"))));
	}

	@Test
	void acceptWithStaleBaseIsRejectedAndAppliesNothing() throws Exception {
		MockHttpSession session = login();
		createWorkspace(session, "acme");
		enableAi(session, "acme");
		long postId = createPost(session, "acme", "Original draft");
		given(this.provider.dispatch(anyString(), anyString(), anyString(), any(AiCall.class)))
			.willReturn(new AiProvider.AiProviderResult("AI text.", 1000, 500));
		this.mockMvc
			.perform(post("/w/acme/ai/run").with(csrf())
				.session(session)
				.param("action", "REVIEW")
				.param("text", "Original draft")
				.param("basePostId", String.valueOf(postId))
				.param("baseVersion", "1"))
			.andExpect(status().isOk());
		long suggestionId = suggestionsOf("acme").get(0).id();

		// someone saves the post meanwhile -> version moves to 2
		this.mockMvc
			.perform(post("/w/acme/posts/" + postId).with(csrf())
				.session(session)
				.param("text", "Human edit meanwhile")
				.param("expectedVersion", "1"))
			.andExpect(status().is3xxRedirection());

		this.mockMvc.perform(post("/w/acme/ai/suggestions/" + suggestionId + "/accept").with(csrf()).session(session))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/w/acme/ai/suggestions/" + suggestionId))
			.andExpect(flash().attribute("error", containsString("Stale base")))
			.andExpect(flash().attribute("error", containsString("NOT applied")));

		// nothing was applied: still 2 revisions, revision 2 keeps the human edit
		Post post = this.posts.findByIdAndWorkspaceId(postId, workspaceId("acme")).orElseThrow();
		assertThat(post.version()).isEqualTo(2L);
		assertThat(this.postRevisions.findByPostIdAndRevisionNo(postId, 2).orElseThrow().defaultText())
			.isEqualTo("Human edit meanwhile");
		assertThat(suggestionsOf("acme").get(0).status()).isEqualTo("PENDING");
	}

	@Test
	void rejectDiscardsTheSuggestionWithoutTouchingTheDraft() throws Exception {
		MockHttpSession session = login();
		createWorkspace(session, "acme");
		enableAi(session, "acme");
		long postId = createPost(session, "acme", "Original draft");
		given(this.provider.dispatch(anyString(), anyString(), anyString(), any(AiCall.class)))
			.willReturn(new AiProvider.AiProviderResult("AI text.", 1000, 500));
		this.mockMvc
			.perform(post("/w/acme/ai/run").with(csrf())
				.session(session)
				.param("action", "REVIEW")
				.param("text", "Original draft")
				.param("basePostId", String.valueOf(postId))
				.param("baseVersion", "1"))
			.andExpect(status().isOk());
		long suggestionId = suggestionsOf("acme").get(0).id();

		this.mockMvc.perform(post("/w/acme/ai/suggestions/" + suggestionId + "/reject").with(csrf()).session(session))
			.andExpect(status().is3xxRedirection())
			.andExpect(flash().attribute("notice", containsString("draft is unchanged")));
		assertThat(suggestionsOf("acme").get(0).status()).isEqualTo("REJECTED");
		assertThat(this.posts.findByIdAndWorkspaceId(postId, workspaceId("acme")).orElseThrow().version())
			.isEqualTo(1L);
	}

	@Test
	void suggestionRoutesRequireLoginAndCsrf() throws Exception {
		this.mockMvc.perform(get("/w/private/ai/suggestions/1"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/login"));
		MockHttpSession session = login();
		this.mockMvc.perform(post("/w/private/ai/suggestions/1/accept").session(session))
			.andExpect(status().isForbidden());
		this.mockMvc.perform(get("/w/ghost/ai/suggestions/1").session(session))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/"));
	}

	private long createPost(MockHttpSession session, String slug, String text) throws Exception {
		return createPost(session, slug, text, null);
	}

	private long createPost(MockHttpSession session, String slug, String text, Long destinationId) throws Exception {
		var request = post("/w/" + slug + "/compose").with(csrf())
			.session(session)
			.param("title", "Acme post")
			.param("text", text);
		if (destinationId != null) {
			request = request.param("accountIds", String.valueOf(destinationId));
		}
		MvcResult result = this.mockMvc.perform(request).andExpect(status().is3xxRedirection()).andReturn();
		String url = result.getResponse().getRedirectedUrl();
		return Long.parseLong(url.substring(url.lastIndexOf('/') + 1));
	}

	/** Seeds one pasted telegram destination (same pattern as PublishFlowTest). */
	private long seedDestination(String slug) {
		long workspaceId = workspaceId(slug);
		OffsetDateTime now = OffsetDateTime.now();
		var sealed = this.secrets.seal(SecretCipher.associatedData(slug, "telegram", "@testbot"), "good-token");
		Connection connection = this.connections
			.save(new Connection(null, workspaceId, "telegram", "pasted", "@testbot", "Main bot", sealed.ciphertext(),
					sealed.nonce(), sealed.keyId(), "OK", now, true, now, now));
		return this.accounts
			.save(new AccountDestination(null, workspaceId, connection.id(), "telegram", "channel", "-1001234567890",
					null, "Main channel", true, false, now, now))
			.id();
	}

	private long workspaceId(String slug) {
		return this.workspaces.findBySlug(slug).orElseThrow().id();
	}

	private List<AiSuggestion> suggestionsOf(String slug) {
		return this.workspaces.findBySlug(slug)
			.map((w) -> this.aiSuggestions.findAllByWorkspaceId(w.id()))
			.orElse(List.of());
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
