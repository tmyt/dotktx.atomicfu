import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore

fun main() {
    runBlocking {
        val q = Channel<Int>(Channel.UNLIMITED)
        for (i in 0 until 4096) q.send(i)
        q.close()
        for (i in 0 until 4096) check(q.receive() == i)
        check(q.receiveCatching().isClosed)
        println("PASS Channel UNLIMITED, 4096")
        val bounded = Channel<Int>(7)
        val sender = launch {
            for (i in 0 until 1024) bounded.send(i)
            bounded.close()
        }
        for (i in 0 until 1024) check(bounded.receive() == i)
        sender.join()
        println("PASS Channel 7, 1024")
        val gate = Semaphore(1, 1)
        val jobs = (0 until 128).map {
            launch(start = CoroutineStart.UNDISPATCHED) {
                gate.acquire()
                gate.release()
            }
        }
        gate.release()
        for (job in jobs) job.join()
        check(gate.availablePermits == 1)
        println("PASS Semaphore, 128 waiters")
    }
}
