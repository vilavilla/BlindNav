package com.blindnav.app.ui.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.blindnav.app.domain.model.AudioMessage
import com.blindnav.app.domain.model.AudioPriority
import com.blindnav.app.domain.model.HazardLevel
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * PriorityAudioManager - Gestor de Audio Inteligente con Prioridades
 * 
 * ARQUITECTURA DE PRIORIDADES:
 * ┌─────────────────────────────────────────────────────────┐
 * │  SAFETY (Prioridad 4) - INTERRUMPE TODO                 │
 * │  CROSSING (Prioridad 3) - avisos del paso de cebra:     │
 * │  interrumpen la navegación, nunca a un obstáculo        │
 * │  • Beeps de obstáculos                                  │
 * │  • Alarmas de peligro crítico                           │
 * │  • Vibración de emergencia                              │
 * ├─────────────────────────────────────────────────────────┤
 * │  NAVIGATION (Prioridad 2) - Espera si hay Safety        │
 * │  • "Gira a la derecha en 10 metros"                     │
 * │  • "Continúa recto"                                     │
 * │  • Instrucciones de ruta                                │
 * ├─────────────────────────────────────────────────────────┤
 * │  SYSTEM (Prioridad 1) - Se encola, puede descartarse    │
 * │  • "Ruta calculada"                                     │
 * │  • "Navegación iniciada"                                │
 * │  • Confirmaciones                                       │
 * └─────────────────────────────────────────────────────────┘
 * 
 * RESOLUCIÓN DE CONFLICTOS:
 * - Si llega SAFETY mientras NAV está hablando → NAV se interrumpe inmediatamente
 * - Si llega NAV mientras SYSTEM habla → SYSTEM se interrumpe
 * - Si llega SAFETY mientras otro SAFETY suena → Se encola (no se pierde)
 * - Mensajes SYSTEM antiguos (>3s) se descartan automáticamente
 */
class PriorityAudioManager(private val context: Context) {

    companion object {
        private const val TAG = "PriorityAudioManager"
        private const val SYSTEM_MESSAGE_TTL_MS = 10_000L // Time-to-live para mensajes SYSTEM
        private const val SAFETY_COOLDOWN_MS = 300L     // Cooldown entre beeps de safety
    }

    // ============================================
    // COMPONENTES DE AUDIO
    // ============================================
    
    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    
    private val toneGenerator: ToneGenerator by lazy {
        ToneGenerator(AudioManager.STREAM_ALARM, 100)
    }
    
