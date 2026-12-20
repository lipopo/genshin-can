package com.teyvat.companion.core.crypto

import kotlinx.serialization.Serializable

/**
 * Editable MiHoYo BBS app version and DS salt configuration.
 * Defaults match UIGF-org/mihoyo-api-collect verified values for miHoYo BBS 2.71.1.
 */
@Serializable
data class SaltConfig(
    val appVersion: String = "2.71.1",
    val saltK2: String = "rtvTthKxEyreVXQCnhluFgLXPOFKPHlA",
    val saltLK2: String = "EJncUPGnOHajenjLhBOsdpwEMZmiCmQX",
    val salt4X: String = "xV8v4Qu54lUKrEYFZkJhB8cuOh9Asafs",
    val salt6X: String = "t0qEgfub6cvueAPgR5m9aQWWVciEer7v",
    val saltProd: String = "JwYDpKvLj6MrMqqYU6jTKF17KNO2PXoS",
    val mihoyoAppId: String = "bll8iq97cem8"
)
