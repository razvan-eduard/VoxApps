package com.voxapps.preferences

import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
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

    /**
     * Runs [task] as one task of a looper thread, with a scope on that looper's dispatcher, and
     * fails unless the task returns.
     */
    private fun assertReturnsOnLooper(task: (CoroutineScope) -> Unit) {
        val looper = ImmediateLooper()
        val looperScope = CoroutineScope(SupervisorJob() + looper)
        val returned = CountDownLatch(1)
        looper.post {
            task(looperScope)
            returned.countDown()
        }
        try {
            assertTrue("the blocking call did not return", returned.await(5, TimeUnit.SECONDS))
        } finally {
            looper.thread.interrupt()
            looperScope.cancel()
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

        assertReturnsOnLooper { looperScope ->
            // Starts inline, so the collection is inside the init when the next line blocks the
            // thread it resumes on.
            store.data.onEach { }.launchIn(looperScope)
            runBlocking { store.data.first() }
        }
    }

    @Test
    fun `a blocking edit returns while an edit launched on the same thread is in flight`() {
        val store = VoxDataStore.create { File(folder.root, "edits.preferences_pb") }

        assertReturnsOnLooper { looperScope ->
            // Runs inline up to the hand-over of the edit to the store, so the store holds it when
            // the next line blocks the thread the launch came from.
            looperScope.launch { store.edit { } }
            runBlocking { store.edit { } }
        }
    }
}
