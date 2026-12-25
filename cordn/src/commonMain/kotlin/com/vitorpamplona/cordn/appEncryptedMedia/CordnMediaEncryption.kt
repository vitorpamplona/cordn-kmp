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
package com.vitorpamplona.cordn.appEncryptedMedia

import com.vitorpamplona.cordn.groups.CordnGroupPolicy
import com.vitorpamplona.crypto.chacha.ChaCha20Poly1305
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.schedule.KeySchedule

/**
 * cordn's encrypted-media codec.
 *
 * ## Not MIP-04, and not a refactor of it
 *
 * §4.5 of `cordn/plans/2026-09-17-cordn-interop.md` records the divergence.
 * The primitives are shared — ChaCha20-Poly1305, NIP-92 `imeta`, Blossom — and
 * the codecs are not:
 *
 * | | Marmot MIP-04 v2 | cordn |
 * | --- | --- | --- |
 * | file key | `HKDF-Expand(exporter, context)`, per file | `MLS-Exporter("cordn", "encrypted-media", 32)`, per epoch |
 * | AAD | `"mip04-v2"‖0‖hash‖0‖mime‖0‖filename` | `mime‖0‖filename‖0‖hash` |
 *
 * Feeding one's blob to the other produces an authentication failure, which is
 * the correct outcome and the reason this is a separate file rather than a
 * flag on Marmot's `Mip04MediaEncryption` (vitorpamplona/marmot-kmp).
 *
 * ## The key is the epoch exporter, not a per-file random
 *
 * This file used to mint a random key per file and ship it in the `imeta` tag,
 * so that an attachment outlived the epoch it was sent in. It was a reasonable
 * trade to want and the wrong one to make unilaterally: it is not what
 * `spec/applications/encrypted-media.md` §3.1 specifies, the key it put on the
 * wire is one §4 says is "never transmitted", and it omitted the required
 * `v cordn-em-v1`. Measured against the live cordn.net client, every Amethyst
 * attachment arrived as an empty bubble.
 *
 * The durability cost is real and is the spec's intent: the key "rotates
 * automatically with each MLS epoch advance, inheriting the forward-secrecy
 * and post-compromise-security properties of the group". Since
 * `exporterSecret` answers only for the epoch the group is on now, media from
 * an earlier epoch could not be re-opened at first. Keeping old media readable
 * is a matter of keeping the derived key with each message (see [mediaKeyAt]
 * and `CordnDeliveredMessage.mediaKey`), which changes nothing on the wire —
 * unlike the previous approach, which changed the wire and broke every other
 * client.
 */
object CordnMediaEncryption {
    const val KEY_LENGTH = 32
    const val NONCE_LENGTH = 12

    private val NULL = byteArrayOf(0x00)

    /**
     * The group's media key for its current epoch.
     *
     * `spec/applications/encrypted-media.md` §3.1 makes this a derivation, not
     * a choice: `MLS-Exporter("cordn", "encrypted-media", 32)`. The key
     * therefore rotates with every epoch and is never transmitted, which is
     * what lets a cordn client that has only the group state open the blob.
     *
     * Losing older media at an epoch advance is the intended consequence, not
     * a defect to design around: the spec says the key "rotates automatically
     * with each MLS epoch advance, inheriting the forward-secrecy and
     * post-compromise-security properties of the group". An earlier version of
     * this file used a fresh random key per file and shipped it in the `imeta`
     * tag to avoid that loss. It bought re-readable history at the price of
     * both the forward secrecy and interoperability: cordn.net could not open
     * a single Amethyst attachment, and rendered each as an empty bubble.
     */
    fun mediaKey(group: MlsGroup): ByteArray = CordnGroupPolicy.MEDIA_EXPORTER.let { group.exporterSecret(it.label, it.context, it.length) }

    /**
     * The media key of [epoch], while [group] still holds it: the current epoch, or one of the
     * former epochs MLS retains. Null once it is gone.
     *
     * `encrypted-media.md` §7 step 5 derives an attachment's key "from the epoch of the carrying
     * group message", so a message read from a former epoch (a sender one Commit behind) carries
     * that epoch's key, not ours. Callers capture it at ingest and keep it with the message
     * (`CordnDeliveredMessage.mediaKey`), because the epoch will not be held for long.
     */
    fun mediaKeyAt(
        group: MlsGroup,
        epoch: Long,
    ): ByteArray? =
        if (epoch == group.epoch) {
            mediaKey(group)
        } else {
            group.formerExporterSecrets()[epoch]?.let { exporter ->
                CordnGroupPolicy.MEDIA_EXPORTER.let { KeySchedule.mlsExporter(exporter, it.label, it.context, it.length, group.cipherSuite) }
            }
        }

