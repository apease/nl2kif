package englishtokif;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;

/**
 * Checks translations with the sigma-rs command-line tool {@code sumo}
 * (https://github.com/ontologyportal/sigma-rs), run as a subprocess against
 * a SUMO knowledge base it has loaded (normally its LMDB cache, made once
 * with {@code sumo -c --git https://github.com/ontologyportal/sumo load}):
 * <ul>
 *   <li>{@link #validate}: {@code sumo validate FORMULA}, sigma-rs's parse and
 *       semantic checks (arity, argument types against domain/range, unknown
 *       symbols...), reported as errors and warnings;</li>
 *   <li>{@link #checkConsistency}: the formula is written to a temporary
 *       {@code .kif.tq} test bundle and {@code sumo audit BUNDLE --json} asks a
 *       theorem prover (sigma-rs's native prover, Vampire or E) to saturate its
 *       SInE neighbourhood of SUMO looking for a contradiction. Finding none
 *       does not prove the formula consistent with SUMO.</li>
 * </ul>
 */
public final class SigmaRs {
    /** Outcome of {@code sumo validate}: counts, sigma-rs's messages, and whether the tool ran at all. */
    public record Validation(int errors, int warnings, List<String> messages, String failure) {
        public boolean ran() { return failure == null; }

        /** The symbols sigma-rs reports as not declared in the knowledge base ("unknown-symbol: 'X'"). */
        public List<String> unknownSymbols() {
            List<String> out = new ArrayList<>();
            Pattern p = Pattern.compile("unknown[- ]symbol[^']*'([^']+)'|'([^']+)' is not declared", Pattern.CASE_INSENSITIVE);
            for (String m : messages) {
                Matcher x = p.matcher(m);
                while (x.find()) { String sym = x.group(1) != null ? x.group(1) : x.group(2); if (!out.contains(sym)) out.add(sym); }
            }
            return out;
        }
        public String summary() {
            if (!ran()) return "not validated";
            return plural(errors, "error") + ", " + plural(warnings, "warning");
        }
    }

    public enum Verdict { NO_CONTRADICTION_FOUND, CONTRADICTION, ERROR }

    /** One axiom a contradiction cites. */
    public record Axiom(String file, int line, String kif) {
        @Override public String toString() {
            return (file.equals("the translation") ? file : file + ":" + line) + "  " + kif;
        }
    }

    /** Outcome of the prover's search for a contradiction. */
    public record Consistency(Verdict verdict, List<List<Axiom>> contradictions, String detail) {}

    private final String executable;
    private final List<String> globalArgs;
    private final String backend;
    private final int timeoutSecs;
    private final Path workDir;

    /**
     * @param executable  the sigma-rs binary (normally {@code sumo} on the PATH)
     * @param globalArgs  arguments placed before the subcommand: {@code --db DIR}, {@code -c},
     *                    {@code --config PATH}, {@code -f extra.kif}...
     * @param backend     sigma-rs prover backend for the contradiction check: native,
     *                    subprocess (Vampire), e/eprover or embedded; null for sigma-rs's default
     * @param timeoutSecs prover time limit; each subprocess also gets this plus a minute to load
     */
    public SigmaRs(String executable, List<String> globalArgs, String backend, int timeoutSecs) throws IOException {
        this.executable = executable;
        this.globalArgs = List.copyOf(globalArgs);
        this.backend = backend;
        this.timeoutSecs = timeoutSecs;
        this.workDir = Files.createTempDirectory("nl2kif-sigma");
        this.workDir.toFile().deleteOnExit();
    }

    /**
     * The project's own .kif files sigma-rs reads with every call (-f FILE):
     * exactly the grammar's project files (data/extra-formats.kif,
     * extra-terms.kif, tense.kif, example.kif), as the grammar recorded them,
     * so that sigma-rs knows the same terms the grammar does. A grammar from an
     * older nl2kif records none: then the data/ files next to it are used.
     */
    public static List<String> projectFiles(Grammar g, Path grammar) {
        List<String> out = new ArrayList<>();
        for (KbFiles.Entry e : g.kbFiles())
            if (e.role().equals("project") && Files.isRegularFile(e.path())) { out.add("-f"); out.add(e.path().toString()); }
        if (!out.isEmpty() || !g.kbFiles().isEmpty()) return out;
        Path parent = grammar.toAbsolutePath().getParent();
        for (String name : KbFiles.PROJECT)
            for (Path c : new Path[]{Path.of("data", name), parent == null ? null : parent.resolve("data").resolve(name)})
                if (c != null && Files.isRegularFile(c)) { out.add("-f"); out.add(c.toString()); break; }
        return out;
    }

