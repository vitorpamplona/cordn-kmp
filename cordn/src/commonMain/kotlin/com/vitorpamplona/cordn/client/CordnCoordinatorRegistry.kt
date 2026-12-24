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

import com.vitorpamplona.cordn.spec00Coordinator.CoordinatorException
import com.vitorpamplona.cordn.spec00Coordinator.CoordinatorServerInfo
import com.vitorpamplona.cordn.spec00Coordinator.ICoordinator
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.utils.Log
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/**
 * Everything one account needs to talk to one coordinator.
 *
 * The three pieces are scoped together because they are scoped the same way:
 * a `gid` (`spec/00.md` §3), a `kp_ref` (§4.2), and a cursor (`spec/02.md` §7)
 * are all only meaningful relative to the coordinator that issued them. Handing
 * a manager the wrong store is not a subtle bug — it is one group's MLS state
 * answering for another's.
 */
interface CordnCoordinatorScope {
    val coordinator: ICoordinator
    val groupStore: CordnGroupStore
    val keyPackageStore: CordnKeyPackageStore

    /** What the coordinator says about itself, if this scope performed a handshake. */
    suspend fun serverInfo(): CoordinatorServerInfo? = null

    /** Releases the transport. The stores outlive it; only the wire closes. */
    suspend fun close()
}

/**
 * Opens a [CordnCoordinatorScope] — the seam where the real transport enters.
 *
 * Production supplies relay-backed `CvmTransport` and encrypted-at-rest stores;
 * tests supply the fixture. Nothing above this interface knows which.
 */
fun interface CordnCoordinatorScopeFactory {
    suspend fun open(
        accountPubKey: HexKey,
        config: CoordinatorConfig,
    ): CordnCoordinatorScope
}

/** One account's live connection to one coordinator. */
class CordnSession(
    config: CoordinatorConfig,
    val manager: CordnGroupManager,
    val keyPackages: CordnKeyPackages,
    val health: CoordinatorHealth,
    private val scope: CordnCoordinatorScope,
    /** Seconds. Injected so tests are not at the mercy of the wall clock. */
    private val clock: () -> Long = { TimeUtils.now() },
) {
    /**
     * This coordinator's address and the user's name for it.
     *
     * Settable only through [relabel], and only for the name: everything else
     * here is the address the transport was opened against, so changing it
     * without reopening would leave the session pointing somewhere it is not
     * connected.
     */
    var config: CoordinatorConfig = config
        private set

    val coordinatorPubKey: HexKey get() = config.pubKey

    /**
     * A new name for the same coordinator, leaving the connection alone.
     *
     * A label is not part of a coordinator's address -- §8.5 makes the pubkey
     * its identity -- and nothing under this class reads one;
     * `CordnCoordinatorStore` is the only reader, when it writes the list to
     * disk. So a rename must not take the reopen path [replaceConfig] uses for
     * a corrected relay: that builds a new [CordnGroupManager], and anything
     * still holding the old one (`CordnSyncLoop` captures it for the life of
     * the loop) would be left polling a transport that has been closed.
     */
    internal fun relabel(newLabel: String?) {
        config = config.copy(label = newLabel)
    }

    /**
     * What this coordinator learns about [gid], answered from everything the
     * session holds rather than everything one object happens to see.
     *
     * The manager alone cannot say whether this account has a KeyPackage
     * published here: it only knows what it published itself, this run, so
     * after a relaunch it would report "no" about a KeyPackage sitting on the
     * coordinator right now. The KeyPackage store knows, and the session is
     * the first place that holds both.
     */
    suspend fun exposure(gid: String): GroupExposure = manager.exposure(gid, publishedKeyPackage = keyPackages.hasPublished())

    /**
     * What this coordinator says about itself. Claims, never identity (§8.5).
     *
     * Counts against [health] like any other call. It is a real round trip to
     * the coordinator, and it is usually the *first* one a reader makes — the
     * settings screen offers it precisely so someone can find out whether a
     * coordinator they just added answers at all. Leaving it out had that
     * screen say "Nothing asked of it yet" directly underneath what the
     * coordinator had just answered.
     *
     * An answer counts as a success and a throw as a failure; `null` counts as
     * neither. A scope returns `null` when it did no handshake at all, so
     * treating that as a success would report a coordinator as reachable on
     * the strength of a call that never left the device.
     */
    suspend fun serverInfo(): CoordinatorServerInfo? =
        try {
            scope.serverInfo()?.also { health.recordSuccess(clock()) }
        } catch (e: Exception) {
            health.recordFailure(clock(), e.message)
            throw e
        }

    /** How many of this session's responses arrived reassembled over CEP-22. */
    val oversizedTransfers: Int get() = scope.coordinator.oversizedTransfers

    /**
     * Asks to be added to [gid], naming [keyPackageRef] or, when null, a freshly published one.
     *
     * Fresh by default because there is no way to be added without a KeyPackage on this
     * coordinator (`spec/00.md` §4.2 gives cordn no KeyPackage event kind), and because one
     * published earlier may already have been taken by somebody's invitation: KeyPackages are
     * single-use, so naming a spent one asks to be added with a key nobody can use. Publishing is
     * attributable (§8.4), which is what asking strangers to add you already is.
     */
    suspend fun requestToJoin(
        gid: String,
        keyPackageRef: String? = null,
    ): Long = manager.requestToJoin(gid, keyPackageRef ?: keyPackages.publishNew().keyPackageRef)

    /**
     * Quiesces the manager (see [CordnGroupManager.close]) and closes the transport under it.
     *
     * In that order of effect but not of calls: new work is refused first, then the transport
     * closes, then the group locks are taken and everything saved. An operation holds its
     * group's lock across its coordinator calls (a send's post, a Commit's read to the end), and
     * a call that never answers ends only when its transport does, as a [CoordinatorException];
     * taking the locks first waited on it forever, and with the registry's lock held, every
     * other coordinator with it.
     */
    internal suspend fun close() {
        manager.refuseNewWork()
        try {
            scope.close()
        } finally {
            manager.close()
        }
    }
}

