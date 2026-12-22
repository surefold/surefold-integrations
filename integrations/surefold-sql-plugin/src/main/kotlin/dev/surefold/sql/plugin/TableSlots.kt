package dev.surefold.sql.plugin

/** How the catalog marks a table slot. The runtime writes the table's name over it, at the offset it is given. */
private const val TABLE_SLOT = "{table}"

private const val MISPLACED =
    "a SqlTable hole goes only where a table is named: after from, join, into or update, or in null::"

internal val SLOT = Regex("$HOLE_OPEN\\d+$HOLE_CLOSE")

private const val INTO_SLOT = "writing into a SqlTable needs Scope.Unscoped: the plugin adds no tenant to it"

private const val PREDICATE_OPEN = '\uE002'

private const val PREDICATE_NAMED = '\uE003'

private const val PREDICATE_CLOSE = '\uE004'

private val PREDICATE_MARK = Regex("$PREDICATE_OPEN\\d+$PREDICATE_NAMED|[$PREDICATE_OPEN-$PREDICATE_CLOSE]")

private val TABLE_WORD = setOf("from", "join", "into", "update")

private val STATEMENT_START = setOf("select", "insert", "update", "delete", "with")

/** A table hole while the plugin works on the text: a word no statement can hold, so it is never the author's. */
internal fun tableSlot(number: Int): String = "$HOLE_OPEN$number$HOLE_CLOSE"

/** [text] as the added tenant predicate of table slot [number], marked so its place in the stored text is known. */
internal fun markedPredicate(number: String, text: String): String =
    "$PREDICATE_OPEN$number$PREDICATE_NAMED$text$PREDICATE_CLOSE"

/** The text the catalog stores, and its table slots in the order of the holes. */
internal class Template(val sql: String, val slots: List<TableSlot>)

/** Where a slot starts in the stored text, and the [predicate] added for it, from its qualifier to its end. */
internal class TableSlot(val at: Int, val predicate: IntRange?)

internal fun template(marked: String, count: Int): Template {
    if (count == 0) return Template(marked, emptyList())
    fun stored(at: Int) = unmarked(marked.substring(0, at)).length
    return Template(
        unmarked(marked),
        List(count) { number ->
            val predicate = predicates(marked, number).singleOrNull()
            TableSlot(stored(holeAt(marked, number)), predicate?.let { stored(it.first) until stored(it.last + 1) })
        },
    )
}

/** Marked text as the catalog stores it, which is also how a refusal quotes it. */
internal fun unmarked(text: String): String = text.replace(PREDICATE_MARK, "").replace(SLOT, TABLE_SLOT)

/** Where the author's hole is, and not the same slot naming its table in the predicate the splice added. */
private fun holeAt(marked: String, number: Int): Int =
    Regex("(?<!$PREDICATE_NAMED)${tableSlot(number)}").find(marked)?.range?.first ?: error("table slot $number is lost")

private fun predicates(marked: String, number: Int): List<IntRange> =
    Regex("$PREDICATE_OPEN$number$PREDICATE_NAMED[^$PREDICATE_CLOSE]*$PREDICATE_CLOSE").findAll(marked)
        .map { it.range }.toList()

/** [spliceTenant] for a statement with [count] table holes, refused unless each table it reads got its predicate. */
internal fun spliceTables(tenant: Tenant, marked: String, count: Int): Splice {
    val spliced = spliceTenant(tenant, marked)
    val missed = spliced is Splice.Ready && !(0 until count).all { scoped(spliced.sql, it) }
    return if (missed) Splice.Broken("the tenant predicate cannot be added for a SqlTable hole here") else spliced
}

/** A cast names a type and reads no rows. A predicate that landed in a comment or a string has no token. */
private fun scoped(marked: String, number: Int): Boolean {
    if (marked.substring(0, holeAt(marked, number)).trimEnd().endsWith("::")) return true
    val start = predicates(marked, number).singleOrNull()?.let { marked.indexOf(PREDICATE_NAMED, it.first) + 1 }
    return start != null && tokenize(marked).orEmpty().any { it.start == start }
}

/** Why a statement cannot take its [count] table holes, or null when it can. */
internal fun tableProblem(marked: String, count: Int, unscoped: Boolean): String? = when {
    count == 0 -> null
    !slotsNameTables(marked, count) -> MISPLACED
    unscoped -> null
    writesIntoSlot(marked) -> INTO_SLOT
    else -> misread(marked)?.let { "a tenant statement with a SqlTable hole cannot hold $it" }
}

/** What Postgres reads differently from [tokenize], which could leave the added predicate out of force. */
private fun misread(marked: String): String? {
    val tokens = tokenize(marked).orEmpty()
    return misreadText(marked) ?: when {
        tokens.spans() != tokenize(asPostgresReads(marked)).orEmpty().spans() ->
            "a character past ASCII, other than a letter, in an unquoted name"

        tokens.indices.any { tokens[it].text.lowercase() in KEYWORDS && followsDot(marked, tokens, it) } ->
            "a keyword as a name"

        tokens.zipWithNext().any { (within, group) ->
            within.text.equals("within", true) && group.text.equals("group", true)
        } -> "within group"

        tokens.indices.any { renamesColumns(tokens, it) } -> "a column list on a joined table's alias"

        else -> null
    }
}

private val KEYWORDS = RESERVED + AFTER_WHERE

