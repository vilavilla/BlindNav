# Modelo de segmentación del paso de cebra

## Estado actual (léelo primero)

**Todavía no hay ningún modelo entrenado.** No se ha usado ningún dataset. La app funciona hoy con el
detector clásico de respaldo (`ClassicStripeSegmenter`, umbral de brillo adaptativo), que está marcado
como **experimental** y no se ha validado en la calle. La pantalla de depuración lo indica con
"⚠ EXPERIMENTAL".

Lo que sí está hecho es todo lo necesario para enchufar un modelo sin tocar el resto del código:

- Interfaz `CrosswalkSegmenter` (`domain/crossing/CrosswalkModels.kt`).
- `TfliteCrosswalkSegmenter` (`data/crossing/`): carga `app/src/main/assets/crosswalk_seg.tflite` con
  LiteRT / TensorFlow Lite. Prueba GPU, luego NNAPI, luego CPU.
- `CrosswalkSegmenterFactory`: si el archivo del modelo existe en el APK lo usa; si no, usa el clásico.

`TfliteCrosswalkSegmenter` compila pero **no se ha ejecutado nunca con un modelo real**.

## Contrato del modelo

| | |
|---|---|
| Archivo | `app/src/main/assets/crosswalk_seg.tflite` |
| Entrada | `[1, H, W, 3]` float32, RGB en 0..1, imagen enderezada (vertical). Recomendado 320×240 (alto×ancho) |
| Salida | `[1, h, w, C]` float32 (puntuación por clase, se toma el máximo) **o** `[1, h, w]` con el índice de clase |
| Clases | 0 fondo · 1 franja_paso_cebra · 2 calzada · 3 acera · 4 bordillo · (5 semaforo_peatones · 6 vehiculo) |

Es una salida de **segmentación semántica**. Un modelo YOLO-seg exporta cajas + prototipos de máscara, no
este formato: hay que añadir al grafo exportado (o a un envoltorio) el paso que combina las máscaras de
instancia en un mapa de clases, o entrenar directamente un modelo semántico ligero (p. ej. una cabeza
de segmentación sobre MobileNetV3). La geometría solo necesita la clase 1; la 4 (bordillo) mejora el
aviso de "Final del paso de cebra".

## Cómo entrenarlo (pendiente)

1. **Datos públicos para arrancar.** Candidatos a revisar; **comprobar la licencia de cada uno antes de
   usarlo**, no se ha verificado aquí:
   - Mapillary Vistas: tiene clases de marcas viales, incluido paso de cebra. Licencia de uso no comercial.
   - Cityscapes: calzada, acera y vehículos, pero sin clase de paso de cebra. Licencia propia, no comercial.
   - Conjuntos específicos de pasos de cebra en Roboflow Universe / Kaggle: licencia distinta en cada uno.
   Anotar en esta tabla lo que finalmente se use:

   | Dataset | Imágenes usadas | Licencia | Enlace |
   |---|---|---|---|
   | _(ninguno todavía)_ | | | |

2. **Datos propios de Barcelona (caja negra de la Fase 0).**
   - En la app: Ajustes → activar "Guardar datos del recorrido" y "Guardar también vídeo de la cámara".
   - Hacer recorridos con el móvil en el arnés de pecho. Cada sesión guarda `frames/<ms>.jpg`
     (640×480, 10 por segundo, tal como salen del sensor) y en `session.jsonl` un registro `frame` por
     imagen con el giro (`rot`) y la orientación del móvil (`q`).
   - Ajustes → "Compartir el último recorrido" genera un zip.
   - Girar cada imagen `rot` grados en sentido horario para enderezarla y etiquetar las máscaras
     (CVAT, Label Studio…) con las clases de arriba.
   - Privacidad: las imágenes contienen personas y matrículas. Difuminar antes de compartir fuera del equipo.

3. **Entrenar, exportar a `.tflite`** (float32; cuantizar después si hace falta) y copiar el archivo a
   `app/src/main/assets/crosswalk_seg.tflite`.

4. **Validar antes de fiarse:**
   - `CrosswalkGeometryTest` no depende del modelo y debe seguir pasando.
   - Copiar una sesión real con vídeo a `app/src/test/resources/sessions/paso_real/` y ejecutar
     `gradlew testDebugUnitTest`: `CrossingVideoReplayTest` reproduce el vídeo por el alineador e imprime
     los avisos que habría dado. (Esa prueba usa hoy el detector clásico; para probar el modelo en el
     ordenador hay que ejecutar el `.tflite` con el intérprete de escritorio.)
   - En la calle, con acompañante: Ajustes → "Pantalla de depuración del paso de cebra".

## Objetivo de rendimiento

Al menos 10 análisis por segundo y menos de 300 ms de la captura al aviso. La app lo mide y lo guarda
cada 5 s en la caja negra (registro `perf`) y lo muestra en la pantalla de depuración. **No se ha medido
en ningún móvil todavía.**
