package com.patbaumgartner.socialcrossposter.web;

import java.util.Comparator;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.patbaumgartner.socialcrossposter.accounts.AccountDestination;
import com.patbaumgartner.socialcrossposter.accounts.ConnectionService;
import com.patbaumgartner.socialcrossposter.accounts.OauthService;
import com.patbaumgartner.socialcrossposter.platform.ExperimentalPlatforms;
import com.patbaumgartner.socialcrossposter.platform.PlatformRegistry;
import com.patbaumgartner.socialcrossposter.platform.ProbeException;
import com.patbaumgartner.socialcrossposter.workspace.Workspace;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceException;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceService;

/**
 * UC-02: workspace-scoped account management. Every route carries the explicit workspace
 * slug; unknown slugs or foreign connection/destination ids fail closed back to the
 * workspace page. Secrets are accepted on POST only and never rendered back (ADR-007).
 * UC-14: experimental targets (ADR-010) are listed with their permanent label only when
 * the opt-in flag is on, and a wired probe for an unproven experimental platform is never
 * offered in the connect form.
 */
@Controller
public class AccountController {

	private final WorkspaceService workspaces;

	private final ConnectionService connections;

	private final PlatformRegistry platforms;

	private final ExperimentalPlatforms experimentals;

	private final OauthService oauth;

	public AccountController(WorkspaceService workspaces, ConnectionService connections, PlatformRegistry platforms,
			ExperimentalPlatforms experimentals, OauthService oauth) {
		this.workspaces = workspaces;
		this.connections = connections;
		this.platforms = platforms;
		this.experimentals = experimentals;
		this.oauth = oauth;
	}

	@GetMapping("/w/{slug}/accounts")
	public String accounts(@PathVariable String slug, Model model) {
		return this.workspaces.findBySlug(slug).map((workspace) -> {
			model.addAttribute("workspace", workspace);
			model.addAttribute("connections", this.connections.listConnections(workspace.id()));
			model.addAttribute("destinations", this.connections.listDestinations(workspace.id()));
			model.addAttribute("platforms", this.platforms.all()
				.entrySet()
				.stream()
				// UC-14 / ADR-010: never offer an experimental platform whose
				// feasibility probe has not passed.
				.filter((e) -> !ExperimentalPlatforms.isExperimental(e.getKey())
						|| this.experimentals.availability(e.getKey()).available())
				.sorted(Comparator.comparing(Map.Entry::getKey))
				.map((e) -> Map.entry(e.getKey(), e.getValue().supportedModes().stream().sorted().toList()))
				.toList());
			// UC-02 third slice: only platforms with a wired OAuth flow get the OAuth
			// start form (ADR-006)
			model.addAttribute("oauthPlatforms",
					this.platforms.all()
						.entrySet()
						.stream()
						.filter((e) -> e.getValue().oauthSupported())
						.map(Map.Entry::getKey)
						.collect(Collectors.toSet()));
			model.addAttribute("experimentalEnabled", this.experimentals.enabled());
			model.addAttribute("experimentalLabel", ExperimentalPlatforms.LABEL);
			model.addAttribute("experimentalPlatforms", ExperimentalPlatforms.experimentalKeys());
			model.addAttribute("experimentalTargets",
					ExperimentalPlatforms.experimentalKeys()
						.stream()
						.map((key) -> this.experimentals.availability(key))
						.toList());
			return "accounts";
		}).orElse("redirect:/");
	}

	@PostMapping("/w/{slug}/accounts/connections")
	public String connect(@PathVariable String slug, @RequestParam String platform, @RequestParam String mode,
			@RequestParam(required = false) String label, @RequestParam String credential,
			RedirectAttributes redirect) {
		return withWorkspace(slug, (workspace) -> {
			try {
				ConnectionService.ConnectResult result = this.connections.connect(workspace.id(), workspace.slug(),
						platform, mode, label, credential);
				if (result.connection() == null) {
					redirect.addFlashAttribute("error", result.error());
					redirect.addFlashAttribute("platform", platform);
					redirect.addFlashAttribute("label", label);
					return "redirect:/w/" + slug + "/accounts";
				}
				redirect.addFlashAttribute("notice", (result.existing() ? "Already connected: " : "Connected ")
						+ result.connection().providerPrincipal());
			}
			catch (ProbeException ex) {
				redirect.addFlashAttribute("error", ex.getMessage());
				redirect.addFlashAttribute("platform", platform);
				redirect.addFlashAttribute("label", label);
			}
			return "redirect:/w/" + slug + "/accounts";
		});
	}

	/**
	 * Starts an OAuth authorization-code flow (UC-02 third slice): registers a client app
	 * on the chosen instance, persists a single-use workspace-bound grant and redirects
	 * the browser to the provider authorize URL. The workspace is taken from the route,
	 * never from the callback (tab-switch safe).
	 */
	@PostMapping("/w/{slug}/accounts/oauth/start")
	public String oauthStart(@PathVariable String slug, @RequestParam String platform, @RequestParam String host,
			RedirectAttributes redirect) {
		return withWorkspace(slug, (workspace) -> {
			try {
				OauthService.StartResult result = this.oauth.start(workspace.id(), workspace.slug(), platform, host);
				return "redirect:" + result.authorizeUrl();
			}
			catch (ProbeException | WorkspaceException ex) {
				redirect.addFlashAttribute("error", ex.getMessage());
				return "redirect:/w/" + slug + "/accounts";
			}
		});
	}

