# Memorian: especificación técnica (prueba de costo cero, 30 días)

> Objetivo de la prueba: validar durante 30 días, con **$0** y **todo dentro del teléfono**, si una memoria ambiental filtrada te ahorra tener que acordarte de las cosas. No hay servidor, no hay API paga y no se usa tarjeta. Lo que no entra en $0 está marcado como tal.

Convenciones del documento: `[ASSUMPTION]` = valor por defecto elegido sin consultarte (se cambia en Ajustes). `[EXT]` = columna o tabla agregada **encima** del esquema mínimo, que se respeta tal cual.

---

## 1. Máquina de estados y flujo

### 1.1 Estados de captura

```mermaid
stateDiagram-v2
    [*] --> AMBIENT_WATCH: Iniciar (con la app visible)
    AMBIENT_WATCH --> IDLE_HOME: Wi-Fi de casa estable 4 min
    IDLE_HOME --> AMBIENT_WATCH: fuera de casa estable 4 min
    AMBIENT_WATCH --> CONVERSATION_ACTIVE: voz del dueño + ≥8 s de habla en 60 s
    IDLE_HOME --> CONVERSATION_ACTIVE: voz del dueño + ≥8 s de habla en 60 s
    CONVERSATION_ACTIVE --> AMBIENT_WATCH: 90 s sin que hable el dueño / 30 min de máximo
    state "Micrófono CERRADO, servicio vivo" as closed {
        PRIVATE_MODE
        BATTERY_SAVER
        THERMAL_THROTTLE
    }
    AMBIENT_WATCH --> PRIVATE_MODE: botón Privado / Bóveda / enrolamiento
    PRIVATE_MODE --> AMBIENT_WATCH: Reanudar
    AMBIENT_WATCH --> BATTERY_SAVER: ≤15% (≤30% con ahorro) y sin cargar
    BATTERY_SAVER --> AMBIENT_WATCH: ≥25% o cargando
    AMBIENT_WATCH --> THERMAL_THROTTLE: térmica SEVERE
    THERMAL_THROTTLE --> AMBIENT_WATCH: ≤MODERATE durante 3 min
```

Prioridad cuando aplican varias condiciones: `PRIVATE_MODE > THERMAL_THROTTLE > BATTERY_SAVER > CONVERSATION_ACTIVE > IDLE_HOME | AMBIENT_WATCH`. La implementación es un reductor puro (`CaptureStateMachine.reduce`), con tests.

**Histéresis (sin pop-ups):**

- Casa o afuera: el cambio tiene que sostenerse 4 min. Cualquier rebote de Wi-Fi o de celda reinicia el contador.
- Batería: entra en ahorro al 15% y sale al 25%, o al conectar el cargador.
- Térmica: entra en `SEVERE` y sale después de 3 min seguidos en `≤ MODERATE`.
- Ningún cambio de estado abre un diálogo. Sólo cambia en silencio el texto de la notificación (`IMPORTANCE_LOW`, `setOnlyAlertOnce`).

**Decisión clave de plataforma.** Desde Android 14, un servicio de primer plano de micrófono **sólo puede arrancar con la app visible**. Por eso Privado, Batería y Térmico **cierran `AudioRecord` pero no detienen el servicio**. Mientras el servicio siga vivo, "Reanudar" vuelve a abrir el micrófono desde la notificación sin abrir la app. Si Android o el fabricante matan el proceso, aparece "Tocá para reanudar", que abre la Activity y re-arranca el servicio de forma legal. Tampoco hay arranque automático al prender el teléfono: Android 15 lo prohíbe para servicios de micrófono, así que **después de reiniciar hay que abrir la app una vez**.

### 1.2 Cascada de audio (100% local)

```mermaid
flowchart TD
    MIC[AudioRecord 16 kHz mono<br/>VOICE_RECOGNITION + AEC si existe] --> F[Frame 32 ms]
    F --> TTS{isSpeakingTTS<br/>o cooldown 0,6 s?}
    TTS -- sí --> DROP0[descartar frame<br/>+ segmento abierto]
    TTS -- no --> VAD[Capa 1a · Silero VAD v5]
    VAD --> SEG[Segmentador<br/>pre-roll 192 ms · hangover 320 ms · máx. 15 s]
    SEG --> MUS{Capa 1b · música/TV<br/>YAMNet o heurística<br/>≥0.35 casa / ≥0.5 afuera}
    MUS -- sí --> DROP1[descartar]
    MUS -- no --> SPK[Capa 2 · embedding de voz<br/>máx. coseno vs OWNER_VOICE_ANCHOR]
    SPK --> LS{Capa 3 · parlante<br/>rango dinámico + graves<br/>sólo si NO es el dueño}
    LS -- parlante --> DROP2[descartar]
    LS -- ok --> RULE{¿habló el dueño<br/>en los últimos 60 s?}
    RULE -- no --> DROP3[descartar · TV mientras estás callado]
    RULE -- sí --> DISK[(WAV del segmento<br/>ambient_raw/ep_id/)]
    DISK -. WorkManager .-> STT[whisper.cpp local<br/>o reconocedor del sistema]
    STT --> ECHO[filtro textual de eco TTS]
    ECHO --> REL{Capa 4 · relevancia<br/>KEEP / DISCARD}
    REL -- DISCARD --> DEL[borrar audio + transcript]
    REL -- KEEP --> EXT[Extracción<br/>reglas o Gemma local + reglas]
    EXT --> DB[(Room: episodios, pendientes,<br/>chunks FTS, hechos, personas)]
    DB --> RET[borrar WAV según la política]
    DB --> BRAIN[Capa Segundo Cerebro<br/>pre-reunión · resúmenes · recordatorios]
```

