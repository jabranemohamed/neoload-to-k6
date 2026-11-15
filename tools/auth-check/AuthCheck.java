import com.neotys.k6.converter.ConversionConfig;
import com.neotys.k6.converter.ConversionPipeline;
import com.neotys.k6.validate.K6Validator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/**
 * Verification de l'authentification seule d'un parcours NeoLoad converti en k6 :
 * export en mode verification (nlTrace), fonction default coupee juste apres nlInit() (Init = connexion),
 * teardown desactive, puis rejeu par K6Validator.checkScript (1 VU, 1 iteration, sans think times).
 *
 * Usage : AuthCheck <export|run|rerun|full> <projet NeoLoad> <dossier de travail> <k6> <parcours> [<parcours>...]
 *   run  : authentification seule ; full : parcours complet (Init + Actions + End), une iteration, comme le
 *   Check User Path K6 (les Actions font de vraies operations sur l'environnement vise).
 */
public class AuthCheck {
    static final Set<String> IGNORE = new LinkedHashSet<>(Arrays.asList(".css", ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".bmp", ".ico"));

    public static void main(String[] a) throws Exception {
        boolean fullMode = a[0].equals("full"); // full : parcours complet (Init + Actions + End), une iteration, comme le Check User Path K6
        boolean run = a[0].equals("run") || a[0].equals("rerun") || fullMode;
        boolean export = !a[0].equals("rerun"); // rerun : rejoue le script deja exporte (eventuellement corrige a la main)
        Path project = Paths.get(a[1]);
        Path work = Paths.get(a[2]);
        String k6 = a[3];
        Files.createDirectories(work);
        StringBuilder tsv = new StringBuilder("parcours\tjouees\tconformes\tecarts\tignorees\texit\terreur\n");
        for (int i = 4; i < a.length; i++) {
            String name = a[i];
            Path dir = work.resolve(name.replaceAll("[^A-Za-z0-9._-]+", "_"));
            Path out = dir.resolve("k6-export");
            if (export) {
                deleteTree(dir);
                new ConversionPipeline().execute(new ConversionConfig(project, out, Collections.singleton(name), null, true, false, false, true, null, true, IGNORE));
            }
            Path script;
            try (Stream<Path> s = Files.list(out.resolve("scripts"))) {
                script = s.filter(p -> p.toString().endsWith(".js")).findFirst().orElse(null);
            } catch (IOException e) { script = null; }
            if (script == null) { System.out.println("### " + name + " : NON EXPORTE"); tsv.append(name).append("\t0\t0\t0\t0\t-1\tnon exporte\n"); continue; }
            String cut = fullMode ? "parcours complet, 1 iteration" : export ? authOnly(script) : "script existant rejoue tel quel";
            System.out.println("### " + name + " : " + script.getFileName() + " ; " + cut);
            if (!run) continue;

            K6Validator.Result r = new K6Validator().checkScript(script, k6, Collections.emptyMap(), fullMode ? 900 : 300, dir.resolve("run"), 65536, s -> kotlin.Unit.INSTANCE);
            Files.writeString(dir.resolve("k6.log"), mask(r.getLog()), StandardCharsets.UTF_8);
            int played = 0, ok = 0, ko = 0, skipped = 0;
            StringBuilder detail = new StringBuilder();
            StringBuilder full = new StringBuilder();
            java.util.List<K6Validator.RequestResult> points = r.getRequests(); // meme ordre que les traces jouees
            for (K6Validator.Trace t : r.getTraces()) {
                if (t.getSkipped()) { skipped++; continue; }
                String group = played < points.size() ? points.get(played).getGroup().replaceFirst("^::", "").replaceAll("::.*", "") : "";
                played++;
                boolean good = t.getOk();
                if (good) ok++; else ko++;
                StringBuilder vars = new StringBuilder();
                for (K6Validator.TraceVar v : t.getVars()) {
                    vars.append(' ').append(v.getFound() ? "+" : "-").append(v.getName());
                    if (!v.getFound()) vars.append("(=").append(shorten(String.valueOf(v.getValue()), 30)).append(')');
                }
                detail.append(String.format("  %s #%-3d %-6s %-3d (enr. %s) %s%s%s%n", good ? "OK " : "KO ", t.getId(), t.getMethod(), t.getStatus(),
                        t.getRecordedStatus() == null ? "-" : t.getRecordedStatus().toString(), shorten(t.getUrl().replaceAll("\\?.*", "?…"), 110),
                        t.getError() == null ? "" : "  ERREUR=" + shorten(t.getError(), 90),
                        (vars.length() == 0 ? "" : "  vars:" + vars) + (group.isEmpty() ? "" : "  [" + group + "]")));
                // ecart : debut de la reponse, pour distinguer une regle metier, une donnee epuisee ou une erreur technique
                if (!good && t.getError() == null) detail.append("        reponse: ")
                    .append(shorten(mask(t.getResponseBody()).replaceAll("\\s+", " "), 260)).append(System.lineSeparator());
                full.append("==== #").append(t.getId()).append(' ').append(t.getMethod()).append(' ').append(t.getUrl()).append("\n")
                    .append("statut ").append(t.getStatus()).append(" (enregistre ").append(t.getRecordedStatus()).append(") erreur=").append(t.getError()).append("\n")
                    .append("-- en-tetes requete: ").append(mask(String.valueOf(t.getRequestHeaders()))).append("\n")
                    .append("-- corps requete: ").append(shorten(mask(t.getRequestBody()), 3000)).append("\n")
                    .append("-- en-tetes reponse: ").append(mask(String.valueOf(t.getResponseHeaders()))).append("\n")
                    .append("-- corps reponse: ").append(shorten(mask(t.getResponseBody()), 6000)).append("\n");
                for (K6Validator.TraceVar v : t.getVars())
                    full.append("-- variable ").append(v.getName()).append(" (ctx.").append(v.getK6Key()).append(") trouvee=").append(v.getFound())
                        .append(" valeur=").append(shorten(String.valueOf(v.getValue()), 200)).append("\n");
            }
            Files.writeString(dir.resolve("traces.txt"), full.toString(), StandardCharsets.UTF_8);
            // la console brute de k6 contient les corps envoyes en clair (mots de passe) : seules les traces masquees restent
            Files.deleteIfExists(dir.resolve("run").resolve("k6-console.log"));
            Files.deleteIfExists(dir.resolve("run").resolve("k6-points.json"));
            System.out.println("  => jouees " + played + ", conformes " + ok + ", ecarts " + ko + ", ignorees " + skipped
                    + ", exit k6 " + r.getExitCode() + (r.getTimedOut() ? " (delai depasse)" : "") + (r.getLoads() ? "" : " (script non charge)")
                    + (r.getError() == null ? "" : "  erreur: " + shorten(r.getError(), 200)));
            System.out.print(detail);
            tsv.append(name).append('\t').append(played).append('\t').append(ok).append('\t').append(ko).append('\t').append(skipped).append('\t')
               .append(r.getExitCode()).append('\t').append(r.getError() == null ? "" : shorten(r.getError(), 200).replace('\t', ' ')).append('\n');
            Files.writeString(work.resolve("auth-results.tsv"), tsv.toString(), StandardCharsets.UTF_8);
            // garde-fou : un mot de passe refuse par Okta arrete la serie (pas de tentatives repetees sur un compte)
            boolean refused = false;
            for (K6Validator.Trace t : r.getTraces())
                if (!t.getSkipped() && t.getStatus() == 401 && t.getUrl().contains("/idp/idx/")) refused = true;
            if (refused) { System.out.println("ARRET DE LA SERIE : Okta a refuse l'authentification (401 sur /idp/idx/) pour " + name); break; }
            System.out.flush();
        }
    }

