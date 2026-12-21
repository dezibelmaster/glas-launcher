package de.glas.smart

import android.app.Activity
import android.content.Context
import android.text.InputType
import android.view.View
import android.widget.EditText
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/*
 * Local HD stream of LSC (Tuya) doorbells, reached over the VPN into the home network they hang in.
 *
 * These doorbells have an ONVIF/RTSP server (rtsp://…:8554/Streaming/Channels/101 is the main stream) that is
 * switched on by hidden datapoint 255. The Tuya cloud doesn't offer that datapoint, so it is set over Tuya's local
 * protocol 3.3 with the device's local key (as the Home Assistant integration "ha_tuya_doorbell" does).
 */

/** Minimal Tuya local protocol 3.3: set and read datapoints over TCP 6668, AES-128-ECB with the local key. */
object TuyaLocal {
    private const val CONTROL = 7
    private const val DP_QUERY = 10

    private fun aes(key: String, mode: Int, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/ECB/PKCS5Padding")
        c.init(mode, SecretKeySpec(key.toByteArray(Charsets.ISO_8859_1), "AES"))
        return c.doFinal(data)
    }

    private fun frame(seq: Int, cmd: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        fun int(v: Int) = out.write(byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte()))
        int(0x000055AA)
        int(seq)
        int(cmd)
        int(payload.size + 8)
        out.write(payload)
        val crc = CRC32().apply { update(out.toByteArray()) }.value.toInt()
        int(crc)
        int(0x0000AA55)
        return out.toByteArray()
    }

    /** Reads one frame: (command, payload). */
    private fun read(input: InputStream): Pair<Int, ByteArray> {
        val d = DataInputStream(input)
        // Find the prefix 00 00 55 AA
        var window = 0
        while (window != 0x000055AA) window = (window shl 8) or d.readUnsignedByte()
        d.readInt() // sequence number
        val cmd = d.readInt()
        val len = d.readInt()
        if (len < 8 || len > 65536) throw java.io.IOException("Ungültige Antwort")
        val body = ByteArray(len).also { d.readFully(it) }
        return cmd to body.copyOfRange(0, len - 8) // without CRC and suffix
    }

    /** Decrypts a reply, which may start with a return code and/or the "3.3" header. */
    private fun decode(key: String, payload: ByteArray): JSONObject? {
        var p = payload
        if (p.size >= 4 && p.size % 16 == 4) p = p.copyOfRange(4, p.size)
        if (p.size >= 15 && String(p, 0, 3, Charsets.ISO_8859_1) == "3.3") p = p.copyOfRange(15, p.size)
        if (p.isEmpty()) return null
        val text = runCatching { String(aes(key, Cipher.DECRYPT_MODE, p), Charsets.UTF_8) }.getOrNull()
            ?: String(p, Charsets.UTF_8)
        return runCatching { JSONObject(text.substring(text.indexOf('{'))) }.getOrNull()
    }

    private fun connect(host: String): Socket = Socket().apply {
        connect(InetSocketAddress(host, 6668), 4000)
        soTimeout = 4000
    }

    /** Reads all datapoints the device reports. */
    fun query(host: String, id: String, key: String): Map<String, Any?> {
        connect(host).use { s ->
            val t = (System.currentTimeMillis() / 1000).toString()
            val json = JSONObject().put("gwId", id).put("devId", id).put("uid", id).put("t", t).toString()
            s.getOutputStream().write(frame(1, DP_QUERY, aes(key, Cipher.ENCRYPT_MODE, json.toByteArray())))
            repeat(4) {
                val (_, payload) = read(s.getInputStream())
                val dps = decode(key, payload)?.optJSONObject("dps") ?: return@repeat
                return dps.keys().asSequence().associateWith { dps.opt(it) }
            }
        }
        throw java.io.IOException("Keine Antwort der Klingel")
    }

    /** Sets datapoints, e.g. "255" to true. Returns what the device reported back, if anything. */
    fun set(host: String, id: String, key: String, dps: Map<String, Any>): Map<String, Any?> {
        connect(host).use { s ->
            val t = (System.currentTimeMillis() / 1000).toString()
            val json = JSONObject().put("devId", id).put("uid", id).put("t", t).put("dps", JSONObject(dps)).toString()
            val enc = aes(key, Cipher.ENCRYPT_MODE, json.toByteArray())
            val payload = "3.3".toByteArray() + ByteArray(12) + enc
            s.getOutputStream().write(frame(2, CONTROL, payload))
            val seen = HashMap<String, Any?>()
            runCatching {
                repeat(4) {
                    val (_, p) = read(s.getInputStream())
                    decode(key, p)?.optJSONObject("dps")?.let { d -> d.keys().forEach { k -> seen[k] = d.opt(k) } }
                }
            }
            return seen
        }
    }
}

