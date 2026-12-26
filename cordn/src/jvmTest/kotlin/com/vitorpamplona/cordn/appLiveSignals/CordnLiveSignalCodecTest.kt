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

import com.vitorpamplona.cordn.groups.CordnCredential
import com.vitorpamplona.cordn.groups.CordnGroupPolicy
import com.vitorpamplona.cordn.spec03Payloads.SealedPayload
import com.vitorpamplona.mls.group.MlsGroup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The live envelope of draft `live-signals.md` §3, built and opened against a real group. */
class CordnLiveSignalCodecTest {
    private val alice = "a1".repeat(32)
    private val mallory = "b2".repeat(32)
    private val gid = "6d1f0f6a-2a3e-4f2c-9a1d-7c6b5e4d3a21"
    private val group = MlsGroup.create(CordnCredential.of(alice).identity, policy = CordnGroupPolicy)
    private val exporter = SealedPayload.applicationKey(group)
    private val signingKey = group.saveState().signingPrivateKey
    private val aliceKeys = group.members().map { it.second.signatureKey }

    private fun keysOf(pubKey: String) = if (pubKey == alice) aliceKeys else emptyList()

    private fun sealed(
        state: CordnLiveState,
        pubKey: String = alice,
        session: String = "s1",
        forGid: String = gid,
    ) = CordnLiveSignalCodec.seal(exporter, CordnLiveSignalCodec.build(forGid, pubKey, session, state, 1_757_000_000L, signingKey))

    @Test
    fun `a signal opens to who sent it, from which session, saying what`() {
        val typing = CordnLiveSignalCodec.open(exporter, gid, sealed(CordnLiveState.Typing(true)), ::keysOf)!!
        assertEquals(alice, typing.pubKey)
        assertEquals("s1", typing.session)
        assertEquals(CordnLiveKinds.TYPING, typing.kind)
        assertEquals(CordnLiveState.Typing(true), typing.state)

        val offline = CordnLiveSignalCodec.open(exporter, gid, sealed(CordnLiveState.Presence(false)), ::keysOf)!!
        assertEquals(CordnLiveState.Presence(false), offline.state)
    }

    @Test
    fun `the envelope is Nostr-shaped with mls_sig and no sig`() {
        val json = CordnLiveSignalCodec.build(gid, alice, "s1", CordnLiveState.Typing(true), 1_757_000_000L, signingKey)
        assertTrue(json.contains("\"mls_sig\""))
        assertTrue(!json.contains("\"sig\""))
        assertTrue(json.contains("[\"g\",\"$gid\"]"))
        assertTrue(json.contains("[\"state\",\"start\"]"))
        assertTrue(json.contains("\"kind\":20001"))
    }

    @Test
    fun `everything that is not a signal opens to null`() {
        // Claimed by somebody whose leaf did not sign it.
        assertNull(CordnLiveSignalCodec.open(exporter, gid, sealed(CordnLiveState.Typing(true), pubKey = mallory), ::keysOf))
        // Another group's gid inside.
        assertNull(CordnLiveSignalCodec.open(exporter, gid, sealed(CordnLiveState.Typing(true), forGid = "other"), ::keysOf))
        // Another epoch's key.
        assertNull(CordnLiveSignalCodec.open(ByteArray(32) { 9 }, gid, sealed(CordnLiveState.Typing(true)), ::keysOf))
        // Garbage.
        assertNull(CordnLiveSignalCodec.open(exporter, gid, "bm90IGEgc2lnbmFs", ::keysOf))
        // A durable kind sealed as if live.
        val durable =
            CordnLiveSignalCodec.seal(
                exporter,
                CordnLiveSignalCodec
                    .build(gid, alice, "s1", CordnLiveState.Typing(true), 1, signingKey)
                    .replace("\"kind\":20001", "\"kind\":9"),
            )
        assertNull(CordnLiveSignalCodec.open(exporter, gid, durable, ::keysOf))
    }

    @Test
    fun `the roster keeps leases by arrival, never shows our own, and lets stop end it`() {
        var now = 100L
        val roster = CordnLiveRoster(ownPubKey = mallory, clock = { now })

        fun signal(
            state: CordnLiveState,
            pubKey: String = alice,
        ) = CordnLiveSignalCodec.open(exporter, gid, sealed(state, pubKey = pubKey), { keysOf(alice) })!!

        roster.accept(signal(CordnLiveState.Typing(true)))
        roster.accept(signal(CordnLiveState.Presence(true)))
        assertEquals(setOf(alice), roster.room(gid).typing)
        now += CordnLiveRoster.TYPING_LEASE
        assertEquals(emptySet(), roster.room(gid).typing, "silence ends typing")
        assertEquals(setOf(alice), roster.room(gid).online)

        roster.accept(signal(CordnLiveState.Presence(false)))
        assertEquals(emptySet(), roster.room(gid).online, "offline ends it at once")

        val ownRoster = CordnLiveRoster(ownPubKey = alice, clock = { now })
        ownRoster.accept(signal(CordnLiveState.Typing(true)))
        assertEquals(emptySet(), ownRoster.room(gid).typing, "our own typing is never shown to us")
    }
}
