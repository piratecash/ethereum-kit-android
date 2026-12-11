package io.horizontalsystems.ethereumkit

import io.horizontalsystems.ethereumkit.core.storage.Eip20Database
import io.horizontalsystems.ethereumkit.core.storage.TransactionDatabase
import io.horizontalsystems.ethereumkit.core.storage.TransactionStorage
import io.horizontalsystems.ethereumkit.fixture.EthereumKitFixture
import io.horizontalsystems.ethereumkit.fixture.assertFailedTagWriteUndoesReplacement
import io.horizontalsystems.ethereumkit.fixture.assertInTransactionCommits
import io.horizontalsystems.ethereumkit.fixture.assertInTransactionKeepsConcurrentWrite
import io.horizontalsystems.ethereumkit.fixture.assertInTransactionRollsBack
import io.horizontalsystems.ethereumkit.fixture.databaseKey
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TransactionStorageRollbackDesktopTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val database by lazy {
        TransactionDatabase.getInstance(PlatformContext(tempFolder.newFolder("databases")), EthereumKitFixture.TRANSACTIONS_DB, databaseKey)
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun inTransaction_blockThrows_rollsBackEveryWrite() = runTest { assertInTransactionRollsBack(TransactionStorage(database)) }

    @Test
    fun inTransaction_blockCompletes_commitsAndSeesOwnWrites() = runTest { assertInTransactionCommits(TransactionStorage(database)) }

    @Test
    fun inTransaction_concurrentWriterOutside_survivesRollback() = runTest { assertInTransactionKeepsConcurrentWrite(TransactionStorage(database)) }

    @Test
    fun replace_tagWriteFails_rollsBackInternalsRecordsAndTags() = runTest {
        val context = PlatformContext(tempFolder.newFolder("events"))
        val eip20Database = Eip20Database.getInstance(context, EthereumKitFixture.EIP20_EVENTS_DB, databaseKey)
        try {
            assertFailedTagWriteUndoesReplacement(database, eip20Database)
        } finally {
            eip20Database.close()
        }
    }
}
