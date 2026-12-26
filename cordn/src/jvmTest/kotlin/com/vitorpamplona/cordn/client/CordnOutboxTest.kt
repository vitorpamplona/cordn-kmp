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
import com.vitorpamplona.cordn.spec02Envelopes.CordnDeliveredMessage
import com.vitorpamplona.mls.messages.KeyPackageBundle
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Held sends wait and go by themselves (Staircase's outbox): [CordnOutbox]. */
@OptIn(ExperimentalEncodingApi::class)
class CordnOutboxTest {
    private val gid = "0b7f1e2d-3c4b-4a59-8e7f-6d5c4b3a2918"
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
        store: CordnGroupStore = InMemoryCordnGroupStore(),
    ) = CordnGroupManager(who.pubKey, config, coordinator, store, clock = { now })

    private class Pair2(
        val coordinator: FakeCoordinator,
        val alice: CordnGroupManager,
        val bobView: FakeCoordinator,
        val bob: CordnGroupManager,
        val bobStore: CordnGroupStore,
    )

    private suspend fun aliceAndBob(): Pair2 {
        val coordinator = FakeCoordinator(callerPubKey = alice.pubKey)
        val bobBundle = seed(coordinator, bob)
        val aliceManager = manager(alice, coordinator)
        aliceManager.createGroup(gid, CordnGroupMetadata(name = "Outbox", adminPubkeys = listOf(alice.pubKey)))
        aliceManager.invite(gid, bob.pubKey)
        val bobView = coordinator.viewAs(bob.pubKey)
        val bobStore = InMemoryCordnGroupStore()
        val bobManager = manager(bob, bobView, bobStore)
        bobManager.joinPendingWelcomes({ bobBundle })
        bobManager.catchUp { }
        return Pair2(coordinator, aliceManager, bobView, bobManager, bobStore)
    }

    private fun outbox(
        scope: CoroutineScope,
        manager: CordnGroupManager,
        store: CordnOutboxStore = InMemoryCordnOutboxStore(),
    ) = CordnOutbox(store, scope, bob.pubKey, { manager }, clock = { now }, backstopMs = 0)

    /** What Alice reads of Bob's messages, by envelope id. */
    private suspend fun aliceReads(m: Pair2): List<CordnDeliveredMessage> {
        val got = mutableListOf<CordnDeliveredMessage>()
        m.alice.catchUp { if (it is CordnGroupManager.Delivery.Message) got += it.delivered }
        return got
    }

    @Test
    fun `a send whose catch-up failed is held, shown, and goes by itself once released`() =
        runTest {
            val m = aliceAndBob()
            val box = outbox(backgroundScope, m.bob)
            val sent = mutableListOf<CordnDeliveredMessage>()
            box.onSent = { _, d -> sent += d }

            m.bobView.failNext = 1
            val entry = box.enqueue(gid, CordnGroupManager.CHAT_KIND, "held for a moment")
            box.drain()

            val held = box.entriesOf(gid).single()
            assertEquals(CordnOutboxState.HELD, held.state)
            assertEquals(CordnHeldReason.CATCH_UP_FAILED, held.held)
            assertTrue(m.coordinator.posted(gid).size <= 2, "nothing of Bob's was posted")

            now += 30
            box.releaseHeld(gid)
            box.drain()

            assertTrue(box.entriesOf(gid).isEmpty(), "sent and settled: ${box.entriesOf(gid)}")
            assertEquals(listOf(entry.envelopeId), sent.map { it.envelope.id })
            val read = aliceReads(m)
            assertEquals(listOf("held for a moment"), read.map { it.envelope.content })
            assertEquals(entry.envelopeId, read.single().envelope.id, "the envelope keeps the time it was queued at")
        }

    @Test
    fun `a send held because the group is behind waits behind it, in order`() =
        runTest {
            val m = aliceAndBob()
            val box = outbox(backgroundScope, m.bob)
            m.bobView.failNext = 1
            box.enqueue(gid, CordnGroupManager.CHAT_KIND, "first")
            box.drain()
            box.enqueue(gid, CordnGroupManager.CHAT_KIND, "second")
            box.drain()
            assertEquals(listOf(CordnOutboxState.HELD, CordnOutboxState.QUEUED), box.entriesOf(gid).map { it.state })

            box.releaseHeld()
            box.drain()
            assertEquals(listOf("first", "second"), aliceReads(m).map { it.envelope.content })
        }

    @Test
    fun `a post whose answer was lost but landed is settled by a read and not sent twice`() =
        runTest {
            val m = aliceAndBob()
            val box = outbox(backgroundScope, m.bob)
            val sent = mutableListOf<CordnDeliveredMessage>()
            box.onSent = { _, d -> sent += d }

            m.bobView.storeThenFailNextPost = true
            val entry = box.enqueue(gid, CordnGroupManager.CHAT_KIND, "did it land?")
            box.drain()

            assertTrue(box.entriesOf(gid).isEmpty(), "settled: ${box.entriesOf(gid)}")
            assertEquals(listOf(entry.envelopeId), sent.map { it.envelope.id })
            assertEquals(1, m.bobView.calls.count { it == "msg_post" }, "posted once")
            assertEquals(listOf("did it land?"), aliceReads(m).map { it.envelope.content })
            assertTrue(!m.bob.mayBeBehind(gid), "its own echo is not a payload Bob could not open")
        }

    @Test
    fun `a post whose answer was lost and that never landed is sent again after a read, with the same id`() =
        runTest {
            val m = aliceAndBob()
            val box = outbox(backgroundScope, m.bob)
            m.bobView.failNextPost = true
            val entry = box.enqueue(gid, CordnGroupManager.CHAT_KIND, "lost on the way")
            box.drain()

            assertTrue(box.entriesOf(gid).isEmpty(), "sent on the second try: ${box.entriesOf(gid)}")
            assertEquals(2, m.bobView.calls.count { it == "msg_post" })
            val read = aliceReads(m)
            assertEquals(listOf("lost on the way"), read.map { it.envelope.content })
            assertEquals(entry.envelopeId, read.single().envelope.id)
        }

    @Test
    fun `a post that never answers is bounded, settled by a read, and does not hold the group`() =
        runTest {
            val m = aliceAndBob()
            val box = CordnOutbox(InMemoryCordnOutboxStore(), backgroundScope, bob.pubKey, { m.bob }, clock = { now }, backstopMs = 0, sendTimeoutMs = 60_000)
            val sent = mutableListOf<CordnDeliveredMessage>()
            box.onSent = { _, d -> sent += d }

            m.bobView.storeThenHangNextPost = true
            val entry = box.enqueue(gid, CordnGroupManager.CHAT_KIND, "the answer never came")
            box.drain()

            assertTrue(box.entriesOf(gid).isEmpty(), "settled: ${box.entriesOf(gid)}")
            assertEquals(listOf(entry.envelopeId), sent.map { it.envelope.id })
            assertEquals(1, m.bobView.calls.count { it == "msg_post" }, "posted once")
            // The group's lock was let go: a second message goes.
            box.enqueue(gid, CordnGroupManager.CHAT_KIND, "and the next one")
            box.drain()
            assertEquals(listOf("the answer never came", "and the next one"), aliceReads(m).map { it.envelope.content })
        }

    @Test
    fun `a post in doubt whose read fails is not sent again`() =
        runTest {
            val m = aliceAndBob()
            val box = outbox(backgroundScope, m.bob)
            m.bobView.storeThenFailNextPost = true
            // The read that would settle it fails.
            m.bobView.beforeNextPost = { m.bobView.failNext = 1 }
            box.enqueue(gid, CordnGroupManager.CHAT_KIND, "in doubt")
            box.drain()

            assertEquals(CordnOutboxState.IN_DOUBT, box.entriesOf(gid).single().state)
            assertEquals(1, m.bobView.calls.count { it == "msg_post" }, "no blind resend")
        }

    @Test
    fun `a refused post fails visibly and is never sent again by itself`() =
        runTest {
            val m = aliceAndBob()
            val box = outbox(backgroundScope, m.bob)
            m.bobView.refuseNextPost = true
            box.enqueue(gid, CordnGroupManager.CHAT_KIND, "not allowed")
            box.drain()

            val failed = box.entriesOf(gid).single()
            assertEquals(CordnOutboxState.FAILED, failed.state)
            assertTrue(failed.rejected)
            box.releaseHeld()
            box.drain()
            assertEquals(1, m.bobView.calls.count { it == "msg_post" }, "not retried")
            assertEquals(CordnOutboxState.FAILED, box.entriesOf(gid).single().state)
        }

    @Test
    fun `a held message survives a restart and goes from the new run`() =
        runTest {
            val m = aliceAndBob()
            val store = InMemoryCordnOutboxStore()
            val first = outbox(backgroundScope, m.bob, store)
            m.bobView.failNext = 1
            val entry = first.enqueue(gid, CordnGroupManager.CHAT_KIND, "across a restart")
            first.drain()
            assertEquals(CordnOutboxState.HELD, store.saved.single().state)

            // A new run: the bytes come back through the codec, as from disk.
            val reread = InMemoryCordnOutboxStore().apply { saved = CordnOutboxCodec.decode(CordnOutboxCodec.encode(store.saved)) }
            val second = outbox(backgroundScope, m.bob, reread)
            second.load()
            second.releaseHeld()
            second.drain()

            assertTrue(second.entries.value.isEmpty())
            val read = aliceReads(m)
            assertEquals(listOf(entry.envelopeId), read.map { it.envelope.id })
        }

    @Test
    fun `a run that died mid-post leaves the message in doubt, and the next run settles it`() =
        runTest {
            val m = aliceAndBob()
            val store = InMemoryCordnOutboxStore()
            val first = outbox(backgroundScope, m.bob, store)
            m.bobView.storeThenFailNextPost = true
            m.bobView.beforeNextPost = { m.bobView.failNext = 1 }
            first.enqueue(gid, CordnGroupManager.CHAT_KIND, "died after posting")
            first.drain()
            // As if the process had died while sending, after the post left.
            store.saved = store.saved.map { it.copy(state = CordnOutboxState.SENDING) }

            m.bob.close()
            val bobAgain = manager(bob, m.bobView, m.bobStore)
            bobAgain.restore()
            val second = outbox(backgroundScope, bobAgain, store)
            second.load()
            second.drain()

            assertTrue(second.entries.value.isEmpty(), "settled: ${second.entries.value}")
            assertEquals(1, m.bobView.calls.count { it == "msg_post" }, "never posted twice")
        }

    @Test
    fun `the codec reads what it wrote and nothing of a version it does not know`() {
        val entry =
            CordnOutboxEntry(
                "id1",
                gid,
                9,
                "héllo",
                listOf(listOf("e", "ab", "", "reply")),
                1_757_000_123L,
                "ff".repeat(32),
                CordnOutboxState.HELD,
                CordnHeldReason.BEHIND,
                "why",
                rejected = true,
                sealed = listOf("AAA", "BBB"),
            )
        assertEquals(listOf(entry), CordnOutboxCodec.decode(CordnOutboxCodec.encode(listOf(entry))))
        val bytes = CordnOutboxCodec.encode(listOf(entry)).also { it[1] = 9 }
        assertEquals(emptyList(), CordnOutboxCodec.decode(bytes))
    }

    @Test
    fun `a held attachment goes at the epoch its file was sealed for, with the same tags`() =
        runTest {
            val m = aliceAndBob()
            val box = outbox(backgroundScope, m.bob)
            val epoch = m.bob.group(gid)!!.epoch
            val imeta = listOf("imeta", "url http://127.0.0.1:9/blob", "m image/png")
            m.bobView.failNext = 1
            val entry = box.enqueue(gid, CordnGroupManager.CHAT_KIND, "a photo", arrayOf(imeta.toTypedArray()), sealedForEpoch = epoch)
            box.drain()
            assertEquals(CordnOutboxState.HELD, box.entriesOf(gid).single().state)
            assertEquals(epoch, box.entriesOf(gid).single().sealedForEpoch)

            box.releaseHeld(gid)
            box.drain()
            val read = aliceReads(m).single()
            assertEquals(entry.envelopeId, read.envelope.id)
            assertEquals(
                imeta,
                read.envelope.tags
                    .single()
                    .toList(),
                "the file's tag as queued: nothing re-uploaded",
            )
        }

    @Test
    fun `an attachment whose epoch moved on while it waited fails, and says so, rather than going unreadable`() =
        runTest {
            val m = aliceAndBob()
            val carolBundle = seed(m.coordinator, carol)
            val box = outbox(backgroundScope, m.bob)
            val epoch = m.bob.group(gid)!!.epoch
            m.bobView.failNext = 1
            box.enqueue(gid, CordnGroupManager.CHAT_KIND, "a photo", arrayOf(arrayOf("imeta", "url http://127.0.0.1:9/blob")), sealedForEpoch = epoch)
            box.drain()
            assertEquals(CordnOutboxState.HELD, box.entriesOf(gid).single().state)
            check(carolBundle.keyPackage.toTlsBytes().isNotEmpty())

            // Alice adds Carol while Bob's photo waits: its file key was the old epoch's.
            m.alice.invite(gid, carol.pubKey)
            val postsBefore = m.bobView.calls.count { it == "msg_post" }
            box.releaseHeld(gid)
            box.drain()

            val failed = box.entriesOf(gid).single()
            assertEquals(CordnOutboxState.FAILED, failed.state)
            assertTrue(failed.attachmentExpired, "the chat can say to attach it again: $failed")
            assertTrue(!failed.rejected)
            assertEquals(postsBefore, m.bobView.calls.count { it == "msg_post" }, "nothing posted that nobody could open")
            assertTrue(m.bob.group(gid)!!.epoch > epoch)
        }

    @Test
    fun `the codec keeps the epoch an attachment was sealed for, and still reads the first version`() {
        val entry =
            CordnOutboxEntry("id2", gid, 9, "", listOf(listOf("imeta", "url x")), 1_757_000_124L, "ee".repeat(32), sealedForEpoch = 7)
        assertEquals(listOf(entry), CordnOutboxCodec.decode(CordnOutboxCodec.encode(listOf(entry))))
        val v1 = CordnOutboxCodec.encodeVersion1(listOf(entry.copy(sealedForEpoch = null)))
        assertEquals(listOf(entry.copy(sealedForEpoch = null)), CordnOutboxCodec.decode(v1))
    }
}
