package com.m2049r.xmrwallet.model

import com.m2049r.xmrwallet.data.Node
import com.piratecash.monero.FakeDaemon
import com.piratecash.monero.closedLocalPort
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        const val LOWER_HEIGHT = 3_000_000L
        const val HIGHER_HEIGHT = 3_500_000L
    }
}
