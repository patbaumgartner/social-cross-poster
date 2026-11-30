package com.patbaumgartner.socialcrossposter.ai;

/**
 * UC-16 provider failure (ADR-014): sanitized, user-presentable message that never
 * carries the API key, request/response bodies or raw provider error details. The
 * {@link Kind} decides the {@code ai_request} reconciliation: a clear 4xx rejection is
 * FAILED with zero actual cost; timeouts/5xx/unparseable responses are UNKNOWN and keep
 * the conservative reservation consumed.
 */
public class AiProviderException extends RuntimeException {

	public enum Kind {

		/** Provider clearly rejected the request (HTTP 4xx): no charge assumed. */
		REJECTED,

		/** Outcome unknown (timeout, 5xx, transport, unparseable): reservation kept. */
		UNKNOWN

	}

	private final Kind kind;

	public AiProviderException(Kind kind, String message) {
		super(message);
		this.kind = kind;
	}

	public Kind kind() {
		return this.kind;
	}

}
