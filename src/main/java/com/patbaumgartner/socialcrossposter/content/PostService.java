package com.patbaumgartner.socialcrossposter.content;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.patbaumgartner.socialcrossposter.accounts.AccountRepository;
import com.patbaumgartner.socialcrossposter.media.RevisionMedia;
import com.patbaumgartner.socialcrossposter.media.RevisionMediaRepository;
import com.patbaumgartner.socialcrossposter.platform.PlatformKeys;
import com.patbaumgartner.socialcrossposter.workspace.Workspace;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceRepository;

/**
 * Workspace-scoped post/draft service. Every save creates a new immutable
 * {@link PostRevision} — revisions are never updated in place — and moves the post's
 * current-revision pointer. Destination account ids and override targets are validated
 * against the workspace before they are stored, so a foreign id fails closed with a
 * generic message. Connected accounts are not required to save a draft.
 */
@Service
public class PostService {

	public static final String STATE_DRAFT = "DRAFT";

	public static final String STATE_READY = "READY";

	public static final String STATE_ARCHIVED = "ARCHIVED";

	private final WorkspaceRepository workspaces;

	private final PostRepository posts;

	private final PostRevisionRepository revisions;

	private final RevisionDestinationRepository destinations;

	private final RevisionOverrideRepository overrides;

	private final AccountRepository accounts;

	private final RevisionMediaRepository revisionMedia;

	public PostService(WorkspaceRepository workspaces, PostRepository posts, PostRevisionRepository revisions,
			RevisionDestinationRepository destinations, RevisionOverrideRepository overrides,
			AccountRepository accounts, RevisionMediaRepository revisionMedia) {
		this.workspaces = workspaces;
		this.posts = posts;
		this.revisions = revisions;
		this.destinations = destinations;
		this.overrides = overrides;
		this.accounts = accounts;
		this.revisionMedia = revisionMedia;
	}

	/**
	 * Resolves the workspace or fails closed; all operations are workspace-scoped.
	 */
	public Workspace requireWorkspace(String slug) {
		return this.workspaces.findBySlug(slug).orElseThrow(() -> new PostException("Unknown workspace."));
	}

	/** Lists the workspace's posts, newest first. */
	public List<Post> listPosts(Long workspaceId) {
		return this.posts.findAllByWorkspaceIdOrderByUpdatedAtDesc(workspaceId);
	}

	/** Creates a new post with its first revision in one transaction. */
	@Transactional
	public Post createPost(Long workspaceId, String title, String defaultText, Set<Long> accountIds,
			List<RevisionOverride> overrideRequests) {
		return createPost(workspaceId, title, defaultText, accountIds, overrideRequests, null);
	}

	/**
	 * Creates a new post whose first revision also inherits the media links of
	 * {@code mediaSourceRevisionId}. Null means no media.
	 */
	@Transactional
	public Post createPost(Long workspaceId, String title, String defaultText, Set<Long> accountIds,
			List<RevisionOverride> overrideRequests, Long mediaSourceRevisionId) {
		OffsetDateTime now = OffsetDateTime.now();
		Post post = this.posts.save(new Post(null, workspaceId, title, STATE_DRAFT, null, 0L, now, now));
		PostRevision revision = saveRevision(post, defaultText, accountIds, overrideRequests, mediaSourceRevisionId);
		Post saved = new Post(post.id(), post.workspaceId(), post.title(), post.state(), revision.id(),
				post.version() + 1, post.createdAt(), OffsetDateTime.now());
		return this.posts.save(saved);
	}

	/**
	 * Saves a post as a new immutable revision (next revision_no), replacing the selected
	 * destinations and overrides of that new revision only.
	 */
	@Transactional
	public PostRevision saveRevision(Post post, String defaultText, Set<Long> accountIds,
			List<RevisionOverride> overrideRequests) {
		// A normal save inherits the media attachments of the revision it supersedes
		// the new revision gets its own copy of the link set.
		return saveRevision(post, defaultText, accountIds, overrideRequests, post.currentRevisionId());
	}

