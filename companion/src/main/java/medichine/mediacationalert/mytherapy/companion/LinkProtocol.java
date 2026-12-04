package medichine.mediacationalert.mytherapy.companion;

import android.database.Cursor;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.Locale;
import java.util.UUID;

/** Driven by local commands, authenticated Data Layer source node IDs, and retry ticks. */
final class LinkProtocol {
    interface Wire {
        void send(String node, JSONObject frame);
    }

    interface Hooks {
        void payload(String type, JSONObject body, long seq, int part) throws Exception;
    }

    static final long TTL = 5 * 60_000L;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String PEER_REACHABILITY = "peerReachability";
    private static final String OFFLINE = "offline";
    private static final String REMOTE = "remote";
    private static final String NEARBY = "nearby";
    final LinkStore db;
    final boolean watch;
    final String deviceName;
    boolean changed;
    boolean advance;

    LinkProtocol(LinkStore db, boolean watch, String deviceName) {
        this.db = db;
        this.watch = watch;
        this.deviceName = deviceName;
    }

    static JSONObject object(Object... fields) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < fields.length; i += 2)
                result.put((String) fields[i], fields[i + 1]);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
        return result;
    }

    JSONObject record(String key) {
        String raw = db.get(key);
        if (raw.isEmpty()) return new JSONObject();
        try {
            return new JSONObject(raw);
        } catch (JSONException e) {
            throw new IllegalStateException("Corrupt companion identity", e);
        }
    }

    private boolean matches(JSONObject record, String node, String id) {
        return id.equals(record.optString("id")) && node.equals(record.optString("node"));
    }

    private void mark() {
        changed = true;
        advance = true;
    }

    void expire(long now) {
        JSONObject p = record("pending");
        if (p.has("id") && (p.optLong("expires") <= now
                || (!p.optString("replaces").isEmpty() && db.number("drain") != 0))) retire("pending", true, now);
        db.sql("DELETE FROM codes WHERE expires<=?", now);
        db.sql("DELETE FROM retired WHERE expires<=? AND notify=0", now);
    }

    void request(String node, String peer, int account, String name, long now) {
        if (!request(node, peer, account, name, "", now))
            throw new IllegalStateException("Unpair the current device first");
    }

    boolean request(String node, String peer, int account, String name, String expectedPairId, long now) {
        if (watch || node == null || node.isEmpty() || account < 0 || name == null || peer == null
                || name.length() > 1024 || peer.length() > 1024)
            throw new IllegalArgumentException("Invalid phone pairing request");
        JSONObject active = record("active");
        if (!active.optString("id").equals(expectedPairId)) return false;
        if (active.has("id") && (node.equals(active.optString("node")) || db.number("confirmed") == 0
                || db.number("drain") != 0)) return false;
        JSONObject old = record("pending");
        if (node.equals(old.optString("node")) && account == old.optInt("account", -1)
                && name.equals(old.optString("name")) && expectedPairId.equals(old.optString("replaces"))) {
            advance = true;
            return true;
        }
        retire("pending", true, now);
        String code;
        do {
            code = String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
        } while (!db.first("SELECT code FROM codes WHERE code=?", code).isEmpty());
        db.sql("INSERT INTO codes VALUES(?,?)", code, now + TTL);
        db.set("pending", object("id", UUID.randomUUID().toString(), "node", node, "peer", peer,
                "account", account, "name", name, "code", code, "expires", now + TTL, "replaces", expectedPairId));
        mark();
        return true;
    }

    void accept(String expectedId) {
        JSONObject p = record("pending");
        if (!watch || !p.has("id") || !p.optString("id").equals(expectedId)) return;
        db.set("accepted", 1);
        mark();
    }

    private void rememberRetired(JSONObject p, boolean notify, long now) {
        db.sql("INSERT OR REPLACE INTO retired VALUES(?,?,?,?)", p.optString("id"),
                p.optString("node"), now + TTL * 2, notify ? 1 : 0);
    }

    void retire(String key, boolean notify, long now) {
        JSONObject p = record(key);
        if (!p.has("id")) return;
        rememberRetired(p, notify, now);
        db.set(key, null);
        if ("active".equals(key)) {
            if (p.optString("id").equals(record("pending").optString("replaces"))) retire("pending", true, now);
            db.resetStream();
            db.set("cleanup", 1);
        } else {
            db.set("accepted", null);
        }
        mark();
    }

    private void activate(JSONObject pending) {
        db.resetStream();
        pending.remove("replaces");
        db.set("active", pending);
        db.set("pending", null);
        db.set("accepted", null);
        mark();
    }

    private void confirm() {
        if (db.number("confirmed") != 0) return;
        db.set("confirmed", 1);
        db.set("ready", 1);
        mark();
    }

    void refresh() {
        if (db.number("confirmed") != 0) db.set("ready", db.number("ready") + 1);
        advance = true;
    }

    void reachability(boolean reachable, boolean nearby) {
        if (!record("active").has("id")) return;
        String current = reachable ? (nearby ? NEARBY : REMOTE) : OFFLINE;
        String previous = db.get(PEER_REACHABILITY);
        if (current.equals(previous)) return;
        db.set(PEER_REACHABILITY, current);
        if (watch && reachable && (OFFLINE.equals(previous) || (nearby && REMOTE.equals(previous)))) {
            refresh();
        }
        advance = true;
    }

    void drain() {
        if (!record("active").has("id")) return;
        db.set("drain", 1);
        mark();
    }

    boolean needsPreparation() {
        return watch && db.number("drain") != 0 && db.number("prepared") == 0;
    }

    private boolean preparing(String pair) {
        return pair != null && !pair.isEmpty() && needsPreparation()
                && pair.equals(record("active").optString("id"));
    }

    boolean enqueueBeforeUnpair(String pair, JSONObject action) {
        if (!preparing(pair)) return false;
        if (action == null) throw new IllegalArgumentException("Missing journaled watch action");
        persist("action", action);
        return true;
    }

    void finishPreparation(String pair) {
        if (!preparing(pair)) return;
        db.set("prepared", 1);
        advance = true;
    }

    private static boolean supported(boolean fromWatch, String type) {
        return fromWatch ? "action".equals(type) || "pull".equals(type) : "snapshot".equals(type);
    }

    void enqueue(String type, JSONObject payload) {
        if (!supported(watch, type) || payload == null || ("pull".equals(type) && payload.length() != 0))
            throw new IllegalArgumentException("Unsupported outbound payload");
        if (!record("active").has("id") || (watch && db.number("drain") != 0))
            throw new IllegalStateException("Companion link is closed for sending");
        persist(type, payload);
    }

    long requestSnapshot(String expectedPair) {
        if (!watch || !confirmedPair(expectedPair) || db.number("drain") != 0
                || OFFLINE.equals(db.get(PEER_REACHABILITY))) return 0;
        return persist("pull", new JSONObject());
    }

    private boolean confirmedPair(String expectedPair) {
        return expectedPair != null && !expectedPair.isEmpty() && db.number("confirmed") != 0
                && expectedPair.equals(record("active").optString("id"));
    }

    boolean enqueueSnapshotForPull(String expectedPair, String deliveryId, JSONObject snapshot) {
        if (watch || !confirmedPair(expectedPair) || !"pull".equals(db.get("incomingType"))) return false;
        long seq = db.number("received") + 1;
        if (!(expectedPair + "/" + seq).equals(deliveryId)) return false;
        // Carry this through later publishes, including replacements of the unsent outbox row.
        db.set(CompanionLink.SNAPSHOT_PULL_SEQUENCE, seq);
        enqueue("snapshot", snapshot);
        return true;
    }

    private long persist(String type, JSONObject payload) {
        if ("snapshot".equals(type)) payload = snapshotWithPullSequence(payload);
        long seq = db.enqueue(type, payload.toString().getBytes(StandardCharsets.UTF_8));
        mark();
        return seq;
    }

    private JSONObject snapshotWithPullSequence(JSONObject payload) {
        String key = CompanionLink.SNAPSHOT_PULL_SEQUENCE;
        long seq = db.number(key);
        if (seq == 0 && !payload.has(key)) return payload;
        JSONObject snapshot = new JSONObject();
        try {
            for (Iterator<String> names = payload.keys(); names.hasNext();) {
                String name = names.next();
                if (!key.equals(name)) snapshot.put(name, payload.get(name));
            }
            if (seq > 0) snapshot.put(key, seq);
        } catch (JSONException e) {
            throw new IllegalArgumentException("Invalid snapshot", e);
        }
        return snapshot;
    }

    boolean hasWork() {
        return db.queued() != 0 || hasControlWork();
    }

    private boolean hasControlWork() {
        return !db.get("pending").isEmpty() || db.number("cleanup") != 0 || db.number("ready") != 0
                || db.number("drain") != 0
                || (!db.get("active").isEmpty() && db.number("confirmed") == 0)
                || !db.first("SELECT id FROM retired WHERE notify=1 LIMIT 1").isEmpty();
    }

    boolean deferInProcessRetryWhenOffline() {
        // Capability changes and the persisted job can retry either device's outbox.
        return OFFLINE.equals(db.get(PEER_REACHABILITY)) && db.queued() != 0 && !hasControlWork();
    }

    void tick(Wire wire, long now) {
        expire(now);
        try (Cursor c = db.read("SELECT id,node FROM retired WHERE notify=1")) {
            while (c.moveToNext()) wire.send(c.getString(1), object("op","revoke","id",c.getString(0)));
        }
        JSONObject p = record("pending");
        if (p.has("id")) {
            if (!watch && db.number("accepted") != 0)
                wire.send(p.optString("node"), object("op","commit","id",p.optString("id")));
            else if (!watch) wire.send(p.optString("node"), object("op","offer","id",p.optString("id"),
                    "code",p.optString("code"),"account",p.optInt("account"),"name",p.optString("name"),
                    "peer",deviceName,"expires",p.optLong("expires")));
            else if (db.number("accepted") != 0)
                wire.send(p.optString("node"), object("op","accept","id",p.optString("id"),"code",p.optString("code")));
        }
        JSONObject active = record("active");
        if (!active.has("id")) return;
        String id = active.optString("id"), node = active.optString("node");
        if (db.number("confirmed") == 0) {
            wire.send(node, object("op",watch ? "bound" : "commit","id",id));
            return;
        }
        if (db.number("drain") != 0) {
            if (!watch && db.number("sealed") != 0 && db.queued() == 0) {
                retire("active", true, now);
                wire.send(node, object("op","revoke","id",id));
                return;
            }
            String op = watch && db.number("prepared") != 0 && db.queued() == 0 ? "sealed" : "drain";
            wire.send(node, object("op",op,"id",id));
        }
        // Read one slice even when the stored snapshot is larger than a CursorWindow.
        try (Cursor c = db.read("SELECT seq,type,part,length(body),substr(body,part*"
                + LinkStore.CHUNK + "+1," + LinkStore.CHUNK + ") FROM outbox ORDER BY seq LIMIT 1")) {
            if (!c.moveToFirst()) return;
            long seq = c.getLong(0);
            int count = (c.getInt(3) + LinkStore.CHUNK - 1) / LinkStore.CHUNK;
            db.sql("UPDATE outbox SET started=1 WHERE seq=? AND started=0", seq);
            wire.send(node, object("op","data","id",id,"seq",seq,"type",c.getString(1),"part",c.getInt(2),
                    "count",count,"body",Base64.encodeToString(c.getBlob(4), Base64.NO_WRAP)));
        }
    }

    // Caller has already verified the source's phone capability for a new offer.
    void receive(String node, JSONObject f, Wire wire, Hooks hooks, long now) throws Exception {
        expire(now);
        String id = f.optString("id"), op = f.optString("op");
        if (node.isEmpty() || id.length() != 36) return;
        JSONObject active = record("active"), p = record("pending");
        boolean paired = matches(active, node, id), pending = matches(p, node, id);
        boolean replacement = pending && active.has("id") && active.optString("id").equals(p.optString("replaces"));
        if ((id.equals(active.optString("id")) && !paired) || (id.equals(p.optString("id")) && !pending))
            return;
        switch (op) {
            case "revoke":
                if (paired) retire("active", false, now);
                if (pending) retire("pending", false, now);
                // A cancellation can overtake the very first offer.
                db.sql("INSERT OR IGNORE INTO retired VALUES(?,?,?,0)", id, node, now + TTL * 2);
                wire.send(node, object("op","revoked","id",id));
                return;
            case "revoked":
                if (!db.first("SELECT id FROM retired WHERE id=? AND node=? AND notify=1", id, node).isEmpty()) {
                    db.sql("UPDATE retired SET notify=0 WHERE id=? AND node=?", id, node);
                    advance = true;
                }
                return;
            case "offer":
                if (!watch || active.has("id") || p.has("id") || !db.first(
                        "SELECT id FROM retired WHERE node=? AND id=?", node, id).isEmpty()) return;
                long end = f.optLong("expires");
                String code = f.optString("code");
                if (end <= now || end > now + TTL + 30_000 || !code.matches("[0-9]{6}")
                        || f.optInt("account",-1) < 0 || !f.has("name") || !f.has("peer")
                        || f.optString("name").length() > 1024 || f.optString("peer").length() > 1024) return;
                db.set("pending", object("id",id,"node",node,"peer",f.optString("peer"),
                        "account",f.optInt("account"),"name",f.optString("name"),"expires",end,"code",code));
                mark();
                return;
            case "accept":
                if (watch || !pending || !p.optString("code").equals(f.optString("code"))) return;
                if (replacement && db.number("drain") == 0) {
                    db.set("accepted", 1);
                    advance = true;
                } else if (!active.has("id") && p.optString("replaces").isEmpty() && db.number("cleanup") == 0) {
                    activate(p);
                }
                return;
            case "commit":
                if (!watch) return;
                if (pending && !active.has("id") && db.number("accepted") != 0) {
                    if (db.number("cleanup") != 0) return;
                    activate(p);
                } else if (!paired) {
                    wire.send(node, object("op","gone","id",id));
                    return;
                }
                wire.send(node, object("op","bound","id",id));
                return;
            case "gone":
                if (paired) retire("active", false, now);
                if (replacement) retire("pending", true, now);
                return;
            case "bound":
                if (!watch && replacement && db.number("accepted") != 0 && db.number("drain") == 0) {
                    // Keep the old stream live until the new watch has durably committed.
                    rememberRetired(active, true, now);
                    db.set("cleanup", 1);
                    activate(p);
                } else if (!paired) {
                    if (!pending) wire.send(node, object("op","gone","id",id));
                    return;
                }
                if (!watch) {
                    confirm();
                    wire.send(node, object("op","online","id",id));
                }
                return;
            default:
                if (!paired) {
                    if (!pending && ("data".equals(op) || "drain".equals(op)
                            || "sealed".equals(op))) wire.send(node, object("op","gone","id",id));
                    return;
                }
        }
        switch (op) {
            case "online":
                if (watch) confirm();
                break;
            case "drain":
            case "sealed":
                if ("sealed".equals(op) && watch) return;
                if (db.number("drain") == 0) drain();
                if ("sealed".equals(op) && db.number("sealed") == 0) {
                    db.set("sealed", 1);
                    advance = true;
                }
                break;
            case "data":
                if (db.number("confirmed") != 0) data(node, id, f, wire, hooks);
                break;
            case "ack":
                ack(f);
                break;
            default:
                break;
        }
    }

    private void data(String node, String id, JSONObject f, Wire wire, Hooks hooks) throws Exception {
        String type = f.optString("type");
        long seq = f.optLong("seq",-1), last = db.number("received");
        int part = f.optInt("part",-1), count = f.optInt("count",0);
        if (!supported(!watch, type) || seq <= 0 || seq > last + 1
                || count <= 0 || count > LinkStore.MAX_PARTS || part < 0 || part >= count) return;
        if (seq > last) {
            int next = Integer.parseInt(db.first("SELECT count(*) FROM incoming"));
            if (part > next || (next > 0 && (db.number("parts") != count
                    || !type.equals(db.get("incomingType"))))) return;
            if (part == next) {
                byte[] bytes = Base64.decode(f.getString("body"), Base64.NO_WRAP);
                if (bytes.length == 0 || bytes.length > LinkStore.CHUNK
                        || (part < count - 1 && bytes.length != LinkStore.CHUNK)
                        || (long) part * LinkStore.CHUNK + bytes.length > LinkStore.MAX_BYTES) return;
                db.set("parts", count);
                db.set("incomingType", type);
                db.sql("INSERT INTO incoming VALUES(?,?)", part, bytes);
            }
            if (part + 1 == count) {
                JSONObject body = new JSONObject(new String(db.assemble(), StandardCharsets.UTF_8));
                if ("pull".equals(type) && body.length() != 0) return;
                hooks.payload(type, body, seq, part);
                return;
            }
        }
        wire.send(node, object("op","ack","id",id,"seq",seq,"part",part));
    }

    void committed(String node, String id, long seq, int part, Wire wire) {
        if (!matches(record("active"), node, id) || seq != db.number("received") + 1) return;
        db.set("received", seq);
        db.sql("DELETE FROM incoming");
        db.set("parts", null);
        db.set("incomingType", null);
        wire.send(node, object("op","ack","id",id,"seq",seq,"part",part));
    }

    private void ack(JSONObject f) {
        try (Cursor c = db.read("SELECT seq,part,length(body),started FROM outbox ORDER BY seq LIMIT 1")) {
            if (!c.moveToFirst() || c.getInt(3) == 0 || c.getLong(0) != f.optLong("seq",-1)
                    || c.getInt(1) != f.optInt("part",-1)) return;
            long seq = c.getLong(0);
            int next = c.getInt(1) + 1;
            if ((long) next * LinkStore.CHUNK >= c.getInt(2)) {
                db.sql("DELETE FROM outbox WHERE seq=?", seq);
                changed = true;
            } else db.sql("UPDATE outbox SET part=? WHERE seq=?", next, seq);
            advance = true;
        }
    }
}
