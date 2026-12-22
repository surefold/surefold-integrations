package dev.surefold.sql.plugin

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe

/** The tenant is the first column of an insert's select, so a number that names a column would name the wrong one. */
object ColumnNumberSuite : Suite() {
    init {
        test("an insert into a tenant table whose select orders by a column's number is refused") {
            val ordered =
                listOf("1", "1 desc limit 1", "id, 2", "(1)", "((1))", "/* c */ 1 -- c", "0x1", "1 using >", "1;")
            ordered.forEach { refused("insert into a (id) select id from users order by $it") }
            refused("insert into a (id) select id from users order by 1 on conflict do nothing returning id")
            refused("insert into a (id) with x as (select 1 as id) select id from x order by 1")
        }

        test("an insert into a tenant table whose select groups by a column's number is refused") {
            val sets = listOf("rollup (1)", "cube ((id, 1))", "grouping sets ((id), (1))")
            val grouped = listOf("1", "id, 2", "(1, 2)", "distinct 1", "all 1", "1 having count(*) > 1") + sets
            grouped.forEach { refused("insert into a (id) select id from users group by $it") }
        }

        test("an insert into a tenant table whose select is distinct on a column's number is refused") {
            listOf("1", "(1)", "id, 2").forEach {
                refused("insert into a (id) select distinct on ($it) id from users order by id")
            }
        }

        test("a number that names no column is left alone") {
            val ordered = listOf("id limit 1", "1 + id, 1::int", "coalesce(id, 1), id", "?").map { "order by $it" }
            val grouped = listOf("round(id, 1), (id + 1)", "id having count(*) > 1").map { "group by $it" }
            (ordered + grouped).forEach {
                spliced("insert into a (id) select id from users $it") shouldBe
                    "insert into a (tenant_id, id) select $CALL, id from users $it"
            }
            val window = "row_number() over (order by 1) from users"
            spliced("insert into a (id) select $window") shouldBe "insert into a (tenant_id, id) select $CALL, $window"
            val derived = "id from (select id from users order by 1 limit 1) x"
            spliced("insert into a (id) select $derived") shouldBe
                "insert into a (tenant_id, id) select $CALL, $derived"
        }

        test("the tenant goes after an insert's select all") {
            spliced("insert into a (id) select all id from users order by id") shouldBe
                "insert into a (tenant_id, id) select all $CALL, id from users order by id"
            refused("insert into a (id) select all id from users order by 1")
            listOf("3 = all (array[id])", "? <> all (array[id])", "'a' = all (select n from users)").forEach {
                spliced("insert into a (id) select $it from users") shouldBe
                    "insert into a (tenant_id, id) select $CALL, $it from users"
            }
        }

        test("a number in returning or in a subquery's own list is left alone") {
            listOf(
                "order by id limit 2 returning id, 1",
                "group by id returning (id), (2)",
                "order by (select u.id from users u order by u.id, 1 limit 1)",
            ).forEach {
                spliced("insert into a (id) select id from users $it") shouldBe
                    "insert into a (tenant_id, id) select $CALL, id from users $it"
            }
            refused("insert into a (id) select id from users order by id, 1 returning id")
        }

        test("a select that gets no tenant column keeps its column numbers") {
            listOf(
                "select id from users group by 1 order by 1",
                "insert into users (id) select distinct on (1) id from users order by 1",
            ).forEach { spliced(it) shouldBe it }
        }
    }
}

private const val CALL = "app.current_tenant()"

/** users has no tenant column. */
private val LISTED = Tenant("tenant_id", CALL, listOf("users"))

private fun spliced(sql: String): String = when (val result = spliceTenant(LISTED, sql)) {
    is Splice.Ready -> result.sql
    is Splice.Broken -> "refused: ${result.message}"
}

private fun refused(sql: String) {
    spliced(sql) shouldBe "refused: $COLUMN_NUMBER"
}
