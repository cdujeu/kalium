# claudebot: an unprivileged user for headless runs

Headless jobs started from Wire run `claude -p` and the commands it chooses (tests, builds,
`pnpm install` scripts). Running them as the bridge owner means they can read everything that
account can: SSH keys, the `gh` login, the Keychain, the bot's Wire keys and the Claude token file.

With this setup they run as `claudebot`, a hidden standard user with its own home, its own repo
clones and only the GitHub tokens you give it. Nothing inside its home is restricted, so builds work
normally. Takeovers of away-mode tasks still run as the owner, because they continue desktop
sessions in the owner's folders.

```
bridge (owner) ──> claude-as-bot ──sudo -n -u claudebot──> run-claude ──> ~claudebot/.local/bin/claude
                                    (one NOPASSWD rule)     (root-owned)    cwd ~claudebot/workspace
```

The Claude token reaches the bot only through the environment (sudo keeps `CLAUDE_CODE_OAUTH_TOKEN`).
Code the bot runs can still read it, which is unavoidable, since claude needs it.

**What actually enforces what.** The hard boundary is the OS user: the bot can't read the owner's
files whatever it runs. The Claude allow-list in `workspace/.claude/settings.json` mostly keeps runs
on track, because any allowed command that executes code (`go test`, `make`, `node`) could do more.
For the same reason, denying `git push` there isn't what stops pushes: the GitHub tokens' permissions
do. Give a token write access only where a push from the phone is acceptable.
`workspace/CLAUDE.md` tells the bot where to work (`~/src/<repo>`) and how to reply.

**Sharing work.** Organisations stay read-only for the bot. When asked, it pushes a `claude/<topic>`
branch to the owner's fork (`--fork-owner`, a `fork` remote) and replies with the upstream compare link;
the owner reviews the diff and opens the PR. The owner creates forks manually and adds each one to
their fine-grained token (Contents: write). A ruleset on each fork that blocks pushes to the default
branch and force-pushes limits mistakes to stray `claude/*` branches.

## Install

1. `sudo ./install.sh --fork-owner <github-user> --git-name "…" --git-email "…"` creates the user, installs the helpers in
   `/usr/local/libexec/claudebot`, adds `/etc/sudoers.d/claudebot`, writes the workspace
   permissions and sets up git (per-owner tokens, no Keychain).
2. Node for the bot, from its own nvm (prebuilt binaries, matches cells' `.nvmrc`):
   `sudo -u claudebot -H zsh -c 'cd && curl -fsSL https://raw.githubusercontent.com/nvm-sh/nvm/v0.42.0/install.sh | PROFILE=/dev/null bash'`
   `sudo -u claudebot -H zsh -c 'cd && . ~/.nvm/nvm.sh && nvm install 24.23.0 && nvm alias default 24.23.0 && corepack enable'`
   `run-claude` loads nvm and uses its default version.
3. Claude for the bot: `sudo -u claudebot -H zsh -c 'curl -fsSL https://claude.ai/install.sh | bash'`
4. Trust the workspace once (interactive; accept the trust prompt, then `/exit`):
   `set -a; . ~/.config/wire-bridge/env; set +a; sudo -u claudebot /usr/local/libexec/claudebot/run-claude`
5. GitHub tokens, one per owner (fine-grained; read-only unless you want pushes):
   `sudo -u claudebot /usr/local/libexec/claudebot/add-github-token <owner>`
6. In `~/.config/wire-bridge/bridge.conf`: `HEADLESS_CLAUDE=/usr/local/libexec/claudebot/claude-as-bot`,
   then restart the bridge.

The first Wire message after the switch can't resume the old session (it belongs to the owner),
so the bridge starts a fresh one and says so.

## GitHub tokens: adding, rotating, removing

Tokens live in `~claudebot/.config/gh-tokens/<owner>` (lowercase owner, mode 600), one per user or
organisation. `git-credential-by-owner` hands git the token matching the repository's owner, and
nothing for other owners.

- Add or rotate (overwrites the old one, takes effect on the next git command, no restart):
  `sudo -u claudebot /usr/local/libexec/claudebot/add-github-token <owner>`
- Test: `(cd / && sudo -u claudebot -H git ls-remote https://github.com/<owner>/<private-repo>)`
- Remove: `sudo -u claudebot rm ~claudebot/.config/gh-tokens/<owner>`
- An expired token shows up as an authentication failure when a headless run clones or fetches a
  private repository of that owner. Public repositories keep working without any token.

## Updating the helper scripts

The scripts run from root-owned copies in `/usr/local/libexec/claudebot`. After changing one here,
reinstall it (or rerun `sudo ./install.sh`, which reinstalls all of them):
`sudo install -o root -g wheel -m 755 <script> /usr/local/libexec/claudebot/`

## Undo

Remove `HEADLESS_CLAUDE` from bridge.conf and restart the bridge. To remove everything:
`sudo rm /etc/sudoers.d/claudebot && sudo rm -r /usr/local/libexec/claudebot && sudo sysadminctl -deleteUser claudebot`
