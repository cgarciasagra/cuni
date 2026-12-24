package com.memoriaos.data

import android.content.Context
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Bóveda de Voces y Anécdotas (legado). Reglas:
 *  - 100% opt-in: sólo graba con el botón de esta pantalla; nunca toma audio de la captura ambiental.
 *  - Antes de grabar se suspende el servicio ambiental (ACTION_SUSPEND) para que el mic sea exclusivo.
 *  - AAC 96 kbps mono (~0.7 MB/min), SHA-256 al cerrar, verificable en cualquier momento.
 *  - Respaldo $0: archivo .mosv cifrado (AES-256-GCM por bloques de 1 MiB, clave PBKDF2 210k) a donde
 *    el usuario elija con el selector del sistema: Drive gratuito, SD, USB-OTG, PC.
 */
class FamilyVaultRepository(private val ctx: Context, private val db: MemoriaDatabase) {
    private val vaultDir: File get() = File(ctx.filesDir, "vault").apply { mkdirs() }

    class Recording internal constructor(val file: File, internal val recorder: MediaRecorder, val startedAt: Long)

    @Suppress("DEPRECATION")
    fun startRecording(): Recording {
        val file = File(vaultDir, "vault_${UUID.randomUUID()}.m4a")
        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else MediaRecorder()
        rec.setAudioSource(MediaRecorder.AudioSource.MIC)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        rec.setAudioChannels(1)
        rec.setAudioSamplingRate(44_100)
        rec.setAudioEncodingBitRate(96_000)
        rec.setOutputFile(file.absolutePath)
        rec.prepare()
        rec.start()
        return Recording(file, rec, System.currentTimeMillis())
    }

    suspend fun finishRecording(r: Recording, personId: Long, title: String, prompt: String, tags: List<String>): Long =
        withContext(Dispatchers.IO) {
            runCatching { r.recorder.stop() }.onFailure { r.recorder.release(); r.file.delete(); throw IllegalStateException("Grabación demasiado corta") }
            r.recorder.release()
            db.vault().insert(FamilyVaultItemEntity(
                personId = personId, title = title.ifBlank { prompt.take(60) }, promptQuestion = prompt,
                audioPath = r.file.absolutePath, sha256 = sha256(r.file), recordedAt = r.startedAt,
                tagsJson = JSONArray(tags).toString(),
            ))
        }

    fun cancelRecording(r: Recording) {
        runCatching { r.recorder.stop() }
        r.recorder.release()
        r.file.delete()
    }

    /** Devuelve ids cuyo archivo falta o no coincide con su SHA-256. */
    suspend fun verifyLocal(): List<Long> = withContext(Dispatchers.IO) {
        db.vault().all().filter { val f = File(it.audioPath); !f.exists() || sha256(f) != it.sha256 }.map { it.id }
    }

