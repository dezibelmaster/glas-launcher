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

/**
 * Minimal Tuya local protocol (as in tinytuya) to read and set datapoints over TCP 6668:
 * 3.3 – AES-128-ECB with the local key, CRC32; 3.4 – session key negotiated first, HMAC-SHA256.
 * Devices with a 22-character id ("device22", like LSC doorbells) answer the normal status query only with
 * "data unvalid" – still encrypted with their key, which is enough to recognise them.
 */
object TuyaLocal {
    private const val NEG_START = 3
    private const val NEG_RESP = 4
    private const val NEG_FINISH = 5
    private const val CONTROL = 7
    private const val DP_QUERY = 10
    private const val CONTROL_NEW = 13

    class Session(val socket: Socket, val version: String, val key: ByteArray, var seq: Int = 1) {
        /** What the device answered, in plain text, for the test report. */
        val log = ArrayList<String>()
    }

    private fun aes(key: ByteArray, mode: Int, data: ByteArray, pad: Boolean = true): ByteArray {
        val c = Cipher.getInstance(if (pad) "AES/ECB/PKCS5Padding" else "AES/ECB/NoPadding")
        c.init(mode, SecretKeySpec(key, "AES"))
        return c.doFinal(data)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val m = javax.crypto.Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return m.doFinal(data)
    }

    private fun int(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())

    /** 55AA frame; with [hmacKey] (3.4) a 32-byte HMAC instead of the CRC32. */
    private fun frame(seq: Int, cmd: Int, payload: ByteArray, hmacKey: ByteArray? = null): ByteArray {
        val endLen = if (hmacKey != null) 36 else 8
        val head = int(0x000055AA) + int(seq) + int(cmd) + int(payload.size + endLen) + payload
        val check = if (hmacKey != null) hmac(hmacKey, head) else int(CRC32().apply { update(head) }.value.toInt())
        return head + check + int(0x0000AA55)
    }

    /** Reads one frame: (command, payload without return code, check and suffix). */
    private fun read(input: InputStream, hmacLen: Int): Pair<Int, ByteArray> {
        val d = DataInputStream(input)
        var window = 0
        while (window != 0x000055AA) window = (window shl 8) or d.readUnsignedByte()
        d.readInt() // sequence number
        val cmd = d.readInt()
        val len = d.readInt()
        if (len < 8 || len > 65536) throw java.io.IOException("ungültige Antwort")
        val body = ByteArray(len).also { d.readFully(it) }
        var p = body.copyOfRange(0, len - (if (hmacLen > 0) 36 else 8))
        // Replies start with a 4-byte return code
        if (p.size >= 4 && p.size % 16 == 4) p = p.copyOfRange(4, p.size)
        return cmd to p
    }

    private fun connect(host: String): Socket = Socket().apply {
        connect(InetSocketAddress(host, 6668), 4000)
        soTimeout = 4000
    }

    /** Decrypts a 3.3 reply (optional "3.3" header + AES); null if the key doesn't fit. */
    private fun decode33(key: ByteArray, payload: ByteArray): String? {
        var p = payload
        if (p.size >= 15 && String(p, 0, 3, Charsets.ISO_8859_1).startsWith("3.")) p = p.copyOfRange(15, p.size)
        if (p.isEmpty() || p.size % 16 != 0) return null
        return runCatching { String(aes(key, Cipher.DECRYPT_MODE, p), Charsets.UTF_8) }.getOrNull()
    }

    /** Decrypts a 3.4 reply (AES over header and data). */
    private fun decode34(key: ByteArray, payload: ByteArray): String? {
        if (payload.isEmpty() || payload.size % 16 != 0) return null
        var p = runCatching { aes(key, Cipher.DECRYPT_MODE, payload) }.getOrNull() ?: return null
        if (p.size >= 15 && String(p, 0, 3, Charsets.ISO_8859_1).startsWith("3.")) p = p.copyOfRange(15, p.size)
        return String(p, Charsets.UTF_8)
    }

