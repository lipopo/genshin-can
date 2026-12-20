package com.teyvat.companion.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface AccountDao {
    @Query("SELECT * FROM accounts ORDER BY isActive DESC, updatedAt DESC")
    fun observeAccounts(): Flow<List<AccountEntity>>

    @Query("SELECT * FROM accounts WHERE isActive = 1 LIMIT 1")
    fun observeActiveAccount(): Flow<AccountEntity?>

    @Query("SELECT * FROM accounts WHERE isActive = 1 LIMIT 1")
    suspend fun getActiveAccount(): AccountEntity?

    @Query("SELECT * FROM accounts WHERE uid = :uid LIMIT 1")
    suspend fun getAccount(uid: String): AccountEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(account: AccountEntity)

    @Query("UPDATE accounts SET isActive = 0")
    suspend fun clearActive()

    @Query("UPDATE accounts SET isActive = 1 WHERE uid = :uid")
    suspend fun markActive(uid: String)

    @Transaction
    suspend fun setActiveAccount(uid: String) {
        clearActive()
        markActive(uid)
    }

    @Query("UPDATE accounts SET enkaNextRefreshAt = :nextAt WHERE uid = :uid")
    suspend fun updateEnkaRefreshAt(uid: String, nextAt: Long)

    @Query("DELETE FROM accounts WHERE uid = :uid")
    suspend fun deleteAccount(uid: String)
}

@Dao
interface GachaDao {
    @Query("SELECT * FROM gacha_items WHERE uid = :uid ORDER BY id DESC")
    fun observeByUid(uid: String): Flow<List<GachaItemEntity>>

    @Query("SELECT * FROM gacha_items WHERE uid = :uid ORDER BY id DESC")
    suspend fun getByUid(uid: String): List<GachaItemEntity>

    @Query(
        "SELECT id FROM gacha_items WHERE uid = :uid AND uigfGachaType = :uigfType " +
            "ORDER BY id DESC LIMIT 1"
    )
    suspend fun getLatestId(uid: String, uigfType: String): String?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(items: List<GachaItemEntity>): List<Long>

    @Query("DELETE FROM gacha_items WHERE uid = :uid")
    suspend fun deleteByUid(uid: String)
}

@Dao
interface CharacterDao {
    @Query("SELECT * FROM characters WHERE uid = :uid ORDER BY rarity DESC, level DESC, avatarId ASC")
    fun observeByUid(uid: String): Flow<List<CharacterEntity>>

    @Query("SELECT * FROM characters WHERE uid = :uid AND avatarId = :avatarId LIMIT 1")
    suspend fun getById(uid: String, avatarId: Int): CharacterEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<CharacterEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: CharacterEntity)

    @Query("DELETE FROM characters WHERE uid = :uid")
    suspend fun deleteByUid(uid: String)
}

@Dao
interface AbyssDao {
    @Query("SELECT * FROM abyss_records WHERE uid = :uid ORDER BY scheduleId DESC")
    fun observeByUid(uid: String): Flow<List<AbyssRecordEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: AbyssRecordEntity)

    @Query("DELETE FROM abyss_records WHERE uid = :uid")
    suspend fun deleteByUid(uid: String)
}
