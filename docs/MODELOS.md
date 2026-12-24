# Modelos ($0)

> **Desde la build 5, los modelos obligatorios vienen dentro del APK** (Silero VAD, huella de voz, Whisper base, YAMNet). `scripts/fetch_models.sh` los descarga en GitHub Actions al compilar y la app los copia sola en el primer arranque. No hay que bajar ni importar nada. Lo que sigue sirve sólo para reemplazarlos o agregar el LLM opcional (Gemma, ~550 MB, que no se incluye por tamaño y licencia).

## Dónde conseguirlos y cómo instalarlos a mano

Todos son gratuitos y open source. Gemma pide aceptar su licencia en Hugging Face, también sin costo. Los nombres de archivo y las rutas de descarga cambian con el tiempo: **verificalos en cada repositorio antes de bajarlos**.

| Archivo en el teléfono | Origen | Licencia | Notas |
|---|---|---|---|
| `silero_vad.onnx` | github.com/snakers4/silero-vad → `src/silero_vad/data/silero_vad.onnx` (v5) | MIT | **Obligatorio** |
| `speaker_embedding.onnx` | Releases de sherpa-onnx, tag `speaker-recongition-models` (así, con el typo): p. ej. `3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx` o `wespeaker_en_voxceleb_resnet34.onnx` | Apache-2.0 | **Obligatorio.** Renombrar a `speaker_embedding.onnx`. Entrada esperada: fbank [1, T, 80] |
| `ggml-base-q5_1.bin` | huggingface.co/ggerganov/whisper.cpp | MIT | Gama media y alta |
| `ggml-tiny-q5_1.bin` | huggingface.co/ggerganov/whisper.cpp | MIT | Gama baja |
| `yamnet.tflite` | Modelo de clasificación de audio de MediaPipe (YAMNet float32) | Apache-2.0 | Recomendado |
| `llm.task` | huggingface.co/litert-community → Gemma 3 1B IT int4 (`.task`) | Gemma Terms | Opcional, sólo gama alta. Renombrar a `llm.task` |

Instalación (no hacen falta permisos de almacenamiento: es la carpeta privada de la app):

```bash
adb shell mkdir -p /sdcard/Android/data/com.memorian/files/models
adb push silero_vad.onnx        /sdcard/Android/data/com.memorian/files/models/
adb push speaker_embedding.onnx /sdcard/Android/data/com.memorian/files/models/
adb push ggml-base-q5_1.bin     /sdcard/Android/data/com.memorian/files/models/
adb push yamnet.tflite          /sdcard/Android/data/com.memorian/files/models/
# opcional
adb push llm.task               /sdcard/Android/data/com.memorian/files/models/
```

Verificaciones del modelo de voz (hacerlas una vez):

- Si el modelo espera las features **sin** normalización CMN, hay que quitar el bloque de CMN en `FbankExtractor.compute`. Los modelos de WeSpeaker y sherpa usan CMN.
- Si espera la entrada como `[1, 80, T]`, hay que transponer en `SpeakerEmbedder.embed`.
- Para comprobarlo: enrolarte y mirar el umbral calibrado. Si queda clavado en 0,40 o en 0,65, algo del formato está mal.
