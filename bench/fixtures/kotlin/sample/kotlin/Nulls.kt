package sample.kotlin

class Node(val value: Int, var next: Node? = null) {
    lateinit var tag: String
    val tagged get() = this::tag.isInitialized
}

fun chainSum(n: Node?): Int {
    var at = n
    var sum = 0
    while (at != null) {
        sum += at.value
        at = at.next
    }
    return sum
}

fun third(n: Node?): Int? = n?.next?.next?.value

fun describe(s: String?, fallback: String?): String {
    val t = s?.takeIf { it.isNotBlank() } ?: fallback ?: return "none"
    return t.trim()
}

fun lengthOf(a: Any?): Int = (a as? CharSequence)?.length ?: -1

fun mustHave(n: Node?): Int {
    checkNotNull(n) { "node missing" }
    return n.value + (n.next ?: error("no next")).value
}

internal fun testNulls() {
    val n = Node(1, Node(2, Node(3)))
    p("kt.chain", "${chainSum(n)} ${chainSum(null)} ${third(n)} ${third(n.next)}")
    p("kt.elvis", describe(" a ", null) + describe("  ", "b") + describe(null, null))
    p("kt.safeCast", "${lengthOf("four")} ${lengthOf(4)} ${lengthOf(null)}")
    p("kt.must", mustHave(n).toString() + runCatching { mustHave(Node(1)) }.exceptionOrNull()?.message + runCatching { mustHave(null) }.exceptionOrNull()?.message)
    val before = n.tagged
    n.tag = "set"
    p("kt.lateinit", "$before ${n.tagged} ${n.tag}")
    try {
        println(n.next!!.tag)
    } catch (e: UninitializedPropertyAccessException) {
        p("kt.uninit", e.message)
    }
}
