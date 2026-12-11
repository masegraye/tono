# investigations

Audits and analyses of what exists: what another client does that Tono doesn't, what a part of the code really does, what would be needed for something. Grounded in evidence (files and lines, documents, things that were run), and changing no code.

Naming: `inv-<nnn>-<slug>.md`

An investigation records findings and may recommend, but it is not a work order. What should be acted on becomes a backlog entry or a spec that refers back to it ("informed by inv-001").

| # | Document | Status |
|---|----------|--------|
| 001 | [inv-001-rex-rune-feature-audit.md](inv-001-rex-rune-feature-audit.md): what Rex Rune does that Tono doesn't, and what in it is worth building. Its findings are the backlog's first entries | in-review |
| 002 | [inv-002-ios-app-and-testflight.md](inv-002-ios-app-and-testflight.md): what it takes to build Tono for iOS and ship it through TestFlight | done |
| 003 | [inv-003-where-tono-keeps-its-files.md](inv-003-where-tono-keeps-its-files.md): where Tono should keep its settings and state on each platform, what the Kotlin libraries offer, and how to move from `~/.config/kotlin-test/` | accepted (adr-001) |
| 004 | [inv-004-rex-and-docker-sandboxes.md](inv-004-rex-and-docker-sandboxes.md): how Rex and Tono can work with Docker Sandboxes (`sbx`), local and cloud: panes running `sbx exec`, a Rex server in each sandbox over `ssh://<name>.sbx`, the host list, the trust that comes with it, a recommendation from a threat model, and running Pi agents, pi-intercom and rex-subagents in sandboxes | in-review |
