package de.glas.smart

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.RadioGroup

/**
 * Links ("Verknüpfungen"): when one switch is switched on (or off), Tuya switches other devices with it.
 * Like the lock, these are Tuya automations in the cloud, so they work from the wall button, Smart Life and here.
 *
 * Glas Smart creates one automation for "on" and one for "off" and shows them as one link. Automations built by
 * hand in Smart Life with the same shape (one switch condition, switches set to the same value) show up as well.
 */
object Links {
    /** A target: device id and switch code. */
    data class Target(val device: String, val code: String)

    /** [code] of this device switches [targets]; [on] / [off] are the automations for each direction. */
    class Link(val code: String, val targets: List<Target>, val on: Tuya.Automation?, val off: Tuya.Automation?) {
        val enabled get() = on?.enabled == true || off?.enabled == true
        val automations get() = listOfNotNull(on, off)
    }

    sealed class State {
        object Loading : State()
        class Failed(val message: String) : State()
        /** [incoming]: names of devices that switch this one. [devices]: what can be linked (same home). */
        class Ready(val homeId: String, val links: List<Link>, val incoming: List<String>, val devices: List<Device>) : State()
    }

    /** If [a] is a link started by [d]: the switch code, its value and the targets. */
    private fun parse(a: Tuya.Automation, d: Device): Triple<String, Boolean, List<Target>>? {
        if (a.triggers.size != 1) return null
        val (dev, code, value) = a.triggers[0]
        if (dev != d.id || code !in d.switchCodes() || value !is Boolean) return null
        val targets = ArrayList<Target>()
        for ((tdev, props) in a.actions) {
            if (props.isEmpty() || props.any { (k, v) -> v != value || !k.startsWith("switch") }) return null
            for (k in props.keys) targets += Target(tdev, k)
        }
        if (targets.isEmpty() || targets.any { it.device == d.id && it.code == code }) return null
        return Triple(code, value, targets)
    }

    /** Blocking: finds the device's home, its links and the devices that can be linked. */
    fun find(store: Store, d: Device): State.Ready {
        val api = store.api()
        if (d.uid.isEmpty()) throw Exception("Kein Zuhause zum Gerät gefunden")
        val homes = api.homes(d.uid)
        var homeIds: Set<String>? = null
        val home = homes.firstOrNull { h ->
            val ids = runCatching { api.homeDeviceIds(h.id) }.getOrNull()
            if (ids != null && d.id in ids) { homeIds = ids; true } else false
        } ?: homes.firstOrNull() ?: throw Exception("Kein Zuhause gefunden")
        val list = api.automations(home.id)

        // Pair the "on" and "off" automations of the same switch and targets
        val byKey = LinkedHashMap<String, Array<Tuya.Automation?>>()
        val codes = HashMap<String, Pair<String, List<Target>>>()
        for (a in list) {
            val (code, value, targets) = parse(a, d) ?: continue
            val key = code + "|" + targets.map { "${it.device}/${it.code}" }.sorted().joinToString(",")
            val slot = byKey.getOrPut(key) { arrayOfNulls(2) }
            val i = if (value) 0 else 1
            if (slot[i] == null || a.enabled) slot[i] = a
            codes[key] = code to targets
        }
        val links = byKey.map { (key, s) -> Link(codes[key]!!.first, codes[key]!!.second, s[0], s[1]) }

        val ids = homeIds
        val devices = Repo.devices.filter { o ->
            o.switchCodes().isNotEmpty() && !o.isCamera &&
                (if (ids != null) o.id in ids else o.uid == d.uid && o.homeName == d.homeName)
        }
        // Who switches this device
        val incoming = list.filter { it.enabled && it.triggers.size == 1 && it.triggers[0].first != d.id &&
            it.actions.any { (dev, props) -> dev == d.id && props.keys.any { k -> k in d.switchCodes() } } &&
            it.actions.all { (_, props) -> props.values.all { v -> v == it.triggers[0].third } } }
            .mapNotNull { a -> Repo.find(a.triggers[0].first)?.name }.distinct()
        return State.Ready(home.id, links, incoming, devices)
    }

