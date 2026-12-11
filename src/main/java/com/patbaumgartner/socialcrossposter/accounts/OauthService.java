package com.patbaumgartner.socialcrossposter.accounts;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceService;

/**
 * Server-side OAuth 2.0 authorization-code grants (UC-02 third slice — Mastodon OAuth,
 * ADR-006/ADR-007/ADR-013). {@link #start} registers a client app on the instance and
 * persists a short-lived, single-use grant row whose workspace binding decides where the
 * credentials land (the callback never takes the workspace from the URL — a tab switch
 * cannot retarget a grant); the state token is stored only as a SHA-256 hash and the
 * client secret sealed with AAD bound to workspace + platform + state hash (ADR-007).
 * {@link #complete} claims the grant exactly once (conditional update), exchanges the
 * code, and hands the resulting {@code <host> <access-token>} pair to the regular
 * {@link ConnectionService#connect} path — so probing, encrypted storage, duplicate
 * principal handling and the disabled-on-failure audit trail are exactly the pasted
 * flow's (mode {@code oauth}). All errors are sanitized and never contain tokens.
 */
@Service
public class OauthService {

	private final OAuthGrantRepository grants;

	private final SecretCipher secrets;

	private final WorkspaceRepository workspaces;

	private final PlatformRegistry platforms;

	private final OAuthFlowRegistry flows;

	private final ConnectionService connections;

	private final OAuthRefreshRepository refreshes;

	private final ExperimentalPlatforms experimentals;

	private final OauthProperties properties;

	private final SecureRandom random = new SecureRandom();

	public OauthService(OAuthGrantRepository grants, SecretCipher secrets, WorkspaceRepository workspaces,
			PlatformRegistry platforms, OAuthFlowRegistry flows, ConnectionService connections,
			OAuthRefreshRepository refreshes, ExperimentalPlatforms experimentals, OauthProperties properties) {
		this.grants = grants;
		this.secrets = secrets;
		this.workspaces = workspaces;
		this.platforms = platforms;
		this.flows = flows;
		this.connections = connections;
		this.refreshes = refreshes;
		this.experimentals = experimentals;
		this.properties = properties;
	}

	public record StartResult(String authorizeUrl) {
	}

	public record CompleteResult(String workspaceSlug, String notice, String error) {
	}

	/**
	 * Starts an OAuth flow for a platform + instance host: validates the host (SSRF,
	 * fresh DNS), registers the app, persists the grant and returns the provider
	 * authorize URL to redirect the browser to.
	 */
	@Transactional
	public StartResult start(Long workspaceId, String workspaceSlug, String platform, String host) {
		WorkspaceService.assertActive(
				this.workspaces.findById(workspaceId).orElseThrow(() -> new ProbeException("Unknown workspace.")));
		this.experimentals.requireConnectable(platform);
		PlatformProbe probe = this.platforms.find(platform)
			.orElseThrow(() -> new ProbeException("Unsupported platform: " + platform));
		if (!probe.oauthSupported()) {
			throw new ProbeException("Platform '" + platform + "' does not offer OAuth connect.");
		}
		OAuthFlow flow = this.flows.find(platform)
			.orElseThrow(() -> new ProbeException("Platform '" + platform + "' does not offer OAuth connect."));
		String redirectUri = this.properties.publicBaseUrl().replaceAll("/+$", "") + "/oauth/callback";
		OAuthFlow.ClientRegistration registration = flow.registerApp(host, redirectUri);
		String state = newToken();
		String stateHash = sha256Hex(state);
		OffsetDateTime now = OffsetDateTime.now();
		this.grants.deleteExpired(now);
		var sealed = this.secrets.seal(SecretCipher.associatedData(workspaceSlug, platform, "oauth-grant:" + stateHash),
				registration.clientSecret());
		this.grants.save(new OAuthGrant(null, workspaceId, platform, host == null ? "" : host.trim(), stateHash,
				registration.clientId(), sealed.ciphertext(), sealed.nonce(), sealed.keyId(), redirectUri, now,
				now.plus(this.properties.grantTtl()), null));
		return new StartResult(flow.authorizeUrl(host, registration.clientId(), redirectUri, state));
	}