	/**
	 * OAuth provider callback (UC-02 third slice). The workspace is resolved from the
	 * grant row (state hash), never from a URL parameter; unknown/expired/replayed states
	 * fail closed with a sanitized error. Requires the owner login like every other route
	 * (ADR-005).
	 */
	@GetMapping("/oauth/callback")
	public String oauthCallback(@RequestParam String state, @RequestParam(required = false) String code,
			@RequestParam(required = false) String error, RedirectAttributes redirect) {
		try {
			OauthService.CompleteResult result = this.oauth.complete(state, code, error);
			if (result.error() != null) {
				redirect.addFlashAttribute("error", result.error());
			}
			else {
				redirect.addFlashAttribute("notice", result.notice());
			}
			return "redirect:/w/" + result.workspaceSlug() + "/accounts";
		}
		catch (ProbeException | WorkspaceException ex) {
			redirect.addFlashAttribute("error", ex.getMessage());
			return "redirect:/";
		}
	}

	@PostMapping("/w/{slug}/accounts/connections/{id}/rotate")
	public String rotate(@PathVariable String slug, @PathVariable Long id, @RequestParam String credential,
			RedirectAttributes redirect) {
		return withWorkspace(slug, (workspace) -> {
			try {
				this.connections.rotate(workspace.id(), workspace.slug(), id, credential);
				redirect.addFlashAttribute("notice", "Credentials rotated and verified.");
			}
			catch (ProbeException ex) {
				redirect.addFlashAttribute("error", ex.getMessage());
			}
			return "redirect:/w/" + slug + "/accounts";
		});
	}

	@PostMapping("/w/{slug}/accounts/connections/{id}/health")
	public String health(@PathVariable String slug, @PathVariable Long id, RedirectAttributes redirect) {
		return withWorkspace(slug, (workspace) -> {
			try {
				this.connections.checkHealth(workspace.id(), workspace.slug(), id);
				redirect.addFlashAttribute("notice", "Health re-checked.");
			}
			catch (ProbeException ex) {
				redirect.addFlashAttribute("error", ex.getMessage());
			}
			return "redirect:/w/" + slug + "/accounts";
		});
	}

	@PostMapping("/w/{slug}/accounts/connections/{id}/toggle")
	public String toggleConnection(@PathVariable String slug, @PathVariable Long id, @RequestParam boolean enabled,
			RedirectAttributes redirect) {
		return withWorkspace(slug, (workspace) -> {
			try {
				this.connections.setConnectionEnabled(workspace.id(), id, enabled);
			}
			catch (ProbeException ex) {
				redirect.addFlashAttribute("error", ex.getMessage());
			}
			return "redirect:/w/" + slug + "/accounts";
		});
	}

	@PostMapping("/w/{slug}/accounts/destinations")
	public String addDestination(@PathVariable String slug, @RequestParam Long connectionId, @RequestParam String kind,
			@RequestParam String providerAccountId, @RequestParam(required = false) String host,
			@RequestParam String label, RedirectAttributes redirect) {
		return withWorkspace(slug, (workspace) -> {
			try {
				AccountDestination destination = this.connections.addDestination(workspace.id(), connectionId, kind,
						providerAccountId, host, label);
				redirect.addFlashAttribute("notice",
						"Destination saved: " + destination.label() + " (" + destination.providerAccountId() + ")");
			}
			catch (ProbeException ex) {
				redirect.addFlashAttribute("error", ex.getMessage());
			}
			return "redirect:/w/" + slug + "/accounts";
		});
	}

	@PostMapping("/w/{slug}/accounts/destinations/{id}/toggle")
	public String toggleDestination(@PathVariable String slug, @PathVariable Long id, @RequestParam boolean enabled,
			RedirectAttributes redirect) {
		return withWorkspace(slug, (workspace) -> {
			try {
				this.connections.setDestinationEnabled(workspace.id(), id, enabled);
			}
			catch (ProbeException ex) {
				redirect.addFlashAttribute("error", ex.getMessage());
			}
			return "redirect:/w/" + slug + "/accounts";
		});
	}

	@PostMapping("/w/{slug}/accounts/destinations/{id}/delete")
	public String deleteDestination(@PathVariable String slug, @PathVariable Long id, RedirectAttributes redirect) {
		return withWorkspace(slug, (workspace) -> {
			try {
				this.connections.archiveDestination(workspace.id(), id);
				redirect.addFlashAttribute("notice", "Destination archived.");
			}
			catch (ProbeException ex) {
				redirect.addFlashAttribute("error", ex.getMessage());
			}
			return "redirect:/w/" + slug + "/accounts";
		});
	}

	private String withWorkspace(String slug, java.util.function.Function<Workspace, String> action) {
		return this.workspaces.findBySlug(slug).map(action).orElse("redirect:/");
	}

}
