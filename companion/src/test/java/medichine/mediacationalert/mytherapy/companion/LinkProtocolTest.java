package medichine.mediacationalert.mytherapy.companion;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 31)
public class LinkProtocolTest {
    private long now = 1_700_000_000_000L;
    private Side phone, watch, replacement;
    private static final JSONObject EMPTY = new JSONObject();

    private static final class Sent {
        final String to;
        final JSONObject packet;

        Sent(String to, JSONObject packet) {
            this.to = to;
            this.packet = packet;
        }
    }

    private final class Side {
        final String node;
        final boolean isWatch;
        final List<Sent> sent = new ArrayList<>();
        final List<String> applied = new ArrayList<>();
        final List<JSONObject> bodies = new ArrayList<>();
        LinkProtocol link;
        int readyCalls;
        boolean failCommit;

        Side(String node, boolean isWatch) {
            this.node = node;
            this.isWatch = isWatch;
            restart();
        }

        void restart() {
            if (link != null) link.db.close();
            Context app = RuntimeEnvironment.getApplication();
            link = new LinkProtocol(new LinkStore(app, node + ".db"), isWatch, node);
        }

        void tx(Runnable command) {
            SQLiteDatabase db = link.db.getWritableDatabase();
            db.beginTransaction();
            try {
                command.run();
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }

        void emit(String to, JSONObject packet) {
            if (replacement == null || isWatch) {
                assertEquals(isWatch ? "phone" : "watch", to);
            }
            sent.add(new Sent(to, packet));
        }

        void tick() { tx(() -> link.tick(this::emit, now)); }
        JSONObject packet(String op) {
            return packet(op, isWatch ? "phone" : "watch");
        }

        JSONObject packet(String op, String to) {
            for (int i = 0; i < sent.size(); i++) {
                Sent frame = sent.get(i);
                if (op.equals(frame.packet.optString("op")) && to.equals(frame.to)) {
                    return sent.remove(i).packet;
                }
            }
            throw new AssertionError(node + " did not send " + op + " to " + to);
        }

        void receive(String source, JSONObject packet) throws Exception {
            long[] pending = {0, 0};
            List<JSONObject> payload = new ArrayList<>();
            link.receive(source, packet, this::emit, (type, body, seq, part) -> {
                pending[0] = seq;
                pending[1] = part;
                payload.add(body);
            }, now);
            if (payload.isEmpty() || failCommit) return;
            bodies.add(payload.get(0));
            applied.add(packet.getString("type"));
            tx(() -> link.committed(source, packet.optString("id"), pending[0], (int) pending[1], this::emit));
        }

        void ready() {
            if (link.db.number("ready") == 0) return;
            readyCalls++;
            if (isWatch) link.requestSnapshot(link.record("active").optString("id"));
            link.db.set("ready", null);
        }

        void transfer(Side other) throws Exception {
            tick();
            other.receive(node, packet("data", other.node));
            receive(other.node, other.packet("ack", node));
        }
    }

    @Before public void setUp() {
        phone = new Side("phone", false);
        watch = new Side("watch", true);
    }

    @After public void tearDown() {
        phone.link.db.close();
        watch.link.db.close();
        if (replacement != null) replacement.link.db.close();
    }

    private String offer() throws Exception {
        phone.link.request("watch", "Watch", 7, "Account", now);
        phone.tick();
        watch.receive("phone", phone.packet("offer"));
        String id = phone.link.record("pending").getString("id");
        assertEquals(id, watch.link.record("pending").getString("id"));
        assertTrue(phone.link.record("pending").getString("code").matches("[0-9]{6}"));
        assertEquals(phone.link.record("pending").getString("code"), watch.link.record("pending").getString("code"));
        return id;
    }

