# adr-002: Tono is attached only to the session on screen

| | |
|---|---|
| Status | superseded by [adr-003](adr-003-attached-to-recent-sessions-owning-nothing-there.md) |
| Date | 2026-12-11 |
| Decided by | not Mase, as first recorded: an agent's proposal (see adr-003) |
| Informed by | spec-002 (tabs ready to show again), its "Found in phase 1" |

## Context

spec-002 keeps tabs ready to show again: warm tabs keep their streams open, parked ones leave them waiting on
the server. A scratch Rex server showed that detaching from a session ends its streams, parked ones included.
Tono detaches from the session it leaves, so only the selected session's tabs can be kept warm or parked.

Staying attached to recently shown sessions would let their tabs be kept too. But an attached client takes part
in a session: the blocks it owns stay its own (a detach passes them on to the next client in line), and it is
one more client with a claim to a terminal's size. With Tono open on several devices and only one in use, the
devices not in use would go on holding terminals in sessions nobody is looking at through them.

## Decision

**Tono stays attached only to the session on screen.** Going to another session detaches from the one left, as
it always has, and that session's tabs are let go, keeping only their last frames to show faded when it is shown
again. Warm and parked tabs are kept within the session on screen only.

Within that session, keeping a tab warm or parked never claims its terminals: Tono claims only the terminals of
the tab on screen, when its window comes to the front, when you type, or when the pointer is over one.

## Consequences

- Going back to another session restores its tabs from snapshots, under their last frames, rather than at once.
- A later change that keeps more ready across sessions must find another way than staying attached, or reopen
  this decision.
