package de.glas.launcher

import org.conscrypt.Conscrypt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.interfaces.RSAPrivateCrtKey
import java.security.KeyPairGenerator
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * Pairs with and connects to a stand-in for the TV's debugging service (adbd), written from AOSP's
 * pairing_connection.cpp and transport.cpp. Conscrypt plays Android's TLS.
 */
class AdbWirelessTest {
    private val provider = Conscrypt.newProvider()
    private val exporter = { s: SSLSocket -> Conscrypt.exportKeyingMaterial(s, AdbWireless.EXPORT_LABEL, null, 64) }

    private fun identity() = AdbWireless.Identity.of(KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private as RSAPrivateCrtKey)

    /** adbd's pairing side; returns the public key the client sent, or null if the code was wrong. */
    private fun pairingServer(server: ServerSocket, code: String, tv: AdbWireless.Identity): () -> String? {
        var got: String? = null
        val t = thread {
            server.accept().use { plain ->
                val ssl = tv.sslContext(provider).socketFactory.createSocket(plain, "127.0.0.1", plain.port, true) as SSLSocket
                ssl.useClientMode = false
                ssl.needClientAuth = true
                ssl.startHandshake()
                val ekm = Conscrypt.exportKeyingMaterial(ssl, "adb-label\u0000", null, 64)
                val input = DataInputStream(ssl.inputStream)
                val out = ssl.outputStream
                fun readPacket(): Pair<Int, ByteArray> {
                    assertEquals(1, input.readUnsignedByte())
                    val type = input.readUnsignedByte()
                    val size = input.readInt()
                    return type to ByteArray(size).also { input.readFully(it) }
                }
                fun send(type: Int, data: ByteArray) {
                    out.write(ByteBuffer.allocate(6).put(1).put(type.toByte()).putInt(data.size).array() + data)
                    out.flush()
                }
                val bob = Spake2("adb pair server\u0000".toByteArray(), "adb pair client\u0000".toByteArray(), alice = false)
                val (t0, aliceMsg) = readPacket()
                assertEquals(0, t0)
                send(0, bob.generateMessage(code.toByteArray() + ekm))
                val key = AdbWireless.hkdf(bob.processMessage(aliceMsg)!!, "adb pairing_auth aes-128-gcm key".toByteArray(), 16)
                fun gcm(mode: Int, data: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding")
                    .apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ByteArray(12))) }.doFinal(data)
                val (t1, enc) = readPacket()
                assertEquals(1, t1)
                val info = runCatching { gcm(Cipher.DECRYPT_MODE, enc) }.getOrNull() ?: return@thread // wrong code: hang up
                assertEquals(8192, info.size)
                assertEquals(0, info[0].toInt())
                got = String(info, 1, info.indexOf(0.toByte(), 1) - 1)
                send(1, gcm(Cipher.ENCRYPT_MODE, ByteArray(8192).also { it[0] = 1; "tv-guid".toByteArray().copyInto(it, 1) }))
            }
        }
        return { t.join(); got }
    }

    private fun ByteArray.indexOf(b: Byte, from: Int): Int { for (i in from until size) if (this[i] == b) return i; return size }

    @Test fun pairsWithRightCode() {
        val tv = identity(); val me = identity()
        ServerSocket(0).use { server ->
            val result = pairingServer(server, "482913", tv)
            AdbWireless.pair("127.0.0.1", server.localPort, "482913", me, "Glas@Launcher", exporter, provider)
            assertEquals(me.adbPublicKey("Glas@Launcher"), result())
        }
    }

    @Test fun wrongCodeIsReported() {
        val tv = identity(); val me = identity()
        ServerSocket(0).use { server ->
            val result = pairingServer(server, "482913", tv)
            var wrong = false
            try { AdbWireless.pair("127.0.0.1", server.localPort, "111111", me, "x", exporter, provider) } catch (e: AdbWireless.WrongCode) { wrong = true }
            assertTrue(wrong)
            assertEquals(null, result())
        }
    }

    @Test fun publicKeyFormat() {
        val me = identity()
        val raw = Base64.getDecoder().decode(me.adbPublicKey("n").substringBefore(' '))
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(524, raw.size)
        assertEquals(64, b.getInt(0))
        val n0 = me.publicKey.modulus.toLong() and 0xffffffffL
        assertEquals(0L, (n0 * (b.getInt(4).toLong() and 0xffffffffL) + 1) and 0xffffffffL)
        assertEquals(65537, b.getInt(520))
    }

    // ---- ADB over TLS ----

    private fun send(out: OutputStream, cmd: Int, a0: Int, a1: Int, data: ByteArray = ByteArray(0)) {
        val b = ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(cmd).putInt(a0).putInt(a1).putInt(data.size).putInt(data.sumOf { it.toInt() and 0xff }).putInt(cmd xor -1).put(data)
        out.write(b.array()); out.flush()
    }

    private fun receive(input: InputStream): IntArray {
        val d = DataInputStream(input)
        val h = ByteArray(24).also { d.readFully(it) }
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val m = IntArray(4) { b.getInt(it * 4) }
        assertEquals(m[0] xor -1, b.getInt(20))
        val data = ByteArray(m[3]).also { d.readFully(it) }
        lastData = String(data)
        lastBytes = data
        return m
    }
    private var lastData = ""
    private var lastBytes = ByteArray(0)

    @Test fun shellOverTls() {
        val tv = identity(); val me = identity()
        ServerSocket(0).use { server ->
            var command = ""
            val t = thread {
                server.accept().use { plain ->
                    assertEquals(0x4e584e43, receive(plain.getInputStream())[0])
                    send(plain.getOutputStream(), 0x534c5453, 0x01000000, 0)
                    assertEquals(0x534c5453, receive(plain.getInputStream())[0])
                    val ssl = tv.sslContext(provider).socketFactory.createSocket(plain, "127.0.0.1", plain.port, true) as SSLSocket
                    ssl.useClientMode = false
                    ssl.needClientAuth = true
                    ssl.startHandshake()
                    // adbd only lets in keys it paired with
                    val key = ssl.session.peerCertificates[0].publicKey.encoded
                    assertTrue(MessageDigest.isEqual(key, me.publicKey.encoded))
                    val i = ssl.inputStream; val o = ssl.outputStream
                    send(o, 0x4e584e43, 0x01000001, 1 shl 20, "device::\u0000".toByteArray())
                    val open = receive(i)
                    assertEquals(0x4e45504f, open[0])
                    command = lastData
                    send(o, 0x59414b4f, 77, open[1])
                    send(o, 0x45545257, 77, open[1], "Success\n__glas_exit:".toByteArray())
                    assertEquals(0x59414b4f, receive(i)[0])
                    send(o, 0x45545257, 77, open[1], "3\n".toByteArray())
                    assertEquals(0x59414b4f, receive(i)[0])
                    send(o, 0x45534c43, 77, open[1])
                    assertEquals(0x45534c43, receive(i)[0])
                }
            }
            AdbWireless.Session.open("127.0.0.1", server.localPort, me, provider).use { s ->
                val (code, out) = s.shell("pm disable-user --user 0 x")
                assertEquals(3, code)
                assertEquals("Success\n", out)
            }
            t.join()
            assertEquals("shell:pm disable-user --user 0 x ; echo __glas_exit:\$?\u0000", command)
        }
    }

    @Test fun shellWithInput() {
        val tv = identity(); val me = identity()
        val apk = ByteArray(200_000) { (it * 31 + 7).toByte() }
        ServerSocket(0).use { server ->
            var command = ""
            val got = java.io.ByteArrayOutputStream()
            val t = thread {
                server.accept().use { plain ->
                    receive(plain.getInputStream())
                    send(plain.getOutputStream(), 0x534c5453, 0x01000000, 0)
                    receive(plain.getInputStream())
                    val ssl = tv.sslContext(provider).socketFactory.createSocket(plain, "127.0.0.1", plain.port, true) as SSLSocket
                    ssl.useClientMode = false
                    ssl.needClientAuth = true
                    ssl.startHandshake()
                    val i = ssl.inputStream; val o = ssl.outputStream
                    send(o, 0x4e584e43, 0x01000001, 1 shl 20, "device::\u0000".toByteArray())
                    val open = receive(i)
                    command = lastData
                    send(o, 0x59414b4f, 77, open[1])
                    // The command's input arrives in pieces, each one confirmed
                    while (got.size() < apk.size) {
                        val m = receive(i)
                        assertEquals(0x45545257, m[0])
                        assertEquals(77, m[2])
                        got.write(lastBytes)
                        send(o, 0x59414b4f, 77, open[1])
                    }
                    send(o, 0x45545257, 77, open[1], "Success\n__glas_exit:0\n".toByteArray())
                    assertEquals(0x59414b4f, receive(i)[0])
                    send(o, 0x45534c43, 77, open[1])
                    assertEquals(0x45534c43, receive(i)[0])
                }
            }
            AdbWireless.Session.open("127.0.0.1", server.localPort, me, provider).use { s ->
                val (code, out) = s.shell("cmd package install -r -S ${apk.size}", apk.inputStream(), apk.size.toLong())
                assertEquals(0, code)
                assertEquals("Success\n", out)
            }
            t.join()
            assertEquals("shell:cmd package install -r -S ${apk.size} ; echo __glas_exit:\$?\u0000", command)
            assertTrue(apk.contentEquals(got.toByteArray()))
        }
    }

    @Test fun recognisesConnectPort() {
        ServerSocket(0).use { server ->
            thread { server.accept().use { s -> receive(s.getInputStream()); send(s.getOutputStream(), 0x534c5453, 0x01000000, 0); Thread.sleep(200) } }
            assertTrue(AdbWireless.isConnectPort("127.0.0.1", server.localPort))
        }
    }
}
