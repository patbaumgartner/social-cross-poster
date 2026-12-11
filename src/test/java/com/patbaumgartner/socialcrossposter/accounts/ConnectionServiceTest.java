package com.patbaumgartner.socialcrossposter.accounts;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.patbaumgartner.socialcrossposter.notify.NotificationService;
import com.patbaumgartner.socialcrossposter.platform.ExperimentalPlatforms;
import com.patbaumgartner.socialcrossposter.platform.ExperimentalProperties;
import com.patbaumgartner.socialcrossposter.platform.OAuthFlow;
import com.patbaumgartner.socialcrossposter.platform.OAuthFlowRegistry;
import com.patbaumgartner.socialcrossposter.platform.PlatformProbe;
import com.patbaumgartner.socialcrossposter.platform.PlatformRegistry;
import com.patbaumgartner.socialcrossposter.platform.ProbeException;
import com.patbaumgartner.socialcrossposter.platform.ProbeResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Unit tests for {@link ConnectionService#checkHealth} (UC-02 step 6, UC-12
 * connection/bridge-failure trigger, ADR-013): the re-probe always persists the new
 * health state, but a redacted notification event is emitted only on a transition —
 * OK&rarr;ERROR records CONNECTION_FAILED, ERROR&rarr;OK records CONNECTION_RECOVERED,
 * and steady states stay silent. Unknown/foreign ids fail closed without saving. Mocked
 * repositories/services, no Spring context.
 */
class ConnectionServiceTest {

	private static final Long WS = 1L;

	private static final OffsetDateTime NOW = OffsetDateTime.now();

	private ConnectionRepository connections;

	private AccountRepository accounts;

	private SecretCipher secrets;

	private PlatformRegistry platforms;

	private NotificationService notifications;

	private PlatformProbe probe;

	private OAuthFlowRegistry flows;

	private OAuthRefreshRepository refreshes;

	private ConnectionService service;

	@BeforeEach
	void setUp() {
		this.connections = mock(ConnectionRepository.class);
		this.accounts = mock(AccountRepository.class);
		this.secrets = mock(SecretCipher.class);
		this.platforms = mock(PlatformRegistry.class);
		this.notifications = mock(NotificationService.class);
		this.flows = mock(OAuthFlowRegistry.class);
		this.refreshes = mock(OAuthRefreshRepository.class);
		this.probe = mock(PlatformProbe.class);
		// UC-14: the gate uses the real component with the opt-in flag off (default)
		// and an empty registry (no experimental bridge adapter is wired in tests).
		this.service = new ConnectionService(this.connections, this.accounts, this.secrets, this.platforms,
				this.notifications,
				new ExperimentalPlatforms(new ExperimentalProperties(false, Map.of()), new PlatformRegistry(List.of())),
				this.flows, this.refreshes);
		given(this.connections.save(any(Connection.class))).willAnswer((inv) -> inv.getArgument(0));
		given(this.secrets.open(anyString(), any(SecretCipher.SealedSecret.class))).willReturn("token");
		given(this.secrets.seal(anyString(), anyString()))
			.willAnswer((inv) -> new SecretCipher.SealedSecret("cipher2", "nonce2", "key-1"));
		given(this.platforms.find("telegram")).willReturn(Optional.of(this.probe));
	}

	@Test
	void okToErrorSavesErrorAndEmitsConnectionFailed() {
		Connection c = connection(7L, "OK");
		given(this.connections.findByIdAndWorkspaceId(7L, WS)).willReturn(Optional.of(c));
		willThrow(new ProbeException("provider rejected the credential")).given(this.probe).probe("pasted", "token");

		this.service.checkHealth(WS, "private", 7L);

		assertThat(savedHealth()).isEqualTo("ERROR");
		verify(this.notifications).notifyConnectionFailed(WS, c);
		verify(this.notifications, never()).notifyConnectionRecovered(any(), any());
	}