	/**
	 * Saves a post as a new immutable revision (next revision_no), replacing the selected
	 * destinations and overrides of that new revision only, and copying the media links
	 * of {@code mediaSourceRevisionId} (the superseded revision on a normal save, the
	 * restored/duplicated source revision on / — null means no media).
	 */
	@Transactional
	public PostRevision saveRevision(Post post, String defaultText, Set<Long> accountIds,
			List<RevisionOverride> overrideRequests, Long mediaSourceRevisionId) {
		PostRevision current = this.revisions.findTopByPostIdOrderByRevisionNoDesc(post.id()).orElse(null);
		int nextNo = current == null ? 1 : current.revisionNo() + 1;
		validateDestinations(post.workspaceId(), accountIds);
		List<RevisionOverride> validated = validateOverrides(post.workspaceId(), accountIds, overrideRequests);
		OffsetDateTime now = OffsetDateTime.now();
		PostRevision revision = this.revisions
			.save(new PostRevision(null, post.workspaceId(), post.id(), nextNo, defaultText, now));
		for (Long accountId : accountIds) {
			this.destinations.save(new RevisionDestination(null, post.workspaceId(), revision.id(), accountId));
		}
		for (RevisionOverride o : validated) {
			this.overrides
				.save(new RevisionOverride(null, post.workspaceId(), revision.id(), o.target(), o.text(), now));
		}
		if (mediaSourceRevisionId != null) {
			for (RevisionMedia link : this.revisionMedia.findAllByRevisionIdOrderByPositionAsc(mediaSourceRevisionId)) {
				this.revisionMedia.save(new RevisionMedia(null, post.workspaceId(), revision.id(), link.mediaId(),
						link.position(), link.altText(), now));
			}
		}
		Post saved = new Post(post.id(), post.workspaceId(), post.title(), post.state(), revision.id(),
				post.version() + 1, post.createdAt(), OffsetDateTime.now());
		this.posts.save(saved);
		return revision;
	}

	/**
	 * Optimistic-locking save: like {@link #saveRevision}, but only when the post's
	 * optimistic version still equals {@code expectedVersion}. On a mismatch nothing is
	 * saved — both tabs' edits are preserved as separate immutable revisions and the
	 * caller is told to reload; never last-write-wins.
	 */
	@Transactional
	public PostRevision saveRevisionIfVersion(Post post, long expectedVersion, String defaultText, Set<Long> accountIds,
			List<RevisionOverride> overrideRequests) {
		if (post.version() != expectedVersion) {
			int currentNo = this.revisions.findTopByPostIdOrderByRevisionNoDesc(post.id())
				.map(PostRevision::revisionNo)
				.orElse(0);
			throw new PostException("Conflict: this post was changed elsewhere (expected version " + expectedVersion
					+ ", current version " + post.version() + ", now at revision #" + currentNo
					+ "). Nothing was saved — reload to see the newer revision; every version is preserved as a revision.");
		}
		return saveRevision(post, defaultText, accountIds, overrideRequests);
	}

	/**
	 * Restores an earlier revision as a NEW revision: the default text, selected
	 * destinations and layered overrides of {@code revisionId} are copied into the next
	 * immutable revision and the current-revision pointer moves there. Nothing is deleted
	 * or modified — the source revision and all other revisions stay intact. The revision
	 * must belong to this post and workspace; foreign ids fail closed.
	 */
	@Transactional
	public PostRevision restoreRevision(Long workspaceId, Long postId, Long revisionId) {
		Post post = requirePost(workspaceId, postId);
		PostRevision source = requireRevision(workspaceId, postId, revisionId);
		Set<Long> accountIds = this.destinations.findAllByRevisionId(source.id())
			.stream()
			.map(RevisionDestination::accountId)
			.collect(Collectors.toSet());
		List<RevisionOverride> copiedOverrides = this.overrides.findAllByRevisionId(source.id());
		return saveRevision(post, source.defaultText(), accountIds, copiedOverrides, source.id());
	}

	/**
	 * Duplicates a post into a NEW independent draft in the same workspace (steps 1–3): a
	 * new post id with its own first revision copies the current revision's default text
	 * selected destinations and layered overrides. Approval, schedules, submission keys
	 * external ids and delivery outcomes are NOT copied — the new post starts its own
	 * lifecycle as DRAFT with no authority to publish until approved. The source post and
	 * all its revisions stay untouched, and a different workspace can never be the copy
	 * destination; foreign post ids fail closed.
	 */
	@Transactional
	public Post duplicatePost(Long workspaceId, Long postId) {
		Post source = requirePost(workspaceId, postId);
		PostRevision current = currentRevision(workspaceId, postId);
		Set<Long> accountIds = this.destinations.findAllByRevisionId(current.id())
			.stream()
			.map(RevisionDestination::accountId)
			.collect(Collectors.toSet());
		List<RevisionOverride> copiedOverrides = this.overrides.findAllByRevisionId(current.id());
		String copyTitle = source.title() == null || source.title().isBlank() ? "Post copy"
				: source.title() + " (copy)";
		return createPost(workspaceId, copyTitle, current.defaultText(), accountIds, copiedOverrides, current.id());
	}

