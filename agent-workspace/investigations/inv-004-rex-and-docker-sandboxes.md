# inv-004: Rex and Docker Sandboxes (`sbx`)

| | |
|---|---|
| Status | in-review |
| Date | 2026-11-30 |
| Question | Can Rex (and so Tono) work with Docker Sandboxes, local first and cloud second, through Rex's own extension points (hosts, Lua, hooks, kits) rather than a Tono-only integration? |
| Changes code | No |

## Summary

**Yes, and the native route already exists.** Each local sandbox is an SSH host, `<name>.sbx`, through a `ProxyCommand` that `sbx setup ssh` writes. Rex's own `ssh://` transport works against that SSH endpoint without changes. Rex finds or starts a Rex server on the far side and talks to it through `rex __internal dial-stdio`. People in the Rex Beta Discord already run "one Rex server per sandbox" this way (see [Community reports](#community-reports)).

What it takes, by shape (detail in [Integration shapes](#integration-shapes)):

| Shape | Works in Rex for Mac / CLI today | Works in Tono today | What it needs |
|---|---|---|---|
| A. Rex outside, `sbx exec` / `sbx run` in panes | Yes | **Yes** | Lua actions and resume rules only |
| B. Rex server inside each sandbox, reached as `ssh://<name>.sbx` | Yes | No: `RexEndpoint.parse` refuses `ssh://` (backlog-024) | Rex in the sandbox (kit), sandbox kept running, an environment workaround |
| B′. Rex server inside, reached as a loopback HTTP port | Yes | Yes (`http://127.0.0.1:<port>`) | `--allow-anonymous` on the sandbox's loopback; any local process can connect |
| C. Host list kept in step with `sbx ls` | CLI yes; Mac app ignores declared hosts (accepted bug) | Yes, Tono reads `hosts.list` | `rex.host` + `rex.exec` in `init.lua`, or `hosts.put` from an action |

For Tono, the general fix is **ssh:// hosts (backlog-024), in dial-stdio mode**. It isn't sbx-specific: it is the same protocol the `rex` CLI uses, and it matters most for sandboxes, because sbx's SSH server refuses the Unix-socket forward that backlog-024 planned to use.

**Trust is the main design point.** Once the Rex server lives inside the sandbox, the agent controls that server, including its `init.lua`, its key bindings and its actions. A client connected to it must treat it as untrusted (see [Security](#security)). Tono's current behaviour happens to be safe; it should become a rule.

For quickly running throwaway sandboxed environments, shape A is the recommendation ([Recommendation](#recommendation-from-a-threat-model)). For Pi agents, pi-intercom and the rex-subagents skill, the recommendation is a whole agent team in one sandbox per effort, plus a filtered relay for the few messages that must cross to the host. The relay can be carried over `sbx exec -i`, or authenticated by sbx's secret injection ([Pi, pi-intercom and rex-subagents](#pi-pi-intercom-and-rex-subagents)).

Nothing here was run against a real sandbox: Docker sbx isn't installed on this machine. The sbx findings come from the docs and from reading the v0.55.0 binary, not from running it. [To verify hands-on](#to-verify-hands-on) lists what a real test should confirm.

## Sources

- Docker docs, `github.com/docker/docs` at HEAD (2026-11-30): `content/manuals/ai/sandboxes/**`, `content/manuals/ai/sandboxes-api/**`, and the CLI reference in `data/sbx_cli/*.yaml`. sbx v0.55.0 was released the same day.
- The sbx v0.55.0 Linux amd64 release (`DockerSandboxes-linux-amd64.tar.gz` from `docker/sbx-releases`), unpacked in `/tmp/sbxinv` and never installed or run. The binary is stripped Go 1.27.4 (`go version -m`, `rea inspect-go-binary`), and the CLI and daemon (`sandboxd`) are one binary. Function names and messages were read from its strings.
- Rex docs (`llms-full.txt`), the Rex changelog, and the Rex Beta Discord, through the superlogical MCP.
- The local `rex` (`0.0.1794270332-g4ba7cc`), its `--help`, and a fake `ssh` on `PATH` that logged what Rex runs. It connected to nothing.
- pplx web search, for third-party write-ups of sbx's SSH.
- Tono: `rex/src/RexEndpoint.kt`, `rex/src/RexClient.kt`, `rex/src/RexHost.kt`, `server/src/TonoRelay.kt`.

Note: `~/.sbx/bin/sbx` on this machine is Mase's own unrelated project (`masegraye/sbx`, Nov 2025), not Docker's.

## What sbx gives us to work with

### Local sandboxes

- **One microVM per sandbox**, with its own Docker daemon. A workspace is mounted at **the same absolute path as on the host** (or not mounted, or a private clone with `--clone`). Everything else persists until `sbx rm`. (`architecture.md`)
- **Lifecycle.** A sandbox stops by itself shortly after its last session disconnects, unless it was started detached (`sbx run -d`, which is permanent for that sandbox) or a kit declares `long-running@1`. Connecting (`sbx exec`, `sbx run`, SSH, `sbx port publish`) starts a stopped one. (`usage.md` §Keep a sandbox running; `capabilities.md`.) The binary has `auto-stopped runtime after last session disconnected`, `session disconnected, deferring auto-stop` and `session disconnected (detached; not auto-stopping)`.
- **`sbx exec [-it] [-e K=V] [-w DIR] SANDBOX CMD…`** runs in the foreground; `--detach` isn't supported. **`sbx ls --json`** lists sandboxes for scripts.
- **SSH: `sbx setup ssh`** adds a managed block to `~/.ssh/config`:
  ```
  Match originalhost "*.sbx,!*'*"
      User _default_user_
      ProxyCommand "sbx" ssh proxy '%n'
      IdentityAgent none / IdentityFile /dev/null / IdentitiesOnly yes
      ControlMaster no / ControlPath none
      KnownHostsCommand "sbx" ssh known-hosts %H / StrictHostKeyChecking yes
  ```
  SSH ends at the daemon; no sshd runs in the sandbox. Authentication is the Docker login, with no key. The client's environment isn't forwarded, but the sandbox's own injected environment is given to every SSH session. (`integrations/_index.md`)
- **What the daemon's SSH server accepts**, read from the binary:
  - `only session and direct-tcpip channels are supported`: **no `direct-streamlocal@openssh.com`**, so `ssh -L local:/remote.sock` is refused.
  - `ssh: direct-tcpip rejected: non-loopback target`: `-L` works only to the sandbox's loopback.
  - `exec` requests work (`ssh: exec failed`, `malformed exit-status request`), run through the sandbox user's **login shell** (`SSH needs a shell`, `login shell env was empty`).
  - Also: pty and window-change, `tcpip-forward` (`-R`, with a limit), sftp through an injected helper (`sshhelper.Binary`, `ssh: helper injected`), and SSH-agent forwarding.
  - `ssh: sandbox start/hold failed`: an SSH session **starts and holds** the sandbox.
- **Kits** (`customize/kits-v2.md`, `customize/author/*`) are the customisation point:
  - a *mixin* adds files from an image, such as a binary in `/usr/local/bin`;
  - `setup.install` runs as root when the sandbox is created;
  - `setup.startup` / `lifecycle@1` run at **every start**, non-interactive, can be `background: true`, and must be idempotent;
  - `long-running@1` keeps the sandbox up after the last session;
  - `port@1` publishes ports to loopback.

  They apply with `sbx create --kit …`, or to every sandbox for an agent with `sbx settings set kit.shortcuts.claude <kit>`. `sbx kit add` adds a mixin to an existing sandbox by recreating it.

### Cloud sandboxes

- Same CLI with `--cloud`, but separate resources: no host paths, no host ports, its own secrets and policy, a TTL that expires (`cloud/local-vs-cloud.md`).
- **SSH: `sbx --cloud setup ssh`, then `ssh <sandbox-id>@sbx_cloud`**, with short-lived certificates (`IssueSSHCert`). It passes through the host's upstream proxy (`cloud/usage.md`). Whether the cloud gateway supports the same channels as the local one isn't documented.
- **`sbx --cloud port publish`** gives a **public HTTPS URL with no Docker authentication in front** ("Treat an exposed URL as a public endpoint"). A Rex `--allow-anonymous` listener must never be exposed this way.
- Network egress is governed by policy. A tool that needs to reach out, such as built-in Tailscale, needs allow rules.

## What Rex gives us to work with

- **`ssh://[USER@]HOST[:PORT][/SOCKET]` endpoints** in `-S`, `rex hosts add`, `rex.host{}`, and Add Remote Host… on Mac, Windows and iOS. Rex runs the system `ssh`, so `~/.ssh/config`, `ProxyCommand` and `Match` all apply. The logged call:
  ```
  ssh -T -o ClearAllForwardings=yes -o ServerAliveInterval=15 -o ServerAliveCountMax=3 \
      -o BatchMode=yes -- ssh://demo.sbx rex server status --json
  ```
  It then forwards the server's socket, or falls back to `rex __internal dial-stdio` over a plain exec channel. Strings in the binary: `ssh host did not report its socket, using dial-stdio`, `ssh host refused to forward before, using dial-stdio`. With sbx it takes the fallback, which needs only what sbx offers.
- **Autostart over SSH.** Rex runs a `REX_AUTOSTART` shell snippet on the far side to start the personal server. Where there's no systemd (a sandbox), that server runs until the machine restarts (binary string: `%s has no systemd, so nothing starts the server at boot. Connecting with rex -S %s starts one…`). Since preview.19, Rex starts it again if it stops while ssh stays connected.
- **`rex server install ssh://host`** installs Rex on the far machine (it probes `uname`, `sudo`, `systemctl` and `~/.local/bin/rex`). `rex` must be on the login shell's `PATH` or in `~/.local/bin`.
- **Session restore.** Server state lives on disk in the sandbox and survives a stop. A restarted server brings back sessions, tabs and panes. Programs come back through resume rules: Claude Code (with Rex's hook), Pi, or a `detect` rule.
- **`init.lua`**:
  - `rex.host{label, endpoints}` at load time;
  - `rex.exec{…}` runs commands, at load too; `io.popen` is blocked;
  - `rex.action{}` with `rex.ui.pick` / `rex.ui.input` for palette flows;
  - `rex.layout.block{flavor="com.superlogical.terminal.shell", options={command=…, cwd=…}}` opens panes running any command;
  - `rex.call("hosts.put", …)` adds hosts from an action;
  - `rex.set("resume.trust.<name>", {command=…, detect=true})` makes a foreground program such as `sbx exec …` come back after a restart.

  A `config reload` sends `hosts_changed`.
- **`rex forward`** (preview.19) carries TCP like `ssh -L/-R` through a Rex connection. **`rex forward ssh-agent`** (preview.26) does the same for the SSH agent.
- **`rex skill setup`** installs the skill and session hook for agents. Claude Code's resume relies on that hook.

## Integration shapes

### A. Rex outside, sandboxes in panes

The host's Rex server runs terminal blocks whose command is `sbx exec -it <name> bash -l` or `sbx run --name <name>`. Everything is `init.lua`:

```lua
-- Sketch, untested.
local function sandboxes()
  local r = rex.exec({ "sbx", "ls", "--json" }, { timeout = 10 })
  return r and r.ok and rex.json.decode(r.stdout) or {}
end

rex.action{
  name = "sbx_shell", title = "Open Sandbox Shell", category = "Sandboxes",
  run = function(ctx)
    -- rex.ui.pick over sandboxes(), then:
    rex.session.new_window{ layout = rex.layout.block{
      flavor = "com.superlogical.terminal.shell",
      options = { command = { "sbx", "exec", "-it", name, "bash", "-l" }, shell = "none" } } }
  end,
}

rex.set("resume.trust.sbx", { command = { "sbx", "exec", "-it", rex.match.name, "bash", "-l" }, detect = true })
```

- **For:** nothing to install in the sandbox. It works in Tono today, because Tono only talks to the host server. sbx keeps its injected environment and credentials, since `sbx exec` adds them. The sandbox stays up while the pane is open. Mounted workspaces keep host paths, so OSC 7 working directories from inside line up with the host.
- **Against:** Rex sees one `sbx` process, not what runs inside. The Rex skill and Claude Code's resume hook can't reach the host server from inside, and shouldn't: that's the isolation. So an agent in the sandbox can't use Rex (no rex-subagents inside), and resume brings back `sbx exec`, not the agent's conversation. Each pane is its own `exec` session.
- **Do not** pass `OSC7577_TOKEN` (or any `REX_*` token) into the sandbox with `sbx exec -e`. The Program Resume spec says a less-trusted child holding the token can register commands that later run on the host with full rights.

### B. A Rex server in each sandbox, over `ssh://<name>.sbx`

`rex hosts add shell-myproj ssh://shell-myproj.sbx` (or `rex server install ssh://…`), then use the host like any other.

- **For:** full Rex inside the sandbox. Sessions persist on the sandbox's disk, agents use the Rex skill against *their own* server, and Claude and Pi resume inside. The SSH route needs no port, no listener and no `--allow-anonymous`, and authentication is the Docker login.
- **Rex in the sandbox.** Either `rex server install ssh://<name>.sbx` per sandbox, or a **Rex mixin kit**: copy the Linux `rex` binary into `/usr/local/bin`, plus a `setup.startup` `rex server start` and a `setup.install` `rex terminfo` setup. Set it as `kit.shortcuts.<agent>` so every new sandbox has it. The kit is the repeatable option.
- **Keep the sandbox running.** Rex's tunnel is an SSH session, so the sandbox stays up while a client is connected. When the last client disconnects, sbx stops the VM, and every program in the Rex sessions dies (layouts come back, programs only through resume). For agents that should keep working, use `sbx run -d` or a kit with `long-running@1`.
- **Environment.** A Rex server started over SSH keeps only an allowlist of variables, so shells in Rex lose what sbx injects, such as `GH_TOKEN` placeholders and git config. This is Discord 1570592470402728102 (active). Workarounds:
  - `REX_AUTOSTART=0` in `/etc/sandbox-persistent.sh`, then `rex server start --env …`;
  - since preview.23, new terminals read `/etc/environment`, so a kit startup command could write the injected variables there. Untested; the variables are sbx placeholders, not secrets.
- **Clients:**
  - Rex CLI, Mac and Windows: yes. The Mac app runs ssh with the login shell's `PATH`, so `"sbx" ssh proxy` resolves.
  - iOS: Rex's own SSH client, which can't run a `ProxyCommand`. This is an inference.
  - **Tono: not yet.**

### B′. A Rex server in each sandbox, over a loopback port

The server inside listens on the sandbox's loopback (`--extra-listen http://127.0.0.1:7297 --allow-anonymous`), published to the host's loopback with `sbx port publish` or a kit's `port@1`, or carried by `ssh -L` to a local socket. A Discord user (mebezac, in 1568288235757637672) uses the `ssh -L` variant.

- **For:** it works in Tono today (`http://127.0.0.1:<port>` or `unix://…`).
- **Against:** an anonymous listener. Every process on the host, under any account, can reach a published loopback port and drive that sandbox's Rex server. That's a smaller risk than it sounds (the server's powers stop at the sandbox), but it's wider than SSH. Ports also have to be tracked per sandbox. preview.24 changed something about plain-HTTP loopback listeners with `--allow-anonymous`; read it before relying on this.

### C. Keeping the host list in step

Either have `init.lua` declare a host per sandbox at load time:

```lua
for _, s in ipairs(sandboxes()) do
  rex.host{ label = "sbx " .. s.name, endpoint = "ssh://" .. s.name .. ".sbx", icon = "shippingbox" }
end
```

or keep a palette action, "New Sandbox…", that runs `sbx create`/`sbx run -d` and then `hosts.put`. Field names in `sbx ls --json` aren't checked yet.

- Tono already reads `hosts.list` from the home server and refreshes it on `hosts_changed` (`RexClient.kt`), so declared sandboxes would show up. For now they'd show as hosts it can't reach.
- The Mac app currently ignores hosts declared in `init.lua` or added by the CLI (Discord 1568288235757637672, accepted).
- A declared host is fixed until the next config reload. An action that calls `hosts.put` and `hosts.remove` fits sandboxes that come and go.

## Cloud sandboxes

The same shapes, with differences:

- **B over SSH:** `ssh://<sandbox-id>@sbx_cloud`. Unverified: whether the cloud gateway allows `exec` with piped stdio the way local does. The changelog note "ssh:// hosts behind SSH gateways" (preview.22) suggests Rex already copes with gateways that refuse forwards briefly. The TTL and timeout action decide how long the server lives. Persistent volumes keep state.
- **B′ is ruled out:** cloud ports are public, with no Docker auth in front.
- **Built-in Tailscale (`rex server start --tailscale --tailscale-auth-key-file …`)** puts the cloud sandbox's server on the tailnet as its own device. Tono already reaches tailnet hosts, so this needs nothing new in Tono. It needs:
  - a Tailscale auth key as an sbx secret;
  - egress rules for Tailscale's control and DERP servers (DERP uses HTTPS over TCP 443, which suits sbx's TCP-only proxy);
  - a tag ACL (`--tailscale-advertise-tag` with `--tailscale-allow-tailnet-members`).

  It's the cloud route most likely to work in Tono without new code, at the cost of per-sandbox Tailscale setup. A Discord user named that friction as the reason to prefer SSH locally.
- Shape A works as `sbx --cloud exec -it <id> bash`.

## Security

The direction of trust flips between shapes. In A, the host's Rex server is trusted and the sandbox is a program in a pane. In B and B′, the **server is inside the sandbox and the agent controls it**: its `init.lua`, key bindings, actions, terminal output and events. A client connected to it is the bridge between the sandbox and the user's other hosts.

What a server can ask of a connected client, from the Server API docs:

- **`client_call_requested`**: "make one call on another server" for a `client.action` that is running. It only happens if the client listed other servers in `servers` when it sent `client.action`. A sandbox server that binds a common key to a Lua action calling `rex.server("home")…` could then have the client run anything on the home server, for example a new pane with any command. **Tono never sends `servers` today**, so it can't be used this way.
- **`client_perform_requested`** (another client asks this one to perform its own action). **Tono refuses it** (`RexHost.kt`, "This client doesn't perform actions for other clients yet").
- **`client_prompt_requested`**: prompts in Tono's UI, worded by the sandbox.
- **Key bindings in `client.keymap`** come from the server's config. A sandbox can rebind keys while its host is focused.
- **Terminal output**: clipboard writes (`clipboard_written`), links, notifications and file transfers, all driven by the sandbox.

Recommended rule for Tono, to become a decision if B is built: a host can be marked untrusted, and sandbox hosts are untrusted by default. For an untrusted host Tono:

- never lists other servers in `client.action`;
- never performs actions for other clients;
- takes key bindings from it only while one of its blocks has focus;
- asks before writing the clipboard or opening links;
- marks its notifications as coming from that host.

The OSC 7577 resume token never crosses SSH, which is correct, and Rex's design already intends that.

## What Tono would need

1. **Shape A: nothing.** It's `init.lua` on the host server, and Tono shows the panes like any others. This is the cheapest first step and keeps all agent work isolated.
2. **Shape B: backlog-024 (ssh:// hosts), in dial-stdio mode.** Run the system `ssh` with the same options the CLI uses, `rex server status --json` first, then `rex __internal dial-stdio`, and speak the Rex protocol over its stdin/stdout. Plan for both modes, with dial-stdio first, because sbx refuses `direct-streamlocal`, so the planned `ssh -L` socket forward won't work there. Specific to sandboxes:
   - `BatchMode=yes` is fine: sbx needs no key and no prompt.
   - The web app: Tono's server would run the ssh, the way `TonoRelay.kt` relays tailnet hosts today.
   - Hosts listed by the home server with `ssh://` endpoints would start working without other changes.
3. **The untrusted-host rule above**, before B ships.
4. Optional: a "Sandboxes" group in the sidebar, fed by `sbx ls --json`. That would be the Tono-only integration the brief wants to avoid. Shape C gives most of it through `init.lua`.

## Community reports

From the Rex Beta Discord, through the superlogical MCP:

- 1570592470402728102 (active, Linux): "Rex sessions in Docker Sandboxes (`sbx`) lose the credentials and config that `sbx` provides as env". Set up with `rex server install ssh://shell-my-project.sbx`, sbx v0.53.0. This confirms shape B works end to end.
- 1562826585181257788 (macOS, deferred, then shipped): "SSH remote hosts integration". It asks for `dial-stdio` over SSH, the way docker works. mitchellh: "should be addressed with our SSH integration now" (2026-11-20). One sbx user's reason to prefer SSH over Tailscale: no per-sandbox Tailscale setup, and it works offline.
- 1568288235757637672 (accepted, macOS): the Mac app ignores `rex.host` and CLI-added hosts. One user runs "Claude Code in Rex inside Docker sbx sandboxes (one Rex server per sandbox, listening on the VM's loopback)" through `ssh -L` to a local socket, rotating sandboxes through five fixed hosts.
- 1575801451295285308 (deferred): an `env` option for terminal blocks, related to the environment issue above.
- 1572266490579918848 (deferred): mouse reporting into `sbx run`. It turned out to be a focus mistake, not a bug.

## Recommendation from a threat model

The question: a quick way to start sandboxed environments and install and run software in them, agents included, with simplicity, cattle-not-pets and isolation as the priorities.

**Shape A**: Rex stays on the host; each sandbox is a program in a pane (`sbx run` / `sbx exec -it`). Make one sandbox per task, give it a private clone, and remove it when done.

| | A: Rex outside | B: Rex inside | B′: Rex inside over a loopback port |
|---|---|---|---|
| Who controls the Rex server | The user (host) | The agent | The agent |
| What can talk to that server | Only the user's clients | The user's clients, over SSH | Any process on the host |
| A path from the sandbox to other hosts | None | Yes, unless every client treats the host as untrusted | Same, plus the port |
| Setup per sandbox | None | Install Rex, keep it running, fix the environment, add a host | Same as B, plus a port |
| Cattle | `sbx rm` and it's gone | Each sandbox has its own Rex install, sessions and host entry | Same as B |
| In Tono | Now | After ssh:// hosts | Now |

In A, the trust boundary is sbx's microVM and nothing else; Rex adds no way in or out.

What matters more than A or B:

1. **The workspace mount is the biggest hole.** With the default direct mount, the agent writes to the user's real files: `.git/hooks`, `.envrc`, `package.json` scripts, `Makefile`, Gradle build files, editor and agent configuration. Those run later on the host, with the user's rights. Use **`--clone`** instead: the host repository is mounted read-only, the agent works in a private clone, and its commits are fetched from the `sandbox-<name>` remote for review (`workflows/git.md`). Or use no mount at all.
2. **Credentials** go in sbx's secret store (`sbx secret set`). The sandbox sees placeholders and the host-side proxy adds the real values, so never pass them with `-e`. Turn off SSH-agent forwarding (`ssh.agentForwardingEnabled false`) unless it's needed.
3. **Network:** start restrictive (`sbx policy init balanced`, or `deny-all` plus allow rules), so installing software needs an explicit allow.
4. **Terminal output still reaches the client:** OSC 52 clipboard writes, links and notifications. Tono should confirm clipboard writes and links coming from untrusted output.
5. **Never pass `OSC7577_TOKEN` or any `REX_*` token into a sandbox.**
6. **Shared tools** go in a kit or a saved template, so every sandbox starts the same and stays disposable.

A recipe:

- Once: `sbx policy init balanced` and `sbx secret set …`.
- Per task: a palette action in `init.lua` runs `sbx run --clone --name task-<id> <agent>` in a new tab. The host's Rex server keeps the pane, and through it the sandbox, alive while no client is connected; a resume rule brings it back after a server restart.
- When done: review and merge from `sandbox-task-<id>`, then `sbx rm task-<id>`.

What A gives up: agents inside can't use Rex, and resume reattaches to the sandbox rather than reliably restoring the agent's conversation (unverified).

## Pi, pi-intercom and rex-subagents

### How pi-intercom is reached

The broker listens on a Unix socket, `~/.pi/agent/intercom/broker.sock` (`srw-------` in a `drwx------` directory). On Linux there is no TCP listener; a TCP mode exists only for Windows, on 127.0.0.1 (`broker/paths.ts`). Across machines, pi-intercom relays a `send` by running `ssh <machine> pi-intercom relay --envelope-stdin --json` and marks the sender `unverified cross-machine`. In v1, `ask` and replies don't cross machines (pi-intercom `README.md`).

So the host can reach a sandbox (`ssh <name>.sbx` is an ordinary SSH target), and a sandbox can't reach the host's broker, by design. sbx also refuses "local network destinations" whatever the policy says (binary string: `Local network destination blocked independently of policy`).

### Why not bridge the host broker

It can be done in one line, because sbx accepts remote forwards: `ssh -R 127.0.0.1:7777:$HOME/.pi/agent/intercom/broker.sock box.sbx`, plus `socat` inside. It shouldn't be, because the socket's file permissions are the broker's only access control:

- The broker trusts whoever reaches the socket (`broker.ts`: "Clients share this host").
- A client's name, session id, pool (`scopeId` is a string the client sends; `normalizeScopeId` only trims it) and pid are all self-asserted. A sandboxed client could leave out the scope, see the host's whole roster, register as `orchestrator` or `<project>-pm`, and message any session on the machine.
- Messages are prompts, and by default they start a turn. A prompt injection reaching an agent in a sandbox becomes an instruction to an agent that has the user's full rights.

Network controls can't help: the payload is ordinary text on an allowed channel. What has to change is who may say what to whom.

### rex-subagents across the boundary

The skill (`~/.pi/agent/skills/rex-subagents`, canonical copy in `~/dev/pi-extensions`) assumes workers share the orchestrator's machine: its Rex server, intercom broker, git repository and Relayhawk configuration.

| Piece | Today | With the worker in a sandbox |
|---|---|---|
| Tab | `rex window new … -- pi …` | Works as `rex window new … -- sbx exec -it <sbx> pi …` |
| Worktree | `git worktree add ../<project>.worktrees/<name>` on the host | Breaks. A sandbox can't use a host worktree, and `--clone` is refused from one (`workflows/git.md`, `usage.md`). Use a clone-mode sandbox with a branch inside, and fetch from `sandbox-<name>` |
| Intercom | The worker `ask`s, the orchestrator `reply`s | Breaks: the worker reaches only its own VM's broker, and `spawn-worker`'s reachability check (host `pi-intercom list`) fails. Needs the relay below |
| Brief | `@file` from `~/.local/state/rex-subagents/…` | Copy it in with `sbx cp` |
| Model | Relayhawk reads its CPA key from a deployment file on the host | Needs an sbx custom secret, and a sandbox that can reach the CPA gateway on the tailnet (see "local network destination" above). **Test this first.** |
| Checking a report | "Run the project's tests on the worker's branch" on the host | **The real hole:** that runs the sandboxed worker's code, Gradle build scripts included, with the user's rights. Checks run in the sandbox (`sbx exec <sbx> task test`); the host only reads the diff, merges, and builds after review |
| Cleanup | Find leftover processes by `PI_SESSION_ID` / `REX_BLOCK` / working directory | `sbx rm` after fetching the branch; the process hunt goes away |
| Shared ports and locks | `flock`s, one worker at a time | Mostly unneeded: each sandbox has its own ports and Docker. Desktop checks on a nested Xwayland stay on the host |

Two designs:

1. **A fleet in one sandbox (recommended).** Orchestrator, front door and workers all run inside one clone-mode sandbox per effort. Rex, worktrees and pi-intercom are all local inside the VM, so the skill runs almost unchanged.
   - What crosses the boundary: the user typing into tabs, the `sandbox-<name>` git remote, and the relay below if the host session takes part.
   - `sbx rm` removes the agents, the board, the broker and every leftover process.
   - Costs: Rex in the sandbox (shape B, in a kit with `rex`, Pi, pi-intercom, Node through mise and `long-running@1`), viewed as `ssh://<fleet>.sbx`, under the untrusted-host rule in [Security](#security). Workers are isolated from the host, not from each other.
2. **The orchestrator on the host, one sandbox per worker.** `spawn-worker --sandbox` would:
   - `sbx create --clone --static-mcp none --name <project>-<name> <kit> <main checkout>`;
   - create the branch inside and copy the brief in;
   - open the tab with `sbx exec -it`;
   - start the relay's host end.

   `close-worker` fetches the branch, stops the relay and runs `sbx rm`. It's strictly better than today, where workers have the user's rights, but the host orchestrator remains the injection target.

### A filtered relay across the boundary

Workers keep using intercom unchanged inside the sandbox. A relay carries only allowed traffic to and from the host broker, with the filtering done on the host side. It is the cross-machine relay pi-intercom already has (identity from the channel, provenance on every message), narrowed, and with `ask` correlated inside the relay.

**The two ends (new pi-intercom code):**

- **`pi-intercom uplink`**, in the sandbox, from the kit. It joins the sandbox's broker and registers stand-ins for the allowed host sessions, such as `orchestrator` and `<project>-pm`, so a worker's `ask` to `orchestrator` works as it does today.
- **The host end**, either `downlink` (one per sandbox) or `edge` (one for all sandboxes). It holds a session per sandbox or worker in the host broker (`<worker>@<sandbox>`) and enforces the rules.

**The rules, enforced on the host:**

1. **Who sent it:** identity comes from the transport, never from what the sandbox claims. Messages are stamped `from <worker>@<sandbox> · sandboxed`, and a worker's name can't be a host session's.
2. **Who it can reach:** only an allowlist (the orchestrator that started the sandbox, perhaps its front door). The sandbox never sees the host's roster.
3. **What it can do:** `send`, `ask`, `reply`. No extension channels, no cancel or supersede across the boundary, text only, a size cap and a rate limit.
4. **How it lands:** a new trust level next to `ssh-asserted`, say `sandbox-relay`. The receiver's `inboundTrigger` and rules treat these as reports to check, not instructions.
5. **Downward** (host to sandbox) needs no filter.

**Transport 1: a pipe the host starts, `sbx exec -i <sandbox> pi-intercom uplink`** (the `downlink` end).

- The host opens it, and knows which sandbox it opened it into, so identity comes free.
- No port, socket, network rule or credential. It works for cloud as `sbx --cloud exec -i`.
- An open exec session also keeps the sandbox running.
- Costs: one host process per sandbox; reconnecting after a sandbox restart is the host's job.
- To verify: that `exec -i` without `-t` is a clean byte pipe with `--no-progress`.

**Transport 2: an endpoint authenticated by sbx's secret injection** (the `edge` end).

- Per sandbox:
  ```
  sbx secret set-custom --sandbox <sandbox> --host intercom.<tailnet>.ts.net \
      --env INTERCOM_TOKEN --header Authorization --value-stdin
  ```
  Inside, `INTERCOM_TOKEN` holds a placeholder (`sbx-cs-…`). The proxy puts the real value in the `Authorization` header, only over HTTPS, only to that host (`configuration/credentials.md`, "Custom secrets").
- The agent never sees the value, can't use it anywhere else, and can't learn or send another sandbox's. So the token identifies the sandbox. `sbx secret rm --sandbox` or `sbx rm` revokes it.
- With `--command`, the value can come from a host command on each request, such as `pi-intercom token --sandbox <sandbox>` minting a short-lived signed token that names the sandbox. The edge then checks a signature instead of keeping a table, and tokens expire on their own.
- `pi-intercom edge` is a small HTTP/WebSocket server behind Tailscale Serve, which provides TLS. The uplink connects out and reconnects by itself, with one network allow rule for the edge's name.
- For: the sandbox connects itself (detached sandboxes included); one endpoint serves every sandbox; cloud works if the endpoint is reachable from Docker's cloud (cloud custom secrets use `Authorization` by default).
- Constraints from the docs:
  - **Custom secrets are experimental** ("flags and the placeholder format may change").
  - **HTTPS only** (since 0.55). A Tailscale Serve `*.ts.net` certificate should pass the proxy's check.
  - **Use a WebSocket, not long HTTP responses.** When the proxy inserts a custom secret, it scans response headers and bodies to mask any echoed secret. It returns 502 for partial (206) responses or unsupported content encodings, and masking can change a response. WebSocket messages aren't scanned.
  - **Never echo the token** in responses or logs. Masking is best effort, and the token is the identity.
  - **Values must be at least 8 characters.**
  - **Reachability is unknown.** sbx refuses local destinations, and it isn't known whether a tailnet `100.x` address counts as one. If it does, the edge needs a public name (Tailscale Funnel or similar), where the token is its only protection: add a rate limit and short token lifetimes.

**Transport 3: sbx's MCP gateway**, a host-side stdio server per sandbox (`sbx mcp add intercom-<sandbox> --command pi-intercom --args …`, created with `--static-mcp intercom-<sandbox>`).

- For: built into sbx, with Docker's governance and audit.
- Against:
  - Local only.
  - MCP is request and response, so pushing messages down to a worker is awkward.
  - Registrations are global, so every sandbox must be static; a dynamic one could attach another's server.
  - Unverified whether the gateway tells the server which sandbox is calling. The binary has `SBX_SANDBOX_NAME` and `SBX_SANDBOX_ID`, and `MCP_GATEWAY_URL` / `MCP_GATEWAY_TOKEN`.

  Kept as an alternative.

**Proposal:** transport 2 as the main path, transport 1 as the fallback that needs no infrastructure. Both share the uplink, the rules and the provenance; only the transport differs.

The relay works with either design:

- One sandbox per worker: one relay each.
- A fleet: one relay, through which the fleet's orchestrator can reach a host session acting as the user's front door.

It can be built and tested without sbx, with two local brokers joined by a plain pipe.

## To verify hands-on

All of this needs Docker sbx installed and signed in, which this machine doesn't have:

1. `ssh demo.sbx rex version` and `rex -S ssh://demo.sbx ls` against a shell sandbox with `rex` installed. Confirms the dial-stdio fallback and the time it takes, including `ssh -G` with the `Match originalhost` block and the `ssh://` URI form.
2. The exact remote command lines Rex runs (trace with a logging `ssh` wrapper that calls the real one).
3. Autostart inside the VM: does `rex server start` survive the `exec` session that started it, and the stop that follows the last disconnect?
4. Whether an SSH session counts as "attached" for auto-stop, and the auto-stop delay.
5. A Rex mixin kit: building it, `kit.shortcuts`, the startup hook, and `long-running@1`.
6. The cloud gateway: whether `exec` with piped stdio works through `sbx_cloud`.
7. Built-in Tailscale from a cloud sandbox under its network policy.
8. Pi in a `shell` sandbox reaching Relayhawk/CPA through a custom secret. Both rex-subagents designs depend on it.
9. A sandbox reaching an HTTPS endpoint on the tailnet (`*.ts.net`), the custom-secret header injected on a WebSocket upgrade, and a `--command` secret source run on each request (transport 2).
10. `sbx exec -i --no-progress` as a clean, long-lived byte pipe (transport 1).
