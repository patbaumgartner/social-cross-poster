package com.patbaumgartner.socialcrossposter.scheduling;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.patbaumgartner.socialcrossposter.accounts.AccountDestination;
import com.patbaumgartner.socialcrossposter.accounts.AccountRepository;
import com.patbaumgartner.socialcrossposter.accounts.Connection;
import com.patbaumgartner.socialcrossposter.accounts.ConnectionRepository;
import com.patbaumgartner.socialcrossposter.content.PostService;
import com.patbaumgartner.socialcrossposter.content.RevisionDestination;
import com.patbaumgartner.socialcrossposter.notify.NotificationService;
import com.patbaumgartner.socialcrossposter.publish.DeliveryJobService;
import com.patbaumgartner.socialcrossposter.publish.Publication;
import com.patbaumgartner.socialcrossposter.publish.PublicationService;
import com.patbaumgartner.socialcrossposter.workspace.Workspace;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceException;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Unit tests for the UC-15 step 6 archive guards and the UC-10 run-now dispatch in
 * {@link ScheduleService} (ADR-013/ADR-016): scheduling on an archived workspace fails
 * closed before any post/schedule interaction, a due PENDING schedule of an archived
 * workspace is canceled instead of dispatched, and run-now dispatches a PENDING schedule
 * immediately (bypassing the +15 min cutoff, since run-now is the renewed approval),
 * rejects non-PENDING states, marks a changed payload NEEDS_REVIEW, and resolves a worker
 * claim race to the CREATED schedule. Mocked collaborators, no Spring context.
 */
class ScheduleServiceTest {

	private static final Long WS = 1L;

	private static final Long SCHEDULE_ID = 11L;

	private static final OffsetDateTime NOW = OffsetDateTime.now();

	private PublicationScheduleRepository schedules;

	private PostService posts;

	private WorkspaceRepository workspaces;

	private PublicationService publications;

	private DeliveryJobService jobs;

	private NotificationService notifications;

	private AccountRepository accounts;

	private ConnectionRepository connections;

	private ScheduleService service;

	@BeforeEach
	void setUp() {
		this.schedules = mock(PublicationScheduleRepository.class);
		this.posts = mock(PostService.class);
		this.workspaces = mock(WorkspaceRepository.class);
		this.publications = mock(PublicationService.class);
		this.jobs = mock(DeliveryJobService.class);
		this.notifications = mock(NotificationService.class);
		this.accounts = mock(AccountRepository.class);
		this.connections = mock(ConnectionRepository.class);
		this.service = new ScheduleService(this.schedules, this.posts, this.workspaces, this.publications, this.jobs,
				this.notifications, this.accounts, this.connections);
	}

	/** One healthy approved destination on revision 3 (account 60, connection 70). */
	private void stubHealthyDestination() {
		given(this.posts.destinationsOf(3L)).willReturn(List.of(new RevisionDestination(50L, WS, 3L, 60L)));
		given(this.accounts.findByIdAndWorkspaceId(60L, WS)).willReturn(Optional.of(new AccountDestination(60L, WS, 70L,
				"telegram", "channel", "@testbot", "", "Main", true, false, NOW, NOW)));
		given(this.connections.findByIdAndWorkspaceId(70L, WS)).willReturn(Optional.of(new Connection(70L, WS,
				"telegram", "pasted", "@testbot", "Main bot", "cipher", "nonce", "v1", "OK", NOW, true, NOW, NOW)));
	}

	@Test
	void scheduleOnArchivedWorkspaceFailsClosedBeforeTouchingPostsOrSchedules() {
		given(this.workspaces.findById(WS)).willReturn(Optional.of(archived()));

		assertThatThrownBy(() -> this.service.schedule(WS, 2L, "2030-01-01T10:00", "Europe/Zurich", null))
			.isInstanceOf(WorkspaceException.class)
			.hasMessageContaining("archived");

		verifyNoInteractions(this.posts, this.publications);
		verify(this.schedules, never()).save(any(PublicationSchedule.class));
	}

