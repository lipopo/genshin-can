package com.teyvat.companion

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Whatshot
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.teyvat.companion.core.storage.TokenVault
import com.teyvat.companion.ui.MainViewModel
import com.teyvat.companion.ui.abyss.AbyssScreen
import com.teyvat.companion.ui.account.AccountScreen
import com.teyvat.companion.ui.account.CaptchaWebViewDialog
import com.teyvat.companion.ui.character.CharacterScreen
import com.teyvat.companion.ui.gacha.GachaScreen
import com.teyvat.companion.ui.simulator.SimulatorScreen
import com.teyvat.companion.ui.theme.TeyvatTheme

private data class NavTab(val label: String, val icon: ImageVector)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as TeyvatApp).container
        handleOverlayIntent(intent)
        setContent {
            TeyvatTheme {
                val vm: MainViewModel = viewModel(factory = MainViewModel.factory(container))
                TeyvatScaffold(vm)
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOverlayIntent(intent)
    }

    private fun handleOverlayIntent(intent: android.content.Intent?) {
        if (intent?.getBooleanExtra("start_overlay", false) == true) {
            val expand = intent.getBooleanExtra("expand_overlay", false)
            com.teyvat.companion.core.shizuku.FloatingAgentOverlayService.start(this, expandInitially = expand)
            val missionName = intent.getStringExtra("start_mission")
            if (!missionName.isNullOrBlank()) {
                val mission = runCatching {
                    com.teyvat.companion.core.shizuku.AgentMissionType.valueOf(missionName)
                }.getOrNull()
                if (mission != null) {
                    val brain = (application as TeyvatApp).container.agentWorkflowBrain
                    val targetName = intent.getStringExtra("target_name") ?: "护世森·无郁稠林 · 七天神像"
                    val targetX = intent.getFloatExtra("target_x", -3093.5f)
                    val targetY = intent.getFloatExtra("target_y", 2331.8f)
                    val allowTeleport = intent.getBooleanExtra("allow_teleport", false)
                    val maxTicks = intent.getIntExtra("max_ticks", 15_000)
                    val gatherModeExtra = intent.getStringExtra("gather_mode")?.let {
                        com.teyvat.companion.core.shizuku.GatherControlMode.fromString(it)
                    }
                    val spatialDebugExtra = if (intent.hasExtra("spatial_debug")) {
                        intent.getBooleanExtra("spatial_debug", false)
                    } else null
                    val moeModeExtra = intent.getStringExtra("moe_mode")?.let {
                        com.teyvat.companion.core.shizuku.UnifiedMoEMode.fromString(it)
                    }
                    brain.startMission(
                        mission = mission,
                        targetName = targetName,
                        targetX = targetX,
                        targetY = targetY,
                        noTeleportOverland = !allowTeleport,
                        maxTicks = maxTicks,
                        startStatueId = intent.getIntExtra("start_statue_id", -1).takeIf { it > 0 },
                        gatherMaterial = intent.getStringExtra("gather_material") ?: "*",
                        gatherStops = intent.getIntExtra("gather_stops", 0).coerceAtLeast(0),
                        gatherAccount = intent.getStringExtra("gather_account") ?: "default",
                        gatherMode = gatherModeExtra,
                        isolatedGatherOnly = intent.getBooleanExtra("gather_isolated_only", false),
                        spatialDebug = spatialDebugExtra,
                        moeMode = moeModeExtra
                    )
                }
            }
            if (intent.getBooleanExtra("move_to_back", false)) {
                moveTaskToBack(true)
            }
        }
    }
}

@Composable
private fun TeyvatScaffold(vm: MainViewModel) {
    val tabs = remember {
        listOf(
            NavTab("抽卡", Icons.Default.AutoAwesome),
            NavTab("角色", Icons.Default.Group),
            NavTab("深渊", Icons.Default.Whatshot),
            NavTab("推演", Icons.Default.Science),
            NavTab("我的", Icons.Default.AccountCircle)
        )
    }
    var selectedTab by remember { mutableIntStateOf(0) }
    val statusMessage by vm.statusMessage.collectAsState()
    val showCaptcha by vm.showCaptchaDialog.collectAsState()
    val activeAccount by vm.activeAccount.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(vm) {
        vm.toastEvent.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { index, tab ->
                    NavigationBarItem(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) }
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            AnimatedVisibility(visible = statusMessage != null) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = statusMessage.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            }

            Box(modifier = Modifier.weight(1f)) {
                when (selectedTab) {
                    0 -> GachaScreen(vm)
                    1 -> CharacterScreen(vm)
                    2 -> AbyssScreen(vm)
                    3 -> SimulatorScreen(vm)
                    4 -> AccountScreen(vm)
                }
            }
        }
    }

    if (showCaptcha) {
        val cookieHeader = remember(activeAccount) {
            activeAccount?.uid?.let { uid ->
                vm.container.tokenVault.getTokens(uid)?.let { TokenVault.buildWebCookie(it) }
            }.orEmpty()
        }
        CaptchaWebViewDialog(
            cookieHeader = cookieHeader,
            onDismiss = { vm.dismissCaptchaDialog() }
        )
    }
}
