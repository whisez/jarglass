@file:JvmName("Texts")

package sample.kotlin

fun String.shout(times: Int = 1): String = uppercase() + "!".repeat(times)

val String.vowels: Int get() = count { it.lowercaseChar() in "aeiou" }

var StringBuilder.lastChar: Char
    get() = this[length - 1]
    set(value) = setCharAt(length - 1, value)

infix fun Int.pow(e: Int): Long {
    var r = 1L
    repeat(e) { r *= this }
    return r
}

fun <T : Comparable<T>> List<T>.isSorted(): Boolean = asSequence().zipWithNext { a, b -> a <= b }.all { it }

fun Any?.orDash(): String = this?.toString() ?: "-"

class Html {
    private val sb = StringBuilder()
    operator fun String.unaryPlus() { sb.append(this) }
    fun String.tag(body: Html.() -> Unit) {
        sb.append('<').append(this).append('>')
        this@Html.body()
        sb.append("</$this>")
    }
    override fun toString() = sb.toString()
}

internal fun testExtensions() {
    p("kt.shout", "hey".shout() + "hey".shout(3))
    p("kt.vowels", "Banana Oil".vowels)
    p("kt.lastChar", StringBuilder("abc").apply { lastChar = 'z' }.lastChar)
    p("kt.pow", "${2 pow 40} ${3 pow 0}")
    p("kt.isSorted", "${listOf(1, 2, 2).isSorted()} ${listOf("b", "a").isSorted()}")
    p("kt.orDash", null.orDash() + 5.orDash())
    p("kt.html", Html().apply { "p".tag { +"text"; "b".tag { +"bold" } } })
}
