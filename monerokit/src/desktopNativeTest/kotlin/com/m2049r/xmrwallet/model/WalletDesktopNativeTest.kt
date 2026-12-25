package com.m2049r.xmrwallet.model

import com.m2049r.xmrwallet.data.Node
import com.m2049r.xmrwallet.data.TxData
import com.piratecash.monero.FakeDaemon
import com.piratecash.monero.closedLocalPort
import com.piratecash.monero.signer.FaultyRelay
import com.piratecash.monero.signer.MoneroRegtest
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

    /** Opened from its file: the kit accepts a regtest node only for opened wallets. */
    private fun createRegtestWallet(path: File, node: MoneroRegtest): Wallet {
        assertTrue(walletManager.createWallet(path, PASSWORD, "English", node.height).close(true))
        return walletManager.openWallet(path.absolutePath, PASSWORD)
    }

    private fun Wallet.pay(address: String, amount: Long) {
        val txData = TxData()
        txData.setDestination(address)
        txData.setAmount(amount)
        txData.mixin = defaultMixin
        txData.priority = PendingTransaction.Priority.Priority_Default
        val transaction = createTransaction(txData)
        assertEquals(transaction.errorString, PendingTransaction.Status.Status_Ok, transaction.status)
        assertTrue(transaction.errorString, transaction.commit("", true))
        disposePendingTransaction()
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
    }
}
