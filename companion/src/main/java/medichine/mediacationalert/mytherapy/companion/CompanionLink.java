package medichine.mediacationalert.mytherapy.companion;

import android.content.Context;
import com.google.android.gms.wearable.CapabilityClient;
import com.google.android.gms.wearable.Wearable;
import org.json.JSONObject;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Installation-local pairing and reliable, directional Wear Data Layer delivery. */
public final class CompanionLink {
    public static final String ACTION_CHANGED = "medichine.mediacationalert.mytherapy.companion.CHANGED";
    public static final String PHONE_CAPABILITY = "mytherapy_phone";
    public static final String WATCH_CAPABILITY = "mytherapy_watch";
    public static final String MESSAGE_PATH = "/mytherapy/v1";
    public static final String SNAPSHOT_PULL_SEQUENCE = "watchPullSeq";
    public static final String SIMULTANEOUS_REMINDERS = "simultaneousReminders";

    /** Check the bound phone over any reachable Data Layer transport. */
    public static void checkPhoneReachable(Context c, String pair, Executor executor, Consumer<Boolean> result) {
        JSONObject peer = active(c);
        String node = peer.optString("node");
        if (node.isEmpty() || !pair.equals(peer.optString("id"))) {
            result.accept(false);
            return;
        }
        Wearable.getCapabilityClient(c).getCapability(PHONE_CAPABILITY, CapabilityClient.FILTER_REACHABLE)
                .addOnCompleteListener(executor, task -> result.accept(task.isSuccessful() && pair.equals(pairId(c))
                        && task.getResult().getNodes().stream().anyMatch(n -> node.equals(n.getId()))));
    }

    private CompanionLink() {}

    private static JSONObject active(Context c) {
        return LinkRuntime.get(c).identity(false);
    }

    private static JSONObject pending(Context c) {
        return LinkRuntime.get(c).identity(true);
    }

    public static String pairId(Context c) { return active(c).optString("id"); }
    public static String peerId(Context c) { return active(c).optString("node"); }
    public static String peerName(Context c) { return active(c).optString("peer"); }
    public static int accountId(Context c) { return active(c).optInt("account", -1); }
    public static String accountName(Context c) { return active(c).optString("name"); }
    public static String pendingCode(Context c) { return pending(c).optString("code"); }
    public static String pendingAccountName(Context c) { return pending(c).optString("name"); }
    public static String pendingId(Context c) { return pending(c).optString("id"); }
    public static boolean isConfirmed(Context c) { return LinkRuntime.get(c).confirmed(); }
    public static boolean isDraining(Context c) { return LinkRuntime.get(c).draining(); }
    public static int queued(Context c) { return LinkRuntime.get(c).queued(); }

    public static void requestPair(Context c, String nodeId, String nodeName, int accountId, String accountName) {
        LinkRuntime.get(c).edit(p -> p.request(nodeId, nodeName, accountId, accountName, System.currentTimeMillis()));
    }

    /** The empty ID starts a first pairing. Replacing a watch requires the ID the user approved. */
    public static boolean requestPair(Context c, String nodeId, String nodeName, int accountId, String accountName,
                                      String expectedPairId) {
        boolean[] started = {false};
        LinkRuntime.get(c).edit(p -> started[0] = p.request(nodeId, nodeName, accountId, accountName,
                expectedPairId, System.currentTimeMillis()));
        return started[0];
    }

    public static void acceptPair(Context c) { acceptPair(c, pendingId(c)); }

    /** Use the ID captured when rendering a confirmation dialog. */
    public static void acceptPair(Context c, String displayedId) {
        LinkRuntime.get(c).edit(p -> p.accept(displayedId));
    }

    public static void cancelPair(Context c) { cancelPair(c, pendingId(c)); }

    public static void cancelPair(Context c, String displayedId) {
        LinkRuntime.get(c).edit(p -> {
            if (p.record("pending").optString("id").equals(displayedId))
                p.retire("pending", true, System.currentTimeMillis());
        });
    }

    public static void unpair(Context c) {
        LinkRuntime.get(c).unpair();
    }

    public static void unpairWhenSynced(Context c) { LinkRuntime.get(c).edit(LinkProtocol::drain); }

    /** Hand off one previously journaled watch action during preparation of this binding. */
    public static boolean sendBeforeUnpair(Context c, String expectedPair, JSONObject action) {
        boolean[] sent = {false};
        LinkRuntime.get(c).edit(p -> sent[0] = p.enqueueBeforeUnpair(expectedPair, action));
        return sent[0];
    }

    public static void refresh(Context c) { LinkRuntime.get(c).edit(LinkProtocol::refresh); }

    /** Queue a watch pull for this binding and return its outbox sequence, or zero if unavailable. */
    public static long requestSnapshot(Context c, String expectedPair) {
        long[] seq = {0};
        LinkRuntime.get(c).edit(p -> seq[0] = p.requestSnapshot(expectedPair));
        return seq[0];
    }

    /** Publish the phone snapshot for the pull currently being delivered. */
    public static boolean sendSnapshotForPull(Context c, String expectedPair, String deliveryId,
                                              JSONObject snapshot) {
        boolean[] sent = {false};
        LinkRuntime.get(c).edit(p -> sent[0] = p.enqueueSnapshotForPull(expectedPair, deliveryId, snapshot));
        return sent[0];
    }

    public static void send(Context c, String type, JSONObject payload) {
        LinkRuntime.get(c).edit(p -> p.enqueue(type, payload));
    }

    /** For work computed asynchronously, avoid sending after a change of binding/account. */
    public static boolean sendIfPaired(Context c, String expectedPairId, String type, JSONObject payload) {
        boolean[] sent = {false};
        LinkRuntime.get(c).edit(p -> {
            if (expectedPairId != null && !expectedPairId.isEmpty()
                    && expectedPairId.equals(p.record("active").optString("id"))
                    && !(p.watch && p.db.number("drain") != 0)) {
                p.enqueue(type, payload);
                sent[0] = true;
            }
        });
        return sent[0];
    }
}