    private fun label(store: Store, t: Target): String {
        val dev = Repo.find(t.device) ?: return "Unbekanntes Gerät"
        return if (dev.switchCodes().size > 1) "${dev.name} – ${Names.switchLabel(store, dev, t.code)}" else dev.name
    }

    private fun modeText(l: Link) = when {
        l.on != null && l.off != null -> "an + aus"
        l.on != null -> "nur an"
        else -> "nur aus"
    }

    fun view(act: Activity, d: Device, state: State, reload: () -> Unit): View {
        val box = act.vertical()
        val store = Store(act)
        when (state) {
            is State.Loading -> box.addView(act.text(14f, MUTED).apply { text = "Lade Verknüpfungen …" })
            is State.Failed -> box.addView(act.text(14f, MUTED).apply {
                text = state.message
                setLineSpacing(0f, 1.15f)
                setOnClickListener { reload() }
            })
            is State.Ready -> {
                if (state.links.isEmpty()) box.addView(act.text(14f, MUTED).apply {
                    text = "Noch keine Verknüpfungen. Damit schaltet Tuya andere Geräte mit, sobald dieses geschaltet wird, " +
                        "auch am Schalter an der Wand."
                    setLineSpacing(0f, 1.15f)
                }, matchWrap().margins(b = act.dp(8)))
                for (l in state.links) box.addView(row(act, d, state, l, reload), matchWrap().margins(b = act.dp(4)))
                if (state.incoming.isNotEmpty()) box.addView(act.text(13f, MUTED).apply {
                    text = "Wird mitgeschaltet von: " + state.incoming.joinToString(", ")
                }, matchWrap().margins(t = act.dp(4)))
                box.addView(act.pill("＋ Verknüpfung", GREEN) { addDialog(act, d, state, reload) }, wrap().margins(t = act.dp(8)))
            }
        }
        return box
    }

    private fun row(act: Activity, d: Device, state: State.Ready, l: Link, reload: () -> Unit) = act.horizontal().apply {
        val store = Store(act)
        setPadding(0, act.dp(6), 0, act.dp(6))
        val texts = act.vertical()
        val from = if (d.switchCodes().size > 1) Names.switchLabel(store, d, l.code) + " → " else "→ "
        texts.addView(act.text(18f, if (l.enabled) TEXT else MUTED, medium).apply {
            text = from + l.targets.joinToString(", ") { label(store, it) }
        })
        texts.addView(act.text(13f, MUTED).apply { text = modeText(l) + if (l.enabled) "" else " · pausiert" })
        addView(texts, weight())
        addView(android.widget.Switch(act).apply {
            isChecked = l.enabled
            setOnCheckedChangeListener { _, on ->
                val api = store.api()
                async({ for (a in l.automations) api.setAutomationEnabled(state.homeId, a.id, on) }) { r ->
                    r.onFailure { act.toast(explain(it)) }
                    reload()
                }
            }
        })
        addView(act.text(20f, MUTED).apply {
            text = "✕"
            setPadding(act.dp(14), act.dp(4), act.dp(4), act.dp(4))
            setOnClickListener {
                AlertDialog.Builder(act).setTitle("Verknüpfung löschen?")
                    .setMessage(from + l.targets.joinToString(", ") { label(store, it) } + " (" + modeText(l) + ")")
                    .setPositiveButton("Löschen") { _, _ ->
                        val api = store.api()
                        async({ for (a in l.automations) api.deleteAutomation(state.homeId, a.id) }) { r ->
                            r.onFailure { act.toast(explain(it)) }
                            reload()
                        }
                    }
                    .setNegativeButton("Abbrechen", null).show()
            }
        })
    }

