package com.teyvat.companion.data.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class MihoyoResp<T>(
    val retcode: Int = -1,
    val message: String = "",
    val data: T? = null
)

// --- QR Login (GameToken flow) ---
@Serializable
data class QrFetchReq(
    @SerialName("app_id") val appId: String = "4",
    val device: String
)

@Serializable
data class QrFetchData(
    val url: String = ""
)

@Serializable
data class QrQueryReq(
    @SerialName("app_id") val appId: String = "4",
    val device: String,
    val ticket: String
)

@Serializable
data class QrQueryData(
    val stat: String = "",
    val payload: QrPayload? = null
)

@Serializable
data class QrPayload(
    val proto: String = "",
    val raw: String = "",
    val ext: String = ""
)

@Serializable
data class QrRawAccount(
    val uid: String = "",
    val token: String = ""
)

// --- Passport App QR Login (ma-cn-passport) ---
@Serializable
data class PassportQrCreateData(
    val url: String = "",
    val ticket: String = ""
)

@Serializable
data class PassportQrQueryReq(
    val ticket: String
)

@Serializable
data class PassportQrQueryData(
    val status: String = "",
    val tokens: List<TokenValue> = emptyList(),
    @SerialName("user_info") val userInfo: TokenUserInfo? = null
)

// --- Token Exchange ---
@Serializable
data class GetTokenByGameTokenReq(
    @SerialName("account_id") val accountId: Long,
    @SerialName("game_token") val gameToken: String
)

@Serializable
data class TokenValue(
    @SerialName("token_type") val tokenType: Int = 0,
    val token: String = ""
)

@Serializable
data class TokenUserInfo(
    val aid: String = "",
    val mid: String = ""
)

@Serializable
data class TokenByGameTokenData(
    val token: TokenValue? = null,
    @SerialName("user_info") val userInfo: TokenUserInfo? = null
)

@Serializable
data class ExchangeTokenReq(
    @SerialName("dst_token_type") val dstTokenType: Int,
    @SerialName("src_token") val srcToken: TokenValue,
    val mid: String
)

@Serializable
data class ExchangeTokenData(
    val token: TokenValue? = null,
    @SerialName("user_info") val userInfo: TokenUserInfo? = null,
    // Some variants return flat fields
    val ltoken: String = "",
    @SerialName("cookie_token") val cookieToken: String = ""
)

@Serializable
data class CookieAccountInfoData(
    val uid: String = "",
    @SerialName("cookie_token") val cookieToken: String = ""
)

@Serializable
data class LTokenData(
    val ltoken: String = ""
)

// --- Device Fingerprint ---
@Serializable
data class DeviceFpReq(
    @SerialName("device_id") val deviceId: String,
    @SerialName("seed_id") val seedId: String,
    @SerialName("seed_time") val seedTime: String,
    val platform: String = "2",
    @SerialName("device_fp") val deviceFp: String = "38d7efe8b7f79",
    @SerialName("app_name") val appName: String = "bbs_cn",
    @SerialName("ext_fields") val extFields: String,
    @SerialName("bbs_device_id") val bbsDeviceId: String
)

@Serializable
data class DeviceFpData(
    @SerialName("device_fp") val deviceFp: String = "",
    val code: Int = 0,
    val msg: String = ""
)

// --- Binding & GenAuthKey ---
@Serializable
data class UserGameRolesData(
    val list: List<GameRoleItem> = emptyList()
)

@Serializable
data class GameRoleItem(
    @SerialName("game_biz") val gameBiz: String = "",
    val region: String = "",
    @SerialName("game_uid") val gameUid: String = "",
    val nickname: String = "",
    val level: Int = 0,
    @SerialName("is_chosen") val isChosen: Boolean = false,
    @SerialName("region_name") val regionName: String = ""
)

@Serializable
data class GenAuthKeyReq(
    @SerialName("auth_appid") val authAppId: String = "webview_gacha",
    @SerialName("game_biz") val gameBiz: String = "hk4e_cn",
    @SerialName("game_uid") val gameUid: Long,
    val region: String
)

