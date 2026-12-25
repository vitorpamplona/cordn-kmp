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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CordnRecentChatsTest {
    @Test
    fun `the twenty opened most recently are kept, and the oldest falls off`() {
        val recent = CordnRecentChats<String>()
        repeat(20) { assertNull(recent.open("g$it")) }
        // Re-opening moves to the front without dropping anything.
        assertNull(recent.open("g0"))
        assertEquals("g1", recent.open("g20"), "the one opened longest ago falls off")
        assertEquals(listOf("g20", "g0"), recent.keys().take(2))
        assertEquals(20, recent.keys().size)
    }

    @Test
    fun `a chat this account left is dropped`() {
        val recent = CordnRecentChats<String>(limit = 3)
        recent.open("a")
        recent.open("b")
        assertTrue(recent.remove("a"))
        assertEquals(listOf("b"), recent.keys())
    }
}
