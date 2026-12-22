package dev.surefold.sql

import dev.surefold.fail.Either
import dev.surefold.fail.left
import dev.surefold.fail.right

/**
 * A table chosen at run time, such as one read from the database catalogue. Minted only through [of], so the text a
 * statement carries is a checked identifier, never request data. Whether the table exists is left to the database.
 */
@JvmInline
value class SqlTable private constructor(
    /** The name as Postgres reads it, each part in double quotes: `"public"."bookings"`. */
    internal val quoted: String,
) {
    /** [quoted], refused if reflection made this value past [of], as [inlineCodec] can: its text goes into SQL. */
    internal fun checked(): String {
        check(QUOTED.matches(quoted)) { "a table name that SqlTable.of did not check" }
        return quoted
    }

    /** The name as the plugin's `untenantedTable` list writes it: `public.bookings`. */
    internal val listed: String get() = quoted.replace("\"", "")

    companion object {
        private val PART = Regex("[A-Za-z0-9_]+")

        private val QUOTED = Regex(""""[a-z0-9_]+"(\."[a-z0-9_]+")?""")

        /**
         * A plain or schema-qualified name. Refuses an empty name or part, more than one dot, and any character
         * outside letters, digits and underscore. Folds to lower case, as Postgres folds an unquoted name.
         */
        fun of(name: String): Either<SqlFailure, SqlTable> {
            val parts = name.split('.')
            return if (parts.size <= 2 && parts.all { PART.matches(it) }) {
                SqlTable(parts.joinToString(".") { "\"${it.lowercase()}\"" }).right()
            } else {
                // The name may be request data, so the message does not repeat it into logs.
                SqlFailure.Unexpected(IllegalArgumentException("not a table name")).left()
            }
        }
    }
}

/** A table takes no `?`: its name is part of the statement's text, so its bind carries it and writes nothing. */
fun tableBind(table: SqlTable): Bind = Bind(0, table) { _, _ -> }

/** What the plugin emits for a table hole: [table] is written over the [TABLE_SLOT] at [at] in the statement. */
fun tableBind(table: SqlTable, at: Int): Bind = Bind(0, table, at) { _, _ -> }

/**
 * What the plugin emits for a table hole of a tenant statement: the tenant predicate added for it runs from
 * [predicateStart] to before [predicateEnd], and opens with a [TABLE_SLOT] of its own when the table has no alias.
 */
fun tableBind(table: SqlTable, at: Int, predicateStart: Int, predicateEnd: Int): Bind =
    Bind(0, table, at, predicateStart until predicateEnd) { _, _ -> }

/** How a stored statement marks a table chosen at run time. */
internal const val TABLE_SLOT = "{table}"
