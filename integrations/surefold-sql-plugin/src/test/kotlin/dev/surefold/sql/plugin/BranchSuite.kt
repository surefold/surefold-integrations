package dev.surefold.sql.plugin

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe

/** A statement chosen by a branch: the plugin follows each branch that yields one and leaves the rest as they are. */
object BranchSuite : Suite() {
    init {
        test("a when over every entry of an enum, with no else, chooses between two statements") {
            val compiled = ok(
                "exhaustive-when",
                snippet(
                    """
                enum class Kind { Open, Shut }
                object Questions {
                    fun count(kind: Kind, id: UUID): Int {
                        val statement = when (kind) {
                            Kind.Open -> sql("select 1 as n from bookings where id = ${'$'}id")
                            Kind.Shut -> sql("select 2 as n from bookings where id = ${'$'}id")
                        }
                        return statement.query<Int>().hashCode()
                    }
                }
                    """.trimIndent(),
                ),
            )
            val catalog = compiled.catalog.readText()
            catalog.contains("select 1 as n from bookings") shouldBe true
            catalog.contains("select 2 as n from bookings") shouldBe true
        }

        test("a branch that only throws is left as it is beside the statements") {
            val compiled = ok(
                "throwing-else",
                snippet(
                    """
                object Questions {
                    fun count(which: Int, id: UUID): Int {
                        val statement = when (which) {
                            1 -> sql("select 1 as n from bookings where id = ${'$'}id")
                            2 -> sql("select 2 as n from bookings where id = ${'$'}id")
                            else -> error("no statement for ${'$'}which")
                        }
                        return statement.query<Int>().hashCode()
                    }
                }
                    """.trimIndent(),
                ),
            )
            val catalog = compiled.catalog.readText()
            catalog.contains("select 1 as n from bookings") shouldBe true
            catalog.contains("select 2 as n from bookings") shouldBe true
        }
    }
}
