package local.tvnudge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.media.AudioManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Runs all the time: listens for HTTP requests, draws the overlays, runs the countdown and the lock,
 * and keeps track of how long the screen has been on.
 *
 * Countdown and lock state are saved, so a reboot or a killed process does not clear them.
 */
public class NudgeService extends Service {
    private static final String TAG = "TvNudge";
    /** How long the lock screen stays visible before the TV is put to sleep. */
    private static final long SLEEP_DELAY_MS = 60_000;
    /** Reminder banners start this long before the lock: every five minutes, then every minute for the last five. */
    private static final int FIRST_REMINDER_MINUTES = 30;
    /** The corner timer is shown for this long at the end of a countdown. */
    private static final long TIMER_VISIBLE_MS = 60_000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private PowerManager power;
    private AudioManager audio;
    private TvInputManager tvInputs; // null on a device without TV inputs
    private Overlays overlays;
    private HttpServer server;

    private long countdownEnd; // wall-clock ms, 0 = no countdown
    private String countdownLockText;
    private long lastRemaining;

    private boolean locked;
    private long lockedSince; // wall-clock ms
    private long sleepAt; // elapsedRealtime ms, 0 = nothing scheduled

    private boolean screenOn;
    private long sessionStart; // elapsedRealtime ms
    private long lastMark; // elapsedRealtime ms
    private long todayMs;
    private String day;
    private int ticks;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            try {
                tick();
            } catch (RuntimeException e) {
                Log.e(TAG, "tick failed", e);
            }
            main.postDelayed(this, 1000);
        }
    };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            accrue();
            long now = SystemClock.elapsedRealtime();
            if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                screenOn = true;
                sessionStart = now;
                // Turned back on while locked: show the lock screen for a while, then sleep again.
                if (locked) sleepAt = now + SLEEP_DELAY_MS;
            } else {
                screenOn = false;
                saveScreenTime();
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences("state", MODE_PRIVATE);
        power = getSystemService(PowerManager.class);
        audio = getSystemService(AudioManager.class);
        tvInputs = getSystemService(TvInputManager.class);
        overlays = new Overlays(this, main);
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);

        long now = SystemClock.elapsedRealtime();
        screenOn = power.isInteractive();
        sessionStart = now;
        lastMark = now;
        day = prefs.getString("day", today());
        todayMs = prefs.getLong("todayMs", 0);

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screenReceiver, filter);

        countdownEnd = prefs.getLong("countdownEnd", 0);
        countdownLockText = prefs.getString("countdownLockText", null);
        lastRemaining = countdownEnd - System.currentTimeMillis();
        locked = prefs.getBoolean("locked", false);
        lockedSince = prefs.getLong("lockedSince", 0);
        if (locked) {
            overlays.block(prefs.getString("lockText", getString(R.string.default_lock_text)));
            sleepAt = now + SLEEP_DELAY_MS;
        }

        server = new HttpServer(BuildConfig.PORT, BuildConfig.TOKEN, this::onRequest);
        server.start();
        main.post(ticker);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(ticker);
        server.shutdown();
        unregisterReceiver(screenReceiver);
        accrue();
        saveScreenTime();
        overlays.hideAll();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---- once a second ----

    private void tick() {
        accrue();
        if (++ticks % 60 == 0) saveScreenTime();

        if (countdownEnd > 0) {
            long remaining = countdownEnd - System.currentTimeMillis();
            if (remaining <= 0) {
                lock(countdownLockText);
            } else {
                long minutes = reminderBelow(lastRemaining);
                if (minutes > 0 && remaining <= minutes * 60_000L) overlays.banner(minutesLeft(minutes), 10);
                lastRemaining = remaining;
                if (remaining <= TIMER_VISIBLE_MS) overlays.timer(clock(remaining));
                else overlays.hideTimer();
            }
        }

        if (locked && sleepAt > 0 && SystemClock.elapsedRealtime() >= sleepAt) {
            sleepAt = 0;
            if (power.isInteractive()) Log.i(TAG, "sleeping after lock: " + SleepService.sleep());
        }
    }

    // ---- HTTP ----

    /** Called on a server thread; the work is done on the main thread. */
    private JSONObject onRequest(String path, Map<String, String> params) throws Exception {
        FutureTask<JSONObject> task = new FutureTask<>(() -> route(path, params));
        main.post(task);
        return task.get(5, TimeUnit.SECONDS);
    }

    private JSONObject route(String path, Map<String, String> p) throws Exception {
        switch (path) {
            case "/status":
                return status();
            case "/notify": {
                String text = text(p, null);
                if (text == null) return HttpServer.error("text is required");
                int seconds = clamp(number(p, "seconds", 10), 1, 300);
                if (!overlays.banner(text, seconds)) return noOverlay();
                return status();
            }
            case "/countdown": {
                double seconds = p.containsKey("seconds")
                        ? number(p, "seconds", 0)
                        : number(p, "minutes", 15) * 60;
                if (seconds < 5 || seconds > 24 * 3600) {
                    return HttpServer.error("countdown must be between 5 seconds and 24 hours");
                }
                if (!Settings.canDrawOverlays(this)) return noOverlay();
                if (locked) return HttpServer.error("already locked");
                startCountdown(Math.round(seconds * 1000), text(p, null));
                return status();
            }
            case "/cancel":
                if (countdownEnd > 0) {
                    clearCountdown();
                    overlays.banner("Countdown cancelled", 5);
                }
                return status();
            case "/lock":
                if (!lock(text(p, null))) return noOverlay();
                return status();
            case "/unlock":
                unlock();
                return status();
            case "/sleep":
                if (!SleepService.sleep()) return HttpServer.error("sleep service is not enabled, see install.sh");
                return status();
            case "/wake":
                wake();
                return status();
            case "/input": {
                String id = p.get("id");
                if (id == null || id.isEmpty()) return HttpServer.error("id is required, see \"inputs\" in /status");
                String problem = switchInput(id);
                if (problem != null) return HttpServer.error(problem);
                return status();
            }
            default:
                return null;
        }
    }

    private JSONObject status() throws Exception {
        accrue();
        long now = SystemClock.elapsedRealtime();
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("screen_on", screenOn);
        o.put("screen_on_for_seconds", screenOn ? (now - sessionStart) / 1000 : 0);
        o.put("screen_on_today_seconds", todayMs / 1000);
        o.put("locked", locked);
        o.put("locked_for_seconds", locked ? Math.max(0, System.currentTimeMillis() - lockedSince) / 1000 : 0);
        o.put("countdown_seconds_left",
                countdownEnd > 0 ? Math.max(0, countdownEnd - System.currentTimeMillis()) / 1000 : 0);
        o.put("overlay_permission", Settings.canDrawOverlays(this));
        o.put("sleep_available", SleepService.available());
        JSONArray inputs = new JSONArray();
        for (TvInputInfo info : inputs()) {
            JSONObject input = new JSONObject();
            input.put("id", info.getId());
            input.put("label", label(info));
            input.put("connected", tvInputs.getInputState(info.getId()) != TvInputManager.INPUT_STATE_DISCONNECTED);
            inputs.put(input);
        }
        o.put("inputs", inputs);
        o.put("version", BuildConfig.VERSION_NAME);
        return o;
    }

    private static JSONObject noOverlay() {
        return HttpServer.error("cannot draw over other apps: run "
                + "adb shell appops set " + BuildConfig.APPLICATION_ID + " SYSTEM_ALERT_WINDOW allow");
    }

    // ---- power and inputs ----

    /** Turns the screen on. Needs the TURN_SCREEN_ON app-op, which install.sh allows. */
    @SuppressWarnings("deprecation") // the screen wake locks are deprecated, but nothing else wakes a TV
    private void wake() {
        if (power.isInteractive()) return;
        power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "tvnudge:wake")
                .acquire(3000);
    }

    /** The TV's own inputs (HDMI ports, AV, tuner pass-through), without the devices plugged into them. */
    private List<TvInputInfo> inputs() {
        List<TvInputInfo> result = new ArrayList<>();
        if (tvInputs == null) return result;
        try {
            for (TvInputInfo info : tvInputs.getTvInputList()) {
                if (info.isPassthroughInput() && info.getParentId() == null && !info.isHidden(this)) result.add(info);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "could not list the TV inputs", e);
        }
        result.sort(Comparator.comparing(this::label));
        return result;
    }

    private String label(TvInputInfo info) {
        CharSequence label = info.loadCustomLabel(this);
        if (label == null || label.length() == 0) label = info.loadLabel(this);
        return label == null || label.length() == 0 ? info.getId() : label.toString();
    }

    /** Shows the given input, turning the screen on first. Returns an error message, or null when it worked. */
    private String switchInput(String id) {
        boolean known = false;
        for (TvInputInfo info : inputs()) known |= info.getId().equals(id);
        if (!known) return "no input with that id, see \"inputs\" in /status";
        wake();
        try {
            // The same intent the home screen's input list sends; the TV's own live TV app answers it.
            startActivity(new Intent(Intent.ACTION_VIEW, TvContract.buildChannelUriForPassthroughInput(id))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return null;
        } catch (RuntimeException e) {
            Log.w(TAG, "could not switch input", e);
            return "the TV would not switch input (" + e + ")";
        }
    }

    // ---- countdown and lock ----

    private void startCountdown(long durationMs, String lockText) {
        countdownEnd = System.currentTimeMillis() + durationMs;
        countdownLockText = lockText;
        lastRemaining = durationMs;
        prefs.edit()
                .putLong("countdownEnd", countdownEnd)
                .putString("countdownLockText", lockText)
                .apply();
        long minutes = Math.round(durationMs / 60_000.0);
        overlays.banner(durationMs < 90_000 ? (durationMs / 1000) + " seconds left" : minutesLeft(minutes), 10);
    }

    /** The next reminder for a countdown with this much left, in minutes: 30, 25 ... 10, 5, 4, 3, 2, 1, or 0 for none. */
    static long reminderBelow(long remainingMs) {
        long minutes = Math.min((remainingMs - 1) / 60_000, FIRST_REMINDER_MINUTES);
        return minutes > 5 ? minutes - minutes % 5 : Math.max(minutes, 0);
    }

    private void clearCountdown() {
        countdownEnd = 0;
        countdownLockText = null;
        prefs.edit().remove("countdownEnd").remove("countdownLockText").apply();
        overlays.hideTimer();
    }

    private boolean lock(String text) {
        if (text == null) text = getString(R.string.default_lock_text);
        clearCountdown();
        overlays.hideBanner();
        if (!overlays.block(text)) return false;
        if (!locked) {
            locked = true;
            lockedSince = System.currentTimeMillis();
            // Remember whether the mute is ours, so unlock does not unmute a TV that was muted anyway.
            boolean wasMuted = audio.isStreamMute(AudioManager.STREAM_MUSIC);
            if (!wasMuted) setMuted(true);
            prefs.edit().putBoolean("mutedByUs", !wasMuted).apply();
        }
        prefs.edit()
                .putBoolean("locked", true)
                .putLong("lockedSince", lockedSince)
                .putString("lockText", text)
                .apply();
        sleepAt = SystemClock.elapsedRealtime() + SLEEP_DELAY_MS;
        return true;
    }

    private void unlock() {
        clearCountdown();
        overlays.hideBlock();
        sleepAt = 0;
        if (!locked) return;
        locked = false;
        if (prefs.getBoolean("mutedByUs", false)) setMuted(false);
        prefs.edit().remove("locked").remove("lockedSince").remove("lockText").remove("mutedByUs").apply();
    }

    private void setMuted(boolean muted) {
        try {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    muted ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, 0);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not change mute", e);
        }
    }

    // ---- screen time ----

    /** Adds the time since the last call to today's total, if the screen was on. */
    private void accrue() {
        long now = SystemClock.elapsedRealtime();
        String today = today();
        if (!today.equals(day)) {
            day = today;
            todayMs = 0;
        } else if (screenOn) {
            todayMs += now - lastMark;
        }
        lastMark = now;
    }

    private void saveScreenTime() {
        prefs.edit().putString("day", day).putLong("todayMs", todayMs).apply();
    }

    private static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    // ---- small helpers ----

    private static String minutesLeft(long minutes) {
        return minutes == 1 ? "1 minute left" : minutes + " minutes left";
    }

    private static String clock(long ms) {
        long seconds = (ms + 999) / 1000;
        return String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60);
    }

    private static String text(Map<String, String> p, String fallback) {
        String text = p.get("text");
        if (text == null || text.trim().isEmpty()) return fallback;
        text = text.trim();
        return text.length() > 300 ? text.substring(0, 300) : text;
    }

    private static double number(Map<String, String> p, String key, double fallback) {
        try {
            String value = p.get(key);
            return value == null ? fallback : Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int clamp(double value, int min, int max) {
        return (int) Math.max(min, Math.min(max, value));
    }

    private Notification notification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
                "service", getString(R.string.notif_channel), NotificationManager.IMPORTANCE_MIN));
        return new Notification.Builder(this, "service")
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.notif_text))
                .setOngoing(true)
                .build();
    }
}
