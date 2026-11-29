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
/**
 * Keeps the knowledge base of the sigma-rs theorem prover in step with the grammar: both
 * must have loaded the same .kif files. The grammar records its files (see
 * {@link KbFiles}); the sigma-rs database gets a stamp file, DB.loaded-from, listing the
 * SUMO files it was loaded with and their checksums. When the two lists differ (the
 * grammar was rebuilt, SUMO changed, or --development was turned on or off), the database
 * is loaded again from the grammar's SUMO files. The project's data/*.kif files are not
 * stored in the database: sigma-rs reads the grammar's copies on every call (see
 * {@link SigmaRs}).
 *
 * Major methods: {@link #ensure} (check and, if needed, reload), {@link #ensureOrExit}
 * (the same for the translate, chat and status commands, which stop on failure), and the
 * script commands {@link #syncCommand} and {@link #checkCommand}, called from
 * {@link Main}. Runs the sigma-rs program as a separate process.
 */
final class SigmaSync {
    //=======================================
    /**
     * Not used: the class has only static methods.
     */
    private SigmaSync() {}

    //=======================================
    /**
     * The stamp file of a sigma-rs database.
     *
     * @param db the database folder
     * @return the file DB.loaded-from beside it
     */
    static Path stamp(Path db) { return db.resolveSibling(db.getFileName() + ".loaded-from"); }

    //=======================================
    /**
     * Make the sigma-rs database hold the grammar's SUMO files, loading them into it if the
     * stamp file shows that it does not. Side effects: may replace the database's contents and
     * its stamp file, and prints progress on standard error.
     *
     * @param sigmaExe the sigma-rs program
     * @param db the database folder
     * @param grammar the grammar, whose recorded SUMO files are wanted
     * @param verbosityNote not used
     * @return null if the database holds the files (or now does); otherwise why it could not
     *         be made to, for example because the grammar itself is out of date
     */
    static String ensure(String sigmaExe, Path db, Grammar grammar, int verbosityNote) {
        List<KbFiles.Entry> sumo = new ArrayList<>();
        for (KbFiles.Entry entry : grammar.kbFiles()) if (!entry.role().equals("project")) sumo.add(entry);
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
        List<String> stale = KbFiles.staleness(grammar);
        if (!stale.isEmpty())
            return "the grammar is out of date with the SUMO files on disk (" + String.join("; ", stale.subList(0, Math.min(3, stale.size())))
                   + (stale.size() > 3 ? "; ..." : "") + "): rebuild it with ./build.sh --grammar"
                   + (grammar.development() ? " --development" : "");
        return load(sigmaExe, db, sumo, want, grammar.development());
    }

    //=======================================
    /**
     * Load SUMO files into a sigma-rs database, replacing what it held, and write its stamp
     * file. Side effects: runs sigma-rs (which can take minutes), rewrites the database and
     * its stamp file, and prints progress on standard error.
     *
     * @param sigmaExe the sigma-rs program
     * @param db the database folder
     * @param sumo the SUMO files to load
     * @param manifest the list of the files, as written by {@link KbFiles#manifest}, for the stamp file
     * @param development whether the files include SUMO's development/ files (for messages)
     * @return null on success, else why the load failed
     */
    static String load(String sigmaExe, Path db, List<KbFiles.Entry> sumo, String manifest, boolean development) {
        System.err.println("loading the grammar's " + sumo.size() + " SUMO files" + (development ? " (with development/)" : "")
                           + " into sigma-rs (" + db + ") so that both have the same knowledge base;"
                           + " a few minutes...");
        List<String> command = new ArrayList<>(List.of(sigmaExe, "--ugly", "--db", db.toString()));
        for (KbFiles.Entry entry : sumo) { command.add("-f"); command.add(entry.path().toString()); }
        command.add("load");
        command.add("--flush");
        try {
            Files.createDirectories(db.toAbsolutePath().getParent());
            Files.deleteIfExists(stamp(db));
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            String home = SigmaRs.sigmaHome();
            if (home != null) builder.environment().put("SIGMA_HOME", home);
            Path log = Files.createTempFile("nl2kif-sigma-load-", ".log");
            builder.redirectOutput(log.toFile());
            try (Progress.Task task = Progress.start("loading SUMO into sigma-rs")) {
                Process proc = builder.start();
                proc.getOutputStream().close();
                int exit = proc.waitFor();
                if (exit != 0) {
                    List<String> lines = Files.readAllLines(log);
                    return "sigma-rs could not load the files (exit " + exit + "): "
                           + String.join(" / ", lines.subList(Math.max(0, lines.size() - 4), lines.size()))
                           + " (full output: " + log + ")";
                }
            }
            Files.deleteIfExists(log);
            Files.writeString(stamp(db), manifest);
            System.err.println("sigma-rs now has the grammar's " + sumo.size() + " SUMO files");
            return null;
        } catch (IOException error) {
            return "cannot run sigma-rs (" + sigmaExe + "): " + error.getMessage();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return "interrupted";
        }
    }

