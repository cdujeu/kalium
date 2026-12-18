/*
 * Wire
 * Copyright (C) 2026 Wire Swiss GmbH
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see http://www.gnu.org/licenses/.
 */

package com.wire.kalium.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.wire.kalium.cli.CLIApplication
import com.wire.kalium.logic.CoreLogic
import com.wire.kalium.logic.data.id.ConversationId
import com.wire.kalium.logic.data.message.Message
import com.wire.kalium.logic.data.message.MessageContent
import com.wire.kalium.logic.data.auth.AccountInfo
import com.wire.kalium.logic.feature.UserSessionScope
import kotlin.system.exitProcess
import com.wire.kalium.logic.feature.message.GetMessageByIdUseCase
import com.wire.kalium.logic.feature.message.MessageOperationResult
import com.wire.kalium.logic.feature.session.CurrentSessionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.time.LocalDateTime
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * Bridges Wire conversations to Claude Code.
 *
 * - Messages for a registered task (a quote-reply to a "#tag …" message, or text starting with "#tag")
 *   are delivered to that task's inbox, where a Claude Code desktop session waits for them.
 *   A task that was taken over (`#tag /takeover`) is continued headless with `claude -p --resume`.
 * - Every other message starts or continues a headless `claude -p` session for the conversation.
 * - Local processes send messages by dropping .txt files in the outbox (see `wire-send`).
 *
 * Tasks live in <tasks-dir>/<tag>/ with meta.properties (mode, session_id, cwd, title), inbox/ and heartbeat.
 */
class BridgeCommand : CliktCommand(name = "bridge") {

    private val coreLogic by requireObject<CoreLogic>()

    private val conversations: List<String> by option(
        "--conversation", help = "Conversation to serve, as <uuid>@<domain>. Repeatable."
    ).multiple(required = true)
    private val owners: List<String> by option(
        "--owner", help = "User ID allowed to talk to the bot, as <uuid>@<domain>. Repeatable."
    ).multiple(required = true)
    private val workdir: String by option(help = "Working directory for headless Claude")
        .default("$HOME/claude-bot-workspace")
    private val claudeBin: String by option("--claude", help = "Path to the claude binary")
        .default("$HOME/.local/bin/claude")
    private val headlessClaudeBin: String? by option(
        "--headless-claude",
        help = "Command for headless runs started from Wire (not takeovers), e.g. a wrapper that runs claude as a separate, " +
            "unprivileged user. Defaults to --claude."
    )
    private val claudeArgs: List<String> by option(
        "--claude-arg", help = "Extra argument passed to claude, e.g. --claude-arg=--permission-mode=acceptEdits. Repeatable."
    ).multiple()
    private val timeoutMinutes: Int by option(help = "Give up on a Claude run after this many minutes").int().default(20)
    private val staleMinutes: Int by option(help = "A task session is considered gone after this many minutes without a heartbeat")
        .int().default(30)
    private val outboxDir: String by option(help = "Folder watched for outgoing messages (one .txt file per message)")
        .default("$HOME/.kalium/outbox")
    private val tasksDir: String by option(help = "Folder holding registered tasks").default("$HOME/.kalium/tasks")
    private val stateFile: String by option(help = "Where to keep bridge state")
        .default("$HOME/.kalium/bridge-state.properties")

    private val json = Json { ignoreUnknownKeys = true }

    /** The task that most recently asked a question (❓) and when; the next untagged message answers it. */
    @Volatile private var pendingQuestion: Pair<String, Long>? = null
    private val state = Properties()

    /** A headless Claude run. [tag] is set when it continues a taken-over task. */
    private data class Job(val conversationId: ConversationId, val text: String, val tag: String? = null) {
        val isReset: Boolean get() = tag == null && text.lowercase() in setOf("/new", "/reset")
    }

    /** A queued or running headless job. [queued] means other runs were ahead of it when it arrived. */
    private class Run(val job: Job, val queued: Boolean) {
        @Volatile var startedAt: Long? = null
    }

    private enum class Outcome(val icon: String, val label: String) {
        OK("✅", "ok"), ERROR("⚠️", "error answer"), FAILED("❌", "failed"), TIMEOUT("⌛", "timed out")
    }

