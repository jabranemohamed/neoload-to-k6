package com.neotys.k6.gui;

import com.neotys.k6.validate.K6Validator;

import javax.swing.*;
import javax.swing.border.TitledBorder;
import java.awt.*;
import java.io.File;
import java.util.*;
import java.util.List;
import java.util.prefs.Preferences;

/**
 * "Options…" of the Check User Path K6 window (NeoLoad's "Advanced Parameters" counterpart):
 * k6 binary, --env variables, timeout, iterations, think times, comparison with the recording,
 * response bodies kept, static resources not played. Settings are remembered (Preferences).
 */
class K6CheckOptionsDialog extends JDialog {

    /** Settings of a Check User Path K6 run. */
    static final class Options {
        private static final Preferences PREFS = Preferences.userNodeForPackage(K6CheckOptionsDialog.class);
        static final String[][] FAMILIES = {
                {"css", "Feuilles de style"}, {"images", "Images"}, {"icons", "Icônes"}, {"fonts", "Polices"}, {"scripts", "Scripts"},
        };

        String k6Binary = "";
        String env = "";
        int timeoutSeconds = 180;
        int iterations = 1;
        boolean playThinkTimes = false;
        boolean compareRecorded = true;
        boolean keepBodies = true;
        int bodyLimitKb = 256;
        boolean ignoreStatic = true;
        final Set<String> families = new LinkedHashSet<>(Arrays.asList("css", "images", "icons"));
        String otherExtensions = "";

        static Options load() {
            Options o = new Options();
            o.k6Binary = PREFS.get("k6Binary", "");
            if (o.k6Binary.isEmpty()) {
                String found = K6Validator.Companion.findK6(null);
                if (found != null) o.k6Binary = found;
            }
            o.env = PREFS.get("env", "");
            o.timeoutSeconds = PREFS.getInt("timeout", 180);
            o.iterations = Math.max(1, PREFS.getInt("iterations", 1));
            o.playThinkTimes = !PREFS.getBoolean("skipThink", true);
            o.compareRecorded = PREFS.getBoolean("compareRecorded", true);
            o.keepBodies = PREFS.getBoolean("keepBodies", true);
            o.bodyLimitKb = Math.max(1, PREFS.getInt("bodyLimitKb", 256));
            o.ignoreStatic = PREFS.getBoolean("ignoreStatic", true);
            String fam = PREFS.get("staticFamilies", null);
            if (fam != null) {
                o.families.clear();
                for (String f : fam.split(",")) if (!f.isBlank()) o.families.add(f.trim());
            }
            o.otherExtensions = PREFS.get("otherExtensions", "");
            return o;
        }

        void save() {
            PREFS.put("k6Binary", k6Binary);
            PREFS.put("env", env);
            PREFS.putInt("timeout", timeoutSeconds);
            PREFS.putInt("iterations", iterations);
            PREFS.putBoolean("skipThink", !playThinkTimes);
            PREFS.putBoolean("compareRecorded", compareRecorded);
            PREFS.putBoolean("keepBodies", keepBodies);
            PREFS.putInt("bodyLimitKb", bodyLimitKb);
            PREFS.putBoolean("ignoreStatic", ignoreStatic);
            PREFS.put("staticFamilies", String.join(",", families));
            PREFS.put("otherExtensions", otherExtensions);
        }

        /** Extensions of the requests not played (".css"…), empty when the filter is off. */
        Set<String> ignoredExtensions() {
            Set<String> out = new LinkedHashSet<>();
            if (!ignoreStatic) return out;
            for (String f : families) {
                List<String> ext = K6Validator.STATIC_FAMILIES.get(f);
                if (ext != null) out.addAll(ext);
            }
            for (String e : otherExtensions.split("[\\s,;]+")) {
                e = e.trim().toLowerCase(Locale.ROOT);
                if (e.isEmpty()) continue;
                out.add(e.startsWith(".") ? e : "." + e);
            }
            return out;
        }

