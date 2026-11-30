package com.patbaumgartner.socialcrossposter.ai;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.patbaumgartner.socialcrossposter.contacts.ContactRepository;
import com.patbaumgartner.socialcrossposter.content.Post;
import com.patbaumgartner.socialcrossposter.content.PostException;
import com.patbaumgartner.socialcrossposter.content.PostRepository;
import com.patbaumgartner.socialcrossposter.content.PostRevision;
import com.patbaumgartner.socialcrossposter.content.PostRevisionRepository;
import com.patbaumgartner.socialcrossposter.content.PostService;
import com.patbaumgartner.socialcrossposter.content.RevisionDestination;
import com.patbaumgartner.socialcrossposter.workspace.Workspace;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceException;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Unit tests for {@link AiSuggestionService} (UC-16 third slice, ADR-014 steps 4–5):
 * PENDING persistence with TTL, lazy expiry, the diff/warning preview against the base
 * revision, and the acceptance path — explicit, workspace-scoped, base-version guarded
 * (stale base rejects and applies nothing), creating a NEW immutable revision via the
 * optimistic {@link PostService#saveRevisionIfVersion}, plus reject and the archived-
 * workspace block. Mocked repositories/services.
 */
class AiSuggestionServiceTest {

	private static final Long WS_ID = 1L;

	private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-11-30T10:00:00Z");

	private static final AiProperties PROPS = new AiProperties("https://ai.test", "", 30_000, 512, 7);

	private WorkspaceRepository workspaces;

	private AiSuggestionRepository suggestions;

	private PostRepository posts;

	private PostRevisionRepository revisions;

	private PostService postService;

	private ContactRepository contacts;

	private AiSuggestionService service;

	private Workspace active;

	private Post post;

	@BeforeEach
	void setUp() {
		this.workspaces = mock(WorkspaceRepository.class);
		this.suggestions = mock(AiSuggestionRepository.class);
		this.posts = mock(PostRepository.class);
		this.revisions = mock(PostRevisionRepository.class);
		this.postService = mock(PostService.class);
		this.contacts = mock(ContactRepository.class);
		this.service = new AiSuggestionService(this.workspaces, this.suggestions, this.posts, this.revisions,
				this.postService, this.contacts, PROPS);
		this.active = new Workspace(WS_ID, "private", "Private", "#3b82f6", "Europe/Zurich", NOW, "de,en", null, null,
				null, false, false, null, true, "gpt-5.1", "eu-central", 100_000, "c", "n", "k");
		this.post = new Post(10L, WS_ID, "Title", "DRAFT", 50L, 1L, NOW, NOW);
		given(this.workspaces.findBySlug("private")).willReturn(Optional.of(this.active));
		given(this.suggestions.save(any(AiSuggestion.class))).willAnswer((inv) -> {
			AiSuggestion s = inv.getArgument(0);
			return s.id() == null ? new AiSuggestion(5L, s.workspaceId(), s.aiRequestId(), s.basePostId(),
					s.baseVersion(), s.action(), s.suggestionText(), s.status(), s.createdAt(), s.expiresAt(),
					s.decidedAt(), s.newRevisionId()) : s;
		});
		given(this.posts.findByIdAndWorkspaceId(10L, WS_ID)).willReturn(Optional.of(this.post));
		given(this.contacts.findAllByWorkspaceIdOrderByDisplayNameAsc(WS_ID)).willReturn(List.of());
	}

	@Test
	void storePersistsPendingSuggestionWithTtlFromProperties() {
		AiDispatchOutcome outcome = new AiDispatchOutcome(99L, AiAction.REVIEW, "gpt-5.1", "v1", "Suggested.", 31, 90,
				NOW, 10L, 1L, null);

		AiSuggestion stored = this.service.store(this.active, 99L, outcome);

		ArgumentCaptor<AiSuggestion> captor = ArgumentCaptor.forClass(AiSuggestion.class);
		verify(this.suggestions).save(captor.capture());
		AiSuggestion row = captor.getValue();
		assertThat(stored.id()).isEqualTo(5L);
		assertThat(row.status()).isEqualTo("PENDING");
		assertThat(row.aiRequestId()).isEqualTo(99L);
		assertThat(row.basePostId()).isEqualTo(10L);
		assertThat(row.baseVersion()).isEqualTo(1L);
		assertThat(row.suggestionText()).isEqualTo("Suggested.");
		assertThat(row.expiresAt()).isEqualTo(row.createdAt().plusDays(7));
	}

	@Test
	void previewBuildsDiffAndWarningsAgainstTheBaseRevision() {
		AiSuggestion s = pending(5L, 10L, 1L,
				"Hello https://b.example and {{contact:00000000-0000-0000-0000-000000000000}}");
		given(this.suggestions.findByIdAndWorkspaceId(5L, WS_ID)).willReturn(Optional.of(s));
		given(this.revisions.findByPostIdAndRevisionNo(10L, 1))
			.willReturn(Optional.of(new PostRevision(50L, WS_ID, 10L, 1, "Hello https://a.example 2026-12-05", NOW)));

		SuggestionView view = this.service.preview("private", 5L);

		assertThat(view.actionable()).isTrue();
		assertThat(view.originalText()).isEqualTo("Hello https://a.example 2026-12-05");
		assertThat(view.diffLines()).isNotEmpty();
		assertThat(view.warnings()).anyMatch((w) -> w.contains("URL") && w.contains("https://a.example"))
			.anyMatch((w) -> w.contains("date") && w.contains("2026-12-05"))
			.anyMatch((w) -> w.contains("does not resolve to a contact"));
	}

	@Test
	void pendingSuggestionPastExpiryIsLazilyMarkedExpiredAndNotActionable() {
		AiSuggestion expired = pending(5L, 10L, 1L, "text");
		expired = new AiSuggestion(expired.id(), expired.workspaceId(), expired.aiRequestId(), expired.basePostId(),
				expired.baseVersion(), expired.action(), expired.suggestionText(), "PENDING", NOW.minusDays(8),
				NOW.minusDays(1), null, null);
		given(this.suggestions.findByIdAndWorkspaceId(5L, WS_ID)).willReturn(Optional.of(expired));
		given(this.revisions.findByPostIdAndRevisionNo(10L, 1))
			.willReturn(Optional.of(new PostRevision(50L, WS_ID, 10L, 1, "base text", NOW)));

		SuggestionView view = this.service.preview("private", 5L);

		ArgumentCaptor<AiSuggestion> captor = ArgumentCaptor.forClass(AiSuggestion.class);
		verify(this.suggestions).save(captor.capture());
		assertThat(captor.getValue().status()).isEqualTo("EXPIRED");
		assertThat(view.suggestion().status()).isEqualTo("EXPIRED");
		assertThat(view.actionable()).isFalse();
	}

	@Test
	void unknownSuggestionOrArchivedWorkspaceFailClosed() {
		given(this.suggestions.findByIdAndWorkspaceId(42L, WS_ID)).willReturn(Optional.empty());
		assertThatThrownBy(() -> this.service.preview("private", 42L)).isInstanceOf(AiException.class)
			.hasMessageContaining("Unknown AI suggestion");

		Workspace archived = new Workspace(WS_ID, "private", "Private", "#3b82f6", "Europe/Zurich", NOW, "de,en", null,
				null, null, false, true, NOW, true, "gpt-5.1", "eu-central", 100_000, "c", "n", "k");
		given(this.workspaces.findBySlug("private")).willReturn(Optional.of(archived));
		assertThatThrownBy(() -> this.service.preview("private", 5L)).isInstanceOf(WorkspaceException.class)
			.hasMessageContaining("archived");
		assertThatThrownBy(() -> this.service.accept("private", 5L)).isInstanceOf(WorkspaceException.class);
	}

	@Test
	void acceptCreatesNewImmutableRevisionWhenBaseVersionMatches() {
		AiSuggestion s = pending(5L, 10L, 1L, "Accepted text.");
		given(this.suggestions.findByIdAndWorkspaceId(5L, WS_ID)).willReturn(Optional.of(s));
		given(this.postService.currentRevision(WS_ID, 10L))
			.willReturn(new PostRevision(50L, WS_ID, 10L, 1, "Old text.", NOW));
		given(this.postService.destinationsOf(50L)).willReturn(List.of(new RevisionDestination(1L, WS_ID, 50L, 9L)));
		given(this.postService.overridesOf(50L)).willReturn(List.of());
		given(this.postService.saveRevisionIfVersion(eq(this.post), eq(1L), eq("Accepted text."), anySet(), anyList()))
			.willReturn(new PostRevision(51L, WS_ID, 10L, 2, "Accepted text.", NOW));

		AiSuggestion accepted = this.service.accept("private", 5L);

		assertThat(accepted.status()).isEqualTo("ACCEPTED");
		assertThat(accepted.newRevisionId()).isEqualTo(51L);
		assertThat(accepted.decidedAt()).isNotNull();
		verify(this.postService).saveRevisionIfVersion(this.post, 1L, "Accepted text.", Set.of(9L), List.of());
	}

	@Test
	void acceptWithStaleBaseRejectsAndAppliesNothing() {
		AiSuggestion s = pending(5L, 10L, 1L, "Accepted text.");
		given(this.suggestions.findByIdAndWorkspaceId(5L, WS_ID)).willReturn(Optional.of(s));
		Post changed = new Post(10L, WS_ID, "Title", "DRAFT", 51L, 2L, NOW, NOW); // saved
																					// elsewhere
																					// meanwhile
		given(this.posts.findByIdAndWorkspaceId(10L, WS_ID)).willReturn(Optional.of(changed));

		assertThatThrownBy(() -> this.service.accept("private", 5L)).isInstanceOf(AiException.class)
			.hasMessageContaining("Stale base")
			.hasMessageContaining("NOT applied");
		verify(this.postService, never()).saveRevisionIfVersion(any(), anyLong(), any(), anySet(), anyList());
		verify(this.suggestions, never()).save(any());
	}

	@Test
	void acceptRaceBetweenCheckAndSaveIsRejectedToo() {
		AiSuggestion s = pending(5L, 10L, 1L, "Accepted text.");
		given(this.suggestions.findByIdAndWorkspaceId(5L, WS_ID)).willReturn(Optional.of(s));
		given(this.postService.currentRevision(WS_ID, 10L))
			.willReturn(new PostRevision(50L, WS_ID, 10L, 1, "Old text.", NOW));
		given(this.postService.destinationsOf(50L)).willReturn(List.of());
		given(this.postService.overridesOf(50L)).willReturn(List.of());
		given(this.postService.saveRevisionIfVersion(eq(this.post), eq(1L), any(), anySet(), anyList()))
			.willThrow(new PostException("Conflict: this post was changed elsewhere"));

		assertThatThrownBy(() -> this.service.accept("private", 5L)).isInstanceOf(AiException.class)
			.hasMessageContaining("Stale base")
			.hasMessageContaining("nothing was applied");
		verify(this.suggestions, never()).save(any());
	}

	@Test
	void acceptFailsClosedWhenAlreadyDecidedOrWithoutBasePost() {
		AiSuggestion decided = new AiSuggestion(5L, WS_ID, 99L, 10L, 1L, "REVIEW", "text", "ACCEPTED", NOW,
				NOW.plusDays(7), NOW, 51L);
		given(this.suggestions.findByIdAndWorkspaceId(5L, WS_ID)).willReturn(Optional.of(decided));
		assertThatThrownBy(() -> this.service.accept("private", 5L)).isInstanceOf(AiException.class)
			.hasMessageContaining("already accepted");

		AiSuggestion standalone = pending(6L, null, null, "standalone text");
		given(this.suggestions.findByIdAndWorkspaceId(6L, WS_ID)).willReturn(Optional.of(standalone));
		assertThatThrownBy(() -> this.service.accept("private", 6L)).isInstanceOf(AiException.class)
			.hasMessageContaining("no base draft");
		verify(this.postService, never()).saveRevisionIfVersion(any(), anyLong(), any(), anySet(), anyList());
	}

	@Test
	void rejectMarksPendingSuggestionRejectedAndNeverTouchesTheDraft() {
		AiSuggestion s = pending(5L, 10L, 1L, "text");
		given(this.suggestions.findByIdAndWorkspaceId(5L, WS_ID)).willReturn(Optional.of(s));

		AiSuggestion rejected = this.service.reject("private", 5L);

		assertThat(rejected.status()).isEqualTo("REJECTED");
		assertThat(rejected.decidedAt()).isNotNull();
		verify(this.postService, never()).saveRevisionIfVersion(any(), anyLong(), any(), anySet(), anyList());

		AiSuggestion decided = new AiSuggestion(5L, WS_ID, 99L, 10L, 1L, "REVIEW", "text", "REJECTED", NOW,
				NOW.plusDays(7), NOW, null);
		given(this.suggestions.findByIdAndWorkspaceId(5L, WS_ID)).willReturn(Optional.of(decided));
		assertThatThrownBy(() -> this.service.reject("private", 5L)).isInstanceOf(AiException.class)
			.hasMessageContaining("already rejected");
	}

	private static AiSuggestion pending(long id, Long basePostId, Long baseVersion, String text) {
		return new AiSuggestion(id, WS_ID, 99L, basePostId, baseVersion, "REVIEW", text, "PENDING", NOW,
				NOW.plusDays(7), null, null);
	}

}
