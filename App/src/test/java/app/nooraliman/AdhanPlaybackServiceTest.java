package app.nooraliman;

import org.junit.Test;
import static org.junit.Assert.*;

public class AdhanPlaybackServiceTest {
    @Test public void screenDownIsDetected() {
        assertTrue(AdhanPlaybackService.isFaceDown(0f, 0f, -9.8f));
    }
    @Test public void screenUpIsNotDetected() {
        assertFalse(AdhanPlaybackService.isFaceDown(0f, 0f, 9.8f));
    }
    @Test public void uprightIsNotDetected() {
        assertFalse(AdhanPlaybackService.isFaceDown(9.8f, 0f, 0f));
    }
    @Test public void mediaPreparationTimesOutAtTwentySeconds() {
        assertFalse(AdhanPlaybackService.isPreparationTimedOut(1_000L, 20_999L));
        assertTrue(AdhanPlaybackService.isPreparationTimedOut(1_000L, 21_000L));
    }

    @Test public void adhanVolumeIsClampedToSupportedRange() {
        assertEquals(0.0f, AdhanPlaybackService.clampAdhanVolume(-0.5f), 0.0f);
        assertEquals(1.0f, AdhanPlaybackService.clampAdhanVolume(1.5f), 0.0f);
        assertEquals(0.35f, AdhanPlaybackService.clampAdhanVolume(0.35f), 0.0f);
    }

    @Test public void invalidAdhanVolumeDefaultsToFullVolume() {
        assertEquals(1.0f, AdhanPlaybackService.clampAdhanVolume(Float.NaN), 0.0f);
        assertEquals(1.0f, AdhanPlaybackService.clampAdhanVolume(Float.POSITIVE_INFINITY), 0.0f);
    }

    @Test public void invalidPreparationStartDoesNotTimeout() {
        assertFalse(AdhanPlaybackService.isPreparationTimedOut(0L, 50_000L));
        assertFalse(AdhanPlaybackService.isPreparationTimedOut(2_000L, 1_000L));
    }

    @Test public void unstableMagnitudeIsNotDetected() {
        assertFalse(AdhanPlaybackService.isFaceDown(0f, 0f, -20f));
    }

    @Test public void longFormAdhanRequestsPermanentAudioFocus() {
        assertEquals(android.media.AudioManager.AUDIOFOCUS_GAIN,
                AdhanPlaybackService.adhanAudioFocusGainType());
    }

    @Test public void adhanPreviewRequestsTransientAudioFocus() {
        assertEquals(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                AdhanPlaybackService.adhanAudioFocusGainType(true));
    }

    @Test public void transientAudioFocusLossPausesPlayback() {
        assertTrue(AdhanPlaybackService.shouldPauseForAudioFocusChange(
                android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT));
        assertTrue(AdhanPlaybackService.shouldPauseForAudioFocusChange(
                android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK));
        assertFalse(AdhanPlaybackService.shouldPauseForAudioFocusChange(
                android.media.AudioManager.AUDIOFOCUS_GAIN));
    }

    @Test public void permanentAudioFocusLossStopsPlayback() {
        assertTrue(AdhanPlaybackService.shouldStopForAudioFocusChange(
                android.media.AudioManager.AUDIOFOCUS_LOSS));
        assertFalse(AdhanPlaybackService.shouldStopForAudioFocusChange(
                android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT));
        assertFalse(AdhanPlaybackService.shouldStopForAudioFocusChange(
                android.media.AudioManager.AUDIOFOCUS_GAIN));
    }

    @Test public void focusLossRecoveryHasABoundedDiagnosticTimeout() {
        assertEquals(30_000L, AdhanPlaybackService.audioFocusRecoveryTimeoutMs());
    }

    @Test public void twoSecondShutdownIsClassifiedAsPrematureForLongAdhan() {
        assertTrue(AdhanPlaybackService.isSuspiciouslyShortPlayback(2_000L, 45_000L));
    }

    @Test public void normalPlaybackDurationIsNotClassifiedAsPremature() {
        assertFalse(AdhanPlaybackService.isSuspiciouslyShortPlayback(20_000L, 45_000L));
    }

    @Test public void unknownOrVeryShortMediaDurationIsNotMisclassified() {
        assertFalse(AdhanPlaybackService.isSuspiciouslyShortPlayback(2_000L, -1L));
        assertFalse(AdhanPlaybackService.isSuspiciouslyShortPlayback(2_000L, 4_000L));
    }
}
