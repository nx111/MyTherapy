package medichine.mediacationalert.mytherapy.activity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import medichine.mediacationalert.mytherapy.companion.CompanionLink;
import medichine.mediacationalert.mytherapy.utils.Prefs;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 31, shadows = SimultaneousRemindersSwitchTest.TestLink.class)
public class SimultaneousRemindersSwitchTest {
    @Implements(value = CompanionLink.class, isInAndroidSdk = false)
    public static class TestLink {
        static String pair;
        static final LinkedBlockingQueue<JSONObject> snapshots = new LinkedBlockingQueue<>();

        @Implementation public static boolean isConfirmed(Context context) { return !pair.isEmpty(); }
        @Implementation public static String pairId(Context context) { return pair; }
        @Implementation public static int accountId(Context context) { return 1; }
        @Implementation public static boolean sendIfPaired(Context context, String pair, String type,
                                                           JSONObject snapshot) {
            snapshots.add(snapshot);
            return true;
        }
    }

    private Context context;
    private SimultaneousRemindersSwitch setting;

    @Before public void setUp() {
        TestLink.pair = "";
        TestLink.snapshots.clear();
        context = RuntimeEnvironment.getApplication();
        setting = new SimultaneousRemindersSwitch(context);
    }

    @Test public void onlyAConfirmedBindingPermitsEditing() {
        assertTrue(setting.isChecked());
        assertFalse(setting.isEnabled());
        setting.performClick();
        assertTrue(new Prefs(context).getSimultaneousReminders());

        TestLink.pair = "binding";
        setting.updateBinding();
        assertTrue(setting.isEnabled());

        TestLink.pair = "";
        setting.performClick(); // Binding was removed before the UI received its broadcast.
        assertFalse(setting.isEnabled());
        assertTrue(setting.isChecked());
        assertTrue(new Prefs(context).getSimultaneousReminders());
    }

    @Test public void boundOfflineEditsSurviveReopeningAndPublishTheLatestValue() throws Exception {
        TestLink.pair = "binding";
        setting.updateBinding();
        setting.performClick();
        assertPublishedValue(false);

        SimultaneousRemindersSwitch reopened = new SimultaneousRemindersSwitch(context);
        assertTrue(reopened.isEnabled());
        assertFalse(reopened.isChecked());
        reopened.performClick();
        assertPublishedValue(true);
        assertTrue(new Prefs(context).getSimultaneousReminders());
    }

    private static void assertPublishedValue(boolean enabled) throws Exception {
        JSONObject snapshot = TestLink.snapshots.poll(5, TimeUnit.SECONDS);
        assertNotNull(snapshot);
        assertEquals(Boolean.valueOf(enabled), snapshot.get(CompanionLink.SIMULTANEOUS_REMINDERS));
    }
}
