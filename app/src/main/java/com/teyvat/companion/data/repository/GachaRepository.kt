package com.teyvat.companion.data.repository

import com.teyvat.companion.core.storage.MetadataStore
import com.teyvat.companion.core.storage.TokenVault
import com.teyvat.companion.data.api.GachaAuthParams
import com.teyvat.companion.data.api.GachaService
import com.teyvat.companion.data.api.GachaUrlParser
import com.teyvat.companion.data.api.PassportService
import com.teyvat.companion.data.db.AccountDao
import com.teyvat.companion.data.db.AccountEntity
import com.teyvat.companion.data.db.GachaDao
import com.teyvat.companion.data.db.GachaItemEntity
import com.teyvat.companion.domain.GachaAnalyzer
import com.teyvat.companion.domain.UigfCodec
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json

data class GachaSyncSummary(
    val uid: String,
    val addedCount: Int,
    val perBannerAdded: Map<String, Int>
)

class GachaRepository(
    private val gachaService: GachaService,
    private val passportService: PassportService,
    private val gachaDao: GachaDao,
    private val accountDao: AccountDao,
    private val tokenVault: TokenVault? = null,
    private val json: Json,
    private val pageDelayMs: Long = 400L
) {
    fun observeItems(uid: String): Flow<List<GachaItemEntity>> = gachaDao.observeByUid(uid)

    suspend fun syncViaStoken(
        account: AccountEntity,
        onProgress: (String) -> Unit = {}
    ): Result<GachaSyncSummary> = runCatching {
        val vault = checkNotNull(tokenVault) { "未配置 TokenVault" }
        val tokens = vault.getTokens(account.uid)
            ?: error("该账号未登录，请先使用米游社扫码或粘贴抽卡链接")
        if (!tokens.hasStoken()) {
            error("该账号缺少 SToken，请通过「米游社扫码登录」获取一键同步权限")
        }
        onProgress("正在签发祈愿 authkey...")
        val deviceId = vault.getOrCreateDeviceId()
        val fp = vault.getDeviceFp().ifBlank {
            runCatching { passportService.fetchDeviceFp(deviceId) }
                .getOrDefault("")
                .also { if (it.isNotBlank()) vault.saveDeviceFp(it) }
        }
        val keyData = passportService.genGachaAuthKey(
            tokens = tokens,
            uid = account.uid,
            region = account.region,
            deviceId = deviceId,
            deviceFp = fp,
            saltConfig = vault.getSaltConfig()
        )
        val params = GachaAuthParams(
            apiBaseUrl = "https://public-operation-hk4e.mihoyo.com/gacha_info/api/getGachaLog",
            authkey = keyData.authkey,
            authkeyVer = keyData.authkeyVer.toString(),
            signType = keyData.signType.toString(),
            gameBiz = "hk4e_cn",
            lang = "zh-cn"
        )
        syncWithParams(params, targetUid = account.uid, onProgress = onProgress)
    }

    suspend fun syncViaUrl(
        rawInput: String,
        fallbackUid: String = "",
        onProgress: (String) -> Unit = {}
    ): Result<GachaSyncSummary> = runCatching {
        val params = GachaUrlParser.parse(rawInput)
            ?: error("未能从输入内容中识别出包含 authkey 的抽卡链接")
        syncWithParams(params, targetUid = fallbackUid, onProgress = onProgress)
    }

    internal suspend fun syncWithParams(
        params: GachaAuthParams,
        targetUid: String = "",
        onProgress: (String) -> Unit = {}
    ): GachaSyncSummary {
        var resolvedUid = targetUid
        var totalAdded = 0
        val perBanner = linkedMapOf<String, Int>()

        for (banner in GachaAnalyzer.TRACKED_BANNERS) {
            val bannerName = MetadataStore.bannerName(banner)
            val latestLocalId = if (resolvedUid.isNotBlank()) {
                gachaDao.getLatestId(resolvedUid, banner)?.toLongOrNull() ?: 0L
            } else 0L

            var endId = "0"
            var page = 1
            var bannerAdded = 0
            val pending = mutableListOf<GachaItemEntity>()

            while (true) {
                onProgress("正在拉取「$bannerName」第 $page 页...")
                val data = gachaService.fetchGachaPage(
                    params = params,
                    gachaType = banner,
                    endId = endId,
                    size = 20
                )
                if (data.list.isEmpty()) break

                var hitLocal = false
                for (item in data.list) {
                    if (resolvedUid.isBlank() && item.uid.isNotBlank()) {
                        resolvedUid = item.uid
                        ensureAccountExists(resolvedUid, params.gameBiz)
                    }
                    val itemUid = item.uid.ifBlank { resolvedUid }
                    val numericId = item.id.toLongOrNull() ?: 0L
                    if (latestLocalId > 0L && numericId <= latestLocalId) {
                        hitLocal = true
                        break
                    }
                    pending += GachaItemEntity(
                        uid = itemUid,
                        id = item.id,
                        gachaType = item.gachaType,
                        uigfGachaType = GachaAnalyzer.normalizeGachaType(item.gachaType),
                        itemId = item.itemId,
                        name = item.name,
                        itemType = item.itemType,
                        rankType = item.rankType.toIntOrNull() ?: 3,
                        time = item.time,
                        lang = item.lang
                    )
                }

                if (hitLocal || data.list.size < 20) break
                val nextEndId = data.list.last().id
                if (nextEndId.isBlank() || nextEndId == endId) break
                endId = nextEndId
                page++
                if (pageDelayMs > 0L) delay(pageDelayMs)
            }

            if (pending.isNotEmpty()) {
                val results = gachaDao.insertIgnore(pending)
                bannerAdded = results.count { it != -1L }
                totalAdded += bannerAdded
            }
            perBanner[banner] = bannerAdded
            if (pageDelayMs > 0L) delay(pageDelayMs)
        }

        if (resolvedUid.isNotBlank()) {
            ensureAccountExists(resolvedUid, params.gameBiz)
        }
        return GachaSyncSummary(
            uid = resolvedUid,
            addedCount = totalAdded,
            perBannerAdded = perBanner
        )
    }

    suspend fun exportUigfJson(uid: String): String {
        val items = gachaDao.getByUid(uid)
        val timezone = if (uid.startsWith("6")) -5 else if (uid.startsWith("7")) 1 else 8
        return UigfCodec.exportJson(uid = uid, items = items, json = json, timezone = timezone)
    }

    suspend fun importUigfJson(rawJson: String): Result<Int> = runCatching {
        val byUid = UigfCodec.importJson(rawJson, json)
        var total = 0
        for ((uid, items) in byUid) {
            ensureAccountExists(uid, if (uid.startsWith("6") || uid.startsWith("7") || uid.startsWith("8") || uid.startsWith("9")) "hk4e_global" else "hk4e_cn")
            val res = gachaDao.insertIgnore(items)
            total += res.count { it != -1L }
        }
        total
    }

    private suspend fun ensureAccountExists(uid: String, gameBiz: String) {
        if (accountDao.getAccount(uid) == null) {
            val region = MetadataStore.inferRegionFromUid(uid)
            val acct = AccountEntity(
                uid = uid,
                region = region,
                nickname = "UID $uid",
                authMode = if (gameBiz == "hk4e_global") "URL_OS" else "UID_ONLY",
                isActive = accountDao.getActiveAccount() == null,
                updatedAt = System.currentTimeMillis()
            )
            accountDao.upsert(acct)
        }
    }
}
