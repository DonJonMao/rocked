package com.inspection.demo.testing

import android.os.Looper
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.Properties
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** Test JVM only. Use one disposable site and single-use simulated worker codes. */
internal class Fixture(endpoint: String, kind: String) : AutoCloseable {
    private val original = HttpsURLConnection.getDefaultSSLSocketFactory()
    private val values = Properties().apply {
        File(checkNotNull(System.getenv("GLASS_TEST_UI_FILE"))).inputStream().use { load(it) }
    }
    val terminal: String = checkNotNull(values.getProperty("$kind.terminal"))
    val task: String = checkNotNull(values.getProperty("$kind.task"))
    val code: String = checkNotNull(values.getProperty("$kind.code"))
    init {
        val origin = checkNotNull(System.getenv("GLASS_TEST_ORIGIN"))
        check(System.getenv("GLASS_TEST_DISPOSABLE") == "yes")
        check(origin.matches(Regex("https://127[.]0[.]0[.]1:[0-9]{4,5}")) && !origin.endsWith(":8443"))
        check(endpoint == "$origin/api/inspection")
        val cert = File(checkNotNull(System.getenv("GLASS_TEST_CA"))).inputStream().use {
            CertificateFactory.getInstance("X.509").generateCertificate(it)
        }
        val roots = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("temporary", cert)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(roots) }
        HttpsURLConnection.setDefaultSSLSocketFactory(SSLContext.getInstance("TLS").apply {
            init(null, trust.trustManagers, null)
        }.socketFactory)
    }
    override fun close() = HttpsURLConnection.setDefaultSSLSocketFactory(original)
}

internal fun awaitScreen(description: String, condition: () -> Boolean) {
    repeat(1500) {
        shadowOf(Looper.getMainLooper()).idle()
        if (condition()) return
        Thread.sleep(10)
    }
    error("Timed out: $description")
}