**Respuestas rápidas.** El reconocimiento arranca en la primera pausa y corre mientras se espera (0,8 s) si seguís hablando; si seguís, se descarta. El reconocedor de Google se espera según lo que dura la frase y descansa 10 min si se cuelga dos veces. La hora y la fecha se contestan en el teléfono. Wikipedia y la IA se consultan a la vez. La conexión con Gemini se abre antes y se reutiliza. «Lo que escuché» muestra cuánto tardó cada paso y quién contestó.

**Tele de fondo (`TvGuard`).** Una voz que habla ≥20 s sin que participes se toma como tele, radio o video y no entra en la charla, aunque hables después (tampoco lo que quedó en espera). Con algo prendido, una voz nueva sólo entra si te contesta. Quien conversa con vos o ya es conocido no se confunde. Las huellas viven en memoria y se olvidan a los 5 min. Lo que reproduce este celular por el parlante no se guarda. El umbral de tu voz se acota a 0,53 (antes 0,65 y tus frases de lejos salían como «Otro»), y «Soy yo» en Charlas corrige y aprende.

**Regla central contra la TV.** Una voz que no es la tuya **sólo se guarda si hablaste en los últimos 60 s**. Si estás callado mirando el noticiero, nada llega al disco, aunque el VAD detecte voz y la heurística de música falle. Esto depende de la Capa 2, así que el enrolamiento de voz es obligatorio para capturar.

---

## 2. Stack $0 on-device y perfiles por gama

| Función | Componente (licencia) | Peso | Dónde corre |
|---|---|---|---|
| VAD | Silero VAD v5 ONNX (MIT) + ONNX Runtime Android (MIT) | ~2 MB | hilo de captura, <1 ms por frame |
| Anti-música/TV | YAMNet TFLite vía MediaPipe Audio (Apache-2.0); heurística propia como fallback | ~4 MB | hilo de captura, 1 inferencia por segundo |
| Huella de voz | CAM++ (3D-Speaker) o WeSpeaker ResNet34 en ONNX; fbank Kaldi propio en Kotlin | ~28 MB | al cerrar cada segmento |
| Parlante | heurística propia (rango dinámico + graves) | 0 | al cerrar cada segmento |
| STT | whisper.cpp v1.7.2 (MIT) por JNI, `ggml-base-q5_1` o `tiny-q5_1`; fallback: reconocedor on-device del sistema (Android 13+) | 31–57 MB | WorkManager, por defecto sólo cargando `[ASSUMPTION]` |
| Extracción | reglas deterministas en español rioplatense; opcional Gemma 1B int4 vía MediaPipe LLM Inference | 0 / ~550 MB | WorkManager |
| Búsqueda | SQLite FTS4 (unicode61) + embedding léxico con hashing (256 dims) + recencia | 0 | consulta |
| TTS | `TextToSpeech` nativo es-AR, con foco de audio y ducking | 0 | app |
| Base de datos | Room/SQLite en almacenamiento interno, con cifrado del sistema (FBE) | — | — |
| Respaldo | archivo `.mosv` con AES-256-GCM por bloques y clave PBKDF2, guardado donde elijas con el selector del sistema (Drive gratuito, SD, USB, PC) | — | manual |

**Degradación automática (`DeviceProfile`).** Se mide `totalMem`. Un teléfono vendido como "6 GB" reporta unos 5,5 GB y uno de "8 GB" unos 7,3 GB.

