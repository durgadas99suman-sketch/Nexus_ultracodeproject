package com.example

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.util.Log
import com.example.agent.ActionEngine
import com.example.agent.AgentOrchestrator
import com.example.agent.DemoScenarioEngine
import com.example.agent.MemoryEngine
import com.example.agent.PlanningEngine
import com.example.agent.RecoveryEngine
import com.example.agent.VerificationEngine
import com.example.agent.VisionEngine
import com.example.ai.AiProviderRegistry
import com.example.control.AppLauncher
import com.example.control.AutomationForegroundService
import com.example.control.ScreenCaptureService
import com.example.data.NexusDatabase
import com.example.data.NexusMemoryRepository
import com.example.data.NexusPreferencesRepository
import com.example.security.AndroidKeystoreVault
import com.example.security.EmergencyStopController
import com.example.security.KeyVault
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

class NexusApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        container = AppContainer(this)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val automationChannel = NotificationChannel(
                CHANNEL_AUTOMATION,
                getString(R.string.notification_channel_automation_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.notification_channel_automation_desc)
            }
            val captureChannel = NotificationChannel(
                CHANNEL_CAPTURE,
                getString(R.string.notification_channel_capture_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_capture_desc)
            }
            nm.createNotificationChannel(automationChannel)
            nm.createNotificationChannel(captureChannel)
        }
    }

    companion object {
        const val CHANNEL_AUTOMATION = "nexus_automation_channel"
        const val CHANNEL_CAPTURE = "nexus_capture_channel"
    }
}

class AppContainer(application: Application) {
    /**
     * Last-resort handler. Without it, any exception escaping a coroutine launched in this scope (a provider/DB error in
     * a chat or task job, a failing ViewModel call...) went to the thread's uncaught-exception handler = app crash.
     * Only the exception CLASS is logged: messages can contain user data.
     */
    private val crashGuard = CoroutineExceptionHandler { _, t ->
        Log.e("NexusApp", "Unhandled coroutine failure: ${t.javaClass.name}")
    }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + crashGuard)

    @Volatile
    private var floatingOverlayEnabled = false

    val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    val keyVault: KeyVault = AndroidKeystoreVault(application)
    val database: NexusDatabase = NexusDatabase.getInstance(application)
    val memoryRepository: NexusMemoryRepository = NexusMemoryRepository(database.nexusDao(), keyVault)
    val preferencesRepository: NexusPreferencesRepository = NexusPreferencesRepository(application)
    val providerRegistry: AiProviderRegistry = AiProviderRegistry.createDefault(okHttpClient)
    val appLauncher: AppLauncher = AppLauncher(application)

    private val demoEngine = DemoScenarioEngine()
    private val visionEngine = VisionEngine(demoEngine)
    private val planningEngine = PlanningEngine(providerRegistry, demoEngine)
    private val actionEngine = ActionEngine(appLauncher, demoEngine)
    private val verificationEngine = VerificationEngine()
    private val recoveryEngine = RecoveryEngine()
    private val memoryEngine = MemoryEngine(memoryRepository)

    val orchestrator: AgentOrchestrator = AgentOrchestrator(
        scope = appScope,
        repository = memoryRepository,
        providerRegistry = providerRegistry,
        visionEngine = visionEngine,
        planningEngine = planningEngine,
        actionEngine = actionEngine,
        verificationEngine = verificationEngine,
        recoveryEngine = recoveryEngine,
        memoryEngine = memoryEngine,
        demoEngine = demoEngine,
        // Synchronous on purpose. The previous version launched a coroutine that first suspended on a DataStore read, so a
        // fast start->stop pair could be reordered and leave a ghost "Automation Active" notification (with an Emergency
        // Stop button) running after the task had already ended.
        onAutomationStateChanged = { running, summary ->
            if (running) {
                val started = AutomationForegroundService.start(application, summary, floatingOverlayEnabled)
                if (!started) {
                    // No foreground service = no persistent notification / Emergency Stop button: do not run unattended.
                    EmergencyStopController.triggerEmergencyStop(
                        reason = "Android refused to start the NEXUS foreground service (notification + Emergency Stop). Automation halted for safety.",
                        source = "System"
                    )
                }
            } else {
                AutomationForegroundService.stop(application)
            }
        }
    )

    init {
        // Keep the overlay preference in memory so the callback above never has to suspend.
        appScope.launch {
            preferencesRepository.settings.collect { floatingOverlayEnabled = it.floatingStopOverlayEnabled }
        }
        // Emergency Stop also tears down the foreground service and ENDS screen capture (pixels can hold private data).
        EmergencyStopController.addStopListener {
            AutomationForegroundService.stop(application)
            ScreenCaptureService.stop(application)
        }
        // Tasks left RUNNING/PAUSED by a previous process are only marked INTERRUPTED. Nothing is ever resumed.
        appScope.launch(Dispatchers.IO) {
            runCatching { memoryRepository.markUnfinishedTasksInterrupted() }
        }
    }
}
