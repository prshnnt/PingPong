package com.example.pingpong;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class SoundEngine {

    private static final int SAMPLE_RATE = 22050;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private volatile boolean enabled = true;
    private volatile boolean released = false;

    private final short[] wallBuf;
    private final short[] scoreGoodBuf;
    private final short[] scoreBadBuf;
    private final short[] winBuf;

    public SoundEngine() {
        wallBuf = synthTone(310.0, 0.045, 0.35, 18.0);
        scoreGoodBuf = concat(
                synthTone(523.25, 0.085, 0.45, 10.0),
                synthTone(783.99, 0.14, 0.45, 8.0)
        );
        scoreBadBuf = concat(
                synthTone(330.0, 0.09, 0.42, 10.0),
                synthTone(220.0, 0.16, 0.42, 7.0)
        );
        winBuf = concat(
                concat(
                        synthTone(523.25, 0.08, 0.45, 9.0),
                        synthTone(659.25, 0.08, 0.45, 9.0)
                ),
                concat(
                        synthTone(783.99, 0.08, 0.45, 9.0),
                        synthTone(1046.50, 0.22, 0.50, 6.0)
                )
        );
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public void playPaddleHit(boolean bottomPlayer, float rallyBoost) {
        if (!enabled || released) return;
        double baseFreq = bottomPlayer ? 540.0 : 440.0;
        double freq = Math.min(920.0, baseFreq + rallyBoost * 180.0);
        final short[] pcm = synthPongTock(freq, 0.055, 0.52);
        playAsync(pcm);
    }

    public void playWallBounce() {
        if (!enabled || released) return;
        playAsync(wallBuf);
    }

    public void playScore(boolean playerScored) {
        if (!enabled || released) return;
        playAsync(playerScored ? scoreGoodBuf : scoreBadBuf);
    }

    public void playWin() {
        if (!enabled || released) return;
        playAsync(winBuf);
    }

    public void release() {
        released = true;
        executor.shutdownNow();
    }

    private void playAsync(final short[] pcm) {
        if (released || pcm == null || pcm.length == 0) return;
        try {
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    if (released || !enabled) return;
                    playPcm(pcm);
                }
            });
        } catch (Exception ignored) {
            // Ignore rejected execution during shutdown
        }
    }

    private void playPcm(short[] pcm) {
        int byteLen = pcm.length * 2;
        int minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
        );
        int bufferSize = Math.max(byteLen, minBuf);
        AudioTrack track = null;
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build();
            track.write(pcm, 0, pcm.length);
            track.play();
            long durationMs = (pcm.length * 1000L) / SAMPLE_RATE + 15L;
            Thread.sleep(durationMs);
        } catch (Throwable ignored) {
            // Audio device unavailable or interrupted
        } finally {
            if (track != null) {
                try {
                    track.stop();
                } catch (Throwable ignored) {
                }
                try {
                    track.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static short[] synthPongTock(double freq, double durationSec, double volume) {
        int count = (int) (SAMPLE_RATE * durationSec);
        short[] samples = new short[count];
        for (int i = 0; i < count; i++) {
            double t = (double) i / SAMPLE_RATE;
            double env = Math.exp(-t * 42.0);
            double attack = Math.min(1.0, t / 0.0025);
            double wave = 0.72 * Math.sin(2.0 * Math.PI * freq * t)
                    + 0.28 * Math.sin(2.0 * Math.PI * (freq * 2.02) * t);
            double val = wave * env * attack * volume;
            samples[i] = (short) (Math.max(-1.0, Math.min(1.0, val)) * 32767.0);
        }
        return samples;
    }

    private static short[] synthTone(double freq, double durationSec, double volume, double decay) {
        int count = (int) (SAMPLE_RATE * durationSec);
        short[] samples = new short[count];
        for (int i = 0; i < count; i++) {
            double t = (double) i / SAMPLE_RATE;
            double env = Math.exp(-t * decay);
            double attack = Math.min(1.0, t / 0.004);
            double wave = Math.sin(2.0 * Math.PI * freq * t);
            double val = wave * env * attack * volume;
            samples[i] = (short) (Math.max(-1.0, Math.min(1.0, val)) * 32767.0);
        }
        return samples;
    }

    private static short[] concat(short[] a, short[] b) {
        short[] out = new short[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