/**
 * One [CordnSession] per coordinator, for one account.
 *
 * ## Why this exists rather than a single manager
 *
 * `CordnGroupManager`'s KDoc says a `gid` is unique only within a coordinator.
 * That is not a caching detail — it is the reason a registry has to be keyed by
 * coordinator and can never merge two. Two coordinators can both serve
 * `gid = "abc"`, and they are two unrelated groups with different members,
 * different epochs and different ratchet trees. A flat map from `gid` to
 * manager would let one answer for the other; from the user's side that looks
 * like a group whose history changes when the coordinator it came from does.
 *
 * ## Why it is idempotent, under a lock
 *
 * [session] returns the *same* session for a coordinator it already holds, and
 * serialises concurrent opens. A second `CordnGroupManager` for one coordinator
 * would deserialise its own copy of every `MlsGroup` from the same store; both
 * would then commit against the same epoch and each would save over the other.
 * MLS has no recovery from that — the ratchet tree forks and every message
 * after it fails to decrypt. The UI and the sync loop both reach for a session,
 * so "two callers at once" is the ordinary case, not a race to dismiss.
 *
 * Nothing here is Marmot's, and Marmot has no equivalent to borrow. Marmot
 * groups live on relays, so one `MarmotManager` serves an account outright and
 * there is nothing to key a registry by; a cordn account has one of these per
 * coordinator because the coordinator is what makes its ids mean anything. The
 * two stay separate under the §3.1 rule in
 * Amethyst's `amethyst/plans/2026-09-19-cordn-ui.md`.
 */
private const val TAG = "CordnCoordinatorRegistry"

