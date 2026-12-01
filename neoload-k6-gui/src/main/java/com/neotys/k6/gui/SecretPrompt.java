package com.neotys.k6.gui;

import com.neotys.k6.validate.SessionSecrets;

import javax.swing.*;
import java.awt.*;
import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Asks for the value of the NeoLoad password variables needed by a K6 replay (their value is encrypted in the
 * project and never exported). The values stay in memory for the NeoLoad session ({@link SessionSecrets}) and
 * reach k6 through its environment: never saved, never on the command line, never in a log.
 */
final class SecretPrompt {
    private SecretPrompt() {}

    /** Asks for every variable of {@code envNames} that is not known yet; false if the user cancelled. Any thread. */
    static boolean ensure(Component parent, Collection<String> envNames) {
        for (String name : envNames) {
            if (SessionSecrets.isKnown(name)) continue;
            if (!ask(parent, name, false)) return false;
        }
        return true;
    }

    /** Asks for one variable (again when {@code retry}: the value given was refused); false if cancelled. Any thread. */
    static boolean ask(Component parent, String envName, boolean retry) {
        if (SwingUtilities.isEventDispatchThread()) return askOnEdt(parent, envName, retry);
        AtomicBoolean ok = new AtomicBoolean();
        try {
            SwingUtilities.invokeAndWait(() -> ok.set(askOnEdt(parent, envName, retry)));
        } catch (Exception e) {
            return false;
        }
        return ok.get();
    }

    private static boolean askOnEdt(Component parent, String envName, boolean retry) {
        JPasswordField field = new JPasswordField(24);
        JPanel p = new JPanel(new BorderLayout(0, 6));
        p.add(new JLabel("<html><body style='width:380px'>"
                + (retry ? "<font color='#c62828'>Le script n'a toujours pas de valeur pour " + envName + ".</font><br><br>" : "")
                + "Le parcours utilise une <b>variable mot de passe NeoLoad</b> : sa valeur est chiffrée dans le projet et "
                + "n'est jamais exportée. Indiquez-la pour le rejeu k6 (variable d'environnement <b>" + envName + "</b>).<br><br>"
                + "<font color='#6e6e6e'>Elle reste en mémoire jusqu'à la fermeture de NeoLoad : elle n'est enregistrée nulle part, "
                + "ni passée sur la ligne de commande, ni écrite dans le journal.</font></body></html>"), BorderLayout.NORTH);
        p.add(field, BorderLayout.CENTER);
        JOptionPane pane = new JOptionPane(p, JOptionPane.QUESTION_MESSAGE, JOptionPane.OK_CANCEL_OPTION);
        JDialog d = pane.createDialog(parent, "Mot de passe pour k6 : " + envName);
        d.addWindowFocusListener(new java.awt.event.WindowAdapter() {
            @Override public void windowGainedFocus(java.awt.event.WindowEvent e) { field.requestFocusInWindow(); }
        });
        d.setVisible(true);
        d.dispose();
        Object v = pane.getValue();
        char[] chars = field.getPassword();
        try {
            if (!(v instanceof Integer) || (Integer) v != JOptionPane.OK_OPTION || chars.length == 0) return false;
            SessionSecrets.put(envName, new String(chars));
            return true;
        } finally {
            Arrays.fill(chars, '\0');
        }
    }
}
