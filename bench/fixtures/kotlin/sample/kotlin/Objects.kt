package sample.kotlin

object Registry {
    private val names = sortedMapOf<String, Int>()
    @JvmStatic
    fun register(n: String): Int = names.getOrPut(n) { names.size }
    @JvmField
    val VERSION = "1." + 2
    const val MAX = 64
    operator fun contains(n: String) = n in names
}

class Item private constructor(val id: Int, val name: String) {
    companion object Factory {
        private var next = 10
        @JvmStatic
        fun create(name: String) = Item(next++, name)
        const val DEFAULT = "stone"
    }

    inner class Stack(val n: Int) {
        fun show() = "$n x ${this@Item.name}#$id"
    }

    object Empty {
        override fun toString() = "empty"
    }
}

abstract class Machine(protected var energy: Int) {
    var ticks = 0
        private set
    abstract val cost: Int
    open fun tick() {
        ticks++
        if (energy >= cost) energy -= cost else onEmpty()
    }
    protected abstract fun onEmpty()
}

internal fun testObjects() {
    p("kt.object", "${Registry.register("b")}${Registry.register("a")}${Registry.register("b")} ${"a" in Registry} ${"z" !in Registry} ${Registry.VERSION} ${Registry.MAX}")
    val i = Item.create("ruby")
    p("kt.companion", "${i.Stack(3).show()} ${Item.create(Item.DEFAULT).id} ${Item.Empty}")
    var empty = 0
    val m = object : Machine(5) {
        override val cost = 2
        override fun onEmpty() { empty += energy }
    }
    repeat(4) { m.tick() }
    p("kt.anonymous", "${m.ticks} $empty")
}
