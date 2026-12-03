package net.prototux.aare.audio

import android.os.Process
import android.os.SystemClock
import android.util.Log
import aap_protobuf.service.media.shared.message.MediaCodecTypeOuterClass.MediaCodecType
import aap_protobuf.service.media.sink.message.AudioStreamTypeOuterClass.AudioStreamType
import net.prototux.aare.DiagLog
import net.prototux.aare.aap.channels.AudioChannel
import kotlin.math.abs

/**
 * Streams phone audio from a [PcmSource] to one of the car's audio channels (media or
 * navigation guidance).
 *
 * The car's stream is opened when sound starts and closed after a few seconds of silence, so the
 * head unit can go back to its own sources, like the official app does. [Focus] asks the car for
 * the right audio focus around it: full focus for media, a transient ducking one for guidance.
 * The stream starts once the car grants focus; the sound captured meanwhile (up to [MAX_QUEUED_MS]
 * of it) is kept and sent first, so a navigation prompt doesn't lose its first words.
 */
class CarAudioOut(
    private val source: PcmSource,
    private val channel: AudioChannel,
    private val focus: Focus,
    private val onFailed: () -> Unit = {},
) {
    interface Focus {
        /** About to play (true) or done (false). */
        fun request(playing: Boolean)
        /** Whether the car currently lets us play. */
        val granted: Boolean
    }

    @Volatile private var running = false
    @Volatile private var captureReady = false
    val isCapturing: Boolean get() = running && captureReady
    private var thread: Thread? = null
    /** Length of one message's audio, in ms (Android Auto's chunk size, see [chunkBytes]). */
    private val chunkMs: Double = channel.config?.let { 1000.0 * chunkBytes(it.samplingRate, it.numberOfChannels) / (2 * it.numberOfChannels) / it.samplingRate } ?: 20.0
    /** How many chunks hold [ms] of audio (at least one). */
    private fun chunksFor(ms: Int) = maxOf(1, Math.ceil(ms / chunkMs).toInt())
    private val queueLimit = chunksFor(MAX_QUEUED_MS)
    private val primeChunks = chunksFor(PRIME_MS)
    private val underflowBacklog = chunksFor(UNDERFLOW_BACKLOG_MS)
    private val baseBacklog = if (channel.streamType == AudioStreamType.AUDIO_STREAM_GUIDANCE) queueLimit else chunksFor(LIVE_BACKLOG_MS)
    /** Until when (elapsedRealtime) to keep the larger backlog after the car reported an underflow. */
    @Volatile private var underflowUntil = 0L
    /** Whether we're actually feeding the car sound right now (read from [onUnderflow], written by the capture thread). */
    @Volatile private var playing = false
    /** When playback last stopped (elapsedRealtime): some head units underflow right after, not mid-stream. */
    @Volatile private var stoppedAtMs = 0L
    /**
     * Chunks kept when the car falls behind. Normally small to stay near real time; for a while
     * after an underflow, bigger, so a slow patch of acks doesn't turn into more gaps.
     */
    private val maxBacklog: Int
        get() = if (SystemClock.elapsedRealtime() < underflowUntil) maxOf(baseBacklog, underflowBacklog) else baseBacklog

    /** The car ran out of sound on this stream: trim less for [UNDERFLOW_HOLD_MS]. */
    fun onUnderflow() {
        val now = SystemClock.elapsedRealtime()
        // Some head units report one at every stream end rather than an actual gap: ignore it
        // while we're not playing, or just after we stopped, so it doesn't lag the next stream.
        if (!playing || now - stoppedAtMs < IGNORE_UNDERFLOW_AFTER_STOP_MS) return
        // Some head units report one at every stream end: log only the first of a burst.
        val quiet = now < underflowUntil
        underflowUntil = now + UNDERFLOW_HOLD_MS
        if (!quiet) DiagLog.add("car audio ($label): the car ran out of sound ${(now - startedAtMs) / 1000.0} s into the stream")
        if (!quiet) Log.i(TAG,"car audio underflow on ${channel.streamType} (${channel.underflows} so far), keeping up to $underflowBacklog chunks")
    }

    fun start() {
        val cfg = channel.config ?: return
        running = true
        thread = Thread({ loop(cfg.samplingRate, cfg.numberOfChannels) }, "aare-audio-${channel.streamType.name.lowercase()}").apply { start() }
    }

    private fun loop(rate: Int, channels: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        if (!source.start()) {
            // Not a failure to act on if stop() came meanwhile (a slow start outlasts its join).
            val wanted = running
            running = false
            source.release()
            if (wanted) onFailed()
            return
        }
        // Android Auto's chunk size (see [chunkBytes]): head units may be tuned to exactly that.
        val chunk = chunkBytes(rate, channels)
        val buf = ByteArray(10 + chunk)
        // AARE Spirit: a car that takes only AAC (ADTS) on this stream gets it encoded here.
        val aac: AacEncoder? = if (channel.codecType != MediaCodecType.MEDIA_CODEC_AUDIO_AAC_LC_ADTS) null else try {
            AacEncoder(rate, channels).also { DiagLog.add("car audio ($label): AAC-LC encoder, $rate Hz, $channels ch") }
        } catch (e: Exception) {
            Log.w(TAG, "no AAC encoder", e)
            DiagLog.add("car audio ($label): no AAC encoder on this phone (${e.message})")
            running = false
            source.release()
            return
        }
        /** One captured chunk to the car: as is (PCM), or through the AAC encoder (one message per ADTS frame). */
        fun send(b: ByteArray, t: Long) {
            if (aac == null) channel.sendPcm(b, 10, chunk, t).also { ok -> trace.firstSend("PCM chunk $chunk bytes", ok) }
            else aac.encode(b, 10, chunk, t) { f, o, l, ts -> channel.sendPcm(f, o, l, ts).also { ok -> trace.firstSend("AAC frame $l bytes (ADTS ${hex(f, o, 7)})", ok) } }
            trace.checkAck()
        }
        captureReady = true
        trace.begin(rate, channels, aac != null)
        var lastSound = 0L
        playing = false
        var frames = 0L
        // Timestamps on the video's clock (the encoder stamps System.nanoTime), as Android Auto does,
        // rather than starting at 0 µs.
        val clockStartUs = System.nanoTime() / 1_000
        // Chunks (with their timestamp) waiting for focus or for room in the car's ack window.
        val queued = ArrayDeque<Pair<ByteArray, Long>>()
        // The source ended by itself (its service or the audio server died), not by stop(): the
        // next capture method takes over, rather than the car going silent for the rest of the drive.
        var died = false
        // Build up a lead before feeding the car (again): see PRIME_MS.
        var priming = true
        fun queue(ts: Long) {
            queued.addLast(buf.copyOf() to ts)
            while (queued.size > queueLimit) queued.removeFirst()
        }
        try {
            while (running) {
                var got = 0
                while (got < chunk && running) {
                    val n = source.read(buf, 10 + got, chunk - got)
                    if (n < 0) { died = running; running = false; break }
                    if (n == 0) { Thread.sleep(2); continue } // no data yet: yield, don't busy-spin
                    got += n
                }
                if (got < chunk) continue
                noteAckMode()
                val now = SystemClock.elapsedRealtime()
                if (channel.streamType == AudioStreamType.AUDIO_STREAM_GUIDANCE) {
                    for (i in 10 until 10 + chunk step 2) {
                        val sample = (buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xff)
                        val amplified = (sample * 3 / 2).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        buf[i] = amplified.toByte()
                        buf[i + 1] = (amplified shr 8).toByte()
                    }
                }
                trace.chunk(buf, 10, chunk, now)
                if (!isSilent(buf, 10, chunk)) lastSound = now
                val ts = clockStartUs + frames * 1_000_000L / rate
                frames += chunk / (2 * channels)
                if (!playing && lastSound == now) {
                    trace.note("sound in the capture: asking the car for focus")
                    focus.request(true)
                    playing = true
                } else if (playing && now - lastSound > SILENCE_MS) {
                    noteDropped()
                    noteStream(now)
                    channel.stopPlayback()
                    aac?.flush()
                    focus.request(false)
                    playing = false
                    stoppedAtMs = now
                    queued.clear()
                }
                if (!playing) continue
                if (!channel.started) {
                    // Keep the sound until the car grants focus, then open the stream.
                    if (!focus.granted) { trace.waitingFocus(now); queue(ts); continue }
                    trace.note("focus granted, opening the car stream")
                    channel.startPlayback()
                    if (!channel.started) { trace.notStarted(now); queue(ts); continue }
                    trace.note("car stream started (window ${channel.maxUnacked}, ack-less ${channel.ackless})")
                    startedAtMs = now; maxQueued = queued.size; focusDropped = 0; underflowsAtStart = channel.underflows
                    // Prompts keep their whole start; media keeps only a little, or it would lag
                    // behind real time (video lip sync) for the whole stream. Use the base backlog,
                    // not a raised one left over from the last stream's underflow.
                    while (queued.size > baseBacklog) queued.removeFirst()
                    priming = true
                } else if (!focus.granted) {
                    // Focus lost mid-stream (the Ford answers a nav prompt's request with LOSS):
                    // close the stream rather than leave it open and empty. The Ford keeps mixing
                    // a starved media stream under the prompt, and the prompt crackles. When focus
                    // returns, the branch above opens a new stream with a fresh lead.
                    focusDropped += 1 + queued.size
                    noteStream(now)
                    channel.stopPlayback()
                    aac?.flush()
                    stoppedAtMs = now
                    queued.clear()
                    continue
                }
                if (priming) {
                    queue(ts)
                    if (queued.size < primeChunks) continue
                    priming = false
                    if (queued.size > maxQueued) maxQueued = queued.size
                    while (queued.isNotEmpty() && channel.hasRoom) queued.removeFirst().let { (b, t) -> send(b, t) }
                    continue
                }
                if (queued.isEmpty() && channel.hasRoom) {
                    // A copy: the writer thread sends the array later, and buf is refilled meanwhile.
                    send(buf.copyOf(), ts)
                    continue
                }
                // Catching up: send the backlog in order, as fast as the car's ack window allows.
                queue(ts)
                if (queued.size > maxQueued) maxQueued = queued.size
                while (queued.isNotEmpty() && channel.hasRoom) queued.removeFirst().let { (b, t) -> send(b, t) }
                // The car stays behind (or never acks): stay close to real time. The oldest goes
                // through sendPcm so dropped chunks still count towards ack-less detection.
                while (queued.size > maxBacklog) queued.removeFirst().let { (b, t) -> send(b, t) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "audio capture stopped", e)
        } finally {
            if (playing) { runCatching { noteStream(SystemClock.elapsedRealtime()); channel.stopPlayback() }; focus.request(false); stoppedAtMs = SystemClock.elapsedRealtime() }
            playing = false
            queued.clear()
            aac?.release()
            source.release()
            if (died) onFailed()
        }
    }

    /**
     * AARE Spirit: one-time milestones of this output in the connection log, to see where the sound
     * stops: capture data, sound vs silence, focus asked and granted, stream started, first frame
     * sent, first ack. Each line once per output (plus a reminder every 10 s while stuck).
     */
    private val trace = Trace()

    private inner class Trace {
        private var chunks = 0L
        private var peakMax = 0
        private var firstData = false
        private var firstSound = false
        private var sent = false
        private var acked = false
        private var lastStuckLog = 0L
        private var startMs = 0L

        fun begin(rate: Int, channels: Int, aac: Boolean) {
            startMs = SystemClock.elapsedRealtime()
            note("capture started, $rate Hz, $channels ch, " + if (aac) "AAC to the car" else "PCM to the car")
        }

        fun note(what: String) = DiagLog.add("car audio ($label) trace: $what")

        fun chunk(b: ByteArray, off: Int, len: Int, now: Long) {
            chunks++
            val p = peak(b, off, len)
            if (p > peakMax) peakMax = p
            if (!firstData) { firstData = true; note("first capture data after ${now - startMs} ms (peak $p)") }
            if (!firstSound && !isSilent(b, off, len)) { firstSound = true; note("first non-silent chunk after ${now - startMs} ms, chunk #$chunks (peak $p)") }
            if (!firstSound && now - lastStuckLog >= 10_000 && now - startMs >= 5_000) {
                lastStuckLog = now
                note("still only silence: $chunks chunks, loudest peak $peakMax (the capture gets nothing?)")
            }
        }

        fun waitingFocus(now: Long) {
            if (now - lastStuckLog < 10_000) return
            lastStuckLog = now
            note("waiting for the car's focus (asked, no grant yet)")
        }

        fun notStarted(now: Long) {
            if (now - lastStuckLog < 10_000) return
            lastStuckLog = now
            note("focus granted but the stream did not start (channel ready ${channel.ready})")
        }

        fun firstSend(what: String, ok: Boolean) {
            if (sent) return
            sent = true
            note("first $what " + if (ok) "sent" else "DROPPED (car window full or stream closed)")
        }

        fun checkAck() {
            if (acked || !sent) return
            if (channel.streamAcks > 0) { acked = true; note("first ack from the car (${channel.streamAcks} acks, ${channel.streamSent} sent)") }
            else if (channel.ackless) { acked = true; note("no ack from the car, sending unpaced (${channel.streamSent} sent)") }
        }

        private fun peak(b: ByteArray, off: Int, len: Int): Int {
            var m = 0
            var i = off
            val end = off + len - 1
            while (i < end) {
                val s = abs(((b[i].toInt() and 0xff) or (b[i + 1].toInt() shl 8)).toShort().toInt())
                if (s > m) m = s
                i += 8
            }
            return m
        }
    }

    private fun hex(b: ByteArray, off: Int, n: Int) = (off until off + n).joinToString(" ") { "%02X".format(b[it]) }

    @Volatile private var startedAtMs = 0L
    private var maxQueued = 0
    private var focusDropped = 0
    private var underflowsAtStart = 0

    /** One connection-log line per stream: how the car kept up with it. */
    private fun noteStream(now: Long) {
        if (!channel.started) return
        DiagLog.add("car audio ($label): stream ${(now - startedAtMs) / 1000.0} s, sent ${channel.streamSent}, " +
            "${channel.streamAcks} acks, window ${channel.maxUnacked}, longest ack wait ${channel.maxAckGapMs} ms, " +
            "backlog max $maxQueued, car underflows ${channel.underflows - underflowsAtStart}" +
            if (focusDropped > 0) ", $focusDropped chunks muted (no focus)" else "")
    }

    private var lastAckless = false
    private var droppedLogged = 0L
    private val label get() = channel.streamType.name.removePrefix("AUDIO_STREAM_").lowercase()

    /** Connection-log line when the stream stops or resumes waiting for the car's acks. */
    private fun noteAckMode() {
        val now = channel.ackless
        if (now == lastAckless) return
        lastAckless = now
        DiagLog.add("car audio ($label): " + if (now) "no acks from the car, sending unpaced" else "acks back, paced by the car again")
    }

    /** Connection-log line with the chunks dropped (car's window full) during the stream that just ended. */
    private fun noteDropped() {
        val d = channel.droppedChunks - droppedLogged
        droppedLogged = channel.droppedChunks
        if (d > 0) DiagLog.add("car audio ($label): $d chunks dropped (car's window full)")
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
    }

    companion object {
        private const val TAG = "AareAudioOut"
        private const val SILENCE_MS = 3_000L
        /** Sound kept while waiting for the car's focus grant. */
        private const val MAX_QUEUED_MS = 1_000
        /** Backlog kept once media plays. */
        private const val LIVE_BACKLOG_MS = 240
        /**
         * Sound sent ahead in one burst whenever we start (or resume) feeding the car.
         * The capture delivers unevenly (gaps of 50-130 ms where 20 ms was due), and a head unit
         * that doesn't pace us (the Ford's window is 4096) plays what it gets at once: with nothing
         * ahead, every late chunk is a gap, heard as crackle. Before, the only lead was whatever
         * piled up waiting for focus: ~240 ms for music at its start, next to nothing for prompts
         * (the Ford answers at once) or for music after one.
         */
        private const val PRIME_MS = 200
        /** Backlog after an underflow: more latency, fewer gaps. Bounded by [MAX_QUEUED_MS]. */
        private const val UNDERFLOW_BACKLOG_MS = 500
        private const val UNDERFLOW_HOLD_MS = 30_000L
        /** A head unit's end-of-stream underflow lands within this long of us stopping: not a real gap. */
        private const val IGNORE_UNDERFLOW_AFTER_STOP_MS = 1_000L

        /**
         * Bytes per audio message, as Android Auto sends them: 2048 samples at 44.1 or 48 kHz, 1024
         * otherwise (gearhead's CarAudioConfiguration sizing, via #163). AARE sent 20 ms chunks
         * (3840 bytes at 48 kHz stereo, 640 for 16 kHz prompts).
         */
        fun chunkBytes(rate: Int, channels: Int): Int = (if (rate == 44_100 || rate == 48_000) 2048 else 1024) * channels * 2

        /** Digital silence or noise floor (captures deliver zeros when nothing plays). */
        fun isSilent(b: ByteArray, off: Int, len: Int): Boolean {
            var i = off
            val end = off + len - 1
            while (i < end) {
                val s = (b[i].toInt() and 0xff) or (b[i + 1].toInt() shl 8)
                if (abs(s.toShort().toInt()) > 8) return false
                i += 8 // sampling every 4th sample is plenty to detect sound
            }
            return true
        }
    }
}