    //=======================================
    /**
     * Find the database named by sigma-rs arguments (--db DIR).
     *
     * @param sigmaArgs the arguments to sigma-rs
     * @return the database folder, or null if none is named
     */
    static Path dbOf(List<String> sigmaArgs) {
        int index = sigmaArgs.indexOf("--db");
        return index >= 0 && index + 1 < sigmaArgs.size() ? Path.of(sigmaArgs.get(index + 1)) : null;
    }

    //=======================================
    /**
     * For the translate, chat and status commands: make the sigma-rs database match the
     * grammar, or stop the program. Without a database named in the arguments there is
     * nothing to check, so sigma-rs's own default is used as it is, with a warning. Side
     * effects: as for {@link #ensure}; exits the program with status 1 if the database cannot
     * be made to match.
     *
     * @param sigmaExe the sigma-rs program
     * @param sigmaArgs the arguments to sigma-rs, which may name the database with --db
     * @param grammar the grammar
     */
    static void ensureOrExit(String sigmaExe, List<String> sigmaArgs, Grammar grammar) {
        Path db = dbOf(sigmaArgs);
        if (db == null) {
            System.err.println("warning: no --sigma-db given, so nl2kif cannot check that sigma-rs has loaded the same"
                               + " .kif files as the grammar");
            return;
        }
        String problem = ensure(sigmaExe, db, grammar, 0);
        if (problem != null) {
            System.err.println("error: sigma-rs and the grammar must load the same .kif files, but " + problem);
            System.err.println("  -> fix that, or run without sigma-rs (no --validate / --sigma)");
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------ commands for the scripts

    //=======================================
    /**
     * The sync-sigma command of the scripts: "sync-sigma GRAMMAR --sigma BIN --sigma-db DB"
     * loads the grammar's SUMO files into the database if it does not hold them. Side effects:
     * as for {@link #ensure}; prints the outcome and exits with status 1 on failure or 2 on a
     * usage error.
     *
     * @param args the command line, starting with the command name and the grammar file
     * @throws IOException if the grammar cannot be read
     */
    static void syncCommand(String[] args) throws IOException {
        String exe = "sumo";
        Path db = null;
        for (int index = 2; index < args.length; index++) {
            switch (args[index]) {
                case "--sigma" -> exe = args[++index];
                case "--sigma-db" -> db = Path.of(args[++index]);
                default -> { System.err.println("sync-sigma: unknown option " + args[index]); System.exit(2); }
            }
        }
        if (db == null) { System.err.println("usage: sync-sigma GRAMMAR --sigma BIN --sigma-db DB"); System.exit(2); }
        Grammar grammar = Main.loadGrammar(Path.of(args[1]));
        String problem = ensure(exe, db, grammar, 0);
        if (problem != null) { System.err.println("error: " + problem); System.exit(1); }
        System.out.println("sigma-rs (" + db + ") and " + args[1] + " have the same " + grammar.kbFiles().size()
                           + " .kif files" + (grammar.development() ? " (with SUMO's development/)" : ""));
    }

    //=======================================
    /**
     * The kb-check command of the scripts: "kb-check GRAMMAR [--development]" says whether
     * the grammar is current with the SUMO files on disk and was built with (or without)
     * SUMO's development/ files as asked. Side effects: prints "current: ..." or one
     * "stale: ..." line per reason, and in the second case exits with status 3.
     *
     * @param args the command line, starting with the command name and the grammar file
     * @throws IOException if the grammar cannot be read
     */
    static void checkCommand(String[] args) throws IOException {
        boolean wantDev = false;
        for (int index = 2; index < args.length; index++) if (args[index].equals("--development")) wantDev = true;
        Grammar grammar = Main.loadGrammar(Path.of(args[1]));
        List<String> stale = KbFiles.staleness(grammar);
        if (grammar.development() != wantDev)
            stale.add(0, "it was built " + (grammar.development() ? "with" : "without") + " SUMO's development/ files");
        if (stale.isEmpty()) {
            System.out.println("current: " + grammar.kbFiles().size() + " .kif files" + (grammar.development() ? " (with development/)" : ""));
            return;
        }
        for (String text : stale) System.out.println("stale: " + text);
        System.exit(3);
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("SigmaSync class: keep sigma-rs's knowledge base in step with the grammar");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  c <grammar> - say whether the grammar is current with the SUMO files on disk");
        System.out.println("  s <grammar> <sigmaExe> <db> - load the grammar's SUMO files into the sigma-rs");
        System.out.println("      database if it does not hold them already");
        System.out.println("  m <db> - print the list of files the database was loaded from");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and its arguments; no arguments or -h prints the help
     * @throws IOException if a file cannot be read
     */
    public static void main(String[] args) throws IOException {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        switch (args[0]) {
            case "-c" -> checkCommand(new String[]{"kb-check", args[1]});
            case "-s" -> {
                if (args.length < 4) { showHelp(); return; }
                syncCommand(new String[]{"sync-sigma", args[1], "--sigma", args[2], "--sigma-db", args[3]});
            }
            case "-m" -> {
                Path file = stamp(Path.of(args[1]));
                System.out.print(Files.isRegularFile(file) ? Files.readString(file) : "no stamp file " + file + "\n");
            }
            default -> showHelp();
        }
    }
}
