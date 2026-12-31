@file:Suppress("NOTHING_TO_INLINE")

package kotlinx.atomicfu

private val overloaded = atomic(7)
private inline fun AtomicInt.update(delta: Int): Int = addAndGet(delta)

fun checkOverload() {
    check(overloaded.update(3) == 10)
    overloaded.update { it + 1 }
    check(overloaded.value == 11)
}
