# Instrucciones para Fable — Fase 0 y Fase 1

Dos encargos independientes. Pásalos **por separado** y en orden: la Fase 1 usa la grabación de la Fase 0 para probarse.

Reglas comunes a ambos encargos (copiarlas en cada uno):

- Proyecto Android en Kotlin (`minSdk 26`, `targetSdk 34`), app `com.blindnav.app`. Usuario final: persona ciega. Todo lo que la app comunique debe ser por **voz, sonido o vibración**, y funcionar con TalkBack.
- **La app nunca dice "cruza" ni "puedes cruzar".** Solo ayuda a orientarse y alinearse. La decisión de cruzar es siempre de la persona.
- Si un dato no es fiable, se dice en voz alta y la guía se detiene. Nunca dar una indicación con datos dudosos.
- No romper lo que ya funciona: grabación y repetición de rutas (`RecordedRoutePlayer`, `SavedRouteBuilder`, `MapEvent`), instrucciones grabadas reproducidas **sin modificar el texto**, y las 49 pruebas existentes (`RunTests.ps1`).
- Base de datos Room en `version = 4` con migraciones 2→3 y 3→4: cualquier cambio de esquema necesita migración nueva y **no puede borrar rutas existentes**.
- Toda lógica nueva va en `domain/` como código puro testeable, con pruebas unitarias. La UI solo conecta.
- Al terminar: compilar, pasar todas las pruebas, generar APK y explicar qué se ha probado y qué no.

---

## Encargo 1 — Fase 0: caja negra de sensores y fiabilidad en la calle

### Objetivo
Poder salir a la calle, hacer un recorrido real y luego **reproducir en el ordenador exactamente lo que vieron los sensores**, para encontrar fallos y reunir datos para entrenar la IA del paso de cebra (Fase 1).

### Qué hay que hacer

1. **Grabador de sesión ("caja negra")**
   - Nuevo componente en `data/logging/` que, mientras se graba o se repite una ruta, guarde en un archivo por sesión (formato JSON Lines o CSV comprimido, en el almacenamiento privado de la app):
     - GPS: lat, lon, precisión, velocidad, rumbo GPS, timestamp, proveedor.
     - Brújula: rumbo y precisión del sensor (`onAccuracyChanged`), sacados de `LocationSensorManager`.
     - IMU: vector de rotación (cuaternión), acelerómetro y giroscopio a ~50 Hz. De ahí se obtiene la inclinación (pitch/roll) del móvil.
     - Eventos de la app: instrucción activa (índice de `RecordedRoutePlayer`), cada mensaje hablado, cada aviso de "no fiable", botones pulsados.
     - **Opcional y desactivado por defecto:** vídeo de la cámara a baja resolución (p. ej. 640×480, 10 fps) con timestamps sincronizados con los sensores. Este vídeo es el que se usará para entrenar el modelo del paso de cebra.
   - Interruptor accesible en ajustes: "Guardar datos del recorrido para mejorar la app". El del vídeo, aparte, con aviso de privacidad (graba a otras personas).
   - Botón o comando de voz "**marcar problema**" durante el recorrido: guarda una marca con timestamp para que el acompañante vidente señale los fallos.
   - Exportar una sesión con el menú de compartir de Android (zip).

2. **Reproductor de sesiones para pruebas**
   - Una clase de prueba / herramienta que lea un archivo de sesión y alimente `RecordedRoutePlayer` con los mismos datos y tiempos, para comprobar qué instrucción habría dado. Añadir al menos una prueba con una sesión sintética de ejemplo en `src/test/resources/`.

3. **Funcionar con la pantalla apagada**
   - Ahora mismo **no hay ningún Service** en el `AndroidManifest.xml`. Crear un *foreground service* (tipo `location`, y `camera` cuando la cámara esté activa) que mantenga GPS, brújula, voz y la caja negra cuando la pantalla se apaga o la app pasa a segundo plano. Notificación persistente accesible con botón "Detener guía".
   - Añadir los permisos necesarios (`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION`, `FOREGROUND_SERVICE_CAMERA`, `POST_NOTIFICATIONS` en Android 13+).

