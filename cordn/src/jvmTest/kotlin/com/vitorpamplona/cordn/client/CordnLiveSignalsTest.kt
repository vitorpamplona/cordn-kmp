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
package com.vitorpamplona.cordn.client

import com.vitorpamplona.cordn.appLiveSignals.CordnLiveKinds
import com.vitorpamplona.cordn.appLiveSignals.CordnLiveState
import com.vitorpamplona.cordn.spec01GroupMetadata.CordnGroupMetadata
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Live signals (typing, presence) over the real transport and [com.vitorpamplona.cordn.fixture.CordnFixtureCoordinator]:
 * gated on the coordinator naming `msg_post_live` in `tools/list`, so nothing changes against one
 * that does not.
 */
@OptIn(ExperimentalEncodingApi::class)
class CordnLiveSignalsTest : CordnTransportHarness() {
    private val gid = "7a1f0f6a-2a3e-4f2c-9a1d-7c6b5e4d3a21"

    private suspend fun aliceAndBob(): Pair<Account, Account> {
        val alice = Account()
        val bob = Account()
        val published = driving { bob.keyPackages.publishNew() }
        val bundle = bob.keyPackages.bundleFor(published.keyPackageRef)!!
        alice.manager.createGroup(gid, CordnGroupMetadata(name = "Live", adminPubkeys = listOf(alice.pubKey)))
        driving { alice.manager.invite(gid, bob.pubKey) }
        driving { bob.manager.joinPendingWelcomes({ bundle }) }
        driving { bob.manager.catchUp { } }
        return alice to bob
    }

    @Test
    fun `typing and presence reach the other member over a live stream`() =
        runTest {
            coordinator.liveSignals = true
            val (alice, bob) = aliceAndBob()

            assertTrue(driving { alice.manager.sendLive(gid, CordnLiveState.Typing(true)) })
            assertTrue(driving { alice.manager.sendLive(gid, CordnLiveState.Presence(true)) })
            assertEquals(2, coordinator.livePosts.size)
            assertTrue(coordinator.livePosts.none { it.toString().contains("start") || it.toString().contains(alice.pubKey) }, "the frame is sealed")

            driving { bob.manager.subscribe(5_000) { } }

            val sub = coordinator.calls.last { it.method == "msg_sub_many" }
            assertEquals("true", sub.arguments["include_live"]?.jsonPrimitive?.content)
            val room = bob.manager.liveRoster.room(gid)
            assertEquals(setOf(alice.pubKey), room.typing)
            assertEquals(setOf(alice.pubKey), room.online)
            assertTrue(bob.manager.storedMessages(gid).none { CordnLiveKinds.isLive(it.envelope.kind) }, "nothing live is stored")

            // A stop ends the lease at once.
            driving { alice.manager.sendLive(gid, CordnLiveState.Typing(false)) }
            driving { bob.manager.subscribe(5_000) { } }
            assertTrue(
                bob.manager.liveRoster
                    .room(gid)
                    .typing
                    .isEmpty(),
            )
        }

    @Test
    fun `against a coordinator without live signals nothing is posted and nothing is asked`() =
        runTest {
            val (alice, bob) = aliceAndBob()

            assertFalse(driving { alice.manager.sendLive(gid, CordnLiveState.Typing(true)) })
            driving { bob.manager.subscribe(5_000) { } }

            assertTrue(coordinator.calls.none { it.method == "msg_post_live" }, "nothing posted")
            val sub = coordinator.calls.last { it.method == "msg_sub_many" }
            assertFalse("include_live" in sub.arguments, "a coordinator without live signals must not see include_live")
        }

    @Test
    fun `a signal from a non-member or under another group's key is dropped`() =
        runTest {
            coordinator.liveSignals = true
            val (alice, bob) = aliceAndBob()
            val stranger = Account()
            stranger.manager.createGroup(gid, CordnGroupMetadata(name = "Same gid, other group"))

            assertTrue(driving { stranger.manager.sendLive(gid, CordnLiveState.Typing(true)) })
            driving { bob.manager.subscribe(5_000) { } }

            assertTrue(
                bob.manager.liveRoster
                    .room(gid)
                    .typing
                    .isEmpty(),
                "sealed under another group's key",
            )
            assertTrue(
                alice.pubKey !in
                    bob.manager.liveRoster
                        .room(gid)
                        .online,
            )
        }
}
