package sample.kotlin

import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine

/** A tiny event loop, so that suspend functions really suspend and resume. */
class Loop {
    private val queue = ArrayDeque<() -> Unit>()
    val log = mutableListOf<String>()

    suspend fun delay(name: String): String = suspendCoroutine { c -> queue.addLast { log += "resume $name"; c.resume(name) } }

    suspend fun fail(m: String): Nothing = suspendCoroutine { c -> queue.addLast { c.resumeWithException(IllegalStateException(m)) } }

    fun <T> run(block: suspend () -> T): T {
        var result: Result<T>? = null
        block.startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
        while (result == null) queue.removeFirst().invoke()
        return result!!.getOrThrow()
    }
}

suspend fun Loop.fetchAll(names: List<String>): Int {
    var total = 0
    for ((i, n) in names.withIndex()) {
        if (n.isEmpty()) continue
        val r = delay(n)
        total += r.length * (i + 1)
        if (total > 100) return -1
    }
    return total
}

suspend fun Loop.guarded(): String = try {
    delay("before")
    fail("boom")
} catch (e: IllegalStateException) {
    "caught ${e.message} " + delay("after")
} finally {
    log += "finally"
}

suspend fun direct(x: Int): Int = suspendCoroutineUninterceptedOrReturn { c ->
    if (x > 0) x * 2 else { c.resume(-1); COROUTINE_SUSPENDED }
}

fun primes(): Sequence<Int> = sequence {
    yield(2)
    var n = 3
    while (true) {
        if ((3..n / 2 step 2).none { n % it == 0 }) yield(n)
        n += 2
    }
}

fun fibonacci() = generateSequence(1 to 1) { (a, b) -> b to a + b }.map { it.first }

internal fun testCoroutines() {
    val l = Loop()
    p("kt.suspend", l.run { l.fetchAll(listOf("aa", "", "bbb")) })
    p("kt.guarded", "${l.run { l.guarded() }} ${l.log}")
    p("kt.direct", "${l.run { direct(4) + direct(1) }} ${l.run { direct(0) }}")
    p("kt.sequence", primes().takeWhile { it < 40 }.toList())
    p("kt.generate", fibonacci().drop(5).take(5).joinToString())
}
