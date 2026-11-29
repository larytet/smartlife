package com.smartlife.relay.data.tuya

import org.bouncycastle.tls.PSKTlsServer
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.TlsPSKIdentityManager
import org.bouncycastle.tls.TlsServerProtocol
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import java.net.Socket
import java.security.SecureRandom

/** The fixed, public pre-shared key of Tuya's default AP-mode provisioning (protocols/EARU/ap-mode.md). */
internal object TuyaPsk {
    const val IDENTITY = "psk_identity"
    val KEY: ByteArray = "123456".toByteArray(Charsets.US_ASCII)
}

private class FixedPskIdentityManager : TlsPSKIdentityManager {
    override fun getHint(): ByteArray? = null
    override fun getPSK(identity: ByteArray?): ByteArray? =
        // A copy each time: the TLS library may wipe the array it is given.
        if (identity != null && String(identity, Charsets.US_ASCII) == TuyaPsk.IDENTITY) TuyaPsk.KEY.copyOf() else null
}

private class TuyaPskTlsServer : PSKTlsServer(BcTlsCrypto(SecureRandom()), FixedPskIdentityManager()) {
    override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv12.only()

    /**
     * Plain PSK and ECDHE-PSK suites only. DHE-PSK would need finite-field group negotiation that this server does not
     * configure (it fails with internal_error when a client offers it first), and RSA-PSK needs a certificate.
     */
    override fun getSupportedCipherSuites(): IntArray = intArrayOf(
        // PSK
        0x00A8, 0x00A9, 0x00AE, 0x00AF, 0x008C, 0x008D, 0xC0A4, 0xC0A5, 0xC0A8, 0xC0A9, 0xCCAB,
        // ECDHE-PSK
        0xC037, 0xC035, 0xC036, 0xC038, 0xC039, 0xCCAC, 0xD001, 0xD002,
    )
}

/**
 * Completes a TLS-PSK handshake as the SERVER over [socket], and returns the protocol object whose streams carry the
 * application data. Used on a connection the phone opened itself: the Tuya module sends the ClientHello first, so the
 * phone has to answer as the TLS server even though it was the TCP client. Android's own TLS stack has no PSK suites,
 * hence BouncyCastle.
 */
internal fun acceptPskTls(socket: Socket): TlsServerProtocol {
    val protocol = TlsServerProtocol(socket.getInputStream(), socket.getOutputStream())
    protocol.accept(TuyaPskTlsServer())
    return protocol
}
