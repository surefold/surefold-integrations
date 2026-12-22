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

        MISREAD.forEachIndexed { index, (text, what) ->
            test("a tenant statement with a table hole is refused where Postgres reads it otherwise: $text") {
                val needle = "Questions.q0: a tenant statement with a SqlTable hole cannot hold $what"
                refused("slot-misread-$index", questions(listOf(text), ""), needle)
            }
        }

        test("a tenant statement with a table hole keeps the harmless forms of what is refused") {
            val texts = listOf(
                "select t.id from \$table t where t.name = E'x' /* a */ /* b */ or t.\\\"offset\\\" = 1",
                "select t.id from people p join \$table t on (t.id = p.id)",
                "select t.id from \$table t cross join lateral unnest(array[1]) as x(v) where t.id = '\u20AC\u00E9'",
                "select t.id from \$table t where t.name like '/a/*' or t.name like '/b/*' /* c */",
                "select t.id from \$table t where t.type = 'type e' or t.\u00E9 like 'a\\\\_%'",
                "select t.id from \$table t where t.name = 'a\\rb' or t.\\\"\u20AC\\\" = 1",
                "delete from \$table t returning t.id as join",
                "select t.* from \$table t",
                "select t.id from \$table t join unnest(\$id) as x(v) on x.v = t.id",
            )
            val catalog = ok("slot-harmless", questions(texts, "")).catalog.readText()
            catalog.lines().count { "t.tenant_id = $CALL" in it } shouldBe texts.size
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

private const val KEYWORD = "a keyword as a name"

private const val CHARACTER = "a character past ASCII, other than a letter, in an unquoted name"

private const val ESCAPE = "a backslash beside an E'...' string"

private const val COLUMNS = "a column list on a joined table's alias"

/** The splice misreads each of these, and would leave the predicate out of force. */
private val MISREAD = listOf(
    "delete from \$table t where t.offset = 1 or t.id = \$id" to KEYWORD,
    "select t.id from \$table t where t . limit = 1 or t.id = \$id" to KEYWORD,
    "delete from \$table where \u20AClimit = 1 or id = \$id" to CHARACTER,
    "delete from \$table where limit\u20AC = 1 or id = \$id" to CHARACTER,
    "delete from \$table t\uE001 using people t where t.id = 1" to CHARACTER,
    "delete from \$table t\u20AC using people t where t.id = 1" to CHARACTER,
    "delete from \$table e\u0301 using people e where e.id = 1" to CHARACTER,
    "delete from \$table \u20AC using people where people.id = 1" to CHARACTER,
    "select id from \$table where rank(1) within group (order by id) > 1 or id = \$id" to "within group",
    "update \$table set name = \$id where nick = E'\\\\'' or nick <> e'\\\\''" to ESCAPE,
    "delete from \$table where nick = E'a'\\n'\\\\'' or nick <> E'b'\\n'\\\\''" to ESCAPE,
    "delete from \$table /* was: /* soft */ where id = 1 */" to "a comment inside a comment",
    "select t.id2 from people p join \$table t (tenant_id, id2) on true" to COLUMNS,
    "select p.id from \$table p join public.people as t (tenant_id, id2) on true" to COLUMNS,
    "delete from \$table where id = 1 -- c\\r or true\\n" to "a carriage return in a comment",
)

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
