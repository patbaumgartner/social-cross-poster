package com.patbaumgartner.socialcrossposter.scheduling;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.patbaumgartner.socialcrossposter.accounts.AccountDestination;
import com.patbaumgartner.socialcrossposter.accounts.AccountRepository;
import com.patbaumgartner.socialcrossposter.accounts.Connection;
import com.patbaumgartner.socialcrossposter.accounts.ConnectionRepository;
import com.patbaumgartner.socialcrossposter.content.Post;
import com.patbaumgartner.socialcrossposter.content.PostRevision;
import com.patbaumgartner.socialcrossposter.content.PostService;
import com.patbaumgartner.socialcrossposter.content.RevisionDestination;
import com.patbaumgartner.socialcrossposter.notify.NotificationService;
import com.patbaumgartner.socialcrossposter.publish.Delivery;
import com.patbaumgartner.socialcrossposter.publish.DeliveryJobService;
import com.patbaumgartner.socialcrossposter.publish.Publication;
import com.patbaumgartner.socialcrossposter.publish.PublicationService;
import com.patbaumgartner.socialcrossposter.workspace.Workspace;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceRepository;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceService;

/**
 * One-time publication schedules (UC-10, ADR-004, ADR-009, ADR-013, ADR-016).
 *
 * <p>
 * Approval (steps 1-3) freezes the current revision, its semantic payload hash and the
 * owner's explicit time choice: a local date/time plus an IANA timezone, resolved to a
 * UTC instant. DST is resolved before approval with an explicit owner choice — a gap is
 * rejected (never shifted automatically) and an overlap requires picking one of the two
 * valid offsets (never the earlier one automatically, ADR-016). The chosen local time,
 * timezone, offset-implied instant and a workspace-scoped submission key are persisted as
 * one PENDING {@link PublicationSchedule}.
 *
 * <p>
 * Dispatch (step 4) happens in {@link #runDueSchedules}: when the UTC instant is due, at
 * most one publication is created for the schedule — the conditional claim (PENDING →
 * CREATED) lets exactly one worker win — and every delivery is executed through the
 * UC-05/UC-07 path without invoking AI. ADR-016: remote post-create is allowed only until
 * the scheduled instant + {@link #DISPATCH_CUTOFF} (15 minutes, inclusive); beyond it the
 * schedule becomes EXPIRED and renewed time approval is required — never an automatic
 * resend. If the semantic payload hash changed since approval (step 5), the schedule
 * becomes NEEDS_REVIEW instead of dispatching.
 *
 * <p>
 * All lookups are workspace-scoped and fail closed for foreign ids (ADR-013). Like
 * {@link DeliveryJobService#runDueJobs}, the worker loop commits each step separately —
 * no wrapping transaction across schedules — so one bad schedule cannot block the rest.
 */
@Service
public class ScheduleService {

	/** Schedule states: PENDING, CREATED, CANCELED, EXPIRED, NEEDS_REVIEW. */
	public static final String S_PENDING = "PENDING";

	public static final String S_CREATED = "CREATED";

	public static final String S_CANCELED = "CANCELED";

	public static final String S_EXPIRED = "EXPIRED";

	public static final String S_NEEDS_REVIEW = "NEEDS_REVIEW";

	/**
	 * ADR-016: an approved one-time schedule permits remote post creation until the
	 * scheduled UTC instant plus 15 minutes, inclusive.
	 */
	public static final Duration DISPATCH_CUTOFF = Duration.ofMinutes(15);

	private static final Logger log = LoggerFactory.getLogger(ScheduleService.class);

	private final PublicationScheduleRepository schedules;

	private final PostService posts;

	private final WorkspaceRepository workspaces;

	private final PublicationService publications;

	private final DeliveryJobService jobs;

	private final NotificationService notifications;

	private final AccountRepository accounts;

	private final ConnectionRepository connections;

