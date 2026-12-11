# spec-002: Tabs ready to show again

| | |
|---|---|
| Status | in-progress |
| Promoted from | backlog-035 |
| Builds on | backlog-044 (one stream per terminal, refusals asked again) |
| Asked for by | Mase, 2026-12-11 ("every tab switch forces a long recovery"; 685: yes) |

## What

Going back to a tab shows it at once, or as near as the network allows, instead of fetching the
terminal's whole snapshot again. Each tab is kept at one of four levels, by how likely it is to be
shown next:

| Level | Stream | Local terminal | Drawn | Showing it again |
|---|---|---|---|---|
| **Active** | open | yes | yes | — |
| **Warm** | open, output taken in | yes | no | at once |
| **Parked** | dropped without ending; the server holds it for 60 s | yes | no | RESUME: only the bytes missed |
| **Off** | none | no; a tab that was shown keeps its last frame | no | a fresh snapshot, under the last frame faded |

## Why

`RexHost` keeps a terminal open only for the panes of the tab on screen. Every switch closes the
streams of the tab left (status 1000, which ends them on the server) and opens the new tab's from a
ticket, a data connection and a full snapshot.

A snapshot holds the whole scrollback and the images in it, and a terminal keeps about 64 MiB of
scrollback. In a scratch run, 200,000 colored lines made a 23.6 MB snapshot; over a unix socket a
switch to it took 130 ms, against 11–20 ms for a small terminal. Over the tailnet that is seconds.
Mase sees it from omamac on `zenkai-agents` / `zenkai-product-pi`: a Pi tab whose text is only
107 lines, so most of its snapshot is probably Pi's image previews (Kitty images, carried as
pixels). Not measured yet; Tono's debug log says "restored from a N-byte snapshot" for each open.

What the reference clients do:

- **Rex for Mac** ends the stream on every switch too. A Rex Beta feedback post, "Switching tabs on a
  remote host resends the whole tab every time" (active, 2026-10-27), asks it to park and resume, or
  keep neighbours open like iOS. The Mac does resume streams after a dropped connection
  (mac/0.1.0-preview.7) and holds the last screen under "Reconnecting…".
- **Rex for iOS** keeps "only the tab on screen and the tabs on either side of it" open
  (ios/0.1.0-1422), and shows a recently visited tab's last screen, faded, while it reconnects
  (ios/0.1.0-1687).

This spec goes further than both: iOS's neighbours, plus recent tabs, plus parking.

## Decided

### Which tab is at which level

One recency list of the tabs shown, across sessions and hosts, newest first. Each time the tab on
screen changes, the levels are worked out again:

1. **Active:** every pane of the tab on screen.
2. **Warm:** the three most recently shown tabs other than the active one, and the tabs either side
   of the active one in its session's tab order. That is 3 to 5 tabs.
   - A neighbour is warmed only once the active tab has been on screen for about half a second, so
     flicking through tabs with Next Tab doesn't fetch each one passed.
   - Neighbours are warmed whether or not they've been shown before (685).
3. **Parked:** the next six or so in the recency list, while within the server's 60 s.
4. **Off:** every other tab, and those never shown that aren't neighbours.

The counts are constants, not settings.

### Moving between levels

- A tab leaving warm or active is **parked**, never dropped.
- A parked tab that becomes active or warm is **resumed**.
- A parked tab whose 60 s run out goes **off**. One the server won't resume (close 1013 "data
  reconnect required", or a refused RESUME) goes off too, and is opened afresh if it is wanted.
- A tab that goes off keeps its last drawn frame, if it had one. Its local terminal is closed.
- A tab closed on the server leaves every level.
- When a data connection drops by itself (network, sleep), active and warm tabs resume; parked
  ones just go on waiting.

### Parking and resuming (the protocol)

From the server's `/llms.txt`, "Resuming a Data Connection":

- Closing with any status other than 1000, or a dropped connection, leaves the stream waiting for
  a resume for 60 s, with its output held.
- A RESUME is 25 bytes: `0x02`, the 16-byte reconnect token from the latest WELCOME, then the number
  of stream bytes used so far as a 64-bit integer. It needs no ticket and no control connection.
- The count must be exact: every stream byte the client used, the snapshot included, across every
  connection of the stream. Bytes read ahead and not used don't count. A wrong count ends the
  stream.
- Each WELCOME carries a new token; the nonce stays the same.

So `RexTerminalStream` keeps the token and counts bytes as `TerminalSession` uses them.
`TerminalSession` can park (close its connection with a status other than 1000, keep everything
else) and resume (new connection, RESUME, carry on feeding the same terminal).

