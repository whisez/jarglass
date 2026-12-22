package sample.kotlin

data class Vec(val x: Double, val y: Double) {
    operator fun plus(o: Vec) = Vec(x + o.x, y + o.y)
    operator fun times(k: Double) = Vec(x * k, y * k)
    operator fun unaryMinus() = Vec(-x, -y)
    operator fun get(i: Int) = when (i) { 0 -> x; 1 -> y; else -> throw IndexOutOfBoundsException("$i") }
    operator fun invoke(o: Vec) = x * o.x + y * o.y
    operator fun rangeTo(o: Vec) = generateSequence(this) { it + (o + -this) * 0.5 }.take(3).toList()
}

operator fun Double.times(v: Vec) = v * this

class Grid(private val w: Int, h: Int) {
    private val cells = CharArray(w * h) { '.' }
    operator fun get(x: Int, y: Int) = cells[y * w + x]
    operator fun set(x: Int, y: Int, c: Char) { cells[y * w + x] = c }
    operator fun iterator() = cells.iterator()
}

class Version(val parts: List<Int>) : Comparable<Version> {
    override operator fun compareTo(other: Version): Int {
        for (i in 0 until maxOf(parts.size, other.parts.size)) {
            val c = (parts.getOrElse(i) { 0 }).compareTo(other.parts.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }
    override fun equals(other: Any?) = other is Version && compareTo(other) == 0
    override fun hashCode() = parts.dropLastWhile { it == 0 }.hashCode()
}

fun v(s: String) = Version(s.split('.').map(String::toInt))

internal fun testOperators() {
    val a = Vec(1.0, 2.0)
    p("kt.vec", "${a + 2.0 * a} ${-a} ${a[1]} ${a(Vec(3.0, 4.0))} ${(a..Vec(3.0, 2.0)).size}")
    val g = Grid(2, 2)
    g[1, 0] = 'x'
    var s = ""
    for (c in g) s += c
    p("kt.grid", s + g[1, 0])
    p("kt.version", "${v("1.20.1") > v("1.9")} ${v("1.0") == v("1")} ${v("1.0") === v("1.0")} ${v("2.1") in v("2")..v("3")}")
    var n: Int? = 5
    n = n?.inc()
    var i = 3
    val r = i++ + ++i
    p("kt.inc", "$n $r $i ${1.0 == 1.0f.toDouble()} ${0.1 + 0.2} ${7 / 2} ${-7 % 3} ${-7.mod(3)}")
}
