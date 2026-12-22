package dev.surefold.sql

import dev.surefold.assert.shouldBeLeft
import dev.surefold.assert.shouldBeRight
import dev.surefold.fail.Either
import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe
import dev.surefold.stream.run
import dev.surefold.stream.runCollect
import java.io.File

data class NamedRow(val name: String)

object TableSql {
    fun names(table: SqlTable): Query<NamedRow> =
        sql("select t.name from $table t where t.name <> '{table}'", Scope.Unscoped).query<NamedRow>()

    fun copy(table: SqlTable, row: String): Frag =
        sql("insert into $table select * from jsonb_populate_record(null::$table, $row::jsonb)", Scope.Unscoped)

    fun add(table: SqlTable, name: String): Frag = sql("insert into $table (name) values ($name)", Scope.Unscoped)

    fun addReturning(table: SqlTable, name: String): Query<NamedRow> =
        sql("insert into $table (name) values ($name) returning name", Scope.Unscoped).returning<NamedRow>()

    fun upsert(table: SqlTable, name: String, other: SqlTable): Frag = sql(
        "insert into $table (name) values ($name) on conflict (name) " +
            "do update set name = (select max(name) from $other)",
        Scope.Unscoped,
    )

    fun rename(table: SqlTable, name: String): Frag = sql("update $table set name = $name", Scope.Unscoped)

    fun merged(into: SqlTable, from: SqlTable, name: String): Frag =
        sql("insert into $into (name) select name from $from where name = $name", Scope.Unscoped)
}

/** Statements whose table is chosen at run time, compiled by the plugin and run against the stub driver. */
object SqlTableHoleSuite : Suite() {
    init {
        test("a statement run against two tables keeps one query id and one catalog entry") {
            val names = listOf(BOOKINGS, PLANS).map { TableSql.names(it).frag }
            names.map { it.id }.distinct() shouldBe listOf(QueryId("TableSql.names"))
            names.map { it.sql }.distinct() shouldBe listOf("select t.name from {table} t where t.name <> '{table}'")
            names.map { it.sent().text } shouldBe listOf(
                "select t.name from \"bookings\" t where t.name <> '{table}'",
                "select t.name from \"public\".\"plans\" t where t.name <> '{table}'",
            )
            val catalog = decodeCatalog(File(System.getProperty("surefold.sql.testCatalog")).readText()).shouldBeRight()
            catalog[QueryId("TableSql.names")] shouldBe names.first().sql
        }

        test("every read sends the expanded text, and never the slot") {
            val expanded = "select t.name from \"bookings\" t where t.name <> '{table}'"
            sent { TableSql.names(BOOKINGS).list(it).shouldBeRight() } shouldBe listOf(expanded)
            sent { TableSql.names(BOOKINGS).one(it).shouldBeLeft() } shouldBe listOf(expanded)
            sent { TableSql.names(BOOKINGS).optional(it).shouldBeRight() } shouldBe listOf(expanded)
            sent {
                TableSql.names(BOOKINGS).stream(it).runCollect().run(CallerThread).toCompletableFuture().join()
            } shouldBe listOf(expanded)
        }

        test("one table in two slots, two tables in two slots, and the values stay bound") {
            val memory = RecordingJdbc.Memory()
            TableSql.copy(PLANS, "{}").update(RecordingJdbc.connection(memory)).shouldBeRight()
            memory.calls.single().sql shouldBe "insert into \"public\".\"plans\" select * from " +
                "jsonb_populate_record(null::\"public\".\"plans\", ?::jsonb)"
            memory.calls.single().parameters shouldBe listOf("{}")
            sent { TableSql.merged(BOOKINGS, PLANS, "Ada").update(it).shouldBeRight() } shouldBe
                listOf("insert into \"bookings\" (name) select name from \"public\".\"plans\" where name = ?")
        }

        test("every kind of batch sends the expanded text, and widens the tuple where the longer name moved it") {
            val rows = listOf("Ada", "Bea")
            val insert = "insert into \"public\".\"plans\" (name) values (?)"
            sent { TableSql.add(PLANS, "").batch(it, rows).shouldBeRight() } shouldBe listOf("$insert, (?)")
            sent { TableSql.addReturning(PLANS, "").batch(it, rows).shouldBeRight() } shouldBe
                listOf("$insert, (?) returning name")
            sent { TableSql.add(PLANS, "").batch(it, rows, OneByOne()).shouldBeRight() } shouldBe listOf(insert)
            sent { TableSql.addReturning(PLANS, "").batch(it, rows, OneByOne()).shouldBeRight() } shouldBe
                listOf("$insert returning name")
            val keys = OneByOne(ReturnedRows.GeneratedKeys)
            sent { TableSql.addReturning(PLANS, "").batch(it, rows, keys).shouldBeRight() } shouldBe
                listOf("$insert returning name")
            sent { TableSql.rename(PLANS, "").batch(it, rows).shouldBeRight() } shouldBe
                listOf("update \"public\".\"plans\" set name = ?")
            sent { TableSql.upsert(BOOKINGS, "", PLANS).batch(it, rows).shouldBeRight() } shouldBe listOf(
                "insert into \"bookings\" (name) values (?), (?) on conflict (name) do update set name = " +
                    "(select max(name) from \"public\".\"plans\")",
            )
        }

        test("a table made without of is refused before its text reaches a statement") {
            val memory = RecordingJdbc.Memory()
            memory.row("people; drop table people --")
            memory.column("name")
            val rows = RecordingJdbc.connection(memory).prepareStatement("select name").executeQuery()
            rows.next()
            val forged = inlineCodec(Codecs.string, SqlTable::class.java).read(rows, 1).shouldBeRight() as SqlTable
            val refused = Either.catch { TableSql.rename(forged, "Ada") }.shouldBeLeft()
            (refused as IllegalStateException).message shouldBe "a table name that SqlTable.of did not check"
        }
    }

    private val BOOKINGS = SqlTable.of("bookings").shouldBeRight()

    private val PLANS = SqlTable.of("public.plans").shouldBeRight()

    /** The text of each statement [run] prepared. */
    private fun sent(run: (java.sql.Connection) -> Any?): List<String> {
        val memory = RecordingJdbc.Memory()
        memory.column("name")
        val _ = run(RecordingJdbc.connection(memory))
        return memory.calls.map { it.sql }
    }
}

private class OneByOne(override val returnedRows: ReturnedRows = ReturnedRows.Returning) : Dialect by Postgres {
    override val batchInsert: BatchInsert = BatchInsert.JdbcBatch
}
