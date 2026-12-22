package sample.kotlin

class Request @JvmOverloads constructor(val url: String, val method: String = "GET", val retries: Int = 3, vararg val headers: Pair<String, String> = arrayOf("a" to "b")) {
    fun build(sep: String = "|", upper: Boolean = method == "GET", block: (StringBuilder.() -> Unit)? = null): String {
        val sb = StringBuilder(if (upper) url.uppercase() else url).append(sep).append(retries).append(sep).append(headers.size)
        block?.invoke(sb)
        return sb.toString()
    }
}

open class Base {
    open fun greet(name: String = "you", n: Int = 1) = "base $name $n"
}

class Derived : Base() {
    override fun greet(name: String, n: Int) = "derived ${super.greet(name, n)}"
}

tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

fun <T> pick(vararg xs: T, by: (T) -> Int): T? {
    var best: T? = null
    var score = Int.MIN_VALUE
    for (x in xs) {
        val s = by(x)
        if (s > score) { score = s; best = x }
    }
    return best
}

fun nested(n: Int): Int {
    fun fib(k: Int): Int = if (k < 2) k else fib(k - 1) + fib(k - 2)
    var calls = 0
    fun counted(k: Int): Int { calls++; return fib(k) }
    return counted(n) + counted(n - 1) * 100 + calls * 10000
}

internal fun testDefaults() {
    p("kt.request", Request("u").build() + Request("u", "POST", headers = arrayOf()).build("-") { append("!") } + Request("u", retries = 1).build(upper = false))
    p("kt.greet", (Derived() as Base).greet(n = 2))
    p("kt.gcd", gcd(84, 36))
    p("kt.pick", pick("a", "ccc", "bb") { it.length })
    p("kt.nested", nested(10))
}
