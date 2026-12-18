# Wire ⇄ Claude Code bridge

A `bridge` command for the Kalium CLI sample that connects a Wire 1:1 conversation to Claude Code
running on an always-on Mac. The bot is a dedicated Wire user account logged in with Kalium.

## What it does

- **Headless Claude:** any text from the owner starts or continues a `claude -p` session, and the answer is sent back.
- **Away-mode tasks:** a Claude Code desktop session hands its work off with the `/away` skill. Its questions
  and updates go to Wire tagged `#task`. Replies get back to that session in any of three ways: a quote-reply,
  a message starting with `#task`, or a plain message right after a `❓` question.
- **Outbox:** any local process can message the owner with `wire-send "…"`.
- **Commands:** `/tasks`, `#task /takeover` (continue a task headless with `claude -p --resume`),
  `/h <text>` (force headless), `/new`, `/ping`, `/help`.

Only messages from `OWNER` in `CONVERSATION` are handled; everything else is ignored.

## Layout

| Path | Purpose |
|---|---|
| `sample/cli/src/jvmMain/.../commands/BridgeCommand.kt` | The bridge (routing, tasks, headless runs, outbox) |
| `sample/cli/src/jvmMain/.../main.kt` | Registers `bridge`; silences the unused calling library (avs) |
| `wire-cli` | Runs the CLI jar with JDK 21 and `native/libs` |
| `wire-bridge` | Launcher: reads `~/.config/wire-bridge/bridge.conf` (IDs) and `env` (Claude token) |
| `bridge/bin/` | `wire-send`, `wire-wait`, `wire-task` helpers |
| `bridge/skills/` | `/away` and `/back` Claude Code skills (installed in `~/.claude/skills/`) |
| `bridge/launchd/` | LaunchDaemon template (runs at boot, no login needed) |
| `bridge/bridge.conf.example` | Template for the private config |

## Setup notes

- Build: `make` (downloads the calling library), then `./gradlew :sample:cli:jvmJar`.
- **Intel Macs:** `core-crypto-jvm` ships no darwin-x86_64 library. Build `wireapp/core-crypto` at the
  version in `gradle/libs.versions.toml` for `x86_64-apple-darwin`, and put `libcore_crypto_ffi.dylib`
  in `native/libs/`. `wire-cli` passes `-Djna.library.path` so it is picked up.
- First login is interactive: `wire-cli login --persistent refill-key-packages` (any subcommand works). `--persistent` matters: without it Wire expires the session after about a day. `bridge` then reuses the stored session, and exits with a log line if it ever ends.
- Install the LaunchDaemon (fills in your user, home and checkout path):
  ```bash
  sed -e "s#__USER__#$(id -un)#g" -e "s#__HOME__#$HOME#g" -e "s#__KALIUM_DIR__#$PWD#g" \
    bridge/launchd/com.local.wire-claude-bridge.plist.template > /tmp/com.local.wire-claude-bridge.plist
  sudo cp /tmp/com.local.wire-claude-bridge.plist /Library/LaunchDaemons/
  sudo launchctl bootstrap system /Library/LaunchDaemons/com.local.wire-claude-bridge.plist
  ```
  Run it from the repository root.
- Private files that are never committed: `~/.config/wire-bridge/bridge.conf` (conversation and owner IDs)
  and `~/.config/wire-bridge/env` (`CLAUDE_CODE_OAUTH_TOKEN`), both `chmod 600`.
