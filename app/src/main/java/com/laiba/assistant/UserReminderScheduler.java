package com.laiba.assistant;

import android.content.Context;

/** Persistent OS-backed user reminders, independent of the Gemini Live activity. */
public final class UserReminderScheduler {
    public interface Delivery { boolean deliver(String message); }

    private static volatile Delivery activeDelivery;
    private final Context appContext;
    private final Delivery delivery;

    public UserReminderScheduler(Context context, Delivery delivery) {
        if (context == null || delivery == null) {
            throw new IllegalArgumentException("Context and delivery are required");
        }
        this.appContext = context.getApplicationContext();
        this.delivery = delivery;
    }

    public boolean schedule(int delaySeconds, int intervalSeconds,
            boolean repeating, String message) {
        return ReminderNotificationSystem.schedule(
            appContext, delaySeconds, intervalSeconds, repeating, message);
    }

    /** Register only while this Live session is connected and usable. */
    public void activate() {
        activeDelivery = delivery;
    }

    public synchronized void onReady() { }

    public boolean cancel(long reminderId) {
        return ReminderNotificationSystem.deleteOne(appContext, reminderId);
    }

    /** Disconnecting Live must not cancel the persisted OS alarm. */
    public void stop() {
        if (activeDelivery == delivery) activeDelivery = null;
    }

    static boolean deliverIfLive(String message) {
        Delivery current = activeDelivery;
        if (current == null) return false;
        try {
            return current.deliver(message);
        } catch (RuntimeException error) {
            android.util.Log.e("UserReminderScheduler", "Live reminder delivery failed", error);
            return false;
        }
    }
}
