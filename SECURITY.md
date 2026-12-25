# Security policy

## Reporting a vulnerability

Please **do not** open a public issue for security vulnerabilities.

Report suspected vulnerabilities privately to `contact@patbaumgartner.com`
with a description of the issue, the affected component, and reproduction
steps if available. You will receive an acknowledgement within 72 hours.

If the report is confirmed, a fix will be developed and released, the reporter
will be credited (unless they prefer otherwise), and a GitHub Security Advisory
will be published for the affected versions.

## Scope

This repository contains the implementation plus its documentation. The
application handles the owner password hash, AES-256-GCM-sealed provider
secrets, and workspace-local contact and draft data (photos stored as `data:`
URIs only, never fetched from external URLs; private notes never sent to
providers or AI by default). No deployment image is published yet.

Security-relevant behavior is specified in:

- the [arc42 cross-cutting concepts](docs/arc42/08-cross-cutting-concepts.md)
  (SSRF, logging, redaction, secret handling)
- the [operations and recovery guide](docs/operations/README.md)

This policy covers the application, its Compose deployment, and its CI/CD
pipelines. The reference deployment (Synology DS918+, Docker Engine 24.0.2,
Compose 2.20.1, Traefik) is described in the operations guide; host hardening
of the NAS itself is the operator's responsibility.

## Supported versions

| Version | Supported |
|---|---|
| Current `main` | ✅ |
| Any released application version | See GitHub releases / security advisories |

No application release is published yet, so only the current `main` baseline is
maintained; released application versions will be listed here once published.

## Security-relevant configuration

The following must never be committed or logged (see arc42 §8):

- Provider OAuth tokens, bot tokens, pasted API credentials
- AI provider API keys, SMTP passwords, webhook secrets
- Encryption/signing keys and the owner password hash
- Signed temporary media-grant URLs and provider response bodies

If you believe a secret was committed to this repository, rotate it immediately
at the provider, then contact the maintainer privately as above.
