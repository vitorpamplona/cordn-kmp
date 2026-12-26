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

import com.vitorpamplona.cordn.spec03Payloads.SealedPayload
import com.vitorpamplona.mls.crypto.MlsCryptoProvider
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * The kinds of a live signal, cordn's `spec/applications/live-signals.md` (a draft) §4: the
 * Nostr ephemeral range. One never travels as a stored message, and nothing else travels live.
 */
object CordnLiveKinds {
    const val PRESENCE = 20000
    const val TYPING = 20001
    const val CALL_PRESENCE = 20002

    fun isLive(kind: Int): Boolean = kind in 20000..29999
}

/** What a live signal says: the part its sender chooses. */
sealed interface CordnLiveState {
    val kind: Int

    /** The `state` tag. */
    val state: String

    /** Kind 20000: `online` while here, `offline` on leaving. */
    data class Presence(
        val online: Boolean,
    ) : CordnLiveState {
        override val kind get() = CordnLiveKinds.PRESENCE
        override val state get() = if (online) "online" else "offline"
    }

    /** Kind 20001: `start` renews a typing lease, `stop` ends it. */
    data class Typing(
        val typing: Boolean,
    ) : CordnLiveState {
        override val kind get() = CordnLiveKinds.TYPING
        override val state get() = if (typing) "start" else "stop"
    }

    /** Kind 20002: `join` and `leave` of the call [call] names (at most 256 characters). */
    data class Call(
        val call: String,
        val joined: Boolean,
    ) : CordnLiveState {
        override val kind get() = CordnLiveKinds.CALL_PRESENCE
        override val state get() = if (joined) "join" else "leave"
    }
}

/**
 * A live signal that opened: sealed under the group's current epoch, well formed, and signed by
 * a current leaf of [pubKey]. [state] is null for a valid signal of a live kind this client does
 * not know, which is to be ignored. [createdAt] is the sender's clock: never used for expiry.
 */
data class CordnLiveSignal(
    val gid: String,
    val pubKey: HexKey,
    /** The sender's app session: what tells two devices on one leaf apart. */
    val session: String,
    val createdAt: Long,
    /** The envelope id. Signals are deduplicated by it. */
    val id: HexKey,
    val kind: Int,
    val state: CordnLiveState?,
)

/**
 * The live envelope of `live-signals.md` §3: a Nostr-shaped event with no `sig`, carrying
 * `mls_sig` instead, an MLS labeled signature (label [SIGNATURE_LABEL]) by the sender's leaf key
 * over the UTF-8 of `JSON.stringify([gid, id])`. Sealed like a payload ([SealedPayload]) under
 * the current epoch's exporter key and posted with `msg_post_live`.
 *
 * It is not an MLS application message: building or opening one moves no ratchet and changes no
 * group state. Every failure to open is a silent null (§3.1), with no side effect.
 */
@OptIn(ExperimentalEncodingApi::class)
object CordnLiveSignalCodec {
    const val SIGNATURE_LABEL = "cordn-live-signal-v1"
    const val MAX_SESSION_CHARS = 64
    const val MAX_CALL_CHARS = 256

    private val json = Json { ignoreUnknownKeys = true }

    /** What `mls_sig` signs: `JSON.stringify([gid, id])`, no whitespace. */
    fun signedContent(
        gid: String,
        id: HexKey,
    ): ByteArray = JsonArray(listOf(JsonPrimitive(gid), JsonPrimitive(id))).toString().encodeToByteArray()