	public ScheduleService(PublicationScheduleRepository schedules, PostService posts, WorkspaceRepository workspaces,
			PublicationService publications, DeliveryJobService jobs, NotificationService notifications,
			AccountRepository accounts, ConnectionRepository connections) {
		this.schedules = schedules;
		this.posts = posts;
		this.workspaces = workspaces;
		this.publications = publications;
		this.jobs = jobs;
		this.notifications = notifications;
		this.accounts = accounts;
		this.connections = connections;
	}

	/**
	 * Approves and persists a one-time schedule (UC-10 steps 1-3) for the post's current
	 * revision. The time must be a future local date/time in the given IANA timezone; DST
	 * gaps are rejected and overlaps need an explicit {@code offsetChoice} (e.g.
	 * {@code +02:00}) — never chosen automatically (ADR-016). Blocking previews and
	 * missing destinations fail before anything is persisted.
	 */
	@Transactional
	public PublicationSchedule schedule(Long workspaceId, Long postId, String localDateTime, String timezone,
			String offsetChoice) {
		// UC-15 step 6: an archived workspace blocks new scheduling (assertActive throws
		// a sanitized WorkspaceException the web layer flashes).
		WorkspaceService.assertActive(
				this.workspaces.findById(workspaceId).orElseThrow(() -> new ScheduleException("Unknown workspace.")));
		Post post = this.posts.requirePost(workspaceId, postId);
		if (PostService.STATE_ARCHIVED.equals(post.state())) {
			throw new ScheduleException("Archived posts cannot be scheduled.");
		}
		PostRevision revision = this.posts.currentRevision(workspaceId, postId);
		if (this.posts.destinationsOf(revision.id()).isEmpty()) {
			throw new ScheduleException("Select at least one destination before scheduling.");
		}
		List<String> blockers = this.publications.blockersOf(workspaceId, revision.id());
		if (!blockers.isEmpty()) {
			throw new ScheduleException("Scheduling is blocked: " + String.join(" ", blockers));
		}
		LocalDateTime local = parseLocalDateTime(localDateTime);
		ZoneId zone = parseZone(timezone);
		OffsetDateTime instant = resolveInstant(local, zone, offsetChoice);
		OffsetDateTime now = OffsetDateTime.now();
		if (!instant.isAfter(now)) {
			throw new ScheduleException("The scheduled time must be in the future (UTC " + instant + ").");
		}
		String payloadHash = this.publications.payloadHashFor(workspaceId, revision.id());
		return this.schedules.save(new PublicationSchedule(null, workspaceId, postId, revision.id(),
				"sched-" + UUID.randomUUID(), payloadHash, local, zone.getId(), instant, S_PENDING, null, now, now));
	}

	/** Loads a schedule fail-closed for another workspace (ADR-013). */
	public PublicationSchedule requireSchedule(Long workspaceId, Long scheduleId) {
		return this.schedules.findByIdAndWorkspaceId(scheduleId, workspaceId)
			.orElseThrow(() -> new ScheduleException("Unknown schedule for this workspace."));
	}

	/** Schedules of one post, fail-closed for foreign posts (ADR-013). */
	public List<PublicationSchedule> schedulesOfPost(Long workspaceId, Long postId) {
		this.posts.requirePost(workspaceId, postId);
		return this.schedules.findAllByWorkspaceIdAndPostIdOrderByScheduledAtAsc(workspaceId, postId);
	}

	/**
	 * All schedules of one workspace, newest scheduled instant first (UC-10 step 6 view).
	 */
	public List<PublicationSchedule> schedulesOfWorkspace(Long workspaceId) {
		return this.schedules.findAllByWorkspaceIdOrderByScheduledAtDesc(workspaceId);
	}

