package englishtokif;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps sigma-rs's knowledge base in step with the grammar: both must have
 * loaded the same .kif files. The grammar records its files (KbFiles); sigma-rs's
 * database gets a stamp file, DB.loaded-from, listing the SUMO files it was
 * loaded with and their checksums. When the two lists differ (the grammar was
 * rebuilt, SUMO changed, --development was turned on or off), the database is
 * loaded again from the grammar's SUMO files. The project's data/*.kif are not
 * stored in the database: sigma-rs reads the grammar's copies with -f on every
 * call (see SigmaRs.projectFiles).
 */
final class SigmaSync {
    private SigmaSync() {}

    static Path stamp(Path db) { return db.resolveSibling(db.getFileName() + ".loaded-from"); }

    /**
     * Make sigma-rs's database hold the grammar's SUMO files. Returns null when it
     * does (or now does), else why it could not be made to.
     */
    static String ensure(String sigmaExe, Path db, Grammar g, int verbosityNote) {
        List<KbFiles.Entry> sumo = new ArrayList<>();
        for (KbFiles.Entry e : g.kbFiles()) if (!e.role().equals("project")) sumo.add(e);
        if (sumo.isEmpty())
            return "the grammar records no SUMO files, so sigma-rs cannot be checked against it:"
                   + " rebuild the grammar with ./build.sh --grammar";
        String want = KbFiles.manifest(sumo);
        try {
            if (Files.isDirectory(db) && Files.isRegularFile(stamp(db)) && Files.readString(stamp(db)).equals(want)) {
                Progress.log(1, "sigma-rs's knowledge base " + db + " has the grammar's " + sumo.size() + " SUMO files");
                return null;
            }
        } catch (IOException ignored) { }
        List<String> stale = KbFiles.staleness(g);
        if (!stale.isEmpty())
            return "the grammar is out of date with the SUMO files on disk (" + String.join("; ", stale.subList(0, Math.min(3, stale.size())))
                   + (stale.size() > 3 ? "; ..." : "") + "): rebuild it with ./build.sh --grammar"
                   + (g.development() ? " --development" : "");
        System.err.println("loading the grammar's " + sumo.size() + " SUMO files" + (g.development() ? " (with development/)" : "")
                           + " into sigma-rs (" + db + ") so that both have the same knowledge base;"
                           + " a few minutes...");
        List<String> cmd = new ArrayList<>(List.of(sigmaExe, "--ugly", "--db", db.toString()));
        for (KbFiles.Entry e : sumo) { cmd.add("-f"); cmd.add(e.path().toString()); }
        cmd.add("load");
        cmd.add("--flush");
        try {
            Files.createDirectories(db.toAbsolutePath().getParent());
            Files.deleteIfExists(stamp(db));
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            String home = SigmaRs.sigmaHome();
            if (home != null) pb.environment().put("SIGMA_HOME", home);
            Path log = Files.createTempFile("nl2kif-sigma-load-", ".log");
            pb.redirectOutput(log.toFile());
            Process p;
            try (Progress.Task t = Progress.start("loading SUMO into sigma-rs")) {
                p = pb.start();
                p.getOutputStream().close();
                int exit = p.waitFor();
                if (exit != 0) {
                    List<String> lines = Files.readAllLines(log);
                    return "sigma-rs could not load the files (exit " + exit + "): "
                           + String.join(" / ", lines.subList(Math.max(0, lines.size() - 4), lines.size()))
                           + " (full output: " + log + ")";
                }
            }
            Files.deleteIfExists(log);
            Files.writeString(stamp(db), want);
            System.err.println("sigma-rs now has the grammar's " + sumo.size() + " SUMO files");
            return null;
        } catch (IOException e) {
            return "cannot run sigma-rs (" + sigmaExe + "): " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted";
        }
    }

    /** The database named by sigma-rs arguments (--db DIR), or null. */
    static Path dbOf(List<String> sigmaArgs) {
        int i = sigmaArgs.indexOf("--db");
        return i >= 0 && i + 1 < sigmaArgs.size() ? Path.of(sigmaArgs.get(i + 1)) : null;
    }

    /**
     * For translate, chat and status: make sigma-rs match the grammar, or stop.
     * Without a --sigma-db there is no database of ours to check, so sigma-rs's
     * own default is used as it is, with a warning.
     */
    static void ensureOrExit(String sigmaExe, List<String> sigmaArgs, Grammar g) {
        Path db = dbOf(sigmaArgs);
        if (db == null) {
            System.err.println("warning: no --sigma-db given, so nl2kif cannot check that sigma-rs has loaded the same"
                               + " .kif files as the grammar");
            return;
        }
        String problem = ensure(sigmaExe, db, g, 0);
        if (problem != null) {
            System.err.println("error: sigma-rs and the grammar must load the same .kif files, but " + problem);
            System.err.println("  -> fix that, or run without sigma-rs (no --validate / --sigma)");
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------ commands for the scripts

    /** sync-sigma GRAMMAR --sigma BIN --sigma-db DB: load sigma-rs if it does not match the grammar. */
    static void syncCommand(String[] args) throws IOException {
        String exe = "sumo";
        Path db = null;
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "--sigma" -> exe = args[++i];
                case "--sigma-db" -> db = Path.of(args[++i]);
                default -> { System.err.println("sync-sigma: unknown option " + args[i]); System.exit(2); }
            }
        }
        if (db == null) { System.err.println("usage: sync-sigma GRAMMAR --sigma BIN --sigma-db DB"); System.exit(2); }
        Grammar g = Main.loadGrammar(Path.of(args[1]));
        String problem = ensure(exe, db, g, 0);
        if (problem != null) { System.err.println("error: " + problem); System.exit(1); }
        System.out.println("sigma-rs (" + db + ") and " + args[1] + " have the same " + g.kbFiles().size()
                           + " .kif files" + (g.development() ? " (with SUMO's development/)" : ""));
    }

    /**
     * kb-check GRAMMAR [--development]: is the grammar current with the SUMO
     * files on disk, and built with (or without) development/ as asked?
     * Exit 0: yes; 3: no (the reasons are printed).
     */
    static void checkCommand(String[] args) throws IOException {
        boolean wantDev = false;
        for (int i = 2; i < args.length; i++) if (args[i].equals("--development")) wantDev = true;
        Grammar g = Main.loadGrammar(Path.of(args[1]));
        List<String> stale = KbFiles.staleness(g);
        if (g.development() != wantDev)
            stale.add(0, "it was built " + (g.development() ? "with" : "without") + " SUMO's development/ files");
        if (stale.isEmpty()) {
            System.out.println("current: " + g.kbFiles().size() + " .kif files" + (g.development() ? " (with development/)" : ""));
            return;
        }
        for (String s : stale) System.out.println("stale: " + s);
        System.exit(3);
    }
}
