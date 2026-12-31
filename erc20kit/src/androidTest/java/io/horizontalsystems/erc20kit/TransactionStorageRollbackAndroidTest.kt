package io.horizontalsystems.erc20kit

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.horizontalsystems.ethereumkit.core.storage.Eip20Database
import io.horizontalsystems.ethereumkit.core.storage.TransactionDatabase
import io.horizontalsystems.ethereumkit.core.storage.TransactionStorage
import io.horizontalsystems.ethereumkit.fixture.assertFailedTagWriteUndoesReplacement
import io.horizontalsystems.ethereumkit.fixture.assertInTransactionCommits
import io.horizontalsystems.ethereumkit.fixture.assertInTransactionKeepsConcurrentWrite
import io.horizontalsystems.ethereumkit.fixture.assertInTransactionRollsBack
import io.horizontalsystems.ethereumkit.fixture.databaseKey
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import java.util.UUID

/** The shared rollback checks on the databases as the kit opens them on Android: Room over the SQLCipher open helper. */
@RunWith(AndroidJUnit4::class)
class TransactionStorageRollbackAndroidTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val transactionsName = "rollback-${UUID.randomUUID()}-txs"
    private val eventsName = "rollback-${UUID.randomUUID()}-erc20_events"
    private val database = TransactionDatabase.getInstance(context, transactionsName, databaseKey)
    private val eip20Database = Eip20Database.getInstance(context, eventsName, databaseKey)
    private val storage = TransactionStorage(database)

    @After
    fun tearDown() {
        database.close()
        eip20Database.close()
        context.deleteDatabase(transactionsName)
        context.deleteDatabase(eventsName)
    }

    @Test
    fun inTransaction_blockThrows_rollsBackEveryWrite() = runBlocking { assertInTransactionRollsBack(storage) }

    @Test
    fun inTransaction_blockCompletes_commitsAndSeesOwnWrites() = runBlocking { assertInTransactionCommits(storage) }

    @Test
    fun inTransaction_concurrentWriterOutside_survivesRollback() = runBlocking { assertInTransactionKeepsConcurrentWrite(storage) }

    @Test
    fun replace_tagWriteFails_rollsBackInternalsRecordsAndTags() =
        runBlocking { assertFailedTagWriteUndoesReplacement(database, eip20Database) }
}