	/**
	 * Renames the post container (title is workspace-local metadata, not revision
	 * content).
	 */
	@Transactional
	public Post saveRevisionTitle(Post post, String title) {
		Post saved = new Post(post.id(), post.workspaceId(), title, post.state(), post.currentRevisionId(),
				post.version() + 1, post.createdAt(), OffsetDateTime.now());
		return this.posts.save(saved);
	}

	/** Loads a post fail-closed for another workspace. */
	public Post requirePost(Long workspaceId, Long postId) {
		return this.posts.findByIdAndWorkspaceId(postId, workspaceId)
			.orElseThrow(() -> new PostException("Unknown post for this workspace."));
	}

	/** The post's current revision, fail-closed for foreign workspaces. */
	public PostRevision currentRevision(Long workspaceId, Long postId) {
		Post post = requirePost(workspaceId, postId);
		if (post.currentRevisionId() == null) {
			throw new PostException("This post has no revision yet.");
		}
		return this.revisions.findByIdAndWorkspaceId(post.currentRevisionId(), workspaceId)
			.orElseThrow(() -> new PostException("Unknown revision for this workspace."));
	}

	/** Loads a revision of a post, fail-closed for foreign workspaces/posts. */
	public PostRevision requireRevision(Long workspaceId, Long postId, Long revisionId) {
		return this.revisions.findByIdAndWorkspaceIdAndPostId(revisionId, workspaceId, postId)
			.orElseThrow(() -> new PostException("Unknown revision for this post."));
	}

	/** Loads a revision by id, fail-closed for foreign workspaces. */
	public PostRevision requireRevisionById(Long workspaceId, Long revisionId) {
		return this.revisions.findByIdAndWorkspaceId(revisionId, workspaceId)
			.orElseThrow(() -> new PostException("Unknown revision for this workspace."));
	}

	public List<PostRevision> revisionsOf(Long workspaceId, Long postId) {
		requirePost(workspaceId, postId);
		return this.revisions.findAllByPostIdOrderByRevisionNoAsc(postId);
	}

	public List<RevisionDestination> destinationsOf(Long revisionId) {
		return this.destinations.findAllByRevisionId(revisionId);
	}

	public List<RevisionOverride> overridesOf(Long revisionId) {
		return this.overrides.findAllByRevisionId(revisionId);
	}

	/**
	 * Validates selected destinations belong to this workspace; foreign ids fail closed.
	 */
	private void validateDestinations(Long workspaceId, Set<Long> accountIds) {
		for (Long accountId : accountIds) {
			this.accounts.findByIdAndWorkspaceId(accountId, workspaceId)
				.orElseThrow(() -> new PostException("Unknown destination for this workspace."));
		}
	}

	/**
	 * Validates override targets: {@code platform:<key>} must be a catalog platform and
	 * {@code destination:<id>} must be one of the selected destinations of this
	 * workspace.
	 */
	private List<RevisionOverride> validateOverrides(Long workspaceId, Set<Long> accountIds,
			List<RevisionOverride> requests) {
		return requests.stream().map((r) -> {
			String target = r.target();
			if (target == null || target.isBlank()) {
				throw new PostException("Override target is missing.");
			}
			if (target.startsWith("platform:")) {
				String platform = target.substring("platform:".length());
				if (!PlatformKeys.ALL.contains(platform)) {
					throw new PostException("Unknown platform in override target.");
				}
			}
			else if (target.startsWith("destination:")) {
				Long accountId;
				try {
					accountId = Long.valueOf(target.substring("destination:".length()));
				}
				catch (NumberFormatException ex) {
					throw new PostException("Invalid destination id in override target.");
				}
				if (!accountIds.contains(accountId)
						|| this.accounts.findByIdAndWorkspaceId(accountId, workspaceId).isEmpty()) {
					throw new PostException("Override destination is not selected for this workspace.");
				}
			}
			else {
				throw new PostException("Override target must be platform:<key> or destination:<id>.");
			}
			return r;
		}).toList();
	}

}
