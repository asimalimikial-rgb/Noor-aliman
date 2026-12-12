package app.nooraliman;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

public class AdhanPlaybackService extends Service implements SensorEventListener {
    static final String ACTION_PLAY = "app.nooraliman.action.PLAY_ADHAN";
    static final String ACTION_STOP = "app.nooraliman.action.STOP_ADHAN";
    static final String ACTION_STOP_PREVIEW = "app.nooraliman.action.STOP_PREVIEW";
    static final String ACTION_UPDATE_NOTIFICATION = "app.nooraliman.action.UPDATE_ADHAN_NOTIFICATION";
    static final String ACTION_UPDATE_SENSOR_SETTINGS = "app.nooraliman.action.UPDATE_SENSOR_SETTINGS";
    static final String ACTION_FINISHED = "app.nooraliman.action.ADHAN_FINISHED";
    private static final String CHANNEL = "adhan_playback_controls_v3";
    private static final String TAG = "NoorAdhanPlayback";
    private static final int NOTIFICATION_ID = 71;
    private static final long PREPARE_TIMEOUT_MS = 20_000L;
    private static final long AUDIO_FOCUS_RECOVERY_TIMEOUT_MS = 30_000L;
    private static volatile boolean playing;
    private static volatile boolean playbackActive;
    static boolean isPlaybackActive() { return playbackActive; }
    private MediaPlayer player;
    private MediaPlayer preparingPlayer;
    private long preparationStartedAt;
    private final Runnable preparationTimeout = () -> {
        MediaPlayer pending = preparingPlayer;
        if (pending == null || player != pending || playing
                || !isPreparationTimedOut(preparationStartedAt,
                        android.os.SystemClock.uptimeMillis())) return;
        String detail = playbackPositionDetail(pending,
                "MediaPlayer.prepareAsync() did not complete within 20 seconds");
        Log.e(TAG, "MediaPlayer preparation timed out after " + PREPARE_TIMEOUT_MS + "ms");
        notifyPlaybackFailure("prepare-timeout", "استغرق تجهيز ملف الأذان وقتاً أطول من المتوقع.");
        stopPlayback("prepare-timeout", detail);
    };
    private AssetFileDescriptor activeAudioDescriptor;
    private boolean preview;
    private String prayerName = "";
    private String currentSound = "classic";
    private String currentPrayerKey = "";
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private AudioManager.OnAudioFocusChangeListener activeFocusListener;
    private long audioFocusRequestGeneration;
    private boolean hasAudioFocus;
    private boolean playerPrepared;
    private boolean playbackStarted;
    private boolean pausedForAudioFocus;
    private long audioFocusLostAt;
    private PowerManager.WakeLock audioFocusRecoveryWakeLock;
    private SensorManager sensorManager;
    private Sensor faceDownSensor;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean faceDownStopPending;
    private boolean screenOffReceiverRegistered;
    private boolean terminalPlaybackStateRecorded;
    private long playbackStartedAtWallTime;
    private long playbackStartedAtElapsedRealtime;
    private final BroadcastReceiver screenOffReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction()))
                stopPlayback("screen-off-setting-enabled",
                        playbackPositionDetail(player, "Screen-off stop preference was enabled"));
        }
    };
    private final Runnable stopIfStillFaceDown = () -> {
        faceDownStopPending = false;
        stopPlayback("face-down-setting-enabled",
                playbackPositionDetail(player, "Face-down stop preference was enabled"));
    };
    private final Runnable audioFocusRecoveryTimeout = () -> {
        if (!pausedForAudioFocus || hasAudioFocus) return;
        long elapsed = audioFocusLostAt > 0L
                ? android.os.SystemClock.uptimeMillis() - audioFocusLostAt
                : AUDIO_FOCUS_RECOVERY_TIMEOUT_MS;
        String detail = playbackPositionDetail(player,
                "Audio focus was not restored within " + elapsed + "ms");
        recordPlaybackState("audio-focus-not-restored", detail);
        Log.w(TAG, "Stopping silent adhan after audio focus was not restored: " + detail);
        notifyPlaybackFailure("audio-focus-not-restored",
                "توقف الأذان لأن أولوية الصوت لم تعد خلال 30 ثانية. راجع سجل تشخيص الأذان.");
        stopPlayback("audio-focus-not-restored", detail);
    };
    private void handleAudioFocusChange(int change) {
        MediaPlayer active = player;
        if (change == AudioManager.AUDIOFOCUS_GAIN) {
            hasAudioFocus = true;
            boolean wasPaused = pausedForAudioFocus;
            clearAudioFocusRecovery();
            if (active == null) {
                recordPlaybackState("audio-focus-gained-before-player",
                        "Audio focus returned before MediaPlayer was ready");
                return;
            }
            if (wasPaused && playerPrepared && preparingPlayer != active) {
                if (!playbackStarted) {
                    startPreparedPlayer(active);
                    return;
                }
                try {
                    active.start();
                    playing = true;
                    recordPlaybackState("audio-focus-restored",
                            playbackPositionDetail(active, "Playback resumed after AUDIOFOCUS_GAIN"));
                    Log.i(TAG, "Adhan resumed after audio focus was restored");
                } catch (IllegalStateException error) {
                    recordPlaybackState("audio-focus-resume-error", error.toString());
                    Log.e(TAG, "Could not resume adhan after audio-focus gain", error);
                    notifyPlaybackFailure("audio-focus-resume-error",
                            "تعذّر استئناف الأذان بعد عودة أولوية الصوت.");
                    stopPlayback("audio-focus-resume-error",
                            playbackPositionDetail(active, error.toString()));
                }
            } else {
                recordPlaybackState("audio-focus-gained",
                        "AUDIOFOCUS_GAIN received; playback can start or continue");
            }
            return;
        }

        if (shouldPauseForAudioFocusChange(change)) {
            hasAudioFocus = false;
            if (pausedForAudioFocus) return;
            pausedForAudioFocus = true;
            audioFocusLostAt = android.os.SystemClock.uptimeMillis();
            // Keep the uptime clock running after MediaPlayer releases its playback wake lock.
            // Allow a short buffer for dispatch; the recovery callback still fires at 30 seconds.
            if (audioFocusRecoveryWakeLock != null) {
                audioFocusRecoveryWakeLock.acquire(AUDIO_FOCUS_RECOVERY_TIMEOUT_MS + 1_000L);
            }
            handler.postAtTime(audioFocusRecoveryTimeout,
                    audioFocusLostAt + AUDIO_FOCUS_RECOVERY_TIMEOUT_MS);
            if (active != null && playbackStarted) {
                try {
                    if (active.isPlaying()) active.pause();
                } catch (IllegalStateException error) {
                    Log.w(TAG, "Could not pause adhan after transient audio-focus loss", error);
                }
            }
            playing = false;
            recordPlaybackState("audio-focus-loss-transient",
                    playbackPositionDetail(active, "Transient audio focus loss: " + change));
            Log.w(TAG, "Adhan paused while waiting for audio focus to return: " + change);
            return;
        }

        if (shouldStopForAudioFocusChange(change)) {
            hasAudioFocus = false;
            clearAudioFocusRecovery();
            String detail = playbackPositionDetail(active, "Permanent audio focus loss");
            Log.w(TAG, "Permanent audio focus loss; stopping adhan playback");
            stopPlayback("audio-focus-loss-permanent", detail);
        }
    }

    static boolean isPlaying() { return playing; }

    static int adhanAudioFocusGainType() { return adhanAudioFocusGainType(false); }

    static int adhanAudioFocusGainType(boolean preview) {
        return preview ? AudioManager.AUDIOFOCUS_GAIN_TRANSIENT : AudioManager.AUDIOFOCUS_GAIN;
    }
    static long audioFocusRecoveryTimeoutMs() { return AUDIO_FOCUS_RECOVERY_TIMEOUT_MS; }

    static boolean isSuspiciouslyShortPlayback(long elapsedMs, long durationMs) {
        return elapsedMs >= 0L && durationMs >= 10_000L
                && elapsedMs < Math.min(5_000L, durationMs / 2L);
    }

    static boolean shouldPauseForAudioFocusChange(int change) {
        return change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK;
    }

    static boolean shouldStopForAudioFocusChange(int change) {
        return change == AudioManager.AUDIOFOCUS_LOSS;
    }

    private String playbackPositionDetail(MediaPlayer active, String prefix) {
        StringBuilder detail = new StringBuilder(prefix == null ? "" : prefix);
        if (active == null) return detail.append("; player=null").toString();
        try { detail.append("; positionMs=").append(active.getCurrentPosition()); }
        catch (RuntimeException error) { detail.append("; positionMs=unavailable(").append(error.getClass().getSimpleName()).append(')'); }
        try { detail.append("; durationMs=").append(active.getDuration()); }
        catch (RuntimeException error) { detail.append("; durationMs=unavailable(").append(error.getClass().getSimpleName()).append(')'); }
        try { detail.append("; playerIsPlaying=").append(active.isPlaying()); }
        catch (RuntimeException error) { detail.append("; playerIsPlaying=unavailable"); }
        if (playbackStartedAtElapsedRealtime > 0L) {
            detail.append("; playbackElapsedMs=").append(Math.max(0L,
                    android.os.SystemClock.elapsedRealtime() - playbackStartedAtElapsedRealtime));
        }
        if (playbackStartedAtWallTime > 0L) detail.append("; playbackStartedAt=").append(playbackStartedAtWallTime);
        return detail.toString();
    }

    static float clampAdhanVolume(float volume) {
        if (Float.isNaN(volume) || Float.isInfinite(volume)) return 1.0f;
        return Math.max(0.0f, Math.min(1.0f, volume));
    }

    static boolean isPreparationTimedOut(long startedAt, long now) {
        return startedAt > 0L && now >= startedAt && now - startedAt >= PREPARE_TIMEOUT_MS;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        PowerManager powerManager = getSystemService(PowerManager.class);
        if (powerManager != null) {
            audioFocusRecoveryWakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "NoorAlIman:AdhanAudioFocusRecovery");
            audioFocusRecoveryWakeLock.setReferenceCounted(false);
        }
        sensorManager = (SensorManager) getSystemService(SENSOR_SERVICE);
        faceDownSensor = sensorManager == null ? null
                : sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY);
        if (faceDownSensor == null && sensorManager != null) {
            faceDownSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopPlayback("user-stopped-from-notification",
                    playbackPositionDetail(player, "Stop action selected by user"));
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_STOP_PREVIEW.equals(intent.getAction())) {
            if (preview) stopPlayback("preview-stopped-by-user",
                    playbackPositionDetail(player, "Preview stop action selected"));
            else if (player == null) stopPlayback("empty-preview-stop-command",
                    "Preview stop command received without an active player", startId);
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_UPDATE_SENSOR_SETTINGS.equals(intent.getAction())) {
            if (player != null) startFaceDownSensorIfEnabled();
            else stopPlayback("sensor-settings-updated-without-player",
                    "Sensor settings update received without an active player", startId);
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_UPDATE_NOTIFICATION.equals(intent.getAction())) {
            if (player != null) {
                configureScreenOffStopReceiver();
                startForeground(NOTIFICATION_ID, buildNotification(prayerName, currentSound));
            } else stopPlayback("notification-update-without-player",
                    "Notification update received without an active player", startId);
            return START_NOT_STICKY;
        }

        terminalPlaybackStateRecorded = false;
        playbackStartedAtWallTime = 0L;
        playbackStartedAtElapsedRealtime = 0L;
        playbackActive = true;
        createChannel();
        prayerName = intent == null ? "" : intent.getStringExtra(PrayerAlarmScheduler.EXTRA_NAME);
        currentPrayerKey = intent == null ? "" : intent.getStringExtra(PrayerAlarmScheduler.EXTRA_KEY);
        String configuredSound = AlarmPrefs.get(this)
                .getString("adhanSound", "doha");
        currentSound = intent == null
                ? configuredSound : intent.getStringExtra(PrayerAlarmScheduler.EXTRA_SOUND);
        if (currentSound == null || currentSound.trim().isEmpty()) currentSound = configuredSound;
        preview = intent != null && intent.getBooleanExtra(PrayerAlarmScheduler.EXTRA_PREVIEW, false);
        if (preview && (currentPrayerKey == null || currentPrayerKey.isEmpty())) currentPrayerKey = "fajr";
        if (!isAllowedSound(currentSound)) currentSound = configuredSound;
        if (!isAllowedSound(currentSound)) currentSound = "doha";
        if ("fajr".equals(currentPrayerKey)) {
            String fajrSound = AlarmPrefs.get(this).getString("adhanFajrSound", "same");
            if (!"same".equals(fajrSound) && isAllowedSound(fajrSound)) currentSound = fajrSound;
        }
        if (!preview) recordPlaybackState("service-started", "");
        startForeground(NOTIFICATION_ID, buildNotification(prayerName, currentSound));
        configureScreenOffStopReceiver();
        playAdhan(currentSound, currentPrayerKey);
        return START_NOT_STICKY;
    }

    private void configureScreenOffStopReceiver() {
        boolean enabled = AlarmPrefs.get(this)
                .getBoolean("stopAdhanScreenOff", false);
        if (enabled && !screenOffReceiverRegistered) {
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenOffReceiver, filter);
            }
            screenOffReceiverRegistered = true;
        } else if (!enabled && screenOffReceiverRegistered) {
            try { unregisterReceiver(screenOffReceiver); } catch (IllegalArgumentException ignored) { }
            screenOffReceiverRegistered = false;
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL,
                "تشغيل الأذان", NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("إشعار الأذان وأدوات إيقافه");
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        channel.setSound(null, null);
        channel.enableVibration(false);
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(channel);
    }

    private Notification buildNotification(String prayer, String sound) {
        boolean showControls = AlarmPrefs.get(this)
                .getBoolean("showAdhanNotification", true);
        Intent stop = new Intent(this, AdhanPlaybackService.class).setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(this, 72, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPending = PendingIntent.getActivity(this, 73, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this).setPriority(Notification.PRIORITY_MAX);
        builder.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(preview ? "تجربة صوت الأذان" : "حان الآن موعد أذان " + (prayer == null ? "" : prayer))
                .setContentText(showControls ? "يُشغّل " + soundName(sound) : "الأذان قيد التشغيل")
                .setCategory(Notification.CATEGORY_ALARM)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setContentIntent(openPending);
        // Keep a stop action available even when optional notification details are hidden.
        builder.addAction(android.R.drawable.ic_media_pause, "إيقاف الأذان", stopPending);

        // Android 14+ may deny full-screen intents unless the user grants the special access.
        // In that case the ordinary high-priority notification remains available.
        PendingIntent fullScreen = PendingIntent.getActivity(this, 74,
                new Intent(this, AdhanAlertActivity.class)
                        .putExtra(PrayerAlarmScheduler.EXTRA_NAME, prayer)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        NotificationManager notificationManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        boolean canUseFullScreen = Build.VERSION.SDK_INT < 34
                || (notificationManager != null && notificationManager.canUseFullScreenIntent());
        if (!preview && canUseFullScreen) builder.setFullScreenIntent(fullScreen, true);
        return builder.build();
    }

    private boolean requestAudioFocus() {
        if (audioManager == null) {
            Log.e(TAG, "AudioManager unavailable");
            return false;
        }
        AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
        final long requestGeneration = ++audioFocusRequestGeneration;
        AudioManager.OnAudioFocusChangeListener requestListener = change -> {
            if (requestGeneration != audioFocusRequestGeneration) {
                Log.d(TAG, "Ignoring stale audio-focus callback from request " + requestGeneration);
                return;
            }
            handleAudioFocusChange(change);
        };
        activeFocusListener = requestListener;
        int result;
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest = new AudioFocusRequest.Builder(adhanAudioFocusGainType(preview))
                    .setAudioAttributes(attributes)
                    .setOnAudioFocusChangeListener(requestListener, handler)
                    .setWillPauseWhenDucked(true).build();
            result = audioManager.requestAudioFocus(focusRequest);
        } else {
            result = audioManager.requestAudioFocus(requestListener, AudioManager.STREAM_ALARM,
                    adhanAudioFocusGainType(preview));
        }
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        if (!hasAudioFocus) Log.w(TAG, "Audio focus request denied: " + result);
        return hasAudioFocus;
    }

    private void abandonAudioFocus() {
        // A transient loss clears hasAudioFocus, but the request still exists and
        // must be abandoned so this service cannot receive a stale later gain.
        AudioManager.OnAudioFocusChangeListener previousListener = activeFocusListener;
        // Invalidate callbacks already queued by the previous request before a replacement starts.
        audioFocusRequestGeneration++;
        if (audioManager != null) {
            if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            } else if (Build.VERSION.SDK_INT < 26 && previousListener != null) {
                audioManager.abandonAudioFocus(previousListener);
            }
        }
        hasAudioFocus = false;
        focusRequest = null;
        activeFocusListener = null;
    }

    private void playAdhan(String sound, String prayerKey) {
        // Prepare the recording before taking focus so a missing/corrupt asset or
        // preparation timeout cannot cause another app to lose audio permanently.
        releasePlayer();
        try {
            AssetFileDescriptor audio = openAdhanAsset(sound, prayerKey);
            activeAudioDescriptor = audio;
            MediaPlayer created = new MediaPlayer();
            player = created;
            created.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
            float adhanVolume = clampAdhanVolume(AlarmPrefs.get(this).getFloat("adhanVolume", 1.0f));
            created.setVolume(adhanVolume, adhanVolume);
            created.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
            created.setDataSource(audio.getFileDescriptor(), audio.getStartOffset(), audio.getLength());
            created.setOnPreparedListener(mp -> {
                if (player != mp) return;
                handler.removeCallbacks(preparationTimeout);
                preparingPlayer = null;
                preparationStartedAt = 0L;
                closeAudioDescriptor();
                playerPrepared = true;
                if (!requestAudioFocus()) {
                    String detail = "Audio focus was not granted after MediaPlayer preparation";
                    notifyPlaybackFailure("audio-focus-denied",
                            "تعذّر الحصول على أولوية الصوت لتشغيل الأذان.");
                    stopPlayback("audio-focus-denied", detail);
                    return;
                }
                startPreparedPlayer(mp);
            });
            created.setOnCompletionListener(mp -> {
                handler.removeCallbacks(preparationTimeout);
                if (preparingPlayer == mp) preparingPlayer = null;
                preparationStartedAt = 0L;
                clearAudioFocusRecovery();
                recordTerminalPlaybackState("completed",
                        playbackPositionDetail(mp, "MediaPlayer completed"));
                stopSelf();
            });
            created.setOnErrorListener((mp, what, extra) -> {
                handler.removeCallbacks(preparationTimeout);
                if (preparingPlayer == mp) preparingPlayer = null;
                preparationStartedAt = 0L;
                clearAudioFocusRecovery();
                String detail = "what=" + what + ", extra=" + extra + "; "
                        + playbackPositionDetail(mp, "MediaPlayer error");
                Log.e(TAG, "MediaPlayer error " + detail);
                notifyPlaybackFailure("media-player-error", "حدث خطأ أثناء تشغيل ملف الأذان.");
                stopPlayback("media-player-error", detail);
                return true;
            });
            preparingPlayer = created;
            preparationStartedAt = android.os.SystemClock.uptimeMillis();
            handler.removeCallbacks(preparationTimeout);
            handler.postDelayed(preparationTimeout, PREPARE_TIMEOUT_MS);
            created.prepareAsync();
        } catch (Exception error) {
            handler.removeCallbacks(preparationTimeout);
            preparingPlayer = null;
            preparationStartedAt = 0L;
            closeAudioDescriptor();
            Log.e(TAG, "Could not prepare adhan asset: " + sound + "/" + prayerKey, error);
            notifyPlaybackFailure("asset-or-prepare-error", "تعذّر فتح أو تجهيز ملف الأذان المحدد.");
            stopPlayback("asset-or-prepare-error", error.toString());
        }
    }

    private void startPreparedPlayer(MediaPlayer prepared) {
        try {
            prepared.start();
            playbackStarted = true;
            playing = true;
            playbackStartedAtWallTime = System.currentTimeMillis();
            playbackStartedAtElapsedRealtime = android.os.SystemClock.elapsedRealtime();
            recordPlaybackState("playing",
                    playbackPositionDetail(prepared, "MediaPlayer.start() succeeded"));
            Log.i(TAG, "Adhan playback started: " + currentSound + "/" + currentPrayerKey);
            startFaceDownSensorIfEnabled();
        } catch (IllegalStateException error) {
            Log.e(TAG, "MediaPlayer could not start", error);
            notifyPlaybackFailure("playback-start-error", "تعذّر بدء تشغيل ملف الأذان.");
            stopPlayback("playback-start-error", error.toString());
        }
    }

    private void notifyPlaybackFailure(String state, String message) {
        if (preview) return;
        PrayerAlarmReceiver.showAdhanFailure(this, state, prayerName,
                currentPrayerKey, message);
    }

    private void closeAudioDescriptor() {
        AssetFileDescriptor descriptor = activeAudioDescriptor;
        activeAudioDescriptor = null;
        if (descriptor != null) {
            try { descriptor.close(); }
            catch (Exception error) { Log.w(TAG, "Could not close adhan asset descriptor", error); }
        }
    }

    private void startFaceDownSensorIfEnabled() {
        if (sensorManager == null) return;
        sensorManager.unregisterListener(this);
        handler.removeCallbacks(stopIfStillFaceDown);
        faceDownStopPending = false;
        boolean enabled = AlarmPrefs.get(this)
                .getBoolean("stopAdhanFaceDown", false);
        if (enabled && faceDownSensor != null) {
            sensorManager.registerListener(this, faceDownSensor, SensorManager.SENSOR_DELAY_GAME);
        }
    }

    static boolean isFaceDown(float x, float y, float z) {
        double magnitude = Math.sqrt(x * x + y * y + z * z);
        return magnitude >= 6.5 && magnitude <= 12.5 && z <= -6.0f;
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.values.length < 3) return;
        if (isFaceDown(event.values[0], event.values[1], event.values[2])) {
            if (!faceDownStopPending) {
                faceDownStopPending = true;
                handler.postDelayed(stopIfStillFaceDown, 800L);
            }
        } else {
            handler.removeCallbacks(stopIfStillFaceDown);
            faceDownStopPending = false;
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    private boolean isAllowedSound(String sound) {
        return "classic".equals(sound) || "aqib".equals(sound) || "short".equals(sound)
                || "azemmour".equals(sound) || "makkah".equals(sound) || "doha".equals(sound)
                || "quseir".equals(sound);
    }

    private AssetFileDescriptor openAdhanAsset(String sound, String prayerKey) throws Exception {
        String selectedAsset = soundAsset(sound, prayerKey);
        try {
            return getAssets().openFd(selectedAsset);
        } catch (Exception missingSelectedRecording) {
            // Keep playback compatible with older or incomplete packages that do not
            // contain the selected prayer-specific Doha recording.
            String fajrFallback = "Adhan_Doha_Qatar_01_Fajr_Adhan.mp3";
            if (!"doha".equals(sound) || fajrFallback.equals(selectedAsset)) {
                throw missingSelectedRecording;
            }
            return getAssets().openFd(fajrFallback);
        }
    }

    private String soundAsset(String sound, String prayerKey) {
        if ("doha".equals(sound)) {
            if ("fajr".equals(prayerKey)) return "Adhan_Doha_Qatar_01_Fajr_Adhan.mp3";
            if ("dhuhr".equals(prayerKey)) return "Adhan_Doha_Qatar_02_Dhuhr_Adhan.mp3";
            if ("asr".equals(prayerKey)) return "Adhan_Doha_Qatar_03_Asr_Adhan.mp3";
            if ("maghrib".equals(prayerKey)) return "Adhan_Doha_Qatar_04_Maghrib_Adhan.mp3";
            if ("isha".equals(prayerKey)) return "Adhan_Doha_Qatar_05_Isha_Adhan.mp3";
            return "Adhan_Doha_Qatar_01_Fajr_Adhan.mp3";
        }
        if ("aqib".equals(sound)) return "adhan-aqib.mp3";
        if ("short".equals(sound)) return "adhan-short.ogg";
        if ("azemmour".equals(sound)) return "adhan-azemmour.mp3";
        if ("makkah".equals(sound)) return "adhan-makkah.mp3";
        if ("quseir".equals(sound)) return "adhan-quseir.mp3";
        return "adhan.ogg";
    }

    private String soundName(String sound) {
        if ("aqib".equals(sound)) return "أذان عقيب عزيز";
        if ("short".equals(sound)) return "الأذان المختصر";
        if ("azemmour".equals(sound)) return "أذان أزمور، المغرب";
        if ("makkah".equals(sound)) return "أذان مكة";
        if ("quseir".equals(sound)) return "أذان القصير، البحر الأحمر";
        if ("doha".equals(sound)) return "أذان الدوحة، قطر";
        return "الأذان الكامل";
    }

    private void recordPlaybackState(String state, String detail) {
        if (preview) return;
        AlarmPrefs.get(this).edit()
                .putLong("lastAdhanPlaybackEventAt", System.currentTimeMillis())
                .putString("lastAdhanPlaybackState", state == null ? "" : state)
                .putString("lastAdhanPlaybackDetail", detail == null ? "" : detail)
                .putString("lastAdhanPlaybackPrayer", currentPrayerKey == null ? "" : currentPrayerKey)
                .putString("lastAdhanPlaybackSound", currentSound == null ? "" : currentSound)
                .putLong("lastAdhanPlaybackStartedAt", playbackStartedAtWallTime)
                .apply();
    }

    private void recordTerminalPlaybackState(String state, String detail) {
        if (terminalPlaybackStateRecorded) return;
        terminalPlaybackStateRecorded = true;
        recordPlaybackState(state, detail);
    }

    private void stopPlayback(String reason, String detail) {
        recordTerminalPlaybackState(reason, detail);
        releasePlayer();
        stopSelf();
    }

    private void stopPlayback(String reason, String detail, int startId) {
        recordTerminalPlaybackState(reason, detail);
        releasePlayer();
        stopSelf(startId);
    }

    private void clearAudioFocusRecovery() {
        handler.removeCallbacks(audioFocusRecoveryTimeout);
        if (audioFocusRecoveryWakeLock != null && audioFocusRecoveryWakeLock.isHeld()) {
            audioFocusRecoveryWakeLock.release();
        }
        pausedForAudioFocus = false;
        audioFocusLostAt = 0L;
    }

    private void releasePlayer() {
        handler.removeCallbacks(preparationTimeout);
        clearAudioFocusRecovery();
        preparingPlayer = null;
        preparationStartedAt = 0L;
        playerPrepared = false;
        playbackStarted = false;
        if (sensorManager != null) sensorManager.unregisterListener(this);
        handler.removeCallbacks(stopIfStillFaceDown);
        faceDownStopPending = false;
        if (player != null) {
            try { player.setOnPreparedListener(null); player.setOnCompletionListener(null); player.setOnErrorListener(null); } catch (Exception ignored) { }
            try { player.release(); } catch (Exception ignored) { }
            player = null;
        }
        closeAudioDescriptor();
        playing = false;
        abandonAudioFocus();
    }

    @Override
    public void onDestroy() {
        if (!terminalPlaybackStateRecorded) {
            long elapsed = playbackStartedAtElapsedRealtime > 0L
                    ? Math.max(0L, android.os.SystemClock.elapsedRealtime() - playbackStartedAtElapsedRealtime) : -1L;
            long duration = -1L;
            if (player != null) {
                try { duration = player.getDuration(); } catch (RuntimeException ignored) { }
            }
            String terminalState = isSuspiciouslyShortPlayback(elapsed, duration)
                    ? "service-destroyed-early" : "service-destroyed";
            recordTerminalPlaybackState(terminalState,
                    playbackPositionDetail(player,
                            "Service destroyed without a previously recorded stop/completion reason"));
        }
        if (screenOffReceiverRegistered) {
            try { unregisterReceiver(screenOffReceiver); } catch (IllegalArgumentException ignored) { }
            screenOffReceiverRegistered = false;
        }
        releasePlayer();
        playbackActive = false;
        sendBroadcast(new Intent(ACTION_FINISHED).setPackage(getPackageName()));
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
