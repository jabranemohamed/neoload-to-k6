package com.neotys.k6.gui;

import com.neotys.k6.validate.NlK6Comparison;

import javax.swing.*;
import java.awt.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Plays a User Path with NeoLoad's own Check User Path window and reads its results.
 *
 * <p>NeoLoad has no API for it: the window is driven like a user would (toolbar button {@code checkAction},
 * combo {@code virtualUserCombo}, first unnamed button of {@code topPanel} = "Start checking") and the results are
 * the {@code com.neotys.nl.controller.data.result.CheckEntry} objects behind the table {@code checkTable}
 * (fields {@code actionUID}, {@code requestDataHeader}, {@code responseCode}, {@code duration}, {@code ttfb},
 * {@code error}, {@code size}, {@code type}). Components are found by name, not by text, so a localized NeoLoad works too.
 */
final class NeoLoadCheckDriver {

    static final class CheckRun {
        final List<NlK6Comparison.NlSample> samples;
        /** NeoLoad's summary: "Virtual User duration", "Error count", "Request count". */
        final String duration, errors, requests;

        CheckRun(List<NlK6Comparison.NlSample> samples, String duration, String errors, String requests) {
            this.samples = samples;
            this.duration = duration;
            this.errors = errors;
            this.requests = requests;
        }
    }

    private NeoLoadCheckDriver() {
    }

    /** Runs NeoLoad's Check User Path on [userPath]; blocks (call it off the EDT). */
    static CheckRun run(String userPath, long timeoutMs, Consumer<String> log, java.util.function.BooleanSupplier cancelled) throws Exception {
        if (SwingUtilities.isEventDispatchThread()) throw new IllegalStateException("off the EDT only");
        Window win = onEdt(NeoLoadCheckDriver::checkWindow);
        if (win == null) {
            log.accept("Ouverture du Check User Path de NeoLoad…");
            boolean clicked = onEdt(() -> {
                for (Window w : Window.getWindows()) {
                    if (!w.isShowing()) continue;
                    for (AbstractButton b : SwingProbe.findAll(w, AbstractButton.class, x -> "checkAction".equals(x.getName()))) {
                        if (b.isShowing() && b.isEnabled()) { b.doClick(); return true; }
                    }
                }
                return false;
            });
            if (!clicked) throw new IllegalStateException("Bouton « Check a User Path » de NeoLoad introuvable : ouvrez la vue Design de NeoLoad.");
            long end = System.currentTimeMillis() + 15_000;
            while ((win = onEdt(NeoLoadCheckDriver::checkWindow)) == null && System.currentTimeMillis() < end) Thread.sleep(250);
            if (win == null) throw new IllegalStateException("La fenêtre Check User Path de NeoLoad ne s'est pas ouverte.");
        }
        final Window w = win;

        // User Path to check
        String selected = onEdt(() -> {
            JComboBox<?> combo = first(w, JComboBox.class, "virtualUserCombo");
            if (combo == null) return "combo introuvable";
            for (int i = 0; i < combo.getItemCount(); i++) {
                if (userPath.equals(labelOf(combo, combo.getItemAt(i)))) {
                    if (combo.getSelectedIndex() != i) combo.setSelectedIndex(i);
                    return null;
                }
            }
            List<String> items = new ArrayList<>();
            for (int i = 0; i < combo.getItemCount(); i++) items.add(labelOf(combo, combo.getItemAt(i)));
            return "parcours absent de la liste NeoLoad " + items;
        });
        if (selected != null) throw new IllegalStateException("Check User Path NeoLoad : " + selected);
        Thread.sleep(400);

        AbstractButton start = onEdt(() -> startButton(w));
        if (start == null) throw new IllegalStateException("Bouton « Start checking » de NeoLoad introuvable.");
        final String idleText = onEdt(start::getText);
        log.accept("NeoLoad : vérification de « " + userPath + " »…");
        onEdt(() -> { start.doClick(); return null; });

        // While NeoLoad checks, its progress bar is shown and the start button changes; at the end the bar is hidden,
        // the button is back and the table stops growing.
        long t0 = System.currentTimeMillis();
        boolean sawRunning = false;
        int lastPct = -1, lastRows = -1;
        long stableSince = 0;
        while (true) {
            if (cancelled.getAsBoolean()) throw new InterruptedException("arrêté");
            if (System.currentTimeMillis() - t0 > timeoutMs) throw new IllegalStateException("Délai dépassé pour le Check User Path NeoLoad.");
            Thread.sleep(400);
            if (!onEdt(w::isShowing)) throw new IllegalStateException("La fenêtre Check User Path de NeoLoad a été fermée.");
            int[] state = onEdt(() -> {
                JProgressBar bar = first(w, JProgressBar.class, "progressbar");
                JTable table = first(w, JTable.class, "checkTable");
                boolean barShown = bar != null && bar.isShowing();
                boolean idle = start.isShowing() && start.isEnabled() && idleText.equals(start.getText());
                return new int[]{barShown || !idle ? 1 : 0, bar == null ? -1 : (int) Math.round(bar.getPercentComplete() * 100), table == null ? 0 : table.getRowCount()};
            });
            boolean busy = state[0] == 1;
            if (busy) sawRunning = true;
            if (busy && state[1] >= 0 && state[1] / 10 != lastPct / 10) { lastPct = state[1]; log.accept("NeoLoad : " + state[1] + " %"); }
            if (state[2] != lastRows) { lastRows = state[2]; stableSince = System.currentTimeMillis(); }
            if (!sawRunning) {
                if (System.currentTimeMillis() - t0 > 20_000) throw new IllegalStateException("Le Check User Path NeoLoad n'a pas démarré.");
                continue;
            }
            if (!busy && lastRows > 0 && System.currentTimeMillis() - stableSince >= 1_200) break;
        }

        return onEdt(() -> {
            JTable table = first(w, JTable.class, "checkTable");
            if (table == null) throw new IllegalStateException("Tableau de résultats NeoLoad introuvable.");
            List<?> entries = entryList(table.getModel());
            if (entries == null) throw new IllegalStateException("Résultats NeoLoad illisibles (CheckEntry introuvables).");
            List<NlK6Comparison.NlSample> out = new ArrayList<>();
            for (Object e : new ArrayList<>(entries)) {
                if (e == null || !e.getClass().getSimpleName().equals("CheckEntry")) continue;
                Object type = field(e, "type");
                if (type != null && !String.valueOf(type).equals("ACTION")) continue;
                Object network = field(e, "network");
                if (network != null && !String.valueOf(network).startsWith("HTTP")) continue;
                kotlin.Pair<String, String> line = NlK6Comparison.parseRequestLine((String) field(e, "requestDataHeader"));
                Object uid = field(e, "actionUID");
                Object code = field(e, "responseCode");
                Number duration = (Number) field(e, "duration");
                Number size = (Number) field(e, "size");
                Object err = field(e, "error");
                out.add(new NlK6Comparison.NlSample(uid == null ? null : uid.toString(), line.getFirst(), line.getSecond(),
                        parseInt(code), duration == null ? 0 : duration.doubleValue(), optional(field(e, "ttfb")),
                        Boolean.TRUE.equals(err), size == null ? 0 : size.longValue()));
            }
            return new CheckRun(out, text(w, "vuTimeField"), text(w, "errorNumberField"), text(w, "requestNumberField"));
        });
    }