    private String pair() throws Exception {
        String id = offer();
        watch.link.accept(id);
        watch.tick();
        phone.receive("watch", watch.packet("accept"));
        phone.tick();
        watch.receive("phone", phone.packet("commit"));
        assertEquals(0, watch.link.db.number("ready"));
        phone.receive("watch", watch.packet("bound"));
        watch.receive("phone", phone.packet("online"));
        assertEquals(id, phone.link.record("active").getString("id"));
        assertEquals(id, watch.link.record("active").getString("id"));
        assertEquals("watch", phone.link.record("active").getString("node"));
        assertEquals("phone", watch.link.record("active").getString("node"));
        assertEquals(7, watch.link.record("active").getInt("account"));
        assertEquals("Account", watch.link.record("active").getString("name"));
        return id;
    }

    private String offerReplacement(String currentId) throws Exception {
        if (replacement == null) replacement = new Side("replacement", true);
        assertTrue(phone.link.request(replacement.node, "Replacement", 7, "Account", currentId, now));
        phone.tick();
        JSONObject offer = phone.packet("offer", replacement.node);
        replacement.receive(phone.node, offer);
        String id = offer.getString("id");
        assertNotEquals(currentId, id);
        assertEquals(id, replacement.link.record("pending").getString("id"));
        return id;
    }

    private JSONObject acceptReplacement(String candidateId) {
        replacement.link.accept(candidateId);
        replacement.tick();
        return replacement.packet("accept");
    }

    private void assertOldBindingWorks(String id, int snapshots) throws Exception {
        assertEquals(id, phone.link.record("active").getString("id"));
        assertEquals(watch.node, phone.link.record("active").getString("node"));
        assertEquals(id, watch.link.record("active").getString("id"));
        phone.link.enqueue("snapshot", LinkProtocol.object("version", snapshots));
        phone.transfer(watch);
        assertFalse(phone.sent.stream().anyMatch(frame ->
                "revoke".equals(frame.packet.optString("op")) && watch.node.equals(frame.to)));
        assertEquals(snapshots, watch.bodies.size());
        assertEquals(snapshots, watch.bodies.get(snapshots - 1).getInt("version"));
        assertEquals(0, phone.link.db.queued());
        watch.link.enqueue("action", LinkProtocol.object("at", snapshots));
        watch.transfer(phone);
        assertEquals(snapshots, phone.bodies.get(snapshots - 1).getInt("at"));
    }

    @Test public void cancelledReplacementPreservesOldBinding() throws Exception {
        String currentId = pair();
        String candidateId = offerReplacement(currentId);
        JSONObject accept = acceptReplacement(candidateId);
        phone.link.retire("pending", true, now);
        phone.tick();
        JSONObject revoke = phone.packet("revoke", replacement.node);
        assertEquals(candidateId, revoke.getString("id"));
        replacement.receive(phone.node, revoke);
        phone.receive(replacement.node, replacement.packet("revoked"));
        phone.receive(replacement.node, accept);
        assertFalse(phone.link.record("pending").has("id"));
        assertFalse(replacement.link.record("pending").has("id"));
        assertOldBindingWorks(currentId, 1);
    }

    @Test public void expiredReplacementRejectsDelayedBoundAndPreservesOldBinding() throws Exception {
        String currentId = pair();
        String candidateId = offerReplacement(currentId);
        phone.receive(replacement.node, acceptReplacement(candidateId));
        phone.tick();
        replacement.receive(phone.node, phone.packet("commit", replacement.node));
        JSONObject bound = replacement.packet("bound");

        now += LinkProtocol.TTL + 1;
        phone.receive(replacement.node, bound);
        assertFalse(phone.link.record("pending").has("id"));
        phone.tick();
        JSONObject revoke = phone.packet("revoke", replacement.node);
        assertEquals(candidateId, revoke.getString("id"));
        replacement.receive(phone.node, revoke);
        phone.receive(replacement.node, replacement.packet("revoked"));
        assertFalse(replacement.link.record("active").has("id"));
        assertOldBindingWorks(currentId, 1);
    }