    /** Prover backend names: vampire is sigma-rs's "subprocess" backend. */
    public static String backendName(String prover) {
        return switch (prover.toLowerCase()) {
            case "vampire", "subprocess" -> "subprocess";
            case "e", "eprover" -> "eprover";
            case "native", "supr" -> "native";
            case "embedded", "vampire-embedded" -> "embedded";
            default -> throw new IllegalArgumentException(
                "unknown prover \"" + prover + "\": use native, vampire, eprover or embedded");
        };
    }

    public String describe() {
        return executable + (globalArgs.isEmpty() ? "" : " " + String.join(" ", globalArgs));
    }

    // ------------------------------------------------------------------ validate

    private static final Pattern SUMMARY =
        Pattern.compile("Validated formula: .*: (\\d+) errors?, (\\d+) warnings?\\s*$", Pattern.MULTILINE);

    /** Run {@code sumo validate FORMULA}. */
    public Validation validate(String kif) {
        List<String> cmd = command("validate");
        cmd.add(kif);
        Run r;
        try {
            r = run(cmd, 60 + timeoutSecs);
        } catch (IOException e) {
            return new Validation(0, 0, List.of(), e.getMessage());
        }
        Matcher m = SUMMARY.matcher(r.stdout);
        if (!m.find())
            return new Validation(0, 0, List.of(), "sigma-rs did not report on the formula (exit "
                                  + r.exit + "): " + firstLines(r.stderr.isBlank() ? r.stdout : r.stderr, 3));
        return new Validation(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), diagnostics(r.stderr), null);
    }

    /** sigma-rs's pretty-printed diagnostics, one entry per finding (they are separated by blank lines). */
    private static List<String> diagnostics(String stderr) {
        List<String> out = new ArrayList<>();
        for (String block : stderr.split("\\R\\s*\\R")) {
            String b = block.strip();
            if (b.isEmpty() || b.startsWith("[") && b.contains("INFO")) continue;
            out.add(b.replaceAll("\\R\\s*", " | "));
        }
        return out;
    }

    // ------------------------------------------------------------------ consistency

    /** Ask the prover for a contradiction between the formula and SUMO. */
    public Consistency checkConsistency(String kif, String note) {
        Path bundle;
        try {
            bundle = Files.createTempFile(workDir, "sentence-", ".kif.tq");
            bundle.toFile().deleteOnExit();
            Files.writeString(bundle, "(note " + Json.quote(note) + ")\n" + kif + "\n");
        } catch (IOException e) {
            return new Consistency(Verdict.ERROR, List.of(), "cannot write a test bundle: " + e.getMessage());
        }
        List<String> cmd = command("audit");
        cmd.add(bundle.toString());
        cmd.add("--json");
        cmd.add("--timeout");
        cmd.add(Integer.toString(timeoutSecs));
        if (backend != null) { cmd.add("--backend"); cmd.add(backend); }
        Run r;
        try {
            r = run(cmd, 120 + timeoutSecs);
        } catch (IOException e) {
            return new Consistency(Verdict.ERROR, List.of(), e.getMessage());
        } finally {
            try { Files.deleteIfExists(bundle); } catch (IOException ignored) {}
        }
        Object json;
        try {
            int start = r.stdout.indexOf('{');
            if (start < 0) throw new IllegalArgumentException("no JSON");
            json = Json.parse(r.stdout.substring(start).strip());
        } catch (RuntimeException e) {
            return new Consistency(Verdict.ERROR, List.of(), "sigma-rs audit gave no report (exit " + r.exit + "): "
                                   + firstLines(r.stderr.isBlank() ? r.stdout : r.stderr, 3));
        }
        List<List<Axiom>> found = new ArrayList<>();
        if (Json.get(json, "contradictions") instanceof List<?> cs)
            for (Object c : cs) {
                List<Axiom> axioms = new ArrayList<>();
                if (Json.get(c, "axioms") instanceof List<?> as)
                    for (Object a : as) {
                        Object file = Json.get(a, "file"), line = Json.get(a, "line"), k = Json.get(a, "kif");
                        String f = file == null ? "?" : file.toString();
                        if (f.equals(bundle.toString()) || f.endsWith(bundle.getFileName().toString()))
                            f = "the translation";
                        axioms.add(new Axiom(f,
                                             line instanceof Double d ? d.intValue() : 0, k == null ? "" : k.toString()));
                    }
                found.add(axioms);
            }
        boolean inconsistent = Boolean.TRUE.equals(Json.get(json, "inconsistent")) || !found.isEmpty();
        if (inconsistent) return new Consistency(Verdict.CONTRADICTION, found, "the prover derived a contradiction");
        return new Consistency(Verdict.NO_CONTRADICTION_FOUND, List.of(),
                               "no contradiction found within " + timeoutSecs + " s (this does not prove consistency)");
    }

    // ------------------------------------------------------------------ chat: tell, ask, proofs

    /** What a sigma-rs command printed. */
    public record Output(int exit, String stdout, String stderr, String failure) {
        public boolean ran() { return failure == null; }
        public String text() { return stdout + (stderr.isBlank() ? "" : "\n--- messages ---\n" + stderr); }
    }

    /**
     * Commit a KIF file to the knowledge base: {@code sumo --db DB -f FILE load}.
     * sigma-rs reconciles the file with what it held before under the same
     * name, so statements removed from the file are retracted.
     */
    public Output load(Path kifFile) {
        List<String> cmd = command("load");
        cmd.add(cmd.size() - 1, "-f");
        cmd.add(cmd.size() - 1, kifFile.toString());
        return runSafely(cmd, 600);
    }

    public enum Answer { PROVED, DISPROVED, TIMEOUT, UNKNOWN, INPUT_ERROR, ERROR }

    /** A prover's answer to a conjecture, with any variable bindings and its whole output (the proof). */
    public record AskResult(Answer answer, Map<String, String> bindings, String transcript, String detail,
                            Map<String, VampireQa.Skolem> skolems) {
        public AskResult(Answer answer, Map<String, String> bindings, String transcript, String detail) {
            this(answer, bindings, transcript, detail, Map.of());
        }
    }

    /** Vampire question answering (answer literals), when set: questions are asked through it. */
    private VampireQa qa;
    public SigmaRs questionAnswering(VampireQa qa) { this.qa = qa; return this; }
    public VampireQa questionAnswering() { return qa; }

    /**
     * Write the TPTP problem for a conjecture, with SUMO and the extra files:
     * {@code sumo ask CONJECTURE -k FILE}, which writes the problem instead of
     * running the prover.
     */
    Path writeProblem(String conjecture, int timeout, List<Path> extraFiles) throws IOException {
        Path file = Files.createTempFile(workDir, "question-", ".p");
        Files.delete(file);
        List<String> cmd = command("ask");
        for (Path f : extraFiles) { cmd.add(cmd.size() - 1, "-f"); cmd.add(cmd.size() - 1, f.toString()); }
        cmd.add(conjecture);
        cmd.addAll(List.of("--timeout", Integer.toString(timeout), "-k", file.toString()));
        Output o = runSafely(cmd, 600);
        if (!o.ran()) throw new IOException(o.failure());
        if (!Files.isRegularFile(file) || Files.size(file) == 0)
            throw new IOException("sigma-rs did not write the TPTP problem (sumo ask ... -k FILE, exit " + o.exit() + "): "
                                  + firstLines(o.stderr().isBlank() ? o.stdout() : o.stderr(), 3));
        return file;
    }

    /** Run any command with a time limit (Vampire, for question answering). */
    Output exec(List<String> cmd, int limitSecs) { return runSafely(cmd, limitSecs); }

    private static final Pattern RESULT = Pattern.compile("^Result:\\s*(.+?)\\s*$", Pattern.MULTILINE);
    private static final Pattern BINDING = Pattern.compile("^\\s+(\\??[A-Za-z][\\w-]*)\\s*=\\s*(.+?)\\s*$");

    /** {@code sumo ask CONJECTURE --timeout S --proof kif --want-proof true}. */
    public AskResult ask(String conjecture, int timeout) { return ask(conjecture, timeout, List.of()); }

    /** As {@link #ask(String, int)}, with extra KIF files read for this question only ({@code -f FILE}), not committed. */
    public AskResult ask(String conjecture, int timeout, List<Path> extraFiles) {
        if (qa != null) {
            VampireQa.Result r = qa.ask(this, conjecture, timeout, extraFiles);
            SigmaRs.AskResult a = r.ask();
            return new AskResult(a.answer(), a.bindings(), a.transcript(), a.detail(), r.skolems());
        }
        List<String> cmd = command("ask");
        for (Path f : extraFiles) { cmd.add(cmd.size() - 1, "-f"); cmd.add(cmd.size() - 1, f.toString()); }
        cmd.add(conjecture);
        cmd.addAll(List.of("--timeout", Integer.toString(timeout), "--proof", "kif", "--want-proof", "true"));
        if (backend != null) { cmd.add("--backend"); cmd.add(backend); }
        Output o = runSafely(cmd, timeout + 120);
        if (!o.ran()) return new AskResult(Answer.ERROR, Map.of(), "", o.failure());
        Matcher m = RESULT.matcher(o.stdout());
        if (!m.find()) return new AskResult(Answer.ERROR, Map.of(), o.text(),
                                            "sigma-rs gave no result (exit " + o.exit() + "): " + firstLines(o.stderr().isBlank() ? o.stdout() : o.stderr(), 3));
        String verdict = m.group(1).toLowerCase();
        Map<String, String> bindings = new LinkedHashMap<>();
        String[] lines = o.stdout().substring(m.end()).split("\\R");
        for (String l : lines) {
            if (l.isBlank()) { if (!bindings.isEmpty()) break; continue; }
            Matcher b = BINDING.matcher(l);
            if (!b.matches()) break;
            bindings.put(b.group(1), b.group(2));
        }
        Answer a = verdict.startsWith("proved") ? Answer.PROVED
                 : verdict.startsWith("disproved") ? Answer.DISPROVED
                 : verdict.startsWith("timeout") ? Answer.TIMEOUT
                 : verdict.startsWith("input") ? Answer.INPUT_ERROR : Answer.UNKNOWN;
        return new AskResult(a, bindings, o.text(), m.group(1));
    }

    /** The derivation of a contradiction: {@code sumo audit BUNDLE --proof kif} (with --ugly, printed inline). */
    public String contradictionProof(String kif, String note) {
        Path bundle;
        try {
            bundle = Files.createTempFile(workDir, "proof-", ".kif.tq");
            Files.writeString(bundle, "(note " + Json.quote(note) + ")\n" + kif + "\n");
        } catch (IOException e) {
            return "(could not write a test bundle: " + e.getMessage() + ")";
        }
        List<String> cmd = command("audit");
        cmd.add(bundle.toString());
        cmd.addAll(List.of("--proof", "kif", "--timeout", Integer.toString(timeoutSecs)));
        if (backend != null) { cmd.add("--backend"); cmd.add(backend); }
        Output o = runSafely(cmd, 120 + timeoutSecs);
        try { Files.deleteIfExists(bundle); } catch (IOException ignored) {}
        return o.ran() ? o.text().replace(bundle.toString(), "the statement") : "(no derivation: " + o.failure() + ")";
    }

    /** sigma-rs's version line, or null if the binary doesn't run. */
    public String version() {
        Output o = runSafely(new ArrayList<>(List.of(executable, "--version")), 30);
        return o.ran() && o.exit() == 0 ? o.stdout().strip() : null;
    }

    private Output runSafely(List<String> cmd, int limit) {
        try {
            Run r = run(cmd, limit);
            return new Output(r.exit, r.stdout, r.stderr, null);
        } catch (IOException e) {
            return new Output(-1, "", "", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ process plumbing

    private List<String> command(String sub) {
        List<String> cmd = new ArrayList<>();
        cmd.add(executable);
        cmd.add("--ugly");                      // no ANSI styling in what we parse
        cmd.addAll(globalArgs);
        cmd.add(sub);
        return cmd;
    }

    private record Run(int exit, String stdout, String stderr) {}

    private Run run(List<String> cmd, int limitSecs) throws IOException {
        String sub = cmd.stream().filter(c -> Set.of("validate", "ask", "audit", "load").contains(c)).findFirst().orElse("");
        Progress.log(2, "running: " + String.join(" ", cmd.stream().map(SigmaRs::shellQuote).toList()));
        try (Progress.Task t = Progress.start("sigma-rs " + sub)) {
            Run r = run0(cmd, limitSecs);
            Progress.log(2, "sigma-rs " + sub + " exited with " + r.exit);
            if (Progress.verbosity() >= 3) {
                if (!r.stdout.isBlank()) Progress.log(3, "sigma-rs stdout:\n" + r.stdout.strip().indent(4).stripTrailing());
                if (!r.stderr.isBlank()) Progress.log(3, "sigma-rs stderr:\n" + r.stderr.strip().indent(4).stripTrailing());
            }
            return r;
        }
    }

    private static String shellQuote(String a) {
        return a.matches("[\\w./:=@%+,-]+") ? a : "'" + a.replace("'", "'\\''") + "'";
    }

    private Run run0(List<String> cmd, int limitSecs) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("NO_PAGER", "1");
        pb.environment().put("NO_COLOR", "1");
        String home = sigmaHome();
        if (home != null) pb.environment().put("SIGMA_HOME", home);
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            throw new IOException("cannot run sigma-rs (" + executable + "): " + e.getMessage()
                                  + " -- install it or give its path with --sigma", e);
        }
        p.getOutputStream().close();
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        Thread a = drain(p.getInputStream(), out), b = drain(p.getErrorStream(), err);
        try {
            if (!p.waitFor(limitSecs, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IOException("sigma-rs took longer than " + limitSecs + " s");
            }
            a.join(5000);
            b.join(5000);
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
        Run r = new Run(p.exitValue(), strip(out), strip(err));
        if (r.exit != 0 && (r.stderr + r.stdout).contains("Error parsing config.xml"))
            throw new IOException("sigma-rs could not read the SigmaKEE config.xml in "
                + (home != null ? home : System.getenv().getOrDefault("SIGMA_HOME", "~/.sigmakee")) + "/KBs ("
                + firstLine(r.stderr + "\n" + r.stdout, "config") + "). nl2kif does not use that file: set NL2KIF_SIGMA_HOME"
                + " to an empty directory (start.sh uses ~/.nl2kif/sigma/home), or fix the file");
        return r;
    }

    /**
     * The SIGMA_HOME sigma-rs runs with. sigma-rs 2.x reads $SIGMA_HOME/KBs/config.xml
     * on every command, even without -c; nl2kif passes --db and -f and needs
     * none of it, so it uses a home of its own when there is one:
     * $NL2KIF_SIGMA_HOME, else ~/.nl2kif/sigma/home if it exists. null: inherit.
     */
    static String sigmaHome() {
        String h = System.getenv("NL2KIF_SIGMA_HOME");
        if (h != null && !h.isBlank()) return h;
        java.nio.file.Path d = java.nio.file.Path.of(System.getProperty("user.home"), ".nl2kif", "sigma", "home");
        return java.nio.file.Files.isDirectory(d) ? d.toString() : null;
    }

    private static String firstLine(String text, String containing) {
        for (String l : text.split("\\R")) if (l.contains(containing)) return l.strip();
        return text.strip();
    }

    private static Thread drain(InputStream in, ByteArrayOutputStream to) {
        Thread t = new Thread(() -> { try { in.transferTo(to); } catch (IOException ignored) {} });
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static String strip(ByteArrayOutputStream b) {
        return b.toString(StandardCharsets.UTF_8).replaceAll("\u001B\\[[0-9;]*[A-Za-z]", "");
    }

    private static String firstLines(String s, int n) {
        String[] ls = s.strip().split("\\R");
        return String.join(" | ", Arrays.copyOfRange(ls, 0, Math.min(n, ls.length)));
    }

    private static String plural(int n, String noun) { return n + " " + noun + (n == 1 ? "" : "s"); }
}
