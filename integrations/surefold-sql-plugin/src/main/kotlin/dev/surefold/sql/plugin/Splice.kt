package dev.surefold.sql.plugin

/**
 * The plugin's tenant options: [column] on every tenant table equals [predicate], the SQL that reads the tenant.
 * [untenanted] names the tables with no [column], written as a statement writes them (`users`, `public.plans`); case is
 * ignored. It is a denylist: a table it does not name is spliced, and fails at runtime if it has no [column].
 */
internal class Tenant(val column: String, val predicate: String, untenanted: Collection<String> = emptyList()) {
    val untenanted: Set<String> = untenanted.map { it.lowercase() }.toSet()

    fun scopes(table: String): Boolean = table.lowercase() !in untenanted
}

private const val UNNAMED = "a from or insert target is not a table the plugin can name"

internal const val COLUMN_NUMBER = "an insert into a tenant table gets the tenant as its select's first column, " +
    "so order by, group by and distinct on must name a column, not number it"

/** How much of the item the refusal quotes. */
private const val QUOTED = 40

private val CLAUSE = setOf(
    "where", "group", "order", "limit", "offset", "having", "union", "except", "intersect",
    "window", "for", "fetch", "returning", "set", "values", "select", "from", "into",
)

/** What ends a from list. `set` and `values` never follow one: there they name a column or an alias. */
private val AFTER_FROM = CLAUSE - setOf("set", "values")

private val JOIN_WORD = setOf("join", "inner", "left", "right", "full", "cross", "outer", "natural")

private val SET_WORD = setOf("union", "except", "intersect")

private val RESERVED = CLAUSE + JOIN_WORD + setOf("on", "using", "as")

/**
 * The one `values (…)` tuple of an insert, as offsets of its parentheses, when a batch can repeat it: it holds only
 * placeholders and the tenant call, and nothing but `on conflict` or `returning` follows. Otherwise null, and a batch
 * of the statement runs as a JDBC batch.
 */
internal fun valuesTuple(sql: String, tenant: Tenant?): IntRange? {
    val tokens = tokenize(sql) ?: return null
    val first = tokens.firstOrNull { it.depth == 0 && it.word } ?: return null
    if (!first.isWord("insert")) return null
    val values = findWord(tokens, 0, "values") ?: return null
    val open = tupleOpens(tokens, values + 1, emptyList())?.singleOrNull() ?: return null
    val close = matchingClose(tokens, open) ?: return null
    val placeholders = onlyPlaceholders(sql.substring(tokens[open].end, tokens[close].start), tenant)
    return if (placeholders) tokens[open].start..tokens[close].start else null
}

/** Whether a values tuple holds nothing but placeholders, once the tenant predicate the splice added is set aside. */
private fun onlyPlaceholders(tuple: String, tenant: Tenant?): Boolean {
    val inside = tenant?.let { tuple.replace(it.predicate, "") } ?: tuple
    return inside.all { it == '?' || it == ',' || it.isWhitespace() }
}

/** Whether the statement has a `returning` list of its own; one inside a subquery or a string is not counted. */
internal fun hasReturning(sql: String): Boolean = tokenize(sql)?.any { it.isWord("returning") } ?: false

internal sealed interface Splice {
    class Ready(val sql: String) : Splice

    class Broken(val message: String) : Splice
}

/**
 * Adds `alias.column = predicate` from [tenant] for each real table. A CTE name is not a table.
 * Unscoped text never comes here.
 */
internal fun spliceTenant(tenant: Tenant, sql: String): Splice = spliceDeep(tenant, sql, emptySet())

/**
 * Splices every subquery (`in (select …)`, `exists (…)`, a scalar subquery in a select list or `set`, a derived
 * or lateral table in `from`) and then the statement itself. A CTE body is left to [spliceWith], which knows
 * which names it can see.
 */
private fun spliceDeep(tenant: Tenant, sql: String, ctes: Set<String>): Splice {
    val tokens = tokenize(sql) ?: return Splice.Broken(UNNAMED)
    val visible = ctes + declaredCtes(tokens)
    val unspliced = hiddenQuery(tokens)
        ?: tokens.indices.firstOrNull { escapedName(sql, tokens, it) || renamesTenant(tenant, tokens, it, visible) }
    if (unspliced != null) return unnamed(sql, tokens, unspliced)
    val edits = subqueries(tokens).map { (open, close) ->
        val inner = sql.substring(tokens[open].end, tokens[close].start)
        when (val spliced = spliceDeep(tenant, inner, visible)) {
            is Splice.Broken -> return spliced
            is Splice.Ready -> Replace(tokens[open].end, tokens[close].start, spliced.sql)
        }
    }
    return spliceStatement(tenant, replaceAll(sql, edits), ctes)
}

/** The names a leading `with` declares, so a subquery in its main statement does not splice a CTE as a table. */
private fun declaredCtes(tokens: List<Tok>): Set<String> {
    val first = tokens.firstOrNull { it.depth == 0 && it.word } ?: return emptySet()
    if (!first.isWord("with")) return emptySet()
    val start = if (tokens.getOrNull(1)?.isWord("recursive") == true) 2 else 1
    return readCtes(tokens, start, emptySet(), emptyList())?.names.orEmpty()
}

/** Each outermost `(select …)` or `(with …)`, as open and close token indexes. CTE bodies are not subqueries. */
private fun subqueries(tokens: List<Tok>): List<Pair<Int, Int>> =
    tokens.indices.fold(emptyList<Pair<Int, Int>>() to emptyList<Pair<Int, Int>>()) { (kept, skipped), index ->
        val token = tokens[index]
        val next = tokens.getOrNull(index + 1)
        val opensQuery = token.text == "(" && !token.word && next != null && next.word &&
            next.keyword in QUERY_START
        val inside = (kept + skipped).any { (open, close) -> index in open..close }
        val close = if (opensQuery && !inside) matchingClose(tokens, index) else null
        when {
            close == null -> kept to skipped
            isCteBody(tokens, index) -> kept to (skipped + (index to close))
            else -> (kept + (index to close)) to skipped
        }
    }.first

/**
 * A query that no splice reaches: a `select` in parentheses that open with something else, such as the second arm of
 * `((select …) union select …)`, or the command `table a`.
 */
private fun hiddenQuery(tokens: List<Tok>): Int? = tokens.indices.firstOrNull { at ->
    val token = tokens[at]
    when (token.keyword) {
        "select" -> token.depth > 0 && groupStart(tokens, at)?.keyword !in STATEMENT_START
        "table" -> tokens.getOrNull(at + 1)?.word == true && tokens.getOrNull(at - 1)?.keyword != "as"
        else -> false
    }
}

/** `U&"…"`, whose escapes can spell the name of any table or column. */
private fun escapedName(sql: String, tokens: List<Tok>, at: Int): Boolean =
    tokens[at].text.equals("u", ignoreCase = true) && sql.startsWith("&\"", tokens[at].end)

