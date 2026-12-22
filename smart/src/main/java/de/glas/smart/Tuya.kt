package de.glas.smart

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class TuyaException(val code: Int, message: String) : Exception(message)

/**
 * Small client for the Tuya cloud (the platform behind Smart Life), using the user's own
 * cloud project from iot.tuya.com. Every call is blocking: run it off the main thread.
 */
class Tuya(private val clientId: String, private val secret: String, private val host: String) {

    data class Region(val key: String, val label: String, val host: String)

    companion object {
        val regions = listOf(
            Region("eu", "Mitteleuropa (Deutschland, Österreich, Schweiz)", "https://openapi.tuyaeu.com"),
            Region("weu", "Westeuropa", "https://openapi-weaz.tuyaeu.com"),
            Region("us", "USA West", "https://openapi.tuyaus.com"),
            Region("eus", "USA Ost", "https://openapi-ueaz.tuyaus.com"),
            Region("cn", "China", "https://openapi.tuyacn.com"),
            Region("in", "Indien", "https://openapi.tuyain.com"),
        )

        fun region(key: String) = regions.firstOrNull { it.key == key } ?: regions[0]

        // Shared by all screens; a token is valid for about two hours
        private var token: String? = null
        private var tokenUntil = 0L
        private var tokenFor = ""

        // Homes of the linked accounts, including shared ones, for devices the account doesn't own
        private var homesCache: List<Home> = emptyList()
        private var homesAt = 0L
        private var homesFor = ""
        private val refusedHomes = HashSet<String>()

        @Synchronized
        fun forgetToken() {
            token = null
            tokenUntil = 0
        }

        /** German explanation for the error codes people run into while setting up. */
        fun explain(e: Throwable): String = when {
            e is TuyaException && e.code == 1004 -> "Anmeldung abgelehnt (Signatur ungültig). Bitte Access Secret prüfen."
            e is TuyaException && e.code == 1005 -> "Access ID unbekannt. Bitte Access ID prüfen."
            e is TuyaException && e.code == 1013 -> "Die Uhrzeit des Handys weicht zu stark ab. Bitte automatische Uhrzeit einschalten."
            e is TuyaException && e.code == 1106 ->
                "Keine Berechtigung. Meist passt das Rechenzentrum nicht oder das Smart-Life-Konto ist nicht mit dem Projekt verknüpft."
            e is TuyaException && e.code == 28841002 ->
                "Der kostenlose Cloud-Dienst ist abgelaufen. Auf iot.tuya.com unter Cloud → Cloud Project → Cloud Services → IoT Core verlängern."
            e is TuyaException && e.code == 28841105 ->
                "Dieser Dienst ist im Cloud-Projekt nicht freigeschaltet (Cloud → Projekt → Service API)."
            e is TuyaException && e.code == 28841101 ->
                "Dieser Dienst ist im Tuya-Projekt nicht abonniert (Cloud services)."
            e is TuyaException && e.code == 2008 -> "Das Gerät unterstützt diesen Befehl nicht."
            e is TuyaException && e.code == 2017 -> "Gerät ist offline."
            e is TuyaException -> "${e.message} (Code ${e.code})"
            e is java.net.UnknownHostException -> "Keine Internetverbindung."
            e is java.net.SocketTimeoutException -> "Zeitüberschreitung. Bitte erneut versuchen."
            else -> e.message ?: e.javaClass.simpleName
        }
    }

    // ---- Devices -------------------------------------------------------------------------

    /** All devices of the Smart Life accounts linked to the cloud project, with their current status. */
    fun devices(): List<Device> {
        val out = ArrayList<Device>()
        var lastRow = ""
        do {
            val q = linkedMapOf("size" to "100")
            if (lastRow.isNotEmpty()) q["last_row_key"] = lastRow
            val r = call("GET", "/v1.0/iot-01/associated-users/devices", q) as JSONObject
            val list = r.optJSONArray("devices") ?: JSONArray()
            for (i in 0 until list.length()) out.add(Device.from(list.getJSONObject(i)))
            lastRow = r.optString("last_row_key", "")
        } while (r.optBoolean("has_more", false) && lastRow.isNotEmpty() && out.size < 2000)
        addMemberHomeDevices(out)
        return out
    }

