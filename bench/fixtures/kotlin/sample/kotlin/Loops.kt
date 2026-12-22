package sample.kotlin

fun ranges(): String {
    val sb = StringBuilder()
    for (i in 1..3) sb.append(i)
    for (i in 6 downTo 1 step 2) sb.append(i)
    for (i in 0 until 10 step 4) sb.append(i)
    for (c in 'a'..'e' step 2) sb.append(c)
    for (l in 3L downTo 1L) sb.append(l)
    for ((i, c) in "xy".withIndex()) sb.append(i).append(c)
    return sb.toString()
}

fun labels(m: Array<IntArray>, stop: Int): Int {
    var seen = 0
    outer@ for (row in m) {
        for (v in row) {
            if (v < 0) continue@outer
            if (v == stop) break@outer
            seen++
        }
    }
    return seen
}

fun digits(n: Int): List<Int> {
    var x = n
    val r = ArrayList<Int>()
    do {
        r.add(0, x % 10)
        x /= 10
    } while (x > 0)
    return r
}

fun unsigned(a: UInt, b: UByte): String = "${a + b} ${a.toLong() shl 2} ${(-1).toUInt()} ${a / 3u} ${b.toInt() and 0xF or 0x20 xor 1}"

fun swap(a: IntArray, i: Int, j: Int) {
    a[i] = a[j].also { a[j] = a[i] }
}

internal fun testLoops() {
    p("kt.ranges", ranges())
    p("kt.labels", labels(arrayOf(intArrayOf(1, 2), intArrayOf(3, -1, 4), intArrayOf(5, 9, 6)), 9))
    p("kt.digits", digits(9073))
    p("kt.unsigned", unsigned(10u, 200u))
    p("kt.swap", intArrayOf(1, 2, 3).also { swap(it, 0, 2) }.toList())
}
