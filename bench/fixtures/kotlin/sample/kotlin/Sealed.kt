package sample.kotlin

sealed interface Shape {
    val name: String get() = this::class.simpleName ?: "?"
}

data class Circle(val r: Double) : Shape
data class Rect(val w: Double, val h: Double) : Shape
data object Unit1 : Shape
class Many(vararg val items: Shape) : Shape

sealed class Outcome<out T> {
    data class Success<T>(val value: T) : Outcome<T>()
    data class Failure(val code: Int, val cause: Throwable? = null) : Outcome<Nothing>()
    data object Pending : Outcome<Nothing>()
}

fun area(s: Shape): Double = when (s) {
    is Circle -> Math.PI * s.r * s.r
    is Rect -> if (s.w == s.h) s.w * s.w else s.w * s.h
    Unit1 -> 1.0
    is Many -> s.items.sumOf { area(it) }
}

inline fun <T, R> Outcome<T>.map(f: (T) -> R): Outcome<R> = when (this) {
    is Outcome.Success -> Outcome.Success(f(value))
    is Outcome.Failure -> this
    Outcome.Pending -> Outcome.Pending
}

fun grade(n: Int, strict: Boolean = false): String = when {
    n < 0 || n > 100 -> throw IllegalArgumentException("n=$n")
    n in 90..100 && !strict -> "A"
    n % 2 == 0 -> when (n / 10) {
        9, 8 -> "B"
        in 5..7 -> "C"
        else -> "D"
    }
    else -> "odd"
}

fun kind(o: Any?): String = when (o) {
    null -> "null"
    0, 1 -> "bit"
    is Int -> "int${o + 1}"
    is String -> if (o.length > 3) "long" else "short"
    is Collection<*> -> "size${o.size}"
    is IntArray -> "ints${o.sum()}"
    in listOf('a', 'b') -> "letter"
    else -> o.javaClass.simpleName
}

fun color(s: String) = when (s) {
    "red", "crimson" -> 0xFF0000
    "green" -> 0x00FF00
    "Aa", "BB" -> 7
    else -> s.toIntOrNull() ?: -1
}

internal fun testSealed() {
    p("kt.area", "%.3f".format(java.util.Locale.ROOT, area(Many(Circle(1.0), Rect(2.0, 3.0), Rect(2.0, 2.0), Unit1))))
    p("kt.outcome", listOf(Outcome.Success(3), Outcome.Failure(4), Outcome.Pending).map { it.map { v -> v * 2 } })
    p("kt.grade", listOf(95, 88, 60, 12, 33).joinToString("") { grade(it) } + grade(95, true) + grade(94, strict = true))
    p("kt.kind", listOf(null, 1, 41, "abcd", "x", setOf(1), intArrayOf(2, 3), 'b', 'z').joinToString { kind(it) })
    p("kt.color", listOf("crimson", "green", "Aa", "BB", "12", "?").map(::color))
    p("kt.names", Unit1.name + Circle(0.0).name)
}
