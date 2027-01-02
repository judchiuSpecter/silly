package dev.photohub.shared.platform

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.engine.okhttp.OkHttpConfig
import io.ktor.client.plugins.HttpTimeout
import java.net.InetAddress
import java.net.UnknownHostException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps

/**
 * Falls back to DNS-over-HTTPS (Cloudflare's resolver) only when the
 * platform's own DNS fails to resolve a host.
 *
 * Observed in the field: Android's system resolver occasionally returns
 * [UnknownHostException] for `g.api.mega.co.nz` specifically, while the
 * device otherwise has a working connection (a browser on the same device
 * resolves and loads the same host fine) — most likely a carrier/VPN/DNS
 * server hiccup rather than no network at all. pollEvents()'s long backoff
 * (see Mega.kt) bounds how often this is even tried; this fallback exists so
 * a transient resolver hiccup does not have to wait for the next backoff
 * window at all.
 *
 * DoH itself is tried through a throwaway, minimal [OkHttpClient] with its
 * own hardcoded bootstrap IPs (so resolving Cloudflare's own hostname is not
 * a chicken-and-egg problem) and a short timeout; any failure there simply
 * re-throws the original system-resolver exception rather than a DoH-shaped
 * one, so callers see the same error shape either way. This client is never
 * shared with the app's own traffic — a captive portal or corporate DNS
 * override that only intercepts plain UDP/53 is a known edge case where DoH
 * can return an address that is not actually reachable here, which is why
 * this is strictly a fallback, never tried first.
 */
private class FallbackDns(private val bootstrap: OkHttpClient) : Dns {
    private val doh by lazy {
        DnsOverHttps.Builder().client(bootstrap)
            .url("https://1.1.1.1/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("1.1.1.1"),
                InetAddress.getByName("1.0.0.1"),
            )
            .build()
    }

    override fun lookup(hostname: String): List<InetAddress> =
        try {
            Dns.SYSTEM.lookup(hostname)
        } catch (systemFailure: UnknownHostException) {
            try {
                doh.lookup(hostname)
            } catch (_: Exception) {
                throw systemFailure
            }
        }
}

/** Shared OkHttp engine tuning, including the DNS fallback, for both [createHttpClient] and [createHttpEngine]. */
private val engineConfig: OkHttpConfig.() -> Unit = {
    config {
        // Mobile networks drop connections constantly; letting OkHttp retry
        // a connection-level failure avoids surfacing noise as upload errors.
        retryOnConnectionFailure(true)
        connectTimeout(5, TimeUnit.SECONDS)
        readTimeout(60, TimeUnit.SECONDS)
        writeTimeout(60, TimeUnit.SECONDS)
        dns(
            FallbackDns(
                OkHttpClient.Builder()
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(5, TimeUnit.SECONDS)
                    .build(),
            ),
        )
    }
}

actual fun createHttpClient(): HttpClient = HttpClient(OkHttp) {
    // DriveApi classifies statuses into retryable vs permanent, so responses
    // must reach it rather than being turned into exceptions here.
    expectSuccess = false

    install(HttpTimeout) {
        requestTimeoutMillis = 5 * 60 * 1000
        // Offline devices must fail fast: a long connect wait keeps the
        // refresh spinner up even though no source can be reached.
        connectTimeoutMillis = 5_000
        socketTimeoutMillis = 60_000
    }

    engine(engineConfig)
}

actual fun createHttpEngine(): HttpClientEngine = OkHttp.create(engineConfig)

actual fun createNasHttpClient(): HttpClient {
    // QTS ships a self-signed certificate by default. The user opted into this
    // NAS by entering its address and password; other sources keep strict TLS.
    val trustAll = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
    }
    val ssl = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
    }
    return HttpClient(OkHttp) {
        expectSuccess = false
        install(HttpTimeout) {
            // Rogers hairpin connections can take longer than a clean LAN
            // socket; keep this bounded but generous enough for mobile data.
            connectTimeoutMillis = 15_000
            requestTimeoutMillis = 45_000
            socketTimeoutMillis = 45_000
        }
        engine {
            config {
                sslSocketFactory(ssl.socketFactory, trustAll)
                hostnameVerifier { _, _ -> true }
                retryOnConnectionFailure(true)
                connectTimeout(15, TimeUnit.SECONDS)
                readTimeout(45, TimeUnit.SECONDS)
                writeTimeout(45, TimeUnit.SECONDS)
            }
        }
    }
}
