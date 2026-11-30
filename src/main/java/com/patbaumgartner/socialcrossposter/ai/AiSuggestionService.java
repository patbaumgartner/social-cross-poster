package com.patbaumgartner.socialcrossposter.ai;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.patbaumgartner.socialcrossposter.contacts.ContactRepository;
import com.patbaumgartner.socialcrossposter.content.Post;
import com.patbaumgartner.socialcrossposter.content.PostException;
import com.patbaumgartner.socialcrossposter.content.PostRepository;
import com.patbaumgartner.socialcrossposter.content.PostRevision;
import com.patbaumgartner.socialcrossposter.content.PostRevisionRepository;
import com.patbaumgartner.socialcrossposter.content.PostService;
import com.patbaumgartner.socialcrossposter.content.RevisionDestination;
import com.patbaumgartner.socialcrossposter.content.RevisionOverride;
import com.patbaumgartner.socialcrossposter.workspace.Workspace;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceRepository;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceService;

/**
 * UC-16 third slice (ADR-014 editing contract steps 4–5): persists, previews and decides
 * AI suggestions. A completed dispatch stores one PENDING {@code ai_suggestion} (V22)
 * that expires after the configured TTL (default 7 days, applied lazily on access).
 * {@link #preview} renders the suggestion beside the original base-revision text with a
 * line diff and anchor-change warnings (URLs, dates, mention tokens — heuristics for
 * human review, never a factual certification). {@link #accept} is the ONLY way a
 * suggestion changes a draft: explicit, human, and guarded by the stored base version — a
 * stale base (another tab saved meanwhile) is rejected and nothing is applied; the
 * accepted text becomes a NEW immutable revision via the existing optimistic
 * {@link PostService#saveRevisionIfVersion} (destinations/overrides inherited from the
 * current revision, mention-token validation included). Reject leaves the draft intact.
 * Archived workspaces are blocked throughout (UC-15 step 6). AI never publishes or
 * schedules — that stays a separate human confirmation (UC-05/UC-10).
 */
@Service
public class AiSuggestionService {

	private static final String PENDING = "PENDING";

	private static final String ACCEPTED = "ACCEPTED";

	private static final String REJECTED = "REJECTED";

	private static final String EXPIRED = "EXPIRED";

	private final WorkspaceRepository workspaces;

	private final AiSuggestionRepository suggestions;

	private final PostRepository posts;

	private final PostRevisionRepository revisions;

	private final PostService postService;

	private final ContactRepository contacts;

	private final AiProperties properties;

	public AiSuggestionService(WorkspaceRepository workspaces, AiSuggestionRepository suggestions, PostRepository posts,
			PostRevisionRepository revisions, PostService postService, ContactRepository contacts,
			AiProperties properties) {
		this.workspaces = workspaces;
		this.suggestions = suggestions;
		this.posts = posts;
		this.revisions = revisions;
		this.postService = postService;
		this.contacts = contacts;
		this.properties = properties;
	}

	/**
	 * Persists the suggestion of a completed dispatch (called by
	 * {@link AiDispatchService} after the COMPLETED reconciliation). PENDING until
	 * {@code now + suggestionTtlDays}.
	 */
	public AiSuggestion store(Workspace workspace, long aiRequestId, AiDispatchOutcome outcome) {
		OffsetDateTime now = OffsetDateTime.now();
		return this.suggestions.save(new AiSuggestion(null, workspace.id(), aiRequestId, outcome.basePostId(),
				outcome.baseVersion(), outcome.action().name(), outcome.suggestionText(), PENDING, now,
				now.plusDays(this.properties.suggestionTtlDays()), null, null));
	}

	/** PENDING suggestions of a workspace (optionally filtered to one base post). */
	public List<AiSuggestion> pendingOf(Long workspaceId, Long basePostId) {
		return basePostId == null
				? this.suggestions.findAllByWorkspaceIdAndStatusOrderByCreatedAtDesc(workspaceId, PENDING)
				: this.suggestions.findAllByWorkspaceIdAndBasePostIdAndStatusOrderByCreatedAtDesc(workspaceId,
						basePostId, PENDING);
	}

	/**
	 * Loads one suggestion workspace-scoped (fail-closed on unknown id), applies lazy
	 * expiry, and builds the diff/warning view against the base revision text.
	 * @throws AiException on unknown slug/suggestion
	 * @throws com.patbaumgartner.socialcrossposter.workspace.WorkspaceException on
	 * archived workspaces
	 */
	public SuggestionView preview(String slug, Long suggestionId) {
		Workspace workspace = requireWorkspace(slug);
		AiSuggestion suggestion = loadLive(workspace, suggestionId);
		Post post = null;
		String original = null;
		if (suggestion.basePostId() != null) {
			post = this.posts.findByIdAndWorkspaceId(suggestion.basePostId(), workspace.id()).orElse(null);
			if (post != null && suggestion.baseVersion() != null) {
				final Post base = post;
				original = this.revisions.findByPostIdAndRevisionNo(base.id(), suggestion.baseVersion().intValue())
					.map(PostRevision::defaultText)
					.orElseGet(() -> this.postService.currentRevision(workspace.id(), base.id()).defaultText());
			}
		}
		List<LineDiff.DiffLine> diff = original != null ? LineDiff.of(original, suggestion.suggestionText())
				: List.of();
		Set<String> knownTokens = this.contacts.findAllByWorkspaceIdOrderByDisplayNameAsc(workspace.id())
			.stream()
			.map((c) -> "{{contact:" + c.token() + "}}")
			.collect(Collectors.toSet());
		List<String> warnings = SuggestionWarnings.of(original, suggestion.suggestionText(), knownTokens);
		boolean actionable = PENDING.equals(suggestion.status()) && suggestion.basePostId() != null;
		return new SuggestionView(suggestion, post, original, diff, warnings, actionable);
	}