| | Gama baja (< 3,5 GB o sin arm64) | Gama media (3,5–7 GB, incluye "6 GB") | Gama alta (≥ 7 GB) |
|---|---|---|---|
| Anti-música | heurística | YAMNet | YAMNet |
| STT | tiny-q5_1 (2 hilos) o el reconocedor del sistema | base-q5_1 (4 hilos) | base-q5_1 (4 hilos) |
| Extracción | reglas | **reglas**, LLM apagado | Gemma 1B int4 + reglas, **sólo si en ese momento** hay ≥1,8 GB libres y temperatura `< MODERATE` |
| Calidad esperada | resúmenes extractivos y pendientes por patrones | igual, con mejor transcripción | resúmenes abstractivos y más pendientes detectados |

**¿Por qué no usar el LLM en 6 GB?** Con Android y tus apps abiertas quedan unos 2 GB. Gemma 1B int4 ocupa entre 1 y 1,3 GB de RAM, y el gestor de memoria terminaría matando el servicio de captura. Si querés probar igual, hay un interruptor experimental en Ajustes.

**Anti-alucinación del LLM.** Las reglas corren siempre primero y son la base. Un compromiso que proponga el LLM sólo se acepta si su "evidencia" aparece **literalmente** en el transcript. La fecha **nunca** sale del LLM: se recalcula con `SpanishDateParser` sobre esa frase.

**Enchufar una API paga *después* de validar.** `SpeechToText` y `Extractor` son interfaces. Un `CloudSttAdapter` o un `CloudExtractor` se agregan en `SttFactory` o `ExtractorFactory` detrás de un interruptor explícito, enviando **sólo el transcript** (nunca el audio de terceros), y únicamente si los 30 días demostraron valor. Antes de decidir, conviene medir cuántos minutos de habla se guardan por día en la prueba: ese número define el costo real.

---

## 3. Estructura del proyecto

```
Memorian/
├── settings.gradle.kts · build.gradle.kts · gradle.properties
├── docs/ARQUITECTURA.md · docs/MODELOS.md
└── app/
    ├── build.gradle.kts                      # minSdk 29, target 35, arm64, CMake
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml           # FGS microphone, tile, receiver, permisos opcionales
        │   ├── cpp/ CMakeLists.txt · whisper_jni.cpp   # whisper.cpp descargado con FetchContent
        │   ├── res/xml/data_extraction_rules.xml        # nada sale por backup automático
        │   └── java/com/memoriaos/
        │       ├── MemoriaApp.kt             # DI manual (AppGraph)
        │       ├── core/      AppSettings · DeviceProfile · ModelStore
        │       ├── service/   MemoryForegroundService · CaptureStateMachine · ContextSignals
        │       ├── audio/     AudioFilterPipeline · SileroVad · MusicClassifier (YAMNet/heurística) · SpeakerClustering
        │       │              SpeakerEmbedding (fbank, embedder, ancla) · LoudspeakerDetector
        │       │              TtsController · DspUtils (FFT, WAV)
        │       ├── stt/       SpeechToText (whisper.cpp JNI + reconocedor del sistema)
        │       ├── nlp/       TextNorm · SpanishDateParser · RuleBasedExtractor · LocalLlmExtractor
        │       │              RelevanceFilter · HashedEmbedder · Extraction
        │       ├── data/      RoomEntities (entidades + DAO + DB) · EpisodeRepository · FamilyVaultRepository
        │       ├── query/     MemoryQueryEngine
        │       ├── work/      ProcessEpisodeWorker · RawAudioJanitorWorker · SecondBrain (proactivo)
        │       └── ui/        MainActivity (Compose) · Enrollment (+ tile de nota rápida)
        └── test/java/com/memoriaos/LogicTest.kt   # fechas, extracción, máquina de estados
```

---

## 4. Esquema de datos

```mermaid
erDiagram
    persons ||--o{ episode_participants : participa
    episodes ||--o{ episode_participants : tiene
    episodes ||--o{ action_items : genera
    episodes ||--o{ memory_chunks : indexa
    persons ||--o{ action_items : "debe o le deben"
    persons ||--o{ memory_chunks : ""
    persons ||--o{ memory_facts : "datos durables"
    persons ||--o{ family_vault_items : "voz y anécdotas"
    memory_chunks ||--|| memory_chunks_fts : "FTS4 con triggers"
```

**Esquema mínimo, respetado tal cual:** `persons`, `episodes`, `action_items`, `memory_chunks` y `family_vault_items`, con exactamente las columnas pedidas.

**Extensiones `[EXT]`:**

- `persons.consent_status`: `UNKNOWN`, `OK` o `EXCLUDED`.
- `episodes.processing_status` y `episodes.speech_ms`.
- `action_items.owed` (`BY_ME` / `TO_ME`, para los pendientes en los dos sentidos) y `action_items.created_at`.
- `episodes.segments_json`: líneas con hablante, tiempo y archivo de audio. `episodes.audio_decision`: `PENDING` / `KEEP` / `DELETE`.
- `family_vault_items.tags_json`.
- `episode_participants`: relación N:M entre episodios y personas.
- `memory_facts`: cumpleaños, familia, gustos, trabajo, lugar y dónde dejaste algo. Cada hecho tiene un `superseded`, así que el dato nuevo reemplaza al viejo.
- `memory_chunks_fts`: índice léxico.

