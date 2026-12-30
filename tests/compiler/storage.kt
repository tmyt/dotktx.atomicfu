@file:Suppress("DEPRECATION", "NOTHING_TO_INLINE")

import kotlinx.atomicfu.*

private val top = atomic(7L)
private val topRef = atomic<Item?>(null)
private object Singleton {
    private val value = atomic(10)
    fun next() = value.incrementAndGet()
}

private data class Item(val code: Int)

private inline fun AtomicBoolean.flip() = getAndUpdate { !it }
private inline fun <T> AtomicRef<T>.swap(next: T): T = getAndSet(next)

class Storage<T>(initial: T) {
    private val flag = atomic(false)
    private val ref = atomic<Item?>(null)
    private val generic = atomic(initial)
    private val ints = AtomicIntArray(3)
    private val longs = AtomicLongArray(3)
    private val flags = AtomicBooleanArray(3)
    private val refs = atomicArrayOfNulls<Item>(3)
    private var count = 0

    private fun index() = ++count

    fun run(first: T, second: T) {
        check(!flag.value && flag.compareAndSet(false, true))
        check(flag.flip() && !flag.value)
        check(!flag.getAndSet(true))
        flag.lazySet(false)
        check(!flag.value)
        val one = Item(1)
        val two = Item(1)
        check(one == two && one !== two)
        check(ref.compareAndSet(null, one))
        check(!ref.compareAndSet(two, null))
        check(ref.value === one)
        check(ref.getAndUpdate { two } === one)
        check(ref.swap(null) === two)
        ref.lazySet(one)
        check(ref.getAndSet(null) === one)
        ref.value = two
        check(ref.value === two)
        topRef.value = one
        check(topRef.value === one)
        topRef.lazySet(two)
        check(topRef.getAndSet(null) === two && topRef.value == null)
        check(generic.compareAndSet(first, second))
        check(generic.value === second)
        generic.value = first
        check(generic.getAndSet(second) === first)

        check(ints.size == 3 && flags.size == 3 && longs.size == 3 && refs.size == 3)
        ints[0].value = 1
        check(ints[0].getAndAdd(3) == 1 && ints[0].value == 4)
        check(ints[index()].updateAndGet { it + 8 } == 8)
        check(count == 1 && ints[1].value == 8)
        check(longs[1].getAndIncrement() == 0L && longs[1].value == 1L)
        check(!flags[2].flip() && flags[2].value)
        check(refs[0].compareAndSet(null, one))
        check(!refs[0].compareAndSet(two, null))
        check(refs[0].getAndSet(two) === one && refs[0].value === two)
        refs[index()].value = one
        check(count == 2 && refs[2].value === one)
        refs[2].lazySet(null)
        check(refs[2].value == null && refs[0].value === two)
        check(Singleton.next() == 11)
        check(top.getAndIncrement() == 7L)
        top.update { it * 2 }
        check(top.value == 16L)
    }
}

private var globalDelegate by atomic(5)
class Delegates {
    private val backing = atomic(2)
    var alias by backing
    var wide by atomic(10000000000L)
    var ready by atomic(false)
    var name by atomic<String?>(null)

    fun run() {
        alias = 5
        check(backing.incrementAndGet() == 6 && alias == 6)
        wide++
        check(wide == 10000000001L)
        ready = true
        check(ready && name == null)
        name = "test"
        check(name == "test")
        globalDelegate++
        check(globalDelegate == 6)
    }
}

private inline fun <T> AtomicRef<T>.replaceIf(next: T, test: (T) -> Boolean): Boolean = loop { cur ->
    if (!test(cur)) return false
    if (compareAndSet(cur, next)) return true
}

class Delayed {
    private val start: AtomicInt
    private val end: AtomicRef<String>

    init {
        start = atomic(10)
        end = atomic("first")
    }

    fun run() {
        check(start.addAndGet(5) == 15)
        check(end.replaceIf("last") { it == "first" })
        check(!end.replaceIf("lost") { it == "first" })
        check(end.value == "last")
    }
}

class Traced {
    private val trace = Trace(32)
    private val current = atomic(0, trace.named("current"))
    private val cast = atomic<Any>("ok")

    @Suppress("UNCHECKED_CAST")
    fun run() {
        trace { "updating ${current.value}" }
        current.update { it + 1 }
        trace.append("done", current.value)
        check(current.value == 1)
        check((cast as AtomicRef<String>).value.length == 2)
    }
}
