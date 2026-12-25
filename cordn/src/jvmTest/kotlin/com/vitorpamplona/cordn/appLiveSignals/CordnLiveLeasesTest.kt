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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
}
