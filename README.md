# Cuni: segundo cerebro de voz para Android

> Uso personal. **Ningún dato del usuario está en este repositorio**: charlas, audios, mensajes, memoria y claves viven sólo en el teléfono.
> La clave de firma del APK está en los *Secrets* de GitHub (cifrada) y nunca se sube al código.

Escucha tus conversaciones y descarta la TV, la música y las charlas en las que no participás. Transcribe en el propio teléfono, extrae pendientes en los dos sentidos, datos de cada persona y "dónde dejé…", y **te avisa sola** antes de ver a alguien. No usa nube, API paga ni tarjeta.

## Compilar

Requisitos: Android Studio Ladybug o superior, JDK 17, NDK y CMake 3.22.1 (desde el SDK Manager), y un teléfono **arm64** con Android 10 o superior.

```bash
./gradlew :app:testDebugUnitTest      # tests de lógica (fechas, extracción, estados)
./gradlew :app:assembleDebug          # el primer build descarga whisper.cpp con CMake FetchContent
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Si falta el Gradle wrapper, generalo con `gradle wrapper --gradle-version 8.9` o abrí el proyecto en Android Studio.

## Primer uso (unos 10 minutos)

1. Los modelos ya vienen incluidos en el APK (se copian solos al abrir la app por primera vez).
2. Abrir la app y dar permiso de micrófono y de notificaciones.
3. Ajustes → **Enrolar mi voz (45 s)**.
4. Ajustes → "Este Wi-Fi es mi casa" (opcional; pide ubicación sólo para leer el nombre de la red).
5. Ajustes → "Avisarme antes de reuniones" (opcional; calendario local).
6. Ajustes → "Evitar que Android cierre la app".
7. Inicio → **Iniciar**.
8. Opcional: agregar el tile "Nota Cuni" en Ajustes rápidos.

La arquitectura completa, el presupuesto de recursos y la checklist de pruebas están en `docs/ARQUITECTURA.md`.

## Compilación automática (GitHub Actions)

Cada `push` a `main` compila el APK en GitHub (pestaña **Actions** → última ejecución → artefacto **Cuni-apk**). También se puede lanzar a mano con **Run workflow**.
