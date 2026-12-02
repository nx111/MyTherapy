package medichine.mediacationalert.mytherapy.companion;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.database.Cursor;
import android.util.Base64;

import com.google.android.gms.wearable.MessageEvent;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.nio.charset.StandardCharsets;
import java.util.Calendar;

import medichine.mediacationalert.mytherapy.utils.Reminder;
import medichine.mediacationalert.mytherapy.utils.ReminderDatabase;
import medichine.mediacationalert.mytherapy.utils.ReminderSchedule;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 31)
public class PhonePairingTest {
    @Test public void watchPullAfterPairingGetsOnlyTheBoundAccountsPlans() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        int boundAccount;
        try (ReminderDatabase db = new ReminderDatabase(app)) {
            boundAccount = db.getCurrentAccountId();
            String today = ReminderSchedule.formatDate(Calendar.getInstance());
            db.addReminder(new Reminder("Bound plan", today, "8:00", "false", "1", "Day", "true"));
            db.setCurrentAccountId(db.addAccount("Another profile"));
            db.addReminder(new Reminder("Other plan", today, "9:00", "false", "1", "Day", "true"));
        }
        PhoneCompanionService service = Robolectric.buildService(PhoneCompanionService.class).create().get();
        CompanionLink.requestPair(app, "watch-7", "Galaxy Watch7", boundAccount, "Bound account");
        String pair = CompanionLink.pendingId(app);
        String code = CompanionLink.pendingCode(app);
        assertTrue(code.matches("[0-9]{6}"));
        deliver(service, "watch-7", new JSONObject().put("op", "accept").put("id", pair).put("code", code));
        deliver(service, "watch-7", new JSONObject().put("op", "bound").put("id", pair));
        assertEquals(pair, CompanionLink.pairId(app));

        JSONObject pull = new JSONObject().put("op", "data").put("id", pair).put("seq", 1)
                .put("type", "pull").put("part", 0).put("count", 1)
                .put("body", Base64.encodeToString("{}".getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
        try (LinkStore store = new LinkStore(app, "companion-v1.db")) {
            deliver(service, "another-watch", pull);
            assertEquals(0, store.number("received"));
            deliver(service, "watch-7", pull);
            assertEquals(1, store.number("received"));
            try (Cursor c = store.read("SELECT body FROM outbox WHERE type='snapshot' ORDER BY seq DESC LIMIT 1")) {
                assertTrue(c.moveToFirst());
                JSONObject snapshot = new JSONObject(new String(c.getBlob(0), StandardCharsets.UTF_8));
                JSONArray plans = snapshot.getJSONArray("plans");
                assertEquals(1, plans.length());
                assertEquals("Bound plan", plans.getJSONObject(0).getString("title"));
            }
        } finally {
            service.onDestroy();
        }
    }

    private static void deliver(PhoneCompanionService service, String node, JSONObject frame) {
        service.onMessageReceived(new MessageEvent() {
            @Override public int getRequestId() { return 1; }
            @Override public String getSourceNodeId() { return node; }
            @Override public String getPath() { return CompanionLink.MESSAGE_PATH; }
            @Override public byte[] getData() { return frame.toString().getBytes(StandardCharsets.UTF_8); }
        });
    }
}
