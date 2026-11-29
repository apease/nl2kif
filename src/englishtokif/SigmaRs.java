package englishtokif;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;

/**
 * Checks translations and answers questions with the sigma-rs command line program
 * {@code sumo} (https://github.com/ontologyportal/sigma-rs), run as a separate process
 * against a SUMO knowledge base it has loaded (normally its database, made once with
 * {@code sumo -c --git https://github.com/ontologyportal/sumo load}):
 * <ul>
 *   <li>{@link #validate}: {@code sumo validate FORMULA}, sigma-rs's syntactic and semantic
 *       checks (arity, argument types against domain and range, unknown symbols ...),
 *       reported as errors and warnings;</li>
 *   <li>{@link #checkConsistency}: the formula is written to a temporary {@code .kif.tq} test
 *       bundle and {@code sumo audit BUNDLE --json} asks a theorem prover (sigma-rs's own
 *       prover, Vampire or E) to saturate the part of SUMO relevant to it (by the SInE
 *       selection) looking for a contradiction. Finding none does not prove the formula
 *       consistent with SUMO;</li>
 *   <li>{@link #ask}: {@code sumo ask CONJECTURE}, an attempt to prove a conjecture, with the
 *       values found for its existentially quantified variables, or through
 *       {@link VampireQa} when that is configured;</li>
 *   <li>{@link #load}: add a .kif file to the knowledge base.</li>
 * </ul>
 * Used by {@link Main}, {@link Chat}, {@link TestStatus} and {@link Answerer}. Each object
 * keeps the program, its arguments, the prover settings and a temporary working folder.
 */
public final class SigmaRs {
    /**
     * The outcome of {@code sumo validate}: the numbers of errors and warnings, sigma-rs's
     * messages, and why the program did not run (null if it did).
     */
    public record Validation(int errors, int warnings, List<String> messages, String failure) {
        //=======================================
        /**
         * Decide whether sigma-rs ran.
         *
         * @return true if there is no failure
         */
        public boolean ran() { return failure == null; }

        //=======================================
        /**
         * The symbols that sigma-rs reports as not declared in the knowledge base
         * ("unknown-symbol: 'X'").
         *
         * @return the symbols, without repeats
         */
        public List<String> unknownSymbols() {
            List<String> out = new ArrayList<>();
            Pattern pattern = Pattern.compile("unknown[- ]symbol[^']*'([^']+)'|'([^']+)' is not declared", Pattern.CASE_INSENSITIVE);
            for (String msg : messages) {
                Matcher match = pattern.matcher(msg);
                while (match.find()) {
                    String sym = match.group(1) != null ? match.group(1) : match.group(2);
                    if (!out.contains(sym)) out.add(sym);
                }
            }
            return out;
        }

        //=======================================
        /**
         * Describe the outcome.
         *
         * @return "N errors, N warnings", or "not validated"
         */
        public String summary() {
            if (!ran()) return "not validated";
            return plural(errors, "error") + ", " + plural(warnings, "warning");
        }
    }

    /**
     * The outcome of the search for a contradiction: none found, a contradiction, or an error.
     */
    public enum Verdict { NO_CONTRADICTION_FOUND, CONTRADICTION, ERROR }

    /**
     * An axiom that a contradiction uses: its file, its line and its formula.
     */
    public record Axiom(String file, int line, String kif) {
        //=======================================
        /**
         * Show the axiom with where it is from.
         *
         * @return "FILE:LINE  FORMULA" ("the translation" for the formula checked)
         */
        @Override public String toString() {
            return (file.equals("the translation") ? file : file + ":" + line) + "  " + kif;
        }
    }

    /**
     * The outcome of the prover's search for a contradiction: the verdict, the contradictions
     * found (each as the axioms it uses), and a description.
     */
    public record Consistency(Verdict verdict, List<List<Axiom>> contradictions, String detail) {}

    private final String executable;
    private final List<String> globalArgs;
    private final String backend;
    private final int timeoutSecs;
    private final Path workDir;