	@Test
	void processDueOnArchivedWorkspaceCancelsPendingScheduleInsteadOfDispatching() {
		PublicationSchedule pending = schedule(SCHEDULE_ID, ScheduleService.S_PENDING);
		given(this.schedules.findById(SCHEDULE_ID)).willReturn(Optional.of(pending));
		given(this.workspaces.findById(WS)).willReturn(Optional.of(archived()));

		this.service.processDue(pending, NOW);

		verify(this.schedules).transition(eq(SCHEDULE_ID), eq(WS), eq(ScheduleService.S_PENDING),
				eq(ScheduleService.S_CANCELED), any(OffsetDateTime.class));
		verifyNoInteractions(this.publications, this.jobs, this.notifications);
	}

	@Test
	void runNowDispatchesPendingScheduleAndBypassesTheCutoff() {
		// scheduled 30 min ago — beyond the +15 min cutoff, but still PENDING because
		// the worker never ticked; run-now is the owner's renewed approval (ADR-016)
		PublicationSchedule late = new PublicationSchedule(SCHEDULE_ID, WS, 2L, 3L, "sched-x", "hash",
				LocalDateTime.now(), "UTC", NOW.minusMinutes(30), ScheduleService.S_PENDING, null, NOW, NOW);
		PublicationSchedule created = new PublicationSchedule(SCHEDULE_ID, WS, 2L, 3L, "sched-x", "hash",
				LocalDateTime.now(), "UTC", NOW.minusMinutes(30), ScheduleService.S_CREATED, 99L, NOW, NOW);
		given(this.schedules.findByIdAndWorkspaceId(SCHEDULE_ID, WS)).willReturn(Optional.of(late),
				Optional.of(created));
		given(this.schedules.findById(SCHEDULE_ID)).willReturn(Optional.of(late));
		given(this.workspaces.findById(WS)).willReturn(Optional.of(active()));
		given(this.publications.payloadHashFor(WS, 3L)).willReturn("hash");
		stubHealthyDestination();
		Publication pub = new Publication(99L, WS, 2L, 3L, "sched-x", "IN_PROGRESS", "hash", NOW, NOW);
		given(this.publications.create(WS, "private", 2L, 3L, "sched-x")).willReturn(pub);
		given(this.schedules.claim(eq(SCHEDULE_ID), eq(WS), eq(99L), any(OffsetDateTime.class))).willReturn(1);
		given(this.publications.deliveriesOf(WS, 99L)).willReturn(List.of());

		PublicationSchedule result = this.service.runNow(WS, SCHEDULE_ID);

		assertThat(result.state()).isEqualTo(ScheduleService.S_CREATED);
		assertThat(result.publicationId()).isEqualTo(99L);
		// dispatched — never EXPIRED (the cutoff does not apply to run-now)
		verify(this.schedules, never()).transition(eq(SCHEDULE_ID), eq(WS), eq(ScheduleService.S_PENDING),
				eq(ScheduleService.S_EXPIRED), any(OffsetDateTime.class));
		verify(this.schedules).claim(eq(SCHEDULE_ID), eq(WS), eq(99L), any(OffsetDateTime.class));
		verify(this.publications).create(WS, "private", 2L, 3L, "sched-x");
	}

	@Test
	void runNowRejectsNonPendingSchedulesWithoutDispatching() {
		for (String state : List.of(ScheduleService.S_CANCELED, ScheduleService.S_EXPIRED, ScheduleService.S_CREATED,
				ScheduleService.S_NEEDS_REVIEW)) {
			PublicationSchedule s = schedule(SCHEDULE_ID, state);
			given(this.schedules.findByIdAndWorkspaceId(SCHEDULE_ID, WS)).willReturn(Optional.of(s));

			assertThatThrownBy(() -> this.service.runNow(WS, SCHEDULE_ID)).isInstanceOf(ScheduleException.class)
				.hasMessageContaining("only PENDING");
		}
		verifyNoInteractions(this.publications, this.jobs);
	}

