package com.tailoring24.updates;
import android.app.job.*;
public final class AvailabilityJob extends JobService {
 public boolean onStartJob(JobParameters p){if(!UpdateAvailability.busy.compareAndSet(false,true)){jobFinished(p,true);return false;}
  UpdateAvailability.lane.execute(()->{boolean retry=false;try{UpdateAvailability.check(getApplicationContext());}catch(Exception e){retry=true;}finally{UpdateAvailability.busy.set(false);jobFinished(p,retry);}});return true;}
 public boolean onStopJob(JobParameters p){return true;}
}
