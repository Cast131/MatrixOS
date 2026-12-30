package com.matrixos.note60.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import com.matrixos.note60.di.MatrixAppContainer
import com.matrixos.note60.ui.screens.AdvancedSettingsScreen
import com.matrixos.note60.ui.screens.ExtrasScreen
import com.matrixos.note60.ui.screens.HomeScreen
import com.matrixos.note60.ui.screens.StudioScreen
import com.matrixos.note60.ui.theme.ObsidianBg
import com.matrixos.note60.ui.theme.SurfaceCard
import kotlinx.coroutines.launch

enum class MatrixTab(val label: String, val icon: ImageVector) {
    HOME("Inicio", Icons.Rounded.Home),
    CREATE("Crear", Icons.Rounded.Brush),
    EXTRAS("Extras", Icons.Rounded.Extension)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(container: MatrixAppContainer) {
    var currentTab by rememberSaveable { mutableStateOf(MatrixTab.HOME) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val showMessage: (String) -> Unit = { msg ->
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(msg)
        }
    }

    Scaffold(
        containerColor = ObsidianBg,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (showAdvanced) "Ajustes Avanzados" else "MatrixOS",
                        fontWeight = FontWeight.Bold
                    )
                },
                navigationIcon = {
                    if (showAdvanced) {
                        IconButton(onClick = { showAdvanced = false }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Volver")
                        }
                    }
                },
                actions = {
                    if (!showAdvanced) {
                        IconButton(onClick = { showAdvanced = true }) {
                            Icon(Icons.Rounded.Settings, contentDescription = "Ajustes Avanzados")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = ObsidianBg)
            )
        },
        bottomBar = {
            if (!showAdvanced) {
                NavigationBar(containerColor = SurfaceCard) {
                    MatrixTab.entries.forEach { tab ->
                        NavigationBarItem(
                            selected = currentTab == tab,
                            onClick = { currentTab = tab },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(modifier = Modifier.padding(innerPadding)) {
            if (showAdvanced) {
                AdvancedSettingsScreen(container, showMessage)
            } else {
                when (currentTab) {
                    MatrixTab.HOME -> HomeScreen(container, showMessage)
                    MatrixTab.CREATE -> StudioScreen(container, showMessage)
                    MatrixTab.EXTRAS -> ExtrasScreen(container, showMessage)
                }
            }
        }
    }
}
