package sample.kotlin

@DslMarker
annotation class ConfigDsl

@ConfigDsl
class Section(val name: String) {
    private val entries = LinkedHashMap<String, Any>()
    private val children = ArrayList<Section>()

    infix fun String.to(v: Any) { entries[this] = v }

    fun section(name: String, init: Section.() -> Unit) { children += Section(name).apply(init) }

    fun render(depth: Int = 0): String = buildString {
        append("  ".repeat(depth)).append(name).appendLine(" {")
        for ((k, v) in entries) {
            append("  ".repeat(depth + 1)).append(k).append(" = ")
            appendLine(when (v) {
                is String -> "\"$v\""
                is List<*> -> v.joinToString(prefix = "[", postfix = "]")
                else -> v
            })
        }
        children.forEach { append(it.render(depth + 1)) }
        append("  ".repeat(depth)).appendLine("}")
    }
}

fun config(init: Section.() -> Unit) = Section("root").apply(init)

internal fun testDsl() {
    val c = config {
        "title" to "demo"
        "ports" to listOf(1, 2)
        section("video") {
            "fps" to 60
            section("hdr") { "on" to true }
        }
    }
    p("kt.dsl", c.render())
}
