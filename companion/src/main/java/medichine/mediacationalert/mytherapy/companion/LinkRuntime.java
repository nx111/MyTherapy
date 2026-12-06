package medichine.mediacationalert.mytherapy.companion;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;

import com.google.android.gms.wearable.MessageClient;
import com.google.android.gms.wearable.CapabilityClient;
import com.google.android.gms.wearable.CapabilityInfo;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.Wearable;
import com.google.android.gms.wearable.WearableListenerService;

import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class LinkRuntime {
    static final int JOB = 0x4d54434c;
    private static final long JOB_RETRY_MILLIS = 15 * 60_000L;
    private static final long FIRST_RETRY_MILLIS = 3_000L;
    private static LinkRuntime instance;
    static synchronized LinkRuntime get(Context context) {
        if (instance == null) instance = new LinkRuntime(context.getApplicationContext());
        return instance;
    }

    private final Context app;
    final LinkProtocol protocol;
    // Serializes delivery/lifecycle against changes of active binding. Business code may call
    // getters or send() from another thread without needing this gate or an open transport txn.
    private final Object session = new Object();
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
    private ScheduledFuture<?> tick;
    private long backoff = FIRST_RETRY_MILLIS;
    private long retryUntil;
    private boolean binding;
    private Boolean jobEnabled;
    private long capabilityVersion;
    volatile CompanionService service;
    private final Object stateInitialization = new Object();
    private volatile LinkState state;

    // Readers need the last committed metadata even while a transport operation holds the monitor.
    private static final class LinkState {
        final JSONObject active, pending;
        final boolean confirmed, draining;
        final int queued;

        LinkState(LinkProtocol protocol) {
            active = protocol.record("active");
            pending = protocol.record("pending");
            confirmed = protocol.db.number("confirmed") != 0;
            draining = protocol.db.number("drain") != 0;
            queued = protocol.db.queued();
        }
    }

    private LinkRuntime(Context app) {
        this.app = app;
        protocol = new LinkProtocol(new LinkStore(app, "companion-v1.db"),
                app.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WATCH), Build.MODEL);
        worker.setRemoveOnCancelPolicy(true);
        worker.execute(this::restore);
    }

    private LinkState readState() {
        LinkState current = state;
        if (current != null) return current;
        synchronized (stateInitialization) {
            if (state == null) state = new LinkState(protocol);
            return state;
        }
    }

    JSONObject identity(boolean pending) {
        LinkState current = readState();
        if (!pending) return current.active;
        JSONObject item = current.pending;
        return item.optLong("expires") > System.currentTimeMillis() ? item : new JSONObject();
    }

    boolean confirmed() { return readState().confirmed; }
    boolean draining() { return readState().draining; }
    int queued() { return readState().queued; }

    private synchronized void restore() {
        readState();
        if (protocol.hasWork()) {
            updateJob(true);
            // Restore an in-flight pairing promptly while its code is still usable.
            if (protocol.record("pending").has("id")) retryUntil = SystemClock.elapsedRealtime() + LinkProtocol.TTL;
            schedule(0);
        } else updateJob(false);
        String id = protocol.record("active").optString("id");
        if (id.isEmpty()) return;
        long version = capabilityVersion;
        Wearable.getCapabilityClient(app).getCapability(remoteCapability(), CapabilityClient.FILTER_REACHABLE)
                .addOnSuccessListener(worker, info -> {
                    synchronized (LinkRuntime.this) {
                        if (version == capabilityVersion && id.equals(protocol.record("active").optString("id")))
                            capabilityChanged(info);
                    }
                });
    }

    private String remoteCapability() {
        return protocol.watch ? CompanionLink.PHONE_CAPABILITY : CompanionLink.WATCH_CAPABILITY;
    }

    synchronized void capabilityChanged(CapabilityInfo info) {
        if (!remoteCapability().equals(info.getName())) return;
        capabilityVersion++;
        edit(p -> {
            String peer = p.record("active").optString("node");
            if (peer.isEmpty()) return;
            for (Node node : info.getNodes()) {
                if (node.getId().equals(peer)) {
                    p.reachability(true, node.isNearby());
                    return;
                }
            }
            p.reachability(false, false);
        });
    }

    interface Edit { void run(LinkProtocol p); }
    private interface Operation { void run(LinkProtocol.Wire wire) throws Exception; }
    private interface Delivery { void run() throws Exception; }

    void edit(Edit edit) {
        try {
            transaction(wire -> {
                protocol.expire(System.currentTimeMillis());
                edit.run(protocol);
            });
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Hand frames to Play services only after the durable change that authorized them. */
    private synchronized void transaction(Operation operation) throws Exception {
        List<Runnable> frames = new ArrayList<>();
        LinkState next = readState();
        SQLiteDatabase db = protocol.db.getWritableDatabase();
        db.beginTransaction();
        try {
            protocol.advance = false;
            protocol.changed = false;
            operation.run((node, frame) -> frames.add(() -> transmit(node, frame)));
            if (protocol.changed) next = new LinkState(protocol);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        state = next;
        if (protocol.advance) {
            boolean pending = protocol.hasWork();
            updateJob(pending);
            if (pending) {
                backoff = FIRST_RETRY_MILLIS;
                retryUntil = SystemClock.elapsedRealtime() + LinkProtocol.TTL;
                schedule(0);
            } else cancelTick();
        }
        if (protocol.changed)
            app.sendBroadcast(new Intent(CompanionLink.ACTION_CHANGED).setPackage(app.getPackageName()));
        for (Runnable frame : frames) frame.run();
    }

    private void transmit(String node, JSONObject frame) {
        Wearable.getMessageClient(app).sendMessage(node, CompanionLink.MESSAGE_PATH,
                frame.toString().getBytes(StandardCharsets.UTF_8));
        // A successful Task only means queued by Play services. Only protocol ACKs advance state.
    }

    void unpair() {
        synchronized (session) {
            edit(p -> {
                long now = System.currentTimeMillis();
                p.retire("pending", true, now);
                p.retire("active", true, now);
            });
        }
    }

    void receive(CompanionService receiver, String node, JSONObject frame) throws Exception {
        synchronized (session) {
            List<Delivery> deliveries = new ArrayList<>(1);
            String id = frame.optString("id");
            transaction(wire -> protocol.receive(node, frame, wire, (type, body, seq, part) ->
                    deliveries.add(() -> {
                        receiver.deliver(id + "/" + seq, type, body);
                        transaction(reply -> protocol.committed(node, id, seq, part, reply));
                    }), System.currentTimeMillis()));
            for (Delivery delivery : deliveries) delivery.run();
        }
    }

    private synchronized void schedule(long delay) {
        if (tick != null && !tick.isDone()) {
            if (delay > 0 || tick.getDelay(TimeUnit.MILLISECONDS) <= 0) return;
            tick.cancel(false);
        }
        tick = worker.schedule(() -> {
            synchronized (this) { tick = null; }
            pump();
        }, delay, TimeUnit.MILLISECONDS);
    }

    private synchronized void cancelTick() {
        if (tick != null) tick.cancel(false);
        tick = null;
    }

    private boolean pump() {
        try {
            synchronized (session) {
                transaction(wire -> protocol.tick(wire, System.currentTimeMillis()));
            }
            synchronized (this) {
                if (protocol.db.number("cleanup") != 0 || protocol.db.number("ready") != 0
                        || protocol.needsPreparation()) bindCallbacks();
                boolean pending = protocol.hasWork();
                updateJob(pending);
                if (pending && (!Boolean.TRUE.equals(jobEnabled) || !protocol.deferInProcessRetryWhenOffline()))
                    scheduleRetry();
                return pending;
            }
        } catch (Exception e) {
            Log.w("CompanionLink", "Retry tick failed (" + e.getClass().getSimpleName() + ")");
            synchronized (this) {
                updateJob(true);
                scheduleRetry();
            }
            return true;
        }
    }

    // Peer events restart fast retries. A stalled queue eventually belongs to the OS alone.
    private void scheduleRetry() {
        long remaining = retryUntil - SystemClock.elapsedRealtime();
        if (remaining <= 0 && Boolean.TRUE.equals(jobEnabled)) return;
        schedule(remaining > 0 ? Math.min(backoff, remaining) : backoff);
        backoff = Math.min(120_000L, backoff * 2);
    }

    /** OS fallback for process death/reboot. Keep a single job even for many offline records. */
    private void updateJob(boolean enabled) {
        if (Boolean.valueOf(enabled).equals(jobEnabled)) return;
        JobScheduler scheduler = app.getSystemService(JobScheduler.class);
        try {
            if (!enabled) scheduler.cancel(JOB);
            else {
                JobInfo existing = scheduler.getPendingJob(JOB);
                if (existing == null || existing.isPeriodic()) {
                    JobInfo info = new JobInfo.Builder(JOB, new ComponentName(app, CompanionRetryService.class))
                            .setMinimumLatency(JOB_RETRY_MILLIS)
                            .setBackoffCriteria(JOB_RETRY_MILLIS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                            .setPersisted(true).build();
                    if (scheduler.schedule(info) != JobScheduler.RESULT_SUCCESS) return;
                }
            }
            jobEnabled = enabled;
        } catch (RuntimeException e) {
            Log.w("CompanionLink", "Check retry service and boot permission in the manifest", e);
        }
    }

    Future<?> job(Consumer<Boolean> finished) {
        return worker.submit(() -> {
            cancelTick();
            finished.accept(pump());
        });
    }

    /** Bind the registered concrete service locally, including when the peer is disconnected.
     * Its lifecycle supplies the real, attached Service context required by business hooks. */
    private void bindCallbacks() {
        if (binding) return;
        Intent filter = new Intent(MessageClient.ACTION_MESSAGE_RECEIVED,
                Uri.parse("wear://local" + CompanionLink.MESSAGE_PATH)).setPackage(app.getPackageName());
        List<ResolveInfo> services = app.getPackageManager().queryIntentServices(filter, 0);
        if (services.size() != 1) {
            Log.w("CompanionLink", "Expected one listener for " + CompanionLink.MESSAGE_PATH);
            return;
        }
        Intent local = new Intent(WearableListenerService.BIND_LISTENER_INTENT_ACTION)
                .setClassName(app, services.get(0).serviceInfo.name);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                worker.execute(() -> {
                    try {
                        runCallbacks();
                    } catch (RuntimeException e) {
                        Log.w("CompanionLink", "Lifecycle callback will retry (" + e.getClass().getSimpleName() + ")");
                    } finally {
                        release();
                    }
                });
            }
            @Override public void onServiceDisconnected(ComponentName name) { }
            @Override public void onNullBinding(ComponentName name) { release(); }
            @Override public void onBindingDied(ComponentName name) { release(); }
            private boolean released;
            private void release() {
                synchronized (LinkRuntime.this) {
                    if (released) return;
                    released = true;
                    app.unbindService(this);
                    binding = false;
                }
            }
        };
        binding = app.bindService(local, connection, Context.BIND_AUTO_CREATE);
    }

    private void runCallbacks() {
        synchronized (session) {
            CompanionService listener = service;
            if (listener == null) return;
            if (protocol.db.number("cleanup") != 0) {
                listener.onUnbound();
                edit(p -> { p.db.set("cleanup", null); p.advance = true; });
            }
            if (protocol.needsPreparation()) {
                String pair = protocol.record("active").optString("id");
                listener.onPrepareUnpair();
                edit(p -> p.finishPreparation(pair));
            }
            long ready = protocol.db.number("ready");
            if (ready != 0) {
                if (!draining()) listener.onLinkReady();
                edit(p -> {
                    if (p.db.number("ready") == ready) {
                        p.db.set("ready", null);
                        p.advance = true;
                    }
                });
            }
        }
    }
}
