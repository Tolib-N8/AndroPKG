package dev.andropkg.test.downloads;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Needs a network. */
public class NetJob extends JobService {
    @Override
    public boolean onStartJob(JobParameters p) {
        Say.log("job started, network=" + (p.getNetwork() != null));
        return p.getJobId() == 2;  // (2 goes on until it is stopped)
    }

    @Override
    public boolean onStopJob(JobParameters p) {
        Say.log("job stopped");
        return false;
    }
}
