package com.patbaumgartner.socialcrossposter.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.patbaumgartner.socialcrossposter.content.PostException;
import com.patbaumgartner.socialcrossposter.scheduling.PublicationSchedule;
import com.patbaumgartner.socialcrossposter.scheduling.ScheduleException;
import com.patbaumgartner.socialcrossposter.scheduling.ScheduleService;
import com.patbaumgartner.socialcrossposter.workspace.Workspace;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceException;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceService;

/**
 * One-time schedule endpoints (UC-10, ADR-013, ADR-016): approve a schedule for a post's
 * current revision with an explicit local time + IANA timezone (DST gap/overlap resolved
 * explicitly by the owner), and cancel a pending schedule or run a pending one now. All
 * routes are workspace-scoped and fail closed for foreign ids — errors are sanitized and
 * never leak another workspace's data.
 */
@Controller
public class ScheduleController {

	private final WorkspaceService workspaces;

	private final ScheduleService schedules;

	public ScheduleController(WorkspaceService workspaces, ScheduleService schedules) {
		this.workspaces = workspaces;
		this.schedules = schedules;
	}

	/**
	 * Approves and persists a one-time schedule (UC-10 steps 1-3): local date/time, IANA
	 * timezone (the form defaults to the workspace timezone), and an optional offset for
	 * a DST overlap. The notice shows the resolved UTC instant; errors (DST gap, overlap
	 * without an explicit choice, past time, blockers, foreign post) are shown as-is
	 * because they are sanitized (ADR-013).
	 */
	@PostMapping("/w/{slug}/posts/{id}/schedule")
	public String schedule(@PathVariable String slug, @PathVariable Long id, @RequestParam String localDateTime,
			@RequestParam String timezone, @RequestParam(required = false) String offset, RedirectAttributes redirect) {
		return withWorkspace(slug, (workspace) -> {
			try {
				PublicationSchedule s = this.schedules.schedule(workspace.id(), id, localDateTime, timezone, offset);
				redirect.addFlashAttribute("notice", "Scheduled for " + s.localDateTime() + " " + s.timezone() + " = "
						+ s.scheduledAt() + " UTC (schedule #" + s.id() + ", PENDING). Dispatch is best-effort; remote "
						+ "post-create is allowed until 15 minutes after the scheduled instant " + "(ADR-016).");
			}
			catch (ScheduleException | PostException | WorkspaceException ex) {
				redirect.addFlashAttribute("error", ex.getMessage());
			}
			return "redirect:/w/" + slug + "/posts/" + id;
		});
	}

	/**
	 * Run-now (UC-10 alternative flow 1): the owner explicitly dispatches a PENDING
	 * schedule immediately — this counts as the renewed time approval ADR-016 requires,
	 * so the scheduled-instant-plus-15-minutes cutoff is not enforced. Only PENDING
	 * schedules run now; other states are rejected with a sanitized error (ADR-013). On
	 * dispatch the owner is sent to history where the created publication and its
	 * delivery outcomes are shown (UC-10 step 6).
	 */
	@PostMapping("/w/{slug}/schedules/{scheduleId}/run-now")
	public String runNow(@PathVariable String slug, @PathVariable Long scheduleId, RedirectAttributes redirect) {
		return withWorkspace(slug, (workspace) -> {
			try {
				PublicationSchedule s = this.schedules.runNow(workspace.id(), scheduleId);
				if (ScheduleService.S_CREATED.equals(s.state())) {
					redirect.addFlashAttribute("notice", "Schedule #" + scheduleId + " dispatched now — publication #"
							+ s.publicationId() + " created (see history).");
					return "redirect:/w/" + slug + "/history";
				}
				redirect.addFlashAttribute("notice",
						"Schedule #" + scheduleId + " did not dispatch — now " + s.state() + " (see the post page).");
				return "redirect:/w/" + slug + "/posts/" + s.postId();
			}
			catch (ScheduleException | WorkspaceException ex) {
				redirect.addFlashAttribute("error", ex.getMessage());
				return "redirect:/w/" + slug + "/posts";
			}
		});
	}

	/**
	 * Edits the time of a PENDING schedule (UC-10 alternative flow 2 — renewed approval):
	 * explicit local time + IANA timezone + optional DST-overlap offset, resolved exactly
	 * as at approval; the new time must be in the future. Only PENDING schedules are
	 * editable; a worker-claimed schedule is rejected and its publication stays in
	 * history (ADR-013/ADR-016).
	 */
	@PostMapping("/w/{slug}/schedules/{scheduleId}/edit")
	public String edit(@PathVariable String slug, @PathVariable Long scheduleId, @RequestParam String localDateTime,
			@RequestParam String timezone, @RequestParam(required = false) String offset, RedirectAttributes redirect) {
		return withWorkspace(slug, (workspace) -> {
			try {
				PublicationSchedule s = this.schedules.edit(workspace.id(), scheduleId, localDateTime, timezone,
						offset);
				redirect.addFlashAttribute("notice", "Schedule #" + scheduleId + " moved to " + s.localDateTime() + " "
						+ s.timezone() + " = " + s.scheduledAt() + " UTC (still PENDING).");
				return "redirect:/w/" + slug + "/posts/" + s.postId();
			}
			catch (ScheduleException | WorkspaceException ex) {
				redirect.addFlashAttribute("error", ex.getMessage());
				return "redirect:/w/" + slug + "/posts";
			}
		});
	}

	/**
	 * Cancels a PENDING schedule (UC-10 alternative flow 1). A schedule that already
	 * created its publication is rejected — the publication stays in history.
	 */
	@PostMapping("/w/{slug}/schedules/{scheduleId}/cancel")
	public String cancel(@PathVariable String slug, @PathVariable Long scheduleId, RedirectAttributes redirect) {
		return withWorkspace(slug, (workspace) -> {
			try {
				PublicationSchedule s = this.schedules.cancel(workspace.id(), scheduleId);
				redirect.addFlashAttribute("notice",
						"Schedule #" + scheduleId + " canceled — no publication was created.");
				return "redirect:/w/" + slug + "/posts/" + s.postId();
			}
			catch (ScheduleException | WorkspaceException ex) {
				redirect.addFlashAttribute("error", ex.getMessage());
				return "redirect:/w/" + slug + "/posts";
			}
		});
	}

	private String withWorkspace(String slug, java.util.function.Function<Workspace, String> action) {
		return this.workspaces.findBySlug(slug).map(action).orElse("redirect:/");
	}

}
