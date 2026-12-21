package de.glas.smart

import android.app.Activity
import android.view.View

/**
 * Lock against the wall button: a Tuya automation "when it is switched on, switch it off again". It runs in the
 * Tuya cloud, so it works whoever switches – the wall button, Smart Life or Glas Smart. Glas Smart creates it on
 * first use and then only enables or disables it. An automation built by hand in Smart Life with the same effect
 * is found and used too.
 */
object Locks {
    sealed class State {
        object Loading : State()
        class Failed(val message: String) : State()
        class None(val homeId: String) : State()
        class Found(val homeId: String, val automation: Tuya.Automation) : State()
    }

    /** Last known lock state per device, to show 🔒 on the tiles. */
    fun isLocked(store: Store, id: String) = store.localNames["lock|$id"] == "1"
    private fun remember(store: Store, id: String, locked: Boolean) = store.setAlias("lock|$id", if (locked) "1" else null)

    /** An automation that watches this device and switches it off. */
    private fun matches(a: Tuya.Automation, d: Device): Boolean {
        val codes = d.switchCodes().toSet()
        val watches = a.conditions.any { it.first == d.id && it.second in codes }
        val turnsOff = a.actions.any { (id, props) -> id == d.id && props.isNotEmpty() && props.all { it.key in codes && it.value == false } }
        return watches && turnsOff
    }

    /** Blocking: finds the device's home and its lock automation. */
    fun find(store: Store, d: Device): State {
        val api = store.api()
        if (d.uid.isEmpty()) throw Exception("Kein Zuhause zum Gerät gefunden")
        val homes = api.homes(d.uid)
        // The home that holds the device; if Tuya won't list a home's devices, try them all
        val home = homes.firstOrNull { h -> runCatching { d.id in api.homeDeviceIds(h.id) }.getOrDefault(false) }
        val candidates = if (home != null) listOf(home) else homes
        for (h in candidates) {
            val list = if (candidates.size == 1) api.automations(h.id) else runCatching { api.automations(h.id) }.getOrNull() ?: continue
            list.firstOrNull { matches(it, d) }?.let {
                remember(store, d.id, it.enabled)
                return State.Found(h.id, it)
            }
        }
        remember(store, d.id, false)
        return State.None((home ?: homes.firstOrNull())?.id ?: throw Exception("Kein Zuhause gefunden"))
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
            is State.None, is State.Found -> {
                val locked = state is State.Found && state.automation.enabled
                box.addView(act.switchRow("🔒 Gesperrt", locked, true) { on ->
                    val api = store.api()
                    async({
                        when (state) {
                            is State.Found -> api.setAutomationEnabled(state.homeId, state.automation.id, on)
                            is State.None -> if (on) {
                                val id = api.createLock(state.homeId, d.id, d.switchCodes(), "Glas Smart Sperre: ${d.name}")
                                // A new automation may start disabled: make sure it is on
                                runCatching { api.setAutomationEnabled(state.homeId, id, true) }
                            }
                            else -> {}
                        }
                    }) { r ->
                        r.onSuccess {
                            remember(store, d.id, on)
                            act.toast(if (on) "Gesperrt: ${d.name} geht sofort wieder aus" else "Entsperrt")
                        }
                        r.onFailure { act.toast(explain(it)) }
                        reload()
                    }
                })
                box.addView(act.text(13f, MUTED).apply {
                    text = if (locked) "Wird ${d.name} eingeschaltet – an der Wand, in Smart Life oder hier –, schaltet Tuya ihn " +
                        "sofort wieder aus. Zum Benutzen hier kurz entsperren."
                    else "Gesperrt schaltet Tuya das Gerät sofort wieder aus, sobald jemand es einschaltet, auch am Schalter an der Wand."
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
