package com.bydmate.app.bench

import android.util.Log
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.data.repository.SettingsRepository
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

/**
 * Debug-only scripted language model: a loopback HTTP server that the app's custom connection
 * points to, so turns run through the production client without a key or a paid request.
 *
 * It answers with the replies queued by the `llm-reply` command, one per request, and with
 * [DEFAULT_TEXT] when none is queued. Each request is logged with its last user message and the
 * number of messages, and names the `llm-watch` words that occur anywhere in it, so a scenario
 * can prove that a waiting chat never reaches the model (Q-13). The lab's phone content is made
 * up, so logging it is safe; the class exists in debug builds only.
 */
internal object BenchLlm {
    /** One scripted answer: [text], or a call of [tool] with [args], after [delayMs]. */
    class Reply(val text: String?, val tool: String?, val args: String, val delayMs: Long)

    private const val TAG = BenchControlReceiver.TAG
    private const val DEFAULT_TEXT = "Okay."
    private const val MODEL = "bench-model"
    private const val MAX_LOGGED_CHARS = 1_500
    private const val HTTP_OK = 200
    private const val BACKLOG = 8

    /** In [Reply.args]: replaced by the ref of the newest proposal in the request. */
    private const val PROPOSAL_PLACEHOLDER = "@proposal"
    private val PROPOSAL_REF = Regex("""\\?"proposal\\?"\s*:\s*\\?"([a-z]\d+)""")

    private val replies = ConcurrentLinkedQueue<Reply>()
    private val requests = AtomicInteger()

    @Volatile
    private var watched: List<String> = emptyList()
    private var server: ServerSocket? = null

    fun queue(reply: Reply) {
        replies.add(reply)
        Log.i(TAG, "BENCH llm queued=${replies.size}")
    }

    fun clear() {
        replies.clear()
        watched = emptyList()
    }

    fun watch(words: List<String>) {
        watched = words
        Log.i(TAG, "BENCH llm watch=${words.size}")
    }

    /** Starts the server and makes it the assistant's primary connection. */
    suspend fun enable(settings: SettingsRepository) {
        val port = start()
        settings.setString(SettingsRepository.KEY_CUSTOM_NAME, "Bench")
        settings.setString(SettingsRepository.KEY_CUSTOM_BASE_URL, "http://127.0.0.1:$port/v1")
        settings.setString(SettingsRepository.KEY_CUSTOM_API_KEY, "bench-no-key")
        settings.setString(SettingsRepository.KEY_CUSTOM_MODEL, MODEL)
        settings.setString(SettingsRepository.KEY_AGENT_PRIMARY_CONN, LlmConnectionResolver.ID_CUSTOM)
        settings.setAgentEnabled(true)
        Log.i(TAG, "BENCH llm enabled port=$port")
    }

    @Synchronized
    private fun start(): Int {
        server?.let { return it.localPort }
        val socket = ServerSocket(0, BACKLOG, InetAddress.getByName("127.0.0.1"))
        server = socket
        thread(name = "bench-llm", isDaemon = true) {
            while (true) {
                val client = socket.accept()
                thread(name = "bench-llm-request", isDaemon = true) {
                    runCatching { client.use(::serve) }
                        .onFailure { Log.i(TAG, "BENCH llm connection_ended ${it.javaClass.simpleName}") }
                }
            }
        }
        return socket.localPort
    }

    private fun serve(client: Socket) {
        val input = BufferedInputStream(client.getInputStream())
        val requestLine = readLine(input) ?: return
        var length = 0
        while (true) {
            val header = readLine(input)
            if (header.isNullOrEmpty()) break
            if (header.startsWith("content-length:", ignoreCase = true)) {
                length = header.substringAfter(':').trim().toInt()
            }
        }
        // The app also opens the connection ahead of a turn, without a body.
        val answer = if (length == 0) "{}" else answerTo(String(readBody(input, length), Charsets.UTF_8))
        val bytes = answer.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $HTTP_OK OK\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        client.getOutputStream().apply {
            write(head.toByteArray(Charsets.US_ASCII))
            if (!requestLine.startsWith("HEAD")) write(bytes)
            flush()
        }
    }

    private fun answerTo(body: String): String {
        val id = requests.incrementAndGet()
        val messages = JSONObject(body).optJSONArray("messages") ?: JSONArray()
        val seen = watched.filter { body.contains(it) }
        Log.i(TAG, "BENCH llm_request id=$id messages=${messages.length()} seen=[${seen.joinToString("|")}] last=${last(messages)}")
        val reply = replies.poll() ?: Reply(DEFAULT_TEXT, tool = null, args = "", delayMs = 0L)
        if (reply.delayMs > 0) Thread.sleep(reply.delayMs)
        Log.i(TAG, "BENCH llm_reply id=$id ${reply.tool?.let { "tool=$it" } ?: "text=${reply.text}"}")
        return completion(id, reply, body)
    }

    private fun last(messages: JSONArray): String {
        val message = messages.optJSONObject(messages.length() - 1) ?: return ""
        val text = "${message.optString("role")}: ${message.opt("content")}"
        return text.replace('\n', ' ').take(MAX_LOGGED_CHARS)
    }

    private fun completion(id: Int, reply: Reply, body: String): String {
        val message = JSONObject().put("role", "assistant")
        if (reply.tool == null) {
            message.put("content", reply.text)
        } else {
            val proposal = PROPOSAL_REF.findAll(body).lastOrNull()?.groupValues?.get(1).orEmpty()
            val function = JSONObject()
                .put("name", reply.tool)
                .put("arguments", reply.args.replace(PROPOSAL_PLACEHOLDER, proposal))
            val call = JSONObject().put("id", "call_$id").put("type", "function").put("function", function)
            message.put("content", "").put("tool_calls", JSONArray().put(call))
        }
        val finish = if (reply.tool == null) "stop" else "tool_calls"
        val choice = JSONObject().put("index", 0).put("message", message).put("finish_reason", finish)
        return JSONObject().put("id", "bench-$id").put("model", MODEL).put("choices", JSONArray().put(choice)).toString()
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val next = input.read()
            if (next < 0) return line.toString().takeIf { it.isNotEmpty() }
            if (next == '\n'.code) return line.toString().trimEnd('\r')
            line.append(next.toChar())
        }
    }

    private fun readBody(input: InputStream, length: Int): ByteArray {
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val count = input.read(body, read, length - read)
            if (count < 0) break
            read += count
        }
        return body
    }
}