4. **Errores accesibles**
   - `crash/GlobalExceptionHandler.kt` y `ErrorActivity.kt` muestran la traza del error en pantalla; una persona ciega no puede leerla. Cambiar a: decir en voz alta "La aplicación ha tenido un problema y se ha reiniciado. Tu ruta está guardada", guardar la traza en el log de la caja negra y volver a la pantalla principal.

5. **Indicador de calidad de sensores**
   - Exponer un estado único `SensorReliability` (GPS, brújula, cámara: buena / dudosa / mala, con motivo) que lean la guía y la caja negra. Comando de voz o botón "¿Cómo están los sensores?" que lo diga en voz alta.
   - Detectar interferencia magnética: si el campo magnético medido se aleja mucho de ~25–65 µT o la precisión del sensor es baja, marcar la brújula como dudosa y pedir el gesto de calibración en forma de 8.

### Criterios de aceptación
- Con la pantalla apagada, una ruta grabada se sigue reproduciendo y la caja negra sigue grabando (probar 15 minutos).
- Una sesión exportada se puede reproducir en una prueba unitaria y da las mismas instrucciones en el mismo orden.
- El vídeo solo se graba si el usuario lo activa expresamente.
- Las 49 pruebas anteriores siguen pasando y hay pruebas nuevas para el grabador, el reproductor y `SensorReliability`.

---

## Encargo 2 — Fase 1: alineación en el paso de cebra con la cámara

### Objetivo
Cuando la persona está en un paso de cebra (porque la ruta grabada tiene un `MapEvent` de tipo paso de cebra, o porque lo activa a mano), la cámara detecta las franjas y la app le dice si va **torcida** respecto al eje del paso y si se está **desplazando hacia un lado**, para que cruce recta y dentro de las franjas.

Primera versión con el **móvil sujeto al pecho con un arnés**, cámara trasera mirando al frente y algo hacia el suelo. Las gafas vendrán después, así que todo debe pasar por la interfaz `FrameProvider`.

### Punto de partida en el código
- `domain/crossing/CrossingAnalyzer.kt` ya define `OnCenter`, `DeviatingLeft(degrees)`, `DeviatingRight(degrees)`, `NoCrossingDetected` y estados `IDLE/SEARCHING/ACTIVE/COMPLETED`. Ampliarlo, no reescribirlo desde cero.
- `domain/crossing/CrossingGuard.kt` es la implementación actual; revisarla.
- `domain/source/FrameProvider.kt`: `FrameData` solo lleva un `InputImage` de ML Kit. Hay que añadir acceso a los píxeles (bitmap o buffer YUV/NV21), la rotación y la orientación del móvil (cuaternión de la IMU) en el momento de la captura.
- Hay **dos clases de cámara duplicadas**: `data/CameraSource.kt` y `data/source/LocalCameraSource.kt`. Unificarlas en una sola detrás de `FrameProvider`.
- En `ui/navigation/NavigationActivity.kt` (`toggleCamera`), la cámara **solo se enciende en `MODE_SAFETY`**. Hay que permitir que se encienda automáticamente durante la repetición de una ruta al entrar en un tramo de paso de cebra y que se apague al salir (para ahorrar batería).

### Qué hay que hacer

1. **Detector de franjas (modelo de IA)**
   - Usar un modelo de segmentación ligero que corra en el móvil con LiteRT/TensorFlow Lite (por ejemplo, de la familia YOLO-seg nano o similar), con aceleración GPU/NNAPI cuando exista y CPU como alternativa.
   - Clases mínimas: `franja_paso_cebra`, `calzada`, `acera`, `bordillo`. Si hay tiempo: `semaforo_peatones`, `vehiculo`.
   - Documentar en `ml/README.md` cómo se ha entrenado: datasets públicos de pasos de cebra usados (con su licencia), y cómo añadir los vídeos de la caja negra de la Fase 0 para reentrenar con calles reales de Barcelona.
   - Dejar el modelo detrás de una interfaz `CrosswalkSegmenter` para poder cambiarlo sin tocar el resto.
   - Mientras no haya modelo entrenado, proporcionar un detector clásico de respaldo (umbral de brillo + detección de líneas/Hough sobre la zona inferior de la imagen) detrás de la misma interfaz, claramente marcado como experimental.

