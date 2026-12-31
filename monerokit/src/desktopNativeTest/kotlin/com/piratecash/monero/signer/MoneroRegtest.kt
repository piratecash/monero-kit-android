package com.piratecash.monero.signer

import com.m2049r.xmrwallet.data.Node
import com.m2049r.xmrwallet.model.WalletManager
import com.piratecash.monero.MoneroNative
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** A private `monerod --regtest --offline --fixed-difficulty 1 --rpc-ssl disabled`; only [mine] adds blocks. */
internal class MoneroRegtest private constructor(private val url: URI) {
    class Transaction(val blockHeight: Long?, val fee: Long, val inputs: Int)

    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

    val address = InetSocketAddress(url.host, url.port)
    val height: Long get() = post("/get_height").getLong("height")

    init {
        println("Monero native ${WalletManager.moneroVersion()}, sha256 ${nativeSha256()}")
        // A ring takes 15 matured outputs of other people, and a wallet cannot sync a chain of the genesis block alone.
        if (height < FIRST_BLOCKS) mine(FIRST_BLOCKS)
    }

    fun connectKit(node: InetSocketAddress = address) {
        // Regtest blocks are v16 from height 1, which wallet2 otherwise rejects.
        WalletManager.getInstance().allowMismatchedDaemonVersion(true)
        WalletManager.getInstance().setDaemon(Node.fromString("${node.hostString}:${node.port}"))
    }

    /** Mines [blocks] paying to [to] and returns the sum of their rewards. */
    fun mine(blocks: Int, to: String = BURN_ADDRESS): Long {
        val first = height
        rpc("generateblocks", JSONObject().put("amount_of_blocks", blocks).put("wallet_address", to))
        val headers = rpc(
            "get_block_headers_range",
            JSONObject().put("start_height", first).put("end_height", first + blocks - 1),
        ).getJSONArray("headers")
        return (0 until headers.length()).sumOf { headers.getJSONObject(it).getLong("reward") }
    }

    fun transaction(id: String): Transaction {
        val request = JSONObject().put("txs_hashes", JSONArray().put(id)).put("decode_as_json", true)
        val entry = post("/get_transactions", request).getJSONArray("txs").getJSONObject(0)
        val body = JSONObject(entry.getString("as_json"))
        return Transaction(
            blockHeight = if (entry.getBoolean("in_pool")) null else entry.getLong("block_height"),
            fee = body.getJSONObject("rct_signatures").getLong("txnFee"),
            inputs = body.getJSONArray("vin").length(),
        )
    }

    private fun rpc(method: String, params: JSONObject): JSONObject {
        val reply = post("/json_rpc", JSONObject().put("jsonrpc", "2.0").put("id", "0").put("method", method).put("params", params))
        return requireNotNull(reply.optJSONObject("result")) { "$method failed: $reply" }
    }

    private fun post(path: String, body: JSONObject = JSONObject()): JSONObject {
        val request = HttpRequest.newBuilder(url.resolve(path)).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build()
        return JSONObject(http.send(request, HttpResponse.BodyHandlers.ofString()).body())
    }

    private fun nativeSha256(): String {
        val library = System.mapLibraryName("monerujo")
        val bytes = System.getProperty(MoneroNative.NATIVE_DIR_PROPERTY)?.let { File(it, library).readBytes() }
            ?: MoneroNative::class.java.getResource("/native/${hostTarget()}/$library")?.readBytes()
        return MessageDigest.getInstance("SHA-256").digest(requireNotNull(bytes)).joinToString("") { "%02x".format(it) }
    }

    private fun hostTarget() = with(System.getProperty("os.name")) {
        if (startsWith("Mac")) "macos-arm64" else if (startsWith("Windows")) "windows-x64" else "linux-x64"
    }

    companion object {
        /** Null unless `MONERO_REGTEST_URL` names the node. */
        val instance: MoneroRegtest? by lazy { System.getenv("MONERO_REGTEST_URL")?.let { MoneroRegtest(URI(it)) } }

        private const val FIRST_BLOCKS = 100

        // Generated for this fixture, its keys were never kept.
        private const val BURN_ADDRESS =
            "43Mdu3DMh2nCq7RSNkYnyrQzCfNXFHFC751S8pywC6Ko5q3yxBVyP8xRh6u62c26chjPpzLkiiWSwDvovyk3UmNtCSwJNrq"
    }
}

/** An HTTP relay in front of [target] that passes every reply through [rewrite], given the path of its request. */
internal class RewritingRelay(
    private val target: InetSocketAddress,
    private val rewrite: (path: String, reply: ByteArray) -> ByteArray,
) : AutoCloseable {
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val request = HttpRequest.newBuilder(URI("http://${target.hostString}:${target.port}$path"))
                .POST(HttpRequest.BodyPublishers.ofByteArray(exchange.requestBody.readBytes()))
                .build()
            val reply = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
            val body = rewrite(path, reply.body())
            exchange.sendResponseHeaders(reply.statusCode(), body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }

    val address: InetSocketAddress get() = server.address

    override fun close() = server.stop(0)
}

/** A TCP relay in front of [target] that can go silent with its connections open or drop one of them. */
internal class FaultyRelay(private val target: InetSocketAddress) : AutoCloseable {
    private val server = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()

    @Volatile
    private var failAfter: String? = null

    @Volatile
    private var passFirst = 0

    @Volatile
    private var drops = false

    @Volatile
    var isSilent = false
        private set

    @Volatile
    var hasDropped = false
        private set

    val address = InetSocketAddress(server.inetAddress.hostAddress, server.localPort)

    init {
        thread(isDaemon = true) {
            untilClosed {
                while (true) {
                    val client = server.accept()
                    val node = Socket(target.address, target.port)
                    sockets += listOf(client, node)
                    thread(isDaemon = true) { pump(client, node, fromClient = true) }
                    thread(isDaemon = true) { pump(node, client, fromClient = false) }
                }
            }
        }
    }

    /** The node answers nothing at all from the request containing [request] that follows [passFirst] such ones. */
    fun goSilentOn(request: String, passFirst: Int) {
        this.passFirst = passFirst
        drops = false
        failAfter = request
    }

    /** Closes the connection of the request containing [request] that follows [passFirst] such ones, once. */
    fun dropOnceOn(request: String, passFirst: Int) {
        this.passFirst = passFirst
        drops = true
        failAfter = request
    }

    fun restore() {
        failAfter = null
        isSilent = false
        sockets.forEach(Socket::close)
        sockets.clear()
    }

    override fun close() {
        server.close()
        restore()
    }

    private fun pump(from: Socket, to: Socket, fromClient: Boolean) = untilClosed {
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = from.getInputStream().read(buffer)
            if (read < 0) break
            if (fromClient && isFailing(buffer.decodeToString(0, read))) {
                if (drops) return@untilClosed drop(from, to)
                isSilent = true
            }
            if (!isSilent) to.getOutputStream().write(buffer, 0, read)
        }
        to.close()
    }

    private fun drop(client: Socket, node: Socket) {
        failAfter = null
        hasDropped = true
        client.close()
        node.close()
    }

    private fun isFailing(request: String) = failAfter?.let { it in request } == true && passFirst-- <= 0

    private fun untilClosed(block: () -> Unit) = try {
        block()
    } catch (_: SocketException) {
        // The other side or close() ended the connection.
    }

    private companion object {
        const val BACKLOG = 50
        const val BUFFER_SIZE = 64 * 1024
    }
}
