package com.teyvat.companion.data.repository

import com.teyvat.companion.core.storage.TokenVault
import com.teyvat.companion.data.api.DailyNoteData
import com.teyvat.companion.data.api.GameRecordService
import com.teyvat.companion.data.api.MihoyoApiException
import com.teyvat.companion.data.db.AbyssDao
import com.teyvat.companion.data.db.AbyssRecordEntity
import com.teyvat.companion.data.db.AccountEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class AbyssMvpSummary(
    val damageAvatarId: Int = 0,
    val damageAvatarIcon: String = "",
    val damageValue: Int = 0,
    val defeatAvatarId: Int = 0,
    val defeatValue: Int = 0,
    val revealAvatarId: Int = 0,
    val revealValue: Int = 0
)

class AbyssRepository(
    private val gameRecordService: GameRecordService,
    private val authRepository: AuthRepository,
    private val abyssDao: AbyssDao,
    private val tokenVault: TokenVault,
    private val json: Json
) {
    fun observeRecords(uid: String): Flow<List<AbyssRecordEntity>> = abyssDao.observeByUid(uid)

    suspend fun syncSpiralAbyss(account: AccountEntity): Result<Int> = runCatching {
        val tokens = authRepository.refreshWebCookiesIfNeeded(account.uid)
            ?: error("当前账号未登录米游社")
        if (!tokens.hasWebCookie()) error("缺少米游社 Cookie，请重新登录")
        val fp = authRepository.getOrRegisterDeviceFp()
        val deviceId = tokenVault.getOrCreateDeviceId()
        val saltConfig = tokenVault.getSaltConfig()

        var activeTokens = tokens
        var saved = 0
        for (scheduleType in listOf(1, 2)) {
            val data = try {
                gameRecordService.fetchSpiralAbyss(
                    tokens = activeTokens,
                    uid = account.uid,
                    region = account.region,
                    scheduleType = scheduleType,
                    deviceId = deviceId,
                    deviceFp = fp,
                    saltConfig = saltConfig
                )
            } catch (err: MihoyoApiException) {
                if ((err.retcode == -100 || err.retcode == 10001) && activeTokens.hasStoken()) {
                    activeTokens = authRepository.refreshWebCookiesIfNeeded(account.uid, forceRefresh = true)
                        ?: throw err
                    gameRecordService.fetchSpiralAbyss(
                        tokens = activeTokens,
                        uid = account.uid,
                        region = account.region,
                        scheduleType = scheduleType,
                        deviceId = deviceId,
                        deviceFp = fp,
                        saltConfig = saltConfig
                    )
                } else {
                    throw err
                }
            }
            if (data.scheduleId <= 0) continue
            val mvp = AbyssMvpSummary(
                damageAvatarId = data.damageRank.firstOrNull()?.avatarId ?: 0,
                damageAvatarIcon = data.damageRank.firstOrNull()?.avatarIcon.orEmpty(),
                damageValue = data.damageRank.firstOrNull()?.value ?: 0,
                defeatAvatarId = data.defeatRank.firstOrNull()?.avatarId ?: 0,
                defeatValue = data.defeatRank.firstOrNull()?.value ?: 0,
                revealAvatarId = data.revealRank.firstOrNull()?.avatarId ?: 0,
                revealValue = data.revealRank.firstOrNull()?.value ?: 0
            )
            abyssDao.upsert(
                AbyssRecordEntity(
                    uid = account.uid,
                    mode = "SPIRAL_ABYSS",
                    scheduleId = data.scheduleId,
                    startTime = data.startTime.toLongOrNull() ?: 0L,
                    endTime = data.endTime.toLongOrNull() ?: 0L,
                    maxFloor = data.maxFloor,
                    totalStar = data.totalStar,
                    totalBattleTimes = data.totalBattleTimes,
                    totalWinTimes = data.totalWinTimes,
                    floorsJson = json.encodeToString(data.floors),
                    mvpStatsJson = json.encodeToString(mvp),
                    updatedAt = System.currentTimeMillis()
                )
            )
            saved++
        }
        saved
    }

    suspend fun fetchDailyNote(account: AccountEntity): Result<DailyNoteData> = runCatching {
        val tokens = authRepository.refreshWebCookiesIfNeeded(account.uid)
            ?: error("当前账号未登录米游社")
        if (!tokens.hasWebCookie()) error("缺少米游社 Cookie，请重新登录")
        val fp = authRepository.getOrRegisterDeviceFp()
        val deviceId = tokenVault.getOrCreateDeviceId()
        val saltConfig = tokenVault.getSaltConfig()
        try {
            gameRecordService.fetchDailyNote(
                tokens = tokens,
                uid = account.uid,
                region = account.region,
                deviceId = deviceId,
                deviceFp = fp,
                saltConfig = saltConfig
            )
        } catch (err: MihoyoApiException) {
            if ((err.retcode == -100 || err.retcode == 10001) && tokens.hasStoken()) {
                val refreshed = authRepository.refreshWebCookiesIfNeeded(account.uid, forceRefresh = true)
                    ?: throw err
                gameRecordService.fetchDailyNote(
                    tokens = refreshed,
                    uid = account.uid,
                    region = account.region,
                    deviceId = deviceId,
                    deviceFp = fp,
                    saltConfig = saltConfig
                )
            } else {
                throw err
            }
        }
    }
}
