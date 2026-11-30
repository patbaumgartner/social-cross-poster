package com.patbaumgartner.socialcrossposter.web;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

import jakarta.servlet.http.HttpSession;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.patbaumgartner.socialcrossposter.ai.AiException;
import com.patbaumgartner.socialcrossposter.ai.AiSettingsService;
import com.patbaumgartner.socialcrossposter.archive.ArchiveReport;
import com.patbaumgartner.socialcrossposter.archive.WorkspaceArchiveException;
import com.patbaumgartner.socialcrossposter.archive.WorkspaceArchiveService;
import com.patbaumgartner.socialcrossposter.export.WorkspaceExportException;
import com.patbaumgartner.socialcrossposter.export.WorkspaceExportService;
import com.patbaumgartner.socialcrossposter.notify.NotificationChannel;
import com.patbaumgartner.socialcrossposter.notify.NotificationChannelService;
import com.patbaumgartner.socialcrossposter.notify.NotificationDelivery;
import com.patbaumgartner.socialcrossposter.notify.NotificationDeliveryService;
import com.patbaumgartner.socialcrossposter.notify.NotificationService;
import com.patbaumgartner.socialcrossposter.workspace.Workspace;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceException;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceService;

/**
 * UC-01: workspace picker and workspace dashboard. Every workspace-scoped route carries
 * the explicit workspace slug; an unknown slug returns to the picker without selecting
 * another workspace's resources. The dashboard also lists the workspace's in-app
 * notification events (UC-12 step 5), newest first, and its webhook channels with the
 * recent outbox rows (UC-12 second slice). UC-15 step 1: the owner creates a new
 * workspace from the picker; validation failures fail closed and persist nothing. UC-15
 * step 2: the owner edits an existing workspace's label/color/timezone, profile
 * (languages/brand voice) and protected event facts/links on /w/{slug}/settings, and the
 * notification payload default (snippet opt-in) on /w/{slug}/settings/notifications — the
 * slug is immutable (ADR-013). UC-15 step 5: /w/{slug}/export downloads the workspace's
 * secret-free content export as a ZIP (ADR-007). UC-15 step 6: /w/{slug}/archive shows
 * what archiving would cancel/acknowledge, POST archives the workspace (cancels unclaimed
 * work, acknowledges unresolved deliveries, blocks new work), POST reopens it — history
 * and media are retained throughout. UC-16 first slice: /w/{slug}/settings/ai stores the
 * workspace AI configuration (opt-in, model, processing region, spending cap, sealed API
 * key; ADR-014/ADR-016) — fail-closed, and blocked on archived workspaces.
 */
@Controller
public class WorkspaceController {

	private final WorkspaceService workspaces;

	private final NotificationService notifications;

	private final NotificationChannelService channels;

	private final NotificationDeliveryService deliveries;

	private final WorkspaceExportService exportService;

	private final WorkspaceArchiveService archiveService;

	private final AiSettingsService aiSettings;

	public WorkspaceController(WorkspaceService workspaces, NotificationService notifications,
			NotificationChannelService channels, NotificationDeliveryService deliveries,
			WorkspaceExportService exportService, WorkspaceArchiveService archiveService,
			AiSettingsService aiSettings) {
		this.workspaces = workspaces;
		this.notifications = notifications;
		this.channels = channels;
		this.deliveries = deliveries;
		this.exportService = exportService;
		this.archiveService = archiveService;
		this.aiSettings = aiSettings;
	}

	@GetMapping("/")
	public String picker(Model model) {
		List<Workspace> all = this.workspaces.listAll();
		model.addAttribute("workspaces", all);
		return "workspaces";
	}

	/**
	 * UC-15 step 1: create a new workspace. Validation failures are flashed as a
	 * sanitized error and nothing is persisted; success enters the new workspace's
	 * dashboard directly.
	 */
	@PostMapping("/workspaces")
	public String create(@RequestParam String slug, @RequestParam String label,
			@RequestParam(required = false) String color, @RequestParam(required = false) String timezone,
			RedirectAttributes redirect) {
		try {
			Workspace created = this.workspaces.create(slug, label, color, timezone);
			redirect.addFlashAttribute("notice",
					"Workspace '" + created.label() + "' created — open it to connect accounts and contacts.");
			return "redirect:/w/" + created.slug() + "/dashboard";
		}
		catch (WorkspaceException ex) {
			redirect.addFlashAttribute("error", ex.getMessage());
			return "redirect:/";
		}
	}

	/**
	 * UC-15 step 2: settings form for one workspace. An unknown slug returns to the
	 * picker without touching another workspace's settings.
	 */
	@GetMapping("/w/{slug}/settings")
	public String settingsForm(@PathVariable String slug, Model model) {
		return this.workspaces.findBySlug(slug).map((workspace) -> {
			model.addAttribute("workspace", workspace);
			// UC-16: the settings page shows whether a sealed AI key is stored, never the
			// key.
			model.addAttribute("aiKeyStored", workspace.aiSecretCipher() != null);
			model.addAttribute("aiEnabled", AiSettingsService.isEnabled(workspace));
			return "workspace-settings";
		}).orElse("redirect:/");
	}

