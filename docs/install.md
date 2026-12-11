# Installing

## What you need

- Omarchy. Tono reads its colors and font from the files Omarchy keeps for the current theme, and it hasn't been
  tried on any other desktop.
- A Rex server running on this machine. Tono connects to it at startup and gets the list of your other machines
  from it.
- [mise](https://mise.jdx.dev), which installs the tools the build needs (Task, Java and Zig). It installs them for
  this directory only.

## Install

```sh
git clone https://github.com/masegraye/tono && cd tono
mise trust && mise install
task install
```

`task install` builds the app as a single jar and puts these in place:

| What | Where |
|---|---|
| The `tono` command | `~/.local/bin/tono` |
| The app, the terminal library, and a link to the Java that runs them | `~/.local/share/tono` |
| An entry for the app launcher, and its icon | `~/.local/share/applications`, `~/.local/share/icons` |

On Omarchy, installing also tags Tono's windows as terminals in `~/.config/hypr/hyprland.lua`, so the desktop's
universal **Super+C** and **Super+V** copy and paste in a pane. The addition is marked `tono terminal`, the previous
file is backed up beside it, and **Ctrl+Shift+C** and **Ctrl+Shift+V** keep working too. (Earlier versions of Omarchy send
**Ctrl+Insert** and **Shift+Insert** for them, which Tono takes as copy and paste as well.)

The first build downloads Ghostty's source and builds its terminal core, which takes about two minutes. Later builds
skip that step.

After installing, you don't need the checkout to run Tono.

## Run

```sh
tono                    # or pick it in the app launcher
tono --workspace FILE   # keep settings and state together in FILE, and leave the usual files alone
```

Tono keeps what you chose in `~/.config/tono/settings.json`, and where you were (which machines are collapsed,
which tab you were on) in `~/.local/state/tono/state.json`: see
[Where Tono keeps its files](using-tono.md#where-tono-keeps-its-files). Its windows have the class `tono`, if you
want to match them in a Hyprland window rule.

If you used Tono when it kept everything in `~/.config/kotlin-test/workspace.json`, the first start after updating
copies that file into the two new ones. The old file is left as it was, as a backup.

## Update

```sh
git pull && task install
```

Quit Tono before you update, then open it again.

## Remove

```sh
task uninstall
```

That removes the command, the app, the launcher entry, the icons and Tono's marked addition to the Hyprland
configuration. Your settings and state are left in place.
To remove them too:

```sh
rm -r ~/.config/tono ~/.local/state/tono
rm -r ~/.config/kotlin-test   # only there if you used Tono before it kept its files under its own name
```

## Run it without installing

```sh
task desktop:steady
```

[Working on Tono](development.md) lists the other tasks.