`summary_md` tiene secciones fijas (`## Resumen`, `## Temas`, `## Acuerdos`, `## Compromisos`, `## Preguntas gancho`) para que las consultas funcionen sin LLM.

**Datos biométricos.** Por defecto sólo se guarda la huella de voz **del dueño** (`voice_embedding_ref`), en almacenamiento interno. A los terceros no se les toma huella: se identifican por nombre en el transcript.

---

## 5. Contratos internos

| Contrato | Quién lo implementa | Garantías |
|---|---|---|
| `EpisodeSink` (`onConversationStarted / onSegment / onConversationEnded / canAcceptMoreAudio`) | `EpisodeRecorder` | Escritura en su propio hilo y en orden; WAV atómico (`.tmp` + rename); si se supera el presupuesto de disco **deja de escribir** en lugar de borrar en silencio |
| `MusicClassifier` | `YamnetMusicClassifier`, `HeuristicMusicDetector` | Devuelve 0..1 sobre una ventana de ~1–1,5 s |
| `SpeechToText` | `WhisperCppStt`, `SystemSpeechRecognizerStt` | Filtra las alucinaciones típicas de Whisper; devuelve "" con clips de menos de 0,5 s |
| `Extractor` | `RuleBasedExtractor`, `LocalLlmExtractor` | Todo compromiso, fecha o hecho sale de una frase literal |
| `ProcessEpisodeWorker` | WorkManager | 8 min por corrida y continuación si no termina; progreso por segmento; reintenta si la temperatura está en `≥ MODERATE` |
| `RawAudioJanitorWorker` | WorkManager, diario | Completa borrados interrumpidos, expira lo que quedó atrasado más de 7 días, elimina huérfanos y re-encola trabajo perdido |
| `ProactiveWorker` | WorkManager, cada 15 min | Máximo un aviso por reunión y dos resúmenes por día; nunca manda notificaciones vacías |

---

## 6. Las tres reglas que pediste explicar

### 6.1 Ciclo de borrado del audio crudo (lo decidís vos)

**Principio: la transcripción siempre queda para consultar.** Borrar el audio sólo quita la posibilidad de volver a escucharlo; "¿qué me dijo Juan sobre…?" sigue funcionando sobre el texto. Para que no quede nada está "Borrar charla".

**Por qué "Conservar 7 días" por defecto.** Si el audio se borrara al transcribir, no podrías comprobar qué te dijeron, y Whisper se equivoca con ruido. Si se guardara para siempre, se acumularían gigas de audio de terceros. Una semana es margen suficiente para escuchar algo dudoso; lo que te importa lo fijás con un toque.

**Qué controla el usuario:**

- **Pregunta por charla:** al guardar una charla llega una notificación silenciosa: "¿Conservás el audio de la charla con Juan (hoy 15:30)?". Si no se sabe con quién era: "…de la charla del sábado 12 a las 09:05". Tiene los botones **Conservar** (nunca se borra solo) y **Borrar audio**. Sin respuesta, se aplica la política. Se puede desactivar en Ajustes.
- **Pestaña Charlas:** transcript completo con `Yo` / `Otro 1` / `Otro 2` (o el nombre, si hubo una sola voz ajena y una sola persona detectada), ▶ para escuchar cada frase, y botones para conservar o borrar el audio, borrar una frase o borrar la charla.
- **Políticas** en Ajustes: borrar al transcribir (máxima privacidad), **7 días (default)** o hasta que lo borres.

**Ciclo técnico:**

1. **Captura:** sólo se escriben a disco los segmentos que pasaron las Capas 1 a 3 y la regla del dueño (WAV de 16 kHz, unos 115 MB por hora de habla guardada).
2. **Transcripción:** cada segmento deja un `.txt` al lado (y un `.emb` temporal si es una voz ajena, para separar hablantes). Con la política "borrar al transcribir", el WAV se borra apenas tiene texto. Las líneas quedan en `episodes.segments_json` con hablante, tiempo y archivo.
3. **Commit:** el transcript y el resultado se guardan en Room en una sola transacción.
4. **DISCARD:** se borran el audio y el transcript, sea cual sea la política. **KEEP:** el audio se borra según tu decisión (`audio_decision`: KEEP gana siempre, DELETE borra ya) o, si no decidiste, según la política.
4b. **Tope de disco:** si el audio conservado pasa el 80% del tope, se libera primero lo más viejo **no fijado** hasta bajar al 60%. Nunca se tocan charlas marcadas "Conservar" ni audio todavía sin procesar.
5. **Red de seguridad diaria:** si el proceso murió entre el commit y el borrado, el janitor lo completa. El audio que no se pudo procesar en 7 días `[ASSUMPTION]` se borra igual y el episodio queda como `EXPIRED`: se prioriza la privacidad sobre la completitud. Las carpetas huérfanas también se eliminan.
6. **Borrado total:** por persona (todas sus charlas, pendientes, hechos y audio; la Bóveda se conserva salvo que lo pidas explícitamente) o por rango de fechas.
7. La **Bóveda Familiar** vive en `filesDir/vault/` y **nunca** pasa por este ciclo.

