package com.teyvat.companion.data.repository

import android.util.Log
import com.teyvat.companion.core.storage.MetadataStore
import com.teyvat.companion.core.storage.TokenVault
import com.teyvat.companion.data.api.ArtifactSnapshot
import com.teyvat.companion.data.api.CaptchaRequiredException
import com.teyvat.companion.data.api.EnkaAvatarInfo
import com.teyvat.companion.data.api.EnkaService
import com.teyvat.companion.data.api.GameRecordService
import com.teyvat.companion.data.api.MihoyoApiException
import com.teyvat.companion.data.api.MiyousheCharacterDetailItem
import com.teyvat.companion.data.api.MiyoushePropertyInfo
import com.teyvat.companion.data.api.StatEntry
import com.teyvat.companion.data.api.WeaponSnapshot
import com.teyvat.companion.data.db.AccountDao
import com.teyvat.companion.data.db.AccountEntity
import com.teyvat.companion.data.db.CharacterDao
import com.teyvat.companion.data.db.CharacterEntity
import com.teyvat.companion.domain.ArtifactScorer
import com.teyvat.companion.domain.ScorePreset
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class CharacterRepository(
    private val enkaService: EnkaService,
    private val gameRecordService: GameRecordService,
    private val authRepository: AuthRepository,
    private val characterDao: CharacterDao,
    private val accountDao: AccountDao,
    private val tokenVault: TokenVault,
    private val metadataStore: MetadataStore,
    private val json: Json
) {
    fun observeCharacters(uid: String): Flow<List<CharacterEntity>> = characterDao.observeByUid(uid)

    suspend fun syncMiyousheCharacters(
        account: AccountEntity,
        onProgress: (String) -> Unit = {}
    ): Result<Int> = runCatching {
        var tokens = authRepository.refreshWebCookiesIfNeeded(account.uid)
            ?: error("当前账号未登录米游社，可先点「刷新展柜 (Enka)」免登录查询")
        if (!tokens.hasWebCookie()) {
            error("缺少米游社 Cookie，请重新登录")
        }
        val fp = authRepository.getOrRegisterDeviceFp()
        val deviceId = tokenVault.getOrCreateDeviceId()
        val saltConfig = tokenVault.getSaltConfig()
        onProgress("正在拉取米游社角色列表...")
        val data = try {
            gameRecordService.fetchCharacters(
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
                tokens = refreshed
                gameRecordService.fetchCharacters(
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
        val avatars = data.allAvatars()

        // Fetch full relic & stat details in batches of 16 via /character/detail
        val detailById = HashMap<Int, MiyousheCharacterDetailItem>(avatars.size)
        val propNameMap = HashMap<Int, String>()
        val batches = avatars.map { it.id }.filter { it > 0 }.chunked(16)
        batches.forEachIndexed { idx, batchIds ->
            onProgress("正在同步角色圣遗物详情 (${idx + 1}/${batches.size})...")
            val detailResp = runCatching {
                gameRecordService.fetchCharacterDetails(
                    tokens = tokens,
                    uid = account.uid,
                    region = account.region,
                    characterIds = batchIds,
                    deviceId = deviceId,
                    deviceFp = fp,
                    saltConfig = saltConfig
                )
            }
            detailResp.onSuccess { d ->
                d.propertyMap.values.forEach { info ->
                    if (info.propertyType > 0 && info.name.isNotBlank()) {
                        propNameMap[info.propertyType] = info.name
                    }
                }
                d.list.forEach { item ->
                    val cid = item.base?.id ?: 0
                    if (cid > 0) detailById[cid] = item
                }
            }.onFailure { err ->
                if (err is CaptchaRequiredException) throw err
                Log.w("TeyvatRecord", "character/detail batch ${idx + 1} failed: ${err.message}")
            }
            if (idx + 1 < batches.size) delay(200L)
        }

        val entities = avatars.map { av ->
            val existing = characterDao.getById(account.uid, av.id)
            val detail = detailById[av.id]
            val effectiveWeapon = detail?.weapon ?: av.weapon
            val weaponSnap = effectiveWeapon?.let {
                WeaponSnapshot(
                    itemId = it.id,
                    name = it.name,
                    iconUrl = it.icon,
                    rarity = it.rarity,
                    level = it.level,
                    promoteLevel = it.promoteLevel,
                    refinement = it.affixLevel
                )
            }

            val detailArtifacts = detail?.relics.orEmpty().map { r ->
                val mainPropType = r.mainProperty?.propertyType ?: 0
                val mainKey = mapMiyoushePropType(mainPropType)
                val mainValStr = r.mainProperty?.rawValue().orEmpty()
                val mainVal = parseNumericProp(mainValStr)
                val subs = r.subPropertyList.map { st ->
                    val subKey = mapMiyoushePropType(st.propertyType)
                    val subValStr = st.rawValue()
                    val isPct = subValStr.trim().endsWith("%") || MetadataStore.isPercentProp(subKey)
                    StatEntry(
                        propId = subKey,
                        name = propNameMap[st.propertyType] ?: MetadataStore.propName(subKey),
                        value = parseNumericProp(subValStr),
                        isPercent = isPct
                    )
                }
                val pieceScore = ArtifactScorer.scorePiece(subs, ScorePreset.CRIT_ATK)
                ArtifactSnapshot(
                    slot = r.pos.toString(),
                    slotName = r.posName.ifBlank { slotNameByPos(r.pos) },
                    name = r.name,
                    setName = r.set?.name.orEmpty(),
                    iconUrl = r.icon,
                    rarity = r.rarity,
                    level = r.level,
                    mainPropId = mainKey,
                    mainPropName = propNameMap[mainPropType] ?: MetadataStore.propName(mainKey),
                    mainValue = mainVal,
                    substats = subs,
                    score = pieceScore
                )
            }

            val legacyArtifacts = av.reliquaries.map { r ->
                ArtifactSnapshot(
                    slot = r.pos.toString(),
                    slotName = r.posName.ifBlank { slotNameByPos(r.pos) },
                    name = r.name,
                    setName = r.set?.name.orEmpty(),
                    iconUrl = r.icon,
                    rarity = r.rarity,
                    level = r.level
                )
            }

            val detailFightProps = LinkedHashMap<String, Double>()
            detail?.selectedProperties.orEmpty().forEach { sp ->
                val raw = sp.final.trim()
                val num = parseNumericProp(raw)
                val normalized = if (raw.endsWith("%")) num / 100.0 else num
                if (sp.propertyType > 0) {
                    detailFightProps[sp.propertyType.toString()] = normalized
                }
            }

            val hasDetailRelics = detailArtifacts.isNotEmpty()
            val detailScore = if (hasDetailRelics) ArtifactScorer.scoreSet(detailArtifacts, ScorePreset.CRIT_ATK) else null
            // Keep Enka data only if we didn't get richer detail data
            val keepEnka = existing?.source == "ENKA" && !hasDetailRelics
            val finalArtifactsJson = when {
                hasDetailRelics -> json.encodeToString(detailArtifacts)
                keepEnka -> existing!!.artifactsJson
                legacyArtifacts.isNotEmpty() -> json.encodeToString(legacyArtifacts)
                else -> existing?.artifactsJson ?: "[]"
            }
            val finalFightPropsJson = when {
                detailFightProps.isNotEmpty() -> json.encodeToString(detailFightProps)
                keepEnka -> existing!!.fightPropsJson
                else -> existing?.fightPropsJson ?: "{}"
            }

            CharacterEntity(
                uid = account.uid,
                avatarId = av.id,
                name = av.name,
                element = MetadataStore.elementName(av.element),
                rarity = av.rarity,
                iconUrl = av.icon.ifBlank { av.image },
                level = av.level,
                ascension = existing?.ascension ?: 0,
                fetter = av.fetter,
                constellation = av.activedConstellationNum,
                costumeId = av.costumes.firstOrNull()?.id ?: existing?.costumeId,
                skillLevelsJson = existing?.skillLevelsJson ?: "{}",
                weaponJson = weaponSnap?.let { json.encodeToString(it) } ?: "{}",
                weaponId = effectiveWeapon?.id ?: 0,
                weaponName = effectiveWeapon?.name.orEmpty(),
                weaponLevel = effectiveWeapon?.level ?: 1,
                weaponRefinement = effectiveWeapon?.affixLevel ?: 1,
                artifactsJson = finalArtifactsJson,
                fightPropsJson = finalFightPropsJson,
                artifactScore = detailScore?.totalScore ?: if (keepEnka) existing!!.artifactScore else 0.0,
                artifactGrade = detailScore?.grade ?: if (keepEnka) existing!!.artifactGrade else "",
                source = if (keepEnka) "ENKA" else "MIYOUSHE",
                updatedAt = System.currentTimeMillis()
            )
        }
        characterDao.upsertAll(entities)
        entities.size
    }

    suspend fun syncEnkaShowcase(
        uid: String,
        forceIgnoreTtl: Boolean = false
    ): Result<Int> = runCatching {
        val account = accountDao.getAccount(uid)
        val now = System.currentTimeMillis()
        if (!forceIgnoreTtl && account != null && account.enkaNextRefreshAt > now) {
            val waitSec = ((account.enkaNextRefreshAt - now) / 1000L).coerceAtLeast(1L)
            error("Enka 展柜冷却中，请等待 ${waitSec} 秒后再刷新")
        }
        if (!metadataStore.hasCachedMetadata()) {
            // Best effort download for names & icons; still works offline with fallback names
            metadataStore.refreshFromEnka()
        }
        val resp = enkaService.fetchShowcase(uid)
        val ttlSec = resp.ttl.coerceAtLeast(30)
        accountDao.updateEnkaRefreshAt(uid, now + ttlSec * 1000L)
        resp.playerInfo?.let { info ->
            if (account != null) {
                accountDao.upsert(
                    account.copy(
                        nickname = info.nickname.ifBlank { account.nickname },
                        level = if (info.level > 0) info.level else account.level,
                        enkaNextRefreshAt = now + ttlSec * 1000L,
                        updatedAt = now
                    )
                )
            }
        }
        if (resp.avatarInfoList.isEmpty()) {
            error("展柜中没有可读取的角色详情，请在游戏内开启「展示角色详情」后稍等几分钟再试")
        }
        val entities = resp.avatarInfoList.map { av ->
            mapEnkaAvatar(uid, av, characterDao.getById(uid, av.avatarId))
        }
        characterDao.upsertAll(entities)
        entities.size
    }

    internal fun mapEnkaAvatar(
        uid: String,
        av: EnkaAvatarInfo,
        existing: CharacterEntity?
    ): CharacterEntity {
        val level = av.propMap["4001"]?.value?.toIntOrNull() ?: existing?.level ?: 1
        val ascension = av.propMap["1002"]?.value?.toIntOrNull() ?: 0
        val fetter = av.fetterInfo?.expLevel ?: existing?.fetter ?: 1
        val constellation = av.talentIdList.size

        val weaponEquip = av.equipList.firstOrNull { it.flat?.itemType == "ITEM_WEAPON" }
        val weaponSnap = weaponEquip?.let { eq ->
            val flat = eq.flat
            val refinement = (eq.weapon?.affixMap?.values?.firstOrNull() ?: 0) + 1
            val stats = flat?.weaponStats.orEmpty().map { st ->
                val key = st.propKey
                StatEntry(
                    propId = key,
                    name = MetadataStore.propName(key),
                    value = st.statValue,
                    isPercent = MetadataStore.isPercentProp(key)
                )
            }
            WeaponSnapshot(
                itemId = eq.itemId,
                name = metadataStore.resolveLoc(flat?.nameTextMapHash, "武器#${eq.itemId}"),
                iconUrl = MetadataStore.iconUrlFromName(flat?.icon),
                rarity = flat?.rankLevel ?: 4,
                level = eq.weapon?.level ?: 1,
                promoteLevel = eq.weapon?.promoteLevel ?: 0,
                refinement = refinement,
                stats = stats
            )
        }

        val artifactsRaw = av.equipList
            .filter { it.flat?.itemType == "ITEM_RELIQUARY" }
            .map { eq ->
                val flat = eq.flat
                val mainKey = flat?.reliquaryMainstat?.propKey.orEmpty()
                val subs = flat?.reliquarySubstats.orEmpty().map { st ->
                    val key = st.propKey
                    StatEntry(
                        propId = key,
                        name = MetadataStore.propName(key),
                        value = st.statValue,
                        isPercent = MetadataStore.isPercentProp(key)
                    )
                }
                val pieceScore = ArtifactScorer.scorePiece(subs, ScorePreset.CRIT_ATK)
                val slot = flat?.equipType.orEmpty()
                ArtifactSnapshot(
                    slot = slot,
                    slotName = MetadataStore.equipSlotName(slot),
                    name = metadataStore.resolveLoc(flat?.nameTextMapHash, "圣遗物#${eq.itemId}"),
                    setName = metadataStore.resolveLoc(flat?.setNameTextMapHash),
                    iconUrl = MetadataStore.iconUrlFromName(flat?.icon),
                    rarity = flat?.rankLevel ?: 5,
                    level = ((eq.reliquary?.level ?: 1) - 1).coerceAtLeast(0),
                    mainPropId = mainKey,
                    mainPropName = MetadataStore.propName(mainKey),
                    mainValue = flat?.reliquaryMainstat?.statValue ?: 0.0,
                    substats = subs,
                    score = pieceScore
                )
            }

        val scoreResult = ArtifactScorer.scoreSet(artifactsRaw, ScorePreset.CRIT_ATK)
        val iconUrl = existing?.iconUrl?.ifBlank { metadataStore.resolveCharacterIcon(av.avatarId) }
            ?: metadataStore.resolveCharacterIcon(av.avatarId)

        return CharacterEntity(
            uid = uid,
            avatarId = av.avatarId,
            name = metadataStore.resolveCharacterName(av.avatarId, existing?.name.orEmpty()),
            element = metadataStore.resolveCharacterElement(av.avatarId, existing?.element.orEmpty()),
            rarity = existing?.rarity ?: 5,
            iconUrl = iconUrl,
            level = level,
            ascension = ascension,
            fetter = fetter,
            constellation = constellation,
            costumeId = av.costumeId ?: existing?.costumeId,
            skillLevelsJson = json.encodeToString(av.skillLevelMap),
            weaponJson = weaponSnap?.let { json.encodeToString(it) } ?: existing?.weaponJson ?: "{}",
            weaponId = weaponSnap?.itemId ?: existing?.weaponId ?: 0,
            weaponName = weaponSnap?.name ?: existing?.weaponName.orEmpty(),
            weaponLevel = weaponSnap?.level ?: existing?.weaponLevel ?: 1,
            weaponRefinement = weaponSnap?.refinement ?: existing?.weaponRefinement ?: 1,
            artifactsJson = json.encodeToString(artifactsRaw),
            fightPropsJson = json.encodeToString(av.fightPropMap),
            artifactScore = scoreResult.totalScore,
            artifactGrade = scoreResult.grade,
            source = "ENKA",
            updatedAt = System.currentTimeMillis()
        )
    }

    private fun parseNumericProp(raw: String): Double =
        raw.trim().removeSuffix("%").replace(",", "").toDoubleOrNull() ?: 0.0

    private fun slotNameByPos(pos: Int): String = when (pos) {
        1 -> "生之花"
        2 -> "死之羽"
        3 -> "时之沙"
        4 -> "空之杯"
        5 -> "理之冠"
        else -> "圣遗物"
    }

    private fun mapMiyoushePropType(propType: Int): String = when (propType) {
        1 -> "FIGHT_PROP_BASE_HP"
        2 -> "FIGHT_PROP_HP"
        3 -> "FIGHT_PROP_HP_PERCENT"
        4 -> "FIGHT_PROP_BASE_ATTACK"
        5 -> "FIGHT_PROP_ATTACK"
        6 -> "FIGHT_PROP_ATTACK_PERCENT"
        7 -> "FIGHT_PROP_BASE_DEFENSE"
        8 -> "FIGHT_PROP_DEFENSE"
        9 -> "FIGHT_PROP_DEFENSE_PERCENT"
        20 -> "FIGHT_PROP_CRITICAL"
        22 -> "FIGHT_PROP_CRITICAL_HURT"
        23 -> "FIGHT_PROP_CHARGE_EFFICIENCY"
        26 -> "FIGHT_PROP_HEAL_ADD"
        28 -> "FIGHT_PROP_ELEMENT_MASTERY"
        30 -> "FIGHT_PROP_PHYSICAL_ADD_HURT"
        40 -> "FIGHT_PROP_FIRE_ADD_HURT"
        41 -> "FIGHT_PROP_ELEC_ADD_HURT"
        42 -> "FIGHT_PROP_WATER_ADD_HURT"
        43 -> "FIGHT_PROP_GRASS_ADD_HURT"
        44 -> "FIGHT_PROP_WIND_ADD_HURT"
        45 -> "FIGHT_PROP_ROCK_ADD_HURT"
        46 -> "FIGHT_PROP_ICE_ADD_HURT"
        else -> propType.toString()
    }
}
