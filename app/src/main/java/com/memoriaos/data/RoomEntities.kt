package com.memoriaos.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Fts4
import androidx.room.FtsOptions
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray

// ───────────────────────── Enums (guardados como TEXT) ─────────────────────────
/** MEDIA = lo escuchado de fondo (tele, video, música) o cuando hablabas solo; CUNI = lo hablado con Cuni. */
enum class SourceType { AMBIENT, QUICK_NOTE, FORCED, MESSAGES, MEDIA, CUNI }
enum class KeepDecision { PENDING, KEEP, DISCARD, EXPIRED }
enum class ProcessingStatus { RECORDING, RECORDED, TRANSCRIBING, DONE }
enum class Confidence { ALTA, MEDIA, BAJA }
enum class ActionStatus { PENDING_CONFIRMATION, CONFIRMED, SENT_TO_CALENDAR, DONE, DISMISSED, AUTO_ARCHIVED }
/** [EXT] Bucle abierto en los dos sentidos: lo que yo debo vs. lo que me deben. */
enum class Owed { BY_ME, TO_ME }
enum class ConsentStatus { UNKNOWN, OK, EXCLUDED }
enum class BackupStatus { LOCAL_ONLY, EXPORTED, VERIFIED }
enum class AudioDecision { PENDING, KEEP, DELETE }
/** [EXT] Datos durables por persona (segundo cerebro). Sin categorías de salud: son datos sensibles de terceros. */
enum class FactKind { BIRTHDAY, FAMILY, PREFERENCE, WORK, PLACE, OBJECT_LOCATION, NOTE }

// ───────────────────────── Esquema mínimo exigido ─────────────────────────
@Entity(tableName = "persons", indices = [Index("display_name")])
data class PersonEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "aliases_json") val aliasesJson: String = "[]",
    val relationship: String = "",               // "self" | "auto" | "amigo" | "familia" | ...
    @ColumnInfo(name = "voice_embedding_ref") val voiceEmbeddingRef: String? = null, // sólo dueño por defecto
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "consent_status") val consentStatus: String = ConsentStatus.UNKNOWN.name, // [EXT]
) {
    fun aliases(): List<String> = runCatching {
        val a = JSONArray(aliasesJson); (0 until a.length()).map { a.getString(it) }
    }.getOrDefault(emptyList())
}

@Entity(tableName = "episodes", indices = [Index("started_at"), Index("keep_decision"), Index("processing_status")])
data class EpisodeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "source_type") val sourceType: String = SourceType.AMBIENT.name,
    @ColumnInfo(name = "started_at") val startedAt: Long,
    @ColumnInfo(name = "ended_at") val endedAt: Long? = null,
    @ColumnInfo(name = "location_bucket") val locationBucket: String = "unknown",
    @ColumnInfo(name = "owner_present") val ownerPresent: Boolean = false,
    @ColumnInfo(name = "keep_decision") val keepDecision: String = KeepDecision.PENDING.name,
    @ColumnInfo(name = "summary_md") val summaryMd: String? = null,
    @ColumnInfo(name = "raw_audio_path") val rawAudioPath: String? = null,
    @ColumnInfo(name = "transcript_text") val transcriptText: String? = null,
    @ColumnInfo(name = "processing_status") val processingStatus: String = ProcessingStatus.RECORDING.name, // [EXT]
    @ColumnInfo(name = "speech_ms") val speechMs: Long = 0,                                                  // [EXT]
    /** [EXT] Líneas con hablante y tiempo: [{"s":ms,"e":ms,"spk":"Yo|Otro 1","t":"texto","f":"seg_x.wav"}] */
    @ColumnInfo(name = "segments_json") val segmentsJson: String? = null,
    /** [EXT] Decisión del usuario sobre el audio: PENDING (aplica la política), KEEP (nunca se borra solo), DELETE. */
    @ColumnInfo(name = "audio_decision") val audioDecision: String = AudioDecision.PENDING.name,
)

