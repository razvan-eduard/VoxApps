package com.voxapps.preferences

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

class VoxDataStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    /**
     * One thread that runs the tasks of a queue, and a dispatcher that runs a coroutine inline when
     * it is already on that thread and queues it otherwise: the shape of
     * `Dispatchers.Main.immediate`.
     */
    private class ImmediateLooper : CoroutineDispatcher() {
        private val tasks = LinkedBlockingQueue<Runnable>()
        val thread = Thread({
            try {
                while (true) tasks.take().run()
            } catch (_: InterruptedException) {
            }
        }, "looper").apply {
            isDaemon = true
            start()
        }

        override fun isDispatchNeeded(context: CoroutineContext) = Thread.currentThread() !== thread

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.put(block)
        }

        fun post(task: () -> Unit) {
            tasks.put(Runnable(task))
        }
    }

    @Test
    fun `a blocking read returns while a collector on the same thread is inside the init of the store`() {
        // Bytes that are no preferences file: the first read fails, which leaves the store with
        // its coordinator built and its init still to run.
        val file = folder.newFile("settings.preferences_pb").apply { writeBytes(byteArrayOf(0x0A, 0x7F)) }
        val store = VoxDataStore.create { file }
        assertTrue(runCatching { runBlocking { store.data.first() } }.isFailure)
        assertTrue(file.delete())

        val looper = ImmediateLooper()
        val collectorScope = CoroutineScope(SupervisorJob() + looper)
        val returned = CountDownLatch(1)
        looper.post {
            // Starts inline, so the collection is inside the init when the next line blocks the
            // thread it resumes on.
            store.data.onEach { }.launchIn(collectorScope)
            runBlocking { store.data.first() }
            returned.countDown()
        }
        try {
            assertTrue("the blocking read did not return", returned.await(5, TimeUnit.SECONDS))
        } finally {
            looper.thread.interrupt()
            collectorScope.cancel()
        }
    }
}