        Map<String, String> envMap() {
            Map<String, String> m = new LinkedHashMap<>();
            for (String part : env.trim().split("\\s+")) {
                int eq = part.indexOf('=');
                if (eq > 0) m.put(part.substring(0, eq), part.substring(eq + 1));
            }
            return m;
        }

        int bodyLimitChars() { return keepBodies ? bodyLimitKb * 1024 : 0; }
    }

    private final Options options;
    private final List<com.neotys.k6.model.Request> requests;
    private final String userPath;
    private boolean accepted;

    private final JTextField k6Field = new JTextField(30);
    private final JTextField envField = new JTextField(30);
    private final JSpinner timeout = new JSpinner(new SpinnerNumberModel(180, 10, 3600, 10));
    private final JSpinner iterations = new JSpinner(new SpinnerNumberModel(1, 1, 100, 1));
    private final JCheckBox thinkTimes = new JCheckBox("Jouer les temps de réflexion du parcours");
    private final JCheckBox compare = new JCheckBox("Comparer les statuts aux statuts enregistrés par NeoLoad");
    private final JCheckBox keepBodies = new JCheckBox("Conserver le corps des réponses jusqu'à");
    private final JSpinner bodyLimit = new JSpinner(new SpinnerNumberModel(256, 1, 10240, 64));
    private final JCheckBox ignoreStatic = new JCheckBox("Ignorer les ressources statiques pendant la vérification");
    private final Map<String, JCheckBox> familyBoxes = new LinkedHashMap<>();
    private final JTextField otherExt = new JTextField(18);
    private final JLabel countLabel = new JLabel(" ");

