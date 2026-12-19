package link.darmok.dict

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File

/** One sub-entry of a Ding line. */
class Hit(val lineId: Int, val sub: Int, val de: String, val en: String)

/** "[lemma] is the dictionary form of what was typed"; [kind] indexes [Dict.KINDS]. */
class FormHint(val lemma: String, val kind: Int)

/**
 * [suggestions] are "did you mean" words, correctly spelled (with umlauts and capitals), best
 * first; filled only when there are neither hints nor hits.
 */
class Results(
    val hints: List<FormHint>,
    val hits: List<Hit>,
    val suggestions: List<String> = emptyList(),
)

/**
 * One inflection table: [title] is like "gehen · verb" or "das Haus · noun"; each row is a label
 * ("Präteritum", "ich", "Genitiv Plural") and the form or forms that go with it. A row with an
 * empty second half is a section heading.
 */
class Table(val title: String, val rows: List<Pair<String, String>>)

/**
 * The dictionary database built by tools/build_db.py, which documents the tables.
 * Not thread-safe: use it from one thread.
 */
class Dict private constructor(private val db: SQLiteDatabase) {

    private class Posting(val score: Int, val ref: Int)

    private class Candidate(val score: Int, val viaLemma: Boolean, val ref: Int)

    fun meta(key: String): String =
        db.rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getString(0) else ""
        }

    /** Every sub-entry of a line, as (German, English) pairs. */
    fun line(lineId: Int): List<Pair<String, String>> {
        val (de, en) = loadLines(listOf(lineId))[lineId] ?: return emptyList()
        return List(maxOf(de.size, en.size)) { de.getOrElse(it) { "" } to en.getOrElse(it) { "" } }
    }

    /**
     * The inflection tables for the headword of [de], the German side of one sub-entry as Ding
     * writes it ("gehen {vi}", "Haus {n}; Heim {n}"): one for each synonym that is a single word,
     * at most [MAX_TABLES]. Empty if there are none, and for phrases and example sentences.
     */
    fun tables(de: String): List<Table> {
        val synonyms = synonyms(de)
        // A marker often stands for the synonyms before it too ("satinieren; glätten {vt}").
        val shared = synonyms.flatMap { markers(it) }
            .map { if (it in NOT_NOUN) it else ANY_NOUN }
            .distinct()
        val out = ArrayList<Table>()
        for (synonym in synonyms) {
            val word = headword(synonym) ?: continue
            val want = markers(synonym).firstOrNull()
                ?: shared.singleOrNull()
                ?: if (shared.isEmpty()) GUESS else continue
            val rows = ArrayList<Pair<String, String>>()  // (pos, data)
            db.rawQuery(
                "SELECT pos, data FROM inflections WHERE word = ? ORDER BY n", arrayOf(word)
            ).use { while (it.moveToNext()) rows += it.getString(0) to it.getString(1) }
            fun only(pos: String) = rows.filter { it.first == pos }
            val nouns = rows.filter { it.first != "v" && it.first != "a" }
            val chosen = when {
                want == "v" || want == "a" -> only(want)
                want == OTHER -> emptyList()
                want == GUESS && word[0].isUpperCase() -> nouns
                want == GUESS -> only("v").ifEmpty { only("a") }
                else -> nouns.filter { (pos, _) -> pos.any { it in want } }.ifEmpty { nouns }
            }
            val reflexive = ANNOTATION.replace(synonym, " ").split(' ').any { it == "sich" }
            for ((pos, data) in chosen) {
                out += table(word, pos, data, want, reflexive)
                if (out.size == MAX_TABLES) return out
            }
        }
        return out
    }

    /** Lays out one row of the inflections table; [want] is what Ding's markers asked for. */
    private fun table(
        word: String,
        pos: String,
        data: String,
        want: String,
        reflexive: Boolean,
    ): Table {
        val slots = data.split('|')
        fun at(i: Int): List<String> =
            slots.getOrElse(i) { "" }.split(',').filter { it.isNotEmpty() }.map {
                if (it[0].isDigit()) word.dropLast(it[0] - '0') + it.substring(1) else it
            }

        val rows = ArrayList<Pair<String, String>>()
        fun row(label: String, forms: List<String>) {
            if (forms.isNotEmpty()) rows += label to forms.joinToString(", ")
        }
        fun section(title: String, labels: List<String>, forms: List<List<String>>) {
            if (forms.any { it.isNotEmpty() }) rows += title to ""
            labels.zip(forms).forEach { (label, f) -> row(label, f) }
        }
        return when (pos) {
            "v" -> {
                row("Infinitiv", listOf(word))
                row("zu-Infinitiv", at(1))
                row("Hilfsverb", at(0))
                row("Partizip I", at(2))
                row("Partizip II", at(3))
                for ((m, mood) in MOODS.withIndex()) {
                    section(mood, PERSONS, PERSONS.indices.map { at(6 + m * PERSONS.size + it) })
                }
                section("Imperativ", listOf("du", "ihr"), listOf(at(4), at(5)))
                Table("${if (reflexive) "sich " else ""}$word · verb", rows)
            }
            "a" -> {
                row("Positiv", listOf(word))
                row("Komparativ", at(0))
                row("Superlativ", at(1).map { "am $it" })
                Table("$word · adjective", rows)
            }
            else -> {
                // The singular's gender, as Ding has it if Wiktionary allows several.
                val gender = pos.firstOrNull { it in want && it != 'p' }
                    ?: pos.firstOrNull { it != 'p' } ?: 'p'
                val singular = ARTICLES.getValue(gender)
                val plural = ARTICLES.getValue('p')
                fun case(c: Int, articles: List<String>, slot: Int) =
                    at(slot).map { "${articles[c]} $it" }
                section("Singular", CASES, CASES.indices.map { case(it, singular, it) })
                section("Plural", CASES, CASES.indices.map { case(it, plural, CASES.size + it) })
                val article = if (at(0).isEmpty()) plural[0] else singular[0]
                Table("$article $word · noun", rows)
            }
        }
    }

    /** The parts of a sub-entry separated by ";", leaving "{prp; +Dat.}" and the like whole. */
    private fun synonyms(de: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var start = 0
        for ((i, c) in de.withIndex()) {
            when (c) {
                '{', '[', '(' -> depth++
                '}', ']', ')' -> depth = maxOf(0, depth - 1)
                ';' -> if (depth == 0) {
                    out += de.substring(start, i)
                    start = i + 1
                }
            }
        }
        out += de.substring(start)
        return out
    }

    /**
     * What the {…} markers of a synonym say it is: "v" (verb), "a" (adjective), the genders of a
     * noun ("m", "mf", "p" for plural only) or [OTHER] ("adv", "prp" and so on).
     */
    private fun markers(synonym: String): List<String> =
        MARKER.findAll(synonym).mapNotNull { m ->
            val marker = m.groupValues[1].trim()
            val parts = marker.split(',').map { it.trim() }
            when {
                marker in VERB_MARKERS -> "v"
                marker == "adj" -> "a"
                parts.all { it in GENDER_MARKERS } -> parts.joinToString("") { it.take(1) }
                // "{+Dat.}" and the like say what case follows, not what the word is.
                marker.startsWith("+") || marker in CASE_MARKERS -> null
                else -> OTHER
            }
        }.toList()

    /**
     * The one word of a German synonym once annotations and placeholders are gone ("sich
     * erinnern {vr} (an)" is "erinnern"), or null for phrases. Must match headword() in
     * tools/build_db.py, which stores tables only for these words.
     */
    private fun headword(synonym: String): String? {
        val words = ANNOTATION.replace(synonym, " ").split(' ').filter {
            it.isNotEmpty() && Text.low(it).trimEnd('.') !in FILLER
        }
        val word = words.singleOrNull() ?: return null
        val parts = word.split('-')
        return if (parts.all { p -> p.isNotEmpty() && p.all { it.isLetter() } }) word else null
    }

    /**
     * "m", "f" or "n" if [word], spelled just so, is a noun in one of its best entries; else
     * null. The capital matters: "Gift" is a noun, "gift" is English.
     */
    fun gender(word: String): String? {
        val token = Text.tokens(word).singleOrNull() ?: return null
        val marked = Regex("(?<![\\p{L}\\p{N}-])" + Regex.escape(word) + " \\{([mfn])\\}")
        val refs = postings(token, 8).filter { it.score < HEADWORD_SCORE }.map { it.ref }
        val lines = loadLines(refs.map { it shr 8 })
        return refs.firstNotNullOfOrNull { ref ->
            hit(ref, lines)?.let { marked.find(it.de) }?.groupValues?.get(1)
        }
    }

    fun search(raw: String): Results {
        val tokens = Text.tokens(raw)
        if (tokens.isEmpty()) return Results(emptyList(), emptyList())
        val found = lookUp(raw, tokens)
        if (found.hits.isNotEmpty() || found.hints.isNotEmpty()) return found
        // Typed without umlauts: "ueber" for "über".
        val respelled = tokens.map { it.replace("ae", "a").replace("oe", "o").replace("ue", "u") }
        if (respelled != tokens) {
            val again = lookUp(respelled.joinToString(" "), respelled)
            if (again.hits.isNotEmpty() || again.hints.isNotEmpty()) return again
        }
        var suggestions = suggest(raw, tokens)
        if (suggestions.isEmpty() && respelled != tokens) {
            suggestions = suggest(respelled.joinToString(" "), respelled)
        }
        return Results(emptyList(), emptyList(), suggestions)
    }

    /**
     * "Did you mean": [raw] found nothing, so correct the one word in it that is in neither the
     * index nor the forms. With several words, a correction is kept only if some sub-entry has it
     * and all the other words, as [phrase] requires.
     */
    private fun suggest(raw: String, tokens: List<String>): List<String> {
        val i = tokens.indices.filter { !known(tokens[it]) }.singleOrNull() ?: return emptyList()
        // The other words as typed, with their umlauts, if they line up with the tokens.
        val words = RAW_WORD.findAll(raw).map { it.value }.toList()
            .takeIf { w -> w.map { Text.fold(it) } == tokens } ?: tokens
        fun phrase(word: String) = words.toMutableList().apply { set(i, word) }.joinToString(" ")

        val others = tokens.indices.filter { it != i && tokens[it] !in FILLER }
        val capital = words[i].first().isUpperCase()
        if (others.isEmpty()) return corrections(tokens[i], capital).map(::phrase)
        val typing = !raw.endsWith(" ")
        fun prefix(j: Int, token: String) = typing && j == tokens.lastIndex && token.length >= 3
        val common = others.map { scoresByRef(tokens[it], prefix(it, tokens[it])).keys }
            .reduce { a, b -> a intersect b }
        if (common.isEmpty()) return emptyList()
        return corrections(tokens[i], capital) { word ->
            val cursor = if (prefix(i, word)) {
                db.rawQuery(
                    "SELECT ref FROM idx WHERE token >= ? AND token < ?", arrayOf(word, word + END)
                )
            } else {
                db.rawQuery("SELECT ref FROM idx WHERE token = ?", arrayOf(word))
            }
            cursor.use { c ->
                generateSequence { if (c.moveToNext()) c.getInt(0) else null }.any { it in common }
            }
        }.map(::phrase)
    }

    /** Whether [token] is in the index or the forms. */
    private fun known(token: String): Boolean = db.rawQuery(
        "SELECT 1 FROM idx WHERE token = ? UNION ALL SELECT 1 FROM forms WHERE fold = ? LIMIT 1",
        arrayOf(token, token)
    ).use { it.moveToFirst() }

    /**
     * Correctly spelled words one slip of the finger from [token] (two of the commonest slips
     * for longer words), likeliest first: swapped neighbours before other slips, a changed first
     * letter last, and among equals the word that is in more entries. Each is a headword or a
     * known inflected form, so looking it up finds something. Only the words [keep] accepts.
     */
    private fun corrections(
        token: String,
        capital: Boolean,
        keep: (String) -> Boolean = { true },
    ): List<String> {
        if (token.length !in 3..MAX_TYPO_LENGTH) return emptyList()
        val cost = HashMap<String, Int>()
        oneEdit(token, cost)
        var found = known(cost.keys)
        if (found.isEmpty() && token.length in TWO_SLIPS) {
            cost.clear()
            for (once in slips(token)) {
                for (twice in slips(once)) if (twice != token) cost[twice] = 3
            }
            found = known(cost.keys)
        }
        val ranked = found.entries.map { (word, headword) ->
            val penalty = cost.getValue(word) + if (word[0] != token[0]) 1 else 0
            val weight = if (!headword) 0 else db.rawQuery(
                "SELECT count(*) FROM (SELECT 1 FROM idx WHERE token = ? LIMIT $MAX_WEIGHT)",
                arrayOf(word)
            ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
            Triple(word, headword, penalty * (MAX_WEIGHT + 1) - weight)
        }.sortedWith(compareBy({ it.third }, { it.first }))

        val out = LinkedHashSet<String>()
        for ((word, headword) in ranked) {
            if (!keep(word)) continue
            out += spellings(word, headword, capital)
            if (out.size >= MAX_SUGGESTIONS) break
        }
        return out.take(MAX_SUGGESTIONS)
    }

    /** Every string one deletion, insertion, substitution or swap of neighbours from [w]. */
    private fun oneEdit(w: String, cost: MutableMap<String, Int>) {
        fun put(s: String, c: Int) {
            if (s != w && (cost[s] ?: Int.MAX_VALUE) > c) cost[s] = c
        }
        for (i in 0..w.length) {
            val a = w.substring(0, i)
            val b = w.substring(i)
            if (b.isNotEmpty()) put(a + b.substring(1), 1)
            if (b.length > 1) put(a + b[1] + b[0] + b.substring(2), 0)
            for (c in 'a'..'z') {
                if (b.isNotEmpty()) put(a + c + b.substring(1), 1)
                put(a + c + b, 1)
            }
        }
    }

    /** The commonest slips only: a letter left out, typed twice or swapped, or a wrong vowel. */
    private fun slips(w: String): Set<String> {
        val out = HashSet<String>()
        for (i in w.indices) {
            val a = w.substring(0, i)
            val b = w.substring(i)
            out += a + b.substring(1)
            out += a + b[0] + b
            if (b.length > 1) out += a + b[1] + b[0] + b.substring(2)
            if (b[0] in VOWELS) for (v in VOWELS) out += a + v + b.substring(1)
        }
        out -= w
        return out
    }

    /** Which of [words] are in the index as (part of) a headword (true), or only in forms. */
    private fun known(words: Collection<String>): Map<String, Boolean> {
        val out = HashMap<String, Boolean>()
        // Old Android SQLite allows 999 parameters.
        for (chunk in words.chunked(500)) {
            val marks = chunk.joinToString(",") { "?" }
            val args = chunk.toTypedArray()
            db.rawQuery("SELECT DISTINCT fold FROM forms WHERE fold IN ($marks)", args).use {
                while (it.moveToNext()) out[it.getString(0)] = false
            }
            db.rawQuery(
                "SELECT DISTINCT token FROM idx WHERE token IN ($marks) " +
                    "AND score < $HEADWORD_SCORE",
                args
            ).use { while (it.moveToNext()) out[it.getString(0)] = true }
        }
        return out
    }

    /**
     * How [token] is written: with umlauts, ß and capitals as most often in the entries it heads
     * (or as in the forms table). Two when they differ by more than capitals: "schon", "schön".
     * Between equally common "Hause" and "hause", the one with a [capital] if one was typed.
     */
    private fun spellings(token: String, headword: Boolean, capital: Boolean): List<String> {
        val counts = LinkedHashMap<String, Int>()
        if (headword) {
            val refs = postings(token, 10).filter { it.score < HEADWORD_SCORE }.map { it.ref }
            val lines = loadLines(refs.map { it shr 8 })
            for (ref in refs) {
                val hit = hit(ref, lines) ?: continue
                for (m in RAW_WORD.findAll(hit.de + " " + hit.en)) {
                    if (Text.fold(m.value) == token) counts[m.value] = (counts[m.value] ?: 0) + 1
                }
            }
        } else {
            db.rawQuery("SELECT form, lemma FROM forms WHERE fold = ?", arrayOf(token)).use {
                while (it.moveToNext()) {
                    val form = it.getString(0).ifEmpty { token }
                    val noun = it.getString(1).first().isUpperCase()
                    counts[if (noun) form.replaceFirstChar { c -> c.uppercase() } else form] = 1
                }
            }
        }
        // "Gehen" and "gehen" are one suggestion.
        return counts.entries
            .sortedWith(compareBy({ -it.value }, { it.key.first().isUpperCase() != capital }))
            .map { it.key }
            .distinctBy { Text.low(it) }
            .take(2)
            .ifEmpty { listOf(token) }
    }

    private fun lookUp(raw: String, tokens: List<String>): Results {
        val content = tokens.filter { it !in FILLER }.ifEmpty { tokens }
        return if (content.size == 1) {
            word(content[0], if (tokens.size == 1) Text.low(raw.trim()) else content[0])
        } else {
            phrase(content, lastIsPrefix = !raw.endsWith(" "))
        }
    }

    /** [spelled] is the word as typed, lowercased but with its umlauts. */
    private fun word(token: String, spelled: String): Results {
        val hints = formHints(token, spelled)
        val candidates = LinkedHashMap<Int, Candidate>()
        for (p in postings(token, 60)) candidates[p.ref] = Candidate(p.score, false, p.ref)
        for (hint in hints) {
            val lemma = Text.tokens(hint.lemma).firstOrNull() ?: continue
            for (p in postings(lemma, 25)) {
                candidates.getOrPut(p.ref) { Candidate(p.score, true, p.ref) }
            }
        }
        val lines = loadLines(candidates.values.map { it.ref shr 8 })
        // Best first; among equals, what was typed before its lemma, and "schön" before "schon"
        // when "schön" was typed.
        val ranked = candidates.values.mapNotNull { c ->
            val hit = hit(c.ref, lines) ?: return@mapNotNull null
            val exact = Text.low(hit.de).contains(spelled) || Text.low(hit.en).contains(spelled)
            Triple(c, exact, hit)
        }.sortedWith(
            compareBy<Triple<Candidate, Boolean, Hit>> { it.first.score }
                .thenBy { it.first.viaLemma }
                .thenBy { !it.second }
                .thenBy { it.first.ref }
        ).map { it.third }.toMutableList()

        if (ranked.size < 40 && token.length >= 2) {
            // Words that start with what was typed, in alphabetical order.
            val more = completions(token, 40).filter { it.ref !in candidates }
            val moreLines = loadLines(more.map { it.ref shr 8 })
            more.mapNotNullTo(ranked) { hit(it.ref, moreLines) }
        }
        return Results(hints, ranked)
    }

    private fun phrase(tokens: List<String>, lastIsPrefix: Boolean): Results {
        val hints = ArrayList<FormHint>()
        val first = ArrayList<Int>()
        if (tokens.size == 2) {
            // A separable verb written apart: "fing an" is "anfangen".
            for (hint in formHints(tokens[0], tokens[0])) {
                val joined = tokens[1] + Text.fold(hint.lemma)
                val found = postings(joined, 25).filter { it.score < HEADWORD_SCORE }
                if (found.isEmpty()) continue
                hints += FormHint(tokens[1] + hint.lemma, hint.kind)
                found.mapTo(first) { it.ref }
            }
        }

        // Sub-entries that contain every word, ordered by their summed scores.
        var totals: Map<Int, Int>? = null
        for ((i, token) in tokens.withIndex()) {
            val prefix = lastIsPrefix && i == tokens.lastIndex && token.length >= 3
            val scores = scoresByRef(token, prefix)
            val soFar = totals
            totals = if (soFar == null) scores else {
                val both = HashMap<Int, Int>()
                for ((ref, score) in soFar) scores[ref]?.let { both[ref] = score + it }
                both
            }
            if (totals.isEmpty()) break
        }
        val all = totals.orEmpty().entries
            .sortedWith(compareBy<Map.Entry<Int, Int>> { it.value }.thenBy { it.key })
            .take(100).map { it.key }
        val refs = (first + all).distinct()
        val lines = loadLines(refs.map { it shr 8 })
        return Results(hints, refs.mapNotNull { hit(it, lines) })
    }

    private fun formHints(token: String, spelled: String): List<FormHint> {
        class Row(val spelling: String, val lemma: String, val kind: Int)

        val rows = ArrayList<Row>()
        db.rawQuery("SELECT form, lemma, kind FROM forms WHERE fold = ?", arrayOf(token)).use {
            while (it.moveToNext()) {
                rows += Row(it.getString(0).ifEmpty { token }, it.getString(1), it.getInt(2))
            }
        }
        // "hätte" and "hatte" fold to the same key; keep to the one typed if it is there.
        val exact = rows.filter { it.spelling == spelled }
        return exact.ifEmpty { rows }
            .sortedBy { it.kind }
            .distinctBy { Text.fold(it.lemma) }
            .take(4)
            .map { FormHint(it.lemma, it.kind) }
    }

    private fun postings(token: String, limit: Int): List<Posting> {
        val out = ArrayList<Posting>()
        db.rawQuery(
            "SELECT score, ref FROM idx WHERE token = ? ORDER BY score, ref LIMIT $limit",
            arrayOf(token)
        ).use { while (it.moveToNext()) out += Posting(it.getInt(0), it.getInt(1)) }
        return out
    }

    private fun completions(prefix: String, limit: Int): List<Posting> {
        val out = ArrayList<Posting>()
        db.rawQuery(
            "SELECT score, ref FROM idx WHERE token > ? AND token < ? AND score < $HEADWORD_SCORE " +
                "ORDER BY token, score, ref LIMIT $limit",
            arrayOf(prefix, prefix + END)
        ).use { while (it.moveToNext()) out += Posting(it.getInt(0), it.getInt(1)) }
        return out
    }

    /** The best score of [token] (or of words starting with it) in each sub-entry. */
    private fun scoresByRef(token: String, prefix: Boolean): Map<Int, Int> {
        val out = HashMap<Int, Int>()
        val cursor = if (prefix) {
            db.rawQuery(
                "SELECT score, ref FROM idx WHERE token >= ? AND token < ?",
                arrayOf(token, token + END)
            )
        } else {
            db.rawQuery("SELECT score, ref FROM idx WHERE token = ?", arrayOf(token))
        }
        cursor.use {
            while (it.moveToNext()) {
                val score = it.getInt(0)
                val ref = it.getInt(1)
                val old = out[ref]
                if (old == null || score < old) out[ref] = score
            }
        }
        return out
    }

    private fun loadLines(ids: Collection<Int>): Map<Int, Pair<List<String>, List<String>>> {
        val out = HashMap<Int, Pair<List<String>, List<String>>>()
        for (chunk in ids.distinct().chunked(200)) {
            db.rawQuery(
                "SELECT id, de, en FROM lines WHERE id IN (${chunk.joinToString(",")})", null
            ).use {
                while (it.moveToNext()) {
                    out[it.getInt(0)] = it.getString(1).split(" | ") to it.getString(2).split(" | ")
                }
            }
        }
        return out
    }

    private fun hit(ref: Int, lines: Map<Int, Pair<List<String>, List<String>>>): Hit? {
        val (de, en) = lines[ref shr 8] ?: return null
        val sub = ref and 255
        return Hit(ref shr 8, sub, de.getOrElse(sub) { "" }, en.getOrElse(sub) { "" })
    }

    companion object {
        /** Matches KINDS in tools/build_db.py. */
        val KINDS = listOf(
            "form", "past participle", "past tense", "present tense", "plural", "comparative",
            "superlative", "subjunctive II", "subjunctive I", "imperative", "present participle",
            "zu-infinitive", "genitive", "dative", "accusative", "inflected form",
        )

        /** Matches HEADWORD_SCORE in tools/build_db.py. */
        private const val HEADWORD_SCORE = 8

        /** Placeholder words the index leaves out of phrases ("to go", "sich erinnern"). */
        private val FILLER = setOf(
            "sich", "etw", "jdn", "jdm", "jds", "jd", "jmd", "jmdn", "jmdm", "jmds",
            "to", "sth", "sb",
        )

        /** Sorts after every token that starts with the prefix it is appended to. */
        private const val END = "￿"

        private const val MAX_SUGGESTIONS = 5
        private const val MAX_TYPO_LENGTH = 30

        /** Word lengths for which two slips are tried; longer ones would take too long. */
        private val TWO_SLIPS = 6..14

        /** Postings counted to rank corrections: a rough measure of how common a word is. */
        private const val MAX_WEIGHT = 300
        private const val VOWELS = "aeiouy"

        /** A word as typed, before [Text.fold]: the same stretches as [Text.tokens] finds. */
        private val RAW_WORD = Regex("[\\p{L}\\p{N}\\p{Mn}]+")

        private const val MAX_TABLES = 3
        private val ANNOTATION = Regex("\\{[^}]*\\}|\\[[^\\]]*\\]|\\([^)]*\\)")
        private val MARKER = Regex("\\{([^}]*)\\}")
        private val VERB_MARKERS = setOf("v", "vi", "vt", "vr")
        private val GENDER_MARKERS = setOf("m", "f", "n", "pl")
        private val CASE_MARKERS = setOf("Nom.", "Gen.", "Dat.", "Akk.")

        /** What [markers] says of a word that is no verb, adjective or noun. */
        private const val OTHER = "-"

        /** A noun of any gender, and the parts of speech that are not nouns. */
        private const val ANY_NOUN = "mfnp"
        private val NOT_NOUN = setOf("v", "a", OTHER)

        /** No markers at all: a capital means a noun, otherwise a verb or else an adjective. */
        private const val GUESS = "?"

        /** Section titles for the moods in the order of tools/build_db.py. */
        private val MOODS = listOf("Präsens", "Präteritum", "Konjunktiv I", "Konjunktiv II")
        private val PERSONS = listOf("ich", "du", "er/sie/es", "wir", "ihr", "sie/Sie")
        private val CASES = listOf("Nominativ", "Genitiv", "Dativ", "Akkusativ")

        /** Definite articles for each case, by gender; "p" is the plural. */
        private val ARTICLES = mapOf(
            'm' to listOf("der", "des", "dem", "den"),
            'f' to listOf("die", "der", "der", "die"),
            'n' to listOf("das", "des", "dem", "das"),
            'p' to listOf("die", "der", "den", "die"),
        )

        /**
         * Opens the database, first copying it out of the APK if this install hasn't yet.
         * Slow the first time (the file is about 80 MB): call it off the main thread.
         */
        fun open(context: Context): Dict {
            val updated = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
            val dir = context.noBackupFilesDir
            val file = File(dir, "dict-$updated.db")
            if (!file.exists()) {
                dir.listFiles()?.forEach { if (it.name.startsWith("dict-")) it.delete() }
                val partial = File(dir, "dict-partial")
                context.assets.open("dict.db").use { input ->
                    partial.outputStream().use { input.copyTo(it, 1 shl 16) }
                }
                if (!partial.renameTo(file)) throw java.io.IOException("Couldn't move $partial")
            }
            return Dict(SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY))
        }
    }
}
