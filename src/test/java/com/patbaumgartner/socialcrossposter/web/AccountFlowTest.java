package com.patbaumgartner.socialcrossposter.web;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.patbaumgartner.socialcrossposter.accounts.AccountDestination;
import com.patbaumgartner.socialcrossposter.accounts.AccountRepository;
import com.patbaumgartner.socialcrossposter.accounts.Connection;
import com.patbaumgartner.socialcrossposter.accounts.ConnectionRepository;
import com.patbaumgartner.socialcrossposter.platform.BlueskyProbe;
import com.patbaumgartner.socialcrossposter.platform.LinkedInProbe;
import com.patbaumgartner.socialcrossposter.platform.MastodonProbe;
import com.patbaumgartner.socialcrossposter.platform.ProbeException;
import com.patbaumgartner.socialcrossposter.platform.ProbeResult;
import com.patbaumgartner.socialcrossposter.platform.TelegramBotProbe;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.BDDMockito.given;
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
 * UC-02 end-to-end with the Telegram probe mocked: connect (probe + encrypted secret),
 * failed probe, duplicate handling, destinations, rotation, health, archive and workspace
 * isolation (ADR-006, ADR-007, ADR-013).
 */
@SpringBootTest
@AutoConfigureMockMvc
class AccountFlowTest {

	@Autowired
	MockMvc mockMvc;

	@Autowired
	WorkspaceService workspaces;

	@Autowired
	ConnectionRepository connections;

	@Autowired
	AccountRepository accounts;

	@MockitoBean
	TelegramBotProbe telegramProbe;

	@MockitoBean
	MastodonProbe mastodonProbe;

	@MockitoBean
	BlueskyProbe blueskyProbe;

	@MockitoBean
	LinkedInProbe linkedinProbe;

	@BeforeEach
	void resetState() {
		// The H2 in-memory database is shared across tests in this context;
		// each test starts from a clean accounts state.
		this.accounts.deleteAll();
		this.connections.deleteAll();
	}

	@BeforeEach
	void stubProbe() {
		given(this.telegramProbe.platform()).willReturn("telegram");
		given(this.telegramProbe.supportedModes()).willReturn(Set.of("pasted"));
		given(this.telegramProbe.probe("pasted", "good-token"))
			.willReturn(new ProbeResult("@testbot", "@testbot (id 42)"));
		given(this.telegramProbe.probe("pasted", "other-token"))
			.willReturn(new ProbeResult("@otherbot", "@otherbot (id 43)"));
		given(this.telegramProbe.probe("pasted", "bad-token"))
			.willThrow(new ProbeException("Telegram rejected the bot token (HTTP 401)."));
		// UC-02 second slice: the Mastodon probe is mocked here (real HTTP behavior,
		// SSRF host rules and token handling are covered by MastodonProbeTest).
		given(this.mastodonProbe.platform()).willReturn("mastodon");
		// UC-02 third slice: Mastodon also offers the OAuth authorization-code flow
		given(this.mastodonProbe.supportedModes()).willReturn(Set.of("pasted", "oauth"));
		given(this.mastodonProbe.oauthSupported()).willReturn(true);
		given(this.mastodonProbe.probe("pasted", "mastodon.social good-token"))
			.willReturn(new ProbeResult("alice@mastodon.social", "alice@mastodon.social (id 7)"));
		given(this.mastodonProbe.probe("pasted", "mastodon.social bad-token"))
			.willThrow(new ProbeException("Mastodon instance rejected the access token (HTTP 401)."));
		// UC-02 fourth slice: the Bluesky probe is mocked here (real AT Protocol chain,
		// SSRF host rules and password handling are covered by BlueskyProbeTest).
		given(this.blueskyProbe.platform()).willReturn("bluesky");
		given(this.blueskyProbe.supportedModes()).willReturn(Set.of("pasted"));
		given(this.blueskyProbe.probe("pasted", "alice.bsky.social good-app-password"))
			.willReturn(new ProbeResult("did:plc:alice", "alice.bsky.social (did:plc:alice)"));
		given(this.blueskyProbe.probe("pasted", "alice.bsky.social bad-app-password"))
			.willThrow(new ProbeException("Bluesky profile verification was rejected (HTTP 401)."));
		// UC-02 sixth slice: the LinkedIn probe is mocked here (real /v2/me call, SSRF
		// host rules and token handling are covered by LinkedInProbeTest).
		given(this.linkedinProbe.platform()).willReturn("linkedin");
		given(this.linkedinProbe.supportedModes()).willReturn(Set.of("pasted", "oauth"));
		given(this.linkedinProbe.oauthSupported()).willReturn(true);
		given(this.linkedinProbe.probe("pasted", "li-good-token"))
			.willReturn(new ProbeResult("abc123", "Alice Example (abc123)"));
		given(this.linkedinProbe.probe("pasted", "li-bad-token"))
			.willThrow(new ProbeException("LinkedIn rejected the access token (HTTP 401)."));
	}

