package com.patbaumgartner.socialcrossposter.accounts;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.patbaumgartner.socialcrossposter.platform.ExperimentalPlatforms;
import com.patbaumgartner.socialcrossposter.platform.OAuthFlow;
import com.patbaumgartner.socialcrossposter.platform.OAuthFlowRegistry;
import com.patbaumgartner.socialcrossposter.platform.OauthProperties;
import com.patbaumgartner.socialcrossposter.platform.PlatformProbe;
import com.patbaumgartner.socialcrossposter.platform.PlatformRegistry;
import com.patbaumgartner.socialcrossposter.platform.ProbeException;
import com.patbaumgartner.socialcrossposter.workspace.Workspace;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceException;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Unit tests for {@link OauthService} ( third slice — Mastodon OAuth, /007/013): start
 * registers the app, persists a single-use workspace-bound grant with the state stored
 * only as a SHA-256 hash and the client secret sealed; complete resolves the workspace
 * from the grant (never from the URL), claims the grant exactly once, exchanges the code
 * and hands the {@code <host> <token>} pair to the regular connect path (mode
 * {@code oauth}); unknown, expired, replayed or denied grants fail closed with sanitized
 * errors. Mocked collaborators, real {@link SecretCipher} so seal/open round-trips are
 * exercised.
 */
class OauthServiceTest {

	private static final Long WS = 1L;

	private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-01T12:00:00Z");

	private OAuthGrantRepository grants;

	private SecretCipher secrets;

	private WorkspaceRepository workspaces;

	private PlatformRegistry platforms;

	private OAuthFlowRegistry flows;

	private ConnectionService connections;

	private OauthService service;

	private OAuthFlow flow;

	private PlatformProbe probe;

	private OAuthRefreshRepository refreshes;

	@BeforeEach
	void setUp() {
		this.grants = mock(OAuthGrantRepository.class);
		this.secrets = new SecretCipher(
				new SecretsProperties("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", "test-v1"));
		this.workspaces = mock(WorkspaceRepository.class);
		this.platforms = mock(PlatformRegistry.class);
		this.flows = mock(OAuthFlowRegistry.class);
		this.connections = mock(ConnectionService.class);
		ExperimentalPlatforms experimentals = mock(ExperimentalPlatforms.class);
		this.refreshes = mock(OAuthRefreshRepository.class);
		this.service = new OauthService(this.grants, this.secrets, this.workspaces, this.platforms, this.flows,
				this.connections, this.refreshes, experimentals, new OauthProperties("http://localhost:8080",
						Duration.ofMinutes(10), null, new OauthProperties.X(null, null, null), null));
		this.flow = mock(OAuthFlow.class);
		this.probe = mock(PlatformProbe.class);
	}

	private Workspace active() {
		return new Workspace(WS, "private", "Private", "#3b82f6", "Europe/Zurich", NOW, null, null, null, null, false,
				false, NOW);
	}

	private void stubMastodon() {
		given(this.workspaces.findById(WS)).willReturn(Optional.of(active()));
		given(this.platforms.find("mastodon")).willReturn(Optional.of(this.probe));
		given(this.probe.oauthSupported()).willReturn(true);
		given(this.flows.find("mastodon")).willReturn(Optional.of(this.flow));
		given(this.flow.registerApp("mastodon.social", "http://localhost:8080/oauth/callback"))
			.willReturn(new OAuthFlow.ClientRegistration("cid-1", "csec-1"));
		given(this.flow.authorizeUrl(eq("mastodon.social"), eq("cid-1"), eq("http://localhost:8080/oauth/callback"),
				anyString()))
			.willAnswer((inv) -> "https://mastodon.social/oauth/authorize?state=" + inv.getArgument(3));
		// default interface method: real behavior ("<host> <token>") on the mock
		given(this.flow.credentialForGrant(any(), anyString())).willAnswer((inv) -> inv.callRealMethod());
	}

