package app.nooraliman;

import android.content.Context;
import android.content.SharedPreferences;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Calendar;
import java.util.TimeZone;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class DhikrAlarmSchedulerTest {
    @Test public void keepsUnchangedPendingDhikrAlarm() {
        assertTrue(DhikrAlarmScheduler.shouldKeepScheduled(
                true, 1_100_000L, 1_000_000L, true));
    }

    @Test public void rebuildsWhenDhikrSettingsChange() {
        assertFalse(DhikrAlarmScheduler.shouldKeepScheduled(
                false, 1_100_000L, 1_000_000L, true));
    }

    @Test public void keepsDueLegacyDeliveryEvidenceWithinDozeGrace() {
        long now = 10_000_000L;
        assertTrue(DhikrAlarmScheduler.shouldMigrateLegacySchedule(
                true, now - 5 * 60_000L, now, now + 15 * 60_000L, true));
        assertFalse(DhikrAlarmScheduler.shouldMigrateLegacySchedule(
                true, now - 91 * 60_000L, now, now + 15 * 60_000L, true));
    }

    @Test public void migratesLegacyAlarmWhenItMatchesCorrectedNextOccurrence() {
        long now = 10_000_000L;
        long next = now + 15 * 60_000L;
        assertTrue(DhikrAlarmScheduler.shouldMigrateLegacySchedule(
                true, next, now, next, true));
    }

    @Test public void obsoleteCadenceAlarmCannotPlayAfterSettingsChange() {
        assertFalse(DhikrAlarmScheduler.shouldPlayScheduledOccurrence(true, true, false));
    }

    @Test public void currentOrMatchingLegacyAlarmCanPlayInsideTheCurrentWindow() {
        assertTrue(DhikrAlarmScheduler.shouldPlayScheduledOccurrence(true, true, true));
        assertFalse(DhikrAlarmScheduler.shouldPlayScheduledOccurrence(false, true, true));
        assertFalse(DhikrAlarmScheduler.shouldPlayScheduledOccurrence(true, false, true));
    }

    @Test public void deliveredCurrentSignatureMatchesCurrentSettings() {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = context.getSharedPreferences(
                "dhikr_current_signature_test", Context.MODE_PRIVATE);
        prefs.edit().clear().putInt("dhikrEvery", 15)
                .putString("dhikrFrom", "06:00").putString("dhikrTo", "22:00").commit();
        assertTrue(DhikrAlarmScheduler.isScheduleCompatible(
                DhikrAlarmScheduler.scheduleSignature(prefs), prefs));
    }

    @Test public void deliveredSignatureIsRejectedAfterCadenceChanges() {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = context.getSharedPreferences(
                "dhikr_changed_signature_test", Context.MODE_PRIVATE);
        prefs.edit().clear().putInt("dhikrEvery", 15)
                .putString("dhikrFrom", "06:00").putString("dhikrTo", "22:00").commit();
        String delivered = DhikrAlarmScheduler.scheduleSignature(prefs);
        prefs.edit().putInt("dhikrEvery", 30).commit();
        assertFalse(DhikrAlarmScheduler.isScheduleCompatible(delivered, prefs));
    }

    @Test public void matchingLegacySignatureRemainsCompatibleUntilSettingsChange() {
        TimeZone previous = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            Context context = RuntimeEnvironment.getApplication();
            SharedPreferences prefs = context.getSharedPreferences(
                    "dhikr_legacy_signature_test", Context.MODE_PRIVATE);
            prefs.edit().clear().putInt("dhikrEvery", 15)
                    .putString("dhikrFrom", "06:00").putString("dhikrTo", "22:00").commit();
            assertTrue(DhikrAlarmScheduler.isScheduleCompatible(
                    "15|06:00|22:00|UTC", prefs));
            prefs.edit().putString("dhikrTo", "21:00").commit();
            assertFalse(DhikrAlarmScheduler.isScheduleCompatible(
                    "15|06:00|22:00|UTC", prefs));
        } finally {
            TimeZone.setDefault(previous);
        }
    }

    @Test public void dispatchedAlarmMustMatchTheCurrentDeliveryIdentity() {
        assertTrue(DhikrAlarmScheduler.isDeliveryIdentityValid(950_000L, 950_000L, false));
        assertFalse(DhikrAlarmScheduler.isDeliveryIdentityValid(950_000L, 1_100_000L, false));
        assertFalse(DhikrAlarmScheduler.isDeliveryIdentityValid(0L, 950_000L, false));
    }

    @Test public void queuedOldDeliveryCannotConsumeReplacementScheduleMetadata() {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = context.getSharedPreferences(
                "dhikr_queued_delivery_identity_test", Context.MODE_PRIVATE);
        prefs.edit().clear().putInt("dhikrEvery", 30)
                .putString("dhikrFrom", "06:00").putString("dhikrTo", "22:00").commit();
        String currentSignature = DhikrAlarmScheduler.scheduleSignature(prefs);

        assertFalse(DhikrAlarmScheduler.isCurrentDelivery(
                currentSignature, prefs, 950_000L, 1_100_000L));
        assertTrue(DhikrAlarmScheduler.isCurrentDelivery(
                currentSignature, prefs, 1_100_000L, 1_100_000L));
    }

    @Test public void legacyBroadcastWithoutExtrasRequiresMatchingLegacySignature() {
        assertTrue(DhikrAlarmScheduler.isDeliveryIdentityValid(0L, 950_000L, true));
        assertFalse(DhikrAlarmScheduler.isDeliveryIdentityValid(0L, 0L, true));
        assertFalse(DhikrAlarmScheduler.isDeliveryIdentityValid(0L, 950_000L, false));
    }

    @Test public void missingDeliveredSignatureIsNotCompatible() {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = context.getSharedPreferences(
                "dhikr_missing_signature_test", Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        assertFalse(DhikrAlarmScheduler.isScheduleCompatible("", prefs));
        assertFalse(DhikrAlarmScheduler.isScheduleCompatible(null, prefs));
    }

    @Test public void rebuildsLegacyOvernightAlarmThatSkipsTonight() {
        long now = 10_000_000L;
        long tonight = now + 10 * 60 * 60_000L;
        long tomorrow = tonight + 24 * 60 * 60_000L;
        assertFalse(DhikrAlarmScheduler.shouldMigrateLegacySchedule(
                true, tomorrow, now, tonight, true));
    }

    @Test public void doesNotMigrateLegacyAlarmWhenSettingsChangedOrPendingIntentMissing() {
        long now = 10_000_000L;
        assertFalse(DhikrAlarmScheduler.shouldMigrateLegacySchedule(
                false, now + 15 * 60_000L, now, now + 15 * 60_000L, true));
        assertFalse(DhikrAlarmScheduler.shouldMigrateLegacySchedule(
                true, now + 15 * 60_000L, now, now + 15 * 60_000L, false));
    }

    @Test public void rebuildsWhenPendingIntentIsMissing() {
        assertFalse(DhikrAlarmScheduler.shouldKeepScheduled(
                true, 1_100_000L, 1_000_000L, false));
    }

    @Test public void keepsRecentlyDueAlarmToAvoidCancellingAtDeliveryBoundary() {
        assertTrue(DhikrAlarmScheduler.shouldKeepScheduled(
                true, 950_000L, 1_000_000L, true));
    }

    @Test public void retainsDueAlarmSignatureWhenReplacementFailsWithinDozeGrace() {
        assertTrue(DhikrAlarmScheduler.shouldRetainPendingOccurrence(
                true, 950_000L, 950_000L, 1_000_000L, "v2|15|06:00|22:00|UTC"));
    }

    @Test public void retainsDeliveryEvidenceAfterTimestampWasClearedForRetry() {
        assertTrue(DhikrAlarmScheduler.shouldRetainPendingOccurrence(
                true, 0L, 950_000L, 1_000_000L, "15|06:00|22:00|UTC"));
    }

    @Test public void doesNotRetainMissingOrExpiredPendingOccurrenceEvidence() {
        long now = 10_000_000L;
        assertFalse(DhikrAlarmScheduler.shouldRetainPendingOccurrence(
                false, now, now, now, "v2|15|06:00|22:00|UTC"));
        assertFalse(DhikrAlarmScheduler.shouldRetainPendingOccurrence(
                true, now - 90 * 60_000L - 1L, now - 90 * 60_000L - 1L,
                now, "v2|15|06:00|22:00|UTC"));
        assertFalse(DhikrAlarmScheduler.shouldRetainPendingOccurrence(
                true, now, now, now, ""));
    }

    @Test public void keepsInexactDhikrAlarmWithinExtendedDozeDeliveryWindow() {
        assertTrue(DhikrAlarmScheduler.shouldKeepScheduled(
                true, 5_000_000L, 10_000_000L, true));
    }

    @Test public void rebuildsAnAlarmThatIsStaleBeyondNinetyMinuteGrace() {
        assertFalse(DhikrAlarmScheduler.shouldKeepScheduled(
                true, 1_000_000L, 7_000_001L, true));
    }

    @Test public void doesNotKeepMissingOrInvalidScheduleTimestamp() {
        assertFalse(DhikrAlarmScheduler.shouldKeepScheduled(
                true, 0L, 1_000_000L, true));
    }
    @Test public void equalStartAndEndMeansAllDayForEveryMinute() {
        for (int minute = 0; minute < 24 * 60; minute++) {
            assertTrue("minute " + minute, DhikrAlarmScheduler.inside(minute, 360, 360));
        }
    }

    @Test public void delayedDeliveryKeepsTheOriginalIntervalGrid() {
        TimeZone previous = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            Context context = RuntimeEnvironment.getApplication();
            SharedPreferences prefs = context.getSharedPreferences(
                    "dhikr_scheduler_test", Context.MODE_PRIVATE);
            prefs.edit().clear().putInt("dhikrEvery", 15)
                    .putString("dhikrFrom", "06:00").putString("dhikrTo", "22:00").commit();

            Calendar now = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            now.clear();
            now.set(2026, Calendar.NOVEMBER, 22, 6, 19, 0);
            Calendar expected = (Calendar) now.clone();
            expected.set(Calendar.MINUTE, 30);
            assertEquals(expected.getTimeInMillis(),
                    DhikrAlarmScheduler.nextAt(now.getTimeInMillis(), prefs));
        } finally {
            TimeZone.setDefault(previous);
        }
    }

    @Test public void overnightWindowContinuesAcrossMidnight() {
        TimeZone previous = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            Context context = RuntimeEnvironment.getApplication();
            SharedPreferences prefs = context.getSharedPreferences(
                    "dhikr_overnight_test", Context.MODE_PRIVATE);
            prefs.edit().clear().putInt("dhikrEvery", 15)
                    .putString("dhikrFrom", "22:00").putString("dhikrTo", "06:00").commit();

            Calendar now = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            now.clear();
            now.set(2026, Calendar.NOVEMBER, 23, 5, 50, 0);
            Calendar expected = (Calendar) now.clone();
            expected.set(Calendar.HOUR_OF_DAY, 6);
            expected.set(Calendar.MINUTE, 0);
            assertEquals(expected.getTimeInMillis(),
                    DhikrAlarmScheduler.nextAt(now.getTimeInMillis(), prefs));
        } finally {
            TimeZone.setDefault(previous);
        }
    }

    // Regression: after the last overnight dhikr (06:00), the next one must be
    // tonight at 22:00, not tomorrow night (which skipped every other night).
    @Test public void overnightWindowResumesTheSameEveningAfterItEnds() {
        assertOvernightNext(2026, Calendar.NOVEMBER, 23, 6, 0,
                2026, Calendar.NOVEMBER, 23, 22, 0);
    }

    @Test public void overnightWindowDuringDaytimeGapStartsTonight() {
        assertOvernightNext(2026, Calendar.NOVEMBER, 23, 12, 0,
                2026, Calendar.NOVEMBER, 23, 22, 0);
    }

    @Test public void daytimeWindowAfterItEndsStartsTomorrow() {
        TimeZone previous = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            SharedPreferences prefs = RuntimeEnvironment.getApplication().getSharedPreferences(
                    "dhikr_day_after_end_test", Context.MODE_PRIVATE);
            prefs.edit().clear().putInt("dhikrEvery", 15)
                    .putString("dhikrFrom", "06:00").putString("dhikrTo", "22:00").commit();
            Calendar now = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            now.clear();
            now.set(2026, Calendar.NOVEMBER, 23, 22, 5, 0);
            Calendar expected = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            expected.clear();
            expected.set(2026, Calendar.NOVEMBER, 24, 6, 0, 0);
            assertEquals(expected.getTimeInMillis(),
                    DhikrAlarmScheduler.nextAt(now.getTimeInMillis(), prefs));
        } finally {
            TimeZone.setDefault(previous);
        }
    }

    private static void assertOvernightNext(int y, int mo, int d, int h, int mi,
                                            int ey, int emo, int ed, int eh, int emi) {
        TimeZone previous = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            SharedPreferences prefs = RuntimeEnvironment.getApplication().getSharedPreferences(
                    "dhikr_overnight_gap_test", Context.MODE_PRIVATE);
            prefs.edit().clear().putInt("dhikrEvery", 15)
                    .putString("dhikrFrom", "22:00").putString("dhikrTo", "06:00").commit();
            Calendar now = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            now.clear();
            now.set(y, mo, d, h, mi, 0);
            Calendar expected = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            expected.clear();
            expected.set(ey, emo, ed, eh, emi, 0);
            assertEquals(expected.getTimeInMillis(),
                    DhikrAlarmScheduler.nextAt(now.getTimeInMillis(), prefs));
        } finally {
            TimeZone.setDefault(previous);
        }
    }

}