    /** Opens a session: tries 3.3 (status query), then 3.4 (session key). Throws with a readable reason. */
    fun open(host: String, id: String, localKey: String): Session {
        val key = localKey.toByteArray(Charsets.ISO_8859_1)
        val reasons = ArrayList<String>()
        // 3.3: any reply that decrypts with this key proves it's the right device
        runCatching {
            val s = connect(host)
            val t = (System.currentTimeMillis() / 1000).toString()
            val json = JSONObject().put("gwId", id).put("devId", id).put("uid", id).put("t", t).toString()
            s.getOutputStream().write(frame(1, DP_QUERY, aes(key, Cipher.ENCRYPT_MODE, json.toByteArray())))
            val (_, p) = read(s.getInputStream(), 0)
            val text = decode33(key, p)
            if (text != null) return Session(s, "3.3", key, 2).apply { log += "Abfrage → ${text.take(120)}" }
            s.close()
            reasons += "3.3: Antwort passt nicht zum Schlüssel"
        }.onFailure { reasons += "3.3: ${it.message ?: it.javaClass.simpleName}" }
        // 3.4: negotiate a session key
        runCatching {
            val s = connect(host)
            val nonce = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            s.getOutputStream().write(frame(1, NEG_START, aes(key, Cipher.ENCRYPT_MODE, nonce), key))
            val (cmd, p) = read(s.getInputStream(), 32)
            if (cmd != NEG_RESP) throw java.io.IOException("unerwartete Antwort $cmd")
            val plain = aes(key, Cipher.DECRYPT_MODE, p)
            if (plain.size < 48 || !hmac(key, nonce).contentEquals(plain.copyOfRange(16, 48))) throw java.io.IOException("Schlüssel passt nicht")
            val remote = plain.copyOfRange(0, 16)
            s.getOutputStream().write(frame(2, NEG_FINISH, aes(key, Cipher.ENCRYPT_MODE, hmac(key, remote)), key))
            val xor = ByteArray(16) { (nonce[it].toInt() xor remote[it].toInt()).toByte() }
            val session = aes(key, Cipher.ENCRYPT_MODE, xor, pad = false)
            return Session(s, "3.4", session, 3)
        }.onFailure { reasons += "3.4: ${it.message ?: it.javaClass.simpleName}" }
        throw java.io.IOException(reasons.joinToString("; "))
    }

    /**
     * Reads the given datapoints. 22-character-id devices only answer when asked for named datapoints
     * (CONTROL_NEW with null values, as tinytuya does for "device22"); 3.4 devices answer DP_QUERY_NEW.
     */
    fun read(session: Session, id: String, dpIds: List<Int>): Map<String, Any?> {
        val s = session.socket
        val t = System.currentTimeMillis() / 1000
        val out = s.getOutputStream()
        if (session.version == "3.4") {
            out.write(frame(session.seq++, 16, aes(session.key, Cipher.ENCRYPT_MODE, "{}".toByteArray()), session.key))
        } else {
            val dps = JSONObject()
            for (dp in dpIds) dps.put(dp.toString(), JSONObject.NULL)
            val json = JSONObject().put("devId", id).put("uid", id).put("t", t.toString()).put("dps", dps).toString()
            val payload = "3.3".toByteArray() + ByteArray(12) + aes(session.key, Cipher.ENCRYPT_MODE, json.toByteArray())
            out.write(frame(session.seq++, CONTROL_NEW, payload))
        }
        return collect(session, 3)
    }

    /** Reads replies: the device first acks (empty), then pushes STATUS (command 8) with the datapoints. */
    private fun collect(session: Session, frames: Int): Map<String, Any?> {
        val seen = HashMap<String, Any?>()
        val old = session.socket.soTimeout
        session.socket.soTimeout = 6000
        try {
            repeat(frames) {
                val (cmd, p) = read(session.socket.getInputStream(), if (session.version == "3.4") 32 else 0)
                val text = (if (session.version == "3.4") decode34(session.key, p) else decode33(session.key, p))
                session.log += "Befehl $cmd → " + when {
                    p.isEmpty() -> "(leer, Quittung)"
                    text == null -> "${p.size} Byte, nicht lesbar"
                    else -> text.take(120)
                }
                if (text != null) {
                    val o = runCatching { JSONObject(text.substring(text.indexOf('{'))) }.getOrNull()
                    val d = o?.optJSONObject("dps") ?: o?.optJSONObject("data")?.optJSONObject("dps")
                    d?.keys()?.forEach { k -> seen[k] = d.opt(k) }
                    if (cmd == 8 && d != null) return seen
                }
            }
        } catch (e: java.net.SocketTimeoutException) {
            session.log += "… keine weitere Antwort (6 s)"
        } catch (e: java.io.EOFException) {
            session.log += "… Klingel hat die Verbindung beendet"
        } catch (e: Exception) {
            session.log += "… ${e.message ?: e.javaClass.simpleName}"
        } finally {
            runCatching { session.socket.soTimeout = old }
        }
        return seen
    }