    /**
     * Seals [plaintext] for [group] the way every cordn sender must: under the media key of the
     * group's current epoch (§3.1, derived from the epoch exporter and never sent), so any member
     * opens it from group state alone.
     */
    fun sealFor(
        group: MlsGroup,
        plaintext: ByteArray,
        mimeType: String,
        filename: String,
    ): CordnEncryptedMedia = encrypt(plaintext, mediaKey(group), mimeType, filename)

    /**
     * Encrypts [plaintext] for a group, binding it to its type and name.
     *
     * [mimeType] and [filename] are authenticated, not encrypted: a recipient
     * who is handed the same bytes under a different name or type gets an
     * authentication failure rather than a file that opens as something else.
     */
    fun encrypt(
        plaintext: ByteArray,
        fileKey: ByteArray,
        mimeType: String,
        filename: String,
    ): CordnEncryptedMedia {
        require(fileKey.size == KEY_LENGTH) { "a cordn media key is $KEY_LENGTH bytes" }

        val hash = sha256(plaintext)
        val nonce = RandomInstance.bytes(NONCE_LENGTH)
        val ciphertext = ChaCha20Poly1305.encrypt(plaintext, aad(mimeType, filename, hash), nonce, fileKey)

        return CordnEncryptedMedia(
            ciphertext = ciphertext,
            nonce = nonce,
            plaintextHash = hash,
            mimeType = mimeType,
            filename = filename,
        )
    }

    /**
     * Decrypts and then checks the plaintext against [plaintextHash].
     *
     * The AEAD tag already proves the ciphertext was not altered, so the hash
     * check catches the other thing: a sender whose declared hash does not
     * describe what they actually encrypted. That matters because the hash is
     * what a recipient would use to recognise or deduplicate a file, and
     * because it is the one field the AAD binds that the blob store also sees.
     */
    fun decrypt(
        ciphertext: ByteArray,
        fileKey: ByteArray,
        nonce: ByteArray,
        plaintextHash: ByteArray,
        mimeType: String,
        filename: String,
    ): ByteArray {
        require(fileKey.size == KEY_LENGTH) { "a cordn media key is $KEY_LENGTH bytes" }
        require(nonce.size == NONCE_LENGTH) { "a cordn media nonce is $NONCE_LENGTH bytes" }
        require(plaintextHash.size == 32) { "a sha256 hash is 32 bytes" }

        val plaintext = ChaCha20Poly1305.decrypt(ciphertext, aad(mimeType, filename, plaintextHash), nonce, fileKey)
        check(sha256(plaintext).contentEquals(plaintextHash)) {
            "the decrypted file does not match the hash it was sent with"
        }
        return plaintext
    }

    /**
     * `mime ‖ 0x00 ‖ filename ‖ 0x00 ‖ sha256(plaintext)`.
     *
     * The hash is last here and first in MIP-04. There is no reason to prefer
     * either; matching cordn is the whole requirement, and a fixed-length
     * field at the end means the two variable-length ones are still
     * unambiguously separated by their NULs.
     */
    private fun aad(
        mimeType: String,
        filename: String,
        plaintextHash: ByteArray,
    ): ByteArray {
        val mime = mimeType.encodeToByteArray()
        val name = filename.encodeToByteArray()

        val out = ByteArray(mime.size + 1 + name.size + 1 + plaintextHash.size)
        var at = 0
        mime.copyInto(out, at)
        at += mime.size
        NULL.copyInto(out, at)
        at += 1
        name.copyInto(out, at)
        at += name.size
        NULL.copyInto(out, at)
        at += 1
        plaintextHash.copyInto(out, at)
        return out
    }
}

/** One encrypted file, plus everything a recipient needs to open it. */
data class CordnEncryptedMedia(
    val ciphertext: ByteArray,
    val nonce: ByteArray,
    val plaintextHash: ByteArray,
    val mimeType: String,
    val filename: String,
) {
    // Arrays, so the generated equals/hashCode would compare identity. Written
    // out because a data class that silently means the wrong thing is worse
    // than one without them.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CordnEncryptedMedia) return false
        return ciphertext.contentEquals(other.ciphertext) &&
            nonce.contentEquals(other.nonce) &&
            plaintextHash.contentEquals(other.plaintextHash) &&
            mimeType == other.mimeType &&
            filename == other.filename
    }

    override fun hashCode(): Int {
        var result = ciphertext.contentHashCode()
        result = 31 * result + nonce.contentHashCode()
        result = 31 * result + plaintextHash.contentHashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + filename.hashCode()
        return result
    }
}