    /** NeoLoad's Check User Path window, when shown. */
    static Window checkWindow() {
        for (Window w : Window.getWindows()) {
            if (w.isShowing() && "CheckDialog".equals(w.getName())) return w;
        }
        return null;
    }

    private static AbstractButton startButton(Window w) {
        JComponent top = first(w, JComponent.class, "topPanel");
        if (top == null) return null;
        for (Component c : top.getComponents()) {
            if (c instanceof JButton && c.getName() == null) return (AbstractButton) c;
        }
        return null;
    }

    private static <T extends Component> T first(Container root, Class<T> type, String name) {
        List<T> all = SwingProbe.findAll(root, type, x -> name.equals(x.getName()));
        return all.isEmpty() ? null : all.get(0);
    }

    private static String text(Window w, String name) {
        JLabel l = first(w, JLabel.class, name);
        return l == null || l.getText() == null ? "" : l.getText();
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static String labelOf(JComboBox combo, Object item) {
        try {
            Component c = combo.getRenderer().getListCellRendererComponent(new JList(), item, 0, false, false);
            if (c instanceof JLabel && ((JLabel) c).getText() != null && !((JLabel) c).getText().isEmpty()) {
                return ((JLabel) c).getText().replaceAll("<[^>]+>", "").trim();
            }
        } catch (Throwable ignored) {
        }
        return String.valueOf(item).trim();
    }

    /** The list of result entries behind NeoLoad's check table (searched by element type, the field names are obfuscated). */
    private static List<?> entryList(Object model) {
        return findList(model, 0, new IdentityHashMap<>());
    }

    private static List<?> findList(Object o, int depth, Map<Object, Boolean> seen) {
        if (o == null || depth > 3 || seen.containsKey(o)) return null;
        seen.put(o, true);
        for (Class<?> k = o.getClass(); k != null && k != Object.class && !k.getName().startsWith("javax.swing") && !k.getName().startsWith("java."); k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(o);
                    if (v instanceof List) {
                        for (Object e : (List<?>) v) {
                            if (e != null && e.getClass().getSimpleName().equals("CheckEntry")) return (List<?>) v;
                        }
                    } else if (v != null && v.getClass().getName().startsWith("com.neotys") && !(v instanceof Component)) {
                        List<?> l = findList(v, depth + 1, seen);
                        if (l != null) return l;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static Object field(Object o, String name) {
        for (Class<?> k = o.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /** Guava / Java Optional<Integer> → Double, null when absent. */
    private static Double optional(Object o) {
        if (o == null) return null;
        if (o instanceof Number) return ((Number) o).doubleValue();
        try {
            Method present = o.getClass().getMethod("isPresent");
            present.setAccessible(true);
            if (!Boolean.TRUE.equals(present.invoke(o))) return null;
            Method get = o.getClass().getMethod("get");
            get.setAccessible(true);
            Object v = get.invoke(o);
            return v instanceof Number ? ((Number) v).doubleValue() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int parseInt(Object o) {
        if (o == null) return 0;
        try {
            return Integer.parseInt(o.toString().trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    interface EdtCall<T> {
        T call() throws Exception;
    }

    private static <T> T onEdt(EdtCall<T> call) throws Exception {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Exception> error = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> {
            try {
                result.set(call.call());
            } catch (Exception e) {
                error.set(e);
            }
        });
        if (error.get() != null) throw error.get();
        return result.get();
    }
}