class CordnCoordinatorRegistry(
    val accountPubKey: HexKey,
    private val scopes: CordnCoordinatorScopeFactory,
    /**
     * When set, a device that has handed its groups to another refuses to open or reuse a session
     * ([CordnHandedOffException]): two devices committing from one MLS leaf fork the ratchet tree,
     * and MLS does not recover. A label-only change is still allowed; it advances no epoch.
     */
    private val handoff: CordnHandoffState? = null,
    /**
     * The account's signer, for the account identity proof every leaf of this account carries
     * ([com.vitorpamplona.cordn.groups.CordnAccountIdentityProof]). Null writes none, and
     * Staircase shows this account as "key not confirmed".
     */
    private val proofSigner: NostrSigner? = null,
) {
    private val lock = Mutex()

    /** Written under [lock] only. */
    private val sessions = mutableMapOf<HexKey, CordnSession>()

    /** A copy of [sessions] for readers outside [lock], replaced whole by [publish]. */
    @Volatile
    private var published: Map<HexKey, CordnSession> = emptyMap()

    private val _coordinators = MutableStateFlow<List<CoordinatorConfig>>(emptyList())

    /** The coordinators this account currently has a session for. */
    val coordinators: StateFlow<List<CoordinatorConfig>> = _coordinators.asStateFlow()

    /**
     * The session for [config], opening one if this account has none.
     *
     * Idempotent by coordinator pubkey: the same call twice gives the same
     * session, never a second manager over the same store.
     *
     * A [config] that differs from the open one reopens the transport, because
     * the transport is bound to the relays — but the same stores come back, so
     * the groups and published KeyPackages survive. Correcting a relay or
     * renaming a coordinator has not made it a different coordinator.
     */
    suspend fun session(config: CoordinatorConfig): CordnSession =
        lock.withLock {
            sessions[config.pubKey]?.let { existing ->
                when {
                    existing.config == config -> {
                        existing.also { handoff?.requireNotHandedOff() }
                    }

                    // Only the name changed. Reopening for that would cost the
                    // connection and orphan whoever holds the current manager,
                    // for a field the transport has never read.
                    existing.config.copy(label = config.label) == config -> {
                        existing.also {
                            it.relabel(config.label)
                            publish()
                        }
                    }

                    else -> {
                        handoff?.requireNotHandedOff()
                        replaceConfig(existing, config)
                    }
                }
            } ?: run {
                handoff?.requireNotHandedOff()
                open(config).also { publish() }
            }
        }

    /** The session for [coordinatorPubKey], or null if none is open. */
    fun sessionOrNull(coordinatorPubKey: HexKey): CordnSession? = published[coordinatorPubKey]

    /**
     * Runs [block] while the open session for [coordinatorPubKey], if any, leaves [gid] alone
     * ([CordnGroupManager.whileIdle]). The guard [CordnLocalState.read] wants:
     * `CordnLocalState.read(coordinators, registry::whileIdle) { storesFor(it) }`.
     */
    suspend fun whileIdle(
        coordinatorPubKey: HexKey,
        gid: String,
        block: suspend () -> Unit,
    ) {
        val manager = sessionOrNull(coordinatorPubKey)?.manager
        if (manager == null) block() else manager.whileIdle(gid, block)
    }

    /**
     * Restores sessions for [configs] and closes any coordinator not in it.
     *
     * The closing half is what makes this a restore rather than a bulk add: a
     * coordinator the user removed on another launch must not come back to life
     * because its session happened to still be open.
     */
    suspend fun restore(configs: List<CoordinatorConfig>) {
        configs.forEach { session(it) }
        lock.withLock {
            val keep = configs.map { it.pubKey }.toSet()
            sessions.keys.filter { it !in keep }.forEach { sessions.remove(it)?.close() }
            publish()
        }
    }

    /**
     * Closes the session for [coordinatorPubKey] and forgets it.
     *
     * The stores are **not** wiped. Forgetting a coordinator is not the same as
     * leaving its groups: cordn-web separates removing a coordinator from
     * purging it (`CoordinatorPurgeDialog`), and quietly destroying group state
     * here would make an undo impossible. A purge is a store-level operation and
     * belongs to whoever owns the stores.
     */
    suspend fun forget(coordinatorPubKey: HexKey) {
        lock.withLock {
            sessions.remove(coordinatorPubKey)?.close()
            publish()
        }
    }

    /** Closes every session. Call when the account logs out. */
    suspend fun close() {
        lock.withLock {
            sessions.values.forEach { it.close() }
            sessions.clear()
            publish()
        }
    }

    /**
     * Writes the account identity proof into this account's own leaf in groups that lack one,
     * at most [maxCommits] groups per call ([CordnGroupManager.ensureOwnLeafProof]): each is a
     * commit, so they are spread out rather than made all at once. A group that fails (behind,
     * a lost race) is skipped and tried on a later call.
     *
     * @return how many groups got their proof.
     */
    suspend fun ensureLeafProofs(maxCommits: Int = 1): Int {
        if (proofSigner == null) return 0
        var made = 0
        for (session in published.values) {
            for (gid in session.manager.gids.value) {
                if (made >= maxCommits) return made
                try {
                    if (session.manager.ensureOwnLeafProof(gid)) made++
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    Log.w(TAG, "could not write the identity proof into ${gid.take(8)}: ${e.message}", e)
                }
            }
        }
        return made
    }

    /**
     * Every invitation waiting for this account on the open coordinators, opened but not answered.
     *
     * One round trip per open coordinator, made when asked and at no other time: every call to a
     * coordinator is metadata (§8), so a badge that stayed up to date would tell each coordinator
     * how often this account opens the app. A coordinator that fails to answer is reported, not
     * dropped: "we could not ask" and "there is nothing for you" mean opposite things.
     */
    suspend fun invitations(): CordnInvitations {
        val pending = mutableListOf<CordnInvitation>()
        val skipped = mutableListOf<CordnSkippedInvitation>()
        val unreachable = mutableListOf<CordnCoordinatorFailure>()
        coordinators.value.forEach { config ->
            val session = sessionOrNull(config.pubKey) ?: return@forEach
            try {
                val inbox = session.manager.pendingWelcomes(session.keyPackages::bundleFor)
                pending += inbox.pending.map { CordnInvitation(config, it) }
                skipped += inbox.skipped.map { CordnSkippedInvitation(config, it.keyPackageRef, it.reason) }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "could not read invitations from ${config.pubKey.take(8)}: ${e.message}", e)
                unreachable += CordnCoordinatorFailure(config, e.message ?: "the coordinator did not answer")
            }
        }
        return CordnInvitations(pending, skipped, unreachable)
    }

    /**
     * Which of [roster] [coordinatorPubKey] could deliver a Welcome to.
     *
     * An invitation is a Welcome addressed to a KeyPackage the invitee published *there*, so a
     * coordinator holding none for somebody cannot invite them at all. One `kp_list` answers for
     * the whole roster; `kp_take` by identity would consume a single-use package, so it is never
     * a probe. Answers only for a coordinator with an open session: opening one is what commits
     * to it, and a screen that is still only looking must not do that on the user's behalf.
     */
    suspend fun coverage(
        coordinatorPubKey: HexKey,
        roster: Set<HexKey>,
    ): CordnCoverage {
        val identities =
            sessionOrNull(coordinatorPubKey)?.keyPackages?.identitiesWithKeyPackages()
                ?: return CordnCoverage(coordinatorPubKey, emptySet(), roster, answered = false)
        val reachable = roster.filterTo(mutableSetOf()) { it in identities }
        return CordnCoverage(coordinatorPubKey, reachable, roster - reachable, answered = true)
    }

    private suspend fun replaceConfig(
        existing: CordnSession,
        config: CoordinatorConfig,
    ): CordnSession {
        // Same coordinator, different address or label. The transport is bound
        // to the relays, so it is reopened; the stores are not, so the groups
        // and published KeyPackages survive untouched. The old manager is
        // quiesced first (every group saved, every later call refused), so the
        // new one restores what the old one last held and nothing the old one
        // does afterwards can land over it.
        sessions.remove(config.pubKey)
        publish()
        existing.close()
        return open(config).also { publish() }
    }

    private suspend fun open(config: CoordinatorConfig): CordnSession {
        val scope = scopes.open(accountPubKey, config)
        val health = CoordinatorHealth()
        val keyPackages = CordnKeyPackages(accountPubKey, scope.coordinator, scope.keyPackageStore, proofSigner)
        val manager =
            CordnGroupManager(
                accountPubKey = accountPubKey,
                config = config,
                coordinator = scope.coordinator,
                store = scope.groupStore,
                health = health,
                proofSigner = proofSigner,
            )
        // A Welcome answered is a single-use KeyPackage whose private half has no use left.
        manager.onKeyPackageSpent = keyPackages::spent
        val session =
            CordnSession(
                config = config,
                manager = manager,
                keyPackages = keyPackages,
                health = health,
                scope = scope,
            )
        // Restored here rather than left to the caller. A session that does not
        // know its own groups is not a usable session — it reports none, and
        // the first commit it makes for a group it forgot about starts from
        // epoch zero against a coordinator that is not there. Forgetting to
        // call this would look like "my groups are gone", which is also what a
        // real failure looks like.
        try {
            session.manager.restore()
            session.keyPackages.restore()
        } catch (e: Exception) {
            // Not a session, so nothing else will close what was opened for it: every retry
            // would leave another transport behind.
            scope.close()
            throw e
        }

        sessions[config.pubKey] = session
        return session
    }

    private fun publish() {
        published = sessions.toMap()
        _coordinators.value = sessions.values.map { it.config }
    }
}

