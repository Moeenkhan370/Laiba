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

import java.util.Locale;

/** Native Android notification, exact-alarm and background voice delivery. */
public final class ReminderNotificationSystem {
    private static final String TAG = "LAIBA_REMINDER";
    private static final String PREFS = "laiba_user_reminders";
    private static final String CHANNEL_ID = "laiba_reminders";
    private static final int NOTIFICATION_ID = 7301;
    private static final int ALARM_REQUEST = 7302;
    private static final int SNOOZE_REQUEST = 7303;
    private static final String ACTION_ALARM = "com.laiba.assistant.REMINDER_ALARM";
    private static final String ACTION_SNOOZE = "com.laiba.assistant.REMINDER_SNOOZE";
    private static final String ACTION_DISMISS = "com.laiba.assistant.REMINDER_DISMISS";
    private static final String EXTRA_ID = "reminder_id";
    private static final String EXTRA_MESSAGE = "reminder_message";

    private ReminderNotificationSystem() { }

    static boolean schedule(Context context, int delaySeconds, int intervalSeconds,
            boolean repeating, String message) {
        if (delaySeconds < 1 || delaySeconds > 2592000 || message == null ||
                message.trim().isEmpty() ||
                (repeating && (intervalSeconds < 1 || intervalSeconds > 2592000))) {
            return false;
        }
        AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarms == null || !canScheduleExact(alarms)) return false;

