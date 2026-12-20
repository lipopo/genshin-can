package com.teyvat.companion.data.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class EnkaResponse(
    val playerInfo: EnkaPlayerInfo? = null,
    val avatarInfoList: List<EnkaAvatarInfo> = emptyList(),
    val ttl: Int = 60,
    val uid: String = ""
)

@Serializable
data class EnkaPlayerInfo(
    val nickname: String = "",
    val level: Int = 0,
    val signature: String = "",
    val worldLevel: Int = 0,
    val finishAchievementNum: Int = 0,
    val towerFloorIndex: Int = 0,
    val towerLevelIndex: Int = 0,
    val showAvatarInfoList: List<EnkaShowAvatar> = emptyList()
)

@Serializable
data class EnkaShowAvatar(
    val avatarId: Int = 0,
    val level: Int = 0,
    val costumeId: Int? = null
)

@Serializable
data class EnkaAvatarInfo(
    val avatarId: Int = 0,
    val propMap: Map<String, EnkaPropValue> = emptyMap(),
    val talentIdList: List<Int> = emptyList(),
    val fightPropMap: Map<String, Double> = emptyMap(),
    val skillDepotId: Int = 0,
    val skillLevelMap: Map<String, Int> = emptyMap(),
    val equipList: List<EnkaEquip> = emptyList(),
    val fetterInfo: EnkaFetterInfo? = null,
    val costumeId: Int? = null
)

@Serializable
data class EnkaPropValue(
    val type: Int = 0,
    val ival: String = "0",
    @SerialName("val") val value: String = "0"
)

@Serializable
data class EnkaFetterInfo(
    val expLevel: Int = 1
)

@Serializable
data class EnkaEquip(
    val itemId: Int = 0,
    val weapon: EnkaWeapon? = null,
    val reliquary: EnkaReliquary? = null,
    val flat: EnkaFlat? = null
)

@Serializable
data class EnkaWeapon(
    val level: Int = 1,
    val promoteLevel: Int = 0,
    val affixMap: Map<String, Int> = emptyMap()
)

@Serializable
data class EnkaReliquary(
    val level: Int = 1,
    val mainPropId: Int = 0,
    val appendPropIdList: List<Int> = emptyList()
)

@Serializable
data class EnkaFlat(
    val nameTextMapHash: String = "",
    val setNameTextMapHash: String = "",
    val rankLevel: Int = 0,
    val reliquaryMainstat: EnkaStat? = null,
    val reliquarySubstats: List<EnkaStat> = emptyList(),
    val weaponStats: List<EnkaStat> = emptyList(),
    val itemType: String = "",
    val icon: String = "",
    val equipType: String = ""
)

@Serializable
data class EnkaStat(
    val mainPropId: String = "",
    val appendPropId: String = "",
    val statValue: Double = 0.0
) {
    val propKey: String
        get() = mainPropId.ifBlank { appendPropId }
}

/**
 * Normalized snapshot models persisted as JSON inside Room CharacterEntity
 * so both MiHoYo BBS and Enka showcase data share a uniform UI schema.
 */
@Serializable
data class ArtifactSnapshot(
    val slot: String,
    val slotName: String,
    val name: String,
    val setName: String = "",
    val iconUrl: String = "",
    val rarity: Int = 5,
    val level: Int = 0,
    val mainPropId: String = "",
    val mainPropName: String = "",
    val mainValue: Double = 0.0,
    val substats: List<StatEntry> = emptyList(),
    val score: Double = 0.0
)

@Serializable
data class StatEntry(
    val propId: String,
    val name: String,
    val value: Double,
    val isPercent: Boolean = false
)

@Serializable
data class WeaponSnapshot(
    val itemId: Int,
    val name: String,
    val iconUrl: String = "",
    val rarity: Int = 4,
    val level: Int = 1,
    val promoteLevel: Int = 0,
    val refinement: Int = 1,
    val stats: List<StatEntry> = emptyList()
)
