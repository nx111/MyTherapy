package medichine.mediacationalert.mytherapy.companion;

import android.app.job.JobParameters;
import android.app.job.JobService;

import java.util.concurrent.Future;

/** Fallback retry wake-up for outstanding handshakes, revocations and outboxes. */
public final class CompanionRetryService extends JobService {
    private Future<?> attempt;

    @Override public boolean onStartJob(JobParameters params) {
        attempt = LinkRuntime.get(this).job(pending -> jobFinished(params, pending));
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        attempt.cancel(false);
        return true;
    }
}
