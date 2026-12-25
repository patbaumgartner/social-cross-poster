# Pull request

## Summary

<!-- What does this PR change and why? Link the issue if one exists. -->

## Type of change

- [ ] Documentation fix (typo, broken link, unclear wording)
- [ ] Documentation addition (new arc42 section, integration-catalog entry)
- [ ] Architecture change (describe the decision and its scope)
- [ ] Repository tooling (CI, hooks, templates)
- [ ] Code (the P0–P2 feature set is implemented and tested; later platforms follow the plan)

## Affected documents

<!-- List files, e.g. docs/arc42/06-runtime-view.md, docs/platforms/README.md -->

## Consistency checks

- [ ] `python3 scripts/check-docs.py` passes (links, anchors)
- [ ] `npx markdownlint-cli2 "**/*.md"` passes
- [ ] `./mvnw clean verify` passes (Java build, formatting, tests)
- [ ] Related arc42 sections / integration catalog were updated where behavior changed
- [ ] Implemented-behavior claims match reality (as of 2026-12-25: the full P0–P2 feature set is implemented; P3/P4 remain planned)

## License

By submitting this PR you agree that your contribution is licensed under the
[Apache-2.0 License](../LICENSE).
