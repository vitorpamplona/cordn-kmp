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
package com.vitorpamplona.cordn.groups

import com.vitorpamplona.crypto.curve25519.Ed25519
import com.vitorpamplona.crypto.curve25519.Ed25519KeyPair
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.mls.components.AppDataDictionary
import com.vitorpamplona.mls.components.ComponentData
import com.vitorpamplona.mls.components.ComponentsList
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.tree.Capabilities
import com.vitorpamplona.mls.tree.Extension
import com.vitorpamplona.mls.tree.LeafNode
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip89AppHandlers.clientTag.NostrSignerWithClientTag
import com.vitorpamplona.quartz.utils.TimeUtils

/**
 * The account identity proof a cordn leaf carries: the account's Nostr key signs that the leaf's
 * MLS signature key is its own.
 *
 * Without it the only Nostr signature over a member's MLS key is the `kp_publish` payload, which
 * the inviter alone sees: an admin could add a KeyPackage made in somebody else's name, with a key
 * of their own, and every other member would list that npub. Staircase writes this proof in every
 * leaf and marks a member whose leaf has none "key not confirmed".
 *
 * The format is Marmot's account identity proof v2 (`app-components/account-identity-proof-v2.md`)
 * as Staircase carries it into cordn (`docs/account-identity-proof.md` there):
 *
 * - a kind-450 signing template, never published, with exactly the tags of [tags] and [CONTENT];
 * - 104 bytes kept, `signer_pubkey[32] || created_at (uint64 BE) || signature[64]`;
 * - as component `0x8009` of the **leaf's** `app_data_dictionary` (`0x0006`), listed in that
 *   dictionary's `app_components` (`0x0001`). The KeyPackage's own dictionary (the last-resort
 *   marker) is separate.
 *
 * The one cordn difference: a cordn credential holds the account as its 64 hex characters
 * ([CordnCredential]), so `signer_pubkey` is compared to that text, hex-decoded.
 *
 * Nothing is refused on its account, by Staircase or here: a leaf without a proof is merely not
 * [isConfirmed]. No freshness rule: `created_at` is signed, never compared with a clock.
 */
object CordnAccountIdentityProof {
    const val COMPONENT_ID = 0x8009
    const val KIND = 450
    const val D_TAG = "marmot.account-identity-proof.v2"
    const val CONTENT = "Authorize this MLS leaf key for my Marmot account"

    /** MLS_128_DHKEMX25519_AES128GCM_SHA256_Ed25519, the only suite cordn uses, and its scheme. */
    private const val CIPHERSUITE = "0x0001"
    private const val SIGNATURE_SCHEME = "0x0807"

    const val SIZE = 32 + 8 + 64
    private const val MAX_CREATED_AT = 9007199254740991L

    /** The proof's three kept values. */
    class Proof(
        val signerPubKey: ByteArray,
        val createdAt: Long,
        val signature: ByteArray,
    ) {
        init {
            require(signerPubKey.size == 32) { "signer_pubkey must be 32 bytes" }
            require(signature.size == 64) { "signature must be 64 bytes" }
            require(createdAt in 1..MAX_CREATED_AT) { "created_at must be in 1..$MAX_CREATED_AT" }
        }

        fun encode(): ByteArray {
            val writer = TlsWriter()
            writer.putBytes(signerPubKey)
            writer.putUint64(createdAt)
            writer.putBytes(signature)
            return writer.toByteArray()
        }

        /** True when [signature] is the account's over the template for [mlsSignatureKey]. */
        fun verifies(mlsSignatureKey: ByteArray): Boolean {
            val id = EventHasher.hashIdBytes(signerPubKey.toHexKey(), createdAt, KIND, tags(mlsSignatureKey), CONTENT)
            return try {
                Nip01Crypto.verify(signature, id, signerPubKey)
            } catch (e: IllegalArgumentException) {
                false
            }
        }

        companion object {
            /** Exactly [SIZE] bytes, or null: a dictionary entry that is not one proof is no proof. */
            fun decodeOrNull(bytes: ByteArray): Proof? {
                if (bytes.size != SIZE) return null
                val reader = TlsReader(bytes)
                val signer = reader.readBytes(32)
                val createdAt = reader.readUint64()
                val signature = reader.readBytes(64)
                return if (createdAt in 1..MAX_CREATED_AT) Proof(signer, createdAt, signature) else null
            }
        }
    }

    /** The template's tags, in order. Every one is signed, so order, arity and value all matter. */
    fun tags(mlsSignatureKey: ByteArray): Array<Array<String>> =
        arrayOf(
            arrayOf("d", D_TAG),
            arrayOf("component", "0x8009"),
            arrayOf("ciphersuite", CIPHERSUITE),
            arrayOf("signature_scheme", SIGNATURE_SCHEME),
            arrayOf("mls_signature_key", mlsSignatureKey.toHexKey()),
        )

