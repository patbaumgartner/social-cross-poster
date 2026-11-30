package com.patbaumgartner.socialcrossposter.ai;

import java.time.OffsetDateTime;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.patbaumgartner.socialcrossposter.accounts.SecretCipher;
import com.patbaumgartner.socialcrossposter.accounts.SecretsProperties;
import com.patbaumgartner.socialcrossposter.content.PostRepository;
import com.patbaumgartner.socialcrossposter.workspace.Workspace;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceException;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Unit tests for {@link AiDispatchService} (UC-16 second slice, ADR-014/ADR-016): the
 * fail-closed guard chain (unknown slug, archived, not enabled, region mismatch, bad
 * input, foreign base post, concurrency bound, spending cap), the reserve → dispatch →
 * reconcile flow on {@code ai_request} rows, conservative reconciliation when usage is
 * unreported or the outcome is unknown, and that the sealed key is opened only for the
 * provider call. Mocked repositories + provider, real
 * {@link SecretCipher}/{@link AiPricing}.
 */
class AiDispatchServiceTest {

	// Test-only key: 32 bytes base64. Never used outside tests.
	private static final String TEST_KEY = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

	private static final Long WS_ID = 1L;

	private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-11-30T10:00:00Z");

	private static final AiProperties PROPS = new AiProperties("https://ai.test", "", 30_000, 512, 7);

	private WorkspaceRepository workspaces;

	private AiRequestRepository aiRequests;

	private PostRepository posts;

	private SecretCipher secrets;

	private AiProvider provider;

	private AiSuggestionService suggestions;

	private AiDispatchService service;

	private Workspace enabled;

	@BeforeEach
	void setUp() {
		this.workspaces = mock(WorkspaceRepository.class);
		this.aiRequests = mock(AiRequestRepository.class);
		this.posts = mock(PostRepository.class);
		this.secrets = new SecretCipher(new SecretsProperties(TEST_KEY, "test-v1"));
		this.provider = mock(AiProvider.class);
		this.suggestions = mock(AiSuggestionService.class);
		given(this.suggestions.store(any(Workspace.class), anyLong(), any(AiDispatchOutcome.class)))
			.willAnswer((inv) -> new AiSuggestion(7L, WS_ID, inv.getArgument(1), null, null, "REVIEW",
					"Suggested text.", "PENDING", NOW, NOW.plusDays(7), null, null));
		this.service = new AiDispatchService(this.workspaces, this.aiRequests, this.posts, this.secrets, this.provider,
				new AiPricing(), PROPS, this.suggestions);
		var sealed = this.secrets.seal(SecretCipher.associatedData("private", "ai", AiSettingsService.SECRET_PURPOSE),
				"sk-test-key-123");
		this.enabled = new Workspace(WS_ID, "private", "Private", "#3b82f6", "Europe/Zurich", NOW, "de,en", "Friendly.",
				"Voxxed Days.", null, false, false, null, true, "gpt-5.1", "eu-central", 100_000, sealed.ciphertext(),
				sealed.nonce(), sealed.keyId());
		given(this.workspaces.findBySlug("private")).willReturn(Optional.of(this.enabled));
		given(this.aiRequests.save(any(AiRequest.class))).willAnswer((inv) -> withId(inv.getArgument(0)));
		given(this.aiRequests.sumReservedOpen(WS_ID)).willReturn(0L);
		given(this.aiRequests.sumActualSettled(WS_ID)).willReturn(0L);
		given(this.aiRequests.countOpen(WS_ID)).willReturn(0L);
	}

