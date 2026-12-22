package sample.kotlin

private const val TESTS = 14

internal fun p(key: String, value: Any?) = println(key + "=" + value.toString().replace("\n", "\\n"))

fun main() {
    for (i in 0 until TESTS) {
        try {
            run(i)
        } catch (t: Throwable) {
            p("test$i", "threw $t")
        }
    }
}

private fun run(i: Int) {
    if (i == 0) testData()
    if (i == 1) testSealed()
    if (i == 2) testNulls()
    if (i == 3) testExtensions()
    if (i == 4) testInline()
    if (i == 5) testDelegates()
    if (i == 6) testObjects()
    if (i == 7) testDefaults()
    if (i == 8) testCoroutines()
    if (i == 9) testCollections()
    if (i == 10) testLoops()
    if (i == 11) testOperators()
    if (i == 12) testDsl()
    if (i == 13) testInventory()
}
