package com.tailoring24.updates;

import static org.junit.Assert.assertFalse;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Test;

/** 118 (Art 8200192790): updates are looked for, downloaded and installed over Wi-Fi AND mobile data. No Wi-Fi-only rule in the update path. */
public class AnyNetworkTest {
    @Test public void noWifiOnlyRuleInTheUpdatePath() throws Exception {
        String[] files = {"src/main/java/com/tailoring24/updates", "src/main/java/com/tailorshop/counter/Updater.kt",
            "src/main/java/com/tailorshop/counter/UpdateAvailabilityProbe.java"};
        for (String f : files) {
            File root = new File(f);
            try (java.util.stream.Stream<java.nio.file.Path> s = Files.walk(root.toPath())) {
                s.filter(p -> p.toString().endsWith(".java") || p.toString().endsWith(".kt")).forEach(p -> {
                    try {
                        String t = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                        for (String rule : new String[] {"NETWORK_TYPE_UNMETERED", "TRANSPORT_WIFI", "NOT_METERED", "isActiveNetworkMetered", "NetworkType.UNMETERED"})
                            assertFalse(p + " has a Wi-Fi-only rule: " + rule, t.contains(rule));
                    } catch (java.io.IOException e) { throw new RuntimeException(e); }
                });
            }
        }
    }
}