/** `join a t (tenant_id, b)` gives the tenant column's name to another column of a table that is scoped by it. */
private fun renamesTenant(tenant: Tenant, tokens: List<Tok>, at: Int, ctes: Set<String>): Boolean {
    val table = tokens.getOrNull(at + 1)
    if (!tokens[at].isWord("join") || table == null || table.keyword == "lateral") return false
    val dotted = readDotted(tokens, table.text, at + 2)
    val alias = readAlias(tokens, dotted.cursor) as? Alias.Ready ?: return false
    val listed = alias.name != null && tokens.getOrNull(alias.cursor)?.text == "("
    val close = if (listed && stored(tenant, dotted.text, ctes)) matchingClose(tokens, alias.cursor) else null
    return close != null && (alias.cursor + 1 until close).any {
        tokens[it].text.removeSurrounding("\"").equals(tenant.column, ignoreCase = true)
    }
}

/** The first token inside the parentheses around [at]. */
private fun groupStart(tokens: List<Tok>, at: Int): Tok? {
    val open = (at downTo 0).firstOrNull { tokens[it].text == "(" && tokens[it].depth < tokens[at].depth }
    return open?.let { tokens[it + 1] }
}

private val QUERY_START = setOf("select", "with")

private fun isCteBody(tokens: List<Tok>, open: Int): Boolean {
    val before = tokens.getOrNull(open - 1) ?: return false
    // Not the `materialized` of `as materialized (…)`, which is a column's name too: [readCtes] refuses that form.
    return before.word && before.keyword == "as"
}

private fun spliceStatement(tenant: Tenant, sql: String, ctes: Set<String>): Splice {
    val tokens = tokenize(sql) ?: return Splice.Broken(UNNAMED)
    val keyword = tokens.firstOrNull { it.depth == 0 && it.word } ?: return Splice.Broken(UNNAMED)
    return when (keyword.keyword) {
        "select" -> spliceSelect(tenant, sql, tokens, ctes)
        "update" -> spliceUpdate(tenant, sql, tokens, ctes)
        "delete" -> spliceDelete(tenant, sql, tokens, ctes)
        "insert" -> spliceUpsert(tenant, sql, tokens, ctes)
        "with" -> spliceWith(tenant, sql, tokens, ctes)
        else -> Splice.Broken(UNNAMED)
    }
}

/** [keyword] is a word in lower case, or empty for a name such as the `offset` of `t.offset`. */
internal class Tok(
    val text: String,
    val start: Int,
    val end: Int,
    val depth: Int,
    val word: Boolean,
    val keyword: String = "",
)

internal fun tokenize(sql: String): List<Tok>? = readTokens(sql, 0, 0, emptyList())

private class Step(val index: Int, val depth: Int, val tokens: List<Tok>)

private tailrec fun readTokens(sql: String, index: Int, depth: Int, acc: List<Tok>): List<Tok>? {
    if (index >= sql.length) return if (depth == 0) acc else null
    val step = tokenAt(sql, index, depth, acc) ?: return null
    return readTokens(sql, step.index, step.depth, step.tokens)
}

private fun tokenAt(sql: String, index: Int, depth: Int, acc: List<Tok>): Step? {
    val char = sql[index]
    return when {
        SLOT.matchesAt(sql, index) -> slot(sql, index, depth, acc)
        PREDICATE_MARK.matchesAt(sql, index) -> Step(sql.indexOf(PREDICATE_NAMED, index) + 1, depth, acc)
        startsWord(char) -> word(sql, index, depth, acc)
        char.isWhitespace() -> Step(index + 1, depth, acc)
        char.isDigit() -> Step(numberEnd(sql, index), depth, acc)
        isLineComment(sql, index) -> Step(lineCommentEnd(sql, index), depth, acc)
        isBlockComment(sql, index) -> blockComment(sql, index, depth, acc)
        char == '\'' || char == '"' -> quoted(sql, index, char, depth, acc)
        char == '(' -> Step(index + 1, depth + 1, acc + Tok("(", index, index + 1, depth, false))
        char == ')' -> closeParen(index, depth, acc)
        char == ',' || char == '.' -> punct(sql, index, depth, acc)
        else -> Step(index + 1, depth, acc)
    }
}

/** Postgres reads every character past ASCII as part of a name, a no-break space too. */
private fun startsWord(char: Char): Boolean =
    char.isLetter() || char == '_' || char > LAST_ASCII

private const val LAST_ASCII = '\u007F'

/** A number, `1_000` and `1.5e-3` included. A letter after it starts a word, as before Postgres 15. */
private val NUMBER = Regex("""\d[\d_]*(?:\.[\d_]*)?(?:[eE][+-]?\d+)?""")

private fun numberEnd(sql: String, index: Int): Int = NUMBER.matchAt(sql, index)?.range?.last?.plus(1) ?: (index + 1)

private fun isLineComment(sql: String, index: Int): Boolean = sql[index] == '-' && sql.getOrNull(index + 1) == '-'

private fun lineCommentEnd(sql: String, index: Int): Int {
    val end = sql.indexOfAny(charArrayOf('\n', '\r'), index)
    return if (end < 0) sql.length else end
}

private fun isBlockComment(sql: String, index: Int): Boolean = sql[index] == '/' && sql.getOrNull(index + 1) == '*'

private fun blockComment(sql: String, index: Int, depth: Int, acc: List<Tok>): Step? {
    val end = blockCommentEnd(sql, index + 2, 1) ?: return null
    return Step(end, depth, acc)
}

/** Block comments nest in Postgres. Null when one of the [open] comments never closes. */
private tailrec fun blockCommentEnd(sql: String, index: Int, open: Int): Int? = when {
    open == 0 -> index
    index >= sql.length -> null
    sql.startsWith("*/", index) -> blockCommentEnd(sql, index + 2, open - 1)
    sql.startsWith("/*", index) -> blockCommentEnd(sql, index + 2, open + 1)
    else -> blockCommentEnd(sql, index + 1, open)
}

private fun quoted(sql: String, index: Int, quote: Char, depth: Int, acc: List<Tok>): Step? {
    val escapes = quote == '\'' && isEscapeString(sql, index, acc)
    val end = (if (escapes) escapeStringEnd(sql, index + 1) else endQuote(sql, index + 1, quote)) ?: return null
    val tokens = if (quote == '"') acc + Tok(sql.substring(index, end), index, end, depth, true) else acc
    return Step(end, depth, tokens)
}

/** `E'…'`, where a backslash escapes a quote that [endQuote] would end the string at. */
private fun isEscapeString(sql: String, index: Int, acc: List<Tok>): Boolean =
    acc.lastOrNull()?.let { it.end == index && sql.substring(it.start, index).equals("e", true) } ?: false

