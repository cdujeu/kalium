---
name: back
description: End an /away hand-off when the user is back at the desk. Collects unread Wire replies, stops waiting, closes the task, and recaps what happened while they were away. Only when the user types /back.
argument-hint: "[tag]"
disable-model-invocation: true
---

# /back: the user is back at the desk

1. **Find the task.** Use `$ARGUMENTS` if it's a tag. Otherwise use the tag this session registered with `/away`. If neither is clear, run `wire-task list` and pick the task whose `cwd` is this project, asking if it's still ambiguous.
2. **Collect unread replies:** run `wire-wait <tag> 1`. Exit code 2 just means there's nothing new. Act on anything that arrived as part of the recap.
3. **Stop waiting:** stop any background `wire-wait <tag>` and `wire-task keepalive <tag>` commands this session started.
4. **Close the task:** if the work is finished, run `wire-task done <tag>`. If it isn't, leave the task registered, but run `wire-task done <tag>` anyway if the user wants Wire replies to stop going to it.
5. **Tell the phone:**
   ```bash
   wire-send --task <tag> "👋 Back at the desk. Closing this thread here."
   ```
6. **Recap for the user, in this session.** Read `~/.kalium/tasks/<tag>/notes.md` and the Wire exchange (the files in `~/.kalium/tasks/<tag>/inbox/read/`). Then give:
   - what got done while they were away, and where it is (branch, PR, files)
   - which decisions they made over Wire, quoting their answers briefly
   - what is still open or needs them now

Keep it short. They can ask for detail.