	@Test
	void startPersistsSingleUseGrantWithHashedStateAndSealedClientSecret() {
		stubMastodon();

		OauthService.StartResult result = this.service.start(WS, "private", "mastodon", "mastodon.social");

		assertThat(result.authorizeUrl()).startsWith("https://mastodon.social/oauth/authorize?state=");
		String state = result.authorizeUrl().substring(result.authorizeUrl().lastIndexOf('=') + 1);
		ArgumentCaptor<OAuthGrant> captor = ArgumentCaptor.forClass(OAuthGrant.class);
		verify(this.grants).save(captor.capture());
		OAuthGrant saved = captor.getValue();
		assertThat(saved.workspaceId()).isEqualTo(WS);
		assertThat(saved.platform()).isEqualTo("mastodon");
		assertThat(saved.host()).isEqualTo("mastodon.social");
		assertThat(saved.stateHash()).hasSize(64).isNotEqualTo(state); // only the SHA-256
																		// is stored
		assertThat(saved.clientId()).isEqualTo("cid-1");
		assertThat(saved.secretCipher()).isNotEqualTo("csec-1"); // sealed, never
																	// plaintext
		assertThat(saved.redirectUri()).isEqualTo("http://localhost:8080/oauth/callback");
		assertThat(saved.expiresAt()).isAfter(OffsetDateTime.now().plusMinutes(9));
		assertThat(saved.usedAt()).isNull();
		verify(this.grants).deleteExpired(any(OffsetDateTime.class));
	}

	@Test
	void startRejectsPlatformWithoutOauthAndArchivedWorkspace() {
		given(this.workspaces.findById(WS)).willReturn(Optional.of(active()));
		given(this.platforms.find("telegram")).willReturn(Optional.of(this.probe));
		given(this.probe.oauthSupported()).willReturn(false);
		assertThatThrownBy(() -> this.service.start(WS, "private", "telegram", "x")).isInstanceOf(ProbeException.class)
			.hasMessageContaining("does not offer OAuth");

		Workspace archived = new Workspace(WS, "private", "Private", "#3b82f6", "Europe/Zurich", NOW, null, null, null,
				null, false, true, NOW);
		given(this.workspaces.findById(WS)).willReturn(Optional.of(archived));
		assertThatThrownBy(() -> this.service.start(WS, "private", "mastodon", "mastodon.social"))
			.isInstanceOf(WorkspaceException.class);
		verify(this.grants, never()).save(any());
	}

	private static final String RAW_STATE = "raw-state-token";

	private OAuthGrant pendingGrant() {
		// the service compares against the real clock — build the grant relative to it
		OffsetDateTime now = OffsetDateTime.now();
		String stateHash = sha256(RAW_STATE);
		var sealed = this.secrets.seal(SecretCipher.associatedData("private", "mastodon", "oauth-grant:" + stateHash),
				"csec-1");
		return new OAuthGrant(5L, WS, "mastodon", "mastodon.social", stateHash, "cid-1", sealed.ciphertext(),
				sealed.nonce(), sealed.keyId(), "http://localhost:8080/oauth/callback", now.minusMinutes(1),
				now.plusMinutes(9), null);
	}

	@Test
	void completeExchangesCodeAndConnectsThroughRegularPathWithOauthMode() {
		OAuthGrant grant = pendingGrant();
		given(this.grants.findByStateHash(sha256(RAW_STATE))).willReturn(Optional.of(grant));
		given(this.grants.claim(eq(5L), any(OffsetDateTime.class))).willReturn(1);
		given(this.workspaces.findById(WS)).willReturn(Optional.of(active()));
		stubMastodon();
		given(this.flow.exchangeCode("mastodon.social", "cid-1", "csec-1", "code-9",
				"http://localhost:8080/oauth/callback"))
			.willReturn(new OAuthFlow.TokenExchange("tok-123", null));
		ConnectionService.ConnectionView view = new ConnectionService.ConnectionView(9L, "mastodon", "oauth",
				"alice@mastodon.social", "alice@mastodon.social", "OK", NOW, true);
		given(this.connections.connect(WS, "private", "mastodon", "oauth", null, "mastodon.social tok-123"))
			.willReturn(ConnectionService.ConnectResult.created(view));

		// the provider sends the raw state; only its SHA-256 hash is stored/looked up
		OauthService.CompleteResult result = this.service.complete(RAW_STATE, "code-9", null);

		assertThat(result.workspaceSlug()).isEqualTo("private");
		assertThat(result.error()).isNull();
		assertThat(result.notice()).contains("alice@mastodon.social");
		// the workspace comes from the grant row, and the credential keeps the pasted
		// '<host> <token>' shape so probe/storage/publishing are unchanged
		verify(this.connections).connect(WS, "private", "mastodon", "oauth", null, "mastodon.social tok-123");
		verify(this.grants).claim(eq(5L), any(OffsetDateTime.class));
		// no refresh token issued -> no refresh row (reconnect manually later)
		verify(this.refreshes, never()).save(any());
	}

