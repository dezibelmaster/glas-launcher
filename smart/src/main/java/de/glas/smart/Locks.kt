package de.glas.smart

import android.app.Activity
import android.view.View

/**
 * Lock against the wall button: a Tuya automation "when it is switched on, switch it off again". It runs in the
 * Tuya cloud, so it works whoever switches – the wall button, Smart Life or Glas Smart.
 *
 * Each button of a multi-gang switch gets its own automation, so "Decke" can be locked while "Wand" stays free.
 * Glas Smart creates them on first use and afterwards only enables or disables them. An automation for the whole
 * device (from version 4.4, or built by hand in Smart Life) is recognised; when one button is unlocked, it is
 * replaced by single-button locks for the others.
 */
object Locks {
    sealed class State {
        object Loading : State()
        class Failed(val message: String) : State()
        /** [single]: per-button automations; [whole]: one that switches the whole device off. */
        class Ready(val homeId: String, val single: Map<String, Tuya.Automation>, val whole: Tuya.Automation?) : State() {
            fun locked(code: String) = single[code]?.enabled == true || whole?.enabled == true
        }
    }

    /** Last known lock state per device, to show 🔒 on the tiles. */
    fun isLocked(store: Store, id: String) = store.localNames["lock|$id"] == "1"
    private fun remember(store: Store, id: String, locked: Boolean) = store.setAlias("lock|$id", if (locked) "1" else null)

    /** Which of the device's buttons this automation watches and switches off; null if it isn't a lock. */
    private fun lockedCodes(a: Tuya.Automation, d: Device): Set<String>? {
        val codes = d.switchCodes().toSet()
        val watched = a.conditions.filter { it.first == d.id && it.second in codes }.map { it.second }.toSet()
        val off = a.actions.filter { it.first == d.id }.flatMap { (_, props) ->
            if (props.isNotEmpty() && props.all { it.key in codes && it.value == false }) props.keys else emptySet()
        }.toSet()
        return if (watched.isNotEmpty() && watched == off) off else null
    }

    /** Blocking: finds the device's home and its lock automations. */
    fun find(store: Store, d: Device): State.Ready {
        val api = store.api()
        if (d.uid.isEmpty()) throw Exception("Kein Zuhause zum Gerät gefunden")
        val homes = api.homes(d.uid)
        // The home that holds the device; if Tuya won't list a home's devices, try them all
        val home = homes.firstOrNull { h -> runCatching { d.id in api.homeDeviceIds(h.id) }.getOrDefault(false) }
        val candidates = if (home != null) listOf(home) else homes
        val all = d.switchCodes().toSet()
        for (h in candidates) {
            val list = if (candidates.size == 1) api.automations(h.id) else runCatching { api.automations(h.id) }.getOrNull() ?: continue
            val single = HashMap<String, Tuya.Automation>()
            var whole: Tuya.Automation? = null
            for (a in list) {
                val codes = lockedCodes(a, d) ?: continue
                when {
                    codes == all && all.size > 1 -> if (whole == null || a.enabled) whole = a
                    codes.size == 1 -> {
                        val code = codes.first()
                        if (single[code] == null || a.enabled) single[code] = a
                    }
                    codes == all -> single[codes.first()] = a // one-button device: both views are the same
                }
            }
            if (single.isNotEmpty() || whole != null || h == candidates.last()) {
                val state = State.Ready(h.id, single, whole)
                remember(store, d.id, all.any { state.locked(it) })
                return state
            }
        }
        throw Exception("Kein Zuhause gefunden")
    }

    /** Blocking: locks or unlocks one button. */
    private fun set(store: Store, d: Device, state: State.Ready, code: String, on: Boolean) {
        val api = store.api()
        fun ensureSingle(c: String) {
            val existing = state.single[c]
            if (existing != null) {
                if (!existing.enabled) api.setAutomationEnabled(state.homeId, existing.id, true)
            } else {
                val label = if (d.switchCodes().size > 1) " – ${Names.switchLabel(store, d, c)}" else ""
                val id = api.createLock(state.homeId, d.id, listOf(c), "Glas Smart Sperre: ${d.name}$label")
                // A new automation may start disabled: make sure it is on
                runCatching { api.setAutomationEnabled(state.homeId, id, true) }
            }
        }
        if (on) {
            ensureSingle(code)
            return
        }
        // Unlocking one button of a whole-device lock: keep the others locked with their own automations
        val whole = state.whole
        if (whole != null && whole.enabled) {
            for (other in d.switchCodes()) if (other != code) ensureSingle(other)
            api.setAutomationEnabled(state.homeId, whole.id, false)
        }
        state.single[code]?.let { if (it.enabled) api.setAutomationEnabled(state.homeId, it.id, false) }
    }

    fun view(act: Activity, d: Device, state: State, reload: () -> Unit): View {
        val box = act.vertical()
        val store = Store(act)
        when (state) {
            is State.Loading -> box.addView(act.text(14f, MUTED).apply { text = "Prüfe Sperre …" })
            is State.Failed -> box.addView(act.text(14f, MUTED).apply {
                text = state.message
                setLineSpacing(0f, 1.15f)
                setOnClickListener { reload() }
            })
            is State.Ready -> {
                val codes = d.switchCodes()
                for (code in codes) {
                    val label = if (codes.size > 1) "🔒 ${Names.switchLabel(store, d, code)}" else "🔒 Gesperrt"
                    box.addView(act.switchRow(label, state.locked(code), true) { on ->
                        async({ set(store, d, state, code, on) }) { r ->
                            r.onSuccess {
                                val name = if (codes.size > 1) Names.switchLabel(store, d, code) else d.name
                                act.toast(if (on) "Gesperrt: $name geht sofort wieder aus" else "$name entsperrt")
                            }
                            r.onFailure { act.toast(explain(it)) }
                            reload()
                        }
                    })
                }
                val anyLocked = codes.any { state.locked(it) }
                box.addView(act.text(13f, MUTED).apply {
                    text = if (anyLocked) "Gesperrtes wird sofort wieder ausgeschaltet – an der Wand, in Smart Life oder hier. " +
                        "Zum Benutzen hier kurz entsperren."
                    else "Gesperrt schaltet Tuya sofort wieder aus, sobald jemand einschaltet, auch am Schalter an der Wand."
                    setLineSpacing(0f, 1.15f)
                }, matchWrap().margins(t = act.dp(2)))
            }
        }
        return box
    }

    fun explain(e: Throwable): String =
        if (e is TuyaException && (e.code == 28841101 || e.code == 28841105 || e.code == 1106))
            "Die Sperre braucht im Tuya-Projekt den Dienst „Smart Home Scene Linkage“ (Cloud services). " +
                "Antippen zum erneut Prüfen."
        else Tuya.explain(e)
}
