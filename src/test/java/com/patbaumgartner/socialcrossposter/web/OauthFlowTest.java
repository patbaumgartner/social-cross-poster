package com.patbaumgartner.socialcrossposter.web;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.patbaumgartner.socialcrossposter.accounts.ConnectionRepository;
import com.patbaumgartner.socialcrossposter.accounts.OAuthGrant;
import com.patbaumgartner.socialcrossposter.accounts.OAuthGrantRepository;
import com.patbaumgartner.socialcrossposter.platform.MastodonOAuth;
import com.patbaumgartner.socialcrossposter.platform.MastodonProbe;
import com.patbaumgartner.socialcrossposter.platform.OAuthFlow;
import com.patbaumgartner.socialcrossposter.platform.ProbeResult;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * UC-02 third slice (Mastodon OAuth): full web flow of the authorization-code grant —
 * start persists a workspace-bound single-use grant and redirects to the provider, the
 * callback resolves the workspace from the grant (never from the URL), claims it exactly
 * once, exchanges the code and connects via the regular probe path (mode {@code oauth});
 * replays and unknown states fail closed; both routes sit behind the owner login
 * (ADR-005). The Mastodon OAuth flow and probe beans are mocked; their real HTTP/SSRF
 * behavior is covered by {@code MastodonOAuthTest}/{@code MastodonProbeTest}.
 */
@SpringBootTest
@AutoConfigureMockMvc
class OauthFlowTest {

	@Autowired
	MockMvc mockMvc;

	@Autowired
	WorkspaceService workspaces;

	@Autowired
	ConnectionRepository connections;

	@Autowired
	OAuthGrantRepository grants;

	@MockitoBean
	MastodonProbe mastodonProbe;

	@MockitoBean
	MastodonOAuth mastodonOAuth;

	@BeforeEach
	void resetState() {
		this.grants.deleteAll();
		this.connections.deleteAll();
	}

	@BeforeEach
	void stubMastodon() {
		given(this.mastodonProbe.platform()).willReturn("mastodon");
		given(this.mastodonProbe.supportedModes()).willReturn(Set.of("pasted", "oauth"));
		given(this.mastodonProbe.oauthSupported()).willReturn(true);
		given(this.mastodonProbe.probe("oauth", "mastodon.social tok-123"))
			.willReturn(new ProbeResult("alice@mastodon.social", "alice@mastodon.social (id 7)"));
		given(this.mastodonOAuth.platform()).willReturn("mastodon");
		given(this.mastodonOAuth.registerApp("mastodon.social", "http://localhost/oauth/callback"))
			.willReturn(new OAuthFlow.ClientRegistration("cid-1", "csec-1"));
		given(this.mastodonOAuth.authorizeUrl(eq("mastodon.social"), eq("cid-1"), eq("http://localhost/oauth/callback"),
				anyString()))
			.willAnswer((inv) -> "https://mastodon.social/oauth/authorize?state=" + inv.getArgument(3));
		given(this.mastodonOAuth.exchangeCode("mastodon.social", "cid-1", "csec-1", "code-9",
				"http://localhost/oauth/callback"))
			.willReturn(new OAuthFlow.TokenExchange("tok-123", null));
		// default interface method: real behavior ("<host> <token>") on the mock
		given(this.mastodonOAuth.credentialForGrant(any(), anyString())).willAnswer((inv) -> inv.callRealMethod());
	}

	private MockHttpSession login() throws Exception {
		MvcResult result = this.mockMvc.perform(formLogin().user("owner").password("test-password"))
			.andExpect(status().is3xxRedirection())
			.andReturn();
		return (MockHttpSession) result.getRequest().getSession();
	}

	private Long workspaceId(String slug) {
		return this.workspaces.findBySlug(slug).orElseThrow().id();
	}

