@file:Suppress("DEPRECATION", "NOTHING_TO_INLINE")

import kotlinx.atomicfu.*

internal class Increment(val delta: Int)

context(step: Increment)
internal inline fun AtomicInt.stepBy(): Int = updateAndGet { it + step.delta }

class ContextStorage {
    private val contextInt = atomic(0)
    private val contextArray = AtomicIntArray(2)

    context(step: Increment)
    private inline fun AtomicInt.bumpMember(): Int = addAndGet(step.delta)

    fun run() {
        with(Increment(7)) {
            check(contextInt.stepBy() == 7)
            check(contextInt.bumpMember() == 14)
            check(contextArray[1].stepBy() == 7)
            check(contextArray[1].bumpMember() == 14)
        }
    }
}

fun checkOtherFile() {
    val store = RemoteStorage()
    check(remoteTop.compareAndSet(5L, 9L))
    check(remoteTop.getAndIncrement() == 9L)
    check(remoteTop.value == 10L)
    check(store.publicInInternal.addAndGet(2) == 5)
    check(store.publicInInternal.updateAndGet { it * 2 } == 10)
    check(store.readyFlag.compareAndSet(false, true))
    check(store.readyFlag.value)
    check(store.labels.size == 2)
    check(store.labels[1].getAndSet("ok") == null)
    check(store.labels[1].value == "ok")
    store.labels[1].value = "changed"
    check(store.labels[1].value == "changed")
    store.labels[1].lazySet(null)
    check(store.labels[1].value == null)
    var index = 0
    store.bitsArray[++index].value = 11
    check(index == 1 && store.bitsArray[1].getAndAdd(4) == 11)
    check(store.bitsArray[1].value == 15)
    check(StaticStorage.next() == 42L)
}