	/**
	 * UC-15 step 2: save label/color/timezone plus the profile (languages, brand voice)
	 * and the protected event anchors (event facts, event links). The slug is immutable
	 * and never read from the form. Validation failures are flashed as a sanitized error
	 * and the stored row is left unchanged; success flashes a notice and returns to the
	 * dashboard.
	 */
	@PostMapping("/w/{slug}/settings")
	public String updateSettings(@PathVariable String slug, @RequestParam String label,
			@RequestParam(required = false) String color, @RequestParam(required = false) String timezone,
			@RequestParam(required = false) String languages, @RequestParam(required = false) String brandVoice,
			@RequestParam(required = false) String eventFacts, @RequestParam(required = false) String eventLinks,
			RedirectAttributes redirect) {
		if (this.workspaces.findBySlug(slug).isEmpty()) {
			return "redirect:/";
		}
		try {
			Workspace updated = this.workspaces.updateSettings(slug, label, color, timezone, languages, brandVoice,
					eventFacts, eventLinks);
			redirect.addFlashAttribute("notice", "Settings for '" + updated.label() + "' saved.");
			return "redirect:/w/" + updated.slug() + "/dashboard";
		}
		catch (WorkspaceException ex) {
			redirect.addFlashAttribute("error", ex.getMessage());
			return "redirect:/w/" + slug + "/settings";
		}
	}

	/**
	 * UC-15 step 2 (notification defaults) / UC-12 alternative flow 4: toggles the
	 * workspace's snippet opt-in for external notification payloads (checkbox: present =
	 * opted in, absent = redacted default). The slug is immutable and never read from the
	 * form; an unknown slug returns to the picker without touching another workspace.
	 */
	@PostMapping("/w/{slug}/settings/notifications")
	public String updateNotificationDefaults(@PathVariable String slug,
			@RequestParam(required = false) String notifySnippets, RedirectAttributes redirect) {
		if (this.workspaces.findBySlug(slug).isEmpty()) {
			return "redirect:/";
		}
		try {
			boolean optedIn = "on".equalsIgnoreCase(notifySnippets) || "true".equalsIgnoreCase(notifySnippets);
			Workspace updated = this.workspaces.updateNotificationDefaults(slug, optedIn);
			redirect.addFlashAttribute("notice", "Notification defaults for '" + updated.label() + "' saved.");
			return "redirect:/w/" + updated.slug() + "/dashboard";
		}
		catch (WorkspaceException ex) {
			redirect.addFlashAttribute("error", ex.getMessage());
			return "redirect:/w/" + slug + "/settings";
		}
	}

	/**
	 * UC-16 first slice (UC-15 step 2 deviation): saves the workspace AI configuration
	 * (opt-in checkbox, model, processing region, spending cap in cents, API key). A
	 * blank API key keeps the stored sealed key. Validation failures and archived
	 * workspaces flash a sanitized error and the stored row is left unchanged; an unknown
	 * slug returns to the picker. The key itself is never rendered back.
	 */
	@PostMapping("/w/{slug}/settings/ai")
	public String updateAiSettings(@PathVariable String slug, @RequestParam(required = false) String enabled,
			@RequestParam(required = false) String model, @RequestParam(required = false) String region,
			@RequestParam(required = false) String budgetCents, @RequestParam(required = false) String apiKey,
			RedirectAttributes redirect) {
		if (this.workspaces.findBySlug(slug).isEmpty()) {
			return "redirect:/";
		}
		try {
			boolean optedIn = "on".equalsIgnoreCase(enabled) || "true".equalsIgnoreCase(enabled);
			Workspace updated = this.aiSettings.update(slug, optedIn, model, region, budgetCents, apiKey);
			redirect.addFlashAttribute("notice",
					"AI settings for '"
							+ updated.label() + "' saved — AI assistance is " + (AiSettingsService.isEnabled(updated)
									? "enabled" : "still disabled until opt-in, model, region, cap and key are all set")
							+ ".");
			return "redirect:/w/" + updated.slug() + "/settings";
		}
		catch (AiException | WorkspaceException ex) {
			redirect.addFlashAttribute("error", ex.getMessage());
			return "redirect:/w/" + slug + "/settings";
		}
	}

	@GetMapping("/w/{slug}/dashboard")
	public String dashboard(@PathVariable String slug, Model model, HttpSession session) {
		return this.workspaces.findBySlug(slug).map((workspace) -> {
			session.setAttribute("workspaceSlug", workspace.slug());
			model.addAttribute("workspace", workspace);
			model.addAttribute("events", this.notifications.eventsOf(workspace.id()));
			List<NotificationChannel> channelList = this.channels.channelsOf(workspace.id());
			model.addAttribute("channels", channelList);
			java.util.Map<Long, List<NotificationDelivery>> recentByChannel = new java.util.LinkedHashMap<>();
			for (NotificationChannel channel : channelList) {
				recentByChannel.put(channel.id(),
						this.deliveries.recentForChannel(channel.id()).stream().limit(5).toList());
			}
			model.addAttribute("recentByChannel", recentByChannel);
			return "dashboard";
		}).orElse("redirect:/");
	}

