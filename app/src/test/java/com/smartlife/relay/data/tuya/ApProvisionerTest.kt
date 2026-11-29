package com.smartlife.relay.data.tuya

import com.smartlife.relay.domain.PairFailure
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.tls.BasicTlsPSKIdentity
import org.bouncycastle.tls.PSKTlsClient
import org.bouncycastle.tls.TlsClientProtocol
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Exercises the provisioner against stand-ins for the module, which opens the TLS handshake itself as the CLIENT on the
 * connection we open. Loopback only; no device involved. The OpenSSL test is the closest stand-in available here for the
 * module's own (mbedTLS) client.
 */
class ApProvisionerTest {
    private val token = PairingToken("EU", "12345678", "abcd")

    private class LocalLink(val udp: DatagramSocket?, val tcpPort: Int) : DeviceLink {
        override fun openUdp(port: Int): DatagramSocket = udp ?: DatagramSocket(0, InetAddress.getLoopbackAddress())
        override fun connectTcp(host: String, port: Int, timeoutMs: Int): Socket = Socket(InetAddress.getLoopbackAddress(), tcpPort)
    }

    private fun devicePayload(code: Int, json: String? = null): ByteArray =
        byteArrayOf(code.toByte(), 0, 0, 0) + (json?.toByteArray() ?: ByteArray(0))

    private fun readFrame(input: InputStream): ByteArray {
        fun readFully(n: Int): ByteArray { val b = ByteArray(n); var o = 0; while (o < n) { val r = input.read(b, o, n - o); require(r >= 0); o += r }; return b }
        val head = readFully(V35Frame.HEAD_LEN)
        return head + readFully(V35Frame.totalLength(head) - V35Frame.HEAD_LEN)
    }

    /** A module stand-in: accepts our TCP connection, then runs a TLS-PSK handshake as the client and answers frames. */
    private class FakeModule(val garbage: Boolean = false, val replies: (ByteArray) -> List<ByteArray>) {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val received = AtomicReference<String?>(null)
        val error = AtomicReference<Throwable?>(null)

        init {
            thread(isDaemon = true) {
                try {
                    server.accept().use { s ->
                        if (garbage) { s.getOutputStream().write(ByteArray(64) { 0x41 }); s.getOutputStream().flush(); Thread.sleep(500); return@use }
                        val tls = TlsClientProtocol(s.getInputStream(), s.getOutputStream())
                        tls.connect(PSKTlsClient(BcTlsCrypto(SecureRandom()), BasicTlsPSKIdentity("psk_identity", "123456".toByteArray())))
                        val head = ByteArray(V35Frame.HEAD_LEN).also { readFully(tls.inputStream, it) }
                        val rest = ByteArray(V35Frame.totalLength(head) - V35Frame.HEAD_LEN).also { readFully(tls.inputStream, it) }
                        val parsed = V35Frame.parse(head + rest)
                        received.set(String(parsed.plaintext))
                        replies(head + rest).forEach { tls.outputStream.write(it); tls.outputStream.flush() }
                        Thread.sleep(300)
                        tls.close()
                    }
                } catch (t: Throwable) { error.set(t) }
            }
        }

        private fun readFully(input: InputStream, b: ByteArray) { var o = 0; while (o < b.size) { val r = input.read(b, o, b.size - o); require(r >= 0); o += r } }
    }

    private fun frame(type: Int, code: Int, json: String? = null) =
        V35Frame.serialize(0, type, byteArrayOf(code.toByte(), 0, 0, 0) + (json?.toByteArray() ?: ByteArray(0)))

    @Test fun `discovery reads the module's broadcast`() = runBlocking {
        val udp = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val sender = thread(isDaemon = true) {
            DatagramSocket().use { out ->
                repeat(20) {
                    val body = V35Frame.serialize(0, V35Frame.TYPE_DISCOVERY,
                        devicePayload(0, """{"ip":"192.168.176.1","gwId":"gw123","uuid":"uu456","version":"3.5","active":0}"""))
                    out.send(DatagramPacket(body, body.size, InetAddress.getLoopbackAddress(), udp.localPort)); Thread.sleep(100)
                }
            }
        }
        val d = ApProvisioner(LocalLink(udp, 1)).discover(5_000)
        assertEquals("3.5", d.version); assertEquals("gw123", d.gwId); assertEquals("uu456", d.uuid)
        assertEquals("127.0.0.1", d.address)   // taken from the packet's source, not the JSON
        sender.join()
    }

