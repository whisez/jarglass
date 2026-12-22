package sample.kotlin

inline fun <T> measure(log: MutableList<String>, name: String, crossinline body: () -> T): T {
    log += "start $name"
    try {
        return body()
    } finally {
        log += "end $name"
    }
}

inline fun <reified T> Iterable<*>.firstOf(): T? {
    for (e in this) if (e is T) return e
    return null
}

inline fun IntArray.eachIndexed(action: (Int, Int) -> Unit) {
    for (i in indices) action(i, this[i])
}

fun findIndex(a: IntArray, v: Int): Int {
    a.eachIndexed { i, x -> if (x == v) return i }
    return -1
}

fun compute(log: MutableList<String>, n: Int): Int = measure(log, "outer") {
    val a = measure(log, "inner$n") { n * 2 }
    listOf(1, 2, 3).filter { it != n }.sumOf { it * a }
}

fun makeCounter(): () -> Int {
    var c = 0
    return { ++c }
}

fun higher(f: (Int) -> (Int) -> Int): Int = f(3)(4)

fun interface Rule {
    fun check(s: String): Boolean
    fun and(o: Rule) = Rule { check(it) && o.check(it) }
}

internal fun testInline() {
    val log = mutableListOf<String>()
    p("kt.measure", "${compute(log, 2)} $log")
    p("kt.reified", "${listOf(1, "a", 2.5).firstOf<Double>()} ${listOf(1).firstOf<String>()}")
    p("kt.nonlocal", "${findIndex(intArrayOf(5, 6, 7), 7)} ${findIndex(intArrayOf(), 1)}")
    val c = makeCounter()
    c(); c()
    p("kt.closure", c() + makeCounter()())
    p("kt.higher", higher { a -> { b -> a * 10 + b } })
    val r = Rule { it.length > 2 }.and { it.startsWith("a") }
    p("kt.funInterface", "${r.check("abc")} ${r.check("ab")} ${r.check("xyz")}")
    p("kt.label", run outer@{
        listOf(1, 2, 3).forEach { if (it == 2) return@outer it * 100 }
        0
    })
}
