package com.piratecash.monero.signer

import com.m2049r.xmrwallet.data.Node
import com.m2049r.xmrwallet.data.TxData
import com.m2049r.xmrwallet.model.CoinsInfo
import com.m2049r.xmrwallet.model.PendingTransaction
import com.m2049r.xmrwallet.model.TransactionInfo
import com.m2049r.xmrwallet.model.Wallet
import com.m2049r.xmrwallet.model.WalletListener
import com.m2049r.xmrwallet.model.WalletManager
import com.piratecash.monero.FakeDaemon
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * Monero on the Ledger app in speculos through the kit's APDU channel; skipped unless `SPECULOS_APDU_PORT` is set.
 * With `MONERO_REGTEST_URL` speculos must hold a random seed: only the scenarios that need no known seed run then,
 * together with those over the [MoneroRegtest] node.
 */
class LedgerSpeculosTest {
    @get:Rule
    val temp = TemporaryFolder()

    @get:Rule
    val timeout: Timeout = Timeout.seconds(600)

    private val walletManager = WalletManager.getInstance()
    private lateinit var walletFile: File

    @Before
    fun setUp() {
        assumeTrue("SPECULOS_APDU_PORT is not set", Speculos.apduPort != null)
        walletFile = File(temp.root, "ledger")
    }

    @After
    fun tearDown() {
        walletManager.setDaemon(null)
        walletManager.allowMismatchedDaemonVersion(false)
    }

    @Test
    fun createWalletFromDevice_ledger_derivesDeviceAddress() {
        assumeDefaultSeed()
        val address = withSpeculosLedger {
            val wallet = walletManager.createWalletFromDevice(walletFile, PASSWORD, 1, Wallet.Device.Ledger)
            try {
                assertTrue(wallet.status.toString(), wallet.status.isOk)
                wallet.address
            } finally {
                wallet.close(true)
            }
        }

        assertEquals(SPECULOS_SEED_ADDRESS, address)
    }

    @Test
    fun openWallet_ledgerConnected_opensWithFilesUnchanged() {
        createStoredWallet()
        val files = walletDigest()

        val status = withSpeculosLedger { openAndClose() }

        assertTrue(status.toString(), status.isOk)
        assertEquals(files, walletDigest())
    }

    @Test
    fun openWallet_noChannelRegistered_throwsDeviceNotFound() {
        createStoredWallet()
        val files = walletDigest()

        val error = runCatching { walletManager.openWallet(walletFile.path, PASSWORD) }.exceptionOrNull()

        assertEquals(HardwareWalletErrorCode.DeviceNotFound, (error as ExternalSignerException).hardwareErrorCode)
        assertEquals(files, walletDigest())
    }

    @Test
    fun openWallet_deviceLostMidOpen_reportsDisconnectedNotCorruption() {
        createStoredWallet()
        val files = walletDigest()
        val unplugged = SpeculosApduChannel { number, _ ->
            if (number == LOST_AT_APDU) throw ExternalSignerException(HardwareWalletErrorCode.Disconnected, "unplugged")
        }

        val status = withSpeculosLedger(channel = unplugged) { openAndClose(store = true) }

        assertEquals(Wallet.StatusEnum.Status_Error, status.status)
        assertEquals(HardwareWalletErrorCode.Disconnected, status.hardwareWalletError)
        assertEquals(files, walletDigest())
    }

    @Test
    fun openWallet_viewKeyExportRejected_failsWithViewKeyExportDenied() {
        createStoredWallet()
        val files = walletDigest()

        val status = withSpeculosLedger(approve = false) { openAndClose(store = true) }

        assertEquals(Wallet.StatusEnum.Status_Error, status.status)
        assertEquals(HardwareWalletErrorCode.ViewKeyExportDenied, status.hardwareWalletError)
        assertEquals(files, walletDigest())
    }

    @Test
    fun deviceShowAddress_ledgerWallet_showsSubaddressOnDevice() {
        createStoredWallet()

        val (subaddress, screens) = withSpeculosLedger { walker ->
            val wallet = walletManager.openWallet(walletFile.path, PASSWORD)
            try {
                wallet.deviceShowAddress(0, 1, "")
                wallet.getSubaddress(0, 1) to walker.screens.toList()
            } finally {
                wallet.close(false)
            }
        }

        assertTrue(screens.toString(), screens.any { it.contains(subaddress.take(16)) })
    }