	/**
	 * Completes an OAuth flow at the callback: resolves the grant by state hash (fail
	 * closed when unknown/expired), claims it single-use, exchanges the code for an
	 * access token and connects the workspace through the regular probe path. The
	 * returned slug is the grant's workspace — never a URL parameter.
	 */
	@Transactional
	public CompleteResult complete(String state, String code, String error) {
		OAuthGrant grant = this.grants.findByStateHash(sha256Hex(state == null ? "" : state))
			.orElseThrow(() -> new ProbeException("Unknown or expired OAuth grant — start the connect again."));
		OffsetDateTime now = OffsetDateTime.now();
		if (grant.usedAt() != null || !now.isBefore(grant.expiresAt())) {
			throw new ProbeException("Unknown or expired OAuth grant — start the connect again.");
		}
		if (this.grants.claim(grant.id(), now) == 0) {
			throw new ProbeException("This OAuth grant was already used — start the connect again.");
		}
		Workspace workspace = this.workspaces.findById(grant.workspaceId())
			.orElseThrow(() -> new ProbeException("Unknown workspace."));
		WorkspaceService.assertActive(workspace);
		if (error != null && !error.isBlank()) {
			throw new ProbeException("The provider denied the authorization request — connect was not completed.");
		}
		if (code == null || code.isBlank()) {
			throw new ProbeException("The provider returned no authorization code — start the connect again.");
		}
		OAuthFlow flow = this.flows.find(grant.platform())
			.orElseThrow(
					() -> new ProbeException("Platform '" + grant.platform() + "' no longer offers OAuth connect."));
		String clientSecret = this.secrets.open(
				SecretCipher.associatedData(workspace.slug(), grant.platform(), "oauth-grant:" + grant.stateHash()),
				new SecretCipher.SealedSecret(grant.secretCipher(), grant.secretNonce(), grant.secretKeyId()));
		OAuthFlow.TokenExchange exchange = flow.exchangeCode(grant.host(), grant.clientId(), clientSecret, code,
				grant.redirectUri());
		// same credential shape as the pasted flow, so probe/storage/publishing are
		// unchanged (UC-02 seventh slice: the flow decides the shape — LinkedIn stores
		// a bare access token, Mastodon '<host> <access-token>')
		ConnectionService.ConnectResult result = this.connections.connect(grant.workspaceId(), workspace.slug(),
				grant.platform(), "oauth", null, flow.credentialForGrant(grant.host(), exchange.accessToken()));
		if (result.connection() == null) {
			return new CompleteResult(workspace.slug(), null, result.error());
		}
		// UC-02 fifth slice: when the grant issued a refresh token, persist the refresh
		// material (sealed, AAD-bound) on the connection so an expired access token can
		// be
		// refreshed server-side without a browser round-trip
		if (flow.supportsRefresh() && exchange.refreshToken() != null && !exchange.refreshToken().isBlank()) {
			persistRefresh(grant.workspaceId(), workspace.slug(), result.connection().id(), grant.platform(),
					grant.host(), grant.clientId(), clientSecret, exchange.refreshToken(),
					result.connection().providerPrincipal());
		}
		return new CompleteResult(workspace.slug(),
				(result.existing() ? "Already connected: " : "Connected ") + result.connection().providerPrincipal(),
				null);
	}

	private void persistRefresh(Long workspaceId, String workspaceSlug, Long connectionId, String platform, String host,
			String clientId, String clientSecret, String refreshToken, String principal) {
		OffsetDateTime now = OffsetDateTime.now();
		var sealed = this.secrets.seal(
				SecretCipher.associatedData(workspaceSlug, platform, principal + ":oauth-refresh"),
				OAuthRefresh.blobJson(clientSecret, refreshToken));
		this.refreshes.deleteByConnectionId(connectionId);
		this.refreshes.save(new OAuthRefresh(null, workspaceId, connectionId, platform, host, clientId,
				sealed.ciphertext(), sealed.nonce(), sealed.keyId(), now, now));
	}

	private String newToken() {
		byte[] bytes = new byte[32];
		this.random.nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	private static String sha256Hex(String value) {
		try {
			return HexFormat.of()
				.formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