    @Test public void replacementSwitchesOnlyOnBoundFromCandidateAndRevokesOldWatch() throws Exception {
        String currentId = pair();
        assertFalse(phone.link.request("replacement", "Replacement", 7, "Account", "stale-pair", now));
        assertFalse(phone.link.request(watch.node, "Watch", 7, "Account", currentId, now));
        assertFalse(phone.link.record("pending").has("id"));

        String candidateId = offerReplacement(currentId);
        JSONObject accept = acceptReplacement(candidateId);
        phone.receive(watch.node, accept);
        assertOldBindingWorks(currentId, 1);
        assertFalse(phone.sent.stream().anyMatch(frame -> "commit".equals(frame.packet.optString("op"))));

        phone.receive(replacement.node, accept);
        phone.restart();
        assertOldBindingWorks(currentId, 2);
        JSONObject commit = phone.packet("commit", replacement.node);
        assertEquals(candidateId, commit.getString("id"));
        replacement.receive(phone.node, commit);
        JSONObject bound = replacement.packet("bound");
        phone.receive(watch.node, bound);
        assertOldBindingWorks(currentId, 3);

        phone.sent.clear();
        phone.receive(replacement.node, bound);
        assertEquals(candidateId, phone.link.record("active").getString("id"));
        assertEquals(replacement.node, phone.link.record("active").getString("node"));
        assertFalse(phone.link.record("pending").has("id"));
        replacement.receive(phone.node, phone.packet("online", replacement.node));
        phone.tick();
        JSONObject revoke = phone.packet("revoke", watch.node);
        assertEquals(currentId, revoke.getString("id"));
        watch.receive(phone.node, revoke);
        phone.receive(watch.node, watch.packet("revoked"));
        assertFalse(watch.link.record("active").has("id"));

        phone.link.enqueue("snapshot", LinkProtocol.object("version", 4));
        phone.transfer(replacement);
        assertEquals(4, replacement.bodies.get(0).getInt("version"));
        assertEquals(0, phone.link.db.queued());
    }

    @Test public void firstPairPullAndOfflineReconnectKeepOrderAndDoNotLoopOnAck() throws Exception {
        String id = pair();
        phone.ready();
        watch.ready();
        watch.transfer(phone);
        assertEquals(Arrays.asList("pull"), phone.applied);

        // Offline with the first send lost, then process death on both ends.
        watch.link.reachability(false, false);
        watch.link.enqueue("action", LinkProtocol.object("at", 10));
        assertTrue(watch.link.deferInProcessRetryWhenOffline());
        watch.tick();
        watch.packet("data"); // A direct tick, including the JobService tick, still retries.
        watch.restart();
        phone.restart();
        watch.link.reachability(true, false);
        assertFalse(watch.link.deferInProcessRetryWhenOffline());
        watch.ready();
        watch.link.reachability(true, false);
        watch.ready();
        watch.link.enqueue("pull", EMPTY);
        assertEquals(2, watch.link.db.queued()); // action then one unsent pull
        watch.transfer(phone);
        watch.tick();
        JSONObject pull = watch.packet("data");
        phone.receive("watch", pull);
        phone.packet("ack"); // Lost final receipt; retry after receiver restart.
        phone.restart();
        phone.receive("watch", pull);
        watch.receive("phone", phone.packet("ack"));
        watch.receive("phone", LinkProtocol.object("op","online","id",id));
        watch.ready();
        assertEquals(2, watch.readyCalls);
        assertEquals(1, phone.readyCalls);
        assertEquals(Arrays.asList("pull","action","pull"), phone.applied);
        assertEquals(0, watch.link.db.queued());
    }

