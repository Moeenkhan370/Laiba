package com.laiba.assistant;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/** User-requested reminders, separate from recurring Live awareness. */
public final class UserReminderScheduler {
    public interface Delivery { boolean deliver(String message); }
    private static final String TAG = "UserReminderScheduler";
    private static final int MAX_DELAY_SECONDS = 2592000;
    private static final long RETRY_MS = 1000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Delivery delivery;
    private Runnable task;
    private String message;
    private boolean repeating;
    private int intervalSeconds;
    private boolean stopped;

    public UserReminderScheduler(Delivery delivery) {
        if (delivery == null) throw new IllegalArgumentException("Delivery is required");
        this.delivery = delivery;
    }

    public synchronized boolean schedule(int delaySeconds, int intervalSeconds,
            boolean repeating, String message) {
        if (delaySeconds < 1 || delaySeconds > MAX_DELAY_SECONDS
                || message == null || message.trim().isEmpty()
                || (repeating && (intervalSeconds < 1 || intervalSeconds > MAX_DELAY_SECONDS))) {
            return false;
        }
        cancelTask();
        this.message = message.trim();
        this.repeating = repeating;
        this.intervalSeconds = repeating ? intervalSeconds : 0;
        this.stopped = false;
        post(delaySeconds * 1000L);
        Log.i(TAG, "SCHEDULED repeat=" + repeating + " delaySeconds=" + delaySeconds);
        return true;
    }

    public synchronized void onReady() { }

    public synchronized void cancel() {
        cancelTask();
        message = null;
        repeating = false;
        intervalSeconds = 0;
        stopped = false;
    }

    public synchronized void stop() {
        stopped = true;
        cancelTask();
    }

    private synchronized void post(long delayMs) {
        if (stopped || message == null) return;
        Runnable next = this::fire;
        task = next;
        handler.postDelayed(next, delayMs);
    }

    private void fire() {
        final String currentMessage;
        synchronized (this) {
            task = null;
            if (stopped || message == null) return;
            currentMessage = message;
        }
        boolean delivered = false;
        try { delivered = delivery.deliver(currentMessage); }
        catch (RuntimeException error) { Log.e(TAG, "Reminder delivery failed", error); }

        synchronized (this) {
            if (stopped || message == null) return;
            if (!delivered) {
                post(RETRY_MS);
            } else if (repeating) {
                post(intervalSeconds * 1000L);
            } else {
                // One-time reminders clear immediately after their first successful delivery.
                message = null;
                repeating = false;
                intervalSeconds = 0;
            }
        }
    }

    private void cancelTask() {
        if (task != null) {
            handler.removeCallbacks(task);
            task = null;
        }
    }
}
