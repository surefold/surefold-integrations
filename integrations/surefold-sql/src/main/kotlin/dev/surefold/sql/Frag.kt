package dev.surefold.sql

import dev.surefold.draining
import dev.surefold.fail.Either
import dev.surefold.fail.flatMap
import dev.surefold.fail.left
import dev.surefold.fail.mapLeft
import dev.surefold.fail.right
import dev.surefold.onThrow
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement

/**
 * One bound value: [write] starts at a 1-based index and covers [placeholders] slots. A [table] is written into the
 * statement's text instead, over the [TABLE_SLOT] at [at], so its bind covers no slot. [predicate] is where
 * the tenant predicate added for that table stands.
 */
class Bind(
    val placeholders: Int,
    val table: SqlTable? = null,
    val at: Int? = null,
    val predicate: IntRange? = null,
    val write: (PreparedStatement, Int) -> Unit,
)

/**
 * A rewritten statement. [sql] is the single-row prepared text the catalog stores, with `{table}` where a table is
 * chosen at run time. The plugin builds this; `sql()` itself throws when a call was not rewritten. [tuple] bounds the
 * `values (…)` a batch repeats, from the opening to the closing parenthesis; without it a batch is a JDBC batch of the
 * one statement.
 */
class Frag internal constructor(
    val id: QueryId,
    val sql: String,
    private val binds: List<Bind>,
    private val batchCodec: DbCodec<Any?>?,
    private val tuple: IntRange? = null,
) {
    val slots: Int = binds.sumOf { it.placeholders }

    private val tables: List<TableUse> = binds.mapNotNull { bind ->
        bind.table?.let { table -> bind.at?.let { TableUse(table.checked(), table.listed, it, bind.predicate) } }
    }

    /**
     * What the database is sent now. A table keeps its tenant predicate unless the catalog that declares this
     * statement lists it as untenanted, so it is kept too while no catalog is loaded.
     */
    internal fun sent(): Sent {
        if (tables.isEmpty()) return Sent(sql, tuple)
        val untenanted = QueryRegistry.untenanted(id, sql)
        val edits = tables.flatMap { it.edits(sql, it.listed in untenanted) }
        // Last first, so the offsets hold.
        val text = edits.sortedByDescending { (at, _) -> at.first }
            .fold(sql) { text, (at, written) -> text.replaceRange(at, written) }
        val moved = tuple?.let { range ->
            val shift = edits.filter { (at, _) -> at.first < range.first }
                .sumOf { (at, written) -> written.length - (at.last - at.first + 1) }
            range.first + shift..range.last + shift
        }
        return Sent(text, moved)
    }

    internal fun bind(statement: PreparedStatement) {
        val _ = binds.fold(1) { index, bind ->
            bind.write(statement, index)
            index + bind.placeholders
        }
    }

    internal fun <A> rowCodec(): Either<SqlFailure, DbCodec<A>> {
        val codec = batchCodec ?: return SqlFailure.Unexpected(
            IllegalStateException("batch needs one row codec"),
        ).left()
        @Suppress("UNCHECKED_CAST")
        return (codec as DbCodec<A>).right()
    }
}

/** The [text] a statement is prepared with, and the `values` tuple in it. */
internal class Sent(val text: String, val tuple: IntRange?)

private class TableUse(val name: String, val listed: String, val at: Int, val predicate: IntRange?) {
    /** The name over the slot, and over the one its predicate opens with; an untenanted table's predicate is `true`. */
    fun edits(sql: String, untenanted: Boolean): List<Pair<IntRange, String>> {
        val named = listOf(slotAt(at) to name)
        return when {
            predicate == null -> named
            untenanted -> named + (predicate to "true")
            sql.startsWith(TABLE_SLOT, predicate.first) -> named + (slotAt(predicate.first) to name)
            else -> named
        }
    }

    private fun slotAt(start: Int): IntRange = start until start + TABLE_SLOT.length
}

/** What the compiler plugin emits. A hand-written call site uses [sql] instead. */
fun prepared(id: String, sql: String, binds: Array<Bind>, batch: DbCodec<*>?): Frag = Frag(
    QueryId(id),
    sql,
    binds.toList(),
    batch?.boxed(),
)

/** What the plugin emits for an insert whose one `values` tuple a batch repeats, from [tupleStart] to [tupleEnd]. */
fun prepared(id: String, sql: String, binds: Array<Bind>, batch: DbCodec<*>?, tupleStart: Int, tupleEnd: Int): Frag =
    Frag(QueryId(id), sql, binds.toList(), batch?.boxed(), tupleStart..tupleEnd)

/** One interpolated value, bound with [codec]. */
fun <A> bind(codec: DbCodec<A>, value: A): Bind = Bind(codec.placeholders) { statement, index ->
    codec.write(statement, index, value)
}

class Query<R> internal constructor(internal val frag: Frag, internal val row: DbCodec<R>)

fun <R> Frag.query(row: DbCodec<R>): Query<R> = Query(this, row)

fun <R> Frag.returning(row: DbCodec<R>): Query<R> = Query(this, row)

/** [generatedKeys] asks the driver to keep what the statement generated, for [ReturnedRows.GeneratedKeys]. */
internal fun <A> Connection.prepare(
    text: String,
    bind: (PreparedStatement) -> Unit,
    generatedKeys: Boolean = false,
    use: (PreparedStatement) -> Either<SqlFailure, A>,
): Either<SqlFailure, A> = Either.catch {
    if (generatedKeys) prepareStatement(text, Statement.RETURN_GENERATED_KEYS) else prepareStatement(text)
}.mapLeft { it.asSqlFailure() }.flatMap { statement ->
    val answer = onThrow({ draining { statement.close() } }) {
        Either.catch { bind(statement) }.mapLeft { it.asSqlFailure() }.flatMap { use(statement) }
    }
    answer.after(Either.catch { draining { statement.close() } }.mapLeft { it.asSqlFailure() })
}

internal fun <R> readRows(
    rows: ResultSet,
    codec: DbCodec<R>,
    limit: Int = Int.MAX_VALUE,
): Either<SqlFailure, List<R>> = readFrom(rows, codec, limit, ArrayList())

private tailrec fun <R> readFrom(
    rows: ResultSet,
    codec: DbCodec<R>,
    limit: Int,
    acc: ArrayList<R>,
): Either<SqlFailure, List<R>> {
    if (acc.size >= limit) return acc.right()
    val more = Either.catch { rows.next() }.mapLeft { it.asSqlFailure() }
    return when (more) {
        is Either.Left -> more

        is Either.Right -> if (!more.value) {
            acc.right()
        } else {
            when (val read = codec.read(rows, 1)) {
                is Either.Left -> read

                is Either.Right -> {
                    acc.add(read.value)
                    readFrom(rows, codec, limit, acc)
                }
            }
        }
    }
}
