package com.laiba.assistant;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Plays the PCM audio that Gemini Live streams back.
 *
 * Gemini Live returns 16-bit mono PCM at 24 kHz.
 * This class owns a streaming AudioTrack and a bounded queue.
 *
 * Barge-in is handled by flush(): queued audio is discarded,
 * the playback generation changes, and AudioTrack is flushed.
 */
public final class AudioOutputManager {

    public interface Listener {
        void onPlaybackStarted();
        void onPlaybackDrained();
        void onError(String message);
    }

    private static final String TAG = "LAIBA_AUDIO_OUT";

    private static final int SAMPLE_RATE = 24000;
    private static final int CHANNEL = AudioFormat.CHANNEL_OUT_MONO;
    private static final int ENCODING = AudioFormat.ENCODING_PCM_16BIT;

    private static final int QUEUE_CHUNKS = 64;

    // Approximately 200 ms of PCM16 mono audio.
    private static final int TARGET_BUFFER_BYTES =
        SAMPLE_RATE * 2 / 5;

    private static final class AudioChunk {
        final byte[] data;
        final long generation;

        AudioChunk(byte[] data, long generation) {
            this.data = data;
            this.generation = generation;
        }
    }

    private final Object lock = new Object();

    private final ArrayBlockingQueue<AudioChunk> queue =
        new ArrayBlockingQueue<>(QUEUE_CHUNKS);

    private volatile boolean running;
    private volatile boolean speaking;
    private volatile AudioTrack track;

    private Thread writerThread;
    private Listener listener;

    // All playback counters below are protected by lock.
    private long playbackGeneration;
    private long framesWritten;
    private long framesPlayed;
    private long lastPlaybackHead;

    public synchronized boolean isRunning() {
        return running;
    }

    public synchronized boolean isSpeaking() {
        return speaking;
    }

    public boolean isIdle() {
        synchronized (lock) {
            return !speaking && queue.isEmpty();
        }
    }

    public synchronized void start(Listener listener) {
        if (running) return;

        if (listener == null) {
            throw new IllegalArgumentException(
                "Listener is required");
        }

        synchronized (lock) {
            this.listener = listener;

            running = true;
            speaking = false;

            playbackGeneration++;
            framesWritten = 0;
            framesPlayed = 0;
            lastPlaybackHead = 0;

            queue.clear();

            writerThread = new Thread(
                this::playbackLoop,
                "Laiba-AudioOutput"
            );

            writerThread.start();
        }
    }