/** One invitation, and which coordinator it came through. */
data class CordnInvitation(
    val coordinator: CoordinatorConfig,
    val welcome: OpenedWelcome,
)

/** An invitation that could not be opened, and why: the reason is for a person to read. */
data class CordnSkippedInvitation(
    val coordinator: CoordinatorConfig,
    val keyPackageRef: String,
    val reason: String,
)

/** A coordinator that did not answer. Not the same as one with nothing to say. */
data class CordnCoordinatorFailure(
    val coordinator: CoordinatorConfig,
    val reason: String,
)

/** What every open coordinator had waiting. */
data class CordnInvitations(
    val pending: List<CordnInvitation>,
    val skipped: List<CordnSkippedInvitation>,
    val unreachable: List<CordnCoordinatorFailure>,
) {
    val isEmpty: Boolean get() = pending.isEmpty() && skipped.isEmpty() && unreachable.isEmpty()
}

/**
 * What one coordinator could do with a roster.
 *
 * [answered] apart from [unreachable] deliberately: an empty [reachable] on an unanswered
 * coordinator means nobody asked it, not that it holds nothing. Folding the two together turns a
 * missing session or a failed call into a claim about the people in the roster.
 */
data class CordnCoverage(
    val coordinatorPubKey: HexKey,
    val reachable: Set<HexKey>,
    val unreachable: Set<HexKey>,
    val answered: Boolean,
)