    @Test fun `discovery ignores noise and times out when the module is silent`() {
        val udp = DatagramSocket(0, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) { DatagramSocket().use { it.send(DatagramPacket(ByteArray(40), 40, InetAddress.getLoopbackAddress(), udp.localPort)) } }
        val e = assertThrows(ProvisionException::class.java) { runBlocking { ApProvisioner(LocalLink(udp, 1)).discover(1_200) } }
        assertEquals(PairFailure.NOT_IN_PAIRING_MODE, e.failure)
    }

    @Test fun `config is delivered over TLS-PSK and the module's status and answer are read`() = runBlocking {
        val module = FakeModule { listOf(frame(V35Frame.TYPE_EXT_CMD, 0, """{"reqType":"netcfg_stat_rpt","data":{"stat":1}}"""), frame(V35Frame.TYPE_AP_CONFIG, 0)) }
        val out = ApProvisioner(LocalLink(null, module.server.localPort)).sendConfig(
            Discovery("127.0.0.1", "gw", "uu", "3.5", Json.parseToJsonElement("{}").jsonObject), "My Wifi", "pass1234", token)
        assertTrue(out.accepted)
        assertEquals(listOf(V35Frame.TYPE_EXT_CMD, V35Frame.TYPE_AP_CONFIG), out.frames.map { it.type })
        assertEquals("netcfg_stat_rpt", out.frames[0].json!!["reqType"]!!.jsonPrimitive.content)
        val sent = Json.parseToJsonElement(module.received.get()!!).jsonObject
        assertEquals("My Wifi", sent["ssid"]!!.jsonPrimitive.content)
        assertEquals("pass1234", sent["passwd"]!!.jsonPrimitive.content)
        assertEquals("EU12345678abcd", sent["token"]!!.jsonPrimitive.content)
    }

    @Test fun `a non-zero answer to the config frame is a rejection`() = runBlocking {
        val module = FakeModule { listOf(frame(V35Frame.TYPE_AP_CONFIG, 5)) }
        val out = ApProvisioner(LocalLink(null, module.server.localPort)).sendConfig(
            Discovery("127.0.0.1", null, null, "3.5", Json.parseToJsonElement("{}").jsonObject), "n", "p", token)
        assertFalse(out.accepted)
        assertEquals(5, out.frames.single().code)
    }

    @Test fun `a peer that does not speak TLS is reported as an unsupported setup scheme`() {
        val module = FakeModule(garbage = true) { emptyList() }
        val e = assertThrows(ProvisionException::class.java) {
            runBlocking {
                ApProvisioner(LocalLink(null, module.server.localPort)).sendConfig(
                    Discovery("127.0.0.1", null, null, "3.5", Json.parseToJsonElement("{}").jsonObject), "n", "p", token)
            }
        }
        assertEquals(PairFailure.UNSUPPORTED_FIRMWARE, e.failure)
    }

    @Test fun `the PSK server interoperates with OpenSSL acting as the TLS client`() {
        assumeTrue("openssl not installed", runCatching { ProcessBuilder("openssl", "version").start().waitFor() == 0 }.getOrDefault(false))
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val client = ProcessBuilder("openssl", "s_client", "-connect", "127.0.0.1:${server.localPort}", "-psk", "313233343536",
            "-psk_identity", "psk_identity", "-quiet", "-tls1_2", "-cipher", "PSK:@SECLEVEL=0").redirectErrorStream(false).start()
        try {
            val fromModule = V35Frame.serialize(0, V35Frame.TYPE_AP_CONFIG, devicePayload(0))
            client.outputStream.write(fromModule); client.outputStream.flush()          // the "module" answers once connected
            server.soTimeout = 10_000
            server.accept().use { s ->
                s.soTimeout = 10_000
                val tls = acceptPskTls(s)
                val toModule = V35Frame.serialize(1, V35Frame.TYPE_AP_CONFIG, V35Frame.configPlaintext("net", "pw", token))
                tls.outputStream.write(toModule); tls.outputStream.flush()
                assertEquals(V35Frame.TYPE_AP_CONFIG, V35Frame.parse(readFrame(tls.inputStream)).type)   // we read OpenSSL's frame
                val seenByOpenssl = ByteArray(toModule.size)
                var o = 0; while (o < seenByOpenssl.size) { val r = client.inputStream.read(seenByOpenssl, o, seenByOpenssl.size - o); require(r >= 0); o += r }
                assertEquals(String(V35Frame.parse(toModule).plaintext), String(V35Frame.parse(seenByOpenssl).plaintext))   // and it read ours
            }
        } finally {
            client.destroyForcibly(); server.close()
        }
    }
}