	@Test
	void runNowWithChangedPayloadHashMarksNeedsReviewInsteadOfDispatching() {
		PublicationSchedule pending = schedule(SCHEDULE_ID, ScheduleService.S_PENDING);
		given(this.schedules.findByIdAndWorkspaceId(SCHEDULE_ID, WS)).willReturn(Optional.of(pending));
		given(this.schedules.findById(SCHEDULE_ID)).willReturn(Optional.of(pending));
		given(this.workspaces.findById(WS)).willReturn(Optional.of(active()));
		given(this.publications.payloadHashFor(WS, 3L)).willReturn("different-hash");

		this.service.runNow(WS, SCHEDULE_ID);

		verify(this.schedules).transition(eq(SCHEDULE_ID), eq(WS), eq(ScheduleService.S_PENDING),
				eq(ScheduleService.S_NEEDS_REVIEW), any(OffsetDateTime.class));
		verify(this.publications, never()).create(any(), any(), any(), any(), any());
	}

	@Test
	void runNowLosingTheClaimRaceReturnsTheCreatedSchedule() {
		PublicationSchedule pending = schedule(SCHEDULE_ID, ScheduleService.S_PENDING);
		PublicationSchedule created = new PublicationSchedule(SCHEDULE_ID, WS, 2L, 3L, "sched-" + SCHEDULE_ID, "hash",
				LocalDateTime.now(), "Europe/Zurich", NOW, ScheduleService.S_CREATED, 77L, NOW, NOW);
		given(this.schedules.findByIdAndWorkspaceId(SCHEDULE_ID, WS)).willReturn(Optional.of(pending),
				Optional.of(created), Optional.of(created));
		given(this.schedules.findById(SCHEDULE_ID)).willReturn(Optional.of(pending));
		given(this.workspaces.findById(WS)).willReturn(Optional.of(active()));
		given(this.publications.payloadHashFor(WS, 3L)).willReturn("hash");
		stubHealthyDestination();
		Publication pub = new Publication(77L, WS, 2L, 3L, "sched-" + SCHEDULE_ID, "IN_PROGRESS", "hash", NOW, NOW);
		given(this.publications.create(WS, "private", 2L, 3L, "sched-" + SCHEDULE_ID)).willReturn(pub);
		// the worker claimed first
		given(this.schedules.claim(eq(SCHEDULE_ID), eq(WS), eq(77L), any(OffsetDateTime.class))).willReturn(0);

		PublicationSchedule result = this.service.runNow(WS, SCHEDULE_ID);

		assertThat(result.state()).isEqualTo(ScheduleService.S_CREATED);
		assertThat(result.publicationId()).isEqualTo(77L);
	}

	@Test
	void editMovesPendingScheduleTimeWithRenewedApproval() {
		PublicationSchedule pending = schedule(SCHEDULE_ID, ScheduleService.S_PENDING);
		LocalDateTime newLocal = LocalDateTime.of(2030, 6, 15, 10, 0);
		OffsetDateTime newInstant = OffsetDateTime.parse("2030-06-15T08:00:00Z");
		PublicationSchedule edited = new PublicationSchedule(SCHEDULE_ID, WS, 2L, 3L, "sched-" + SCHEDULE_ID, "hash",
				newLocal, "Europe/Zurich", newInstant, ScheduleService.S_PENDING, null, NOW, NOW);
		given(this.workspaces.findById(WS)).willReturn(Optional.of(active()));
		given(this.schedules.findByIdAndWorkspaceId(SCHEDULE_ID, WS)).willReturn(Optional.of(pending),
				Optional.of(edited));
		given(this.schedules.editTime(eq(SCHEDULE_ID), eq(WS), eq(ScheduleService.S_PENDING), any(LocalDateTime.class),
				eq("Europe/Zurich"), any(OffsetDateTime.class), any(OffsetDateTime.class)))
			.willReturn(1);

		PublicationSchedule result = this.service.edit(WS, SCHEDULE_ID, "2030-06-15T10:00", "Europe/Zurich", null);

		assertThat(result.state()).isEqualTo(ScheduleService.S_PENDING);
		assertThat(result.scheduledAt()).isEqualTo(newInstant);
		assertThat(result.localDateTime()).isEqualTo(newLocal);
		verify(this.schedules).editTime(eq(SCHEDULE_ID), eq(WS), eq(ScheduleService.S_PENDING), eq(newLocal),
				eq("Europe/Zurich"), eq(newInstant), any(OffsetDateTime.class));
		// no publication was created — the payload hash is untouched
		verifyNoInteractions(this.publications, this.jobs);
	}