/** Asks an RTSP server for the stream description, to find which address and login work. */
object RtspProbe {
    class Result(val status: Int, val hasVideo: Boolean)

    fun describe(host: String, port: Int, path: String, user: String?, pass: String?): Result {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), 3000)
            s.soTimeout = 4000
            val url = "rtsp://$host:$port$path"
            val input = s.getInputStream()
            val out = s.getOutputStream()
            var cseq = 0
            fun req(auth: String?): Pair<Int, Map<String, String>> {
                val msg = "DESCRIBE $url RTSP/1.0\r\nCSeq: ${++cseq}\r\nAccept: application/sdp\r\n" +
                    (auth?.let { "Authorization: $it\r\n" } ?: "") + "\r\n"
                out.write(msg.toByteArray(Charsets.ISO_8859_1))
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) {
                    val b = input.read()
                    if (b < 0) throw java.io.EOFException()
                    head.append(b.toChar())
                }
                val lines = head.split("\r\n")
                val status = lines.first().split(" ").getOrNull(1)?.toIntOrNull() ?: 0
                val headers = lines.drop(1).filter { ':' in it }
                    .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                val body = ByteArray(len).also { DataInputStream(input).readFully(it) }
                return status to (headers + ("__body" to String(body, Charsets.ISO_8859_1)))
            }
            var (status, h) = req(null)
            if (status == 401 && user != null) {
                val challenge = h["www-authenticate"] ?: ""
                val auth = if (challenge.startsWith("Basic", true)) {
                    "Basic " + android.util.Base64.encodeToString("$user:${pass ?: ""}".toByteArray(), android.util.Base64.NO_WRAP)
                } else {
                    val realm = Regex("realm=\"([^\"]*)\"").find(challenge)?.groupValues?.get(1) ?: ""
                    val nonce = Regex("nonce=\"([^\"]*)\"").find(challenge)?.groupValues?.get(1) ?: ""
                    fun md5(x: String) = MessageDigest.getInstance("MD5").digest(x.toByteArray()).joinToString("") { "%02x".format(it) }
                    val r = md5("${md5("$user:$realm:${pass ?: ""}")}:$nonce:${md5("DESCRIBE:$url")}")
                    "Digest username=\"$user\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$url\", response=\"$r\""
                }
                val again = req(auth)
                status = again.first
                h = again.second
            }
            return Result(status, (h["__body"] ?: "").contains("m=video"))
        }
    }
}

/** Settings and the test for the local stream, kept per camera. */
object LocalStream {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("glas_local", Context.MODE_PRIVATE)
    fun host(ctx: Context, id: String) = prefs(ctx).getString("host_$id", "") ?: ""
    fun url(ctx: Context, id: String) = prefs(ctx).getString("url_$id", "") ?: ""
    private fun save(ctx: Context, id: String, host: String, url: String) =
        prefs(ctx).edit().putString("host_$id", host).putString("url_$id", url).apply()

    /** Quick check whether the camera answers, i.e. whether the VPN (or home WLAN) is up. */
    fun reachable(host: String, port: Int, timeoutMs: Int = 1500) = runCatching {
        Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
    }.isSuccess

    private val logins = listOf<Pair<String?, String?>>(null to null, "admin" to "", "admin" to "admin", "admin" to "123456",
        "admin" to "888888", "admin" to "12345")
    private val ports = listOf(8554, 554)
    private val paths = listOf("/Streaming/Channels/101", "/main", "/live/main", "/")

    /**
     * Blocking: finds the doorbell in the network [prefix].1–254 – every device with Tuya's local port 6668 open
     * is asked for its datapoints with this doorbell's key, and only the doorbell itself can answer that.
     */
    fun find(ctx: Context, d: Device, prefix: String, progress: (String) -> Unit): String? {
        val key = Store(ctx).api().localKey(d.id)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(32)
        try {
            val open = (1..254).map { n ->
                pool.submit<String?> { "$prefix.$n".takeIf { reachable(it, 6668, 1200) } }
            }.mapNotNull { it.get() }
            progress("${open.size} Tuya-Geräte gefunden, prüfe …")
            return open.firstOrNull { host -> runCatching { TuyaLocal.query(host, d.id, key).isNotEmpty() }.getOrDefault(false) }
        } finally {
            pool.shutdownNow()
        }
    }

