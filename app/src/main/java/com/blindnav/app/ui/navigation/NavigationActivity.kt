package com.blindnav.app.ui.navigation

import android.Manifest
import android.content.Intent
import android.speech.RecognizerIntent
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.blindnav.app.domain.navigation.RouteGeometry
import com.blindnav.app.domain.navigation.PreciseFixPolicy
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.room.withTransaction
import com.blindnav.app.domain.navigation.RecordedInstructionParser
import android.content.pm.PackageManager
import android.location.Location
import android.os.Bundle
import android.os.PowerManager
import android.preference.PreferenceManager
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.blindnav.app.data.db.BlindNavDatabase
import com.blindnav.app.data.db.entity.EventType
import com.blindnav.app.data.db.entity.MapEvent
import com.blindnav.app.data.db.entity.PathPoint
import com.blindnav.app.data.source.SafetyFramePipeline
import com.blindnav.app.data.osm.OSRMRouteProvider
import com.blindnav.app.data.repository.RealRouteRepository
import com.blindnav.app.data.logging.BlackBox
import com.blindnav.app.data.logging.BlackBoxSettings
import com.blindnav.app.data.sensors.ImuSensorSource
import com.blindnav.app.domain.logging.SessionRecords
import com.blindnav.app.domain.navigation.GuidanceVoiceCommand
import com.blindnav.app.domain.navigation.GuidanceVoiceCommandParser
import com.blindnav.app.domain.sensors.SensorReliability
import com.blindnav.app.domain.sensors.SensorReliabilityEvaluator
import com.blindnav.app.service.GuidanceForegroundService
import com.blindnav.app.service.GuidanceSession
import com.blindnav.app.ui.crossing.CrossingAssistController
import com.blindnav.app.data.sensors.LocationSensorManager
import com.blindnav.app.data.sensors.UserOrientation
import com.blindnav.app.databinding.ActivityNavigationBinding
import com.blindnav.app.domain.SafetyAnalyzer
import com.blindnav.app.domain.model.HazardLevel
import com.blindnav.app.domain.model.SafetyAnalysisResult
import com.blindnav.app.domain.navigation.GeoCoordinate
import com.blindnav.app.domain.navigation.GuidedNavigationManager
import com.blindnav.app.domain.navigation.NavigationEvent
import com.blindnav.app.domain.navigation.SavedRouteBuilder
import com.blindnav.app.domain.navigation.TacticalNavigationEngine
import com.blindnav.app.ui.audio.PriorityAudioManager
import com.blindnav.app.ui.feedback.FeedbackManager
import com.blindnav.app.ui.feedback.SonarFeedback
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider
import org.osmdroid.config.Configuration

/**
 * NavigationActivity - Pantalla de Navegación con Cámara AR
 * 
 * MODOS:
 * - MODE_NAVIGATION: Seguir ruta guardada o destino nuevo
 * - MODE_RECORDING: Grabar nueva ruta (Modo Creador)
 */
class NavigationActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "NavigationActivity"
        private const val OSM_USER_AGENT = "BlindNavApp/1.0 (blindnavapp.navigation@gmail.com)"
        
        // Modos de operación
        const val EXTRA_MODE = "mode"
        const val MODE_NAVIGATION = "navigation"
        const val MODE_RECORDING = "recording"
        const val MODE_SAFETY = "safety"
        
        // Extras para navegación
        const val EXTRA_ROUTE_ID = "route_id"
        const val EXTRA_DESTINATION_NAME = "dest_name"
        const val EXTRA_DESTINATION_LAT = "dest_lat"
        const val EXTRA_DESTINATION_LON = "dest_lon"
        
        private val NAVIGATION_PERMISSIONS = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION
        )
    }

    private lateinit var binding: ActivityNavigationBinding
    
    // Core dependencies
    private lateinit var database: BlindNavDatabase
    private lateinit var audioManager: PriorityAudioManager
    private lateinit var feedbackManager: FeedbackManager
    private lateinit var locationSensorManager: LocationSensorManager
    private lateinit var tacticalEngine: TacticalNavigationEngine
    private lateinit var sonarFeedback: SonarFeedback
    private lateinit var guidedNavigationManager: GuidedNavigationManager
    private lateinit var routeRepository: RealRouteRepository
    
    // Camera
    private lateinit var safetyAnalyzer: SafetyAnalyzer
    private lateinit var cameraSource: SafetyFramePipeline
    private var isCameraEnabled = false
    private var latestSafetyResult: SafetyAnalysisResult? = null
    private var lastCameraAlertMs = 0L
    private var lastAnnouncedHazard = HazardLevel.SAFE
    private var detectorUnavailableAnnounced = false
    
    // Map
    private var currentPolyline: org.osmdroid.views.overlay.Polyline? = null
    private var activeRouteGeometry: List<GeoPoint> = emptyList()
    private var myLocationOverlay: MyLocationNewOverlay? = null
    
    // State
    private var mode = MODE_NAVIGATION
    private var routeId: Long = -1
    private var destinationName = ""
    private var destinationLat = 0.0
    private var destinationLon = 0.0
    /** Ruta en grabación: vive en la sesión para sobrevivir a la pantalla. */
    private var currentRouteId: Long
        get() = session?.recordingRouteId ?: -1L
        set(value) { session?.recordingRouteId = value }
    private var navigationJob: Job? = null
    
    // 🔄 AUTO-RECÁLCULO: Cooldown para evitar bucles infinitos
    private var lastRerouteTime: Long = 0
    private val REROUTE_COOLDOWN_MS = 10_000L // 10 segundos
    
    // 🔋 WAKELOCK: Mantener GPS/TTS activos con pantalla apagada
    private var wakeLock: PowerManager.WakeLock? = null
    
    // 🔄 Flag para distinguir cálculo inicial vs recálculo
    private var isReroute = false
    private var routeCalculationInProgress = false
    private var savedRouteLoadAttempted = false
    private var isFollowingSavedPath = false
    private var lastPrecisionWarningMs = 0L
    private val recordingMutex: Mutex get() = session?.recordingMutex ?: detachedMutex
    private val detachedMutex = Mutex()
    private var pendingManeuver: MapEvent? = null
    private var dictationAnchor: UserOrientation? = null
    private var dictationType: EventType? = null
    private var instructionEditor: AlertDialog? = null
    private var recordingWriteInProgress = false
    private var stoppingRecording: Boolean
        get() = session?.stoppingRecording ?: false
        set(value) { session?.stoppingRecording = value }
    private lateinit var finishManeuverButton: MaterialButton

    // Fase 0 y 1: caja negra, IMU y alineación con cámara en el paso de cebra
    /**
     * Sesión de guía (GPS, brújula, voz, ruta, cámara del paso de cebra, caja negra).
     * Pertenece al servicio en primer plano: esta pantalla solo se engancha a ella.
     * Es null en el modo de protección de obstáculos, que no usa servicio.
     */
    private var session: GuidanceSession? = null
    /** True si al abrir la pantalla ya había una guía en marcha (pantalla recreada). */
    private var resumedSession = false
    private var alignButton: MaterialButton? = null

    private val voiceCommandLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        audioManager.holdSpeech(false)
        val heard = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS).orEmpty()
        BlackBox.event("voice_result", "code=${result.resultCode} heard=$heard")
        // Se prueba cada alternativa del reconocedor hasta encontrar una orden conocida.
        val match = heard.firstOrNull { GuidanceVoiceCommandParser.parse(it) != GuidanceVoiceCommand.UNKNOWN }
        when {
            match != null -> handleVoiceCommand(match)
            heard.isNotEmpty() -> audioManager.confirm("He oído: ${heard.first()}. No es una orden. " +
                "Puedes decir: marcar problema, sensores, repetir, paso de cebra o detener.")
            result.resultCode == RESULT_CANCELED -> audioManager.confirm("Comando de voz cancelado. No he oído nada.")
            else -> audioManager.confirm("No he entendido el comando. Vuelve a pulsar y habla después del pitido.")
        }
    }

    private val dictationLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val anchor = dictationAnchor
        val type = dictationType
        dictationAnchor = null
        dictationType = null
        audioManager.holdSpeech(false)
        if (anchor != null) {
            val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (result.resultCode == RESULT_OK && !text.isNullOrBlank()) {
                reviewInstruction(text, anchor, type)
            } else {
                audioManager.confirm("Dictado cancelado. No se ha guardado ninguna instrucción.")
            }
        }
    }

    // Permission launcher
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        // La cámara y las notificaciones son opcionales: sin ellas la guía sigue con GPS y brújula.
        if (requiredPermissions().all { hasPermission(it) }) {
            if (mode != MODE_SAFETY) initializeMap()
            startNavigation()
        } else {
            audioManager.confirm("Se requieren permisos para navegar")
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        Configuration.getInstance().userAgentValue = OSM_USER_AGENT
        Configuration.getInstance().load(this, PreferenceManager.getDefaultSharedPreferences(this))
        
        binding = ActivityNavigationBinding.inflate(layoutInflater)
        setContentView(binding.root)
        
        parseIntent()
        val restoredRouteId = savedInstanceState?.getLong("recordingRouteId", -1L) ?: -1L
        if (savedInstanceState?.containsKey("dictationLatitude") == true) {
            dictationAnchor = UserOrientation(savedInstanceState.getDouble("dictationLatitude"),
                savedInstanceState.getDouble("dictationLongitude"), savedInstanceState.getFloat("dictationBearing"),
                savedInstanceState.getFloat("dictationAccuracy"), timestamp = savedInstanceState.getLong("dictationTimestamp"))
            dictationType = savedInstanceState.getString("dictationType")?.let { EventType.valueOf(it) }
        }
        initializeDependencies()
        if (currentRouteId <= 0 && restoredRouteId > 0) currentRouteId = restoredRouteId
        setupUI()
        if (mode == MODE_RECORDING && currentRouteId > 0) {
            lifecycleScope.launch {
                pendingManeuver = database.mapEventDao().getEventsByRoute(currentRouteId).first()
                    .lastOrNull { (it.hasExplicitEnd && it.endedAt == null) ||
                        (it.type == EventType.TURN && it.targetBearing == null) }
                updateRecordingButtons()
            }
        }
        checkPermissionsAndStart()
    }

    private fun parseIntent() {
        val running = GuidanceSession.current
        if (!intent.hasExtra(EXTRA_MODE) && running != null) {
            // Abierta desde la notificación: se recupera lo que sabe la guía en curso.
            mode = running.mode
            routeId = running.routeId
            destinationName = running.destinationName
            destinationLat = running.destinationLat
            destinationLon = running.destinationLon
        } else {
            mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_NAVIGATION
            routeId = intent.getLongExtra(EXTRA_ROUTE_ID, -1)
            destinationName = intent.getStringExtra(EXTRA_DESTINATION_NAME) ?: ""
            destinationLat = intent.getDoubleExtra(EXTRA_DESTINATION_LAT, 0.0)
            destinationLon = intent.getDoubleExtra(EXTRA_DESTINATION_LON, 0.0)
        }
        
        Log.d(TAG, "Mode: $mode, Route: $routeId, Dest: $destinationName")
    }

    private fun initializeDependencies() {
        database = BlindNavDatabase.getInstance(this)
        feedbackManager = FeedbackManager(this)
        tacticalEngine = TacticalNavigationEngine()
        sonarFeedback = SonarFeedback()
        routeRepository = RealRouteRepository(com.blindnav.app.data.osm.OSRMRouteProvider(this))
        if (mode == MODE_SAFETY) {
            // Protección de obstáculos: solo con la pantalla abierta, sin servicio.
            audioManager = PriorityAudioManager(this)
            locationSensorManager = LocationSensorManager(this)
            guidedNavigationManager = GuidedNavigationManager(
                context = this,
                locationSensorManager = locationSensorManager,
                audioManager = audioManager
            )
        } else {
            // La guía pertenece a la sesión del servicio. Si ya hay una en marcha para
            // esta misma ruta (Android destruyó la pantalla), se reutiliza sin reiniciarla.
            val running = GuidanceSession.current
            resumedSession = running != null && running.started && running.mode == mode && running.routeId == routeId
            val active = if (resumedSession) running!! else GuidanceSession.begin(this, mode).also {
                it.routeId = routeId
                it.destinationName = destinationName
                it.destinationLat = destinationLat
                it.destinationLon = destinationLon
            }
            session = active
            audioManager = active.audioManager
            locationSensorManager = active.locationSensorManager
            guidedNavigationManager = active.guidedNavigationManager
        }
        safetyAnalyzer = SafetyAnalyzer()
        cameraSource = SafetyFramePipeline(this, safetyAnalyzer)
    }

    private fun setupUI() {
        // Modo Grabación
        if (mode == MODE_RECORDING) {
            binding.tvNavigationStatus.text = "Grabando ruta"
            binding.tvNavigationStatus.setTextColor(ContextCompat.getColor(this, com.blindnav.app.R.color.bn_warning))
            binding.recordingPanel.visibility = View.VISIBLE
            binding.directionCard.visibility = View.GONE
            
            setupRecordingButtons()
        } else if (mode == MODE_SAFETY) {
            binding.tvNavigationStatus.text = "Protección de obstáculos"
            binding.tvDestinationName.text = "Cámara y avisos activos"
            binding.tvNextCheckpoint.text = "Apunta el móvil hacia delante"
            binding.directionCard.visibility = View.GONE
            binding.mapView.visibility = View.GONE
            binding.switchCamera.isChecked = true
            binding.switchCamera.isEnabled = false
        } else {
            binding.tvDestinationName.text = if (destinationName.isNotBlank())
                "Hacia ${destinationName.substringBefore(",")}" else "Cargando la ruta…"
        }
        
        // Botón Detener
        binding.btnStop.setOnClickListener {
            BlackBox.event("button", "detener")
            stopAndExit()
        }
        if (mode != MODE_SAFETY) setupAssistButtons()
        
        // Switch Sonar
        binding.switchSonar.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                sonarFeedback.start()
            } else {
                sonarFeedback.stop()
            }
        }

        binding.switchCamera.isEnabled = false
        binding.switchCamera.isChecked = mode == MODE_SAFETY
        if (mode != MODE_SAFETY) {
            (binding.switchCamera.parent.parent as View).visibility = View.GONE
        }
        binding.tvCurrentInstruction.setOnClickListener { guidedNavigationManager.repeatInstruction() }
        // Sin contentDescription fijo: TalkBack debe leer la instrucción real, no una etiqueta.
        androidx.core.view.ViewCompat.replaceAccessibilityAction(binding.tvCurrentInstruction,
            androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
            "repetir la instrucción", null)

        binding.btnDescribeObstacle.setOnClickListener { describeObstacle() }
        binding.fabCamera.visibility = View.GONE
    }

    private fun setupRecordingButtons() {
        binding.btnStop.text = "Guardar ruta"
        // Guardar no es una acción de peligro: verde y sin el icono de detener.
        binding.btnStop.backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(com.blindnav.app.R.color.bn_success))
        binding.btnStop.icon = null
        binding.switchSonar.isChecked = false
        binding.tvDestinationName.text = "Grabar con botones"
        binding.tvNextCheckpoint.text = "Apunta el móvil hacia delante y marca el inicio"
        binding.btnCrossing.setOnClickListener {
            beginRecordedSection(EventType.CROSSING, "Paso de cebra. Comprueba si es seguro cruzar. Mantén el rumbo grabado hasta el final marcado.")
        }
        binding.btnStraight.setOnClickListener {
            beginRecordedSection(EventType.INFO, "Empieza el tramo recto. Mantén el rumbo grabado hasta el final marcado.")
        }
        binding.btnObstacle.setOnClickListener {
            beginDictation(EventType.OBSTACLE_TEMPORARY)
        }
        binding.btnTurn.setOnClickListener {
            beginRecordedSection(EventType.TURN, "Gira a la izquierda.")
        }
        binding.btnTurnRight.setOnClickListener {
            beginRecordedSection(EventType.TURN, "Gira a la derecha.")
        }
        val panel = binding.recordingActions
        panel.addView(MaterialButton(this).apply {
            text = "Dictar instrucción"
            minHeight = (56 * resources.displayMetrics.density).toInt()
            setOnClickListener { beginDictation() }
        })
        panel.addView(MaterialButton(this).apply {
            text = "Escribir instrucción"
            setOnClickListener { captureAnchor()?.let { reviewInstruction("", it, null) } }
        })
        finishManeuverButton = binding.btnFinishManeuver.apply {
            setOnClickListener { finishRecordedManeuver() }
        }
        binding.btnCancelManeuver.setOnClickListener { cancelRecordedSection() }
    }

    private fun updateRecordingButtons() {
        val pending = pendingManeuver
        finishManeuverButton.visibility = if (pending == null) View.GONE else View.VISIBLE
        binding.btnCancelManeuver.visibility = finishManeuverButton.visibility
        if (pending != null) {
            val label = when (pending.type) {
                EventType.CROSSING -> "Paso de cebra"
                EventType.TURN -> "Giro"
                else -> "Tramo recto"
            }
            finishManeuverButton.text = "$label: acaba aquí"
            binding.tvNextCheckpoint.text = "$label iniciado. Pulsa Acaba aquí al llegar al final."
            (binding.recordingActions.parent as android.widget.ScrollView).smoothScrollTo(0, 0)
        }
        // Keep Finish within reach and prevent overlapping sections.
        for (index in 0 until binding.recordingActions.childCount) {
            val child = binding.recordingActions.getChildAt(index)
            if (child is MaterialButton && child != finishManeuverButton && child != binding.btnCancelManeuver) {
                child.visibility = if (pending == null) View.VISIBLE else View.GONE
            }
        }
    }

    private fun hasPermission(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun requiredPermissions(): Array<String> =
        if (mode == MODE_SAFETY) arrayOf(Manifest.permission.CAMERA) else NAVIGATION_PERMISSIONS

    /** Cámara (paso de cebra o vídeo) y notificación de "Detener guía": útiles, no imprescindibles. */
    private fun optionalPermissions(): List<String> {
        if (mode == MODE_SAFETY) return emptyList()
        val optional = ArrayList<String>()
        if (mode == MODE_NAVIGATION || BlackBoxSettings(this).videoEnabled) optional += Manifest.permission.CAMERA
        if (android.os.Build.VERSION.SDK_INT >= 33) optional += Manifest.permission.POST_NOTIFICATIONS
        return optional
    }

    private fun checkPermissionsAndStart() {
        val requiredPermissions = requiredPermissions() + optionalPermissions()
        // 🛡️ VALIDACIÓN: Verificar permisos CRÍTICOS antes de continuar
        val missingPermissions = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        
        if (missingPermissions.isEmpty()) {
            Log.d(TAG, "✅ Todos los permisos concedidos")
            if (mode != MODE_SAFETY) initializeMap()
            startNavigation()
        } else {
            Log.w(TAG, "⚠️ Permisos faltantes: ${missingPermissions.joinToString()}")
            audioManager.confirm("Se necesitan los permisos indicados para este modo")
            permissionLauncher.launch(requiredPermissions)
        }
    }

    // ============================================
    // CAMERA
    // ============================================

    private fun startCamera() {
        if (mode != MODE_SAFETY) return
        lifecycleScope.launch {
            try {
                cameraSource.startCamera(this@NavigationActivity, binding.viewFinder)
            } catch (e: Exception) {
                Log.e(TAG, "Error iniciando análisis de cámara", e)
                showDetectorUnavailable("Cámara no disponible")
            }
        }
    }

    private fun toggleCamera(enabled: Boolean) {
        if (enabled && mode != MODE_SAFETY) return
        if (!::cameraSource.isInitialized) return
        if (isCameraEnabled == enabled) return
        isCameraEnabled = enabled
        if (enabled) {
            binding.mapView.visibility = View.GONE
            binding.viewFinder.visibility = View.VISIBLE
            binding.boundingBoxOverlay.visibility = View.VISIBLE
            binding.btnDescribeObstacle.visibility = View.VISIBLE
            startCamera()
        } else {
            if (mode != MODE_SAFETY) binding.mapView.visibility = View.VISIBLE
            binding.viewFinder.visibility = View.GONE
            binding.boundingBoxOverlay.visibility = View.GONE
            binding.btnDescribeObstacle.visibility = View.GONE
            binding.boundingBoxOverlay.clear()
            cameraSource.stopCamera()
        }
    }

    private fun observeCameraAnalysis() {
        if (mode != MODE_SAFETY) return
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                cameraSource.analysisResultFlow.collect { result ->
                    latestSafetyResult = result
                    if (!result.isOperational) {
                        showDetectorUnavailable(result.errorMessage ?: "Detector no disponible")
                        return@collect
                    }
                    detectorUnavailableAnnounced = false

                    binding.boundingBoxOverlay.updateObstacles(
                        result.obstacles,
                        result.hazardLevel,
                        result.imageWidth,
                        result.imageHeight
                    )
                    val obstacle = result.primaryObstacle
                    if (obstacle != null && result.hazardLevel != HazardLevel.SAFE) {
                        val label = localizedObjectLabel(obstacle.label)
                        binding.hazardCard.visibility = View.VISIBLE
                        binding.tvHazardWarning.text = if (result.hazardLevel == HazardLevel.CRITICAL) {
                            "Peligro: $label muy cerca"
                        } else {
                            "Precaución: $label delante"
                        }
                        val now = System.currentTimeMillis()
                        val repeatInterval = if (result.hazardLevel == HazardLevel.CRITICAL) 1_500L else 3_000L
                        if (result.hazardLevel != lastAnnouncedHazard || now - lastCameraAlertMs >= repeatInterval) {
                            audioManager.alertSafety(
                                result.hazardLevel,
                                if (result.hazardLevel == HazardLevel.CRITICAL) "Alto. Obstáculo delante" else null
                            )
                            lastAnnouncedHazard = result.hazardLevel
                            lastCameraAlertMs = now
                        }
                        sonarFeedback.processProximity(
                            obstacle.boundingBox.height() / result.imageHeight.coerceAtLeast(1).toFloat()
                        )
                    } else {
                        binding.hazardCard.visibility = View.GONE
                        sonarFeedback.processProximity(0f)
                        lastAnnouncedHazard = HazardLevel.SAFE
                    }
                }
            }
        }
    }

    private fun showDetectorUnavailable(reason: String) {
        binding.hazardCard.visibility = View.VISIBLE
        binding.tvHazardWarning.text = "Detección no disponible"
        if (!detectorUnavailableAnnounced) {
            audioManager.alertSafety(HazardLevel.WARNING)
            audioManager.confirm("Detección no disponible. Detente y comprueba el entorno.")
            detectorUnavailableAnnounced = true
        }
        Log.e(TAG, reason)
    }

    private fun describeObstacle() {
        val result = latestSafetyResult
        if (result == null || !result.isOperational) {
            audioManager.confirm("No puedo analizar la imagen ahora. Detente y comprueba el entorno.")
            return
        }
        val obstacle = result.primaryObstacle
        if (obstacle == null) {
            audioManager.confirm("No identifico ningún objeto en la imagen. Esto no confirma que el paso esté libre.")
            return
        }
        val horizontalPosition = when {
            obstacle.centerX < 256 -> "a la izquierda"
            obstacle.centerX > 384 -> "a la derecha"
            else -> "en el centro"
        }
        val proximity = when {
            obstacle.boundingBox.height() >= 192 -> "muy cerca"
            obstacle.boundingBox.height() >= 72 -> "a media distancia"
            else -> "lejos"
        }
        val label = localizedObjectLabel(obstacle.label, "un objeto no identificado")
        audioManager.confirm("Detecto $label $horizontalPosition, $proximity.")
    }

    private fun localizedObjectLabel(label: String?, fallback: String = "obstáculo"): String {
        return when (label?.trim()?.lowercase()) {
            "fashion good" -> "un objeto de ropa"
            "food" -> "comida"
            "home good" -> "un objeto doméstico"
            "place" -> "una estructura"
            "plant" -> "una planta"
            null, "" -> fallback
            else -> label
        }
    }
    
    // ============================================
    // MAP
    // ============================================
    
    /**
     * 🗺️ Inicializar MapView de OSMDroid con FOLLOW ME real
     */
    private fun initializeMap() {
        Log.d(TAG, "🗺️ Inicializando mapa OSM con GPS tracking")
        
        // Configurar OSMDroid
        Configuration.getInstance().apply {
            userAgentValue = OSM_USER_AGENT
            isDebugMode = false
        }
        
        binding.mapView.apply {
            setMultiTouchControls(true)
            controller.setZoom(18.0) // Zoom urbano (se ajustará al primer fix GPS)
            // Sin centro inicial: se centrará en el primer fix GPS real
        }
        
        // 🎯 CRÍTICO: MyLocationNewOverlay - Icono "Mi Ubicación" + FOLLOW ME
        myLocationOverlay = MyLocationNewOverlay(GpsMyLocationProvider(this), binding.mapView).apply {
            enableMyLocation() // Activa GPS tracking
            enableFollowLocation() // Activa "Follow Me" (cámara sigue al usuario)
            
            // 🚀 PRIMER FIX GPS: Cuando GPS obtiene primera ubicación real
            runOnFirstFix {
                runOnUiThread {
                    val myLocation = myLocation // GeoPoint con ubicación real
                    if (myLocation != null) {
                        Log.d(TAG, "✅ GPS FIRST FIX: Lat=${myLocation.latitude}, Lon=${myLocation.longitude}")
                        
                        // Centrar mapa en ubicación real con animación
                        binding.mapView.controller.animateTo(myLocation)
                        binding.mapView.controller.setZoom(19.0) // Zoom callejero
                        
                        // La ruta la calcula el flujo de ubicación cuando el GPS es preciso;
                        // aquí no se calcula para no pisar una ruta ya cargada.
                    } else {
                        Log.w(TAG, "⚠️ GPS First Fix devolvió null")
                    }
                }
            }
        }
        
        // Añadir overlay al mapa
        binding.mapView.overlays.add(myLocationOverlay)
        
        Log.d(TAG, "✅ Mapa inicializado con GPS tracking activo")
    }
    
    /**
     * 🗺️ Dibujar ruta en el mapa con polyline gruesa y de alto contraste
     */
    private fun drawRouteOnMap(polyline: org.osmdroid.views.overlay.Polyline) {
        // Eliminar polyline anterior si existe
        currentPolyline?.let {
            binding.mapView.overlays.remove(it)
        }
        
        // 🎨 Configurar polyline para MÁXIMA visibilidad
        polyline.outlinePaint.apply {
            color = 0xFF0099FF.toInt() // Azul eléctrico (alto contraste)
            strokeWidth = 15f // Grosor visible bajo el sol
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
            isAntiAlias = true
        }
        
        // Agregar al mapa (debajo del icono de ubicación)
        binding.mapView.overlays.add(0, polyline) // Índice 0 = debajo de otros overlays
        currentPolyline = polyline
        activeRouteGeometry = polyline.actualPoints.toList()
        
        // Centrar mapa en el inicio de la ruta (pero Follow Me lo ajustará)
        if (polyline.actualPoints.isNotEmpty()) {
            binding.mapView.controller.setCenter(polyline.actualPoints.first())
        }
        
        // 🔄 FORZAR REPINTADO
        binding.mapView.invalidate()
        binding.mapView.postInvalidate()
        
        Log.d(TAG, "✅ Ruta dibujada: ${polyline.actualPoints.size} puntos")
    }
    
    /**
     * 🚀 Calcular ruta REAL desde ubicación GPS actual hasta destino
     * Se llama automáticamente cuando GPS obtiene primer fix
     */
    private fun calculateRouteFromCurrentLocation() {
        if (mode == MODE_RECORDING) {
            Log.d(TAG, "Modo grabación: no calcular ruta automáticamente")
            return
        }
        // Pantalla recreada con la guía en marcha: la ruta ya existe, no se reinicia.
        if (resumedSession && activeRouteGeometry.isNotEmpty() && !isReroute) return

        // Nunca dos cálculos a la vez ni un segundo cálculo que pise la ruta en curso.
        if (routeCalculationInProgress) return
        if (!isReroute && activeRouteGeometry.isNotEmpty()) return

        // Solo con un GPS fresco y de 10 m o mejor: con 20 m la ruta puede salir de otra calle.
        val lastLocation = locationSensorManager.getFreshLocation(
            maxAgeMs = PreciseFixPolicy.MAX_AGE_MS, maxAccuracyMeters = PreciseFixPolicy.MAX_ACCURACY_METERS)
        if (lastLocation == null) {
            val accuracy = locationSensorManager.getLastKnownLocation()?.takeIf { it.hasAccuracy() }?.accuracy
            Log.w(TAG, "Esperando GPS preciso (±$accuracy m)")
            binding.tvNavigationStatus.text = accuracy?.let { "Esperando GPS preciso (error ${it.toInt()} m)" }
                ?: "Esperando la ubicación GPS…"
            val now = System.currentTimeMillis()
            if (now - lastPrecisionWarningMs >= 30_000L) {
                lastPrecisionWarningMs = now
                audioManager.speakNavigation(PreciseFixPolicy.waitingMessage(accuracy))
            }
            return
        }

        if (routeId > 0 && !savedRouteLoadAttempted && !isReroute) {
            savedRouteLoadAttempted = true
            loadSavedRoute(lastLocation)
            return
        }
        val startLat = lastLocation.latitude
        val startLon = lastLocation.longitude
        
        // Validar que tenemos coordenadas de destino
        if (destinationLat == 0.0 && destinationLon == 0.0) {
            Log.w(TAG, "⚠️ No hay coordenadas de destino")
            binding.tvNavigationStatus.text = "Ruta guardada sin trazado"
            audioManager.confirm("Esta ruta no contiene suficientes puntos para navegar.")
            return
        }

        routeCalculationInProgress = true
        
        Log.d(TAG, "🚀 Calculando ruta: ($startLat, $startLon) -> ($destinationLat, $destinationLon)")

        binding.tvNavigationStatus.text = if (isReroute) {
            "Recalculando la ruta…"
        } else {
            "Buscando la ruta…"
        }
        binding.tvNavigationStatus.setTextColor(ContextCompat.getColor(this, com.blindnav.app.R.color.bn_warning))
        
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // 🌐 Llamada HTTP a OSRM
                // Obtener checkpoints guardados para fusionar
                val savedCheckpoints: List<com.blindnav.app.data.db.entity.Checkpoint> = if (routeId > 0) {
                    database.checkpointDao().getCheckpointsByRoute(routeId).first()
                } else {
                    emptyList()
                }
                
                val routeResponse = routeRepository.getRoute(
                    start = GeoPoint(startLat, startLon),
                    end = GeoPoint(destinationLat, destinationLon),
                    routeId = routeId,
                    savedCheckpoints = savedCheckpoints
                )
                
                // ✅ Actualizar UI en Main Thread
                withContext(Dispatchers.Main) {
                    when (routeResponse) {
                        is OSRMRouteProvider.RouteFetchResult.Success -> {
                            val routeResult = routeResponse.routeResult
                        Log.d(TAG, "✅ Ruta calculada: ${routeResult.checkpoints.size} checkpoints, ${routeResult.totalDistance}m")
                        Log.d(TAG, "✅ Geometría completa: ${routeResult.road.mRouteHigh.size} puntos (sigue calles)")
                        
                        // 🎯 Iniciar navegación guiada con los checkpoints
                        guidedNavigationManager.startNavigation(
                            routeResult.checkpoints,
                            routeResult.road.mRouteHigh.map { GeoCoordinate(it.latitude, it.longitude) }
                        )
                        
                            // 🗺️ Dibujar ruta con geometría detallada + nodos de instrucción
                            drawRouteOnMap(routeResult.polyline)
                            activeRouteGeometry = routeResult.road.mRouteHigh.toList()
                            session?.routeGeometry = routeResult.road.mRouteHigh.map { GeoCoordinate(it.latitude, it.longitude) }
                            session?.followingSavedPath = false
                        
                        // 📢 Feedback al usuario (diferente para recálculo vs inicial)
                        val distanceKm = routeResult.totalDistance / 1000
                        val distanceText = if (distanceKm >= 1.0) {
                            String.format("%.1f kilómetros", distanceKm)
                        } else {
                            routeResult.totalDistance.toInt().let { if (it == 1) "1 metro" else "$it metros" }
                        }
                        
                        if (isReroute) {
                            binding.tvNavigationStatus.text = "Ruta actualizada"
                            audioManager.speakNavigation("Nueva ruta calculada. $distanceText.")
                            isReroute = false
                        } else {
                            binding.tvNavigationStatus.text = "Ruta calculada"
                            audioManager.speakNavigation("Ruta calculada. $distanceText. Navegación iniciada.")
                        }
                            if (!routeResult.accessibility.dataAvailable) {
                                audioManager.confirm("No se pudieron verificar los datos de accesibilidad de OpenStreetMap.")
                            } else if (routeResult.accessibility.steps > 0) {
                                audioManager.confirm("Aviso: la alternativa disponible contiene escaleras.")
                            }
                            binding.tvNavigationStatus.setTextColor(ContextCompat.getColor(this@NavigationActivity, com.blindnav.app.R.color.bn_ok))
                            routeCalculationInProgress = false
                        }

                        is OSRMRouteProvider.RouteFetchResult.Failure -> {
                            val errorMessage = routeResponse.userMessage
                            Log.w(TAG, "⚠️ Fallo de OSRM: $errorMessage")
                            binding.tvNavigationStatus.text = "Sin ruta"
                            binding.tvNavigationStatus.setTextColor(ContextCompat.getColor(this@NavigationActivity, android.R.color.holo_red_light))
                            if (isReroute) {
                                guidedNavigationManager.stopNavigation()
                                audioManager.confirm("No se pudo recalcular. Detente en un lugar seguro. $errorMessage")
                                isReroute = false
                            } else {
                                audioManager.confirm(errorMessage)
                            }
                            routeCalculationInProgress = false
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error calculando ruta", e)
                withContext(Dispatchers.Main) {
                    val errorMsg = "No puedo conectar con el servidor de rutas. Comprueba tu conexión"
                    
                    Toast.makeText(
                        this@NavigationActivity,
                        "⚠️ Error: $errorMsg",
                        Toast.LENGTH_LONG
                    ).show()
                    binding.tvNavigationStatus.text = "Sin ruta"
                    binding.tvNavigationStatus.setTextColor(ContextCompat.getColor(this@NavigationActivity, android.R.color.holo_red_light))
                    
                    audioManager.confirm(errorMsg)
                    isReroute = false
                    routeCalculationInProgress = false
                }
            }
        }
    }

    private fun loadSavedRoute(currentLocation: Location) {
        routeCalculationInProgress = true
        lifecycleScope.launch(Dispatchers.IO) {
            val storedRoute = database.routeDao().getRouteById(routeId)
            // Ruta a un destino buscado: no se reutiliza el trazado guardado (se calculó desde
            // donde estabas entonces). Se recalcula ahora desde la posición precisa actual.
            val autoDestination = storedRoute?.description?.takeIf { it.startsWith("AUTO_DEST:") }
                ?.removePrefix("AUTO_DEST:")?.substringBefore("|")?.split(",")
                ?.mapNotNull { it.trim().toDoubleOrNull() }?.takeIf { it.size == 2 }
            if (autoDestination != null) {
                withContext(Dispatchers.Main) {
                    routeCalculationInProgress = false
                    destinationLat = autoDestination[0]
                    destinationLon = autoDestination[1]
                    destinationName = storedRoute.name.removePrefix("Ruta a ")
                    session?.destinationLat = destinationLat
                    session?.destinationLon = destinationLon
                    session?.destinationName = destinationName
                    binding.tvDestinationName.text = "Hacia ${destinationName.substringBefore(",")}"
                    calculateRouteFromCurrentLocation()
                }
                return@launch
            }
            val points = database.pathPointDao().getPointsByRoute(routeId).first()
            val events = database.mapEventDao().getEventsByRoute(routeId).first()
            val savedCheckpoints = database.checkpointDao().getCheckpointsByRoute(routeId).first()
            val route = SavedRouteBuilder.build(
                routeId = routeId,
                pathPoints = points,
                events = events,
                currentLocation = GeoCoordinate(currentLocation.latitude, currentLocation.longitude),
                savedCheckpoints = savedCheckpoints
            )
            withContext(Dispatchers.Main) {
                routeCalculationInProgress = false
                if (route == null) {
                    binding.tvNavigationStatus.text = "Ruta guardada incompleta"
                    audioManager.confirm("La ruta está incompleta: faltan puntos GPS o el final de un tramo grabado.")
                    return@withContext
                }
                val pointsOnMap = route.geometry.map { GeoPoint(it.latitude, it.longitude) }
                binding.tvDestinationName.text = storedRoute?.name ?: "Ruta guardada"
                val polyline = org.osmdroid.views.overlay.Polyline().apply { setPoints(pointsOnMap) }
                drawRouteOnMap(polyline)
                isFollowingSavedPath = true
                session?.routeGeometry = route.geometry
                session?.followingSavedPath = true
                guidedNavigationManager.startNavigation(route.checkpoints, route.geometry, route.recordedInstructions)
                binding.tvNavigationStatus.text = "Ruta grabada lista"
                val directionText = if (route.reversed) "en sentido inverso" else "en el sentido grabado"
                audioManager.speakNavigation(
                    "Ruta grabada cargada $directionText. ${route.totalDistanceMeters.toInt()} metros."
                )
            }
        }
    }

    // ============================================
    // NAVIGATION
    // ============================================

    private fun startNavigation() {
        Log.d(TAG, "Starting navigation in mode: $mode")
        
        session?.let { active ->
            active.onRerouteRequested = { requestReroute() }
            GuidanceForegroundService.onStopRequested = { runOnUiThread { stopAndExit() } }
            if (resumedSession) {
                restoreFromSession(active)
            } else {
                active.start()
                GuidanceForegroundService.start(this,
                    if (mode == MODE_RECORDING) "Grabando ruta. Funciona con la pantalla apagada."
                    else "Guía activa. Funciona con la pantalla apagada.")
            }
        }
        observeCameraAnalysis()

        if (mode == MODE_SAFETY) {
            toggleCamera(true)
            audioManager.confirm("Modo protección activado. La cámara permanecerá encendida.")
        }
        
        if (binding.switchSonar.isChecked) {
            sonarFeedback.start()
        }
        
        // 🎯 Observar estado de GuidedNavigationManager
        // Sin repeatOnLifecycle: la guía debe seguir con la pantalla apagada.
        lifecycleScope.launch {
            run {
                guidedNavigationManager.state.collect { navState: com.blindnav.app.domain.navigation.GuidedNavigationState ->
                    updateNavigationUI(navState)
                }
            }
        }

        // Observe location & direction
        if (mode != MODE_SAFETY) {
            navigationJob = lifecycleScope.launch {
                run {
                    locationSensorManager.orientationFlow.collect { orientation ->
                    if (mode == MODE_NAVIGATION && (activeRouteGeometry.isEmpty() || isReroute) && !routeCalculationInProgress) {
                        calculateRouteFromCurrentLocation()
                    }

                    }
                }
            }
        }
        
        // Crear ruta si estamos en modo grabación
        if (mode == MODE_RECORDING) {
            lifecycleScope.launch {
                if (currentRouteId > 0) {
                    // Pantalla recreada con la grabación en marcha: no se crea otra ruta.
                    audioManager.confirm("La grabación sigue en marcha.")
                    return@launch
                }
                try {
                    currentRouteId = createNewRoute()
                } catch (e: Exception) {
                    audioManager.speakNavigation("No se ha podido iniciar la grabación.")
                    binding.tvNavigationStatus.text = "Error al crear la ruta"
                    return@launch
                }
                audioManager.speakNavigation("Grabación iniciada. Apunta el móvil hacia donde caminas. Pulsa Empieza aquí para un paso de cebra, un tramo recto o un giro. Al terminarlo, pulsa Acaba aquí.")
            }
        } else if (mode == MODE_NAVIGATION && !resumedSession) {
            audioManager.speakNavigation("Navegación iniciada. Calculando ruta...")
        }

        acquireWakeLock()
        if (mode != MODE_SAFETY) startCrossingViewLoop()
    }

    // ============================================
    // PASO DE CEBRA: CÁMARA VISIBLE CON LÍNEAS AR
    // ============================================

    private var crossingViewShown = false
    private var assistPanel: View? = null
    private var lastGpsWaitCheckMs = 0L
    private var crossingFrozen = false

    /** Mientras la cámara del paso de cebra está encendida, se ve en pantalla con las líneas. */
    private fun startCrossingViewLoop() {
        binding.btnCrossingPhoto.setOnClickListener {
            audioManager.tick()
            if (crossingFrozen) unfreezeCrossingView() else takeCrossingPhoto()
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    while (true) {
                        syncCrossingView()
                        delay(150L)
                    }
                } finally {
                    // Pantalla oculta: la cámara sigue analizando, pero sin vista previa.
                    hideCrossingView()
                }
            }
        }
    }

    private fun syncCrossingView() {
        val assist = session?.crossingAssist ?: return
        val aligning = session?.isAligning == true
        if (aligning && !crossingViewShown) {
            crossingViewShown = true
            binding.viewFinder.scaleType = androidx.camera.view.PreviewView.ScaleType.FIT_CENTER
            binding.viewFinder.visibility = View.VISIBLE
            binding.arOverlay.visibility = View.VISIBLE
            binding.crossingBar.visibility = View.VISIBLE
            binding.directionCard.visibility = View.GONE
            binding.mapView.visibility = View.INVISIBLE
            if (mode == MODE_RECORDING) binding.recordingPanel.visibility = View.INVISIBLE
            fitCameraBetweenBars(true)
            assist.attachPreview(binding.viewFinder)
        } else if (!aligning && crossingViewShown) {
            hideCrossingView()
        }
        updateAlignButton()
        checkWaitingForGps()
        if (!crossingViewShown || crossingFrozen) return
        val output = assist.output.value
        binding.arOverlay.show(output, assist.lastPose, assist.lastIntrinsics, assist.cameraHeightM)
        binding.tvCrossingStatus.text = crossingStatusText(output)
    }

    private fun hideCrossingView() {
        if (!crossingViewShown) return
        crossingViewShown = false
        crossingFrozen = false
        session?.crossingAssist?.attachPreview(null)
        binding.viewFinder.visibility = View.GONE
        binding.arOverlay.clear()
        binding.arOverlay.visibility = View.GONE
        binding.ivCrossingSnapshot.visibility = View.GONE
        binding.crossingBar.visibility = View.GONE
        if (mode == MODE_RECORDING) binding.recordingPanel.visibility = View.VISIBLE
        fitCameraBetweenBars(false)
        binding.mapView.visibility = View.VISIBLE
        binding.directionCard.visibility = View.VISIBLE
        binding.btnCrossingPhoto.text = "Foto"
    }

    /** La imagen va entre la barra del paso y los botones, para que nada tape el suelo cercano. */
    private fun fitCameraBetweenBars(between: Boolean) {
        val set = androidx.constraintlayout.widget.ConstraintSet()
        set.clone(binding.rootLayout)
        val bottomAnchor = assistPanel?.id ?: binding.bottomControls.id
        for (id in intArrayOf(binding.viewFinder.id, binding.arOverlay.id, binding.ivCrossingSnapshot.id)) {
            if (between) {
                set.connect(id, androidx.constraintlayout.widget.ConstraintSet.TOP, binding.crossingBar.id,
                    androidx.constraintlayout.widget.ConstraintSet.BOTTOM)
                set.connect(id, androidx.constraintlayout.widget.ConstraintSet.BOTTOM, bottomAnchor,
                    androidx.constraintlayout.widget.ConstraintSet.TOP)
            } else {
                set.connect(id, androidx.constraintlayout.widget.ConstraintSet.TOP,
                    androidx.constraintlayout.widget.ConstraintSet.PARENT_ID, androidx.constraintlayout.widget.ConstraintSet.TOP)
                set.connect(id, androidx.constraintlayout.widget.ConstraintSet.BOTTOM,
                    androidx.constraintlayout.widget.ConstraintSet.PARENT_ID, androidx.constraintlayout.widget.ConstraintSet.BOTTOM)
            }
        }
        set.applyTo(binding.rootLayout)
    }

    /** Mientras no hay ruta porque falta GPS preciso, se dice qué pasa (antes no se decía nada). */
    private fun checkWaitingForGps() {
        if (mode != MODE_NAVIGATION || activeRouteGeometry.isNotEmpty() || routeCalculationInProgress) return
        val now = System.currentTimeMillis()
        if (now - lastGpsWaitCheckMs < 2_000L) return
        lastGpsWaitCheckMs = now
        val location = locationSensorManager.getLastKnownLocation()
        val precise = location != null && location.hasAccuracy() &&
            PreciseFixPolicy.isPrecise(location.time, location.accuracy, now)
        if (precise) return
        val accuracy = location?.takeIf { it.hasAccuracy() && now - it.time < 10_000L }?.accuracy
        binding.tvNavigationStatus.text = accuracy?.let { "Esperando GPS preciso (error ${it.toInt()} m)" }
            ?: "Esperando la ubicación GPS…"
        binding.tvNavigationStatus.setTextColor(getColor(com.blindnav.app.R.color.bn_warning))
        if (now - lastPrecisionWarningMs >= 30_000L) {
            lastPrecisionWarningMs = now
            audioManager.speakNavigation(PreciseFixPolicy.waitingMessage(accuracy))
        }
    }

    private fun crossingStatusText(output: com.blindnav.app.domain.crossing.AlignerOutput?): String {
        if (output == null) return "Encendiendo la cámara…"
        output.segmentation?.qualityIssue?.let { return "Imagen $it: sin indicaciones" }
        val observation = output.observation
        val angle = output.fusedAngleDeg
        return when {
            output.cameraInControl && angle != null -> {
                val dir = when {
                    kotlin.math.abs(angle) <= 8f -> "vas recto"
                    angle > 0 -> "gira ${kotlin.math.abs(angle).toInt()}° a la derecha"
                    else -> "gira ${kotlin.math.abs(angle).toInt()}° a la izquierda"
                }
                "Paso de cebra · $dir"
            }
            output.anchorAngleDeg != null -> "Líneas guardadas (la cámara no ve las franjas)"
            observation != null && observation.detected ->
                "Posible paso: ${observation.stripeCount} franjas, confianza ${(observation.confidence * 100).toInt()} %"
            else -> "Buscando el paso de cebra…"
        }
    }

    /** Foto fija: congela la imagen, dibuja lo detectado y lo dice en voz alta. */
    private fun takeCrossingPhoto() {
        val assist = session?.crossingAssist ?: return
        audioManager.confirm("Haciendo foto.")
        assist.requestSnapshot { snapshot ->
            runOnUiThread {
                if (snapshot == null) {
                    audioManager.confirm("No se pudo hacer la foto.")
                    return@runOnUiThread
                }
                crossingFrozen = true
                binding.ivCrossingSnapshot.setImageBitmap(snapshot.bitmap)
                binding.ivCrossingSnapshot.visibility = View.VISIBLE
                binding.arOverlay.show(snapshot.output, snapshot.pose, snapshot.intrinsics, assist.cameraHeightM)
                binding.btnCrossingPhoto.text = "Vídeo"
                val text = describeSnapshot(snapshot.output)
                binding.tvCrossingStatus.text = text
                audioManager.confirm(text)
            }
        }
    }

    private fun unfreezeCrossingView() {
        crossingFrozen = false
        binding.ivCrossingSnapshot.visibility = View.GONE
        binding.btnCrossingPhoto.text = "Foto"
        audioManager.confirm("Vídeo en directo.")
    }

    private fun describeSnapshot(output: com.blindnav.app.domain.crossing.AlignerOutput): String {
        output.segmentation?.qualityIssue?.let { return "La foto está $it. No puedo ver el paso de cebra." }
        val observation = output.observation ?: return "No veo un paso de cebra en la foto."
        if (!observation.detected) return "No veo un paso de cebra en la foto."
        if (observation.confidence < 0.5f) {
            return "Posible paso de cebra, con poca confianza. Apunta la cámara más hacia el suelo o acércate."
        }
        val angle = observation.angleErrorDeg
        val alignment = if (kotlin.math.abs(angle) <= 8f) "Estás alineado con el paso."
            else "El paso está ${kotlin.math.abs(angle).toInt()} grados a tu ${if (angle > 0) "derecha" else "izquierda"}."
        val lateral = observation.lateralOffsetM?.let {
            when {
                kotlin.math.abs(it) <= 0.3f -> " Estás en el centro."
                it > 0 -> " Estás ${"%.1f".format(it)} metros a la derecha del centro."
                else -> " Estás ${"%.1f".format(-it)} metros a la izquierda del centro."
            }
        } ?: ""
        return "Paso de cebra detectado, ${observation.stripeCount} franjas. $alignment$lateral"
    }

    private fun requestReroute() {
        if (isFollowingSavedPath) return // la sesión ya indica hacia dónde queda la ruta grabada
        val currentTime = System.currentTimeMillis()
        val timeSinceLastReroute = currentTime - lastRerouteTime

        if (timeSinceLastReroute < REROUTE_COOLDOWN_MS) {
            return
        }

        lastRerouteTime = currentTime
        isReroute = true
        audioManager.speakNavigation("Te has salido de la ruta. Recalculando desde donde estás.")

        lifecycleScope.launch {
            delay(500)
            calculateRouteFromCurrentLocation()
        }
    }

    /** Pantalla recreada con la guía en marcha: se redibuja la ruta sin recalcular ni reiniciar. */
    private fun restoreFromSession(active: GuidanceSession) {
        isFollowingSavedPath = active.followingSavedPath
        if (active.routeGeometry.isNotEmpty()) {
            savedRouteLoadAttempted = true
            drawRouteOnMap(org.osmdroid.views.overlay.Polyline().apply {
                setPoints(active.routeGeometry.map { GeoPoint(it.latitude, it.longitude) })
            })
        }
        binding.tvNavigationStatus.text = if (mode == MODE_RECORDING) "Grabando ruta" else "Guía en marcha"
        BlackBox.event("ui", "pantalla_reenganchada")
    }
    
    /**
     * 🎯 Actualiza la UI con el estado de navegación guiada
     */
    private fun updateNavigationUI(navState: com.blindnav.app.domain.navigation.GuidedNavigationState) {
        updateAlignButton()
        if (navState.hasArrived) {
            binding.tvNavigationStatus.text = "Has llegado"
            binding.tvNavigationStatus.setTextColor(
                ContextCompat.getColor(this, com.blindnav.app.R.color.bn_ok)
            )
            return
        }
        if (!navState.isActive) return

        val cameraShouldBeEnabled = mode == MODE_SAFETY
        toggleCamera(cameraShouldBeEnabled)
        if (navState.isInCrossingMode) safetyAnalyzer.enableCrossingGuardMode()
        else safetyAnalyzer.disableCrossingGuardMode()

        if (!navState.locationReliable) {
            binding.tvNavigationStatus.text = "GPS impreciso: detente"
            binding.tvNavigationStatus.setTextColor(
                ContextCompat.getColor(this, com.blindnav.app.R.color.bn_warning)
            )
            return
        }
        
        // Actualizar checkpoint actual
        navState.currentCheckpoint?.let { checkpoint ->
            binding.tvNextCheckpoint.text = "Próximo: ${com.blindnav.app.domain.navigation.InstructionText.simplifyStreet(checkpoint.description)}"
        }
        
        // Actualizar instrucción actual si hay dirección
        navState.lastDirection?.let { direction ->
            val distanceText = if (direction.distanceMeters >= 1000) {
                String.format("%.1f km", direction.distanceMeters / 1000)
            } else {
                "${direction.distanceMeters.toInt()}m"
            }
            
            val instructionText = when {
                navState.recordedHeadingError != null -> {
                    val error = navState.recordedHeadingError
                    if (kotlin.math.abs(error) <= 15f) "Rumbo grabado alineado"
                    else "Corrige a la ${if (error > 0) "derecha" else "izquierda"}: ${kotlin.math.abs(error).toInt()}°"
                }
                navState.recordedInstruction != null -> navState.recordedInstruction
                navState.isInCrossingMode -> {
                    val error = navState.crossingHeadingErrorDegrees ?: 0f
                    when {
                        kotlin.math.abs(error) <= 15f -> "En el paso: vas recto"
                        error > 0 -> "En el paso: corrige a la derecha"
                        else -> "En el paso: corrige a la izquierda"
                    }
                }
                direction.isAhead -> "Próximo punto delante - $distanceText"
                else -> "En $distanceText: Busca las ${direction.clockHour}"
            }

            if (navState.recordedHeadingError != null) {
                binding.tvClockDirection.text = "Rumbo grabado"
                binding.tvDirectionArrow.rotation = navState.recordedHeadingError
            } else if (navState.isInCrossingMode) {
                val headingError = navState.crossingHeadingErrorDegrees ?: 0f
                binding.tvClockDirection.text = when {
                    kotlin.math.abs(headingError) <= 15f -> "Rumbo correcto"
                    headingError > 0 -> "Corrige a la derecha"
                    else -> "Corrige a la izquierda"
                }
                binding.tvDirectionArrow.rotation = headingError.coerceIn(-90f, 90f)
            } else {
                binding.tvClockDirection.text = getClockText(direction.clockHour)
                binding.tvDirectionArrow.rotation = (direction.clockHour - 12) * 30f
            }
            binding.tvDistanceToTarget.text = distanceText
            
            binding.tvCurrentInstruction.apply {
                text = instructionText
                visibility = View.VISIBLE
            }
            
            // Cambiar color si está en modo cruce
            binding.tvCurrentInstruction.setTextColor(
                if (navState.isInCrossingMode) {
                    ContextCompat.getColor(this, com.blindnav.app.R.color.bn_warning)
                } else {
                    ContextCompat.getColor(this, com.blindnav.app.R.color.bn_ok)
                }
            )
        }
        
        // Actualizar estado de navegación
        binding.tvNavigationStatus.text = "Guiando: punto ${navState.currentIndex + 1} de ${navState.totalCheckpoints}"
    }

    private fun updateDirectionUI(orientation: UserOrientation) {
        if (mode == MODE_NAVIGATION && (destinationLat != 0.0 || destinationLon != 0.0)) {
            // Create user location
            val userLocation = orientation.toLocation()
            
            // Create target location
            val targetLocation = Location("target").apply {
                latitude = destinationLat
                longitude = destinationLon
            }
            
            // Calculate tactical direction using the correct API
            val direction = tacticalEngine.calculateDirection(
                userHeading = orientation.bearing,
                userLocation = userLocation,
                targetLocation = targetLocation
            )
            
            // Update UI
            binding.tvClockDirection.text = getClockText(direction.clockHour)
            binding.tvDistanceToTarget.text = formatDistance(direction.distanceMeters)
            
            // Rotate arrow
            val rotation = (direction.clockHour - 12) * 30f
            binding.tvDirectionArrow.rotation = rotation
            
            // Check if arrived
            if (direction.distanceMeters < 15) {
                audioManager.speakNavigation("Has llegado a tu destino")
                feedbackManager.vibrateSuccess()
                stopAndExit()
            }
        }
    }

    private fun getClockText(hour: Int): String {
        return when (hour) {
            12 -> "12 en punto"
            1 -> "1 en punto"
            2 -> "2 en punto"
            3 -> "3 en punto"
            6 -> "6 en punto"
            9 -> "9 en punto"
            else -> "$hour en punto"
        }
    }

    private fun formatDistance(meters: Float): String {
        return if (meters >= 1000) {
            String.format("%.1f km", meters / 1000)
        } else {
            "${meters.toInt()}m"
        }
    }

    // ============================================
    // RECORDING
    // ============================================

    private suspend fun createNewRoute(): Long {
        val route = com.blindnav.app.data.db.entity.Route(
            name = "Ruta ${java.text.SimpleDateFormat("dd/MM HH:mm").format(java.util.Date())}",
            description = "Ruta grabada",
            createdAt = System.currentTimeMillis(),
            isActive = false
        )
        return database.routeDao().insert(route)
    }

    private fun captureAnchor(): UserOrientation? {
        if (currentRouteId <= 0 || recordingWriteInProgress || stoppingRecording || instructionEditor != null || dictationAnchor != null) return null
        if (pendingManeuver != null) {
            audioManager.confirm("Marca primero Acaba aquí o cancela el tramo pendiente.")
            return null
        }
        val orientation = locationSensorManager.getCurrentOrientation()
        if (System.currentTimeMillis() - orientation.timestamp !in 0..5_000L ||
            orientation.accuracy !in 0f..12f || !locationSensorManager.isHeadingReliable()) {
            audioManager.confirm("Espera un GPS preciso y calibra la brújula. Mantén el móvil apuntando hacia delante.")
            return null
        }
        return orientation
    }

    private fun beginDictation(type: EventType? = null) {
        val anchor = captureAnchor() ?: return
        audioManager.clearGuidance()
        audioManager.holdSpeech(true)
        dictationAnchor = anchor
        dictationType = type
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Dicta la instrucción de este punto. Por ejemplo: ahora sigue recto.")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        try {
            dictationLauncher.launch(intent)
        } catch (e: android.content.ActivityNotFoundException) {
            dictationAnchor = null
            dictationType = null
            audioManager.holdSpeech(false)
            audioManager.confirm("Dictado no disponible. Puedes escribir la instrucción.")
            reviewInstruction("", anchor, type)
        }
    }

    private fun reviewInstruction(text: String, anchor: UserOrientation, forcedType: EventType?) {
        val input = EditText(this).apply {
            setText(text)
            hint = "Instrucción que se repetirá en este punto"
            contentDescription = hint
            minLines = 2
            maxLines = 5
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Revisar instrucción")
            .setMessage("Se guardará donde pulsaste dictar. Para rectos y cruces, apunta hacia el tramo que vas a recorrer.")
            .setView(input)
            .setNegativeButton("Cancelar", null)
            .setNeutralButton("Escuchar") { _, _ -> }
            .setPositiveButton("Guardar", null)
            .create()
        instructionEditor = dialog
        dialog.setOnDismissListener { instructionEditor = null }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                audioManager.speakNavigation(input.text.toString())
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val sentence = input.text.toString().trim()
                if (sentence.isBlank()) { input.error = "Escribe o dicta una instrucción"; return@setOnClickListener }
                val type = forcedType ?: RecordedInstructionParser.type(sentence)
                persistInstruction(sentence, anchor, type)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun beginRecordedSection(type: EventType, text: String) {
        val anchor = captureAnchor() ?: return
        persistInstruction(text, anchor, type, explicitEnd = true)
    }

    private fun persistInstruction(text: String, anchor: UserOrientation, type: EventType, explicitEnd: Boolean = false) {
        if (recordingWriteInProgress || stoppingRecording) return
        recordingWriteInProgress = true
        lifecycleScope.launch {
            try {
                recordingMutex.withLock {
                    val event = database.withTransaction {
                        val order = (database.mapEventDao().getMaxOrderIndex(currentRouteId) ?: -1) + 1
                        val event = MapEvent(routeId = currentRouteId, type = type,
                            latitude = anchor.latitude, longitude = anchor.longitude,
                            bearing = anchor.bearing, gpsAccuracy = anchor.accuracy,
                            description = text, orderIndex = order, createdAt = anchor.timestamp,
                            targetBearing = if (RecordedInstructionParser.locksHeading(text, type)) anchor.bearing else null,
                            hasExplicitEnd = explicitEnd)
                        database.pathPointDao().insert(PathPoint(routeId = currentRouteId,
                            latitude = anchor.latitude, longitude = anchor.longitude, timestamp = anchor.timestamp))
                        event.copy(id = database.mapEventDao().insert(event))
                    }
                    if (type == EventType.TURN || explicitEnd) {
                        pendingManeuver = event
                    }
                    if (type == EventType.CROSSING) refineCrossingWithCamera(event)
                    binding.tvNextCheckpoint.text = "Guardada: $text"
                    updateRecordingButtons()
                    audioManager.speakNavigation(if (explicitEnd)
                        "Inicio guardado. ${if (type == EventType.TURN) "Haz el giro" else "Recorre el tramo"} con el móvil apuntando hacia delante. Pulsa Acaba aquí al terminar."
                        else "Guardada: $text" + if (type == EventType.TURN)
                            " Haz el giro y pulsa Acaba aquí con el móvil hacia delante." else "")
                    feedbackManager.vibrateConfirmation()
                }
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo guardar la instrucción", e)
                audioManager.speakNavigation("No se ha guardado la instrucción. Vuelve a intentarlo.")
            } finally { recordingWriteInProgress = false }
        }
    }

    /**
     * La cámara mide la dirección real de las franjas y se guarda en la ruta como rumbo del
     * paso de cebra. Si no se ven, se queda el de la brújula y se dice.
     */
    private fun refineCrossingWithCamera(event: MapEvent) {
        val active = session ?: return
        audioManager.confirm("Midiendo el paso de cebra con la cámara. Apunta a las franjas, quieto, unos segundos.")
        active.measureCrossingAxis { axis ->
            lifecycleScope.launch {
                if (axis == null) {
                    audioManager.confirm("No he visto las franjas. Guardo la dirección de la brújula.")
                    BlackBox.event("crossing_measure", "sin franjas brújula=${event.bearing}")
                    return@launch
                }
                val difference = RouteGeometry.signedHeadingError(event.bearing, axis)
                BlackBox.event("crossing_measure", "camara=$axis brujula=${event.bearing} dif=$difference")
                if (kotlin.math.abs(difference) > 35f) {
                    audioManager.confirm("La cámara y la brújula no coinciden. Guardo la dirección de la brújula; " +
                        "comprueba que apuntas al otro lado del paso.")
                    return@launch
                }
                try {
                    recordingMutex.withLock {
                        val updated = event.copy(targetBearing = axis, bearing = axis)
                        database.mapEventDao().update(updated)
                        if (pendingManeuver?.id == event.id) pendingManeuver = updated
                    }
                    audioManager.confirm("Paso de cebra medido con la cámara. Ya puedes cruzar con el acompañante " +
                        "y pulsar Acaba aquí en la otra acera.")
                } catch (e: Exception) {
                    Log.e(TAG, "No se pudo guardar la medida del paso", e)
                }
            }
        }
    }

    private fun finishRecordedManeuver() {
        val maneuver = pendingManeuver ?: return
        if (recordingWriteInProgress) return
        val end = locationSensorManager.getCurrentOrientation()
        if (!locationSensorManager.isHeadingReliable() || System.currentTimeMillis() - end.timestamp !in 0..5_000L || end.accuracy !in 0f..12f) {
            audioManager.confirm("Espera un GPS y una brújula fiables para guardar el final.")
            return
        }
        val angle = RouteGeometry.signedHeadingError(maneuver.bearing, end.bearing)
        val requestedSide = RecordedInstructionParser.turnSide(maneuver.description)
        if (maneuver.type == EventType.TURN &&
            (kotlin.math.abs(angle) < 15f || (requestedSide != null && angle * requestedSide < 0))) {
            audioManager.speakNavigation("El rumbo medido no coincide con el giro indicado. Apunta el móvil hacia la salida del giro y vuelve a marcar el final.")
            return
        }
        val length = RouteGeometry.distanceMeters(GeoCoordinate(maneuver.latitude, maneuver.longitude),
            GeoCoordinate(end.latitude, end.longitude))
        if (maneuver.type != EventType.TURN && (length < 3.0 || end.timestamp <= maneuver.createdAt)) {
            audioManager.speakNavigation("El GPS aún no distingue el final del inicio. Espera una posición nueva en el final del tramo.")
            return
        }
        recordingWriteInProgress = true
        lifecycleScope.launch {
            try {
                recordingMutex.withLock {
                    database.withTransaction {
                        database.mapEventDao().update(maneuver.copy(
                            // A crossing/straight keeps its START compass heading, even if
                            // the phone rotates while pressing Finish on the far pavement.
                            targetBearing = if (maneuver.type == EventType.TURN) end.bearing else maneuver.targetBearing,
                            turnDegrees = if (maneuver.type == EventType.TURN) angle else null,
                            endLatitude = if (maneuver.hasExplicitEnd) end.latitude else null,
                            endLongitude = if (maneuver.hasExplicitEnd) end.longitude else null,
                            endedAt = if (maneuver.hasExplicitEnd) end.timestamp else null))
                        database.pathPointDao().insert(PathPoint(routeId = currentRouteId,
                            latitude = end.latitude, longitude = end.longitude, timestamp = end.timestamp))
                    }
                    pendingManeuver = null
                    updateRecordingButtons()
                    binding.tvNextCheckpoint.text = "Inicio y final guardados. Puedes marcar el siguiente tramo."
                    audioManager.speakNavigation(if (maneuver.type == EventType.TURN)
                        "Giro guardado: ${kotlin.math.abs(angle).toInt()} grados hacia la ${if (angle >= 0) "derecha" else "izquierda"}."
                        else "Inicio y final guardados. Tramo de unos ${length.toInt()} metros con el rumbo de brújula del inicio.")
                    feedbackManager.vibrateConfirmation()
                }
            } catch (e: Exception) {
                audioManager.speakNavigation("No se pudo guardar el final. Vuelve a pulsar Acaba aquí.")
            } finally { recordingWriteInProgress = false }
        }
    }

    private fun cancelRecordedSection() {
        val pending = pendingManeuver ?: return
        if (recordingWriteInProgress) return
        recordingWriteInProgress = true
        lifecycleScope.launch {
            try {
                recordingMutex.withLock { database.mapEventDao().delete(pending) }
                pendingManeuver = null
                updateRecordingButtons()
                binding.tvNextCheckpoint.text = "Tramo cancelado. Puedes marcar otro inicio."
                audioManager.speakNavigation("Tramo cancelado. La ruta sigue grabándose.")
            } catch (e: Exception) {
                audioManager.speakNavigation("No se pudo cancelar el tramo. Vuelve a intentarlo.")
            } finally { recordingWriteInProgress = false }
        }
    }

    // ============================================
    // CAJA NEGRA, SERVICIO, SENSORES Y PASO DE CEBRA
    // ============================================

    /** Fin explícito de la guía (Detener, atrás, notificación): se cierra la sesión y el servicio. */
    private fun endGuidance() {
        GuidanceForegroundService.onStopRequested = null
        if (session != null) {
            GuidanceForegroundService.stop(this)
            GuidanceSession.end()
            session = null
        }
    }

    /** Botones del recorrido: marcar problema, estado de sensores, comando de voz y alinear. */
    private fun setupAssistButtons() {
        val density = resources.displayMetrics.density
        fun button(label: String, description: String, action: () -> Unit) = MaterialButton(this).apply {
            text = label
            textSize = 17f
            contentDescription = description
            minHeight = (68 * density).toInt()
            setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (6 * density).toInt()
            }
            setOnClickListener { BlackBox.event("button", label); audioManager.tick(); action() }
        }
        fun row(vararg buttons: MaterialButton) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            buttons.forEach { addView(it) }
        }
        val first = row(
            button("Marcar problema", "Marcar problema en este punto del recorrido") { markProblem() },
            button("Sensores", "¿Cómo están los sensores?") { announceSensorStatus() })
        val voice = button("Comando de voz", "Comando de voz: marcar problema, sensores, repetir o paso de cebra") { listenForCommand() }
        if (mode == MODE_RECORDING) {
            // Dentro del panel de grabación, siempre visibles aunque haya un tramo pendiente.
            binding.recordingActions.addView(first)
            binding.recordingActions.addView(row(voice))
            return
        }
        val align = button("Paso de cebra", "Alinear en paso de cebra con la cámara") { toggleManualCrossing() }
        alignButton = align
        val panel = LinearLayout(this).apply {
            id = View.generateViewId()
            orientation = LinearLayout.VERTICAL
            addView(first)
            addView(row(voice, align))
        }
        val params = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams(0,
            androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.WRAP_CONTENT).apply {
            startToStart = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
            endToEnd = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
            bottomToTop = binding.bottomControls.id
            marginStart = (12 * density).toInt()
            marginEnd = (6 * density).toInt()
        }
        binding.rootLayout.addView(panel, params)
        assistPanel = panel
    }

    private fun markProblem() {
        if (!BlackBox.isRecording) {
            audioManager.confirm("No se están guardando los datos del recorrido. Actívalo en Ajustes.")
            return
        }
        val orientation = locationSensorManager.getCurrentOrientation()
        BlackBox.event("mark", "lat=${orientation.latitude} lon=${orientation.longitude} " +
            "instruccion=${guidedNavigationManager.state.value.currentIndex}")
        feedbackManager.vibrateConfirmation()
        audioManager.confirm("Problema marcado.")
    }

    private fun currentSensorReliability(): SensorReliability {
        val now = System.currentTimeMillis()
        val location = locationSensorManager.getLastKnownLocation()
        return SensorReliability(
            gps = SensorReliabilityEvaluator.gps(location?.let { now - it.time },
                location?.takeIf { it.hasAccuracy() }?.accuracy),
            compass = SensorReliabilityEvaluator.compass(locationSensorManager.headingAgeMs(),
                locationSensorManager.headingSensorAccuracy(), session?.imuSource?.fieldMicroTesla),
            camera = session?.crossingAssist?.cameraStatus() ?: SensorReliabilityEvaluator.camera(false, null, null, null))
    }

    /** "¿Cómo están los sensores?": lo dice en voz alta y lo deja en la caja negra. */
    private fun announceSensorStatus() {
        val reliability = currentSensorReliability()
        BlackBox.event("sensors", reliability.logDetail())
        audioManager.confirm(reliability.spokenSummary())
    }

    private fun listenForCommand() {
        audioManager.clearGuidance()
        // La guía calla mientras se escucha: si no, el micrófono oye la voz de la app.
        audioManager.holdSpeech(true)
        try {
            voiceCommandLauncher.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Di: marcar problema, sensores, repetir o paso de cebra")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            })
        } catch (e: android.content.ActivityNotFoundException) {
            audioManager.holdSpeech(false)
            audioManager.confirm("El reconocimiento de voz no está disponible. Usa los botones.")
        }
    }

    private fun handleVoiceCommand(text: String) {
        BlackBox.event("voice_command", text)
        when (GuidanceVoiceCommandParser.parse(text)) {
            GuidanceVoiceCommand.MARK_PROBLEM -> markProblem()
            GuidanceVoiceCommand.SENSOR_STATUS -> announceSensorStatus()
            GuidanceVoiceCommand.REPEAT -> guidedNavigationManager.repeatInstruction()
            GuidanceVoiceCommand.STOP -> stopAndExit()
            GuidanceVoiceCommand.ALIGN_CROSSING ->
                if (mode == MODE_NAVIGATION) toggleManualCrossing()
                else audioManager.confirm("La alineación solo está disponible al seguir una ruta.")
            GuidanceVoiceCommand.UNKNOWN ->
                audioManager.confirm("No conozco ese comando. Puedes decir: marcar problema, sensores, repetir o paso de cebra.")
        }
    }

    /** Alineación activada a mano, fuera de un tramo de paso de cebra grabado. */
    private fun toggleManualCrossing() {
        session?.toggleManualCrossing()
        updateAlignButton()
    }

    private fun updateAlignButton() {
        alignButton?.text = if (session?.isAligning == true) "Parar cámara" else "Paso de cebra"
    }

    // ============================================
    // LIFECYCLE
    // ============================================
    
    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
        myLocationOverlay?.enableMyLocation()
    }
    
    override fun onPause() {
        super.onPause()
        binding.mapView.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLong("recordingRouteId", currentRouteId)
        dictationAnchor?.let {
            outState.putDouble("dictationLatitude", it.latitude)
            outState.putDouble("dictationLongitude", it.longitude)
            outState.putFloat("dictationBearing", it.bearing)
            outState.putFloat("dictationAccuracy", it.accuracy)
            outState.putLong("dictationTimestamp", it.timestamp)
            outState.putString("dictationType", dictationType?.name)
        }
        super.onSaveInstanceState(outState)
    }
    
    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "BlindNav::NavigationWakeLock"
            )
        }
        wakeLock?.acquire(60 * 60 * 1000L) // Máximo 1 hora
        Log.d(TAG, "🔋 WakeLock adquirido")
    }
    
    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
                Log.d(TAG, "🔋 WakeLock liberado")
            }
        }
        wakeLock = null
    }

    // ============================================
    // CLEANUP
    // ============================================

    private fun stopAndExit() {
        if (mode == MODE_RECORDING && currentRouteId > 0) {
            if (recordingWriteInProgress || instructionEditor != null || dictationAnchor != null || stoppingRecording) return
            if (pendingManeuver != null) {
                audioManager.speakNavigation("Antes de guardar la ruta, pulsa Acaba aquí o cancela el tramo pendiente.")
                return
            }
            val end = locationSensorManager.getCurrentOrientation()
            if (System.currentTimeMillis() - end.timestamp !in 0..5_000L || end.accuracy !in 0f..12f) {
                // Sin GPS no se puede guardar el final, pero siempre se debe poder salir.
                offerExitWithoutSaving()
                return
            }
            stoppingRecording = true
            lifecycleScope.launch {
                try {
                    recordingMutex.withLock {
                        database.pathPointDao().insert(PathPoint(routeId = currentRouteId,
                            latitude = end.latitude, longitude = end.longitude, timestamp = System.currentTimeMillis()))
                    }
                    Toast.makeText(this@NavigationActivity, "Ruta e instrucciones guardadas", Toast.LENGTH_LONG).show()
                    closeNavigation()
                } catch (e: Exception) {
                    stoppingRecording = false
                    audioManager.speakNavigation("No se pudo guardar el final de la ruta. Vuelve a intentarlo.")
                }
            }
            return
        }
        closeNavigation()
    }

    private var exitDialog: AlertDialog? = null

    private fun offerExitWithoutSaving() {
        if (exitDialog?.isShowing == true) return
        audioManager.confirm("No hay GPS preciso para guardar el final de la ruta. " +
            "Elige: seguir grabando, o salir sin guardar esta ruta.")
        exitDialog = AlertDialog.Builder(this)
            .setTitle("Sin GPS preciso")
            .setMessage("No se puede guardar el final de la ruta ahora. Puedes esperar al GPS o salir sin guardar.")
            .setNegativeButton("Seguir grabando") { _, _ -> audioManager.confirm("Sigo grabando.") }
            .setPositiveButton("Salir sin guardar") { _, _ -> discardRecordingAndExit() }
            .show()
    }

    /** Borra la ruta en grabación (con lo grabado hasta ahora) y sale. */
    private fun discardRecordingAndExit() {
        val id = currentRouteId
        stoppingRecording = true
        lifecycleScope.launch {
            try {
                recordingMutex.withLock {
                    database.routeDao().getRouteById(id)?.let { database.routeDao().delete(it) }
                }
                BlackBox.event("recording", "descartada route=$id")
                audioManager.confirm("Ruta descartada.")
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo borrar la ruta", e)
            }
            currentRouteId = -1
            closeNavigation()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { stopAndExit() }

    private fun closeNavigation() {
        navigationJob?.cancel()
        sonarFeedback.stop()
        if (::cameraSource.isInitialized) cameraSource.stopCamera()
        releaseWakeLock()

        if (session == null) {
            locationSensorManager.stopTracking()
            guidedNavigationManager.stopNavigation()
        }
        endGuidance()
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()

        releaseWakeLock()
        if (::cameraSource.isInitialized) cameraSource.release()
        if (::feedbackManager.isInitialized) feedbackManager.release()
        if (::sonarFeedback.isInitialized) sonarFeedback.release()

        val active = session
        if (active != null) {
            // Si la pantalla se cierra de verdad, la guía termina. Si Android solo la
            // destruye (memoria, pantalla apagada), la guía sigue en el servicio.
            active.onRerouteRequested = null
            GuidanceForegroundService.onStopRequested = null
            if (isFinishing) endGuidance()
            else BlackBox.event("ui", "pantalla_destruida_guia_sigue")
            session = null
        } else if (mode == MODE_SAFETY) {
            if (::audioManager.isInitialized) audioManager.release()
            if (::locationSensorManager.isInitialized) locationSensorManager.stopTracking()
            if (::guidedNavigationManager.isInitialized) guidedNavigationManager.release()
        }
    }
}