/** A string after nothing but space and comments continues the one before it, escapes included. */
private tailrec fun escapeStringEnd(sql: String, index: Int): Int? {
    if (index >= sql.length) return null
    if (sql[index] == '\\' || sql.startsWith("''", index)) return escapeStringEnd(sql, index + 2)
    if (sql[index] != '\'') return escapeStringEnd(sql, index + 1)
    val next = gapEnd(sql, index + 1)
    return if (sql.getOrNull(next) == '\'') escapeStringEnd(sql, next + 1) else index + 1
}

/** Where the space and comments at [index] end. */
private tailrec fun gapEnd(sql: String, index: Int): Int = when {
    index >= sql.length -> sql.length
    isLineComment(sql, index) -> gapEnd(sql, lineCommentEnd(sql, index))
    isBlockComment(sql, index) -> gapEnd(sql, blockCommentEnd(sql, index + 2, 1) ?: sql.length)
    sql[index].isWhitespace() && sql[index] <= LAST_ASCII -> gapEnd(sql, index + 1)
    else -> index
}

private fun closeParen(index: Int, depth: Int, acc: List<Tok>): Step? {
    if (depth == 0) return null
    return Step(index + 1, depth - 1, acc + Tok(")", index, index + 1, depth, false))
}

private fun punct(sql: String, index: Int, depth: Int, acc: List<Tok>): Step =
    Step(index + 1, depth, acc + Tok(sql[index].toString(), index, index + 1, depth, false))

private fun word(sql: String, index: Int, depth: Int, acc: List<Tok>): Step {
    val end = wordEnd(sql, index + 1)
    val text = sql.substring(index, end)
    val keyword = if (opensNoClause(sql, acc, index, end)) "" else text.lowercase()
    return Step(end, depth, acc + Tok(text, index, end, depth, true, keyword))
}

/** The word of `t.offset`, `within group (order by …)` or `is distinct from b`. Not `id as distinct from a`. */
private fun opensNoClause(sql: String, acc: List<Tok>, index: Int, end: Int): Boolean {
    val before = acc.lastOrNull()?.takeIf { gapEnd(sql, it.end) == index } ?: return false
    val word = sql.substring(index, end).lowercase()
    return before.text == "." ||
        (before.keyword == "within" && word == "group" && sql.getOrNull(gapEnd(sql, end)) == '(') ||
        (before.keyword == "distinct" && word == "from" && comparesDistinct(sql, acc))
}

/** Whether the `distinct` that ends [acc] is the operator's: `is distinct` or `is not distinct`. */
private fun comparesDistinct(sql: String, acc: List<Tok>): Boolean {
    val words = acc.dropLast(1).let { if (it.lastOrNull()?.keyword == "not") it.dropLast(1) else it }
    val operator = acc.drop((words.size - 1).coerceAtLeast(0))
    return operator.first().keyword == "is" && operator.zipWithNext().all { (a, b) -> gapEnd(sql, a.end) == b.start }
}

/** A [tableSlot], read as one word. */
private fun slot(sql: String, index: Int, depth: Int, acc: List<Tok>): Step {
    val end = sql.indexOf(HOLE_CLOSE, index) + 1
    return Step(end, depth, acc + Tok(sql.substring(index, end), index, end, depth, true))
}

private tailrec fun endQuote(sql: String, index: Int, quote: Char): Int? {
    if (index >= sql.length) return null
    if (sql[index] != quote) return endQuote(sql, index + 1, quote)
    return if (sql.getOrNull(index + 1) == quote) endQuote(sql, index + 2, quote) else index + 1
}

private tailrec fun wordEnd(sql: String, index: Int): Int = when {
    index >= sql.length || SLOT.matchesAt(sql, index) -> index
    sql[index].isDigit() || startsWord(sql[index]) -> wordEnd(sql, index + 1)
    else -> index
}

private fun spliceSelect(tenant: Tenant, sql: String, tokens: List<Tok>, ctes: Set<String>): Splice {
    val cut = tokens.indexOfFirst { it.depth == 0 && it.word && it.keyword in SET_WORD }
    if (cut >= 0) return spliceArms(tenant, sql, tokens, cut, ctes)
    return spliceOneSelect(tenant, sql, tokens, ctes)
}

private fun spliceArms(tenant: Tenant, sql: String, tokens: List<Tok>, cut: Int, ctes: Set<String>): Splice {
    val keyword = tokens[cut]
    // Not a label, as in `select a.id as union, delete from b`.
    val right = afterSetWord(tokens, cut)?.takeIf { tokens[it].isWord("select") } ?: return unnamed(sql, tokens, cut)
    val leftSql = sql.substring(0, keyword.start)
    val leftTokens = tokenize(leftSql) ?: return Splice.Broken(UNNAMED)
    val left = when (val spliced = spliceOneSelect(tenant, leftSql, leftTokens, ctes)) {
        is Splice.Broken -> return spliced
        is Splice.Ready -> spliced.sql
    }
    val rightSql = sql.substring(tokens[right].start)
    val rest = when (val spliced = spliceStatement(tenant, rightSql, ctes)) {
        is Splice.Broken -> return spliced
        is Splice.Ready -> spliced.sql
    }
    val gap = if (left.isNotEmpty() && !left.last().isWhitespace()) " " else ""
    return Splice.Ready(left + gap + sql.substring(keyword.start, tokens[right].start) + rest)
}

/** The refusal for an item the plugin cannot name, quoting the statement from where that item starts. */
private fun unnamed(sql: String, tokens: List<Tok>, at: Int): Splice.Broken {
    val start = tokens.getOrNull(at)?.start ?: return Splice.Broken(UNNAMED)
    val rest = unmarked(sql.substring(start)).replace(Regex("""\s+"""), " ")
    val quoted = if (rest.length > QUOTED) rest.take(QUOTED) + "..." else rest
    return Splice.Broken("$UNNAMED: $quoted")
}

private fun afterSetWord(tokens: List<Tok>, cut: Int): Int? {
    val next = tokens.getOrNull(cut + 1) ?: return null
    val start = if (next.isWord("all")) cut + 2 else cut + 1
    return start.takeIf { tokens.getOrNull(it) != null }
}

private fun spliceOneSelect(tenant: Tenant, sql: String, tokens: List<Tok>, ctes: Set<String>): Splice {
    val from = findWord(tokens, 0, "from") ?: return Splice.Ready(sql)
    return when (val parsed = parseFromList(tokens, from + 1)) {
        is FromParse.Broken -> unnamed(sql, tokens, parsed.at)

        is FromParse.Ready -> {
            val names = parsed.names.stored(tenant, ctes)
            if (names.isEmpty()) {
                Splice.Ready(sql)
            } else {
                val edits = scopedEdits(tenant, sql, names) { inner ->
                    predicateEdit(tenant, sql, tokens, parsed.cursor, inner)
                }
                Splice.Ready(apply(sql, edits))
            }
        }
    }
}