    /**
     * Devices in homes where the linked account is only a member (shared with it in Smart Life).
     * The call above lists only the account's own devices, so ask each home for its devices too.
     * Homes that refuse are skipped until the app restarts, to spare the API quota.
     */
    private fun addMemberHomeDevices(out: MutableList<Device>) {
        val now = System.currentTimeMillis()
        if (now - homesAt > 6 * 3600_000L || homesFor != host + clientId) {
            val uids = out.map { it.uid }.filter { it.isNotEmpty() }.distinct()
            homesCache = uids.flatMap { uid -> runCatching { homes(uid) }.getOrDefault(emptyList()) }.distinctBy { it.id }
            homesAt = now
            homesFor = host + clientId
        }
        val known = out.map { it.id }.toHashSet()
        for (home in homesCache) {
            if (home.id in refusedHomes) continue
            val arr = try {
                call("GET", "/v1.0/homes/${home.id}/devices") as? JSONArray ?: continue
            } catch (e: TuyaException) {
                if (e.code == 1106 || e.code == 28841105) refusedHomes += home.id
                continue
            } catch (e: Exception) {
                continue
            }
            for (i in 0 until arr.length()) {
                val d = Device.from(arr.getJSONObject(i))
                d.homeName = home.name
                if (d.id.isNotEmpty() && known.add(d.id)) out.add(d)
            }
        }
    }

    fun status(id: String): Map<String, Any?> {
        val arr = call("GET", "/v1.0/devices/$id/status") as JSONArray
        return Device.statusMap(arr)
    }

    fun specs(id: String): Spec = Spec.from(call("GET", "/v1.0/devices/$id/specifications") as JSONObject)

    /** Sends one or more data points at once, e.g. work_mode together with colour_data_v2. */
    fun send(id: String, commands: List<Pair<String, Any>>) {
        val arr = JSONArray()
        for ((code, value) in commands) arr.put(JSONObject().put("code", code).put("value", value))
        call("POST", "/v1.0/devices/$id/commands", body = JSONObject().put("commands", arr).toString())
    }

    /** Short-lived HLS address of a camera's live picture (cloud service "IoT Video Live Stream"). */
    /** Datapoint numbers by code from the thing model (e.g. 101 -> "basic_indicator"), including ones the
     *  specification leaves out. */
    fun datapoints(id: String): Map<Int, String> {
        val r = call("GET", "/v2.0/cloud/thing/$id/model") as JSONObject
        val model = JSONObject(r.optString("model", "{}").ifBlank { "{}" })
        val out = sortedMapOf<Int, String>()
        val services = model.optJSONArray("services") ?: JSONArray()
        for (i in 0 until services.length()) {
            val props = services.optJSONObject(i)?.optJSONArray("properties") ?: continue
            for (j in 0 until props.length()) {
                val p = props.optJSONObject(j) ?: continue
                out[p.optInt("abilityId")] = p.optString("code")
            }
        }
        return out
    }

    /** The device's local key, for Tuya's local protocol in the home network. */
    fun localKey(id: String): String {
        val r = call("GET", "/v1.0/devices/$id") as JSONObject
        return r.optString("local_key").ifEmpty { throw TuyaException(-1, "Tuya liefert keinen Local Key") }
    }

    fun streamUrl(id: String, type: String = "hls"): String {
        val r = call("POST", "/v1.0/devices/$id/stream/actions/allocate",
            body = JSONObject().put("type", type).toString()) as JSONObject
        return r.getString("url")
    }

    /** WebRTC settings of a camera: login for the camera, ICE servers and what streams it offers. */
    fun webrtcConfig(uid: String, id: String) = call("GET", "/v1.0/users/$uid/devices/$id/webrtc-configs") as JSONObject

    /** Access to Tuya's message broker (MQTT), which carries the WebRTC handshake to the camera. */
    fun hubConfig(uid: String) = call("POST", "/v2.0/open-iot-hub/access/config", body = JSONObject()
        .put("uid", uid).put("unique_id", UUID.randomUUID().toString()).put("link_type", "mqtt").put("topics", "ipc")
        .toString()) as JSONObject

    // ---- Names ----

    /** Renames the device in the Tuya cloud, so Smart Life shows the new name too. */
    fun rename(id: String, name: String) {
        call("PUT", "/v1.0/devices/$id", body = JSONObject().put("name", name).toString())
    }

    /** Names of the single outlets/buttons of a multi-switch device, e.g. switch_1 -> "Lampe". */
    fun switchNames(id: String): Map<String, String> {
        val r = call("GET", "/v1.0/devices/$id/multiple-names")
        val arr = when (r) {
            is JSONArray -> r
            is JSONObject -> r.optJSONArray("list") ?: JSONArray()
            else -> JSONArray()
        }
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            .associate { it.optString("identifier") to it.optString("name") }
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
    }

