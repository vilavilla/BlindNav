# BlindNav — Entrega de Fase 0 y Fase 1

Qué se ha hecho, dónde está y, sobre todo, **qué se ha probado y qué no**.

## Resumen

- Compila, genera APK (`app/build/outputs/apk/debug/app-debug.apk`) y pasan **117 pruebas unitarias**
  (las 49 anteriores + 68 nuevas). 1 prueba más queda en espera hasta tener una grabación real.
- **Nada de esto se ha ejecutado en un móvil.** No había dispositivo conectado. Todo lo que depende de
  Android (servicio, cámara, sensores, sonido, pantallas) está compilado pero sin probar.
- **No hay modelo de IA entrenado.** El paso de cebra se detecta con un detector clásico experimental.

## Fase 0 — Caja negra y fiabilidad

| Punto | Dónde | Probado |
|---|---|---|
| Grabador de sesión (JSON Lines) | `data/logging/SessionRecorder.kt`, `BlackBox.kt` | Unitarias (escritura, cierre brusco, zip) |
| GPS, brújula, IMU a 50 Hz, mensajes, botones | `ImuSensorSource.kt`, `LocationSensorManager.kt`, `PriorityAudioManager.kt` | Solo compilado |
| Vídeo opcional, desactivado por defecto, con aviso de privacidad | `CrossingAssistController.kt`, `SettingsActivity.kt` | Solo compilado |
| "Marcar problema" (botón y voz) | `NavigationActivity.kt`, `GuidanceVoiceCommand.kt` | Parser de voz: unitaria |
| Exportar zip con el menú de compartir | `BlackBox.shareIntent`, `SettingsActivity` | Zip: unitaria. Compartir: sin probar |
| Reproductor de sesiones | `domain/logging/SessionReplayer.kt` + `src/test/resources/sessions/sesion_sintetica.jsonl` | Unitarias |
| Servicio en primer plano (location + camera), "Detener guía" | `service/GuidanceForegroundService.kt`, manifest | Solo compilado |
| Errores accesibles | `crash/GlobalExceptionHandler.kt`, `HomeActivity` (ErrorActivity eliminada) | Solo compilado |
| `SensorReliability` y "¿Cómo están los sensores?" | `domain/sensors/SensorReliability.kt` | Unitarias |
| Interferencia magnética (25–65 µT) → pedir el ocho | `SensorReliabilityEvaluator`, `ImuSensorSource` | Regla: unitaria |

Formato del vídeo: secuencia de JPEG 640×480 a 10 por segundo con su marca de tiempo y la orientación
del móvil, no un archivo de vídeo. Es lo que hace falta para entrenar y la sincronización es exacta, pero
ocupa bastante (del orden de cientos de MB en 15 minutos; sin medir).

La caja negra guarda por defecto los datos de sensores (no el vídeo) y conserva las últimas 30 sesiones.

## Fase 1 — Alineación en el paso de cebra

| Punto | Dónde | Probado |
|---|---|---|
| Interfaz `CrosswalkSegmenter` + detector clásico experimental | `domain/crossing/` | Unitarias con imágenes sintéticas |
| Modelo TFLite (GPU/NNAPI/CPU) | `data/crossing/TfliteCrosswalkSegmenter.kt` | Solo compilado, sin modelo |
| Geometría imagen → suelo | `CrosswalkGeometry.kt` | Unitarias: ángulo < 3°, desplazamiento < 0,3 m |
| Fusión cámara + giroscopio + brújula | `CrossingHeadingFilter.kt` | Unitarias |
| Avisos con histéresis, sin repetir | `CrossingCuePolicy.kt` | Unitarias |
| Pitidos estéreo, vibración, frases; prioridad CROSSING | `CrossingCuePlayer.kt`, `PriorityAudioManager.kt` | Solo compilado |
| Cámara única tras `FrameProvider` | `LocalCameraSource.kt` (se eliminó `data/CameraSource.kt`) | Solo compilado |
| Cámara automática en tramos de paso de cebra | `NavigationActivity.syncCrossingCamera`, `RecordedRoutePlayer` | Lógica del reproductor: unitarias |
| Rendimiento medido y guardado | `CrossingAssistController` (registro `perf`) | Sin medir en móvil |
| Pantalla de depuración | `ui/debug/CrosswalkDebugActivity.kt` (desde Ajustes) | Solo compilado |

La app nunca dice "cruza" ni "puedes cruzar"; hay una prueba que lo comprueba sobre todos los avisos.

## Criterios de aceptación no cumplidos o sin verificar

1. **Pantalla apagada 15 minutos**: sin probar en un móvil. La guía ya no depende de la pantalla (ver
   "Guía dentro del servicio" más abajo), pero algunos fabricantes (Xiaomi, Huawei…) limitan los sensores
   con la pantalla apagada: hay que probarlo en el móvil real.
2. **Vídeo real de un paso de cebra reproducido con los avisos correctos**: no existe ninguna grabación.
   Está la herramienta (`CrossingVideoReplayTest`, probada con vídeo sintético) y dónde dejar la sesión.