    private data class FinishedRun(val job: Job, val endedAt: Long, val durationMs: Long, val outcome: Outcome)

    /** Queued and running runs in order, and the last few finished ones (newest first). Both guarded by [runs]. */
    private val runs = ArrayDeque<Run>()
    private val finished = ArrayDeque<FinishedRun>()

    override fun run(): Unit = runBlocking {
        loadState()
        File(workdir).mkdirs()
        File(tasksDir).mkdirs()

        val userSession = openStoredSession()
        watchSession()
        userSession.syncExecutor.request { keepSyncAlwaysOn() }
        log("Waiting for sync to go live…")
        userSession.syncExecutor.request { waitUntilLiveOrFailure() }

        val allowed = owners.map { it.lowercase() }.toSet()
        val jobs = Channel<Run>(Channel.UNLIMITED)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val handled = mutableSetOf<String>()

        for (raw in conversations) {
            val conversationId = parseId(raw)
            val key = "since.${conversationId.value}"
            // On first start, only answer messages sent from now on.
            var watermark = state.getProperty(key)?.toLongOrNull() ?: System.currentTimeMillis().also {
                state.setProperty(key, it.toString()); saveState()
            }

            scope.launch {
                userSession.messages.getRecentMessages(conversationId, limit = 20).collect { messages ->
                    messages
                        .asSequence()
                        .filterIsInstance<Message.Regular>()
                        .filter { !it.isSelfMessage }
                        .filter { it.date.toEpochMilliseconds() > watermark }
                        .filter { it.id !in handled }
                        .sortedBy { it.date }
                        .toList()
                        .forEach { message ->
                            handled += message.id
                            watermark = maxOf(watermark, message.date.toEpochMilliseconds())
                            state.setProperty(key, watermark.toString()); saveState()
                            val sender = "${message.senderUserId.value}@${message.senderUserId.domain}".lowercase()
                            val content = message.content as? MessageContent.Text
                            when {
                                sender !in allowed -> log("Ignored message from a sender who is not allowed")
                                content == null -> log("Ignored non-text message")
                                else -> route(userSession, conversationId, content, jobs)
                            }
                        }
                }
            }
            log("Listening on ${conversationId.value}")
        }

        // Outbox: other local processes drop .txt files here; each is sent to the first conversation.
        scope.launch { watchOutbox(userSession, parseId(conversations.first())) }

        log("Bridge ready.")
        // Headless Claude runs: one at a time, in arrival order.
        for (run in jobs) {
            runHeadless(userSession, run)
        }
    }

    // ---------------------------------------------------------------- routing