    @Test public void reconnectAndNearbyUpgradeOnlyWakeTheWatchOnce() throws Exception {
        pair();
        watch.ready();
        phone.ready();
        for (Side side : Arrays.asList(watch, phone)) {
            side.link.reachability(true, false); // First observation.
            side.ready();
            assertEquals(1, side.readyCalls);
            side.restart();
            side.link.reachability(true, false); // Duplicate after process restart.
            side.ready();
            assertEquals(1, side.readyCalls);
            side.link.reachability(true, true);
            side.ready();
            side.link.reachability(true, true);
            side.ready();
            assertEquals(side.isWatch ? 2 : 1, side.readyCalls);
            side.link.reachability(true, false);
            side.ready();
            side.link.reachability(false, false);
            side.ready();
            assertEquals(side.isWatch ? 2 : 1, side.readyCalls);
            side.link.reachability(true, false);
            side.ready();
            assertEquals(side.isWatch ? 3 : 1, side.readyCalls);
        }
    }

    @Test public void snapshotRequestsReturnTheActualOutboxSequence() throws Exception {
        assertEquals(0, watch.link.requestSnapshot("unpaired"));
        String id = pair();
        assertEquals(0, phone.link.requestSnapshot(id));
        assertEquals(0, watch.link.requestSnapshot("different-pair"));

        watch.link.enqueue("action", EMPTY);
        watch.transfer(phone);
        assertEquals(2, watch.link.requestSnapshot(id));
        assertEquals(2, watch.link.requestSnapshot(id));
        assertEquals(1, watch.link.db.queued());
        watch.tick();
        JSONObject first = watch.packet("data");
        assertEquals(2, first.getLong("seq"));
        assertEquals("e30=", first.getString("body")); // UTF-8 "{}".
        assertEquals(3, watch.link.requestSnapshot(id)); // The started row cannot be coalesced.
        assertEquals(3, watch.link.requestSnapshot(id));
        watch.link.reachability(false, false);
        watch.restart();
        assertEquals(0, watch.link.requestSnapshot(id));
        watch.link.reachability(true, false);
        watch.link.drain();
        assertEquals(0, watch.link.requestSnapshot(id));
        assertEquals(2, watch.link.db.queued());
    }

    @Test public void handshakeRetriesUntilBothSidesConfirm() throws Exception {
        String id = offer();
        watch.link.accept(id);
        watch.restart();
        watch.tick();
        phone.receive("watch", watch.packet("accept"));
        phone.restart();
        phone.tick();
        watch.receive("phone", phone.packet("commit"));
        watch.packet("bound");
        watch.restart();
        watch.tick();
        phone.receive("watch", watch.packet("bound"));
        phone.packet("online");
        assertEquals(0, watch.link.db.number("ready"));
        assertEquals(0, watch.link.requestSnapshot(id));
        watch.tick();
        phone.receive("watch", watch.packet("bound"));
        watch.receive("phone", phone.packet("online"));
        assertEquals(1, watch.link.db.number("ready"));
        assertEquals(1, phone.link.db.number("ready"));
    }

    @Test public void staleWrongSourceAndExpiredConfirmationCannotBind() throws Exception {
        String id = offer();
        watch.link.accept("old-dialog");
        watch.tick();
        assertTrue(watch.sent.isEmpty());
        watch.link.accept(id);
        watch.tick();
        JSONObject accept = watch.packet("accept");
        phone.receive("other-watch", accept);
        assertFalse(phone.link.record("active").has("id"));
        phone.receive("watch", LinkProtocol.object("op","accept","id",id,"code","wrong"));
        assertFalse(phone.link.record("active").has("id"));
        now += LinkProtocol.TTL + 1;
        phone.receive("watch", accept);
        assertFalse(phone.link.record("active").has("id"));
        phone.link.request("watch", "Watch", 8, "Next", now);
        phone.receive("watch", accept);
        assertEquals(8, phone.link.record("pending").getInt("account"));
        assertFalse(phone.link.record("active").has("id"));
    }

