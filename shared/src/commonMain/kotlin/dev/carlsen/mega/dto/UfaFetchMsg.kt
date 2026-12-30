package dev.carlsen.mega.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Requests a download URL for an existing file attribute (thumbnail/preview),
 * keyed by its attribute handle (`fah`) rather than a node handle. This is
 * the "fetch" shape of `ufa`, distinct from [UfaMsg] which requests an
 * *upload* URL and is keyed by size (`s`).
 *
 * `fah` is the attribute handle's raw 8 bytes, base64url-encoded the same
 * way other binary handles are sent in this SDK (see `node.hash`/`n`).
 */
@Serializable
data class UfaFetchMsg(
    @SerialName("a") val cmd: String,
    @SerialName("fah") val fah: String,
    @SerialName("ssl") val ssl: Int? = null,
    @SerialName("r") val r: Int,
    @SerialName("v") val v: Int,
)
