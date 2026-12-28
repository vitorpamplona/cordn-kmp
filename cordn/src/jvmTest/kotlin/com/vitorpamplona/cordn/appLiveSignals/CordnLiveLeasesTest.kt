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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals

/** The leases [CordnLiveLeases] keeps for what this device says, in virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class CordnLiveLeasesTest {
    private val gid = "g"

    @Test
    fun `typing says start once, renews while edits come, and stops when they stop`() =
        runTest {
            val sent = mutableListOf<String>()
            val leases =
                CordnLiveLeases(backgroundScope) { _, state ->
                    sent += state.state
                    true
                }

            leases.typed(gid, nonEmpty = true)
            runCurrent()
            assertEquals(listOf("start"), sent)

            // Edits every 2 s for 10 s: one renewal at 8 s, no signal per keystroke.
            repeat(5) {
                advanceTimeBy(2_000)
                leases.typed(gid, nonEmpty = true)
                runCurrent()
            }
            assertEquals(listOf("start", "start"), sent)

            // 5 s with no edit ends it.
            advanceTimeBy(CordnLiveLeases.TYPING_IDLE_MS + 1)
            runCurrent()
            assertEquals(listOf("start", "start", "stop"), sent)
        }

    @Test
    fun `an emptied box or a send stops at once, and a stop follows its start however fast`() =
        runTest {
            val sent = mutableListOf<String>()
            val leases =
                CordnLiveLeases(backgroundScope) { _, state ->
                    sent += state.state
                    true
                }

            leases.typed(gid, nonEmpty = true)
            leases.stopTyping(gid)
            runCurrent()
            assertEquals(listOf("start", "stop"), sent)

            leases.typed(gid, nonEmpty = true)
            runCurrent()
            leases.typed(gid, nonEmpty = false)
            runCurrent()
            assertEquals(listOf("start", "stop", "start", "stop"), sent)
        }

    @Test
    fun `no stop is owed for a start that did not go`() =
        runTest {
            val sent = mutableListOf<String>()
            val leases =
                CordnLiveLeases(backgroundScope) { _, state ->
                    sent += state.state
                    false
                }

            leases.typed(gid, nonEmpty = true)
            runCurrent()
            leases.stopTyping(gid)
            runCurrent()
            assertEquals(listOf("start"), sent)
        }

    @Test
    fun `presence says online now and every 30 s, and offline once on release`() =
        runTest {
            val sent = mutableListOf<String>()
            val leases =
                CordnLiveLeases(backgroundScope) { _, state ->
                    sent += state.state
                    true
                }

            leases.holdPresence(gid)
            runCurrent()
            advanceTimeBy(CordnLiveLeases.PRESENCE_RENEW_MS + 1)
            runCurrent()
            leases.releasePresence(gid)
            leases.releasePresence(gid)
            runCurrent()
            assertEquals(listOf("online", "online", "offline"), sent)
        }

    @Test
    fun `with typing off nothing is said, and turning it off stops a running lease`() =
        runTest {
            val sent = mutableListOf<String>()
            val leases =
                CordnLiveLeases(backgroundScope) { _, state ->
                    sent += state.state
                    true
                }
            leases.typed(gid, nonEmpty = true)
            runCurrent()
            leases.setShowTyping(false)
            runCurrent()
            assertEquals(listOf("start", "stop"), sent)

            leases.typed(gid, nonEmpty = true)
            advanceTimeBy(CordnLiveLeases.TYPING_RENEW_MS * 2)
            runCurrent()
            assertEquals(listOf("start", "stop"), sent, "nothing while off")
        }

    @Test
    fun `with presence off nothing is said, and turning it back on says online again`() =
        runTest {
            val sent = mutableListOf<String>()
            val leases =
                CordnLiveLeases(backgroundScope) { _, state ->
                    sent += state.state
                    true
                }
            leases.setShowOnline(false)
            leases.holdPresence(gid)
            advanceTimeBy(CordnLiveLeases.PRESENCE_RENEW_MS * 2)
            runCurrent()
            assertEquals(emptyList(), sent, "nothing while off")

            leases.setShowOnline(true)
            runCurrent()
            assertEquals(listOf("online"), sent)
            leases.setShowOnline(false)
            runCurrent()
            assertEquals(listOf("online", "offline"), sent)
        }

    @Test
    fun `closed leases say their closing states and post nothing after`() =
        runTest {
            val sent = mutableListOf<String>()
            val leases =
                CordnLiveLeases(backgroundScope) { _, state ->
                    sent += state.state
                    true
                }
            leases.holdPresence(gid)
            runCurrent()
            leases.close()
            runCurrent()
            assertEquals(listOf("online", "offline"), sent)
            assertEquals(setOf(gid), leases.presenceHeld(), "what a replacement takes over")
            advanceTimeBy(CordnLiveLeases.PRESENCE_RENEW_MS * 3)
            leases.typed(gid, nonEmpty = true)
            runCurrent()
            assertEquals(listOf("online", "offline"), sent, "nothing after close")
        }

    @Test
    fun `the budget skips signals past sixty a minute and keeps room for closing states`() =
        runTest {
            var posts = 0
            val leases =
                CordnLiveLeases(backgroundScope, now = { testScheduler.currentTime }, presenceSpacingMs = 0) { _, _ ->
                    posts++
                    true
                }
            // Forty chats at once: presence stops at the burst less the reserve.
            repeat(40) { leases.holdPresence("g$it") }
            runCurrent()
            assertEquals(CordnLiveLeases.BURST - CordnLiveLeases.RESERVE, posts)
            // Typing still finds room.
            leases.typed("g0", nonEmpty = true)
            runCurrent()
            assertEquals(CordnLiveLeases.BURST - CordnLiveLeases.RESERVE + 1, posts)
        }

    @Test
    fun `leaving the front says stop and offline, and coming back says online again but not typing`() =
        runTest {
            val sent = mutableListOf<String>()
            val leases =
                CordnLiveLeases(backgroundScope) { _, state ->
                    sent += state.state
                    true
                }
            leases.holdPresence(gid)
            leases.typed(gid, nonEmpty = true)
            runCurrent()
            assertEquals(listOf("online", "start"), sent)

            leases.setForeground(false)
            runCurrent()
            assertEquals(false, leases.isForeground())
            assertEquals(setOf("stop", "offline"), sent.drop(2).toSet())
            assertEquals(setOf(gid), leases.presenceHeld(), "presence waits for the app to come back")

            // Nothing in the background: no renewal, no typing.
            leases.typed(gid, nonEmpty = true)
            advanceTimeBy(CordnLiveLeases.PRESENCE_RENEW_MS * 3)
            runCurrent()
            assertEquals(4, sent.size, "nothing while out of front: $sent")

            leases.setForeground(true)
            runCurrent()
            assertEquals("online", sent.last())
            assertEquals(5, sent.size, "typing is not resumed: $sent")
        }

    @Test
    fun `presence goes out in rounds, one post every 300 ms`() =
        runTest {
            val at = mutableListOf<Long>()
            val leases =
                CordnLiveLeases(backgroundScope, now = { testScheduler.currentTime }) { _, _ ->
                    at += testScheduler.currentTime
                    true
                }
            repeat(5) { leases.holdPresence("g$it") }
            runCurrent()
            assertEquals(1, at.size, "one at a time, not a burst")
            advanceTimeBy(CordnLiveLeases.PRESENCE_SPACING_MS * 4 + 1)
            runCurrent()
            assertEquals(listOf(0L, 300L, 600L, 900L, 1200L), at)
            // The renewals keep the same spacing, every 30 s.
            advanceTimeBy(CordnLiveLeases.PRESENCE_RENEW_MS)
            runCurrent()
            assertEquals(listOf(30_000L, 30_300L, 30_600L, 30_900L, 31_200L), at.drop(5))
        }

    @Test
    fun `the presence held can be read while chats are taken and given back`() =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + Job())
            try {
                val leases = CordnLiveLeases(scope) { _, _ -> true }
                val last = "last"
                repeat(2_000) { leases.holdPresence("g$it") }
                repeat(2_000) { leases.releasePresence("g$it") }
                leases.holdPresence(last)
                // Real threads: the commands above are applied while this one reads.
                withTimeout(30_000) {
                    while (leases.presenceHeld() != setOf(last)) yield()
                }
            } finally {
                scope.cancel()
            }
        }
}