    @Test public void packetSlicesSurviveFailureRestartAndCannotRetarget() throws Exception {
        pair();
        char[] letters = new char[LinkStore.CHUNK + 31];
        Arrays.fill(letters, '药');
        String value = new String(letters);
        phone.link.enqueue("snapshot", LinkProtocol.object("value", "obsolete"));
        phone.link.enqueue("snapshot", LinkProtocol.object("value", value));
        phone.tick();
        JSONObject first = phone.packet("data");
        phone.link.enqueue("snapshot", LinkProtocol.object("value", "next"));
        assertEquals(2, phone.link.db.queued());
        watch.receive("another-phone", first);
        assertTrue(watch.applied.isEmpty());
        assertFalse(watch.sent.stream().anyMatch(frame -> "ack".equals(frame.packet.optString("op"))));
        watch.sent.clear();
        watch.receive("phone", first);
        JSONObject ack = watch.packet("ack");
        phone.receive("another-watch", ack);
        phone.tick();
        assertEquals(0, phone.packet("data").getInt("part"));
        phone.receive("watch", ack);
        watch.restart();
        phone.restart();
        for (int i = 1; i < first.getInt("count") - 1; i++) phone.transfer(watch);
        watch.failCommit = true;
        phone.tick();
        watch.receive("phone", phone.packet("data"));
        assertTrue(watch.sent.isEmpty());
        watch.restart();
        watch.failCommit = false;
        phone.transfer(watch);
        assertEquals(value, watch.bodies.get(0).getString("value"));
        phone.transfer(watch);
        assertEquals("next", watch.bodies.get(1).getString("value"));
        assertEquals(0, phone.link.db.queued());
    }

    @Test public void gracefulUnpairWaitsForBothDurableQueues() throws Exception {
        pair();
        watch.link.enqueue("action", LinkProtocol.object("at", 123));
        phone.link.drain();
        phone.tick();
        JSONObject drain = phone.packet("drain");
        phone.restart();
        assertTrue(phone.link.record("active").has("id")); // offline old watch
        watch.receive("phone", drain);
        watch.tx(() -> watch.link.finishPreparation(watch.link.record("active").optString("id")));
        assertThrows(IllegalStateException.class, () -> watch.link.enqueue("action", EMPTY));
        watch.transfer(phone);
        phone.link.enqueue("snapshot", LinkProtocol.object("after", 123));
        watch.tick();
        phone.receive("watch", watch.packet("sealed"));
        phone.tick();
        assertTrue(phone.link.record("active").has("id"));
        watch.receive("phone", phone.packet("data"));
        phone.receive("watch", watch.packet("ack"));
        phone.tick();
        watch.receive("phone", phone.packet("revoke"));
        phone.receive("watch", watch.packet("revoked"));
        assertFalse(watch.link.record("active").has("id"));
        assertFalse(phone.link.record("active").has("id"));
        assertEquals(1, watch.link.db.number("cleanup"));
    }

    @Test public void journaledActionMustBePreparedDeliveredAndAcknowledgedBeforeSeal() throws Exception {
        String pair = pair();
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences journal = app.getSharedPreferences("test-watch-journal", Context.MODE_PRIVATE);
        JSONObject action = LinkProtocol.object("action", "take", "at", 123L);
        assertTrue(journal.edit().putString(pair, action.toString()).commit());
        assertEquals(0, watch.link.db.queued());
        assertFalse(watch.link.enqueueBeforeUnpair(pair, action));

        phone.link.drain();
        phone.tick();
        JSONObject drain = phone.packet("drain");
        watch.receive("phone", drain);
        watch.restart(); // Died after receiving drain, before the journal callback ran.
        assertTrue(watch.link.needsPreparation());
        watch.tick();
        assertEquals("drain", watch.sent.get(0).packet.getString("op"));
        watch.sent.clear();
        assertFalse(phone.link.enqueueBeforeUnpair(pair, action));
        assertFalse(watch.link.enqueueBeforeUnpair("retired-binding", action));

        JSONObject saved = new JSONObject(journal.getString(pair, ""));
        watch.tx(() -> assertTrue(watch.link.enqueueBeforeUnpair(pair, saved)));
        assertTrue(journal.edit().remove(pair).commit());
        watch.restart(); // Handoff succeeded, but callback completion was not yet durable.
        assertTrue(watch.link.needsPreparation());
        watch.transfer(phone);
        assertEquals(Arrays.asList("action"), phone.applied);
        assertEquals(123L, phone.bodies.get(0).getLong("at"));
        assertEquals(0, watch.link.db.queued());
        watch.sent.clear();
        watch.tick();
        assertEquals("drain", watch.sent.get(0).packet.getString("op"));
        watch.sent.clear();

        // The retried callback finds an empty business journal and returns successfully.
        assertFalse(journal.contains(pair));
        watch.tx(() -> watch.link.finishPreparation(pair));
        watch.restart();
        watch.receive("phone", drain); // A repeated request cannot reopen the journal.
        assertFalse(watch.link.needsPreparation());
        assertFalse(watch.link.enqueueBeforeUnpair(pair, action));
        watch.tick();
        phone.receive("watch", watch.packet("sealed"));
        phone.tick();
        watch.receive("phone", phone.packet("revoke"));
        assertFalse(watch.link.record("active").has("id"));
        assertFalse(watch.link.enqueueBeforeUnpair(pair, action));
    }

