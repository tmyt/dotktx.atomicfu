@file:Suppress("DEPRECATION")

import kotlinx.atomicfu.*

internal val remoteTop = atomic(5L)

internal class RemoteStorage {
    val publicInInternal = atomic(3)
    internal val bitsArray = AtomicIntArray(3)
    internal val readyFlag = atomic(false)
    internal val labels = atomicArrayOfNulls<String>(2)
}

class StaticStorage {
    companion {
        private val staticCount = atomic(40L)

        fun next(): Long {
            check(staticCount.bump() == 40L)
            return staticCount.updateAndGet { it + 1 }
        }
    }
}

@Suppress("NOTHING_TO_INLINE")
private inline fun AtomicLong.bump(): Long = getAndIncrement()
