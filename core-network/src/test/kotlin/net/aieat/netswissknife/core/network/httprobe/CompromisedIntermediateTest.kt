package net.aieat.netswissknife.core.network.httprobe

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okhttp3.tls.decodeCertificatePem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec

/**
 * Guards the CVE-2026-111943 certificate blocklist in the vendored OkHttp fork. Dependency tooling
 * cannot see that copy, so losing the check would otherwise go unnoticed. Adapted from OkHttp's
 * own CompromisedIntermediateTest (Apache-2.0).
 */
class CompromisedIntermediateTest {
    // Subject: CN=EM OV TLS CA - G3C, issued by CN=emSign Root TLS CA - G3. Its private key was the number 4.
    private val compromisedIntermediate =
        """
        -----BEGIN CERTIFICATE-----
        MIIDaDCCAu6gAwIBAgIPKWkmwiejoVJjkrGUgqUEMAoGCCqGSM49BAMDMFYxCzAJ
        BgNVBAYTAklOMSUwIwYDVQQKDBxlTXVkaHJhIFRlY2hub2xvZ2llcyBMaW1pdGVk
        MSAwHgYDVQQDDBdlbVNpZ24gUm9vdCBUTFMgQ0EgLSBHMzAeFw0yNTA0MzAxNTM3
        NDFaFw00MDA0MjgxODMwMDBaMEAxCzAJBgNVBAYTAlVTMRQwEgYDVQQKDAtlTXVk
        aHJhIEluYzEbMBkGA1UEAwwSRU0gT1YgVExTIENBIC0gRzNDMHYwEAYHKoZIzj0C
        AQYFK4EEACIDYgAEE4JRzVKskpjByKrZdzId65fnCb0LTKCspV3IrVHc/J0ViaFZ
        fjpRIOHv1jHGPhg1ysrimGmmLhYx6KKBgatWYW3EXZGKvAnzqw5jz3kqpNztc4e+
        N7ulaVSfHAKycO1no4IBljCCAZIwHwYDVR0jBBgwFoAU4TqrIXzx401UrtRyt/2L
        WUIgkFQwHQYDVR0OBBYEFDTq6gzryQra+dDF4u2beMmHnhtsMB0GA1UdJQQWMBQG
        CCsGAQUFBwMBBggrBgEFBQcDAjBdBgNVHSAEVjBUMDkGCysGAQQBg44hAQABMCow
        KAYIKwYBBQUHAgEWHGh0dHA6Ly9yZXBvc2l0b3J5LmVtc2lnbi5jb20wDQYLKwYB
        BAGDjiEBAm4wCAYGZ4EMAQICMHUGCCsGAQUFBwEBBGkwZzAkBggrBgEFBQcwAYYY
        aHR0cDovL29jc3AtYy5lbXNpZ24uY29tMD8GCCsGAQUFBzAChjNodHRwOi8vcmVw
        b3NpdG9yeS5lbXNpZ24uY29tL2NlcnRzL0VNT1ZUTFNDQUczQy5wN2MwNwYDVR0f
        BDAwLjAsoCqgKIYmaHR0cDovL2NybC5lbXNpZ24uY29tLz9yb290dGxzY2FnMy5j
        cmwwDgYDVR0PAQH/BAQDAgEGMBIGA1UdEwEB/wQIMAYBAf8CAQAwCgYIKoZIzj0E
        AwMDaAAwZQIxAMSZt2xsPeumRdeSMSQ3CbzIZeQ/q7GDCWfeE1Pq+mhgA6gRM44c
        NVF3xJ+wsxJk+wIwFJbaDMokD8Ei6eNOiA8yUMYvfzQyngmrhZQMdPCK1SewrR79
        4rSb9vGqxZzelQth
        -----END CERTIFICATE-----
        """.trimIndent().decodeCertificatePem()

    @Test
    fun `a chain through a compromised intermediate is refused before the request is sent`() {
        val curve =
            AlgorithmParameters
                .getInstance("EC")
                .apply { init(ECGenParameterSpec("secp384r1")) }
                .getParameterSpec(ECParameterSpec::class.java)
        val leakedKey = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger.valueOf(4), curve))
        val intermediateKeyPair = KeyPair(compromisedIntermediate.publicKey, leakedKey)
        val leaf =
            HeldCertificate
                .Builder()
                .signedBy(HeldCertificate(intermediateKeyPair, compromisedIntermediate))
                .addSubjectAlternativeName("bank.secure")
                .build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(leaf, compromisedIntermediate).build()
        // Recent JDKs block this intermediate themselves. Skip the platform's trust check for the
        // host so that only OkHttp's own blocklist can refuse the connection.
        val clientTls = HandshakeCertificates.Builder().addInsecureHost("bank.secure").build()
        // The trust manager reads the host name from the address, so resolve to one that carries it.
        val loopback = InetAddress.getByAddress("bank.secure", byteArrayOf(127, 0, 0, 1))

        MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory())
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse(body = "must not be served"))
            val client =
                OkHttpClient
                    .Builder()
                    .dns(Dns { listOf(loopback) })
                    .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
                    .build()

            val request = Request.Builder().url("https://bank.secure:${server.port}/").build()

            val failure =
                assertThrows(IOException::class.java) {
                    client.newCall(request).execute().close()
                }

            val messages = (listOf(failure) + failure.suppressedExceptions).map { it.message.orEmpty() }
            assertTrue(messages.any { "blocklisted by OkHttp" in it }, "unexpected failure: $messages")
            assertEquals(0, server.requestCount)
        }
    }
}
