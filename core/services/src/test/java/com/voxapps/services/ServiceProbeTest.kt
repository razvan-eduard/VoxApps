package com.voxapps.services

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

/** The deadline of a connection test, and what its answer says about the phone and the service. */
class ServiceProbeTest {

    private fun millis(block: () -> Unit): Long {
        val started = System.nanoTime()
        block()
        return (System.nanoTime() - started) / 1_000_000
    }

    @Test
    fun `a test that blocks its thread ends at the deadline`() {
        val elapsed = millis {
            runBlocking {
                assertFalse(ServiceProbe.run("x", timeoutSeconds = 1) { Thread.sleep(3_000); true })
            }
        }
        assertTrue("took $elapsed ms", elapsed < 2_000)
    }

    @Test
    fun `an answer that comes in slow pieces ends at the deadline`() {
        ServerSocket(0).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { client ->
                        "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".forEach {
                            client.getOutputStream().apply { write(it.code); flush() }
                            Thread.sleep(100)
                        }
                    }
                }
            }
            val spec = ProbeSpec(id = "slow", url = "http://127.0.0.1:${server.localPort}/")
            val elapsed = millis { runBlocking { assertFalse(ServiceProbe.detailed(spec, 1).ok) } }
            assertTrue("took $elapsed ms", elapsed < 2_000)
        }
    }

    /** The phone reached the host, which has nothing on that port: nothing to try again. */
    @Test
    fun `a refused connection is the service's failure and not the phone's`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        val spec = ProbeSpec(id = "down", url = "http://127.0.0.1:$closedPort/")
        val elapsed = millis {
            val outcome = runBlocking { ServiceProbe.detailed(spec, 5) }
            assertFalse(outcome.ok)
            assertFalse(outcome.offline)
        }
        assertTrue("took $elapsed ms", elapsed < 1_500)
    }

    @Test
    fun `a connection that the server resets is the service's failure too`() {
        ServerSocket(0).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    while (true) server.accept().run {
                        getInputStream().read()
                        // Closing with no time to linger sends a reset in the place of an answer.
                        setSoLinger(true, 0)
                        close()
                    }
                }
            }
            val spec = ProbeSpec(id = "resets", url = "http://127.0.0.1:${server.localPort}/")
            assertFalse(runBlocking { ServiceProbe.detailed(spec, 5) }.offline)
        }
    }

    @Test
    fun `a host that does not resolve says that the phone is offline`() {
        val spec = ProbeSpec(id = "nowhere", url = "http://no-such-host.invalid/")
        assertTrue(runBlocking { ServiceProbe.detailed(spec, 5) }.offline)
    }
}