private fun spliceUpdate(tenant: Tenant, sql: String, tokens: List<Tok>, ctes: Set<String>): Splice {
    val set = findWord(tokens, 0, "set") ?: return Splice.Broken(UNNAMED)
    val target = parseItem(tokens, 1)
    if (target !is Item.Ready || target.cursor != set || target.name.function) return unnamed(sql, tokens, 1)
    val from = findWord(tokens, set + 1, "from")
    val extra = if (from == null) {
        FromParse.Ready(emptyList(), set + 1)
    } else {
        parseFromList(tokens, from + 1)
    }
    val parsed = when (extra) {
        is FromParse.Broken -> return unnamed(sql, tokens, extra.at)
        is FromParse.Ready -> extra
    }
    if (stopsAtSet(tokens, parsed.cursor)) return Splice.Broken(UNNAMED)
    val names = (listOf(target.name).stored(tenant, emptySet()) + parsed.names.stored(tenant, ctes))
    if (names.isEmpty()) return Splice.Ready(sql)
    val where = findWord(tokens, set + 1, "where")
    val edits = scopedEdits(tenant, sql, names) { inner ->
        if (where != null) {
            afterWhere(tenant, sql, tokens, where, inner)
        } else {
            listOf(beforeClause(tenant, sql, updateInsertAt(sql, tokens, from, parsed.cursor), inner))
        }
    }
    return Splice.Ready(apply(sql, edits))
}

private fun updateInsertAt(sql: String, tokens: List<Tok>, from: Int?, fromCursor: Int): Int {
    if (from != null) return clauseStart(sql, tokens, fromCursor)
    val returning = findWord(tokens, 0, "returning")
    return if (returning == null) sql.length else tokens[returning].start
}

private fun spliceDelete(tenant: Tenant, sql: String, tokens: List<Tok>, ctes: Set<String>): Splice {
    val from = findWord(tokens, 0, "from") ?: return Splice.Broken(UNNAMED)
    val target = parseItem(tokens, from + 1)
    if (target !is Item.Ready || target.name.function) return unnamed(sql, tokens, from + 1)
    val using = tokens.getOrNull(target.cursor)
    val extra = if (using != null && using.isWord("using")) {
        parseFromList(tokens, target.cursor + 1)
    } else {
        FromParse.Ready(emptyList(), target.cursor)
    }
    val parsed = when (extra) {
        is FromParse.Broken -> return unnamed(sql, tokens, extra.at)
        is FromParse.Ready -> extra
    }
    // `delete from a values using b`: the alias would hide the using list.
    val after = tokens.getOrNull(parsed.cursor)
    if (after != null && after.keyword !in AFTER_DELETE_LIST) return unnamed(sql, tokens, parsed.cursor)
    val names = (listOf(target.name).stored(tenant, emptySet()) + parsed.names.stored(tenant, ctes))
    if (names.isEmpty()) return Splice.Ready(sql)
    val edits = scopedEdits(tenant, sql, names) { inner -> predicateEdit(tenant, sql, tokens, parsed.cursor, inner) }
    return Splice.Ready(apply(sql, edits))
}

private val AFTER_DELETE_LIST = setOf("where", "returning")

/** An insert, whose `do update` first gets the predicate: the row it conflicts with can be another tenant's. */
private fun spliceUpsert(tenant: Tenant, sql: String, tokens: List<Tok>, ctes: Set<String>): Splice {
    val action = onConflictAt(tokens, 0)?.let { findWord(tokens, it, "do") }?.plus(1)
    if (action == null || tokens.getOrNull(action).isWord("nothing")) return spliceInsert(tenant, sql, tokens, ctes)
    val target = findWord(tokens, 0, "into")?.let { parseItem(tokens, it + 1, columnList = true) } as? Item.Ready
    val updates = tokens.getOrNull(action).isWord("update") && tokens.getOrNull(action + 1).isWord("set")
    if (target == null || !updates) return unnamed(sql, tokens, action)
    val own = listOf(target.name).stored(tenant, emptySet())
    // In a do update, excluded is the row that was not inserted.
    if (own.any { folded(it.qualifier) == "excluded" }) return unnamed(sql, tokens, 0)
    val guarded = if (own.isEmpty()) sql else apply(sql, conflictEdits(tenant, sql, tokens, action + 1, own))
    return spliceInsert(tenant, guarded, tokenize(guarded).orEmpty(), ctes)
}

/** The predicate in the `where` of the `do update set` whose `set` is at [set], before any `returning`. */
private fun conflictEdits(
    tenant: Tenant,
    sql: String,
    tokens: List<Tok>,
    set: Int,
    own: List<Named>,
): List<Pair<Int, String>> {
    val end = findWord(tokens, set, "returning") ?: tokens.size
    val where = findWord(tokens, set, "where")?.takeIf { it < end } ?: end
    return predicateEdit(tenant, sql, tokens, where, own)
}

private fun spliceInsert(tenant: Tenant, sql: String, tokens: List<Tok>, ctes: Set<String>): Splice {
    val into = findWord(tokens, 0, "into") ?: return Splice.Broken(UNNAMED)
    val target = parseItem(tokens, into + 1, columnList = true)
    if (target !is Item.Ready) return Splice.Broken(UNNAMED)
    val open = tokens.getOrNull(target.cursor)
    if (open == null || open.text != "(" || open.depth != 0) return Splice.Broken(UNNAMED)
    val close = matchingClose(tokens, target.cursor) ?: return Splice.Broken(UNNAMED)
    val values = insertValues(tokens, close + 1)
    if (!tenant.scopes(target.name.table)) return spliceUntenantedInsert(tenant, sql, tokens, ctes, close + 1)
    if (values != null) return spliceValues(tenant, sql, tokens, open.end, tokens[close].start, values)
    val select = insertQuery(tokens, close + 1) ?: return Splice.Broken(UNNAMED)
    return spliceInsertSelect(tenant, sql, tokens, ctes, target.cursor, close, select)
}

private fun spliceValues(
    tenant: Tenant,
    sql: String,
    tokens: List<Tok>,
    openEnd: Int,
    closeStart: Int,
    values: Int,
): Splice {
    val tuples = tupleOpens(tokens, values + 1, emptyList()) ?: return Splice.Broken(UNNAMED)
    if (tuples.isEmpty()) return Splice.Broken(UNNAMED)
    val columns = insertAt(openEnd, sql, closeStart, tenant.column)
    val rows = tuples.map { index ->
        val end = matchingClose(tokens, index) ?: return Splice.Broken(UNNAMED)
        insertAt(tokens[index].end, sql, tokens[end].start, tenant.predicate)
    }
    return Splice.Ready(apply(sql, listOf(columns) + rows))
}

