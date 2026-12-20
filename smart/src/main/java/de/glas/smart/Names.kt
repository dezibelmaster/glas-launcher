package de.glas.smart

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText

/*
 * Renaming devices and the single outlets of a power strip. The name is changed in the Tuya cloud, so Smart Life
 * shows it too. If Tuya refuses (e.g. for a device in a home where the account is only a member), the name can be
 * kept in Glas Smart alone.
 */

/** Local names, used when Tuya doesn't allow renaming. Key: device id, or "id|switch_1" for one outlet. */
fun Store.alias(key: String): String? = localNames[key]
fun Store.setAlias(key: String, name: String?) {
    localNames = localNames.toMutableMap().apply { if (name.isNullOrBlank()) remove(key) else put(key, name) }
}

object Names {
    /** Outlet names per device, from the cloud (multiple-names). */
    val switchNames = HashMap<String, Map<String, String>>()

    fun switchLabel(store: Store, d: Device, code: String): String =
        store.alias("${d.id}|$code") ?: switchNames[d.id]?.get(code) ?: Labels.name(code)
}

fun Activity.askName(title: String, current: String, onOk: (String) -> Unit) {
    val input = EditText(this).apply {
        setText(current)
        setSelection(current.length)
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
    }
    val box = vertical().apply {
        setPadding(dp(22), dp(8), dp(22), 0)
        addView(input, matchWrap())
    }
    AlertDialog.Builder(this).setTitle(title).setView(box)
        .setPositiveButton("Speichern") { _, _ ->
            val name = input.text.toString().trim()
            if (name.isNotEmpty() && name != current) onOk(name)
        }
        .setNegativeButton("Abbrechen", null).show()
}

/** Renames a device in the cloud; offers a name in Glas Smart only if Tuya refuses. */
fun Activity.renameDevice(d: Device, done: () -> Unit) {
    askName("Gerät umbenennen", d.name) { name ->
        val store = Store(this)
        async({ store.api().rename(d.id, name) }) { r ->
            r.onSuccess {
                store.setAlias(d.id, null)
                d.name = name
                Repo.save(store)
                Widgets.updateAll(this)
                toast("Umbenannt in „$name“ – auch in Smart Life")
                done()
            }
            r.onFailure { e ->
                AlertDialog.Builder(this).setTitle("Tuya lehnt das Umbenennen ab")
                    .setMessage("${Tuya.explain(e)}\n\nSoll das Gerät nur in Glas Smart „$name“ heißen?")
                    .setPositiveButton("Nur in Glas Smart") { _, _ ->
                        store.setAlias(d.id, name)
                        d.name = name
                        Repo.save(store)
                        Widgets.updateAll(this)
                        done()
                    }
                    .setNegativeButton("Abbrechen", null).show()
            }
        }
    }
}

/** Renames one outlet of a power strip (switch_1, switch_2 …). */
fun Activity.renameSwitch(d: Device, code: String, done: () -> Unit) {
    val store = Store(this)
    askName("Schalter umbenennen", Names.switchLabel(store, d, code)) { name ->
        async({ store.api().renameSwitch(d.id, code, name) }) { r ->
            r.onSuccess {
                store.setAlias("${d.id}|$code", null)
                Names.switchNames[d.id] = (Names.switchNames[d.id] ?: emptyMap()) + (code to name)
                done()
            }
            r.onFailure {
                // Not every device supports outlet names in the cloud: keep it in Glas Smart
                store.setAlias("${d.id}|$code", name)
                done()
            }
        }
    }
}
