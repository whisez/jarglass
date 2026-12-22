package sample.kotlin

import kotlin.properties.Delegates
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

class Clamp(private val range: IntRange) : ReadWriteProperty<Any?, Int> {
    private var v = range.first
    override fun getValue(thisRef: Any?, property: KProperty<*>) = v
    override fun setValue(thisRef: Any?, property: KProperty<*>, value: Int) { v = value.coerceIn(range) }
}

interface Store {
    fun get(k: String): String?
    fun put(k: String, v: String)
    val size: Int
}

class MapStore : Store {
    private val m = LinkedHashMap<String, String>()
    override fun get(k: String) = m[k]
    override fun put(k: String, v: String) { m[k] = v }
    override val size get() = m.size
}

class LoggingStore(private val inner: Store, val log: MutableList<String>) : Store by inner {
    override fun put(k: String, v: String) {
        log += "put $k"
        inner.put(k, v)
    }
}

class Settings(map: Map<String, Any>) {
    val name: String by map
    var volume by Clamp(0..10)
    var watched: Int by Delegates.observable(1) { prop, old, new -> trail += "${prop.name}:$old->$new" }
    val trail = mutableListOf<String>()
    val heavy by lazy(LazyThreadSafetyMode.NONE) { trail += "lazy"; name.length }
}

internal fun testDelegates() {
    val s = Settings(mapOf("name" to "cfg"))
    s.volume = 50
    s.watched = 4
    p("kt.delegates", "${s.name} ${s.volume} ${s.heavy + s.heavy} ${s.trail}")
    val l = LoggingStore(MapStore(), mutableListOf())
    l.put("a", "1")
    p("kt.by", "${l.get("a")} ${l.size} ${l.log}")
}
