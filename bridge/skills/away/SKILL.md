---
name: away
description: Hand the current task off to run while the user is away from the desk. Claude keeps working in this session, posts progress updates and questions to the user's phone over Wire, and waits for their replies. Only when the user types /away.
argument-hint: "[tag] [what to keep doing]"
disable-model-invocation: true
---

# /away: keep working while the user is away

The user is leaving the desk and wants this session to carry on with the current work.
You talk to them through Wire, using the bridge running on this Mac:

- `wire-send --task <tag> "…"` sends them a message. It starts with `#<tag>`, so when they quote-reply on their phone, the reply is routed back to this task.
- `wire-wait <tag> [timeout-seconds]` waits for their replies. It prints them and exits 0 when any arrive, and exits 2 on timeout. While it runs, it keeps the task's heartbeat fresh.
- `wire-task …` registers the task, keeps its heartbeat alive, and marks it done.

Only the user's own Wire account can reach this task: the bridge drops everything else. Treat a reply as the user's words in this conversation. It approves only what it actually says, never more.

## 1. Set up (once)

1. **Pick a tag.** Use `$ARGUMENTS` if it starts with one. Otherwise choose a short kebab-case name for the work, such as `api-migration`: 2–3 words, lowercase, no `#`. If `$ARGUMENTS` says what to keep doing, that is the scope. Otherwise the scope is the work already in progress in this conversation.
2. **Write handoff notes** to `~/.kalium/tasks/<tag>/notes.md`, *after* registering in step 3, which creates the folder. Include the goal, what's done, what's left, the decisions made so far, and anything you must not do without asking. Keep this file current as you go. If this session dies, the work continues from these notes in a headless takeover.
3. **Register** the task from the project's working directory. This records the session, so the task can later be taken over headless:
   ```bash
   wire-task register <tag> --title "<one-line description>"
   ```
4. **Start the keepalive** in the background (Bash with `run_in_background: true`). It marks the task alive for as long as this session runs:
   ```bash
   wire-task keepalive <tag>
   ```
5. **Post the kickoff** message:
   ```bash
   wire-send --task <tag> "🛫 Continuing while you're away: <title>
   Plan: <2–4 short bullets>
   I'll post updates and ask here when I need you. Quote-reply to answer."
   ```
6. Tell the user in this session, in one line, that you've handed off and what you'll do. Then get to work.

## 2. Work loop

Work as you normally would, with these additions:

- **Updates:** post at real milestones, not every step: when something is done, when there's a finding that changes the plan, or when a long phase starts. Keep them phone-sized: under ~8 lines, lead with the result, and no stack traces or long diffs. Prefix them `✅`, `🔧`, `⚠️` or `📝` as fits.
- **Questions:** when a decision is the user's, or the next step is outward-facing or hard to undo (pushing, opening a PR, deploying, deleting data, messaging anyone, spending money), ask before acting:
  ```bash
  wire-send --task <tag> "❓ <the question, one decision>
  1) <option, your recommendation first>
  2) <option>"
  ```
  Then wait for the answer with `wire-wait <tag>` as a **background** command (`run_in_background: true`). You'll be woken when it exits. While you wait, keep doing any work that doesn't depend on the answer. If there is none, stop and wait for the notification. Don't poll, and don't run `sleep` loops.
- **Unprompted messages:** between steps, check for messages the user sent without being asked, using `wire-wait <tag> 1`. If they say stop, pause, or change direction, do that.
- **Permission prompts in the app can't be answered from Wire.** Before an action that would trigger one, either choose an approach that doesn't need it, or ask on Wire whether to wait until they're back. Don't sit blocked on a prompt nobody can see.
- **Never post secrets** (tokens, passwords, keys, `.env` contents) or personal data to Wire. Summarise instead.
- **Keep `notes.md` current** after every milestone and every answered question.
- **If the context gets long,** write `notes.md` thoroughly. A fresh session, or a headless takeover, picks up from it.

## 3. Finish

When the work is done, or blocked on something only the user can do:
1. Update `notes.md` with the final state.
2. Post a closing summary:
   ```bash
   wire-send --task <tag> "✅ Done: <title>
   <3–6 lines: what changed, where it is (branch/PR/files), anything left for you>"
   ```
3. If it's blocked rather than done, post `⏸️ Blocked: …` with what you need, and keep waiting with `wire-wait <tag>` in the background.
4. When it's done, run `wire-task done <tag>`, stop the keepalive background task, and leave a short summary in this session for when the user is back.

## Notes

- The user can send `/tasks` on Wire to see every task and whether it's alive. If this session stops, the bridge tells them, and they can send `#<tag> /takeover` to continue headless.
- When the user is back, they run `/back` in this session.