	@Test
	void completeWithRefreshTokenPersistsSealedRefreshMaterialOnTheConnection() {
		OAuthGrant grant = pendingGrant();
		given(this.grants.findByStateHash(sha256(RAW_STATE))).willReturn(Optional.of(grant));
		given(this.grants.claim(eq(5L), any(OffsetDateTime.class))).willReturn(1);
		given(this.workspaces.findById(WS)).willReturn(Optional.of(active()));
		stubMastodon();
		given(this.flow.supportsRefresh()).willReturn(true);
		given(this.flow.exchangeCode("mastodon.social", "cid-1", "csec-1", "code-9",
				"http://localhost:8080/oauth/callback"))
			.willReturn(new OAuthFlow.TokenExchange("tok-123", "rt-9"));
		ConnectionService.ConnectionView view = new ConnectionService.ConnectionView(9L, "mastodon", "oauth",
				"alice@mastodon.social", "alice@mastodon.social", "OK", NOW, true);
		given(this.connections.connect(WS, "private", "mastodon", "oauth", null, "mastodon.social tok-123"))
			.willReturn(ConnectionService.ConnectResult.created(view));

		OauthService.CompleteResult result = this.service.complete(RAW_STATE, "code-9", null);

		assertThat(result.error()).isNull();
		verify(this.refreshes).deleteByConnectionId(9L);
		ArgumentCaptor<OAuthRefresh> captor = ArgumentCaptor.forClass(OAuthRefresh.class);
		verify(this.refreshes).save(captor.capture());
		OAuthRefresh saved = captor.getValue();
		assertThat(saved.connectionId()).isEqualTo(9L);
		assertThat(saved.workspaceId()).isEqualTo(WS);
		assertThat(saved.platform()).isEqualTo("mastodon");
		assertThat(saved.host()).isEqualTo("mastodon.social");
		assertThat(saved.clientId()).isEqualTo("cid-1");
		// sealed blob, never plaintext; opens with the refresh AAD to the JSON
		// holding both secrets
		assertThat(saved.refreshCipher()).doesNotContain("rt-9").doesNotContain("csec-1");
		String blob = this.secrets.open(
				SecretCipher.associatedData("private", "mastodon", "alice@mastodon.social:oauth-refresh"),
				new SecretCipher.SealedSecret(saved.refreshCipher(), saved.refreshNonce(), saved.refreshKeyId()));
		assertThat(blob).contains("\"refreshToken\":\"rt-9\"").contains("\"clientSecret\":\"csec-1\"");
	}

	@Test
	void completeFailsClosedOnUnknownExpiredReplayedOrDeniedGrants() {
		given(this.grants.findByStateHash(anyString())).willReturn(Optional.empty());
		assertThatThrownBy(() -> this.service.complete("x", "code", null)).isInstanceOf(ProbeException.class)
			.hasMessageContaining("Unknown or expired");

		OffsetDateTime now = OffsetDateTime.now();
		OAuthGrant expired = new OAuthGrant(5L, WS, "mastodon", "mastodon.social", sha256(RAW_STATE), "cid-1", "c", "n",
				"k", "http://localhost:8080/oauth/callback", now.minusMinutes(20), now.minusMinutes(1), null);
		given(this.grants.findByStateHash(sha256(RAW_STATE))).willReturn(Optional.of(expired));
		assertThatThrownBy(() -> this.service.complete(RAW_STATE, "code", null)).isInstanceOf(ProbeException.class)
			.hasMessageContaining("Unknown or expired");

		OAuthGrant grant = pendingGrant();
		given(this.grants.findByStateHash(sha256(RAW_STATE))).willReturn(Optional.of(grant));
		// claim race lost: replayed callback
		given(this.grants.claim(eq(5L), any(OffsetDateTime.class))).willReturn(0);
		assertThatThrownBy(() -> this.service.complete(RAW_STATE, "code", null)).isInstanceOf(ProbeException.class)
			.hasMessageContaining("already used");

		// provider denial (error param) after a successful claim
		given(this.grants.claim(eq(5L), any(OffsetDateTime.class))).willReturn(1);
		given(this.workspaces.findById(WS)).willReturn(Optional.of(active()));
		assertThatThrownBy(() -> this.service.complete(RAW_STATE, "code", "access_denied"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("denied")
			.satisfies((ex) -> assertThat(ex.getMessage()).doesNotContain("access_denied"));
		verify(this.flow, never()).exchangeCode(anyString(), anyString(), anyString(), anyString(), anyString());
		verify(this.connections, never()).connect(any(), anyString(), anyString(), anyString(), any(), anyString());
	}

	private static String sha256(String value) {
		try {
			return java.util.HexFormat.of()
				.formatHex(java.security.MessageDigest.getInstance("SHA-256")
					.digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
		}
		catch (java.security.NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
