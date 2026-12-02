package medichine.mediacationalert.mytherapy.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;

import org.junit.Test;

public class ReminderScheduleTest {
    @Test public void bothDevicesUseLocalWallTimeAfterTimeZoneChange() {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
            long shanghai = ReminderSchedule.parseScheduledAt("8/3/2026 8:00").getTimeInMillis();
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
            Calendar newYork = ReminderSchedule.parseScheduledAt("8/3/2026 8:00");
            assertEquals(12L * 3600000, newYork.getTimeInMillis() - shanghai);
            assertEquals("8/3/2026 8:00", ReminderSchedule.format(newYork));

            Reminder plan = new Reminder(7, "A", "1/3/2026", "8:00", "true", "1", "Week",
                    "true", 1, "pill", "", Reminder.NO_END_DATE, "20:00,8:00");
            assertTrue(ReminderSchedule.hasOccurrenceAt(plan, "8/3/2026 8:00"));
            List<Calendar> doses = ReminderSchedule.occurrencesBetween(plan,
                    newYork.getTimeInMillis(), newYork.getTimeInMillis() + 12L * 3600000);
            assertEquals(2, doses.size());
            assertEquals("8/3/2026 8:00",
                    ReminderSchedule.format(ReminderSchedule.nextOccurrenceAfter(plan, newYork.getTimeInMillis())));
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test public void offlineReviewUsesTheTapTime() {
        long planned = 1_800_000_000_000L;
        assertEquals(planned, ReminderSchedule.reviewDueAtMillis(planned, planned - 60000));
        assertEquals(planned + 22 * 60000, ReminderSchedule.reviewDueAtMillis(planned, planned + 2 * 60000));
    }
}
