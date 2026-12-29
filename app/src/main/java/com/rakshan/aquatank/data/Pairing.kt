package com.rakshan.aquatank.data

import java.security.MessageDigest

/**
 * Internet access through your own server (the server/ folder of the project).
 *
 * The installer prints one pairing code: https://address/#house-key. The house key stays on the phone and on
 * the server. The ESP32s only get a key made from it that is good for answering, never for giving commands.
 */
data class Pairing(val url: String, val houseKey: String) {
    val host: String get() = url.removePrefix("https://")
    val appKey: String get() = derive("app")
    val deviceKey: String get() = derive("device")

    /** Tells pairings apart without giving anything away about the key. */
    val id: String get() = sha256("aquatank:id:$url:$houseKey").take(8)

    val code: String get() = "$url/#$houseKey"

    private fun derive(who: String) = sha256("aquatank:$who:$houseKey")

    companion object {
        private val CODE = Regex("""^https://([A-Za-z0-9][A-Za-z0-9.-]*\.[A-Za-z0-9-]*[A-Za-z0-9](?::\d{1,5})?)/?#([A-Za-z0-9_-]{32,64})$""")

        /** Reads a pasted pairing code (spaces and line breaks don't matter), or null if it isn't one. */
        fun parse(text: String): Pairing? =
            CODE.matchEntire(text.filterNot { it.isWhitespace() })?.let { Pairing("https://" + it.groupValues[1].lowercase(), it.groupValues[2]) }

        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
