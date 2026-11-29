package com.neotys.k6.gui;

import com.neotys.k6.config.ProxyConfig;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * "Proxys k6": the proxies defined in the plugin (list like NeoLoad's Proxies list: add, edit, duplicate,
 * remove) with a form (name, host, port, login, password remembered or asked at run time, exclusions, TLS)
 * and a "Tester" button that sends a request through the proxy with Java's HTTP client.
 */
class K6ProxyDialog extends JDialog {

    private final List<ProxyConfig> proxies = new ArrayList<>(ProxyStore.load());
    private final Model model = new Model();
    private final JTable table = new JTable(model);
    private boolean changed;

    K6ProxyDialog(Window owner) {
        super(owner, "Proxys k6", ModalityType.APPLICATION_MODAL);
        JPanel content = new JPanel(new BorderLayout(0, 8));
        content.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));
        content.add(new JLabel("<html><b>Proxys k6</b><br><font color='#6e6e6e'>Proxys utilisables par les rejeux k6 et Playwright du plugin et exportés dans "
                + "<code>config/proxy.env</code> (le mot de passe n'est jamais écrit dans l'export).</font></html>"), BorderLayout.NORTH);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setRowHeight(22);
        table.getColumnModel().getColumn(0).setPreferredWidth(140);
        table.getColumnModel().getColumn(1).setPreferredWidth(200);
        table.getColumnModel().getColumn(2).setPreferredWidth(100);
        table.getColumnModel().getColumn(3).setPreferredWidth(160);
        JScrollPane scroll = new JScrollPane(table);
        scroll.setPreferredSize(new Dimension(640, 180));
        content.add(scroll, BorderLayout.CENTER);

        JButton add = new JButton("Ajouter");
        JButton edit = new JButton("Modifier");
        JButton dup = new JButton("Dupliquer");
        JButton remove = new JButton("Supprimer");
        add.addActionListener(e -> {
            ProxyConfig c = Form.edit(this, null);
            if (c != null) { proxies.add(c); model.fireTableDataChanged(); select(proxies.size() - 1); persist(); }
        });
        edit.addActionListener(e -> editSelected());
        dup.addActionListener(e -> {
            int i = table.getSelectedRow();
            if (i < 0) return;
            ProxyConfig c = proxies.get(i);
            proxies.add(c.copy(c.getName() + " (copie)", c.getHost(), c.getPort(), c.getLogin(), c.getPassword(), c.getExclusions(), c.getInsecureTls(),
                    c.getSource(), c.getUnsupported(), c.getEncryptedPassword()));
            model.fireTableDataChanged(); select(proxies.size() - 1); persist();
        });
        remove.addActionListener(e -> {
            int i = table.getSelectedRow();
            if (i < 0) return;
            if (JOptionPane.showConfirmDialog(this, "Supprimer le proxy « " + proxies.get(i).getName() + " » ?", "Proxys k6",
                    JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
            proxies.remove(i); model.fireTableDataChanged(); persist();
        });
        table.getSelectionModel().addListSelectionListener(e -> {
            boolean sel = table.getSelectedRow() >= 0;
            edit.setEnabled(sel); dup.setEnabled(sel); remove.setEnabled(sel);
        });
        edit.setEnabled(false); dup.setEnabled(false); remove.setEnabled(false);
        table.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) { if (e.getClickCount() == 2) editSelected(); }
        });
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 0));
        buttons.add(add); buttons.add(edit); buttons.add(dup); buttons.add(remove);
        JButton close = new JButton("Fermer");
        close.addActionListener(e -> dispose());
        JPanel south = new JPanel(new BorderLayout());
        south.add(buttons, BorderLayout.CENTER);
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        right.add(close);
        south.add(right, BorderLayout.EAST);
        content.add(south, BorderLayout.SOUTH);
        getRootPane().registerKeyboardAction(e -> dispose(), KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW);
        setContentPane(content);
        pack();
        setLocationRelativeTo(owner);
    }

    /** Shows the dialog; true when the list changed. */
    boolean showDialog() {
        setVisible(true);
        return changed;
    }

    private void editSelected() {
        int i = table.getSelectedRow();
        if (i < 0) return;
        ProxyConfig c = Form.edit(this, proxies.get(i));
        if (c != null) { proxies.set(i, c); model.fireTableRowsUpdated(i, i); persist(); }
    }

    private void select(int i) {
        if (i >= 0 && i < proxies.size()) table.getSelectionModel().setSelectionInterval(i, i);
    }

    private void persist() {
        ProxyStore.save(proxies);
        changed = true;
    }

    private final class Model extends AbstractTableModel {
        private final String[] cols = {"Nom", "Hôte:port", "Utilisateur", "Exclusions"};
        @Override public int getRowCount() { return proxies.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }
        @Override public Object getValueAt(int r, int c) {
            ProxyConfig p = proxies.get(r);
            switch (c) {
                case 0: return p.getName();
                case 1: return p.getHost() + ":" + p.getPort() + (p.getInsecureTls() ? "  (TLS non vérifié)" : "");
                case 2: return p.getLogin() == null ? "" : p.getLogin() + (p.getPassword() == null ? " (mot de passe demandé)" : "");
                default: return String.join(", ", p.getExclusions());
            }
        }
    }

    /** The proxy form; {@link #edit} returns the proxy or null when cancelled. */
    static final class Form {
        private final JTextField name = new JTextField(22);
        private final JTextField host = new JTextField(22);
        private final JSpinner port = new JSpinner(new SpinnerNumberModel(8080, 1, 65535, 1));
        private final JTextField login = new JTextField(22);
        private final JPasswordField password = new JPasswordField(22);
        private final JCheckBox remember = new JCheckBox("Mémoriser le mot de passe (préférences de l'utilisateur, jamais exporté)");
        private final JTextArea exclusions = new JTextArea(3, 22);
        private final JCheckBox insecure = new JCheckBox("Ignorer la vérification TLS (K6_INSECURE_SKIP_TLS_VERIFY=true : proxy qui inspecte le TLS)");
        private final JTextField testUrl = new JTextField("https://www.google.com", 22);
        private final JLabel testResult = new JLabel(" ");

        static ProxyConfig edit(Window owner, ProxyConfig initial) {
            Form f = new Form();
            f.port.setEditor(new JSpinner.NumberEditor(f.port, "#"));
            if (initial != null) {
                f.name.setText(initial.getName());
                f.host.setText(initial.getHost());
                f.port.setValue(initial.getPort());
                f.login.setText(initial.getLogin() == null ? "" : initial.getLogin());
                if (initial.getPassword() != null) { f.password.setText(initial.getPassword()); f.remember.setSelected(true); }
                f.exclusions.setText(String.join("\n", initial.getExclusions()));
                f.insecure.setSelected(initial.getInsecureTls());
            }
            JPanel p = new JPanel(new GridBagLayout());
            int y = 0;
            f.row(p, y++, "Nom :", f.name);
            f.row(p, y++, "Hôte :", f.host);
            JPanel pp = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
            pp.add(f.port);
            pp.add(new JLabel("  (k6 utilise ce proxy pour http et https ; adresse explicite seulement, pas de script PAC)"));
            f.row(p, y++, "Port :", pp);
            f.row(p, y++, "Utilisateur :", f.login);
            f.row(p, y++, "Mot de passe :", f.password);
            f.row(p, y++, "", f.remember);
            f.exclusions.setToolTipText("Un hôte par ligne : *.grdf.net, localhost, 10.0.0.0/8 (NO_PROXY)");
            JScrollPane sc = new JScrollPane(f.exclusions);
            f.row(p, y++, "Sans proxy :", sc);
            f.row(p, y++, "", new JLabel("<html><font color='#6e6e6e'>Un hôte par ligne : <code>*.grdf.net</code>, <code>10.0.0.0/8</code> → NO_PROXY ; localhost y est toujours.</font></html>"));
            f.row(p, y++, "", f.insecure);
            JPanel test = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
            JButton testBtn = new JButton("Tester");
            test.add(f.testUrl);
            test.add(testBtn);
            f.row(p, y++, "Test :", test);
            f.row(p, y++, "", f.testResult);
            testBtn.addActionListener(e -> f.test());
            while (true) {
                int r = JOptionPane.showConfirmDialog(owner, p, initial == null ? "Nouveau proxy k6" : "Proxy k6 : " + initial.getName(),
                        JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
                if (r != JOptionPane.OK_OPTION) return null;
                ProxyConfig c = f.value();
                if (c == null) { JOptionPane.showMessageDialog(owner, "L'hôte du proxy est obligatoire.", "Proxy k6", JOptionPane.WARNING_MESSAGE); continue; }
                return c;
            }
        }

        private void row(JPanel p, int y, String label, Component c) {
            GridBagConstraints l = new GridBagConstraints();
            l.gridx = 0; l.gridy = y; l.anchor = GridBagConstraints.NORTHEAST; l.insets = new Insets(3, 2, 3, 6);
            p.add(new JLabel(label), l);
            GridBagConstraints v = new GridBagConstraints();
            v.gridx = 1; v.gridy = y; v.anchor = GridBagConstraints.WEST; v.fill = GridBagConstraints.HORIZONTAL; v.weightx = 1; v.insets = new Insets(3, 2, 3, 2);
            p.add(c, v);
        }

        private ProxyConfig value() {
            String h = host.getText().trim();
            if (h.isEmpty()) return null;
            String n = name.getText().trim();
            if (n.isEmpty()) n = h + ":" + port.getValue();
            String l = login.getText().trim();
            String pw = new String(password.getPassword());
            return new ProxyConfig(n, h, (Integer) port.getValue(), l.isEmpty() ? null : l,
                    (!l.isEmpty() && remember.isSelected() && !pw.isEmpty()) ? pw : null,
                    ProxyStore.splitExclusions(exclusions.getText()), insecure.isSelected(), ProxyConfig.Source.CUSTOM, null, null);
        }

        /** GET of the test URL through the proxy (Java HTTP client, Basic authentication when a login is set). */
        private void test() {
            String h = host.getText().trim();
            if (h.isEmpty()) { testResult.setText("Hôte manquant"); return; }
            testResult.setText("Test en cours…");
            String url = testUrl.getText().trim();
            String l = login.getText().trim();
            String pw = new String(password.getPassword());
            int po = (Integer) port.getValue();
            new Thread(() -> {
                String msg;
                try {
                    HttpClient.Builder b = HttpClient.newBuilder().proxy(ProxySelector.of(new InetSocketAddress(h, po)))
                            .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER);
                    if (!l.isEmpty()) {
                        System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "");
                        b.authenticator(new Authenticator() {
                            @Override protected PasswordAuthentication getPasswordAuthentication() {
                                return getRequestorType() == RequestorType.PROXY ? new PasswordAuthentication(l, pw.toCharArray()) : null;
                            }
                        });
                    }
                    HttpResponse<Void> r = b.build().send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).GET().build(),
                            HttpResponse.BodyHandlers.discarding());
                    msg = "<html><font color='#1e7b34'>✔ " + url + " → " + r.statusCode() + " via " + h + ":" + po + "</font></html>";
                } catch (Exception ex) {
                    msg = "<html><font color='#b00020'>✖ " + NeoLoadProxyAccess.esc(ex.getClass().getSimpleName() + " : " + ex.getMessage()) + "</font></html>";
                }
                String shown = msg;
                SwingUtilities.invokeLater(() -> testResult.setText(shown));
            }, "K6-Proxy-Test").start();
        }
    }
}