    /** Coupe default apres nlInit() et desactive teardown ; renvoie ce qui a ete fait. */
    static String authOnly(Path script) throws IOException {
        String t = Files.readString(script, StandardCharsets.UTF_8);
        String done = "";
        int d = t.indexOf("export default function");
        int call = d < 0 ? -1 : t.indexOf("nlInit();", d);
        if (call < 0) return "ATTENTION: pas d'appel nlInit() dans default (script inchange)";
        int eol = t.indexOf('\n', call);
        t = t.substring(0, eol + 1) + "  return; // AuthCheck : authentification seule (Init), Actions non jouees\n" + t.substring(eol + 1);
        done = "default coupe apres nlInit()";
        if (t.contains("export function teardown")) {
            t = t.replace("export function teardown", "function __nlTeardownNonJoue");
            done += ", teardown desactive";
        }
        Files.writeString(script, t, StandardCharsets.UTF_8);
        return done;
    }

    static String mask(String s) {
        if (s == null) return "";
        return s.replaceAll("(?i)(\"(?:passcode|password|pwd|passwd|mdp|client_secret)\"\\s*:\\s*\")[^\"]*\"", "$1******\"")
                .replaceAll("(?i)((?:^|[&?\\s])(?:password|passwd|pwd|passcode|mdp|client_secret)=)[^&\\s\"']*", "$1******")
                .replaceAll("(?i)(Authorization=)(Basic|Bearer)\\s+[^,}\\s]+", "$1$2 ******")
                .replaceAll("(?i)(Cookie=)[^}]*", "$1******");
    }

    static String shorten(String s, int n) { return s == null ? "" : s.length() <= n ? s : s.substring(0, n) + "…"; }

    static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (Stream<Path> w = Files.walk(p)) {
            w.sorted(Comparator.reverseOrder()).forEach(x -> { try { Files.delete(x); } catch (IOException ignored) { } });
        }
    }
}