    private val vibrator: Vibrator by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibratorManager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vibratorManager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }
    
    private val audioManager: AudioManager by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    // ============================================
    // COLAS DE PRIORIDAD
    // ============================================
    
    // Cola para mensajes de cada prioridad
    private val safetyQueue = ConcurrentLinkedQueue<AudioMessage>()
    private val crossingQueue = ConcurrentLinkedQueue<AudioMessage>()
    /** Respuestas a botones: van antes que la navegación y nunca caducan. */
    private val confirmQueue = java.util.concurrent.ConcurrentLinkedDeque<AudioMessage>()
    /** Frase que está sonando (para repetirla si la corta un aviso más urgente). */
    @Volatile private var currentMessage: AudioMessage? = null
    @Volatile private var currentUtteranceId: String? = null
    @Volatile private var currentFromConfirm = false
    /** Mientras se escucha un comando de voz no se empieza a hablar (salvo seguridad). */
    @Volatile private var speechHeld = false
    private val navigationQueue = java.util.concurrent.ConcurrentLinkedDeque<AudioMessage>()
    private val systemQueue = ConcurrentLinkedQueue<AudioMessage>()
    
    // Estado actual
    private var currentPriority: AudioPriority? = null
    private var isSpeaking = false
    private var lastSafetyBeepTime = 0L
    
    // Scope de coroutinas
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var processingJob: Job? = null
    
    // Flow para notificar cambios de estado
    private val _audioState = MutableStateFlow<AudioState>(AudioState.Idle)
    val audioState: StateFlow<AudioState> = _audioState.asStateFlow()

    // ============================================
    // INICIALIZACIÓN
    // ============================================
    
    init {
        initializeTts()
        startQueueProcessor()
    }
    
    private fun initializeTts() {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.let { engine ->
                    val result = engine.setLanguage(Locale("es", "ES"))
                    if (result == TextToSpeech.LANG_MISSING_DATA ||
                        result == TextToSpeech.LANG_NOT_SUPPORTED) {
                        // Segundo intento: español genérico sin región
                        val fallbackResult = engine.setLanguage(Locale("es"))
                        if (fallbackResult == TextToSpeech.LANG_MISSING_DATA ||
                            fallbackResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                            // El dispositivo no tiene TTS en español instalado.
                            // NO cambiar a inglés — se dejará sin voz hasta que el
                            // usuario instale el paquete de voz español.
                            Log.e(TAG, "TTS: Español no disponible en este dispositivo. " +
                                "Instala 'Google Text-to-Speech' con voz española.")
                        }
                    }
                    
                    // Configurar velocidad para claridad
                    engine.setSpeechRate(1.0f)
                    engine.setPitch(1.0f)
                    // Canal de guía de navegación: Android lo mezcla bien con TalkBack
                    // (que usa el canal de accesibilidad) y respeta su volumen propio.
                    engine.setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                    
                    // Listener para saber cuándo termina de hablar
                    engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            isSpeaking = true
                            _audioState.value = AudioState.Speaking(currentPriority ?: AudioPriority.SYSTEM)
                        }
                        
                        override fun onDone(utteranceId: String?) {
                            // Un aviso cortado termina tarde: no debe dar por acabada la frase nueva.
                            if (utteranceId != currentUtteranceId) return
                            isSpeaking = false
                            currentPriority = null
                            currentMessage = null
                            _audioState.value = AudioState.Idle
                        }
                        
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            if (utteranceId != currentUtteranceId) return
                            isSpeaking = false
                            currentPriority = null
                            currentMessage = null
                            _audioState.value = AudioState.Idle
                        }
                    })
                    
                    isTtsReady = true
                    Log.d(TAG, "TTS inicializado correctamente")
                }
            } else {
                Log.e(TAG, "Error inicializando TTS: $status")
            }
        }
    }

    // ============================================
    // API PÚBLICA - ENCOLAR MENSAJES
    // ============================================
    
    /**
     * Encola un mensaje con la prioridad especificada.
     */
    /**
     * Con TalkBack activo y la pantalla encendida, los avisos de menús y botones (SYSTEM)
     * los lee el propio TalkBack: así no suenan dos voces a la vez. Las instrucciones de
     * ruta, el paso de cebra y los obstáculos siempre usan la voz de la app, porque deben
     * oírse también con la pantalla apagada.
     */
    private fun announceThroughTalkBack(text: String): Boolean {
        if (com.blindnav.app.data.logging.BlackBoxSettings(context).appVoiceInMenus) return false
        val accessibility = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
            as? android.view.accessibility.AccessibilityManager ?: return false
        if (!accessibility.isEnabled || !accessibility.isTouchExplorationEnabled) return false
        val power = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        if (power?.isInteractive != true) return false
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                @Suppress("DEPRECATION")
                val event = if (Build.VERSION.SDK_INT >= 30)
                    android.view.accessibility.AccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_ANNOUNCEMENT)
                else android.view.accessibility.AccessibilityEvent.obtain(android.view.accessibility.AccessibilityEvent.TYPE_ANNOUNCEMENT)
                event.packageName = context.packageName
                event.className = javaClass.name
                event.text.add(text)
                accessibility.sendAccessibilityEvent(event)
            } catch (e: Exception) {
                Log.w(TAG, "TalkBack no aceptó el aviso; se usa la voz de la app", e)
                speakInternal(AudioMessage(text, AudioPriority.SYSTEM))
            }
        }
        com.blindnav.app.data.logging.BlackBox.say(text, "TALKBACK")
        return true
    }

    fun speak(text: String, priority: AudioPriority) {
        if (priority == AudioPriority.SYSTEM && announceThroughTalkBack(text)) return
        val message = AudioMessage(text, priority)
        
        when (priority) {
            AudioPriority.SAFETY -> {
                safetyQueue.offer(message)
                // Safety es urgente - procesar inmediatamente
                processImmediately()
            }
            AudioPriority.CROSSING -> {
                // Un aviso de alineación solo vale en el momento: el nuevo sustituye al pendiente.
                crossingQueue.clear()
                crossingQueue.offer(message)
                processImmediately()
            }
            AudioPriority.NAVIGATION -> {
                navigationQueue.offer(message)
            }
            AudioPriority.SYSTEM -> {
                // Limpiar mensajes SYSTEM antiguos
                cleanOldSystemMessages()
                systemQueue.offer(message)
            }
        }
        
        Log.d(TAG, "Mensaje encolado: [$priority] $text")
    }
    
    /**
     * Emite alerta de seguridad (beep + vibración + voz opcional).
     */
    fun alertSafety(hazardLevel: HazardLevel, spokenMessage: String? = null) {
        val now = System.currentTimeMillis()
        
        // Cooldown para evitar spam de beeps
        if (now - lastSafetyBeepTime < SAFETY_COOLDOWN_MS && hazardLevel != HazardLevel.CRITICAL) {
            return
        }
        lastSafetyBeepTime = now
        
        // Interrumpir cualquier cosa que esté sonando
        if (currentPriority != AudioPriority.SAFETY) {
            interruptCurrentAudio()
        }
        
        currentPriority = AudioPriority.SAFETY
        _audioState.value = AudioState.Speaking(AudioPriority.SAFETY)
        
        when (hazardLevel) {
            HazardLevel.SAFE -> {
                // No hacer nada en SAFE
            }
            HazardLevel.WARNING -> {
                // Beep corto + vibración suave
                scope.launch(Dispatchers.IO) {
                    toneGenerator.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
                    vibratePattern(longArrayOf(0, 100))
                }
            }
            HazardLevel.CRITICAL -> {
                // Alarma urgente + vibración fuerte + voz
                scope.launch(Dispatchers.IO) {
                    // Patrón de alarma: beep-beep-beeeep
                    toneGenerator.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 100)
                    delay(150)
                    toneGenerator.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 100)
                    delay(150)
                    toneGenerator.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 300)
                    
                    // Vibración de emergencia
                    vibratePattern(longArrayOf(0, 200, 100, 200, 100, 400))
                }
                
                // Mensaje de voz si se proporciona
                spokenMessage?.let {
                    speak(it, AudioPriority.SAFETY)
                }
            }
        }
    }
    
    /**
     * Emite instrucción de navegación.
     */
    fun speakNavigation(instruction: String) {
        speak(instruction, AudioPriority.NAVIGATION)
    }

    /**
     * Aviso corto del paso de cebra: interrumpe la navegación, nunca a un obstáculo.
     */
    fun speakCrossing(text: String) {
        speak(text, AudioPriority.CROSSING)
    }

    /** True mientras suena o espera una instrucción de ruta (no cuenta los avisos de cruce). */
    fun isNavigationSpeechPending(): Boolean =
        navigationQueue.isNotEmpty() || (isSpeaking && currentPriority == AudioPriority.NAVIGATION)

    /**
     * Respuesta a una pulsación: vibración y pitido corto al instante, y la frase en
     * cuanto acabe lo que esté sonando (sin perderse aunque haya cola). Con TalkBack y la
     * pantalla encendida, la frase la dice TalkBack.
     */
    fun confirm(text: String) {
        tick()
        if (announceThroughTalkBack(text)) return
        confirmQueue.offer(AudioMessage(text, AudioPriority.NAVIGATION))
        processImmediately()
    }

    /** Solo la vibración y el pitido de "pulsado". */
    fun tick() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
            } else {
                vibrator.vibrate(VibrationEffect.createOneShot(30, VibrationEffect.DEFAULT_AMPLITUDE))
            }
            clickTone?.startTone(ToneGenerator.TONE_PROP_ACK, 70)
        } catch (e: Exception) {
            Log.w(TAG, "Sin vibración o pitido de confirmación", e)
        }
    }

    private val clickTone: ToneGenerator? by lazy {
        try { ToneGenerator(AudioManager.STREAM_MUSIC, 60) } catch (e: Exception) { null }
    }

    /** Detiene la voz mientras el micrófono escucha (si no, la app se oye a sí misma). */
    fun holdSpeech(hold: Boolean) {
        speechHeld = hold
        if (hold && currentPriority != AudioPriority.SAFETY) interruptCurrentAudio()
    }

    fun isVoiceBusy(): Boolean = isSpeaking || navigationQueue.isNotEmpty() || safetyQueue.isNotEmpty() ||
        confirmQueue.isNotEmpty() || speechHeld

    /** Drop outdated guidance after GPS loss or before opening the microphone. */
    /** Vacía las instrucciones pendientes; las respuestas a botones se conservan. */
    fun clearGuidance() {
        navigationQueue.clear()
        systemQueue.clear()
        if (currentPriority != AudioPriority.SAFETY) {
            interruptCurrentAudio()
            currentPriority = null
            _audioState.value = AudioState.Idle
        }
    }
    
    /**
     * Emite confirmación del sistema.
     */
    fun speakSystem(message: String) {
        speak(message, AudioPriority.SYSTEM)
    }

    // ============================================
    // PROCESADOR DE COLAS
    // ============================================
    
    private fun startQueueProcessor() {
        processingJob = scope.launch {
            while (isActive) {
                processNextMessage()
                delay(50) // Polling interval
            }
        }
    }
    
    private fun processNextMessage() {
        // Keep complete sentences and FIFO order. QUEUE_FLUSH used to cut off every
        // message when another message of the same priority arrived 50 ms later.
        if (!isTtsReady) return
        if (speechHeld && safetyQueue.isEmpty()) return
        val next = safetyQueue.peek() ?: crossingQueue.peek() ?: confirmQueue.peek() ?: navigationQueue.peek() ?: systemQueue.peek() ?: return
        if (isSpeaking && next.priority.level <= (currentPriority?.level ?: 0)) return
        // Si ya estamos hablando con prioridad alta, esperar
        if (isSpeaking && currentPriority == AudioPriority.SAFETY) {
            return
        }
        
        // Procesar en orden de prioridad
        val fromConfirm = safetyQueue.isEmpty() && crossingQueue.isEmpty() && confirmQueue.isNotEmpty()
        val message = safetyQueue.poll()
            ?: crossingQueue.poll()
            ?: confirmQueue.poll()
            ?: navigationQueue.poll()
            ?: systemQueue.poll()
        
        message?.let { msg ->
            // Si hay un mensaje de mayor prioridad, interrumpir
            if (isSpeaking && currentPriority != null) {
                if (msg.priority.level > currentPriority!!.level) {
                    // La frase cortada (respuesta a un botón o instrucción de ruta) se repite
                    // entera después del aviso: antes se perdía.
                    currentMessage?.takeIf { it.priority == AudioPriority.NAVIGATION }?.let { cut ->
                        if (currentFromConfirm) confirmQueue.offerFirst(cut) else navigationQueue.offerFirst(cut)
                    }
                    interruptCurrentAudio()
                } else if (msg.priority.level < currentPriority!!.level) {
                    // Re-encolar si es de menor prioridad
                    requeue(msg)
                    return
                }
            }
            
            currentFromConfirm = fromConfirm && msg.priority == AudioPriority.NAVIGATION
            speakInternal(msg)
        }
    }
    
    private fun processImmediately() {
        // Forzar procesamiento inmediato para mensajes SAFETY
        scope.launch {
            processNextMessage()
        }
    }
    
    private fun speakInternal(message: AudioMessage) {
        if (!isTtsReady) {
            Log.w(TAG, "TTS no está listo, descartando mensaje: ${message.text}")
            return
        }
        
        currentPriority = message.priority
        isSpeaking = true
        _audioState.value = AudioState.Speaking(message.priority)
        
        val utteranceId = "msg_${System.nanoTime()}"
        currentUtteranceId = utteranceId
        currentMessage = message
        
        tts?.speak(
            message.text,
            TextToSpeech.QUEUE_FLUSH,
            null,
            utteranceId
        )
        
        // Caja negra: cada mensaje hablado queda registrado con su hora.
        com.blindnav.app.data.logging.BlackBox.say(message.text, message.priority.name)
        Log.d(TAG, "Hablando [${message.priority}]: ${message.text}")
    }
    
    private fun interruptCurrentAudio() {
        tts?.stop()
        isSpeaking = false
        Log.d(TAG, "Audio interrumpido (prioridad anterior: $currentPriority)")
    }
    
    private fun requeue(message: AudioMessage) {
        when (message.priority) {
            AudioPriority.SAFETY -> safetyQueue.offer(message)
            AudioPriority.CROSSING -> crossingQueue.offer(message)
            AudioPriority.NAVIGATION -> navigationQueue.offer(message)
            AudioPriority.SYSTEM -> systemQueue.offer(message)
        }
    }
    
    private fun cleanOldSystemMessages() {
        val now = System.currentTimeMillis()
        systemQueue.removeIf { now - it.timestamp > SYSTEM_MESSAGE_TTL_MS }
    }

    // ============================================
    // VIBRACIÓN
    // ============================================
    
    private fun vibratePattern(pattern: LongArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val amplitudes = IntArray(pattern.size) { if (it % 2 == 0) 0 else 255 }
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, amplitudes, -1))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(pattern, -1)
        }
    }

    // ============================================
    // LIMPIEZA
    // ============================================
    
    fun release() {
        processingJob?.cancel()
        scope.cancel()
        
        tts?.stop()
        tts?.shutdown()
        tts = null
        
        try {
            toneGenerator.release()
        } catch (e: Exception) {
            // Ignorar
        }
        
        safetyQueue.clear()
        crossingQueue.clear()
        confirmQueue.clear()
        navigationQueue.clear()
        systemQueue.clear()
        try { clickTone?.release() } catch (e: Exception) { /* ya liberado */ }
        
        Log.d(TAG, "PriorityAudioManager liberado")
    }

    // ============================================
    // ESTADOS
    // ============================================
    
    sealed class AudioState {
        object Idle : AudioState()
        data class Speaking(val priority: AudioPriority) : AudioState()
    }
}
