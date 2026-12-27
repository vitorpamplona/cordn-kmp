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

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.utils.concurrent.PlatformLock
import com.vitorpamplona.quartz.utils.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Who is online and who is typing in each group, from the live signals heard, as leases in
 * memory only (draft `live-signals.md` §5; Staircase's `docs/live-signals.md`, "Leases").
 *
 * - A lease runs from the moment a signal arrives here, on [clock]; `created_at` is never used.
 * - A renewal restarts it, `offline` and `stop` end it, silence ends it at [PRESENCE_LEASE] or
 *   [TYPING_LEASE].
 * - An envelope id already heard is not counted again.
 * - A member counts while any of its sessions holds a lease, and counts once. At most
 *   [MAX_SESSIONS] sessions are kept per member and group; another pushes out the oldest.
 * - Our own signals, from this session or a linked device, are never shown to us.
 */
class CordnLiveRoster(
    private val ownPubKey: HexKey,
    /** Seconds. */
    private val clock: () -> Long,
) {
    /** One group's live state at one moment. */
    data class Room(
        val online: Set<HexKey> = emptySet(),
        val typing: Set<HexKey> = emptySet(),
    )

    private class Lease(
        var presenceUntil: Long = 0,
        var typingUntil: Long = 0,
        var heardAt: Long = 0,
    )

    private val lock = PlatformLock()

    /** gid → member → session → lease. */
    private val leases = mutableMapOf<String, MutableMap<HexKey, LinkedHashMap<String, Lease>>>()

    private val seen = LinkedHashSet<HexKey>()

    private val _changes = MutableStateFlow(0L)

    /** Bumps on every signal that changed something: a screen re-reads [room] then, and on a tick for expiries. */
    val changes: StateFlow<Long> = _changes.asStateFlow()

    /** Takes [signal] in. False when it changed nothing (ours, a repeat, a kind we ignore). */
    fun accept(signal: CordnLiveSignal): Boolean {
        val state = signal.state ?: return false
        if (signal.pubKey == ownPubKey) return false
        val now = clock()
        val changed =
            lock.withLock {
                if (!seen.add(signal.id)) return@withLock false
                if (seen.size > MAX_SEEN) seen.remove(seen.first())
                val sessions = leases.getOrPut(signal.gid) { mutableMapOf() }.getOrPut(signal.pubKey) { LinkedHashMap() }
                val lease =
                    sessions.getOrPut(signal.session) {
                        if (sessions.size >= MAX_SESSIONS) sessions.minByOrNull { it.value.heardAt }?.key?.let { sessions.remove(it) }
                        Lease()
                    }
                lease.heardAt = now
                when (state) {
                    is CordnLiveState.Presence -> lease.presenceUntil = if (state.online) now + PRESENCE_LEASE else 0
                    is CordnLiveState.Typing -> lease.typingUntil = if (state.typing) now + TYPING_LEASE else 0
                    is CordnLiveState.Call -> return@withLock false
                }
                true
            }
        if (changed) _changes.value += 1
        return changed
    }

    /** [gid]'s live state now. */
    fun room(gid: String): Room {
        val now = clock()
        return lock.withLock {
            val members = leases[gid] ?: return@withLock Room()
            Room(
                online = members.filterValues { sessions -> sessions.values.any { it.presenceUntil > now } }.keys.toSet(),
                typing = members.filterValues { sessions -> sessions.values.any { it.typingUntil > now } }.keys.toSet(),
            )
        }
    }

    /** Forgets everything, as a paused sync does; the next heartbeats rebuild it. */
    fun clear() {
        lock.withLock {
            leases.clear()
            seen.clear()
        }
        _changes.value += 1
    }

    companion object {
        /** Seconds a presence lease lasts without renewal (renewed about every 30 s). */
        const val PRESENCE_LEASE = 90L

        /** Seconds a typing lease lasts without renewal (renewed about every 8 s). */
        const val TYPING_LEASE = 30L

        const val MAX_SESSIONS = 8

        private const val MAX_SEEN = 1024
    }
}