	@Test
	void blueskyConnectStoresSecretWithDidPrincipal() throws Exception {
		MockHttpSession session = login();
		this.mockMvc
			.perform(post("/w/private/accounts/connections").with(csrf())
				.session(session)
				.param("platform", "bluesky")
				.param("mode", "pasted")
				.param("label", "Fediverse alt")
				.param("credential", "alice.bsky.social good-app-password"))
			.andExpect(status().is3xxRedirection())
			.andExpect(flash().attribute("notice", containsString("did:plc:alice")));

		var saved = this.connections.findByWorkspaceIdAndPlatformAndProviderPrincipal(workspaceId("private"), "bluesky",
				"did:plc:alice");
		assertThat(saved).isPresent();
		assertThat(saved.get().mode()).isEqualTo("pasted");
		assertThat(saved.get().enabled()).isTrue();

		// a rejected app password persists a disabled unverified row, no secret rendered
		this.mockMvc
			.perform(post("/w/private/accounts/connections").with(csrf())
				.session(session)
				.param("platform", "bluesky")
				.param("mode", "pasted")
				.param("credential", "alice.bsky.social bad-app-password"))
			.andExpect(status().is3xxRedirection())
			.andExpect(flash().attribute("error", containsString("HTTP 401")));
		this.mockMvc.perform(get("/w/private/accounts").session(session))
			.andExpect(content().string(not(containsString("good-app-password"))));
	}

	@Test
	void linkedinConnectStoresSecretWithMemberIdPrincipal() throws Exception {
		MockHttpSession session = login();
		this.mockMvc
			.perform(post("/w/private/accounts/connections").with(csrf())
				.session(session)
				.param("platform", "linkedin")
				.param("mode", "pasted")
				.param("label", "Personal profile")
				.param("credential", "li-good-token"))
			.andExpect(status().is3xxRedirection())
			.andExpect(flash().attribute("notice", containsString("abc123")));

		var saved = this.connections.findByWorkspaceIdAndPlatformAndProviderPrincipal(workspaceId("private"),
				"linkedin", "abc123");
		assertThat(saved).isPresent();
		assertThat(saved.get().mode()).isEqualTo("pasted");
		assertThat(saved.get().enabled()).isTrue();

		// a rejected token persists a disabled unverified row, no secret rendered
		this.mockMvc
			.perform(post("/w/private/accounts/connections").with(csrf())
				.session(session)
				.param("platform", "linkedin")
				.param("mode", "pasted")
				.param("credential", "li-bad-token"))
			.andExpect(status().is3xxRedirection())
			.andExpect(flash().attribute("error", containsString("HTTP 401")));
		this.mockMvc.perform(get("/w/private/accounts").session(session))
			.andExpect(content().string(not(containsString("li-good-token"))));
	}