	/**
	 * Accepts a suggestion into a NEW immutable revision of its base post (UC-16 step 5).
	 * Fail-closed: unknown slug/suggestion, archived workspace, already-decided or
	 * expired suggestion, no base draft, and the stale-base guard — when the post's
	 * current version no longer equals the stored base version, nothing is applied and
	 * the caller must offer a fresh comparison (never silently overwrite). The optimistic
	 * {@link PostService#saveRevisionIfVersion} re-checks the version atomically, so a
	 * race between the check here and the save is rejected too.
	 * @return the updated (ACCEPTED) suggestion with {@code newRevisionId}
	 */
	public AiSuggestion accept(String slug, Long suggestionId) {
		Workspace workspace = requireWorkspace(slug);
		AiSuggestion suggestion = loadLive(workspace, suggestionId);
		if (!PENDING.equals(suggestion.status())) {
			throw new AiException(
					"This suggestion was already " + suggestion.status().toLowerCase() + " — the draft is unchanged.");
		}
		if (suggestion.basePostId() == null) {
			throw new AiException("This suggestion has no base draft — copy the text manually if you want it.");
		}
		Post post = this.posts.findByIdAndWorkspaceId(suggestion.basePostId(), workspace.id())
			.orElseThrow(() -> new AiException("Unknown post in this workspace."));
		if (suggestion.baseVersion() == null || post.version() != suggestion.baseVersion()) {
			throw new AiException("Stale base: this post was changed elsewhere (expected version "
					+ suggestion.baseVersion() + ", current version " + post.version()
					+ ") — the suggestion was NOT applied. Reload for a fresh comparison; nothing was overwritten.");
		}
		PostRevision current = this.postService.currentRevision(workspace.id(), post.id());
		Set<Long> accountIds = this.postService.destinationsOf(current.id())
			.stream()
			.map(RevisionDestination::accountId)
			.collect(Collectors.toCollection(TreeSet::new));
		List<RevisionOverride> overrides = this.postService.overridesOf(current.id());
		final PostRevision newRevision;
		try {
			newRevision = this.postService.saveRevisionIfVersion(post, suggestion.baseVersion(),
					suggestion.suggestionText(), accountIds, overrides);
		}
		catch (PostException ex) {
			throw new AiException(
					"Stale base: the post changed while accepting (" + ex.getMessage() + ") — nothing was applied.");
		}
		return this.suggestions
			.save(new AiSuggestion(suggestion.id(), suggestion.workspaceId(), suggestion.aiRequestId(),
					suggestion.basePostId(), suggestion.baseVersion(), suggestion.action(), suggestion.suggestionText(),
					ACCEPTED, suggestion.createdAt(), suggestion.expiresAt(), OffsetDateTime.now(), newRevision.id()));
	}

	/**
	 * Rejects a PENDING suggestion; the draft is never touched.
	 */
	public AiSuggestion reject(String slug, Long suggestionId) {
		Workspace workspace = requireWorkspace(slug);
		AiSuggestion suggestion = loadLive(workspace, suggestionId);
		if (!PENDING.equals(suggestion.status())) {
			throw new AiException("This suggestion was already " + suggestion.status().toLowerCase() + ".");
		}
		return this.suggestions
			.save(new AiSuggestion(suggestion.id(), suggestion.workspaceId(), suggestion.aiRequestId(),
					suggestion.basePostId(), suggestion.baseVersion(), suggestion.action(), suggestion.suggestionText(),
					REJECTED, suggestion.createdAt(), suggestion.expiresAt(), OffsetDateTime.now(), null));
	}

	private AiSuggestion loadLive(Workspace workspace, Long suggestionId) {
		AiSuggestion suggestion = this.suggestions.findByIdAndWorkspaceId(suggestionId, workspace.id())
			.orElseThrow(() -> new AiException("Unknown AI suggestion."));
		if (PENDING.equals(suggestion.status()) && suggestion.expiresAt().isBefore(OffsetDateTime.now())) {
			suggestion = this.suggestions.save(new AiSuggestion(suggestion.id(), suggestion.workspaceId(),
					suggestion.aiRequestId(), suggestion.basePostId(), suggestion.baseVersion(), suggestion.action(),
					suggestion.suggestionText(), EXPIRED, suggestion.createdAt(), suggestion.expiresAt(),
					OffsetDateTime.now(), null));
		}
		return suggestion;
	}

	private Workspace requireWorkspace(String slug) {
		String normalizedSlug = slug == null ? "" : slug.trim();
		Workspace workspace = this.workspaces.findBySlug(normalizedSlug)
			.orElseThrow(() -> new AiException("Unknown workspace."));
		// UC-15 step 6: an archived workspace blocks AI work, including accepting
		// suggestions.
		WorkspaceService.assertActive(workspace);
		return workspace;
	}

}
