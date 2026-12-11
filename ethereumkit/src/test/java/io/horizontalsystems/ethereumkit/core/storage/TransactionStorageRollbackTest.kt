package io.horizontalsystems.ethereumkit.core.storage

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import io.horizontalsystems.ethereumkit.fixture.assertFailedTagWriteUndoesReplacement
import io.horizontalsystems.ethereumkit.fixture.assertInTransactionCommits
import io.horizontalsystems.ethereumkit.fixture.assertInTransactionKeepsConcurrentWrite
import io.horizontalsystems.ethereumkit.fixture.assertInTransactionRollsBack
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Room on the open-helper path, the one SQLCipher uses on Android; the desktop driver has its own copy of the checks. */
@RunWith(RobolectricTestRunner::class)
class TransactionStorageRollbackTest {
    private val database = openDatabase<TransactionDatabase>("rollback-test")
    private val eip20Database = openDatabase<Eip20Database>("rollback-events-test")
    private val storage = TransactionStorage(database)

    @After
    fun tearDown() {
        database.close()
        eip20Database.close()
    }

    @Test
    fun inTransaction_blockThrows_rollsBackEveryWrite() = runTest { assertInTransactionRollsBack(storage) }

    @Test
    fun inTransaction_blockCompletes_commitsAndSeesOwnWrites() = runTest { assertInTransactionCommits(storage) }

    @Test
    fun inTransaction_concurrentWriterOutside_survivesRollback() = runTest { assertInTransactionKeepsConcurrentWrite(storage) }

    @Test
    fun replace_tagWriteFails_rollsBackInternalsRecordsAndTags() =
        runTest { assertFailedTagWriteUndoesReplacement(database, eip20Database) }

    private inline fun <reified T : RoomDatabase> openDatabase(name: String): T =
        Room.databaseBuilder(ApplicationProvider.getApplicationContext<Context>(), T::class.java, name)
            .openHelperFactory(FrameworkSQLiteOpenHelperFactory())
            .build()
}
