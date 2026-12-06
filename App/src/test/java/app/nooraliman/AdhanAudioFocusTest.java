package app.nooraliman;

import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Looper;
import android.os.PowerManager;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.shadows.ShadowSensor;
import org.robolectric.shadows.ShadowSensorManager;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;

import static android.media.AudioManager.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class AdhanAudioFocusTest {
    private ServiceController<AdhanPlaybackService> controller;
    private AdhanPlaybackService service;
    private ShadowSensorManager sensors;
    private MediaPlayer player;
    private PowerManager.WakeLock recoveryWakeLock;
    private AudioManager.OnAudioFocusChangeListener focus;

    @Before public void startPreparing() {
        ShadowMediaPlayer.setMediaInfoProvider(source -> new ShadowMediaPlayer.MediaInfo(60_000, -1));
        controller = Robolectric.buildService(AdhanPlaybackService.class);
        service = controller.get();
        sensors = shadowOf(service.getSystemService(SensorManager.class));
        sensors.addSensor(ShadowSensor.newInstance(Sensor.TYPE_GRAVITY));
        controller.create();
        AlarmPrefs.get(service).edit().putBoolean("stopAdhanFaceDown", true).apply();
        service.onStartCommand(new Intent(AdhanPlaybackService.ACTION_PLAY)
                .putExtra(PrayerAlarmScheduler.EXTRA_PREVIEW, true), 0, 1);
        player = ReflectionHelpers.getField(service, "player");
        focus = null;
        recoveryWakeLock = ReflectionHelpers.getField(service, "audioFocusRecoveryWakeLock");
        assertNotNull(player);
        assertFalse(recoveryWakeLock.isHeld());
    }

    @After public void destroy() {
        if (controller != null) controller.destroy();
    }

    @Test public void staleLossFromReplacedAudioFocusRequestIsIgnored() {
        shadowOf(player).invokePreparedListener();
        AudioManager.OnAudioFocusChangeListener previous = focus =
                ReflectionHelpers.getField(service, "activeFocusListener");
        assertNotNull(previous);

        service.onStartCommand(new Intent(AdhanPlaybackService.ACTION_PLAY)
                .putExtra(PrayerAlarmScheduler.EXTRA_PREVIEW, true), 0, 2);
        MediaPlayer replacementPlayer = ReflectionHelpers.getField(service, "player");
        assertNotSame(player, replacementPlayer);

        previous.onAudioFocusChange(AUDIOFOCUS_LOSS_TRANSIENT);
        assertFalse(recoveryWakeLock.isHeld());
        assertFalse(ReflectionHelpers.getField(service, "pausedForAudioFocus"));

        shadowOf(replacementPlayer).invokePreparedListener();
        AudioManager.OnAudioFocusChangeListener replacement =
                ReflectionHelpers.getField(service, "activeFocusListener");
        assertNotSame(previous, replacement);

        previous.onAudioFocusChange(AUDIOFOCUS_LOSS_TRANSIENT);
        assertTrue(ReflectionHelpers.getField(service, "hasAudioFocus"));
        assertFalse(ReflectionHelpers.getField(service, "pausedForAudioFocus"));
    }

    @Test public void requestsFocusAfterPreparationAndResumesAfterTransientLoss() {
        assertNull(ReflectionHelpers.getField(service, "activeFocusListener"));
        assertFalse(ReflectionHelpers.getField(service, "hasAudioFocus"));

        shadowOf(player).invokePreparedListener();
        focus = ReflectionHelpers.getField(service, "activeFocusListener");

        assertNotNull(focus);
        assertTrue(player.isPlaying());
        assertTrue(sensors.getListeners().contains(service));
        assertFalse(recoveryWakeLock.isHeld());

        focus.onAudioFocusChange(AUDIOFOCUS_LOSS_TRANSIENT);
        assertFalse(player.isPlaying());
        assertTrue(recoveryWakeLock.isHeld());

        focus.onAudioFocusChange(AUDIOFOCUS_GAIN);

        assertTrue(player.isPlaying());
        assertTrue(sensors.getListeners().contains(service));
        assertFalse(recoveryWakeLock.isHeld());
    }

    @Test public void duplicateLossDoesNotExtendDeadlineAndLateGainCannotStartReleasedPlayer() {
        shadowOf(player).invokePreparedListener();
        focus = ReflectionHelpers.getField(service, "activeFocusListener");
        focus.onAudioFocusChange(AUDIOFOCUS_LOSS_TRANSIENT);
        advance(20);
        focus.onAudioFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
        advance(9);
        assertFalse(shadowOf(service).isStoppedBySelf());
        assertTrue(recoveryWakeLock.isHeld());

        advance(1);

        assertTrue(shadowOf(service).isStoppedBySelf());
        assertFalse(recoveryWakeLock.isHeld());
        focus.onAudioFocusChange(AUDIOFOCUS_GAIN);
        assertFalse(AdhanPlaybackService.isPlaying());
    }

    @Test public void gainCancelsOriginalDeadlineAndNextLossGetsItsOwnWindow() {
        shadowOf(player).invokePreparedListener();
        focus = ReflectionHelpers.getField(service, "activeFocusListener");
        focus.onAudioFocusChange(AUDIOFOCUS_LOSS_TRANSIENT);
        advance(20);
        focus.onAudioFocusChange(AUDIOFOCUS_GAIN);
        focus.onAudioFocusChange(AUDIOFOCUS_LOSS_TRANSIENT);
        advance(29);
        assertFalse(shadowOf(service).isStoppedBySelf());

        advance(1);

        assertTrue(shadowOf(service).isStoppedBySelf());
    }

    @Test public void destroyingServiceWhileWaitingForFocusReleasesWakeLock() {
        shadowOf(player).invokePreparedListener();
        focus = ReflectionHelpers.getField(service, "activeFocusListener");
        focus.onAudioFocusChange(AUDIOFOCUS_LOSS_TRANSIENT);
        assertTrue(recoveryWakeLock.isHeld());

        destroy();
        controller = null;

        assertFalse(recoveryWakeLock.isHeld());
    }

    private static void advance(long seconds) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds));
    }
}
