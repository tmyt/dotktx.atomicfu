@file:Suppress("NOTHING_TO_INLINE")

import kotlinx.atomicfu.AtomicInt
import kotlinx.atomicfu.AtomicLong
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.getAndUpdate
import kotlinx.atomicfu.loop

private inline fun AtomicInt.addConditionally(delta: Int, condition: (Int) -> Boolean): Boolean {
    while (true) {
        val cur = value
        if (!condition(cur)) return false
        if (compareAndSet(cur, cur + delta)) return true
    }
}

internal inline fun AtomicLong.bump(by: Long): Long = getAndUpdate { it + by }
private inline fun AtomicLong.bump(): Long = bump(1L)
private inline fun <T> AtomicInt.readAs(block: (Int) -> T): T = block(value)

private inline fun AtomicInt.escape() = this
private inline fun AtomicInt.proxy() = escape()
private fun AtomicLong.readNonInline() = value

class Extensions<T>(private val payload: T) {
    private val bits = atomic(2)
    private val other = atomic(4)
    private val wide = atomic(10000000000L)
    private var reads = 0

    private fun owner(): Extensions<T> { reads++; return this }

    private inline fun AtomicInt.matches(predicate: (T, Int) -> Boolean): Boolean {
        loop { return predicate(payload, it) }
    }

    private fun early(): Int {
        bits.addConditionally(1) { if (it == 9) return it else false }
        return -1
    }

    fun run() {
        var attempts = 0
        check(owner().bits.addConditionally(2) {
            if (++attempts == 1) bits.value = 7
            it < 8
        })
        check(attempts == 2 && reads == 1 && bits.value == 9)
        check(early() == 9)
        check(!other.addConditionally(3) { it > 4 })
        check(other.matches { x, n -> x == payload && n == 4 })
        check(bits.readAs { payload } == payload)
        check(wide.bump() == 10000000000L)
        check(wide.bump(5L) == 10000000001L)
        check(wide.value == 10000000006L)
    }
}

class ExtensionFallback {
    private val shared = atomic(1)
    private val nonInline = atomic(5L)

    fun run() {
        val alias = shared.proxy()
        check(shared.addConditionally(3) { it == 1 })
        check(alias === shared && alias.value == 4)
        check(nonInline.readNonInline() == 5L)
    }
}

private inline var AtomicInt.twice: Int
    get() = value * 2
    set(next) { value = next / 2 }

internal class WithinModule {
    internal val local = atomic(1)
}

class ExtensionProperties {
    private val counter = atomic(5)
    fun run() {
        check(counter.twice == 10)
        counter.twice = 42
        check(counter.value == 21)
        val other = WithinModule()
        check(other.local.addConditionally(3) { it == 1 })
        check(other.local.value == 4)
    }
}
