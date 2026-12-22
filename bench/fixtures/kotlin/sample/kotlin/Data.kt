package sample.kotlin

data class Point(val x: Int, val y: Int = 0, val label: String? = null) : Comparable<Point> {
    init {
        require(x >= -100) { "x too small: $x" }
    }

    constructor(text: String) : this(text.substringBefore(',').trim().toInt(), text.substringAfter(',').trim().toInt())

    val manhattan: Int get() = kotlin.math.abs(x) + kotlin.math.abs(y)

    override fun compareTo(other: Point) = compareValuesBy(this, other, Point::x, { -it.y })
}

data class Box<T : Any>(var item: T?, val tags: List<String> = emptyList())

@JvmInline
value class Meters(val v: Double) {
    operator fun plus(o: Meters) = Meters(v + o.v)
    val km: Double get() = v / 1000
    override fun toString() = "${v}m"
}

enum class Tier(val level: Int, private val factor: Float) {
    WOOD(0, 1f),
    IRON(2, 2.5f) {
        override fun bonus() = super.bonus() + 1
    },
    DIAMOND(3, 4f);

    open fun bonus() = level * factor

    companion object {
        private val byLevel = entries.associateBy { it.level }
        fun of(level: Int): Tier? = byLevel[level]
    }
}

fun walk(from: Meters, steps: List<Meters>): Meters {
    var sum = from
    for (s in steps) sum += s
    return sum
}

internal fun testData() {
    val a = Point(3, 4)
    val (x, y, l) = a.copy(label = "home")
    p("kt.data", "$a $x$y$l ${a == Point("3, 4")} ${a.hashCode()} ${a.manhattan}")
    p("kt.sorted", listOf(Point(1, 1), Point(0), Point(1, 5)).sorted())
    p("kt.box", Box("v").apply { item = item?.uppercase() }.toString() + Box<Int>(null, listOf("t")))
    p("kt.value", walk(Meters(1.5), listOf(Meters(2.0), Meters(1000.0))).let { "$it ${it.km}" })
    p("kt.enum", Tier.entries.joinToString { "${it.name}:${it.bonus()}" } + Tier.of(2) + Tier.of(9))
    p("kt.require", runCatching { Point(-101) }.exceptionOrNull()?.message)
}