@Serializable
data class GenAuthKeyData(
    @SerialName("authkey_ver") val authkeyVer: Int = 1,
    @SerialName("sign_type") val signType: Int = 2,
    val authkey: String = ""
)

// --- Gacha Log ---
@Serializable
data class GachaLogData(
    val page: String = "1",
    val size: String = "20",
    val total: String = "0",
    val list: List<GachaLogItem> = emptyList(),
    val region: String = ""
)

@Serializable
data class GachaLogItem(
    val uid: String = "",
    @SerialName("gacha_type") val gachaType: String = "",
    @SerialName("item_id") val itemId: String = "",
    val count: String = "1",
    val time: String = "",
    val name: String = "",
    val lang: String = "zh-cn",
    @SerialName("item_type") val itemType: String = "",
    @SerialName("rank_type") val rankType: String = "3",
    val id: String = ""
)

// --- MiHoYo BBS Character ---
@Serializable
data class CharacterReq(
    @SerialName("role_id") val roleId: String,
    val server: String
)

@Serializable
data class CharacterDetailReq(
    @SerialName("role_id") val roleId: String,
    val server: String,
    @SerialName("character_ids") val characterIds: List<Int>
)

@Serializable
data class MiyousheCharacterDetailData(
    val list: List<MiyousheCharacterDetailItem> = emptyList(),
    @SerialName("property_map") val propertyMap: Map<String, MiyoushePropertyInfo> = emptyMap()
)

@Serializable
data class MiyousheCharacterDetailItem(
    val base: MiyousheAvatar? = null,
    val weapon: MiyousheWeapon? = null,
    val relics: List<MiyousheDetailRelic> = emptyList(),
    @SerialName("selected_properties") val selectedProperties: List<MiyousheSelectedProperty> = emptyList()
)

@Serializable
data class MiyousheDetailRelic(
    val id: Int = 0,
    val name: String = "",
    val icon: String = "",
    val pos: Int = 0,
    @SerialName("pos_name") val posName: String = "",
    val rarity: Int = 5,
    val level: Int = 0,
    val set: MiyousheReliquarySet? = null,
    @SerialName("main_property") val mainProperty: MiyoushePropertyValue? = null,
    @SerialName("sub_property_list") val subPropertyList: List<MiyoushePropertyValue> = emptyList()
)

@Serializable
data class MiyoushePropertyValue(
    @SerialName("property_type") val propertyType: Int = 0,
    val value: String = "",
    @SerialName("val") val legacyVal: String = "",
    val times: Int = 0
) {
    fun rawValue(): String = value.ifBlank { legacyVal }
}

@Serializable
data class MiyousheSelectedProperty(
    @SerialName("property_type") val propertyType: Int = 0,
    val base: String = "",
    val add: String = "",
    val final: String = ""
)

@Serializable
data class MiyoushePropertyInfo(
    @SerialName("property_type") val propertyType: Int = 0,
    val name: String = ""
)

@Serializable
data class MiyousheCharacterData(
    val avatars: List<MiyousheAvatar> = emptyList(),
    val list: List<MiyousheAvatar> = emptyList()
) {
    fun allAvatars(): List<MiyousheAvatar> = avatars.ifEmpty { list }
}

@Serializable
data class MiyousheAvatar(
    val id: Int = 0,
    val image: String = "",
    val icon: String = "",
    val name: String = "",
    val element: String = "",
    val fetter: Int = 0,
    val level: Int = 1,
    val rarity: Int = 4,
    val weapon: MiyousheWeapon? = null,
    val reliquaries: List<MiyousheReliquary> = emptyList(),
    val constellations: List<MiyousheConstellation> = emptyList(),
    @SerialName("actived_constellation_num") val activedConstellationNum: Int = 0,
    val costumes: List<MiyousheCostume> = emptyList()
)

@Serializable
data class MiyousheWeapon(
    val id: Int = 0,
    val name: String = "",
    val icon: String = "",
    val type: Int = 0,
    val rarity: Int = 1,
    val level: Int = 1,
    @SerialName("promote_level") val promoteLevel: Int = 0,
    @SerialName("affix_level") val affixLevel: Int = 1
)