3. **10 análisis/s y < 300 ms**: sin medir.
4. **Modelo de IA y datasets**: no hecho. Ver `ml/README.md`.

## Guía dentro del servicio (hecho después de las Fases 0 y 1)

`service/GuidanceSession.kt` contiene ahora todo lo que debe sobrevivir a la pantalla: GPS y brújula,
voz, reproductor de la ruta, IMU, caja negra, cámara del paso de cebra, avisos de GPS perdido y de
interferencia magnética y, al grabar, el trazado de la ruta. Vive lo mismo que el servicio en primer
plano. `NavigationActivity` es solo una vista que se engancha a la sesión.

- Si Android destruye la pantalla, la guía sigue. Al volver (por ejemplo desde la notificación), la
  pantalla se engancha a la guía en curso y redibuja la ruta sin reiniciarla.
- La guía termina con "Detener", atrás, "Detener guía" en la notificación o al cerrar la app desde
  recientes.
- Sin pantalla no se puede recalcular una ruta a un destino nuevo: se avisa por voz para que la persona
  se detenga y abra la app. Las rutas grabadas no lo necesitan.
- Marcar tramos al grabar (empieza aquí / acaba aquí) sigue necesitando la pantalla; el trazado GPS no.
- El modo "Protección con cámara" no usa servicio: funciona solo con la pantalla abierta, como antes.
- **Probado**: compila y pasan las mismas 117 pruebas. La sesión y el reenganche no tienen pruebas
  unitarias (dependen de Android) y **no se han ejecutado en un móvil**. Para forzar el caso en una
  prueba: Opciones de desarrollador → "No mantener actividades", iniciar una ruta, ir al inicio y volver.

## Cambios tras la prueba del 23/11 (Fraga)

Lo que mostró la caja negra y qué se ha cambiado:

| Problema visto | Causa | Cambio |
|---|---|---|
| La ruta "salía de otro sitio" y no se recalculaba | Se calculó con un GPS de ~20 m; luego se caminó 100 s a 17 m de la línea con GPS de 4 m, pero la ruta a un destino se trataba como ruta grabada y nunca se recalculaba | Solo se calcula ruta con GPS de 10 m o mejor (se dice en voz alta mientras se espera). Las rutas a un destino se recalculan al empezar y al salirse más de 15 m durante 6 s |
| Dos cálculos de ruta seguidos | Al primer GPS se calculaba otra ruta encima de la cargada | Un único cálculo; nunca dos a la vez |
| "Te has alejado" sin saber hacia dónde | — | Dice a cuántos metros queda la ruta y hacia qué lado |
| Se oía "enicio", "Contenúa" | La traducción cambiaba "in" por "en" dentro de las palabras | Solo se traducen palabras completas |
| Giros poco controlados | El giro se daba por hecho al llegar al punto | Aviso previo, "gira ahora" y el giro solo cuenta cuando la brújula confirma el nuevo rumbo 1,5 s; corrige si falta girar o si se gira al lado contrario |
| Avisos de botones que no llegaban | Los avisos del sistema caducaban a los 3 s en cola | Al pulsar: vibración y pitido al instante, y la frase no se pierde |
| "No he entendido el comando" | La guía seguía hablando mientras el micrófono escuchaba | La voz se calla mientras escucha; se prueban todas las alternativas y se dice qué se oyó |
| Cámara del paso de cebra invisible | — | Se ve la cámara con las franjas en verde y dos líneas a los lados ancladas al suelo (siguen aunque la cámara deje de verlas), línea central discontinua y botón "Foto" que analiza una imagen fija, la dice en voz alta y la guarda en la caja negra |

Medido en la calle: la cámara analizó 10–13 imágenes por segundo con ~110 ms de retraso (cumple el objetivo).
No llegó a confiar en ninguna detección (máximo 0,33 de 0,5): hacen falta fotos reales de pasos de cebra
(botón "Foto") para ajustar el detector.

Probado en el móvil (5/12, en interior, sin caminar): espera de GPS preciso y recálculo de una ruta a
destino desde la posición real; cámara del paso de cebra visible entre la barra y los botones; botón
Foto (congela, describe y guarda la imagen); "Marcar problema", "Sensores" y comando de voz se oyen.
Esa prueba encontró y se corrigieron:
- Un cierre de la app al decir la primera instrucción: una expresión regular que funciona en el ordenador
  pero Android no admite. Las pruebas unitarias no lo detectaban.
- La app hablaba demasiado ("imagen oscura" cada 8 s, "esperando GPS" cada 15 s) y las respuestas a botones
  se quedaban en cola y se perdían; un mensaje cortado por un aviso urgente no se repetía; un aviso cortado
  podía dar por terminada la frase siguiente. Ahora: menos repeticiones (20 s y 30 s), las frases cortadas
  se repiten y las respuestas a botones van primero.

