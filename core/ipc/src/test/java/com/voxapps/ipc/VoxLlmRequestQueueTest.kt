package com.voxapps.ipc

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VoxLlmRequestQueueTest {

    private lateinit var dao: PendingLlmRequestDao
    private lateinit var sentRequests: MutableList<Triple<VoxLlmRequest, String, Long>>
    private lateinit var queue: VoxLlmRequestQueue

    @Before
    fun setup() {
        dao = mockk(relaxed = true)
        sentRequests = mutableListOf()
        queue = VoxLlmRequestQueue(dao) { _, request, targetPackage ->
            sentRequests.add(Triple(request, targetPackage, System.currentTimeMillis()))
        }
    }

    /**
     * The satellite's own copy of what it asked about.
     *
     * This is what makes an answer checkable against its question on the path where the satellite
     * composed the request: the reply carries only the answer, and this row is the other half. It has
     * to be readable while the row still exists, which is why the receivers read it before
     * markFulfilled.
     */
    @Test
    fun `originalInput returns the text the request was built from`() = runTest {
        val request = VoxLlmRequest(
            sourcePackage = "com.voxapps.expenses",
            task = "EXPENSE_PARSE",
            promptText = "a long prompt with the words baked in",
            data = listOf("three loaves at ten each")
        )
        coEvery { dao.getByRequestId("req-1") } returns PendingLlmRequestEntity(
            requestId = "req-1",
            payloadJson = request.toJson(),
            targetPackage = "com.voxapps.commander",
            createdAt = 0L,
            attemptCount = 1,
            lastAttemptAt = 0L
        )

        assertEquals("three loaves at ten each", queue.originalInput("req-1"))
    }

    @Test
    fun `originalInput is null when nothing was queued here`() = runTest {
        coEvery { dao.getByRequestId(any()) } returns null

        assertNull("an untracked id is not an error", queue.originalInput("req-unknown"))
        assertNull("neither is no id at all", queue.originalInput(null))
    }

    /** A request carrying no data has no input to recover — blank is the same as absent. */
    @Test
    fun `originalInput is null when the request carried no data`() = runTest {
        val request = VoxLlmRequest(
            sourcePackage = "com.voxapps.expenses",
            task = "EXPENSE_PARSE",
            promptText = "prompt"
        )
        coEvery { dao.getByRequestId("req-2") } returns PendingLlmRequestEntity(
            requestId = "req-2",
            payloadJson = request.toJson(),
            targetPackage = "com.voxapps.commander",
            createdAt = 0L,
            attemptCount = 1,
            lastAttemptAt = 0L
        )

        assertNull(queue.originalInput("req-2"))
    }

    @Test
    fun `enqueueAndSend persists a row before dispatching`() = runTest {
        queue.enqueueAndSend(
            context = mockk(relaxed = true),
            sourcePackage = "com.voxapps.expenses",
            task = "NOTIFICATION_EXPENSE_PARSE",
            promptText = "prompt",
            targetPackage = "com.voxapps.commander"
        )

        coVerify(exactly = 1) {
            dao.insert(
                match { it.attemptCount == 1 && it.targetPackage == "com.voxapps.commander" }
            )
        }
        assertEquals(1, sentRequests.size)
    }

    @Test
    fun `enqueueAndSend appends a UUID requestId to the task and returns it`() = runTest {
        val requestId = queue.enqueueAndSend(
            context = mockk(relaxed = true),
            sourcePackage = "com.voxapps.expenses",
            task = "NOTIFICATION_EXPENSE_PARSE:encodedKey:encodedBank",
            promptText = "prompt",
            targetPackage = "com.voxapps.commander"
        )

        val sentTask = sentRequests.single().first.task
        assertEquals("NOTIFICATION_EXPENSE_PARSE:encodedKey:encodedBank:$requestId", sentTask)

        val (originalTask, extractedId) = VoxLlmRequestQueue.splitRequestId(sentTask)
        assertEquals("NOTIFICATION_EXPENSE_PARSE:encodedKey:encodedBank", originalTask)
        assertEquals(requestId, extractedId)
    }

    @Test
    fun `re-enqueueing a task with a live pending row re-sends that row instead of inserting a second`() = runTest {
        val storedId = "11111111-2222-3333-4444-555555555555"
        val stored = VoxLlmRequest(
            sourcePackage = "com.voxapps.expenses",
            task = "NOTIFICATION_EXPENSE_PARSE:encodedKey:$storedId",
            promptText = "prompt"
        )
        coEvery { dao.getAll() } returns listOf(
            PendingLlmRequestEntity(
                requestId = storedId,
                payloadJson = stored.toJson(),
                targetPackage = "com.voxapps.commander",
                createdAt = 1L,
                attemptCount = 3,
                lastAttemptAt = 1L
            )
        )

        val returnedId = queue.enqueueAndSend(
            context = mockk(relaxed = true),
            sourcePackage = "com.voxapps.expenses",
            task = "NOTIFICATION_EXPENSE_PARSE:encodedKey",
            promptText = "a freshly rebuilt prompt",
            targetPackage = "com.voxapps.commander"
        )

        assertEquals(storedId, returnedId)
        coVerify(exactly = 0) { dao.insert(any()) }
        coVerify(exactly = 1) { dao.incrementAttempt(storedId, any()) }
        // The stored payload is what goes out — its task tag matches the row a reply will fulfil.
        assertEquals(stored.task, sentRequests.single().first.task)
    }

    /** A task without a key of its own is the same for each spoken note. */
    @Test
    fun `the same task about something else is a request of its own`() = runTest {
        val storedId = "11111111-2222-3333-4444-555555555555"
        fun stored(data: List<String>) = PendingLlmRequestEntity(
            requestId = storedId,
            payloadJson = VoxLlmRequest(
                sourcePackage = "com.voxapps.notes",
                task = "NOTE_PARSE:$storedId",
                promptText = "prompt",
                data = data
            ).toJson(),
            targetPackage = "com.voxapps.commander",
            createdAt = 1L,
            attemptCount = 1,
            lastAttemptAt = 1L
        )
        coEvery { dao.getAll() } returns listOf(stored(listOf("first")))

        suspend fun speak(words: String) = queue.enqueueAndSend(
            context = mockk(relaxed = true),
            sourcePackage = "com.voxapps.notes",
            task = "NOTE_PARSE",
            promptText = "prompt",
            targetPackage = "com.voxapps.commander",
            data = listOf(words)
        )

        assertNotEquals(storedId, speak("second"))
        coVerify(exactly = 1) { dao.insert(any()) }
        assertEquals(listOf("second"), sentRequests.single().first.data)

        assertEquals("the same words are the same request", storedId, speak("first"))
        coVerify(exactly = 1) { dao.insert(any()) }
    }

    /** The list has changed since, and the later search sees all that the earlier one would. */
    @Test
    fun `a job over a whole list takes the place of its earlier ones`() = runTest {
        fun row(id: String, task: String, data: List<String>) = PendingLlmRequestEntity(
            requestId = id,
            payloadJson = VoxLlmRequest("com.voxapps.notes", "$task:$id", "prompt", data).toJson(),
            targetPackage = "com.voxapps.commander",
            createdAt = 1L,
            attemptCount = 50,
            lastAttemptAt = 1L
        )
        val first = "11111111-2222-3333-4444-555555555551"
        val second = "11111111-2222-3333-4444-555555555552"
        val spoken = "11111111-2222-3333-4444-555555555553"
        coEvery { dao.getAll() } returns listOf(
            row(first, "NOTE_DEDUPLICATION", listOf("1", "2")),
            row(second, "NOTE_DEDUPLICATION", listOf("1", "2", "3")),
            row(spoken, "NOTE_PARSE", listOf("words"))
        )
        suspend fun search(vararg ids: String) = queue.enqueueAndSend(
            context = mockk(relaxed = true),
            sourcePackage = "com.voxapps.notes",
            task = "NOTE_DEDUPLICATION",
            promptText = "prompt",
            targetPackage = "com.voxapps.commander",
            data = ids.toList(),
            kind = VoxRequestKind.WHOLE_LIST
        )

        search("1", "2", "3", "4")
        coVerify(exactly = 1) { dao.insert(any()) }
        coVerify(exactly = 1) { dao.deleteByRequestId(first) }
        coVerify(exactly = 1) { dao.deleteByRequestId(second) }

        assertEquals("the same list is the same job", second, search("1", "2", "3"))
        coVerify(exactly = 1) { dao.insert(any()) }
        coVerify(exactly = 2) { dao.deleteByRequestId(first) }
        coVerify(exactly = 1) { dao.deleteByRequestId(second) }
        coVerify(exactly = 0) { dao.deleteByRequestId(spoken) }
    }

    @Test
    fun `a different task from the same source is not treated as a duplicate`() = runTest {
        val stored = VoxLlmRequest(
            sourcePackage = "com.voxapps.expenses",
            task = "NOTIFICATION_EXPENSE_PARSE:otherKey:11111111-2222-3333-4444-555555555555",
            promptText = "prompt"
        )
        coEvery { dao.getAll() } returns listOf(
            PendingLlmRequestEntity(
                requestId = "11111111-2222-3333-4444-555555555555",
                payloadJson = stored.toJson(),
                targetPackage = "com.voxapps.commander",
                createdAt = 1L,
                attemptCount = 1,
                lastAttemptAt = 1L
            )
        )

        queue.enqueueAndSend(
            context = mockk(relaxed = true),
            sourcePackage = "com.voxapps.expenses",
            task = "NOTIFICATION_EXPENSE_PARSE:thisKey",
            promptText = "prompt",
            targetPackage = "com.voxapps.commander"
        )

        coVerify(exactly = 1) { dao.insert(any()) }
    }

    @Test
    fun `splitRequestId leaves a task with no requestId segment untouched`() {
        val (task, requestId) = VoxLlmRequestQueue.splitRequestId("CATEGORY_DEDUPLICATION")
        assertEquals("CATEGORY_DEDUPLICATION", task)
        assertNull(requestId)
    }

    @Test
    fun `splitRequestId does not mistake a non-UUID trailing segment for a requestId`() {
        val (task, requestId) = VoxLlmRequestQueue.splitRequestId("NOTIFICATION_EXPENSE_PARSE:encodedKey:encodedBank")
        assertEquals("NOTIFICATION_EXPENSE_PARSE:encodedKey:encodedBank", task)
        assertNull(requestId)
    }

    @Test
    fun `markFulfilled deletes the row for that requestId`() = runTest {
        queue.markFulfilled("some-request-id")
        coVerify(exactly = 1) { dao.deleteByRequestId("some-request-id") }
    }

    @Test
    fun `retryStale re-dispatches every stale row and increments its attempt count`() = runTest {
        val request = VoxLlmRequest(
            sourcePackage = "com.voxapps.expenses",
            task = "NOTIFICATION_EXPENSE_PARSE:abc",
            promptText = "prompt"
        )
        val entry = PendingLlmRequestEntity(
            requestId = "req-1",
            payloadJson = request.toJson(),
            targetPackage = "com.voxapps.commander",
            createdAt = 1000L,
            attemptCount = 1,
            lastAttemptAt = 1000L
        )
        coEvery { dao.getStale(any(), any()) } returns listOf(entry)

        queue.retryStale(context = mockk(relaxed = true), staleAfterMillis = 5 * 60_000L, maxAttempts = 50)

        coVerify(exactly = 1) { dao.incrementAttempt("req-1", any()) }
        assertEquals(1, sentRequests.size)
        assertEquals("NOTIFICATION_EXPENSE_PARSE:abc", sentRequests.single().first.task)
    }

    /** An attempt that nobody can answer would use up the budget of the row. */
    @Test
    fun `retryStale spends no attempt where nothing could answer`() = runTest {
        val entry = PendingLlmRequestEntity(
            requestId = "req-1",
            payloadJson = VoxLlmRequest("com.voxapps.notes", "NOTE_PARSE:abc", "prompt").toJson(),
            targetPackage = "com.voxapps.commander",
            createdAt = 1000L,
            attemptCount = 1,
            lastAttemptAt = 1000L
        )
        coEvery { dao.getStale(any(), any()) } returns listOf(entry)

        queue.retryStale(context = mockk(relaxed = true), canBeAnswered = { false })

        assertTrue(sentRequests.isEmpty())
        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
    }

    @Test
    fun `an empty queue asks nobody`() = runTest {
        coEvery { dao.getStale(any(), any()) } returns emptyList()

        queue.retryStale(context = mockk(relaxed = true), canBeAnswered = { error("asked") })
    }

    @Test
    fun `retryStale skips a row whose payload no longer parses`() = runTest {
        val entry = PendingLlmRequestEntity(
            requestId = "req-broken",
            payloadJson = "not valid json",
            targetPackage = "com.voxapps.commander",
            createdAt = 1000L,
            attemptCount = 1,
            lastAttemptAt = 1000L
        )
        coEvery { dao.getStale(any(), any()) } returns listOf(entry)

        queue.retryStale(context = mockk(relaxed = true), staleAfterMillis = 5 * 60_000L, maxAttempts = 50)

        assertTrue(sentRequests.isEmpty())
        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
    }

    @Test
    fun `enqueueAndSend generates a well-formed non-blank requestId`() = runTest {
        val requestId = queue.enqueueAndSend(
            context = mockk(relaxed = true),
            sourcePackage = "com.voxapps.expenses",
            task = "EXPENSE_SCAN_CLEANUP",
            promptText = "prompt",
            targetPackage = "com.voxapps.commander"
        )
        assertNotNull(requestId)
        assertTrue(requestId.isNotBlank())
    }
}