    fun renameSwitch(id: String, code: String, name: String) {
        call("PUT", "/v1.0/devices/$id/multiple-name",
            body = JSONObject().put("identifier", code).put("name", name).toString())
    }

    // ---- Schedules: cloud timers that Tuya runs, so they fire with the phone off ("Device Timer" service) ----

    data class Timer(
        val id: String,
        val time: String,
        val loops: String,
        val date: String,
        val enabled: Boolean,
        val functions: List<Pair<String, Any?>>,
        val alias: String,
    )

    fun timers(id: String): List<Timer> {
        val r = call("GET", "/v2.0/cloud/timer/device/$id")
        val arr = when (r) {
            is JSONArray -> r
            is JSONObject -> r.optJSONArray("list") ?: r.optJSONArray("timers") ?: JSONArray()
            else -> JSONArray()
        }
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map { o ->
            val fns = o.optJSONArray("functions") ?: JSONArray()
            Timer(
                id = o.opt("timer_id")?.toString() ?: o.opt("time_id")?.toString() ?: "",
                time = o.optString("time"),
                loops = o.optString("loops", "0000000").ifBlank { "0000000" },
                date = o.optString("date"),
                enabled = when (val e = o.opt("enable")) {
                    is Boolean -> e
                    is Number -> e.toInt() != 0
                    else -> true
                },
                functions = (0 until fns.length()).mapNotNull { fns.optJSONObject(it) }
                    .map { it.optString("code") to it.opt("value") },
                alias = o.optString("alias_name"),
            )
        }.sortedBy { it.time }
    }

    /** [loops]: seven 0/1 digits, Sunday first; all zero = once, on [date] (yyyyMMdd). */
    fun addTimer(id: String, time: String, loops: String, date: String?, functions: List<Pair<String, Any>>, alias: String) {
        val fns = JSONArray()
        for ((code, value) in functions) fns.put(JSONObject().put("code", code).put("value", value))
        val body = JSONObject().put("alias_name", alias).put("time", time)
            .put("timezone_id", java.util.TimeZone.getDefault().id).put("loops", loops).put("functions", fns)
        if (date != null) body.put("date", date)
        call("POST", "/v2.0/cloud/timer/device/$id", body = body.toString())
    }

    fun setTimerEnabled(id: String, timerId: String, enabled: Boolean) {
        call("PUT", "/v2.0/cloud/timer/device/$id/state",
            body = JSONObject().put("timer_id", timerId).put("enable", enabled).toString())
    }

    fun deleteTimer(id: String, timerId: String) {
        call("DELETE", "/v2.0/cloud/timer/device/$id/batch", query = mapOf("timer_ids" to timerId))
    }

    // ---- Automations ("Smart Home Scene Linkage" service), used for the lock against the wall button ----

    data class Automation(
        val id: String,
        val name: String,
        val enabled: Boolean,
        /** Devices whose state starts the automation, with the codes watched. */
        val conditions: List<Pair<String, String>>,
        /** Devices the automation switches, with code -> value. */
        val actions: List<Pair<String, Map<String, Any?>>>,
        /** The conditions with the value they wait for: device, code, value. */
        val triggers: List<Triple<String, String, Any?>> = emptyList(),
    )

    fun automations(homeId: String): List<Automation> {
        val r = call("GET", "/v1.0/homes/$homeId/automations")
        val arr = when (r) {
            is JSONArray -> r
            is JSONObject -> r.optJSONArray("list") ?: JSONArray()
            else -> JSONArray()
        }
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map { o ->
            val conds = o.optJSONArray("conditions") ?: JSONArray()
            val acts = o.optJSONArray("actions") ?: JSONArray()
            Automation(
                id = o.optString("automation_id").ifBlank { o.optString("id") },
                name = o.optString("name"),
                enabled = o.optBoolean("enabled", o.optBoolean("enable", true)),
                conditions = (0 until conds.length()).mapNotNull { conds.optJSONObject(it) }.map {
                    it.optString("entity_id") to (it.optJSONObject("display")?.optString("code") ?: "")
                },
                actions = (0 until acts.length()).mapNotNull { acts.optJSONObject(it) }
                    .filter { it.optString("action_executor", "dpIssue") == "dpIssue" }.map { a ->
                        val p = a.optJSONObject("executor_property") ?: JSONObject()
                        a.optString("entity_id") to p.keys().asSequence().associateWith { k -> p.opt(k) }
                    },
                triggers = (0 until conds.length()).mapNotNull { conds.optJSONObject(it) }.map {
                    val disp = it.optJSONObject("display")
                    Triple(it.optString("entity_id"), disp?.optString("code") ?: "", disp?.opt("value"))
                },
            )
        }
    }

