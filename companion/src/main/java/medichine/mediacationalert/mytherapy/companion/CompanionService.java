package medichine.mediacationalert.mytherapy.companion;

import android.util.Log;
import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.CapabilityClient;
import com.google.android.gms.wearable.CapabilityInfo;
import com.google.android.gms.wearable.MessageEvent;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.Wearable;
import com.google.android.gms.wearable.WearableListenerService;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Register exactly one concrete service in the application's default process. */
public abstract class CompanionService extends WearableListenerService {
    private final ThreadLocal<String> delivery = new ThreadLocal<>();

    /** Return only after the business transaction commits. Throw to withhold its final ACK. */
    protected abstract void onPayload(String type, JSONObject payload) throws Exception;
    protected abstract void onLinkReady();
    protected abstract void onUnbound();

    /** On the watch, close the business journal to new edits and hand off its pending actions.
     * Return after all handoffs are durable. Throw to retry, including after process death. */
    protected void onPrepareUnpair() {}

    /** Stable across retries. Use as a UNIQUE key in the same transaction as non-idempotent effects. */
    protected final String deliveryId() { return delivery.get(); }

    final void deliver(String id, String type, JSONObject body) throws Exception {
        delivery.set(id);
        try {
            onPayload(type, body);
        } finally {
            delivery.remove();
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        LinkRuntime.get(this).service = this;
    }

    @Override public void onDestroy() {
        LinkRuntime runtime = LinkRuntime.get(this);
        if (runtime.service == this) runtime.service = null;
        super.onDestroy();
    }

    @Override public final void onMessageReceived(MessageEvent event) {
        if (!CompanionLink.MESSAGE_PATH.equals(event.getPath())) return;
        byte[] bytes = event.getData();
        if (bytes == null || bytes.length > 80 * 1024) return;
        try {
            JSONObject frame = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            String source = event.getSourceNodeId();
            if ("offer".equals(frame.optString("op"))) {
                LinkRuntime runtime = LinkRuntime.get(this);
                if (!runtime.protocol.watch || runtime.identity(false).has("id")
                        || runtime.identity(true).has("id")) return;
                CapabilityInfo info = Tasks.await(Wearable.getCapabilityClient(this)
                        .getCapability(CompanionLink.PHONE_CAPABILITY, CapabilityClient.FILTER_REACHABLE),
                        5, TimeUnit.SECONDS);
                boolean phone = false;
                for (Node node : info.getNodes()) if (source.equals(node.getId())) phone = true;
                if (!phone) return;
            }
            LinkRuntime.get(this).receive(this, source, frame);
        } catch (Exception e) {
            // Do not log packet bodies, account names, codes or medication data.
            Log.w("CompanionLink", "Frame not acknowledged (" + e.getClass().getSimpleName() + ")");
        }
    }

    @Override public final void onCapabilityChanged(CapabilityInfo info) {
        LinkRuntime.get(this).capabilityChanged(info);
    }
}
