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

import com.vitorpamplona.cordn.spec00Coordinator.AvailableKeyPackage
import com.vitorpamplona.cordn.spec00Coordinator.ConsumedJoinRequestRef
import com.vitorpamplona.cordn.spec00Coordinator.ConsumedWelcomeRef
import com.vitorpamplona.cordn.spec00Coordinator.CoordinatorRefusedException
import com.vitorpamplona.cordn.spec00Coordinator.GroupMessage
import com.vitorpamplona.cordn.spec00Coordinator.ICoordinator
import com.vitorpamplona.cordn.spec00Coordinator.JoinRequest
import com.vitorpamplona.cordn.spec00Coordinator.PendingWelcome
import com.vitorpamplona.cordn.spec00Coordinator.PostedMessage
import com.vitorpamplona.cordn.spec00Coordinator.PublishedKeyPackage
import com.vitorpamplona.cordn.spec00Coordinator.TakenKeyPackage
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay

/**
 * A coordinator that behaves, in memory.
 *
 * It models the two things `spec/00.md` makes the coordinator responsible for
 * and that the manager's correctness depends on: a **monotonic per-group
 * cursor** and **per-account Welcome inboxes**. Everything else it stores
 * verbatim, which is also what a real one does — §8: it cannot parse payloads
 * and does not try.
 *
 * Wire shapes are not this fake's job. Those are pinned against cordn's own zod
 * schemas in `quartz`'s `CoordinatorContractVectorTest`; here the point is the
 * manager's behaviour on top of them.
 */
