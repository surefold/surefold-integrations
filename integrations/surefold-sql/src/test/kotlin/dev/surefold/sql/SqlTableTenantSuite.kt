package dev.surefold.sql

import dev.surefold.assert.shouldBeLeft
import dev.surefold.assert.shouldBeRight
import dev.surefold.fail.Either
import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URL
import java.net.URLClassLoader
import java.net.URLConnection
import java.net.URLStreamHandler
import java.nio.file.Files
import java.util.Collections

object TenantTableSql {
    fun find(table: SqlTable, name: String): Query<NamedRow> =
        sql("select t.name from $table t where t.name = $name").query<NamedRow>()

    fun clear(table: SqlTable): Frag = sql("delete from $table")

    fun joined(left: SqlTable, right: SqlTable): Query<NamedRow> =
        sql("select a.name from $left a left join $right on true").query<NamedRow>()

    fun everyTenant(table: SqlTable): Frag = sql("delete from $table", Scope.Unscoped)

    fun log(name: String, table: SqlTable): Frag = sql(
        "insert into people (name) values ($name) on conflict (name) do update set name = " +
            "(select max(name) from $table)",
    )
}

/** The tenant predicate for a table chosen at run time, against the stub driver. */
object SqlTableTenantSuite : Suite() {
    init {
        test("a table keeps the predicate until its module's catalog says it is untenanted, and others always do") {
            val held = TenantTableSql.clear(PLANS)
            held.sent().text shouldBe "delete from $PLANS_NAME where $PLANS_NAME.tenant_id = $CALL"
            install(File(System.getProperty("surefold.sql.testCatalog")).readText()).shouldBeRight()

            held.sent().text shouldBe "delete from $PLANS_NAME where true"
            TenantTableSql.clear(BOOKINGS).sent().text shouldBe
                "delete from \"bookings\" where \"bookings\".tenant_id = $CALL"
            // The list says public.plans: a bare name could be another schema's table.
            TenantTableSql.clear(table("plans")).sent().text shouldBe
                "delete from \"plans\" where \"plans\".tenant_id = $CALL"

            val find = "select t.name from"
            TenantTableSql.find(BOOKINGS, "Ada").frag.sent().text shouldBe
                "$find \"bookings\" t where t.tenant_id = $CALL and t.name = ?"
            TenantTableSql.find(PLANS, "Ada").frag.sent().text shouldBe "$find $PLANS_NAME t where true and t.name = ?"

            TenantTableSql.joined(PLANS, BOOKINGS).frag.sent().text shouldBe
                "select a.name from $PLANS_NAME a left join \"bookings\" on \"bookings\".tenant_id = $CALL " +
                "and ( true) where true"
            TenantTableSql.joined(BOOKINGS, PLANS).frag.sent().text shouldBe
                "select a.name from \"bookings\" a left join $PLANS_NAME on true and ( true) " +
                "where a.tenant_id = $CALL"

            listOf(BOOKINGS to "\"bookings\"", PLANS to PLANS_NAME).forEach { (table, name) ->
                TenantTableSql.everyTenant(table).sent().text shouldBe "delete from $name"
            }

            val memory = RecordingJdbc.Memory()
            TenantTableSql.log("", BOOKINGS).batch(RecordingJdbc.connection(memory), listOf("Ada", "Bea"))
                .shouldBeRight()
            memory.calls.single().sql shouldBe "insert into people (tenant_id, name) values ($CALL, ?), ($CALL, ?) " +
                "on conflict (name) do update set name = " +
                "(select max(name) from \"bookings\" where \"bookings\".tenant_id = $CALL)" +
                " where people.tenant_id = $CALL"
        }

        test("one statement against a tenant table and an untenanted one keeps its id and its stored text") {
            val frags = listOf(BOOKINGS, PLANS).map { TenantTableSql.clear(it) }
            frags.map { it.id }.distinct() shouldBe listOf(QueryId("TenantTableSql.clear"))
            frags.map { it.sql }.distinct() shouldBe listOf("delete from {table} where {table}.tenant_id = $CALL")
        }

        test("a table is tenanted when no catalog, no list, an unreadable catalog or only another module's lists it") {
            val listed = "@untenanted public.plans\n"
            hand("hand.absent").sent().text shouldBe SCOPED

            install("v1\nhand.unlisted $HAND\n").shouldBeRight()
            hand("hand.unlisted").sent().text shouldBe SCOPED

            install("v1\n${listed}hand.unreadable $HAND\nbroken\n").shouldBeLeft()
            hand("hand.unreadable").sent().text shouldBe SCOPED

            val unread = object : ClassLoader(null) {
                override fun getResources(name: String) = Collections.enumeration(listOf(UNREAD))
            }
            QueryRegistry.loadInstalled(unread).shouldBeLeft()
            hand("hand.absent").sent().text shouldBe SCOPED

            install("v1\n${listed}hand.elsewhere $HAND\n", "v1\nhand.here $HAND\n").shouldBeRight()
            hand("hand.here").sent().text shouldBe SCOPED
            hand("hand.elsewhere").sent().text shouldBe "delete from $PLANS_NAME where true"
        }

        test("a list counts only for the statement its catalog declares, and only while every catalog agrees") {
            install("v1\n@untenanted public.plans\nhand.other delete from {table}\n").shouldBeRight()
            hand("hand.other").sent().text shouldBe SCOPED

            install("v1\n@untenanted public.plans\nhand.disputed $HAND\n").shouldBeRight()
            hand("hand.disputed").sent().text shouldBe "delete from $PLANS_NAME where true"
            install("v1\nhand.disputed $HAND\n").shouldBeRight()
            hand("hand.disputed").sent().text shouldBe SCOPED
            install("v1\n@untenanted public.plans\nhand.disputed $HAND\n").shouldBeRight()
            hand("hand.disputed").sent().text shouldBe SCOPED
        }

        test("the untenanted list is not a query") {
            val catalog = decodeCatalog("v1\n@untenanted users\nhand.only select 1\n").shouldBeRight()
            catalog shouldBe mapOf(QueryId("hand.only") to "select 1")
        }
    }

