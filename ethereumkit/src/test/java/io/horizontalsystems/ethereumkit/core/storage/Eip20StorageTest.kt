package io.horizontalsystems.ethereumkit.core.storage

import io.horizontalsystems.ethereumkit.models.Eip20SyncState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Eip20StorageTest {

    private val syncStateDao = mockk<Eip20SyncStateDao>(relaxed = true)
    private val storage = Eip20Storage(mockk(relaxed = true), syncStateDao)

    @Test
    fun clearForeignSyncState_aboveMargin_deletesRow() = runBlocking {
        givenSyncState(lastScannedBlock = FOREIGN_CURSOR, historicalMinScannedBlock = FOREIGN_CURSOR)

        assertTrue(storage.clearForeignSyncState(CHAIN_HEAD, MARGIN))

        coVerify(exactly = 1) { syncStateDao.delete(CURSOR_KEY) }
    }

    @Test
    fun clearForeignSyncState_onlyHistoricalAboveMargin_deletesRow() = runBlocking {
        givenSyncState(lastScannedBlock = CHAIN_HEAD, historicalMinScannedBlock = FOREIGN_CURSOR)

        assertTrue(storage.clearForeignSyncState(CHAIN_HEAD, MARGIN))

        coVerify(exactly = 1) { syncStateDao.delete(CURSOR_KEY) }
    }

    @Test
    fun clearForeignSyncState_withinMargin_keepsRow() = runBlocking {
        givenSyncState(
            lastScannedBlock = CHAIN_HEAD + MARGIN,
            historicalMinScannedBlock = CHAIN_HEAD + MARGIN
        )

        assertFalse(storage.clearForeignSyncState(CHAIN_HEAD, MARGIN))

        coVerify(exactly = 0) { syncStateDao.delete(any()) }
    }

    @Test
    fun clearForeignSyncState_noRow_keepsRow() = runBlocking {
        coEvery { syncStateDao.get(CURSOR_KEY) } returns null

        assertFalse(storage.clearForeignSyncState(CHAIN_HEAD, MARGIN))

        coVerify(exactly = 0) { syncStateDao.delete(any()) }
    }

    @Test
    fun clearForeignSyncState_foreignNodePosition_deletesBothRows() = runBlocking {
        coEvery { syncStateDao.get(any()) } returns null
        coEvery { syncStateDao.get(NODE_SCAN_KEY) } returns Eip20SyncState(NODE_SCAN_KEY, FOREIGN_CURSOR, null)

        assertTrue(storage.clearForeignSyncState(CHAIN_HEAD, MARGIN))

        coVerify(exactly = 1) { syncStateDao.delete(CURSOR_KEY) }
        coVerify(exactly = 1) { syncStateDao.delete(NODE_SCAN_KEY) }
    }

    @Test
    fun saveNodeScannedBlock_noExplorerCursor_leavesCursorAbsent() = runBlocking {
        val rows = mutableMapOf<String, Eip20SyncState>()
        coEvery { syncStateDao.insert(any()) } answers { rows[firstArg<Eip20SyncState>().contractAddress] = firstArg() }
        coEvery { syncStateDao.get(any()) } answers { rows[firstArg()] }

        storage.saveNodeScannedBlock(CHAIN_HEAD)

        assertEquals(CHAIN_HEAD, storage.getNodeScannedBlock())
        assertNull(storage.getLastScannedBlock())
        assertNull(storage.getHistoricalMinScannedBlock())
    }

    private fun givenSyncState(lastScannedBlock: Long?, historicalMinScannedBlock: Long?) {
        coEvery { syncStateDao.get(CURSOR_KEY) } returns Eip20SyncState(
            contractAddress = CURSOR_KEY,
            lastScannedBlock = lastScannedBlock,
            historicalMinScannedBlock = historicalMinScannedBlock
        )
    }

    companion object {
        private const val CURSOR_KEY = "0x0000000000000000000000000000000000000000"
        private const val NODE_SCAN_KEY = "node-scan"
        private const val CHAIN_HEAD = 60_000_000L
        private const val MARGIN = 1_000_000L
        private const val FOREIGN_CURSOR = 121_100_220L
    }
}