### 6.2 `isSpeakingTTS` (anti-eco y anti-autoindexación)

Hay tres defensas en capas:

1. **Compuerta de captura.** `TtsController.speak()` pone `isSpeakingTTS = true` **antes** de llamar al motor, para cubrir su latencia de arranque. `onDone`, `onStop` u `onError` abren un cooldown de **2,5 s** para la cola de reverberación y el buffer. Mientras `isCaptureSuppressed()` sea verdadero, el pipeline descarta cada frame, el segmento abierto y el pre-roll, y reinicia el VAD.
2. **Hardware.** Si el equipo tiene `AcousticEchoCanceler`, se activa sobre la sesión de `AudioRecord`.
3. **Texto.** Cada frase que dice el TTS se guarda en `AppSettings.pushTtsText`. El worker descarta cualquier segmento cuyo transcript se parezca más de 0,6 (Jaccard) a algo que dijo el TTS en las últimas 24 h.

### 6.3 Fallback cuando el equipo no puede correr un LLM local

```
llmUsableNow() = existe llm.task
              && (gama HIGH || (override experimental && ≥5 GB))
              && availMem ≥ 1.8 GB && !lowMemory
              && temperatura < MODERATE
```

Si no se cumple, o si el LLM falla al cargar o devuelve JSON inválido, se usa `RuleBasedExtractor`. Con eso igual tenés personas, temas, acuerdos, pendientes en los dos sentidos con fecha y confianza, hechos durables, "¿dónde dejé…?", preguntas para retomar la charla y un resumen extractivo (frases reales, no generadas). Si tampoco hay modelo de Whisper o el equipo no es arm64, el STT pasa al reconocedor on-device del sistema (Android 13+). Si no hay ninguno de los dos, el episodio queda pendiente y expira a las 7 días.

---

## 7. Capa "Segundo Cerebro" (agregada a pedido: menos cosas que recordar)

La idea es que la memoria **te encuentre a vos** en el momento justo, en lugar de que tengas que acordarte de consultarla.

| Función | Cómo funciona | Por qué te saca carga mental |
|---|---|---|
| **Brief antes de ver a alguien** | Cada 15 min se lee el calendario **local** (permiso opcional `READ_CALENDAR`). Si un evento que empieza en 20–50 min menciona a una persona conocida (en el título, la descripción o los invitados), te llega una notificación con la última charla, lo que le debés, lo que te debe, un dato personal y una pregunta para arrancar | No tenés que acordarte de preguntar |
| **Resumen de la mañana** (7:30–10) | Lo que vence hoy o ya venció, cumpleaños de la semana y a quién ves hoy | Una sola mirada al día |
| **Cierre del día** (20:30–23) | Cuántas charlas se guardaron y cuántos pendientes hay para confirmar (un toque cada uno). **Archiva solo** los pendientes de baja confianza sin confirmar de más de 7 días | La lista no se acumula |
| **Pendientes en los dos sentidos** | `owed = BY_ME / TO_ME`, según quién habló: "te paso…" dicho por vos es tuyo; "no te olvides…" dicho por el otro también es tuyo | Ves lo que te prometieron, no sólo lo que prometiste |
| **Datos durables por persona** | Hija, pareja, mascota, cumpleaños, trabajo, mudanza, gustos. El dato nuevo reemplaza al viejo | "¿Cómo se llamaba la hija de Juan?" |
| **"¿Dónde dejé…?"** | "Dejé las llaves en el cajón de la entrada" (dicho por vos) se guarda como `OBJECT_LOCATION` | Responde con la fecha en que lo dijiste |
| **Nota rápida** | Tile en Ajustes rápidos → dictado → episodio `QUICK_NOTE`. Si tiene fecha, queda **confirmado** y te llega un recordatorio a esa hora con el botón "Hecho" | Lo dictás en 3 segundos y te olvidás |
| **Consultas** | "Hoy me junto con X…", "¿qué le debo a X?", "¿qué tengo hoy?", "¿cuándo cumple X?", búsqueda libre | Respuesta en texto y, si querés, en voz |
| **"¿Qué me dijo X sobre Y?"** | Busca sólo en las líneas de la otra persona y devuelve citas textuales con fecha. Si hay audio, se marca con 🔊 para escucharlo en Charlas. Si en esa charla hubo varias voces ajenas, lo aclara | Comprobar lo que te dijeron, con el texto y la voz |
| **Separación de voces** | Dentro de cada charla, las voces ajenas se agrupan en Otro 1, Otro 2… con el mismo modelo de voz. Los embeddings de terceros son temporales y se borran con el audio | Saber quién dijo qué en charlas de 3 o más |