	@Test
	void editRejectsNonPendingPastTimeDstGapAndClaimRace() {
		PublicationSchedule canceled = schedule(SCHEDULE_ID, ScheduleService.S_CANCELED);
		given(this.workspaces.findById(WS)).willReturn(Optional.of(active()));
		given(this.schedules.findByIdAndWorkspaceId(SCHEDULE_ID, WS)).willReturn(Optional.of(canceled));
		assertThatThrownBy(() -> this.service.edit(WS, SCHEDULE_ID, "2030-06-15T10:00", "Europe/Zurich", null))
			.isInstanceOf(ScheduleException.class)
			.hasMessageContaining("only PENDING");

		PublicationSchedule pending = schedule(SCHEDULE_ID, ScheduleService.S_PENDING);
		given(this.schedules.findByIdAndWorkspaceId(SCHEDULE_ID, WS)).willReturn(Optional.of(pending));
		// past time is rejected (renewed approval needs a future time)
		assertThatThrownBy(() -> this.service.edit(WS, SCHEDULE_ID, "2020-01-01T10:00", "Europe/Zurich", null))
			.isInstanceOf(ScheduleException.class)
			.hasMessageContaining("must be in the future");
		// DST gap is rejected, never shifted (ADR-016)
		assertThatThrownBy(() -> this.service.edit(WS, SCHEDULE_ID, "2030-03-31T02:30", "Europe/Zurich", null))
			.isInstanceOf(ScheduleException.class)
			.hasMessageContaining("DST gap");
		// worker won the claim race: the conditional update matched nothing
		given(this.schedules.editTime(eq(SCHEDULE_ID), eq(WS), eq(ScheduleService.S_PENDING), any(LocalDateTime.class),
				any(String.class), any(OffsetDateTime.class), any(OffsetDateTime.class)))
			.willReturn(0);
		assertThatThrownBy(() -> this.service.edit(WS, SCHEDULE_ID, "2030-06-15T10:00", "Europe/Zurich", null))
			.isInstanceOf(ScheduleException.class)
			.hasMessageContaining("already dispatched");
		verifyNoInteractions(this.publications, this.jobs);
	}

	@Test
	void processDueMarksNeedsReviewWhenADestinationLostCapabilitySinceApproval() {
		PublicationSchedule pending = schedule(SCHEDULE_ID, ScheduleService.S_PENDING);
		given(this.schedules.findById(SCHEDULE_ID)).willReturn(Optional.of(pending));
		given(this.workspaces.findById(WS)).willReturn(Optional.of(active()));
		given(this.publications.payloadHashFor(WS, 3L)).willReturn("hash");
		// the connection was disabled after approval — rights changed → NEEDS_REVIEW
		given(this.posts.destinationsOf(3L)).willReturn(List.of(new RevisionDestination(50L, WS, 3L, 60L)));
		given(this.accounts.findByIdAndWorkspaceId(60L, WS)).willReturn(Optional.of(new AccountDestination(60L, WS, 70L,
				"telegram", "channel", "@testbot", "", "Main", true, false, NOW, NOW)));
		given(this.connections.findByIdAndWorkspaceId(70L, WS)).willReturn(Optional.of(new Connection(70L, WS,
				"telegram", "pasted", "@testbot", "Main bot", "cipher", "nonce", "v1", "OK", NOW, false, NOW, NOW)));

		this.service.processDue(pending, NOW);

		verify(this.schedules).transition(eq(SCHEDULE_ID), eq(WS), eq(ScheduleService.S_PENDING),
				eq(ScheduleService.S_NEEDS_REVIEW), any(OffsetDateTime.class));
		verify(this.notifications).notifyScheduleNeedsReview(eq(WS), any(PublicationSchedule.class));
		// never dispatched
		verify(this.publications, never()).create(any(), any(), any(), any(), any());
		verifyNoInteractions(this.jobs);
	}

