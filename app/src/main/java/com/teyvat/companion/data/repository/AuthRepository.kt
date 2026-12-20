package com.teyvat.companion.data.repository

import com.teyvat.companion.core.storage.AccountTokens
import com.teyvat.companion.core.storage.MetadataStore
import com.teyvat.companion.core.storage.TokenVault
import com.teyvat.companion.data.api.PassportService
import com.teyvat.companion.data.api.QrPollResult
import com.teyvat.companion.data.api.QrSession
import com.teyvat.companion.data.db.AccountDao
import com.teyvat.companion.data.db.AccountEntity
import kotlinx.coroutines.flow.Flow

class AuthRepository(
    private val passportService: PassportService,
    private val accountDao: AccountDao,
    private val tokenVault: TokenVault
) {
    fun observeAccounts(): Flow<List<AccountEntity>> = accountDao.observeAccounts()
    fun observeActiveAccount(): Flow<AccountEntity?> = accountDao.observeActiveAccount()

    suspend fun getOrRegisterDeviceFp(): String {
        val cached = tokenVault.getDeviceFp()
        if (cached.isNotBlank()) return cached
        val deviceId = tokenVault.getOrCreateDeviceId()
        return runCatching { passportService.fetchDeviceFp(deviceId) }
            .getOrDefault("")
            .also { if (it.isNotBlank()) tokenVault.saveDeviceFp(it) }
    }

    suspend fun startQrLogin(): QrSession {
        val deviceId = tokenVault.getOrCreateDeviceId()
        val fp = getOrRegisterDeviceFp()
        val saltConfig = tokenVault.getSaltConfig()
        return passportService.fetchQrCode(deviceId, fp, saltConfig)
    }

    suspend fun pollQrOnce(ticket: String): QrPollResult {
        val deviceId = tokenVault.getOrCreateDeviceId()
        val fp = tokenVault.getDeviceFp()
        val saltConfig = tokenVault.getSaltConfig()
        return passportService.queryQrCode(deviceId, ticket, fp, saltConfig)
    }

    suspend fun completeLoginWithConfirmed(
        aid: String,
        mid: String,
        stoken: String,
        gameToken: String = ""
    ): Result<List<AccountEntity>> = runCatching {
        val deviceId = tokenVault.getOrCreateDeviceId()
        val saltConfig = tokenVault.getSaltConfig()
        val fp = getOrRegisterDeviceFp()

        val baseTokens = if (stoken.isNotBlank()) {
            AccountTokens(aid = aid, mid = mid, stoken = stoken)
        } else {
            passportService.getStokenByGameToken(
                accountId = aid,
                gameToken = gameToken,
                deviceId = deviceId,
                saltConfig = saltConfig
            )
        }
        val fullTokens = passportService.exchangeTokens(
            base = baseTokens,
            deviceId = deviceId,
            deviceFp = fp,
            saltConfig = saltConfig
        )
        val roles = passportService.getBoundGenshinRoles(
            tokens = fullTokens,
            deviceId = deviceId,
            deviceFp = fp,
            saltConfig = saltConfig
        )
        if (roles.isEmpty()) {
            error("该米游社账号未绑定国服原神角色")
        }

        val saved = roles.mapIndexed { idx, role ->
            val entity = AccountEntity(
                uid = role.gameUid,
                region = role.region,
                nickname = role.nickname,
                level = role.level,
                mid = fullTokens.mid,
                aid = fullTokens.aid,
                authMode = "STOKEN",
                isActive = idx == 0,
                updatedAt = System.currentTimeMillis()
            )
            tokenVault.saveTokens(role.gameUid, fullTokens)
            accountDao.upsert(entity)
            entity
        }
        accountDao.setActiveAccount(saved.first().uid)
        saved
    }

    suspend fun refreshWebCookiesIfNeeded(
        uid: String,
        forceRefresh: Boolean = false
    ): AccountTokens? {
        val tokens = tokenVault.getTokens(uid) ?: return null
        if ((!forceRefresh && tokens.hasWebCookie()) || !tokens.hasStoken()) return tokens
        return runCatching {
            val deviceId = tokenVault.getOrCreateDeviceId()
            val fp = getOrRegisterDeviceFp()
            val updated = passportService.exchangeTokens(
                base = tokens.copy(ltokenV2 = "", cookieTokenV2 = "", ltoken = "", cookieToken = ""),
                deviceId = deviceId,
                deviceFp = fp,
                saltConfig = tokenVault.getSaltConfig()
            )
            if (updated.hasWebCookie()) {
                tokenVault.saveTokens(uid, updated)
                updated
            } else {
                tokens
            }
        }.getOrDefault(tokens)
    }

    suspend fun importWebCookies(rawCookie: String): Result<List<AccountEntity>> = runCatching {
        val map = parseCookieString(rawCookie)
        val tokens = AccountTokens(
            aid = map["ltuid_v2"] ?: map["account_id_v2"] ?: map["ltuid"] ?: map["account_id"].orEmpty(),
            mid = map["ltmid_v2"] ?: map["account_mid_v2"].orEmpty(),
            ltokenV2 = map["ltoken_v2"].orEmpty(),
            cookieTokenV2 = map["cookie_token_v2"].orEmpty(),
            ltoken = map["ltoken"].orEmpty(),
            cookieToken = map["cookie_token"].orEmpty()
        )
        if (!tokens.hasWebCookie()) {
            error("未检测到有效登录 Cookie，请确认已在页面内完成登录")
        }
        val deviceId = tokenVault.getOrCreateDeviceId()
        val fp = getOrRegisterDeviceFp()
        val roles = passportService.getBoundGenshinRoles(
            tokens = tokens,
            deviceId = deviceId,
            deviceFp = fp,
            saltConfig = tokenVault.getSaltConfig()
        )
        if (roles.isEmpty()) {
            error("未找到绑定的国服原神角色")
        }
        val saved = roles.mapIndexed { idx, role ->
            // Preserve existing stoken if present for the same UID
            val existing = tokenVault.getTokens(role.gameUid)
            val merged = if (existing?.hasStoken() == true) {
                existing.copy(
                    ltokenV2 = tokens.ltokenV2.ifBlank { existing.ltokenV2 },
                    cookieTokenV2 = tokens.cookieTokenV2.ifBlank { existing.cookieTokenV2 },
                    ltoken = tokens.ltoken.ifBlank { existing.ltoken },
                    cookieToken = tokens.cookieToken.ifBlank { existing.cookieToken }
                )
            } else tokens
            tokenVault.saveTokens(role.gameUid, merged)
            val entity = AccountEntity(
                uid = role.gameUid,
                region = role.region,
                nickname = role.nickname,
                level = role.level,
                mid = merged.mid,
                aid = merged.aid,
                authMode = if (merged.hasStoken()) "STOKEN" else "COOKIE",
                isActive = idx == 0,
                updatedAt = System.currentTimeMillis()
            )
            accountDao.upsert(entity)
            entity
        }
        accountDao.setActiveAccount(saved.first().uid)
        saved
    }

    suspend fun addUidOnly(uidInput: String): Result<AccountEntity> = runCatching {
        val uid = uidInput.trim()
        require(uid.matches(Regex("""^\d{9,10}$"""))) { "请输入 9~10 位数字 UID" }
        val existing = accountDao.getAccount(uid)
        if (existing != null) {
            accountDao.setActiveAccount(uid)
            return@runCatching existing.copy(isActive = true)
        }
        val entity = AccountEntity(
            uid = uid,
            region = MetadataStore.inferRegionFromUid(uid),
            nickname = "UID $uid",
            authMode = "UID_ONLY",
            isActive = true,
            updatedAt = System.currentTimeMillis()
        )
        accountDao.upsert(entity)
        accountDao.setActiveAccount(uid)
        entity
    }

    suspend fun switchAccount(uid: String) {
        accountDao.setActiveAccount(uid)
    }

    suspend fun removeAccount(uid: String) {
        tokenVault.deleteTokens(uid)
        accountDao.deleteAccount(uid)
        val remaining = accountDao.getActiveAccount()
        if (remaining == null) {
            // Leave active state empty; UI prompts adding an account
        }
    }

    private fun parseCookieString(raw: String): Map<String, String> =
        raw.split(";")
            .mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) null
                else part.substring(0, idx).trim() to part.substring(idx + 1).trim()
            }
            .toMap()
}