    /** "When one of [codes] is switched on, switch all of them off": stops the wall button from working. */
    fun createLock(homeId: String, deviceId: String, codes: List<String>, name: String): String =
        createAutomation(homeId, name, codes.map { Triple(deviceId, it, true) },
            listOf(deviceId to codes.associateWith { false }))

    /**
     * An automation "when any of [conditions] (device, code, value) is reported, set [actions] (device -> code -> value)".
     * Returns its id.
     */
    fun createAutomation(
        homeId: String,
        name: String,
        conditions: List<Triple<String, String, Any>>,
        actions: List<Pair<String, Map<String, Any>>>,
    ): String {
        val conds = JSONArray()
        conditions.forEachIndexed { i, (dev, code, value) ->
            conds.put(JSONObject().put("entity_type", 1).put("entity_id", dev).put("order_num", i + 1)
                .put("display", JSONObject().put("code", code).put("operator", "==").put("value", value)))
        }
        val acts = JSONArray()
        for ((dev, props) in actions) {
            val p = JSONObject()
            props.forEach { (k, v) -> p.put(k, v) }
            acts.put(JSONObject().put("action_executor", "dpIssue").put("entity_id", dev).put("executor_property", p))
        }
        val body = JSONObject()
            .put("name", name)
            .put("background", "https://images.tuyaeu.com/smart/rule/cover/bedroom.png")
            .put("match_type", 1) // any condition
            .put("conditions", conds)
            .put("actions", acts)
        val r = call("POST", "/v1.0/homes/$homeId/automations", body = body.toString())
        return when (r) {
            is JSONObject -> r.optString("automation_id").ifBlank { r.optString("id") }
            else -> r.toString()
        }
    }

    fun deleteAutomation(homeId: String, automationId: String) {
        call("DELETE", "/v1.0/homes/$homeId/automations/$automationId")
    }

