package com.laiba.assistant;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.util.Log;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Plays the PCM audio that Gemini Live streams back.
 *
 * Gemini Live returns 16-bit mono PCM at 24 kHz, base64 encoded inside
 * serverContent.modelTurn.parts[].inlineData. This class owns a single
 * AudioTrack in streaming mode plus a FIFO queue, so the WebSocket
 * reader thread never blocks on the audio device.
 *
 * Barge-in is handled by flush(): the queue is dropped and the AudioTrack
 * is paused/flushed so the model stops talking immediately.
 */
public final class AudioOutputManager {

    public interface Listener {
        void onPlaybackStarted();
        void onPlaybackLevel(float level);
        void onPlaybackDrained();
        void onError(String message);
    }

    private static final String TAG = "LAIBA_AUDIO_OUT";

    /** Gemini Live output format: 24 kHz, mono, PCM16. */
    private static final int SAMPLE_RATE = 24000;
    private static final int CHANNEL = AudioFormat.CHANNEL_OUT_MONO;
    private static final int ENCODING = AudioFormat.ENCODING_PCM_16BIT;

    private static final class AudioChunk {
        final byte[] data;
        final long generation;

        AudioChunk(byte[] data, long generation) {
            this.data = data;
            this.generation = generation;
        }
    }

    private final Object lock = new Object();
    private static final int MAX_QUEUED_CHUNKS = 50;
    private final LinkedBlockingQueue<AudioChunk> queue =
        new LinkedBlockingQueue<>(MAX_QUEUED_CHUNKS);

    private volatile long playbackGeneration;
    private volatile long playbackFramesWritten;

    private volatile boolean running;
    private volatile boolean speaking;
    private volatile AudioTrack track;
    private volatile Thread writerThread;
    private Listener listener;
    private long droppedQueueChunks;

    public synchronized boolean isRunning() {
        return running;
    }

    public synchronized boolean isSpeaking() {
        return speaking;
    }

    /** True when no queued PCM remains and playback is inactive. */
    public boolean isIdle() {
        return !speaking && queue.isEmpty();
    }

    public synchronized void start(Listener listener) {
        if (running) return;

        if (listener == null) {
            throw new IllegalArgumentException("Listener is required");
        }

        Thread previousThread = writerThread;
        if (previousThread != null && previousThread.isAlive()) {
            listener.onError("Speaker is still shutting down. Please try again.");
            return;
        }
        writerThread = null;

        this.listener = listener;
        running = true;
        speaking = false;
        playbackFramesWritten = 0;
        droppedQueueChunks = 0;
        queue.clear();

        writerThread = new Thread(this::playbackLoop, "Laiba-AudioOutput");
        writerThread.start();
    }

    private void playbackLoop() {
        AudioTrack localTrack = null;

        try {
            int minimumBuffer = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, CHANNEL, ENCODING);

            if (minimumBuffer <= 0) {
                throw new IllegalStateException(
                    "Unsupported speaker audio configuration");
            }

            // Two seconds of headroom keeps playback smooth on slow devices.
            int bufferSize = Math.max(minimumBuffer * 2, SAMPLE_RATE * 4);

            localTrack = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
                .setAudioFormat(new AudioFormat.Builder()
                    .setEncoding(ENCODING)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(CHANNEL)
                    .build())
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();

            if (localTrack.getState() != AudioTrack.STATE_INITIALIZED) {
                throw new IllegalStateException(
                    "Speaker initialization failed");
            }

            track = localTrack;
            localTrack.play();

            while (running) {
                AudioChunk chunk = queue.poll(200, TimeUnit.MILLISECONDS);

                if (!running) break;

                if (chunk == null) {
                    if (speaking) {
                        long writtenFrames = playbackFramesWritten;
                        long playedFrames =
                            ((long) localTrack.getPlaybackHeadPosition())
                            & 0xffffffffL;

                        // The queue may be empty while AudioTrack is
                        // still playing its internal buffer.
                        if (playedFrames < writtenFrames) {
                            Thread.sleep(10);
                            continue;
                        }

                        speaking = false;
                        Listener current = listener;
                        if (current != null) {
                            current.onPlaybackDrained();
                        }
                    }
                    continue;
                }

                if (chunk.data.length == 0) continue;

                // Measure each actual queued PCM chunk, rather than using a
                // fixed speaking pulse. The callback runs on the playback
                // worker and only updates the renderer's thread-safe level.
                Listener levelListener = listener;
                if (levelListener != null) {
                    levelListener.onPlaybackLevel(getPcmAudioLevel(chunk.data));
                }

                if (!speaking) {
                    speaking = true;
                    Listener current = listener;
                    if (current != null) current.onPlaybackStarted();
                }

                int offset = 0;
                while (offset < chunk.data.length && running) {
                    int written;

                    synchronized (lock) {
                        if (!running ||
                                chunk.generation != playbackGeneration) {
                            break;
                        }

                        int writeLength = Math.min(
                            chunk.data.length - offset, 4096);

                        written = localTrack.write(
                            chunk.data,
                            offset,
                            writeLength,
                            AudioTrack.WRITE_NON_BLOCKING
                        );

                        if (written > 0) {
                            playbackFramesWritten += written / 2L;
                        }
                    }

                    if (written < 0) {
                        throw new IllegalStateException(
                            "Speaker write failed: " + written);
                    }

                    if (written == 0) {
                        try {
                            Thread.sleep(5);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    } else {
                        offset += written;
                    }
                }
            }

        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();

        } catch (Exception error) {
            if (running) {
                Listener current = listener;
                if (current != null) {
                    current.onError(
                        "Audio playback failed: " + safeMessage(error));
                }
            }

        } finally {
            running = false;
            speaking = false;

            if (localTrack != null) {
                try {
                    if (localTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                        localTrack.pause();
                    }
                } catch (Exception ignored) {
                }

                try {
                    localTrack.flush();
                } catch (Exception ignored) {
                }

                try {
                    localTrack.release();
                } catch (Exception ignored) {
                }
            }

            track = null;
        }
    }