Sin probar en la calle todavía: giros, recálculo al salirse de la ruta y las líneas AR sobre un paso de
cebra real. Pruebas unitarias: 131, todas correctas.

## Rutas grabadas como mapa (tras la prueba del 5/12)

Idea: una persona vidente graba la ruta una vez con detalle; la ruta grabada ES el mapa. Al
repetirla, la app sabe en qué punto de esa ruta está la persona, sin depender del mapa de calles.

| Cambio | Dónde | Probado |
|---|---|---|
| Contador de pasos con el acelerómetro (sin permisos) | `domain/sensors/StepDetector.kt` | Unitarias |
| Posición sobre la ruta: pasos + GPS (filtro de Kalman), sigue sin GPS, ignora saltos, ajusta el paso | `domain/navigation/RouteLocalizer.kt` | Unitarias (error < 3 m con GPS normal) |
| Las instrucciones grabadas se dan al llegar a su punto de la ruta; aviso "Atención: paso de cebra en 12 metros"; "Vas bien…" cada 30 s en tramos largos | `RecordedRoutePlayer.kt` | Unitarias |
| Trazado más denso (cada 2 m) y solo con GPS de 10 m o mejor | `GuidanceSession.kt` | Solo compilado |
| Al grabar un paso de cebra, la cámara mide la dirección real de las franjas y se guarda en la ruta | `GuidanceSession.measureCrossingAxis`, `NavigationActivity.refineCrossingWithCamera` | Sin probar: dentro de casa no hay GPS para empezar el tramo |
| Paso de cebra estable: la dirección grabada descarta franjas que apuntan a otro lado, una detección suelta no cambia la dirección, el lateral no oscila | `CrosswalkAligner.kt` | Unitarias, a partir de lo visto el 5/12 |
| Compartir e importar rutas (archivo `.blindnav.json`) | `RouteExchange.kt`, `HomeActivity` | Probado en el móvil: exportar, compartir e importar |
| Salir de la grabación sin GPS ("Salir sin guardar") | `NavigationActivity` | Probado en el móvil |
| Destino buscado: sin repetir la misma frase, "Sigue recto" cada 30 s | `GuidedNavigationManager.kt` | Unitarias indirectas; sin probar en la calle |

Visto en la grabación del 5/12: GPS bueno (mediana 3,4 m); el primer giro funcionó entero ("gira ahora",
"sigue girando 23 grados", "giro completado"); hubo 3 minutos de silencio en un tramo recto; parado frente
al paso de cebra la cámara lo detectó bien (confianza 0,5–0,66) y lo perdió al avanzar.

Pruebas unitarias: 152, todas correctas.

## Limitaciones conocidas

- Con la cámara normal (unos 52° de ancho) y un paso de 4 m, casi nunca se ven los dos bordes a la vez:
  el centro del paso no se puede medir y solo se avisa al acercarse a un borde visible. El gran angular
  lo mejoraría.
- Hacen falta dos franjas visibles para medir, así que "Final del paso de cebra" se dice cuando quedan
  1–2 m de pintura, no en el último centímetro.
- El detector clásico confunde cualquier superficie clara con pintura; la geometría descarta lo que no
  son franjas regulares, pero no se ha probado con sombras, charcos ni pintura gastada.
- Los umbrales de imagen oscura/borrosa son estimados, sin calibrar con imágenes reales.
- Se supone suelo plano y no se corrige la distorsión de la lente.
- Tras un cierre con la app en segundo plano Android puede impedir reabrirla; el aviso de voz se da
  entonces la próxima vez que se abra.

## Cambios de comportamiento a tener en cuenta

- **Rumbo de la brújula con el móvil vertical.** Antes el rumbo salía del borde superior del móvil, que
  con el móvil vertical en un arnés apunta al cielo. Ahora, si el móvil está a más de 45° de la
  horizontal, se usa la dirección de la cámara trasera. Con el móvil tumbado no cambia nada.
- Interferencia magnética sostenida (más de 2 s) hace que la brújula cuente como no fiable y la guía se
  detenga con aviso, salvo en un paso de cebra mientras la cámara ve las franjas.
- En navegación se pide permiso de cámara (opcional) y de notificaciones.
- APK de depuración más grande por TensorFlow Lite.
- Se quitó un carácter suelto (`º`) que daba error en `RunTests.ps1`.

## Cómo probar en la calle (con acompañante)

1. Ajustes → "Pantalla de depuración del paso de cebra": comprobar que la máscara verde cae sobre las
   franjas y que el eje amarillo las cruza en perpendicular.
2. Grabar una ruta con un paso de cebra (inicio y final marcados) y repetirla: la cámara debe encenderse
   al entrar en el paso y apagarse al salir.
3. Apagar la pantalla durante la repetición y comprobar que la voz sigue.
4. Pulsar "MARCAR PROBLEMA" donde algo falle y compartir la sesión desde Ajustes.

Pruebas en el ordenador: `gradlew.bat testDebugUnitTest`.
