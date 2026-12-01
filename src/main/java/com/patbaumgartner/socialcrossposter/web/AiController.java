package com.patbaumgartner.socialcrossposter.web;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.patbaumgartner.socialcrossposter.ai.AiAction;
import com.patbaumgartner.socialcrossposter.ai.AiDispatchOutcome;
import com.patbaumgartner.socialcrossposter.ai.AiDispatchService;
import com.patbaumgartner.socialcrossposter.ai.AiException;
import com.patbaumgartner.socialcrossposter.ai.AiSettingsService;
import com.patbaumgartner.socialcrossposter.ai.AiSuggestion;
import com.patbaumgartner.socialcrossposter.ai.AiSuggestionService;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceException;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceService;

/**
 * UC-16 second + third slice: the assistant page of one workspace. Every route carries
 * the explicit workspace slug; an unknown slug returns to the picker. {@code GET
 * /w/{slug}/ai} shows the action form (what will leave the installation is the selected
 * text only — ADR-014 editing contract step 1-2) plus the workspace's PENDING suggestions
 * (optionally filtered by {@code post}); {@code POST /w/{slug}/ai/run} dispatches a
 * bounded request behind the owner login + CSRF and renders the suggestion as untrusted
 * text with its provenance (model, prompt-template version, base post/version,
 * reserved/actual cents — estimates are not provider billing). {@code GET
 * /w/{slug}/ai/suggestions/{id}} shows one persisted suggestion beside the original base
 * revision with a line diff and anchor-change warnings; {@code POST .../accept} applies
 * it as a NEW immutable revision only when the base version still matches (stale-base
 * rejection otherwise); {@code POST .../reject} discards it. Any failure flashes a
 * sanitized error and the draft is untouched. All behind owner login + CSRF (ADR-005).
 */
@Controller
public class AiController {

	private final WorkspaceService workspaces;

	private final AiDispatchService ai;

	private final AiSuggestionService suggestions;

	public AiController(WorkspaceService workspaces, AiDispatchService ai, AiSuggestionService suggestions) {
		this.workspaces = workspaces;
		this.ai = ai;
		this.suggestions = suggestions;
	}

	@GetMapping("/w/{slug}/ai")
	public String form(@PathVariable String slug, @RequestParam(required = false) Long post, Model model) {
		return this.workspaces.findBySlug(slug).map((workspace) -> {
			model.addAttribute("workspace", workspace);
			model.addAttribute("actions", AiAction.values());
			model.addAttribute("aiEnabled", AiSettingsService.isEnabled(workspace));
			model.addAttribute("suggestions", this.suggestions.pendingOf(workspace.id(), post));
			model.addAttribute("postFilter", post);
			return "ai-form";
		}).orElse("redirect:/");
	}

	@GetMapping("/w/{slug}/ai/suggestions/{id}")
	public String suggestion(@PathVariable String slug, @PathVariable Long id, Model model,
			RedirectAttributes redirect) {
		if (this.workspaces.findBySlug(slug).isEmpty()) {
			return "redirect:/";
		}
		try {
			model.addAttribute("workspace", this.workspaces.findBySlug(slug).orElseThrow());
			model.addAttribute("view", this.suggestions.preview(slug, id));
			return "ai-suggestion";
		}
		catch (AiException | WorkspaceException ex) {
			redirect.addFlashAttribute("error", ex.getMessage());
			return "redirect:/w/" + slug + "/ai";
		}
	}

	@PostMapping("/w/{slug}/ai/suggestions/{id}/accept")
	public String accept(@PathVariable String slug, @PathVariable Long id, RedirectAttributes redirect) {
		if (this.workspaces.findBySlug(slug).isEmpty()) {
			return "redirect:/";
		}
		try {
			AiSuggestion accepted = this.suggestions.accept(slug, id);
			redirect.addFlashAttribute("notice",
					"Suggestion accepted — saved as a new immutable revision (id #" + accepted.newRevisionId()
							+ ") of the post. Destination previews are re-run below; publishing or "
							+ "scheduling still needs separate human confirmation (UC-05/UC-10).");
			// UC-16 step 6: land on the post page with aiAccepted set — the destination
			// previews there are recomputed for the new current revision.
			return "redirect:/w/" + slug + "/posts/" + accepted.basePostId() + "?aiAccepted=" + id;
		}
		catch (AiException | WorkspaceException ex) {
			redirect.addFlashAttribute("error", ex.getMessage());
			return "redirect:/w/" + slug + "/ai/suggestions/" + id;
		}
	}

	@PostMapping("/w/{slug}/ai/suggestions/{id}/reject")
	public String reject(@PathVariable String slug, @PathVariable Long id, RedirectAttributes redirect) {
		if (this.workspaces.findBySlug(slug).isEmpty()) {
			return "redirect:/";
		}
		try {
			this.suggestions.reject(slug, id);
			redirect.addFlashAttribute("notice", "Suggestion rejected — the draft is unchanged.");
			return "redirect:/w/" + slug + "/ai/suggestions/" + id;
		}
		catch (AiException | WorkspaceException ex) {
			redirect.addFlashAttribute("error", ex.getMessage());
			return "redirect:/w/" + slug + "/ai/suggestions/" + id;
		}
	}

	@PostMapping("/w/{slug}/ai/run")
	public String run(@PathVariable String slug, @RequestParam String action,
			@RequestParam(required = false) String language, @RequestParam String text,
			@RequestParam(required = false) Long basePostId, @RequestParam(required = false) Long baseVersion,
			Model model, RedirectAttributes redirect) {
		if (this.workspaces.findBySlug(slug).isEmpty()) {
			return "redirect:/";
		}
		try {
			AiDispatchOutcome outcome = this.ai.dispatch(slug, action, text, language, basePostId, baseVersion);
			model.addAttribute("workspace", this.workspaces.findBySlug(slug).orElseThrow());
			model.addAttribute("outcome", outcome);
			return "ai-result";
		}
		catch (AiException | WorkspaceException ex) {
			redirect.addFlashAttribute("error", ex.getMessage());
			return "redirect:/w/" + slug + "/ai";
		}
	}

}