    K6CheckOptionsDialog(Window owner, Options options, String userPath, List<com.neotys.k6.model.Request> requests) {
        super(owner, "Options du Check User Path K6", ModalityType.APPLICATION_MODAL);
        this.options = options;
        this.userPath = userPath;
        this.requests = requests;

        JPanel content = new JPanel(new BorderLayout(0, 10));
        content.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));
        JLabel title = new JLabel("<html><b>Options du Check User Path K6</b><br>"
                + "<font color='#6e6e6e'>Modifier les paramètres de la vérification</font></html>");
        content.add(title, BorderLayout.NORTH);

        JPanel sections = new JPanel();
        sections.setLayout(new BoxLayout(sections, BoxLayout.Y_AXIS));
        sections.add(executionSection());
        sections.add(Box.createVerticalStrut(8));
        sections.add(playbackSection());
        sections.add(Box.createVerticalStrut(8));
        sections.add(staticSection());
        content.add(sections, BorderLayout.CENTER);

        JButton ok = new JButton("OK");
        ok.addActionListener(e -> { apply(); accepted = true; dispose(); });
        JButton cancel = new JButton("Annuler");
        cancel.addActionListener(e -> dispose());
        JPanel south = new JPanel(new FlowLayout(FlowLayout.CENTER, 10, 0));
        south.add(ok);
        south.add(cancel);
        content.add(south, BorderLayout.SOUTH);
        getRootPane().setDefaultButton(ok);
        getRootPane().registerKeyboardAction(e -> dispose(), KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW);

        load();
        setContentPane(content);
        pack();
        setMinimumSize(new Dimension(620, getHeight()));
        setLocationRelativeTo(owner);
    }

    /** Shows the dialog; true when the user pressed OK (the options are then updated and saved). */
    boolean showDialog() {
        setVisible(true);
        return accepted;
    }

    private JPanel section(String title) {
        JPanel p = new JPanel(new GridBagLayout());
        p.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder(BorderFactory.createEtchedBorder(), title, TitledBorder.LEFT, TitledBorder.TOP),
                BorderFactory.createEmptyBorder(2, 6, 6, 6)));
        p.setAlignmentX(Component.LEFT_ALIGNMENT);
        return p;
    }

    private static GridBagConstraints at(int x, int y) {
        GridBagConstraints c = new GridBagConstraints();
        c.gridx = x;
        c.gridy = y;
        c.anchor = GridBagConstraints.WEST;
        c.insets = new Insets(3, 2, 3, 6);
        return c;
    }

    private JPanel executionSection() {
        JPanel p = section("Exécution k6");
        p.add(new JLabel("Binaire k6 :"), at(0, 0));
        GridBagConstraints c = at(1, 0);
        c.fill = GridBagConstraints.HORIZONTAL;
        c.weightx = 1;
        k6Field.setToolTipText("Chemin du binaire k6 (pour Kafka : un binaire construit avec xk6-kafka)");
        p.add(k6Field, c);
        JButton choose = new JButton("…");
        choose.setToolTipText("Choisir le binaire k6");
        choose.addActionListener(e -> {
            JFileChooser fc = new JFileChooser(k6Field.getText().isEmpty() ? null : new File(k6Field.getText()).getParentFile());
            fc.setDialogTitle("Binaire k6");
            if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) k6Field.setText(fc.getSelectedFile().getAbsolutePath());
        });
        p.add(choose, at(2, 0));
        p.add(new JLabel("Variables (--env) :"), at(0, 1));
        c = at(1, 1);
        c.fill = GridBagConstraints.HORIZONTAL;
        c.gridwidth = 2;
        envField.setToolTipText("NOM=valeur séparés par des espaces, ex. SEGMENTS_ID=23777 DB_MAC_PASSWORD=… BASE_URL=https://…");
        p.add(envField, c);
        p.add(new JLabel("Délai max :"), at(0, 2));
        JPanel t = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        t.add(timeout);
        t.add(new JLabel("secondes"));
        p.add(t, at(1, 2));
        return p;
    }

    private JPanel playbackSection() {
        JPanel p = section("Paramètres de rejeu");
        JPanel play = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        play.add(new JLabel("Jouer"));
        play.add(iterations);
        play.add(new JLabel("itération(s) des Actions"));
        p.add(play, at(0, 0));
        JLabel hint = new JLabel("<html><font color='#6e6e6e'>Init est joué une fois avant la 1<sup>re</sup> itération, End une fois à la fin ; "
                + "l'arbre regroupe les requêtes par itération.</font></html>");
        GridBagConstraints c = at(0, 1);
        c.insets = new Insets(0, 8, 4, 6);
        p.add(hint, c);
        p.add(thinkTimes, at(0, 2));
        p.add(compare, at(0, 3));
        JPanel bodies = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        bodies.add(keepBodies);
        bodies.add(Box.createHorizontalStrut(4));
        bodies.add(bodyLimit);
        bodies.add(new JLabel(" Ko"));
        keepBodies.addActionListener(e -> bodyLimit.setEnabled(keepBodies.isSelected()));
        p.add(bodies, at(0, 4));
        return p;
    }

    private JPanel staticSection() {
        JPanel p = section("Ressources statiques");
        p.add(ignoreStatic, at(0, 0));
        JPanel fams = new JPanel(new GridLayout(0, 2, 12, 2));
        for (String[] f : Options.FAMILIES) {
            JCheckBox box = new JCheckBox("<html>" + f[1] + " <font color='#8a8a8a'>"
                    + String.join(" ", K6Validator.STATIC_FAMILIES.get(f[0])) + "</font></html>");
            box.addActionListener(e -> updateCount());
            familyBoxes.put(f[0], box);
            fams.add(box);
        }
        GridBagConstraints c = at(0, 1);
        c.insets = new Insets(0, 22, 2, 6);
        p.add(fams, c);
        JPanel other = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        other.add(new JLabel("Autres extensions :"));
        otherExt.setToolTipText("Extensions séparées par des espaces, ex. .map .mp4");
        otherExt.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            public void insertUpdate(javax.swing.event.DocumentEvent e) { updateCount(); }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { updateCount(); }
            public void changedUpdate(javax.swing.event.DocumentEvent e) { updateCount(); }
        });
        other.add(otherExt);
        c = at(0, 2);
        c.insets = new Insets(0, 18, 2, 6);
        p.add(other, c);
        JLabel hint = new JLabel("<html><font color='#6e6e6e'>Les requêtes ignorées ne sont pas jouées : elles restent grisées dans l'arbre "
                + "avec la mention « ignorée ».<br>Une requête statique qui porte un extracteur est jouée quand même.</font></html>");
        c = at(0, 3);
        c.insets = new Insets(2, 22, 2, 6);
        p.add(hint, c);
        c = at(0, 4);
        c.insets = new Insets(2, 22, 2, 6);
        p.add(countLabel, c);
        ignoreStatic.addActionListener(e -> { enableStatic(); updateCount(); });
        return p;
    }

    private void enableStatic() {
        boolean on = ignoreStatic.isSelected();
        familyBoxes.values().forEach(b -> b.setEnabled(on));
        otherExt.setEnabled(on);
    }

    private void load() {
        k6Field.setText(options.k6Binary);
        envField.setText(options.env);
        timeout.setValue(options.timeoutSeconds);
        iterations.setValue(options.iterations);
        thinkTimes.setSelected(options.playThinkTimes);
        compare.setSelected(options.compareRecorded);
        keepBodies.setSelected(options.keepBodies);
        bodyLimit.setValue(options.bodyLimitKb);
        bodyLimit.setEnabled(options.keepBodies);
        ignoreStatic.setSelected(options.ignoreStatic);
        familyBoxes.forEach((k, b) -> b.setSelected(options.families.contains(k)));
        otherExt.setText(options.otherExtensions);
        enableStatic();
        updateCount();
    }

    private void apply() {
        options.k6Binary = k6Field.getText().trim();
        options.env = envField.getText().trim();
        options.timeoutSeconds = (Integer) timeout.getValue();
        options.iterations = (Integer) iterations.getValue();
        options.playThinkTimes = thinkTimes.isSelected();
        options.compareRecorded = compare.isSelected();
        options.keepBodies = keepBodies.isSelected();
        options.bodyLimitKb = (Integer) bodyLimit.getValue();
        options.ignoreStatic = ignoreStatic.isSelected();
        options.families.clear();
        familyBoxes.forEach((k, b) -> { if (b.isSelected()) options.families.add(k); });
        options.otherExtensions = otherExt.getText().trim();
        options.save();
    }

    /** "CDT01 : 21 requêtes ignorées sur 124 (4 .css, 15 images…)" for the current choices. */
    private void updateCount() {
        if (requests == null || requests.isEmpty()) { countLabel.setText(" "); return; }
        Options probe = new Options();
        probe.ignoreStatic = ignoreStatic.isSelected();
        probe.families.clear();
        familyBoxes.forEach((k, b) -> { if (b.isSelected()) probe.families.add(k); });
        probe.otherExtensions = otherExt.getText();
        Set<String> ext = probe.ignoredExtensions();
        Map<String, Integer> byExt = new TreeMap<>();
        int kept = 0;
        for (com.neotys.k6.model.Request r : requests) {
            String e = K6Validator.extensionOf(r.getUrl());
            if (!ext.contains(e)) continue;
            if (r.getExtractors().isEmpty()) byExt.merge(e, 1, Integer::sum); else kept++;
        }
        int n = byExt.values().stream().mapToInt(Integer::intValue).sum();
        StringBuilder detail = new StringBuilder();
        byExt.forEach((k, v) -> detail.append(detail.length() == 0 ? "" : ", ").append(v).append(' ').append(k));
        countLabel.setText("<html>" + esc(userPath) + " : <b>" + n + "</b> requête(s) ignorée(s) sur " + requests.size()
                + (detail.length() == 0 ? "" : " (" + detail + ")") + "."
                + (kept == 0 ? "" : "<br><font color='#8a8a8a'>" + kept + " requête(s) statique(s) portant un extracteur restent jouées.</font>") + "</html>");
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
