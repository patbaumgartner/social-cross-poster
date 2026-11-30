package com.patbaumgartner.socialcrossposter.ai;

import java.time.OffsetDateTime;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.patbaumgartner.socialcrossposter.accounts.SecretCipher;
import com.patbaumgartner.socialcrossposter.accounts.SecretsProperties;
import com.patbaumgartner.socialcrossposter.workspace.Workspace;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceException;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Unit tests for {@link AiSettingsService} (UC-16 first slice, ADR-014/ADR-016):
 * fail-closed validation, the ADR-016 "disabled until everything is configured" rule, the
 * sealed API key (real {@link SecretCipher} with a test-only key; round-trip via the
 * AAD-bound {@code <slug>:ai:api-key} purpose), the archive guard and preservation of all
 * other workspace fields. Mocked repository, no Spring context.
 */
class AiSettingsServiceTest {

	// Test-only key: 32 bytes base64. Never used outside tests.
	private static final String TEST_KEY = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

	private static final Long WS = 1L;

	private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-11-30T10:00:00Z");

	private WorkspaceRepository workspaces;

	private SecretCipher secrets;

	private AiSettingsService service;

	private Workspace active;

	@BeforeEach
	void setUp() {
		this.workspaces = mock(WorkspaceRepository.class);
		this.secrets = new SecretCipher(new SecretsProperties(TEST_KEY, "test-v1"));
		this.service = new AiSettingsService(this.workspaces, this.secrets);
		this.active = new Workspace(WS, "private", "Private", "#3b82f6", "Europe/Zurich", NOW, "de,en", "Friendly.",
				"Voxxed Days.", "https://example.com", true, false, null);
		given(this.workspaces.findBySlug("private")).willReturn(Optional.of(this.active));
		given(this.workspaces.save(any(Workspace.class))).willAnswer((inv) -> inv.getArgument(0));
	}

	@Test
	void enableWithFullConfigurationSealsKeyAndPreservesAllOtherFields() {
		Workspace saved = this.service.update("private", true, "gpt-5.1", "eu-central", "5000", "sk-test-key-123");

		ArgumentCaptor<Workspace> captor = ArgumentCaptor.forClass(Workspace.class);
		verify(this.workspaces).save(captor.capture());
		Workspace persisted = captor.getValue();
		assertThat(persisted.id()).isEqualTo(WS);
		assertThat(persisted.slug()).isEqualTo("private");
		assertThat(persisted.label()).isEqualTo("Private");
		assertThat(persisted.color()).isEqualTo("#3b82f6");
		assertThat(persisted.timezone()).isEqualTo("Europe/Zurich");
		assertThat(persisted.createdAt()).isEqualTo(NOW);
		assertThat(persisted.languages()).isEqualTo("de,en");
		assertThat(persisted.brandVoice()).isEqualTo("Friendly.");
		assertThat(persisted.eventFacts()).isEqualTo("Voxxed Days.");
		assertThat(persisted.eventLinks()).isEqualTo("https://example.com");
		assertThat(persisted.notifySnippets()).isTrue();
		assertThat(persisted.archived()).isFalse();
		assertThat(persisted.aiEnabled()).isTrue();
		assertThat(persisted.aiModel()).isEqualTo("gpt-5.1");
		assertThat(persisted.aiRegion()).isEqualTo("eu-central");
		assertThat(persisted.aiBudgetCents()).isEqualTo(5000);
		assertThat(persisted.aiSecretCipher()).isNotBlank();
		assertThat(persisted.aiSecretNonce()).isNotBlank();
		assertThat(persisted.aiSecretKeyId()).isEqualTo("test-v1");
		// the sealed key round-trips only with the right workspace + purpose AAD
		// (ADR-007)
		var sealed = new SecretCipher.SealedSecret(persisted.aiSecretCipher(), persisted.aiSecretNonce(),
				persisted.aiSecretKeyId());
		assertThat(this.secrets.open(SecretCipher.associatedData("private", "ai", AiSettingsService.SECRET_PURPOSE),
				sealed))
			.isEqualTo("sk-test-key-123");
		assertThatThrownBy(() -> this.secrets
			.open(SecretCipher.associatedData("other", "ai", AiSettingsService.SECRET_PURPOSE), sealed))
			.isInstanceOf(IllegalStateException.class);
		assertThat(saved).isSameAs(persisted);
		assertThat(AiSettingsService.isEnabled(persisted)).isTrue();
	}

	@Test
	void enableFailsClosedWhenAnyRequiredPieceIsMissing() {
		// no model
		assertThatThrownBy(() -> this.service.update("private", true, " ", "eu-central", "5000", "sk-test-key-123"))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("disabled until");
		// no region
		assertThatThrownBy(() -> this.service.update("private", true, "gpt-5.1", null, "5000", "sk-test-key-123"))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("disabled until");
		// no budget
		assertThatThrownBy(() -> this.service.update("private", true, "gpt-5.1", "eu-central", "", "sk-test-key-123"))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("disabled until");
		// no key at all (nothing stored, blank input)
		assertThatThrownBy(() -> this.service.update("private", true, "gpt-5.1", "eu-central", "5000", " "))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("disabled until");
		verify(this.workspaces, never()).save(any());
	}

