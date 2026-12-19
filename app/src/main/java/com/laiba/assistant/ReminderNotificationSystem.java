package com.laiba.assistant;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Locale;

/** Native Android notification, exact-alarm and background voice delivery. */
public final class ReminderNotificationSystem {
    private static final String TAG = "LAIBA_REMINDER";
    private static final String PREFS = "laiba_user_reminders";
    private static final String CHANNEL_ID = "laiba_reminders";
    private static final String SCHEDULED_CHANNEL_ID = "laiba_scheduled_reminders";
    private static final int SERVICE_NOTIFICATION_ID = 7301;
    private static final String ACTION_ALARM = "com.laiba.assistant.REMINDER_ALARM";
    private static final String ACTION_SNOOZE = "com.laiba.assistant.REMINDER_SNOOZE";
    private static final String ACTION_SNOOZE_ALARM = "com.laiba.assistant.REMINDER_SNOOZE_ALARM";
    private static final String ACTION_DISMISS = "com.laiba.assistant.REMINDER_DISMISS";
    private static final String EXTRA_ID = "reminder_id";
    private static final String EXTRA_MESSAGE = "reminder_message";

    private ReminderNotificationSystem() { }

    static boolean schedule(Context context, int delaySeconds, int intervalSeconds,
            boolean repeating, String message) {
        if (delaySeconds < 1 || delaySeconds > 2592000 || message == null ||
                message.trim().isEmpty() ||
                (repeating && (intervalSeconds < 1 || intervalSeconds > 2592000))) return false;

        AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarms == null || !canScheduleExact(alarms)) return false;
        createChannel(context);
        if (!canPostNotifications(context)) {
            Log.e(TAG, "Notifications are disabled; cannot confirm reminder scheduling");
            return false;
        }

        JSONArray reminders = loadReminders(context);
        long id = System.currentTimeMillis() * 1000L;
        while (findIndex(reminders, id) >= 0) id++;
        long dueAt = System.currentTimeMillis() + delaySeconds * 1000L;

        JSONObject reminder = new JSONObject();
        try {
            reminder.put("id", id);
            reminder.put("due_at", dueAt);
            reminder.put("message", message.trim());
            reminder.put("repeat", repeating);
            reminder.put("interval", repeating ? intervalSeconds : 0);
            reminders.put(reminder);
        } catch (Exception error) {
            Log.e(TAG, "Could not create reminder record", error);
            return false;
        }

        if (!saveArray(context, "reminders", reminders)) return false;
        if (!setAlarm(context, ACTION_ALARM, id, dueAt) ||
                !showScheduledNotification(context, id, message.trim(), dueAt)) {
            cancelAlarm(context, ACTION_ALARM, id);
            removeById(reminders, id);
            saveArray(context, "reminders", reminders);
            cancelScheduledNotification(context, id);
            return false;
        }

