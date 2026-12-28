package com.memoriaos

import ai.onnxruntime.OrtEnvironment
import android.app.Application
import android.content.Context
import com.memoriaos.audio.TtsController
import com.memoriaos.core.AppSettings
import com.memoriaos.core.DeviceProfile
import com.memoriaos.core.ModelStore
import com.memoriaos.data.EpisodeRepository
import com.memoriaos.data.FamilyVaultRepository
import com.memoriaos.data.MemoriaDatabase
import com.memoriaos.nlp.HashedEmbedder
import com.memoriaos.query.MemoryQueryEngine
import com.memoriaos.work.RawAudioJanitorWorker

class MemoriaApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        RawAudioJanitorWorker.schedule(this)
        // Copia única de los modelos incluidos en el APK (unos segundos, en segundo plano).
        Thread({ graph.models.installBundled() }, "memorian-models").start()
        // Las alarmas de los recordatorios se controlan en cada arranque: algunos teléfonos las borran.
        Thread({ runCatching {
            com.memoriaos.work.KeepAliveWorker.schedule(this)
            kotlinx.coroutines.runBlocking { com.memoriaos.work.ReminderScheduler.rescheduleAll(this@MemoriaApp) }
        } }, "memorian-alarms").start()
    }
}

/** DI manual: sin Hilt para mantener el build simple y el arranque rápido. */
class AppGraph(val app: Application) {
    val settings = AppSettings(app)
    val secrets = com.memoriaos.core.SecretStore(app)
    val models = ModelStore(app)
    /** Las voces que le enseñaste (vos, la tele, otras personas) y cómo sonaba cada frase guardada. */
    val voices by lazy { com.memoriaos.audio.VoiceMemory(java.io.File(app.filesDir, "voices/learned.bin")) }
    val traces by lazy { com.memoriaos.audio.VoiceTraces(java.io.File(app.filesDir, "voice_traces")) }
    val profile: DeviceProfile by lazy { DeviceProfile.detect(app) }
    val db: MemoriaDatabase by lazy { MemoriaDatabase.build(app) }
    val ortEnv: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    val tts: TtsController by lazy { TtsController(app, settings) }
    val hashedEmbedder = HashedEmbedder()
    val episodes: EpisodeRepository by lazy { EpisodeRepository(app, db, settings, hashedEmbedder) }
    val vault: FamilyVaultRepository by lazy { FamilyVaultRepository(app, db) }
    val queryEngine: MemoryQueryEngine by lazy { MemoryQueryEngine(db, hashedEmbedder) }
}

val Context.graph: AppGraph get() = (applicationContext as MemoriaApp).graph
