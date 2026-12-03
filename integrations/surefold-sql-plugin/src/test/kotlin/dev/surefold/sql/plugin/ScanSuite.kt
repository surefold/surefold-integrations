package dev.surefold.sql.plugin

import dev.surefold.assert.withClue
import dev.surefold.fail.Either
import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe
import kotlin.random.Random

/** The scan for a `with` statement's main keyword: stack depth does not grow with the statement's length. */
object ScanSuite : Suite() {
    init {
        test("a statement of tens of thousands of words is scanned on a 256 KB stack") {
            val long = "with a as (select 1) " + "x ".repeat(40_000) + "select 1"
            onSmallStack { outerSelect(long) } shouldBe Either.Right("select 1")
        }

        test("the scan finds the same main keyword as the recursive scan it replaced, on generated statements") {
            val random = Random(3)
            repeat(5_000) {
                val sql = "with " + List(random.nextInt(1, 30)) { FRAGMENTS.random(random) }.joinToString("")
                withClue(sql) { outerSelect(sql) shouldBe recursiveOuterSelect(sql) }
            }
        }
    }

    private val FRAGMENTS = listOf(
        "a as (select 1) ", "(", ")", " ", "\n", "'q''t' ", "'open", "-- c\n", "--", "/* b */", "/* open", "/", "-",
        "select ", "SELECT ", "insert ", "update ", "delete ", "with ", "from ", "x_1 ", "_y", "2", ",", "*",
    )

    // A platform thread is the only way to pick a stack size: this is the CI daemon's limit, scaled down.
    private fun <T> onSmallStack(body: () -> T): Either<StackOverflowError, T> {
        var result: Either<StackOverflowError, T>? = null
        val thread = Thread(
            null, { result = Either.catchOrThrow<StackOverflowError, T>(body) }, "small-stack",
            256L * 1024,
        )
        thread.start()
        thread.join()
        return result!!
    }
}

// The scan as it was before it became a loop, kept to compare against.
private fun recursiveOuterSelect(sql: String): String? {
    val trimmed = sql.trim()
    if (trimmed.startsWith("select", ignoreCase = true)) return trimmed
    if (!trimmed.startsWith("with", ignoreCase = true)) return null
    val at = oldMain(trimmed) ?: return null
    val end = oldWordEnd(trimmed, at)
    return if (trimmed.substring(at, end).equals("select", true)) trimmed.substring(at) else null
}

@Suppress("CyclomaticComplexMethod") // frozen copy of the old code, not to be refactored
private fun oldMain(sql: String, index: Int = 0, depth: Int = 0, seenCte: Boolean = false): Int? {
    if (index >= sql.length) return null
    return when (val char = sql[index]) {
        '-', '/' -> {
            val line = char == '-' && sql.getOrNull(index + 1) == '-'
            val block = char == '/' && sql.getOrNull(index + 1) == '*'
            val next = when {
                line -> sql.indexOf('\n', index).let { if (it < 0) sql.length else it }
                block -> sql.indexOf("*/", index + 2).let { close -> if (close < 0) return null else close + 2 }
                else -> index + 1
            }
            oldMain(sql, next, depth, seenCte)
        }

        '\'' -> oldMain(sql, oldFinishQuote(sql, index + 1) ?: return null, depth, seenCte)

        '(' -> oldMain(sql, index + 1, depth + 1, seenCte)

        ')' -> oldMain(sql, index + 1, depth - 1, seenCte || depth == 1)

        else -> {
            val wordChar = char.isLetter() || char == '_'
            if (char.isWhitespace() || depth != 0 || !wordChar) return oldMain(sql, index + 1, depth, seenCte)
            val end = oldWordEnd(sql, index)
            val word = sql.substring(index, end).lowercase()
            if (seenCte &&
                word in setOf("select", "insert", "update", "delete")
            ) index else oldMain(sql, end, depth, seenCte)
        }
    }
}

private fun oldFinishQuote(sql: String, index: Int): Int? {
    if (index >= sql.length) return null
    if (sql[index] != '\'') return oldFinishQuote(sql, index + 1)
    return if (sql.getOrNull(index + 1) == '\'') oldFinishQuote(sql, index + 2) else index + 1
}

private fun oldWordEnd(sql: String, index: Int): Int = when {
    index >= sql.length -> index
    sql[index].isLetterOrDigit() || sql[index] == '_' -> oldWordEnd(sql, index + 1)
    else -> index
}