	/**
	 * Edits the time of a PENDING schedule (UC-10 alternative flow 2 — renewed approval:
	 * the owner resubmits an explicit local time + IANA timezone, DST resolved exactly as
	 * at approval; content/targets are never editable here, a changed revision changes
	 * the payload hash and turns the schedule NEEDS_REVIEW at dispatch). The conditional
	 * update is guarded by state = PENDING, so a schedule the worker already claimed is
	 * never moved — the race reports "already dispatched" and the publication stays in
	 * history. The new time must be in the future.
	 */
	@Transactional
	public PublicationSchedule edit(Long workspaceId, Long scheduleId, String localDateTime, String timezone,
			String offsetChoice) {
		// UC-15 step 6: an archived workspace blocks scheduling changes too
		WorkspaceService.assertActive(
				this.workspaces.findById(workspaceId).orElseThrow(() -> new ScheduleException("Unknown workspace.")));
		PublicationSchedule schedule = requireSchedule(workspaceId, scheduleId);
		if (!S_PENDING.equals(schedule.state())) {
			throw new ScheduleException("Schedule #" + scheduleId + " is " + schedule.state()
					+ " — only PENDING schedules can be edited; a created publication stays in history.");
		}
		LocalDateTime local = parseLocalDateTime(localDateTime);
		ZoneId zone = parseZone(timezone);
		OffsetDateTime instant = resolveInstant(local, zone, offsetChoice);
		OffsetDateTime now = OffsetDateTime.now();
		if (!instant.isAfter(now)) {
			throw new ScheduleException("The scheduled time must be in the future (UTC " + instant + ").");
		}
		int rows = this.schedules.editTime(scheduleId, workspaceId, S_PENDING, local, zone.getId(), instant, now);
		if (rows == 0) {
			throw new ScheduleException("Schedule #" + scheduleId
					+ " was already dispatched by the worker — the publication stays in history.");
		}
		return requireSchedule(workspaceId, scheduleId);
	}

	/**
	 * Cancels a PENDING schedule (UC-10 alternative flow 1): the conditional transition
	 * guarantees an unclaimed schedule is canceled atomically; a schedule that already
	 * created its publication stays in history and is rejected.
	 */
	public PublicationSchedule cancel(Long workspaceId, Long scheduleId) {
		PublicationSchedule schedule = requireSchedule(workspaceId, scheduleId);
		int rows = this.schedules.transition(scheduleId, workspaceId, S_PENDING, S_CANCELED, OffsetDateTime.now());
		if (rows == 0) {
			throw new ScheduleException("Schedule #" + scheduleId + " is " + schedule.state()
					+ " — only PENDING schedules can be canceled; a created publication stays in history.");
		}
		return requireSchedule(workspaceId, scheduleId);
	}

	/**
	 * Run-now (UC-10 alternative flow 1): the owner explicitly dispatches a PENDING
	 * schedule immediately. Run-now IS the renewed time approval ADR-016 requires, so the
	 * scheduled-instant-plus-{@link #DISPATCH_CUTOFF} cutoff is NOT enforced here (it
	 * still applies to automatic worker dispatch). Only PENDING schedules can run now —
	 * CANCELED/EXPIRED need a new schedule, CREATED already published (stays in history),
	 * NEEDS_REVIEW needs owner review. The conditional claim in {@link #processDue}
	 * resolves races with the worker: if the worker claimed first, the reloaded CREATED
	 * schedule is returned instead of throwing.
	 */
	public PublicationSchedule runNow(Long workspaceId, Long scheduleId) {
		PublicationSchedule schedule = requireSchedule(workspaceId, scheduleId);
		if (!S_PENDING.equals(schedule.state())) {
			throw new ScheduleException("Schedule #" + scheduleId + " is " + schedule.state()
					+ " — only PENDING schedules can run now; a created publication stays in history.");
		}
		try {
			processDue(schedule, OffsetDateTime.now(), false);
		}
		catch (ScheduleException ex) {
			// lost the claim race with the worker — the publication already exists
			PublicationSchedule current = requireSchedule(workspaceId, scheduleId);
			if (S_CREATED.equals(current.state())) {
				return current;
			}
			throw ex;
		}
		return requireSchedule(workspaceId, scheduleId);
	}

