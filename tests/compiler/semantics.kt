@file:Suppress("DEPRECATION", "NOTHING_TO_INLINE", "UNCHECKED_CAST")

import kotlinx.atomicfu.*
import kotlin.coroutines.*
import System.Threading.Barrier
import System.Threading.Thread
import System.Threading.ThreadStart

internal open class Base {
    protected val state = atomic(0)
    protected val sharedState = atomic(3)
}

internal class Derived : Base() {
    fun inc() = state.incrementAndGet()
    fun alias() = sharedState
    fun run() {
        check(inc() == 1)
        check(sharedState.incrementAndGet() == 4 && alias() === sharedState)
    }
}

class Reordered {
    private val ref = atomic<Any>("a")
    private var order = 0
    private fun next(): String { check(++order == 1); return "b" }
    private fun prev(): String { check(++order == 2); return "a" }

    fun run() {
        check((ref as AtomicRef<String>).compareAndSet(update = next(), expect = prev()))
        check(ref.value == "b" && order == 2)
    }
}

private inline fun AtomicInt.ignore(): Int = 17

class ArrayEvaluation {
    private val cells = AtomicIntArray(1)
    private var calls = 0
    private var indexes = 0
    private fun tick() = ++calls
    private fun index(): Int { indexes++; return 4 }

    private inline fun failsBeforeArguments(block: () -> Unit) {
        val before = indexes
        var failed = false
        try {
            block()
        } catch (e: Throwable) {
            failed = true
        }
        check(failed && calls == 0 && indexes == before + 1)
    }

    fun run() {
        failsBeforeArguments { cells[index()].getAndAdd(tick()) }
        failsBeforeArguments { cells[-index()].addAndGet(tick()) }
        failsBeforeArguments { cells[index()].compareAndSet(tick(), tick()) }
        failsBeforeArguments { cells[index()].ignore() }
        failsBeforeArguments { cells[index()].value = tick() }
        failsBeforeArguments { cells[index()].update { tick() } }
        failsBeforeArguments { suspendedRefs[index()].value = tick().toString() }
        val other = RemoteStorage()
        failsBeforeArguments { other.bitsArray[index()].getAndAdd(tick()) }
        check(cells[0].ignore() == 17)
        check(cells[0].getAndAdd(tick()) == 0 && calls == 1)
    }
}

private val suspendedRefs = atomicArrayOfNulls<String>(1)
private var waiting: Continuation<String>? = null
private suspend fun fetch(): String = suspendCoroutine { waiting = it }
private suspend fun store() { suspendedRefs[0].value = fetch() }

fun checkSuspension() {
    var done = false
    ::store.startCoroutine(object : Continuation<Unit> {
        override val context = EmptyCoroutineContext
        override fun resumeWith(result: Result<Unit>) {
            result.getOrThrow()
            done = true
        }
    })
    check(!done && suspendedRefs[0].value == null)
    waiting!!.resume("OK")
    check(done && suspendedRefs[0].value == "OK")
}

// The barriers separate iterations. There is no synchronization between
// either store and the subsequent load on the other location.
class StoreBuffering {
    private val a = atomic(false)
    private val b = atomic(false)
    private var other = false
    private val barrier = Barrier(2)

    private fun worker(rounds: Int) {
        repeat(rounds) {
            barrier.SignalAndWait()
            b.value = true
            other = a.value
            barrier.SignalAndWait()
        }
    }

    fun run(rounds: Int) {
        val thread = Thread(ThreadStart { worker(rounds) })
        thread.Start()
        var missed = 0
        repeat(rounds) {
            a.value = false
            b.value = false
            barrier.SignalAndWait()
            a.value = true
            val observed = b.value
            barrier.SignalAndWait()
            if (!observed && !other) missed++
        }
        thread.Join()
        check(missed == 0) { "Both reads were false in $missed/$rounds iterations" }
    }
}

class GenericBox<T>(initial: T) {
    private val cell = atomic(initial)

    fun cycle(next: T): T {
        var tries = 0
        return cell.updateAndGet {
            check(++tries <= 2) { "Uncontended CAS lost the original reference" }
            next
        }
    }
}
