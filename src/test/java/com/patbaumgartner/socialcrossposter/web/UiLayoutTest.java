package com.patbaumgartner.socialcrossposter.web;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.patbaumgartner.socialcrossposter.workspace.WorkspaceRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Responsive-UI slice (2026-12-11): every page carries the mobile viewport meta; the
 * topbar is a semantic {@code <nav aria-label="Primary">} landmark; the stylesheet ships
 * the responsive rules (coarse-pointer touch targets, wrapping topbar, scrollable table
 * regions, narrow-screen compaction, forced-colors adaptation) and the script wraps
 * tables into keyboard-scrollable regions after load and HTMX swaps.
 */
@SpringBootTest
@AutoConfigureMockMvc
class UiLayoutTest {

	@Autowired
	MockMvc mockMvc;

	@Autowired
	WorkspaceRepository workspaces;

	@BeforeEach
	@AfterEach
	void resetState() {
		this.workspaces.deleteBySlug("acme");
	}

	private MockHttpSession login() throws Exception {
		MvcResult result = this.mockMvc.perform(formLogin().user("owner").password("test-password")).andReturn();
		return (MockHttpSession) result.getRequest().getSession();
	}

	@Test
	void everyPageCarriesTheMobileViewportMeta() throws Exception {
		this.mockMvc.perform(get("/login"))
			.andExpect(status().isOk())
			.andExpect(content()
				.string(containsString("name=\"viewport\" content=\"width=device-width, initial-scale=1\"")));
	}

	@Test
	void workspacePagesRenderThePrimaryNavLandmark() throws Exception {
		MockHttpSession session = login();
		this.mockMvc
			.perform(post("/workspaces").with(csrf()).session(session).param("slug", "acme").param("label", "Acme"))
			.andExpect(status().is3xxRedirection());

		this.mockMvc.perform(get("/w/acme/dashboard").session(session))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("<nav class=\"topbar-nav\" aria-label=\"Primary\">")));
	}

	@Test
	void stylesheetShipsTheResponsiveRules() throws Exception {
		this.mockMvc.perform(get("/assets/app.css"))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("@media (pointer: coarse)")))
			.andExpect(content().string(containsString("--target-size: 44px")))
			.andExpect(content().string(containsString("flex-wrap: wrap")))
			.andExpect(content().string(containsString(".table-wrapper")))
			.andExpect(content().string(containsString("@media (max-width: 40rem)")))
			.andExpect(content().string(containsString("@media (forced-colors: active)")));
	}

	@Test
	void stylesheetShipsTheDesignSystem() throws Exception {
		this.mockMvc.perform(get("/assets/app.css"))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("--accent:")))
			.andExpect(content().string(containsString(".brand-mark")))
			.andExpect(content().string(containsString(".login-brand")))
			.andExpect(content().string(containsString(".diff-added")));
	}

	@Test
	void loginPageShowsTheBrandHeader() throws Exception {
		this.mockMvc.perform(get("/login"))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("One draft, every channel.")))
			.andExpect(content().string(containsString("login-brand")));
	}

	@Test
	void scriptWrapsTablesAfterLoadAndHtmxSwaps() throws Exception {
		this.mockMvc.perform(get("/assets/app.js"))
			.andExpect(status().isOk())
			.andExpect(content().string(containsString("table-wrapper")))
			.andExpect(content().string(containsString("htmx:afterSwap")))
			.andExpect(content().string(containsString("role\", \"region\"")));
	}

	@Test
	void renderedPagesNeverExposeInternalIdentifiers() throws Exception {
		MockHttpSession session = login();
		this.mockMvc
			.perform(post("/workspaces").with(csrf()).session(session).param("slug", "acme").param("label", "Acme"))
			.andExpect(status().is3xxRedirection());

		for (String page : new String[] { "/w/acme/dashboard", "/w/acme/accounts", "/w/acme/contacts", "/w/acme/posts",
				"/w/acme/compose", "/w/acme/history", "/w/acme/schedules", "/w/acme/settings" }) {
			String html = this.mockMvc.perform(get(page).session(session))
				.andExpect(status().isOk())
				.andReturn()
				.getResponse()
				.getContentAsString();
			assertThat(html).as("page %s must not leak internal UC/ADR identifiers", page)
				.doesNotContain("UC-")
				.doesNotContain("ADR-");
		}
		String css = this.mockMvc.perform(get("/assets/app.css"))
			.andExpect(status().isOk())
			.andReturn()
			.getResponse()
			.getContentAsString();
		assertThat(css).doesNotContain("UC-").doesNotContain("ADR-");
	}

}
