package com.neotys.k6.validate

/**
 * « Différence » column of the Check User Path K6, like NeoLoad's: how much the replayed response differs from the
 * recorded one. NeoLoad computes `max(added / replayed, removed / recorded)` in characters on a line-then-word diff;
 * this approximation compares bags of tokens weighted by their length (order ignored), cut after `\n , ; { } [ ] >`
 * so that compact JSON and HTML tags are split like words. O(n + m): a few ms for 256 KB per side.
 * Never part of the verdict (as in NeoLoad).
 */
object ResponseDiff {
    /** The replayed body was cut (body limit of the options): the ratio is unknown. */
    const val UNKNOWN = -1.0
    /** Binary content or nothing recorded: no ratio. */
    const val NOT_APPLICABLE = -2.0

    private val TEXT = Regex("text/|json|xml|javascript|html|form-urlencoded", RegexOption.IGNORE_CASE)
    private val CUT = Regex("(?<=[\\n,;{}\\[\\]>])")

    /** Fraction 0..1 of the characters that differ, the larger of the replayed side and the recorded side. */
    @JvmStatic
    fun ratio(recorded: String?, replayed: String?, contentType: String?, truncated: Boolean): Double {
        if (recorded == null || replayed == null) return NOT_APPLICABLE
        if (contentType != null && contentType.isNotBlank() && !TEXT.containsMatchIn(contentType)) return NOT_APPLICABLE
        if (truncated) return UNKNOWN
        val a = tokens(recorded)
        val b = tokens(replayed)
        if (a.isEmpty() && b.isEmpty()) return 0.0
        val bag = HashMap<String, Int>(a.size * 2 + 1)
        for (t in a) bag.merge(t, 1, Int::plus)
        var added = 0L
        var replayedChars = 0L
        for (t in b) {
            replayedChars += t.length
            val n = bag[t] ?: 0
            if (n > 0) bag[t] = n - 1 else added += t.length
        }
        val removed = bag.entries.sumOf { (t, n) -> t.length.toLong() * n }
        val recordedChars = a.sumOf { it.length.toLong() }
        val r1 = if (replayedChars == 0L) (if (recordedChars == 0L) 0.0 else 1.0) else added.toDouble() / replayedChars
        val r2 = if (recordedChars == 0L) (if (replayedChars == 0L) 0.0 else 1.0) else removed.toDouble() / recordedChars
        return maxOf(r1, r2)
    }

    internal fun tokens(s: String): List<String> =
        s.replace("\r", "").split(CUT).map { it.trim() }.filter { it.isNotEmpty() }
}
