package com.neotys.k6.gui;

import com.neotys.k6.config.NeoLoadProxies;
import com.neotys.k6.config.ProxyConfig;

import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The proxies of NeoLoad's preferences for the plugin: list read from {@code controller_user.properties}
 * ({@link NeoLoadProxies}), password decrypted through NeoLoad's own {@code com.neotys.proxy.ProxyConfig}
 * (public setters {@code setPasswordEncrypted} / {@code setPrefixedEncryptedPassword} and {@code getPassword}),
 * reached by reflection since the plugin runs in NeoLoad's JVM. When that fails (class renamed), the password is
 * asked once per session and kept in memory only.
 */
final class NeoLoadProxyAccess {

    /** Passwords typed by the user this session (key = source:name), never saved. */
    private static final Map<String, String> SESSION = new ConcurrentHashMap<>();
    private static String lastError;

    private NeoLoadProxyAccess() {}

    static List<ProxyConfig> list() {
        try {
            return NeoLoadProxies.INSTANCE.read(NeoLoadProxies.INSTANCE.defaultFile(java.nio.file.Path.of(System.getProperty("user.home")))).getProxies();
        } catch (Throwable t) {
            NeoLoadK6Agent.log("NeoLoad proxies: " + t);
            return new ArrayList<>();
        }
    }

    /** Name of the proxy NeoLoad uses for the tested applications ("Application Proxy"), or null. */
    static String applicationProxy() {
        try {
            return NeoLoadProxies.INSTANCE.read(NeoLoadProxies.INSTANCE.defaultFile(java.nio.file.Path.of(System.getProperty("user.home")))).getApplicationProxy();
        } catch (Throwable t) {
            return null;
        }
    }

    static ProxyConfig find(String name) {
        if (name == null || name.isEmpty()) return null;
        for (ProxyConfig c : list()) if (c.getName().equals(name)) return c;
        return null;
    }

    static String lastError() { return lastError; }

    /**
     * The proxy with its password: decrypted from NeoLoad when possible, else asked to the user (session cache).
     * Null when the user cancelled the password prompt.
     */
    static ProxyConfig withPassword(ProxyConfig proxy, Component parent) {
        if (proxy == null || proxy.getLogin() == null || proxy.getLogin().isEmpty()) return proxy;
        if (proxy.getPassword() != null) return proxy;
        String key = proxy.getSource() + ":" + proxy.getName();
        String cached = SESSION.get(key);
        if (cached != null) return proxy.copy(proxy.getName(), proxy.getHost(), proxy.getPort(), proxy.getLogin(), cached, proxy.getExclusions(),
                proxy.getInsecureTls(), proxy.getSource(), proxy.getUnsupported(), proxy.getEncryptedPassword());
        String decrypted = proxy.getEncryptedPassword() == null ? null : decrypt(proxy.getEncryptedPassword());
        if (decrypted == null) {
            decrypted = ask(parent, proxy);
            if (decrypted == null) return null;
            SESSION.put(key, decrypted);
        }
        return proxy.copy(proxy.getName(), proxy.getHost(), proxy.getPort(), proxy.getLogin(), decrypted, proxy.getExclusions(),
                proxy.getInsecureTls(), proxy.getSource(), proxy.getUnsupported(), proxy.getEncryptedPassword());
    }

    static void forget(ProxyConfig proxy) {
        if (proxy != null) SESSION.remove(proxy.getSource() + ":" + proxy.getName());
    }

    /** NeoLoad's {@code ProxyConfig}: {@code setPasswordEncrypted(enc)} then {@code getPassword()}; null when impossible. */
    static String decrypt(String encrypted) {
        if (encrypted == null || encrypted.isEmpty()) return null;
        for (ClassLoader loader : loaders()) {
            try {
                Class<?> cls = Class.forName("com.neotys.proxy.ProxyConfig", true, loader);
                Object cfg = cls.getConstructor().newInstance();
                for (String setter : new String[]{"setPasswordEncrypted", "setPrefixedEncryptedPassword"}) {
                    try {
                        cls.getMethod(setter, String.class).invoke(cfg, encrypted);
                        Object pwd = cls.getMethod("getPassword").invoke(cfg);
                        if (pwd instanceof String && !((String) pwd).isEmpty() && !pwd.equals(encrypted)) return (String) pwd;
                    } catch (Throwable t) {
                        lastError = setter + " : " + (t.getCause() != null ? t.getCause() : t);
                    }
                }
            } catch (Throwable t) {
                lastError = String.valueOf(t);
            }
        }
        NeoLoadK6Agent.log("NeoLoad proxy password not decrypted: " + lastError);
        return null;
    }

    private static List<ClassLoader> loaders() {
        List<ClassLoader> out = new ArrayList<>();
        ClassLoader ctx = Thread.currentThread().getContextClassLoader();
        if (ctx != null) out.add(ctx);
        for (Frame f : Frame.getFrames()) {
            ClassLoader l = f.getClass().getClassLoader();
            if (l != null && !out.contains(l)) out.add(l);
        }
        ClassLoader sys = ClassLoader.getSystemClassLoader();
        if (!out.contains(sys)) out.add(sys);
        return out;
    }

    private static String ask(Component parent, ProxyConfig proxy) {
        JPasswordField field = new JPasswordField(20);
        JPanel panel = new JPanel(new BorderLayout(0, 6));
        panel.add(new JLabel("<html>Mot de passe du proxy <b>" + esc(proxy.getName()) + "</b> (" + esc(proxy.getHost()) + ":" + proxy.getPort()
                + ", utilisateur <b>" + esc(proxy.getLogin()) + "</b>)<br><font color='#6e6e6e'>"
                + (proxy.getSource() == ProxyConfig.Source.NEOLOAD ? "Le mot de passe enregistré par NeoLoad n'a pas pu être déchiffré. " : "")
                + "Gardé en mémoire pour cette session seulement.</font></html>"), BorderLayout.NORTH);
        panel.add(field, BorderLayout.CENTER);
        int r = JOptionPane.showConfirmDialog(parent, panel, "Proxy " + proxy.getName(), JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (r != JOptionPane.OK_OPTION) return null;
        return new String(field.getPassword());
    }

    static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