	/**
	 * UC-15 step 5: secret-free content export of one workspace as a ZIP download —
	 * whitelisted tables as JSON with secret-looking columns redacted, the private media
	 * files, and a manifest.json with SHA-256 checksums and the schema version. Never
	 * credentials; not a recovery backup. An unknown slug returns to the picker; the
	 * route sits behind the owner login like every other route (ADR-005).
	 */
	@GetMapping("/w/{slug}/export")
	public Object export(@PathVariable String slug, RedirectAttributes redirect) {
		Optional<Workspace> workspace = this.workspaces.findBySlug(slug);
		if (workspace.isEmpty()) {
			return "redirect:/";
		}
		try {
			byte[] zip = this.exportService.export(workspace.get().id(), workspace.get().slug());
			String filename = "scp-export-" + workspace.get().slug() + "-"
					+ DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(Instant.now())
					+ ".zip";
			return ResponseEntity.ok()
				.header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
				.contentType(MediaType.parseMediaType("application/zip"))
				.body(zip);
		}
		catch (WorkspaceExportException ex) {
			redirect.addFlashAttribute("error", ex.getMessage());
			return "redirect:/w/" + slug + "/dashboard";
		}
	}

	/**
	 * UC-15 step 6: confirmation page for archiving one workspace — lists the pending
	 * schedules, unclaimed jobs and unresolved deliveries that archiving would cancel or
	 * acknowledge. An unknown slug returns to the picker; an already archived workspace
	 * flashes an error and returns to settings.
	 */
	@GetMapping("/w/{slug}/archive")
	public String archiveForm(@PathVariable String slug, Model model, RedirectAttributes redirect) {
		Optional<Workspace> workspace = this.workspaces.findBySlug(slug);
		if (workspace.isEmpty()) {
			return "redirect:/";
		}
		try {
			ArchiveReport report = this.archiveService.preview(workspace.get().id());
			model.addAttribute("workspace", workspace.get());
			model.addAttribute("report", report);
			return "workspace-archive";
		}
		catch (WorkspaceArchiveException ex) {
			redirect.addFlashAttribute("error", ex.getMessage());
			return "redirect:/w/" + slug + "/settings";
		}
	}

	/**
	 * UC-15 step 6: archives one workspace — cancels its PENDING schedules and jobs,
	 * acknowledges its unresolved deliveries and sets the archived flag (new publication,
	 * scheduling and AI are then blocked by the service guards). History and private
	 * media are retained; nothing is deleted. The counts are flashed as a notice.
	 */
	@PostMapping("/w/{slug}/archive")
	public String archive(@PathVariable String slug, RedirectAttributes redirect) {
		Optional<Workspace> workspace = this.workspaces.findBySlug(slug);
		if (workspace.isEmpty()) {
			return "redirect:/";
		}
		try {
			ArchiveReport report = this.archiveService.archive(workspace.get().id());
			redirect.addFlashAttribute("notice", "Workspace '" + workspace.get().label() + "' archived — "
					+ report.pendingSchedules() + " pending schedule(s) and " + report.unclaimedJobs()
					+ " unclaimed job(s) canceled, " + report.unresolvedDeliveries()
					+ " unresolved delivery(ies) acknowledged. History and media are retained; new work is blocked until reopen.");
			return "redirect:/w/" + slug + "/settings";
		}
		catch (WorkspaceArchiveException ex) {
			redirect.addFlashAttribute("error", ex.getMessage());
			return "redirect:/w/" + slug + "/settings";
		}
	}

	/**
	 * UC-15 step 6: reopens an archived workspace — clears the archived flag so new
	 * publication, scheduling and AI work again. Canceled schedules and jobs are NOT
	 * resumed; they stay canceled and need a fresh owner approval.
	 */
	@PostMapping("/w/{slug}/reopen")
	public String reopen(@PathVariable String slug, RedirectAttributes redirect) {
		Optional<Workspace> workspace = this.workspaces.findBySlug(slug);
		if (workspace.isEmpty()) {
			return "redirect:/";
		}
		try {
			Workspace reopened = this.archiveService.reopen(workspace.get().id());
			redirect.addFlashAttribute("notice",
					"Workspace '" + reopened.label() + "' reopened — new publication, scheduling and AI work again.");
			return "redirect:/w/" + slug + "/settings";
		}
		catch (WorkspaceArchiveException ex) {
			redirect.addFlashAttribute("error", ex.getMessage());
			return "redirect:/w/" + slug + "/settings";
		}
	}

}
