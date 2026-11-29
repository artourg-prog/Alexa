package com.tailoring24.diagnostics;
import java.time.*;
/** The shop clock, independent of a tablet's display timezone. */
public final class DiagnosticWindow {
    public static final ZoneId SHOP=ZoneId.of("America/Los_Angeles");
    private DiagnosticWindow(){}
    public static ZonedDateTime at(long millis){return Instant.ofEpochMilli(millis).atZone(SHOP);}
    public static boolean allowed(long millis,boolean busy,String lastDay){ZonedDateTime n=at(millis);return n.getHour()>=19&&!busy&&!n.toLocalDate().toString().equals(lastDay);}
    public static long delay(long millis,String lastDay){ZonedDateTime n=at(millis),next=n.toLocalDate().atTime(19,0).atZone(SHOP);
        if(n.getHour()>=19){if(n.toLocalDate().toString().equals(lastDay))next=next.plusDays(1);else return 60000;}
        return Math.max(60000,Duration.between(n,next).toMillis());}
}
