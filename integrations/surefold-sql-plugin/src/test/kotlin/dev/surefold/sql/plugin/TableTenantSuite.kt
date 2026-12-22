package dev.surefold.sql.plugin

import dev.surefold.assert.withClue
import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe

/** A table hole in a tenant statement: the predicate its template carries, and the holes that cannot take one. */
object TableTenantSuite : Suite() {
    init {
        listOf("default" to "", "named" to ", Scope.Tenant").forEach { (name, scope) ->
            test("a tenant statement carries the predicate for each table slot, by $name scope") {
                val catalog = ok("slot-tenant-$name", questions(SPLICED.map { it.first }, scope)).catalog.readText()
                SPLICED.forEachIndexed { index, (text, stored) ->
                    withClue(text) { catalog.lines().contains("Questions.q$index $stored") shouldBe true }
                }
            }
        }

        // One compile each: the compiler prints only the first of a module's plugin errors.
        listOf(
            "insert into \$table (id) values (\$id)",
            "insert into \$table select * from jsonb_populate_record(null::\$table, \$id::jsonb)",
            "with new as (insert into \$table (id) values (\$id) returning id) select id from new",
            "select id into \$table from people",
        ).forEachIndexed { index, text ->
            test("a tenant statement that writes into a run-time table is refused: $text") {
                val needle =
                    "Questions.q0: writing into a SqlTable needs Scope.Unscoped: the plugin adds no tenant to it"
                refused("slot-into-default-$index", questions(listOf(text), ""), needle)
                refused("slot-into-tenant-$index", questions(listOf(text), ", Scope.Tenant"), needle)
            }
        }

        listOf(
            "select id from people order by id from \$table",
            "select id from people order by id join \$table on true",
            "select id from \$table -- all of them",
        ).forEachIndexed { index, text ->
            test("a table slot the splice adds no predicate for is refused: $text") {
                val needle = "Questions.q0: the tenant predicate cannot be added for a SqlTable hole here"
                refused("slot-unspliced-$index", questions(listOf(text), ""), needle)
            }
        }

        test("a refused from item is quoted with its slot marked as the catalog marks it") {
            val text = "select id from people right join \$table t on true"
            refused("slot-quoted", questions(listOf(text), ""), "can name: right join {table} t on true")
        }

        test("the author's own text that looks like a marked predicate is refused beside a table hole") {
            val text = "select '\uE0020\uE003x\uE004' as marker, id from \$table"
            refused("slot-forged", questions(listOf(text), ""), "Questions.q0: a SqlTable hole goes only where")
        }

        test("the catalog lists the untenanted tables when a tenant statement has a table slot, and not otherwise") {
            val listed = TENANT_OPTIONS + listOf("Users", "public.plans").flatMap { table ->
                listOf("-P", "plugin:dev.surefold.sql:untenantedTable=$table")
            }
            val hole = listOf("select id from \$table")
            ok("slot-listed", questions(hole, ""), tenant = listed).catalog.readText() shouldBe
                "v1\n@untenanted users\n@untenanted public.plans\n" +
                "Questions.q0 select id from {table} where {table}.tenant_id = $CALL\n"
            ok("slot-unlisted", questions(listOf("select id from people"), ""), tenant = listed).catalog
                .readText() shouldBe "v1\nQuestions.q0 select id from people where people.tenant_id = $CALL\n"
            ok("slot-unscoped", questions(hole, ", Scope.Unscoped"), tenant = listed).catalog.readText() shouldBe
                "v1\nQuestions.q0 select id from {table}\n"
        }
    }
}

private const val CALL = "app.current_tenant()"

private val SPLICED = listOf(
    "select id from \$table t where t.id = \$id" to "select id from {table} t where t.tenant_id = $CALL and t.id = ?",
    "select id from \$table" to "select id from {table} where {table}.tenant_id = $CALL",
    "update \$table set name = \$id" to "update {table} set name = ? where {table}.tenant_id = $CALL",
    "delete from \$table where id = \$id or name = \$id" to
        "delete from {table} where {table}.tenant_id = $CALL and ( id = ? or name = ?)",
    "select p.id from people p left join \$table b on b.id = p.id" to
        "select p.id from people p left join {table} b on b.tenant_id = $CALL and ( b.id = p.id) " +
        "where p.tenant_id = $CALL",
    "select id from people where id in (select id from \$table)" to
        "select id from people where people.tenant_id = $CALL and " +
        "id in (select id from {table} where {table}.tenant_id = $CALL)",
    "with old as (delete from \$table where id = \$id returning id) select id from old" to
        "with old as (delete from {table} where {table}.tenant_id = $CALL and id = ? returning id) select id from old",
    "select id from \$table union all select id from \$table" to
        "select id from {table} where {table}.tenant_id = $CALL union all " +
        "select id from {table} where {table}.tenant_id = $CALL",
    "insert into people (id) select id from \$table" to
        "insert into people (tenant_id, id) select $CALL, id from {table} where {table}.tenant_id = $CALL",
    "select * from jsonb_populate_record(null::\$table, \$id::jsonb)" to
        "select * from jsonb_populate_record(null::{table}, ?::jsonb)",
)