    /** Ids of the devices in a home. */
    fun homeDeviceIds(homeId: String): Set<String> {
        val arr = call("GET", "/v1.0/homes/$homeId/devices") as? JSONArray ?: return emptySet()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("id") }.toSet()
    }

    fun setAutomationEnabled(homeId: String, automationId: String, enabled: Boolean) {
        call("PUT", "/v1.0/homes/$homeId/automations/$automationId/actions/${if (enabled) "enable" else "disable"}", body = "")
    }

    // ---- Homes, rooms, scenes (optional: need the Smart Home services of the project) ----

    data class Home(val id: String, val name: String)
    data class Room(val id: String, val name: String, val deviceIds: List<String>)
    data class Scene(val homeId: String, val id: String, val name: String)

    fun homes(uid: String): List<Home> {
        val arr = call("GET", "/v1.0/users/$uid/homes") as JSONArray
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Home(o.get("home_id").toString(), o.optString("name"))
        }
    }

    fun rooms(homeId: String): List<Room> {
        val r = call("GET", "/v1.0/homes/$homeId/rooms") as JSONObject
        val arr = r.optJSONArray("rooms") ?: JSONArray()
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            val roomId = o.get("room_id").toString()
            val devs = call("GET", "/v1.0/homes/$homeId/rooms/$roomId/devices") as JSONArray
            Room(roomId, o.optString("name"), (0 until devs.length()).map { i -> devs.getJSONObject(i).optString("id") })
        }
    }

    fun scenes(homeId: String): List<Scene> {
        val arr = call("GET", "/v1.1/homes/$homeId/scenes") as JSONArray
        return (0 until arr.length()).mapNotNull {
            val o = arr.getJSONObject(it)
            if (!o.optBoolean("enabled", true)) null
            else Scene(homeId, o.optString("scene_id"), o.optString("name"))
        }
    }

    fun runScene(s: Scene) {
        call("POST", "/v1.0/homes/${s.homeId}/scenes/${s.id}/trigger", body = "")
    }

    // ---- Family: members of a home, like "Home management" in Smart Life ----

    data class Member(val uid: String, val name: String, val account: String, val admin: Boolean, val owner: Boolean)

    fun members(homeId: String): List<Member> {
        val arr = call("GET", "/v1.0/homes/$homeId/members") as JSONArray
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            val account = listOf("member_account", "username", "account", "email", "mobile")
                .map { k -> o.optString(k) }.firstOrNull { v -> v.isNotBlank() } ?: ""
            Member(
                uid = o.optString("uid"),
                name = o.optString("name").ifBlank { o.optString("nick_name") }.ifBlank { account },
                account = account,
                admin = o.optBoolean("admin", false) || o.optInt("role", 0) >= 1,
                owner = o.optBoolean("owner", false) || o.optInt("role", 0) == 2,
            )
        }
    }

    /** Adds a Smart Life account (e-mail or phone number) to the home. */
    fun addMember(homeId: String, account: String, countryCode: String, name: String, admin: Boolean) {
        val member = JSONObject().put("country_code", countryCode).put("member_account", account)
            .put("admin", admin).put("name", name)
        call("POST", "/v1.0/homes/$homeId/members",
            body = JSONObject().put("app_schema", "smartlife").put("member", member).toString())
    }

    fun setAdmin(homeId: String, uid: String, admin: Boolean) {
        call("PUT", "/v1.0/homes/$homeId/members/$uid", body = JSONObject().put("admin", admin).toString())
    }

    fun removeMember(homeId: String, uid: String) {
        call("DELETE", "/v1.0/homes/$homeId/members/$uid")
    }

    // ---- Signing and transport -----------------------------------------------------------

    private fun accessToken(): String = synchronized(Tuya::class.java) {
        val key = "$host|$clientId"
        val now = System.currentTimeMillis()
        token?.let { if (tokenFor == key && now < tokenUntil) return it }
        val r = raw("GET", "/v1.0/token", mapOf("grant_type" to "1"), null, null) as JSONObject
        val t = r.getString("access_token")
        token = t
        tokenFor = key
        // Renew a minute early
        tokenUntil = now + (r.optLong("expire_time", 7200) - 60) * 1000
        t
    }

    private fun call(method: String, path: String, query: Map<String, String> = emptyMap(), body: String? = null): Any {
        return try {
            raw(method, path, query, body, accessToken())
        } catch (e: TuyaException) {
            // Token expired or revoked: fetch a new one and try once more
            if (e.code == 1010 || e.code == 1011 || e.code == 1012) {
                forgetToken()
                raw(method, path, query, body, accessToken())
            } else throw e
        }
    }

    private fun raw(method: String, path: String, query: Map<String, String>, body: String?, access: String?): Any {
        val q = query.toSortedMap().entries.joinToString("&") { "${it.key}=${it.value}" }
        val url = if (q.isEmpty()) path else "$path?$q"
        val bodyBytes = (body ?: "").toByteArray()
        val t = System.currentTimeMillis().toString()
        val nonce = UUID.randomUUID().toString()
        val stringToSign = "$method\n${sha256(bodyBytes)}\n\n$url"
        val sign = hmac(clientId + (access ?: "") + t + nonce + stringToSign)

        val con = URL(host + url).openConnection() as HttpURLConnection
        try {
            con.requestMethod = method
            con.connectTimeout = 10_000
            con.readTimeout = 15_000
            con.setRequestProperty("client_id", clientId)
            con.setRequestProperty("sign", sign)
            con.setRequestProperty("sign_method", "HMAC-SHA256")
            con.setRequestProperty("t", t)
            con.setRequestProperty("nonce", nonce)
            con.setRequestProperty("lang", "de")
            if (access != null) con.setRequestProperty("access_token", access)
            if (method == "POST" || method == "PUT") {
                con.doOutput = true
                con.setRequestProperty("Content-Type", "application/json")
                con.outputStream.use { it.write(bodyBytes) }
            }
            val stream = if (con.responseCode in 200..299) con.inputStream else con.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            val json = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw TuyaException(con.responseCode, "Unerwartete Antwort vom Server (HTTP ${con.responseCode})")
            }
            if (!json.optBoolean("success", false)) {
                throw TuyaException(json.optInt("code", -1), json.optString("msg", "Unbekannter Fehler"))
            }
            return json.opt("result") ?: JSONObject()
        } finally {
            con.disconnect()
        }
    }

    private fun sha256(b: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun hmac(msg: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return mac.doFinal(msg.toByteArray()).joinToString("") { "%02X".format(it) }
    }
}