private fun spliceInsertSelect(
    tenant: Tenant,
    sql: String,
    tokens: List<Tok>,
    ctes: Set<String>,
    open: Int,
    close: Int,
    select: Int,
): Splice {
    val conflict = onConflictAt(tokens, select)
    // Only one arm of a union would get the tenant.
    val arm = (close until (conflict ?: tokens.size)).firstOrNull { stopsAtSet(tokens, it) }
    if (arm != null) return unnamed(sql, tokens, arm)
    val openEnd = tokens[open].end
    val closeStart = tokens[close].start
    val start = tokens[select].start
    // Before the space that parts the select from its on conflict: an added where goes before it, not after.
    val conflictAt = if (conflict == null) null else tokens[conflict].start
    val selectEnd = if (conflictAt == null) sql.length else start + sql.substring(start, conflictAt).trimEnd().length
    val selectSql = sql.substring(start, selectEnd)
    val valued = when (val spliced = spliceStatement(tenant, selectSql, ctes)) {
        is Splice.Broken -> return spliced
        is Splice.Ready -> prependSelectItem(tenant, spliced.sql)
    }
    // The tenant in front would shift the column a number names.
    if (numbersColumn(selectSql)) return Splice.Broken(COLUMN_NUMBER)
    val column = if (sql.substring(openEnd, closeStart).isBlank()) tenant.column else "${tenant.column}, "
    val withColumn = sql.substring(0, openEnd) + column + sql.substring(openEnd)
    val shift = column.length
    val at = start + shift
    val end = selectEnd + shift
    return Splice.Ready(withColumn.substring(0, at) + valued + withColumn.substring(end))
}

/** An insert into an untenanted table gets no tenant column, but the tables its select reads are still scoped. */
private fun spliceUntenantedInsert(
    tenant: Tenant,
    sql: String,
    tokens: List<Tok>,
    ctes: Set<String>,
    afterColumns: Int,
): Splice {
    val values = insertValues(tokens, afterColumns)
    if (values != null) {
        val end = findWord(tokens, values, "returning") ?: tokens.size
        val query = (values until end).firstOrNull { stopsAtSet(tokens, it) && !armIsScoped(tokens, it) }
            ?: return Splice.Ready(sql)
        return unnamed(sql, tokens, query)
    }
    val select = insertQuery(tokens, afterColumns) ?: return Splice.Broken(UNNAMED)
    val start = tokens[select].start
    val conflict = onConflictAt(tokens, select)?.let { tokens[it].start } ?: sql.length
    // Before any trailing space, as in afterWhere: an added where goes before the space, not after it.
    val end = start + sql.substring(start, conflict).trimEnd().length
    return when (val spliced = spliceStatement(tenant, sql.substring(start, end), ctes)) {
        is Splice.Broken -> spliced
        is Splice.Ready -> Splice.Ready(sql.substring(0, start) + spliced.sql + sql.substring(end))
    }
}

/** Whether the arm after the set word at [cut] is `values`, or a `(select …)` that [spliceDeep] scoped. */
private fun armIsScoped(tokens: List<Tok>, cut: Int): Boolean {
    val arm = afterSetWord(tokens, cut) ?: return false
    if (tokens[arm].isWord("values")) return true
    val inner = tokens.getOrNull(arm + 1) ?: return false
    return tokens[arm].symbol("(") && inner.word && inner.keyword == "select"
}

/** An insert's own `values`: not one in a later arm of its `select`, nor one after a `with`, which nothing splices. */
private fun insertValues(tokens: List<Tok>, from: Int): Int? {
    val query = listOfNotNull(findWord(tokens, from, "select"), findWord(tokens, from, "with")).minOrNull()
    return findWord(tokens, from, "values")?.takeIf { query == null || it < query }
}

/** Where the query an insert reads starts: its `select`, or the `with` before it. */
private fun insertQuery(tokens: List<Tok>, from: Int): Int? {
    val select = findWord(tokens, from, "select") ?: return null
    return findWord(tokens, from, "with")?.takeIf { it < select } ?: select
}

/** The insert's own `on conflict`, which a `do` and its action follow. `join a on conflict` names a column. */
private fun onConflictAt(tokens: List<Tok>, from: Int): Int? {
    val action = (from until tokens.size).lastOrNull { at ->
        tokens[at].isWord("do") && (at == tokens.lastIndex || tokens[at + 1].keyword in CONFLICT_ACTION)
    } ?: return null
    return (from until action).lastOrNull { tokens[it].isWord("on") && tokens[it + 1].isWord("conflict") }
}

/** `do select` is refused, but found, so that it is not taken for a column's name. */
private val CONFLICT_ACTION = setOf("nothing", "update", "select")

private fun prependSelectItem(tenant: Tenant, sql: String): String {
    val tokens = tokenize(sql).orEmpty()
    val select = findWord(tokens, 0, "select") ?: return sql
    val at = tokens[distinctEnd(sql, tokens, select)].end
    return sql.substring(0, at) + " ${tenant.predicate}," + sql.substring(at)
}

/** Whether a select's `order by`, `group by` or `distinct on` has a column's number. A window's never does. */
private fun numbersColumn(sql: String): Boolean {
    val tokens = tokenize(sql).orEmpty()
    val select = findWord(tokens, 0, "select") ?: return false
    val by = (select + 1 until tokens.size).filter { at ->
        tokens[at].isWord("by") && (tokens[at - 1].isWord("order") || tokens[at - 1].isWord("group"))
    }
    val on = distinctEnd(sql, tokens, select).takeIf { tokens[it].text == ")" }?.let { select + DISTINCT_ON }
    return (by + listOfNotNull(on)).any { numbersItem(sql, tokens, it) }
}

/** From `select` to the parenthesis of `distinct on (`. */
private const val DISTINCT_ON = 3

/** Whether the list that starts after [open], a `by` or a parenthesis, has an item that is a column's number. */
private fun numbersItem(sql: String, tokens: List<Tok>, open: Int): Boolean {
    val inside = tokens[open].text == "("
    val depth = if (inside) tokens[open].depth + 1 else tokens[open].depth
    val end = (if (inside) matchingClose(tokens, open) else findWord(tokens, open, "returning")) ?: tokens.size
    val commas = (open + 1 until end).filter { tokens[it].text == "," && tokens[it].depth == depth }
    return (listOf(open) + commas).any { startsWithNumber(sql, tokens, it) }
}

/** `1`, `(1)` and `rollup (1)` are a column's number after the token at [before]. `1 + 0` and `1::int` are not. */
private fun startsWithNumber(sql: String, tokens: List<Tok>, before: Int): Boolean {
    val start = gapEnd(sql, tokens[before].end)
    if (sql.getOrNull(start)?.isDigit() == true) {
        val after = sql.getOrNull(gapEnd(sql, wordEnd(sql, start)))
        return after == null || after in ",);" || startsWord(after)
    }
    val next = tokens.getOrNull(before + 1)?.takeIf { it.start == start } ?: return false
    return when {
        next.text == "(" -> tokens.getOrNull(before + 2)?.keyword != "select" && numbersItem(sql, tokens, before + 1)
        next.keyword in GROUPING -> startsWithNumber(sql, tokens, before + 1)
        else -> false
    }
}

private val GROUPING = setOf("distinct", "all", "rollup", "cube", "grouping", "sets")

