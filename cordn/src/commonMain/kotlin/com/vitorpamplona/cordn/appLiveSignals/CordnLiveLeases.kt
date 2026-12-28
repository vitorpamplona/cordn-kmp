/*
 * Copyright (c) 2025 Vitor Pamplona
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to use,
 * copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the
 * Software, and to permit persons to whom the Software is furnished to do so,
 * subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS
 * FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN
 * AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION
 * WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package com.vitorpamplona.cordn.appLiveSignals

import com.vitorpamplona.quartz.utils.Log
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The live signals this device sends, as leases (Staircase's `docs/live-signals.md`, "Who is
 * typing" and "Who is online"): a screen takes or gives back a lease and never sends a signal
 * itself.
 *
 * - **Typing.** [typed] is fed the person's own edits of the message box and nothing else. The
 *   first one that leaves it non-empty says `start` at once; it is renewed every
 *   [TYPING_RENEW_MS] while edits keep coming, and says `stop` when the box empties, after
 *   [TYPING_IDLE_MS] with no edit, or on [stopTyping] (a send, leaving the chat). What is typed
 *   is never sent.
 * - **Presence.** [holdPresence] says `online` at once and every [PRESENCE_RENEW_MS];
 *   [releasePresence] says `offline` once.
 * - A closing state follows its opening one however fast the lease is given back: the posts of
 *   one lease go one at a time, and the closing one is sent only if the opening one went out.
 * - [send] is best effort: a signal that could not go is forgotten, and the next renewal says it.
 * - **Privacy.** [setShowTyping] and [setShowOnline] off send nothing of that kind and close a
 *   lease that is running (Staircase's "Show when I'm typing/online"). The screens hide others'
 *   signals too, which is the app's to do.
 * - **Foreground** (Staircase's "The foreground rule"): [setForeground] off says `stop` and
 *   `offline` where their opening states went out and sends nothing until on again. A typing lease
 *   is over for good; the presence held waits and says `online` again when the app comes back.
 * - **Rounds.** Presence posts go one every [PRESENCE_SPACING_MS], so twenty chats are a round of
 *   six seconds, never one burst.
 * - **Budget** (Staircase's, `docs/live-signals.md` "The budget"): at most [PER_MINUTE] posts a
 *   minute and [BURST] at once; presence leaves the last [RESERVE] to typing; a closing state may
 *   take the bucket [RESERVE] below empty so it is the last to be skipped. A skipped signal is
 *   forgotten, never queued.
 */
