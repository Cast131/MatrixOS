package com.matrixos.note60.di

import android.content.Context
import com.matrixos.note60.data.MatrixPreferences
import com.matrixos.note60.data.NotificationRulesRepository
import com.matrixos.note60.data.SavedClipsRepository
import com.matrixos.note60.data.StudioInjectorRepository
import com.matrixos.note60.engine.MatrixEngine
import com.matrixos.note60.hardware.MatrixHardwareBridge
import com.matrixos.note60.media.MediaConverter
import com.matrixos.note60.modules.AodController
import com.matrixos.note60.modules.ArcadeController
import com.matrixos.note60.modules.AudioVisualizerController
import com.matrixos.note60.modules.ChargingMonitorController
import com.matrixos.note60.modules.LocalWebhookServer
import com.matrixos.note60.modules.MapsNavigationController
import com.matrixos.note60.modules.ProgressNotificationController
import com.matrixos.note60.modules.SmartNotificationController
import com.matrixos.note60.modules.SystemHudController
import com.matrixos.note60.modules.ToolsController
import com.matrixos.note60.service.DevicePostureMonitor
import com.matrixos.note60.service.NotificationHub

/**
 * Contenedor DI manual para toda la aplicación (sin Hilt/Dagger).
 */
class MatrixAppContainer(context: Context) {
    val preferences = MatrixPreferences(context)
    val hardwareBridge = MatrixHardwareBridge(context)
    val studioRepository = StudioInjectorRepository(context)
    val savedClipsRepository = SavedClipsRepository(context)
    val rulesRepository = NotificationRulesRepository(context)
    val matrixEngine = MatrixEngine(hardwareBridge)
    val mediaConverter = MediaConverter(context)

    val postureMonitor = DevicePostureMonitor(context)
    val notificationHub = NotificationHub(context, preferences, postureMonitor)

    val smartNotificationController = SmartNotificationController(
        preferences = preferences,
        rulesRepository = rulesRepository,
        notificationHub = notificationHub,
        matrixEngine = matrixEngine
    )
    val aodController = AodController(
        context = context,
        preferences = preferences,
        postureMonitor = postureMonitor,
        matrixEngine = matrixEngine,
        hasUnreadNotification = smartNotificationController.hasUnreadNotification
    )
    val chargingMonitor = ChargingMonitorController(context, preferences, matrixEngine)
    val systemHud = SystemHudController(context, preferences, matrixEngine)

    val progressNotificationController = ProgressNotificationController(
        preferences = preferences,
        notificationHub = notificationHub,
        matrixEngine = matrixEngine
    )
    val mapsNavigationController = MapsNavigationController(
        preferences = preferences,
        notificationHub = notificationHub,
        matrixEngine = matrixEngine
    )

    val audioVisualizer = AudioVisualizerController(context, preferences, matrixEngine)
    val toolsController = ToolsController(context, preferences, matrixEngine)
    val arcadeController = ArcadeController(context, preferences, matrixEngine)
    val webhookServer = LocalWebhookServer(context, preferences, hardwareBridge, matrixEngine)

    init {
        toolsController.onWillStart = { arcadeController.stopGame() }
        arcadeController.onWillStart = { toolsController.stopTool() }
    }

    fun startBackgroundModules() {
        postureMonitor.start()
        aodController.start()
        chargingMonitor.start()
        systemHud.start()
        smartNotificationController.start()
        progressNotificationController.start()
        mapsNavigationController.start()
        audioVisualizer.startBackgroundTracking()
        webhookServer.startIfEnabled()
    }

    fun stopBackgroundModules() {
        webhookServer.stop()
        arcadeController.stopGame()
        toolsController.stopTool()
        audioVisualizer.stopAll()
        mapsNavigationController.stop()
        progressNotificationController.stop()
        smartNotificationController.stop()
        systemHud.stop()
        chargingMonitor.stop()
        aodController.stop()
        postureMonitor.stop()
    }

    fun release() {
        stopBackgroundModules()
        matrixEngine.stopAndTurnOff()
        hardwareBridge.release()
    }
}
