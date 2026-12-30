import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.getAndUpdate
import kotlinx.atomicfu.loop
import kotlinx.atomicfu.update
import kotlinx.atomicfu.updateAndGet
import System.Threading.Thread
import System.Threading.ThreadStart

class Counter(initial: Int) {
    private val count = atomic(initial)
    private val total = atomic(10000000000L)
    private var evaluations = 0

    private fun next(): Int = ++evaluations

    fun run() {
        check(count.incrementAndGet() == 3)
        check(count.getAndIncrement() == 3)
        check(count.getAndDecrement() == 4)
        check(count.decrementAndGet() == 2)
        check(count.addAndGet(8) == 10)
        check(count.getAndAdd(next()) == 10)
        check(count.value == 11 && evaluations == 1)
        count.lazySet(2)
        check(count.compareAndSet(next(), next()))
        check(count.value == 3 && evaluations == 3)
        count.value = 5
        check(count.compareAndSet(update = next(), expect = next()))
        check(count.value == 4 && evaluations == 5)
        check(!count.compareAndSet(2, 12))
        check(count.getAndSet(Int.MAX_VALUE) == 4)
        check(count.getAndAdd(1) == Int.MAX_VALUE)
        check(count.value == Int.MIN_VALUE)
        count.value = 0
        count += 8
        count -= 8

        check(total.getAndAdd(3L) == 10000000000L)
        total += 6L
        total -= 1L
        check(total.value == 10000000008L)
        check(total.incrementAndGet() == 10000000009L)
        check(total.getAndDecrement() == 10000000009L)
        check(total.decrementAndGet() == 10000000007L)
        check(total.getAndIncrement() == 10000000007L)
        check(total.addAndGet(-8L) == 10000000000L)
        check(total.compareAndSet(10000000000L, 3L))
        check(!total.compareAndSet(10000000000L, 4L))
        check(total.getAndSet(Long.MAX_VALUE) == 3L)
        check(total.getAndIncrement() == Long.MAX_VALUE)
        check(total.value == Long.MIN_VALUE)
        total.lazySet(4L)
        check(total.value == 4L)
        total.value = 0L
    }

    private fun add() {
        repeat(10000) {
            count.update { it + 1 }
            total.update { it + 1000000L }
        }
    }

    fun contend() {
        val worker = Thread(ThreadStart { add() })
        worker.Start()
        add()
        worker.Join()
        check(count.value == 20000)
        check(total.value == 20000000000L)
    }
}

class InlineCounter<T>(val payload: T) {
    private val count = atomic(1)
    private val state = atomic(10000000000L)

    private fun close(): Boolean {
        state.update { old ->
            if (old < 0) return false
            -old
        }
        return true
    }

    private fun take(): T {
        state.loop { old ->
            if (old < 0) {
                state.value = -old
                return@loop
            }
            if (state.compareAndSet(old, 0L)) return payload
        }
    }

    private fun readCount(): Int {
        count.loop { current ->
            if (current > 0) return current
        }
    }

    fun run() {
        var attempts = 0
        val old = count.getAndUpdate {
            attempts++
            if (attempts == 1) count.value = 5
            it + 1
        }
        check(attempts == 2 && old == 5 && count.value == 6)
        check(count.updateAndGet { it * 2 } == 12)
        check(readCount() == 12)
        check(state.getAndUpdate { it + 1 } == 10000000000L)
        check(state.updateAndGet { it + count.value } == 10000000013L)
        check(close() && !close())
        check(take() == payload && state.value == 0L)
    }
}

class Fallback {
    private val escaped = atomic(1)
    private val flag = atomic(false)
    private val ref = atomic<String?>(null)
    private val referenced = atomic(9L)
    val exposed = atomic(4)

    fun alias() = escaped

    fun run() {
        val other = alias()
        check(escaped.incrementAndGet() == 2)
        check(other.value == 2 && other === escaped)
        escaped.update { it + 1 }
        check(other.value == 3)
        check(flag.compareAndSet(false, true))
        check(ref.compareAndSet(null, "ok"))
        val property = this::referenced
        check(referenced.incrementAndGet() == 10L)
        check(property.get().value == 10L)
    }
}

fun main(args: Array<String>) {
    check(GenericBox("old").cycle("new") == "new")
    // The unlowered runtime loses boxed value identity for unconstrained T.
    if (args.firstOrNull() == "direct") check(GenericBox(1200).cycle(1300) == 1300)
    Derived().run()
    Reordered().run()
    kotlinx.atomicfu.checkOverload()
    ArrayEvaluation().run()
    checkSuspension()
    StoreBuffering().run(100000)
    val counter = Counter(2)
    counter.run()
    counter.contend()
    InlineCounter("payload").run()
    Extensions("payload").run()
    ExtensionFallback().run()
    ExtensionProperties().run()
    ContextStorage().run()
    checkOtherFile()
    Storage("a").run("a", "b")
    Delegates().run()
    Delayed().run()
    Traced().run()
    val fallback = Fallback()
    fallback.run()
    check(fallback.exposed.value == 4)
    println("OK")
}
