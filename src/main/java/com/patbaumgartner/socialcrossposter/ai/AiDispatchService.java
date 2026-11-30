package com.patbaumgartner.socialcrossposter.ai;

import java.time.OffsetDateTime;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.patbaumgartner.socialcrossposter.accounts.SecretCipher;
import com.patbaumgartner.socialcrossposter.content.PostRepository;
import com.patbaumgartner.socialcrossposter.workspace.Workspace;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceRepository;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceService;

/**
 * UC-16 second slice (ADR-014 editing contract steps 1–3, ADR-016 budget policy): the
 * server-side dispatch core. Fail-closed guards, in order: unknown/blank slug; archived
 * workspace (UC-15 step 6 guard); AI not fully configured/enabled
 * ({@link AiSettingsService#isEnabled}); deployment-pinned region mismatch; unknown
 * action; blank or over-long selected text ({@link #MAX_INPUT_CHARS}); invalid language
 * tag; unknown/foreign base post; one open request per workspace (concurrency bound);
 * spending-cap exhaustion (reserved + settled + estimate must fit into
 * {@code ai_budget_cents}).
 *
 * <p>
 * On success the flow is: reserve the estimated maximum cost on a new V21
 * {@code ai_request} row (RESERVED → DISPATCHED), open the sealed workspace key (ADR-007
 * AAD {@code <slug>:ai:api-key}) only for the provider call, dispatch through the
 * {@link AiProvider} port, then reconcile: COMPLETED with the reported token usage
 * (conservatively against the reservation when usage is unreported), FAILED with actual 0
 * on a clear 4xx rejection, UNKNOWN (reservation kept) on timeout/5xx/unknown. The
 * original draft is never touched — acceptance into a new revision is a later slice, and
 * AI has no publishing authority (ADR-014 step 5).
 */
@Service
public class AiDispatchService {

	/** Bound on the selected content sent outside (ADR-014: bound input size). */
	public static final int MAX_INPUT_CHARS = 20_000;

	/** At most one open AI request per workspace (ADR-014: bound concurrency). */
	public static final int MAX_OPEN_PER_WORKSPACE = 1;

	private static final Pattern LANGUAGE_TAG = Pattern.compile("^[a-z]{2,3}(-[A-Za-z0-9]{1,8})*$");

	private final WorkspaceRepository workspaces;

	private final AiRequestRepository aiRequests;

	private final PostRepository posts;

	private final SecretCipher secrets;

	private final AiProvider provider;

	private final AiPricing pricing;

	private final AiProperties properties;

	private final AiSuggestionService suggestions;

	public AiDispatchService(WorkspaceRepository workspaces, AiRequestRepository aiRequests, PostRepository posts,
			SecretCipher secrets, AiProvider provider, AiPricing pricing, AiProperties properties,
			AiSuggestionService suggestions) {
		this.workspaces = workspaces;
		this.aiRequests = aiRequests;
		this.posts = posts;
		this.secrets = secrets;
		this.provider = provider;
		this.pricing = pricing;
		this.properties = properties;
		this.suggestions = suggestions;
	}