    private fun addDialog(act: Activity, d: Device, state: State.Ready, reload: () -> Unit) {
        val store = Store(act)
        val form = act.vertical().apply { setPadding(act.dp(22), act.dp(8), act.dp(22), 0) }
        val sources = d.switchCodes()

        // Which button of this device starts it
        var source = sources.first()
        if (sources.size > 1) {
            form.addView(act.text(14f, MUTED).apply { text = "Wenn dieser Schalter geschaltet wird" }, matchWrap().margins(b = act.dp(2)))
            val group = RadioGroup(act)
            sources.forEachIndexed { i, code ->
                group.addView(RadioButton(act).apply {
                    id = View.generateViewId()
                    text = Names.switchLabel(store, d, code)
                    isChecked = i == 0
                    setOnCheckedChangeListener { _, c -> if (c) source = code }
                })
            }
            form.addView(group)
        }

        // What switches with it
        form.addView(act.text(14f, MUTED).apply { text = "schalte mit" }, matchWrap().margins(t = act.dp(10), b = act.dp(2)))
        val chosen = LinkedHashSet<Target>()
        for (o in state.devices.sortedBy { it.name.lowercase() }) for (code in o.switchCodes()) {
            val t = Target(o.id, code)
            form.addView(CheckBox(act).apply {
                text = label(store, t)
                setOnCheckedChangeListener { _, c -> if (c) chosen += t else chosen -= t }
            })
        }

        // Direction
        form.addView(act.text(14f, MUTED).apply { text = "Wie" }, matchWrap().margins(t = act.dp(10), b = act.dp(2)))
        val modes = RadioGroup(act)
        val both = RadioButton(act).apply { id = View.generateViewId(); text = "Ein- und ausschalten"; isChecked = true }
        val onlyOn = RadioButton(act).apply { id = View.generateViewId(); text = "Nur einschalten" }
        val onlyOff = RadioButton(act).apply { id = View.generateViewId(); text = "Nur ausschalten" }
        modes.addView(both); modes.addView(onlyOn); modes.addView(onlyOff)
        form.addView(modes)
        val mutual = CheckBox(act).apply { text = "Auch umgekehrt (jedes Gerät schaltet die anderen mit)" }
        form.addView(mutual, matchWrap().margins(t = act.dp(6)))

        AlertDialog.Builder(act).setTitle("Verknüpfung für ${d.name}")
            .setView(android.widget.ScrollView(act).apply { addView(form) })
            .setPositiveButton("Speichern") { _, _ ->
                val targets = chosen.filter { !(it.device == d.id && it.code == source) }
                if (targets.isEmpty()) return@setPositiveButton act.toast("Bitte mindestens ein Gerät zum Mitschalten wählen.")
                val values = when {
                    onlyOn.isChecked -> listOf(true)
                    onlyOff.isChecked -> listOf(false)
                    else -> listOf(true, false)
                }
                val api = store.api()
                val all = listOf(Target(d.id, source)) + targets
                val starters = if (mutual.isChecked) all else all.take(1)
                async({
                    for (start in starters) {
                        val rest = all.filter { it != start }
                        for (v in values) {
                            val actions = rest.groupBy { it.device }.map { (dev, ts) -> dev to ts.associate { it.code to (v as Any) } }
                            val name = "Glas Smart Verknüpfung: ${label(store, start)} ${if (v) "an" else "aus"}"
                            val id = api.createAutomation(state.homeId, name.take(60), listOf(Triple(start.device, start.code, v as Any)), actions)
                            // A new automation may start disabled: make sure it is on
                            runCatching { api.setAutomationEnabled(state.homeId, id, true) }
                        }
                    }
                }) { r ->
                    r.onSuccess { act.toast("Verknüpfung gespeichert") }
                    r.onFailure { act.toast(explain(it)) }
                    reload()
                }
            }
            .setNegativeButton("Abbrechen", null).show()
    }

    fun explain(e: Throwable): String =
        if (e is TuyaException && (e.code == 28841101 || e.code == 28841105 || e.code == 1106))
            "Verknüpfungen brauchen im Tuya-Projekt den Dienst „Smart Home Scene Linkage“ (Cloud services). " +
                "Antippen zum erneut Prüfen."
        else Tuya.explain(e)
}
