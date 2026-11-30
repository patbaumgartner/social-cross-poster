package com.patbaumgartner.socialcrossposter.ai;

import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.patbaumgartner.socialcrossposter.accounts.SecretCipher;
import com.patbaumgartner.socialcrossposter.workspace.Workspace;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceException;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceRepository;
import com.patbaumgartner.socialcrossposter.workspace.WorkspaceService;

/**
 * UC-16 first slice (configuration; UC-15 step 2 deviation "AI
 * settings/budget/credentials", ADR-014 + ADR-016): stores the per-workspace AI
 * configuration on the {@code workspace} row (Flyway V20) — opt-in flag, model id,
 * processing region, spending cap in whole cents and the provider API key sealed with the
 * ADR-007 cipher (AAD {@code <slug>:ai:api-key}).
 *
 * <p>
 * Fail-closed rules: an unknown/blank slug persists nothing; an <em>archived</em>
 * workspace cannot change AI settings (UC-15 step 6 guard,
 * {@link WorkspaceService#assertActive}); enabling requires model + region + spending cap
 * + a key (stored or newly entered) — AI stays disabled until all are configured and
 * nothing is inferred from the owner's location or subscription (ADR-016). A blank
 * API-key field keeps the stored key; the key itself is never returned, logged or
 * exported (the content export redacts the {@code ai_secret_*} columns by name).
 *
 * <p>
 * No provider calls happen here — dispatch, suggestions and acceptance into a new
 * revision are later UC-16 slices.
 */
@Service
public class AiSettingsService {

	/** AAD purpose segment binding the sealed AI key to its workspace (ADR-007). */
	public static final String SECRET_PURPOSE = "ai:api-key";

	private static final Pattern MODEL = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,119}$");

	private static final Pattern REGION = Pattern.compile("^[a-z0-9][a-z0-9-]{0,59}$");

	private static final int MIN_BUDGET_CENTS = 1;

	private static final int MAX_BUDGET_CENTS = 100_000_000;

	private static final int MIN_KEY_LENGTH = 8;

	private static final int MAX_KEY_LENGTH = 4096;

	private final WorkspaceRepository workspaces;

	private final SecretCipher secrets;

	public AiSettingsService(WorkspaceRepository workspaces, SecretCipher secrets) {
		this.workspaces = workspaces;
		this.secrets = secrets;
	}

	/**
	 * Whether the workspace has AI assistance fully configured and enabled (ADR-016): the
	 * opt-in plus model, processing region, spending cap and a sealed key must all be
	 * set.
	 */
	public static boolean isEnabled(Workspace workspace) {
		return workspace != null && workspace.aiEnabled() && workspace.aiModel() != null && workspace.aiRegion() != null
				&& workspace.aiBudgetCents() != null && workspace.aiSecretCipher() != null;
	}

	/**
	 * Saves the AI configuration of one workspace. Every other field of the existing row
	 * (slug, label, profile, event anchors, notification default, archive state) is
	 * preserved; the slug is immutable. Fails closed (persists nothing) on an unknown or
	 * blank slug, on an archived workspace, on invalid model/region/budget and when
	 * enabling without all required pieces.
	 * @param budgetCents whole cents of the billing currency; blank stores NULL
	 * @param apiKey blank keeps the stored sealed key; otherwise the new key is sealed
	 * and replaces it
	 * @throws AiException with a sanitized, user-presentable message
	 * @throws WorkspaceException from the archive guard (archived workspace)
	 */
	public Workspace update(String slug, boolean enabled, String model, String region, String budgetCents,
			String apiKey) {
		String normalizedSlug = slug == null ? "" : slug.trim();
		Workspace existing = this.workspaces.findBySlug(normalizedSlug)
			.orElseThrow(() -> new AiException("Unknown workspace."));
		// UC-15 step 6: an archived workspace blocks AI work, including configuration
		// changes.
		WorkspaceService.assertActive(existing);

		String validatedModel = validateModel(model);
		String validatedRegion = validateRegion(region);
		Integer validatedBudget = validateBudget(budgetCents);
		String keyCipher = existing.aiSecretCipher();
		String keyNonce = existing.aiSecretNonce();
		String keyId = existing.aiSecretKeyId();
		if (StringUtils.hasText(apiKey)) {
			String key = apiKey.trim();
			if (key.length() < MIN_KEY_LENGTH || key.length() > MAX_KEY_LENGTH) {
				throw new AiException(
						"API key must be " + MIN_KEY_LENGTH + "-" + MAX_KEY_LENGTH + " characters; nothing was saved.");
			}
			var sealed = this.secrets.seal(SecretCipher.associatedData(normalizedSlug, "ai", SECRET_PURPOSE), key);
			keyCipher = sealed.ciphertext();
			keyNonce = sealed.nonce();
			keyId = sealed.keyId();
		}
		if (enabled && (validatedModel == null || validatedRegion == null || validatedBudget == null
				|| keyCipher == null)) {
			throw new AiException(
					"AI stays disabled until opt-in, model, processing region, spending cap and API key are all configured (ADR-016); nothing was saved.");
		}
		return this.workspaces
			.save(new Workspace(existing.id(), existing.slug(), existing.label(), existing.color(), existing.timezone(),
					existing.createdAt(), existing.languages(), existing.brandVoice(), existing.eventFacts(),
					existing.eventLinks(), existing.notifySnippets(), existing.archived(), existing.archivedAt(),
					enabled, validatedModel, validatedRegion, validatedBudget, keyCipher, keyNonce, keyId));
	}

	private static String validateModel(String model) {
		if (!StringUtils.hasText(model)) {
			return null;
		}
		String normalized = model.trim();
		if (!MODEL.matcher(normalized).matches()) {
			throw new AiException("Model must be 1-120 characters of letters, digits, '.', '_', ':' or '-'.");
		}
		return normalized;
	}

	private static String validateRegion(String region) {
		if (!StringUtils.hasText(region)) {
			return null;
		}
		String normalized = region.trim();
		if (!REGION.matcher(normalized).matches()) {
			throw new AiException(
					"Processing region must be a lowercase slug like 'eu-central' matching the provider's data-residency setting.");
		}
		return normalized;
	}

	private static Integer validateBudget(String budgetCents) {
		if (!StringUtils.hasText(budgetCents)) {
			return null;
		}
		String normalized = budgetCents.trim();
		final long value;
		try {
			value = Long.parseLong(normalized);
		}
		catch (NumberFormatException ex) {
			throw new AiException("Spending cap must be a whole number of cents; nothing was saved.");
		}
		if (value < MIN_BUDGET_CENTS || value > MAX_BUDGET_CENTS || value > Integer.MAX_VALUE) {
			throw new AiException("Spending cap must be between " + MIN_BUDGET_CENTS + " and " + MAX_BUDGET_CENTS
					+ " cents; nothing was saved.");
		}
		return (int) value;
	}

}
