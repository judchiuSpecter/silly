package dev.carlsen.mega.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Requests an upload URL for a file attribute (thumbnail/preview). */
@Serializable
data class UfaMsg(
    @SerialName("a") val cmd: String,
    @SerialName("s") val s: Long,
    @SerialName("ssl") val ssl: Int? = null,
)