	@Test
	void processDueMarksNeedsReviewWhenADestinationIsDisabledOrMissing() {
		PublicationSchedule pending = schedule(SCHEDULE_ID, ScheduleService.S_PENDING);
		given(this.schedules.findById(SCHEDULE_ID)).willReturn(Optional.of(pending));
		given(this.workspaces.findById(WS)).willReturn(Optional.of(active()));
		given(this.publications.payloadHashFor(WS, 3L)).willReturn("hash");
		// destination archived since approval
		given(this.posts.destinationsOf(3L)).willReturn(List.of(new RevisionDestination(50L, WS, 3L, 60L)));
		given(this.accounts.findByIdAndWorkspaceId(60L, WS)).willReturn(Optional.of(new AccountDestination(60L, WS, 70L,
				"telegram", "channel", "@testbot", "", "Main", true, true, NOW, NOW)));

		this.service.processDue(pending, NOW);

		verify(this.schedules).transition(eq(SCHEDULE_ID), eq(WS), eq(ScheduleService.S_PENDING),
				eq(ScheduleService.S_NEEDS_REVIEW), any(OffsetDateTime.class));
		verify(this.publications, never()).create(any(), any(), any(), any(), any());

		// destination gone entirely
		given(this.accounts.findByIdAndWorkspaceId(60L, WS)).willReturn(Optional.empty());
		this.service.processDue(pending, NOW);
		verify(this.schedules, org.mockito.Mockito.times(2)).transition(eq(SCHEDULE_ID), eq(WS),
				eq(ScheduleService.S_PENDING), eq(ScheduleService.S_NEEDS_REVIEW), any(OffsetDateTime.class));
	}

	@Test
	void processDueDispatchesWhenAllCapabilitiesAreIntact() {
		PublicationSchedule pending = schedule(SCHEDULE_ID, ScheduleService.S_PENDING);
		given(this.schedules.findById(SCHEDULE_ID)).willReturn(Optional.of(pending));
		given(this.workspaces.findById(WS)).willReturn(Optional.of(active()));
		given(this.publications.payloadHashFor(WS, 3L)).willReturn("hash");
		stubHealthyDestination();
		Publication pub = new Publication(99L, WS, 2L, 3L, "sched-" + SCHEDULE_ID, "IN_PROGRESS", "hash", NOW, NOW);
		given(this.publications.create(WS, "private", 2L, 3L, "sched-" + SCHEDULE_ID)).willReturn(pub);
		given(this.schedules.claim(eq(SCHEDULE_ID), eq(WS), eq(99L), any(OffsetDateTime.class))).willReturn(1);
		given(this.publications.deliveriesOf(WS, 99L)).willReturn(List.of());

		this.service.processDue(pending, NOW);

		verify(this.schedules, never()).transition(eq(SCHEDULE_ID), eq(WS), eq(ScheduleService.S_PENDING),
				eq(ScheduleService.S_NEEDS_REVIEW), any(OffsetDateTime.class));
		verify(this.publications).create(WS, "private", 2L, 3L, "sched-" + SCHEDULE_ID);
	}

	private Workspace active() {
		return new Workspace(WS, "private", "Private", "#3b82f6", "Europe/Zurich", NOW, null, null, null, null, false,
				false, NOW);
	}

	private Workspace archived() {
		return new Workspace(WS, "private", "Private", "#3b82f6", "Europe/Zurich", NOW, null, null, null, null, false,
				true, NOW);
	}

	private PublicationSchedule schedule(Long id, String state) {
		return new PublicationSchedule(id, WS, 2L, 3L, "sched-" + id, "hash", LocalDateTime.now(), "Europe/Zurich", NOW,
				state, null, NOW, NOW);
	}

}
