package sample.kotlin

data class Mob(val name: String, val biome: String, val hp: Int, val drops: Set<String>)

private val mobs = listOf(
    Mob("zombie", "plains", 20, setOf("flesh", "iron")),
    Mob("husk", "desert", 20, setOf("flesh")),
    Mob("creeper", "plains", 18, setOf("powder")),
    Mob("golem", "plains", 100, setOf("iron", "poppy")),
)

fun stats(ms: List<Mob>): Map<String, Pair<Int, Double>> =
    ms.groupBy(Mob::biome).mapValues { (_, v) -> v.size to v.map { it.hp }.average() }.toSortedMap()

fun rank(ms: List<Mob>): List<String> = ms.flatMap { m -> m.drops.map { it to m.hp } }
    .groupingBy { it.first }
    .fold(0) { acc, (_, hp) -> acc + hp }
    .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
    .map { (k, v) -> "$k:$v" }

fun matrix(n: Int): Array<IntArray> = Array(n) { r -> IntArray(n) { c -> r * n + c } }

fun transpose(m: Array<IntArray>) = Array(m[0].size) { c -> IntArray(m.size) { r -> m[r][c] } }

internal fun testCollections() {
    p("kt.stats", stats(mobs))
    p("kt.rank", rank(mobs))
    p("kt.window", (1..6).toList().windowed(3, 2).map { it.sum() } + (1..5).chunked(2) { it.last() })
    p("kt.partition", mobs.partition { it.hp > 18 }.let { (a, b) -> "${a.size}/${b.size}" })
    p("kt.assoc", mobs.associate { it.name.first() to it.hp }.filterKeys { it != 'h' }.maxByOrNull { it.value }?.key)
    p("kt.matrix", transpose(matrix(3)).joinToString(";") { it.joinToString(",") })
    p("kt.build", buildList { add(1); addAll(listOf(2, 3)); removeAt(0) } + buildMap { put("a", 1) }.values)
    p("kt.sum", mobs.sumOf { it.hp } + mobs.minOf { it.hp } + mobs.indexOfFirst { "poppy" in it.drops })
    val (first, second) = "k=v=w".split('=', limit = 2)
    p("kt.destructure", "$first $second")
}