@Entity(
    tableName = "action_items",
    foreignKeys = [
        ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episode_id"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = PersonEntity::class, parentColumns = ["id"], childColumns = ["person_id"], onDelete = ForeignKey.SET_NULL),
    ],
    indices = [Index("episode_id"), Index("person_id"), Index("status"), Index("due_at")]
)
data class ActionItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "episode_id") val episodeId: Long,
    @ColumnInfo(name = "person_id") val personId: Long?,
    val description: String,
    @ColumnInfo(name = "due_at") val dueAt: Long?,
    val confidence: String,
    val status: String = ActionStatus.PENDING_CONFIRMATION.name,
    @ColumnInfo(name = "calendar_event_id") val calendarEventId: Long? = null,
    val owed: String = Owed.BY_ME.name,                                           // [EXT]
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(), // [EXT]
    /** [v3] Rutina: "D 09:00" / "W 1,2,3,4,5 08:00" (ver nlp.Recurrence). null = una sola vez. */
    @ColumnInfo(name = "recurrence") val recurrence: String? = null,
)

@Entity(
    tableName = "memory_chunks",
    foreignKeys = [
        ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episode_id"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = PersonEntity::class, parentColumns = ["id"], childColumns = ["person_id"], onDelete = ForeignKey.SET_NULL),
    ],
    indices = [Index("episode_id"), Index("person_id")]
)
data class MemoryChunkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "episode_id") val episodeId: Long,
    @ColumnInfo(name = "person_id") val personId: Long?,
    val text: String,
    @ColumnInfo(name = "embedding_vec", typeAffinity = ColumnInfo.BLOB) val embeddingVec: ByteArray,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
)

/** Índice léxico FTS4 sincronizado automáticamente por Room (triggers) con memory_chunks. */
@Fts4(contentEntity = MemoryChunkEntity::class, tokenizer = FtsOptions.TOKENIZER_UNICODE61)
@Entity(tableName = "memory_chunks_fts")
data class MemoryChunkFts(@ColumnInfo(name = "text") val text: String)

@Entity(
    tableName = "family_vault_items",
    foreignKeys = [ForeignKey(entity = PersonEntity::class, parentColumns = ["id"], childColumns = ["person_id"], onDelete = ForeignKey.RESTRICT)],
    indices = [Index("person_id")]
)
data class FamilyVaultItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "person_id") val personId: Long,
    val title: String,
    @ColumnInfo(name = "prompt_question") val promptQuestion: String,
    @ColumnInfo(name = "audio_path") val audioPath: String,
    val sha256: String,
    @ColumnInfo(name = "recorded_at") val recordedAt: Long,
    @ColumnInfo(name = "backup_status") val backupStatus: String = BackupStatus.LOCAL_ONLY.name,
    @ColumnInfo(name = "tags_json") val tagsJson: String = "[]", // [EXT]
)

// ───────────────────────── Extensiones [EXT] ─────────────────────────
@Entity(
    tableName = "episode_participants",
    primaryKeys = ["episode_id", "person_id"],
    foreignKeys = [
        ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episode_id"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = PersonEntity::class, parentColumns = ["id"], childColumns = ["person_id"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("person_id")]
)
data class EpisodeParticipantEntity(
    @ColumnInfo(name = "episode_id") val episodeId: Long,
    @ColumnInfo(name = "person_id") val personId: Long,
)

/** Hechos durables: "cumple el 3 de mayo", "la hija se llama Sofi", "las llaves están en el cajón". */
@Entity(
    tableName = "memory_facts",
    foreignKeys = [
        ForeignKey(entity = PersonEntity::class, parentColumns = ["id"], childColumns = ["person_id"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episode_id"], onDelete = ForeignKey.SET_NULL),
    ],
    indices = [Index("person_id"), Index("kind"), Index(value = ["person_id", "kind", "fact_key"])]
)
data class MemoryFactEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "person_id") val personId: Long,
    @ColumnInfo(name = "episode_id") val episodeId: Long?,
    val kind: String,
    @ColumnInfo(name = "fact_key") val key: String,     // "llaves", "hija", "cumpleaños"
    val value: String,                                  // "en el cajón de la entrada", "Sofi", "03-05"
    val confidence: String,
    val superseded: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
)

/** [EXT v2] Recordatorio por situación: "cuando vea a Juan…", "cuando llegue a casa…". */
@Entity(tableName = "context_reminders")
data class ContextReminderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: String,                                         // PERSON | ARRIVE_HOME | LEAVE_HOME
    @ColumnInfo(name = "person_id") val personId: Long? = null,
    @ColumnInfo(name = "person_name") val personName: String? = null,
    val task: String,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    val status: String = "OPEN",                              // OPEN | FIRED | DONE
    @ColumnInfo(name = "fired_at") val firedAt: Long? = null,
)