	@Test
	void dispatchReservesCallsProviderWithOpenedKeyAndReconcilesUsage() {
		given(this.provider.dispatch(anyString(), anyString(), anyString(), any(AiCall.class)))
			.willReturn(new AiProvider.AiProviderResult("Suggested text.", 1000, 500));

		AiDispatchOutcome outcome = this.service.dispatch("private", "REVIEW", "Hello world", "en", null, null);

		// "Hello world" (11 chars -> 3 input tokens) + max 512 output tokens = 515 tokens
		// -> ceil(515 * 60 / 1000) = 31 reserved; usage 1500 tokens -> 90 actual
		assertThat(outcome.suggestionText()).isEqualTo("Suggested text.");
		assertThat(outcome.action()).isEqualTo(AiAction.REVIEW);
		assertThat(outcome.model()).isEqualTo("gpt-5.1");
		assertThat(outcome.promptTemplateVersion()).isEqualTo("v1");
		assertThat(outcome.reservedCents()).isEqualTo(31);
		assertThat(outcome.actualCents()).isEqualTo(90);
		assertThat(outcome.requestId()).isEqualTo(99L);
		// UC-16 third slice: the suggestion is persisted for the diff/accept flow
		assertThat(outcome.suggestionId()).isEqualTo(7L);
		verify(this.suggestions).store(eq(this.enabled), eq(99L), any(AiDispatchOutcome.class));
		// the sealed key was opened with the right AAD and used only for the provider
		// call
		ArgumentCaptor<AiCall> callCaptor = ArgumentCaptor.forClass(AiCall.class);
		verify(this.provider).dispatch(eq("https://ai.test"), eq("sk-test-key-123"), eq("gpt-5.1"),
				callCaptor.capture());
		assertThat(callCaptor.getValue().selectedText()).isEqualTo("Hello world");
		assertThat(callCaptor.getValue().language()).isEqualTo("en");
		assertThat(callCaptor.getValue().brandVoice()).isEqualTo("Friendly.");
		// RESERVED -> DISPATCHED -> COMPLETED rows
		ArgumentCaptor<AiRequest> rowCaptor = ArgumentCaptor.forClass(AiRequest.class);
		verify(this.aiRequests, org.mockito.Mockito.times(3)).save(rowCaptor.capture());
		assertThat(rowCaptor.getAllValues().stream().map(AiRequest::status)).containsExactly("RESERVED", "DISPATCHED",
				"COMPLETED");
		AiRequest completed = rowCaptor.getAllValues().get(2);
		assertThat(completed.reservedCents()).isEqualTo(31);
		assertThat(completed.actualCents()).isEqualTo(90);
		assertThat(completed.workspaceId()).isEqualTo(WS_ID);
		assertThat(completed.model()).isEqualTo("gpt-5.1");
	}

	@Test
	void unreportedUsageReconcilesConservativelyAgainstTheReservation() {
		given(this.provider.dispatch(anyString(), anyString(), anyString(), any(AiCall.class)))
			.willReturn(new AiProvider.AiProviderResult("Text.", -1, -1));

		AiDispatchOutcome outcome = this.service.dispatch("private", "SHORTEN", "Hello world", null, null, null);

		assertThat(outcome.actualCents()).isEqualTo(outcome.reservedCents());
		// default language falls back to the first workspace language tag
		verify(this.provider).dispatch(anyString(), anyString(), anyString(),
				org.mockito.ArgumentMatchers.argThat((AiCall c) -> c.language().equals("de")));
	}

