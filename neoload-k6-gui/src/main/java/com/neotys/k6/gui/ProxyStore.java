package com.neotys.k6.gui;

import com.neotys.k6.config.ProxyConfig;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.prefs.Preferences;

/**
 * The proxies defined in the plugin ("Proxys k6"), kept in the Preferences node
 * {@code com/neotys/k6/gui/proxies}: name, host, port, login, exclusions, TLS flag, and the password
 * only when the user asked to remember it (encoded, not encrypted: the Preferences are per user).
 */
final class ProxyStore {

    private static final Preferences PREFS = Preferences.userNodeForPackage(ProxyStore.class).node("proxies");

    private ProxyStore() {}

    static List<ProxyConfig> load() {
        List<ProxyConfig> out = new ArrayList<>();
        int n = PREFS.getInt("count", 0);
        for (int i = 0; i < n; i++) {
            String p = "p." + i + ".";
            String host = PREFS.get(p + "host", "");
            if (host.isEmpty()) continue;
            String login = PREFS.get(p + "login", "");
            String encoded = PREFS.get(p + "password", "");
            String password = encoded.isEmpty() ? null : new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            List<String> exclusions = new ArrayList<>();
            for (String e : PREFS.get(p + "exclusions", "").split(",")) if (!e.isBlank()) exclusions.add(e.trim());
            out.add(new ProxyConfig(PREFS.get(p + "name", host), host, PREFS.getInt(p + "port", 8080), login.isEmpty() ? null : login,
                    password, exclusions, PREFS.getBoolean(p + "insecureTls", false), ProxyConfig.Source.CUSTOM, null, null));
        }
        return out;
    }

    /** Saves the whole list; a proxy whose password is null is stored without password (asked at run time). */
    static void save(List<ProxyConfig> proxies) {
        try {
            for (String k : PREFS.keys()) PREFS.remove(k);
        } catch (Exception ignored) {}
        PREFS.putInt("count", proxies.size());
        for (int i = 0; i < proxies.size(); i++) {
            ProxyConfig c = proxies.get(i);
            String p = "p." + i + ".";
            PREFS.put(p + "name", c.getName());
            PREFS.put(p + "host", c.getHost());
            PREFS.putInt(p + "port", c.getPort());
            PREFS.put(p + "login", c.getLogin() == null ? "" : c.getLogin());
            PREFS.put(p + "password", c.getPassword() == null ? "" : Base64.getEncoder().encodeToString(c.getPassword().getBytes(StandardCharsets.UTF_8)));
            PREFS.put(p + "exclusions", String.join(",", c.getExclusions()));
            PREFS.putBoolean(p + "insecureTls", c.getInsecureTls());
        }
        try { PREFS.flush(); } catch (Exception ignored) {}
    }

    static ProxyConfig find(String name) {
        if (name == null || name.isEmpty()) return null;
        for (ProxyConfig c : load()) if (c.getName().equals(name)) return c;
        return null;
    }

    static List<String> names() {
        List<String> out = new ArrayList<>();
        for (ProxyConfig c : load()) out.add(c.getName());
        return out;
    }

    static List<String> splitExclusions(String text) {
        List<String> out = new ArrayList<>();
        for (String s : text.split("[,;\\s]+")) if (!s.isBlank()) out.add(s.trim());
        return out;
    }

    static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase().contains("win");
    }

    static List<String> list(String... s) { return Arrays.asList(s); }
}