@Serializable
data class MiyousheReliquary(
    val id: Int = 0,
    val name: String = "",
    val icon: String = "",
    val pos: Int = 0,
    @SerialName("pos_name") val posName: String = "",
    val rarity: Int = 5,
    val level: Int = 0,
    val set: MiyousheReliquarySet? = null
)

@Serializable
data class MiyousheReliquarySet(
    val id: Int = 0,
    val name: String = ""
)

@Serializable
data class MiyousheConstellation(
    val id: Int = 0,
    @SerialName("is_actived") val isActived: Boolean = false
)

@Serializable
data class MiyousheCostume(
    val id: Int = 0,
    val name: String = ""
)

// --- Spiral Abyss ---
@Serializable
data class SpiralAbyssData(
    @SerialName("schedule_id") val scheduleId: Int = 0,
    @SerialName("start_time") val startTime: String = "0",
    @SerialName("end_time") val endTime: String = "0",
    @SerialName("total_battle_times") val totalBattleTimes: Int = 0,
    @SerialName("total_win_times") val totalWinTimes: Int = 0,
    @SerialName("max_floor") val maxFloor: String = "",
    @SerialName("total_star") val totalStar: Int = 0,
    @SerialName("damage_rank") val damageRank: List<AbyssRankItem> = emptyList(),
    @SerialName("defeat_rank") val defeatRank: List<AbyssRankItem> = emptyList(),
    @SerialName("reveal_rank") val revealRank: List<AbyssRankItem> = emptyList(),
    val floors: List<AbyssFloor> = emptyList()
)

@Serializable
data class AbyssRankItem(
    @SerialName("avatar_id") val avatarId: Int = 0,
    @SerialName("avatar_icon") val avatarIcon: String = "",
    val value: Int = 0,
    val rarity: Int = 5
)

@Serializable
data class AbyssFloor(
    val index: Int = 0,
    val star: Int = 0,
    @SerialName("max_star") val maxStar: Int = 9,
    val levels: List<AbyssLevel> = emptyList()
)

@Serializable
data class AbyssLevel(
    val index: Int = 0,
    val star: Int = 0,
    @SerialName("max_star") val maxStar: Int = 3,
    val battles: List<AbyssBattle> = emptyList()
)

@Serializable
data class AbyssBattle(
    val index: Int = 0,
    val timestamp: String = "0",
    val avatars: List<AbyssAvatar> = emptyList()
)

@Serializable
data class AbyssAvatar(
    val id: Int = 0,
    val icon: String = "",
    val level: Int = 1,
    val rarity: Int = 4
)

// --- Daily Note (Real-time Resin) ---
@Serializable
data class DailyNoteData(
    @SerialName("current_resin") val currentResin: Int = 0,
    @SerialName("max_resin") val maxResin: Int = 200,
    @SerialName("resin_recovery_time") val resinRecoveryTime: String = "0",
    @SerialName("finished_task_num") val finishedTaskNum: Int = 0,
    @SerialName("total_task_num") val totalTaskNum: Int = 4,
    @SerialName("is_extra_task_reward_received") val isExtraTaskRewardReceived: Boolean = false,
    @SerialName("remain_resin_discount_num") val remainResinDiscountNum: Int = 3,
    @SerialName("resin_discount_num_limit") val resinDiscountNumLimit: Int = 3,
    @SerialName("current_expedition_num") val currentExpeditionNum: Int = 0,
    @SerialName("max_expedition_num") val maxExpeditionNum: Int = 5,
    @SerialName("current_home_coin") val currentHomeCoin: Int = 0,
    @SerialName("max_home_coin") val maxHomeCoin: Int = 2400,
    @SerialName("home_coin_recovery_time") val homeCoinRecoveryTime: String = "0",
    val expeditions: List<DailyExpedition> = emptyList(),
    val transformer: JsonElement? = null
)

@Serializable
data class DailyExpedition(
    @SerialName("avatar_side_icon") val avatarSideIcon: String = "",
    val status: String = "",
    @SerialName("remained_time") val remainedTime: String = "0"
)
