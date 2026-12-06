package medichine.mediacationalert.mytherapy.wear;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Snapshot, optimistic edits and handoff markers survive process death together. */
final class WatchStore {
    private static final String EMPTY = "{\"plans\":[],\"states\":[]}";
    private final SharedPreferences prefs;
    WatchStore(Context context) { prefs = context.getSharedPreferences("watch_doses", Context.MODE_PRIVATE); }

    private void commit(SharedPreferences.Editor edit) {
        if (!edit.commit()) throw new IllegalStateException("Could not persist watch doses");
    }

    // Only a snapshot may establish a new local owner. Reads and stale clicks cannot.
    DoseBook receive(String pair, JSONObject snapshot, long now) throws JSONException {
        if (pair.isEmpty()) throw new IllegalStateException("Snapshot without a binding");
        JSONArray plans = snapshot.getJSONArray("plans");
        Set<Integer> planIds = new HashSet<>();
        for (int i = 0; i < plans.length(); i++) planIds.add(plans.getJSONObject(i).getInt("id"));
        Map<String, JSONObject> states = DoseBook.index(snapshot.getJSONArray("states"));
        JSONArray edits = edits(pair), kept = new JSONArray();
        for (int i = 0; i < edits.length(); i++) {
            JSONObject entry = edits.getJSONObject(i);
            if (!entry.optBoolean("sent")) {
                kept.put(entry);
                continue;
            }
            JSONArray remaining = unconfirmed(entry, planIds, states, now);
            if (remaining.length() != 0) kept.put(entry.put("remaining", remaining));
        }
        // Validate before acknowledging a snapshot and replacing the previous usable copy.
        DoseBook book = new DoseBook(snapshot, kept, now, ZoneId.systemDefault());
        String closingPair = closing(pair) ? pair : "";
        commit(prefs.edit().clear().putString("closing", closingPair).putString("pair", pair).putString("snapshot", snapshot.toString())
                .putString("edits", kept.toString()).putLong("received", now));
        return book;
    }

    private JSONArray unconfirmed(JSONObject entry, Set<Integer> plans, Map<String, JSONObject> states, long now)
            throws JSONException {
        JSONObject action = entry.getJSONObject("payload");
        String stamp = action.getString("scheduledAt");
        String verb = action.getString("action");
        long at = action.getLong("at");
        JSONArray remaining = new JSONArray();
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        if (LocalDateTime.parse(stamp, DoseBook.STAMP).toLocalDate().isBefore(today)
                && Math.max(at, action.optLong("until")) < today.atStartOfDay(zone).toInstant().toEpochMilli()) {
            return remaining;
        }
        JSONArray ids = entry.optJSONArray("remaining");
        if (ids == null) ids = action.getJSONArray("ids");
        for (int i = 0; i < ids.length(); i++) {
            int id = ids.getInt(i);
            if (!plans.contains(id)) continue;
            JSONObject state = states.get(DoseBook.key(id, stamp));
            if (state != null) {
                if (state.optLong("resetAt") >= at) continue;
                long taken = state.optLong("takenAt");
                if (taken > 0 && !"review".equals(verb) && (!"take".equals(verb) || taken <= at)) continue;
                if (state.optBoolean("skipped") && ("skip".equals(verb) || "snooze".equals(verb))) continue;
                if ("review".equals(verb) && state.optBoolean("reviewed")) continue;
                if ("snooze".equals(verb) && (state.optLong("snoozedAt") >= at
                        || state.optLong("snoozedUntil") == action.getLong("until"))) continue;
            }
            remaining.put(id);
        }
        return remaining;
    }

    String owner() { return prefs.getString("pair", ""); }
    private boolean owned(String pair) { return !pair.isEmpty() && pair.equals(owner()); }
    boolean closing(String pair) { return !pair.isEmpty() && pair.equals(prefs.getString("closing", "")); }
    JSONArray beginDrain(String pair) throws JSONException {
        if (pair.isEmpty()) throw new IllegalStateException("Cannot drain without a binding");
        if (!closing(pair)) commit(prefs.edit().putString("closing", pair));
        return edits(pair);
    }
    long received(String pair) { return owned(pair) ? prefs.getLong("received", 0) : 0; }
    JSONArray edits(String pair) throws JSONException {
        return owned(pair) ? new JSONArray(prefs.getString("edits", "[]")) : new JSONArray();
    }
    DoseBook book(String pair, long now) throws JSONException {
        return book(pair, edits(pair), now);
    }
    DoseBook book(String pair, JSONArray edits, long now) throws JSONException {
        return new DoseBook(snapshot(pair), edits, now, ZoneId.systemDefault());
    }

    JSONObject snapshot(String pair) throws JSONException {
        return new JSONObject(owned(pair) ? prefs.getString("snapshot", EMPTY) : EMPTY);
    }

    void record(String pair, JSONObject action) throws JSONException {
        if (!owned(pair)) throw new IllegalStateException("Binding changed before action");
        if (closing(pair)) throw new IllegalStateException("Binding is draining");
        JSONArray edits = edits(pair);
        edits.put(new JSONObject().put("token", UUID.randomUUID().toString()).put("payload", action));
        commit(prefs.edit().putString("edits", edits.toString()));
    }
    void handedOff(String pair, String token) throws JSONException {
        JSONArray edits = edits(pair);
        for (int i = 0; i < edits.length(); i++) {
            JSONObject entry = edits.getJSONObject(i);
            if (token.equals(entry.getString("token"))) {
                entry.put("sent", true);
                commit(prefs.edit().putString("edits", edits.toString()));
                return;
            }
        }
    }
    void clear() { commit(prefs.edit().clear()); }
}
