package dev.surefold.sql.plugin

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe

/** The tenantColumn and tenantPredicate options: what a statement is spliced with, and the scope it defaults to. */
object TenantOptionsSuite : Suite() {
    init {
        test("a left join lateral and a derived table compile with every table spliced") {
            val compiled = ok(
                "lateral",
                snippet(
                    """
                object Questions {
                    fun first(id: java.util.UUID) = sql(
                        "select h.id from holds h left join lateral (select min(rb.booked_from) as starts " +
                            "from resource_bookings rb where rb.hold_id = h.id) live on true where h.id = ${'$'}id",
                    )
                    fun grouped() = sql(
                        "select h.id from holds h join (select hold_id from resource_bookings group by hold_id) " +
                            "live on live.hold_id = h.id",
                    )
                }
                    """.trimIndent(),
                ),
            )
            val lines = compiled.catalog.readText().lines()
            val call = "app.current_tenant()"
            val first = lines.first { it.startsWith("Questions.first ") }
            first.contains("where rb.tenant_id = $call and rb.hold_id = h.id) live on true") shouldBe true
            first.contains("where h.tenant_id = $call and h.id = ?") shouldBe true
            val grouped = lines.first { it.startsWith("Questions.grouped ") }
            grouped.contains("resource_bookings where resource_bookings.tenant_id = $call group by") shouldBe true
            grouped.contains("where h.tenant_id = $call") shouldBe true
        }

        test("the tenant options name the column and the predicate a tenant statement is spliced with") {
            val source = snippet(
                """
            object Questions {
                fun byId(id: UUID) = sql("select id from bookings where id = ${'$'}id").query<UUID>()
            }
                """.trimIndent(),
            )
            val own = ok("tenant-own", source, tenant = tenantOptions("org_id", "auth.org()"))
            val spliced = "Questions.byId select id from bookings where bookings.org_id = auth.org() and id = ?"
            own.catalog.readText().contains(spliced) shouldBe true
        }

        test("without the tenant options an omitted scope is unscoped, and Scope.Tenant is refused") {
            val plain = ok(
                "tenant-none",
                snippet(
                    """
                object Questions {
                    fun byId(id: UUID) = sql("select id from bookings where id = ${'$'}id").query<UUID>()
                }
                    """.trimIndent(),
                ),
                tenant = emptyList(),
            )
            plain.catalog.readText().contains("Questions.byId select id from bookings where id = ?") shouldBe true
            refused(
                "tenant-none-explicit",
                snippet(
                    """
                object Questions {
                    fun byId(id: UUID) =
                        sql("select id from bookings where id = ${'$'}id", dev.surefold.sql.Scope.Tenant).query<UUID>()
                }
                    """.trimIndent(),
                ),
                "Questions.byId: Scope.Tenant needs the tenantColumn and tenantPredicate options",
                tenant = emptyList(),
            )
        }

        test("untenantedTable names a table no statement is spliced for, once per table") {
            val source = snippet(
                """
            object Questions {
                fun sheet(day: String) = sql(
                    "select s.id from sheets s join users u on u.id = s.user_id " +
                        "join public.plans p on p.id = s.plan_id where s.day = ${'$'}day",
                )
                fun owner() = sql("select t.id from tenants t join users u on u.id = t.owner_id")
                fun bookings() = sql("select id from bookings")
            }
                """.trimIndent(),
            )
            val listed = TENANT_OPTIONS + listOf("users", "tenants", "public.plans").flatMap { table ->
                listOf("-P", "plugin:dev.surefold.sql:untenantedTable=$table")
            }
            val catalog = ok("untenanted", source, tenant = listed).catalog.readText()
            val call = "app.current_tenant()"
            catalog.contains(
                "Questions.sheet select s.id from sheets s join users u on u.id = s.user_id " +
                    "join public.plans p on p.id = s.plan_id where s.tenant_id = $call and s.day = ?",
            ) shouldBe true
            val owner = "Questions.owner select t.id from tenants t join users u on u.id = t.owner_id"
            catalog.lines().contains(owner) shouldBe true
            val bookings = "Questions.bookings select id from bookings where bookings.tenant_id = $call"
            catalog.contains(bookings) shouldBe true
        }

        test("one tenant option without the other is refused") {
            val source = snippet("object Questions { fun one() = sql(\"select 1\", dev.surefold.sql.Scope.Unscoped) }")
            val needle = "tenantColumn and tenantPredicate are set together or not at all"
            refused("tenant-column-only", source, needle, tenant = tenantOptions("tenant_id", null))
            refused("tenant-predicate-only", source, needle, tenant = tenantOptions(null, "app.current_tenant()"))
        }
    }
}
