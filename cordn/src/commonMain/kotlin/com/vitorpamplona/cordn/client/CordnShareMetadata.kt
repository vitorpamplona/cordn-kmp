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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * The preview a share link carries in its `m` parameter: base64url JSON `{"name", "icon"?}`.
 *
 * cordn-web and Staircase both write it, so the far end can name a group before anyone has
 * joined it: `cordn1…?m=…` (the code) and `https://staircase.chat/app/#cordn1…?m=…` (the link).
 * Chosen by whoever made the link and cosmetic only: nothing in it reaches the group, and the
 * group's own metadata replaces it once joined.
 */
data class CordnShareMetadata(
    val name: String,
    val icon: String? = null,
) {
    /** base64url, no padding, as cordn-web and Staircase write it. */
    @OptIn(ExperimentalEncodingApi::class)
    fun encode(): String {
        val json =
            buildJsonObject {
                put("name", JsonPrimitive(name))
                if (!icon.isNullOrBlank()) put("icon", JsonPrimitive(icon))
            }.toString()
        return Base64.UrlSafe.encode(json.encodeToByteArray()).trimEnd('=')
    }

    companion object {
        /** The query parameter that carries it. */
        const val PARAM = "m"

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Reads an `m` value: base64url (today's links) or standard base64 (older ones), padding
         * optional. Null for anything that is not a JSON object naming the group: a broken preview
         * costs the preview, never the link.
         */
        @OptIn(ExperimentalEncodingApi::class)
        fun decode(param: String): CordnShareMetadata? =
            try {
                val urlSafe =
                    percentDecode(param.trim())
                        .replace(' ', '+')
                        .replace('+', '-')
                        .replace('/', '_')
                        .trimEnd('=')
                val padded = urlSafe + "=".repeat((4 - urlSafe.length % 4) % 4)
                val element = json.parseToJsonElement(Base64.UrlSafe.decode(padded).decodeToString())
                val obj = element as? JsonObject
                val name =
                    obj
                        ?.get("name")
                        ?.jsonPrimitive
                        ?.contentOrNull
                        ?.takeIf { it.isNotBlank() }
                name?.let { CordnShareMetadata(it, obj["icon"]?.jsonPrimitive?.contentOrNull?.takeIf { icon -> icon.isNotBlank() }) }
            } catch (e: IllegalArgumentException) {
                // Not base64, not JSON (SerializationException is one), or a non-primitive field.
                null
            }

        /**
         * The share code for [ref]: `cordn1…?m=…`, or the bare ref when there is no name to show.
         *
         * The portable form: any cordn client takes it pasted into its join box, whatever host
         * a link around it names.
         */
        fun code(
            ref: String,
            name: String?,
            icon: String?,
        ): String = if (name.isNullOrBlank()) ref else ref + "?" + PARAM + "=" + CordnShareMetadata(name, icon).encode()

        /** `%XX` escapes in a query value, which a link copied through a browser may carry. */
        internal fun percentDecode(value: String): String {
            if ('%' !in value) return value
            val bytes = ArrayList<Byte>(value.length)
            var i = 0
            while (i < value.length) {
                val c = value[i]
                val hex = if (c == '%' && i + 2 <= value.lastIndex) value.substring(i + 1, i + 3).toIntOrNull(16) else null
                if (hex != null) {
                    bytes.add(hex.toByte())
                    i += 3
                } else {
                    c.toString().encodeToByteArray().forEach { bytes.add(it) }
                    i++
                }
            }
            return bytes.toByteArray().decodeToString()
        }
    }
}
