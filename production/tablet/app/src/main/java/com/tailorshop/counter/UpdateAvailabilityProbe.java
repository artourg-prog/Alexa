package com.tailorshop.counter;
import android.content.Context;
public final class UpdateAvailabilityProbe {public static com.tailoring24.updates.UpdateAvailability.Offer probe(Context c)throws Exception{return Updater.INSTANCE.peekUpdate(c);}
 /** 116: the "updates" push installs with Sofia's own checks (Updater.checkAndInstall), never another way. */
 public static void install(Context c)throws Exception{Updater.INSTANCE.checkAndInstall(c, m -> kotlin.Unit.INSTANCE);}}