    @Test
    fun init_neverSyncedLedgerWallet_keepsRestoreHeight() {
        createStoredWallet(restoreHeight = RESTORE_HEIGHT)

        val restoreHeight = FakeDaemon(DAEMON_HEIGHT).use { daemon ->
            walletManager.setDaemon(Node.fromString(daemon.address))
            withSpeculosLedger {
                val wallet = walletManager.openWallet(walletFile.path, PASSWORD)
                try {
                    assertTrue(wallet.status.toString(), wallet.init(0))
                    wallet.restoreHeight
                } finally {
                    wallet.close(false)
                }
            }
        }

        assertEquals(RESTORE_HEIGHT, restoreHeight)
    }

    @Test
    fun openWallet_cancelledWhileCacheLoadFails_keepsCorruptionStatus() {
        createStoredWallet()
        walletFile.writeBytes(Random(1).nextBytes(DAMAGED_CACHE_BYTES))
        val copy = File("${walletFile.path}.unportable")
        assertEquals(0, ProcessBuilder("mkfifo", copy.path).start().waitFor())
        // wallet2 copies a damaged cache aside; the pipe holds it there, after the device exchanges of the open.
        val cancelDuringCopy = thread(isDaemon = true) {
            copy.inputStream().use {
                ExternalSignerNativeBridge.signalCancellation(ExternalSignerNativeBridge.currentGeneration())
                it.readBytes()
            }
        }

        val status = withSpeculosLedger { openAndClose() }

        cancelDuringCopy.join(CANCEL_JOIN_MILLIS)
        assertFalse("cache was not copied aside", cancelDuringCopy.isAlive)
        assertEquals(Wallet.StatusEnum.Status_Critical, status.status)
        assertEquals(HardwareWalletErrorCode.FileCorrupted, status.hardwareWalletError)
    }

    @Test
    fun createTransaction_deviceLostAtOpenTx_freesDeviceForOtherThreads() = assertDeviceFreeAfterLostSigning(INS_OPEN_TX)

    @Test
    fun createTransaction_deviceLostInsideTransaction_freesDeviceForOtherThreads() = assertDeviceFreeAfterLostSigning(INS_STEALTH)

    // A leaked device lock makes the other thread time out.
    private fun assertDeviceFreeAfterLostSigning(lostAtIns: Int) {
        val node = assumeRegtest()
        val payee = createSoftwareAddresses().first
        node.mine(1, createRegtestWallet(node))
        node.mine(COINBASE_LOCK)
        node.connectKit()
        val wallet = withSpeculosLedger {
            walletManager.openWallet(walletFile.path, PASSWORD).also {
                assertTrue(it.status.toString(), it.init(0))
                it.refreshToTip(node)
            }
        }
        val lostAt = AtomicInteger(NOT_LOST)
        val unplugged = SpeculosApduChannel { _, apdu ->
            val ins = apdu[1].toInt() and 0xff
            if (ins == lostAtIns) lostAt.compareAndSet(NOT_LOST, ins)
            if (lostAt.get() != NOT_LOST) throw ExternalSignerException(HardwareWalletErrorCode.Disconnected, "unplugged")
        }

        val failure = withSpeculosLedger(channel = unplugged) {
            assertThrows(ExternalSignerException::class.java) { wallet.createTransaction(txData(wallet, payee, XMR)) }
        }
        val otherThread = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }
        val showStatus = withSpeculosLedger {
            otherThread.submit<Wallet.Status> {
                wallet.deviceShowAddress(0, 1, "")
                wallet.status
            }.get(DEVICE_FREE_SECONDS, TimeUnit.SECONDS)
        }
        wallet.close(false)