| **"Recordame…" con tu voz, en vivo** | Los segmentos cortos (1–10 s) que la Capa 2 identificó como tu voz se transcriben al instante con Whisper tiny, en un hilo propio que descarta si está ocupado. Si contienen "recordame / haceme acordar / anotá que / agendame", se crea una nota rápida, se procesa ya y te llega "Te lo recuerdo el lunes a las 10:00" (opcionalmente también en voz). El procesamiento nocturno no lo duplica | Lo decís y te olvidás |
| **Fechas relativas cortas** | "en 20 minutos", "en dos horas", "en media hora", "dentro de 3 horas" | Recordatorios del momento |
| **Alarmas exactas** | AlarmManager con `USE_EXACT_ALARM`: suenan aunque el teléfono esté en Doze, con el botón "Hecho". Se reprograman al reiniciar | Puntualidad |
| **Calendario automático** (opcional) | Lo de confianza alta y las notas con fecha se agendan solos en un calendario local "Memorian", con la frase original | Agenda sin tocar nada |
| **Grabar esta charla** | Botón en Inicio y en la notificación: durante 60 min guarda toda la voz, aunque no hables (médico, clase, reunión). Esas charlas saltean el filtro de relevancia | No perder lo que te explican |
| **Ventana configurable** | Las voces ajenas se siguen guardando 1, 2 (default) o 5 minutos después de que hablaste | Menos cortes |
| **Guía** | Al terminar la instalación se abre una guía con todas las funciones, ejemplos y botones para activarlas; queda en Inicio y Ajustes | Saber todo lo que puede hacer |

| **Recordatorios por situación** (memoria prospectiva) | "Recordame cuando vea a Juan…", "cuando llegue/salga de casa…". Se disparan cuando tu voz nombra a la persona (frases cortas transcriptas en vivo), en el aviso previo del calendario, o con el cambio de casa confirmado por la histéresis. Si no los marcás "Listo", se rearman a las 12 h. Tabla `context_reminders` (migración v1→v2) | Recordar en el momento útil, no a una hora arbitraria |
| **Seguimiento de lo que te cuentan** | Eventos futuros que la otra persona cuenta de sí (entrevista, examen, viaje, mudanza, casamiento…, sin términos médicos) → "¿Cómo te fue en la entrevista?" cuando el evento ya pasó: al saludarla, antes de verla o en el cierre. Tabla `follow_ups`, expiran a los 30 días | Memoria con empatía |
| **Cierre del día** (vaciado mental) | 20:30–23: qué vence mañana, quién te debe (con mensaje redactado para compartir por WhatsApp), a quién ves mañana y qué tener presente, situaciones en espera; también en voz | Soltar los bucles abiertos (efecto Zeigarnik) |

| **Transcripción con Groq** (opcional, primera de la cadena) | Whisper Large v3 con la clave gratuita del usuario. Cadena `HybridStt`: Groq → Cloudflare → whisper.cpp; el siguiente sigue desde la frase donde falló el anterior. El cupo cuenta pedidos además de minutos, así que las frases viajan en bloques de hasta 90 s y el texto vuelve a cada frase por el tiempo de cada palabra. Un 429 corto se espera; uno largo pausa Groq hasta que indique `retry-after` | Más cupo sin perder charlas |
| **Transcripción con Cloudflare** (opcional) | Whisper Large v3 Turbo en Workers AI con la cuenta gratuita del usuario (10.000 neuronas/día ≈ 214 min de audio). Token cifrado con Android Keystore. Si falla (sin internet, cupo, clave) usa whisper.cpp local. Requiere permiso INTERNET, que antes la app no tenía | Rapidez y precisión |

**Anti-ruido.** Hay tres canales de notificación: resumen (silencioso), pre-reunión (normal) y recordatorio (alto). Nunca se manda una notificación vacía y cada reunión genera un solo aviso.

---

## 8. Presupuesto de recursos en la prueba

> Son estimaciones de orden de magnitud. Todavía no están medidas en tu teléfono; la checklist de abajo dice cómo medirlas.