/** [EXT v2] Seguimiento de algo que te contaron: "el jueves tengo la entrevista" -> "¿Cómo te fue en la entrevista?". */
@Entity(tableName = "follow_ups")
data class FollowUpEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "person_id") val personId: Long,
    @ColumnInfo(name = "episode_id") val episodeId: Long? = null,
    val noun: String,
    val question: String,
    @ColumnInfo(name = "event_at") val eventAt: Long? = null,
    val evidence: String,
    val status: String = "PENDING",                           // PENDING | ASKED | DISMISSED
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
)

// ───────────────────────── DAOs ─────────────────────────
@Dao
interface PersonDao {
    @Insert suspend fun insert(p: PersonEntity): Long
    @Update suspend fun update(p: PersonEntity)
    @Query("SELECT * FROM persons ORDER BY display_name") suspend fun all(): List<PersonEntity>
    @Query("SELECT * FROM persons ORDER BY display_name") fun observeAll(): Flow<List<PersonEntity>>
    @Query("SELECT * FROM persons WHERE id = :id") suspend fun byId(id: Long): PersonEntity?
    @Query("SELECT * FROM persons WHERE relationship = 'self' LIMIT 1") suspend fun owner(): PersonEntity?
    @Query("DELETE FROM persons WHERE id = :id") suspend fun delete(id: Long)
}

@Dao
interface EpisodeDao {
    @Insert fun insertBlocking(e: EpisodeEntity): Long
    @Insert suspend fun insert(e: EpisodeEntity): Long
    @Query("SELECT * FROM episodes WHERE id = :id") suspend fun byId(id: Long): EpisodeEntity?
    @Query("SELECT * FROM episodes WHERE started_at >= :from AND started_at < :to ORDER BY started_at") suspend fun between(from: Long, to: Long): List<EpisodeEntity>
    @Query("UPDATE episodes SET ended_at = :end, speech_ms = :count, summary_md = :summary WHERE id = :id") suspend fun updateMessages(id: Long, end: Long, count: Long, summary: String)
    @Query("UPDATE episodes SET ended_at = :endedAt, owner_present = :ownerPresent, speech_ms = :speechMs, processing_status = 'RECORDED', raw_audio_path = :rawPath WHERE id = :id")
    fun finishBlocking(id: Long, endedAt: Long, ownerPresent: Boolean, speechMs: Long, rawPath: String)
    @Query("UPDATE episodes SET processing_status = :status WHERE id = :id") suspend fun setStatus(id: Long, status: String)
    @Query("UPDATE episodes SET transcript_text = :transcript, summary_md = :summary, keep_decision = :decision, processing_status = 'DONE' WHERE id = :id")
    suspend fun commitResult(id: Long, transcript: String?, summary: String?, decision: String)
    @Query("UPDATE episodes SET raw_audio_path = NULL WHERE id = :id") suspend fun clearRawPath(id: Long)
    @Query("UPDATE episodes SET segments_json = :json, transcript_text = :transcript WHERE id = :id")
    suspend fun setSegments(id: Long, json: String, transcript: String)
    @Query("UPDATE episodes SET audio_decision = :decision WHERE id = :id") suspend fun setAudioDecision(id: Long, decision: String)
    @Query("SELECT * FROM episodes WHERE id = :id") fun observeById(id: Long): Flow<EpisodeEntity?>
    @Query("SELECT * FROM episodes WHERE keep_decision = 'KEEP' AND source_type != 'QUICK_NOTE' ORDER BY started_at DESC LIMIT 300") fun observeKept(): Flow<List<EpisodeEntity>>
    @Query("""SELECT e.* FROM episodes e JOIN episode_participants p ON p.episode_id = e.id
              WHERE p.person_id = :personId AND e.keep_decision = 'KEEP' ORDER BY e.started_at DESC LIMIT :limit""")
    suspend fun keptWithPerson(personId: Long, limit: Int): List<EpisodeEntity>
    @Query("UPDATE episodes SET keep_decision = 'EXPIRED', processing_status = 'DONE', raw_audio_path = NULL WHERE id = :id") suspend fun expire(id: Long)
    @Query("SELECT * FROM episodes WHERE processing_status IN ('RECORDED','TRANSCRIBING')") suspend fun pendingProcessing(): List<EpisodeEntity>
    @Query("SELECT * FROM episodes WHERE raw_audio_path IS NOT NULL") suspend fun withRawAudio(): List<EpisodeEntity>
    @Query("SELECT id FROM episodes") suspend fun allIds(): List<Long>
    @Query("""SELECT e.* FROM episodes e JOIN episode_participants p ON p.episode_id = e.id
              WHERE p.person_id = :personId AND e.keep_decision = 'KEEP' ORDER BY e.started_at DESC LIMIT 1""")
    suspend fun lastKeptWithPerson(personId: Long): EpisodeEntity?
    @Query("SELECT COUNT(*) FROM episodes WHERE keep_decision = 'KEEP' AND started_at >= :since") suspend fun keptSince(since: Long): Int
    @Query("SELECT id FROM episodes WHERE started_at BETWEEN :from AND :to") suspend fun idsInRange(from: Long, to: Long): List<Long>
    @Query("DELETE FROM episodes WHERE id IN (:ids)") suspend fun deleteIds(ids: List<Long>)
    @Query("SELECT * FROM episodes ORDER BY started_at DESC LIMIT :limit") fun observeRecent(limit: Int): Flow<List<EpisodeEntity>>
    @Query("SELECT * FROM episodes WHERE source_type NOT IN ('QUICK_NOTE','MESSAGES','MEDIA','CUNI') ORDER BY started_at DESC LIMIT 1") suspend fun latestConversation(): EpisodeEntity?
    @Query("SELECT * FROM episodes WHERE keep_decision = 'KEEP' AND source_type NOT IN ('QUICK_NOTE','MESSAGES','MEDIA','CUNI') ORDER BY started_at DESC LIMIT :limit")
    suspend fun latestKept(limit: Int): List<EpisodeEntity>
}

