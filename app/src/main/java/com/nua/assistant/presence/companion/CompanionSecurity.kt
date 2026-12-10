package com.nua.assistant.presence.companion

import com.nua.assistant.localapi.localApiRequestCanonicalBytes
import com.nua.assistant.localapi.localApiRequestDigestBytes
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Wire-format helpers for the companion node's HTTP API
 * (services/companion/nua_companion/security.py), mirrored field-for-field so a
 * signature produced here verifies there and vice versa. Canonical request bytes and
 * the raw SHA-256 digest now come from the shared Local API contract; the legacy
 * `localApiRequestDigest` hex helper is only a display/compatibility form of the same
 * digest, so companion and Presence surfaces cannot silently drift.
 */
object CompanionSecurity {
    private const val MAX_CLOCK_SKEW_MILLIS = 120_000L

    fun nowMillis(): Long = System.currentTimeMillis()

    fun newNonce(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.getEncoder().encodeToString(bytes)
    }

    /** Matches Python's `json.dumps(value, separators=(",", ":"), sort_keys=True)` for a
     * flat string-valued map -- a thin convenience over the general [compactJson]
     * below for the simple, flat payloads this companion client's own typed calls use. */
    fun compactJson(payload: Map<String, String>): String {
        return compactJson(buildJsonObject { payload.forEach { (key, value) -> put(key, value) } })
    }

    /** General canonical-JSON-string form of an arbitrary [JsonElement]: sorted object
     * keys, no extra whitespace, every non-printable-ASCII character escaped. This is
     * the single implementation behind every signed companion/Presence request --
     * [com.nua.assistant.presence.PresencePairingClient]'s own `signedPost` included --
     * rather than each call site canonicalizing payloads its own way. */
    fun compactJson(element: JsonElement): String = when (element) {
        is JsonObject -> element.entries.sortedBy { it.key }
            .joinToString(",", prefix = "{", postfix = "}") { (key, value) -> "${jsonQuote(key)}:${compactJson(value)}" }
        is JsonArray -> element.joinToString(",", prefix = "[", postfix = "]") { compactJson(it) }
        is JsonNull -> "null"
        is JsonPrimitive -> if (element.isString) jsonQuote(element.content) else element.content
    }

    /** Matches Python's `json.dumps`'s default `ensure_ascii=True`: every character
     * outside printable ASCII (0x20-0x7E) is escaped as `\uXXXX`, not left as a literal
     * UTF-8 byte sequence. Without this, any prompt containing non-ASCII text (NUA
     * supports multiple languages) would canonicalize differently on each side and every
     * such request's signature would fail to verify. */
    private fun jsonQuote(value: String): String {
        val builder = StringBuilder(value.length + 2)
        builder.append('"')
        for (char in value) {
            when (char) {
                '"' -> builder.append("\\\"")
                '\\' -> builder.append("\\\\")
                '\b' -> builder.append("\\b")
                '\u000c' -> builder.append("\\f")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                else -> if (char.code < 0x20 || char.code > 0x7E) {
                    builder.append("\\u%04x".format(char.code))
                } else {
                    builder.append(char)
                }
            }
        }
        builder.append('"')
        return builder.toString()
    }

    fun canonicalRequest(
        protocolVersion: Int,
        requestId: String,
        clientId: String,
        nonce: String,
        timestampMillis: Long,
        operation: String,
        payloadJson: String,
    ): ByteArray = localApiRequestCanonicalBytes(
        protocolVersion,
        requestId,
        clientId,
        nonce,
        timestampMillis,
        operation,
        payloadJson,
    )

    fun digestRequest(
        protocolVersion: Int,
        requestId: String,
        clientId: String,
        nonce: String,
        timestampMillis: Long,
        operation: String,
        payloadJson: String,
    ): ByteArray = localApiRequestDigestBytes(
        protocolVersion,
        requestId,
        clientId,
        nonce,
        timestampMillis,
        operation,
        payloadJson,
    )

    /** Mirrors the companion's own `ReplayWindow`: a timestamp outside the clock-skew
     * window can never be accepted, independent of nonce tracking (which only this
     * client's own outgoing requests need -- the companion tracks nonces it has seen). */
    fun isWithinClockSkew(timestampMillis: Long, nowMillis: Long = nowMillis()): Boolean {
        return kotlin.math.abs(nowMillis - timestampMillis) <= MAX_CLOCK_SKEW_MILLIS
    }

    /** A loopback companion may be reached over plain HTTP (it never leaves the device);
     * anything else must be HTTPS with an owner-approved certificate pin, matching
     * [com.nua.assistant.presence.PresencePairingClient]'s own pairing/signedPost
     * transport policy. Used here too so a companion-paired connector or typed client
     * can never silently reach a remote companion this policy would have refused. */
    fun validatePresenceEndpoint(baseUrl: String, tlsPinSha256: String?): PresenceEndpointValidation {
        val uri = runCatching { URI(baseUrl) }.getOrNull()
            ?: return PresenceEndpointValidation(false, reason = "invalid endpoint")
        val host = uri.host?.lowercase() ?: return PresenceEndpointValidation(false, reason = "host required")
        val local = host in setOf("localhost", "127.0.0.1", "::1")
        if (local && uri.scheme == "http") return PresenceEndpointValidation(true, local = true)
        if (uri.scheme != "https") return PresenceEndpointValidation(false, reason = "non-local Presence requires HTTPS")
        if (!local && tlsPinSha256.isNullOrBlank()) {
            return PresenceEndpointValidation(false, reason = "non-local Presence requires certificate pin")
        }
        return PresenceEndpointValidation(true, local = local)
    }
}

data class PresenceEndpointValidation(
    val allowed: Boolean,
    val local: Boolean = false,
    val reason: String? = null,
)