/** The last token of `select distinct on (…)`, `select distinct` or `select all` at [select], or [select] itself. */
private fun distinctEnd(sql: String, tokens: List<Tok>, select: Int): Int {
    // Not the `all` of `select 3 = all (…)`: numbers and operators give no token.
    val next = tokens.getOrNull(select + 1)?.takeIf { gapEnd(sql, tokens[select].end) == it.start }
    if (next.isWord("all")) return select + 1
    if (!next.isWord("distinct")) return select
    val on = findWord(tokens, select + 2, "on")?.takeIf { it == select + 2 }
    return on?.let { matchingClose(tokens, it + 1) } ?: (select + 1)
}

private fun spliceWith(tenant: Tenant, sql: String, tokens: List<Tok>, ctes: Set<String>): Splice {
    val recursive = tokens.getOrNull(1)?.isWord("recursive") == true
    val start = if (recursive) 2 else 1
    val parsed = readCtes(tokens, start, ctes, emptyList()) ?: return Splice.Broken(UNNAMED)
    val main = tokens.getOrNull(parsed.cursor) ?: return Splice.Broken(UNNAMED)
    val mainSql = when (val spliced = spliceStatement(tenant, sql.substring(main.start), parsed.names)) {
        is Splice.Broken -> return spliced
        is Splice.Ready -> spliced.sql
    }
    val bodies = parsed.bodies.map { body ->
        val inner = sql.substring(body.contentStart, body.contentEnd)
        val text = when (val spliced = spliceDeep(tenant, inner, if (recursive) parsed.names else body.visible)) {
            is Splice.Broken -> return spliced
            is Splice.Ready -> spliced.sql
        }
        Replace(body.contentStart, body.contentEnd, text)
    }
    return Splice.Ready(replaceAll(sql, bodies + Replace(main.start, sql.length, mainSql)))
}

private class CteBody(val contentStart: Int, val contentEnd: Int, val visible: Set<String>)

private class CteList(val bodies: List<CteBody>, val names: Set<String>, val cursor: Int)

private class Replace(val start: Int, val end: Int, val text: String)

private tailrec fun readCtes(tokens: List<Tok>, cursor: Int, names: Set<String>, acc: List<CteBody>): CteList? {
    val name = tokens.getOrNull(cursor)?.takeIf { it.word && it.depth == 0 && !isReserved(it) } ?: return null
    val open = openAfterAs(tokens, skipParen(tokens, cursor + 1)) ?: return null
    val close = matchingClose(tokens, open) ?: return null
    val body = CteBody(tokens[open].end, tokens[close].start, names)
    val next = close + 1
    val comma = tokens.getOrNull(next)
    return if (comma != null && comma.symbol(",")) {
        readCtes(tokens, next + 1, names + name.text, acc + body)
    } else {
        CteList(acc + body, names + name.text, next)
    }
}

/** The index of the `(` after `as` at [at], or null when [at] is not `as (`. */
private fun openAfterAs(tokens: List<Tok>, at: Int): Int? {
    val open = tokens.getOrNull(at + 1)
    val opens = tokens.getOrNull(at)?.isWord("as") == true && open != null && open.text == "(" && open.depth == 0
    return if (opens) at + 1 else null
}

private fun skipParen(tokens: List<Tok>, cursor: Int): Int {
    val token = tokens.getOrNull(cursor) ?: return cursor
    if (token.text != "(" || token.depth != 0) return cursor
    val close = matchingClose(tokens, cursor) ?: return cursor
    return close + 1
}

private fun replaceAll(sql: String, edits: List<Replace>): String =
    edits.sortedByDescending { it.start }.fold(sql) { text, edit ->
        text.substring(0, edit.start) + edit.text + text.substring(edit.end)
    }

private fun insertAt(at: Int, sql: String, close: Int, text: String): Pair<Int, String> {
    val empty = sql.substring(at, close).isBlank()
    return at to if (empty) text else "$text, "
}

private fun predicateEdit(
    tenant: Tenant,
    sql: String,
    tokens: List<Tok>,
    cursor: Int,
    names: List<Named>,
): List<Pair<Int, String>> {
    val token = tokens.getOrNull(cursor)
    return if (token != null && token.isWord("where")) {
        afterWhere(tenant, sql, tokens, cursor, names)
    } else {
        listOf(beforeClause(tenant, sql, clauseStart(sql, tokens, cursor), names))
    }
}

/**
 * The predicate goes first, and `and` binds tighter than `or`: a condition with a top-level `or` is parenthesised,
 * or its second arm would match rows of any tenant. No other operator binds looser than `and`, so the rest stay bare.
 */
private fun afterWhere(
    tenant: Tenant,
    sql: String,
    tokens: List<Tok>,
    where: Int,
    names: List<Named>,
): List<Pair<Int, String>> {
    val end = tokens.indices.firstOrNull { it > where && endsWhere(tokens[it]) }
    val alternatives = (where + 1 until (end ?: tokens.size)).any { tokens[it].isWord("or") }
    if (!alternatives) return listOf(tokens[where].end to " ${predicate(tenant, names)} and")
    val close = when {
        end != null -> tokens[end].start to ") "

        sql.substring(tokens[where].end).contains("--") -> sql.length to "\n)"

        // Before any trailing space: an insert's select is spliced apart from the `on conflict` that follows it.
        else -> sql.trimEnd().length to ")"
    }
    return listOf(tokens[where].end to " ${predicate(tenant, names)} and (", close)
}

/** A where's condition runs to the next of these at its own depth; `from` is not one (`is distinct from`). */
private val AFTER_WHERE = setOf(
    "group", "having", "window", "order", "limit", "offset", "fetch", "for", "returning", "union", "except",
    "intersect",
)

private fun endsWhere(token: Tok): Boolean = token.depth == 0 && token.word && token.keyword in AFTER_WHERE

private fun beforeClause(tenant: Tenant, sql: String, at: Int, names: List<Named>): Pair<Int, String> {
    val lead = when {
        at == sql.length && endsInLineComment(sql) -> "\n"
        at > 0 && !sql[at - 1].isWhitespace() -> " "
        else -> ""
    }
    val trail = if (at < sql.length && !sql[at].isWhitespace()) " " else ""
    return at to "${lead}where ${predicate(tenant, names)}$trail"
}

/** Whether a word added at the end of [sql] would be commented out: the tokenizer does not see it. */
private fun endsInLineComment(sql: String): Boolean = tokenize("$sql x")?.lastOrNull()?.end != sql.length + 2

private fun clauseStart(sql: String, tokens: List<Tok>, cursor: Int): Int =
    tokens.getOrNull(cursor)?.start ?: sql.length

private fun predicate(tenant: Tenant, names: List<Named>): String =
    names.joinToString(" and ") { name ->
        val text = "${name.qualifier}.${tenant.column} = ${tenant.predicate}"
        if (SLOT.matches(name.table)) markedPredicate(name.table.drop(1).dropLast(1), text) else text
    }

private fun List<Named>.stored(tenant: Tenant, ctes: Set<String>): List<Named> = filter { name ->
    !name.function && stored(tenant, name.table, ctes)
}