@Dao
interface ActionItemDao {
    @Insert suspend fun insertAll(items: List<ActionItemEntity>): List<Long>
    @Insert suspend fun insert(item: ActionItemEntity): Long
    @Update suspend fun update(item: ActionItemEntity)
    @Query("SELECT * FROM action_items WHERE status = 'PENDING_CONFIRMATION' ORDER BY (due_at IS NULL), due_at, created_at DESC")
    fun observePendingConfirmation(): Flow<List<ActionItemEntity>>
    @Query("SELECT * FROM action_items WHERE status IN ('CONFIRMED','SENT_TO_CALENDAR') ORDER BY (due_at IS NULL), due_at")
    fun observeOpenLoops(): Flow<List<ActionItemEntity>>
    @Query("SELECT * FROM action_items WHERE person_id = :personId AND status IN ('PENDING_CONFIRMATION','CONFIRMED','SENT_TO_CALENDAR') ORDER BY (due_at IS NULL), due_at")
    suspend fun openForPerson(personId: Long): List<ActionItemEntity>
    @Query("SELECT * FROM action_items WHERE status IN ('CONFIRMED','SENT_TO_CALENDAR','PENDING_CONFIRMATION') AND due_at IS NOT NULL AND due_at < :until ORDER BY due_at")
    suspend fun dueBefore(until: Long): List<ActionItemEntity>
    @Query("SELECT * FROM action_items WHERE id = :id") suspend fun byId(id: Long): ActionItemEntity?
    @Query("SELECT * FROM action_items WHERE status IN ('PENDING_CONFIRMATION','CONFIRMED','SENT_TO_CALENDAR') ORDER BY created_at")
    suspend fun openList(): List<ActionItemEntity>
    @Query("SELECT * FROM action_items WHERE created_at >= :since AND status NOT IN ('DISMISSED','AUTO_ARCHIVED') ORDER BY created_at")
    suspend fun createdSince(since: Long): List<ActionItemEntity>
    @Query("SELECT * FROM action_items WHERE episode_id = :episodeId") suspend fun forEpisode(episodeId: Long): List<ActionItemEntity>
    @Query("UPDATE action_items SET calendar_event_id = :eventId, status = :status WHERE id = :id")
    suspend fun setCalendarEvent(id: Long, eventId: Long, status: String)
    @Query("UPDATE action_items SET status = :status WHERE id = :id") suspend fun setStatus(id: Long, status: String)
    @Query("UPDATE action_items SET due_at = :dueAt WHERE id = :id") suspend fun setDue(id: Long, dueAt: Long)
    @Query("UPDATE action_items SET recurrence = :rec, due_at = :dueAt WHERE id = :id") suspend fun setRecurrence(id: Long, rec: String?, dueAt: Long)
    @Query("SELECT * FROM action_items WHERE recurrence IS NOT NULL AND status IN ('CONFIRMED','SENT_TO_CALENDAR') ORDER BY due_at")
    suspend fun routines(): List<ActionItemEntity>
    @Query("SELECT * FROM action_items WHERE status IN ('CONFIRMED','SENT_TO_CALENDAR','DONE','PENDING_CONFIRMATION') ORDER BY created_at DESC LIMIT :limit")
    suspend fun recentAll(limit: Int): List<ActionItemEntity>
    @Query("""UPDATE action_items SET status = 'AUTO_ARCHIVED'
              WHERE status = 'PENDING_CONFIRMATION' AND confidence = 'BAJA' AND created_at < :before""")
    suspend fun autoArchiveLowConfidence(before: Long): Int
    @Query("SELECT COUNT(*) FROM action_items WHERE status = 'PENDING_CONFIRMATION'") suspend fun pendingCount(): Int
    @Query("DELETE FROM action_items WHERE person_id = :personId") suspend fun deleteForPerson(personId: Long)
}

