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

/**
 * What a pasted `cordn1…` link turns out to be.
 *
 * Accepts the bare ref, the code Staircase copies (`cordn1…?m=…`), the web link
 * cordn.net shares and puts in its QR codes (`https://cordn.net/chat/cordn1…?m=…`,
 * the ref as its path) and the one Staircase shares
 * (`https://staircase.chat/app/#cordn1…?m=…`, the code in its fragment). See [parse].
 *
 * A group ref is the one cordn artifact a person handles directly — it arrives
 * in a chat message or a QR code — and it is also the moment where §8 matters:
 * before joining, not after. So the parse and the disclosure are computed
 * together here, in headless code a test can drive, and the screen only draws
 * the result.
 */
sealed interface CordnLinkInspection {
    /** Not a cordn link, with the rule it broke, in the decoder's own words. */
    data class Invalid(
        val reason: String,
    ) : CordnLinkInspection

    /**
     * A well-formed link.
     *
     * [coordinator] and [exposure] are null together, and legitimately so:
     * `spec/applications/group-ref.md` §2 makes the coordinator optional, and a
     * ref carrying only a `gid` names no operator — so there is no one to
     * disclose anything about, and pretending otherwise would be inventing a
     * threat model for a server we cannot identify.
     */
    data class Valid(
        val ref: CordnGroupRef,
        val coordinator: CoordinatorConfig?,
        val exposure: GroupExposure?,
        /**
         * The link's `m` preview (the group's name and icon as whoever shared it saw them), or
         * null. Cosmetic: show it before joining, never trust it after.
         */
        val metadata: CordnShareMetadata? = null,
    ) : CordnLinkInspection {
        /** Whether this link can be acted on without asking the sender for more. */
        val isFollowable: Boolean get() = coordinator != null
    }

    companion object {
        /**
         * Inspects [input].
         *
         * @param existingGroupsOnCoordinator how many groups this account
         *   already has on that coordinator, so §8.2's linkage count describes
         *   what joining would actually create rather than a hypothetical. The
         *   default assumes none, which is the conservative reading — it
         *   under-reports linkage rather than inventing it.
         */
        fun of(
            input: String,
            existingGroupsOnCoordinator: Int = 0,
            publishedKeyPackage: Boolean = false,
        ): CordnLinkInspection {
            val trimmed = input.trim()
            if (trimmed.isEmpty()) return Invalid("empty")

            val parsed = parse(trimmed)
            val ref =
                try {
                    CordnGroupRef.decode(parsed.ref)
                } catch (e: IllegalArgumentException) {
                    return Invalid(e.message ?: "not a cordn group reference")
                }

            val coordinator = CoordinatorConfig.from(ref)
            return Valid(
                ref = ref,
                coordinator = coordinator,
                exposure =
                    coordinator?.let {
                        GroupExposure(
                            coordinator = it.pubKey,
                            // The group being inspected is the one that would be added.
                            linkedGroupCount = existingGroupsOnCoordinator + 1,
                            // A link is how a stranger joins, which is exactly the
                            // `join_request_store` path §8.1 describes.
                            joinedFromShareLink = true,
                            publishedKeyPackage = publishedKeyPackage,
                            encryptionPinned = true,
                        )
                    },
                metadata = parsed.metadataParam?.let { CordnShareMetadata.decode(it) },
            )
        }

        /**
         * Whether [input] is shaped like a cordn link, valid or not.
         *
         * For routing: a link that is cordn-shaped but broken still belongs on
         * the link screen, which can say which rule it broke, rather than in a
         * generic "not a link" error.
         */
        fun looksLikeLink(input: String): Boolean = parse(input.trim()).ref.startsWith(CordnGroupRef.HRP + "1", ignoreCase = true)

        /**
         * A `/chat/` path segment that is a ref. Any host, because a
         * self-hosted copy of the cordn.net client builds the same path, and
         * the host is never trusted for anything: the ref names its own
         * coordinator and relays.
         */
        private val SHARE_LINK = Regex("""^(?:https?://)?[^/?#\s]+/chat/(cordn1[0-9a-z]+)(?:[/?#]\S*)?$""", RegexOption.IGNORE_CASE)

        /** A fragment that is a route to a group (`#/chat/cordn1…[/e/<id>]`), Staircase's message permalink. */
        private val FRAGMENT_ROUTE = Regex("""^/chat/(cordn1[0-9a-z]+)(?:[/?]\S*)?$""", RegexOption.IGNORE_CASE)

        /** A ref with a query after it, the code Staircase copies (`cordn1…?m=…`). */
        private val CODE = Regex("""^(cordn1[0-9a-z]+)\?(\S*)$""", RegexOption.IGNORE_CASE)

        private class Parsed(
            val ref: String,
            val metadataParam: String?,
        )

        /**
         * The ref inside [input], and its `m` value, or [input] unchanged.
         *
         * group-ref §6: a ref embedded in a fragment wins over the path, which is how
         * Staircase's link (`https://staircase.chat/app/#cordn1…?m=…`) and `…/join#cordn1…` carry
         * it; a fragment that is itself a route (`#/chat/cordn1…/e/<id>`, a message permalink)
         * points into that group. Later path segments of a `/chat/` link (`/info`, permalinks)
         * do the same. Any host: the ref names its own coordinator and relays. `m` is kept as
         * [CordnShareMetadata] (a preview, never needed to reach the group). cordn.net's
         * pre-`cordn1` form, `/chat/<gid>?c=<key>`, is not read: it carries no relay.
         */
        private fun parse(input: String): Parsed {
            SHARE_LINK.matchEntire(input)?.let { return Parsed(it.groupValues[1], mParam(input.substringAfter('?', "").substringBefore('#'))) }

            val hash = input.indexOf('#')
            if (hash >= 0) {
                val fragment = input.substring(hash + 1)
                FRAGMENT_ROUTE.matchEntire(fragment)?.let { return Parsed(it.groupValues[1], null) }
                CODE.matchEntire(fragment)?.let { return Parsed(it.groupValues[1], mParam(it.groupValues[2]) ?: mParam(input.substring(0, hash).substringAfter('?', ""))) }
                if (fragment.startsWith(CordnGroupRef.HRP + "1", ignoreCase = true)) {
                    return Parsed(fragment, mParam(input.substring(0, hash).substringAfter('?', "")))
                }
            }

            CODE.matchEntire(input)?.let { return Parsed(it.groupValues[1], mParam(it.groupValues[2])) }
            return Parsed(input, null)
        }

        private fun mParam(query: String): String? =
            query
                .split('&')
                .firstOrNull { it.startsWith(CordnShareMetadata.PARAM + "=") }
                ?.substringAfter('=')
                ?.takeIf { it.isNotEmpty() }
    }
}