	/**
	 * One worker tick (UC-10 step 4): processes every PENDING schedule whose UTC instant
	 * has been reached. A schedule that throws is logged and skipped so one bad schedule
	 * cannot block the queue.
	 */
	public void runDueSchedules(OffsetDateTime now) {
		for (PublicationSchedule schedule : this.schedules.findDuePending(now)) {
			try {
				processDue(schedule, now, true);
			}
			catch (RuntimeException ex) {
				log.warn("Schedule #{} could not be processed: {}", schedule.id(), ex.getMessage());
			}
		}
	}

	/**
	 * Dispatches one due schedule. ADR-016 cutoff first (automatic dispatch only —
	 * {@code enforceCutoff}): beyond scheduled instant + {@link #DISPATCH_CUTOFF} the
	 * schedule becomes EXPIRED (renewed approval required, never an automatic resend).
	 * Then UC-10 step 5: if the recomputed semantic payload hash differs from the
	 * approved one, the schedule becomes NEEDS_REVIEW. Otherwise the frozen revision is
	 * published via the UC-05 path under the schedule's submission key (idempotent), the
	 * conditional claim links the publication, and every delivery is executed and settled
	 * through UC-07.
	 */
	public void processDue(PublicationSchedule schedule, OffsetDateTime now) {
		processDue(schedule, now, true);
	}

	/**
	 * UC-10 step 5 capability revalidation: rights/capabilities of every approved
	 * destination of the frozen revision — destination present, enabled, not archived,
	 * and its connection present, enabled and healthy. Returns sanitized blocker strings
	 * (never credentials); empty means all capabilities intact.
	 */
	private List<String> capabilityBlockersOf(Long workspaceId, Long revisionId) {
		List<String> blockers = new ArrayList<>();
		for (RevisionDestination rd : this.posts.destinationsOf(revisionId)) {
			Optional<AccountDestination> account = this.accounts.findByIdAndWorkspaceId(rd.accountId(), workspaceId);
			if (account.isEmpty()) {
				blockers.add("An approved destination no longer exists in this workspace.");
				continue;
			}
			if (!account.get().enabled() || account.get().archived()) {
				blockers.add("Approved destination '" + account.get().label() + "' is disabled or archived.");
				continue;
			}
			Optional<Connection> connection = this.connections.findByIdAndWorkspaceId(account.get().connectionId(),
					workspaceId);
			if (connection.isEmpty() || !connection.get().enabled() || !"OK".equals(connection.get().healthState())) {
				blockers.add("The connection behind approved destination '" + account.get().label()
						+ "' is disabled or not healthy.");
			}
		}
		return blockers;
	}

	private void markNeedsReview(PublicationSchedule current, OffsetDateTime now) {
		this.schedules.transition(current.id(), current.workspaceId(), S_PENDING, S_NEEDS_REVIEW, now);
		this.notifications.notifyScheduleNeedsReview(current.workspaceId(), current);
	}