    /** Blocking: switches ONVIF on and looks for a working stream address. Returns a German report. */
    fun test(ctx: Context, d: Device, host: String): String {
        val log = ArrayList<String>()
        if (!reachable(host, 6668, 3000)) {
            return "Die Klingel unter $host antwortet nicht (Port 6668). Ist das VPN verbunden und die IP richtig?"
        }
        log += "Klingel erreichbar ✓"
        val key = runCatching { Store(ctx).api().localKey(d.id) }.getOrElse { return "Local Key nicht erhalten: ${Tuya.explain(it)}" }
        runCatching {
            val before = TuyaLocal.query(host, d.id, key)
            log += "Lokales Protokoll ✓ (${before.size} Datenpunkte, ONVIF ${if (before["255"] == true) "an" else "aus"})"
            if (before["255"] != true) {
                TuyaLocal.set(host, d.id, key, mapOf("255" to true))
                Thread.sleep(4000)
                log += "ONVIF eingeschaltet"
            }
        }.onFailure { log += "Lokales Protokoll: ${it.message ?: it.javaClass.simpleName}" }

        for (port in ports) {
            if (!reachable(host, port, 2000)) {
                log += "RTSP-Port $port: geschlossen"
                continue
            }
            log += "RTSP-Port $port: offen"
            for (path in paths) for ((user, pass) in logins) {
                val r = runCatching { RtspProbe.describe(host, port, path, user, pass) }.getOrNull() ?: continue
                if (r.status == 200 && r.hasVideo) {
                    val login = if (user != null) "${user}:${pass}@" else ""
                    val url = "rtsp://$login$host:$port$path"
                    save(ctx, d.id, host, url)
                    log += "Stream gefunden: $path (${if (user == null) "ohne Passwort" else "Benutzer $user"}) ✓"
                    return log.joinToString("\n") + "\n\nAb jetzt zeigt Glas Smart das lokale HD-Bild, sobald das VPN an ist."
                }
                if (r.status == 404) break // path doesn't exist: no need to try other logins
            }
            log += "Port $port: keine passende Adresse/Anmeldung gefunden"
        }
        save(ctx, d.id, host, "")
        return log.joinToString("\n")
    }

    fun view(act: Activity, d: Device): View {
        val box = act.vertical()
        box.addView(act.text(14f, MUTED).apply {
            text = "Über das VPN zu deinem Vater kann Glas Smart das HD-Bild direkt von der Klingel holen. " +
                "„Automatisch suchen“ findet ihre IP-Adresse im Heimnetz, oder du trägst sie selbst ein."
            setLineSpacing(0f, 1.15f)
        }, matchWrap().margins(b = act.dp(8)))
        val ip = EditText(act).apply {
            hint = "z. B. 192.168.2.45"
            setText(host(act, d.id))
            setTextColor(TEXT)
            setHintTextColor(0x66F3F6FA)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = act.glass(14f, 0x14FFFFFF, 0x2EFFFFFF)
            setPadding(act.dp(14), act.dp(12), act.dp(14), act.dp(12))
        }
        box.addView(ip, matchWrap().margins(b = act.dp(8)))
        val report = act.text(13f, MUTED).apply {
            val u = url(act, d.id)
            text = if (u.isNotEmpty()) "Eingerichtet ✓ – lokales Bild wird genutzt, wenn das VPN an ist." else ""
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            setLineSpacing(0f, 1.2f)
            setTextIsSelectable(true)
        }
        val test = act.pill("Speichern und testen", AMBER) {}
        test.setOnClickListener {
            val host = ip.text.toString().trim()
            if (host.isEmpty()) return@setOnClickListener act.toast("Bitte die IP-Adresse der Klingel eintragen.")
            report.text = "Teste … (bis zu einer Minute)"
            report.visibility = View.VISIBLE
            test.isEnabled = false
            async({ test(act, d, host) }) { r ->
                test.isEnabled = true
                report.text = r.getOrElse { it.message ?: it.javaClass.simpleName }
            }
        }
        val search = act.pill("Automatisch suchen", null) {}
        search.setOnClickListener {
            // The network part of the entered address, or the Speedport's usual 192.168.2
            val typed = ip.text.toString().trim()
            val prefix = Regex("^(\\d+\\.\\d+\\.\\d+)\\.").find(typed)?.groupValues?.get(1) ?: "192.168.2"
            report.text = "Suche die Klingel in $prefix.x … (etwa 10 Sekunden)"
            report.visibility = View.VISIBLE
            search.isEnabled = false
            test.isEnabled = false
            async({ find(act, d, prefix) { msg -> act.runOnUiThread { report.text = msg } } }) { r ->
                search.isEnabled = true
                test.isEnabled = true
                r.onSuccess { host ->
                    if (host == null) report.text = "Keine Klingel in $prefix.x gefunden. Ist das VPN verbunden?"
                    else {
                        ip.setText(host)
                        report.text = "Klingel gefunden: $host ✓ – jetzt „Speichern und testen“ tippen."
                    }
                }
                r.onFailure { report.text = Tuya.explain(it) }
            }
        }
        val buttons = act.horizontal()
        buttons.addView(search, wrap().margins(r = act.dp(8)))
        buttons.addView(test, wrap())
        box.addView(buttons, matchWrap())
        box.addView(report, matchWrap().margins(t = act.dp(10)))
        return box
    }
}