/** Whether [table] is a tenant's table, and not one of the [ctes]. */
private fun stored(tenant: Tenant, table: String, ctes: Set<String>): Boolean =
    tenant.scopes(table) && ctes.none { folded(it) == folded(table) }

/** Postgres folds an unquoted name, and only its ASCII letters. */
private fun folded(name: String): String =
    if (name.startsWith("\"")) name else name.map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString("")

private fun stopsAtSet(tokens: List<Tok>, cursor: Int): Boolean {
    val token = tokens.getOrNull(cursor) ?: return false
    return token.word && token.depth == 0 && token.keyword in SET_WORD
}

/**
 * [function] marks a from item with no `tenant_id` of its own, so nothing is spliced for it here: a set-returning
 * function such as `unnest(?)`, or a derived table, whose own tables [spliceDeep] scoped inside it.
 * [on] is set for the table a left join may leave null: its predicate goes in that join's `on`, not `where`. */
private class Named(val table: String, val qualifier: String, val on: OnSpan? = null, val function: Boolean = false)

/** [onEnd] is where the `on` keyword ends; [next] is where the next clause starts, or null at the end of the text. */
private class OnSpan(val onEnd: Int, val next: Int?)

/**
 * The predicate for the inner tables through [inner], and for each outer-joined table inside its own `on`, so a
 * left join keeps its unmatched rows.
 */
private fun scopedEdits(
    tenant: Tenant,
    sql: String,
    names: List<Named>,
    inner: (List<Named>) -> List<Pair<Int, String>>,
): List<Pair<Int, String>> {
    val (outer, plain) = names.partition { it.on != null }
    // An `on` that runs to the end is closed there first, on a line of its own after a comment.
    val closed = outer.any { it.on?.next == null }
    val wherePart = if (plain.isEmpty()) emptyList() else inner(plain).map { (at, text) ->
        at to if (closed && text.startsWith("\nwhere")) " ${text.drop(1)}" else text
    }
    return wherePart + outer.flatMap { name -> name.on?.let { onEdits(tenant, sql, name, it) }.orEmpty() }
}

private fun onEdits(tenant: Tenant, sql: String, name: Named, on: OnSpan): List<Pair<Int, String>> {
    val close = when {
        on.next != null -> on.next to ") "
        sql.substring(on.onEnd).contains("--") -> sql.length to "\n)"
        else -> sql.length to ")"
    }
    return listOf(on.onEnd to " ${predicate(tenant, listOf(name))} and (", close)
}

private sealed interface FromParse {
    class Ready(val names: List<Named>, val cursor: Int) : FromParse

    /** [at] is the token where the item the plugin could not name starts. */
    class Broken(val at: Int) : FromParse
}

private fun parseFromList(tokens: List<Tok>, start: Int): FromParse {
    val first = parseItem(tokens, start)
    if (first !is Item.Ready) return FromParse.Broken(start)
    return moreItems(tokens, first.cursor, listOf(first.name))
}

private tailrec fun moreItems(tokens: List<Tok>, cursor: Int, acc: List<Named>): FromParse {
    val token = tokens.getOrNull(cursor) ?: return FromParse.Ready(acc, cursor)
    if (token.depth != 0) return FromParse.Broken(cursor)
    return when {
        token.text == "," -> {
            val item = parseItem(tokens, cursor + 1)
            if (item !is Item.Ready) FromParse.Broken(cursor + 1) else moreItems(tokens, item.cursor, acc + item.name)
        }

        token.isWord("on") && tokens.getOrNull(cursor + 1)?.isWord("conflict") == true ->
            FromParse.Ready(acc, cursor)

        isJoinStart(token) -> when (val joined = joinedItem(tokens, cursor)) {
            null -> FromParse.Broken(cursor)
            else -> moreItems(tokens, joined.second, acc + joined.first)
        }

        endsFrom(token) -> FromParse.Ready(acc, cursor)

        else -> FromParse.Broken(cursor)
    }
}

/** The table a join starting at [cursor] adds, and where the join ends. Right and full joins are refused. */
private fun joinedItem(tokens: List<Tok>, cursor: Int): Pair<Named, Int>? {
    val afterJoin = skipUntilJoin(tokens, cursor) ?: return null
    val kind = (cursor until afterJoin).map { tokens[it].keyword }
    if ("right" in kind || "full" in kind) return null
    val item = parseItem(tokens, afterJoin) as? Item.Ready ?: return null
    val after = skipOn(tokens, item.cursor) ?: return null
    val named = if ("left" in kind) leftJoined(tokens, item, after) else item.name
    return named?.let { it to after }
}

/** A left join's table with its `on`. Without an `on` (`using`, `natural`) there is nowhere safe to put it. */
private fun leftJoined(tokens: List<Tok>, item: Item.Ready, after: Int): Named? {
    val on = tokens.getOrNull(item.cursor)
    if (on == null || !on.isWord("on")) return null
    val span = OnSpan(on.end, tokens.getOrNull(after)?.start)
    return Named(item.name.table, item.name.qualifier, span, item.name.function)
}

private tailrec fun skipUntilJoin(tokens: List<Tok>, cursor: Int): Int? {
    val token = tokens.getOrNull(cursor) ?: return null
    if (token.depth != 0 || !token.word) return null
    val lower = token.keyword
    return when {
        lower == "join" -> cursor + 1
        lower in JOIN_WORD -> skipUntilJoin(tokens, cursor + 1)
        else -> null
    }
}

private tailrec fun skipOn(tokens: List<Tok>, cursor: Int): Int? {
    val token = tokens.getOrNull(cursor) ?: return cursor
    if (token.text == "," && token.depth == 0) return cursor
    if (token.depth != 0 || !token.word) return skipOn(tokens, cursor + 1)
    val lower = token.keyword
    return when {
        lower == "on" || lower == "using" -> skipCondition(tokens, cursor + 1)
        else -> cursor
    }
}

private tailrec fun skipCondition(tokens: List<Tok>, cursor: Int): Int? {
    val token = tokens.getOrNull(cursor) ?: return cursor
    if (token.depth != 0) return skipCondition(tokens, cursor + 1)
    if (endsFrom(token) || isJoinStart(token) || token.symbol(",")) return cursor
    return skipCondition(tokens, cursor + 1)
}

private sealed interface Item {
    class Ready(val name: Named, val cursor: Int) : Item

    object Broken : Item
}

private fun parseItem(tokens: List<Tok>, start: Int, columnList: Boolean = false): Item {
    val token = tokens.getOrNull(start) ?: return Item.Broken
    return when {
        columnList -> tableItem(tokens, start, token, columnList = true)

        token.symbol("(") -> derivedItem(tokens, start)

        token.isWord("lateral") -> lateralItem(tokens, start + 1)

        // `rows from (f(…))` calls functions: it is not a table named rows.
        token.isWord("rows") && tokens.getOrNull(start + 1).isWord("from") -> Item.Broken

        else -> tableItem(tokens, start, token, columnList = false)
    }
}

