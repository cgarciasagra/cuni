#!/usr/bin/env bash
# Descarga los modelos gratuitos y los deja en app/src/main/assets/models/ para que viajen dentro del APK.
# Corre en GitHub Actions. Falla si algún modelo obligatorio no se pudo bajar.
set -euo pipefail
OUT=app/src/main/assets/models
mkdir -p "$OUT"

fetch() { # url destino tamaño_minimo_bytes
  echo "→ $2"
  # Ya en caché (de una compilación anterior) y del tamaño correcto: no se vuelve a bajar.
  if [ -s "$OUT/$2" ] && [ "$(stat -c %s "$OUT/$2")" -ge "$3" ]; then echo "   en caché"; return; fi
  curl -fL --retry 6 --retry-delay 20 --retry-all-errors -o "$OUT/$2" "$1"
  local sz; sz=$(stat -c %s "$OUT/$2")
  if [ "$sz" -lt "$3" ]; then echo "Archivo demasiado chico ($sz bytes): $2"; exit 1; fi
  echo "   ok ($sz bytes)"
}

# VAD (MIT)
fetch "https://github.com/snakers4/silero-vad/raw/master/src/silero_vad/data/silero_vad.onnx" silero_vad.onnx 1000000
# STT whisper.cpp base cuantizado (MIT)
fetch "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin" ggml-base-q5_1.bin 40000000
# Whisper tiny: detector de "recordame…" en tiempo real y STT de gama baja (MIT)
fetch "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny-q5_1.bin" ggml-tiny-q5_1.bin 20000000
# Anti-música/TV (Apache-2.0)
fetch "https://storage.googleapis.com/mediapipe-models/audio_classifier/yamnet/float32/1/yamnet.tflite" yamnet.tflite 2000000

# Huella de voz (Apache-2.0), release de sherpa-onnx. Se prueba CAM++ y si no, WeSpeaker ResNet34.
TAG=speaker-recongition-models
[ -s "$OUT/speaker_embedding.onnx" ] && echo "→ speaker_embedding.onnx en caché" || for name in 3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx wespeaker_en_voxceleb_resnet34.onnx; do
  if curl -fL --retry 3 -o "$OUT/speaker_embedding.onnx" "https://github.com/k2-fsa/sherpa-onnx/releases/download/$TAG/$name"; then
    echo "→ speaker_embedding.onnx desde $name ($(stat -c %s "$OUT/speaker_embedding.onnx") bytes)"
    echo "$name" > "$OUT/speaker_embedding.source"
    break
  fi
done
if [ ! -s "$OUT/speaker_embedding.onnx" ]; then
  echo "No se pudo bajar el modelo de voz. Assets disponibles:"
  gh release view "$TAG" -R k2-fsa/sherpa-onnx --json assets -q '.assets[].name' | grep -i onnx | head -40 || true
  exit 1
fi
ls -la "$OUT"
