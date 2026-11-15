import com.neotys.k6.model.NeoLoadProject;
import com.neotys.k6.parser.xml.NeoLoadXmlParser;
import com.neotys.k6.playwright.PlaywrightMode;
import com.neotys.k6.playwright.PlaywrightRunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * "Check User Path Playwright" en serie, hors de NeoLoad : chaque parcours est joue une fois (une iteration des
 * Actions) avec le meme moteur que le plugin (PlaywrightRunner.validate), en mode API et/ou Navigateur.
 *
 * Usage : PwCheck <api|browser|both> <projet NeoLoad> <fichier resultat .tsv> <attente max navigateur (s)> <parcours>...
 * Les parcours font de vraies operations sur l'environnement vise (connexion, creation de demandes...).
 */
public class PwCheck {
    static final Set<String> IGNORE = new LinkedHashSet<>(Arrays.asList(".css", ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".bmp", ".ico"));

    public static void main(String[] a) throws Exception {
        List<PlaywrightMode> modes = a[0].equals("both") ? Arrays.asList(PlaywrightMode.API, PlaywrightMode.BROWSER)
                : Collections.singletonList(a[0].equals("api") ? PlaywrightMode.API : PlaywrightMode.BROWSER);
        Path project = Paths.get(a[1]);
        Path out = Paths.get(a[2]);
        long wait = Long.parseLong(a[3]);
        NeoLoadProject p = new NeoLoadXmlParser().parse(project).getProject();
        StringBuilder tsv = new StringBuilder(Files.exists(out) ? Files.readString(out, StandardCharsets.UTF_8)
                : "parcours\tmode\tresultat\tstatut\tduree_s\tcouvertes\trequetes\tstatut_ok\tignorees\ta_completer\tetapes_ko\terreur\tdossier\n");
        for (int i = 4; i < a.length; i++) {
            String name = a[i];
            for (PlaywrightMode mode : modes) {
                PlaywrightRunner.Options o = new PlaywrightRunner.Options(mode, false, 1, false, Collections.emptyMap(),
                        mode == PlaywrightMode.API ? 1800L : 3600L, PlaywrightRunner.defaultRuntimeDir(), null,
                        mode == PlaywrightMode.API ? IGNORE : Collections.emptySet(), wait);
                long t0 = System.currentTimeMillis();
                PlaywrightRunner.Result r;
                try {
                    r = new PlaywrightRunner().validate(project, p, name, o, s -> kotlin.Unit.INSTANCE);
                } catch (Exception e) {
                    System.out.println("### " + name + " [" + mode + "] ECHEC DU LANCEMENT : " + e.getMessage());
                    tsv.append(name).append('\t').append(mode).append("\tERREUR\t-\t").append((System.currentTimeMillis() - t0) / 1000)
                       .append("\t0\t0\t0\t0\t0\t0\t").append(clean(e.getMessage())).append("\t\n");
                    Files.writeString(out, tsv.toString(), StandardCharsets.UTF_8);
                    continue;
                }
                long covered = r.getCoverage().stream().filter(c -> c.getOk() && !c.getSkipped()).count();
                long skipped = r.getCoverage().stream().filter(PlaywrightRunner.Coverage::getSkipped).count();
                long statusOk = r.getCoverage().stream().filter(c -> c.getStatusOk() && c.getOk() && !c.getSkipped()).count();
                int failedSteps = countFailed(r.getSteps());
                System.out.println("### " + name + " [" + mode + "] " + (r.getPassed() ? "REUSSI" : "ECHEC") + " (" + r.getStatus() + ", "
                        + r.getDurationMs() / 1000 + " s) ; requetes NeoLoad retrouvees " + covered + " / " + (r.getCoverage().size() - skipped)
                        + " (statut conforme " + statusOk + ", ignorees " + skipped + ") ; etapes en echec " + failedSteps
                        + " ; a completer " + r.getTodos().size());
                if (r.getError() != null) System.out.println("    erreur : " + clean(r.getError()).substring(0, Math.min(400, clean(r.getError()).length())));
                // requetes NeoLoad manquantes ou au statut different
                int shown = 0;
                for (PlaywrightRunner.Coverage c : r.getCoverage()) {
                    if (c.getSkipped() || (c.getOk() && c.getStatusOk())) continue;
                    if (shown++ >= 12) { System.out.println("    ..."); break; }
                    System.out.println("    " + (c.getOk() ? "STATUT " + c.getFound().getStatus() + " (enr. " + c.getRecordedStatus() + ")" : "NON FAITE")
                            + "  " + c.getMethod() + " " + c.getPath() + "  [" + String.join(" > ", c.getContainers()) + "]");
                }
                for (String t : r.getTodos()) System.out.println("    a completer : " + clean(t));
                tsv.append(name).append('\t').append(mode).append('\t').append(r.getPassed() ? "REUSSI" : "ECHEC").append('\t').append(r.getStatus())
                   .append('\t').append(r.getDurationMs() / 1000).append('\t').append(covered).append('\t').append(r.getCoverage().size() - skipped)
                   .append('\t').append(statusOk).append('\t').append(skipped).append('\t').append(r.getTodos().size()).append('\t').append(failedSteps)
                   .append('\t').append(r.getError() == null ? "" : clean(r.getError()).substring(0, Math.min(300, clean(r.getError()).length())))
                   .append('\t').append(r.getWorkDir()).append('\n');
                Files.writeString(out, tsv.toString(), StandardCharsets.UTF_8);
                System.out.flush();
                // garde-fou : Okta a refuse l'authentification (pas de tentatives repetees sur un compte)
                boolean refused = r.getNetwork().stream().anyMatch(n -> n.getStatus() == 401 && n.getUrl().contains("/idp/idx/challenge/answer"));
                if (refused) { System.out.println("ARRET DE LA SERIE : Okta a refuse l'authentification (401 sur /idp/idx/challenge/answer) pour " + name); return; }
            }
        }
    }

    static int countFailed(List<PlaywrightRunner.PwStep> steps) {
        int n = 0;
        for (PlaywrightRunner.PwStep s : steps) n += s.getChildren().isEmpty() ? (s.getFailed() ? 1 : 0) : countFailed(s.getChildren());
        return n;
    }

    static String clean(String s) {
        return s == null ? "" : s.replaceAll("[\\t\\r\\n]+", " ").replaceAll("\\s+", " ").trim();
    }
}
