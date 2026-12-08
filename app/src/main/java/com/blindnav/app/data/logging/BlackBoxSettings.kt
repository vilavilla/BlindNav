package com.blindnav.app.data.logging

import android.content.Context
import android.content.SharedPreferences
import com.blindnav.app.domain.crossing.CrosswalkGeometry

/** Ajustes de la caja negra y de los avisos del paso de cebra. */
class BlackBoxSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** "Guardar datos del recorrido para mejorar la app". */
    var logEnabled: Boolean
        get() = prefs.getBoolean(KEY_LOG, true)
        set(value) = prefs.edit().putBoolean(KEY_LOG, value).apply()

    /** Vídeo de la cámara. Desactivado salvo que el usuario lo active expresamente. */
    var videoEnabled: Boolean
        get() = prefs.getBoolean(KEY_VIDEO, false)
        set(value) = prefs.edit().putBoolean(KEY_VIDEO, value).apply()

    /**
     * Con TalkBack activo, los avisos de menús los lee TalkBack (false, por defecto) o
     * también la voz de la app (true). La guía siempre usa la voz de la app.
     */
    var appVoiceInMenus: Boolean
        get() = prefs.getBoolean(KEY_APP_VOICE_MENUS, false)
        set(value) = prefs.edit().putBoolean(KEY_APP_VOICE_MENUS, value).apply()

    var crossingTones: Boolean
        get() = prefs.getBoolean(KEY_TONES, true)
        set(value) = prefs.edit().putBoolean(KEY_TONES, value).apply()

    var crossingVoice: Boolean
        get() = prefs.getBoolean(KEY_VOICE, true)
        set(value) = prefs.edit().putBoolean(KEY_VOICE, value).apply()

    var crossingVibration: Boolean
        get() = prefs.getBoolean(KEY_VIBRATION, true)
        set(value) = prefs.edit().putBoolean(KEY_VIBRATION, value).apply()

    /** Altura de la cámara sobre el suelo, en metros (móvil en el pecho: 1,30). */
    var cameraHeightM: Float
        get() = prefs.getFloat(KEY_HEIGHT, CrosswalkGeometry.DEFAULT_CAMERA_HEIGHT_M)
        set(value) = prefs.edit().putFloat(KEY_HEIGHT, value.coerceIn(0.8f, 1.8f)).apply()

    /** Lo que mide un paso de esta persona; se ajusta solo con el GPS al andar. */
    var strideMeters: Float
        get() = prefs.getFloat("stride_m", com.blindnav.app.domain.navigation.RouteLocalizer.DEFAULT_STRIDE_M)
        set(value) = prefs.edit().putFloat("stride_m", value.coerceIn(0.45f, 0.95f)).apply()

    /** Marca de un cierre inesperado pendiente de anunciar por voz. */
    var crashPendingAt: Long
        get() = prefs.getLong(KEY_CRASH, 0L)
        set(value) { prefs.edit().putLong(KEY_CRASH, value).commit() }

    var lastCrashRestartAt: Long
        get() = prefs.getLong(KEY_CRASH_RESTART, 0L)
        set(value) { prefs.edit().putLong(KEY_CRASH_RESTART, value).commit() }

    private companion object {
        const val FILE = "blindnav_settings"
        const val KEY_LOG = "log_enabled"
        const val KEY_VIDEO = "video_enabled"
        const val KEY_TONES = "crossing_tones"
        const val KEY_APP_VOICE_MENUS = "app_voice_in_menus"
        const val KEY_VOICE = "crossing_voice"
        const val KEY_VIBRATION = "crossing_vibration"
        const val KEY_HEIGHT = "camera_height_m"
        const val KEY_CRASH = "crash_pending_at"
        const val KEY_CRASH_RESTART = "crash_restart_at"
    }
}