class CordnLiveLeases(
    private val scope: CoroutineScope,
    /** Unix ms, for the budget. */
    private val now: () -> Long = { TimeUtils.nowMillis() },
    /** The gap between two presence posts of these leases, so many chats are a round and never one burst. */
    private val presenceSpacingMs: Long = PRESENCE_SPACING_MS,
    private val send: suspend (gid: String, state: CordnLiveState) -> Boolean,
) {
    private inner class Lease(
        val gid: String,
    ) {
        /** One post of this lease at a time, so a closing state cannot overtake its opening one. */
        val posts = Mutex()

        /** Whether an opening state went out and its closing one is owed. */
        var open = false
        var job: Job? = null
        val edits = Channel<Unit>(Channel.CONFLATED)

        suspend fun post(state: CordnLiveState) {
            posts.withLock {
                val opening = state == CordnLiveState.Typing(true) || state == CordnLiveState.Presence(true)
                if (!opening && !open) return
                if (closed && opening) return
                if (!spend(opening, presence = state is CordnLiveState.Presence)) {
                    Log.d(TAG) { "live ${state.state} in ${gid.take(8)} skipped: over the budget" }
                    return
                }
                val went = runCatching { send(gid, state) }.getOrDefault(false)
                if (opening && went) open = true
                if (!opening) open = false
            }
        }
    }

    /** Every take and give-back, in the order the screen made them, so a stop cannot run before its start. */
    private val commands = Channel<() -> Unit>(Channel.UNLIMITED)
    private val typing = mutableMapOf<String, Lease>()
    private val presence = mutableMapOf<String, Lease>()

    init {
        scope.launch { for (command in commands) command() }
    }

    @kotlin.concurrent.Volatile
    private var closed = false

    @kotlin.concurrent.Volatile
    private var showTyping = true

    @kotlin.concurrent.Volatile
    private var showOnline = true

    @kotlin.concurrent.Volatile
    private var foreground = true

    /** One presence post at a time, [presenceSpacingMs] apart. */
    private val presencePacer = Mutex()

    /**
     * The chats whose presence the screens hold, said or not (off, or closed). Only the command
     * loop replaces it, and never changes a set in place: [presenceHeld] reads it from any thread.
     */
    @kotlin.concurrent.Volatile
    private var presenceWanted = emptySet<String>()

    // ---- the budget ----
    private var tokens = BURST.toDouble()
    private var refilledAt = Long.MIN_VALUE
    private val bucket = Mutex()

    private suspend fun spend(
        opening: Boolean,
        presence: Boolean,
    ): Boolean =
        bucket.withLock {
            val t = now()
            if (refilledAt == Long.MIN_VALUE) refilledAt = t
            tokens = minOf(BURST.toDouble(), tokens + (t - refilledAt) * PER_MINUTE / 60_000.0)
            refilledAt = t
            val floor =
                when {
                    !opening -> -RESERVE.toDouble()
                    presence -> RESERVE.toDouble()
                    else -> 0.0
                }
            if (tokens - 1 < floor) {
                false
            } else {
                tokens -= 1
                true
            }
        }

    /** "Show when I'm typing": off says `stop` where `start` was said, and nothing more until on. */
    fun setShowTyping(enabled: Boolean) {
        commands.trySend {
            showTyping = enabled
            if (!enabled) typing.keys.toList().forEach { close(typing.remove(it), CordnLiveState.Typing(false)) }
        }
    }

    /** "Show when I'm online": off says `offline` where `online` was said; on says `online` again in the chats held. */
    fun setShowOnline(enabled: Boolean) {
        commands.trySend {
            showOnline = enabled
            if (enabled) {
                presenceWanted.forEach { startPresence(it) }
            } else {
                presence.keys.toList().forEach { close(presence.remove(it), CordnLiveState.Presence(false)) }
            }
        }
    }

    /**
     * Whether the app is in front. Off says `stop` and `offline` where `start` and `online` went
     * out and holds everything back; on says `online` again in the chats held. Typing is not
     * resumed: a new edit starts it.
     */
    fun setForeground(inFront: Boolean) {
        commands.trySend {
            if (foreground == inFront) return@trySend
            foreground = inFront
            if (inFront) {
                presenceWanted.forEach { startPresence(it) }
            } else {
                typing.keys.toList().forEach { close(typing.remove(it), CordnLiveState.Typing(false)) }
                presence.keys.toList().forEach { close(presence.remove(it), CordnLiveState.Presence(false)) }
            }
        }
    }

    /** Whether these leases take the app to be in front ([setForeground]); applied in order with the other commands. */
    fun isForeground(): Boolean = foreground

    /** The chats whose presence is held, for a replacement to take over ([close]). Safe from any thread. */
    fun presenceHeld(): Set<String> = presenceWanted

    /**
     * Gives every lease back, saying its closing state, and sends nothing after: the manager this
     * posted through was replaced. [presenceHeld] still says which chats wanted presence.
     */
    fun close() {
        commands.trySend {
            closed = true
            typing.keys.toList().forEach { close(typing.remove(it), CordnLiveState.Typing(false)) }
            presence.keys.toList().forEach { close(presence.remove(it), CordnLiveState.Presence(false)) }
        }
    }

    /** The message box of [gid] changed by the person's own hand; [nonEmpty] is what it holds now. */
    fun typed(
        gid: String,
        nonEmpty: Boolean,
    ) {
        commands.trySend {
            if (closed || !showTyping || !foreground) return@trySend
            if (!nonEmpty) {
                close(typing.remove(gid), CordnLiveState.Typing(false))
                return@trySend
            }
            val running = typing[gid]
            if (running?.job?.isActive == true) {
                running.edits.trySend(Unit)
                return@trySend
            }
            val lease = Lease(gid)
            typing[gid] = lease
            lease.job =
                scope.launch {
                    // Not cancellable: once it may have gone out, its stop is owed.
                    withContext(NonCancellable) { lease.post(CordnLiveState.Typing(true)) }
                    val renew =
                        launch {
                            while (true) {
                                delay(TYPING_RENEW_MS)
                                lease.post(CordnLiveState.Typing(true))
                            }
                        }
                    while (withTimeoutOrNull(TYPING_IDLE_MS) { lease.edits.receive() } != null) {
                        // each edit restarts the idle wait
                    }
                    renew.cancelAndJoin()
                    lease.post(CordnLiveState.Typing(false))
                }
        }
    }

    /** Gives back [gid]'s typing lease: a send, leaving the chat, the app leaving the front. */
    fun stopTyping(gid: String) {
        commands.trySend { close(typing.remove(gid), CordnLiveState.Typing(false)) }
    }

    /** Says `online` in [gid] now and every [PRESENCE_RENEW_MS] until [releasePresence]. */
    fun holdPresence(gid: String) {
        commands.trySend {
            presenceWanted += gid
            startPresence(gid)
        }
    }

    /** Starts [gid]'s presence lease if it may run and is not running. On the command loop. */
    private fun startPresence(gid: String) {
        run {
            if (closed || !showOnline || !foreground) return
            if (presence[gid]?.job?.isActive == true) return
            val lease = Lease(gid)
            presence[gid] = lease
            lease.job =
                scope.launch {
                    while (true) {
                        presencePacer.withLock {
                            withContext(NonCancellable) { lease.post(CordnLiveState.Presence(true)) }
                            delay(presenceSpacingMs)
                        }
                        delay(PRESENCE_RENEW_MS - presenceSpacingMs)
                    }
                }
        }
    }

    /** Gives back [gid]'s presence lease, saying `offline` if `online` went out. */
    fun releasePresence(gid: String) {
        commands.trySend {
            presenceWanted -= gid
            close(presence.remove(gid), CordnLiveState.Presence(false))
        }
    }

    /** Ends [lease] and, once its opening post is answered, sends [closing] if that one went out. */
    private fun close(
        lease: Lease?,
        closing: CordnLiveState,
    ) {
        lease ?: return
        scope.launch {
            lease.job?.cancelAndJoin()
            withContext(NonCancellable) { lease.post(closing) }
        }
    }

    companion object {
        const val TYPING_RENEW_MS = 8_000L
        const val TYPING_IDLE_MS = 5_000L
        const val PRESENCE_RENEW_MS = 30_000L

        /** Staircase's 300 ms between two room presence posts. */
        const val PRESENCE_SPACING_MS = 300L

        /** Live posts a minute to one coordinator: half of newlay's 120, the rest for real messages. */
        const val PER_MINUTE = 60

        /** The most at once. */
        const val BURST = 24

        /** Kept from presence for typing, and what a closing state may borrow. */
        const val RESERVE = 4

        private const val TAG = "CordnLiveLeases"
    }
}
