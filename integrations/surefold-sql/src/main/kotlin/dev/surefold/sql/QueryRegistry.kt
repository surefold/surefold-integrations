package dev.surefold.sql

import dev.surefold.Shared
import dev.surefold.fail.Either
import dev.surefold.fail.flatMap
import dev.surefold.fail.left
import dev.surefold.fail.mapLeft
import dev.surefold.fail.right
import java.net.URL

/** The catalog of declared questions. Same SQL under two ids is two questions. A changed id is refused. */
object QueryRegistry {
    private val entries = Shared(Catalog(emptyMap(), emptyMap()), "sql.query-registry")

    fun load(catalog: Map<QueryId, String>): Either<SqlFailure, Unit> = entries.modify { current ->
        val conflict = catalog.entries.firstOrNull { (id, text) ->
            val existing = current.byId[id]
            existing != null && existing != text
        }
        when {
            conflict != null -> current to refused("query id ${conflict.key.value} already has different SQL")

            (current.byId.keys + catalog.keys).size > REGISTRY_LIMIT ->
                current to refused("the query registry would exceed $REGISTRY_LIMIT entries")

            else -> current.plus(catalog) to Unit.right()
        }
    }

    /** The first id registered for [preparedSql], when one question's text is shared. One map lookup. */
    fun idFor(preparedSql: String): QueryId? = entries.peek().byText[preparedSql]

    fun all(): Map<QueryId, String> = entries.peek().byId

    /**
     * Loads every `META-INF/surefold/sql.catalog` visible to [loader]. Loading the same catalogs twice is harmless; one
     * id in two of them is refused, since the second module's question would be counted as the first's.
     */
    fun loadInstalled(loader: ClassLoader = Thread.currentThread().contextClassLoader): Either<SqlFailure, Unit> =
        Either.catch { java.util.Collections.list(loader.getResources(CATALOG)).distinctBy { it.toString() } }
            .mapLeft { it.asSqlFailure() }
            .flatMap { urls ->
                urls.fold(ok(emptyMap<QueryId, String>())) { acc, url ->
                    acc.flatMap { soFar -> read(url).flatMap { more -> disjoint(soFar, more) } }
                }.flatMap { load(it) }
            }
}

/** [byText] keeps the first id registered for a text, as [QueryRegistry.idFor] answers. */
private class Catalog(val byId: Map<QueryId, String>, val byText: Map<String, QueryId>) {
    fun plus(more: Map<QueryId, String>): Catalog = Catalog(
        byId + more,
        more.entries.fold(byText) { index, (id, text) -> if (text in index) index else index + (text to id) },
    )
}

/** Every module's questions together. Each id is a metric label, so the total bounds the process's series. */
internal const val REGISTRY_LIMIT = 4000

private fun disjoint(
    soFar: Map<QueryId, String>,
    more: Map<QueryId, String>,
): Either<SqlFailure, Map<QueryId, String>> = when (val twice = more.keys.firstOrNull { it in soFar }) {
    null -> (soFar + more).right()
    else -> refused("query id ${twice.value} is in two catalogs")
}

private fun refused(message: String): Either<SqlFailure, Nothing> =
    SqlFailure.Unexpected(IllegalStateException(message)).left()

internal const val CATALOG = "META-INF/surefold/sql.catalog"

internal fun encodeCatalog(rows: List<Pair<String, String>>): String = buildString {
    append("v1\n")
    rows.forEach { (id, text) ->
        append(id)
        append(' ')
        append(escapeCatalog(text))
        append('\n')
    }
}

internal fun decodeCatalog(text: String): Either<SqlFailure, Map<QueryId, String>> {
    val lines = text.lines().filter { it.isNotEmpty() }
    val body = if (lines.firstOrNull() == "v1") lines.drop(1) else lines
    return body.fold(ok(emptyMap<QueryId, String>())) { acc, line ->
        acc.flatMap { soFar ->
            val id = line.substringBefore(' ')
            val sql = unescapeCatalog(line.substringAfter(' ', ""))
            if (id.isEmpty() || !line.contains(' ')) {
                SqlFailure.Unexpected(IllegalStateException("catalog line has no SQL")).left()
            } else {
                (soFar + (QueryId(id) to sql)).right()
            }
        }
    }
}

private fun read(url: URL): Either<SqlFailure, Map<QueryId, String>> =
    Either.catch { url.readText() }.mapLeft { it.asSqlFailure() }.flatMap { decodeCatalog(it) }

private fun escapeCatalog(text: String): String = text.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")

private fun unescapeCatalog(text: String): String = unescapeFrom(text, 0, StringBuilder())

private tailrec fun unescapeFrom(text: String, index: Int, out: StringBuilder): String = when {
    index >= text.length -> out.toString()

    text[index] == '\\' && index + 1 < text.length -> {
        out.append(
            when (text[index + 1]) {
                'n' -> '\n'
                'r' -> '\r'
                '\\' -> '\\'
                else -> text[index + 1]
            },
        )
        unescapeFrom(text, index + 2, out)
    }

    else -> {
        out.append(text[index])
        unescapeFrom(text, index + 1, out)
    }
}
