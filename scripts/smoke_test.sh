#!/usr/bin/env bash
# Prueba de humo en emulador: migración real desde la versión anterior, todas las pantallas y la escucha.
set -x
OUT=verify; mkdir -p "$OUT"
PKG=com.memorian
ACT="$PKG/com.memoriaos.ui.MainActivity"
# Captura: antes cierra cualquier aviso del sistema ("X no responde") que el emulador muestre por la carga.
shot() { sleep "${2:-5}"; adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null 2>&1; sleep 1; adb exec-out screencap -p > "$OUT/$1.png"; }
# Que el escritorio del emulador (sobrecargado) no muestre "no responde" encima de la app.
adb shell settings put secure anr_show_background 0 2>/dev/null || true
adb shell settings put global hide_error_dialogs 1 2>/dev/null || true
open_tab() { adb shell am start -W -n "$ACT" --es tab "$1" > /dev/null; shot "$2" "${3:-5}"; }

adb wait-for-device
adb shell input keyevent 82
adb logcat -c

# 1) Versión anterior: crea la base de datos v1 como en un teléfono real.
if [ -s old.apk ]; then
  adb install -r -g old.apk && echo "OLD_INSTALL_OK" >> "$OUT/result.txt"
  adb shell am start -W -n "$ACT"
  shot 00_version_anterior 20
  adb shell dumpsys package $PKG | grep -m1 versionName >> "$OUT/result.txt"
fi

# 2) Actualización encima (migración v1 -> v2).
adb install -r -g Memorian.apk && echo "NEW_INSTALL_OK" >> "$OUT/result.txt"
adb shell dumpsys package $PKG | grep -m1 versionName >> "$OUT/result.txt"
adb shell am force-stop $PKG
adb shell am start -W -n "$ACT"
shot 01_primer_uso 25

# 3) Saltear el primer uso y recorrer pantallas.
printf '<?xml version="1.0" encoding="utf-8" standalone="yes" ?>\n<map>\n<boolean name="onboarded" value="true" />\n</map>\n' > ui.xml
adb push ui.xml /data/local/tmp/ui.xml
adb shell chmod 644 /data/local/tmp/ui.xml
adb shell run-as $PKG mkdir -p shared_prefs
adb shell run-as $PKG cp /data/local/tmp/ui.xml shared_prefs/ui.xml
# Prueba de punta a punta (carga datos de ejemplo y verifica la lógica en el dispositivo).
if [ -s MemorianTest.apk ]; then
  adb install -r -g MemorianTest.apk && echo "TEST_APK_OK" >> "$OUT/result.txt"
  adb shell am instrument -w -e class com.memoriaos.SeedFlowTest com.memorian.test/androidx.test.runner.AndroidJUnitRunner > "$OUT/instrumentation.txt" 2>&1
  grep -q "OK (1 test)" "$OUT/instrumentation.txt" && echo "E2E_OK" >> "$OUT/result.txt" || echo "E2E_FAIL" >> "$OUT/result.txt"
  adb logcat -d | grep "MEMORIAN_TEST" > "$OUT/e2e_log.txt"
  # Transcripción real con audio hablado (whisper.cpp en el dispositivo).
  adb logcat -c
  adb shell am instrument -w -e class com.memoriaos.RealSttTest com.memorian.test/androidx.test.runner.AndroidJUnitRunner > "$OUT/instrumentation_stt.txt" 2>&1
  grep -q "OK (1 test)" "$OUT/instrumentation_stt.txt" && echo "STT_OK" >> "$OUT/result.txt" || echo "STT_FAIL" >> "$OUT/result.txt"
  adb logcat -d | grep -E "MEMORIAN_STT|MemorianSTT|whisper|AndroidRuntime|FATAL" > "$OUT/stt_log.txt"
  # Ubicación de prueba: la app de pruebas carga una posición fija (el GPS del emulador no da posición).
  adb shell appops set $PKG android:mock_location allow 2>/dev/null || true
  adb shell cmd location set-location-enabled true 2>/dev/null || adb shell settings put secure location_mode 3 2>/dev/null || true
  # ROBOT DE PRUEBAS: todas las funciones, con micrófono simulado.
  adb logcat -c
  adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null
  adb shell appops set $PKG SCHEDULE_EXACT_ALARM allow 2>/dev/null
  # Modo rápido para depurar: scripts/qa_only.txt con métodos (uno por línea, ej. t13_whatsapp_por_voz).
  QA_CLASS=com.memoriaos.FullSystemTest
  if [ -s scripts/qa_only.txt ]; then QA_CLASS=$(sed 's/^/com.memoriaos.FullSystemTest#/' scripts/qa_only.txt | paste -sd, -); echo "QA_PARCIAL $QA_CLASS" >> "$OUT/result.txt"; fi
  timeout 6000 adb shell am instrument -w -e class "$QA_CLASS" com.memorian.test/androidx.test.runner.AndroidJUnitRunner > "$OUT/instrumentation_full.txt" 2>&1
  grep -q "^OK (" "$OUT/instrumentation_full.txt" && echo "FULL_OK" >> "$OUT/result.txt" || echo "FULL_FAIL" >> "$OUT/result.txt"
  adb logcat -d | grep "MEMORIAN_QA" | sed 's/.*MEMORIAN_QA //' > "$OUT/qa_report.txt"
  adb logcat -d -v time | grep -E "AndroidRuntime|FATAL|MemorianSTT|memorian" | tail -200 > "$OUT/full_log.txt"
