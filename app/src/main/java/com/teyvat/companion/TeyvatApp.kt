package com.teyvat.companion

import android.app.Application
import com.teyvat.companion.core.shizuku.StallModel
import com.teyvat.companion.core.network.NetworkClient
import com.teyvat.companion.core.storage.MetadataStore
import com.teyvat.companion.core.storage.TokenVault
import com.teyvat.companion.data.api.EnkaService
import com.teyvat.companion.data.api.GachaService
import com.teyvat.companion.data.api.GameRecordService
import com.teyvat.companion.data.api.PassportService
import com.teyvat.companion.data.db.AppDatabase
import com.teyvat.companion.data.repository.AbyssRepository
import com.teyvat.companion.data.repository.AuthRepository
import com.teyvat.companion.data.repository.CharacterRepository
import com.teyvat.companion.data.repository.GachaRepository
import com.teyvat.companion.core.shizuku.AgentWorkflowBrain
import com.teyvat.companion.core.shizuku.GatherMotionCalibration
import com.teyvat.companion.core.shizuku.GatherSpatialPerception
import com.teyvat.companion.core.shizuku.GenshinFrameFeatureExtractor
import com.teyvat.companion.core.shizuku.JevUnifiedMoENet
import com.teyvat.companion.core.shizuku.ShizukuManager
import com.teyvat.companion.data.repository.Model3DRepository
import com.teyvat.companion.data.repository.ShizukuAutomationRepository
import com.teyvat.companion.data.repository.VoiceRepository

class AppContainer(app: Application) {
    val json = NetworkClient.json
    val httpClient = NetworkClient.httpClient

    val tokenVault = TokenVault(app, json)
    val metadataStore = MetadataStore(app, httpClient, json)
    val database = AppDatabase.getInstance(app)

    val passportService = PassportService(httpClient, json)
    val gachaService = GachaService(httpClient, json)
    val gameRecordService = GameRecordService(httpClient, json)
    val enkaService = EnkaService(httpClient, json)

    val authRepository = AuthRepository(passportService, database.accountDao(), tokenVault)
    val gachaRepository = GachaRepository(
        gachaService = gachaService,
        passportService = passportService,
        gachaDao = database.gachaDao(),
        accountDao = database.accountDao(),
        tokenVault = tokenVault,
        json = json
    )
    val characterRepository = CharacterRepository(
        enkaService = enkaService,
        gameRecordService = gameRecordService,
        authRepository = authRepository,
        characterDao = database.characterDao(),
        accountDao = database.accountDao(),
        tokenVault = tokenVault,
        metadataStore = metadataStore,
        json = json
    )
    val abyssRepository = AbyssRepository(
        gameRecordService = gameRecordService,
        authRepository = authRepository,
        abyssDao = database.abyssDao(),
        tokenVault = tokenVault,
        json = json
    )
    val model3DRepository = Model3DRepository(
        context = app,
        httpClient = httpClient,
        json = json
    )
    val voiceRepository = VoiceRepository(
        context = app,
        httpClient = httpClient,
        json = json
    )
    val shizukuManager = ShizukuManager(app)
    val shizukuRepository = ShizukuAutomationRepository(
        context = app,
        executor = shizukuManager,
        modelDropDir = model3DRepository.dropImportDir
    )
    val agentWorkflowBrain = AgentWorkflowBrain(
        executor = shizukuManager,
        featureExtractor = GenshinFrameFeatureExtractor(),
        traversalPolicyProvider = {
            requireNotNull(shizukuRepository.getOrLoadJevPolicyPublic()) {
                "内置 Jev 决策模型缺失"
            }
        },
        visual3dNetProvider = { shizukuRepository.getOrLoadVisual3dNet() },
        navPlannerProvider = { shizukuRepository.getOrLoadNavigationPlanner() },
        minimapLocalizerProvider = { shizukuRepository.getOrLoadMinimapLocalizer() },
        stallModel = app.assets.open(StallModel.ASSET).bufferedReader().use { StallModel.load(it.readText()) },
        motionCalibrationProvider = {
            runCatching {
                app.assets.open(GatherMotionCalibration.ASSET_PATH).bufferedReader().use {
                    GatherMotionCalibration.fromJson(it.readText())
                }
            }.getOrDefault(GatherMotionCalibration())
        },
        spatialPerceptionProvider = {
            GatherSpatialPerception.loadFromAssetsOrNull(app)
        },
        unifiedMoEProvider = {
            JevUnifiedMoENet.loadFromAssetsOrNull(app)
        }
    )
}

class TeyvatApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        if (BuildConfig.DEBUG && packageName.endsWith(".field")) {
            container.agentWorkflowBrain.setAutoLootEnabled(false)
        }
    }
}
