package medichine.mediacationalert.mytherapy.activity;

import android.content.Context;

import androidx.appcompat.widget.SwitchCompat;

import medichine.mediacationalert.mytherapy.R;
import medichine.mediacationalert.mytherapy.companion.CompanionLink;
import medichine.mediacationalert.mytherapy.utils.PhoneCompanionData;
import medichine.mediacationalert.mytherapy.utils.Prefs;

final class SimultaneousRemindersSwitch extends SwitchCompat {
    SimultaneousRemindersSwitch(Context context) {
        super(context);
        Prefs prefs = new Prefs(context);
        setText(context.getString(R.string.simultaneous_reminders) + "\n"
                + context.getString(R.string.simultaneous_reminders_summary));
        setChecked(prefs.getSimultaneousReminders());
        updateBinding();
        setOnCheckedChangeListener((button, checked) -> {
            updateBinding();
            if (isEnabled()) {
                PhoneCompanionData.setSimultaneousReminders(context, checked);
            } else {
                setChecked(prefs.getSimultaneousReminders());
            }
        });
    }

    void updateBinding() {
        setEnabled(CompanionLink.isConfirmed(getContext()));
    }
}
