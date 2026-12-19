package link.darmok.dict

import android.content.SharedPreferences
import org.json.JSONArray

/**
 * Saved sub-entries as (German, English) text, newest first, each with how often it has been
 * opened. Kept as text rather than line ids because the ids change whenever the database is
 * rebuilt.
 */
class Favourites(private val prefs: SharedPreferences) {

    val all = ArrayList<Pair<String, String>>()
    private val views = HashMap<Pair<String, String>, Int>()

    init {
        try {
            val array = JSONArray(prefs.getString(KEY, "[]"))
            for (i in 0 until array.length()) {
                val pair = array.getJSONArray(i)
                val entry = pair.getString(0) to pair.getString(1)
                all += entry
                views[entry] = pair.optInt(2) // Absent in lists saved before views were counted.
            }
        } catch (e: org.json.JSONException) {
            // Unreadable: start again rather than fail to open.
        }
    }

    operator fun contains(entry: Pair<String, String>) = entry in all

    /** Adds [entry] if it isn't saved, otherwise removes it; returns whether it is now saved. */
    fun toggle(entry: Pair<String, String>): Boolean {
        val saved = !all.remove(entry)
        if (saved) all.add(0, entry) else views.remove(entry)
        save()
        return saved
    }

    fun remove(entry: Pair<String, String>) {
        all.remove(entry)
        views.remove(entry)
        save()
    }

    fun views(entry: Pair<String, String>): Int = views[entry] ?: 0

    /** Counts one opening of [entry], if it is a favourite. */
    fun viewed(entry: Pair<String, String>) {
        if (entry !in all) return
        views[entry] = views(entry) + 1
        save()
    }

    /** One "German<TAB>English" line each, which Anki and spreadsheets import as two fields. */
    fun tsv(): String = all.joinToString("") { (de, en) -> "${field(de)}\t${field(en)}\n" }

    private fun field(s: String) = s.replace(Regex("[\\t\\r\\n]+"), " ")

    private fun save() {
        val array = JSONArray()
        for (entry in all) array.put(JSONArray().put(entry.first).put(entry.second).put(views(entry)))
        prefs.edit().putString(KEY, array.toString()).apply()
    }

    private companion object {
        const val KEY = "favourites"
    }
}
