package com.piratecash.monero

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import java.net.InetSocketAddress

/** Just enough of monerod's JSON-RPC for wallet2 to see a synced mainnet daemon at [height] that denies [hiddenForks]. */
internal class FakeDaemon(height: Long, private val hiddenForks: Set<Int> = emptySet()) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/json_rpc") { exchange ->
            val request = exchange.requestBody.readBytes().decodeToString()
            val result = when {
                "\"get_version\"" in request ->
                    """{"version":$RPC_VERSION,"release":true,"current_height":$height,"target_height":0,""" +
                        """"hard_forks":[${MAINNET_FORKS.joinToString { (version, from) -> """{"hf_version":$version,"height":$from}""" }}],""" +
                        """"status":"OK","untrusted":false}"""
                "\"hard_fork_info\"" in request ->
                    """{"earliest_height":${forkHeight(JSONObject(request))},"status":"OK","untrusted":false}"""
                "\"get_fee_estimate\"" in request ->
                    """{"fee":$FEE_PER_BYTE,"fees":[$FEE_PER_BYTE],"quantization_mask":1,"status":"OK","untrusted":false}"""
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

    private fun forkHeight(request: JSONObject): Int {
        val version = request.getJSONObject("params").getInt("version")
        return if (version in hiddenForks) UNREACHABLE_HEIGHT else MAINNET_FORKS.first { it.first == version }.second
    }

    private companion object {
        const val FEE_PER_BYTE = 1000
        const val UNREACHABLE_HEIGHT = 2_000_000_000
        const val RPC_VERSION = (3 shl 16) or 14
        val MAINNET_FORKS = listOf(
            1 to 1, 2 to 1009827, 3 to 1141317, 4 to 1220516, 5 to 1288616, 6 to 1400000, 7 to 1546000,
            8 to 1685555, 9 to 1686275, 10 to 1788000, 11 to 1788720, 12 to 1978433, 13 to 2210000,
            14 to 2210720, 15 to 2688888, 16 to 2689608,
        )
    }
}
