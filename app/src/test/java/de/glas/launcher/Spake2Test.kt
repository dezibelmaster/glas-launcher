package de.glas.launcher

import org.junit.Assert.assertEquals
import org.junit.Test

/** Checked against BoringSSL's SPAKE2 (the TV's side, "Bob") with the same password. */
class Spake2Test {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun bytes(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test fun sameKeyAsBoringSsl() {
        val alice = Spake2("adb pair client\u0000".toByteArray(), "adb pair server\u0000".toByteArray(), ByteArray(64) { (it + 1).toByte() })
        assertEquals("08afb9ff71cc74a6065fc8d3c2e9b8fe0e57207b4ed2db67e3b9331fc70180c7", hex(alice.generateMessage("123456password".toByteArray())))
        val key = alice.processMessage(bytes("7a2264966e7cbd435973ad023d897c3bb910cb91b88010754b2f71695e0f7801"))!!
        assertEquals("f4e550de35c7ac3a2480d464633b42f82b18a25ca44c4b34a983b586fb52519e8b96fb0a9b83bc86db39e1bae9a8cd6985e643305e485d54ca97247814b94b6b", hex(key))
    }
}