        cancelAlarm(context, ACTION_ALARM, ALARM_REQUEST);
        cancelAlarm(context, ACTION_SNOOZE, SNOOZE_REQUEST);
        long id = System.currentTimeMillis();
        long dueAt = System.currentTimeMillis() + delaySeconds * 1000L;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        boolean saved = prefs.edit()
            .putBoolean("active", true)
            .putLong("id", id)
            .putLong("due_at", dueAt)
            .putString("message", message.trim())
            .putBoolean("repeat", repeating)
            .putInt("interval", repeating ? intervalSeconds : 0)
            .remove("snooze_id").remove("snooze_at").remove("snooze_message")
            .commit();
        if (!saved) return false;
        if (!setAlarm(context, ACTION_ALARM, ALARM_REQUEST, id, dueAt)) {
            prefs.edit().remove("active").remove("id").remove("due_at")
                .remove("message").remove("repeat").remove("interval").commit();
            cancelAlarm(context, ACTION_ALARM, ALARM_REQUEST);
            return false;
        }
        Log.i(TAG, "PERSISTENT_REMINDER_SCHEDULED repeat=" + repeating + " delay=" + delaySeconds);
        return true;
    }

    static void cancel(Context context) {
        cancelAlarm(context, ACTION_ALARM, ALARM_REQUEST);
        cancelAlarm(context, ACTION_SNOOZE, SNOOZE_REQUEST);
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .clear().commit();
        NotificationManager manager = (NotificationManager)
            context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(NOTIFICATION_ID);
        context.stopService(new Intent(context, VoiceService.class));
    }

    private static boolean canScheduleExact(AlarmManager alarms) {
        return Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms();
    }

    private static PendingIntent alarmPendingIntent(Context context, String action, int requestCode, long id) {
        Intent intent = new Intent(context, AlarmReceiver.class).setAction(action);
        intent.putExtra(EXTRA_ID, id);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(context, requestCode, intent, flags);
    }

    private static boolean setAlarm(Context context, String action, int requestCode, long id, long at) {
        AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarms == null) return false;
        try {
            if (!canScheduleExact(alarms)) {
                Log.e(TAG, "Exact alarm access is not granted; refusing to report success");
                return false;
            }
            PendingIntent pending = alarmPendingIntent(context, action, requestCode, id);
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending);
            Log.i(TAG, "ANDROID_EXACT_ALARM_REGISTERED action=" + action + " triggerAt=" + at);
            return true;
        } catch (RuntimeException error) {
            Log.e(TAG, "Android rejected exact reminder alarm", error);
            return false;
        }
    }

    private static void cancelAlarm(Context context, String action, int requestCode) {
        Intent intent = new Intent(context, AlarmReceiver.class).setAction(action);
        int flags = PendingIntent.FLAG_NO_CREATE;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pending = PendingIntent.getBroadcast(context, requestCode, intent, flags);
        if (pending == null) return;
        AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarms != null) alarms.cancel(pending);
        pending.cancel();
    }

    static void restore(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (prefs.getBoolean("active", false)) {
            long id = prefs.getLong("id", 0L);
            long due = prefs.getLong("due_at", 0L);
            if (id != 0L && due != 0L && !setAlarm(context, ACTION_ALARM, ALARM_REQUEST, id,
                    Math.max(System.currentTimeMillis() + 1000L, due))) {
                Log.e(TAG, "Could not restore reminder after device restart; exact alarm access may be disabled");
            }
        }
        long snoozeId = prefs.getLong("snooze_id", 0L);
        long snoozeAt = prefs.getLong("snooze_at", 0L);
        if (snoozeId != 0L && snoozeAt != 0L) {
            setAlarm(context, ACTION_SNOOZE, SNOOZE_REQUEST, snoozeId,
                Math.max(System.currentTimeMillis() + 1000L, snoozeAt));
        }
    }

    private static void fire(Context context, long id, boolean snoozed) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String message;
        if (snoozed) {
            if (prefs.getLong("snooze_id", 0L) != id) return;
            message = prefs.getString("snooze_message", "");
            prefs.edit().remove("snooze_id").remove("snooze_at").remove("snooze_message").commit();
        } else {
            if (!prefs.getBoolean("active", false) || prefs.getLong("id", 0L) != id) return;
            message = prefs.getString("message", "");
            if (message == null || message.trim().isEmpty()) return;
            if (prefs.getBoolean("repeat", false)) {
                long next = System.currentTimeMillis() +
                    prefs.getInt("interval", 0) * 1000L;
                prefs.edit().putLong("due_at", next).commit();
                setAlarm(context, ACTION_ALARM, ALARM_REQUEST, id, next);
            } else {
                prefs.edit().remove("active").remove("id").remove("due_at")
                    .remove("message").remove("repeat").remove("interval").commit();
            }
        }
        if (message == null || message.trim().isEmpty()) return;
        addHistory(context, id, message);
        showNotification(context, id, message, false);
        if (!UserReminderScheduler.deliverIfLive(message)) {
            startVoice(context, id, message);
        }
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
        PendingIntent content = PendingIntent.getActivity(context, (int) (id & 0x7fffffff), open, flags);

        Intent snoozeIntent = new Intent(context, AlarmReceiver.class).setAction(ACTION_SNOOZE)
            .putExtra(EXTRA_ID, id).putExtra(EXTRA_MESSAGE, message);
        PendingIntent snooze = PendingIntent.getBroadcast(context, SNOOZE_REQUEST + 1,
            snoozeIntent, flags);
        Intent dismissIntent = new Intent(context, AlarmReceiver.class).setAction(ACTION_DISMISS)
            .putExtra(EXTRA_ID, id);
        PendingIntent dismiss = PendingIntent.getBroadcast(context, ALARM_REQUEST + 1,
            dismissIntent, flags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(context, CHANNEL_ID)
            : new Notification.Builder(context);
        RemoteViews compact = createReminderCompactView(context, message);
        RemoteViews expanded = createReminderExpandedView(context, message);
        builder.setSmallIcon(R.drawable.laiba_icon)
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
            if (manager != null) manager.notify(NOTIFICATION_ID, builder.build());
        } catch (SecurityException error) {
            Log.w(TAG, "Notification permission is not granted", error);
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
        if (manager == null || manager.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel channel = new NotificationChannel(
            CHANNEL_ID, "Laiba Reminders", NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("Scheduled voice reminders from Laiba.");
        channel.setSound(null, null);
        channel.enableVibration(true);
        channel.setVibrationPattern(new long[]{0, 120, 80, 120});
        manager.createNotificationChannel(channel);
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
        AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarms == null || message == null || message.trim().isEmpty()) return;
        long at = System.currentTimeMillis() + 5 * 60 * 1000L;
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("snooze_id", id).putLong("snooze_at", at)
            .putString("snooze_message", message).commit();
        if (!setAlarm(context, ACTION_SNOOZE, SNOOZE_REQUEST, id, at)) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove("snooze_id").remove("snooze_at").remove("snooze_message").commit();
            return;
        }
        NotificationManager manager = (NotificationManager)
            context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(NOTIFICATION_ID);
        context.stopService(new Intent(context, VoiceService.class));
    }

    public static class AlarmReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
                restore(context);
            } else if (ACTION_ALARM.equals(action)) {
                fire(context, intent.getLongExtra(EXTRA_ID, 0L), false);
            } else if (ACTION_SNOOZE.equals(action)) {
                if (intent.hasExtra(EXTRA_MESSAGE)) {
                    snooze(context, intent.getLongExtra(EXTRA_ID, 0L),
                        intent.getStringExtra(EXTRA_MESSAGE));
                } else {
                    fire(context, intent.getLongExtra(EXTRA_ID, 0L), true);
                }
            } else if (ACTION_DISMISS.equals(action)) {
                NotificationManager manager = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
                if (manager != null) manager.cancel(NOTIFICATION_ID);
                context.stopService(new Intent(context, VoiceService.class));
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
        private TextToSpeech tts;
        private AudioManager audioManager;
        private AudioFocusRequest focusRequest;
        private long reminderId;
        private String reminderMessage;
        private boolean finished;

        @Override public int onStartCommand(Intent intent, int flags, int startId) {
            if (intent == null) { stopSelf(startId); return START_NOT_STICKY; }
            reminderId = intent.getLongExtra(EXTRA_ID, System.currentTimeMillis());
            reminderMessage = intent.getStringExtra(EXTRA_MESSAGE);
            if (reminderMessage == null || reminderMessage.trim().isEmpty()) {
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            createChannel(this);
            startForeground(NOTIFICATION_ID,
                buildServiceNotification(this, reminderId, reminderMessage));
            tts = new TextToSpeech(this, status -> {
                if (status != TextToSpeech.SUCCESS || tts == null) {
                    finishPlayback();
                    return;
                }
                AudioAttributes attributes = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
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
                tts.speak(reminderMessage, TextToSpeech.QUEUE_FLUSH, null,
                    "laiba-reminder-" + reminderId);
            });
            return START_NOT_STICKY;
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
                (int) (id & 0x7fffffff), open, flags);
            return builder.setSmallIcon(R.drawable.laiba_icon)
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
                focusRequest = new AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attributes)
                    .setOnAudioFocusChangeListener(change -> { })
                    .build();
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
            }
        }

        private void finishPlayback() {
            if (finished) return;
            finished = true;
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                stopForeground(true);
                showNotification(this, reminderId, reminderMessage, false);
                stopSelf();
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
