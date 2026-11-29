package englishtokif;

import java.io.IOException;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

/**
 * The "test performance status" report: translates every test problem,
 * compares each translation with the expected one, explains each failure,
 * times each translation, and writes the lot as a self-contained HTML page.
 *
 * <pre>java englishtokif.Main status GRAMMAR [TESTFILE...] [-o status.html] [--selftest]
 *        [--timeout S] [--process-types FILE|none] [--baseline OUT]</pre>
 *
 * Test files use the format described at the top of tests/nl2kif-tests.txt.
 * With --selftest the template round trips of `selftest` are included as one
 * more category. --baseline writes the test file back with every test's
 * current translation as its expected one, a starting point for new tests.
 */
public final class TestStatus {

    /**
     * One test problem. A question-answer test also has the statements the
     * question is answered from ("+" lines) and its acceptable answers ("?>" lines).
     */
    record Test(String file, int line, String category, String options, String sentence,
                List<String> expected, String note, boolean sharedWording, List<String> wrong,
                List<String> facts, List<String> answers, List<String> discourse) {
        Test(String file, int line, String category, String options, String sentence,
             List<String> expected, String note, boolean sharedWording) {
            this(file, line, category, options, sentence, expected, note, sharedWording, List.of(), List.of(), List.of(), List.of());
        }
        /** A question test: it has statements or answers, or is a question. */
        boolean question() {
            return !facts.isEmpty() || !answers.isEmpty()
                   || (sentence.strip().endsWith("?") && Questions.rewrite(sentence).kind() != Questions.Kind.NOT_A_QUESTION);
        }
    }

    enum Status {
        PASS("Pass", "pass"), RANKED("Ranked lower", "warn"), WRONG("Wrong translation", "fail"),
        NO_READING("No translation", "fail"), SHOULD_FAIL("Should have no translation", "fail"),
        WRONG_ANSWER("Wrong answer", "fail"),
        TIMEOUT("Timed out", "error"), ERROR("Error", "error"), UNCHECKED("Unchecked", "info");
        final String label, css;
        Status(String label, String css) { this.label = label; this.css = css; }
        boolean checked() { return this != UNCHECKED; }
    }

    /**
     * What happened to one test. For a question test, readings are the
     * question's conjectures, facts the statements' translations ({English, KIF}),
     * and answer the prover's answer (null if not asked).
     */
    record Outcome(Test test, Status status, double millis, List<Parser.Result> readings, String reason,
                   List<String> rejections, int rank, List<String[]> facts, String answer) {
        Outcome(Test test, Status status, double millis, List<Parser.Result> readings, String reason,
                List<String> rejections, int rank) {
            this(test, status, millis, readings, reason, rejections, rank, List.of(), null);
        }
    }

    // ------------------------------------------------------------------ test files

