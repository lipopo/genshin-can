package com.teyvat.companion

import com.teyvat.companion.core.network.NetworkClient
import com.teyvat.companion.data.api.EnkaResponse
import org.junit.Assert.assertEquals
import org.junit.Test

class EnkaParserTest {

    @Test
    fun parsesEnkaShowcaseWeaponAndReliquary() {
        val sampleJson = """
            {
              "uid": "100000001",
              "ttl": 60,
              "playerInfo": {
                "nickname": "旅行者",
                "level": 60,
                "worldLevel": 9,
                "finishAchievementNum": 1200,
                "towerFloorIndex": 12,
                "towerLevelIndex": 3
              },
              "avatarInfoList": [
                {
                  "avatarId": 10000089,
                  "propMap": {
                    "4001": {"type": 4001, "ival": "90", "val": "90"},
                    "1002": {"type": 1002, "ival": "6", "val": "6"}
                  },
                  "talentIdList": [891, 892],
                  "fightPropMap": {
                    "2000": 40500.0,
                    "2001": 1250.0,
                    "20": 0.78,
                    "22": 1.85,
                    "23": 1.62
                  },
                  "fetterInfo": {"expLevel": 10},
                  "equipList": [
                    {
                      "itemId": 11513,
                      "weapon": {
                        "level": 90,
                        "promoteLevel": 6,
                        "affixMap": {"111513": 4}
                      },
                      "flat": {
                        "nameTextMapHash": "123456",
                        "rankLevel": 5,
                        "itemType": "ITEM_WEAPON",
                        "icon": "UI_EquipIcon_Sword_Regalis",
                        "weaponStats": [
                          {"appendPropId": "FIGHT_PROP_BASE_ATTACK", "statValue": 542.0},
                          {"appendPropId": "FIGHT_PROP_CRITICAL_HURT", "statValue": 88.2}
                        ]
                      }
                    },
                    {
                      "itemId": 32544,
                      "reliquary": {
                        "level": 21,
                        "mainPropId": 14001,
                        "appendPropIdList": [501204, 501224]
                      },
                      "flat": {
                        "nameTextMapHash": "999",
                        "setNameTextHashMap": "888",
                        "rankLevel": 5,
                        "itemType": "ITEM_RELIQUARY",
                        "equipType": "EQUIP_BRACER",
                        "icon": "UI_RelicIcon_15032_4",
                        "reliquaryMainstat": {"mainPropId": "FIGHT_PROP_HP", "statValue": 4780.0},
                        "reliquarySubstats": [
                          {"appendPropId": "FIGHT_PROP_CRITICAL", "statValue": 10.5},
                          {"appendPropId": "FIGHT_PROP_CRITICAL_HURT", "statValue": 21.0}
                        ]
                      }
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val resp = NetworkClient.json.decodeFromString<EnkaResponse>(sampleJson)
        assertEquals("旅行者", resp.playerInfo?.nickname)
        assertEquals(60, resp.ttl)
        assertEquals(1, resp.avatarInfoList.size)

        val av = resp.avatarInfoList.first()
        assertEquals(10000089, av.avatarId)
        assertEquals("90", av.propMap["4001"]?.value)
        assertEquals(2, av.talentIdList.size)
        assertEquals(0.78, av.fightPropMap["20"]!!, 0.0001)

        val weapon = av.equipList.first { it.flat?.itemType == "ITEM_WEAPON" }
        assertEquals(90, weapon.weapon?.level)
        // affixMap value 4 corresponds to refinement 5
        assertEquals(4, weapon.weapon?.affixMap?.values?.first())
        assertEquals(542.0, weapon.flat?.weaponStats?.first()?.statValue!!, 0.01)

        val artifact = av.equipList.first { it.flat?.itemType == "ITEM_RELIQUARY" }
        assertEquals(21, artifact.reliquary?.level) // +20 in game
        assertEquals(2, artifact.flat?.reliquarySubstats?.size)
    }
}