    private suspend fun route(
        userSession: UserSessionScope,
        conversationId: ConversationId,
        content: MessageContent.Text,
        jobs: Channel<Run>
    ) {
        val text = content.value.trim()

        // A quote-reply belongs to the task named at the start of the quoted message.
        val quotedTag = content.quotedMessageReference?.let { ref ->
            when (val quoted = userSession.messages.getMessageById(conversationId, ref.quotedMessageId)) {
                is GetMessageByIdUseCase.Result.Success -> (quoted.message.content as? MessageContent.Text)?.value?.let(::leadingTag)
                else -> null
            }
        }
        val textTag = leadingTag(text)

        // "/h …" forces a headless run, even while a task is waiting for an answer.
        if (quotedTag == null && textTag == null && text.startsWith("/h ", ignoreCase = true)) {
            enqueue(userSession, jobs, Job(conversationId, text.substring(3).trim()))
            return
        }

        // Otherwise an untagged, non-command message answers the question a task just asked.
        val answeredTag = if (quotedTag == null && textTag == null && !text.startsWith("/")) {
            pendingQuestion
                ?.takeIf { (_, askedAt) -> System.currentTimeMillis() - askedAt < TimeUnit.MINUTES.toMillis(QUESTION_WINDOW_MINUTES) }
                ?.first
        } else null

        val tag = quotedTag ?: textTag ?: answeredTag
        val body = if (textTag != null && textTag == tag) stripTag(text) else text
        if (tag != null && tag == pendingQuestion?.first) pendingQuestion = null

        when (body.lowercase()) {
            "/tasks" -> return reply(userSession, conversationId, describeTasks())
            "/help" -> return reply(userSession, conversationId, HELP)
            "/ping" -> return reply(userSession, conversationId, "🏓 pong from ${java.net.InetAddress.getLocalHost().hostName}")
        }

        val task = tag?.let { task(it) }
        if (task == null) {
            if (tag != null) log("Unknown task #$tag, running headless")
            enqueue(userSession, jobs, Job(conversationId, text))
            return
        }

        val meta = task.meta()
        when {
            body.equals("/takeover", ignoreCase = true) -> {
                if (meta.getProperty("session_id").isNullOrBlank()) {
                    reply(userSession, conversationId, "#${task.tag} ⚠️ No Claude session is recorded for this task, so it can't be continued headless.")
                } else {
                    task.saveMeta(meta.apply { setProperty("mode", "headless") })
                    reply(userSession, conversationId, "#${task.tag} 🤖 Taken over headless. Replies to this task now continue its session with claude -p.")
                }
            }
            meta.getProperty("mode") == "done" ->
                reply(userSession, conversationId, "#${task.tag} ✔️ This task is finished. Send a new message without the tag to start something new.")
            meta.getProperty("mode") == "headless" ->
                enqueue(userSession, jobs, Job(conversationId, body, tag = task.tag))
            else -> {
                task.deliver(body)
                val idle = task.minutesSinceHeartbeat()
                if (idle != null && idle >= staleMinutes) {
                    reply(
                        userSession, conversationId,
                        "#${task.tag} ⚠️ Delivered, but this task's desktop session hasn't checked in for $idle min (app closed or Mac asleep?).\n" +
                            "Send `#${task.tag} /takeover` to continue it headless instead."
                    )
                } else {
                    reply(userSession, conversationId, "#${task.tag} 📨 Delivered to the task. (Start with /h to talk to headless Claude instead.)")
                }
                log("Delivered message to task #${task.tag}")
            }
        }
    }

    private fun leadingTag(text: String): String? = TAG.find(text.trim())?.groupValues?.get(1)?.lowercase()

    private fun stripTag(text: String): String = TAG.replaceFirst(text.trim(), "").trim()

    // ---------------------------------------------------------------- tasks

    private inner class Task(val tag: String) {
        val dir = File(tasksDir, tag)
        private val metaFile = File(dir, "meta.properties")
        private val heartbeat = File(dir, "heartbeat")

        fun meta(): Properties = Properties().apply { metaFile.takeIf { it.exists() }?.inputStream()?.use { load(it) } }

        fun saveMeta(meta: Properties) = metaFile.outputStream().use { meta.store(it, "wire task") }

        fun minutesSinceHeartbeat(): Long? =
            heartbeat.takeIf { it.exists() }?.let { TimeUnit.MILLISECONDS.toMinutes(System.currentTimeMillis() - it.lastModified()) }

        /** Atomic write: the waiting session only ever sees complete files. */
        fun deliver(text: String) {
            val inbox = File(dir, "inbox").apply { mkdirs() }
            val name = "${System.currentTimeMillis()}.txt"
            val tmp = File(inbox, ".$name.tmp")
            tmp.writeText(text)
            tmp.renameTo(File(inbox, name))
        }
    }

    private fun task(tag: String): Task? = Task(tag).takeIf { File(it.dir, "meta.properties").exists() }

    private fun describeTasks(): String = describeHeadless() + "\n\n" + describeDesktopTasks()

    /** Headless runs: running, queued, and the last few finished (kept in memory, so cleared on restart). */
    private fun describeHeadless(): String {
        val now = System.currentTimeMillis()
        val (active, done) = synchronized(runs) { runs.filterNot { it.job.isReset } to finished.toList() }
        val lines = mutableListOf("Headless:")
        if (active.isEmpty()) lines += "💤 Idle"
        active.forEach { run ->
            val started = run.startedAt
            lines += if (started != null) "⏳ Running for ${formatDuration(now - started)}: ${preview(run.job)}"
            else "📥 Queued: ${preview(run.job)}"
        }
        done.forEach {
            lines += "${it.outcome.icon} ${CLOCK.format(java.time.Instant.ofEpochMilli(it.endedAt))}, took ${formatDuration(it.durationMs)}: ${preview(it.job)}"
        }
        return lines.joinToString("\n")
    }

