package com.tailoring24.updates;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Test;

/** 116 (review 8197725208, Art 8174380363): no periodic update polling. A look on app open, at most hourly. */
public class NoPollingTest {
    @Test public void atMostHourlyOnOpen() {
        assertEquals(60 * 60_000L, UpdateAvailability.PERIOD);
    }

    @Test public void noPeriodicJobAnywhereInTheApp() throws Exception {
        File root = new File("src/main/java");
        try (java.util.stream.Stream<java.nio.file.Path> s = Files.walk(root.toPath())) {
            s.filter(p -> p.toString().endsWith(".java") || p.toString().endsWith(".kt")).forEach(p -> {
                try {
                    String t = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                    assertFalse(p + " schedules a periodic job", t.contains("setPeriodic("));
                } catch (java.io.IOException e) { throw new RuntimeException(e); }
            });
        }
    }
}
