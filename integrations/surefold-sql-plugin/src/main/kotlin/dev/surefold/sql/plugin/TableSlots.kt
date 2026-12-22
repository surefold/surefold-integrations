package dev.surefold.sql.plugin

/** How the catalog marks a table slot. The runtime writes the table's name over it, at the offset it is given. */
private const val TABLE_SLOT = "{table}"

private const val MISPLACED =
    "a SqlTable hole goes only where a table is named: after from, join, into or update, or in null::"

internal val SLOT = Regex("$HOLE_OPEN\\d+$HOLE_CLOSE")

private val TABLE_WORD = setOf("from", "join", "into", "update")

internal val STATEMENT_START = setOf("select", "insert", "update", "delete", "with")

/** A table hole while the plugin works on the text: a word no statement can hold, so it is never the author's. */
internal fun tableSlot(number: Int): String = "$HOLE_OPEN$number$HOLE_CLOSE"

/** The text the catalog stores, and where each table slot starts in it, in the order of the holes. */
internal class Template(val sql: String, val slots: List<Int>)

internal fun template(marked: String, count: Int): Template {
    if (count == 0) return Template(marked, emptyList())
    val found = SLOT.findAll(marked).toList()
    val starts = found.runningFold(0) { shift, slot -> shift + TABLE_SLOT.length - slot.value.length }
    return Template(marked.replace(SLOT, TABLE_SLOT), found.zip(starts) { slot, shift -> slot.range.first + shift })
}

/** Why a statement cannot take its [count] table holes, or null when it can. */
internal fun tableProblem(marked: String, count: Int, unscoped: Boolean): String? = when {
    count == 0 -> null
    !unscoped -> "a SqlTable hole needs Scope.Unscoped: the tenant predicate is not added for one"
    !slotsNameTables(marked, count) -> MISPLACED
    else -> null
}

/** Whether all [count] slots of [marked] name a table. One in a string, a quoted name or a comment is no token. */
private fun slotsNameTables(marked: String, count: Int): Boolean {
    val tokens = tokenize(marked) ?: return false
    val slots = tokens.indices.filter { tokens[it].text.startsWith(HOLE_OPEN) }
    // The author's own private-use characters, even in a string, would be written over as a slot: they are counted.
    return slots.size == count && marked.count { it == HOLE_OPEN } == count &&
        slots.all { namesTable(marked, tokens, it) }
}

private fun namesTable(sql: String, tokens: List<Tok>, at: Int): Boolean {
    val before = tokens.getOrNull(at - 1) ?: return false
    val gap = sql.substring(before.end, tokens[at].start)
    val word = before.text.lowercase()
    val placed = if (gap.isBlank()) word in TABLE_WORD else word == "null" && gap.trim() == "::"
    return placed && isKeyword(tokens, at - 1, word) && standsAlone(sql, tokens, at, word == "into")
}

/**
 * Whether [word] at [at] opens a table position: `p.into` is a column, `extract(year from …)` and
 * `is distinct from …` take a value, and an `update` that starts no statement is a column or a row lock.
 */
private fun isKeyword(tokens: List<Tok>, at: Int, word: String): Boolean {
    val group = (at downTo 0).firstOrNull { tokens[it].text == "(" && tokens[it].depth < tokens[at].depth }
    val start = if (group == null) 0 else group + 1
    val first = tokens[start].text.lowercase()
    val before = tokens.getOrNull(at - 1)?.text?.lowercase()
    return when (word) {
        "from" -> first in STATEMENT_START && before != "distinct" && before != "."
        "update" -> at == start || (first == "with" && before == ")")
        else -> before != "."
    }
}

/** Text joined to the slot would name something else: another table, a schema's table or a function. */
private fun standsAlone(sql: String, tokens: List<Tok>, at: Int, columns: Boolean): Boolean {
    val touching = sql.getOrNull(tokens[at].end)
    val next = tokens.getOrNull(at + 1)?.text
    return (touching == null || touching.isWhitespace() || touching in ",()") &&
        next != "." && (next != "(" || columns)
}