@Dao
interface MemoryChunkDao {
    @Insert suspend fun insertAll(items: List<MemoryChunkEntity>)
    @Query("""SELECT c.* FROM memory_chunks c JOIN memory_chunks_fts f ON c.id = f.rowid
              WHERE memory_chunks_fts MATCH :ftsQuery LIMIT :limit""")
    suspend fun search(ftsQuery: String, limit: Int = 50): List<MemoryChunkEntity>
    @Query("SELECT * FROM memory_chunks WHERE person_id = :personId ORDER BY created_at DESC LIMIT :limit")
    suspend fun byPerson(personId: Long, limit: Int = 50): List<MemoryChunkEntity>
    @Query("DELETE FROM memory_chunks WHERE person_id = :personId") suspend fun deleteForPerson(personId: Long)
    @Query("DELETE FROM memory_chunks WHERE episode_id = :episodeId") suspend fun deleteForEpisode(episodeId: Long)
}

@Dao
interface ParticipantDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertAll(items: List<EpisodeParticipantEntity>)
    @Query("SELECT episode_id FROM episode_participants WHERE person_id = :personId") suspend fun episodeIdsForPerson(personId: Long): List<Long>
    @Query("SELECT person_id FROM episode_participants WHERE episode_id = :episodeId") suspend fun personIdsForEpisode(episodeId: Long): List<Long>
}

@Dao
interface FactDao {
    @Insert suspend fun insert(f: MemoryFactEntity): Long
    @Query("UPDATE memory_facts SET superseded = 1 WHERE person_id = :personId AND kind = :kind AND fact_key = :key AND superseded = 0")
    suspend fun supersede(personId: Long, kind: String, key: String)
    @Query("SELECT * FROM memory_facts WHERE person_id = :personId AND superseded = 0 ORDER BY created_at DESC")
    suspend fun activeForPerson(personId: Long): List<MemoryFactEntity>
    @Query("SELECT * FROM memory_facts WHERE kind = :kind AND superseded = 0 ORDER BY created_at DESC")
    suspend fun activeByKind(kind: String): List<MemoryFactEntity>
    @Query("DELETE FROM memory_facts WHERE person_id = :personId") suspend fun deleteForPerson(personId: Long)
}

@Dao
interface ContextReminderDao {
    @Insert suspend fun insert(r: ContextReminderEntity): Long
    @Query("SELECT * FROM context_reminders WHERE id = :id") suspend fun byId(id: Long): ContextReminderEntity?
    /** Abiertos, o disparados hace más de :staleBefore sin marcar como hechos (vuelven a armarse). */
    @Query("SELECT * FROM context_reminders WHERE status = 'OPEN' OR (status = 'FIRED' AND fired_at < :staleBefore) ORDER BY created_at")
    suspend fun armed(staleBefore: Long): List<ContextReminderEntity>
    @Query("SELECT * FROM context_reminders WHERE status != 'DONE' ORDER BY created_at DESC") fun observeActive(): Flow<List<ContextReminderEntity>>
    @Query("SELECT * FROM context_reminders WHERE status != 'DONE' AND person_id = :personId") suspend fun activeForPerson(personId: Long): List<ContextReminderEntity>
    @Query("UPDATE context_reminders SET status = :status, fired_at = :firedAt WHERE id IN (:ids)") suspend fun setStatus(ids: List<Long>, status: String, firedAt: Long?)
}

