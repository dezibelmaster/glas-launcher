package de.glas.launcher

import android.annotation.SuppressLint
import android.annotation.TargetApi
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.Provider
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * "Wireless debugging" as Android 11 and later offer it: pairing with a six-digit code, then ADB
 * over TLS on a changing port. Newer TVs (like a TCL with Android 14) have only this and no plain
 * port 5555. Follows AOSP's adb (pairing_connection, pairing_auth, transport) closely.
 *
 * Plain Java crypto, so it can be tested on a computer; the one Android-only step (the TLS key
 * export) is passed in.
 */
@TargetApi(30)
object AdbWireless {
    private const val CLIENT_NAME = "adb pair client\u0000"
    private const val SERVER_NAME = "adb pair server\u0000"
    const val EXPORT_LABEL = "adb-label\u0000"
    private const val PEER_INFO_SIZE = 8192

    /** Our key and certificate; the TV remembers the key after pairing. */
    class Identity(val key: PrivateKey, val publicKey: RSAPublicKey, val cert: X509Certificate) {
        /** What adb keeps in adbkey.pub: the key in Android's format, base64, and a name. */
        fun adbPublicKey(name: String) = Base64.getEncoder().encodeToString(androidPubkey(publicKey)) + " " + name

        fun sslContext(provider: Provider? = null): SSLContext {
            val ctx = if (provider != null) SSLContext.getInstance("TLSv1.3", provider) else SSLContext.getInstance("TLSv1.3")
            ctx.init(arrayOf(keyManager()), arrayOf(TrustAll), null)
            return ctx
        }

        private fun keyManager() = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
            override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
            override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
            override fun getCertificateChain(alias: String?) = arrayOf(cert)
            override fun getPrivateKey(alias: String?) = key
        }

        companion object {
            private const val ALIAS = "glas"

            /** Loads the identity from [file], or makes a new one and keeps it there. */
            fun load(file: File): Identity {
                val pkcs8 = runCatching { file.readBytes() }.getOrNull()
                val key = pkcs8?.let { runCatching { KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(it)) }.getOrNull() }
                if (key is RSAPrivateCrtKey) return of(key)
                val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                file.parentFile?.mkdirs()
                val tmp = File(file.path + ".tmp")
                tmp.writeBytes(pair.private.encoded)
                tmp.renameTo(file)
                return of(pair.private as RSAPrivateCrtKey)
            }