| Recurso | Estimación | Notas |
|---|---|---|
| RAM del servicio de captura | 120–180 MB | ORT, Silero, CAM++, YAMNet y buffers |
| RAM del worker de STT | ~150 MB (tiny) / 250–400 MB (base) | Se libera al terminar cada corrida |
| RAM del LLM | 1,0–1,5 GB | Sólo gama alta, sólo en el worker |
| Disco de modelos | ~91 MB sin LLM / ~640 MB con LLM | Se copian por `adb push` |
| Audio crudo temporal | 115 MB por hora de habla guardada | Con borrado al transcribir, casi siempre menos de 300 MB. Tope de 1,5 GB `[ASSUMPTION]` |
| Base de datos | 1–5 MB por mes | Sólo texto |
| Bóveda | 0,7 MB por minuto | AAC 96 kbps |
| Batería con micrófono continuo y pantalla apagada | 2–5 % por hora | Depende muchísimo del SoC y del fabricante. **Es lo primero que hay que medir** |
| Velocidad de STT (base, 4 hilos, gama media) | ~0,3–0,6× tiempo real | 1 h de habla tarda 20–35 min cargando |
| Precisión esperada en español conversacional | tiny: floja / base: aceptable | Con ruido de ambiente y celular en el bolsillo empeora |
| **Costo** | **$0** | Sin cuentas, sin tarjeta, sin servidor |

---

## 9. Checklist de pruebas en dispositivo real

**Instalación y modelos**

- [ ] Build `assembleDebug` OK (la primera vez descarga whisper.cpp). Instalar con `adb install`.
- [ ] `adb push` de los modelos (ver `MODELOS.md`); en Ajustes, todos con ✅.
- [ ] Enrolamiento en un lugar silencioso, umbral mostrado entre 0,40 y 0,65.

**Precisión de los filtros** (mirar los contadores en Inicio)

- [ ] 10 min de TV con noticiero y vos callado → **0 episodios** (los descartes deberían caer en "sin vos").
- [ ] 10 min de música → "música/TV" sube y no hay episodios.
- [ ] Charla real de 5 min frente a frente → 1 episodio, `owner_present = true`.
- [ ] La misma charla con el teléfono en el **bolsillo** → ¿se detecta tu voz? Si no, re-enrolar con el teléfono en el bolsillo o bajar el umbral 0,05.
- [ ] Un familiar habla solo cerca del teléfono → no debería guardarse (no sos vos).
- [ ] Charla en un bar con música de fondo → no debería perderse (YAMNet atenúa cuando domina el habla).

**TTS y eco**

- [ ] Preguntar con "Leer en voz alta": la respuesta **no** aparece en ningún transcript posterior.
- [ ] "Avisar en voz": el aviso no queda grabado.

**Plataforma**

- [ ] Pantalla apagada 2 h: el servicio sigue vivo (`adb shell dumpsys activity services com.memorian`).
- [ ] Privado → Reanudar desde la notificación **sin abrir la app** → el micrófono vuelve (punto verde de Android 12+).
- [ ] Forzar el cierre (`adb shell am kill com.memorian`) → aparece "Tocá para reanudar".
- [ ] Reiniciar el teléfono → abrir la app una vez (esperado en Android 15).
- [ ] Batería al 14% → ahorro, micrófono cerrado; al cargar vuelve.
- [ ] Equipo caliente (jugar 10 min) → los workers se postergan.
- [ ] Excluir de la optimización de batería; en Xiaomi, Samsung o Huawei, revisar dontkillmyapp.com.

**Datos y privacidad**

- [ ] Después de procesar: `adb shell run-as com.memorian ls files/ambient_raw` vacío o sin WAV.
- [ ] Una llamada telefónica no se graba (Android silencia la captura).
- [ ] Tras una charla llega "¿Conservás el audio…?". "Conservar" → a los 8 días sigue el ▶. "Borrar audio" → desaparece el ▶ pero la transcripción y "¿qué me dijo…?" siguen funcionando.
- [ ] Charla de 3 personas → en Charlas aparecen Otro 1 y Otro 2 bien separados (revisar 5 frases).
- [ ] "Borrar todo de esta persona" → no queda nada en consultas ni en pendientes.
- [ ] Exportar la Bóveda a Drive o USB → "Verificar backup" OK. Cambiar un byte del archivo → la verificación falla.

**Segundo cerebro**

- [ ] Crear un evento "Café con Juan" dentro de 30 min → llega el brief.
- [ ] Nota rápida "recordame en 2 horas…" → no tiene fecha parseable → queda en Pendientes con confianza baja (esperado). Con "hoy a las 18" → llega el recordatorio.
- [ ] "Dejé el pasaporte en el placard" → después preguntar "¿dónde dejé el pasaporte?".

