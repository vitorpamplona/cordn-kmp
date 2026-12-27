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

import com.vitorpamplona.cordn.groups.CordnAccountIdentityProof
import com.vitorpamplona.cordn.spec01GroupMetadata.CordnGroupMetadata
import com.vitorpamplona.mls.components.AppDataDictionary
import com.vitorpamplona.mls.messages.KeyPackageBundle
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip89AppHandlers.clientTag.NostrSignerWithClientTag
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The account identity proof Staircase checks in every leaf (Staircase `docs/account-identity-proof.md`,
 * Marmot's account-identity-proof v2 with a cordn credential). Without it Staircase marks the
 * member "key not confirmed".
 */
@OptIn(ExperimentalEncodingApi::class)
class CordnAccountIdentityProofTest {
    private val gid = "6d1f0f6a-2a3e-4f2c-9a1d-7c6b5e4d3a21"
    private val coordinatorKey = "cc".repeat(32)

    private val alice = NostrSignerInternal(KeyPair())
    private val bob = NostrSignerInternal(KeyPair())

    private val config =
        CoordinatorConfig(
            pubKey = coordinatorKey,
            relays = listOf(RelayUrlNormalizer.normalizeOrNull("wss://relay.example.com")!!),
            origin = CoordinatorConfig.Origin.DEFAULT,
        )

    private fun manager(
        account: HexKey,
        coordinator: FakeCoordinator,
        store: CordnGroupStore = InMemoryCordnGroupStore(),
        signer: NostrSignerInternal? = null,
    ) = CordnGroupManager(account, config, coordinator, store, clock = { 1_757_000_000L }, proofSigner = signer)

    /** [bundle] as a takeable package on a fake coordinator, with the signed `kp_publish` it needs. */
    private suspend fun publication(
        signer: NostrSignerInternal,
        bundle: KeyPackageBundle,
    ): FakeCoordinator.StoredKeyPackage {
        val base64 = Base64.encode(bundle.keyPackage.toTlsBytes())
        val ref = bundle.keyPackage.reference().toHexKey()
        val content =
            """{"jsonrpc":"2.0","id":1,"method":"tools/call",""" +
                """"params":{"name":"kp_publish","arguments":{"kp_ref":"$ref","kp_64":"$base64"}}}"""
        val event: Event = signer.sign(EventTemplate(1_757_000_000L, 25910, arrayOf(arrayOf("p", coordinatorKey)), content))
        return FakeCoordinator.StoredKeyPackage(signer.pubKey, ref, base64, event)
    }

    private suspend fun mintedBy(signer: NostrSignerInternal?): KeyPackageBundle {
        val coordinator = FakeCoordinator(callerPubKey = bob.pubKey)
        val keyPackages = CordnKeyPackages(bob.pubKey, coordinator, InMemoryCordnKeyPackageStore(), signer)
        return keyPackages.bundleFor(keyPackages.publishNew().keyPackageRef)!!
    }

    @Test
    fun `a minted key package carries the proof, in Staircase's exact bytes`() =
        runTest {
            val leaf = mintedBy(bob).keyPackage.leafNode
            assertTrue(CordnAccountIdentityProof.isConfirmed(leaf))

            val dictionary = leaf.extensions.single { it.extensionType == AppDataDictionary.EXTENSION_TYPE }.extensionData
            assertEquals(114, dictionary.size - 2, "a 114-byte dictionary behind its 2-byte length")
            assertContentEquals(
                byteArrayOf(0x40, 0x72, 0x00, 0x01, 0x03, 0x02, 0x80.toByte(), 0x09, 0x80.toByte(), 0x09, 0x40, 0x68),
                dictionary.copyOfRange(0, 12),
            )
            assertTrue(AppDataDictionary.EXTENSION_TYPE in leaf.capabilities.extensions, "a leaf using 0x0006 must list it")
            assertTrue(CordnGroupMetadata.EXTENSION_TYPE in leaf.capabilities.extensions)
        }

    @Test
    fun `without a signer nothing is written, and the leaf is not confirmed`() =
        runTest {
            assertFalse(CordnAccountIdentityProof.isConfirmed(mintedBy(null).keyPackage.leafNode))
        }

    @Test
    fun `a signer that adds a client tag still makes a proof that checks`() =
        runTest {
            val leaf = mintedBy(null).keyPackage.leafNode
            val proof = CordnAccountIdentityProof.create(NostrSignerWithClientTag(bob, "Amethyst"), leaf.signatureKey)
            assertTrue(proof.verifies(leaf.signatureKey))
            assertFalse(proof.verifies(ByteArray(32) { 7 }), "the proof names one signature key")
        }

    @Test
    fun `a proof by another account, or over another key, is not confirmed`() =
        runTest {
            val leaf = mintedBy(null).keyPackage.leafNode
            val byAlice = CordnAccountIdentityProof.create(alice, leaf.signatureKey)
            assertFalse(CordnAccountIdentityProof.isConfirmed(leaf.copy(extensions = CordnAccountIdentityProof.leafExtensions(byAlice))))
            val otherKey = CordnAccountIdentityProof.create(bob, ByteArray(32) { 1 })
            assertFalse(CordnAccountIdentityProof.isConfirmed(leaf.copy(extensions = CordnAccountIdentityProof.leafExtensions(otherKey))))
            val good = CordnAccountIdentityProof.create(bob, leaf.signatureKey)
            assertTrue(CordnAccountIdentityProof.isConfirmed(leaf.copy(extensions = CordnAccountIdentityProof.leafExtensions(good))))
        }

    @Test
    fun `a group's creator and its invitee are both confirmed, and messages still flow`() =
        runTest {
            val coordinator = FakeCoordinator(callerPubKey = alice.pubKey)
            val bobBundle = mintedBy(bob)
            coordinator.seedKeyPackage(publication(bob, bobBundle))

            val aliceManager = manager(alice.pubKey, coordinator, signer = alice)
            aliceManager.createGroup(gid, CordnGroupMetadata(name = "Proofs", adminPubkeys = listOf(alice.pubKey)))
            aliceManager.invite(gid, bob.pubKey)
            assertEquals(mapOf(alice.pubKey to true, bob.pubKey to true), aliceManager.confirmedMembers(gid))
            aliceManager.send(gid, "hello")

            val bobManager = manager(bob.pubKey, coordinator.viewAs(bob.pubKey), signer = bob)
            bobManager.joinPendingWelcomes({ bobBundle })
            val delivered = mutableListOf<CordnGroupManager.Delivery>()
            bobManager.catchUp { delivered += it }
            assertEquals(
                "hello",
                delivered
                    .filterIsInstance<CordnGroupManager.Delivery.Message>()
                    .single()
                    .received.envelope.content,
            )
            assertEquals(mapOf(alice.pubKey to true, bob.pubKey to true), bobManager.confirmedMembers(gid))
        }

    @Test
    fun `a group made before proofs gets ours with one commit, kept by the next`() =
        runTest {
            val coordinator = FakeCoordinator(callerPubKey = alice.pubKey)
            val bobBundle = mintedBy(bob)
            coordinator.seedKeyPackage(publication(bob, bobBundle))
            val aliceStore = InMemoryCordnGroupStore()

            val before = manager(alice.pubKey, coordinator, aliceStore)
            before.createGroup(gid, CordnGroupMetadata(name = "Old", adminPubkeys = listOf(alice.pubKey)))
            before.invite(gid, bob.pubKey)
            assertEquals(false, before.confirmedMembers(gid)[alice.pubKey])
            assertFalse(before.ensureOwnLeafProof(gid), "no signer, no proof")
            before.close()

            val after = manager(alice.pubKey, coordinator, aliceStore, signer = alice)
            after.restore()
            val epoch = after.group(gid)!!.epoch
            assertTrue(after.ensureOwnLeafProof(gid))
            assertEquals(epoch + 1, after.group(gid)!!.epoch)
            assertEquals(true, after.confirmedMembers(gid)[alice.pubKey])
            assertFalse(after.ensureOwnLeafProof(gid), "once is enough")

            // The next commit carries the leaf over with its proof.
            after.updateGroupMetadata(gid) { it.copy(name = "Renamed") }
            assertEquals(true, after.confirmedMembers(gid)[alice.pubKey])

            val bobManager = manager(bob.pubKey, coordinator.viewAs(bob.pubKey), signer = bob)
            bobManager.joinPendingWelcomes({ bobBundle })
            bobManager.catchUp { }
            assertEquals(after.group(gid)!!.epoch, bobManager.group(gid)!!.epoch)
            assertEquals(true, bobManager.confirmedMembers(gid)[alice.pubKey], "bob sees alice's proof")
            after.send(gid, "still readable")
            val delivered = mutableListOf<CordnGroupManager.Delivery>()
            bobManager.catchUp { delivered += it }
            assertEquals(
                "still readable",
                delivered
                    .filterIsInstance<CordnGroupManager.Delivery.Message>()
                    .single()
                    .received.envelope.content,
            )
        }

    @Test
    fun `maintain replaces our packages that carry no proof, keeping their private halves`() =
        runTest {
            val coordinator = FakeCoordinator(callerPubKey = bob.pubKey)
            val store = InMemoryCordnKeyPackageStore()
            val old = CordnKeyPackages(bob.pubKey, coordinator, store)
            val oldRef = old.publishNew().keyPackageRef

            val upgraded = CordnKeyPackages(bob.pubKey, coordinator, store, bob)
            upgraded.restore()
            upgraded.maintain()

            val listed = coordinator.listKeyPackages().map { it.keyPackageRef }
            assertFalse(oldRef in listed, "the package without a proof is withdrawn")
            assertTrue(listed.isNotEmpty())
            listed.forEach { assertTrue(CordnAccountIdentityProof.isConfirmed(upgraded.bundleFor(it)!!.keyPackage.leafNode)) }
            assertTrue(upgraded.bundleFor(oldRef) != null, "a Welcome already sealed to it still opens")
        }
}