    //=======================================
    /**
     * Make a client of sigma-rs. Side effect: creates a temporary working folder, deleted
     * when the program ends.
     *
     * @param executable the sigma-rs program (normally {@code sumo} on the PATH)
     * @param globalArgs arguments placed before the subcommand: {@code --db DIR}, {@code -c},
     *        {@code --config PATH}, {@code -f extra.kif} ...
     * @param backend the prover sigma-rs uses for the contradiction check: native, subprocess
     *        (Vampire), eprover or embedded; null for sigma-rs's default
     * @param timeoutSecs the prover's time limit; each run of sigma-rs also gets this plus a
     *        minute to load
     * @throws IOException if the working folder cannot be made
     */
    public SigmaRs(String executable, List<String> globalArgs, String backend, int timeoutSecs) throws IOException {
        this.executable = executable;
        this.globalArgs = List.copyOf(globalArgs);
        this.backend = backend;
        this.timeoutSecs = timeoutSecs;
        this.workDir = Files.createTempDirectory("nl2kif-sigma");
        this.workDir.toFile().deleteOnExit();
    }

    //=======================================
    /**
     * The project's own .kif files that sigma-rs reads on every call (-f FILE): exactly the
     * grammar's project files (data/extra-formats.kif, extra-terms.kif, tense.kif,
     * example.kif), as the grammar recorded them, so that sigma-rs knows the same terms the
     * grammar does. A grammar from an older NL2KIF records none: then the data/ files next to
     * it are used.
     *
     * @param grammar the grammar
     * @param grammarFile the grammar's file
     * @return the arguments: "-f" and a path for each file
     */
    public static List<String> projectFiles(Grammar grammar, Path grammarFile) {
        List<String> out = new ArrayList<>();
        for (KbFiles.Entry entry : grammar.kbFiles())
            if (entry.role().equals("project") && Files.isRegularFile(entry.path())) { out.add("-f"); out.add(entry.path().toString()); }
        if (!out.isEmpty() || !grammar.kbFiles().isEmpty()) return out;
        Path parent = grammarFile.toAbsolutePath().getParent();
        for (String name : KbFiles.PROJECT)
            for (Path candidate : new Path[]{Path.of("data", name), parent == null ? null : parent.resolve("data").resolve(name)})
                if (candidate != null && Files.isRegularFile(candidate)) { out.add("-f"); out.add(candidate.toString()); break; }
        return out;
    }

    //=======================================
    /**
     * Give sigma-rs's backend name for a prover: vampire is sigma-rs's "subprocess" backend.
     *
     * @param prover native, vampire, eprover or embedded (or sigma-rs's own names for them)
     * @return the backend name
     * @throws IllegalArgumentException for an unknown prover
     */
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

    //=======================================
    /**
     * Describe the program and its arguments, for messages.
     *
     * @return the command line prefix
     */
    public String describe() {
        return executable + (globalArgs.isEmpty() ? "" : " " + String.join(" ", globalArgs));
    }

    // ------------------------------------------------------------------ validate

    private static final Pattern SUMMARY =
        Pattern.compile("Validated formula: .*: (\\d+) errors?, (\\d+) warnings?\\s*$", Pattern.MULTILINE);

