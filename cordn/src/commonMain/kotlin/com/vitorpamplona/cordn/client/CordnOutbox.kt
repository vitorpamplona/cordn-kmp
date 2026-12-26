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

import com.vitorpamplona.cordn.spec00Coordinator.CoordinatorNotSentException
import com.vitorpamplona.cordn.spec00Coordinator.CoordinatorRefusedException
import com.vitorpamplona.cordn.spec02Envelopes.CordnDeliveredMessage
import com.vitorpamplona.cordn.spec02Envelopes.CordnEnvelope
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.utils.Log
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/** Where a queued message is. */
enum class CordnOutboxState {
    /** Waiting for its turn in its group. */
    QUEUED,

    /** Being sent now. */
    SENDING,

    /** Not sent because the group may be behind or could not be reached; it goes by itself ([CordnOutbox.releaseHeld]). */
    HELD,

    /** Posted, and the answer was lost: it may have landed. Settled by a read of the group before any resend. */
    IN_DOUBT,

    /** Not sent, and not sent again by itself: the coordinator refused it, or it can never go. */
    FAILED,
}

/** Why a message is [CordnOutboxState.HELD]. */
enum class CordnHeldReason {
    /** The read before the send failed or did not answer in time ([CordnGroupException.Reason.CATCH_UP_FAILED]). */
    CATCH_UP_FAILED,

    /** The group looks behind ([CordnGroupException.Reason.BEHIND]). */
    BEHIND,

    /** No coordinator session, or nothing left the device. */
    OFFLINE,
}

/**
 * One message in [CordnOutbox]. [createdAt] (Unix seconds) is the envelope's from the moment it
 * was queued, so every attempt seals the same [envelopeId]. [sealed] holds the bytes of every
 * attempt that was posted, by which a post whose answer was lost is recognised on the stream.
 */
data class CordnOutboxEntry(
    val id: String,
    val gid: String,
    val kind: Int,
    val content: String,
    val tags: List<List<String>>,
    val createdAt: Long,
    val envelopeId: HexKey,
    val state: CordnOutboxState = CordnOutboxState.QUEUED,
    val held: CordnHeldReason? = null,
    /** Why it failed: the coordinator's refusal (when [rejected]) or the error, for a log. */
    val error: String? = null,
    /** The coordinator refused it: not retried by itself. */
    val rejected: Boolean = false,
    val sealed: List<String> = emptyList(),
    /**
     * The epoch the attachment in [tags] was encrypted for, or null for a message with none. Its
     * key is that epoch's (`encrypted-media.md` §7), so the message goes only at that epoch: the
     * file is uploaded once and never again by the queue, and a message whose epoch is gone
     * fails as [attachmentExpired] rather than reach everyone as a file nobody can open.
     */
    val sealedForEpoch: Long? = null,
) {
    /** It failed because the group moved past the epoch its attachment was sealed for: attach it again. */
    val attachmentExpired: Boolean get() = state == CordnOutboxState.FAILED && error == ATTACHMENT_EXPIRED

    val tagArray: Array<Array<String>> get() = tags.map { it.toTypedArray() }.toTypedArray()

    fun envelope(pubKey: HexKey): CordnEnvelope = CordnEnvelope.build(pubKey, createdAt, kind, tagArray, content)

    companion object {
        /** [error] of an attachment whose epoch moved on while it waited. */
        const val ATTACHMENT_EXPIRED = "attachment-epoch-gone"
    }
}

/** Where a [CordnOutbox] keeps its messages. **Implementations MUST encrypt at rest**: it is plaintext about to be sent. */
interface CordnOutboxStore {
    suspend fun load(): List<CordnOutboxEntry>

    suspend fun save(entries: List<CordnOutboxEntry>)
}

class InMemoryCordnOutboxStore : CordnOutboxStore {
    @kotlin.concurrent.Volatile
    var saved: List<CordnOutboxEntry> = emptyList()

    override suspend fun load(): List<CordnOutboxEntry> = saved

