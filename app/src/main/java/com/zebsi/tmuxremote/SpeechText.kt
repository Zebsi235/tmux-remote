package com.zebsi.tmuxremote

/** Longest piece handed to the packed voice in one go. */
internal const val MAX_PIECE = 140

/**
 * The text of a spoken line in pieces the packed voice says well. Its model slurs into a mumble
 * on long input without a pause in it, so a sentence longer than [MAX_PIECE] characters is cut at
 * a comma, a dash, a semicolon or a colon, else before "and"/"but"/"so", else at a space, each
 * as close to its middle as possible. Short sentences stay as they are. No Android classes.
 */
internal fun speechPieces(text: String, max: Int = MAX_PIECE): List<String> {
    val sentences = text.trim().split(Regex("(?<=[.!?])\\s+")).filter { it.isNotBlank() }
    return sentences.flatMap { cut(it.trim(), max) }
}

private fun cut(s: String, max: Int): List<String> {
    if (s.length <= max) return listOf(s)
    val mid = s.length / 2
    fun nearest(candidates: List<Int>) = candidates.filter { it in 20..(s.length - 20) }.minByOrNull { kotlin.math.abs(it - mid) }
    val marks = Regex("[,;:]\\s|\\s[-–—]\\s").findAll(s).map { it.range.first + 1 }.toList()
    val joins = Regex("\\s(and|but|so|which|because|und|aber)\\s").findAll(s).map { it.range.first }.toList()
    val spaces = s.indices.filter { s[it] == ' ' }
    val at = nearest(marks) ?: nearest(joins) ?: nearest(spaces) ?: return listOf(s)
    val left = s.substring(0, at).trim()
    val right = s.substring(at).trim().trimStart('-', '–', '—').trim()
    return cut(left, max) + cut(right, max)
}