    static List<Test> readTests(Path file) throws IOException {
        List<Test> out = new ArrayList<>();
        String category = file.getFileName().toString(), options = "", note = null;
        String sentence = null;
        int sentenceLine = 0;
        List<String> expected = new ArrayList<>(), wrong = new ArrayList<>(), facts = new ArrayList<>(), answers = new ArrayList<>(),
                     discourse = new ArrayList<>();
        List<String> lines = Files.readAllLines(file);
        for (int i = 0; i <= lines.size(); i++) {
            String raw = i < lines.size() ? lines.get(i).strip() : "## end";
            boolean expectation = raw.startsWith("=>") || raw.startsWith("!>") || raw.startsWith("?>");
            if (sentence != null && !expectation) {          // the previous test is complete
                out.add(new Test(file.toString(), sentenceLine, category, options, sentence,
                                 List.copyOf(expected), note, false, List.copyOf(wrong), List.copyOf(facts), List.copyOf(answers),
                                 List.copyOf(discourse)));
                sentence = null;
                note = null;
                expected.clear();
                wrong.clear();
                facts.clear();
                answers.clear();
                discourse.clear();
            }
            if (raw.startsWith("& ")) {                       // an earlier sentence of the discourse
                discourse.add(raw.substring(2).strip());
                continue;
            }
            if (raw.startsWith("+ ") || raw.equals("+")) {   // a statement for the next question
                if (raw.length() > 2) facts.add(raw.substring(2).strip());
                continue;
            }
            if (raw.startsWith("?>")) {
                if (sentence == null) throw new IOException(file + ":" + (i + 1) + ": ?> with no question before it");
                answers.add(raw.substring(2).strip());
                continue;
            }
            if (raw.isEmpty()) continue;
            if (raw.startsWith("## category:")) {
                if (!facts.isEmpty()) throw new IOException(file + ":" + (i + 1) + ": \"+\" statements with no question after them");
                category = raw.substring(12).strip(); options = ""; continue;
            }
            if (raw.startsWith("## options:")) { options = raw.substring(11).strip(); continue; }
            if (raw.startsWith("# note:")) { note = raw.substring(7).strip(); continue; }
            if (raw.startsWith("#")) continue;
            if (expectation) {
                if (sentence == null) throw new IOException(file + ":" + (i + 1) + ": " + raw.substring(0, 2)
                                                            + " with no sentence before it");
                (raw.startsWith("!>") ? wrong : expected).add(raw.substring(2).strip());
                continue;
            }
            sentence = raw;
            sentenceLine = i + 1;
        }
        return out;
    }

    /** The template round trips of `selftest`, as tests. */
    static List<Test> selftestCases(Grammar g) {
        String[][] pool = {
            {"Crater", "crater"}, {"Leech", "leech"}, {"ConnectiveTissue", "connective tissue"},
            {"Decibel", "decibel"}, {"StraightLine", "straight line"}};
        List<String[]> cases = new ArrayList<>();          // {english, expected, relation}
        Map<String, Set<String>> sameEnglish = new HashMap<>();
        for (Template t : g.templates()) {
            if (t.isFunction()) continue;
            SortedSet<Integer> printed = Main.printedArgs(t);
            if (printed.isEmpty()) continue;
            List<String> phrases = new ArrayList<>(), syms = new ArrayList<>();
            for (int i = 0; i < printed.last(); i++) {
                phrases.add(pool[i % pool.length][1]);
                syms.add(printed.contains(i + 1) ? pool[i % pool.length][0] : "?ARG" + (i + 1));
            }
            String atom = "(" + t.relation + " " + String.join(" ", syms) + ")";
            for (boolean neg : new boolean[]{false, true}) {
                if (!Grammar.usable(t, neg)) continue;
                String english = Main.render(t, neg, phrases);
                cases.add(new String[]{english, neg ? "(not " + atom + ")" : atom, t.relation});
                sameEnglish.computeIfAbsent(english, k -> new HashSet<>()).add(t.relation);
            }
        }
        List<Test> out = new ArrayList<>();
        for (String[] c : cases)
            out.add(new Test("selftest", 0, "Template round trips (selftest)", "--tense ignore --strict --process-types none",
                             c[0], List.of(c[1]), "template of " + c[2], sameEnglish.get(c[0]).size() > 1));
        return out;
    }

    // ------------------------------------------------------------------ running

    private final Grammar grammar;
    private final Path grammarFile;
    private final String defaultSheet;
    private final int timeoutSecs;
    private final Map<String, Parser> parsers = new HashMap<>();
    private final Map<String, ProcessTypes> sheets = new HashMap<>();
    private ExecutorService exec = Executors.newSingleThreadExecutor(daemon());
    private static final int READINGS = 10;
    /** sigma-rs, for the answers of question tests (null: answers are not checked). */
    private SigmaRs sigma;
    private int proverTimeout = 30;

    TestStatus(Grammar grammar, Path grammarFile, String defaultSheet, int timeoutSecs) {
        this.grammar = grammar;
        this.grammarFile = grammarFile;
        this.defaultSheet = defaultSheet;
        this.timeoutSecs = timeoutSecs;
    }

    private static ThreadFactory daemon() {
        return r -> { Thread t = new Thread(r, "nl2kif-test"); t.setDaemon(true); return t; };
    }