    override suspend fun save(entries: List<CordnOutboxEntry>) {
        saved = entries
    }
}

/**
 * The on-disk layout of a [CordnOutbox]'s messages. Persisted formats are API: a field is only
 * ever added in a new [VERSION], and every version written is read.
 *
 * ```
 * version: u16 = 2 (1 has no sealed_for_epoch)
 * entries: opaque4 of {
 *   id: opaque2, gid: opaque2, kind: u32, content: opaque4,
 *   tags: opaque4 of (opaque4 of opaque2),
 *   created_at: u64, envelope_id: opaque2,
 *   state: u8 (CordnOutboxState ordinal), held: u8 (0 none, 1 + CordnHeldReason ordinal),
 *   error: opaque2, rejected: u8,
 *   sealed: opaque4 of opaque4,
 *   sealed_for_epoch: u8 (0 none, 1 then u64),      // version 2
 * }
 * ```
 *
 * Empty on anything unreadable, or on a version this reader does not know, rather than a
 * half-read queue that could send a message twice.
 */
object CordnOutboxCodec {
    const val VERSION = 2

    fun encode(entries: List<CordnOutboxEntry>): ByteArray = encode(entries, VERSION)

    /** The first version's bytes, as an older app wrote them, for the tests that read them. */
    internal fun encodeVersion1(entries: List<CordnOutboxEntry>): ByteArray = encode(entries, 1)

    private fun encode(
        entries: List<CordnOutboxEntry>,
        version: Int,
    ): ByteArray {
        val writer = TlsWriter()
        writer.putUint16(version)
        val list = TlsWriter()
        entries.forEach { e ->
            list.putOpaque2(e.id.encodeToByteArray())
            list.putOpaque2(e.gid.encodeToByteArray())
            list.putUint32(e.kind.toLong())
            list.putOpaque4(e.content.encodeToByteArray())
            val tags = TlsWriter()
            e.tags.forEach { tag ->
                val t = TlsWriter()
                tag.forEach { t.putOpaque2(it.encodeToByteArray()) }
                tags.putOpaque4(t.toByteArray())
            }
            list.putOpaque4(tags.toByteArray())
            list.putUint64(e.createdAt)
            list.putOpaque2(e.envelopeId.encodeToByteArray())
            list.putUint8(e.state.ordinal)
            list.putUint8(e.held?.let { it.ordinal + 1 } ?: 0)
            list.putOpaque2((e.error ?: "").take(MAX_ERROR).encodeToByteArray())
            list.putUint8(if (e.rejected) 1 else 0)
            val sealed = TlsWriter()
            e.sealed.forEach { sealed.putOpaque4(it.encodeToByteArray()) }
            list.putOpaque4(sealed.toByteArray())
            if (version >= 2) {
                val epoch = e.sealedForEpoch
                if (epoch == null) {
                    list.putUint8(0)
                } else {
                    list.putUint8(1)
                    list.putUint64(epoch)
                }
            }
        }
        writer.putOpaque4(list.toByteArray())
        return writer.toByteArray()
    }

    fun decode(bytes: ByteArray): List<CordnOutboxEntry> =
        try {
            val reader = TlsReader(bytes)
            val version = reader.readUint16()
            if (version != 1 && version != 2) {
                emptyList()
            } else {
                val list = TlsReader(reader.readOpaque4())
                val out = mutableListOf<CordnOutboxEntry>()
                while (list.hasRemaining) {
                    val id = list.readOpaque2().decodeToString()
                    val gid = list.readOpaque2().decodeToString()
                    val kind = list.readUint32().toInt()
                    val content = list.readOpaque4().decodeToString()
                    val tagsReader = TlsReader(list.readOpaque4())
                    val tags = mutableListOf<List<String>>()
                    while (tagsReader.hasRemaining) {
                        val t = TlsReader(tagsReader.readOpaque4())
                        val tag = mutableListOf<String>()
                        while (t.hasRemaining) tag += t.readOpaque2().decodeToString()
                        tags += tag
                    }
                    val createdAt = list.readUint64()
                    val envelopeId = list.readOpaque2().decodeToString()
                    val state = CordnOutboxState.entries[list.readUint8()]
                    val held = list.readUint8().let { if (it == 0) null else CordnHeldReason.entries[it - 1] }
                    val error = list.readOpaque2().decodeToString().ifEmpty { null }
                    val rejected = list.readUint8() == 1
                    val sealedReader = TlsReader(list.readOpaque4())
                    val sealed = mutableListOf<String>()
                    while (sealedReader.hasRemaining) sealed += sealedReader.readOpaque4().decodeToString()
                    val sealedForEpoch = if (version >= 2 && list.readUint8() == 1) list.readUint64() else null
                    out += CordnOutboxEntry(id, gid, kind, content, tags, createdAt, envelopeId, state, held, error, rejected, sealed, sealedForEpoch)
                }
                out
            }
        } catch (e: Exception) {
            emptyList()
        }