	@Test
	void errorToErrorSavesErrorWithoutAnyNotification() {
		Connection c = connection(7L, "ERROR");
		given(this.connections.findByIdAndWorkspaceId(7L, WS)).willReturn(Optional.of(c));
		willThrow(new ProbeException("still rejected")).given(this.probe).probe("pasted", "token");

		this.service.checkHealth(WS, "private", 7L);

		assertThat(savedHealth()).isEqualTo("ERROR");
		verifyNoInteractions(this.notifications);
	}

	@Test
	void errorToOkSavesOkAndEmitsConnectionRecovered() {
		Connection c = connection(7L, "ERROR");
		given(this.connections.findByIdAndWorkspaceId(7L, WS)).willReturn(Optional.of(c));
		given(this.probe.probe("pasted", "token")).willReturn(new ProbeResult("@newsbot", "News bot"));

		this.service.checkHealth(WS, "private", 7L);

		assertThat(savedHealth()).isEqualTo("OK");
		verify(this.notifications).notifyConnectionRecovered(WS, c);
		verify(this.notifications, never()).notifyConnectionFailed(any(), any());
	}

	@Test
	void okToOkSavesOkWithoutAnyNotification() {
		Connection c = connection(7L, "OK");
		given(this.connections.findByIdAndWorkspaceId(7L, WS)).willReturn(Optional.of(c));
		given(this.probe.probe("pasted", "token")).willReturn(new ProbeResult("@newsbot", "News bot"));

		this.service.checkHealth(WS, "private", 7L);

		assertThat(savedHealth()).isEqualTo("OK");
		verifyNoInteractions(this.notifications);
	}

	@Test
	void foreignIdFailsClosedWithoutSaveOrNotification() {
		given(this.connections.findByIdAndWorkspaceId(99L, WS)).willReturn(Optional.empty());

		assertThatThrownBy(() -> this.service.checkHealth(WS, "private", 99L)).isInstanceOf(ProbeException.class);

		verify(this.connections, never()).save(any());
		verifyNoInteractions(this.notifications);
	}