**Batería real (lo más importante de la prueba)**

- [ ] `adb shell dumpsys batterystats --reset` y medir 8 h de uso normal. Anotar el porcentaje por hora.

**Métricas para decidir al día 30:** episodios por día, porcentaje de falsos positivos de TV (revisar 20 episodios a mano), pendientes confirmados contra descartados, cuántas veces la notificación previa a una reunión te sirvió, y batería por hora.

---

## 10. Límites que no se pueden evitar (dicho de frente)

- **Grabar a terceros** tiene implicancias legales y éticas que dependen del lugar; esto no es asesoramiento legal. Por eso existen el indicador visible, el aviso por voz, el modo "sólo mi voz", el bloqueo por persona (`EXCLUDED`) y el borrado total.
- **Play Store:** una app de micrófono continuo difícilmente pase su política. Esto es un APK personal instalado a mano.
- **La identificación del dueño** se degrada con el teléfono en el bolsillo, con ronquera o con ruido fuerte. Es el principal riesgo de perder charlas: hay que medirlo.
- **Whisper alucina** con ruido. Para mitigarlo: VAD previo, `no_context`, filtro de frases basura y la Capa 4.
- **Las fechas relativas** ("el martes") se resuelven contra la hora de inicio de la charla. Todo pasa por confirmación salvo las notas rápidas con fecha.

## Órdenes, memoria de fondo, alarmas y ayuda (0.1.142)

- **Órdenes y charla (reescrito en 0.1.151):** tres piezas. `audio/TurnDetector` decide cuándo alguien empezó y terminó de hablar sobre el audio entero (0,64 s previos, fin a los 0,8 s de silencio, hasta 2 s si la frase quedó a medias; lo que suena 13 dB más bajo que quien habla, como la tele, cuenta como silencio). `stt/Understanding` reconoce con Google en el teléfono y Whisper en la nube a la vez, y pasa a la IA las versiones distintas (`query/HeardAs`); la usan igual la escucha y el botón. `service/Ears` decide si era para Cuni: Dormida (hace falta «Cuni», de cualquier voz), Atenta (dijo sólo «Cuni»: "¿Sí?" y espera el pedido 12 s) y Charla (12 s después de cada respuesta no hace falta repetir el nombre). En la charla se ignora lo que suena mucho más bajo que quien venía hablando o viene de la tele, y la IA puede contestar "ignorar" si no le hablaban a ella. Sin saber si es para Cuni, lo que va a la nube tiene tope por minuto y por día y nunca durante una charla entre personas.
- **Memoria de fondo (`MediaMemory`, `BackgroundMemory`):** tele, videos, música, voces de fondo y «hablando solo» van como episodios `MEDIA`; lo hablado con Cuni, como `CUNI`. Sólo texto, sin audio, sin crear personas ni pendientes. La tele se pasa a texto sólo con Wi-Fi, hasta 15 min por hora y 90 por día. Se apaga en Ajustes › Privacidad.
- **Alarmas:** `setAlarmClock`; se reponen al abrir la app, al reiniciar, si cambia la hora y cada 15 min. Las perdidas con el teléfono apagado suenan al volver (12 h; rutinas, 3 h). Sin atender: repiten 2 veces. Si el volumen de alarma está muy bajo, sube al 60 % mientras suena.
- **Ayuda:** «Cuni, ayuda» pregunta, acepta el sí o el no de cualquier voz y, si no hay respuesta en 12 s, llama a la persona de confianza. Al 911 nunca se llama sin un sí.
- **Voces aprendidas (`VoiceMemory`, `VoiceTraces`, `VoiceTeacher`, 0.1.147):** «¿Quién era?» (yo / tele / otra persona, con nombre opcional) corrige la frase, aprende esa voz y corrige las parecidas de los últimos 14 días en lo de fondo. La cascada consulta primero lo aprendido (parecido ≥ 0,52 y ventaja ≥ 0,05); vale la última corrección. Cómo sonaba cada frase se guarda sólo en el teléfono, hasta 14 días. Cuni pregunta por voces desconocidas hasta 5 veces por día.
- **Revisión en el teléfono (`Checkup`, 0.1.149):** Ajustes › «Revisar que todo funcione» prueba permisos, alarmas, ayuda y la velocidad real de cada reconocedor y de la IA con las claves de la persona. «Probar una alarma» usa el mismo camino que un recordatorio por voz.
- **Ayuda (`HelpWords`):** entiende frases («me caí», «no puedo respirar»), y «no puedo respirar» como respuesta cuenta como sí. Android no permite que una app llame sola al 911: se deja el número listo en la pantalla.
