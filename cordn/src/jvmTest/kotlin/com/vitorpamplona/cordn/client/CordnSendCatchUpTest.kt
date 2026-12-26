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

import com.vitorpamplona.cordn.spec01GroupMetadata.CordnGroupMetadata
import com.vitorpamplona.mls.messages.KeyPackageBundle
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A send reads the group to its end before it seals, unless a live stream just proved it
 * current, and sends nothing when that read fails: what Staircase's `sendLocked` does.
 *
 * Without it a device seals at the last epoch it read, and a member added since cannot open
 * the message.
 */
@OptIn(ExperimentalEncodingApi::class, ExperimentalCoroutinesApi::class)
class CordnSendCatchUpTest {
    private val gid = "5e1f0f6a-2a3e-4f2c-9a1d-7c6b5e4d3a21"
    private val coordinatorKey = "cc".repeat(32)
    private val alice = NostrSignerInternal(KeyPair())
    private val bob = NostrSignerInternal(KeyPair())
    private val carol = NostrSignerInternal(KeyPair())
    private val config = CoordinatorConfig(coordinatorKey, listOf(RelayUrlNormalizer.normalizeOrNull("wss://relay.example.com")!!), origin = CoordinatorConfig.Origin.DEFAULT)
    private var now = 1_757_000_000L

    private suspend fun seed(
        coordinator: FakeCoordinator,
        who: NostrSignerInternal,
    ): KeyPackageBundle {
        val keys = CordnKeyPackages(who.pubKey, FakeCoordinator(who.pubKey), InMemoryCordnKeyPackageStore())
        val bundle = keys.bundleFor(keys.publishNew().keyPackageRef)!!
        val base64 = Base64.encode(bundle.keyPackage.toTlsBytes())
        val ref = bundle.keyPackage.reference().toHexKey()
        val content = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"kp_publish","arguments":{"kp_ref":"$ref","kp_64":"$base64"}}}"""
        val event: Event = who.sign(EventTemplate(1_757_000_000L, 25910, arrayOf(arrayOf("p", coordinatorKey)), content))
        coordinator.seedKeyPackage(FakeCoordinator.StoredKeyPackage(who.pubKey, ref, base64, event))
        return bundle
    }

    private fun manager(
        who: NostrSignerInternal,
        coordinator: FakeCoordinator,
    ) = CordnGroupManager(who.pubKey, config, coordinator, InMemoryCordnGroupStore(), clock = { now })

    private class Members(
        val coordinator: FakeCoordinator,
        val alice: CordnGroupManager,
        val bobView: FakeCoordinator,
        val bob: CordnGroupManager,
        val carolBundle: KeyPackageBundle,
    )

    /** Alice's group with Bob in it, both current, and Carol's KeyPackage on the coordinator. */
    private suspend fun aliceAndBob(): Members {
        val coordinator = FakeCoordinator(callerPubKey = alice.pubKey)
        val bobBundle = seed(coordinator, bob)
        val carolBundle = seed(coordinator, carol)
        val aliceManager = manager(alice, coordinator)
        aliceManager.createGroup(gid, CordnGroupMetadata(name = "Catch up", adminPubkeys = listOf(alice.pubKey)))
        aliceManager.invite(gid, bob.pubKey)
        val bobView = coordinator.viewAs(bob.pubKey)
        val bobManager = manager(bob, bobView)
        bobManager.joinPendingWelcomes({ bobBundle })
        bobManager.catchUp { }
        return Members(coordinator, aliceManager, bobView, bobManager, carolBundle)
    }

    @Test
    fun `a send reads the group first, so a member added since can open it`() =
        runTest {
            val m = aliceAndBob()
            m.alice.invite(gid, carol.pubKey)
            val aliceEpoch = m.alice.group(gid)!!.epoch
            assertTrue(m.bob.group(gid)!!.epoch < aliceEpoch, "Bob has not read Carol's add yet")

            m.bob.send(gid, "hi carol")

            assertEquals(aliceEpoch, m.bob.group(gid)!!.epoch, "Bob read the add before he sealed")
            val carolManager = manager(carol, m.coordinator.viewAs(carol.pubKey))
            carolManager.joinPendingWelcomes({ m.carolBundle })
            val delivered = mutableListOf<CordnGroupManager.Delivery>()
            carolManager.catchUp { delivered += it }
            assertEquals(
                listOf("hi carol"),
                delivered.filterIsInstance<CordnGroupManager.Delivery.Message>().map { it.received.envelope.content },
                "got ${delivered.map { it::class.simpleName }}",
            )
        }

    @Test
    fun `a send whose catch-up fails sends nothing`() =
        runTest {
            val m = aliceAndBob()
            m.alice.invite(gid, carol.pubKey)
            val before = m.coordinator.posted(gid).size

            m.bobView.failNext = 1
            val e = assertFailsWith<CordnGroupException> { m.bob.send(gid, "sealed at a stale epoch") }

            assertEquals(CordnGroupException.Reason.CATCH_UP_FAILED, e.reason)
            assertEquals(before, m.coordinator.posted(gid).size, "nothing was posted")
        }

    @Test
    fun `a send whose catch-up does not answer in time sends nothing`() =
        runTest {
            val m = aliceAndBob()
            val before = m.coordinator.posted(gid).size

            m.bobView.fetchDelayMs = 60_000
            val e = assertFailsWith<CordnGroupException> { m.bob.send(gid, "too slow") }

            assertEquals(CordnGroupException.Reason.CATCH_UP_FAILED, e.reason)
            assertEquals(before, m.coordinator.posted(gid).size, "nothing was posted")
        }

    @Test
    fun `a live stream that just delivered lets a send skip the catch-up, and only for a moment`() =
        runTest {
            val m = aliceAndBob()
            m.alice.send(gid, "hello")
            val open = CompletableDeferred<Unit>()
            m.bobView.holdSubscription = open
            val stream = launch { m.bob.subscribe(60_000) { } }
            runCurrent()
            assertTrue(m.bob.isLive(gid), "the stream delivered Alice's message just now")

            val fetches = m.bobView.calls.count { it == "msg_fetch_many" }
            m.bob.send(gid, "straight out")
            assertEquals(fetches, m.bobView.calls.count { it == "msg_fetch_many" }, "no fetch while live")

            now += CordnGroupManager.LIVE_WINDOW_SECONDS
            assertTrue(!m.bob.isLive(gid), "a quiet stream is not evidence of being current")
            m.bob.send(gid, "after a pause")
            assertTrue(m.bobView.calls.count { it == "msg_fetch_many" } > fetches, "a quiet stream fetches first")

            open.complete(Unit)
            stream.join()
            assertTrue(!m.bob.isLive(gid), "a closed stream is never live")
        }

    @Test
    fun `a coordinator that never lists its tools does not hold the stream back`() =
        runTest {
            val m = aliceAndBob()
            m.bobView.holdToolList = CompletableDeferred()
            val open = CompletableDeferred<Unit>()
            m.bobView.holdSubscription = open
            val stream = launch { m.bob.subscribe(60_000) { } }
            advanceTimeBy(CordnGroupManager.LIVE_TOOLS_WAIT_MS + 1)
            runCurrent()
            assertTrue("msg_sub_many" in m.bobView.calls, "the stream opened without waiting for tools/list")
            open.complete(Unit)
            stream.join()
        }
}