        assertEquals("device was never lost", lostAtIns, lostAt.get())
        assertEquals(HardwareWalletErrorCode.Disconnected, failure.hardwareErrorCode)
        assertTrue(showStatus.toString(), showStatus.isOk)
    }

    @Test
    fun refresh_stoppedAtBatchBoundary_resumesToSameHeightAndBalance() {
        val node = assumeRegtest()
        val address = createRegtestWallet(node)
        // Past the restore height the scan starts at once, so the stop below meets a batch and not the skipped hashes.
        withRegtestWallet(node) { it.refreshToTip(node) }
        val firstBatch = node.mine(3, address)
        // One answer carries up to BLOCK_BATCH blocks, so only a later one can bring the last rewards.
        node.mine(BLOCK_BATCH)
        val lastBatch = node.mine(3, address)

        val stoppedAt = withRegtestWallet(node) { wallet ->
            wallet.setListener(onNewBlock(wallet::requestControlledRefreshStop))
            assertTrue(wallet.status.toString(), wallet.refresh())
            wallet.setListener(null)
            assertEquals(firstBatch, wallet.balance)
            wallet.blockChainHeight
        }
        assertTrue("the stop was ignored", stoppedAt < node.height)

        withRegtestWallet(node) { wallet ->
            assertEquals("stored", stoppedAt to firstBatch, wallet.blockChainHeight to wallet.balance)
            wallet.refreshToTip(node)
            assertEquals(firstBatch + lastBatch, wallet.balance)
        }
    }

    @Test
    fun refresh_afterSendingAndRescanning_keepsSpentAccounting() {
        val node = assumeRegtest()
        val payee = createSoftwareAddresses()
        val address = createRegtestWallet(node)
        val rewards = node.mine(3, address)
        val lockedFrom = node.height
        node.mine(COINBASE_LOCK)

        withRegtestWallet(node) { wallet ->
            wallet.refreshToTip(node)
            assertEquals(rewards, wallet.unlockedBalance)
            val single = wallet.send(payee.first, XMR)
            val several = wallet.send(payee.second, rewards / 3 * 3 / 2)
            val block = node.height
            node.mine(1)
            wallet.refreshToTip(node)

            val sent = listOf(single, several).map(node::transaction)
            assertEquals(listOf(block, block), sent.map { it.blockHeight })
            assertTrue("inputs ${sent[1].inputs}", sent[1].inputs > 1)
            val balance = rewards - XMR - rewards / 3 * 3 / 2 - sent.sumOf { it.fee }
            val coins = wallet.assertSpending(balance, spentCoins = sent.sumOf { it.inputs })

            val restoreHeight = wallet.restoreHeight
            wallet.restoreHeight = lockedFrom
            wallet.rescanBlockchain(node)
            assertTrue("rescan kept old coins", wallet.getCoinsInfos(false).none { it.blockheight < lockedFrom })
            wallet.restoreHeight = restoreHeight
            wallet.rescanBlockchain(node)

            assertEquals(coins, wallet.assertSpending(balance, spentCoins = sent.sumOf { it.inputs }))
        }
    }

    @Test
    fun refreshHistory_whileFirstPaymentsArrive_listsAllOfThem() {
        val node = assumeRegtest()
        val address = createRegtestWallet(node)
        withRegtestWallet(node) { wallet ->
            val refreshing = AtomicBoolean(true)
            val reader = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }
            val reads = reader.submit<Int> {
                var count = 0
                while (refreshing.get()) {
                    wallet.refreshHistory()
                    wallet.history.all.forEach { it.hash.length }
                    count++
                }
                count
            }
            try {
                repeat(PAYMENTS) {
                    node.mine(1, address)
                    assertTrue(wallet.status.toString(), wallet.refresh())
                }
            } finally {
                refreshing.set(false)
                reader.shutdown()
            }

            assertTrue("history was not read during the refreshes", reads.get() > PAYMENTS)
            wallet.refreshHistory()
            assertEquals(PAYMENTS, wallet.history.all.count { it.direction == TransactionInfo.Direction.Direction_In })
        }
    }

    @Test
    fun refresh_nodeGoesSilent_failsAndNextPassSucceeds() {
        val node = assumeRegtest()
        assumeTrue("MONERO_REGTEST_LONG is not set", System.getenv("MONERO_REGTEST_LONG") != null)
        val address = createRegtestWallet(node)
        val rewards = node.mine(3, address)
        // One answer carries up to BLOCK_BATCH blocks, so the pass needs a second one.
        node.mine(BLOCK_BATCH)
        FaultyRelay(node.address).use { relay ->
            withRegtestWallet(node, relay.address) { wallet ->
                relay.goSilentOn("/getblocks.bin", passFirst = 1)

                val refreshed = wallet.refresh()

                val status = wallet.status
                println("Silent node: $status")
                assertTrue("the node never went silent", relay.isSilent)
                assertFalse(refreshed)
                assertTrue(status.toString(), status.errorString.contains("no connection to daemon"))

                relay.restore()
                wallet.refreshToTip(node)
                assertEquals(rewards, wallet.balance)
            }
        }
    }

    private fun assumeRegtest(): MoneroRegtest {
        val node = MoneroRegtest.instance
        assumeTrue("MONERO_REGTEST_URL is not set", node != null)
        return requireNotNull(node)
    }

    private fun assumeDefaultSeed() =
        assumeTrue("speculos holds the regtest seed", System.getenv("MONERO_REGTEST_URL") == null)

    /** Restored from the tip, so the wallets of one seed never see each other's coins. */
    private fun createRegtestWallet(node: MoneroRegtest): String {
        createStoredWallet(node.height)
        val address = withSpeculosLedger {
            val wallet = walletManager.openWallet(walletFile.path, PASSWORD)
            wallet.address.also { wallet.close(false) }
        }
        assertNotEquals("the seed of a node test must be random", SPECULOS_SEED_ADDRESS, address)
        return address
    }

    private fun <T> withRegtestWallet(
        node: MoneroRegtest,
        address: InetSocketAddress = node.address,
        block: (Wallet) -> T,
    ): T {
        node.connectKit(address)
        return withSpeculosLedger {
            val wallet = walletManager.openWallet(walletFile.path, PASSWORD)
            try {
                assertTrue(wallet.status.toString(), wallet.init(0))
                block(wallet)
            } finally {
                wallet.close(true)
            }
        }
    }

    /** The standard address and a subaddress of a throwaway software wallet. */
    private fun createSoftwareAddresses(): Pair<String, String> {
        val wallet = walletManager.createWallet(File(temp.root, "payee"), PASSWORD, "English", 1)
        assertTrue(wallet.status.toString(), wallet.status.isOk)
        return (wallet.address to wallet.getSubaddress(0, 1)).also { wallet.close(false) }
    }

    private fun Wallet.refreshToTip(node: MoneroRegtest) {
        assertTrue(status.toString(), refresh())
        assertEquals(node.height, blockChainHeight)
    }

    private fun Wallet.rescanBlockchain(node: MoneroRegtest) {
        rescanBlockchainAsync()
        refreshToTip(node)
    }

    private fun txData(wallet: Wallet, address: String, amount: Long) = TxData().apply {
        setDestination(address)
        setAmount(amount)
        mixin = wallet.defaultMixin
        priority = PendingTransaction.Priority.Priority_Default
    }

    private fun Wallet.send(address: String, amount: Long): String {
        val transaction = createTransaction(txData(this, address, amount))
        try {
            assertEquals(transaction.errorString, PendingTransaction.Status.Status_Ok, transaction.status)
            // The commit takes the transaction out of the pending list.
            val txId = transaction.firstTxId
            assertTrue(transaction.errorString, transaction.commit("", true))
            return txId
        } finally {
            disposePendingTransaction()
        }
    }

    private fun Wallet.assertSpending(expectedBalance: Long, spentCoins: Int): Set<CoinsInfo> {
        val coins = getCoinsInfos(false).toSet()
        assertEquals(expectedBalance, balance)
        assertEquals(expectedBalance, coins.filterNot { it.isSpent }.sumOf { it.amount })
        assertEquals(spentCoins, coins.count { it.isSpent })
        return coins
    }

    private fun onNewBlock(action: () -> Unit) = object : WalletListener {
        override fun newBlock(height: Long) = action()
        override fun moneySpent(txId: String, amount: Long) = Unit
        override fun moneyReceived(txId: String, amount: Long) = Unit
        override fun unconfirmedMoneyReceived(txId: String, amount: Long) = Unit
        override fun updated() = Unit
        override fun refreshed() = Unit
    }

    private fun createStoredWallet(restoreHeight: Long = 1) = withSpeculosLedger {
        val wallet = walletManager.createWalletFromDevice(walletFile, PASSWORD, restoreHeight, Wallet.Device.Ledger)
        assertTrue(wallet.status.toString(), wallet.status.isOk)
        assertTrue(wallet.close(true))
    }

    private fun openAndClose(store: Boolean = false): Wallet.Status {
        val wallet = walletManager.openWallet(walletFile.path, PASSWORD)
        val status = wallet.status
        wallet.close(store)
        return status
    }

    private fun walletDigest(): List<String> = listOf(walletFile, File("$walletFile.keys")).map { file ->
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val PASSWORD = "ledger-test"
        const val LOST_AT_APDU = 4
        const val RESTORE_HEIGHT = 3_000_000L
        const val DAEMON_HEIGHT = 3_500_000L
        const val CANCEL_JOIN_MILLIS = 10_000L
        const val INS_OPEN_TX = 0x70
        const val INS_STEALTH = 0x76
        const val NOT_LOST = -1
        const val DEVICE_FREE_SECONDS = 60L
        const val XMR = 1_000_000_000_000L
        const val COINBASE_LOCK = 60
        const val PAYMENTS = 20
        const val BLOCK_BATCH = 1000

        // Over any pipe buffer, so the copy cannot end before the cancellation.
        const val DAMAGED_CACHE_BYTES = 1 shl 20

        // speculos' default seed
        const val SPECULOS_SEED_ADDRESS =
            "44Mj3HHnj7pPhnLepXWRyk25oxQTNv2yCQQMtBLtUTxQVAJQ3BX6WPrFxe1yosuNocYh1E6NV53ARUDJ6Xmv28VwQUL97KW"
    }
}
