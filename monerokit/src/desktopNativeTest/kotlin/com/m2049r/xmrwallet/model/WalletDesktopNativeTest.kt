package com.m2049r.xmrwallet.model

import com.m2049r.xmrwallet.data.Node
import com.m2049r.xmrwallet.data.TxData
import com.piratecash.monero.FakeDaemon
import com.piratecash.monero.closedLocalPort
import com.piratecash.monero.signer.FaultyRelay
import com.piratecash.monero.signer.MoneroRegtest
import com.piratecash.monero.signer.RewritingRelay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class WalletDesktopNativeTest {
    @get:Rule
    val temp = TemporaryFolder()

    @get:Rule
    val timeout: Timeout = Timeout.seconds(300)

    private val walletManager = WalletManager.getInstance()

    @After
    fun tearDown() {
        walletManager.wallet?.close(false)
        walletManager.setDaemon(null)
        walletManager.allowMismatchedDaemonVersion(false)
    }

    @Test
    fun openWallet_storedAndClosed_reopensOnlyWithItsPassword() {
        val path = walletFile("lifecycle")
        val created = createWallet(path)
        val address = created.address
        assertTrue(created.store())
        assertTrue(created.close())

        val wrong = walletManager.openWallet(path.absolutePath, "wrong-password")
        assertFalse(wrong.status.isOk)
        assertTrue(wrong.close())

        val reopened = walletManager.openWallet(path.absolutePath, PASSWORD)
        assertTrue(reopened.status.toString(), reopened.status.isOk)
        assertEquals(address, reopened.address)
    }

    @Test
    fun recoveryWallet_seedOfCreatedWallet_restoresSameAddress() {
        val original = createWallet(walletFile("original"))
        val seed = original.getSeed("")
        val address = original.address
        assertTrue(original.close())
        assertEquals(25, seed.split(' ').size)

        val restored = walletManager.recoveryWallet(walletFile("restored"), PASSWORD, seed, "", 0)

        assertTrue(restored.status.toString(), restored.status.isOk)
        assertEquals(address, restored.address)
    }

    @Test
    fun close_storeDuringRefreshAgainstDeadDaemon_reopensEveryRound() {
        val path = walletFile("stress")
        val created = createWallet(path)
        val address = created.address
        assertTrue(created.close(true))
        walletManager.setDaemon(Node.fromString("127.0.0.1:${closedLocalPort()}"))

        repeat(STRESS_ROUNDS) { round ->
            val wallet = walletManager.openWallet(path.absolutePath, PASSWORD)
            assertTrue("round $round: ${wallet.status}", wallet.status.isOk)
            wallet.init(0)
            wallet.startRefresh()
            wallet.refreshAsync()
            // Shift where store and close land inside the refresh loop.
            Thread.sleep(round % 5 * 10L)
            assertTrue("round $round", wallet.store())
            assertTrue("round $round", wallet.close(true))
        }

        val reopened = walletManager.openWallet(path.absolutePath, PASSWORD)
        assertTrue(reopened.status.toString(), reopened.status.isOk)
        assertEquals(address, reopened.address)
    }

    @Test
    fun emptyWallet_statusCoinsAndHistory_reportNothing() {
        val wallet = createWallet(walletFile("empty"))

        assertEquals(Wallet.StatusEnum.Status_Ok, wallet.status.status)
        assertEquals(0L, wallet.balanceAll)
        assertTrue(wallet.getCoinsInfos(false).isEmpty())
        wallet.refreshHistory()
        assertEquals(0, wallet.history.count)
        assertTrue(wallet.history.all.isEmpty())
    }

    @Test
    fun init_walletStoredBeforeFirstBlock_keepsRestoreHeight() {
        assertEquals(LOWER_HEIGHT, restoreHeightAfterReopen(LOWER_HEIGHT, daemonHeight = HIGHER_HEIGHT))
    }

    @Test
    fun init_restoreHeightAboveDaemonTip_followsDaemonTip() {
        assertEquals(LOWER_HEIGHT, restoreHeightAfterReopen(HIGHER_HEIGHT, daemonHeight = LOWER_HEIGHT))
    }

    // Native reads -2 as a uint64 far above any tip, so the daemon's correction down to its tip is kept.
    @Test
    fun init_negativeRestoreHeight_followsDaemonTip() {
        assertEquals(HIGHER_HEIGHT, restoreHeightAfterReopen(-2, daemonHeight = HIGHER_HEIGHT))
    }

    // Without fork 15 the proof takes 96 bytes more and the view tags 2 less; a ring of 11 would take off another 170.
    @Test
    fun estimateTransactionFee_nodeHidesFork15_keepsRingOf16() {
        assertEquals(HONEST_FEE, estimateFee(ABOVE_FORK_16, setOf()))
        assertEquals(HONEST_FEE + 94_000, estimateFee(ABOVE_FORK_16, setOf(15)))
    }

    @Test
    fun estimateTransactionFee_walletBelowFork16_followsNode() {
        assertEquals(HONEST_FEE, estimateFee(BELOW_FORK_16, setOf()))
        assertEquals(HONEST_FEE + 94_000 - 170_000, estimateFee(BELOW_FORK_16, setOf(15)))
    }

    @Test
    fun refresh_nodeLosesOutputIndex_recordsNoBlockFromReply() {
        val node = MoneroRegtest.instance
        assumeTrue("MONERO_REGTEST_URL is not set", node != null)
        requireNotNull(node).connectKit()
        val receiverPath = walletFile("receiver")
        val receiver = createRegtestWallet(receiverPath, node)
        assertTrue(receiver.status.toString(), receiver.init(0) && receiver.refresh())
        val receiverAddress = receiver.address
        val syncedHeight = receiver.blockChainHeight
        assertTrue(receiver.close(true))
        val payments = minePayments(node, receiverAddress)

        assertRepliesRefused(node, receiverPath, syncedHeight)

        node.connectKit()
        val recovered = walletManager.openWallet(receiverPath.absolutePath, PASSWORD)
        assertTrue(recovered.status.toString(), recovered.init(0) && recovered.refresh())
        assertEquals(Triple(node.height, 6 * PAYMENT, payments), recovered.heightBalanceAndPayments())
    }

    @Test
    fun refresh_paymentAfterStoppedPass_isReported() {
        val node = MoneroRegtest.instance
        assumeTrue("MONERO_REGTEST_URL is not set", node != null)
        requireNotNull(node).connectKit()
        val wallet = createRegtestWallet(walletFile("notified"), node)
        assertTrue(wallet.status.toString(), wallet.init(0) && wallet.refresh())
        // One answer carries up to BLOCK_BATCH blocks, so the stopped pass ends before the payment.
        node.mine(BLOCK_BATCH)
        val payment = node.mine(1, wallet.address)
        val listener = UpdateCounter(wallet::requestControlledRefreshStop)
        wallet.setListener(listener)
        assertTrue(wallet.status.toString(), wallet.refresh())
        assertEquals("found too early", 0L, wallet.balance)
        assertEquals(0, listener.updates)

        assertTrue(wallet.status.toString(), wallet.refresh())

        assertEquals(payment, wallet.balance)
        assertEquals(1, listener.updates)
    }

    // The answer before the lost one carries the pending payment, and the node does not repeat it unasked.
    @Test
    fun refresh_connectionDropsMidPass_keepsPendingPayment() {
        val node = MoneroRegtest.instance
        assumeTrue("MONERO_REGTEST_URL is not set", node != null)
        requireNotNull(node).connectKit()
        val receiverPath = walletFile("receiver")
        val receiverAddress = createRegtestWallet(receiverPath, node).run { address.also { close(false) } }
        val sender = createRegtestWallet(walletFile("sender"), node)
        node.mine(1, sender.address)
        node.mine(BLOCK_BATCH)
        assertTrue(sender.init(0) && sender.refresh())
        sender.pay(receiverAddress, PAYMENT)
        assertTrue(sender.close(false))

        FaultyRelay(node.address).use { relay ->
            node.connectKit(relay.address)
            relay.dropOnceOn("/getblocks.bin", passFirst = 1)
            val receiver = walletManager.openWallet(receiverPath.absolutePath, PASSWORD)
            assertTrue(receiver.init(0) && receiver.refresh())

            assertTrue("the connection was never dropped", relay.hasDropped)
            assertEquals(node.height, receiver.blockChainHeight)
            assertEquals(PAYMENT, receiver.balance)
        }
    }

    @Test
    fun refresh_stoppedWhileNodeIsSilent_endsWithoutError() {
        val node = MoneroRegtest.instance
        assumeTrue("MONERO_REGTEST_URL is not set", node != null)
        assumeTrue("MONERO_REGTEST_LONG is not set", System.getenv("MONERO_REGTEST_LONG") != null)
        requireNotNull(node).connectKit()
        val path = walletFile("stopped")
        // A wallet past its restore height starts with blocks, so the stop meets the silent request for the next batch.
        createRegtestWallet(path, node).run { assertTrue(init(0) && refresh() && close(true)) }
        node.mine(BLOCK_BATCH + 1)
        FaultyRelay(node.address).use { relay ->
            node.connectKit(relay.address)
            relay.goSilentOn("/getblocks.bin", passFirst = 1)
            val wallet = walletManager.openWallet(path.absolutePath, PASSWORD)
            wallet.setListener(UpdateCounter(wallet::requestControlledRefreshStop))

            assertTrue(wallet.init(0))
            val refreshed = wallet.refresh()

            assertTrue(wallet.status.toString(), refreshed)
            assertTrue("the node never went silent", relay.isSilent)
            assertTrue("the stop was ignored", wallet.blockChainHeight < node.height)
        }
    }

    /** Every block reply of [node] loses an output index on its way to the wallet, which must stay as it was. */
    private fun assertRepliesRefused(node: MoneroRegtest, path: File, syncedHeight: Long) {
        val replies = AtomicInteger()
        val cutReplies = AtomicInteger()
        RewritingRelay(node.address) { requested, reply ->
            if (requested != "/getblocks.bin") return@RewritingRelay reply
            replies.incrementAndGet()
            reply.withoutLastOutputIndex().also { cutReplies.incrementAndGet() }
        }.use { relay ->
            node.connectKit(relay.address)
            val misled = walletManager.openWallet(path.absolutePath, PASSWORD)
            assertTrue(misled.status.toString(), misled.init(0))
            assertFalse(misled.refresh())
            // Reading the history clears the error.
            val error = misled.status.errorString
            assertEquals(Triple(syncedHeight, 0L, emptyList<Pair<Long, Long>>()), misled.heightBalanceAndPayments())
            assertTrue(error, "output indices, got" in error)
            assertTrue("no reply was cut", cutReplies.get() > 0)
            assertEquals(replies.get(), cutReplies.get())
            assertTrue(misled.store() && misled.close(false))
        }
    }

    private fun createRegtestWallet(path: File, node: MoneroRegtest): Wallet = createReopenedWallet(path, node.height)

    /** Opened from its file: the kit accepts a regtest node only for opened wallets. */
    private fun createReopenedWallet(path: File, restoreHeight: Long): Wallet {
        assertTrue(walletManager.createWallet(path, PASSWORD, "English", restoreHeight).close(true))
        return walletManager.openWallet(path.absolutePath, PASSWORD)
    }

    /** Mines one payment to [address] and then a block with two more; returns their amounts and block heights. */
    private fun minePayments(node: MoneroRegtest, address: String): List<Pair<Long, Long>> {
        val sender = createRegtestWallet(walletFile("sender"), node)
        node.mine(3, sender.address)
        node.mine(COINBASE_UNLOCK_BLOCKS)
        assertTrue(sender.status.toString(), sender.init(0) && sender.refresh())
        val first = node.height
        sender.pay(address, PAYMENT)
        node.mine(1)
        sender.pay(address, 2 * PAYMENT)
        sender.pay(address, 3 * PAYMENT)
        node.mine(1)
        assertTrue(sender.close(false))
        return listOf(PAYMENT to first, 2 * PAYMENT to first + 1, 3 * PAYMENT to first + 1)
    }

    private fun Wallet.payment(address: String, amount: Long, priority: PendingTransaction.Priority) = TxData().also {
        it.setDestination(address)
        it.setAmount(amount)
        it.mixin = defaultMixin
        it.priority = priority
    }

    private fun Wallet.pay(address: String, amount: Long) {
        val transaction = createTransaction(payment(address, amount, PendingTransaction.Priority.Priority_Default))
        assertEquals(transaction.errorString, PendingTransaction.Status.Status_Ok, transaction.status)
        assertTrue(transaction.errorString, transaction.commit("", true))
        disposePendingTransaction()
    }

    private fun Wallet.heightBalanceAndPayments(): Triple<Long, Long, List<Pair<Long, Long>>> {
        refreshHistory()
        return Triple(blockChainHeight, balance, history.all.map { it.amount to it.blockheight }.sortedBy { it.first })
    }

    /** Cuts the last number of the last `indices` array of numbers: an output of the last transaction in the reply. */
    private fun ByteArray.withoutLastOutputIndex(): ByteArray {
        val header = byteArrayOf(7) + "indices".encodeToByteArray() + EPEE_UINT64_ARRAY
        val countAt = header.size + (size - header.size downTo 0).first { at -> header.indices.all { this[at + it] == header[it] } }
        val count = this[countAt] / EPEE_COUNT_STEP
        check(count > 1) { "the last transaction of the reply has $count outputs" }
        val end = countAt + 1 + count * Long.SIZE_BYTES
        return copyOfRange(0, countAt) + ((count - 1) * EPEE_COUNT_STEP).toByte() +
            copyOfRange(countAt + 1, end - Long.SIZE_BYTES) + copyOfRange(end, size)
    }

    private class UpdateCounter(private val onNewBlock: () -> Unit) : WalletListener {
        var updates = 0
            private set

        override fun newBlock(height: Long) = onNewBlock()
        override fun updated() {
            updates++
        }

        override fun moneySpent(txId: String, amount: Long) = Unit
        override fun moneyReceived(txId: String, amount: Long) = Unit
        override fun unconfirmedMoneyReceived(txId: String, amount: Long) = Unit
        override fun refreshed() = Unit
    }

    private fun walletFile(name: String) = File(temp.root, name)

    private fun createWallet(path: File): Wallet =
        walletManager.createWallet(path, PASSWORD, "English", 0).also {
            assertTrue(it.status.toString(), it.status.isOk)
        }

    /** The wallet skips to its last checkpoint below [restoreHeight] on its own: the daemon serves no blocks. */
    private fun estimateFee(restoreHeight: Long, hiddenForks: Set<Int>): Long =
        FakeDaemon(DAEMON_HEIGHT, hiddenForks).use { daemon ->
            walletManager.setDaemon(Node.fromString(daemon.address))
            val wallet = createReopenedWallet(walletFile("fee-$hiddenForks"), restoreHeight)
            assertTrue(wallet.status.toString(), wallet.init(0))
            assertFalse(wallet.refresh())
            assertEquals(restoreHeight > FORK_16, wallet.blockChainHeight >= FORK_16)
            // The default priority also changes its fee multiplier without fork 15.
            val payment = wallet.payment(wallet.address, PAYMENT, PendingTransaction.Priority.Priority_Low)
            wallet.estimateTransactionFee(payment).also { wallet.close(false) }
        }

    /** Restores as the app does, stores the wallet before its first block, reopens it and returns its height. */
    private fun restoreHeightAfterReopen(restoreHeight: Long, daemonHeight: Long): Long {
        val path = walletFile("restored")
        val original = createWallet(walletFile("original"))
        val seed = original.getSeed("")
        assertTrue(original.close())
        assertTrue(walletManager.recoveryWallet(path, PASSWORD, seed, "", restoreHeight).close())
        path.delete()

        return FakeDaemon(daemonHeight).use { daemon ->
            walletManager.setDaemon(Node.fromString(daemon.address))
            val stored = walletManager.openWallet(path.absolutePath, PASSWORD)
            assertTrue(stored.status.toString(), stored.init(0))
            assertTrue(stored.store())
            assertTrue(stored.close())
            assertTrue(path.exists())

            val reopened = walletManager.openWallet(path.absolutePath, PASSWORD)
            assertTrue(reopened.status.toString(), reopened.init(0))
            assertEquals(1L, reopened.blockChainHeight)
            assertEquals(daemonHeight, reopened.daemonBlockChainHeight)
            reopened.restoreHeight.also { reopened.close() }
        }
    }

    private companion object {
        const val PASSWORD = "native-test-password"
        const val STRESS_ROUNDS = 20
        const val BLOCK_BATCH = 1000
        const val PAYMENT = 1_000_000_000_000L
        const val LOWER_HEIGHT = 3_000_000L
        const val HIGHER_HEIGHT = 3_500_000L
        const val DAEMON_HEIGHT = 4_000_000L
        const val ABOVE_FORK_16 = 3_900_000L
        const val BELOW_FORK_16 = 2_000_000L
        const val FORK_16 = 2_689_608L
        const val HONEST_FEE = 1_536_000L
        const val COINBASE_UNLOCK_BLOCKS = 70
        const val EPEE_UINT64_ARRAY = 0x85.toByte()
        const val EPEE_COUNT_STEP = 4
    }
}