2. **Geometría: de la imagen al suelo**
   - Con la inclinación del móvil (IMU) y los parámetros de la cámara (Camera2 `LENS_INTRINSIC_CALIBRATION` o el campo de visión), proyectar la máscara de franjas sobre el plano del suelo (homografía) asumiendo una altura de cámara configurable (por defecto 1,30 m en el pecho).
   - Calcular en el plano del suelo:
     - **Error de ángulo**: diferencia entre la dirección en la que mira la persona y el eje del paso (perpendicular a las franjas).
     - **Desplazamiento lateral**: distancia en metros entre la persona y el centro del paso, y distancia a cada borde de las franjas.
     - **Confianza** (0–1) según cuántas franjas se ven, su regularidad y la nitidez de la imagen.
   - Todo esto en una clase pura `CrosswalkGeometry` con pruebas unitarias usando máscaras sintéticas (franjas giradas X grados, desplazadas Y metros).

3. **Fusión con la brújula**
   - Un filtro sencillo (complementario o de Kalman de 1–2 estados) que combine el ángulo de la cámara con la brújula y el giroscopio: la cámara corrige la deriva cuando ve franjas con buena confianza; el giroscopio mantiene la dirección unos segundos cuando la cámara pierde las franjas (p. ej. a mitad del paso).
   - Si la cámara no ve franjas durante más de ~3 s y la brújula es dudosa: decir "No veo el paso de cebra, detente" y pasar a `SEARCHING`.

4. **Avisos a la persona**
   - Prioridad: avisos de vibración y sonido cortos antes que frases largas. Proponer y dejar configurable:
     - Tono continuo o pitidos en el oído izquierdo/derecho (audio estéreo) según hacia dónde corregir.
     - Frases cortas: "gira un poco a la izquierda", "desplázate a la derecha", "vas recto".
     - Vibración: un patrón distinto para izquierda y derecha.
   - Sin repetir el mismo mensaje más de una vez cada ~2 s; histéresis para que no oscile entre izquierda y derecha.
   - Al detectar el final de las franjas o un bordillo delante: "Final del paso de cebra" (sin decir nunca que el cruce es seguro).
   - Integrar con `PriorityAudioManager`: el aviso del paso de cebra tiene prioridad sobre la navegación, pero un obstáculo muy cerca tiene prioridad sobre todo.
   - Se integra con la ruta grabada: la instrucción del usuario se dice tal cual al entrar en el paso, y luego la alineación por cámara toma el control hasta su final marcado.

5. **Rendimiento**
   - Objetivo: al menos 10 análisis por segundo y menos de 300 ms desde la captura hasta el aviso en un móvil de gama media. Medirlo y guardarlo en la caja negra.
   - Descartar fotogramas si el análisis va con retraso (no hacer cola).

6. **Modo de prueba para el acompañante**
   - Pantalla de depuración (solo visible para el acompañante vidente) que dibuje encima de la cámara la máscara de franjas, el eje calculado, el desplazamiento y la confianza. Útil para las pruebas en la calle.

### Criterios de aceptación
- Pruebas unitarias de `CrosswalkGeometry` con franjas sintéticas: error de ángulo con fallo menor de 3°, desplazamiento lateral con fallo menor de 0,3 m.
- Con un vídeo grabado en la Fase 0 de un paso de cebra real, el reproductor de sesiones da los avisos correctos (prueba documentada).
- Si la imagen está oscura, borrosa o no hay franjas, la app lo dice y no da indicaciones de dirección.
- La cámara se enciende sola en los tramos de paso de cebra de una ruta grabada y se apaga al terminarlos.
- Las pruebas anteriores siguen pasando.

### Fuera de este encargo (no hacer todavía)
- Integración con gafas (`ExternalGlassesSource`).
- Decidir si el semáforo está en verde o si se puede cruzar.
- Navegación a destinos nuevos con mapa grande y caminar normal por la acera.