    /**
     * Queues PCM16 without blocking the WebSocket reader.
     * The bounded FIFO drops the oldest waiting chunk only under sustained
     * overload, preventing unbounded memory use and excessive playback delay.
     */
    public void enqueue(byte[] pcmData) {
        if (pcmData == null || pcmData.length == 0) return;

        synchronized (lock) {
            if (!running) return;

            AudioChunk chunk = new AudioChunk(
                pcmData, playbackGeneration);

            if (!queue.offer(chunk)) {
                queue.poll();
                if (!queue.offer(chunk)) return;

                droppedQueueChunks++;
                if (droppedQueueChunks == 1 || droppedQueueChunks % 25 == 0) {
                    Log.w(TAG, "Playback queue overflow; dropped oldest chunk. total="
                        + droppedQueueChunks);
                }
            }
        }
    }

    /**
     * Barge-in: stop the model immediately and discard anything buffered.
     */
    public void flush() {
        synchronized (lock) {
            playbackGeneration++;
            queue.clear();
            speaking = false;

            AudioTrack current = track;

            if (current != null) {
                try {
                    if (current.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                        current.pause();
                    }
                    current.flush();
                    playbackFramesWritten =
                        ((long) current.getPlaybackHeadPosition())
                        & 0xffffffffL;
                    if (running) {
                        current.play();
                    }
                } catch (Exception error) {
                    Log.w(TAG, "Flush failed: " + safeMessage(error));
                }
            }
        }
    }

    public synchronized void stop() {
        running = false;
        speaking = false;
        queue.clear();

        AudioTrack current = track;

        if (current != null) {
            try {
                if (current.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                    current.pause();
                }
            } catch (Exception ignored) {
            }
        }

        Thread thread = writerThread;

        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(800);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            if (!thread.isAlive() && writerThread == thread) {
                writerThread = null;
            }
        }
    }

    // Convert little-endian PCM16 speaker audio into a normalized RMS level.
    private static float getPcmAudioLevel(byte[] pcmData) {
        if (pcmData == null || pcmData.length < 2) return 0f;
        long sumSquares = 0L;
        int samples = pcmData.length / 2;
        for (int i = 0; i < samples; i++) {
            int offset = i * 2;
            short sample = (short) ((pcmData[offset] & 0xff)
                    | (pcmData[offset + 1] << 8));
            sumSquares += (long) sample * sample;
        }
        double rms = Math.sqrt(sumSquares / (double) samples);
        return Math.max(0f, Math.min(1f, (float) (rms / 6500.0)));
    }

    private static String safeMessage(Throwable error) {
        if (error == null || error.getMessage() == null) {
            return "Unknown error";
        }
        return error.getMessage();
    }
}
