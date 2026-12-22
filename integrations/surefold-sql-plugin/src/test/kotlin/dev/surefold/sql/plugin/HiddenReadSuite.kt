package dev.surefold.sql.plugin

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe

/** Words Postgres allows as a column or alias, and an insert's `values`: neither hides a table from the splice. */
object HiddenReadSuite : Suite() {
    init {
        test("a query after an insert's values is refused, and the values alone are not") {
            listOf("union all select id from a", "union select id from a on conflict do nothing", "except table a")
                .forEach { rest -> refused("insert into users (id) values (?), (?) $rest", LISTED) }
            val alone =
                listOf("", " returning id", " order by 1 limit 1", " on conflict (id) do update set n = (select 1)")
            alone.forEach { rest ->
                val text = "insert into users (id) values (?), (default)$rest"
                spliced(text, LISTED) shouldBe text
            }
            spliced("insert into users (id) values ((select max(id) from a))", LISTED) shouldBe
                "insert into users (id) values ((select max(id) from a where ${t("a")}))"
        }

        test("a column or alias named set or values hides no later join") {
            listOf("set", "values").forEach { name ->
                val joined = "from p join q on $name join a on true"
                spliced("select a.id $joined") shouldBe
                    "select a.id $joined where ${t("p")} and ${t("q")} and ${t("a")}"
                refused("select a.id from p $name join a on true")
                refused("select a.id from users $name join a on true", LISTED)
            }
        }

        test("a subquery after a column named materialized is scoped") {
            val read = "(select count(*) from b"
            spliced("update a set materialized = $read)") shouldBe
                "update a set materialized = $read where ${t("b")}) where ${t("a")}"
            spliced("select materialized + $read) from a") shouldBe
                "select materialized + $read where ${t("b")}) from a where ${t("a")}"
            spliced("select id from a where materialized < $read)") shouldBe
                "select id from a where ${t("a")} and materialized < $read where ${t("b")})"
        }

        test("a join on a column named conflict hides none of an insert's select") {
            val joined = "from p x join q y on conflict join a z on z.id = y.id"
            val scoped = "$joined where ${t("x")} and ${t("y")} and ${t("z")}"
            listOf("", " on conflict do nothing", " on conflict (id) do update set n = 1").forEach { rest ->
                spliced("insert into users (id) select z.id $joined$rest", LISTED) shouldBe
                    "insert into users (id) select z.id $scoped$rest"
            }
            spliced("insert into b (id) select z.id $joined on conflict do nothing") shouldBe
                "insert into b (tenant_id, id) select $CALL, z.id $scoped on conflict do nothing"
            val arms = "select 1 from users x join users y on conflict union select id as do from a"
            spliced("insert into users (id) $arms", LISTED) shouldBe "insert into users (id) $arms where ${t("a")}"
        }
    }
}

private const val CALL = "app.current_tenant()"

private val TENANT = Tenant("tenant_id", CALL)

/** users has no tenant column. */
private val LISTED = Tenant("tenant_id", CALL, listOf("users"))

private fun t(alias: String): String = "$alias.tenant_id = $CALL"

private fun spliced(sql: String, tenant: Tenant = TENANT): String = when (val result = spliceTenant(tenant, sql)) {
    is Splice.Ready -> result.sql
    is Splice.Broken -> "refused: ${result.message}"
}

private fun refused(sql: String, tenant: Tenant = TENANT) {
    (spliceTenant(tenant, sql) is Splice.Broken) shouldBe true
}