    /** Sets datapoints, e.g. "255" to true. Returns the datapoints the device reported back. */
    fun set(session: Session, id: String, dps: Map<String, Any>): Map<String, Any?> {
        val s = session.socket
        val t = System.currentTimeMillis() / 1000
        val out = s.getOutputStream()
        if (session.version == "3.4") {
            val json = JSONObject().put("protocol", 5).put("t", t).put("data", JSONObject().put("dps", JSONObject(dps))).toString()
            val payload = aes(session.key, Cipher.ENCRYPT_MODE, "3.4".toByteArray() + ByteArray(12) + json.toByteArray())
            out.write(frame(session.seq++, CONTROL_NEW, payload, session.key))
        } else {
            val json = JSONObject().put("devId", id).put("uid", id).put("t", t.toString()).put("dps", JSONObject(dps)).toString()
            val payload = "3.3".toByteArray() + ByteArray(12) + aes(session.key, Cipher.ENCRYPT_MODE, json.toByteArray())
            // 22-character ids (device22) only obey CONTROL_NEW
            out.write(frame(session.seq++, if (id.length == 22) CONTROL_NEW else CONTROL, payload))
        }
        return collect(session, 3)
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
    /** LSC doorbells tested: no RTSP/ONVIF even with datapoint 255, so the section is hidden for Tuya cameras. */
    const val SHOW_FOR_TUYA = false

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
    /** What the devices found in the last search answered, to show why none was the doorbell. */
    var lastSearchReport = ""

    fun find(ctx: Context, d: Device, prefix: String, progress: (String) -> Unit): String? {
        val key = Store(ctx).api().localKey(d.id)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(32)
        try {
            val open = (1..254).map { n ->
                pool.submit<String?> { "$prefix.$n".takeIf { reachable(it, 6668, 1200) } }
            }.mapNotNull { it.get() }
            progress("${open.size} Tuya-Gerät(e) gefunden: ${open.joinToString()}, prüfe …")
            val reasons = ArrayList<String>()
            for (host in open) {
                val ok = runCatching { TuyaLocal.open(host, d.id, key).socket.close() }
                if (ok.isSuccess) return host
                reasons += "$host – ${ok.exceptionOrNull()?.message}"
            }
            lastSearchReport = reasons.joinToString("\n")
            return null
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
        // Tuya's own list of the doorbell's datapoints: is there an ONVIF switch at all?
        val api = Store(ctx).api()
        val model = runCatching { api.datapoints(d.id) }
            .onFailure { log += "Datenmodell: ${Tuya.explain(it)}" }.getOrDefault(emptyMap())
        if (model.isNotEmpty()) {
            log += "Datenmodell: " + model.entries.joinToString(", ") { "${it.key} ${it.value}" }
            val onvif = model.entries.firstOrNull { it.value.contains("onvif", true) }
            log += when {
                onvif != null -> "ONVIF-Schalter laut Tuya: ${onvif.key} (${onvif.value})"
                255 in model -> "Datenpunkt 255: ${model[255]}"
                else -> "Kein ONVIF-Datenpunkt im Datenmodell (255 fehlt)"
            }
        }
        val onvifDp = model.entries.firstOrNull { it.value.contains("onvif", true) }?.key?.toString() ?: "255"

        // Cross-check: does switching over the local connection work at all? Flip the status LED and look in the cloud
        val ledDp = model.entries.firstOrNull { it.value == "basic_indicator" }?.key?.toString()
        if (ledDp != null) runCatching {
            val before = api.status(d.id)["basic_indicator"] as? Boolean ?: return@runCatching
            TuyaLocal.open(host, d.id, key).socket.use { } // make sure a fresh connection is possible
            val s1 = TuyaLocal.open(host, d.id, key)
            s1.socket.use { TuyaLocal.set(s1, d.id, mapOf(ledDp to !before)) }
            Thread.sleep(3000)
            val after = api.status(d.id)["basic_indicator"] as? Boolean
            log += if (after == !before) "Gegenprobe Statusleuchte: lokales Schalten wirkt ✓" else "Gegenprobe Statusleuchte: lokales Schalten wirkt nicht"
            val s2 = TuyaLocal.open(host, d.id, key)
            s2.socket.use { TuyaLocal.set(s2, d.id, mapOf(ledDp to before)) }
        }.onFailure { log += "Gegenprobe: ${it.message ?: it.javaClass.simpleName}" }

        runCatching {
            val session = TuyaLocal.open(host, d.id, key)
            session.socket.use {
                log += "Lokales Protokoll ${session.version} ✓"
                // Which datapoints this firmware has (in batches, the device answers only for those it knows)
                val dps = LinkedHashMap<String, Any?>()
                val known = (101..115).toList() + listOf(134, 135, 139, 150, 151, 154, 155, 160, 185, 255)
                dps.putAll(TuyaLocal.read(session, d.id, known))
                if (dps.isNotEmpty()) log += "Datenpunkte: " + dps.entries.sortedBy { it.key.toIntOrNull() ?: 0 }
                    .joinToString(", ") { "${it.key}=${it.value.toString().take(12)}" }
                if (dps.isEmpty()) log += "Datenpunkte: keine gemeldet"
                if (dps[onvifDp] == true) log += "ONVIF ($onvifDp) ist bereits an"
                else {
                    val back = TuyaLocal.set(session, d.id, mapOf(onvifDp to true))
                    val confirmed = back[onvifDp] ?: TuyaLocal.read(session, d.id, listOf(onvifDp.toInt()))[onvifDp]
                    log += "ONVIF ($onvifDp) eingeschaltet" + when (confirmed) {
                        true -> " – bestätigt"
                        null -> " – keine Bestätigung"
                        else -> " – Klingel meldet $confirmed"
                    }
                }
                // Raw answers, to see why nothing is confirmed
                if (session.log.isNotEmpty()) log += "Antworten der Klingel:\n" + session.log.take(12).joinToString("\n") { "  $it" }
            }
        }.onFailure { log += "Lokales Protokoll: ${it.message ?: it.javaClass.simpleName}" }

        // Second attempt on a fresh connection: right after other sessions the doorbell sometimes ignores commands
        runCatching {
            Thread.sleep(3000)
            val again = TuyaLocal.open(host, d.id, key)
            again.socket.use { TuyaLocal.set(again, d.id, mapOf(onvifDp to true)) }
            log += "ONVIF ($onvifDp) ein zweites Mal gesendet" + if (again.log.any { "Quittung" in it }) " – quittiert" else " – ohne Quittung"
        }

        // The ONVIF service takes a while to come up after switching it on
        val deadline = System.currentTimeMillis() + 40_000
        while (System.currentTimeMillis() < deadline && ports.none { reachable(host, it, 1500) }) Thread.sleep(2000)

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
        // Which ports does the doorbell offer at all? (other Tuya cameras use e.g. 8899, 10554 or 8000 for video)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(16)
        val candidates = listOf(80, 443, 554, 1935, 5000, 6667, 6668, 6669, 7070, 8000, 8080, 8081, 8443, 8554, 8888, 8899, 9000, 10554, 34567)
        val openPorts = candidates.map { p -> pool.submit<Int?> { p.takeIf { reachable(host, p, 1500) } } }.mapNotNull { it.get() }
        pool.shutdownNow()
        log += "Offene Ports der Klingel: " + (openPorts.joinToString().ifEmpty { "keine" })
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
            report.text = "Teste … (bis zu zwei Minuten)"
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
                    if (host == null) report.text = "Keine Klingel in $prefix.x gefunden. Ist das VPN verbunden?" +
                        if (lastSearchReport.isNotEmpty()) "\n\nGeprüft:\n$lastSearchReport" else ""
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