	/**
	 * Reserves budget, dispatches one bounded request and reconciles the outcome.
	 * @param basePostId optional draft the request is computed against (must belong to
	 * the workspace); {@code baseVersion} is stored for the later stale-base check
	 * @throws AiException with a sanitized, user-presentable message; the draft is
	 * unchanged on every failure
	 */
	public AiDispatchOutcome dispatch(String slug, String actionParam, String text, String language, Long basePostId,
			Long baseVersion) {
		String normalizedSlug = slug == null ? "" : slug.trim();
		Workspace workspace = this.workspaces.findBySlug(normalizedSlug)
			.orElseThrow(() -> new AiException("Unknown workspace."));
		// UC-15 step 6: an archived workspace blocks AI work, including dispatch.
		WorkspaceService.assertActive(workspace);
		if (!AiSettingsService.isEnabled(workspace)) {
			throw new AiException(
					"AI assistance is not enabled for this workspace — configure opt-in, model, processing region, spending cap and API key in the settings first (ADR-016).");
		}
		AiAction action = AiAction.fromString(actionParam);
		String selected = validateText(text);
		String lang = validateLanguage(language, workspace);
		if (StringUtils.hasText(this.properties.region()) && !this.properties.region().equals(workspace.aiRegion())) {
			throw new AiException("The deployment pins processing region '" + this.properties.region()
					+ "' but this workspace is configured for '" + workspace.aiRegion()
					+ "' — fix the workspace AI settings (ADR-016).");
		}
		Long postId = null;
		if (basePostId != null) {
			// fail closed on a base post of another workspace (ADR-013)
			postId = this.posts.findByIdAndWorkspaceId(basePostId, workspace.id())
				.map(post -> post.id())
				.orElseThrow(() -> new AiException("Unknown post in this workspace."));
		}
		if (this.aiRequests.countOpen(workspace.id()) >= MAX_OPEN_PER_WORKSPACE) {
			throw new AiException("An AI request is already running for this workspace — wait for it to finish.");
		}
		int estimate = this.pricing.estimateCents(selected.length(), this.properties.maxOutputTokens());
		long used = this.aiRequests.sumReservedOpen(workspace.id()) + this.aiRequests.sumActualSettled(workspace.id());
		if (used + estimate > workspace.aiBudgetCents()) {
			throw new AiException("Spending cap reached: this request would need about " + estimate + " cents but only "
					+ Math.max(0, workspace.aiBudgetCents() - used)
					+ " cents of the cap remain (estimates are not provider billing).");
		}

		AiRequest reserved = this.aiRequests.save(
				new AiRequest(null, workspace.id(), action.name(), postId, baseVersion, action.promptTemplateVersion(),
						workspace.aiModel(), "RESERVED", estimate, null, OffsetDateTime.now(), null));
		this.aiRequests.save(new AiRequest(reserved.id(), reserved.workspaceId(), reserved.action(),
				reserved.basePostId(), reserved.baseVersion(), reserved.promptTemplateVersion(), reserved.model(),
				"DISPATCHED", estimate, null, reserved.createdAt(), null));
		String apiKey = this.secrets.open(
				SecretCipher.associatedData(normalizedSlug, "ai", AiSettingsService.SECRET_PURPOSE),
				new SecretCipher.SealedSecret(workspace.aiSecretCipher(), workspace.aiSecretNonce(),
						workspace.aiSecretKeyId()));
		AiCall call = new AiCall(action, lang, selected, workspace.brandVoice(), workspace.eventFacts());
		try {
			AiProvider.AiProviderResult result = this.provider.dispatch(this.properties.endpoint(), apiKey,
					workspace.aiModel(), call);
			int actual = result.inputTokens() < 0 ? estimate
					: this.pricing.actualCents(result.inputTokens(), result.outputTokens());
			AiRequest done = this.aiRequests.save(new AiRequest(reserved.id(), reserved.workspaceId(),
					reserved.action(), reserved.basePostId(), reserved.baseVersion(), reserved.promptTemplateVersion(),
					reserved.model(), "COMPLETED", estimate, actual, reserved.createdAt(), OffsetDateTime.now()));
			// UC-16 third slice: persist the suggestion (PENDING, TTL) for the
			// diff/accept flow
			AiSuggestion stored = this.suggestions.store(workspace, done.id(),
					new AiDispatchOutcome(done.id(), action, workspace.aiModel(), action.promptTemplateVersion(),
							result.text(), estimate, actual, done.createdAt(), postId, baseVersion, null));
			return new AiDispatchOutcome(done.id(), action, workspace.aiModel(), action.promptTemplateVersion(),
					result.text(), estimate, actual, done.createdAt(), postId, baseVersion, stored.id());
		}
		catch (AiProviderException ex) {
			boolean rejected = ex.kind() == AiProviderException.Kind.REJECTED;
			this.aiRequests.save(new AiRequest(reserved.id(), reserved.workspaceId(), reserved.action(),
					reserved.basePostId(), reserved.baseVersion(), reserved.promptTemplateVersion(), reserved.model(),
					rejected ? "FAILED" : "UNKNOWN", estimate, rejected ? 0 : null, reserved.createdAt(),
					OffsetDateTime.now()));
			throw new AiException("The AI request did not complete: " + ex.getMessage()
					+ ". The draft is unchanged and manual editing/publishing remain available.");
		}
	}

	private static String validateText(String text) {
		if (!StringUtils.hasText(text)) {
			throw new AiException("Select the text to send first.");
		}
		String selected = text.strip();
		if (selected.length() > MAX_INPUT_CHARS) {
			throw new AiException("The selected text is too long (" + selected.length() + " chars, max "
					+ MAX_INPUT_CHARS + "); nothing was sent.");
		}
		return selected;
	}

	private static String validateLanguage(String language, Workspace workspace) {
		String candidate = StringUtils.hasText(language) ? language.trim() : defaultLanguage(workspace);
		if (!LANGUAGE_TAG.matcher(candidate).matches()) {
			throw new AiException("Language must be a BCP-47-ish tag like 'de' or 'en-US'.");
		}
		return candidate;
	}

	private static String defaultLanguage(Workspace workspace) {
		if (StringUtils.hasText(workspace.languages())) {
			return workspace.languages().split(",")[0].trim();
		}
		return "en";
	}

}