    private fun describeDesktopTasks(): String {
        val tasks = File(tasksDir).listFiles { f -> f.isDirectory }?.mapNotNull { task(it.name) }.orEmpty()
        if (tasks.isEmpty()) return "No tasks registered. Start one from a desktop session with /away."
        return tasks.sortedBy { it.tag }.joinToString("\n", prefix = "Tasks:\n") { task ->
            val meta = task.meta()
            val mode = meta.getProperty("mode") ?: "desktop"
            val seen = task.minutesSinceHeartbeat()?.let { "seen $it min ago" } ?: "never checked in"
            val title = meta.getProperty("title")?.let { " — $it" } ?: ""
            "#${task.tag} [$mode, $seen]$title"
        }
    }

    // ---------------------------------------------------------------- headless Claude

    /** Queues a headless job and confirms on Wire straight away, so the owner knows it was picked up. */
    private suspend fun enqueue(userSession: UserSessionScope, jobs: Channel<Run>, job: Job) {
        val run = synchronized(runs) {
            Run(job, queued = runs.any { !it.job.isReset }).also { runs.addLast(it) }
        }
        if (!job.isReset) {
            val prefix = job.tag?.let { "#$it " } ?: ""
            val ahead = synchronized(runs) { runs.count { it !== run && !it.job.isReset } }
            reply(
                userSession, job.conversationId,
                if (ahead == 0) "$prefix⏳ Working on it…" else "$prefix📥 Queued, $ahead ahead of it. I'll say when it starts."
            )
        }
        jobs.send(run)
    }

    private suspend fun runHeadless(userSession: UserSessionScope, run: Run) {
        try {
            runHeadlessJob(userSession, run)
        } finally {
            synchronized(runs) { runs.remove(run) }
        }
    }

    private suspend fun runHeadlessJob(userSession: UserSessionScope, run: Run) {
        val job = run.job
        val task = job.tag?.let { task(it) }
        val prefix = task?.let { "#${it.tag} " } ?: ""
        val conversationKey = "session.${job.conversationId.value}"

        if (job.isReset) {
            state.remove(conversationKey); saveState()
            reply(userSession, job.conversationId, "🧹 Started a new Claude session.")
            return
        }

        val meta = task?.meta()
        val sessionId = if (task != null) meta?.getProperty("session_id") else state.getProperty(conversationKey)
        val cwd = meta?.getProperty("cwd")?.takeIf { File(it).isDirectory } ?: workdir

        val forTask = task?.let { " for #${it.tag}" } ?: ""
        log("Running Claude$forTask (${job.text.length} chars)")
        val startedAt = System.currentTimeMillis()
        run.startedAt = startedAt
        if (run.queued) reply(userSession, job.conversationId, "$prefix⏳ Starting now: ${preview(job)}")
        // Takeovers continue a desktop session, so they run as this user with --claude.
        // Fresh headless runs use --headless-claude when it is set.
        val bin = if (task == null) headlessClaudeBin ?: claudeBin else claudeBin
        var result = runClaude(job.text, sessionId, cwd, bin)
        var note = ""
        if (task == null && sessionId != null && result.failed) {
            // Typically the stored session can't be resumed (for example after switching the headless user).
            log("Resuming session failed; retrying with a fresh session")
            state.remove(conversationKey); saveState()
            result = runClaude(job.text, null, cwd, bin)
            if (!result.failed) note = "🧹 The previous session couldn't be resumed, so this started a new one.\n\n"
        }
        val endedAt = System.currentTimeMillis()
        log("Finished Claude$forTask in ${formatDuration(endedAt - startedAt)}: ${result.outcome.label}")
        synchronized(runs) {
            finished.addFirst(FinishedRun(job, endedAt, endedAt - startedAt, result.outcome))
            while (finished.size > FINISHED_TO_SHOW) finished.removeLast()
        }

        result.sessionId?.let { newId ->
            if (task != null && meta != null) task.saveMeta(meta.apply { setProperty("session_id", newId) })
            else { state.setProperty(conversationKey, newId); saveState() }
        }
        reply(userSession, job.conversationId, prefix + note + result.text)
    }

