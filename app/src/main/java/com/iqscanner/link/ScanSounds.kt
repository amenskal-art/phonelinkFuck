package com.iqscanner.link

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import java.util.EnumMap
import java.util.concurrent.Executors

/**
 * The scan's sound effects (SoundSynth), played on the scanner's own speaker when it has
 * one (a scanner with a speaker shows up as a USB sound output while it is plugged in),
 * else on the phone.  A microphone can't play sound: a scanner with only a microphone
 * plays nothing itself.  Sounds never wait: each plays on its own short track.
 */
class ScanSounds(ctx: Context) {
    @Volatile var enabled = true
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "iqs-sounds").apply { isDaemon = true } }
    private val pcm = EnumMap<SoundSynth.Kind, ShortArray>(SoundSynth.Kind::class.java)
    private val lastMs = EnumMap<SoundSynth.Kind, Long>(SoundSynth.Kind::class.java)

    init {
        // made once, off the screen's thread (a few milliseconds each)
        exec.execute { for (k in SoundSynth.Kind.values()) pcm[k] = SoundSynth.make(k) }
    }

    fun play(kind: SoundSynth.Kind) {
        if (!enabled) return
        val now = SystemClock.uptimeMillis()
        synchronized(lastMs) {
            if (now - (lastMs[kind] ?: 0L) < MIN_GAP_MS) return          // (never a machine-gun of one sound)
            lastMs[kind] = now
        }
        try {
            exec.execute { playNow(kind) }
        } catch (_: Exception) {
        }
    }

    /** Where the sounds come out, in words for the settings screen. */
    fun routeText(): String {
        val d = scannerSpeaker()
        return if (d != null) "On the scanner's speaker (${d.productName})"
        else "On the phone (the scanner has no speaker of its own)"
    }

    /** The scanner's speaker: a USB sound output (null: none plugged in). */
    fun scannerSpeaker(): AudioDeviceInfo? = try {
        am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
    } catch (_: Exception) {
        null
    }

    private fun playNow(kind: SoundSynth.Kind) {
        val data = pcm[kind] ?: SoundSynth.make(kind).also { pcm[kind] = it }
        var track: AudioTrack? = null
        try {
            val t = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)                // (media volume, routed like media)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SoundSynth.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(data.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track = t
            t.write(data, 0, data.size)
            scannerSpeaker()?.let { t.setPreferredDevice(it) }
            t.play()
            // let go once it has played (sounds may overlap: nothing waits)
            exec.schedule({
                try {
                    t.release()
                } catch (_: Exception) {
                }
            }, data.size * 1000L / SoundSynth.RATE + 120, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            try {
                track?.release()
            } catch (_: Exception) {
            }
        }
    }

    fun close() {
        exec.shutdownNow()
    }

    companion object {
        const val MIN_GAP_MS = 120L
    }
}
