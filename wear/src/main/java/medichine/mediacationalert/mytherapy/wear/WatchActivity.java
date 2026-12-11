package medichine.mediacationalert.mytherapy.wear;

import android.Manifest;
import android.app.Activity;
import android.app.KeyguardManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import medichine.mediacationalert.mytherapy.companion.CompanionLink;
import com.google.android.gms.wearable.CapabilityClient;
import com.google.android.gms.wearable.Wearable;

import org.json.JSONArray;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class WatchActivity extends Activity {
    private static final int ACCENT = 0xff99e7d3;
    private static final int SOFT = 0xffb5c6c1;
    private static final int NOTIFICATION_PERMISSION = 1;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.US);
    private static final DateTimeFormatter DAY_TIME = DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.CHINA);
    // Keep local journal reads and writes ordered while the sync queue waits for transport.
    static final ExecutorService LOCAL = Executors.newSingleThreadExecutor();

    private ScrollView scroll;
    private LinearLayout column;
    private String selected = "", selectedPair = "", alarmTag = "";
    private boolean delay, settings, confirmUnpair, active, loading, invalidated;
    private boolean savingDose, changingLink;
    private int limit = 8;
    private final Handler handler = new Handler(android.os.Looper.getMainLooper());
    private final Runnable tick = () -> {
        WatchRuntime.wake(this);
        reload();
    };
    private boolean watchingPhone;
    private final CapabilityClient.OnCapabilityChangedListener phoneChanges = info -> reload();
    private final BroadcastReceiver updates = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { reload(); }
    };

    private static class ViewState {
        String pair, peer, peerId, account, code, pendingAccount, pendingId;
        boolean draining;
        long received;
        int pending;
        DoseBook book;
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_HORIZONTAL);
        int inset = Math.round(getResources().getDisplayMetrics().widthPixels * .125f);
        column.setPadding(inset, dp(32), inset, dp(40));
        scroll.addView(column);
        setContentView(scroll);
        if (saved == null) readIntent(getIntent());
        else {
            selected = saved.getString("stamp", "");
            selectedPair = saved.getString("pair", "");
            delay = saved.getBoolean("delay");
            settings = saved.getBoolean("settings");
            alarmMode(saved.getString(WatchAlarms.EXTRA_ALARM_TAG, ""));
        }
        label("正在读取用药计划", 15, SOFT);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("pair", selectedPair);
        state.putString("stamp", selected);
        state.putBoolean("delay", delay);
        state.putBoolean("settings", settings);
        state.putString(WatchAlarms.EXTRA_ALARM_TAG, alarmTag);
    }
    private void readIntent(Intent i) {
        selected = i.getStringExtra("stamp") == null ? "" : i.getStringExtra("stamp");
        selectedPair = i.getStringExtra("pair") == null ? "" : i.getStringExtra("pair");
        delay = i.getBooleanExtra("delay", false);
        settings = confirmUnpair = false;
        String tag = i.getComponent() != null && WatchAlarms.ALARM_ENTRY.equals(i.getComponent().getClassName())
                ? i.getStringExtra(WatchAlarms.EXTRA_ALARM_TAG) : null;
        alarmMode(tag == null ? "" : tag);
    }

    private void alarmMode(String tag) {
        alarmTag = tag;
        setShowWhenLocked(!tag.isEmpty());
        setTurnScreenOn(!tag.isEmpty());
    }
    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        readIntent(i);
        WatchRingService.retryWhenVisible(this, alarmTag);
        top();
        reload();
    }
    @Override protected void onResume() {
        super.onResume();
        active = true;
        WatchRingService.retryWhenVisible(this, alarmTag);
        IntentFilter filter = new IntentFilter(WatchRuntime.CHANGED);
        filter.addAction(CompanionLink.ACTION_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(updates, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(updates, filter);
        WatchRuntime.wake(this);
        reload();
    }
    @Override protected void onPause() {
        active = false;
        watchPhone(false);
        handler.removeCallbacks(tick);
        unregisterReceiver(updates);
        super.onPause();
    }

    private void reload() {
        if (!active) return;
        handler.removeCallbacks(tick);
        if (loading) { invalidated = true; return; }
        loading = true;
        LOCAL.execute(() -> {
            try {
                ViewState s = new ViewState();
                s.pair = CompanionLink.pairId(this);
                s.peer = CompanionLink.peerName(this);
                s.peerId = CompanionLink.peerId(this);
                s.account = CompanionLink.accountName(this);
                boolean linkDraining = CompanionLink.isDraining(this);
                s.pendingId = CompanionLink.pendingId(this);
                s.code = CompanionLink.pendingCode(this);
                s.pendingAccount = CompanionLink.pendingAccountName(this);
                s.pending = CompanionLink.queued(this);
                synchronized (WatchStore.class) {
                    WatchStore store = new WatchStore(this);
                    s.draining = linkDraining || store.closing(s.pair);
                    s.received = store.received(s.pair);
                    JSONArray edits = store.edits(s.pair);
                    s.pending += WatchRuntime.unsent(edits);
                    s.book = store.book(s.pair, edits, System.currentTimeMillis());
                }
                if (!s.pair.equals(CompanionLink.pairId(this))
                        || !s.pendingId.equals(CompanionLink.pendingId(this))
                        || linkDraining != CompanionLink.isDraining(this)) {
                    runOnUiThread(() -> {
                        loading = invalidated = false;
                        reload();
                    });
                    return;
                }
                runOnUiThread(() -> {
                    loading = false;
                    if (!active) return;
                    render(s);
                    if (invalidated) { invalidated = false; reload(); }
                    else if (!settings && !s.draining && s.code.isEmpty() && s.received != 0) {
                        long next = s.book.nextWake == 0 ? s.book.nextDay : Math.min(s.book.nextWake, s.book.nextDay);
                        handler.postDelayed(tick, Math.max(0, next - System.currentTimeMillis()));
                    }
                });
            } catch (Exception e) {
                Log.e("WatchView", "Read failed", e);
                runOnUiThread(() -> {
                    loading = false;
                    if (!active) return;
                    column.removeAllViews();
                    label("暂时无法读取提醒", 18, Color.WHITE);
                    button("重试", this::reload);
                    if (invalidated) { invalidated = false; reload(); }
                });
            }
        });
    }

    private void render(ViewState s) {
        int y = scroll.getScrollY();
        column.removeAllViews();
        if (!alarmTag.isEmpty()) {
            DoseBook.Group group = s.pair.equals(selectedPair) ? s.book.groups.get(selected) : null;
            KeyguardManager keyguard = getSystemService(KeyguardManager.class);
            boolean due = group != null && group.doses.stream().anyMatch(d ->
                    alarmTag.endsWith("|" + d.phase.name()));
            if (!due || !alarmTag.equals(WatchRingService.ringingTag())) {
                alarmMode("");
                if (keyguard.isDeviceLocked()) { finish(); return; }
            } else if (keyguard.isDeviceLocked()) {
                title("用药提醒");
                button("解锁查看", () -> keyguard.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                    @Override public void onDismissSucceeded() { reload(); }
                }));
                button("停止提醒", () -> { WatchRingService.dismiss(alarmTag); finish(); });
                return;
            }
        }
        if (!s.pair.isEmpty() && s.code.isEmpty()) requestNotifications(true);
        if (!s.pair.equals(selectedPair)) {
            selected = "";
            delay = confirmUnpair = false;
            selectedPair = s.pair;
        }
        watchPhone(s.code.isEmpty() && !s.pair.isEmpty() && (settings || s.draining));
        if (!s.code.isEmpty()) {
            title("确认配对");
            label(s.pendingAccount, 16, Color.WHITE);
            label("核对手机上的配对码", 13, SOFT);
            label(s.code, 28, ACCENT);
            button("确认绑定", () -> linkWork(() -> CompanionLink.acceptPair(this, s.pendingId)));
            button("拒绝", () -> linkWork(() -> CompanionLink.cancelPair(this, s.pendingId)));
        } else if (s.pair.isEmpty()) {
            title("连接手机");
            label("请在手机 MyTherapy 中选择账户并发起手表配对。", 15, SOFT);
            permissions(false);
        } else if (settings || s.draining) {
            title("连接与提醒");
            permissions(true);
            label(s.account + " · " + s.peer, 16, Color.WHITE);
            TextView connection = label("正在检查手机连接", 13, SOFT);
            Wearable.getCapabilityClient(this).getCapability(CompanionLink.PHONE_CAPABILITY, CapabilityClient.FILTER_REACHABLE)
                    .addOnSuccessListener(this, info -> connection.setText(info.getNodes().stream()
                            .anyMatch(node -> node.getId().equals(s.peerId)) ? "手机已连接" : "手机离线"))
                    .addOnFailureListener(this, error -> connection.setText("手机连接状态未知"));
            label(s.draining ? "正在同步并解除绑定" : "已绑定 · 待同步 " + s.pending, 15, ACCENT);
            label(s.received == 0 ? "正在同步用药计划" : "最近同步 " + format(s.received, DAY_TIME), 13, SOFT);
            if (s.book.nextWake > 0) {
                String nextReminder = WatchAlarms.isSystemNext(this, s.book.nextWake)
                        ? "系统下一闹钟 " : "下次计划提醒 ";
                label(nextReminder + format(s.book.nextWake, DAY_TIME), 13, SOFT);
            }
            button("立即同步", () -> linkWork(() -> CompanionLink.refresh(this)));
            Intent fullScreen = new Intent("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT", packageUri());
            if (Build.VERSION.SDK_INT >= 34 && fullScreen.resolveActivity(getPackageManager()) != null) {
                button("设置锁屏提醒", () -> launch(fullScreen));
            }
            if (!s.draining) {
                if (confirmUnpair) {
                    label("待同步操作送达后解除绑定？", 15, Color.WHITE);
                    button("确认解除绑定", () -> linkWork(() -> {
                        if (s.pair.equals(CompanionLink.pairId(this))) {
                            WatchRuntime.reconcile(this);
                            synchronized (WatchStore.class) {
                                if (WatchRuntime.unsent(new WatchStore(this).edits(s.pair)) != 0)
                                    throw new IllegalStateException("Handoff pending");
                            }
                            if (s.pair.equals(CompanionLink.pairId(this))) CompanionLink.unpairWhenSynced(this);
                        }
                    }));
                    button("取消", () -> { confirmUnpair = false; reload(); });
                } else button("解除绑定", () -> { confirmUnpair = true; top(); reload(); });
                button("返回剂次", this::home);
            }
        } else if (s.book.groups.containsKey(selected)) {
            detail(s, s.book.groups.get(selected));
        } else {
            selected = "";
            title("用药提醒");
            String ringing = WatchRingService.ringingTag();
            if (ringing != null) button("停止提醒", () -> {
                WatchRingService.dismiss(ringing);
                reload();
            });
            button("设置\n" + s.account + " · 待同步 " + s.pending, () -> { settings = true; top(); reload(); });
            permissions(false);
            if (s.received == 0) {
                label("正在同步用药计划", 16, SOFT);
                button("重新同步", () -> linkWork(() -> CompanionLink.refresh(this)));
            } else if (s.book.groups.isEmpty()) label("未来七天没有提醒", 16, SOFT);
            else {
                // Bring actionable overdue groups to the top even if an earlier group is complete.
                int shown = 0;
                for (boolean due : new boolean[]{true, false}) {
                    boolean heading = false;
                    for (DoseBook.Group group : s.book.groups.values()) {
                        boolean needsAction = group.doses.stream().anyMatch(d ->
                                d.phase == DoseBook.Phase.DUE || d.phase == DoseBook.Phase.REVIEW_DUE);
                        if (due != needsAction || shown >= limit) continue;
                        if (!heading) { label(due ? "待处理剂次" : "近期剂次", 14, ACCENT); heading = true; }
                        DoseBook.Dose first = group.doses.get(0);
                        String when = group.today ? format(first.scheduled, CLOCK) : format(first.scheduled, DAY_TIME);
                        String names = group.doses.size() == 1 ? first.plan.optString("title") : group.doses.size() + " 项用药";
                        button(when + "  " + names + "\n" + summary(group), () -> {
                            selected = group.stamp; delay = false; top(); reload();
                        });
                        shown++;
                    }
                }
                if (shown < s.book.groups.size()) button("更多剂次", () -> { limit += 8; reload(); });
            }
        }
        scroll.post(() -> scroll.scrollTo(0, y));
    }

    private void watchPhone(boolean enable) {
        if (watchingPhone == enable) return;
        watchingPhone = enable;
        CapabilityClient client = Wearable.getCapabilityClient(this);
        if (enable) client.addListener(phoneChanges, CompanionLink.PHONE_CAPABILITY);
        else client.removeListener(phoneChanges, CompanionLink.PHONE_CAPABILITY);
    }

    private static String format(long at, DateTimeFormatter f) {
        return f.format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()));
    }
    private String phase(DoseBook.Dose d) {
        switch (d.phase) {
            case DUE: return "待服药";
            case SNOOZED: return "延后至 " + format(d.trigger, CLOCK);
            case TAKEN: return "已服药";
            case REVIEW_DUE: return "待复核";
            case REVIEWED: return "已复核";
            case SKIPPED: return "已跳过";
            default: return "未到点";
        }
    }
    private String summary(DoseBook.Group group) {
        java.util.LinkedHashSet<String> phases = new java.util.LinkedHashSet<>();
        for (DoseBook.Dose d : group.doses) phases.add(phase(d));
        return String.join(" · ", phases);
    }
    private void detail(ViewState s, DoseBook.Group group) {
        title(format(group.doses.get(0).scheduled, group.today ? CLOCK : DAY_TIME));
		if(!delay){
            actionButton(s, group, "take", 0, "服药");
            actionButton(s, group, "review", 0, "复核");
		}
        if (!alarmTag.isEmpty()) button("停止提醒", () -> {
            WatchRingService.dismiss(alarmTag);
            alarmMode("");
            reload();
        });
        for (DoseBook.Dose d : group.doses) {
            label(d.label(), 17, Color.WHITE);
            label(phase(d), 13, ACCENT);
        }
        if (delay) {
            label("延迟: ", 16, Color.WHITE);
            for (int minutes : new int[]{10, 20, 30, 60}) actionButton(s, group, "snooze", minutes, minutes + " 分钟");
        } else {
            actionButton(s, group, "skip", 0, "跳过");
            if (group.doses.stream().anyMatch(d -> d.allows("snooze"))) {
                button("延迟", () -> { delay = true; top(); reload(); });
            }
        }
		if (delay) {
            button("返回", () -> { delay = false; top(); reload(); });
		} else {
            button("返回剂次", this::home);
		}
    }
    private void actionButton(ViewState s, DoseBook.Group group, String verb, int minutes, String text) {
        int[] ids = group.doses.stream().filter(d -> d.allows(verb)).mapToInt(d -> d.id).toArray();
        if (ids.length == 0) return;
        button(text + (ids.length > 1 ? " · " + ids.length + " 项" : ""), () -> {
            if (savingDose) return;
            savingDose = true;
            long at = System.currentTimeMillis();
            delay = false;
            LOCAL.execute(() -> {
                try {
                    WatchRuntime.click(this, s.pair, group.stamp, verb, minutes, ids, at);
                    WatchRuntime.wake(this);
                } catch (Exception e) { actionFailed(e); }
                runOnUiThread(() -> { savingDose = false; reload(); });
            });
        });
    }

    private void permissions(boolean onSettingsPage) {
        NotificationChannel doses = WatchAlarms.channel(this);
        Intent notifications = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        boolean enabled = getSystemService(NotificationManager.class).areNotificationsEnabled();
        if (!enabled && !onSettingsPage) {
            button("开启提醒通知", () -> { if (!requestNotifications(false)) launch(notifications); });
        } else if (onSettingsPage || doses.getImportance() < NotificationManager.IMPORTANCE_HIGH) {
            Intent channel = new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                    .putExtra(Settings.EXTRA_CHANNEL_ID, WatchAlarms.CHANNEL);
            button("设置提醒通知", () -> {
                if (enabled) launch(channel, notifications);
                else launch(notifications);
            });
        }
        if (!WatchAlarms.exact(this)) button("允许准时提醒", () -> launch(
                new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri())));
    }

    private boolean requestNotifications(boolean automatic) {
        String permission = Manifest.permission.POST_NOTIFICATIONS;
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) return false;
        if (getPreferences(0).getBoolean("asked", false) && (automatic || !shouldShowRequestPermissionRationale(permission))) {
            return false;
        }
        getPreferences(0).edit().putBoolean("asked", true).apply();
        requestPermissions(new String[]{permission}, NOTIFICATION_PERMISSION);
        return true;
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == NOTIFICATION_PERMISSION) {
            WatchRuntime.wake(this);
            reload();
        }
    }

    private Uri packageUri() { return Uri.fromParts("package", getPackageName(), null); }

    private void launch(Intent... intents) {
        for (Intent intent : intents) {
            try { startActivity(intent); return; }
            catch (ActivityNotFoundException ignored) { }
        }
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()));
    }
    private interface Task { void run() throws Exception; }
    private void linkWork(Task task) {
        if (changingLink) return;
        changingLink = true;
        WatchRuntime.WORK.execute(() -> {
            try { task.run(); WatchRuntime.reconcile(this); }
            catch (Exception e) { actionFailed(e); }
            runOnUiThread(() -> { changingLink = false; reload(); });
        });
    }

    private void actionFailed(Exception e) {
        Log.e("WatchView", "Action failed", e);
        runOnUiThread(() -> {
            if (active) Toast.makeText(this, "操作未完成，请重试", Toast.LENGTH_SHORT).show();
        });
    }

    private void top() { scroll.scrollTo(0, 0); }
    private void home() {
        WatchRingService.dismiss(alarmTag);
        alarmMode("");
        selected = "";
        settings = delay = confirmUnpair = false;
        top();
        reload();
    }
    @Override public void onBackPressed() {
        if (delay) { delay = false; top(); reload(); }
        else if (settings || !selected.isEmpty()) home();
        else super.onBackPressed();
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private void title(String text) { label(text, 22, Color.WHITE).setTypeface(Typeface.DEFAULT, Typeface.BOLD); }
    private TextView label(String text, int size, int color) {
        TextView v = new TextView(this);
        v.setGravity(Gravity.CENTER);
        v.setTextColor(color);
        v.setTextSize(size);
        v.setText(text);
        v.setPadding(dp(3), dp(3), dp(3), dp(3));
        column.addView(v);
        return v;
    }
    private void button(String text, Runnable run) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setMinHeight(dp(48));
        b.setPadding(dp(8), dp(5), dp(8), dp(5));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xff19362f);
        bg.setCornerRadius(dp(24));
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x448ddac6), bg, null));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(4);
        column.addView(b, lp);
        b.setOnClickListener(v -> run.run());
    }
}