	@Test
	void invalidModelRegionBudgetOrKeyFailClosedAndSaveNothing() {
		assertThatThrownBy(() -> this.service.update("private", false, "bad model!", null, null, null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("Model");
		assertThatThrownBy(() -> this.service.update("private", false, null, "EU Central!", null, null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("region");
		assertThatThrownBy(() -> this.service.update("private", false, null, null, "abc", null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("whole number");
		assertThatThrownBy(() -> this.service.update("private", false, null, null, "0", null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("between");
		assertThatThrownBy(() -> this.service.update("private", false, null, null, "100000001", null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("between");
		assertThatThrownBy(() -> this.service.update("private", false, null, null, null, "short"))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("API key");
		verify(this.workspaces, never()).save(any());
	}

	@Test
	void blankApiKeyKeepsTheStoredSealedKeyAndDisableStoresFlagOnly() {
		Workspace withKey = configured();
		given(this.workspaces.findBySlug("private")).willReturn(Optional.of(withKey));

		Workspace saved = this.service.update(" private ", false, " ", " ", " ", " ");

		assertThat(saved.aiEnabled()).isFalse();
		assertThat(saved.aiModel()).isNull();
		assertThat(saved.aiRegion()).isNull();
		assertThat(saved.aiBudgetCents()).isNull();
		assertThat(saved.aiSecretCipher()).isEqualTo(withKey.aiSecretCipher());
		assertThat(saved.aiSecretNonce()).isEqualTo(withKey.aiSecretNonce());
		assertThat(saved.aiSecretKeyId()).isEqualTo(withKey.aiSecretKeyId());
		assertThat(AiSettingsService.isEnabled(saved)).isFalse();
	}

	@Test
	void newApiKeyReplacesTheStoredOne() {
		Workspace withKey = configured();
		given(this.workspaces.findBySlug("private")).willReturn(Optional.of(withKey));

		Workspace saved = this.service.update("private", true, "gpt-5.1", "eu-central", "5000", "sk-new-key-456");

		assertThat(saved.aiSecretCipher()).isNotEqualTo(withKey.aiSecretCipher());
		var sealed = new SecretCipher.SealedSecret(saved.aiSecretCipher(), saved.aiSecretNonce(),
				saved.aiSecretKeyId());
		assertThat(this.secrets.open(SecretCipher.associatedData("private", "ai", AiSettingsService.SECRET_PURPOSE),
				sealed))
			.isEqualTo("sk-new-key-456");
	}

	@Test
	void unknownOrBlankSlugFailsClosedAndSavesNothing() {
		assertThatThrownBy(() -> this.service.update("ghost", true, "gpt-5.1", "eu-central", "5000", "sk-test-key-1"))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("Unknown workspace");
		assertThatThrownBy(() -> this.service.update("   ", true, "gpt-5.1", "eu-central", "5000", "sk-test-key-1"))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("Unknown workspace");
		verify(this.workspaces, never()).save(any());
	}

	@Test
	void archivedWorkspaceIsBlockedByTheArchiveGuard() {
		Workspace archived = new Workspace(WS, "private", "Private", "#3b82f6", "Europe/Zurich", NOW, null, null, null,
				null, false, true, NOW, true, "gpt-5.1", "eu-central", 5000, "cipher", "nonce", "test-v1");
		given(this.workspaces.findBySlug("private")).willReturn(Optional.of(archived));

		assertThatThrownBy(() -> this.service.update("private", true, "gpt-5.1", "eu-central", "5000", "sk-test-key-1"))
			.isInstanceOf(WorkspaceException.class)
			.hasMessageContaining("archived");
		verify(this.workspaces, never()).save(any());
	}

	@Test
	void isEnabledRequiresEveryPiece() {
		assertThat(AiSettingsService.isEnabled(null)).isFalse();
		assertThat(AiSettingsService.isEnabled(this.active)).isFalse();
		Workspace missingBudget = new Workspace(WS, "private", "Private", "#3b82f6", "Europe/Zurich", NOW, null, null,
				null, null, false, false, null, true, "gpt-5.1", "eu-central", null, "c", "n", "k");
		assertThat(AiSettingsService.isEnabled(missingBudget)).isFalse();
		assertThat(AiSettingsService.isEnabled(configured())).isTrue();
	}

	private Workspace configured() {
		var sealed = this.secrets.seal(SecretCipher.associatedData("private", "ai", AiSettingsService.SECRET_PURPOSE),
				"sk-test-key-123");
		return new Workspace(WS, "private", "Private", "#3b82f6", "Europe/Zurich", NOW, null, null, null, null, false,
				false, null, true, "gpt-5.1", "eu-central", 5000, sealed.ciphertext(), sealed.nonce(), sealed.keyId());
	}

}