@Dao
interface FollowUpDao {
    @Insert suspend fun insert(f: FollowUpEntity): Long
    /** Pendientes cuyo evento ya pasó (o sin fecha y con al menos 1 día de antigüedad). */
    @Query("""SELECT * FROM follow_ups WHERE status = 'PENDING' AND person_id = :personId
              AND ((event_at IS NOT NULL AND event_at <= :now) OR (event_at IS NULL AND created_at <= :now - 86400000))""")
    suspend fun dueForPerson(personId: Long, now: Long): List<FollowUpEntity>
    @Query("""SELECT * FROM follow_ups WHERE status = 'PENDING'
              AND ((event_at IS NOT NULL AND event_at <= :now) OR (event_at IS NULL AND created_at <= :now - 86400000))""")
    suspend fun due(now: Long): List<FollowUpEntity>
    @Query("SELECT * FROM follow_ups WHERE status = 'PENDING' ORDER BY (event_at IS NULL), event_at") fun observePending(): Flow<List<FollowUpEntity>>
    @Query("SELECT * FROM follow_ups WHERE status = 'PENDING'") suspend fun observePendingOnce(): List<FollowUpEntity>
    @Query("UPDATE follow_ups SET status = :status WHERE id IN (:ids)") suspend fun setStatus(ids: List<Long>, status: String)
    @Query("UPDATE follow_ups SET status = 'DISMISSED' WHERE status = 'PENDING' AND created_at < :before") suspend fun expire(before: Long): Int
    @Query("SELECT COUNT(*) FROM follow_ups WHERE status = 'PENDING' AND person_id = :personId AND noun = :noun AND created_at > :since")
    suspend fun countRecent(personId: Long, noun: String, since: Long): Int
}

@Dao
interface VaultDao {
    @Insert suspend fun insert(item: FamilyVaultItemEntity): Long
    @Query("SELECT * FROM family_vault_items ORDER BY recorded_at DESC") fun observeAll(): Flow<List<FamilyVaultItemEntity>>
    @Query("SELECT * FROM family_vault_items ORDER BY recorded_at") suspend fun all(): List<FamilyVaultItemEntity>
    @Query("SELECT * FROM family_vault_items WHERE person_id = :personId") suspend fun forPerson(personId: Long): List<FamilyVaultItemEntity>
    @Query("UPDATE family_vault_items SET backup_status = :status WHERE id IN (:ids)") suspend fun setBackupStatus(ids: List<Long>, status: String)
    @Query("DELETE FROM family_vault_items WHERE id = :id") suspend fun delete(id: Long)
}

@Database(
    entities = [
        PersonEntity::class, EpisodeEntity::class, ActionItemEntity::class, MemoryChunkEntity::class,
        MemoryChunkFts::class, FamilyVaultItemEntity::class, EpisodeParticipantEntity::class, MemoryFactEntity::class,
        ContextReminderEntity::class, FollowUpEntity::class,
    ],
    version = 3,
    exportSchema = false,
)
abstract class MemoriaDatabase : RoomDatabase() {
    abstract fun persons(): PersonDao
    abstract fun episodes(): EpisodeDao
    abstract fun actionItems(): ActionItemDao
    abstract fun chunks(): MemoryChunkDao
    abstract fun participants(): ParticipantDao
    abstract fun facts(): FactDao
    abstract fun vault(): VaultDao
    abstract fun contextReminders(): ContextReminderDao
    abstract fun followUps(): FollowUpDao

    companion object {
        /** v1 -> v2: sólo agrega tablas nuevas; no toca nada de lo ya guardado. */
        private val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `context_reminders` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `kind` TEXT NOT NULL, `person_id` INTEGER, `person_name` TEXT, `task` TEXT NOT NULL, `created_at` INTEGER NOT NULL, `status` TEXT NOT NULL, `fired_at` INTEGER)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `follow_ups` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `person_id` INTEGER NOT NULL, `episode_id` INTEGER, `noun` TEXT NOT NULL, `question` TEXT NOT NULL, `event_at` INTEGER, `evidence` TEXT NOT NULL, `status` TEXT NOT NULL, `created_at` INTEGER NOT NULL)")
            }
        }

        /** v2 -> v3: rutinas ("todos los días a las 9"). Una columna nueva, vacía en lo existente. */
        private val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `action_items` ADD COLUMN `recurrence` TEXT")
            }
        }

        fun build(ctx: Context): MemoriaDatabase =
            Room.databaseBuilder(ctx, MemoriaDatabase::class.java, "memoriaos.db")
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .build()
    }
}
