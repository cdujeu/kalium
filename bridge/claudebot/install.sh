#!/bin/zsh -f
# Sets up the unprivileged "claudebot" user that runs the bridge's headless Claude jobs.
# Run from this folder: sudo ./install.sh --fork-owner GITHUB_USER [--git-name NAME --git-email EMAIL]
# --fork-owner: the GitHub account whose forks the bot may push claude/* branches to.
# Safe to run again: existing user, files and settings are kept or refreshed.
set -eu
[ "$(id -u)" = 0 ] || { print -u2 "Run with sudo"; exit 1; }
OWNER=${SUDO_USER:?run via sudo from the bridge owner account}
BOT=claudebot
LIBEXEC=/usr/local/libexec/claudebot
HERE=${0:A:h}
# The bot can't enter the owner's home, so run everything from a neutral directory.
cd /
GIT_NAME= GIT_EMAIL= FORK_OWNER=
while (( $# )); do case $1 in
  --git-name) GIT_NAME=$2; shift 2 ;;
  --git-email) GIT_EMAIL=$2; shift 2 ;;
  --fork-owner) FORK_OWNER=$2; shift 2 ;;
  *) print -u2 "unknown option $1"; exit 1 ;;
esac; done

[[ $FORK_OWNER =~ '^[A-Za-z0-9-]+$' ]] || { print -u2 "--fork-owner GITHUB_USER is required"; exit 1; }

step() { print "\n== $*" }

step "1/5 User $BOT (standard, hidden, password login disabled)"
if id "$BOT" >/dev/null 2>&1; then
  print "exists: $(id $BOT)"
else
  sysadminctl -addUser "$BOT" -fullName "Claude bot" -shell /bin/zsh -home "/Users/$BOT" 2>&1 \
    | grep -Ev -- '-{10}|FDE|Creating user|Assigning UID|Home directory' || true
  createhomedir -c -u "$BOT" >/dev/null
fi
dscl . -create "/Users/$BOT" IsHidden 1
# No usable password at all: nobody can log in as the bot; sudo -u from the owner doesn't need one.
dscl . -delete "/Users/$BOT" AuthenticationAuthority 2>/dev/null || true
dscl . -create "/Users/$BOT" Password '*'
if dsmemberutil checkmembership -U "$BOT" -G admin | grep -q 'is a member'; then
  print -u2 "$BOT is an admin, refusing to continue"; exit 1
fi
BOT_HOME=$(dscl . -read "/Users/$BOT" NFSHomeDirectory | awk '{print $2}')
chmod 700 "$BOT_HOME"
print "home: $BOT_HOME (700)"

step "2/5 Helper scripts in $LIBEXEC (root-owned, the bot can't change them)"
# Homebrew needs /usr/local/libexec writable by its owner: create it like /usr/local/lib if missing.
[ -d /usr/local/libexec ] || install -d -o "$(stat -f %Su /usr/local/lib)" -g admin -m 775 /usr/local/libexec
install -d -o root -g wheel -m 755 "$LIBEXEC"
for f in claude-as-bot run-claude git-credential-by-owner add-github-token; do
  install -o root -g wheel -m 755 "$HERE/$f" "$LIBEXEC/$f"
done
ls -l "$LIBEXEC"

step "3/5 sudo rule: $OWNER may run $LIBEXEC/run-claude as $BOT, nothing else"
grep -Eq '^[#@]includedir /private/etc/sudoers.d' /etc/sudoers || { print -u2 "/etc/sudoers has no includedir for sudoers.d"; exit 1; }
tmp=$(mktemp)
sed "s/__OWNER__/$OWNER/" "$HERE/sudoers.template" > "$tmp"
visudo -cf "$tmp"
install -o root -g wheel -m 440 "$tmp" /etc/sudoers.d/claudebot
rm -f "$tmp"
visudo -c >/dev/null && print "sudoers OK"

step "4/5 Bot workspace and Claude permissions"
asbot() { sudo -u "$BOT" -H "$@" }
asbot mkdir -p "$BOT_HOME/workspace/.claude" "$BOT_HOME/src" "$BOT_HOME/tmp" "$BOT_HOME/.config/gh-tokens"
asbot chmod 700 "$BOT_HOME/.config/gh-tokens"
sed -e "s|__BOT_HOME__|$BOT_HOME|g" -e "s|__FORK_OWNER__|$FORK_OWNER|g" "$HERE/settings.json.template" | asbot tee "$BOT_HOME/workspace/.claude/settings.json" >/dev/null
sed -e "s|__BOT_HOME__|$BOT_HOME|g" -e "s|__FORK_OWNER__|$FORK_OWNER|g" "$HERE/CLAUDE.md.template" | asbot tee "$BOT_HOME/workspace/CLAUDE.md" >/dev/null
asbot mkdir -p "$BOT_HOME/src/scratch"
print "wrote $BOT_HOME/workspace/.claude/settings.json and CLAUDE.md"

step "5/5 Git: per-owner tokens only (no keychain), identity"
asbot git config --global --replace-all credential.helper ''
asbot git config --global credential.https://github.com.helper "$LIBEXEC/git-credential-by-owner"
asbot git config --global credential.https://github.com.useHttpPath true
asbot git config --global init.defaultBranch main
[ -n "$GIT_NAME" ] && asbot git config --global user.name "$GIT_NAME"
[ -n "$GIT_EMAIL" ] && asbot git config --global user.email "$GIT_EMAIL"
asbot git config --global --list | grep -E '^(credential|user)\.' || true

print "\nDone. Next: install claude for $BOT, trust the workspace, add tokens (see README.md)."
