package com.piratecash.monero

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress

/** Just enough of monerod's JSON-RPC for wallet2 to see a synced mainnet daemon at [height]. */
internal class FakeDaemon(height: Long) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/json_rpc") { exchange ->
            val request = exchange.requestBody.readBytes().decodeToString()
            val result = when {
                "\"get_version\"" in request ->
                    """{"version":$RPC_VERSION,"release":true,"current_height":$height,"target_height":0,""" +
                        """"hard_forks":[${MAINNET_FORKS.joinToString { (version, from) -> """{"hf_version":$version,"height":$from}""" }}],""" +
                        """"status":"OK","untrusted":false}"""
                else -> """{"height":$height,"target_height":0,"status":"OK","untrusted":false}"""
            }
            val body = """{"jsonrpc":"2.0","id":"0","result":$result}""".encodeToByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }

    val address: String get() = "127.0.0.1:${server.address.port}"

    override fun close() = server.stop(0)

    private companion object {
        const val RPC_VERSION = (3 shl 16) or 14
        val MAINNET_FORKS = listOf(
            1 to 1, 2 to 1009827, 3 to 1141317, 4 to 1220516, 5 to 1288616, 6 to 1400000, 7 to 1546000,
            8 to 1685555, 9 to 1686275, 10 to 1788000, 11 to 1788720, 12 to 1978433, 13 to 2210000,
            14 to 2210720, 15 to 2688888, 16 to 2689608,
        )
    }
}