/** A string, quoted name or comment, where [tokenize] sees one. */
private val LEXEME = Regex("""'(?:[^']++|'')*+'|"[^"]*"|--[^\n]*|/\*[\s\S]*?\*/""")

private val ESCAPE_PREFIX = Regex("(?i)(?<![a-z0-9_])e$")

private fun misreadText(marked: String): String? {
    val found = LEXEME.findAll(marked).toList()
    val strings = found.filter { it.value.startsWith("'") }
    // A string on the next line continues the one before it, and reads escapes if that one does.
    val escapes = strings.any { '\\' in it.value } && strings.any { escapePrefixed(marked, it) }
    if (escapes) return "a backslash beside an E'...' string"
    return found.firstNotNullOfOrNull { misreadComment(it.value) }
}

private fun escapePrefixed(marked: String, string: MatchResult): Boolean =
    ESCAPE_PREFIX.containsMatchIn(marked.substring(0, string.range.first).takeLast(2))

private fun misreadComment(text: String): String? = when {
    text.startsWith("/*") && text.indexOf("/*", 2) > 0 -> "a comment inside a comment"
    text.startsWith("--") && '\r' in text.dropLast(1) -> "a carriage return in a comment"
    else -> null
}

private fun List<Tok>.spans(): List<Pair<Int, Int>> = map { it.start to it.end }

/** Whether [at] is the `offset` of `t.offset`, and not the `from` of `t.* from`. */
private fun followsDot(marked: String, tokens: List<Tok>, at: Int): Boolean {
    val dot = tokens.getOrNull(at - 1)?.takeIf { it.text == "." } ?: return false
    return !marked.substring(dot.end, tokens[at].start).trimStart().startsWith("*")
}

/** Every character past ASCII is part of a name to Postgres, as a letter is to [tokenize]. */
private fun asPostgresReads(marked: String): String {
    val slots = SLOT.findAll(marked).flatMap { listOf(it.range.first, it.range.last) }.toSet()
    return marked.mapIndexed { at, char -> if (char > '\u007F' && at !in slots) 'x' else char }.joinToString("")
}

/** `join orders t (tenant_id, …)`, where the tenant column's name is given to another column. */
private fun renamesColumns(tokens: List<Tok>, at: Int): Boolean {
    if (!tokens[at].text.equals("join", true)) return false
    val table = if (tokens.getOrNull(at + 1)?.text.equals("lateral", true)) at + 2 else at + 1
    val named = generateSequence(table + 1) { it + 2 }.first { tokens.getOrNull(it)?.text != "." }
    val alias = if (tokens.getOrNull(named)?.text.equals("as", true)) named + 1 else named
    val word = tokens.getOrNull(alias) ?: return false
    return word.word && word.text.lowercase() !in RESERVED && tokens.getOrNull(alias + 1)?.text == "("
}

private fun writesIntoSlot(marked: String): Boolean = tokenize(marked).orEmpty()
    .zipWithNext().any { (before, slot) -> slot.text.startsWith(HOLE_OPEN) && before.text.equals("into", true) }

/** Whether all [count] slots of [marked] name a table. One in a string, a quoted name or a comment is no token. */
private fun slotsNameTables(marked: String, count: Int): Boolean {
    val tokens = tokenize(marked) ?: return false
    val slots = tokens.indices.filter { tokens[it].text.startsWith(HOLE_OPEN) }
    // The author's own private-use characters, even in a string, would be written over as a slot: they are counted.
    val forged = marked.count { it == HOLE_OPEN } != count || PREDICATE_MARK.containsMatchIn(marked)
    return slots.size == count && !forged &&
        slots.all { namesTable(marked, tokens, it) }
}

private fun namesTable(sql: String, tokens: List<Tok>, at: Int): Boolean {
    val before = tokens.getOrNull(at - 1) ?: return false
    val gap = sql.substring(before.end, tokens[at].start)
    val word = before.text.lowercase()
    val placed = if (gap.isBlank()) word in TABLE_WORD else word == "null" && gap.trim() == "::"
    return placed && isKeyword(sql, tokens, at - 1, word) && standsAlone(sql, tokens, at, word == "into")
}

/**
 * Whether [word] at [at] opens a table position: `p.into` is a column, `extract(year from …)` and
 * `is distinct from …` take a value, and an `update` that starts no statement is a column or a row lock.
 */
private fun isKeyword(sql: String, tokens: List<Tok>, at: Int, word: String): Boolean {
    val group = (at downTo 0).firstOrNull { tokens[it].text == "(" && tokens[it].depth < tokens[at].depth }
    val start = if (group == null) 0 else group + 1
    val first = tokens[start].text.lowercase()
    val before = tokens.getOrNull(at - 1)?.text?.lowercase()
    return when (word) {
        "from" -> first in STATEMENT_START && before != "distinct" && !followsDot(sql, tokens, at)
        "update" -> at == start || (first == "with" && before == ")")
        else -> !followsDot(sql, tokens, at)
    }
}

/** Text joined to the slot would name something else: another table, a schema's table or a function. */
private fun standsAlone(sql: String, tokens: List<Tok>, at: Int, columns: Boolean): Boolean {
    val touching = sql.getOrNull(tokens[at].end)
    val next = tokens.getOrNull(at + 1)?.text
    return (touching == null || touching.isWhitespace() || touching in ",()") &&
        next != "." && (next != "(" || columns)
}
