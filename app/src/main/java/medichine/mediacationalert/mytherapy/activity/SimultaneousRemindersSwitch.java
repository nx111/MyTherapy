package medichine.mediacationalert.mytherapy.activity;

import android.content.Context;

import androidx.appcompat.widget.SwitchCompat;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.wearable.CapabilityClient;
import com.google.android.gms.wearable.CapabilityClient.OnCapabilityChangedListener;
import com.google.android.gms.wearable.CapabilityInfo;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.Wearable;

import medichine.mediacationalert.mytherapy.R;
import medichine.mediacationalert.mytherapy.companion.CompanionLink;
import medichine.mediacationalert.mytherapy.utils.PhoneCompanionData;
import medichine.mediacationalert.mytherapy.utils.Prefs;

final class SimultaneousRemindersSwitch extends SwitchCompat {
    interface WatchCapabilities {
        Task<Void> addListener(OnCapabilityChangedListener listener);
        void removeListener(OnCapabilityChangedListener listener);
        Task<CapabilityInfo> getReachableWatches();
    }

    private final WatchCapabilities capabilities;
    private final Prefs prefs;
    private OnCapabilityChangedListener listener;
    private boolean listening;
    private String pair = "";
    private String peer = "";
    private int queryGeneration;

    SimultaneousRemindersSwitch(Context context) {
        this(context, watchCapabilities(Wearable.getCapabilityClient(context)));
    }

    SimultaneousRemindersSwitch(Context context, WatchCapabilities capabilities) {
        super(context);
        this.capabilities = capabilities;
        prefs = new Prefs(context);
        setText(context.getString(R.string.simultaneous_reminders) + "\n"
                + context.getString(R.string.simultaneous_reminders_summary));
        setChecked(prefs.getSimultaneousReminders());
        setEnabled(false);
        setOnCheckedChangeListener((button, enabled) -> {
            if (isEnabled() && hasCurrentBinding()) {
                PhoneCompanionData.setSimultaneousReminders(context, enabled);
            } else {
                setChecked(prefs.getSimultaneousReminders());
            }
        });
    }

    void startWatching() {
        if (listener != null) return;
        setChecked(prefs.getSimultaneousReminders());
        OnCapabilityChangedListener newListener = new OnCapabilityChangedListener() {
            @Override public void onCapabilityChanged(CapabilityInfo info) {
                if (listener == this && listening) checkReachability();
            }
        };
        listener = newListener;
        capabilities.addListener(newListener).addOnSuccessListener(unused -> {
            if (listener != newListener) return;
            listening = true;
            checkReachability();
        });
    }

    void stopWatching() {
        if (listener == null) return;
        listening = false;
        ++queryGeneration;
        setEnabled(false);
        capabilities.removeListener(listener);
        listener = null;
    }

    void bindingChanged() {
        if (listening && !hasCurrentBinding()) checkReachability();
    }

    private String confirmedPair() {
        return CompanionLink.isConfirmed(getContext()) ? CompanionLink.pairId(getContext()) : "";
    }

    private boolean hasCurrentBinding() {
        return pair.equals(confirmedPair())
                && (pair.isEmpty() || peer.equals(CompanionLink.peerId(getContext())));
    }

    private void checkReachability() {
        int generation = ++queryGeneration;
        setEnabled(false);
        pair = confirmedPair();
        peer = pair.isEmpty() ? "" : CompanionLink.peerId(getContext());
        if (peer.isEmpty()) return;
        capabilities.getReachableWatches().addOnSuccessListener(info -> {
            if (generation != queryGeneration || !hasCurrentBinding()) return;
            for (Node node : info.getNodes()) {
                if (peer.equals(node.getId())) {
                    setEnabled(true);
                    return;
                }
            }
        });
    }

    private static WatchCapabilities watchCapabilities(CapabilityClient client) {
        return new WatchCapabilities() {
            @Override public Task<Void> addListener(OnCapabilityChangedListener listener) {
                return client.addListener(listener, CompanionLink.WATCH_CAPABILITY);
            }

            @Override public void removeListener(OnCapabilityChangedListener listener) {
                client.removeListener(listener, CompanionLink.WATCH_CAPABILITY);
            }

            @Override public Task<CapabilityInfo> getReachableWatches() {
                return client.getCapability(CompanionLink.WATCH_CAPABILITY, CapabilityClient.FILTER_REACHABLE);
            }
        };
    }
}
