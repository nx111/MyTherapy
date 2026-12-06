package medichine.mediacationalert.mytherapy.wear;

import medichine.mediacationalert.mytherapy.utils.Reminder;
import medichine.mediacationalert.mytherapy.companion.CompanionLink;
import medichine.mediacationalert.mytherapy.utils.ReminderSchedule;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Calendar;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** One projection of the phone snapshot and the watch's unconfirmed edits. */
final class DoseBook {
    static final long MINUTE = 60_000L;
    static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("d/M/uuuu H:mm", Locale.US);

    enum Phase { UPCOMING, DUE, SNOOZED, TAKEN, REVIEW_DUE, REVIEWED, SKIPPED }

    static final class Dose {
        final JSONObject plan;
        final JSONObject state;
        final long scheduled, trigger;
        final int id;
        final Phase phase;
        final boolean actionableDay;

        Dose(JSONObject plan, JSONObject state, long scheduled, long now, boolean actionableDay) throws JSONException {
            this.plan = plan;
            this.state = state;
            this.scheduled = scheduled;
            this.actionableDay = actionableDay;
            id = plan.getInt("id");
            long taken = state.optLong("takenAt");
            long snooze = state.optLong("snoozedUntil");
            if (taken > 0) {
                trigger = ReminderSchedule.reviewDueAtMillis(scheduled, taken);
                phase = state.optBoolean("reviewed") ? Phase.REVIEWED
                        : actionableDay && trigger <= now ? Phase.REVIEW_DUE : Phase.TAKEN;
            } else if (state.optBoolean("skipped")) {
                phase = Phase.SKIPPED;
                trigger = 0;
            } else {
                trigger = Math.max(scheduled, snooze);
                phase = trigger <= now ? Phase.DUE : snooze > scheduled ? Phase.SNOOZED : Phase.UPCOMING;
            }
        }

        boolean allows(String action) {
            if (!actionableDay) return false;
            switch (action) {
                case "review": return phase == Phase.REVIEW_DUE;
                case "snooze": return phase == Phase.DUE;
                case "take":
                case "skip": return phase == Phase.DUE || phase == Phase.UPCOMING || phase == Phase.SNOOZED;
                default: return false;
            }
        }

        String label() {
            return plan.optString("title") + " · " + plan.optString("dose");
        }
    }

    static final class Group {
        final String stamp;
        final boolean today;
        final List<Dose> doses = new ArrayList<>();
        Group(String stamp, boolean today) {
            this.stamp = stamp;
            this.today = today;
        }

        JSONObject action(String verb, long now, int minutes, Set<Integer> displayed) throws JSONException {
            if ("snooze".equals(verb) && minutes != 10 && minutes != 20 && minutes != 30 && minutes != 60) {
                throw new IllegalArgumentException("Unknown snooze duration");
            }
            JSONArray ids = new JSONArray(), items = new JSONArray();
            for (Dose dose : doses) {
                if (!displayed.contains(dose.id) || !dose.allows(verb)) continue;
                ids.put(dose.id);
                items.put(new JSONObject().put("id", dose.id).put("title", dose.plan.getString("title"))
                        .put("dose", dose.plan.get("dose")));
            }
            if (ids.length() == 0) return null;
            return new JSONObject().put("ids", ids).put("items", items).put("scheduledAt", stamp)
                    .put("action", verb).put("at", now).put("until", "snooze".equals(verb) ? now + minutes * MINUTE : 0);
        }
    }

    final Map<String, Group> groups = new LinkedHashMap<>();
    final long nextWake;
    final boolean simultaneous;
    final long nextDay;
    final long cleanupAt;

