package net.prototux.aare.notify

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Log
import java.io.File

/**
 * AARE Spirit (tuiles B) : écouter un message vocal WhatsApp dans la voiture.
 *
 * WhatsApp n'expose pas l'audio dans sa notification ; il enregistre chaque message vocal reçu
 * (téléchargé automatiquement) en .opus dans Android/media/com.whatsapp/…/WhatsApp Voice Notes/<semaine>/.
 * On lit le plus récent arrivé après l'heure du message, en usage média (il part dans la voiture comme
 * la musique, qui baisse le temps de la lecture). Il faut « Accès à tous les fichiers » pour AARE Spirit.
 */
object VoiceNotePlayer {
    private const val TAG = "SpiritVoiceNote"
    private val VOICE = Regex("🎤|message vocal|mensaje de voz|voice message|messaggio vocale|sprachnachricht", RegexOption.IGNORE_CASE)
    private var player: MediaPlayer? = null
    private var focus: AudioFocusRequest? = null

    fun isWhatsApp(pkg: String) = pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b"

    fun isVoiceNote(pkg: String, text: String) = isWhatsApp(pkg) && VOICE.containsMatchIn(text)

    fun canRead(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    /** Ouvre le réglage « Accès à tous les fichiers » d'AARE Spirit sur le téléphone. */
    fun askAccess(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            context.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + context.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Log.w(TAG, "réglage non ouvert", it) }
    }

    private fun folders(pkg: String): List<File> {
        val root = Environment.getExternalStorageDirectory()
        return if (pkg == "com.whatsapp.w4b") listOf(
            File(root, "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Voice Notes"),
            File(root, "WhatsApp Business/Media/WhatsApp Business Voice Notes"),
        ) else listOf(
            File(root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes"),
            File(root, "WhatsApp/Media/WhatsApp Voice Notes"),
        )
    }

    /** Rapprochement par heure de réception, uniquement si un seul fichier correspond. */
    fun find(pkg: String, timeMs: Long): File? {
        val files = folders(pkg).filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().maxDepth(2).filter { it.isFile && (it.name.endsWith(".opus") || it.name.endsWith(".m4a")) }.toList() }
        val candidates = files.distinctBy { it.absolutePath }.filter { it.lastModified() in (timeMs - 120_000)..(timeMs + 120_000) }
        Log.i(TAG, "${candidates.size} fichier(s) à proximité du message")
        return candidates.singleOrNull()
    }

    /** Joue [file] ; [onDone] est appelé à la fin ou en cas d'échec (false). */
    fun play(context: Context, file: File, onDone: (Boolean) -> Unit = {}) {
        stop(context)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_ALL)
            .build()
        val audio = context.getSystemService(AudioManager::class.java)
        val media = MediaPlayer()
        player = media
        fun finish(ok: Boolean) {
            if (player !== media) return
            stop(context)
            onDone(ok)
        }
        runCatching {
            media.setAudioAttributes(attrs)
            media.setDataSource(file.absolutePath)
            media.setOnCompletionListener {
                Log.i(TAG, "Lecture terminée")
                finish(true)
            }
            media.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "Erreur MediaPlayer $what/$extra")
                finish(false)
                true
            }
            media.setOnPreparedListener {
                if (player !== media) return@setOnPreparedListener
                runCatching {
                    val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                        .setAudioAttributes(attrs).build()
                    focus = request
                    val result = audio?.requestAudioFocus(request)
                    Log.i(TAG, "Focus média : $result")
                    media.start()
                    Log.i(TAG, "Lecture démarrée, durée=${media.duration} ms")
                }.onFailure {
                    Log.w(TAG, "Démarrage impossible", it)
                    finish(false)
                }
            }
            media.prepareAsync()
        }.onFailure {
            Log.w(TAG, "Préparation impossible", it)
            finish(false)
        }
    }

    fun stop(context: Context) {
        player?.runCatching { stop() }
        player?.release()
        player = null
        focus?.let { context.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(it) }
        focus = null
    }
}
