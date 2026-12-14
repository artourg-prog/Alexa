package com.tailoring24.updates;
import android.content.*;
public final class AvailabilityBoot extends BroadcastReceiver {public void onReceive(Context c,Intent i){UpdateAvailability.clearInstalled(c);UpdateAvailability.schedule(c);}}