	@Test
	void oauthRoutesRequireLogin() throws Exception {
		this.mockMvc.perform(get("/oauth/callback").param("state", "x").param("code", "c"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/login"));
		this.mockMvc
			.perform(post("/w/private/accounts/oauth/start").with(csrf())
				.param("platform", "mastodon")
				.param("host", "mastodon.social"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/login"));
	}

	@Test
	void fullOAuthFlowConnectsWorkspaceBoundGrantSingleUse() throws Exception {
		MockHttpSession session = login();
		Long workspaceId = workspaceId("private");

		// step 1: start — redirect to the provider, grant persisted (state hashed, secret
		// sealed)
		MvcResult start = this.mockMvc
			.perform(post("/w/private/accounts/oauth/start").with(csrf())
				.session(session)
				.param("platform", "mastodon")
				.param("host", "mastodon.social"))
			.andExpect(status().is3xxRedirection())
			.andReturn();
		String location = start.getResponse().getRedirectedUrl();
		assertThat(location).startsWith("https://mastodon.social/oauth/authorize?state=");
		String state = location.substring(location.lastIndexOf('=') + 1);

		List<OAuthGrant> rows = new java.util.ArrayList<>();
		this.grants.findAll().forEach(rows::add);
		assertThat(rows).hasSize(1);
		OAuthGrant grant = rows.get(0);
		assertThat(grant.workspaceId()).isEqualTo(workspaceId);
		assertThat(grant.stateHash()).hasSize(64).isNotEqualTo(state);
		assertThat(grant.clientId()).isEqualTo("cid-1");
		assertThat(grant.secretCipher()).isNotEqualTo("csec-1");
		assertThat(grant.usedAt()).isNull();
		assertThat(grant.expiresAt()).isAfter(grant.createdAt());

		// step 2: callback — workspace resolved from the grant, claimed once, connected
		this.mockMvc.perform(get("/oauth/callback").session(session).param("state", state).param("code", "code-9"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/w/private/accounts"))
			.andExpect(flash().attribute("notice", containsString("alice@mastodon.social")));

		var conn = this.connections.findByWorkspaceIdAndPlatformAndProviderPrincipal(workspaceId, "mastodon",
				"alice@mastodon.social");
		assertThat(conn).isPresent();
		assertThat(conn.get().mode()).isEqualTo("oauth");
		assertThat(conn.get().enabled()).isTrue();
		assertThat(this.grants.findById(grant.id()).orElseThrow().usedAt()).isNotNull();

		// step 3: replay of the same state fails closed
		this.mockMvc.perform(get("/oauth/callback").session(session).param("state", state).param("code", "code-9"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/"))
			.andExpect(flash().attribute("error", containsString("Unknown or expired")));
		assertThat(this.connections.findAllByWorkspaceIdOrderByPlatformAscProviderPrincipalAsc(workspaceId)).hasSize(1);
	}

	@Test
	void callbackWithUnknownStateOrProviderErrorFailsClosed() throws Exception {
		MockHttpSession session = login();

		this.mockMvc.perform(get("/oauth/callback").session(session).param("state", "nope").param("code", "c"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/"))
			.andExpect(flash().attribute("error", containsString("Unknown or expired")));

		// provider denial: start a grant, then callback with error instead of code
		MvcResult start = this.mockMvc
			.perform(post("/w/private/accounts/oauth/start").with(csrf())
				.session(session)
				.param("platform", "mastodon")
				.param("host", "mastodon.social"))
			.andExpect(status().is3xxRedirection())
			.andReturn();
		String state = start.getResponse().getRedirectedUrl();
		state = state.substring(state.lastIndexOf('=') + 1);
		this.mockMvc
			.perform(get("/oauth/callback").session(session).param("state", state).param("error", "access_denied"))
			.andExpect(status().is3xxRedirection())
			.andExpect(redirectedUrl("/"))
			.andExpect(flash().attribute("error", containsString("denied")));
		assertThat(this.connections.findAll()).isEmpty();
	}

	@Test
	void oauthStartFormIsOfferedOnlyForOauthCapablePlatforms() throws Exception {
		MockHttpSession session = login();
		this.mockMvc.perform(get("/w/private/accounts").session(session))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("Connect mastodon via OAuth")));
	}

}