/** A table, or a function call when [columnList] is false; with it, the parentheses are an insert's columns. */
private fun tableItem(tokens: List<Tok>, start: Int, token: Tok, columnList: Boolean): Item {
    if (token.depth != 0 || !token.word || isReserved(token)) return Item.Broken
    val dotted = readDotted(tokens, token.text, start + 1)
    val next = tokens.getOrNull(dotted.cursor)
    if (next != null && next.text == "(" && next.depth == 0) {
        // `only (a)` is a table, not a function.
        if (token.keyword == "only") return Item.Broken
        if (!columnList) return functionItem(tokens, dotted)
        return Item.Ready(Named(dotted.text, dotted.text), dotted.cursor)
    }
    return when (val alias = readAlias(tokens, dotted.cursor)) {
        is Alias.Broken -> Item.Broken
        is Alias.Ready -> Item.Ready(Named(dotted.text, alias.name ?: dotted.text), alias.cursor)
    }
}

/**
 * `(select …) as x(a, b)`: a derived table, already spliced inside by [spliceDeep]. Anything else in parentheses
 * (`values`, a parenthesised join) holds tables nothing scopes, so it is refused.
 */
private fun derivedItem(tokens: List<Tok>, open: Int): Item {
    val first = tokens.getOrNull(open + 1)
    if (first == null || !first.word || first.keyword !in QUERY_START) return Item.Broken
    val close = matchingClose(tokens, open) ?: return Item.Broken
    return aliasedItem(tokens, close + 1, "(select)")
}

/** After `lateral`: a derived table or a set-returning function. A table there is not SQL, and is refused. */
private fun lateralItem(tokens: List<Tok>, start: Int): Item {
    if (tokens.getOrNull(start)?.isWord("lateral") == true) return Item.Broken
    val item = parseItem(tokens, start)
    return if (item is Item.Ready && item.name.function) item else Item.Broken
}

/** `unnest(…) [with ordinality] as x(a, b)`: the call, its alias and the alias's column list. */
private fun functionItem(tokens: List<Tok>, dotted: Dotted): Item {
    val close = matchingClose(tokens, dotted.cursor) ?: return Item.Broken
    val ordinal = tokens.getOrNull(close + 1)?.isWord("with") == true &&
        tokens.getOrNull(close + 2)?.isWord("ordinality") == true
    val alias = if (ordinal) close + WITH_ORDINALITY.size + 1 else close + 1
    return aliasedItem(tokens, alias, dotted.text)
}

/** The alias after a function call or derived table at [after], with the alias's column list. */
private fun aliasedItem(tokens: List<Tok>, after: Int, text: String): Item =
    when (val alias = readAlias(tokens, after)) {
        is Alias.Broken -> Item.Broken

        is Alias.Ready -> {
            val columns = tokens.getOrNull(alias.cursor)
            val end = if (alias.name != null && columns != null && columns.symbol("(")) {
                matchingClose(tokens, alias.cursor)?.plus(1) ?: return Item.Broken
            } else {
                alias.cursor
            }
            Item.Ready(Named(text, alias.name ?: text, function = true), end)
        }
    }

/** The words a set-returning function may carry between its call and its alias. */
private val WITH_ORDINALITY = listOf("with", "ordinality")

private data class Dotted(val text: String, val cursor: Int)

private tailrec fun readDotted(tokens: List<Tok>, text: String, cursor: Int): Dotted {
    val part = dottedPart(tokens, cursor) ?: return Dotted(text, cursor)
    return readDotted(tokens, "$text.${part.text}", cursor + 2)
}

private fun dottedPart(tokens: List<Tok>, cursor: Int): Tok? {
    val dot = tokens.getOrNull(cursor)
    val part = tokens.getOrNull(cursor + 1)
    if (dot == null || part == null) return null
    if (!dot.symbol(".") || !part.word || part.depth != 0) return null
    return part
}

private sealed interface Alias {
    class Ready(val name: String?, val cursor: Int) : Alias

    object Broken : Alias
}

private fun readAlias(tokens: List<Tok>, cursor: Int): Alias {
    val token = tokens.getOrNull(cursor) ?: return Alias.Ready(null, cursor)
    if (token.depth != 0 || !token.word) return Alias.Ready(null, cursor)
    if (token.keyword == "as") {
        val name = tokens.getOrNull(cursor + 1)
        if (name == null || !usableAlias(name)) return Alias.Broken
        return Alias.Ready(name.text, cursor + 2)
    }
    if (isReserved(token)) return Alias.Ready(null, cursor)
    return Alias.Ready(token.text, cursor + 1)
}

private fun isReserved(token: Tok): Boolean = token.keyword in RESERVED

private fun usableAlias(token: Tok): Boolean = token.word && token.depth == 0 && !isReserved(token)

private fun Tok?.isWord(text: String): Boolean = this != null && depth == 0 && keyword == text

private fun Tok.symbol(text: String): Boolean = this.text == text && depth == 0

private fun endsFrom(token: Tok): Boolean = token.word && token.keyword in AFTER_FROM

private fun isJoinStart(token: Tok): Boolean = token.word && token.depth == 0 && token.keyword in JOIN_WORD

private fun findWord(tokens: List<Tok>, from: Int, word: String): Int? =
    tokens.indices.firstOrNull { index -> index >= from && tokens[index].isWord(word) }

private fun matchingClose(tokens: List<Tok>, open: Int): Int? = scanClose(tokens, open + 1, 1)

private tailrec fun scanClose(tokens: List<Tok>, index: Int, depth: Int): Int? {
    val token = tokens.getOrNull(index) ?: return null
    val next = when (token.text) {
        "(" -> depth + 1
        ")" -> depth - 1
        else -> depth
    }
    if (token.text == ")" && next == 0) return index
    if (next < 0) return null
    return scanClose(tokens, index + 1, next)
}

private tailrec fun tupleOpens(tokens: List<Tok>, cursor: Int, acc: List<Int>): List<Int>? {
    val token = tokens.getOrNull(cursor) ?: return acc
    if (token.depth == 0 && token.word && token.keyword in setOf("on", "returning")) return acc
    return when {
        token.text == "," && token.depth == 0 -> tupleOpens(tokens, cursor + 1, acc)

        token.text == "(" && token.depth == 0 -> {
            val close = matchingClose(tokens, cursor) ?: return null
            tupleOpens(tokens, close + 1, acc + cursor)
        }

        else -> null
    }
}

private val closingLast = compareByDescending<Pair<Int, String>> { it.first }.thenBy { it.second.startsWith(")") }

/** At one position, a closing paren is applied last, so it lands before a clause inserted at the same place. */
private fun apply(sql: String, edits: List<Pair<Int, String>>): String =
    edits.sortedWith(closingLast).fold(sql) { text, (at, insert) ->
        text.substring(0, at) + insert + text.substring(at)
    }