	@Test
	void spendingCapExhaustionFailsClosedBeforeAnyReservation() {
		given(this.aiRequests.sumActualSettled(WS_ID)).willReturn(99_990L); // 10 cents
																			// remain,
																			// estimate is
																			// 31

		assertThatThrownBy(() -> this.service.dispatch("private", "REVIEW", "Hello world", "en", null, null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("Spending cap");
		verify(this.aiRequests, never()).save(any());
		verify(this.provider, never()).dispatch(anyString(), anyString(), anyString(), any());
	}

	@Test
	void notEnabledOrArchivedOrUnknownSlugFailClosed() {
		Workspace off = withAi(this.enabled, false, "eu-central");
		given(this.workspaces.findBySlug("private")).willReturn(Optional.of(off));
		assertThatThrownBy(() -> this.service.dispatch("private", "REVIEW", "Hello", "en", null, null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("not enabled");

		Workspace archived = withArchived(this.enabled, true);
		given(this.workspaces.findBySlug("private")).willReturn(Optional.of(archived));
		assertThatThrownBy(() -> this.service.dispatch("private", "REVIEW", "Hello", "en", null, null))
			.isInstanceOf(WorkspaceException.class)
			.hasMessageContaining("archived");

		assertThatThrownBy(() -> this.service.dispatch("ghost", "REVIEW", "Hello", "en", null, null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("Unknown workspace");
		verify(this.provider, never()).dispatch(anyString(), anyString(), anyString(), any());
		verify(this.aiRequests, never()).save(any());
	}

	@Test
	void invalidInputFailsClosedBeforeDispatch() {
		assertThatThrownBy(() -> this.service.dispatch("private", "NOPE", "Hello", "en", null, null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("Unknown AI action");
		assertThatThrownBy(() -> this.service.dispatch("private", "REVIEW", "   ", "en", null, null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("Select the text");
		assertThatThrownBy(() -> this.service.dispatch("private", "REVIEW", "x".repeat(20_001), "en", null, null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("too long");
		assertThatThrownBy(() -> this.service.dispatch("private", "REVIEW", "Hello", "english!", null, null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("Language");
		// base post of another workspace (or unknown) fails closed
		given(this.posts.findByIdAndWorkspaceId(anyLong(), eq(WS_ID))).willReturn(Optional.empty());
		assertThatThrownBy(() -> this.service.dispatch("private", "REVIEW", "Hello", "en", 5L, 3L))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("Unknown post");
		// one open request per workspace (concurrency bound)
		given(this.aiRequests.countOpen(WS_ID)).willReturn(1L);
		assertThatThrownBy(() -> this.service.dispatch("private", "REVIEW", "Hello", "en", null, null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("already running");
		verify(this.provider, never()).dispatch(anyString(), anyString(), anyString(), any());
		verify(this.aiRequests, never()).save(any());
	}

	@Test
	void deploymentPinnedRegionMustMatchTheWorkspaceRegion() {
		AiDispatchService pinned = new AiDispatchService(this.workspaces, this.aiRequests, this.posts, this.secrets,
				this.provider, new AiPricing(), new AiProperties("https://ai.test", "eu-central", 30_000, 512, 7),
				this.suggestions);
		Workspace usEast = withAi(this.enabled, true, "us-east");
		given(this.workspaces.findBySlug("private")).willReturn(Optional.of(usEast));

		assertThatThrownBy(() -> pinned.dispatch("private", "REVIEW", "Hello", "en", null, null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("region");
		verify(this.provider, never()).dispatch(anyString(), anyString(), anyString(), any());
		verify(this.aiRequests, never()).save(any());
	}

	@Test
	void providerRejectionMarksFailedWithZeroActualAndKeepsTheDraft() {
		given(this.provider.dispatch(anyString(), anyString(), anyString(), any(AiCall.class)))
			.willThrow(new AiProviderException(AiProviderException.Kind.REJECTED,
					"the provider rejected the request (HTTP 400)"));

		assertThatThrownBy(() -> this.service.dispatch("private", "REVIEW", "Hello world", "en", null, null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("did not complete");
		ArgumentCaptor<AiRequest> rowCaptor = ArgumentCaptor.forClass(AiRequest.class);
		verify(this.aiRequests, org.mockito.Mockito.times(3)).save(rowCaptor.capture());
		AiRequest last = rowCaptor.getAllValues().get(2);
		assertThat(last.status()).isEqualTo("FAILED");
		assertThat(last.actualCents()).isEqualTo(0);
	}

	@Test
	void providerUnknownOutcomeKeepsTheConservativeReservation() {
		given(this.provider.dispatch(anyString(), anyString(), anyString(), any(AiCall.class))).willThrow(
				new AiProviderException(AiProviderException.Kind.UNKNOWN, "the provider was unreachable or timed out"));

		assertThatThrownBy(() -> this.service.dispatch("private", "REVIEW", "Hello world", "en", null, null))
			.isInstanceOf(AiException.class)
			.hasMessageContaining("did not complete");
		ArgumentCaptor<AiRequest> rowCaptor = ArgumentCaptor.forClass(AiRequest.class);
		verify(this.aiRequests, org.mockito.Mockito.times(3)).save(rowCaptor.capture());
		AiRequest last = rowCaptor.getAllValues().get(2);
		assertThat(last.status()).isEqualTo("UNKNOWN");
		assertThat(last.actualCents()).isNull();
		assertThat(last.reservedCents()).isEqualTo(31);
	}

	private static AiRequest withId(AiRequest r) {
		if (r.id() != null) {
			return r;
		}
		return new AiRequest(99L, r.workspaceId(), r.action(), r.basePostId(), r.baseVersion(),
				r.promptTemplateVersion(), r.model(), r.status(), r.reservedCents(), r.actualCents(), r.createdAt(),
				r.completedAt());
	}

	private static Workspace withAi(Workspace base, boolean aiEnabled, String region) {
		return new Workspace(base.id(), base.slug(), base.label(), base.color(), base.timezone(), base.createdAt(),
				base.languages(), base.brandVoice(), base.eventFacts(), base.eventLinks(), base.notifySnippets(),
				base.archived(), base.archivedAt(), aiEnabled, base.aiModel(), region, base.aiBudgetCents(),
				base.aiSecretCipher(), base.aiSecretNonce(), base.aiSecretKeyId());
	}

	private static Workspace withArchived(Workspace base, boolean archived) {
		return new Workspace(base.id(), base.slug(), base.label(), base.color(), base.timezone(), base.createdAt(),
				base.languages(), base.brandVoice(), base.eventFacts(), base.eventLinks(), base.notifySnippets(),
				archived, archived ? NOW : null, base.aiEnabled(), base.aiModel(), base.aiRegion(),
				base.aiBudgetCents(), base.aiSecretCipher(), base.aiSecretNonce(), base.aiSecretKeyId());
	}

}
