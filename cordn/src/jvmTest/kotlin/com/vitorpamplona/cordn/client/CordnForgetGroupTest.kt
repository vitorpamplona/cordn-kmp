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

import com.vitorpamplona.cordn.groups.CordnCredential
import com.vitorpamplona.cordn.spec01GroupMetadata.CordnGroupMetadata
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Deleting one group from this device, as Staircase's "Delete… from this device" does. */
@OptIn(ExperimentalEncodingApi::class)
class CordnForgetGroupTest {
    private val gid = "6d1f0f6a-2a3e-4f2c-9a1d-7c6b5e4d3a21"
    private val other = "0e1f0f6a-2a3e-4f2c-9a1d-7c6b5e4d3a21"
    private val coordinatorKey = "cc".repeat(32)
    private val alice = NostrSignerInternal(KeyPair())
    private val bob = NostrSignerInternal(KeyPair())
    private val config = CoordinatorConfig(coordinatorKey, listOf(RelayUrlNormalizer.normalizeOrNull("wss://relay.example.com")!!), origin = CoordinatorConfig.Origin.DEFAULT)

    @Test
    fun `forgetting a group says goodbye, drops it here, and leaves the others alone`() =
        runTest {
            val coordinator = FakeCoordinator(callerPubKey = alice.pubKey)
            val bobKeys = CordnKeyPackages(bob.pubKey, FakeCoordinator(bob.pubKey), InMemoryCordnKeyPackageStore())
            val bundle = bobKeys.bundleFor(bobKeys.publishNew().keyPackageRef)!!
            val base64 = Base64.encode(bundle.keyPackage.toTlsBytes())
            val ref = bundle.keyPackage.reference().toHexKey()
            val content = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"kp_publish","arguments":{"kp_ref":"$ref","kp_64":"$base64"}}}"""
            val event: Event = bob.sign(EventTemplate(1_757_000_000L, 25910, arrayOf(arrayOf("p", coordinatorKey)), content))
            coordinator.seedKeyPackage(FakeCoordinator.StoredKeyPackage(bob.pubKey, ref, base64, event))

            val store = InMemoryCordnGroupStore()
            val aliceManager = CordnGroupManager(alice.pubKey, config, coordinator, store, clock = { 1_757_000_000L })
            aliceManager.createGroup(gid, CordnGroupMetadata(name = "Bye", adminPubkeys = listOf(alice.pubKey)))
            aliceManager.createGroup(other, CordnGroupMetadata(name = "Stays"))
            aliceManager.invite(gid, bob.pubKey)
            val epoch = aliceManager.group(gid)!!.epoch

            aliceManager.forgetGroup(gid, goodbye = "bye all")

            assertEquals(setOf(other), aliceManager.gids.value)
            assertNull(aliceManager.group(gid))
            assertNull(store.loadGroup(gid))
            assertTrue(store.loadMessages(gid).isEmpty(), "no plaintext left behind")
            assertEquals(listOf(other), store.listGroups())

            // Bob reads the goodbye, and alice is still in his tree: nothing was committed.
            val bobManager = CordnGroupManager(bob.pubKey, config, coordinator.viewAs(bob.pubKey), InMemoryCordnGroupStore(), clock = { 1_757_000_000L })
            bobManager.joinPendingWelcomes({ bundle })
            val delivered = mutableListOf<CordnGroupManager.Delivery>()
            bobManager.catchUp { delivered += it }
            assertEquals(
                "bye all",
                delivered
                    .filterIsInstance<CordnGroupManager.Delivery.Message>()
                    .single()
                    .received.envelope.content,
            )
            assertEquals(epoch, bobManager.group(gid)!!.epoch)
            assertTrue(alice.pubKey in CordnCredential.memberIdentities(bobManager.group(gid)!!))

            // A restart does not bring it back.
            val restarted = CordnGroupManager(alice.pubKey, config, coordinator, store, clock = { 1_757_000_000L })
            restarted.restore()
            assertEquals(setOf(other), restarted.gids.value)
        }
}
