package com.laiba.assistant;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.util.Log;

import java.util.Arrays;

public final class AudioInputManager {

    public interface Listener {
        void onStarted();
        void onAudioData(byte[] pcmData);
        void onError(String message);
    }

    private static final String TAG = "LAIBA_AUDIO_IN";

    private static final int SAMPLE_RATE = 16000;
    private static final int CHANNEL =
        AudioFormat.CHANNEL_IN_MONO;
    private static final int ENCODING =
        AudioFormat.ENCODING_PCM_16BIT;

    private volatile boolean running;
    private volatile boolean muted;
    private volatile AudioRecord recorder;
    private volatile Thread recordingThread;

    public synchronized boolean isRunning() {
        return running;
    }

    public boolean isMuted() {
        return muted;
    }

    /**
     * Mute keeps the AudioRecord open (so the session and its echo
     * canceller stay warm) but stops forwarding audio to Gemini.
     */
    public void setMuted(boolean value) {
        muted = value;
    }

    public synchronized void start(Listener listener) {
        if (running) return;

        if (listener == null) {
            throw new IllegalArgumentException("Listener is required");
        }

        Thread previousThread = recordingThread;
        if (previousThread != null && previousThread.isAlive()) {
            listener.onError("Microphone is still shutting down. Please try again.");
            return;
        }
        recordingThread = null;

        running = true;
        muted = false;

        recordingThread = new Thread(
            () -> captureAudio(listener),
            "Laiba-AudioInput"
        );

        recordingThread.start();
    }

    private void captureAudio(Listener listener) {
        AudioRecord localRecorder = null;
        AcousticEchoCanceler echoCanceler = null;

        try {
            int minimumBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                CHANNEL,
                ENCODING
            );

            if (minimumBuffer <= 0) {
                throw new IllegalStateException(
                    "Unsupported microphone audio configuration"
                );
            }

            int bufferSize = Math.max(
                minimumBuffer * 2,
                6400
            );

            // VOICE_COMMUNICATION enables the platform echo canceller and
            // noise suppressor, which full-duplex speaker + mic requires.
            localRecorder = new AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                CHANNEL,
                ENCODING,
                bufferSize
            );

            if (localRecorder.getState() != AudioRecord.STATE_INITIALIZED) {
                // Some devices reject VOICE_COMMUNICATION; fall back to MIC.
                Log.w(TAG, "VOICE_COMMUNICATION unavailable, using MIC");
                try {
                    localRecorder.release();
                } catch (Exception ignored) {
                }

                localRecorder = new AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    CHANNEL,
                    ENCODING,
                    bufferSize
                );
            }

            if (localRecorder.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException(
                    "Microphone initialization failed"
                );
            }

            // Explicitly enable AEC instead of relying only on the
            // VOICE_COMMUNICATION audio source's implicit processing.
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(
                        localRecorder.getAudioSessionId()
                    );

                    if (echoCanceler != null) {
                        int aecStatus = echoCanceler.setEnabled(true);
                        Log.i(TAG, "AEC setEnabled status=" + aecStatus);
                    } else {
                        Log.w(TAG, "AEC unavailable for this audio session");
                    }
                } else {
                    Log.w(TAG, "Device does not provide AcousticEchoCanceler");
                }
            } catch (Exception aecError) {
                Log.w(TAG, "Unable to enable AEC", aecError);
            }

            recorder = localRecorder;
            localRecorder.startRecording();

            if (localRecorder.getRecordingState()
                    != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException(
                    "Microphone could not start recording"
                );
            }

            listener.onStarted();

            // Approximately 100 ms of mono PCM16 audio per read.
            byte[] buffer = new byte[3200];

            while (running) {
                int count = localRecorder.read(
                    buffer,
                    0,
                    buffer.length,
                    AudioRecord.READ_BLOCKING
                );

                if (!running) break;

                if (count > 0) {
                    if (muted) continue;

                    listener.onAudioData(
                        Arrays.copyOf(buffer, count)
                    );
                } else if (count < 0) {
                    throw new IllegalStateException(
                        "Microphone read failed: " + count
                    );
                }
            }

        } catch (SecurityException error) {
            running = false;
            listener.onError(
                "Microphone permission denied."
            );

        } catch (Exception error) {
            if (running) {
                listener.onError(
                    "Audio capture failed: " +
                    safeMessage(error)
                );
            }

        } finally {
            if (recordingThread == Thread.currentThread()) {
                running = false;
            }

            if (echoCanceler != null) {
                try {
                    echoCanceler.setEnabled(false);
                } catch (Exception ignored) {
                }

                try {
                    echoCanceler.release();
                } catch (Exception ignored) {
                }
            }

            if (localRecorder != null) {
                try {
                    if (localRecorder.getRecordingState()
                            == AudioRecord.RECORDSTATE_RECORDING) {
                        localRecorder.stop();
                    }
                } catch (Exception ignored) {
                }

                try {
                    localRecorder.release();
                } catch (Exception ignored) {
                }
            }

            if (recorder == localRecorder) {
                recorder = null;
            }
            if (recordingThread == Thread.currentThread()) {
                recordingThread = null;
            }
        }
    }

    public synchronized void stop() {
        running = false;

        AudioRecord current = recorder;

        if (current != null) {
            try {
                if (current.getRecordingState()
                        == AudioRecord.RECORDSTATE_RECORDING) {
                    current.stop();
                }
            } catch (Exception ignored) {
            }
        }

        // Join so a rapid STOP -> GO cannot overlap a releasing recorder
        // with a freshly started one.
        Thread thread = recordingThread;

        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(800);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            if (!thread.isAlive() && recordingThread == thread) {
                recordingThread = null;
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