### Warm terminals

- A warm terminal takes in output but is never drawn, and never claims its size (backlog-035).
- All terminals share one thread (`terminalDispatcher`; libghostty-vt isn't thread-safe). A warm
  terminal takes output in smaller amounts than the active one, so busy agents in warm tabs don't
  hold up scrolling on screen.

### Off, with the last frame

- Showing a tab that is off, but was shown before, draws its last frame faded, with "Restoring…",
  until the new snapshot has been restored. A tab never shown keeps today's "Restoring…".

## Found in phase 1

Against a scratch Rex server (2026-12-11, API 12), with a throwaway JVM check driving
`RexTerminalStream` and `RexHost`:

- **A HELLO for a block whose stream is parked is welcomed**, and ends the parked stream: a RESUME
  with the old token is then refused with reason 3. Reason 2 comes only while a connection to the
  stream is still open. A RESUME while the old connection is still open is welcomed, and replaces it.
- **Parking closes with 1001 "parked".** The server logs "data connection lost, waiting for resume".
- **The count must be every byte the server sent**, not only those used: a RESUME counting fewer
  (196,608 of a 12.5 MB snapshot; 0 after a few chunks had arrived; part of live output) is
  refused with reason 3, and one more is refused with reason 5. The server's notes say bytes read
  ahead and not used needn't be counted; it doesn't behave that way. Worth raising with Rex.
  - So a park reads the connection to its end after closing it, and counts what comes. The server
    finished sending a 12.5 MB snapshot it had queued before closing, and a RESUME counting all of
    it was welcomed.
  - Output on its way as the connection closes can still be lost: a browser drops messages that
    arrive after `close()`, and Ktor dropped a frame in about one run in ten in a probe. Such a
    terminal is restored afresh when next shown (the stand-in tests cover it). A terminal printing
    every 50 ms was parked and resumed five times out of five on the scratch server.
- **Detaching from a session ends its streams**, parked ones included (a RESUME after
  `session.detach`, even after attaching again, is refused with reason 3). Tono detaches from the
  session it leaves, so parking works within the selected session only: the terminals of a session
  left are closed, as before. Keeping recent sessions attached would change who owns their blocks
  (a detach passes them on), and is left for later.
- **Measured** on the scratch server over a unix socket: a terminal with 200,000 colored lines
  (a 12.5 MB snapshot) took 136 ms to open from its snapshot, and 9 ms to resume. After 65 s away
  it was restored afresh.

## Not decided

- Whether five warm terminals are too many for one thread. Phase 3 measures it, and parks the
  third most recent tab instead if the tab on screen drops frames.

## Phases

1. **Parking and resuming** (done, 2026-12-11). `RexTerminalStream`: reconnect token, byte count, RESUME. `TerminalSession`:
   park and resume, and resume after a drop. `RexHost`: the tab left is parked instead of closed,
   and resumed when shown again within 60 s; a recency list; the parked cap. This also mends
   dropped data connections, which today always start afresh (backlog-044, "No RESUME").
2. **The last frame, faded.** A tab that is off but was shown keeps its last frame and shows it
   faded while its snapshot comes.
3. **Warm tabs.** The recency list and neighbours decide which terminals stay open; warm terminals
   take output without drawing; the half-second wait before warming neighbours.

Each phase leaves both apps working and adds a line under Unreleased in `CHANGELOG.md`.

## How it is checked

- **Stand-in server tests** (`rex/test@jvm`, Ktor with real sockets, as `TerminalStreamsTest`),
  extended to RESUME: a parked stream resumes with the bytes missed and no snapshot; the count is
  exact across several parks; a resume after 60 s or one refused falls back to a fresh snapshot;
  quick switches never leave a stream open or parked twice; a closed tab leaves every level.
- **The level rules** as plain unit tests: recency list, neighbours, caps, the half-second wait.
- **A scratch Rex server** (`rex server run --listen unix:///tmp/<you>/rex.sock`, sessions `kt-*`):
  a long terminal, switched away and back within 60 s, resumes; after 60 s it restores afresh.
- **ScrollTelemetry** (phase 3): scrolling the tab on screen while four or five warm terminals
  stream output.
- **Seen:** the faded last frame in an offscreen render test, and in the desktop app on a nested
  display. The web app is built and run against the scratch server.
- **Over the network:** Mase, from omamac, on a real remote tab. Agents don't connect to his
  servers.