class FakeCoordinator(
    /** The account the manager under test is calling as, for Welcome routing. */
    private val callerPubKey: HexKey,
) : ICoordinator {
    /**
     * A second account's view of *this* coordinator's storage.
     *
     * The caller is fixed at construction because Welcome routing depends on
     * it, so two accounts on one coordinator need two instances over one set
     * of maps rather than one instance with a mutable caller. Everything
     * stored is shared; only who is asking differs — which is exactly the
     * situation a join request exists to handle.
     */
    fun viewAs(otherPubKey: HexKey): FakeCoordinator =
        FakeCoordinator(otherPubKey).also {
            it.keyPackages = keyPackages
            it.welcomes = welcomes
            it.streams = streams
            it.joinRequests = joinRequests
            it.sequence = sequence
        }

    class StoredKeyPackage(
        val pubKey: HexKey,
        val keyPackageRef: String,
        val base64: String,
        /**
         * The signed `kp_publish` request event (`spec/00.md` §7), or null when
         * this fake recorded the publish itself.
         *
         * Null is structural, not laziness. `ICoordinator.publishKeyPackage`
         * carries a ref and bytes and nothing else — the publication event is
         * the *transport's* request event, which `CoordinatorClient` supplies
         * and a fake sitting directly on the interface never sees. So this fake
         * can say a package exists but cannot make it takeable;
         * `CordnFixtureCoordinator`, which handles the request itself, can.
         * Seed one with [seedKeyPackage] when a test needs an invite to work.
         */
        val publicationEvent: Event?,
        val lastResort: Boolean = false,
    )

    var keyPackages = mutableMapOf<String, StoredKeyPackage>()
    var welcomes = mutableMapOf<HexKey, MutableList<PendingWelcome>>()
    var streams = mutableMapOf<String, MutableList<GroupMessage>>()
    var joinRequests = mutableMapOf<String, MutableList<JoinRequest>>()

    /** Every method name called, in order. */
    val calls = mutableListOf<String>()

    /** The coordinator's cursor, shared by every [viewAs] of it as the real one's is. */
    class Sequence {
        var cursor = 0L
    }

    private var sequence = Sequence()
    private var clock = 1_757_000_000L

    /** Fails the next [failNext] calls, to exercise the health surface. */
    var failNext = 0

    /** Fails the next `msg_post` without storing it: the post never landed. */
    var failNextPost = false

    /** Refuses the next `msg_post` with a JSON-RPC error: the coordinator said no. */
    var refuseNextPost = false

    /** Stores the next `msg_post` and then fails it: it landed, and the answer was lost. */
    var storeThenFailNextPost = false

    /**
     * Runs once, inside the next `msg_post`, before its cursor is assigned: what somebody else
     * posting at that moment looks like, so their message is sequenced first.
     */
    var beforeNextPost: (suspend () -> Unit)? = null

    /**
     * Fails the next `msg_post` and keeps it, unsequenced, until [releaseHeld]: a request still
     * travelling over the relays when the client gave up on it, which the coordinator sequences
     * later.
     */
    var holdNextPost = false

    private val held = mutableListOf<Pair<String, String>>()

    /** Sequences every post [holdNextPost] kept, as the coordinator finally receiving them. */
    fun releaseHeld() {
        held.forEach { (gid, sealed) -> inject(gid, sealed) }
        held.clear()
    }

    /** Fails the next `welcome_store`. */
    var failNextWelcomeStore = false

    /** Virtual milliseconds every `msg_post` takes, so concurrent callers interleave. */
    var postDelayMs = 0L

    /**
     * Sequences the next `msg_post` and then never answers it: a coordinator that took the post
     * and whose answer the transport never hands back.
     */
    var storeThenHangNextPost = false

    /** Virtual milliseconds every `msg_fetch_many` takes: a coordinator slow to answer. */
    var fetchDelayMs = 0L

    /** Keeps the next `msg_sub_many` open after its replay until this completes, as a live stream stays open. */
    var holdSubscription: CompletableDeferred<Unit>? = null

    /** Holds every `tools/list` until this completes: a coordinator that never says what it has. */
    var holdToolList: CompletableDeferred<Unit>? = null

    /** How many messages one `msg_fetch_many` returns at most, as a real coordinator pages. */
    var pageSize = Int.MAX_VALUE

    /** Appends [sealedBase64] to [gid]'s stream as if somebody posted it. */
    fun inject(
        gid: String,
        sealedBase64: String,
    ) {
        streams.getOrPut(gid) { mutableListOf() } += GroupMessage(gid, ++sequence.cursor, sealedBase64, clock++)
    }

    /** Pre-loads a KeyPackage as if its owner had published it. */
    fun seedKeyPackage(stored: StoredKeyPackage) {
        keyPackages[stored.keyPackageRef] = stored
    }

    /** Everything posted to [gid], oldest first. */
    fun posted(gid: String): List<String> = streams[gid].orEmpty().map { it.sealedBase64 }

    private fun record(method: String) {
        calls += method
        if (failNext > 0) {
            failNext--
            throw IllegalStateException("$method failed")
        }
    }

    override suspend fun publishKeyPackage(
        keyPackageRef: String,
        keyPackageBase64: String,
    ): PublishedKeyPackage {
        record("kp_publish")
        // Stored, so `kp_list` serves it back the way a real coordinator does.
        // It used to return a receipt and keep nothing, which is invisible
        // until someone tests `topUp` -- that counts what the coordinator
        // holds, so against a fake that forgets, it publishes forever.
        keyPackages[keyPackageRef] =
            StoredKeyPackage(callerPubKey, keyPackageRef, keyPackageBase64, publicationEvent = null)
        return PublishedKeyPackage(keyPackageRef, false, clock++)
    }

    override suspend fun removeKeyPackages(keyPackageRefs: List<String>): List<String> {
        record("kp_remove")
        return keyPackageRefs.filter { keyPackages.remove(it) != null }
    }

    override suspend fun listKeyPackages(): List<AvailableKeyPackage> {
        record("kp_list")
        return keyPackages.values.map { AvailableKeyPackage(it.pubKey, it.keyPackageRef, it.lastResort, clock) }
    }

    override suspend fun takeKeyPackage(id: String): TakenKeyPackage? {
        record("kp_take")
        // `id` accepts a ref or an account hex, like the real one.
        // Only a seeded package is takeable: without the publication event
        // there is nothing for §9 verification to check, and handing back a
        // package that cannot be verified would test a path no real
        // coordinator can produce. See [StoredKeyPackage.publicationEvent].
        val stored =
            keyPackages[id]?.takeIf { it.publicationEvent != null }
                ?: keyPackages.values.firstOrNull { it.pubKey == id && it.publicationEvent != null }
                ?: return null
        return TakenKeyPackage(stored.pubKey, stored.keyPackageRef, stored.lastResort, clock++, stored.publicationEvent!!)
    }

    override suspend fun storeWelcome(
        targetPubKey: HexKey,
        keyPackageRef: String,
        welcomeBase64: String,
        after: Long?,
    ): Long {
        record("welcome_store")
        if (failNextWelcomeStore) {
            failNextWelcomeStore = false
            throw IllegalStateException("welcome_store failed")
        }
        val at = clock++
        welcomes.getOrPut(targetPubKey) { mutableListOf() } += PendingWelcome(keyPackageRef, welcomeBase64, at, after)
        return at
    }

    override suspend fun takeWelcomes(consumed: List<ConsumedWelcomeRef>): List<PendingWelcome> {
        record("welcome_take")
        val mine = welcomes[callerPubKey].orEmpty()
        consumed.forEach { ack -> welcomes[callerPubKey]?.removeAll { it.keyPackageRef == ack.keyPackageRef && it.at == ack.at } }
        return mine.toList()
    }

    override suspend fun storeJoinRequest(
        gid: String,
        keyPackageRef: String,
    ): Long {
        record("join_request_store")
        val at = clock++
        // Keyed by group, not by caller: any member of the group can serve it,
        // which is what `spec/01.md` §5.3 leaves open.
        joinRequests.getOrPut(gid) { mutableListOf() } += JoinRequest(gid, callerPubKey, keyPackageRef, at)
        return at
    }

    override suspend fun takeJoinRequests(
        gids: List<String>,
        consumed: List<ConsumedJoinRequestRef>,
    ): List<JoinRequest> {
        record("join_request_take_many")
        consumed.forEach { ack ->
            joinRequests[ack.gid]?.removeAll { it.gid == ack.gid && it.pubKey == ack.pubKey && it.at == ack.at }
        }
        return gids.flatMap { joinRequests[it].orEmpty() }
    }

    override suspend fun postMessage(
        gid: String,
        sealedBase64: String,
    ): PostedMessage {
        record("msg_post")
        if (postDelayMs > 0) delay(postDelayMs)
        if (holdNextPost) {
            holdNextPost = false
            held += gid to sealedBase64
            throw IllegalStateException("msg_post timed out")
        }
        beforeNextPost?.let {
            beforeNextPost = null
            it()
        }
        if (refuseNextPost) {
            refuseNextPost = false
            throw CoordinatorRefusedException("msg_post failed: group is read-only", -32000)
        }
        if (failNextPost) {
            failNextPost = false
            throw IllegalStateException("msg_post failed")
        }
        // Monotonic across the whole coordinator, which is stricter than
        // spec/00.md §4 requires (per group) and so a safe stand-in.
        val assigned = ++sequence.cursor
        val at = clock++
        streams.getOrPut(gid) { mutableListOf() } += GroupMessage(gid, assigned, sealedBase64, at)
        if (storeThenFailNextPost) {
            storeThenFailNextPost = false
            throw IllegalStateException("msg_post timed out")
        }
        if (storeThenHangNextPost) {
            storeThenHangNextPost = false
            awaitCancellation()
        }
        // The `at` it was filed under, which a fetch reports too.
        return PostedMessage(gid, assigned, at)
    }

    override suspend fun fetchMessages(cursors: Map<String, Long?>): List<GroupMessage> {
        record("msg_fetch_many")
        if (fetchDelayMs > 0) delay(fetchDelayMs)
        return cursors.entries
            .flatMap { (gid, after) -> streams[gid].orEmpty().filter { it.cursor > (after ?: 0L) } }
            .sortedBy { it.cursor }
            .take(pageSize)
    }

    override suspend fun subscribeMessages(
        cursors: Map<String, Long?>,
        timeoutMs: Long,
        onMessage: (GroupMessage) -> Unit,
    ) {
        record("msg_sub_many")
        fetchMessages(cursors).forEach(onMessage)
        holdSubscription?.let {
            holdSubscription = null
            it.await()
        }
    }

    override suspend fun supportsLiveSignals(): Boolean {
        record("tools/list")
        holdToolList?.await()
        return false
    }
}