fi
adb shell am force-stop $PKG
adb shell am start -W -n "$ACT"
shot 02_inicio 15
open_tab guia 03_guia
adb exec-out screencap -p > /dev/null
adb shell input swipe 160 560 160 120 400; shot 03b_guia_scroll 3
adb shell input keyevent 4; sleep 2
open_tab charlas 04_charlas
adb shell am start -W -n "$ACT" --el episode 1 > /dev/null; shot 04b_charla_detalle 5
adb shell input keyevent 4; sleep 1
open_tab pendientes 05_pendientes
open_tab boveda 06_boveda
open_tab ajustes 07_ajustes
adb shell input swipe 160 560 160 120 400; shot 07b_ajustes_scroll 3
open_tab cierre 08_cierre_del_dia 8
adb shell input keyevent 4; sleep 2

# 4) Empezar a escuchar (copia de modelos + servicio de micrófono).
adb shell am start -W -n "$ACT" --es tab inicio --ez resume_capture true
shot 09_escuchando 45
adb shell dumpsys activity services $PKG | head -30 > "$OUT/service.txt"
adb shell run-as $PKG ls -la files/ files/voice 2>&1 > "$OUT/files.txt"
adb shell ls -la /sdcard/Android/data/$PKG/files/models >> "$OUT/files.txt" 2>&1

# 5) Modo oscuro.
adb shell cmd uimode night yes
adb shell am force-stop $PKG
adb shell am start -W -n "$ACT"
shot 10_inicio_oscuro 15
open_tab pendientes 11_pendientes_oscuro
adb shell cmd uimode night no

# 6) Registro del sistema.
adb logcat -d -v time > "$OUT/logcat_full.txt"
grep -E "FATAL EXCEPTION|AndroidRuntime|IllegalStateException|SQLite|Room|Migration|ANR in|memoria|memorian|MemoryFGS|whisper|onnx" "$OUT/logcat_full.txt" | grep -v "^--------- beginning" | tail -300 > "$OUT/errors.txt"
if grep -q "FATAL EXCEPTION" "$OUT/logcat_full.txt"; then echo "CRASH_DETECTED" >> "$OUT/result.txt"; else echo "NO_CRASH" >> "$OUT/result.txt"; fi
ls -la "$OUT"
