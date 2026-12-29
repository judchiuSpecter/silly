package dev.carlsen.mega.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Attaches a previously uploaded file attribute (thumbnail/preview) to a node. */
@Serializable
data class PfaMsg(
    @SerialName("a") val cmd: String,
    @SerialName("n") val n: String,
    @SerialName("fa") val fa: String,
)