    fun validSession(session: String): Boolean =
        session.isNotEmpty() &&
            session.length <= MAX_SESSION_CHARS &&
            session.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }

    fun validCall(call: String): Boolean = call.isNotEmpty() && call.length <= MAX_CALL_CHARS

    private fun tagsOf(
        gid: String,
        session: String,
        state: CordnLiveState,
    ): Array<Array<String>> {
        val tags = mutableListOf(arrayOf("g", gid), arrayOf("session", session))
        if (state is CordnLiveState.Call) {
            require(validCall(state.call)) { "invalid call id" }
            tags += arrayOf("call", state.call)
        }
        tags += arrayOf("state", state.state)
        return tags.toTypedArray()
    }

    /** The envelope JSON for [state], signed with [signingKey] (the sender's current leaf key). `content` is empty. */
    fun build(
        gid: String,
        pubKey: HexKey,
        session: String,
        state: CordnLiveState,
        createdAt: Long,
        signingKey: ByteArray,
    ): String {
        require(validSession(session)) { "invalid live session id" }
        val tags = tagsOf(gid, session, state)
        val id = EventHasher.hashId(pubKey, createdAt, state.kind, tags, "")
        val sig = MlsCryptoProvider.signWithLabel(signingKey, SIGNATURE_LABEL, signedContent(gid, id))
        return buildJsonObject {
            put("id", JsonPrimitive(id))
            put("pubkey", JsonPrimitive(pubKey))
            put("created_at", JsonPrimitive(createdAt))
            put("kind", JsonPrimitive(state.kind))
            put("tags", buildJsonArray { tags.forEach { t -> add(buildJsonArray { t.forEach { add(JsonPrimitive(it)) } }) } })
            put("content", JsonPrimitive(""))
            put("mls_sig", JsonPrimitive(Base64.encode(sig)))
        }.toString()
    }

    /** `msg_64` for `msg_post_live`: [envelopeJson] sealed under [exporterKey], the current epoch's payload key. */
    fun seal(
        exporterKey: ByteArray,
        envelopeJson: String,
    ): String = SealedPayload.seal(envelopeJson.encodeToByteArray(), exporterKey)

    /**
     * The signal in a live frame's [sealedBase64], or null for anything that is not one: another
     * key's, not an envelope, carrying `sig`, no `mls_sig`, an id that does not recompute, a `g`
     * that is not [gid], a missing, repeated or malformed tag, a durable kind, or a signature no
     * current leaf of the claimed pubkey verifies ([signatureKeysOf] is empty for a non-member).
     */
    fun open(
        exporterKey: ByteArray,
        gid: String,
        sealedBase64: String,
        signatureKeysOf: (HexKey) -> List<ByteArray>,
    ): CordnLiveSignal? =
        try {
            openOrThrow(exporterKey, gid, sealedBase64, signatureKeysOf)
        } catch (_: Exception) {
            null
        }

    private fun openOrThrow(
        exporterKey: ByteArray,
        gid: String,
        sealedBase64: String,
        signatureKeysOf: (HexKey) -> List<ByteArray>,
    ): CordnLiveSignal? {
        val obj = json.parseToJsonElement(SealedPayload.open(sealedBase64, exporterKey).decodeToString()) as? JsonObject ?: return null
        if ("sig" in obj) return null
        val mlsSig = obj.string("mls_sig")?.let { Base64.decode(it) } ?: return null
        val id = obj.string("id") ?: return null
        val pubKey = obj.string("pubkey") ?: return null
        val createdAt = obj.number("created_at") ?: return null
        val kind = obj.number("kind")?.takeIf { it in 0..Int.MAX_VALUE }?.toInt() ?: return null
        val content = obj.string("content") ?: return null
        val tags =
            (obj["tags"] as? JsonArray ?: return null)
                .map { t -> (t as? JsonArray ?: return null).map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return null }.toTypedArray() }
                .toTypedArray()
        if (!CordnLiveKinds.isLive(kind)) return null
        if (pubKey.length != 64 || pubKey.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        if (EventHasher.hashId(pubKey, createdAt, kind, tags, content) != id) return null
        if (scalar(tags, "g") != gid) return null
        val session = scalar(tags, "session")?.takeIf { validSession(it) } ?: return null
        val stateTag = scalar(tags, "state")
        val state: CordnLiveState? =
            when (kind) {
                CordnLiveKinds.PRESENCE -> {
                    when (stateTag) {
                        "online" -> CordnLiveState.Presence(true)
                        "offline" -> CordnLiveState.Presence(false)
                        else -> return null
                    }
                }

                CordnLiveKinds.TYPING -> {
                    when (stateTag) {
                        "start" -> CordnLiveState.Typing(true)
                        "stop" -> CordnLiveState.Typing(false)
                        else -> return null
                    }
                }

                CordnLiveKinds.CALL_PRESENCE -> {
                    val call = scalar(tags, "call")?.takeIf { validCall(it) } ?: return null
                    when (stateTag) {
                        "join" -> CordnLiveState.Call(call, true)
                        "leave" -> CordnLiveState.Call(call, false)
                        else -> return null
                    }
                }

                else -> {
                    null
                }
            }
        val signed = signedContent(gid, id)
        if (signatureKeysOf(pubKey).none { MlsCryptoProvider.verifyWithLabel(it, SIGNATURE_LABEL, signed, mlsSig) }) return null
        return CordnLiveSignal(gid, pubKey, session, createdAt, id, kind, state)
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.number(key: String): Long? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    /** The value of the scalar tag [name]: present exactly once, with exactly two elements. */
    private fun scalar(
        tags: Array<Array<String>>,
        name: String,
    ): String? =
        tags
            .filter { it.firstOrNull() == name }
            .singleOrNull()
            ?.takeIf { it.size == 2 }
            ?.get(1)
}