    suspend fun exportEncrypted(dest: Uri, passphrase: CharArray): Int = withContext(Dispatchers.IO) {
        val items = db.vault().all()
        val persons = db.persons().all().associateBy { it.id }
        val salt = ByteArray(16).also(rng::nextBytes)
        val noncePrefix = ByteArray(8).also(rng::nextBytes)
        val key = deriveKey(passphrase, salt)
        val out = ctx.contentResolver.openOutputStream(dest, "w") ?: error("No se pudo abrir el destino")
        BufferedOutputStream(out).use { raw ->
            raw.write(MAGIC); raw.write(salt); raw.write(noncePrefix)
            ZipOutputStream(GcmChunkOutputStream(raw, key, noncePrefix)).use { zip ->
                zip.setLevel(Deflater.NO_COMPRESSION) // AAC ya está comprimido
                val manifest = JSONArray()
                for (it in items) {
                    val f = File(it.audioPath)
                    if (!f.exists()) continue
                    manifest.put(JSONObject()
                        .put("id", it.id).put("person", persons[it.personId]?.displayName ?: "?")
                        .put("title", it.title).put("prompt", it.promptQuestion)
                        .put("recorded_at", it.recordedAt).put("sha256", it.sha256)
                        .put("file", "audio/${f.name}").put("tags", JSONArray(it.tagsJson)))
                    zip.putNextEntry(ZipEntry("audio/${f.name}"))
                    FileInputStream(f).use { inp -> inp.copyTo(zip, 64 * 1024) }
                    zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(JSONObject().put("format", "memoriaos-vault-1").put("items", manifest).toString(2).toByteArray())
                zip.closeEntry()
            }
        }
        db.vault().setBackupStatus(items.map { it.id }, BackupStatus.EXPORTED.name)
        items.size
    }

    /**
     * Abre el backup, autentica cada bloque GCM, detecta truncamiento y recalcula SHA-256 de cada audio
     * contra el manifiesto. Si todo coincide, marca los ítems como VERIFIED.
     */
    suspend fun verifyBackup(src: Uri, passphrase: CharArray): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val inp = ctx.contentResolver.openInputStream(src) ?: error("No se pudo abrir el backup")
            BufferedInputStream(inp).use { raw ->
                val header = ByteArray(MAGIC.size + 16 + 8)
                DataInputStream(raw).readFully(header)
                require(header.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) { "No es un backup de Cuni" }
                val salt = header.copyOfRange(MAGIC.size, MAGIC.size + 16)
                val prefix = header.copyOfRange(MAGIC.size + 16, header.size)
                val key = deriveKey(passphrase, salt)
                val hashes = HashMap<String, String>()
                var manifest: JSONObject? = null
                ZipInputStream(GcmChunkInputStream(raw, key, prefix)).use { zip ->
                    var e = zip.nextEntry
                    while (e != null) {
                        if (e.name == "manifest.json") manifest = JSONObject(zip.readBytes().decodeToString())
                        else {
                            val md = MessageDigest.getInstance("SHA-256")
                            val buf = ByteArray(64 * 1024)
                            while (true) { val n = zip.read(buf); if (n < 0) break; md.update(buf, 0, n) }
                            hashes[e.name] = md.digest().toHex()
                        }
                        e = zip.nextEntry
                    }
                }
                val items = manifest?.getJSONArray("items") ?: error("Backup sin manifiesto")
                val okIds = mutableListOf<Long>()
                for (i in 0 until items.length()) {
                    val it = items.getJSONObject(i)
                    require(hashes[it.getString("file")] == it.getString("sha256")) { "Checksum no coincide: ${it.getString("title")}" }
                    okIds += it.getLong("id")
                }
                db.vault().setBackupStatus(okIds, BackupStatus.VERIFIED.name)
                okIds.size
            }
        }
    }

    companion object {
        private val MAGIC = "MOSV1".toByteArray()
        private const val CHUNK = 1 shl 20
        private val rng = SecureRandom()

        val GUIDED_QUESTIONS = listOf(
            "¿Cómo se conocieron con tu pareja?",
            "¿Qué recuerdo tenés de tu casa de la infancia?",
            "¿Cuál fue el mejor consejo que te dieron tus padres?",
            "¿Qué receta de familia nos querés dejar, paso a paso?",
            "¿Qué te gustaría que tus nietos sepan de vos?",
            "¿Cuál fue el momento más difícil que superaste y cómo lo hiciste?",
            "¿Cómo era un domingo cuando eras chico/a?",
            "¿De qué estás más orgulloso/a?",
        )

        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(f).use { inp ->
                val buf = ByteArray(64 * 1024)
                while (true) { val n = inp.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            }
            return md.digest().toHex()
        }

        private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

        private fun deriveKey(pass: CharArray, salt: ByteArray): SecretKeySpec {
            val spec = PBEKeySpec(pass, salt, 210_000, 256)
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            spec.clearPassword()
            return SecretKeySpec(bytes, "AES")
        }

        private fun nonce(prefix: ByteArray, counter: Int) = ByteArray(12).also {
            System.arraycopy(prefix, 0, it, 0, 8)
            it[8] = (counter ushr 24).toByte(); it[9] = (counter ushr 16).toByte(); it[10] = (counter ushr 8).toByte(); it[11] = counter.toByte()
        }

        private fun aad(counter: Int, last: Boolean) =
            byteArrayOf((counter ushr 24).toByte(), (counter ushr 16).toByte(), (counter ushr 8).toByte(), counter.toByte(), if (last) 1 else 0)
    }

    /** GCM por bloques: memoria acotada (1 MiB) y detección de reordenamiento/truncamiento vía AAD. */
    private class GcmChunkOutputStream(private val out: OutputStream, private val key: SecretKeySpec, private val prefix: ByteArray) : OutputStream() {
        private val buf = ByteArray(CHUNK)
        private var len = 0
        private var counter = 0
        private val data = DataOutputStream(out)

        override fun write(b: Int) { if (len == CHUNK) flushChunk(false); buf[len++] = b.toByte() }
        override fun write(b: ByteArray, off: Int, n: Int) {
            var o = off; var r = n
            while (r > 0) {
                if (len == CHUNK) flushChunk(false)
                val c = minOf(r, CHUNK - len)
                System.arraycopy(b, o, buf, len, c); len += c; o += c; r -= c
            }
        }
        private fun flushChunk(last: Boolean) {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce(prefix, counter)))
            cipher.updateAAD(aad(counter, last))
            val ct = cipher.doFinal(buf, 0, len)
            data.writeInt(ct.size); data.write(ct)
            counter++; len = 0
        }
        override fun close() { flushChunk(true); data.flush(); out.close() }
    }

    private class GcmChunkInputStream(inp: InputStream, private val key: SecretKeySpec, private val prefix: ByteArray) : InputStream() {
        private val data = DataInputStream(inp)
        private var plain = ByteArray(0)
        private var pos = 0
        private var counter = 0
        private var sawLast = false

        private fun fill(): Boolean {
            if (sawLast) return false
            val n = try { data.readInt() } catch (e: EOFException) { throw IllegalStateException("Backup truncado") }
            val ct = ByteArray(n).also { data.readFully(it) }
            // Probamos primero como bloque intermedio; si falla la autenticación, como bloque final.
            plain = try { decrypt(ct, false) } catch (e: Exception) { decrypt(ct, true).also { sawLast = true } }
            pos = 0; counter++
            return true
        }
        private fun decrypt(ct: ByteArray, last: Boolean): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce(prefix, counter)))
            c.updateAAD(aad(counter, last))
            return c.doFinal(ct)
        }
        override fun read(): Int {
            while (pos >= plain.size) if (!fill()) return -1
            return plain[pos++].toInt() and 0xFF
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (pos >= plain.size) if (!fill()) return -1
            val n = minOf(len, plain.size - pos)
            System.arraycopy(plain, pos, b, off, n); pos += n
            return n
        }
    }
}
