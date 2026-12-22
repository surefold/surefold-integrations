package dev.surefold.sql

import dev.surefold.assert.shouldBeLeft
import dev.surefold.assert.shouldBeRight
import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe

object SqlTableSuite : Suite() {
    init {
        test("a plain table name is quoted as Postgres reads it") {
            SqlTable.of("bookings").shouldBeRight().quoted shouldBe "\"bookings\""
        }

        test("a schema-qualified name quotes each part") {
            SqlTable.of("public.bookings").shouldBeRight().quoted shouldBe "\"public\".\"bookings\""
        }

        test("mixed case folds to lower case, as Postgres folds an unquoted name") {
            SqlTable.of("Public.Booking_Answers2").shouldBeRight().quoted shouldBe "\"public\".\"booking_answers2\""
            SqlTable.of("BOOKINGS").shouldBeRight() shouldBe SqlTable.of("bookings").shouldBeRight()
        }

        test("an empty name, an empty part and more than one dot are refused") {
            listOf("", ".", "public.", ".bookings", "a.b.c", "a..b").forEach { raw ->
                refusal(raw) shouldBe "not a table name"
            }
        }

        test("any character outside letters, digits and underscore is refused") {
            val refused = listOf("bookings;", "book ings", "\"bookings\"", "bookings--", "bookings'", "bóokings", "a-b")
            (refused + listOf(" ", "bookings\n", "book\u0000ings", "\u0661")).forEach { raw ->
                refusal(raw) shouldBe "not a table name"
            }
        }

        test("a name may start with a digit or an underscore, since it is always quoted") {
            SqlTable.of("_staging.2fa_codes").shouldBeRight().quoted shouldBe "\"_staging\".\"2fa_codes\""
        }

        test("the bind for a table carries it and writes no placeholder") {
            val bind = tableBind(SqlTable.of("bookings").shouldBeRight())
            bind.placeholders shouldBe 0
            bind.table shouldBe SqlTable.of("bookings").shouldBeRight()
            val memory = RecordingJdbc.Memory()
            prepared("table.bind", "select 1", arrayOf(bind), null).update(RecordingJdbc.connection(memory))
                .shouldBeRight()
            memory.calls.single().parameters shouldBe emptyList()
        }
    }

    private fun refusal(raw: String): String? =
        (SqlTable.of(raw).shouldBeLeft() as SqlFailure.Unexpected).cause.message
}
