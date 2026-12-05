package de.glas.launcher

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The SPAKE2 key exchange over Edwards25519, exactly as BoringSSL does it (spake25519.cc), which is
 * what the TV's debugging service uses for "pair with a pairing code". Only the side that starts
 * ("Alice", the adb client) is needed. Plain BigInteger arithmetic: slow by crypto standards, but a
 * pairing needs only three point multiplications.
 */
class Spake2(
    private val myName: ByteArray,
    private val theirName: ByteArray,
    seed: ByteArray = ByteArray(64).also { SecureRandom().nextBytes(it) },
    /** The side that starts; the other one ("Bob") exists here only for tests. */
    private val alice: Boolean = true,
) {
    private val privateKey: BigInteger = (le(seed).mod(L)).shiftLeft(3)
    private lateinit var passwordHash: ByteArray
    private lateinit var passwordScalar: BigInteger
    private lateinit var myMsg: ByteArray

    /** The 32-byte message for the other side. */
    fun generateMessage(password: ByteArray): ByteArray {
        passwordHash = MessageDigest.getInstance("SHA-512").digest(password)
        var s = le(passwordHash).mod(L)
        // BoringSSL's fix for a missing "times eight": add l, 2l, 4l depending on the low bits
        if (s.testBit(0)) s += L
        if (s.testBit(1)) s += L.shiftLeft(1)
        if (s.testBit(2)) s += L.shiftLeft(2)
        passwordScalar = s
        val p = BASE.times(privateKey).plus((if (alice) M else N).times(s))
        myMsg = p.encode()
        return myMsg.copyOf()
    }

    /** The shared 64-byte key, or null if the other side's message is no point on the curve. */
    fun processMessage(theirMsg: ByteArray): ByteArray? {
        if (theirMsg.size != 32) return null
        val qStar = Point.decode(theirMsg) ?: return null
        val q = qStar.plus((if (alice) N else M).times(passwordScalar).negate())
        val dh = q.times(privateKey).encode()
        val sha = MessageDigest.getInstance("SHA-512")
        fun add(b: ByteArray) {
            var n = b.size.toLong()
            sha.update(ByteArray(8) { (n and 0xff).toByte().also { n = n ushr 8 } })
            sha.update(b)
        }
        if (alice) { add(myName); add(theirName); add(myMsg); add(theirMsg) }
        else { add(theirName); add(myName); add(theirMsg); add(myMsg) }
        add(dh); add(passwordHash)
        return sha.digest()
    }

    /** A point in extended coordinates (X:Y:Z:T), x = X/Z, y = Y/Z, xy = T/Z. */
    private class Point(x: BigInteger, y: BigInteger, z: BigInteger, t: BigInteger) {
        val x: BigInteger = x.mod(P)
        val y: BigInteger = y.mod(P)
        val z: BigInteger = z.mod(P)
        val t: BigInteger = t.mod(P)

        fun plus(o: Point): Point {
            val a = (y - x) * (o.y - o.x) % P
            val b = (y + x) * (o.y + o.x) % P
            val c = t * D2 % P * o.t % P
            val d = z * o.z % P * TWO % P
            val e = b - a
            val f = d - c
            val g = d + c
            val h = b + a
            return Point(e * f % P, g * h % P, f * g % P, e * h % P)
        }

        fun negate() = Point(-x, y, z, -t)

        fun times(k: BigInteger): Point {
            var r = IDENTITY
            for (i in k.bitLength() - 1 downTo 0) {
                r = r.plus(r)
                if (k.testBit(i)) r = r.plus(this)
            }
            return r
        }

        fun encode(): ByteArray {
            val zi = z.modInverse(P)
            val ax = x * zi % P
            val ay = y * zi % P
            val out = ByteArray(32)
            val b = ay.toByteArray()
            for (i in b.indices) { val j = b.size - 1 - i; if (j < 32) out[j] = b[i] }
            if (ax.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
            return out
        }

        companion object {
            fun affine(x: BigInteger, y: BigInteger) = Point(x, y, BigInteger.ONE, x * y % P)

            fun decode(s: ByteArray): Point? {
                val sign = s[31].toInt() and 0x80 != 0
                val y = le(s.copyOf().also { it[31] = (it[31].toInt() and 0x7f).toByte() }).mod(P)
                val yy = y * y % P
                val u = (yy - BigInteger.ONE).mod(P)
                val v = (D * yy + BigInteger.ONE) % P
                val xx = u * v.modInverse(P) % P
                var x = xx.modPow((P + BigInteger.valueOf(3)).shiftRight(3), P)
                if (x * x % P != xx) x = x * SQRT_M1 % P
                if (x * x % P != xx) return null
                if (x.signum() == 0 && sign) return null
                if (x.testBit(0) != sign) x = P - x
                return affine(x, y)
            }
        }
    }

    companion object {
        private val TWO = BigInteger.valueOf(2)
        private val P: BigInteger = TWO.pow(255) - BigInteger.valueOf(19)
        private val L: BigInteger = TWO.pow(252) + BigInteger("27742317777372353535851937790883648493")
        private val D: BigInteger = (BigInteger.valueOf(-121665) * BigInteger.valueOf(121666).modInverse(P)).mod(P)
        private val D2: BigInteger = D * TWO % P
        private val SQRT_M1: BigInteger = TWO.modPow((P - BigInteger.ONE).shiftRight(2), P)
        private val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
        private val BASE: Point = Point.decode(hex("5866666666666666666666666666666666666666666666666666666666666666"))!!
        private val M: Point = Point.decode(hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))!!
        private val N: Point = Point.decode(hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))!!

        /** Little-endian bytes as a non-negative number. */
        private fun le(b: ByteArray) = BigInteger(1, b.reversedArray())

        private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