	private void processDue(PublicationSchedule schedule, OffsetDateTime now, boolean enforceCutoff) {
		PublicationSchedule current = this.schedules.findById(schedule.id()).orElseThrow();
		if (!S_PENDING.equals(current.state())) {
			return;
		}
		if (enforceCutoff && now.isAfter(current.scheduledAt().plus(DISPATCH_CUTOFF))) {
			this.schedules.transition(current.id(), current.workspaceId(), S_PENDING, S_EXPIRED, now);
			this.notifications.notifyScheduleExpired(current.workspaceId(), current);
			return;
		}
		Workspace workspace = this.workspaces.findById(current.workspaceId()).orElseThrow();
		// UC-15 step 6: an archived workspace must not dispatch — cancel the due PENDING
		// schedule instead of publishing (history stays readable, nothing is dispatched).
		if (workspace.archived()) {
			this.schedules.transition(current.id(), current.workspaceId(), S_PENDING, S_CANCELED, now);
			return;
		}
		String payloadHash = this.publications.payloadHashFor(current.workspaceId(), current.revisionId());
		if (!payloadHash.equals(current.payloadHash())) {
			markNeedsReview(current, now);
			return;
		}
		// UC-10 step 5 capability revalidation: every approved destination must still be
		// usable — destination enabled and not archived, its connection enabled and
		// healthy. If rights/capabilities changed since approval, the dispatch outcome
		// would differ from the approved one → NEEDS_REVIEW, never a silent dispatch.
		if (!capabilityBlockersOf(current.workspaceId(), current.revisionId()).isEmpty()) {
			markNeedsReview(current, now);
			return;
		}
		Publication publication = this.publications.create(current.workspaceId(), workspace.slug(), current.postId(),
				current.revisionId(), current.submissionKey());
		int claimed = this.schedules.claim(current.id(), current.workspaceId(), publication.id(), now);
		if (claimed == 0) {
			throw new ScheduleException("Schedule #" + current.id() + " was already claimed by another worker.");
		}
		for (Delivery delivery : this.publications.deliveriesOf(current.workspaceId(), publication.id())) {
			this.jobs.executeInitialAndSettle(current.workspaceId(), workspace.slug(), delivery.id());
		}
		this.publications.refreshAggregate(current.workspaceId(), publication.id());
	}

	/**
	 * Resolves an explicit local time + IANA zone to a UTC-normalized instant: DST gaps
	 * are rejected and overlaps require the explicit {@code offsetChoice} — the time is
	 * never shifted and the offset never picked automatically (ADR-016).
	 */
	private OffsetDateTime resolveInstant(LocalDateTime local, ZoneId zone, String offsetChoice) {
		List<ZoneOffset> validOffsets = zone.getRules().getValidOffsets(local);
		if (validOffsets.isEmpty()) {
			throw new ScheduleException(local + " is not a valid local time in " + zone.getId()
					+ " (DST gap) — choose a valid time; the time is never shifted automatically (ADR-016).");
		}
		OffsetDateTime instant;
		if (validOffsets.size() > 1) {
			if (offsetChoice == null || offsetChoice.isBlank()) {
				throw new ScheduleException(
						local + " occurs twice in " + zone.getId() + " (DST overlap) — choose one offset explicitly: "
								+ formatOffsets(validOffsets) + " (resubmit with the offset parameter).");
			}
			ZoneOffset chosen = parseOffset(offsetChoice);
			if (!validOffsets.contains(chosen)) {
				throw new ScheduleException("Offset " + chosen.getId() + " is not valid for " + local + " in "
						+ zone.getId() + " — choose " + formatOffsets(validOffsets) + ".");
			}
			instant = local.atOffset(chosen);
		}
		else {
			instant = local.atOffset(validOffsets.get(0));
		}
		// persist and display the resolved instant normalized to UTC
		return instant.withOffsetSameInstant(ZoneOffset.UTC);
	}

	private LocalDateTime parseLocalDateTime(String value) {
		try {
			return LocalDateTime.parse(value);
		}
		catch (DateTimeParseException | NullPointerException ex) {
			throw new ScheduleException("Invalid local date/time — use the date-time picker format.");
		}
	}

	private ZoneId parseZone(String timezone) {
		try {
			return ZoneId.of(timezone);
		}
		catch (RuntimeException ex) {
			throw new ScheduleException("Unknown IANA timezone '" + timezone + "'.");
		}
	}

	private ZoneOffset parseOffset(String value) {
		try {
			return ZoneOffset.of(value);
		}
		catch (DateTimeParseException ex) {
			throw new ScheduleException("Invalid offset '" + value + "' — use e.g. +02:00.");
		}
	}

	private String formatOffsets(List<ZoneOffset> offsets) {
		return offsets.stream().map(ZoneOffset::getId).collect(Collectors.joining(" or "));
	}

}
