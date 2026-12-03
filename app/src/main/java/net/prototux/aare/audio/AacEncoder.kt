package net.prototux.aare.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log

/**
 * AARE Spirit: PCM 16-bit to AAC-LC, one ADTS frame per output (header + raw frame), for head units
 * whose audio sinks only take MEDIA_CODEC_AUDIO_AAC_LC_ADTS (the Ford SYNC 4: media and guidance).
 * Synchronous: [encode] feeds one PCM chunk and hands back whatever frames are ready, in order.
 * Frames come with [HEADROOM] free bytes before the ADTS header, as AudioChannel.sendPcm expects.
 */
class AacEncoder(private val rate: Int, private val channels: Int) {
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val info = MediaCodec.BufferInfo()
    private val freqIndex = FREQS.indexOf(rate).also { require(it >= 0) { "AAC: unsupported rate $rate" } }
    @Volatile var frames = 0L
        private set

    init {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate(rate, channels))
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
        }
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        Log.i(TAG, "AAC-LC encoder $rate Hz, $channels ch, ${bitrate(rate, channels) / 1000} kb/s (${codec.name})")
    }

    /** Encodes [length] bytes of PCM at [offset]; [emit] gets (frame, offset, length, timestampUs) for each ADTS frame ready. */
    fun encode(pcm: ByteArray, offset: Int, length: Int, timestampUs: Long, emit: (ByteArray, Int, Int, Long) -> Unit) {
        var done = 0
        val bytesPerUs = 2.0 * channels * rate / 1_000_000.0
        while (done < length) {
            val i = codec.dequeueInputBuffer(INPUT_WAIT_US)
            if (i < 0) { drain(emit); continue }
            val buf = codec.getInputBuffer(i) ?: continue
            buf.clear()
            val n = minOf(buf.remaining(), length - done)
            buf.put(pcm, offset + done, n)
            codec.queueInputBuffer(i, 0, n, timestampUs + (done / bytesPerUs).toLong(), 0)
            done += n
            drain(emit)
        }
    }

    private fun drain(emit: (ByteArray, Int, Int, Long) -> Unit) {
        while (true) {
            val o = codec.dequeueOutputBuffer(info, 0)
            if (o < 0) return // INFO_TRY_AGAIN_LATER, or a format/buffers change: nothing to send
            val out = codec.getOutputBuffer(o)
            if (out != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val len = ADTS + info.size
                val frame = ByteArray(HEADROOM + len)
                adts(frame, HEADROOM, len)
                out.position(info.offset)
                out.get(frame, HEADROOM + ADTS, info.size)
                frames++
                emit(frame, HEADROOM, len, info.presentationTimeUs)
            }
            codec.releaseOutputBuffer(o, false)
        }
    }

    /** Between streams: drops what the encoder holds, so a new stream doesn't start with old sound. */
    fun flush() { runCatching { codec.flush() } }

    fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    /** 7-byte ADTS header (MPEG-4, no CRC, AAC-LC) for a frame of [frameLen] bytes, header included. */
    private fun adts(b: ByteArray, at: Int, frameLen: Int) {
        val profile = 1 // AAC-LC (object type 2) - 1
        b[at] = 0xFF.toByte()
        b[at + 1] = 0xF1.toByte()
        b[at + 2] = ((profile shl 6) or (freqIndex shl 2) or (channels shr 2)).toByte()
        b[at + 3] = (((channels and 3) shl 6) or (frameLen shr 11)).toByte()
        b[at + 4] = ((frameLen shr 3) and 0xFF).toByte()
        b[at + 5] = (((frameLen and 7) shl 5) or 0x1F).toByte()
        b[at + 6] = 0xFC.toByte()
    }

    companion object {
        private const val TAG = "AareAac"
        const val HEADROOM = 10
        private const val ADTS = 7
        private const val INPUT_WAIT_US = 10_000L
        private val FREQS = listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

        /** Generous for a car: 160 kb/s stereo music, 64 kb/s mono 48 kHz, 32 kb/s for 16 kHz prompts. */
        fun bitrate(rate: Int, channels: Int): Int = when {
            rate <= 16_000 -> 32_000
            channels >= 2 -> 160_000
            else -> 64_000
        }
    }
}
