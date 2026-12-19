package link.darmok.dict

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TableLayout
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    /** Owns the database: every [Dict] call runs here, in order. */
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var dict: Dict? = null

    /** Bumped on every keystroke, so that results for an older query are dropped. */
    @Volatile
    private var generation = 0

    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var list: ListView
    private lateinit var mic: View
    private lateinit var clear: View

    /** One entry in full; covers the list while it is open. */
    private lateinit var entryPanel: View
    private val adapter = ResultAdapter()

    /** Looked-up queries, newest first; shown while the search box is empty. */
    private val recents = ArrayList<String>()

    private lateinit var favourites: Favourites

    /** The query whose results are on screen, or "" if it found nothing. */
    private var shownQuery = ""

    /**
     * The gender of each recent word that has been looked up, "" for words that aren't nouns.
     * Looked up when shown rather than saved with the word, so every word in the list has one.
     */
    private val genders = HashMap<String, String>()

    /** The first of those results. */
    private var shownTop: Hit? = null

    /** Whether that query is itself a whole word: an inflected form of something. */
    private var shownWhole = false

    /** Whether some app will take speech input for the mic button. */
    private var canListen = false

    private var tts: TextToSpeech? = null

    /** Set once the engine is up and has a German voice. */
    private var canSpeak = false

    /** One row of the recent list, which has two columns; [right] is null in an odd last row. */
    private class RecentPair(val left: String, val right: String?)

    /** A "did you mean" word. */
    private class Suggestion(val word: String)

    /** A small grey row: a heading or a hint, or with an [action] something to tap. */
    private class Label(val text: String, val action: (() -> Unit)? = null)

    private class Favourite(val entry: Pair<String, String>)

    /** The row above the favourites that sorts and filters them. */
    private object Controls

    /** Indexes into R.array.sorts and R.array.filters; kept between runs. */
    private var favouriteSort = 0
    private var favouriteFilter = 0

    /** Whether the list is showing the favourites instead of results or recent words. */
    private var favouritesOpen = false
    private lateinit var favouritesButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        input = findViewById(R.id.input)
        status = findViewById(R.id.status)
        list = findViewById(R.id.list)
        mic = findViewById(R.id.mic)
        clear = findViewById(R.id.clear)
        entryPanel = findViewById(R.id.entry)
        padForSystemBars(findViewById(R.id.root))

        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            when (val row = adapter.getItem(position)) {
                is FormHint -> setQuery(row.lemma)
                is Hit -> {
                    remember(row)
                    showLine(row)
                }
                is Suggestion -> setQuery(row.word)
                is Favourite -> showFavourite(row.entry)
                is Label -> row.action?.invoke()
            }
        }
        list.setOnItemLongClickListener { _, view, position, _ ->
            val row = adapter.getItem(position)
            if (row is Favourite) {
                offerDelete(view) {
                    favourites.remove(row.entry)
                    showFavourites()
                }
            }
            row is Favourite
        }
        clear.setOnClickListener {
            remember()
            setQuery("")
        }
        canListen = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).resolveActivity(packageManager) != null
        mic.setOnClickListener { listen(german = true) }
        mic.setOnLongClickListener {
            listen(german = false)
            true
        }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) remember()
            false
        }
        getPreferences(MODE_PRIVATE).getString(RECENT_KEY, "").orEmpty()
            .split('\n').filterTo(recents) { it.isNotBlank() }
        favourites = Favourites(getPreferences(MODE_PRIVATE))
        favouriteSort = getPreferences(MODE_PRIVATE).getInt(SORT_KEY, 0)
        favouriteFilter = getPreferences(MODE_PRIVATE).getInt(FILTER_KEY, 0)
        favouritesButton = findViewById(R.id.favourites)
        favouritesButton.setOnClickListener { if (favouritesOpen) search() else showFavourites() }
        findViewById<View>(R.id.menu).setOnClickListener { showMenu(it) }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                closeEntry()
                updateBar()
                search()
            }
        })
        updateBar()

        // Called back on the main thread; straight away, before tts is set, if there's no engine.
        tts = TextToSpeech(this) { result ->
            val language = tts?.setLanguage(Locale.GERMAN) ?: TextToSpeech.LANG_NOT_SUPPORTED
            canSpeak = result == TextToSpeech.SUCCESS && language >= TextToSpeech.LANG_AVAILABLE
        }

        status.setText(R.string.preparing)
        worker.execute {
            try {
                dict = Dict.open(applicationContext)
                main.post { search() }
            } catch (e: Exception) {
                main.post { status.setText(R.string.prepare_failed) }
            }
        }
        if (savedInstanceState == null) useSelectedText(intent)
        input.requestFocus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        useSelectedText(intent)
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Still called: the app hasn't opted in to predictive back.
    override fun onBackPressed() {
        when {
            entryPanel.visibility == View.VISIBLE -> closeEntry()
            favouritesOpen -> search()
            else -> super.onBackPressed()
        }
    }

    override fun onStop() {
        remember()
        super.onStop()
    }

    override fun onDestroy() {
        generation++
        worker.shutdown()
        tts?.shutdown()
        super.onDestroy()
    }

    /** Text sent from another app's selection menu. */
    private fun useSelectedText(intent: Intent) {
        if (intent.action != Intent.ACTION_PROCESS_TEXT) return
        intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.let {
            remember()
            setQuery(it.toString().trim())
        }
    }

    /** The mic while the box is empty, ✕ once there is something to clear: the bar stays short. */
    private fun updateBar() {
        val listening = canListen && input.text.isEmpty()
        mic.visibility = if (listening) View.VISIBLE else View.GONE
        clear.visibility = if (listening) View.GONE else View.VISIBLE
    }

    /** Asks the system's speech recogniser for one query; the answer comes to [onActivityResult]. */
    private fun listen(german: Boolean) {
        val language = when {
            german -> "de-DE"
            Locale.getDefault().country == "GB" -> "en-GB"
            else -> "en-US"
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, getString(if (german) R.string.listen_german else R.string.listen_english))
        try {
            startActivityForResult(intent, LISTEN)
        } catch (e: ActivityNotFoundException) {
            canListen = false
            updateBar()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != LISTEN || resultCode != RESULT_OK) return
        data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let {
            remember()
            setQuery(it.trim())
        }
    }

    /**
     * Puts what was looked up at the top of the recent list. Called when the user has plainly
     * read the results (opened one, cleared the box, pressed search, left the app), not on every
     * keystroke. What goes in is a whole word, not what was typed: "Wörterb" is remembered as
     * the "Wörterbuch" of [hit], the result that was opened or else the top one.
     */
    private fun remember(hit: Hit? = shownTop) {
        if (shownQuery.isEmpty()) return
        val word = if (shownWhole || hit == null) shownQuery else headword(shownQuery, hit)
        if (recents.firstOrNull() == word) return
        recents.removeAll { it.equals(word, ignoreCase = true) }
        recents.add(0, word)
        while (recents.size > MAX_RECENTS) recents.removeAt(recents.lastIndex)
        saveRecents()
    }

    /** Drops one recent query, or all of them if [query] is null. */
    private fun forget(query: String?) {
        if (query == null) recents.clear() else recents.remove(query)
        saveRecents()
        if (input.text.isBlank()) search()
    }

    private fun showMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(R.string.clear_recent).setEnabled(recents.isNotEmpty())
            .setOnMenuItemClickListener { confirmClearRecents(); true }
        popup.menu.add(R.string.about).setOnMenuItemClickListener { showAbout(); true }
        popup.show()
    }

    /** Clearing everything can't be undone: ask first. */
    private fun confirmClearRecents() {
        AlertDialog.Builder(this)
            .setMessage(R.string.clear_recent_question)
            .setPositiveButton(R.string.clear) { _, _ -> forget(null) }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .findViewById<TextView>(android.R.id.message)?.setTextColor(getColor(R.color.fg))
    }

    private fun saveRecents() {
        getPreferences(MODE_PRIVATE).edit().putString(RECENT_KEY, recents.joinToString("\n")).apply()
    }

    /**
     * The word of [hit] that [query] is or begins, as the dictionary spells it; German before
     * English. A query of several words, or one that matches neither way, stays as typed.
     */
    private fun headword(query: String, hit: Hit): String {
        val token = Text.tokens(query).singleOrNull() ?: return query
        // "ueber" finds "über", which folds to "uber".
        val keys = listOf(token, token.replace("ae", "a").replace("oe", "o").replace("ue", "u"))
        val words = listOf(hit.de, hit.en).flatMap { side -> WORD.findAll(Ding.plain(side)).map { it.value } }
        return words.firstOrNull { Text.fold(it) in keys }
            ?: words.firstOrNull { word -> keys.any { Text.fold(word).startsWith(it) } }
            ?: query
    }

    private fun recentRows(): List<Any> =
        if (recents.isEmpty()) emptyList()
        else listOf(Label(getString(R.string.recent))) +
            recents.chunked(2).map { RecentPair(it[0], it.getOrNull(1)) } +
            Label(getString(R.string.recent_hint))

    /** Finds the genders of recent words that don't have one yet, then redraws the list. */
    private fun loadGenders() {
        val missing = recents.filter { it !in genders }
        if (missing.isEmpty()) return
        worker.execute {
            val d = dict ?: return@execute
            val found = missing.associateWith { d.gender(it).orEmpty() }
            main.post {
                genders.putAll(found)
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun setQuery(text: String) {
        closeEntry()
        input.setText(text)
        input.setSelection(input.text.length)
    }

    private fun search() {
        val query = input.text.toString()
        val mine = ++generation
        if (query.isBlank()) {
            if (dict != null) show(query, Results(emptyList(), emptyList()))
            return
        }
        worker.execute {
            val d = dict ?: return@execute
            if (mine != generation) return@execute
            val results = d.search(query)
            main.post { if (mine == generation) show(query, results) }
        }
    }

    private fun show(query: String, results: Results) {
        favouritesOpen = false
        favouritesButton.setTextColor(getColor(R.color.fg_muted))
        val found = results.hints + results.hits
        shownQuery = if (found.isEmpty()) "" else query.trim()
        shownTop = results.hits.firstOrNull()
        shownWhole = results.hints.isNotEmpty()
        adapter.rows = when {
            query.isBlank() -> recentRows()
            found.isEmpty() && results.suggestions.isNotEmpty() ->
                listOf(Label(getString(R.string.did_you_mean, query.trim()))) +
                    results.suggestions.map { Suggestion(it) }
            else -> found
        }
        adapter.notifyDataSetChanged()
        list.setSelection(0)
        if (query.isBlank()) loadGenders()
        status.text = when {
            adapter.rows.isNotEmpty() -> ""
            query.isBlank() -> getString(R.string.intro)
            else -> getString(R.string.no_results, query.trim())
        }
    }

    /** The whole Ding line a result belongs to, with the tapped sub-entry in bold. */
    private fun showLine(hit: Hit) {
        worker.execute {
            val d = dict ?: return@execute
            val pairs = d.line(hit.lineId)
            val tables = d.tables(hit.de)
            main.post { showEntry(pairs, hit.sub, hit.de to hit.en, tables) }
        }
    }

    /** A saved sub-entry on its own. */
    private fun showFavourite(entry: Pair<String, String>) {
        worker.execute {
            val tables = dict?.tables(entry.first).orEmpty()
            main.post { showEntry(listOf(entry), 0, entry, tables) }
        }
    }

    /**
     * Opens the entry panel over the list: [pairs] with sub-entry [sub] in bold, and actions for
     * [entry], that sub-entry's text: pronounce it, star it, and show its [tables] if there are
     * any.
     */
    private fun showEntry(
        pairs: List<Pair<String, String>>, sub: Int, entry: Pair<String, String>, tables: List<Table>,
    ) {
        if (isFinishing || isDestroyed) return
        favourites.viewed(entry)
        val text = SpannableStringBuilder()
        for ((i, pair) in pairs.withIndex()) {
            if (i > 0) text.append("\n\n")
            val start = text.length
            text.append(Ding.styled(this, pair.first)).append('\n')
            if (i == sub) {
                text.setSpan(StyleSpan(Typeface.BOLD), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            text.append(Ding.styled(this, pair.second))
        }

        val view = entryPanel
        val scroll = view.findViewById<ScrollView>(R.id.entry_scroll)
        val forms = view.findViewById<TableLayout>(R.id.tables)
        view.findViewById<TextView>(R.id.text).text = text
        forms.removeAllViews()
        forms.visibility = View.GONE
        scroll.scrollTo(0, 0)

        val spoken = Ding.spoken(entry.first)
        view.findViewById<View>(R.id.speak).apply {
            visibility = if (canSpeak && spoken.isNotEmpty()) View.VISIBLE else View.GONE
            setOnClickListener { tts?.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, "entry") }
        }
        val star = view.findViewById<Button>(R.id.star)
        fun paintStar() {
            val saved = entry in favourites
            star.text = if (saved) "★" else "☆"
            star.contentDescription = getString(if (saved) R.string.unfavourite else R.string.add_favourite)
        }
        paintStar()
        star.setOnClickListener {
            favourites.toggle(entry)
            paintStar()
        }
        view.findViewById<View>(R.id.forms).apply {
            visibility = if (tables.isEmpty()) View.GONE else View.VISIBLE
            setOnClickListener {
                // Under the entry, in the same scrolling column; a second tap folds them away.
                if (forms.visibility == View.VISIBLE) {
                    forms.visibility = View.GONE
                } else {
                    if (forms.childCount == 0) fillTables(forms, tables)
                    forms.visibility = View.VISIBLE
                    forms.post { scroll.smoothScrollTo(0, forms.top) }
                }
            }
        }
        // The keyboard would cover half the entry.
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        list.visibility = View.GONE
        status.visibility = View.GONE
        view.visibility = View.VISIBLE
    }

    /** Back to the list. */
    private fun closeEntry() {
        if (entryPanel.visibility != View.VISIBLE) return
        tts?.stop()
        entryPanel.visibility = View.GONE
        list.visibility = View.VISIBLE
        status.visibility = View.VISIBLE
        // It may have been unstarred while open.
        if (favouritesOpen) showFavourites()
    }

    /** Inflection tables: each title, then its rows in two columns under section headings. */
    private fun fillTables(layout: TableLayout, tables: List<Table>) {
        val inflater = layoutInflater
        for (table in tables) {
            val title = inflater.inflate(R.layout.row_section, layout, false) as TextView
            title.text = table.title
            title.textSize = 18f
            title.setTextColor(getColor(R.color.fg))
            layout.addView(title)
            for ((label, form) in table.rows) {
                if (form.isEmpty()) {
                    val heading = inflater.inflate(R.layout.row_section, layout, false) as TextView
                    heading.text = label
                    layout.addView(heading)
                } else {
                    val row = inflater.inflate(R.layout.row_form, layout, false)
                    row.findViewById<TextView>(R.id.label).text = label
                    row.findViewById<TextView>(R.id.form).text = form
                    layout.addView(row)
                }
            }
        }
    }

    /**
     * The saved sub-entries in place of the results, newest first: tap one to open it,
     * long-press it to delete it. Back, the ★ button or typing returns to the results.
     */
    private fun showFavourites() {
        closeEntry()
        generation++ // A search still running mustn't replace the list.
        favouritesOpen = true
        favouritesButton.setTextColor(getColor(R.color.accent))
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        val kind = FILTER_KINDS.getOrNull(favouriteFilter)
        val wanted = favourites.all.filter { kind == null || kind in Ding.kinds(it.first) }
        val sorted = when (favouriteSort) {
            1 -> wanted.sortedByDescending { favourites.views(it) } // Stable: newest first among equals.
            2 -> wanted.sortedBy { Text.fold(Ding.spoken(it.first)) }
            else -> wanted
        }
        adapter.rows = if (favourites.all.isEmpty()) emptyList() else
            listOf<Any>(Controls) +
                sorted.map { Favourite(it) }.ifEmpty { listOf(Label(getString(R.string.no_such_favourites))) } +
                Label(getString(R.string.favourites_footer)) +
                Label(getString(R.string.share_favourites), ::shareFavourites)
        adapter.notifyDataSetChanged()
        status.text = if (adapter.rows.isEmpty()) getString(R.string.no_favourites) else ""
    }

    /**
     * A one-item "Delete" menu on [anchor], for a long-press: the press alone deletes nothing,
     * so a slip of the thumb costs nothing either.
     */
    private fun offerDelete(anchor: View, delete: () -> Unit) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(R.string.delete).setOnMenuItemClickListener { delete(); true }
        popup.show()
    }

    /** A menu of [names] under [anchor]; [choose] gets the index of the one picked. */
    private fun pick(anchor: View, names: Array<String>, choose: (Int) -> Unit) {
        val popup = PopupMenu(this, anchor)
        for ((i, name) in names.withIndex()) {
            popup.menu.add(name).setOnMenuItemClickListener { choose(i); true }
        }
        popup.show()
    }

    /** The favourites as "German<TAB>English" lines, for Anki or a spreadsheet. */
    private fun shareFavourites() {
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.favourites_subject))
            .putExtra(Intent.EXTRA_TEXT, favourites.tsv())
        startActivity(Intent.createChooser(send, getString(R.string.share_favourites)))
    }

    private fun showAbout() {
        worker.execute {
            val d = dict ?: return@execute
            val text = getString(
                R.string.about_text, d.meta("ding_version"), d.meta("lines"), d.meta("forms")
            )
            main.post {
                if (isFinishing || isDestroyed) return@post
                AlertDialog.Builder(this)
                    .setTitle(R.string.app_name)
                    .setMessage(text)
                    .setPositiveButton(R.string.close, null)
                    .show()
                    .findViewById<TextView>(android.R.id.message)?.setTextColor(getColor(R.color.fg))
            }
        }
    }

    /** Android 15 draws apps behind the status bar, navigation bar and keyboard. */
    private fun padForSystemBars(root: View) {
        root.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or
                        WindowInsets.Type.ime()
                )
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(
                    insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom
                )
            }
            insets
        }
    }

    private inner class ResultAdapter : BaseAdapter() {
        var rows: List<Any> = emptyList()

        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 6
        override fun getItemViewType(position: Int) = when (rows[position]) {
            is FormHint -> 0
            is Hit, is Favourite -> 1
            is Controls -> 5
            is Suggestion -> 2
            is RecentPair -> 4
            else -> 3
        }

        // A pair's two words and the controls' buttons take their own taps; their rows take none.
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = when (val row = rows[position]) {
            is Label -> row.action != null
            is RecentPair, is Controls -> false
            else -> true
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = rows[position]
            val layout = when (row) {
                is FormHint -> R.layout.row_hint
                is Hit, is Favourite -> R.layout.row_hit
                is Controls -> R.layout.row_favourite_controls
                is Suggestion -> R.layout.row_recent
                is RecentPair -> R.layout.row_recent_pair
                else -> R.layout.row_label
            }
            val view = convertView ?: layoutInflater.inflate(layout, parent, false)
            when (row) {
                is FormHint -> {
                    val typed = input.text.toString().trim()
                    val kind = Dict.KINDS.getOrElse(row.kind) { Dict.KINDS[0] }
                    val text = SpannableStringBuilder(getString(R.string.form_of, typed, kind, row.lemma))
                    val lemma = text.length - row.lemma.length
                    text.setSpan(StyleSpan(Typeface.BOLD), lemma, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    text.setSpan(
                        ForegroundColorSpan(getColor(R.color.lemma)), lemma, text.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    (view as TextView).text = text
                }
                is Hit -> {
                    view.findViewById<TextView>(R.id.de).text = Ding.styled(this@MainActivity, row.de)
                    view.findViewById<TextView>(R.id.en).text = Ding.styled(this@MainActivity, row.en)
                }
                is RecentPair -> {
                    bindRecent(view.findViewById(R.id.left), row.left)
                    bindRecent(view.findViewById(R.id.right), row.right)
                }
                is Suggestion -> (view as TextView).text = row.word
                is Favourite -> {
                    view.findViewById<TextView>(R.id.de).text = Ding.styled(this@MainActivity, row.entry.first)
                    view.findViewById<TextView>(R.id.en).text = Ding.styled(this@MainActivity, row.entry.second)
                }
                is Controls -> {
                    val prefs = getPreferences(MODE_PRIVATE)
                    val sorts = resources.getStringArray(R.array.sorts)
                    val filters = resources.getStringArray(R.array.filters)
                    view.findViewById<Button>(R.id.sort).apply {
                        text = getString(R.string.sort_label, sorts[favouriteSort])
                        setOnClickListener {
                            pick(it, sorts) { i ->
                                favouriteSort = i
                                prefs.edit().putInt(SORT_KEY, i).apply()
                                showFavourites()
                            }
                        }
                    }
                    view.findViewById<Button>(R.id.filter).apply {
                        text = getString(R.string.filter_label, filters[favouriteFilter])
                        setOnClickListener {
                            pick(it, filters) { i ->
                                favouriteFilter = i
                                prefs.edit().putInt(FILTER_KEY, i).apply()
                                showFavourites()
                            }
                        }
                    }
                }
                is Label -> (view as TextView).text = row.text
            }
            return view
        }

        private fun bindRecent(cell: TextView, query: String?) {
            cell.visibility = if (query == null) View.INVISIBLE else View.VISIBLE
            if (query == null) return
            // As in the results: "Haus {n}", in its gender's colour.
            val gender = genders[query].orEmpty()
            cell.text = if (gender.isEmpty()) query else Ding.styled(this@MainActivity, "$query {$gender}")
            cell.setOnClickListener { setQuery(query) }
            cell.setOnLongClickListener {
                offerDelete(cell) { forget(query) }
                true
            }
        }
    }

    private companion object {
        val WORD = Regex("[\\p{L}\\p{N}]+")
        const val RECENT_KEY = "recent"
        const val SORT_KEY = "favourite_sort"
        const val FILTER_KEY = "favourite_filter"

        /** What each of R.array.filters keeps, as [Ding.kinds] names them; null keeps everything. */
        val FILTER_KINDS = listOf(null, 'n', 'v', 'a')
        const val MAX_RECENTS = 50
        const val LISTEN = 1
    }
}
