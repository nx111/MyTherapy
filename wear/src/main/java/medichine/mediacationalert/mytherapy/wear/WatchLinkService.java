package medichine.mediacationalert.mytherapy.wear;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import medichine.mediacationalert.mytherapy.companion.CompanionService;
import medichine.mediacationalert.mytherapy.companion.CompanionLink;

public final class WatchLinkService extends CompanionService {
    @Override protected void onPayload(String type, JSONObject payload) throws Exception {
        if (!"snapshot".equals(type)) throw new IllegalArgumentException("Unexpected watch payload");
        WatchRuntime.snapshot(this, payload);
    }
    @Override protected void onLinkReady() {
        CompanionLink.sendIfPaired(this, CompanionLink.pairId(this), "pull", new JSONObject());
        WatchRuntime.wake(this);
    }
    @Override protected void onUnbound() { WatchRuntime.clear(this); }

    @Override protected void onPrepareUnpair() {
        String pair = CompanionLink.pairId(this);
        WatchStore store = new WatchStore(this);
        try {
            JSONArray entries;
            synchronized (WatchStore.class) {
                entries = store.beginDrain(pair);
                WatchAlarms.clear(this);
            }
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                if (entry.optBoolean("sent")) continue;
                if (!CompanionLink.sendBeforeUnpair(this, pair, entry.getJSONObject("payload"))) {
                    throw new IllegalStateException("Could not enqueue action before unpair");
                }
                synchronized (WatchStore.class) { store.handedOff(pair, entry.getString("token")); }
            }
        } catch (JSONException e) {
            throw new IllegalStateException("Invalid watch journal during unpair", e);
        }
    }
}
