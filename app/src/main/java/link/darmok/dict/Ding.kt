package link.darmok.dict

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan

/** Ding's markup: {grammar}, [region or field], (comments) and placeholders like "etw.". */
object Ding {
    private val ANNOTATION = Regex("\\{[^}]*\\}|\\[[^\\]]*\\]|\\([^)]*\\)")

    /** Innermost annotations only, so that removing them repeatedly copes with nesting. */
    private val INNERMOST = Regex("\\{[^{}]*\\}|\\[[^\\[\\]]*\\]|\\([^()]*\\)")

    /**
     * A noun and its gender: "Haus {n}". The noun is the word just before the marker, which
     * holds for "jds. Haus {n} in der Stadt" too. Mixed markers like {m,f} get no colour.
     */
    private val NOUN = Regex("([\\p{L}\\p{N}][\\p{L}\\p{N}'’-]*)\\s*\\{([mfn])\\}")

    private val GENDER = mapOf("m" to R.color.masculine, "f" to R.color.feminine, "n" to R.color.neuter)

    private val PLACEHOLDER = Regex("(?<!\\p{L})(?:etw|jd|jdn|jdm|jds|jmd|jmdn|jmdm|jmds)\\.")
    private val SPACES = Regex("\\s+")

    /** [text] with annotations greyed out and each noun and its marker in its gender's colour. */
    fun styled(context: Context, text: String): SpannableStringBuilder {
        val out = SpannableStringBuilder(text)
        val nouns = NOUN.findAll(text).toList()
        val muted = context.getColor(R.color.fg_muted)
        for (m in ANNOTATION.findAll(text)) {
            if (nouns.none { m.range.first in it.range }) color(out, m.range, muted)
        }
        for (m in nouns) color(out, m.range, context.getColor(GENDER.getValue(m.groupValues[2])))
        return out
    }

    private fun color(text: SpannableStringBuilder, range: IntRange, color: Int) {
        text.setSpan(ForegroundColorSpan(color), range.first, range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private val MARKER = Regex("\\{([^}]*)\\}")

    /**
     * The parts of speech the German side [de] is marked as: 'n' for a noun ({m}, {f}, {n},
     * {pl}), 'v' for a verb ({vt}, {vi}, {vr}, …), 'a' for an adjective ({adj}).
     */
    fun kinds(de: String): Set<Char> {
        val out = HashSet<Char>()
        for (m in MARKER.findAll(de)) for (tag in m.groupValues[1].split(',', ';', '/', ' ')) {
            when {
                tag in NOUN_TAGS -> out += 'n'
                tag == "adj" -> out += 'a'
                tag.startsWith("v") -> out += 'v'
            }
        }
        return out
    }

    private val NOUN_TAGS = setOf("m", "f", "n", "pl")

    /** [text] without its annotations. */
    fun plain(text: String): String {
        var s = text
        while (true) {
            val t = INNERMOST.replace(s, " ")
            if (t == s) return s
            s = t
        }
    }

    /**
     * The German side of a sub-entry as it should be read aloud: "jdn./etw. fragen {vt}" becomes
     * "fragen", and "Haus {n}; Heim {n}" becomes "Haus, Heim".
     */
    fun spoken(de: String): String {
        val s = PLACEHOLDER.replace(plain(de), " ").replace("…", " ").replace("...", " ")
        return s.split(';', '/')
            .map { SPACES.replace(it, " ").trim(' ', ',') }
            .filter { it.isNotEmpty() }
            .joinToString(", ")
    }
}