	@Test
	void mastodonConnectStoresSecretAndAddsAccountDestination() throws Exception {
		MockHttpSession session = login();
		this.mockMvc
			.perform(post("/w/private/accounts/connections").with(csrf())
				.session(session)
				.param("platform", "mastodon")
				.param("mode", "pasted")
				.param("label", "Fediverse account")
				.param("credential", "mastodon.social good-token"))
			.andExpect(status().is3xxRedirection())
			.andExpect(flash().attribute("notice", containsString("alice@mastodon.social")));

		Long workspaceId = workspaceId("private");
		Connection saved = this.connections
			.findByWorkspaceIdAndPlatformAndProviderPrincipal(workspaceId, "mastodon", "alice@mastodon.social")
			.orElseThrow();
		assertThat(saved.enabled()).isTrue();
		assertThat(saved.healthState()).isEqualTo("OK");
		assertThat(saved.secretCipher()).doesNotContain("good-token");

		// the accounts page offers mastodon and never shows the token
		this.mockMvc.perform(get("/w/private/accounts").session(session))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("alice@mastodon.social")))
			.andExpect(content().string(containsString("value=\"mastodon\"")))
			.andExpect(content().string(not(containsString("good-token"))));

		// an account destination (kind "account") can be added under the connection
		this.mockMvc
			.perform(post("/w/private/accounts/destinations").with(csrf())
				.session(session)
				.param("connectionId", saved.id().toString())
				.param("kind", "account")
				.param("providerAccountId", "alice@mastodon.social")
				.param("host", "mastodon.social")
				.param("label", "Alice on mastodon.social"))
			.andExpect(status().is3xxRedirection());
		this.mockMvc.perform(get("/w/private/accounts").session(session))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("Alice on mastodon.social")));
	}

	@Test
	void mastodonFailedProbePersistsDisabledUnverifiedRowWithSanitizedError() throws Exception {
		MockHttpSession session = login();
		this.mockMvc
			.perform(post("/w/private/accounts/connections").with(csrf())
				.session(session)
				.param("platform", "mastodon")
				.param("mode", "pasted")
				.param("credential", "mastodon.social bad-token"))
			.andExpect(status().is3xxRedirection())
			.andExpect(flash().attribute("error", containsString("HTTP 401")))
			.andExpect(flash().attribute("error", not(containsString("bad-token"))));

		Long workspaceId = workspaceId("private");
		var failed = this.connections.findAllByWorkspaceIdOrderByPlatformAscProviderPrincipalAsc(workspaceId)
			.stream()
			.filter((c) -> c.platform().equals("mastodon"))
			.toList();
		assertThat(failed).hasSize(1);
		assertThat(failed.get(0).enabled()).isFalse();
		assertThat(failed.get(0).healthState()).isEqualTo("ERROR");
		assertThat(failed.get(0).providerPrincipal()).startsWith("unverified-");
	}

	@Test
	void accountsPageRequiresLogin() throws Exception {
		this.mockMvc.perform(get("/w/private/accounts"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/login"));
	}

	@Test
	void emptyAccountsPageRenders() throws Exception {
		MockHttpSession session = login();
		this.mockMvc.perform(get("/w/private/accounts").session(session))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("No connections yet")))
			.andExpect(content().string(containsString("No destinations yet")))
			.andExpect(content().string(containsString("telegram")));
	}

	@Test
	void experimentalSectionHiddenAndTargetsFailClosedWhileOptInDisabled() throws Exception {
		MockHttpSession session = login();
		this.mockMvc.perform(get("/w/private/accounts").session(session))
			.andExpect(status().isOk())
			.andExpect(content().string(not(containsString("Experimental targets"))))
			.andExpect(content().string(not(containsString("whatsapp-business"))));
		this.mockMvc
			.perform(post("/w/private/accounts/connections").with(csrf())
				.session(session)
				.param("platform", "whatsapp-business")
				.param("mode", "pasted")
				.param("credential", "x"))
			.andExpect(status().is3xxRedirection())
			.andExpect(flash().attribute("error", containsString("not supported")));
		this.mockMvc
			.perform(post("/w/private/accounts/connections").with(csrf())
				.session(session)
				.param("platform", "signal")
				.param("mode", "pasted")
				.param("credential", "x"))
			.andExpect(status().is3xxRedirection())
			.andExpect(flash().attribute("error", containsString("disabled")));
		assertThat(this.connections.findAll()).isEmpty();
	}

	@Test
	void connectStoresSecretEncryptedAndPageNeverShowsIt() throws Exception {
		MockHttpSession session = login();
		this.mockMvc
			.perform(post("/w/private/accounts/connections").with(csrf())
				.session(session)
				.param("platform", "telegram")
				.param("mode", "pasted")
				.param("label", "Main bot")
				.param("credential", "good-token"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/w/private/accounts"))
			.andExpect(flash().attribute("notice", containsString("@testbot")));

		Long workspaceId = workspaceId("private");
		Connection saved = this.connections
			.findByWorkspaceIdAndPlatformAndProviderPrincipal(workspaceId, "telegram", "@testbot")
			.orElseThrow();
		assertThat(saved.enabled()).isTrue();
		assertThat(saved.healthState()).isEqualTo("OK");
		assertThat(saved.secretCipher()).isNotEqualTo("good-token");
		assertThat(saved.secretCipher()).doesNotContain("good-token");
		assertThat(saved.secretKeyId()).isEqualTo("test-v1");

		this.mockMvc.perform(get("/w/private/accounts").session(session))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("@testbot")))
			.andExpect(content().string(not(containsString("good-token"))))
			.andExpect(content().string(not(containsString(saved.secretCipher()))));
	}

	@Test
	void failedProbePersistsDisabledUnverifiedRowWithSanitizedError() throws Exception {
		MockHttpSession session = login();
		this.mockMvc
			.perform(post("/w/private/accounts/connections").with(csrf())
				.session(session)
				.param("platform", "telegram")
				.param("mode", "pasted")
				.param("credential", "bad-token"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/w/private/accounts"))
			.andExpect(flash().attribute("error", containsString("HTTP 401")));

		Long workspaceId = workspaceId("private");
		List<Connection> all = this.connections.findAllByWorkspaceIdOrderByPlatformAscProviderPrincipalAsc(workspaceId);
		assertThat(all).hasSize(1);
		Connection failed = all.get(0);
		assertThat(failed.providerPrincipal()).startsWith("unverified-");
		assertThat(failed.enabled()).isFalse();
		assertThat(failed.healthState()).isEqualTo("ERROR");

		this.mockMvc.perform(get("/w/private/accounts").session(session))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("HTTP 401")))
			.andExpect(content().string(containsString("unverified-")))
			.andExpect(content().string(not(containsString("bad-token"))));
	}

	@Test
	void duplicateConnectionOpensExistingRow() throws Exception {
		MockHttpSession session = login();
		connect(session, "private", "good-token");
		this.mockMvc
			.perform(post("/w/private/accounts/connections").with(csrf())
				.session(session)
				.param("platform", "telegram")
				.param("mode", "pasted")
				.param("credential", "good-token"))
			.andExpect(status().is3xxRedirection())
			.andExpect(flash().attribute("notice", containsString("Already connected")));
		assertThat(this.connections.findAllByWorkspaceIdOrderByPlatformAscProviderPrincipalAsc(workspaceId("private")))
			.hasSize(1);
	}

	@Test
	void addDestinationAndDuplicateReusesSameRow() throws Exception {
		MockHttpSession session = login();
		connect(session, "private", "good-token");
		Long connectionId = this.connections
			.findByWorkspaceIdAndPlatformAndProviderPrincipal(workspaceId("private"), "telegram", "@testbot")
			.orElseThrow()
			.id();

		addDestination(session, "private", connectionId, "-1001234567890", "News channel");
		this.mockMvc.perform(get("/w/private/accounts").session(session))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("News channel")))
			.andExpect(content().string(containsString("-1001234567890")));

		// Exact duplicate destination re-enables the existing entry, no second row.
		addDestination(session, "private", connectionId, "-1001234567890", "News channel");
		assertThat(this.accounts.findAllByWorkspaceIdAndArchivedFalseOrderByLabelAsc(workspaceId("private")))
			.hasSize(1);
	}

	@Test
	void workspaceIsolationHidesOtherWorkspacesAccounts() throws Exception {
		MockHttpSession session = login();
		connect(session, "private", "good-token");
		this.mockMvc.perform(get("/w/socrates-ch/accounts").session(session))
			.andExpect(status().isOk())
			.andExpect(content().string(not(containsString("@testbot"))))
			.andExpect(content().string(containsString("No connections yet")));
	}

	@Test
	void rotateWithChangedPrincipalIsRejected() throws Exception {
		MockHttpSession session = login();
		connect(session, "private", "good-token");
		Long connectionId = this.connections
			.findByWorkspaceIdAndPlatformAndProviderPrincipal(workspaceId("private"), "telegram", "@testbot")
			.orElseThrow()
			.id();

		this.mockMvc
			.perform(post("/w/private/accounts/connections/" + connectionId + "/rotate").with(csrf())
				.session(session)
				.param("credential", "other-token"))
			.andExpect(status().is3xxRedirection())
			.andExpect(flash().attribute("error", containsString("new connection")));

		Connection unchanged = this.connections.findById(connectionId).orElseThrow();
		assertThat(unchanged.providerPrincipal()).isEqualTo("@testbot");
	}

	@Test
	void healthCheckReProbesWithStoredSecret() throws Exception {
		MockHttpSession session = login();
		connect(session, "private", "good-token");
		Long connectionId = this.connections
			.findByWorkspaceIdAndPlatformAndProviderPrincipal(workspaceId("private"), "telegram", "@testbot")
			.orElseThrow()
			.id();
		this.mockMvc
			.perform(post("/w/private/accounts/connections/" + connectionId + "/health").with(csrf()).session(session))
			.andExpect(status().is3xxRedirection())
			.andExpect(flash().attributeExists("notice"));
		assertThat(this.connections.findById(connectionId).orElseThrow().healthState()).isEqualTo("OK");
	}

	@Test
	void archiveDestinationRemovesItFromTheList() throws Exception {
		MockHttpSession session = login();
		connect(session, "private", "good-token");
		Long connectionId = this.connections
			.findByWorkspaceIdAndPlatformAndProviderPrincipal(workspaceId("private"), "telegram", "@testbot")
			.orElseThrow()
			.id();
		addDestination(session, "private", connectionId, "-1001234567890", "News channel");
		AccountDestination destination = this.accounts
			.findByWorkspaceIdAndPlatformAndProviderAccountId(workspaceId("private"), "telegram", "-1001234567890")
			.orElseThrow();

		this.mockMvc
			.perform(post("/w/private/accounts/destinations/" + destination.id() + "/delete").with(csrf())
				.session(session))
			.andExpect(status().is3xxRedirection())
			.andExpect(flash().attribute("notice", containsString("archived")));

		assertThat(this.accounts.findById(destination.id()).orElseThrow().archived()).isTrue();
		this.mockMvc.perform(get("/w/private/accounts").session(session))
			.andExpect(content().string(not(containsString("News channel"))));
	}

	@Test
	void foreignConnectionIdFailsClosedToRedirect() throws Exception {
		MockHttpSession session = login();
		connect(session, "private", "good-token");
		Long connectionId = this.connections
			.findByWorkspaceIdAndPlatformAndProviderPrincipal(workspaceId("private"), "telegram", "@testbot")
			.orElseThrow()
			.id();

		// socrates-ch must not touch private's connection: sanitized error, no 500,
		// unchanged row.
		this.mockMvc
			.perform(post("/w/socrates-ch/accounts/connections/" + connectionId + "/health").with(csrf())
				.session(session))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/w/socrates-ch/accounts"))
			.andExpect(flash().attribute("error", containsString("Unknown connection")));
		assertThat(this.connections.findById(connectionId).orElseThrow().providerPrincipal()).isEqualTo("@testbot");
	}

	private void connect(MockHttpSession session, String slug, String credential) throws Exception {
		this.mockMvc
			.perform(post("/w/" + slug + "/accounts/connections").with(csrf())
				.session(session)
				.param("platform", "telegram")
				.param("mode", "pasted")
				.param("credential", credential))
			.andExpect(status().is3xxRedirection());
	}

	private void addDestination(MockHttpSession session, String slug, Long connectionId, String providerAccountId,
			String label) throws Exception {
		this.mockMvc
			.perform(post("/w/" + slug + "/accounts/destinations").with(csrf())
				.session(session)
				.param("connectionId", connectionId.toString())
				.param("kind", "channel")
				.param("providerAccountId", providerAccountId)
				.param("label", label))
			.andExpect(status().is3xxRedirection());
	}

	private Long workspaceId(String slug) {
		return this.workspaces.findBySlug(slug).orElseThrow().id();
	}

	private MockHttpSession login() throws Exception {
		MvcResult result = this.mockMvc.perform(formLogin().user("owner").password("test-password"))
			.andExpect(authenticated())
			.andReturn();
		return (MockHttpSession) result.getRequest().getSession();
	}

}
