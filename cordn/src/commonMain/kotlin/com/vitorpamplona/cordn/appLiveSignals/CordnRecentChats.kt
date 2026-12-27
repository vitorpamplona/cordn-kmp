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

/**
 * The chats presence is sent to (Staircase's `docs/live-signals.md`, "Who is online"): the
 * [limit] opened most recently in this app process, newest first. In memory only, never stored.
 *
 * [open] moves a chat to the front as its screen shows it and returns the one that fell off, to
 * be told `offline`; [remove] drops a chat this account can no longer send in. Not thread-safe:
 * the caller holds one lock around it.
 */
class CordnRecentChats<K>(
    private val limit: Int = LIMIT,
) {
    private val order = ArrayDeque<K>()

    /** Moves [key] to the front; returns the chat that fell off the end, if one did. */
    fun open(key: K): K? {
        order.remove(key)
        order.addFirst(key)
        return if (order.size > limit) order.removeLast() else null
    }

    /** Drops [key]; true if it was there. */
    fun remove(key: K): Boolean = order.remove(key)

    /** Newest first. */
    fun keys(): List<K> = order.toList()

    companion object {
        /** Staircase's twenty. */
        const val LIMIT = 20
    }
}