    /** [failed] means claude exited without a usable JSON result (not a timeout, not an error answer). */
    private data class ClaudeResult(val text: String, val sessionId: String?, val outcome: Outcome = Outcome.OK) {
        val failed: Boolean get() = outcome == Outcome.FAILED
    }

    private suspend fun runClaude(prompt: String, sessionId: String?, cwd: String, bin: String): ClaudeResult = withContext(Dispatchers.IO) {
        val cmd = mutableListOf(bin, "-p", "--output-format", "json")
        if (sessionId != null) cmd += listOf("--resume", sessionId)
        cmd += claudeArgs

        val stderrLog = File("$HOME/.kalium/claude-stderr.log").also { it.parentFile.mkdirs() }
        val process = ProcessBuilder(cmd)
            .directory(File(cwd))
            .redirectError(ProcessBuilder.Redirect.appendTo(stderrLog))
            .start()

        // The prompt goes in through stdin, never through a shell.
        process.outputStream.bufferedWriter().use { it.write(prompt) }
        val output = StringBuilder()
        val reader = Thread { output.append(process.inputStream.bufferedReader().readText()) }.apply { start() }

        if (!process.waitFor(timeoutMinutes.toLong(), TimeUnit.MINUTES)) {
            // SIGTERM first: when claude runs as another user through sudo, sudo passes it on,
            // while SIGKILL would only kill sudo and leave claude running.
            process.destroy()
            if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly()
            reader.join(TimeUnit.SECONDS.toMillis(5))
            return@withContext ClaudeResult("⌛ Claude didn't finish within $timeoutMinutes minutes, so I stopped it.", sessionId, Outcome.TIMEOUT)
        }
        reader.join()

        val raw = output.toString().trim()
        try {
            val obj = json.parseToJsonElement(raw).jsonObject
            val text = obj["result"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "(Claude returned no text)"
            val isError = obj["is_error"]?.jsonPrimitive?.booleanOrNull ?: false
            ClaudeResult(
                if (isError) "⚠️ $text" else text,
                obj["session_id"]?.jsonPrimitive?.contentOrNull ?: sessionId,
                if (isError) Outcome.ERROR else Outcome.OK
            )
        } catch (e: Exception) {
            log("Could not parse Claude output (exit ${process.exitValue()}): ${raw.take(300)}")
            ClaudeResult("⚠️ Claude failed (exit ${process.exitValue()}). Details are in ~/.kalium/claude-stderr.log on the Mini.", sessionId, Outcome.FAILED)
        }
    }

    // ---------------------------------------------------------------- outbox and sending

    private suspend fun watchOutbox(userSession: UserSessionScope, conversationId: ConversationId) {
        val dir = File(outboxDir).apply { mkdirs() }
        val sent = File(dir, "sent").apply { mkdirs() }
        log("Watching outbox ${dir.path}")
        while (true) {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") }
                ?.sortedBy { it.name }
                ?.forEach { file ->
                    val text = file.readText().trim()
                    if (text.isNotEmpty()) {
                        log("Sending outbox message ${file.name}")
                        reply(userSession, conversationId, text)
                        leadingTag(text)?.let { tag ->
                            if (stripTag(text).startsWith("❓")) pendingQuestion = tag to System.currentTimeMillis()
                        }
                    }
                    file.renameTo(File(sent, file.name))
                }
            delay(OUTBOX_POLL_MS)
        }
    }

    private suspend fun reply(userSession: UserSessionScope, conversationId: ConversationId, text: String) {
        // Keep the task tag at the start of every chunk so quote-replies to any part still route correctly.
        val tag = leadingTag(text)
        val chunks = text.chunked(MAX_MESSAGE_CHARS)
        chunks.forEachIndexed { index, chunk ->
            val body = if (index > 0 && tag != null) "#$tag $chunk" else chunk
            when (val result = userSession.messages.sendTextMessage(conversationId, body)) {
                is MessageOperationResult.Success -> Unit
                else -> log("Sending failed: $result")
            }
        }
    }

    // ---------------------------------------------------------------- plumbing

    private suspend fun openStoredSession(): UserSessionScope {
        val accountInfo = coreLogic.globalScope { session.currentSession() }.let {
            when (it) {
                is CurrentSessionResult.Success -> it.accountInfo
                else -> throw PrintMessage("No saved session. Run `login --persistent` once first to sign in the bot account.")
            }
        }
        if (accountInfo is AccountInfo.Invalid) {
            log("Wire session is invalid (${accountInfo.logoutReason}). Sign the bot in again with `login --persistent`.")
            delay(INVALID_SESSION_PAUSE_MS)
            exitProcess(EXIT_SESSION_INVALID)
        }
        return coreLogic.getSessionScope(accountInfo.userId)
    }

    /** Exits when the Wire session is logged out or expires, instead of idling deaf. */
    private fun CoroutineScope.watchSession() = launch {
        coreLogic.globalScope { session.currentSessionFlow() }.collect { result ->
            val info = (result as? CurrentSessionResult.Success)?.accountInfo
            if (info == null || info is AccountInfo.Invalid) {
                val reason = (info as? AccountInfo.Invalid)?.logoutReason ?: result
                log("Wire session ended ($reason). Sign the bot in again with `login --persistent`, then restart the bridge.")
                exitProcess(EXIT_SESSION_INVALID)
            }
        }
    }

    private fun parseId(raw: String): ConversationId {
        val parts = raw.trim().split("@")
        if (parts.size != 2) throw PrintMessage("IDs must look like <uuid>@<domain>, got: $raw")
        return ConversationId(parts[0], parts[1])
    }

    private fun loadState() {
        File(stateFile).takeIf { it.exists() }?.inputStream()?.use { state.load(it) }
    }

    @Synchronized
    private fun saveState() {
        File(stateFile).apply { parentFile.mkdirs() }.outputStream().use { state.store(it, "wire-claude bridge state") }
    }

    private fun preview(job: Job): String {
        val oneLine = job.text.replace(Regex("\\s+"), " ").trim()
        val short = if (oneLine.length > PREVIEW_CHARS) oneLine.take(PREVIEW_CHARS - 1) + "…" else oneLine
        return (job.tag?.let { "#$it " } ?: "") + "“$short”"
    }

    private fun formatDuration(ms: Long): String {
        val s = ms / 1000
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m ${s % 60}s"
            else -> "${s / 3600}h ${s % 3600 / 60}m"
        }
    }