    /** A catalog that is there and fails when read. */
    private val UNREAD = URL.of(
        URI("unread:sql.catalog"),
        object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = throw IOException("unreadable")
        },
    )

    private const val CALL = "app.current_tenant()"

    private const val PLANS_NAME = "\"public\".\"plans\""

    private const val HAND = "delete from {table} where {table}.tenant_id = $CALL"

    private const val SCOPED = "delete from $PLANS_NAME where $PLANS_NAME.tenant_id = $CALL"

    private val BOOKINGS = table("bookings")

    private val PLANS = table("public.plans")

    private fun table(name: String): SqlTable = SqlTable.of(name).shouldBeRight()

    /** The [HAND] statement as the plugin would emit it, against [PLANS]. */
    private fun hand(id: String): Frag {
        val at = HAND.indexOf("{table}")
        val predicate = HAND.lastIndexOf("{table}")
        return prepared(id, HAND, arrayOf(tableBind(PLANS, at, predicate, HAND.length)), null)
    }

    /** Loads [catalogs] as `loadInstalled` finds them, one module each. */
    private fun install(vararg catalogs: String): Either<SqlFailure, Unit> {
        val dirs = catalogs.map { text ->
            Files.createTempDirectory("sql-tenant").also { dir ->
                val file = dir.resolve(CATALOG)
                Files.createDirectories(file.parent)
                Files.writeString(file, text)
            }
        }
        val loaded = URLClassLoader(dirs.map { it.toUri().toURL() }.toTypedArray(), null).use {
            QueryRegistry.loadInstalled(it)
        }
        dirs.forEach { it.toFile().deleteRecursively() shouldBe true }
        return loaded
    }
}