    private const val MAX_ERROR = 2_000
}

/**
 * A send queue for one coordinator: what lets a message the group was not ready for wait and go
 * by itself, as Staircase's outbox does, instead of coming back to the composer with an error.
 *
 * - One lane per group sends its messages in the order they were queued; lanes run side by side.
 * - A send the group was not ready for ([CordnGroupException.Reason.CATCH_UP_FAILED],
 *   [CordnGroupException.Reason.BEHIND], or nothing left the device) is **held** and sent again
 *   by [releaseHeld] (the app calls it when the group reads again) or by the backstop every
 *   [HELD_BACKSTOP_MS]. Every attempt goes through [CordnGroupManager.send], so it reads the
 *   group to its end first and seals at the current epoch, keeping the envelope's time.
 * - A post the coordinator **refused** fails and is never sent again by itself.
 * - A post whose answer was lost is **in doubt**: it is settled by reading the group to its end
 *   before anything is sent again. Found on the stream or in the history, it landed; absent
 *   after a read that succeeded, it is sent again; a failed read proves nothing and sends nothing.
 *
 * [manager] is read on every attempt, because a relay change replaces a coordinator's manager.
 */
class CordnOutbox(
    private val store: CordnOutboxStore,
    private val scope: CoroutineScope,
    private val accountPubKey: HexKey,
    private val manager: () -> CordnGroupManager?,
    private val clock: () -> Long = { TimeUtils.now() },
    private val backstopMs: Long = HELD_BACKSTOP_MS,
    private val sendTimeoutMs: Long = SEND_TIMEOUT_MS,
) {
    private val _entries = MutableStateFlow<List<CordnOutboxEntry>>(emptyList())

    /** Every message not yet settled, in the order it was queued. */
    val entries: StateFlow<List<CordnOutboxEntry>> = _entries.asStateFlow()

    /** Told of each message once it is known to be in its group: sent, or found after a lost answer. */
    var onSent: (suspend (CordnOutboxEntry, CordnDeliveredMessage) -> Unit)? = null

    private val saveLock = Mutex()
    private val lanes = mutableMapOf<String, Job>()
    private val lanesLock = Mutex()
    private var backstop: Job? = null

    /**
     * Reads the queue back after a restart. A message a dead run was sending is queued again if
     * it never sealed, and in doubt if it did, because it may have landed.
     */
    suspend fun load() {
        val saved =
            runCatching { store.load() }
                .onFailure {
                    // Never overwritten by this run: a queue that cannot be read yet (a keystore
                    // not unlocked) is still there for the next one.
                    unreadable = true
                    Log.w(TAG, "could not read the send queue; this run keeps its own in memory", it)
                }.getOrDefault(emptyList())
                .map {
                    when {
                        it.state != CordnOutboxState.SENDING -> it
                        it.sealed.isEmpty() -> it.copy(state = CordnOutboxState.QUEUED)
                        else -> it.copy(state = CordnOutboxState.IN_DOUBT)
                    }
                }
        _entries.update { current -> saved.filter { s -> current.none { it.id == s.id } } + current }
        save()
        attach()
        startBackstop()
    }

    /**
     * The coordinator's manager is (again) available: tell it which of its stream entries may be
     * ours, then send what waits.
     */
    suspend fun attach() {
        val m = manager() ?: return
        _entries.value.forEach { e ->
            if (e.sealed.isNotEmpty()) {
                val envelope = e.envelope(accountPubKey)
                e.sealed.forEach { val _ = runCatching { m.expectOwnMessage(e.gid, it, envelope) } }
            }
        }
        kick()
    }

    /** Queues a message and starts sending it. Returns at once with the entry the chat shows. */
    suspend fun enqueue(
        gid: String,
        kind: Int,
        content: String,
        tags: Array<Array<String>> = emptyArray(),
        /** For a message carrying an attachment: the epoch its file was encrypted for ([CordnOutboxEntry.sealedForEpoch]). */
        sealedForEpoch: Long? = null,
    ): CordnOutboxEntry {
        val createdAt = clock()
        val entry =
            CordnOutboxEntry(
                id = RandomInstance.bytes(8).toHexKey(),
                gid = gid,
                kind = kind,
                content = content,
                tags = tags.map { it.toList() },
                createdAt = createdAt,
                envelopeId = CordnEnvelope.build(accountPubKey, createdAt, kind, tags, content).id,
                sealedForEpoch = sealedForEpoch,
            )
        _entries.update { it + entry }
        save()
        kick()
        return entry
    }

    /** Whether anything of [gid], or of any group, waits for a release: held, or in doubt. */
    fun hasHeld(gid: String? = null): Boolean = _entries.value.any { (it.state == CordnOutboxState.HELD || it.state == CordnOutboxState.IN_DOUBT) && (gid == null || it.gid == gid) }

    /** The queued messages of [gid]. */
    fun entriesOf(gid: String): List<CordnOutboxEntry> = _entries.value.filter { it.gid == gid }

    /** Drops a message from the queue. One being sent at this moment is left to finish. */
    suspend fun cancel(id: String) {
        val gone = _entries.value.firstOrNull { it.id == id } ?: return
        if (gone.state == CordnOutboxState.SENDING) return
        _entries.update { list -> list.filterNot { it.id == id } }
        save()
        manager()?.let { val _ = runCatching { it.forgetOwnMessage(gone.gid, gone.envelopeId) } }
    }

    /** Sends a failed message again, by hand. One in doubt is settled first, like any other. */
    suspend fun retry(id: String) {
        change(id) { if (it.state == CordnOutboxState.FAILED) it.copy(state = if (it.sealed.isEmpty()) CordnOutboxState.QUEUED else CordnOutboxState.IN_DOUBT, error = null, rejected = false) else it }
        kick()
    }

    /**
     * Sends again what is held for [gid], or for every group: the group reads again, the
     * connection is back, or the backstop came round. Returns how many were released.
     */
    suspend fun releaseHeld(gid: String? = null): Int {
        var released = 0
        _entries.update { list ->
            list.map {
                if (it.state == CordnOutboxState.HELD && (gid == null || it.gid == gid)) {
                    released++
                    it.copy(state = CordnOutboxState.QUEUED, held = null)
                } else {
                    it
                }
            }
        }
        if (released > 0) {
            Log.d(TAG) { "released $released held send(s) for ${gid?.take(8) ?: "every group"}" }
            save()
        }
        kick()
        return released
    }

    /** Opens a lane for every group with something to send. */
    fun kick() {
        scope.launch { dispatch() }
    }

    /** Sends until nothing is left that can go now, for tests and a one-shot drain. */
    suspend fun drain() {
        var before: List<CordnOutboxEntry>? = null
        while (true) {
            val running = dispatch()
            if (running.isEmpty()) return
            running.forEach { it.join() }
            val now = _entries.value
            if (now == before) return
            before = now
        }
    }

    /** Stops the backstop. The queue stays on disk. */
    fun close() {
        backstop?.cancel()
        backstop = null
    }

    private fun startBackstop() {
        if (backstop?.isActive == true || backstopMs <= 0) return
        backstop =
            scope.launch {
                while (isActive) {
                    delay(backstopMs)
                    if (_entries.value.any { it.state == CordnOutboxState.HELD || it.state == CordnOutboxState.IN_DOUBT }) releaseHeld()
                }
            }
    }

    private suspend fun dispatch(): List<Job> {
        val gids =
            _entries.value
                .filter { it.state == CordnOutboxState.QUEUED || it.state == CordnOutboxState.IN_DOUBT }
                .map { it.gid }
                .distinct()
        return lanesLock.withLock {
            gids.forEach { gid -> if (lanes[gid]?.isActive != true) lanes[gid] = scope.launch { lane(gid) } }
            lanes.values.filter { it.isActive }
        }
    }

    private suspend fun lane(gid: String) {
        val self = currentCoroutineContext()[Job]

        // Leaves the lane map under its lock, so a message queued after the last look finds no
        // lane and [dispatch] opens one.
        suspend fun leave() = lanesLock.withLock { if (lanes[gid] === self) lanes.remove(gid) }
        try {
            while (true) {
                // The first message of the group that is not failed: a held one holds the ones behind it.
                val head =
                    lanesLock.withLock {
                        _entries.value.firstOrNull { it.gid == gid && it.state != CordnOutboxState.FAILED }.also {
                            if (it == null || (it.state != CordnOutboxState.QUEUED && it.state != CordnOutboxState.IN_DOUBT)) {
                                if (lanes[gid] === self) lanes.remove(gid)
                            }
                        }
                    } ?: return
                val goOn =
                    when (head.state) {
                        CordnOutboxState.QUEUED -> attempt(head)
                        CordnOutboxState.IN_DOUBT -> settle(head)
                        else -> return
                    }
                if (!goOn) return leave()
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { leave() }
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "sending to ${gid.take(8)} stopped", e)
            leave()
        }
    }

    /** One attempt. True when the lane may go on to the next message. */
    private suspend fun attempt(entry: CordnOutboxEntry): Boolean {
        val m = manager()?.takeUnless { it.isClosed } ?: return hold(entry, CordnHeldReason.OFFLINE)
        // An earlier attempt was posted: never a second copy of one that landed.
        if (entry.sealed.isNotEmpty()) m.landed(entry.gid, entry.envelopeId)?.let { return delivered(m, entry, it) }

        change(entry.id) { it.copy(state = CordnOutboxState.SENDING) }
        var sealedNow = false
        return try {
            // Bounded as a whole: a transport whose answer never comes (a coordinator that was
            // paused while the post waited) must not keep the message "sending" and the group's
            // lock held, which stops every read of the group too.
            val sent =
                withTimeoutOrNull(sendTimeoutMs) {
                    m.send(entry.gid, entry.content, entry.kind, entry.tagArray, createdAt = entry.createdAt, sealAtEpoch = entry.sealedForEpoch) { s ->
                        sealedNow = true
                        // Durable before the post: the only way to settle a lost answer after a restart.
                        change(entry.id) { it.copy(sealed = it.sealed + s.sealedBase64) }
                    }
                }
            when {
                sent != null -> delivered(m, entry, sent)
                sealedNow -> inDoubt(entry, IllegalStateException("no answer within ${sendTimeoutMs}ms"))
                else -> hold(entry, CordnHeldReason.OFFLINE)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: CordnGroupException) {
            when {
                e.reason == CordnGroupException.Reason.CATCH_UP_FAILED -> hold(entry, CordnHeldReason.CATCH_UP_FAILED)
                e.reason == CordnGroupException.Reason.BEHIND -> hold(entry, CordnHeldReason.BEHIND)
                e.reason == CordnGroupException.Reason.EPOCH_MOVED -> fail(entry, CordnOutboxEntry.ATTACHMENT_EXPIRED, rejected = false)
                m.isClosed || manager() !== m -> hold(entry, CordnHeldReason.OFFLINE)
                sealedNow -> inDoubt(entry, e)
                else -> fail(entry, e.message, rejected = false)
            }
        } catch (e: CoordinatorRefusedException) {
            Log.i(TAG) { "send ${entry.id} to ${entry.gid.take(8)} refused by the coordinator: ${e.message}" }
            fail(entry, e.message, rejected = true)
        } catch (e: CoordinatorNotSentException) {
            hold(entry, CordnHeldReason.OFFLINE)
        } catch (e: Exception) {
            if (sealedNow) inDoubt(entry, e) else fail(entry, e.message, rejected = false)
        }
    }

    /**
     * A message in doubt: read the group to its end, then look for it. True when the lane may go
     * on (it landed, or it is queued to go again); false when the read failed and nothing is known.
     */
    private suspend fun settle(entry: CordnOutboxEntry): Boolean {
        val m = manager()?.takeUnless { it.isClosed } ?: return false
        m.landed(entry.gid, entry.envelopeId)?.let { return delivered(m, entry, it) }
        try {
            m.readToEnd(entry.gid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG) { "send ${entry.id} stays in doubt: the read of ${entry.gid.take(8)} failed (${e.message})" }
            return false
        }
        m.landed(entry.gid, entry.envelopeId)?.let { return delivered(m, entry, it) }
        Log.i(TAG) { "send ${entry.id} was not on ${entry.gid.take(8)}'s stream after a full read; sending it again" }
        change(entry.id) { it.copy(state = CordnOutboxState.QUEUED, error = null) }
        return true
    }

    private suspend fun delivered(
        m: CordnGroupManager,
        entry: CordnOutboxEntry,
        message: CordnDeliveredMessage,
    ): Boolean {
        _entries.update { list -> list.filterNot { it.id == entry.id } }
        save()
        val _ = runCatching { m.forgetOwnMessage(entry.gid, entry.envelopeId) }
        runCatching { onSent?.invoke(entry, message) }.onFailure { Log.w(TAG, "a sent message's listener failed", it) }
        return true
    }

    private suspend fun hold(
        entry: CordnOutboxEntry,
        reason: CordnHeldReason,
    ): Boolean {
        Log.i(TAG) { "send ${entry.id} to ${entry.gid.take(8)} held ($reason); it goes once the group reads again" }
        change(entry.id) { it.copy(state = CordnOutboxState.HELD, held = reason) }
        return false
    }

    private suspend fun inDoubt(
        entry: CordnOutboxEntry,
        e: Exception,
    ): Boolean {
        Log.i(TAG) { "send ${entry.id} to ${entry.gid.take(8)} is in doubt: the post left and its answer was lost (${e.message})" }
        change(entry.id) { it.copy(state = CordnOutboxState.IN_DOUBT, error = e.message) }
        return false
    }

    private suspend fun fail(
        entry: CordnOutboxEntry,
        error: String?,
        rejected: Boolean,
    ): Boolean {
        change(entry.id) { it.copy(state = CordnOutboxState.FAILED, error = error, rejected = rejected) }
        return true
    }

    private suspend fun change(
        id: String,
        how: (CordnOutboxEntry) -> CordnOutboxEntry,
    ) {
        _entries.update { list -> list.map { if (it.id == id) how(it) else it } }
        save()
    }

    @kotlin.concurrent.Volatile
    private var unreadable = false

    private suspend fun save() {
        if (unreadable) return
        saveLock.withLock {
            runCatching { store.save(_entries.value) }.onFailure { Log.w(TAG, "could not save the send queue", it) }
        }
    }

    companion object {
        private const val TAG = "CordnOutbox"

        /** How often held and in-doubt messages are tried again when nothing else released them (Staircase's 30 s pass). */
        const val HELD_BACKSTOP_MS = 30_000L

        /** The longest one send may take, catch-up and post together, before it is in doubt (or held, if it never sealed). */
        const val SEND_TIMEOUT_MS = 90_000L
    }
}
