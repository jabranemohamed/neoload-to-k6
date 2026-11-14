package com.neotys.k6.gui;

import java.io.FileWriter;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;

/**
 * Java Agent that injects "Exporter vers K6" into NeoLoad's GUI.
 */
public class NeoLoadK6Agent {

    static PrintWriter LOG;

    static {
        try {
            // %USERPROFILE%\.neotys may not exist on a fresh Windows profile (NeoLoad keeps its settings in %APPDATA%)
            java.io.File dir = new java.io.File(System.getProperty("user.home"), ".neotys");
            dir.mkdirs();
            LOG = new PrintWriter(new FileWriter(new java.io.File(dir, "neoload-k6-plugin.log"), true), true);
        } catch (Exception e) {
            LOG = new PrintWriter(System.out, true);
        }
    }

    static void log(String msg) {
        String ts = java.time.LocalDateTime.now().toString();
        LOG.println("[" + ts + "] [NeoLoad-K6] " + msg);
        LOG.flush();
        System.out.println("[NeoLoad-K6] " + msg);
    }

    public static void premain(String agentArgs, Instrumentation inst) {
        log("Agent premain() called. Starting injection thread...");

        Thread injector = new Thread(() -> {
            // Wait longer for NeoLoad GUI to fully initialize
            for (int attempt = 1; attempt <= 20; attempt++) {
                try {
                    Thread.sleep(3000);
                    log("Injection attempt " + attempt + "/20...");
                    boolean success = NeoLoadGuiInjector.inject();
                    if (success) {
                        log("✅ Injection successful on attempt " + attempt);
                        return;
                    }
                } catch (Exception e) {
                    log("Attempt " + attempt + " failed: " + e.getMessage());
                }
            }
            log("❌ All injection attempts failed");
        }, "NeoLoad-K6-Injector");
        injector.setDaemon(true);
        injector.start();
    }

    public static void agentmain(String agentArgs, Instrumentation inst) {
        premain(agentArgs, inst);
    }
}
