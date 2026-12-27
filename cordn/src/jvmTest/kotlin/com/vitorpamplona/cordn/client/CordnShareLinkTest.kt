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

import com.vitorpamplona.cordn.appGroupRef.CordnGroupRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The share forms Staircase and cordn-web hand out: a code `cordn1…?m=…` and a link that
 * carries it in the fragment, `https://staircase.chat/app/#cordn1…?m=…`. `m` is base64url
 * JSON `{"name", "icon"}`, a preview of the group before joining.
 */
class CordnShareLinkTest {
    private val gid = "8f5bdb93-1111-4222-8333-944444444444"
    private val coordinator = "5a".repeat(32)
    private val ref =
        CordnGroupRef(gid = gid, coordinatorPubKey = coordinator, relays = listOf("ws://relay.interop-lab.test:7777/")).encode()

    // {"name":"SC1-A5 Walk","icon":"🪜"}, base64url without padding, as Staircase writes it.
    private val staircaseM = "eyJuYW1lIjoiU0MxLUE1IFdhbGsiLCJpY29uIjoi8J-qnCJ9"

    @Test
    fun `a staircase code with its preview is accepted, and the preview kept`() {
        val result = CordnLinkInspection.of("$ref?m=$staircaseM")
        assertTrue(result is CordnLinkInspection.Valid, "got $result")
        assertEquals(gid, result.ref.gid)
        assertEquals(CordnShareMetadata("SC1-A5 Walk", "\uD83E\uDE9C"), result.metadata)
    }

    @Test
    fun `a staircase app link carries the code in its fragment`() {
        listOf(
            "https://staircase.chat/app/#$ref?m=$staircaseM",
            "https://staircase.chat/app/#$ref",
            "http://127.0.0.1:7880/app/#$ref?m=$staircaseM",
            "https://example.org/join#$ref",
        ).forEach {
            val result = CordnLinkInspection.of(it)
            assertTrue(result is CordnLinkInspection.Valid, "must accept '$it', got $result")
            assertEquals(gid, result.ref.gid)
            assertEquals(coordinator, result.coordinator?.pubKey)
        }
        val withName = CordnLinkInspection.of("https://staircase.chat/app/#$ref?m=$staircaseM") as CordnLinkInspection.Valid
        assertEquals("SC1-A5 Walk", withName.metadata?.name)
    }

    @Test
    fun `a message permalink routes to its group`() {
        val result = CordnLinkInspection.of("https://staircase.chat/app/#/chat/$ref/e/" + "ab".repeat(32))
        assertTrue(result is CordnLinkInspection.Valid, "got $result")
        assertEquals(gid, result.ref.gid)
        assertNull(result.metadata)
        assertTrue(CordnLinkInspection.looksLikeLink("https://staircase.chat/app/#$ref?m=$staircaseM"))
        assertTrue(CordnLinkInspection.looksLikeLink("$ref?m=$staircaseM"))
    }

    @Test
    fun `cordn net m parameters still read, padding or not, standard base64 too`() {
        val result = CordnLinkInspection.of("https://cordn.net/chat/$ref?m=eyJuYW1lIjoiVGVzdCBncm91cCIsImljb24iOiLwn5KsIn0")
        assertEquals(CordnShareMetadata("Test group", "\uD83D\uDCAC"), (result as CordnLinkInspection.Valid).metadata)
        assertEquals(CordnShareMetadata("Test group", "\uD83D\uDCAC"), CordnShareMetadata.decode("eyJuYW1lIjoiVGVzdCBncm91cCIsImljb24iOiLwn5KsIn0="))
        assertEquals(CordnShareMetadata("Test group", "\uD83D\uDCAC"), CordnShareMetadata.decode("eyJuYW1lIjoiVGVzdCBncm91cCIsImljb24iOiLwn5KsIn0".replace('-', '+').replace('_', '/')))
    }

    @Test
    fun `a broken preview is ignored, not fatal`() {
        listOf("!!!", "e30", "eyJpY29uIjoieCJ9").forEach {
            val result = CordnLinkInspection.of("$ref?m=$it")
            assertTrue(result is CordnLinkInspection.Valid, "the ref is fine, so '$it' must not refuse it")
            assertNull(result.metadata)
        }
    }

    @Test
    fun `our own code and link match staircase's bytes`() {
        assertEquals("$ref?m=$staircaseM", CordnShareMetadata.code(ref, "SC1-A5 Walk", "\uD83E\uDE9C"))
        assertEquals(ref, CordnShareMetadata.code(ref, null, "x"), "no name, no m")
        assertEquals(ref, CordnShareMetadata.code(ref, "  ", null))
        // {"name":"Lab"} only, when there is no icon
        assertEquals("$ref?m=eyJuYW1lIjoiTGFiIn0", CordnShareMetadata.code(ref, "Lab", null))
        val roundTrip = CordnLinkInspection.of(CordnShareMetadata.code(ref, "Quote \" and slash /", null)) as CordnLinkInspection.Valid
        assertEquals("Quote \" and slash /", roundTrip.metadata?.name)
    }
}
