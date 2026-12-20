package de.glas.smart

import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Schedules ("Zeitpläne") for anything with an on/off switch: switch on at one time, off at another, on chosen
 * weekdays. They are Tuya cloud timers, so Tuya switches the device even when the phone is off.
 * Needs the "Device Timer" service in the Tuya cloud project.
 */
object Schedules {
    // Tuya's loops string starts with Sunday; the screen shows Monday first
    private val dayNames = listOf("Mo", "Di", "Mi", "Do", "Fr", "Sa", "So")
    private fun loopsIndex(day: Int) = (day + 1) % 7

    fun daysText(loops: String, date: String): String {
        if (loops.none { it == '1' }) {
            return if (date.length == 8) "einmalig am ${date.substring(6)}.${date.substring(4, 6)}." else "einmalig"
        }
        val on = (0..6).filter { loops.getOrNull(loopsIndex(it)) == '1' }
        return when {
            on.size == 7 -> "täglich"
            on == listOf(0, 1, 2, 3, 4) -> "Mo–Fr"
            on == listOf(5, 6) -> "Sa, So"
            else -> on.joinToString(", ") { dayNames[it] }
        }
    }

    /** "An", "Aus", or per outlet for power strips. */
    private fun actionText(act: Activity, d: Device, t: Tuya.Timer): String {
        val switches = t.functions.filter { it.second is Boolean }
        if (switches.isEmpty()) return t.functions.joinToString(", ") { "${Labels.name(it.first)} ${it.second}" }
        val allOn = switches.all { it.second == true }
        val allOff = switches.all { it.second == false }
        val state = if (allOn) "An" else if (allOff) "Aus" else "Gemischt"
        return if (d.switchCodes().size > 1 && switches.size < d.switchCodes().size)
            "$state: " + switches.joinToString(", ") { Names.switchLabel(Store(act), d, it.first) }
        else state
    }

    /** The schedule panel: list, switches to pause, delete, and "add". */
    fun view(act: Activity, d: Device, timers: List<Tuya.Timer>?, error: String?, enabled: Boolean, reload: () -> Unit): View {
        val box = act.vertical()
        when {
            error != null -> box.addView(act.text(14f, MUTED).apply {
                text = error
                setLineSpacing(0f, 1.15f)
                setOnClickListener { reload() }
            }, matchWrap().margins(b = act.dp(8)))
            timers == null -> box.addView(act.text(14f, MUTED).apply { text = "Lade Zeitpläne …" })
            timers.isEmpty() -> box.addView(act.text(14f, MUTED).apply {
                text = "Noch keine Zeitpläne. Tuya schaltet zur eingestellten Zeit, auch wenn dein Handy aus ist."
                setLineSpacing(0f, 1.15f)
            }, matchWrap().margins(b = act.dp(8)))
            else -> for (t in timers) box.addView(row(act, d, t, reload), matchWrap().margins(b = act.dp(4)))
        }
        if (error == null && timers != null) {
            box.addView(act.pill("＋ Zeitplan", GREEN) { if (enabled) addDialog(act, d, reload) else act.toast("Gerät ist offline.") },
                wrap().margins(t = act.dp(8)))
        }
        return box
    }

    private fun row(act: Activity, d: Device, t: Tuya.Timer, reload: () -> Unit) = act.horizontal().apply {
        setPadding(0, act.dp(6), 0, act.dp(6))
        val texts = act.vertical()
        texts.addView(act.text(20f, if (t.enabled) TEXT else MUTED, medium).apply { text = "${t.time} · ${actionText(act, d, t)}" })
        texts.addView(act.text(13f, MUTED).apply { text = daysText(t.loops, t.date) + if (t.enabled) "" else " · pausiert" })
        addView(texts, weight())
        addView(android.widget.Switch(act).apply {
            isChecked = t.enabled
            setOnCheckedChangeListener { _, on ->
                val api = Store(act).api()
                async({ api.setTimerEnabled(d.id, t.id, on) }) { r ->
                    r.onFailure { act.toast(Tuya.explain(it)) }
                    reload()
                }
            }
        })
        addView(act.text(20f, MUTED).apply {
            text = "✕"
            setPadding(act.dp(14), act.dp(4), act.dp(4), act.dp(4))
            setOnClickListener {
                AlertDialog.Builder(act).setTitle("Zeitplan löschen?")
                    .setMessage("${t.time} · ${actionText(act, d, t)} · ${daysText(t.loops, t.date)}")
                    .setPositiveButton("Löschen") { _, _ ->
                        val api = Store(act).api()
                        async({ api.deleteTimer(d.id, t.id) }) { r ->
                            r.onFailure { act.toast(Tuya.explain(it)) }
                            reload()
                        }
                    }
                    .setNegativeButton("Abbrechen", null).show()
            }
        })
    }

