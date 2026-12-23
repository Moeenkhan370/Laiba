package com.laiba.assistant;
import android.os.Handler;
import android.os.Looper;

/** Optional recurring proactive trigger clock; independent of Live Awareness context tracking and microphone activity. */
public final class LiveAwarenessScheduler {
    public interface Trigger { boolean onTrigger(); }
    private static final long RETRY_DELAY_MS = 1000L;
    private final Object lock = new Object();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Trigger trigger;
    private int intervalSeconds = 15;
    private boolean enabled, pending, dispatching;
    private Runnable tickTask, retryTask;

    public LiveAwarenessScheduler(Trigger trigger) {
        if (trigger == null) throw new IllegalArgumentException("Trigger is required");
        this.trigger = trigger;
    }
    public void start(boolean enabled, int seconds) {
        synchronized (lock) {
            this.enabled = enabled; intervalSeconds = normalize(seconds);
            pending = false; cancelTasksLocked();
            if (enabled) scheduleNextTickLocked();
        }
    }
    public void setEnabled(boolean enabled) {
        synchronized (lock) {
            if (this.enabled == enabled) return;
            this.enabled = enabled; pending = false; cancelTasksLocked();
            if (enabled) scheduleNextTickLocked();
        }
    }
    public void setIntervalSeconds(int seconds) {
        synchronized (lock) {
            intervalSeconds = normalize(seconds);
            if (enabled) { cancelTickLocked(); scheduleNextTickLocked(); }
        }
    }
    public int getIntervalSeconds() { synchronized (lock) { return intervalSeconds; } }
    public boolean isEnabled() { synchronized (lock) { return enabled; } }
    public void onReady() { dispatchPending(); }
    public void stop() {
        synchronized (lock) { enabled = false; pending = false; cancelTasksLocked(); }
    }
    private void scheduleNextTickLocked() {
        if (!enabled || tickTask != null) return;
        Runnable task = this::onTick; tickTask = task;
        handler.postDelayed(task, intervalSeconds * 1000L);
    }
    private void onTick() {
        synchronized (lock) {
            tickTask = null; if (!enabled) return;
            pending = true; scheduleNextTickLocked();
        }
        dispatchPending();
    }
    private void dispatchPending() {
        synchronized (lock) {
            if (!enabled || !pending || dispatching) return;
            dispatching = true;
        }
        boolean delivered = false;
        try { delivered = trigger.onTrigger(); }
        catch (RuntimeException error) { android.util.Log.e("LiveAwarenessScheduler", "Trigger failed", error); }
        finally {
            synchronized (lock) {
                dispatching = false;
                if (delivered) { pending = false; cancelRetryLocked(); }
                else if (enabled && pending) scheduleRetryLocked();
            }
        }
    }
    private void scheduleRetryLocked() {
        if (retryTask != null || !enabled || !pending) return;
        Runnable task = () -> { synchronized (lock) { retryTask = null; } dispatchPending(); };
        retryTask = task; handler.postDelayed(task, RETRY_DELAY_MS);
    }
    private void cancelTasksLocked() { cancelTickLocked(); cancelRetryLocked(); }
    private void cancelTickLocked() {
        if (tickTask != null) { handler.removeCallbacks(tickTask); tickTask = null; }
    }
    private void cancelRetryLocked() {
        if (retryTask != null) { handler.removeCallbacks(retryTask); retryTask = null; }
    }
    private static int normalize(int seconds) { return seconds < 1 || seconds > 86400 ? 15 : seconds; }
}