        Log.i(TAG, "PERSISTENT_REMINDER_SCHEDULED id=" + id +
            " repeat=" + repeating + " delay=" + delaySeconds +
            " total=" + reminders.length());
        return true;
    }

    static void cancel(Context context) {
        JSONArray reminders = loadReminders(context);
        for (int i = 0; i < reminders.length(); i++) {
            JSONObject item = reminders.optJSONObject(i);
            if (item == null) continue;
            long id = item.optLong("id", 0L);
            cancelAlarm(context, ACTION_ALARM, id);
            cancelScheduledNotification(context, id);
            cancelReminderNotification(context, id);
        }

        JSONArray snoozes = loadSnoozes(context);
        for (int i = 0; i < snoozes.length(); i++) {
            JSONObject item = snoozes.optJSONObject(i);
            if (item != null) cancelAlarm(context, ACTION_SNOOZE_ALARM,
                item.optLong("id", 0L));
        }

        cancelLegacyAlarm(context, ACTION_ALARM, 7302);
        cancelLegacyAlarm(context, ACTION_SNOOZE, 7303);
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit();
        NotificationManager manager = (NotificationManager)
            context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(SERVICE_NOTIFICATION_ID);
        context.stopService(new Intent(context, VoiceService.class));
    }

    private static JSONArray loadReminders(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = prefs.getString("reminders", null);
        JSONArray reminders = parseArray(raw);
        if (raw == null && prefs.getBoolean("active", false)) {
            long id = prefs.getLong("id", 0L);
            long dueAt = prefs.getLong("due_at", 0L);
            String message = prefs.getString("message", "");
            if (id != 0L && dueAt != 0L && message != null && !message.trim().isEmpty()) {
                JSONObject legacy = new JSONObject();
                try {
                    legacy.put("id", id);
                    legacy.put("due_at", dueAt);
                    legacy.put("message", message);
                    legacy.put("repeat", prefs.getBoolean("repeat", false));
                    legacy.put("interval", prefs.getInt("interval", 0));
                    reminders.put(legacy);
                    saveArray(context, "reminders", reminders);
                    cancelLegacyAlarm(context, ACTION_ALARM, 7302);
                    setAlarm(context, ACTION_ALARM, id,
                        Math.max(System.currentTimeMillis() + 1000L, dueAt));
                    showScheduledNotification(context, id, message, dueAt);
                } catch (Exception error) {
                    Log.e(TAG, "Could not migrate previous reminder", error);
                }
            }
            prefs.edit().remove("active").remove("id").remove("due_at")
                .remove("message").remove("repeat").remove("interval").commit();
        }
        return reminders;
    }

    private static JSONArray loadSnoozes(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = prefs.getString("snoozes", null);
        JSONArray snoozes = parseArray(raw);
        if (raw == null && prefs.contains("snooze_id")) {
            long id = prefs.getLong("snooze_id", 0L);
            long at = prefs.getLong("snooze_at", 0L);
            String message = prefs.getString("snooze_message", "");
            if (id != 0L && at != 0L && message != null && !message.trim().isEmpty()) {
                JSONObject legacy = new JSONObject();
                try {
                    legacy.put("id", id);
                    legacy.put("due_at", at);
                    legacy.put("message", message);
                    snoozes.put(legacy);
                    saveArray(context, "snoozes", snoozes);
                    cancelLegacyAlarm(context, ACTION_SNOOZE, 7303);
                    setAlarm(context, ACTION_SNOOZE_ALARM, id,
                        Math.max(System.currentTimeMillis() + 1000L, at));
                } catch (Exception error) {
                    Log.e(TAG, "Could not migrate previous snooze", error);
                }
            }
            prefs.edit().remove("snooze_id").remove("snooze_at")
                .remove("snooze_message").commit();
        }
        return snoozes;
    }

    private static JSONArray parseArray(String raw) {
        try { return raw == null ? new JSONArray() : new JSONArray(raw); }
        catch (Exception ignored) { return new JSONArray(); }
    }

    private static boolean saveArray(Context context, String key, JSONArray array) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(key, array.toString()).commit();
    }

    private static int findIndex(JSONArray array, long id) {
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item != null && item.optLong("id", 0L) == id) return i;
        }
        return -1;
    }

    private static JSONObject findById(JSONArray array, long id) {
        int index = findIndex(array, id);
        return index < 0 ? null : array.optJSONObject(index);
    }

    private static void removeById(JSONArray array, long id) {
        int index;
        while ((index = findIndex(array, id)) >= 0) array.remove(index);
    }

    private static int requestCodeFor(long id, String action) {
        int value = (int) (id ^ (id >>> 32));
        if (ACTION_SNOOZE.equals(action)) value ^= 0x35A71;
        else if (ACTION_SNOOZE_ALARM.equals(action)) value ^= 0x62B43;
        else if (ACTION_DISMISS.equals(action)) value ^= 0x19C57;
        return value & 0x7fffffff;
    }

    private static int notificationId(long id) {
        return 100000 + (((int) (id ^ (id >>> 32)) ^ 0x13579B) & 0x3fffffff);
    }

    private static int scheduledNotificationId(long id) {
        return 100000 + (((int) (id ^ (id >>> 32)) ^ 0x2468AC) & 0x3fffffff);
    }

    private static void cancelScheduledNotification(Context context, long id) {
        NotificationManager manager = (NotificationManager)
            context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(scheduledNotificationId(id));
    }

    private static void cancelReminderNotification(Context context, long id) {
        NotificationManager manager = (NotificationManager)
            context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(notificationId(id));
    }

    private static void cancelLegacyAlarm(Context context, String action, int requestCode) {
        Intent intent = new Intent(context, AlarmReceiver.class).setAction(action);
        int flags = PendingIntent.FLAG_NO_CREATE;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pending = PendingIntent.getBroadcast(context, requestCode, intent, flags);
        if (pending != null) {
            AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (alarms != null) alarms.cancel(pending);
            pending.cancel();
        }
    }

    private static boolean canPostNotifications(Context context) {
        if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) return false;
        NotificationManager manager = (NotificationManager)
            context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null || !manager.areNotificationsEnabled()) return false;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel active = manager.getNotificationChannel(CHANNEL_ID);
            NotificationChannel scheduled = manager.getNotificationChannel(SCHEDULED_CHANNEL_ID);
            return active != null && scheduled != null &&
                active.getImportance() != NotificationManager.IMPORTANCE_NONE &&
                scheduled.getImportance() != NotificationManager.IMPORTANCE_NONE;
        }
        return true;
    }

    private static boolean canScheduleExact(AlarmManager alarms) {
        return Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms();
    }

    private static PendingIntent alarmPendingIntent(Context context, String action, long id) {
        Intent intent = new Intent(context, AlarmReceiver.class).setAction(action);
        intent.putExtra(EXTRA_ID, id);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(context, requestCodeFor(id, action), intent, flags);
    }

    private static boolean setAlarm(Context context, String action, long id, long at) {
        AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarms == null) return false;
        try {
            if (!canScheduleExact(alarms)) {
                Log.e(TAG, "Exact alarm access is not granted");
                return false;
            }
            PendingIntent pending = alarmPendingIntent(context, action, id);
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending);
            Log.i(TAG, "ANDROID_EXACT_ALARM_REGISTERED action=" + action +
                " id=" + id + " triggerAt=" + at);
            return true;
        } catch (RuntimeException error) {
            Log.e(TAG, "Android rejected exact reminder alarm id=" + id, error);
            return false;
        }
    }

    private static void cancelAlarm(Context context, String action, long id) {
        Intent intent = new Intent(context, AlarmReceiver.class).setAction(action);
        int flags = PendingIntent.FLAG_NO_CREATE;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pending = PendingIntent.getBroadcast(
            context, requestCodeFor(id, action), intent, flags);
        if (pending == null) return;
        AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarms != null) alarms.cancel(pending);
        pending.cancel();
    }

    static void restore(Context context) {
        createChannel(context);
        JSONArray reminders = loadReminders(context);
        for (int i = 0; i < reminders.length(); i++) {
            JSONObject item = reminders.optJSONObject(i);
            if (item == null) continue;
            long id = item.optLong("id", 0L);
            long dueAt = item.optLong("due_at", 0L);
            String message = item.optString("message", "");
            if (id == 0L || dueAt == 0L || message.trim().isEmpty()) continue;
            long restoredAt = Math.max(System.currentTimeMillis() + 1000L, dueAt);
            if (!setAlarm(context, ACTION_ALARM, id, restoredAt)) {
                Log.e(TAG, "Could not restore reminder id=" + id);
            } else {
                showScheduledNotification(context, id, message, dueAt);
            }
        }

        JSONArray snoozes = loadSnoozes(context);
        for (int i = 0; i < snoozes.length(); i++) {
            JSONObject item = snoozes.optJSONObject(i);
            if (item == null) continue;
            long id = item.optLong("id", 0L);
            long dueAt = item.optLong("due_at", 0L);
            if (id != 0L && dueAt != 0L &&
                    !setAlarm(context, ACTION_SNOOZE_ALARM, id,
                        Math.max(System.currentTimeMillis() + 1000L, dueAt))) {
                Log.e(TAG, "Could not restore snooze id=" + id);
            }
        }
    }

    private static void fire(Context context, long id, boolean snoozed) {
        String message;
        if (snoozed) {
            JSONArray snoozes = loadSnoozes(context);
            JSONObject item = findById(snoozes, id);
            if (item == null) return;
            message = item.optString("message", "");
            removeById(snoozes, id);
            saveArray(context, "snoozes", snoozes);

            JSONObject original = findById(loadReminders(context), id);
            if (original != null) {
                showScheduledNotification(context, id, original.optString("message", ""),
                    original.optLong("due_at", 0L));
            } else {
                cancelScheduledNotification(context, id);
            }
        } else {
            JSONArray reminders = loadReminders(context);
            JSONObject item = findById(reminders, id);
            if (item == null) {
                Log.w(TAG, "Ignoring unknown or already-fired reminder id=" + id);
                return;
            }
            message = item.optString("message", "");
            if (item.optBoolean("repeat", false)) {
                long next = System.currentTimeMillis() +
                    item.optInt("interval", 0) * 1000L;
                try { item.put("due_at", next); } catch (Exception ignored) { }
                if (!saveArray(context, "reminders", reminders) ||
                        !setAlarm(context, ACTION_ALARM, id, next)) {
                    removeById(reminders, id);
                    saveArray(context, "reminders", reminders);
                    cancelScheduledNotification(context, id);
                    Log.e(TAG, "Repeating reminder could not be rescheduled id=" + id);
                } else {
                    showScheduledNotification(context, id, message, next);
                }
            } else {
                removeById(reminders, id);
                saveArray(context, "reminders", reminders);
                cancelScheduledNotification(context, id);
            }
        }

        if (message == null || message.trim().isEmpty()) return;
        Log.i(TAG, "REMINDER_FIRED id=" + id + " snoozed=" + snoozed);
        addHistory(context, id, message);
        showNotification(context, id, message, false);
        startVoice(context, id, message);
    }

    private static void addHistory(Context context, long id, String message) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        JSONArray history;
        try { history = new JSONArray(prefs.getString("history", "[]")); }
        catch (Exception ignored) { history = new JSONArray(); }
        JSONArray next = new JSONArray();
        try {
            next.put(new JSONObject().put("id", id).put("time", System.currentTimeMillis()).put("message", message));
            for (int i = 0; i < history.length() && i < 29; i++) next.put(history.getJSONObject(i));
        } catch (Exception ignored) { }
        prefs.edit().putString("history", next.toString()).apply();
    }

    private static void showNotification(Context context, long id, String message, boolean ongoing) {
        createChannel(context);
        Intent open = new Intent(context, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent content = PendingIntent.getActivity(
            context, requestCodeFor(id, ACTION_ALARM), open, flags);

        Intent snoozeIntent = new Intent(context, AlarmReceiver.class).setAction(ACTION_SNOOZE)
            .putExtra(EXTRA_ID, id).putExtra(EXTRA_MESSAGE, message);
        PendingIntent snooze = PendingIntent.getBroadcast(
            context, requestCodeFor(id, ACTION_SNOOZE), snoozeIntent, flags);
        Intent dismissIntent = new Intent(context, AlarmReceiver.class).setAction(ACTION_DISMISS)
            .putExtra(EXTRA_ID, id);
        PendingIntent dismiss = PendingIntent.getBroadcast(
            context, requestCodeFor(id, ACTION_DISMISS), dismissIntent, flags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(context, CHANNEL_ID)
            : new Notification.Builder(context);
        RemoteViews compact = createReminderCompactView(context, message);
        RemoteViews expanded = createReminderExpandedView(context, message);
        builder.setSmallIcon(R.drawable.ic_reminder_alarm)
            .setLargeIcon(BitmapFactory.decodeResource(context.getResources(), R.drawable.laiba_icon))
            .setContentTitle("Laiba • Reminder")
            .setContentText(message)
            .setStyle(new Notification.DecoratedCustomViewStyle())
            .setCustomContentView(compact)
            .setCustomBigContentView(expanded)
            .setCustomHeadsUpContentView(compact)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setPriority(Notification.PRIORITY_HIGH)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(false)
            .setContentIntent(content)
            .addAction(0, "Snooze 5 min", snooze)
            .addAction(0, "Dismiss", dismiss);
        try {
            NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) manager.notify(notificationId(id), builder.build());
        } catch (SecurityException error) {
            Log.w(TAG, "Notification permission is not granted", error);
        }
    }

    private static boolean showScheduledNotification(
            Context context, long id, String message, long dueAt) {
        if (message == null || message.trim().isEmpty()) return false;
        createChannel(context);
        try {
            Intent open = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent content = PendingIntent.getActivity(
                context, requestCodeFor(id, ACTION_ALARM), open, flags);

            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(context, SCHEDULED_CHANNEL_ID)
                : new Notification.Builder(context);
            builder.setSmallIcon(R.drawable.ic_reminder_alarm)
                .setLargeIcon(BitmapFactory.decodeResource(context.getResources(), R.drawable.laiba_icon))
                .setContentTitle("Laiba • Reminder scheduled")
                .setContentText("Your reminder is set")
                .setStyle(new Notification.BigTextStyle().bigText("Your reminder is set."))
                .setSubText("Alarm active")
                .setCategory(Notification.CATEGORY_ALARM)
                .setPriority(Notification.PRIORITY_DEFAULT)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setWhen(dueAt)
                .setShowWhen(true)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setAutoCancel(false)
                .setContentIntent(content);

            NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null || !manager.areNotificationsEnabled()) return false;
            manager.notify(scheduledNotificationId(id), builder.build());
            Log.i(TAG, "REMINDER_CONFIRMATION_NOTIFICATION_POSTED id=" + id);
            return true;
        } catch (SecurityException error) {
            Log.e(TAG, "Could not post reminder confirmation notification id=" + id, error);
            return false;
        }
    }

    private static RemoteViews createReminderCompactView(Context context, String message) {
        RemoteViews view = new RemoteViews(context.getPackageName(),
            R.layout.reminder_notification_compact);
        view.setImageViewResource(R.id.reminder_logo, R.drawable.laiba_icon);
        view.setTextViewText(R.id.reminder_message, message);
        return view;
    }

    private static RemoteViews createReminderExpandedView(Context context, String message) {
        RemoteViews view = new RemoteViews(context.getPackageName(),
            R.layout.reminder_notification_expanded);
        view.setImageViewResource(R.id.reminder_logo, R.drawable.laiba_icon);
        view.setTextViewText(R.id.reminder_message, message);
        return view;
    }

    private static void createChannel(Context context) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = (NotificationManager)
            context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;

        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Laiba Reminders", NotificationManager.IMPORTANCE_HIGH);
            channel.setDescription("Voice alerts when a Laiba reminder is due.");
            channel.setSound(null, null);
            channel.enableVibration(true);
            channel.setVibrationPattern(new long[]{0, 120, 80, 120});
            manager.createNotificationChannel(channel);
        }

        if (manager.getNotificationChannel(SCHEDULED_CHANNEL_ID) == null) {
            NotificationChannel scheduled = new NotificationChannel(
                SCHEDULED_CHANNEL_ID, "Scheduled Laiba Reminders",
                NotificationManager.IMPORTANCE_DEFAULT);
            scheduled.setDescription("Quiet confirmation that a Laiba reminder is scheduled.");
            scheduled.setSound(null, null);
            scheduled.enableVibration(false);
            manager.createNotificationChannel(scheduled);
        }
    }

    static void startVoice(Context context, long id, String message) {
        Intent intent = new Intent(context, VoiceService.class)
            .putExtra(EXTRA_ID, id).putExtra(EXTRA_MESSAGE, message);
        try {
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
            else context.startService(intent);
        } catch (Exception error) {
            Log.e(TAG, "Could not start reminder voice service", error);
        }
    }

    private static void snooze(Context context, long id, String message) {
        if (message == null || message.trim().isEmpty()) return;
        long at = System.currentTimeMillis() + 5 * 60 * 1000L;
        JSONArray snoozes = loadSnoozes(context);
        removeById(snoozes, id);
        JSONObject item = new JSONObject();
        try {
            item.put("id", id);
            item.put("due_at", at);
            item.put("message", message.trim());
            snoozes.put(item);
        } catch (Exception error) {
            Log.e(TAG, "Could not create snooze record", error);
            return;
        }

        if (!saveArray(context, "snoozes", snoozes) ||
                !setAlarm(context, ACTION_SNOOZE_ALARM, id, at)) {
            removeById(snoozes, id);
            saveArray(context, "snoozes", snoozes);
            return;
        }
        showScheduledNotification(context, id, message, at);
        cancelReminderNotification(context, id);
        Log.i(TAG, "REMINDER_SNOOZED id=" + id + " until=" + at);
    }

    public static class AlarmReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
                restore(context);
            } else if (ACTION_ALARM.equals(action)) {
                fire(context, intent.getLongExtra(EXTRA_ID, 0L), false);
            } else if (ACTION_SNOOZE.equals(action) && intent.hasExtra(EXTRA_MESSAGE)) {
                snooze(context, intent.getLongExtra(EXTRA_ID, 0L),
                    intent.getStringExtra(EXTRA_MESSAGE));
            } else if (ACTION_SNOOZE_ALARM.equals(action)) {
                fire(context, intent.getLongExtra(EXTRA_ID, 0L), true);
            } else if (ACTION_DISMISS.equals(action)) {
                cancelReminderNotification(context, intent.getLongExtra(EXTRA_ID, 0L));
            }
        }
    }

    public static class BootReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent != null && Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
                restore(context);
            }
        }
    }

    public static class VoiceService extends Service {
        private static final class ReminderTask {
            final long id;
            final String message;
            ReminderTask(long id, String message) {
                this.id = id;
                this.message = message;
            }
        }

        private final ArrayDeque<ReminderTask> queue = new ArrayDeque<>();
        private TextToSpeech tts;
        private AudioManager audioManager;
        private AudioFocusRequest focusRequest;
        private long reminderId;
        private String reminderMessage;
        private boolean finished;
        private boolean speaking;

        @Override public int onStartCommand(Intent intent, int flags, int startId) {
            if (intent == null) { stopSelf(startId); return START_NOT_STICKY; }
            long id = intent.getLongExtra(EXTRA_ID, System.currentTimeMillis());
            String message = intent.getStringExtra(EXTRA_MESSAGE);
            if (message == null || message.trim().isEmpty()) {
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            queue.addLast(new ReminderTask(id, message));
            if (!speaking) startNextReminder();
            return START_NOT_STICKY;
        }

        private void startNextReminder() {
            ReminderTask task = queue.pollFirst();
            if (task == null) {
                stopForeground(true);
                stopSelf();
                return;
            }

            reminderId = task.id;
            reminderMessage = task.message;
            finished = false;
            speaking = true;
            createChannel(this);
            startForeground(SERVICE_NOTIFICATION_ID,
                buildServiceNotification(this, reminderId, reminderMessage));

            tts = new TextToSpeech(this, status -> {
                if (status != TextToSpeech.SUCCESS || tts == null) {
                    finishPlayback();
                    return;
                }
                AudioAttributes attributes = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
                tts.setAudioAttributes(attributes);
                int language = tts.setLanguage(new Locale("ur", "PK"));
                if (language == TextToSpeech.LANG_MISSING_DATA ||
                        language == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.getDefault());
                }
                requestFocus(attributes);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String utteranceId) { }
                    @Override public void onDone(String utteranceId) { finishPlayback(); }
                    @Override public void onError(String utteranceId) { finishPlayback(); }
                });
                int speakResult = tts.speak(reminderMessage, TextToSpeech.QUEUE_FLUSH, null,
                    "laiba-reminder-" + reminderId);
                Log.i(TAG, "REMINDER_TTS_START_RESULT=" + speakResult +
                    " id=" + reminderId);
                if (speakResult == TextToSpeech.ERROR) {
                    Log.e(TAG, "Android TTS rejected reminder speech id=" + reminderId);
                    finishPlayback();
                }
            });
        }

        private Notification buildServiceNotification(Context context, long id, String message) {
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(context, CHANNEL_ID)
                : new Notification.Builder(context);
            Intent open = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent content = PendingIntent.getActivity(context,
                requestCodeFor(id, ACTION_ALARM), open, flags);
            return builder.setSmallIcon(R.drawable.ic_reminder_alarm)
                .setLargeIcon(BitmapFactory.decodeResource(context.getResources(), R.drawable.laiba_icon))
                .setContentTitle("Laiba • Reminder")
                .setContentText(message)
                .setStyle(new Notification.DecoratedCustomViewStyle())
                .setCustomContentView(createReminderCompactView(context, message))
                .setCustomBigContentView(createReminderExpandedView(context, message))
                .setCustomHeadsUpContentView(createReminderCompactView(context, message))
                .setCategory(Notification.CATEGORY_REMINDER)
                .setPriority(Notification.PRIORITY_HIGH)
                .setOngoing(true).setOnlyAlertOnce(true)
                .setContentIntent(content).build();
        }

        private void requestFocus(AudioAttributes attributes) {
            audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (audioManager == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attributes)
                    .setWillPauseWhenDucked(true)
                    .setOnAudioFocusChangeListener(change -> { })
                    .build();
                int focusResult = audioManager.requestAudioFocus(focusRequest);
                Log.i(TAG, "REMINDER_AUDIO_FOCUS_GRANTED=" +
                    (focusResult == AudioManager.AUDIOFOCUS_REQUEST_GRANTED));
            } else {
                int focusResult = audioManager.requestAudioFocus(null, AudioManager.STREAM_ALARM,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
                Log.i(TAG, "REMINDER_AUDIO_FOCUS_GRANTED=" +
                    (focusResult == AudioManager.AUDIOFOCUS_REQUEST_GRANTED));
            }
        }

        private void finishPlayback() {
            if (finished) return;
            finished = true;
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                if (tts != null) {
                    try { tts.shutdown(); } catch (Exception ignored) { }
                    tts = null;
                }
                showNotification(this, reminderId, reminderMessage, false);
                speaking = false;
                startNextReminder();
            });
        }

        @Override public void onDestroy() {
            if (tts != null) {
                try { tts.stop(); } catch (Exception ignored) { }
                tts.shutdown();
                tts = null;
            }
            if (audioManager != null) {
                try {
                    if (Build.VERSION.SDK_INT >= 26 && focusRequest != null)
                        audioManager.abandonAudioFocusRequest(focusRequest);
                    else audioManager.abandonAudioFocus(null);
                } catch (Exception ignored) { }
            }
            super.onDestroy();
        }

        @Override public IBinder onBind(Intent intent) { return null; }
    }


}