    /** Switch on at one time and/or off at another, on the chosen days. */
    private fun addDialog(act: Activity, d: Device, reload: () -> Unit) {
        var onTime = 7 * 60
        var offTime = 22 * 60
        val days = BooleanArray(7) { true }
        val switches = d.switchCodes()
        val chosen = switches.toMutableSet()

        fun fmt(m: Int) = String.format(Locale.GERMANY, "%02d:%02d", m / 60, m % 60)
        val form = act.vertical().apply { setPadding(act.dp(22), act.dp(8), act.dp(22), 0) }

        fun timeRow(label: String, checked: Boolean, get: () -> Int, set: (Int) -> Unit): CheckBox {
            val row = act.horizontal()
            val check = CheckBox(act).apply { text = label; isChecked = checked }
            val time = act.pill(fmt(get()), AMBER) {}
            time.setOnClickListener {
                TimePickerDialog(act, { _, h, m ->
                    set(h * 60 + m)
                    time.text = fmt(h * 60 + m)
                    check.isChecked = true
                }, get() / 60, get() % 60, true).show()
            }
            row.addView(check, weight())
            row.addView(time)
            form.addView(row, matchWrap().margins(b = act.dp(6)))
            return check
        }
        val onCheck = timeRow("Einschalten um", true, { onTime }) { onTime = it }
        val offCheck = timeRow("Ausschalten um", true, { offTime }) { offTime = it }

        form.addView(act.text(14f, MUTED).apply { text = "An diesen Tagen (keiner = einmalig)" }, matchWrap().margins(t = act.dp(10), b = act.dp(6)))
        val dayRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        fun drawDays() {
            dayRow.removeAllViews()
            for (i in 0..6) {
                dayRow.addView(act.text(14f, if (days[i]) 0xFF101418.toInt() else TEXT, medium).apply {
                    text = dayNames[i]
                    gravity = Gravity.CENTER
                    background = act.glass(16f, if (days[i]) GREEN else 0x14FFFFFF, if (days[i]) GREEN else 0x24FFFFFF)
                    setPadding(0, act.dp(8), 0, act.dp(8))
                    setOnClickListener {
                        days[i] = !days[i]
                        drawDays()
                    }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).margins(r = if (i < 6) act.dp(4) else 0))
            }
        }
        drawDays()
        form.addView(dayRow, matchWrap())

        // Power strips: choose the outlets
        if (switches.size > 1) {
            form.addView(act.text(14f, MUTED).apply { text = "Schalter" }, matchWrap().margins(t = act.dp(12), b = act.dp(2)))
            val store = Store(act)
            for (code in switches) {
                form.addView(CheckBox(act).apply {
                    text = Names.switchLabel(store, d, code)
                    isChecked = true
                    setOnCheckedChangeListener { _, c -> if (c) chosen += code else chosen -= code }
                })
            }
        }

        AlertDialog.Builder(act).setTitle("Zeitplan für ${d.name}").setView(android.widget.ScrollView(act).apply { addView(form) })
            .setPositiveButton("Speichern") { _, _ ->
                if (!onCheck.isChecked && !offCheck.isChecked) return@setPositiveButton act.toast("Bitte eine Ein- oder Ausschaltzeit wählen.")
                if (chosen.isEmpty()) return@setPositiveButton act.toast("Bitte mindestens einen Schalter wählen.")
                val loops = CharArray(7) { '0' }
                for (i in 0..6) if (days[i]) loops[loopsIndex(i)] = '1'
                val repeat = days.any { it }
                val codes = switches.filter { it in chosen }
                val api = Store(act).api()
                async({
                    if (onCheck.isChecked) api.addTimer(d.id, fmt(onTime), String(loops), if (repeat) null else nextDate(onTime),
                        codes.map { it to true }, "Glas Smart: an")
                    if (offCheck.isChecked) api.addTimer(d.id, fmt(offTime), String(loops), if (repeat) null else nextDate(offTime),
                        codes.map { it to false }, "Glas Smart: aus")
                }) { r ->
                    r.onSuccess { act.toast("Zeitplan gespeichert") }
                    r.onFailure { act.toast(explain(it)) }
                    reload()
                }
            }
            .setNegativeButton("Abbrechen", null).show()
    }

    /** Today if the time is still ahead, otherwise tomorrow (yyyyMMdd), for one-off schedules. */
    private fun nextDate(minutes: Int): String {
        val c = Calendar.getInstance()
        if (c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE) >= minutes) c.add(Calendar.DAY_OF_YEAR, 1)
        return SimpleDateFormat("yyyyMMdd", Locale.US).format(c.time)
    }

    /** The schedule service is a separate subscription in the Tuya project. */
    fun explain(e: Throwable): String =
        if (e is TuyaException && (e.code == 28841101 || e.code == 28841105 || e.code == 1106))
            "Für Zeitpläne braucht das Tuya-Projekt den kostenlosen Dienst „Device Timer“: auf platform.tuya.com " +
                "unter Cloud services hinzufügen und für das Projekt freigeben. Danach hier antippen zum Neuladen."
        else Tuya.explain(e)
}
