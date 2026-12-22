package sample.kotlin

/** The kind of class a Kotlin mod is made of: state, events and generics together. */
class Inventory(size: Int, private val onChange: (slot: Int, old: Stack?, new: Stack?) -> Unit = { _, _, _ -> }) : Iterable<Inventory.Stack> {
    data class Stack(val item: String, val count: Int) {
        init { require(count in 1..MAX) }
        fun merge(o: Stack): Pair<Stack, Stack?> {
            if (o.item != item) return this to o
            val total = count + o.count
            return if (total <= MAX) copy(count = total) to null else copy(count = MAX) to o.copy(count = total - MAX)
        }
    }

    private val slots = arrayOfNulls<Stack>(size)

    operator fun get(i: Int): Stack? = slots.getOrNull(i)

    operator fun set(i: Int, s: Stack?) {
        val old = slots[i]
        if (old == s) return
        slots[i] = s
        onChange(i, old, s)
    }

    fun add(stack: Stack): Stack? {
        var rest: Stack? = stack
        for (pass in 0..1) for (i in slots.indices) {
            val r = rest ?: return null
            val at = this[i]
            if (pass == 0 && at != null) {
                val (merged, left) = at.merge(r)
                this[i] = merged
                rest = left
            } else if (pass == 1 && at == null) {
                this[i] = r
                rest = null
            }
        }
        return rest
    }

    inline fun removeIf(pred: (Stack) -> Boolean): Int {
        var n = 0
        for (i in 0 until capacity) {
            val s = this[i] ?: continue
            if (pred(s)) { this[i] = null; n += s.count }
        }
        return n
    }

    val capacity get() = slots.size

    override fun iterator() = slots.asSequence().filterNotNull().iterator()

    companion object { const val MAX = 64 }
}

internal fun testInventory() {
    val log = StringBuilder()
    val inv = Inventory(3) { slot, old, new -> log.append("$slot:${old?.count ?: 0}>${new?.count ?: 0} ") }
    inv.add(Inventory.Stack("dirt", 60))
    inv.add(Inventory.Stack("stone", 1))
    inv.add(Inventory.Stack("dirt", 10))
    val rest = inv.add(Inventory.Stack("sand", 5))
    p("kt.inventory", "${inv.toList().map { it.item + it.count }} $rest $log")
    p("kt.remove", "${inv.removeIf { it.item == "dirt" }} ${inv.count()} ${inv[7]}")
}