    private void playbackLoop() {
        AudioTrack localTrack = null;

        try {
            int minimumBuffer = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                CHANNEL,
                ENCODING
            );

            if (minimumBuffer <= 0) {
                throw new IllegalStateException(
                    "Unsupported speaker audio configuration");
            }

            int bufferSize = Math.max(
                minimumBuffer * 2,
                TARGET_BUFFER_BYTES
            );

            localTrack = new AudioTrack.Builder()
                .setAudioAttributes(
                    new AudioAttributes.Builder()
                        .setUsage(
                            AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(
                            AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    new AudioFormat.Builder()
                        .setEncoding(ENCODING)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(CHANNEL)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();

            if (localTrack.getState()
                    != AudioTrack.STATE_INITIALIZED) {
                throw new IllegalStateException(
                    "Speaker initialization failed");
            }

            synchronized (lock) {
                if (!running) return;

                track = localTrack;
                localTrack.play();

                lastPlaybackHead =
                    ((long) localTrack.getPlaybackHeadPosition())
                    & 0xFFFFFFFFL;
            }

            while (running) {
                AudioChunk chunk = queue.poll(
                    50,
                    TimeUnit.MILLISECONDS
                );

                if (!running) break;

                if (chunk != null) {
                    if (chunk.data.length == 0) continue;

                    synchronized (lock) {
                        if (!running
                                || chunk.generation
                                != playbackGeneration) {
                            continue;
                        }

                        if (!speaking) {
                            speaking = true;

                            Listener current = listener;
                            if (current != null) {
                                current.onPlaybackStarted();
                            }
                        }
                    }

                    int offset = 0;

                    while (offset < chunk.data.length && running) {
                        int written;

                        synchronized (lock) {
                            if (!running
                                    || chunk.generation
                                    != playbackGeneration) {
                                break;
                            }

                            // The lock prevents a stale write from
                            // continuing after flush() completes.
                            written = localTrack.write(
                                chunk.data,
                                offset,
                                chunk.data.length - offset
                            );

                            if (written > 0) {
                                framesWritten += written / 2;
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

                    continue;
                }

                // Queue empty does not necessarily mean that
                // AudioTrack has finished playing its buffered audio.
                synchronized (lock) {
                    if (running && speaking && queue.isEmpty()) {
                        updatePlaybackHeadLocked(localTrack);

                        if (framesWritten <= framesPlayed) {
                            speaking = false;

                            Listener current = listener;
                            if (current != null) {
                                current.onPlaybackDrained();
                            }
                        }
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
                        "Audio playback failed: "
                        + safeMessage(error)
                    );
                }
            }

        } finally {
            synchronized (lock) {
                running = false;
                speaking = false;
                queue.clear();

                if (track == localTrack) {
                    track = null;
                }
            }

            if (localTrack != null) {
                try {
                    if (localTrack.getPlayState()
                            == AudioTrack.PLAYSTATE_PLAYING) {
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
        }
    }

    private void updatePlaybackHeadLocked(AudioTrack localTrack) {
        long currentHead =
            ((long) localTrack.getPlaybackHeadPosition())
            & 0xFFFFFFFFL;

        // Unsigned subtraction also handles 32-bit counter wraparound.
        long delta =
            (currentHead - lastPlaybackHead) & 0xFFFFFFFFL;

        framesPlayed += delta;
        lastPlaybackHead = currentHead;
    }

    /**
     * Queues one PCM16 chunk without blocking the caller.
     * Oldest queued audio is dropped if the queue is full.
     */
    public void enqueue(byte[] pcmData) {
        if (pcmData == null || pcmData.length == 0) return;

        synchronized (lock) {
            if (!running) return;

            AudioChunk chunk = new AudioChunk(
                pcmData,
                playbackGeneration
            );

            if (!queue.offer(chunk)) {
                queue.poll();

                if (!queue.offer(chunk)) {
                    Log.w(
                        TAG,
                        "Dropped audio chunk: queue saturated"
                    );
                }
            }
        }
    }

    /**
     * Barge-in: invalidate old chunks and flush the speaker.
     */
    public void flush() {
        synchronized (lock) {
            playbackGeneration++;
            queue.clear();
            speaking = false;

            framesWritten = 0;
            framesPlayed = 0;

            AudioTrack current = track;

            if (current == null) {
                lastPlaybackHead = 0;
                return;
            }

            try {
                if (current.getPlayState()
                        == AudioTrack.PLAYSTATE_PLAYING) {
                    current.pause();
                }

                current.flush();

                lastPlaybackHead =
                    ((long) current.getPlaybackHeadPosition())
                    & 0xFFFFFFFFL;

                if (running) {
                    current.play();
                }

            } catch (Exception error) {
                Log.w(
                    TAG,
                    "Flush failed: " + safeMessage(error)
                );
            }
        }
    }

    public synchronized void stop() {
        Thread thread;

        synchronized (lock) {
            running = false;
            playbackGeneration++;

            speaking = false;
            queue.clear();

            framesWritten = 0;
            framesPlayed = 0;

            AudioTrack current = track;

            if (current != null) {
                try {
                    if (current.getPlayState()
                            == AudioTrack.PLAYSTATE_PLAYING) {
                        current.pause();
                    }
                } catch (Exception ignored) {
                }
            }

            thread = writerThread;
            writerThread = null;
        }

        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(800);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String safeMessage(Throwable error) {
        if (error == null || error.getMessage() == null) {
            return "Unknown error";
        }

        return error.getMessage();
    }
}