    DoseBook(JSONObject snapshot, JSONArray edits, long now, ZoneId zone) throws JSONException {
        simultaneous = snapshot.optBoolean(CompanionLink.SIMULTANEOUS_REMINDERS, true);
        LocalDate today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        long start = today.atStartOfDay(zone).toInstant().toEpochMilli();
        long end = today.plusDays(7).atStartOfDay(zone).toInstant().toEpochMilli() - 1;
        nextDay = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
        long next = Long.MAX_VALUE;
        boolean hasDue = false;
        Map<String, JSONObject> states = index(snapshot.getJSONArray("states"));
        for (int i = 0; i < edits.length(); i++) {
            JSONObject entry = edits.getJSONObject(i);
            JSONObject action = entry.getJSONObject("payload");
            JSONArray ids = entry.optJSONArray("remaining");
            if (ids == null) ids = action.getJSONArray("ids");
            for (int j = 0; j < ids.length(); j++) {
                int id = ids.getInt(j);
                String stamp = action.getString("scheduledAt");
                String key = key(id, stamp);
                JSONObject state = states.get(key);
                if (state == null) states.put(key, state = new JSONObject().put("id", id).put("scheduledAt", stamp));
                apply(state, action);
            }
        }
        Map<Integer, List<Calendar>> carriedSnoozes = new LinkedHashMap<>();
        for (JSONObject state : states.values()) {
            if (state.optLong("snoozedUntil") < start || state.optLong("takenAt") > 0 || state.optBoolean("skipped")) continue;
            Calendar scheduled = ReminderSchedule.parseScheduledAt(state.getString("scheduledAt"));
            if (scheduled.getTimeInMillis() < start) {
                carriedSnoozes.computeIfAbsent(state.getInt("id"), k -> new ArrayList<>()).add(scheduled);
            }
        }
        Map<Long, Group> chronological = new TreeMap<>();
        JSONArray plans = snapshot.getJSONArray("plans");
        for (int i = 0; i < plans.length(); i++) {
            JSONObject plan = plans.getJSONObject(i);
            if (!plan.optBoolean("active")) continue;
            String rawTimes = plan.getString("times");
            Reminder reminder = new Reminder(plan.getInt("id"), plan.getString("title"), plan.getString("date"),
                    rawTimes, plan.getString("repeat"), "1", plan.getString("repeatType"),
                    plan.getString("active"), plan.optDouble("dose", 1), "", "", plan.getString("end"), rawTimes);
            int id = reminder.getID();
            List<Calendar> occurrences = ReminderSchedule.occurrencesBetween(reminder, start, end);
            for (Calendar snoozed : carriedSnoozes.getOrDefault(id, Collections.emptyList())) {
                if (ReminderSchedule.hasOccurrenceAt(reminder, ReminderSchedule.format(snoozed))) occurrences.add(snoozed);
            }
            for (Calendar occurrence : occurrences) {
                long scheduled = occurrence.getTimeInMillis();
                String stamp = ReminderSchedule.format(occurrence);
                JSONObject state = states.get(key(id, stamp));
                boolean isToday = scheduled >= start && scheduled < nextDay;
                Group group = chronological.computeIfAbsent(scheduled, k -> new Group(stamp, isToday));
                if (group.doses.stream().anyMatch(d -> d.id == id)) continue;
                Dose dose = new Dose(plan, state == null ? new JSONObject() : state, scheduled, now, scheduled < nextDay);
                group.doses.add(dose);
                if (dose.phase == Phase.DUE || dose.phase == Phase.REVIEW_DUE) hasDue = true;
                if (dose.phase != Phase.REVIEWED && dose.trigger > now
                        && (dose.phase != Phase.TAKEN || !dose.actionableDay || dose.trigger < nextDay)) {
                    next = Math.min(next, dose.trigger);
                }
            }
            // The list shows seven days, but an offline watch must also arm a later course or monthly dose.
            if (next > end) {
                long from = Math.max(end + 1, ReminderSchedule.parseDate(reminder.getDate()).getTimeInMillis());
                Calendar later = ReminderSchedule.nextOccurrenceAfter(reminder, from);
                if (later != null) next = Math.min(next, later.getTimeInMillis());
            }
        }
        for (Group group : chronological.values()) groups.put(group.stamp, group);
        nextWake = next == Long.MAX_VALUE ? 0 : next;
        cleanupAt = hasDue && nextDay < next ? nextDay : 0;
    }

    static String key(int id, String stamp) { return id + "|" + stamp; }

    static Map<String, JSONObject> index(JSONArray rows) throws JSONException {
        Map<String, JSONObject> states = new LinkedHashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            states.put(key(row.getInt("id"), row.getString("scheduledAt")), new JSONObject(row.toString()));
        }
        return states;
    }

    private static void apply(JSONObject state, JSONObject action) throws JSONException {
        // An actual intake wins over a skip on either device.
        long at = action.getLong("at");
        if (at <= state.optLong("resetAt")) return;
        if (state.optLong("takenAt") > 0) {
            if ("take".equals(action.getString("action"))) state.put("takenAt", Math.min(at, state.getLong("takenAt")));
            if ("review".equals(action.getString("action"))) state.put("reviewed", true);
            return;
        }
        if (state.optBoolean("skipped") && !"take".equals(action.getString("action"))) return;
        switch (action.getString("action")) {
            case "take": state.put("takenAt", action.getLong("at")).put("skipped", false); break;
            case "skip": state.put("skipped", true); break;
            case "snooze":
                if (at >= state.optLong("snoozedAt")) state.put("snoozedUntil", action.getLong("until")).put("snoozedAt", at);
                break;
        }
    }
}
