package dev.photohub.shared

import dev.photohub.shared.auth.OAuthConfigLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [fileExists]/[readFile] stand in for disk so these never touch whatever
 * `google-oauth.json` actually exists on the machine running the test.
 */
class OAuthConfigLoaderTest {

    @Test
    fun envVarWinsOverEverythingElse() {
        val config = OAuthConfigLoader.load(
            envClientId = " env-client.apps.googleusercontent.com ",
            bundledClientId = "bundled-client",
            fileExists = { true },
            readFile = { """{"clientId":"file-client"}""" },
        )
        assertEquals("env-client.apps.googleusercontent.com", config.clientId)
    }

    @Test
    fun fileWinsOverTheBundledDefault() {
        val config = OAuthConfigLoader.load(
            bundledClientId = "bundled-client",
            fileExists = { true },
            readFile = { """{"clientId":"file-client","clientSecret":"s"}""" },
        )
        assertEquals("file-client", config.clientId)
        assertEquals("s", config.clientSecret)
    }

    @Test
    fun missingFileFallsBackToTheBundledClientId() {
        // This is the Android case: no google-oauth.json ever gets created on
        // a phone, so linking Drive has to work from the bundled id alone.
        val config = OAuthConfigLoader.load(
            bundledClientId = "901152469854-fn0oojtk2som4luru7btk6lkldoej43h.apps.googleusercontent.com",
            fileExists = { false },
        )
        assertEquals(
            "901152469854-fn0oojtk2som4luru7btk6lkldoej43h.apps.googleusercontent.com",
            config.clientId,
        )
        assertTrue(config.isConfigured)
    }

    @Test
    fun blankBundledClientIdLeavesConfigUnconfigured() {
        // This is the desktop case: no bundled default exists there, so a
        // missing file has to surface as "needs setup", not a crash.
        val config = OAuthConfigLoader.load(bundledClientId = null, fileExists = { false })
        assertEquals("", config.clientId)
        assertFalse(config.isConfigured)
    }

    @Test
    fun emptyClientIdInTheFileFallsThroughToTheBundledDefault() {
        // A file that exists but has nothing useful in it (half-written,
        // wrong shape) should not shadow the bundled id with a dead end.
        val config = OAuthConfigLoader.load(
            bundledClientId = "bundled-client",
            fileExists = { true },
            readFile = { """{"clientId":""}""" },
        )
        assertEquals("bundled-client", config.clientId)
    }

    @Test
    fun unparsableFileFallsThroughToTheBundledDefault() {
        val config = OAuthConfigLoader.load(
            bundledClientId = "bundled-client",
            fileExists = { true },
            readFile = { "not json" },
        )
        assertEquals("bundled-client", config.clientId)
    }

    @Test
    fun blankClientSecretInTheFileBecomesNull() {
        val config = OAuthConfigLoader.load(
            fileExists = { true },
            readFile = { """{"clientId":"file-client","clientSecret":"  "}""" },
        )
        assertNull(config.clientSecret)
    }
}
