// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.SystemClock

class AudioRecordSource(context: Context) : AudioSource {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val lock = Any()
    @Volatile private var recording: AudioRecord? = null
    private var stopped = false

    @SuppressLint("MissingPermission")
    override fun start(rateHz: Int) {
        val sources = buildList {
            if (manager?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true") {
                add(MediaRecorder.AudioSource.UNPROCESSED)
            }
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            add(MediaRecorder.AudioSource.MIC)
        }
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(rateHz, channel, encoding)
        check(minimum > 0) { "Unsupported audio input rate." }
        for (source in sources) {
            val candidate = try {
                AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(AudioFormat.Builder().setEncoding(encoding).setSampleRate(rateHz)
                        .setChannelMask(channel).build())
                    .setBufferSizeInBytes(maxOf(minimum * 2, rateHz / 25 * 2))
                    .build()
            } catch (_: IllegalArgumentException) {
                continue
            } catch (_: UnsupportedOperationException) {
                continue
            }
            try {
                synchronized(lock) {
                    check(!stopped) { "Audio input stopped." }
                    if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                        candidate.startRecording()
                        if (candidate.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            recording = candidate
                            return
                        }
                    }
                }
            } finally {
                if (recording !== candidate) candidate.release()
            }
        }
        error("Could not open audio input.")
    }

    override fun read(into: ShortArray): Int =
        recording?.read(into, 0, into.size, AudioRecord.READ_BLOCKING) ?: AudioRecord.ERROR_INVALID_OPERATION

    override fun routedName(): String = recording?.routedDevice?.productName?.toString() ?: "Audio input"

    override fun frameClock(framesRead: Long): FrameClock {
        val stamp = AudioTimestamp()
        val available = recording?.getTimestamp(stamp, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS
        val now = SystemClock.elapsedRealtimeNanos()
        return if (available) FrameClock(stamp.framePosition, stamp.nanoTime, now) else FrameClock(framesRead, now, now)
    }

    override fun stop() {
        synchronized(lock) {
            if (!stopped) {
                stopped = true
                recording?.stop()
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            recording?.release()
            recording = null
        }
    }
}
