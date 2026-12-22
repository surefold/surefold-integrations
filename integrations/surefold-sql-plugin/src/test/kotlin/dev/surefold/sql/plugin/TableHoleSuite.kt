package dev.surefold.sql.plugin

import dev.surefold.assert.withClue
import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe

/** A [dev.surefold.sql.SqlTable] hole: the template it compiles to, and everywhere it is refused. */
object TableHoleSuite : Suite() {
    init {
        test("a table hole is stored as a marked slot in each position a statement names a table") {
            val catalog = ok("table-positions", questions(ACCEPTED, UNSCOPED)).catalog.readText().lines()
            ACCEPTED.forEachIndexed { index, text ->
                val stored = "Questions.q$index " + text.replace("\$table", "{table}").replace("\$id", "?")
                withClue(text) { catalog.contains(stored) shouldBe true }
            }
        }

        // One compile each: the compiler prints only the first of a module's plugin errors.
        REFUSED.forEachIndexed { index, text ->
            test("a table hole is refused in: $text") {
                refused("table-elsewhere-$index", questions(listOf(text), UNSCOPED), "Questions.q0: $MISPLACED")
            }
        }

        listOf(
            "select id from \$table t where t.id = \$id",
            "insert into \$table (id) values (\$id)",
            "update \$table set name = \$id",
            "delete from \$table where id = \$id",
            "select * from jsonb_populate_record(null::\$table, \$id::jsonb)",
        ).forEachIndexed { index, text ->
            test("a table hole is refused in a tenant statement, by default and by name: $text") {
                val needle = "a SqlTable hole needs Scope.Unscoped: the tenant predicate is not added for one"
                refused("table-default-$index", questions(listOf(text), ""), "Questions.q0: $needle")
                refused("table-tenant-$index", questions(listOf(text), ", Scope.Tenant"), "Questions.q0: $needle")
            }
        }

        test("a module with no tenant options takes a table hole without naming a scope") {
            val plain = ok("table-no-tenant", questions(listOf("select id from \$table"), ""), tenant = emptyList())
            plain.catalog.readText().contains("Questions.q0 select id from {table}") shouldBe true
        }

        listOf(
            "fun q() = sql(\"select name from people\", Scope.Unscoped).query<SqlTable>()",
            "fun q() = sql(\"select name from people\", Scope.Unscoped).query<SqlTable?>()",
            "fun q() = sql(\"select source from people\", Scope.Unscoped).query<Copy>()",
            "fun q(copy: Copy) = sql(\"insert into people (source) values (\$copy)\", Scope.Unscoped)",
            "fun q(table: Wrapped) = sql(\"select id from \$table\", Scope.Unscoped)",
        ).forEachIndexed { index, question ->
            test("a SqlTable is never bound or read from a row, which would skip the check in of: $question") {
                val types = "data class Copy(val source: SqlTable)\n@JvmInline value class Wrapped(val table: SqlTable)"
                refused(
                    "table-codec-$index",
                    snippet("$IMPORTS\n$types\nobject Questions { $question }"),
                    "Questions.q: no codec for dev.surefold.sql.SqlTable",
                )
            }
        }

        test("a table that may be null is refused") {
            refused(
                "table-nullable",
                snippet(
                    "$IMPORTS\nobject Questions {\n" +
                        "    fun q(table: SqlTable?) = sql(\"select id from \$table\", Scope.Unscoped)\n}",
                ),
                "Questions.q: no codec for dev.surefold.sql.SqlTable",
            )
        }
    }
}

private const val UNSCOPED = ", Scope.Unscoped"

private const val IMPORTS = "import dev.surefold.sql.Scope\nimport dev.surefold.sql.SqlTable"

private const val MISPLACED =
    "a SqlTable hole goes only where a table is named: after from, join, into or update, or in null::"

private val ACCEPTED = listOf(
    "select to_jsonb(t)::text as row from \$table t limit 1",
    "select a.id from people a join \$table b on b.id = a.id where a.id = \$id",
    "insert into \$table select * from jsonb_populate_record(null::\$table, \$id::jsonb)",
    "insert into \$table (id) values (\$id)",
    "insert into \$table(id) values (\$id)",
    "update \$table set name = \$id",
    "with old as (select 1) update \$table set name = \$id",
    "with new as (update \$table set name = \$id returning id) select id from new",
    "delete from \$table where id = \$id",
    "select id from people where id in (select id from \$table)",
    "with old as (delete from \$table where id = \$id returning id) select id from old",
    "select '{table}' as marker, id from \$table",
)

private val REFUSED = listOf(
    "select \$table from people",
    "select id from people where name = \$table",
    "select id from people, \$table",
    "select id from people order by \$table",
    "delete from people using \$table",
    "select id from people where name = 'from \$table'",
    "select id from \\\"\$table\\\"",
    "select id from people /* from \$table */",
    "select id from people -- from \$table",
    "select cast(null as \$table) from people",
    "select id::\$table from people",
    "select id from people where name is distinct from \$table",
    "select extract(year from \$table) from people",
    "select id from public.\$table",
    "select id from \$table.bookings",
    "select id from \$table . bookings",
    "select id from \${table}_old",
    "select id from \$table(1)",
    "select id from \$table (1)",
    "select id from \$table\$table",
    "select id from only \$table",
    "select id from -\$table",
    "select null || \$table from people",
    "select update \$table from people",
    "select count(id) update \$table from people",
    "select p.update \$table from people p",
    "select p.into \$table from people p",
    "select id from s.update \$table",
    "select id from people for update \$table",
    "select '\uE0007\uE001' as marker, id from \$table",
)

private fun questions(texts: List<String>, scope: String): String {
    val body = texts.mapIndexed { index, text -> "    fun q$index(table: SqlTable, id: String) = sql(\"$text\"$scope)" }
    return snippet("$IMPORTS\nobject Questions {\n${body.joinToString("\n")}\n}")
}
