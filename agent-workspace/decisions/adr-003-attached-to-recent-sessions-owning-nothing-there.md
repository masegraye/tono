# adr-003: Tono stays attached to recent sessions, and owns nothing in those it has left

| | |
|---|---|
| Status | accepted |
| Date | 2026-12-11 |
| Decided by | Mase |
| Supersedes | adr-002 |
| Informed by | spec-002; Mase's debug log from omamac, 2026-12-11 |

## Context

adr-002 kept Tono attached only to the session on screen, and Tono detached from a session as soon as another was
shown. Detaching ends a session's streams on the server ("data provider canceled"), so a tab of another session
was always restored afresh. In Mase's log, going from `zenkai-agents` to `sigil-agents` on the same host and back
refetched a 42 MB tab, which took 45 s over the tailnet. Keeping recent tabs warm only ever worked within one
session.

adr-002 gave as its reason that an attached client keeps the blocks it owns, which would cause contention with
other devices. That is true of owning, not of being attached: `session.disown_block` gives up every block a client
owns in a session, and takes it out of the line for them, without detaching. On a scratch server, a stream went on
after `session.disown_block` and an attach to another session, and ended only on `session.detach`.

adr-002 was recorded as decided by Mase. It wasn't: it was an agent's proposal, written down as his call after he
said he didn't want to own sessions he isn't using. This one is his.

## Decision

1. **Leaving a session disowns it instead of detaching from it.** Tono gives up its terminals there and leaves the
   line for them, as detaching did, so other devices keep them. It stays attached.
2. **Tono stays attached to the three sessions most recently shown on each host** (`TabKeeping.attachedSessions`).
   Showing a fourth detaches from the least recent.
3. **Tabs are kept warm or parked across those sessions**, from one recency list, as tabs in one session were.
4. Coming back to a session claims the terminals of the tab on screen, as before.

## Consequences

- Going back to a recent session is as quick as going back to a recent tab.
- Other clients see Tono as still in up to three sessions per host, owning nothing in those not on screen.
- A session past the three kept is restored afresh when it is shown again, under its tabs' last frames.
