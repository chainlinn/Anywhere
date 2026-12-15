package dev.anywhere.core.protocol

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.concurrent.thread

class ProtocolTest {

    @Test
    fun frameReaderPreservesPipelinedFramesAfterHelloLine() {
        val hello = "{\"jsonrpc\":\"2.0\",\"id\":0,\"result\":{\"framed\":true}}\n".toByteArray(StandardCharsets.UTF_8)
        val f1 = FrameEncoder.encodeData(0, "{\"id\":1,\"result\":{}}".toByteArray(StandardCharsets.UTF_8))
        val f2 = FrameEncoder.encodeData(2, "hello vt".toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArrayOutputStream().apply {
            write(hello)
            write(f1)
            write(f2)
        }.toByteArray()

        val reader = FrameReader(ByteArrayInputStream(combined))
        val line = reader.readHelloLine()
        assertTrue(line.contains("\"framed\":true"))

        val read1 = reader.readFrame()!!
        assertEquals(0, read1.channel)
        assertEquals(FrameKind.DATA, read1.kind)
        assertEquals("{\"id\":1,\"result\":{}}", String(read1.payload, StandardCharsets.UTF_8))

        val read2 = reader.readFrame()!!
        assertEquals(2, read2.channel)
        assertEquals("hello vt", String(read2.payload, StandardCharsets.UTF_8))
    }

    @Test(expected = IOException::class)
    fun frameReaderRejectsOversizedCorruptFrame() {
        val corrupt = byteArrayOf(
            0, 0, 0, 0,
            FrameKind.DATA,
            0x01, 0x00, 0x00, 0x02, // 33_554_433 > 16 MiB
        )
        FrameReader(ByteArrayInputStream(corrupt)).readFrame()
    }

    @Test
    fun eventReducerReassemblesSplitLinesAndAppliesTransitions() {
        val initial = listOf(
            TerminalRecord(
                address = "company/t7",
                name = "builder",
                state = "live",
                status = AgentStatus(state = "working", app = "claude"),
                turn = 2,
                reported = true,
                labels = mapOf("herdr.seen" to "2"),
            ),
        )
        val reducer = EventReducer(initialSeq = 10L, initialTerminals = initial, clockMs = { 5000L })

        val ev1 = "{\"jsonrpc\":\"2.0\",\"method\":\"event\",\"params\":{\"seq\":11,\"type\":\"status\",\"terminal\":\"company/t7\",\"data\":{\"status\":{\"state\":\"done\",\"app\":\"claude\",\"msg\":\"Build passed\"},\"records\":{},\"reported\":true}}}\n"
        val ev2 = "{\"jsonrpc\":\"2.0\",\"method\":\"event\",\"params\":{\"seq\":12,\"type\":\"turn\",\"terminal\":\"company/t7\",\"data\":{\"turn\":3,\"state\":\"done\"}}}\n"
        val full = (ev1 + ev2).toByteArray(StandardCharsets.UTF_8)

        // Split mid-UTF-8/mid-JSON-line intentionally
        val stepA = reducer.pushBytes(full.copyOfRange(0, 47))
        assertEquals(false, stepA.terminalsChanged)

        val stepB = reducer.pushBytes(full.copyOfRange(47, full.size))
        assertTrue(stepB.terminalsChanged)
        assertEquals(12L, reducer.lastSeq)

        val rec = reducer.get("company/t7")!!
        assertEquals("done", rec.status?.state)
        assertEquals("Build passed", rec.status?.msg)
        assertEquals(3L, rec.turn)
        assertEquals(EffectiveAttention.DONE, rec.effectiveAttention())

        // Once seen matches turn=3, effective attention drops cleanly to IDLE
        val seenRec = rec.copy(labels = mapOf("herdr.seen" to "3"))
        assertEquals(EffectiveAttention.IDLE, seenRec.effectiveAttention())
    }

    @Test
    fun coreClientHandlesHandshakeEarlyFramesAndConcurrentRpc() = runBlocking {
        val c2sIn = PipedInputStream(65536)
        val c2sOut = PipedOutputStream(c2sIn)
        val s2cIn = PipedInputStream(65536)
        val s2cOut = PipedOutputStream(s2cIn)

        val transport = object : ByteTransport {
            override val input: InputStream = s2cIn
            override val output: OutputStream = c2sOut
            override val isOpen: Boolean = true
            override fun close() {
                runCatching { c2sOut.close() }
                runCatching { s2cIn.close() }
            }
        }

        // Fake herdr-core server thread (keep alive until client closes so PipedInputStream won't throw Write end dead)
        val doneLatch = java.util.concurrent.CountDownLatch(1)
        val server = thread(isDaemon = true) {
            val serverReader = FrameReader(c2sIn)
            val helloLine = serverReader.readHelloLine()
            assertTrue(helloLine.contains("\"hello\""))
            val helloReply = """{"jsonrpc":"2.0","id":0,"result":{"core":{"id":"abcd1234","name":"box"},"features":["framed","attach","events","status"],"framed":true,"generation":1,"methods":["hello","events.subscribe","terminal.list","terminal.get","terminal.attach","doc.get","server.status"],"version":"0.1.23"}}""" + "\n"
            s2cOut.write(helloReply.toByteArray(StandardCharsets.UTF_8))
            s2cOut.flush()

            // Wait for terminal.attach call on channel 0
            val req = serverReader.readFrame()!!
            assertEquals(0, req.channel)
            // Send an EARLY DATA frame on channel 2 BEFORE the RPC reply (remote federation case!)
            s2cOut.write(FrameEncoder.encodeData(2, "FIRST_PAINT".toByteArray(StandardCharsets.UTF_8)))
            val attachReply = """{"jsonrpc":"2.0","id":1,"result":{"channel":2,"terminal":{"address":"vps/t1","state":"live","cols":80,"rows":24,"labels":{},"argv":["sh"],"cwd":"/","created_ms":1,"screen":"exact"}}}"""
            s2cOut.write(FrameEncoder.encodeData(0, attachReply.toByteArray(StandardCharsets.UTF_8)))
            s2cOut.flush()
            doneLatch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        }

        val client = CoreClient.connect(transport)
        assertEquals("box", client.hello.coreName)
        val attached = client.attachTerminal("vps/t1", 80, 24)
        assertEquals(2, attached.channel)

        val firstEvent = attached.stream.receive() as StreamEvent.Data
        assertArrayEquals("FIRST_PAINT".toByteArray(StandardCharsets.UTF_8), firstEvent.bytes)

        doneLatch.countDown()
        client.close()
        server.join(2000)
    }

    @Test
    fun coreClientExecOnMachineEncodesBase64InputAndDecodesOutput() = runBlocking {
        val c2sIn = PipedInputStream(65536)
        val c2sOut = PipedOutputStream(c2sIn)
        val s2cIn = PipedInputStream(65536)
        val s2cOut = PipedOutputStream(s2cIn)

        val transport = object : ByteTransport {
            override val input: InputStream = s2cIn
            override val output: OutputStream = c2sOut
            override val isOpen: Boolean = true
            override fun close() {
                runCatching { c2sOut.close() }
                runCatching { s2cIn.close() }
            }
        }

        val doneLatch = java.util.concurrent.CountDownLatch(1)
        var capturedReq = ""
        val server = thread(isDaemon = true) {
            val serverReader = FrameReader(c2sIn)
            serverReader.readHelloLine()
            val helloReply = """{"jsonrpc":"2.0","id":0,"result":{"core":{"id":"abcd1234","name":"box"},"features":["framed","attach","events","status"],"framed":true,"generation":1,"methods":["hello","events.subscribe","terminal.list","terminal.get","terminal.attach","doc.get","server.status","machine.exec"],"version":"0.1.23"}}""" + "\n"
            s2cOut.write(helloReply.toByteArray(StandardCharsets.UTF_8))
            s2cOut.flush()

            val req = serverReader.readFrame()!!
            capturedReq = String(req.payload, StandardCharsets.UTF_8)
            val stdoutB64 = java.util.Base64.getEncoder().encodeToString("{\"summary\":\"构建成功\"}".toByteArray(StandardCharsets.UTF_8))
            val execReply = """{"jsonrpc":"2.0","id":1,"result":{"code":0,"signal":null,"ms":42,"stdout":"$stdoutB64","stderr":"","timed_out":false,"truncated":false}}"""
            s2cOut.write(FrameEncoder.encodeData(0, execReply.toByteArray(StandardCharsets.UTF_8)))
            s2cOut.flush()
            doneLatch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        }

        val client = CoreClient.connect(transport)
        val result = client.execOnMachine(
            argv = listOf("python3", "-c", "print(1)"),
            input = "{\"mode\":\"chat\"}".toByteArray(StandardCharsets.UTF_8),
            onMachine = "company",
            timeoutSec = 10.0,
        )
        assertTrue(result.isSuccess)
        assertEquals(42L, result.ms)
        assertEquals("{\"summary\":\"构建成功\"}", result.stdout)
        val expectedInputB64 = java.util.Base64.getEncoder().encodeToString("{\"mode\":\"chat\"}".toByteArray(StandardCharsets.UTF_8))
        assertTrue(capturedReq.contains("\"machine.exec\""))
        assertTrue(capturedReq.contains("\"on\":\"company\""))
        assertTrue(capturedReq.contains(expectedInputB64))

        doneLatch.countDown()
        client.close()
        server.join(2000)
    }

    @Test
    fun coreClientPutTerminalFileUsesChunkedUploadForLargeLocalPayload() = runBlocking {
        val c2sIn = PipedInputStream(512 * 1024)
        val c2sOut = PipedOutputStream(c2sIn)
        val s2cIn = PipedInputStream(65536)
        val s2cOut = PipedOutputStream(s2cIn)

        val transport = object : ByteTransport {
            override val input: InputStream = s2cIn
            override val output: OutputStream = c2sOut
            override val isOpen: Boolean = true
            override fun close() {
                runCatching { c2sOut.close() }
                runCatching { s2cIn.close() }
            }
        }

        val payload = ByteArray(CoreClient.PUT_CHUNK_BYTES + 20_000) { (it * 31 and 0xFF).toByte() }
        val reassembled = ByteArrayOutputStream(payload.size)
        val methodsSeen = ArrayList<String>()
        val doneLatch = java.util.concurrent.CountDownLatch(1)
        val json = Json { ignoreUnknownKeys = true }

        val server = thread(isDaemon = true) {
            val serverReader = FrameReader(c2sIn)
            serverReader.readHelloLine()
            val helloReply = """{"jsonrpc":"2.0","id":0,"result":{"core":{"id":"abcd1234","name":"box"},"features":["framed","attach","events","status"],"framed":true,"generation":1,"methods":["hello","events.subscribe","terminal.list","terminal.get","terminal.attach","doc.get","terminal.put","terminal.put_begin","terminal.put_chunk","terminal.put_finish","terminal.put_abort"],"version":"0.1.23"}}""" + "\n"
            s2cOut.write(helloReply.toByteArray(StandardCharsets.UTF_8))
            s2cOut.flush()

            var expectedOffset = 0
            while (true) {
                val frame = serverReader.readFrame() ?: break
                val req = json.parseToJsonElement(String(frame.payload, StandardCharsets.UTF_8)).jsonObject
                val id = req["id"]!!.jsonPrimitive.int
                val method = req["method"]!!.jsonPrimitive.content
                val params = req["params"]!!.jsonObject
                methodsSeen.add(method)
                val reply = when (method) {
                    "terminal.put_begin" -> {
                        val tr = params["transfer"]!!.jsonPrimitive.content
                        """{"jsonrpc":"2.0","id":$id,"result":{"transfer":"$tr"}}"""
                    }
                    "terminal.put_chunk" -> {
                        val off = params["offset"]!!.jsonPrimitive.int
                        assertEquals(expectedOffset, off)
                        val chunkBytes = Base64.getDecoder().decode(params["data"]!!.jsonPrimitive.content)
                        reassembled.write(chunkBytes)
                        expectedOffset += chunkBytes.size
                        """{"jsonrpc":"2.0","id":$id,"result":{"bytes":$expectedOffset}}"""
                    }
                    "terminal.put_finish" -> {
                        """{"jsonrpc":"2.0","id":$id,"result":{"path":"/tmp/hc/t7/shot.png","bytes":$expectedOffset}}"""
                    }
                    else -> """{"jsonrpc":"2.0","id":$id,"result":{}}"""
                }
                s2cOut.write(FrameEncoder.encodeData(0, reply.toByteArray(StandardCharsets.UTF_8)))
                s2cOut.flush()
                if (method == "terminal.put_finish") break
            }
            doneLatch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        }

        val client = CoreClient.connect(transport)
        val progressMarks = ArrayList<Float>()
        val result = client.putTerminalFile(
            address = "t7",
            fileName = "shot.png",
            bytes = payload,
            onProgress = { progressMarks.add(it) },
        )

        assertEquals("/tmp/hc/t7/shot.png", result.path)
        assertEquals(payload.size.toLong(), result.bytes)
        assertArrayEquals(payload, reassembled.toByteArray())
        assertEquals(
            listOf("terminal.put_begin", "terminal.put_chunk", "terminal.put_chunk", "terminal.put_finish"),
            methodsSeen,
        )
        assertEquals(1f, progressMarks.last(), 0.001f)

        doneLatch.countDown()
        client.close()
        server.join(2000)
    }

    @Test
    fun coreClientPutTerminalFileUsesSingleShotForFederatedRemoteTerminal() = runBlocking {
        val c2sIn = PipedInputStream(512 * 1024)
        val c2sOut = PipedOutputStream(c2sIn)
        val s2cIn = PipedInputStream(65536)
        val s2cOut = PipedOutputStream(s2cIn)

        val transport = object : ByteTransport {
            override val input: InputStream = s2cIn
            override val output: OutputStream = c2sOut
            override val isOpen: Boolean = true
            override fun close() {
                runCatching { c2sOut.close() }
                runCatching { s2cIn.close() }
            }
        }

        val payload = ByteArray(110 * 1024) { 0x5A }
        var seenMethod = ""
        var seenTerminal = ""
        val doneLatch = java.util.concurrent.CountDownLatch(1)
        val json = Json { ignoreUnknownKeys = true }

        val server = thread(isDaemon = true) {
            val serverReader = FrameReader(c2sIn)
            serverReader.readHelloLine()
            val helloReply = """{"jsonrpc":"2.0","id":0,"result":{"core":{"id":"abcd1234","name":"box"},"features":["framed","attach","events","status"],"framed":true,"generation":1,"methods":["hello","events.subscribe","terminal.list","terminal.get","terminal.attach","doc.get","terminal.put","terminal.put_begin","terminal.put_chunk","terminal.put_finish"],"version":"0.1.23"}}""" + "\n"
            s2cOut.write(helloReply.toByteArray(StandardCharsets.UTF_8))
            s2cOut.flush()

            val frame = serverReader.readFrame()!!
            val req = json.parseToJsonElement(String(frame.payload, StandardCharsets.UTF_8)).jsonObject
            val id = req["id"]!!.jsonPrimitive.int
            seenMethod = req["method"]!!.jsonPrimitive.content
            seenTerminal = req["params"]!!.jsonObject["terminal"]!!.jsonPrimitive.content
            val reply = """{"jsonrpc":"2.0","id":$id,"result":{"path":"/var/tmp/hc/t9/bug.jpg","bytes":${payload.size}}}"""
            s2cOut.write(FrameEncoder.encodeData(0, reply.toByteArray(StandardCharsets.UTF_8)))
            s2cOut.flush()
            doneLatch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        }

        val client = CoreClient.connect(transport)
        val result = client.putTerminalFile(address = "company/t9", fileName = "bug.jpg", bytes = payload)
        assertEquals("terminal.put", seenMethod)
        assertEquals("company/t9", seenTerminal)
        assertEquals("/var/tmp/hc/t9/bug.jpg", result.path)

        doneLatch.countDown()
        client.close()
        server.join(2000)
    }
}
