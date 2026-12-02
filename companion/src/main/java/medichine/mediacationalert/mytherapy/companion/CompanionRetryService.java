package medichine.mediacationalert.mytherapy.companion;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Fallback retry wake-up for outstanding handshakes, revocations and outboxes. */
public final class CompanionRetryService extends JobService {
    @Override public boolean onStartJob(JobParameters params) {
        LinkRuntime.get(this).job(() -> jobFinished(params, false));
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        return true;
    }
}