    //=======================================
    /**
     * Run {@code sumo validate FORMULA}. Side effect: runs sigma-rs.
     *
     * @param kif the formula
     * @return the numbers of errors and warnings with sigma-rs's messages, or why it did not run
     */
    public Validation validate(String kif) {
        List<String> command = command("validate");
        command.add(kif);
        Run result;
        try {
            result = run(command, 60 + timeoutSecs);
        } catch (IOException error) {
            return new Validation(0, 0, List.of(), error.getMessage());
        }
        Matcher match = SUMMARY.matcher(result.stdout);
        if (!match.find())
            return new Validation(0, 0, List.of(), "sigma-rs did not report on the formula (exit "
                                  + result.exit + "): " + firstLines(result.stderr.isBlank() ? result.stdout : result.stderr, 3));
        return new Validation(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2)), diagnostics(result.stderr), null);
    }

    //=======================================
    /**
     * Split sigma-rs's printed messages into one entry per finding (they are separated by
     * blank lines), leaving out its information lines.
     *
     * @param stderr what sigma-rs printed on standard error
     * @return the findings, each on one line
     */
    private static List<String> diagnostics(String stderr) {
        List<String> out = new ArrayList<>();
        for (String block : stderr.split("\\R\\s*\\R")) {
            String body = block.strip();
            if (body.isEmpty() || body.startsWith("[") && body.contains("INFO")) continue;
            out.add(body.replaceAll("\\R\\s*", " | "));
        }
        return out;
    }

    // ------------------------------------------------------------------ consistency

    //=======================================
    /**
     * Ask the prover for a contradiction between a formula and SUMO. Side effects: runs
     * sigma-rs, with a temporary test bundle that is deleted afterwards.
     *
     * @param kif the formula
     * @param note a note for the bundle, such as the English sentence
     * @return the verdict, the contradictions found and a description
     */
    public Consistency checkConsistency(String kif, String note) {
        Path bundle;
        try {
            bundle = Files.createTempFile(workDir, "sentence-", ".kif.tq");
            bundle.toFile().deleteOnExit();
            Files.writeString(bundle, "(note " + Json.quote(note) + ")\n" + kif + "\n");
        } catch (IOException error) {
            return new Consistency(Verdict.ERROR, List.of(), "cannot write a test bundle: " + error.getMessage());
        }
        List<String> command = command("audit");
        command.add(bundle.toString());
        command.add("--json");
        command.add("--timeout");
        command.add(Integer.toString(timeoutSecs));
        if (backend != null) { command.add("--backend"); command.add(backend); }
        Run result;
        try {
            result = run(command, 120 + timeoutSecs);
        } catch (IOException error) {
            return new Consistency(Verdict.ERROR, List.of(), error.getMessage());
        } finally {
            try { Files.deleteIfExists(bundle); } catch (IOException ignored) {}
        }
        Object json;
        try {
            int start = result.stdout.indexOf('{');
            if (start < 0) throw new IllegalArgumentException("no JSON");
            json = Json.parse(result.stdout.substring(start).strip());
        } catch (RuntimeException error) {
            return new Consistency(Verdict.ERROR, List.of(), "sigma-rs audit gave no report (exit " + result.exit + "): "
                                   + firstLines(result.stderr.isBlank() ? result.stdout : result.stderr, 3));
        }
        List<List<Axiom>> found = contradictions(json, bundle);
        boolean inconsistent = Boolean.TRUE.equals(Json.get(json, "inconsistent")) || !found.isEmpty();
        if (inconsistent) return new Consistency(Verdict.CONTRADICTION, found, "the prover derived a contradiction");
        return new Consistency(Verdict.NO_CONTRADICTION_FOUND, List.of(),
                               "no contradiction found within " + timeoutSecs + " s (this does not prove consistency)");
    }

    //=======================================
    /**
     * Read the contradictions of sigma-rs's audit report.
     *
     * @param json the report, as read by {@link Json#parse}
     * @param bundle the test bundle, whose axioms are named "the translation"
     * @return each contradiction as the axioms it uses
     */
    private static List<List<Axiom>> contradictions(Object json, Path bundle) {
        List<List<Axiom>> found = new ArrayList<>();
        if (Json.get(json, "contradictions") instanceof List<?> contradictions)
            for (Object contradiction : contradictions) {
                List<Axiom> axioms = new ArrayList<>();
                if (Json.get(contradiction, "axioms") instanceof List<?> axiomList)
                    for (Object axiom : axiomList) {
                        Object file = Json.get(axiom, "file"), line = Json.get(axiom, "line"), kif = Json.get(axiom, "kif");
                        String form = file == null ? "?" : file.toString();
                        if (form.equals(bundle.toString()) || form.endsWith(bundle.getFileName().toString()))
                            form = "the translation";
                        axioms.add(new Axiom(form, line instanceof Double number ? number.intValue() : 0,
                                             kif == null ? "" : kif.toString()));
                    }
                found.add(axioms);
            }
        return found;
    }

    // ------------------------------------------------------------------ chat: tell, ask, proofs

    /**
     * What a sigma-rs command printed: its exit status, standard output and standard error,
     * and why it did not run (null if it did).
     */
    public record Output(int exit, String stdout, String stderr, String failure) {
        //=======================================
        /**
         * Decide whether the command ran.
         *
         * @return true if there is no failure
         */
        public boolean ran() { return failure == null; }

        //=======================================
        /**
         * All that the command printed.
         *
         * @return standard output, then any messages
         */
        public String text() { return stdout + (stderr.isBlank() ? "" : "\n--- messages ---\n" + stderr); }
    }

    //=======================================
    /**
     * Add a .kif file to the knowledge base for good: {@code sumo --db DB -f FILE load}.
     * sigma-rs reconciles the file with what it held before under the same name, so
     * statements removed from the file are retracted. Side effect: changes the knowledge base.
     *
     * @param kifFile the file
     * @return what sigma-rs printed
     */
    public Output load(Path kifFile) {
        List<String> command = command("load");
        command.add(command.size() - 1, "-f");
        command.add(command.size() - 1, kifFile.toString());
        return runSafely(command, 600);
    }

    /**
     * The prover's answer to a conjecture: proved, disproved, out of time, unknown, an error in
     * the input, or another error.
     */
    public enum Answer { PROVED, DISPROVED, TIMEOUT, UNKNOWN, INPUT_ERROR, ERROR }

    /**
     * The prover's answer to a conjecture, with the values found for its variables, its whole
     * output (the proof), a description, and the Skolem constants of the proof (from
     * {@link VampireQa}).
     */
    public record AskResult(Answer answer, Map<String, String> bindings, String transcript, String detail,
                            Map<String, VampireQa.Skolem> skolems) {
        //=======================================
        /**
         * Make an answer with no Skolem constants.
         *
         * @param answer the answer
         * @param bindings the values found, by variable
         * @param transcript the prover's output
         * @param detail a description
         */
        public AskResult(Answer answer, Map<String, String> bindings, String transcript, String detail) {
            this(answer, bindings, transcript, detail, Map.of());
        }
    }

    /** Vampire question answering (answer literals), when set: questions are asked through it. */
    private VampireQa qa;

    //=======================================
    /**
     * Ask questions through Vampire's question answering from now on. Side effect: changes
     * this client.
     *
     * @param qa the question answering setup, or null to ask through sigma-rs alone
     * @return this client
     */
    public SigmaRs questionAnswering(VampireQa qa) { this.qa = qa; return this; }

    //=======================================
    /**
     * The question answering setup.
     *
     * @return the setup, or null if none
     */
    public VampireQa questionAnswering() { return qa; }

    //=======================================
    /**
     * Write the TPTP problem for a conjecture, with SUMO and the extra files:
     * {@code sumo ask CONJECTURE -k FILE}, which writes the problem instead of running the
     * prover. Side effects: runs sigma-rs and creates the file in the working folder.
     *
     * @param conjecture the conjecture
     * @param timeout the time limit to write into the problem, in seconds
     * @param extraFiles .kif files read for this question only
     * @return the TPTP file
     * @throws IOException if sigma-rs fails or writes no problem
     */
    Path writeProblem(String conjecture, int timeout, List<Path> extraFiles) throws IOException {
        Path file = Files.createTempFile(workDir, "question-", ".p");
        Files.delete(file);
        List<String> command = command("ask");
        for (Path path : extraFiles) { command.add(command.size() - 1, "-f"); command.add(command.size() - 1, path.toString()); }
        command.add(conjecture);
        command.addAll(List.of("--timeout", Integer.toString(timeout), "-k", file.toString()));
        Output output = runSafely(command, 600);
        if (!output.ran()) throw new IOException(output.failure());
        if (!Files.isRegularFile(file) || Files.size(file) == 0)
            throw new IOException("sigma-rs did not write the TPTP problem (sumo ask ... -k FILE, exit " + output.exit() + "): "
                                  + firstLines(output.stderr().isBlank() ? output.stdout() : output.stderr(), 3));
        return file;
    }

    //=======================================
    /**
     * Run any command with a time limit (Vampire, for question answering). Side effect: runs
     * the command.
     *
     * @param command the command and its arguments
     * @param limitSecs the time limit, in seconds
     * @return what it printed, or why it did not run
     */
    Output exec(List<String> command, int limitSecs) { return runSafely(command, limitSecs); }

    private static final Pattern RESULT = Pattern.compile("^Result:\\s*(.+?)\\s*$", Pattern.MULTILINE);
    private static final Pattern BINDING = Pattern.compile("^\\s+(\\??[A-Za-z][\\w-]*)\\s*=\\s*(.+?)\\s*$");

    //=======================================
    /**
     * Try to prove a conjecture from the knowledge base: {@code sumo ask CONJECTURE --timeout S
     * --proof kif --want-proof true}. Side effect: runs sigma-rs (or Vampire).
     *
     * @param conjecture the conjecture
     * @param timeout the prover's time limit, in seconds
     * @return the answer
     */
    public AskResult ask(String conjecture, int timeout) { return ask(conjecture, timeout, List.of()); }

    //=======================================
    /**
     * Try to prove a conjecture, with extra .kif files read for this question only
     * ({@code -f FILE}), not added to the knowledge base. Through {@link VampireQa} when that
     * is set. Side effect: runs sigma-rs (or Vampire).
     *
     * @param conjecture the conjecture
     * @param timeout the prover's time limit, in seconds
     * @param extraFiles the extra files
     * @return the answer, with the values found for the conjecture's variables
     */
    public AskResult ask(String conjecture, int timeout, List<Path> extraFiles) {
        if (qa != null) {
            VampireQa.Result result = qa.ask(this, conjecture, timeout, extraFiles);
            SigmaRs.AskResult askResult = result.ask();
            return new AskResult(askResult.answer(), askResult.bindings(), askResult.transcript(), askResult.detail(), result.skolems());
        }
        List<String> command = command("ask");
        for (Path path : extraFiles) { command.add(command.size() - 1, "-f"); command.add(command.size() - 1, path.toString()); }
        command.add(conjecture);
        command.addAll(List.of("--timeout", Integer.toString(timeout), "--proof", "kif", "--want-proof", "true"));
        if (backend != null) { command.add("--backend"); command.add(backend); }
        Output output = runSafely(command, timeout + 120);
        if (!output.ran()) return new AskResult(Answer.ERROR, Map.of(), "", output.failure());
        Matcher match = RESULT.matcher(output.stdout());
        if (!match.find()) return new AskResult(Answer.ERROR, Map.of(), output.text(),
                                            "sigma-rs gave no result (exit " + output.exit() + "): " + firstLines(output.stderr().isBlank() ? output.stdout() : output.stderr(), 3));
        String verdict = match.group(1).toLowerCase();
        Map<String, String> bindings = new LinkedHashMap<>();
        String[] lines = output.stdout().substring(match.end()).split("\\R");
        for (String line : lines) {
            if (line.isBlank()) { if (!bindings.isEmpty()) break; continue; }
            Matcher binding = BINDING.matcher(line);
            if (!binding.matches()) break;
            bindings.put(binding.group(1), binding.group(2));
        }
        Answer answer = verdict.startsWith("proved") ? Answer.PROVED
                 : verdict.startsWith("disproved") ? Answer.DISPROVED
                 : verdict.startsWith("timeout") ? Answer.TIMEOUT
                 : verdict.startsWith("input") ? Answer.INPUT_ERROR : Answer.UNKNOWN;
        return new AskResult(answer, bindings, output.text(), match.group(1));
    }

    //=======================================
    /**
     * Get the derivation of a contradiction: {@code sumo audit BUNDLE --proof kif}. Side
     * effects: runs sigma-rs, with a temporary test bundle that is deleted afterwards.
     *
     * @param kif the formula
     * @param note a note for the bundle
     * @return the derivation, or a note of why there is none
     */
    public String contradictionProof(String kif, String note) {
        Path bundle;
        try {
            bundle = Files.createTempFile(workDir, "proof-", ".kif.tq");
            Files.writeString(bundle, "(note " + Json.quote(note) + ")\n" + kif + "\n");
        } catch (IOException error) {
            return "(could not write a test bundle: " + error.getMessage() + ")";
        }
        List<String> command = command("audit");
        command.add(bundle.toString());
        command.addAll(List.of("--proof", "kif", "--timeout", Integer.toString(timeoutSecs)));
        if (backend != null) { command.add("--backend"); command.add(backend); }
        Output output = runSafely(command, 120 + timeoutSecs);
        try { Files.deleteIfExists(bundle); } catch (IOException ignored) {}
        return output.ran() ? output.text().replace(bundle.toString(), "the statement") : "(no derivation: " + output.failure() + ")";
    }

    //=======================================
    /**
     * Ask sigma-rs for its version. Side effect: runs sigma-rs.
     *
     * @return its version line, or null if the program does not run
     */
    public String version() {
        Output output = runSafely(new ArrayList<>(List.of(executable, "--version")), 30);
        return output.ran() && output.exit() == 0 ? output.stdout().strip() : null;
    }

    //=======================================
    /**
     * Run a command, turning failures into an output that says why.
     *
     * @param command the command and its arguments
     * @param limit the time limit, in seconds
     * @return what it printed, or why it did not run
     */
    private Output runSafely(List<String> command, int limit) {
        try {
            Run result = run(command, limit);
            return new Output(result.exit, result.stdout, result.stderr, null);
        } catch (IOException error) {
            return new Output(-1, "", "", error.getMessage());
        }
    }

    // ------------------------------------------------------------------ process plumbing

    //=======================================
    /**
     * Start a sigma-rs command line: the program, --ugly (no terminal styling in what is
     * read back), the global arguments and the subcommand.
     *
     * @param sub the subcommand
     * @return the command line, to which arguments may be added
     */
    private List<String> command(String sub) {
        List<String> words = new ArrayList<>();
        words.add(executable);
        words.add("--ugly");                      // no ANSI styling in what we parse
        words.addAll(globalArgs);
        words.add(sub);
        return words;
    }

    /**
     * What a run printed: its exit status, standard output and standard error.
     */
    private record Run(int exit, String stdout, String stderr) {}

    //=======================================
    /**
     * Run a command under a progress display, logging the command at verbosity 2 and its
     * output at verbosity 3.
     *
     * @param command the command and its arguments
     * @param limitSecs the time limit, in seconds
     * @return what it printed
     * @throws IOException if it cannot be run, runs too long or is interrupted
     */
    private Run run(List<String> command, int limitSecs) throws IOException {
        String sub = command.stream().filter(word -> Set.of("validate", "ask", "audit", "load").contains(word)).findFirst().orElse("");
        Progress.log(2, "running: " + String.join(" ", command.stream().map(SigmaRs::shellQuote).toList()));
        try (Progress.Task task = Progress.start("sigma-rs " + sub)) {
            Run result = runProcess(command, limitSecs);
            Progress.log(2, "sigma-rs " + sub + " exited with " + result.exit);
            if (Progress.verbosity() >= 3) {
                if (!result.stdout.isBlank()) Progress.log(3, "sigma-rs stdout:\n" + result.stdout.strip().indent(4).stripTrailing());
                if (!result.stderr.isBlank()) Progress.log(3, "sigma-rs stderr:\n" + result.stderr.strip().indent(4).stripTrailing());
            }
            return result;
        }
    }

    //=======================================
    /**
     * Quote an argument as a shell would need it, for the log.
     *
     * @param arg the argument
     * @return the argument, in single quotes if needed
     */
    private static String shellQuote(String arg) {
        return arg.matches("[\\w./:=@%+,-]+") ? arg : "'" + arg.replace("'", "'\\''") + "'";
    }

    //=======================================
    /**
     * Run a command as a separate process, with the SIGMA_HOME that sigma-rs needs, reading
     * its output and killing it if it runs too long.
     *
     * @param command the command and its arguments
     * @param limitSecs the time limit, in seconds
     * @return what it printed (without terminal styling)
     * @throws IOException if it cannot be run, runs too long, is interrupted, or cannot read
     *         the SigmaKEE configuration file
     */
    private Run runProcess(List<String> command, int limitSecs) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().put("NO_PAGER", "1");
        builder.environment().put("NO_COLOR", "1");
        String home = sigmaHome();
        if (home != null) builder.environment().put("SIGMA_HOME", home);
        Process proc;
        try {
            proc = builder.start();
        } catch (IOException error) {
            throw new IOException("cannot run sigma-rs (" + executable + "): " + error.getMessage()
                                  + " -- install it or give its path with --sigma", error);
        }
        proc.getOutputStream().close();
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        Thread outDrain = drain(proc.getInputStream(), out), errDrain = drain(proc.getErrorStream(), err);
        try {
            if (!proc.waitFor(limitSecs, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new IOException("sigma-rs took longer than " + limitSecs + " s");
            }
            outDrain.join(5000);
            errDrain.join(5000);
        } catch (InterruptedException error) {
            proc.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", error);
        }
        Run run = new Run(proc.exitValue(), strip(out), strip(err));
        if (run.exit != 0 && (run.stderr + run.stdout).contains("Error parsing config.xml"))
            throw new IOException("sigma-rs could not read the SigmaKEE config.xml in "
                + (home != null ? home : System.getenv().getOrDefault("SIGMA_HOME", "~/.sigmakee")) + "/KBs ("
                + firstLine(run.stderr + "\n" + run.stdout, "config") + "). nl2kif does not use that file: set NL2KIF_SIGMA_HOME"
                + " to an empty directory (start.sh uses ~/.nl2kif/sigma/home), or fix the file");
        return run;
    }

    //=======================================
    /**
     * The SIGMA_HOME that sigma-rs runs with. sigma-rs 2.x reads $SIGMA_HOME/KBs/config.xml on
     * every command, even without -c; NL2KIF passes --db and -f and needs none of it, so it
     * uses a home of its own when there is one: $NL2KIF_SIGMA_HOME, else ~/.nl2kif/sigma/home
     * if it exists.
     *
     * @return the folder, or null to keep the inherited one
     */
    static String sigmaHome() {
        String home = System.getenv("NL2KIF_SIGMA_HOME");
        if (home != null && !home.isBlank()) return home;
        java.nio.file.Path path = java.nio.file.Path.of(System.getProperty("user.home"), ".nl2kif", "sigma", "home");
        return java.nio.file.Files.isDirectory(path) ? path.toString() : null;
    }

    //=======================================
    /**
     * The first line of a text that contains a word.
     *
     * @param text the text
     * @param containing the word
     * @return the line, or the whole text if none contains it
     */
    private static String firstLine(String text, String containing) {
        for (String line : text.split("\\R")) if (line.contains(containing)) return line.strip();
        return text.strip();
    }

    //=======================================
    /**
     * Read a stream to its end on a separate thread.
     *
     * @param in the stream
     * @param to where its bytes go
     * @return the thread, already started
     */
    private static Thread drain(InputStream in, ByteArrayOutputStream to) {
        Thread thread = new Thread(() -> { try { in.transferTo(to); } catch (IOException ignored) {} });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    //=======================================
    /**
     * Decode a process's output and remove its terminal styling codes.
     *
     * @param bytes the output
     * @return the text
     */
    private static String strip(ByteArrayOutputStream bytes) {
        return bytes.toString(StandardCharsets.UTF_8).replaceAll("\u001B\\[[0-9;]*[A-Za-z]", "");
    }

    //=======================================
    /**
     * The first lines of a text, on one line.
     *
     * @param text the text
     * @param count the number of lines
     * @return the lines, joined by " | "
     */
    private static String firstLines(String text, int count) {
        String[] lines = text.strip().split("\\R");
        return String.join(" | ", Arrays.copyOfRange(lines, 0, Math.min(count, lines.length)));
    }

    //=======================================
    /**
     * Write a count with a noun.
     *
     * @param count the count
     * @param noun the noun
     * @return "1 noun" or "N nouns"
     */
    private static String plural(int count, String noun) { return count + " " + noun + (count == 1 ? "" : "s"); }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    public static void showHelp() {

        System.out.println("SigmaRs class: check translations and answer questions with the sigma-rs program");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  V <sigmaExe> - print sigma-rs's version");
        System.out.println("  v <sigmaExe> <db> \"<formula>\" - validate a formula against the knowledge base");
        System.out.println("  c <sigmaExe> <db> \"<formula>\" - look for a contradiction between a formula and SUMO");
        System.out.println("  a <sigmaExe> <db> \"<conjecture>\" - ask the prover to prove a conjecture");
        System.out.println("  b <prover> - print sigma-rs's backend name for a prover (native, vampire, eprover, embedded)");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option, the program, the database and the formula; too few arguments
     *         or -h prints the help
     * @throws IOException if sigma-rs's working folder cannot be made
     */
    public static void main(String[] args) throws IOException {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        if (args[0].equals("-b")) { System.out.println(backendName(args[1])); return; }
        if (args[0].equals("-V")) {
            String version = new SigmaRs(args[1], List.of(), null, 30).version();
            System.out.println(version == null ? args[1] + " --version did not run" : version);
            return;
        }
        if (args.length < 4) { showHelp(); return; }
        SigmaRs sigma = new SigmaRs(args[1], List.of("--db", args[2]), null, 60);
        switch (args[0]) {
            case "-v" -> {
                Validation validation = sigma.validate(args[3]);
                System.out.println(validation.ran() ? validation.summary() : "not validated: " + validation.failure());
                validation.messages().forEach(message -> System.out.println("  " + message));
            }
            case "-c" -> {
                Consistency consistency = sigma.checkConsistency(args[3], "from the command line");
                System.out.println(consistency.verdict() + ": " + consistency.detail());
                for (List<Axiom> axioms : consistency.contradictions()) axioms.forEach(axiom -> System.out.println("  " + axiom));
            }
            case "-a" -> {
                AskResult result = sigma.ask(args[3], 60);
                System.out.println(result.answer() + " (" + result.detail() + ") " + result.bindings());
            }
            default -> showHelp();
        }
    }
}
