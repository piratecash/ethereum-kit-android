package io.horizontalsystems.ethereumkit.core.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.horizontalsystems.ethereumkit.models.TransactionTag

@Dao
interface TransactionTagDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(tags: List<TransactionTag>)

    @Query("SELECT name FROM TransactionTag WHERE hash = :hash")
    suspend fun getTagNames(hash: ByteArray): List<String>

    @Query("DELETE FROM TransactionTag WHERE hash IN (:hashes)")
    suspend fun delete(hashes: List<ByteArray>)

    @Query("SELECT DISTINCT name FROM TransactionTag WHERE name LIKE '%_outgoing' OR name LIKE '%_incoming'")
    suspend fun getDistinctTokenContractAddresses(): List<String>

}
