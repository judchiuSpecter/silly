package dev.photohub.shared.auth

import dev.photohub.shared.platform.bundledGoogleClientId
import dev.photohub.shared.platform.cacheDir
import dev.photohub.shared.platform.fileSystem
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** On-disk shape of `google-oauth.json`. */
@Serializable
private data class OAuthConfigFile(
    val clientId: String = "",
    val clientSecret: String? = null,
)

/**
 * Loads the Google OAuth client ID from configuration.
 *
 * The client ID is deliberately *not* compiled in. It identifies this
 * installation to Google, it is not a shared secret, and keeping it in a config
 * file means the project can be published without embedding the author's
 * credentials — anyone building PhotoHub supplies their own.
 *
 * Resolution order:
 *  1. `PHOTOHUB_GOOGLE_CLIENT_ID` environment variable (handy for development)
 *  2. `google-oauth.json` next to the app's data directory
 *  3. [bundledGoogleClientId] — Android only; there is an OAuth client
 *     already registered against this app's package name and signing
 *     certificate, so Drive linking needs no setup file at all on a build
 *     signed with the matching key. Desktop has none: a Desktop app client
 *     has no signing certificate to check, so bundling one here would ship
 *     a shared credential every clone of this repo could use.
 *
 * Returns a config with a blank client id when nothing is found;
 * [GoogleOAuthConfig.isConfigured] is false in that case so the UI can prompt
 * for setup instead of failing mid-sign-in.
 */
object OAuthConfigLoader {

    const val FILE_NAME = "google-oauth.json"

    /**
     * [bundledClientId], [fileExists] and [readFile] default to the real
     * platform/disk and are only parameters so tests can exercise every
     * branch (missing file, unreadable file, bundled fallback) without
     * touching whatever `google-oauth.json` actually sits on the test
     * machine's disk.
     */
    fun load(
        envClientId: String? = null,
        bundledClientId: String? = bundledGoogleClientId,
        fileExists: (okio.Path) -> Boolean = fileSystem::exists,
        readFile: (okio.Path) -> String = { fileSystem.read(it) { readUtf8() } },
    ): GoogleOAuthConfig {
        envClientId?.takeIf { it.isNotBlank() }?.let {
            return GoogleOAuthConfig(clientId = it.trim())
        }

        val path = cacheDir.parent?.resolve(FILE_NAME) ?: cacheDir.resolve(FILE_NAME)
        if (fileExists(path)) {
            val parsed = runCatching {
                Json { ignoreUnknownKeys = true }.decodeFromString<OAuthConfigFile>(readFile(path))
            }.getOrNull()
            if (parsed != null && parsed.clientId.isNotBlank()) {
                return GoogleOAuthConfig(
                    clientId = parsed.clientId.trim(),
                    clientSecret = parsed.clientSecret?.takeIf { it.isNotBlank() },
                )
            }
        }

        return GoogleOAuthConfig(clientId = bundledClientId?.trim().orEmpty())
    }

    /** Where the user should put the file, for display in setup instructions. */
    fun expectedPath(): String =
        (cacheDir.parent?.resolve(FILE_NAME) ?: cacheDir.resolve(FILE_NAME)).toString()
}
