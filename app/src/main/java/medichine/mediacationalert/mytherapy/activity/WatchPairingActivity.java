package medichine.mediacationalert.mytherapy.activity;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.MenuItem;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;

import com.google.android.gms.wearable.CapabilityClient;
import com.google.android.gms.wearable.CapabilityInfo;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.Wearable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import medichine.mediacationalert.mytherapy.R;
import medichine.mediacationalert.mytherapy.companion.CompanionLink;
import medichine.mediacationalert.mytherapy.model.Account;
import medichine.mediacationalert.mytherapy.utils.ReminderDatabase;

public class WatchPairingActivity extends AppCompatActivity {
    private final List<Node> watches = new ArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable updateCode = this::render;
    private final CapabilityClient.OnCapabilityChangedListener discovery = this::showDevices;
    private final BroadcastReceiver linkChanges = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            render();
        }
    };

    private LinearLayout content;
    private List<Account> accounts;
    private Account selected;
    private boolean searching;
    private boolean unavailable;
    private boolean visible;
    private int searchGeneration;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        try (ReminderDatabase database = new ReminderDatabase(this)) {
            accounts = database.getAccounts();
            int accountId = state == null ? database.getCurrentAccountId() : state.getInt("account");
            for (Account account : accounts) {
                if (account.mId == accountId) selected = account;
            }
            if (selected == null && !accounts.isEmpty()) selected = accounts.get(0);
        }
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        Toolbar toolbar = new Toolbar(this);
        toolbar.setTitle(R.string.watch_pairing);
        page.addView(toolbar, -1, dp(56));
        ScrollView scroll = new ScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(12), dp(20), dp(24));
        scroll.addView(content);
        page.addView(scroll, -1, -1);
        setContentView(page);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) getSupportActionBar().setDisplayHomeAsUpEnabled(true);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (selected != null) out.putInt("account", selected.mId);
    }

    @Override public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        IntentFilter filter = new IntentFilter(CompanionLink.ACTION_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(linkChanges, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(linkChanges, filter);
        }
        Wearable.getCapabilityClient(this).addListener(discovery, CompanionLink.WATCH_CAPABILITY);
        search();
        CompanionLink.refresh(this);
    }

    @Override protected void onStop() {
        visible = false;
        ++searchGeneration;
        handler.removeCallbacks(updateCode);
        Wearable.getCapabilityClient(this).removeListener(discovery, CompanionLink.WATCH_CAPABILITY);
        unregisterReceiver(linkChanges);
        super.onStop();
    }

    private void search() {
        int generation = ++searchGeneration;
        searching = true;
        unavailable = false;
        render();
        Wearable.getCapabilityClient(this)
                .getCapability(CompanionLink.WATCH_CAPABILITY, CapabilityClient.FILTER_REACHABLE)
                .addOnSuccessListener(this, result -> {
                    if (generation == searchGeneration) showDevices(result);
                })
                .addOnFailureListener(this, error -> {
                    if (generation != searchGeneration) return;
                    watches.clear();
                    searching = false;
                    unavailable = true;
                    render();
                });
    }

    private void showDevices(CapabilityInfo info) {
        if (!visible) return;
        ++searchGeneration;
        watches.clear();
        watches.addAll(info.getNodes());
        watches.sort(Comparator.comparing(Node::getDisplayName));
        searching = false;
        unavailable = false;
        render();
    }

    private void render() {
        if (!visible) return;
        handler.removeCallbacks(updateCode);
        content.removeAllViews();
        if (!CompanionLink.pairId(this).isEmpty()) {
            String peerId = CompanionLink.peerId(this);
            boolean reachable = false;
            for (Node watch : watches) {
                if (watch.getId().equals(peerId)) reachable = true;
            }
            label(CompanionLink.peerName(this), 22);
            label(getString(R.string.watch_account_label, CompanionLink.accountName(this)), 18);
            label(getString(unavailable ? R.string.watch_unavailable : reachable
                    ? R.string.watch_connected : R.string.watch_offline), 16);
            int pending = CompanionLink.queued(this);
            if (pending > 0) label(getString(R.string.watch_queued, pending), 16);
            if (CompanionLink.isDraining(this)) label(getString(R.string.watch_waiting_unpair), 16);
            button(getString(R.string.watch_sync), v -> {
                search();
                CompanionLink.refresh(this);
            });
            button(getString(R.string.watch_unpair), v -> showUnpair());
            return;
        }
        String code = CompanionLink.pendingCode(this);
        if (!code.isEmpty()) {
            String displayedId = CompanionLink.pendingId(this);
            label(getString(R.string.watch_verify), 22);
            label(code, 36).setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            label(getString(R.string.watch_code_help, CompanionLink.pendingAccountName(this)), 16);
            button(getString(R.string.cancel), v -> {
                CompanionLink.cancelPair(this, displayedId);
                render();
            });
            handler.postDelayed(updateCode, 5000);
            return;
        }
        if (selected != null) {
            button(getString(R.string.watch_account_label, selected.mName), v -> chooseAccount());
        }
        label(getString(R.string.watch_choose_device), 22);
        label(getString(R.string.watch_start_help), 16);
        for (Node watch : watches) {
            Button pair = button(watch.getDisplayName(), v -> {
                CompanionLink.requestPair(this, watch.getId(), watch.getDisplayName(),
                        selected.mId, selected.mName);
                render();
            });
            pair.setEnabled(selected != null);
        }
        if (watches.isEmpty()) {
            label(getString(unavailable ? R.string.watch_unavailable
                    : searching ? R.string.watch_searching : R.string.watch_none), 16);
        }
        button(getString(R.string.watch_refresh), v -> search());
    }

    private void chooseAccount() {
        String[] names = new String[accounts.size()];
        for (int i = 0; i < accounts.size(); i++) names[i] = accounts.get(i).mName;
        new AlertDialog.Builder(this).setTitle(R.string.watch_choose_account)
                .setSingleChoiceItems(names, accounts.indexOf(selected), (dialog, index) -> {
                    selected = accounts.get(index);
                    dialog.dismiss();
                    render();
                }).setNegativeButton(R.string.cancel, null).show();
    }

    private void showUnpair() {
        new AlertDialog.Builder(this).setTitle(R.string.watch_unpair)
                .setMessage(R.string.watch_unpair_help)
                .setPositiveButton(R.string.watch_unpair_after_sync, (dialog, which) -> {
                    CompanionLink.unpairWhenSynced(this);
                    Toast.makeText(this, R.string.watch_waiting_unpair, Toast.LENGTH_SHORT).show();
                })
                .setNeutralButton(R.string.watch_revoke, (dialog, which) -> {
                    CompanionLink.unpair(this);
                    render();
                }).setNegativeButton(R.string.cancel, null).show();
    }

    private TextView label(String value, int sp) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextColor(getColor(R.color.text_primary));
        text.setTextSize(sp);
        text.setPadding(0, dp(8), 0, dp(8));
        content.addView(text);
        return text;
    }

    private Button button(String text, View.OnClickListener click) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setOnClickListener(click);
        content.addView(button);
        return button;
    }

    private int dp(int size) {
        return Math.round(getResources().getDisplayMetrics().density * size);
    }
}