    /**
     * Has [signer] authorize [mlsSignatureKey], the leaf's Ed25519 public key.
     *
     * Signed by the bare signer: an app's signer that appends a NIP-89 `client` tag would change
     * the template, and a proof is a statement about a key, not a post. What comes back is checked
     * against what was asked for before it is kept, because an external signer may return
     * something else.
     */
    suspend fun create(
        signer: NostrSigner,
        mlsSignatureKey: ByteArray,
        createdAt: Long = TimeUtils.now(),
    ): Proof {
        val bare = if (signer is NostrSignerWithClientTag) signer.inner else signer
        val tags = tags(mlsSignatureKey)
        val signed: Event = bare.sign(createdAt, KIND, tags, CONTENT)
        require(signed.pubKey == signer.pubKey) { "the signer returned a proof by another account" }
        require(signed.createdAt == createdAt && signed.kind == KIND && signed.content == CONTENT) {
            "the signer returned a different proof event than requested"
        }
        require(signed.tags.size == tags.size && signed.tags.indices.all { signed.tags[it].contentEquals(tags[it]) }) {
            "the signer altered the proof event's tags"
        }
        val proof = Proof(signed.pubKey.hexToByteArray(), signed.createdAt, signed.sig.hexToByteArray())
        require(proof.verifies(mlsSignatureKey)) { "the signer returned a proof whose signature does not verify" }
        return proof
    }

    /** [leafExtensions] with the proof put in (or replaced in) the leaf's `app_data_dictionary`. */
    fun withProof(
        leafExtensions: List<Extension>,
        proof: Proof,
    ): List<Extension> {
        val dictionary = AppDataDictionary.fromExtensionsOrEmpty(leafExtensions)
        val advertised = ComponentsList.supportedOrRequired(dictionary)
        val withEntry =
            dictionary
                .with(ComponentsList.APP_COMPONENTS_ID, ComponentsList.encode(if (COMPONENT_ID in advertised) advertised else advertised + COMPONENT_ID))
                .with(COMPONENT_ID, proof.encode())
        return leafExtensions.filterNot { it.extensionType == AppDataDictionary.EXTENSION_TYPE } + withEntry.toExtension()
    }

    /** The leaf extensions of a fresh leaf with [proof]: Staircase's 116 bytes exactly. */
    fun leafExtensions(proof: Proof): List<Extension> =
        listOf(
            AppDataDictionary(
                listOf(
                    ComponentData(ComponentsList.APP_COMPONENTS_ID, ComponentsList.encode(listOf(COMPONENT_ID))),
                    ComponentData(COMPONENT_ID, proof.encode()),
                ),
            ).toExtension(),
        )

    /**
     * A cordn leaf's capabilities when it carries the proof: it uses `app_data_dictionary`, so it
     * has to say it understands it (RFC 9420 §7.2).
     */
    fun leafCapabilities(base: Capabilities = CordnGroupPolicy.defaultLeafCapabilities): Capabilities = if (AppDataDictionary.EXTENSION_TYPE in base.extensions) base else base.copy(extensions = base.extensions + AppDataDictionary.EXTENSION_TYPE)

    /** A new leaf signature keypair, and the account's proof over it. */
    class LeafIdentity(
        val keyPair: Ed25519KeyPair,
        val proof: Proof,
    ) {
        val leafExtensions: List<Extension> get() = leafExtensions(proof)
    }

    suspend fun newLeafIdentity(signer: NostrSigner): LeafIdentity {
        val keyPair = Ed25519.generateKeyPair()
        return LeafIdentity(keyPair, create(signer, keyPair.publicKey))
    }

    /**
     * Whether [leaf]'s key is confirmed: its dictionary decodes, it holds a `0x8009` proof of
     * exactly 104 bytes by the account its credential names, and the proof's signature covers
     * this leaf's own signature key. Like Staircase, the `app_components` entry is not required.
     */
    fun isConfirmed(leaf: LeafNode?): Boolean {
        if (leaf == null) return false
        val account = CordnCredential.identityOrNull(leaf) ?: return false
        val dictionary =
            try {
                AppDataDictionary.fromExtensions(leaf.extensions)
            } catch (e: IllegalArgumentException) {
                null
            } ?: return false
        val proof = dictionary[COMPONENT_ID]?.let { Proof.decodeOrNull(it) } ?: return false
        if (proof.signerPubKey.toHexKey() != account) return false
        return proof.verifies(leaf.signatureKey)
    }

    /**
     * Every member account of [group] and whether its key is confirmed. An account with more than
     * one leaf is confirmed only when every one of its leaves is.
     */
    fun confirmedMembers(group: MlsGroup): Map<HexKey, Boolean> {
        val result = mutableMapOf<HexKey, Boolean>()
        group.members().forEach { (_, leaf) ->
            val account = CordnCredential.identityOrNull(leaf) ?: return@forEach
            result[account] = (result[account] ?: true) && isConfirmed(leaf)
        }
        return result
    }

    /** Whether our own leaf in [group] carries a proof that checks. */
    fun ownLeafConfirmed(group: MlsGroup): Boolean = isConfirmed(group.members().firstOrNull { it.first == group.leafIndex }?.second)
}
