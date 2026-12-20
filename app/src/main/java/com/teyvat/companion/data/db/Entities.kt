package com.teyvat.companion.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "accounts")
data class AccountEntity(
    @PrimaryKey val uid: String,
    val region: String,
    val nickname: String = "",
    val level: Int = 0,
    val mid: String = "",
    val aid: String = "",
    val authMode: String = "UID_ONLY", // STOKEN | COOKIE | UID_ONLY
    val isActive: Boolean = false,
    val enkaNextRefreshAt: Long = 0L,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "gacha_items",
    primaryKeys = ["uid", "id"],
    indices = [Index(value = ["uid", "uigfGachaType", "id"])]
)
data class GachaItemEntity(
    val uid: String,
    val id: String,
    val gachaType: String,
    val uigfGachaType: String,
    val itemId: String = "",
    val name: String,
    val itemType: String,
    val rankType: Int,
    val time: String,
    val lang: String = "zh-cn"
)

@Entity(
    tableName = "characters",
    primaryKeys = ["uid", "avatarId"]
)
data class CharacterEntity(
    val uid: String,
    val avatarId: Int,
    val name: String,
    val element: String = "",
    val rarity: Int = 4,
    val iconUrl: String = "",
    val level: Int = 1,
    val ascension: Int = 0,
    val fetter: Int = 1,
    val constellation: Int = 0,
    val costumeId: Int? = null,
    val skillLevelsJson: String = "{}",
    val weaponJson: String = "{}",
    val weaponId: Int = 0,
    val weaponName: String = "",
    val weaponLevel: Int = 1,
    val weaponRefinement: Int = 1,
    val artifactsJson: String = "[]",
    val fightPropsJson: String = "{}",
    val artifactScore: Double = 0.0,
    val artifactGrade: String = "",
    val source: String = "MIYOUSHE", // MIYOUSHE | ENKA
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "abyss_records",
    primaryKeys = ["uid", "mode", "scheduleId"]
)
data class AbyssRecordEntity(
    val uid: String,
    val mode: String = "SPIRAL_ABYSS",
    val scheduleId: Int,
    val startTime: Long = 0L,
    val endTime: Long = 0L,
    val maxFloor: String = "",
    val totalStar: Int = 0,
    val totalBattleTimes: Int = 0,
    val totalWinTimes: Int = 0,
    val floorsJson: String = "[]",
    val mvpStatsJson: String = "{}",
    val updatedAt: Long = System.currentTimeMillis()
)