    @Test public void forcedRevocationSurvivesRestartAndOldFramesCannotTouchReplacement() throws Exception {
        String first = pair();
        watch.link.enqueue("action", EMPTY);
        watch.tick();
        JSONObject oldData = watch.packet("data");
        phone.link.retire("active", true, now);
        phone.restart();
        phone.tick();
        JSONObject revoke = phone.packet("revoke");
        watch.receive("phone", revoke);
        watch.packet("revoked"); // lost
        phone.link.db.set("cleanup", null);
        watch.link.db.set("cleanup", null);
        String second = pair();
        assertNotEquals(first, second);
        watch.receive("phone", revoke);
        phone.receive("watch", watch.packet("revoked"));
        phone.receive("watch", oldData);
        assertEquals(second, watch.link.record("active").getString("id"));
        assertEquals(second, phone.link.record("active").getString("id"));
        assertTrue(phone.applied.isEmpty());
        assertEquals("", phone.link.db.first("SELECT id FROM retired WHERE notify=1"));
    }

    @Test public void directionAndPullShapeAreValidatedBeforeQueueing() throws Exception {
        pair();
        assertThrows(IllegalArgumentException.class, () -> phone.link.enqueue("pull", EMPTY));
        assertThrows(IllegalArgumentException.class, () -> watch.link.enqueue("snapshot", EMPTY));
        assertThrows(IllegalArgumentException.class, () -> watch.link.enqueue("pull", LinkProtocol.object("a",1)));
        assertEquals(0, phone.link.db.queued());
        assertEquals(0, watch.link.db.queued());
    }

    @Test public void idleLinkHasNoRetryWork() {
        assertFalse(phone.link.hasWork());
        assertFalse(watch.link.hasWork());
    }

    @Test public void bothOfflineOutboxesDeferRetriesButControlWorkContinues() throws Exception {
        pair();
        phone.ready();
        watch.ready();
        watch.link.reachability(false, false);
        watch.link.enqueue("action", EMPTY);
        assertTrue(watch.link.deferInProcessRetryWhenOffline());

        watch.link.db.set("ready", 1);
        assertFalse(watch.link.deferInProcessRetryWhenOffline());
        watch.link.db.set("ready", null);
        watch.link.db.set("drain", 1);
        assertFalse(watch.link.deferInProcessRetryWhenOffline());

        phone.link.reachability(false, false);
        phone.link.enqueue("snapshot", LinkProtocol.object("version", 1));
        phone.restart();
        assertTrue(phone.link.deferInProcessRetryWhenOffline());
        phone.link.reachability(true, true);
        assertFalse(phone.link.deferInProcessRetryWhenOffline());
        phone.transfer(watch);
        assertEquals(1, watch.bodies.get(0).getInt("version"));
        assertEquals(0, phone.link.db.queued());
    }
}