            fun of(key: RSAPrivateCrtKey): Identity {
                val pub = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(key.modulus, key.publicExponent)) as RSAPublicKey
                return Identity(key, pub, selfSigned(KeyPair(pub, key)))
            }
        }
    }

    @SuppressLint("TrustAllX509TrustManager", "CustomX509TrustManager")
    private object TrustAll : X509TrustManager {
        // adb itself checks nothing here: the pairing code, and later the remembered key, are the proof
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
    }

    /** The code was wrong, or the pairing dialog on the TV was closed meanwhile. */
    class WrongCode : Exception("wrong pairing code")

    /** This port speaks no wireless debugging (e.g. it is some other app's port). */
    class NotAdb(message: String) : Exception(message)

    /**
     * Pairs with the TV's "pair device with pairing code" dialog, which listens on [port] while it
     * is open. Afterwards the TV trusts [id] for [Session]s. Blocking.
     */
    fun pair(host: String, port: Int, code: String, id: Identity, name: String, exporter: (SSLSocket) -> ByteArray, provider: Provider? = null) {
        val plain = Socket()
        plain.connect(InetSocketAddress(host, port), 5_000)
        plain.soTimeout = 15_000
        val ssl = id.sslContext(provider).socketFactory.createSocket(plain, host, port, true) as SSLSocket
        ssl.use {
            ssl.startHandshake()
            val password = code.trim().toByteArray() + exporter(ssl)
            val input = DataInputStream(ssl.inputStream)
            val output = ssl.outputStream

            val spake = Spake2(CLIENT_NAME.toByteArray(), SERVER_NAME.toByteArray())
            writePacket(output, 0, spake.generateMessage(password))
            val theirMsg = readPacket(input, 0)
            val key = spake.processMessage(theirMsg) ?: throw WrongCode()
            val cipher = PairingCipher(hkdf(key, "adb pairing_auth aes-128-gcm key".toByteArray(), 16))

            val info = ByteArray(PEER_INFO_SIZE)
            info[0] = 0 // ADB_RSA_PUB_KEY
            val pub = (id.adbPublicKey(name) + "\u0000").toByteArray()
            System.arraycopy(pub, 0, info, 1, minOf(pub.size, PEER_INFO_SIZE - 1))
            writePacket(output, 1, cipher.encrypt(info))
            // With a wrong code the TV can't read our message and just hangs up
            val answer = try { readPacket(input, 1) } catch (e: EOFException) { throw WrongCode() }
            try { cipher.decrypt(answer) } catch (e: AEADBadTagException) { throw WrongCode() }
        }
    }

    private fun writePacket(out: OutputStream, type: Int, payload: ByteArray) {
        val header = byteArrayOf(1, type.toByte(),
            (payload.size ushr 24).toByte(), (payload.size ushr 16).toByte(), (payload.size ushr 8).toByte(), payload.size.toByte())
        out.write(header + payload)
        out.flush()
    }

    private fun readPacket(input: DataInputStream, type: Int): ByteArray {
        val version = input.readUnsignedByte()
        val t = input.readUnsignedByte()
        val size = input.readInt()
        if (version != 1 || t != type || size <= 0 || size > 2 * PEER_INFO_SIZE) throw NotAdb("unexpected pairing packet")
        return ByteArray(size).also { input.readFully(it) }
    }

    /** AES-128-GCM with a counting nonce, separately for each direction. */
    private class PairingCipher(key: ByteArray) {
        private val key = SecretKeySpec(key, "AES")
        private var sent = 0L
        private var received = 0L

        fun encrypt(plain: ByteArray) = run(Cipher.ENCRYPT_MODE, sent++, plain)
        fun decrypt(data: ByteArray) = run(Cipher.DECRYPT_MODE, received++, data)

        private fun run(mode: Int, counter: Long, data: ByteArray): ByteArray {
            val nonce = ByteArray(12)
            for (i in 0 until 8) nonce[i] = (counter ushr (8 * i)).toByte()
            return Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, key, GCMParameterSpec(128, nonce)) }.doFinal(data)
        }
    }

    /** HKDF-SHA256 without salt (RFC 5869). */
    internal fun hkdf(ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val extract = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(ByteArray(32), "HmacSHA256")) }
        val prk = extract.doFinal(ikm)
        val expand = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(prk, "HmacSHA256")) }
        val out = ByteArrayOutputStream()
        var block = ByteArray(0)
        var i = 1
        while (out.size() < length) {
            expand.update(block); expand.update(info); expand.update(i++.toByte())
            block = expand.doFinal()
            out.write(block)
        }
        return out.toByteArray().copyOf(length)
    }

    // ---- ADB over TLS ----

    private const val A_CNXN = 0x4e584e43
    private const val A_STLS = 0x534c5453
    private const val A_OPEN = 0x4e45504f
    private const val A_OKAY = 0x59414b4f
    private const val A_WRTE = 0x45545257
    private const val A_CLSE = 0x45534c43
    private const val A_AUTH = 0x48545541
    private const val VERSION = 0x01000001
    private const val STLS_VERSION = 0x01000000
    private const val MAX_DATA = 1024 * 1024
    private const val STDIN_CHUNK = 64 * 1024

    private class Message(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    private fun write(out: OutputStream, command: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)) {
        val h = ByteArray(24)
        var sum = 0
        for (b in data) sum += b.toInt() and 0xff
        for ((i, v) in intArrayOf(command, arg0, arg1, data.size, sum, command.inv()).withIndex())
            for (j in 0 until 4) h[i * 4 + j] = (v ushr (8 * j)).toByte()
        out.write(h + data)
        out.flush()
    }

    private fun read(input: InputStream): Message {
        val d = DataInputStream(input)
        val h = ByteArray(24)
        d.readFully(h)
        fun int(i: Int) = (0 until 4).fold(0) { acc, j -> acc or ((h[i * 4 + j].toInt() and 0xff) shl (8 * j)) }
        val command = int(0)
        val length = int(3)
        if (int(5) != command.inv() || length < 0 || length > MAX_DATA) throw NotAdb("not an adb message")
        return Message(command, int(1), int(2), ByteArray(length).also { d.readFully(it) })
    }

    /** True if [port] on [host] is wireless debugging's connection port (it answers with "STLS"). */
    fun isConnectPort(host: String, port: Int, timeout: Int = 1_500): Boolean = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), timeout)
            s.soTimeout = timeout
            write(s.getOutputStream(), A_CNXN, VERSION, MAX_DATA, "host::\u0000".toByteArray())
            read(s.getInputStream()).command == A_STLS
        }
    }.getOrDefault(false)

    /** An encrypted connection to the TV's debugging service, for shell commands. */
    class Session private constructor(private val socket: Socket, private val tls: SSLSocket) : Closeable {
        private val input = tls.inputStream
        private val output = tls.outputStream
        private var nextId = 1

        /**
         * Runs [command] in the TV's shell and returns its exit code and output. With [stdin], its
         * first [length] bytes go to the command's input (for "cmd package install -S <length>").
         */
        fun shell(command: String, stdin: InputStream? = null, length: Long = 0, timeout: Int = 15_000): Pair<Int, String> {
            socket.soTimeout = timeout
            tls.soTimeout = timeout
            val local = nextId++
            write(output, A_OPEN, local, 0, "shell:$command ; echo $MARK$?\u0000".toByteArray())
            var remote = 0
            val text = ByteArrayOutputStream()
            var left = if (stdin != null) length else 0L
            // adbd confirms every piece with OKAY before the next one may follow
            var waiting = false
            val buf = ByteArray(STDIN_CHUNK)
            while (true) {
                if (remote != 0 && left > 0 && !waiting) {
                    val n = stdin!!.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw IOException("input cut off")
                    write(output, A_WRTE, local, remote, buf.copyOf(n))
                    left -= n
                    waiting = true
                    continue
                }
                val m = read(input)
                if (m.arg1 != local) continue
                when (m.command) {
                    A_OKAY -> { remote = m.arg0; waiting = false }
                    A_WRTE -> { text.write(m.data); write(output, A_OKAY, local, m.arg0) }
                    A_CLSE -> { if (remote != 0) write(output, A_CLSE, local, remote); break }
                }
            }
            val all = text.toString("UTF-8")
            val at = all.lastIndexOf(MARK)
            if (at < 0) return -1 to all
            return (all.substring(at + MARK.length).trim().toIntOrNull() ?: -1) to all.substring(0, at)
        }

        override fun close() {
            runCatching { tls.close() }
            runCatching { socket.close() }
        }

        companion object {
            private const val MARK = "__glas_exit:"

            /**
             * Connects to the connection port of wireless debugging. Fails with an SSL error if the TV
             * doesn't (or no longer) trust [id], and with [NotAdb] on any other port.
             */
            fun open(host: String, port: Int, id: Identity, provider: Provider? = null, timeout: Int = 5_000): Session {
                val socket = Socket()
                try {
                    socket.connect(InetSocketAddress(host, port), timeout)
                    socket.soTimeout = 15_000
                    write(socket.getOutputStream(), A_CNXN, VERSION, MAX_DATA, "host::\u0000".toByteArray())
                    val first = read(socket.getInputStream())
                    if (first.command == A_AUTH) throw NotAdb("plain adb port, no wireless debugging")
                    if (first.command != A_STLS) throw NotAdb("unexpected answer")
                    write(socket.getOutputStream(), A_STLS, STLS_VERSION, 0)
                    val tls = id.sslContext(provider).socketFactory.createSocket(socket, host, port, true) as SSLSocket
                    tls.startHandshake()
                    while (true) {
                        val m = read(tls.inputStream)
                        if (m.command == A_CNXN) break
                    }
                    return Session(socket, tls)
                } catch (e: Exception) {
                    runCatching { socket.close() }
                    throw e
                }
            }
        }
    }

    // ---- Keys and certificates ----

    /** Android's own format for adb keys (android_pubkey.cpp): little-endian, with Montgomery values. */
    internal fun androidPubkey(key: RSAPublicKey): ByteArray {
        val words = 64
        val n = key.modulus
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = n.mod(r32).modInverse(r32).negate().mod(r32).toLong()
        val rr = BigInteger.ONE.shiftLeft(2048).modPow(BigInteger.valueOf(2), n)
        val out = ByteArray(4 + 4 + 256 + 256 + 4)
        fun putInt(at: Int, v: Long) { for (j in 0 until 4) out[at + j] = (v ushr (8 * j)).toByte() }
        fun putLe(at: Int, v: BigInteger) {
            val b = v.toByteArray()
            for (i in b.indices) { val j = b.size - 1 - i; if (j < 256) out[at + j] = b[i] }
        }
        putInt(0, words.toLong())
        putInt(4, n0inv)
        putLe(8, n)
        putLe(264, rr)
        putInt(520, key.publicExponent.toLong())
        return out
    }

    /** A minimal self-signed X.509 certificate; adb only looks at the key inside. */
    internal fun selfSigned(pair: KeyPair): X509Certificate {
        fun tlv(tag: Int, body: ByteArray): ByteArray {
            val len = body.size
            val l = when {
                len < 0x80 -> byteArrayOf(len.toByte())
                len < 0x100 -> byteArrayOf(0x81.toByte(), len.toByte())
                else -> byteArrayOf(0x82.toByte(), (len ushr 8).toByte(), len.toByte())
            }
            return byteArrayOf(tag.toByte()) + l + body
        }
        fun seq(vararg parts: ByteArray) = tlv(0x30, parts.fold(ByteArray(0)) { a, b -> a + b })
        val sha256WithRsa = seq(tlv(0x06, byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x0b)), byteArrayOf(0x05, 0x00))
        val name = seq(tlv(0x31, seq(tlv(0x06, byteArrayOf(0x55, 0x04, 0x03)), tlv(0x0c, "Glas Launcher".toByteArray()))))
        val validity = seq(tlv(0x17, "240101000000Z".toByteArray()), tlv(0x18, "20991231235959Z".toByteArray()))
        val tbs = seq(
            tlv(0xa0, tlv(0x02, byteArrayOf(2))),
            tlv(0x02, byteArrayOf(1)),
            sha256WithRsa, name, validity, name,
            pair.public.encoded,
        )
        val sig = Signature.getInstance("SHA256withRSA").apply { initSign(pair.private); update(tbs) }.sign()
        val der = seq(tbs, sha256WithRsa, tlv(0x03, byteArrayOf(0) + sig))
        return CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
    }
}