    /** A parser for a test's options (cached). */
    private Parser parser(String options) throws IOException {
        Parser p = parsers.get(options);
        if (p != null) return p;
        String[] a = options.isBlank() ? new String[0] : options.trim().split("\\s+");
        Parser.TenseMode tense = Parser.TenseMode.IGNORE;
        java.time.LocalDateTime clock = LocalDateTime.of(2026, 11, 25, 16, 23);   // fixed, for repeatable results
        boolean strict = false, named = false;
        String sheet = defaultSheet;
        for (int i = 0; i < a.length; i++) {
            switch (a[i]) {
                case "--tense" -> tense = Parser.TenseMode.valueOf(a[++i].toUpperCase());
                case "--now" -> clock = LocalDateTime.parse(a[++i]);
                case "--strict" -> strict = true;
                case "--named-individuals" -> named = true;
                case "--process-types" -> sheet = a[++i];
                default -> throw new IOException("unknown test option " + a[i]);
            }
        }
        ProcessTypes pt = null;
        if (sheet != null && !sheet.equalsIgnoreCase("none")) {
            pt = sheets.get(sheet);
            if (pt == null) { pt = ProcessTypes.load(Path.of(sheet)); sheets.put(sheet, pt); }
        }
        p = new Parser(grammar).allowUnknownTerms(!strict).maxResults(READINGS).tenseMode(tense).clock(clock).processTypes(pt).namedIndividuals(named);
        parsers.put(options, p);
        return p;
    }

