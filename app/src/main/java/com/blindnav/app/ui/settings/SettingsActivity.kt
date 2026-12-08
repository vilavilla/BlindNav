package com.blindnav.app.ui.settings

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.blindnav.app.data.logging.BlackBox
import com.blindnav.app.data.logging.BlackBoxSettings
import com.blindnav.app.ui.audio.PriorityAudioManager
import com.blindnav.app.ui.debug.CrosswalkDebugActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * Ajustes: caja negra, vídeo, avisos del paso de cebra y herramientas del acompañante.
 * Todos los controles son grandes, tienen texto para TalkBack y confirman por voz.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var settings: BlackBoxSettings
    private lateinit var audio: PriorityAudioManager
    private lateinit var content: LinearLayout
    private lateinit var storageInfo: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = BlackBoxSettings(this)
        audio = PriorityAudioManager(this)
        val padding = dp(20)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        setContentView(ScrollView(this).apply { addView(content) })
        title = "Ajustes"
        content.addView(TextView(this).apply {
            text = "Ajustes"
            setTextAppearance(com.blindnav.app.R.style.TextAppearance_BlindNav_Title)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        })

        heading("Voz")
        switch("Voz de la app también en menús",
            "Desactivado: con TalkBack encendido, los menús y botones los lee solo TalkBack y no se " +
                "pisan dos voces. Las instrucciones de la ruta, el paso de cebra y los obstáculos " +
                "siempre se dicen con la voz de la app.",
            settings.appVoiceInMenus) { settings.appVoiceInMenus = it }

        heading("Datos del recorrido")
        switch("Guardar datos del recorrido para mejorar la app",
            "Guarda en este móvil el GPS, la brújula, el movimiento y los mensajes de cada recorrido. " +
                "No se envía nada si no lo compartes.",
            settings.logEnabled) { settings.logEnabled = it }
        val videoSwitch = switch("Guardar también vídeo de la cámara",
            "Desactivado por defecto. Graba la calle, incluidas otras personas, y ocupa mucho espacio.",
            settings.videoEnabled) {}
        var settingProgrammatically = false
        videoSwitch.setOnCheckedChangeListener { _, checked ->
            if (settingProgrammatically) return@setOnCheckedChangeListener
            if (!checked) {
                settings.videoEnabled = false
                audio.speakSystem("Vídeo desactivado")
                return@setOnCheckedChangeListener
            }
            // El vídeo no se activa hasta aceptar el aviso de privacidad.
            settingProgrammatically = true
            videoSwitch.isChecked = false
            settingProgrammatically = false
            val warning = "El vídeo graba a otras personas en la calle. Úsalo solo para pruebas, " +
                "con un acompañante, y comparte las grabaciones solo con el equipo de BlindNav. " +
                "La cámara estará encendida durante todo el recorrido y gastará más batería."
            audio.speakNavigation("Aviso de privacidad. $warning")
            AlertDialog.Builder(this)
                .setTitle("Aviso de privacidad")
                .setMessage(warning)
                .setNegativeButton("No activar", null)
                .setPositiveButton("Activar vídeo") { _, _ ->
                    settings.videoEnabled = true
                    settingProgrammatically = true
                    videoSwitch.isChecked = true
                    settingProgrammatically = false
                    audio.speakSystem("Vídeo activado")
                }
                .show()
        }
        storageInfo = text("")
        button("Compartir el último recorrido") { shareLatest() }
        button("Borrar los recorridos guardados") { confirmDelete() }

        heading("Avisos en el paso de cebra")
        switch("Pitidos en el oído del lado a corregir", "Grave a la izquierda, agudo a la derecha. Mejor con auriculares.",
            settings.crossingTones) { settings.crossingTones = it }
        switch("Frases cortas", "Por ejemplo: gira un poco a la izquierda, vas recto.",
            settings.crossingVoice) { settings.crossingVoice = it }
        switch("Vibración", "Dos pulsos cortos: izquierda. Un pulso largo: derecha.",
            settings.crossingVibration) { settings.crossingVibration = it }
        val heightLabel = text("")
        fun showHeight() {
            heightLabel.text = "Altura de la cámara sobre el suelo: ${"%.2f".format(settings.cameraHeightM)} metros"
        }
        showHeight()
        button("Subir altura de la cámara 5 centímetros") {
            settings.cameraHeightM += 0.05f; showHeight(); audio.speakSystem(heightLabel.text.toString())
        }
        button("Bajar altura de la cámara 5 centímetros") {
            settings.cameraHeightM -= 0.05f; showHeight(); audio.speakSystem(heightLabel.text.toString())
        }

        heading("Para el acompañante")
        button("Pantalla de depuración del paso de cebra") {
            startActivity(Intent(this, CrosswalkDebugActivity::class.java))
        }
        audio.speakSystem("Ajustes")
    }

    override fun onResume() {
        super.onResume()
        val sessions = BlackBox.sessions(this)
        val megabytes = sessions.sumOf { BlackBox.sizeBytes(it) } / (1024 * 1024)
        storageInfo.text = "Recorridos guardados: ${sessions.size}. Ocupan $megabytes megabytes."
    }

    private fun shareLatest() {
        // No se comparte una sesión que aún se está escribiendo.
        val latest = BlackBox.sessions(this).firstOrNull { it != BlackBox.currentSessionDirectory }
        if (latest == null) {
            audio.speakSystem("Todavía no hay ningún recorrido guardado.")
            return
        }
        try {
            startActivity(BlackBox.shareIntent(this, latest))
        } catch (e: Exception) {
            audio.speakSystem("No se pudo preparar el recorrido para compartir.")
        }
    }

    private fun confirmDelete() {
        audio.speakSystem("¿Borrar todos los recorridos guardados? No se puede deshacer.")
        AlertDialog.Builder(this)
            .setTitle("Borrar recorridos")
            .setMessage("Se borrarán los datos y vídeos de todos los recorridos guardados. Las rutas grabadas no se tocan.")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Borrar") { _, _ ->
                val removed = BlackBox.deleteAllSessions(this)
                audio.speakSystem("$removed recorridos borrados.")
                onResume()
            }
            .show()
    }

    // ---------- Construcción de la pantalla ----------

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun heading(label: String) = content.addView(TextView(this).apply {
        text = label
        textSize = 20f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(getColor(com.blindnav.app.R.color.bn_accent))
        setPadding(0, dp(28), 0, dp(8))
        if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
    })

    private fun text(label: String) = TextView(this).apply {
        text = label
        textSize = 17f
        setTextColor(getColor(com.blindnav.app.R.color.bn_text_secondary))
        setPadding(0, dp(2), 0, dp(14))
        content.addView(this)
    }

    private fun switch(label: String, description: String, checked: Boolean,
                       onChange: (Boolean) -> Unit): SwitchMaterial = SwitchMaterial(this).apply {
        text = label
        textSize = 20f
        setTextColor(getColor(com.blindnav.app.R.color.bn_text))
        minHeight = dp(72)
        isChecked = checked
        contentDescription = "$label. $description"
        setOnCheckedChangeListener { _, value ->
            onChange(value)
            audio.speakSystem("$label: ${if (isChecked) "activado" else "desactivado"}")
        }
        content.addView(this)
        text(description).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun button(label: String, onClick: () -> Unit) = content.addView(MaterialButton(this).apply {
        text = label
        setOnClickListener { onClick() }
    })

    override fun onDestroy() {
        super.onDestroy()
        audio.release()
    }
}
