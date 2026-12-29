package com.tailoring24.updates;
import android.app.job.*;
/** 116 (review 8197725208): never scheduled any more. A 30-minute job left by 115 or older only cancels itself. */
public final class AvailabilityJob extends JobService {
 public boolean onStartJob(JobParameters p){UpdateAvailability.schedule(getApplicationContext());return false;}
 public boolean onStopJob(JobParameters p){return false;}
}
