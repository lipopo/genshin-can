package com.teyvat.companion.data.repository

import com.teyvat.companion.core.storage.MetadataStore
import com.teyvat.companion.core.storage.TokenVault
import com.teyvat.companion.data.api.ArtifactSnapshot
import com.teyvat.companion.data.api.EnkaAvatarInfo
import com.teyvat.companion.data.api.EnkaService
import com.teyvat.companion.data.api.GameRecordService
import com.teyvat.companion.data.api.StatEntry
import com.teyvat.companion.data.api.WeaponSnapshot
import com.teyvat.companion.data.db.AccountDao
import com.teyvat.companion.data.db.AccountEntity
import com.teyvat.companion.data.db.CharacterDao
import com.teyvat.companion.data.db.CharacterEntity
import com.teyvat.companion.domain.ArtifactScorer
import com.teyvat.companion.domain.ScorePreset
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

    suspend fun syncMiyousheCharacters(account: AccountEntity): Result<Int> = runCatching {
        val tokens = authRepository.refreshWebCookiesIfNeeded(account.uid)
            ?: error("当前账号未登录米游社，可先点「刷新展柜 (Enka)」免登录查询")
        if (!tokens.hasWebCookie()) {
            error("缺少米游社 Cookie，请重新登录")
        }
        val fp = authRepository.getOrRegisterDeviceFp()
        val data = gameRecordService.fetchCharacters(
            tokens = tokens,
            uid = account.uid,
            region = account.region,
            deviceId = tokenVault.getOrCreateDeviceId(),
            deviceFp = fp,
            saltConfig = tokenVault.getSaltConfig()
        )
        val entities = data.avatars.map { av ->
            val existing = characterDao.getById(account.uid, av.id)
            val weaponSnap = av.weapon?.let {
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
            val miyousheArtifacts = av.reliquaries.map { r ->
                ArtifactSnapshot(
                    slot = r.pos.toString(),
                    slotName = r.posName,
                    name = r.name,
                    setName = r.set?.name.orEmpty(),
                    iconUrl = r.icon,
                    rarity = r.rarity,
                    level = r.level
                )
            }
            // Keep richer Enka substats & fightProps if already cached for this character
            val keepEnka = existing?.source == "ENKA"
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
                weaponId = av.weapon?.id ?: 0,
                weaponName = av.weapon?.name.orEmpty(),
                weaponLevel = av.weapon?.level ?: 1,
                weaponRefinement = av.weapon?.affixLevel ?: 1,
                artifactsJson = if (keepEnka) existing!!.artifactsJson else json.encodeToString(miyousheArtifacts),
                fightPropsJson = if (keepEnka) existing!!.fightPropsJson else "{}",
                artifactScore = if (keepEnka) existing!!.artifactScore else 0.0,
                artifactGrade = if (keepEnka) existing!!.artifactGrade else "",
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
}