    Outcome run(Test t) {
        Parser p;
        try {
            p = parser(t.options());
        } catch (IOException | RuntimeException e) {
            return new Outcome(t, Status.ERROR, 0, List.of(), "bad options: " + e.getMessage(), List.of(), 0);
        }
        if (!t.discourse().isEmpty()) return runDiscourse(t, p);
        if (t.question()) return runQuestion(t, p);
        long start = System.nanoTime();
        List<Parser.Result> rs;
        List<String> rejections;
        Future<List<Parser.Result>> f = exec.submit(() -> p.parse(t.sentence()));
        try {
            rs = f.get(timeoutSecs, TimeUnit.SECONDS);
            rejections = p.rejections();
        } catch (TimeoutException e) {
            f.cancel(true);
            exec.shutdownNow();
            exec = Executors.newSingleThreadExecutor(daemon());
            parsers.remove(t.options());                    // its state may be half-way through a parse
            return new Outcome(t, Status.TIMEOUT, timeoutSecs * 1000.0, List.of(),
                               "no answer within " + timeoutSecs + " s", List.of(), 0);
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            return new Outcome(t, Status.ERROR, (System.nanoTime() - start) / 1e6, List.of(),
                               "the translator failed: " + c, List.of(), 0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Outcome(t, Status.ERROR, 0, List.of(), "interrupted", List.of(), 0);
        }
        double ms = (System.nanoTime() - start) / 1e6;
        return judge(t, rs, rejections, ms, p);
    }

    private Outcome judge(Test t, List<Parser.Result> rs, List<String> rejections, double ms, Parser p) {
        if (t.expected().isEmpty()) {
            if (!rs.isEmpty())
                for (String w : t.wrong())
                    if (KifCompare.equivalent(w, rs.get(0).kif))
                        return new Outcome(t, Status.WRONG, ms, rs, "This translation was marked wrong (a \"!>\" line),"
                                           + " and no correct translation is recorded.", rejections, 0);
            String why = rs.isEmpty() ? "no translation"
                       : t.wrong().isEmpty() ? "no expected translation given"
                       : "no expected translation given; the translation differs from the one(s) marked wrong";
            return new Outcome(t, Status.UNCHECKED, ms, rs, why, rejections, 0);
        }
        boolean expectNone = t.expected().size() == 1 && t.expected().get(0).equals("(none)");
        if (expectNone) {
            if (rs.isEmpty()) return new Outcome(t, Status.PASS, ms, rs, "", rejections, 0);
            StringBuilder why = new StringBuilder("A translation was produced where none should be.");
            if (!rejections.isEmpty())
                why.append(" The ProcessTypes sheet rejected ").append(rejections.size())
                   .append(rejections.size() == 1 ? " interpretation" : " interpretations")
                   .append(", but another reading was still accepted.");
            return new Outcome(t, Status.SHOULD_FAIL, ms, rs, why.toString(), rejections, 0);
        }
        if (rs.isEmpty()) {
            List<String> unknown = p.unknownWords();
            String why = unknown.isEmpty()
                ? "Every word is in the lexicon, but no template, copula, event clause or connective pattern covers the sentence."
                : "Not in the lexicon: " + String.join(", ", unknown) + ".";
            if (!rejections.isEmpty())
                why += " The ProcessTypes sheet also rejected " + rejections.size() + " interpretation(s).";
            return new Outcome(t, Status.NO_READING, ms, rs, why, rejections, 0);
        }
        int rank = 0;
        String matched = null;
        for (int i = 0; i < rs.size() && rank == 0; i++)
            for (String e : t.expected())
                if (KifCompare.equivalent(e, rs.get(i).kif)) { rank = i + 1; matched = e; break; }
        Parser.Result top = rs.get(0);
        if (rank == 1 || (rank > 1 && rs.get(rank - 1).score == top.score)) {
            String why = rank > 1 || (rs.size() > 1 && rs.get(1).score == top.score)
                ? "Tied with another reading of equal score" + (t.sharedWording() ? " (another relation prints the same English)." : ".")
                : "";
            return new Outcome(t, Status.PASS, ms, rs, why, rejections, rank);
        }
        if (rank > 1) {
            String why = String.format("The expected translation is reading %d (score %.1f); the translator preferred one"
                                       + " scoring %.1f. %s", rank, rs.get(rank - 1).score, top.score,
                                       describe(matched, top.kif));
            if (t.sharedWording()) why += " Another relation prints the same English.";
            return new Outcome(t, Status.RANKED, ms, rs, why, rejections, rank);
        }
        String best = t.expected().get(0);
        StringBuilder why = new StringBuilder("The expected translation is not among the " + rs.size()
                                              + (rs.size() == 1 ? " reading" : " readings") + " found. ");
        why.append(describe(best, top.kif));
        List<String> invented = Simplifier.invented(top);
        if (!invented.isEmpty()) why.append(" The top reading invents new terms: ").append(String.join(", ", invented)).append('.');
        if (!rejections.isEmpty())
            why.append(" The ProcessTypes sheet rejected ").append(rejections.size())
               .append(rejections.size() == 1 ? " interpretation." : " interpretations.");
        return new Outcome(t, Status.WRONG, ms, rs, why.toString(), rejections, 0);
    }

    // ------------------------------------------------------------------ question-answer tests

    /** Run work on the test thread with the time limit; null on a timeout (the parser is then discarded). */
    private <T> T timed(Test t, Callable<T> work) throws ExecutionException, InterruptedException {
        Future<T> f = exec.submit(work);
        try {
            return f.get(timeoutSecs, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            exec.shutdownNow();
            exec = Executors.newSingleThreadExecutor(daemon());
            parsers.remove(t.options());
            return null;
        }
    }

    /**
     * A question test: translate its statements, read the question as chat
     * and translate modes do, check the conjecture against any "=>" lines,
     * and, with sigma-rs, ask the prover and compare its answer with the "?>" lines.
     */
    private Outcome runQuestion(Test t, Parser p) {
        long start = System.nanoTime();
        List<String[]> facts = new ArrayList<>();
        List<Parser.Result> conj = new ArrayList<>();
        Questions.Rewrite rw = Questions.rewrite(t.sentence());
        List<Questions.Reading> readings;
        try {
            for (String f : t.facts()) {
                List<Parser.Result> rs = timed(t, () -> p.parse(f));
                if (rs == null) return new Outcome(t, Status.TIMEOUT, ms(start), List.of(),
                                                   "translating the statement \"" + f + "\" took longer than " + timeoutSecs + " s",
                                                   List.of(), 0, facts, null);
                if (rs.isEmpty())
                    return new Outcome(t, Status.NO_READING, ms(start), List.of(), "The statement \"" + f
                                       + "\" has no translation, so the question cannot be answered from it.", List.of(), 0, facts, null);
                facts.add(new String[]{f, rs.get(0).kif});
            }
            if (rw.kind() == Questions.Kind.UNSUPPORTED || rw.kind() == Questions.Kind.NOT_A_QUESTION)
                return new Outcome(t, Status.NO_READING, ms(start), List.of(), rw.kind() == Questions.Kind.UNSUPPORTED
                                   ? rw.message() : "This is not read as a question.", List.of(), 0, facts, null);
            Questions.Rewrite frw = rw;
            readings = timed(t, () -> Questions.readings(p, frw, 3));
            if (readings == null) return new Outcome(t, Status.TIMEOUT, ms(start), List.of(),
                                                     "reading the question took longer than " + timeoutSecs + " s", List.of(), 0, facts, null);
        } catch (ExecutionException e) {
            return new Outcome(t, Status.ERROR, ms(start), List.of(), "the translator failed: " + e.getCause(), List.of(), 0, facts, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Outcome(t, Status.ERROR, 0, List.of(), "interrupted", List.of(), 0, facts, null);
        }
        for (Questions.Reading r : readings)
            conj.add(new Parser.Result(Questions.conjecture(p, rw, r.result().kif), r.result().score, r.result().unknownTerms));
        if (conj.isEmpty()) {
            List<String> unknown = p.unknownWords();
            return new Outcome(t, Status.NO_READING, ms(start), conj, "No statement form of the question has a reading"
                               + (unknown.isEmpty() ? "." : "; not in the lexicon: " + String.join(", ", unknown) + "."),
                               List.of(), 0, facts, null);
        }
        // the question's translation
        Status status = Status.PASS;
        int rank = 0;
        StringBuilder why = new StringBuilder();
        if (!t.expected().isEmpty()) {
            String matched = null;
            for (int i = 0; i < conj.size() && rank == 0; i++)
                for (String e : t.expected())
                    if (KifCompare.equivalent(e, conj.get(i).kif)) { rank = i + 1; matched = e; break; }
            if (rank == 0) {
                status = Status.WRONG;
                why.append("The expected conjecture is not among the ").append(conj.size()).append(" readings of the question. ")
                   .append(describe(t.expected().get(0), conj.get(0).kif)).append(' ');
            } else if (rank > 1) {
                status = Status.RANKED;
                why.append("The expected conjecture is reading ").append(rank).append(" of the question (the prover tries them in order). ");
            }
        }
        // the answer
        if (t.answers().isEmpty()) {
            if (t.expected().isEmpty()) return new Outcome(t, Status.UNCHECKED, ms(start), conj,
                                                           "no expected conjecture or answer given", List.of(), 0, facts, null);
            return new Outcome(t, status, ms(start), conj, why.toString().strip(), List.of(), rank, facts, null);
        }
        if (sigma == null) {
            why.append("The answer was not checked: give status --sigma PATH (and --sigma-db DIR) to ask sigma-rs's prover,"
                       + " or --sigma tools/mock_sigma.py for the toy prover.");
            return new Outcome(t, status == Status.PASS ? Status.UNCHECKED : status, ms(start), conj, why.toString().strip(),
                               List.of(), rank, facts, null);
        }
        Answerer.Answer a;
        Path kb = null;
        try {
            if (!facts.isEmpty()) {
                kb = Files.createTempFile("nl2kif-test-", ".kif");
                Answerer.writeFacts(kb, facts);
            }
            a = Answerer.answer(sigma, rw, Answerer.asks(p, rw, readings), facts, kb, proverTimeout, null);
        } catch (IOException e) {
            return new Outcome(t, Status.ERROR, ms(start), conj, "could not write the statements: " + e.getMessage(), List.of(), rank, facts, null);
        } finally {
            if (kb != null) try { Files.deleteIfExists(kb); } catch (IOException ignored) {}
        }
        boolean right = false;
        for (String e : t.answers()) right |= Answerer.sameAnswer(e, a.text());
        if (a.kind() == Answerer.Kind.ERROR)
            return new Outcome(t, Status.ERROR, ms(start), conj, why + a.detail(), List.of(), rank, facts, a.text());
        if (a.kind() == Answerer.Kind.TIMEOUT && !right)
            return new Outcome(t, Status.TIMEOUT, ms(start), conj, why + "No answer: " + a.detail() + ".", List.of(), rank, facts, a.text());
        if (!right) {
            why.append("Expected the answer ").append(String.join(" or ", t.answers().stream().map(x -> "\"" + x + "\"").toList()))
               .append("; the prover's answer is \"").append(a.text()).append("\"")
               .append(a.proved() ? " (proved from \"" + a.reading() + "\")." : " (" + a.detail() + ").");
            return new Outcome(t, status == Status.WRONG ? Status.WRONG : Status.WRONG_ANSWER, ms(start), conj,
                               why.toString().strip(), List.of(), rank, facts, a.text());
        }
        if (a.proved() && status != Status.WRONG) why.append("Answered from \"").append(a.reading()).append("\".");
        return new Outcome(t, status, ms(start), conj, why.toString().strip(), List.of(), rank, facts, a.text());
    }

    private static double ms(long start) { return (System.nanoTime() - start) / 1e6; }

    /**
     * A discourse test, as chat mode does it: each "&" sentence is translated
     * (its best reading) and its DRS added; then the test's sentence has its
     * pronouns resolved against them and is translated.
     */
    private Outcome runDiscourse(Test t, Parser p) {
        long start = System.nanoTime();
        Discourse d = new Discourse(grammar);
        List<String[]> facts = new ArrayList<>();
        try {
            int n = 0;
            for (String s : t.discourse()) {
                n++;
                List<Parser.Result> rs = timed(t, () -> p.parse(s));
                if (rs == null || rs.isEmpty())
                    return new Outcome(t, Status.NO_READING, ms(start), List.of(), "The earlier sentence \"" + s + "\" has no translation.",
                                       List.of(), 0, facts, null);
                facts.add(new String[]{s, rs.get(0).kif});
                d.add(n, s, rs.get(0).kif, rs.get(0).heads, Discourse.tenseOf(s, p), p);
            }
            Discourse.Rewrite rw = timed(t, () -> d.resolve(t.sentence(), p, Discourse.tenseOf(t.sentence(), p)));
            String text = rw == null ? t.sentence() : rw.sentence();
            List<Parser.Result> rs = timed(t, () -> p.parse(text));
            if (rs == null) return new Outcome(t, Status.TIMEOUT, ms(start), List.of(), "timed out", List.of(), 0, facts, null);
            if (rw != null) {
                rs = Discourse.keeping(rs, rw.resolutions());
                List<Parser.Result> withPossessives = new ArrayList<>();
                for (Parser.Result r : rs) {
                    String k = d.applyPossessives(r.kif, rw.resolutions());
                    if (k != null) withPossessives.add(new Parser.Result(k, r.score, r.unknownTerms));
                }
                rs = withPossessives;
            }
            Outcome o = judge(t, rs, p.rejections(), ms(start), p);
            String how = rw == null ? "No pronoun was resolved." : "Read as \"" + text + "\"" + resolutions(rw) + ".";
            return new Outcome(t, o.status(), o.millis(), o.readings(), (how + " " + o.reason()).strip(), o.rejections(), o.rank(), facts, null);
        } catch (ExecutionException e) {
            return new Outcome(t, Status.ERROR, ms(start), List.of(), "the translator failed: " + e.getCause(), List.of(), 0, facts, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Outcome(t, Status.ERROR, 0, List.of(), "interrupted", List.of(), 0, facts, null);
        }
    }

    private static String resolutions(Discourse.Rewrite rw) {
        List<String> out = new ArrayList<>();
        for (Discourse.Resolution r : rw.resolutions()) out.add(r.pronoun() + " = " + r.referent().phrase());
        return out.isEmpty() ? "" : " (" + String.join(", ", out) + ")";
    }

    /** How the translator's reading differs from the expected one. */
    private static String describe(String expected, String got) {
        List<List<String>> d;
        try {
            d = KifCompare.difference(expected, got);
        } catch (RuntimeException e) {
            return "(The expected translation does not parse as KIF: " + e.getMessage() + ")";
        }
        List<String> missing = d.get(0), extra = d.get(1);
        if (missing.isEmpty() && extra.isEmpty())
            return "It has the same statements, arranged differently (quantifier scope, grouping or variable sharing).";
        StringBuilder sb = new StringBuilder();
        if (!missing.isEmpty()) sb.append("Missing: ").append(String.join(" ", missing)).append(". ");
        if (!extra.isEmpty()) sb.append("Instead: ").append(String.join(" ", extra)).append('.');
        return sb.toString().strip();
    }

    // ------------------------------------------------------------------ command

    static void main(String[] args) throws IOException {
        if (args.length < 2) {
            System.err.println("usage: status GRAMMAR [TESTFILE...] [-o status.html] [--selftest] [--timeout S]"
                               + " [--process-types FILE|none] [--baseline OUT] [--sigma PATH [--sigma-db DIR] [--prover NAME]"
                               + " [--prover-timeout S]]");
            System.exit(2);
        }
        Path grammarFile = Path.of(args[1]);
        List<Path> files = new ArrayList<>();
        Path out = Path.of("status.html"), baseline = null;
        boolean selftest = false;
        int timeout = 60, proverTimeout = 30;
        String sheetArg = null, sigmaExe = null, prover = null, vampirePath = null, vampireOptions = null;
        boolean noVampireQa = false;
        List<String> sigmaArgs = new ArrayList<>();
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "-o" -> out = Path.of(args[++i]);
                case "--selftest" -> selftest = true;
                case "--timeout" -> timeout = Integer.parseInt(args[++i]);
                case "--process-types" -> sheetArg = args[++i];
                case "--baseline" -> baseline = Path.of(args[++i]);
                case "--sigma" -> sigmaExe = args[++i];
                case "--sigma-db" -> { sigmaArgs.add("--db"); sigmaArgs.add(args[++i]); }
                case "--sigma-arg" -> sigmaArgs.add(args[++i]);
                case "--prover" -> prover = args[++i];
                case "--prover-timeout" -> proverTimeout = Integer.parseInt(args[++i]);
                case "--vampire" -> vampirePath = args[++i];
                case "--vampire-options" -> vampireOptions = args[++i];
                case "--no-vampire-qa" -> noVampireQa = true;
                default -> files.add(Path.of(args[i]));
            }
        }
        if (files.isEmpty()) {
            Path dflt = Path.of("tests", "nl2kif-tests.txt");
            Path parent = grammarFile.toAbsolutePath().getParent();
            if (!Files.exists(dflt) && parent != null) dflt = parent.resolve("tests/nl2kif-tests.txt");
            if (Files.exists(dflt)) files.add(dflt);
        }
        long t0 = System.nanoTime();
        Grammar g = Main.loadGrammar(grammarFile);
        double loadMs = (System.nanoTime() - t0) / 1e6;
        ProcessTypes defaultPt = Main.loadProcessTypes(sheetArg, grammarFile);
        String sheet = defaultPt == null ? "none" : defaultPt.file.toString();

        List<Test> tests = new ArrayList<>();
        for (Path f : files) tests.addAll(readTests(f));
        if (selftest) tests.addAll(selftestCases(g));
        if (tests.isEmpty()) { System.err.println("no tests: give a test file, or --selftest"); System.exit(2); }

        TestStatus ts = new TestStatus(g, grammarFile, sheet, timeout);
        ts.proverTimeout = proverTimeout;
        if (sigmaExe != null) {
            String backend = null;
            try { if (prover != null) backend = SigmaRs.backendName(prover); }
            catch (IllegalArgumentException e) { System.err.println("error: " + e.getMessage()); System.exit(2); }
            SigmaSync.ensureOrExit(sigmaExe, sigmaArgs, g);      // the same .kif files as the grammar
            sigmaArgs.addAll(SigmaRs.projectFiles(g, grammarFile));
            ts.sigma = new SigmaRs(sigmaExe, sigmaArgs, backend, proverTimeout);
            String v = ts.sigma.version();
            if (v == null) { System.err.println("error: '" + sigmaExe + " --version' did not run; question answers need sigma-rs"); System.exit(1); }
            System.err.println("answering question tests with " + v + " (" + ts.sigma.describe() + ")");
            try { VampireQa.configure(ts.sigma, vampirePath, vampireOptions, noVampireQa, backend, ts.parser("")); }
            catch (IOException e) { System.err.println("note: " + e.getMessage()); }
        } else if (tests.stream().anyMatch(t -> !t.answers().isEmpty()))
            System.err.println("note: answers of question tests are not checked without --sigma PATH (they are reported unchecked)");
        ts.sheets.put(sheet, defaultPt);
        // warm up the JIT and the grammar's caches, so the first test's time is not mostly start-up
        try { ts.parser("").parse("A man walks to a store."); } catch (RuntimeException ignored) {}

        List<Outcome> outcomes = new ArrayList<>();
        long runStart = System.nanoTime();
        int n = 0;
        try (Progress.Task task = Progress.start("running " + tests.size() + " tests")) {
            for (Test t : tests) {
                task.update((n + 1) + "/" + tests.size() + ": " + Main.abbreviate(t.sentence(), 40));
                Outcome o = ts.run(t);
                outcomes.add(o);
                Progress.log(o.status() == Status.PASS ? 2 : 1, String.format("%-26s %7s  %s%s", o.status().label,
                    StatusPage.ms(o.millis()), t.sentence(), o.reason().isBlank() || o.status() == Status.PASS ? "" : "  -- " + o.reason()));
                if (Progress.verbosity() >= 3) Main.reportReadings(o.readings(), o.rejections());
                if (++n % 100 == 0 || n == tests.size()) Progress.log(0, String.format("  %d/%d tests", n, tests.size()));
            }
        }
        double runMs = (System.nanoTime() - runStart) / 1e6;
        ts.exec.shutdownNow();

        Map<Status, Integer> counts = new EnumMap<>(Status.class);
        for (Outcome o : outcomes) counts.merge(o.status(), 1, Integer::sum);
        Files.writeString(out, StatusPage.html(outcomes, grammarFile, sheet, files, loadMs, runMs));
        System.out.println("status page written to " + out);
        counts.forEach((s, c) -> System.out.printf("  %-28s %d%n", s.label, c));
        if (baseline != null) {
            writeBaseline(baseline, outcomes);
            System.out.println("baseline written to " + baseline);
        }
    }

    /** The tests with their current translations as expected ones. */
    private static void writeBaseline(Path file, List<Outcome> outcomes) throws IOException {
        StringBuilder sb = new StringBuilder("# NL2KIF tests: baseline of current translations, "
                                             + LocalDateTime.now().withNano(0) + "\n");
        String cat = null, opts = null;
        for (Outcome o : outcomes) {
            Test t = o.test();
            if (!t.category().equals(cat) || !t.options().equals(opts)) {
                sb.append("\n## category: ").append(t.category()).append('\n');
                if (!t.options().isBlank()) sb.append("## options: ").append(t.options()).append('\n');
                cat = t.category();
                opts = t.options();
            }
            if (t.note() != null) sb.append("# note: ").append(t.note()).append('\n');
            for (String f : t.facts()) sb.append("+ ").append(f).append('\n');
            sb.append(t.sentence()).append('\n');
            sb.append("=> ").append(o.readings().isEmpty() ? "(none)" : o.readings().get(0).kif).append('\n');
            if (o.answer() != null) sb.append("?> ").append(o.answer()).append('\n');
            else for (String a : t.answers()) sb.append("?> ").append(a).append('\n');
        }
        Files.writeString(file, sb.toString());
    }
}