	@Test
	void connectRejectsWhatsAppBusinessPermanentlyBeforeAnyProbeOrSave() {
		assertThatThrownBy(() -> this.service.connect(WS, "private", "whatsapp-business", "pasted", "Biz", "secret"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("WhatsApp Business is not supported")
			.hasMessageNotContaining("ADR-");

		verify(this.platforms, never()).find(anyString());
		verify(this.connections, never()).save(any());
		verifyNoInteractions(this.probe);
	}

	@Test
	void connectRejectsExperimentalTargetWhileOptInDisabled() {
		assertThatThrownBy(() -> this.service.connect(WS, "private", "signal", "pasted", "Sig", "secret"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("disabled");

		verify(this.platforms, never()).find(anyString());
		verify(this.connections, never()).save(any());
		verifyNoInteractions(this.probe);
	}

	@Test
	void connectRejectsExperimentalTargetWithoutFeasibilityRecordEvenWhenEnabled() {
		ConnectionService enabled = new ConnectionService(this.connections, this.accounts, this.secrets, this.platforms,
				this.notifications,
				new ExperimentalPlatforms(new ExperimentalProperties(true, Map.of()), new PlatformRegistry(List.of())),
				this.flows, this.refreshes);

		assertThatThrownBy(() -> enabled.connect(WS, "private", "whatsapp-status", "pasted", "Status", "secret"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("feasibility");

		verify(this.platforms, never()).find(anyString());
		verify(this.connections, never()).save(any());
		verifyNoInteractions(this.probe);
	}

	@Test
	void connectRejectsExperimentalTargetWithRecordButNoWiredBridgeAdapter() {
		ConnectionService recorded = new ConnectionService(this.connections, this.accounts, this.secrets,
				this.platforms, this.notifications,
				new ExperimentalPlatforms(new ExperimentalProperties(true, Map.of("signal", "2026-11-17 test record")),
						new PlatformRegistry(List.of())),
				this.flows, this.refreshes);

		assertThatThrownBy(() -> recorded.connect(WS, "private", "signal", "pasted", "Sig", "secret"))
			.isInstanceOf(ProbeException.class)
			.hasMessageContaining("no bridge adapter");

		verify(this.platforms, never()).find(anyString());
		verify(this.connections, never()).save(any());
		verifyNoInteractions(this.probe);
	}

	@Test
	void addDestinationOnExperimentalConnectionFailsClosedWithoutSave() {
		Connection signal = new Connection(7L, WS, "signal", "pasted", "+41791234567", "Signal", "cipher", "nonce",
				"key-1", "OK", NOW, true, NOW, NOW);
		given(this.connections.findByIdAndWorkspaceId(7L, WS)).willReturn(Optional.of(signal));

		assertThatThrownBy(() -> this.service.addDestination(WS, 7L, "message", "acct-1", null, "My signal"))
			.isInstanceOf(ProbeException.class);

		verify(this.accounts, never()).save(any());
	}

	@Test
	void addStoryDestinationOnSignalConnectionFailsClosedToo() {
		Connection signal = new Connection(7L, WS, "signal", "pasted", "+41791234567", "Signal", "cipher", "nonce",
				"key-1", "OK", NOW, true, NOW, NOW);
		given(this.connections.findByIdAndWorkspaceId(7L, WS)).willReturn(Optional.of(signal));

		// UC-14 alternative flow 3: story is a separate capability; with the gate
		// closed the whole target fails closed — never a message fallback.
		assertThatThrownBy(() -> this.service.addDestination(WS, 7L, "story", "acct-1", null, "My story"))
			.isInstanceOf(ProbeException.class);

		verify(this.accounts, never()).save(any());
	}

	@Test
	void oauthConnectionWithRefreshMaterialRefreshesExpiredTokenAndRecovers() {
		Connection c = new Connection(7L, WS, "mastodon", "oauth", "alice@mastodon.social", "Alice", "cipher", "nonce",
				"key-1", "ERROR", NOW, true, NOW, NOW);
		given(this.connections.findByIdAndWorkspaceId(7L, WS)).willReturn(Optional.of(c));
		given(this.platforms.find("mastodon")).willReturn(Optional.of(this.probe));
		// old credential is rejected, the refreshed one is accepted
		willThrow(new ProbeException("expired token")).given(this.probe).probe("oauth", "token");
		given(this.probe.probe("oauth", "mastodon.social tok-new"))
			.willReturn(new ProbeResult("alice@mastodon.social", "Alice"));
		OAuthRefresh refresh = new OAuthRefresh(3L, WS, 7L, "mastodon", "mastodon.social", "cid-1", "rc", "rn", "key-1",
				NOW, NOW);
		given(this.refreshes.findByConnectionId(7L)).willReturn(Optional.of(refresh));
		given(this.secrets.open(contains(":oauth-refresh"), any(SecretCipher.SealedSecret.class)))
			.willReturn("{\"clientSecret\":\"csec-1\",\"refreshToken\":\"rt-old\"}");
		OAuthFlow flow = mock(OAuthFlow.class);
		given(flow.supportsRefresh()).willReturn(true);
		given(this.flows.find("mastodon")).willReturn(Optional.of(flow));
		given(flow.refreshAccessToken("mastodon.social", "cid-1", "csec-1", "rt-old"))
			.willReturn(new OAuthFlow.TokenExchange("tok-new", "rt-new"));

		this.service.checkHealth(WS, "private", 7L);

		assertThat(savedHealth()).isEqualTo("OK");
		// the connection was saved with the newly sealed access token, and the rotated
		// refresh token was persisted
		ArgumentCaptor<Connection> connCap = ArgumentCaptor.forClass(Connection.class);
		verify(this.connections).save(connCap.capture());
		assertThat(connCap.getValue().secretCipher()).isEqualTo("cipher2");
		ArgumentCaptor<OAuthRefresh> refCap = ArgumentCaptor.forClass(OAuthRefresh.class);
		verify(this.refreshes).save(refCap.capture());
		assertThat(refCap.getValue().connectionId()).isEqualTo(7L);
		// the recovery event carries the refreshed connection (new sealed secret)
		verify(this.notifications).notifyConnectionRecovered(eq(WS),
				org.mockito.ArgumentMatchers.argThat((conn) -> "cipher2".equals(conn.secretCipher())));
		verify(this.notifications, never()).notifyConnectionFailed(any(), any());
	}

	@Test
	void oauthConnectionWithoutRefreshMaterialStaysErrorForManualReconnect() {
		Connection c = new Connection(7L, WS, "mastodon", "oauth", "alice@mastodon.social", "Alice", "cipher", "nonce",
				"key-1", "ERROR", NOW, true, NOW, NOW);
		given(this.connections.findByIdAndWorkspaceId(7L, WS)).willReturn(Optional.of(c));
		given(this.platforms.find("mastodon")).willReturn(Optional.of(this.probe));
		willThrow(new ProbeException("expired token")).given(this.probe).probe("oauth", "token");
		given(this.refreshes.findByConnectionId(7L)).willReturn(Optional.empty());

		this.service.checkHealth(WS, "private", 7L);

		assertThat(savedHealth()).isEqualTo("ERROR");
		verifyNoInteractions(this.flows);
		verify(this.refreshes, never()).save(any());
	}

	@Test
	void rejectedRefreshStaysErrorAndEmitsConnectionFailed() {
		Connection c = new Connection(7L, WS, "mastodon", "oauth", "alice@mastodon.social", "Alice", "cipher", "nonce",
				"key-1", "OK", NOW, true, NOW, NOW);
		given(this.connections.findByIdAndWorkspaceId(7L, WS)).willReturn(Optional.of(c));
		given(this.platforms.find("mastodon")).willReturn(Optional.of(this.probe));
		willThrow(new ProbeException("expired token")).given(this.probe).probe("oauth", "token");
		OAuthRefresh refresh = new OAuthRefresh(3L, WS, 7L, "mastodon", "mastodon.social", "cid-1", "rc", "rn", "key-1",
				NOW, NOW);
		given(this.refreshes.findByConnectionId(7L)).willReturn(Optional.of(refresh));
		given(this.secrets.open(contains(":oauth-refresh"), any(SecretCipher.SealedSecret.class)))
			.willReturn("{\"clientSecret\":\"csec-1\",\"refreshToken\":\"rt-old\"}");
		OAuthFlow flow = mock(OAuthFlow.class);
		given(flow.supportsRefresh()).willReturn(true);
		given(this.flows.find("mastodon")).willReturn(Optional.of(flow));
		willThrow(new ProbeException("Mastodon instance rejected the token refresh (HTTP 400).")).given(flow)
			.refreshAccessToken("mastodon.social", "cid-1", "csec-1", "rt-old");

		this.service.checkHealth(WS, "private", 7L);

		assertThat(savedHealth()).isEqualTo("ERROR");
		verify(this.notifications).notifyConnectionFailed(WS, c);
		verify(this.refreshes, never()).save(any());
	}

	@Test
	void pastedConnectionNeverAttemptsRefresh() {
		Connection c = connection(7L, "OK");
		given(this.connections.findByIdAndWorkspaceId(7L, WS)).willReturn(Optional.of(c));
		willThrow(new ProbeException("bad token")).given(this.probe).probe("pasted", "token");

		this.service.checkHealth(WS, "private", 7L);

		assertThat(savedHealth()).isEqualTo("ERROR");
		verifyNoInteractions(this.flows, this.refreshes);
	}

	private String savedHealth() {
		ArgumentCaptor<Connection> captor = ArgumentCaptor.forClass(Connection.class);
		verify(this.connections).save(captor.capture());
		return captor.getValue().healthState();
	}

	private static Connection connection(Long id, String health) {
		return new Connection(id, WS, "telegram", "pasted", "@newsbot", "News bot", "cipher", "nonce", "key-1", health,
				NOW, true, NOW, NOW);
	}

}