    private fun log(message: String) = echo("${LocalDateTime.now().withNano(0)}  $message")

    private companion object {
        val HOME: String = CLIApplication.HOME_DIRECTORY
        val TAG = Regex("^#([A-Za-z0-9][A-Za-z0-9_-]{0,40})(?=\\s|$)")
        const val FINISHED_TO_SHOW = 3
        const val PREVIEW_CHARS = 40
        val CLOCK: java.time.format.DateTimeFormatter =
            java.time.format.DateTimeFormatter.ofPattern("HH:mm").withZone(java.time.ZoneId.systemDefault())
        const val EXIT_SESSION_INVALID = 3
        /** Pause before exiting on a dead session, so launchd's KeepAlive doesn't restart-loop every 30 s. */
        const val INVALID_SESSION_PAUSE_MS = 15 * 60_000L
        const val MAX_MESSAGE_CHARS = 4_000
        const val OUTBOX_POLL_MS = 2_000L
        const val QUESTION_WINDOW_MINUTES = 120L
        val HELP = """
            Send any text to talk to Claude (headless, on the Mini).
            After a task asks ❓, just reply: your next message goes to that task.
            Or quote-reply a #task message, or start with #task, to talk to a task running in the desktop app.
            /h <text> — talk to headless Claude even while a task is waiting
            /tasks — headless runs (running, queued, last 3) and tasks with whether their sessions are alive
            #task /takeover — continue a task headless if its desktop session is gone
            /new — start a fresh headless session
            /ping — check the bridge is alive
        """.trimIndent()
    }
}
