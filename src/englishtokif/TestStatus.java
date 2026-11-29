package englishtokif;

import java.io.IOException;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

/**
 * The "test performance status" report: translates every test problem, compares each
 * translation with the expected one, explains each failure, times each translation, and
 * writes the lot as a self-contained HTML page.
 * <pre>java englishtokif.Main status GRAMMAR [TESTFILE...] [-o status.html] [--selftest]
 *        [--timeout S] [--process-types FILE|none] [--baseline OUT]</pre>
 * Test files use the format described at the top of tests/nl2kif-tests.txt. With
 * --selftest the template round trips of the selftest command are included as one more
 * category. --baseline writes the test file back with every test's current translation as
 * its expected one, a starting point for new tests. Question tests are answered with the
 * sigma-rs prover (--sigma) through {@link Answerer}; discourse tests resolve pronouns
 * with {@link Discourse}.
 *
 * Major methods: {@link #readTests}, {@link #selftestCases}, {@link #run} (one test) and
 * {@link #statusCommand} (the status command, called from {@link Main}); the page is
 * written by {@link StatusPage}. A runner keeps one {@link Parser} per set of test options,
 * and runs each test on a separate thread with a time limit.
 */
public final class TestStatus {

    /**
     * One test problem: where it is defined, its category, its options, the sentence, the
     * expected translations, a note, whether another relation prints the same English, the
     * translations known to be wrong, and for a question test the statements it is answered
     * from ("+" lines) and its acceptable answers ("?>" lines), and for a discourse test the
     * earlier sentences ("&amp;" lines).
     */
    record Test(String file, int line, String category, String options, String sentence,
                List<String> expected, String note, boolean sharedWording, List<String> wrong,
                List<String> facts, List<String> answers, List<String> discourse) {
        //=======================================
        /**
         * Make a test with no wrong translations, statements, answers or earlier sentences.
         *
         * @param file the file the test is from
         * @param line its line number (0 if none)
         * @param category its category
         * @param options its test options
         * @param sentence the sentence
         * @param expected the expected translations
         * @param note a note, or null
         * @param sharedWording whether another relation prints the same English
         */
        Test(String file, int line, String category, String options, String sentence,
             List<String> expected, String note, boolean sharedWording) {
            this(file, line, category, options, sentence, expected, note, sharedWording, List.of(), List.of(), List.of(), List.of());
        }

        //=======================================
        /**
         * Decide whether the test is a question test: it has statements or answers, or is a
         * question.
         *
         * @return true for a question test
         */
        boolean question() {
            return !facts.isEmpty() || !answers.isEmpty()
                   || (sentence.strip().endsWith("?") && Questions.rewrite(sentence).kind() != Questions.Kind.NOT_A_QUESTION);
        }
    }

    /**
     * The status of a test, with its label and the style of its colour on the page.
     */
    enum Status {
        PASS("Pass", "pass"), RANKED("Ranked lower", "warn"), WRONG("Wrong translation", "fail"),
        NO_READING("No translation", "fail"), SHOULD_FAIL("Should have no translation", "fail"),
        WRONG_ANSWER("Wrong answer", "fail"),
        TIMEOUT("Timed out", "error"), ERROR("Error", "error"), UNCHECKED("Unchecked", "info");
        final String label, css;

        //=======================================
        /**
         * Make a status.
         *
         * @param label the label shown
         * @param css the style name on the page
         */
        Status(String label, String css) { this.label = label; this.css = css; }

        //=======================================
        /**
         * Decide whether a test with this status was checked.
         *
         * @return false only for UNCHECKED
         */
        boolean checked() { return this != UNCHECKED; }
    }

    /**
     * What happened to one test: its status, its time, the readings found (for a question
     * test, the question's conjectures), the reason, the ProcessTypes rejections, the rank of
     * the expected reading (0 if not found), the statements' translations as {English,
     * SUO-KIF} pairs, and the prover's answer (null if not asked).
     */
    record Outcome(Test test, Status status, double millis, List<Parser.Result> readings, String reason,
                   List<String> rejections, int rank, List<String[]> facts, String answer) {
        //=======================================
        /**
         * Make an outcome with no statements and no answer.
         *
         * @param test the test
         * @param status its status
         * @param millis its time, in milliseconds
         * @param readings the readings found
         * @param reason why it has this status
         * @param rejections the ProcessTypes rejections
         * @param rank the rank of the expected reading (0 if not found)
         */
        Outcome(Test test, Status status, double millis, List<Parser.Result> readings, String reason,
                List<String> rejections, int rank) {
            this(test, status, millis, readings, reason, rejections, rank, List.of(), null);
        }
    }

    // ------------------------------------------------------------------ test files

    //=======================================
    /**
     * Read a test file.
     *
     * @param file the file
     * @return its tests, in order
     * @throws IOException if the file cannot be read, or an answer, expectation or statement
     *         line is out of place
     */
    static List<Test> readTests(Path file) throws IOException {
        TestFileReader reader = new TestFileReader(file);
        List<String> lines = Files.readAllLines(file);
        for (int index = 0; index <= lines.size(); index++)
            reader.line(index < lines.size() ? lines.get(index).strip() : "## end", index + 1);
        return reader.out;
    }

    /**
     * The state of reading one test file: the current category, options and note, the test
     * being collected, and the tests read.
     */
    private static final class TestFileReader {
        final Path file;
        final List<Test> out = new ArrayList<>();
        String category, options = "", note = null, sentence = null;
        int sentenceLine = 0;
        final List<String> expected = new ArrayList<>(), wrong = new ArrayList<>(), facts = new ArrayList<>(),
                           answers = new ArrayList<>(), discourse = new ArrayList<>();

        //=======================================
        /**
         * Start reading a file; the first category is the file's name.
         *
         * @param file the file
         */
        TestFileReader(Path file) {
            this.file = file;
            this.category = file.getFileName().toString();
        }

        //=======================================
        /**
         * Read one line of the test file: a category, options, a note, a comment, an earlier
         * sentence, a statement, a sentence, or an expected, wrong or answer line. Side effect:
         * updates the state, and finishes the previous test when a new one starts.
         *
         * @param raw the line, without surrounding whitespace ("## end" after the last line)
         * @param lineNumber its line number
         * @throws IOException if an answer, expectation or statement line is out of place
         */
        void line(String raw, int lineNumber) throws IOException {
            boolean expectation = raw.startsWith("=>") || raw.startsWith("!>") || raw.startsWith("?>");
            if (sentence != null && !expectation) finishTest();          // the previous test is complete
            if (raw.startsWith("& ")) {                       // an earlier sentence of the discourse
                discourse.add(raw.substring(2).strip());
                return;
            }
            if (raw.startsWith("+ ") || raw.equals("+")) {   // a statement for the next question
                if (raw.length() > 2) facts.add(raw.substring(2).strip());
                return;
            }
            if (raw.startsWith("?>")) {
                if (sentence == null) throw new IOException(file + ":" + lineNumber + ": ?> with no question before it");
                answers.add(raw.substring(2).strip());
                return;
            }
            if (raw.isEmpty()) return;
            if (raw.startsWith("## category:")) {
                if (!facts.isEmpty()) throw new IOException(file + ":" + lineNumber + ": \"+\" statements with no question after them");
                category = raw.substring(12).strip();
                options = "";
                return;
            }
            if (raw.startsWith("## options:")) { options = raw.substring(11).strip(); return; }
            if (raw.startsWith("# note:")) { note = raw.substring(7).strip(); return; }
            if (raw.startsWith("#")) return;
            if (expectation) {
                if (sentence == null) throw new IOException(file + ":" + lineNumber + ": " + raw.substring(0, 2)
                                                            + " with no sentence before it");
                (raw.startsWith("!>") ? wrong : expected).add(raw.substring(2).strip());
                return;
            }
            sentence = raw;
            sentenceLine = lineNumber;
        }

        //=======================================
        /**
         * Add the test collected to the tests read and clear the state for the next one.
         */
        void finishTest() {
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
    }

    //=======================================
    /**
     * Make the template round trips of the selftest command as tests: each relation's English
     * template, positive and negated, written with sample terms, with the statement it should
     * be read as expected.
     *
     * @param grammar the grammar, whose templates are used
     * @return the tests
     */
    static List<Test> selftestCases(Grammar grammar) {
        String[][] pool = {
            {"Crater", "crater"}, {"Leech", "leech"}, {"ConnectiveTissue", "connective tissue"},
            {"Decibel", "decibel"}, {"StraightLine", "straight line"}};
        List<String[]> cases = new ArrayList<>();          // {english, expected, relation}
        Map<String, Set<String>> sameEnglish = new HashMap<>();
        for (Template template : grammar.templates()) {
            if (template.isFunction()) continue;
            SortedSet<Integer> printed = Main.printedArgs(template);
            if (printed.isEmpty()) continue;
            List<String> phrases = new ArrayList<>(), syms = new ArrayList<>();
            for (int index = 0; index < printed.last(); index++) {
                phrases.add(pool[index % pool.length][1]);
                syms.add(printed.contains(index + 1) ? pool[index % pool.length][0] : "?ARG" + (index + 1));
            }
            String atom = "(" + template.relation + " " + String.join(" ", syms) + ")";
            for (boolean negated : new boolean[]{false, true}) {
                if (!Grammar.usable(template, negated)) continue;
                String english = Main.render(template, negated, phrases);
                cases.add(new String[]{english, negated ? "(not " + atom + ")" : atom, template.relation});
                sameEnglish.computeIfAbsent(english, key -> new HashSet<>()).add(template.relation);
            }
        }
        List<Test> out = new ArrayList<>();
        for (String[] fields : cases)
            out.add(new Test("selftest", 0, "Template round trips (selftest)", "--tense ignore --strict --process-types none",
                             fields[0], List.of(fields[1]), "template of " + fields[2], sameEnglish.get(fields[0]).size() > 1));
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

    //=======================================
    /**
     * Make a runner.
     *
     * @param grammar the grammar
     * @param grammarFile the grammar's file
     * @param defaultSheet the ProcessTypes sheet used unless a test names another (null or
     *        "none": no sheet)
     * @param timeoutSecs the time limit of each translation, in seconds
     */
    TestStatus(Grammar grammar, Path grammarFile, String defaultSheet, int timeoutSecs) {
        this.grammar = grammar;
        this.grammarFile = grammarFile;
        this.defaultSheet = defaultSheet;
        this.timeoutSecs = timeoutSecs;
    }

    //=======================================
    /**
     * The factory of the test threads, which do not keep the program running.
     *
     * @return the factory
     */
    private static ThreadFactory daemon() {
        return result -> { Thread thread = new Thread(result, "nl2kif-test"); thread.setDaemon(true); return thread; };
    }

    //=======================================
    /**
     * Get the parser for a test's options (made once per set of options). Side effect: may
     * read a ProcessTypes sheet and cache it.
     *
     * @param options the test options: --tense, --now, --strict, --named-individuals,
     *        --process-types
     * @return the parser
     * @throws IOException for an unknown option or a sheet that cannot be read
     */
    private Parser parser(String options) throws IOException {
        Parser testParser = parsers.get(options);
        if (testParser != null) return testParser;
        String[] args = options.isBlank() ? new String[0] : options.trim().split("\\s+");
        Parser.TenseMode tense = Parser.TenseMode.IGNORE;
        java.time.LocalDateTime clock = LocalDateTime.of(2026, 11, 25, 16, 23);   // fixed, for repeatable results
        boolean strict = false, named = false;
        String sheet = defaultSheet;
        for (int index = 0; index < args.length; index++) {
            switch (args[index]) {
                case "--tense" -> tense = Parser.TenseMode.valueOf(args[++index].toUpperCase());
                case "--now" -> clock = LocalDateTime.parse(args[++index]);
                case "--strict" -> strict = true;
                case "--named-individuals" -> named = true;
                case "--process-types" -> sheet = args[++index];
                default -> throw new IOException("unknown test option " + args[index]);
            }
        }
        ProcessTypes types = null;
        if (sheet != null && !sheet.equalsIgnoreCase("none")) {
            types = sheets.get(sheet);
            if (types == null) { types = ProcessTypes.load(Path.of(sheet)); sheets.put(sheet, types); }
        }
        testParser = new Parser(grammar).allowUnknownTerms(!strict).maxResults(READINGS).tenseMode(tense).clock(clock).processTypes(types).namedIndividuals(named);
        parsers.put(options, testParser);
        return testParser;
    }

    //=======================================
    /**
     * Run one test: translate the sentence on the test thread with the time limit and judge
     * the readings (or run it as a discourse or question test). Side effect: a test that runs
     * too long has its thread and its parser replaced.
     *
     * @param test the test
     * @return the outcome
     */
    Outcome run(Test test) {
        Parser testParser;
        try {
            testParser = parser(test.options());
        } catch (IOException | RuntimeException error) {
            return new Outcome(test, Status.ERROR, 0, List.of(), "bad options: " + error.getMessage(), List.of(), 0);
        }
        if (!test.discourse().isEmpty()) return runDiscourse(test, testParser);
        if (test.question()) return runQuestion(test, testParser);
        long start = System.nanoTime();
        List<Parser.Result> results;
        List<String> rejections;
        Future<List<Parser.Result>> future = exec.submit(() -> testParser.parse(test.sentence()));
        try {
            results = future.get(timeoutSecs, TimeUnit.SECONDS);
            rejections = testParser.rejections();
        } catch (TimeoutException error) {
            future.cancel(true);
            exec.shutdownNow();
            exec = Executors.newSingleThreadExecutor(daemon());
            parsers.remove(test.options());                    // its state may be half-way through a parse
            return new Outcome(test, Status.TIMEOUT, timeoutSecs * 1000.0, List.of(),
                               "no answer within " + timeoutSecs + " s", List.of(), 0);
        } catch (ExecutionException error) {
            Throwable failure = error.getCause();
            return new Outcome(test, Status.ERROR, (System.nanoTime() - start) / 1e6, List.of(),
                               "the translator failed: " + failure, List.of(), 0);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new Outcome(test, Status.ERROR, 0, List.of(), "interrupted", List.of(), 0);
        }
        double millis = (System.nanoTime() - start) / 1e6;
        return judge(test, results, rejections, millis, testParser);
    }

    //=======================================
    /**
     * Judge the readings of a sentence against the test's expectations.
     *
     * @param test the test
     * @param results the readings, best first
     * @param rejections the ProcessTypes rejections
     * @param millis the time taken
     * @param parser the parser, for the words it did not know
     * @return the outcome
     */
    private Outcome judge(Test test, List<Parser.Result> results, List<String> rejections, double millis, Parser parser) {
        if (test.expected().isEmpty()) return judgeUnexpected(test, results, rejections, millis);
        boolean expectNone = test.expected().size() == 1 && test.expected().get(0).equals("(none)");
        if (expectNone) {
            if (results.isEmpty()) return new Outcome(test, Status.PASS, millis, results, "", rejections, 0);
            StringBuilder why = new StringBuilder("A translation was produced where none should be.");
            if (!rejections.isEmpty())
                why.append(" The ProcessTypes sheet rejected ").append(rejections.size())
                   .append(rejections.size() == 1 ? " interpretation" : " interpretations")
                   .append(", but another reading was still accepted.");
            return new Outcome(test, Status.SHOULD_FAIL, millis, results, why.toString(), rejections, 0);
        }
        if (results.isEmpty()) {
            List<String> unknown = parser.unknownWords();
            String why = unknown.isEmpty()
                ? "Every word is in the lexicon, but no template, copula, event clause or connective pattern covers the sentence."
                : "Not in the lexicon: " + String.join(", ", unknown) + ".";
            if (!rejections.isEmpty())
                why += " The ProcessTypes sheet also rejected " + rejections.size() + " interpretation(s).";
            return new Outcome(test, Status.NO_READING, millis, results, why, rejections, 0);
        }
        return judgeReadings(test, results, rejections, millis);
    }

    //=======================================
    /**
     * Judge a test with no expected translation: wrong if the best reading is one marked
     * wrong, else unchecked.
     *
     * @param test the test
     * @param results the readings, best first
     * @param rejections the ProcessTypes rejections
     * @param millis the time taken
     * @return the outcome
     */
    private static Outcome judgeUnexpected(Test test, List<Parser.Result> results, List<String> rejections, double millis) {
        if (!results.isEmpty())
            for (String wrong : test.wrong())
                if (KifCompare.equivalent(wrong, results.get(0).kif))
                    return new Outcome(test, Status.WRONG, millis, results, "This translation was marked wrong (a \"!>\" line),"
                                       + " and no correct translation is recorded.", rejections, 0);
        String why = results.isEmpty() ? "no translation"
                   : test.wrong().isEmpty() ? "no expected translation given"
                   : "no expected translation given; the translation differs from the one(s) marked wrong";
        return new Outcome(test, Status.UNCHECKED, millis, results, why, rejections, 0);
    }

    //=======================================
    /**
     * Judge the readings of a test with expected translations: a pass if an expected one is
     * the best (or tied with it), ranked lower if it is found further down, else wrong, with
     * how the best reading differs.
     *
     * @param test the test
     * @param results the readings, best first (at least one)
     * @param rejections the ProcessTypes rejections
     * @param millis the time taken
     * @return the outcome
     */
    private static Outcome judgeReadings(Test test, List<Parser.Result> results, List<String> rejections, double millis) {
        int rank = 0;
        String matched = null;
        for (int index = 0; index < results.size() && rank == 0; index++)
            for (String expr : test.expected())
                if (KifCompare.equivalent(expr, results.get(index).kif)) { rank = index + 1; matched = expr; break; }
        Parser.Result top = results.get(0);
        if (rank == 1 || (rank > 1 && results.get(rank - 1).score == top.score)) {
            String why = rank > 1 || (results.size() > 1 && results.get(1).score == top.score)
                ? "Tied with another reading of equal score" + (test.sharedWording() ? " (another relation prints the same English)." : ".")
                : "";
            return new Outcome(test, Status.PASS, millis, results, why, rejections, rank);
        }
        if (rank > 1) {
            String why = String.format("The expected translation is reading %d (score %.1f); the translator preferred one"
                                       + " scoring %.1f. %s", rank, results.get(rank - 1).score, top.score,
                                       describe(matched, top.kif));
            if (test.sharedWording()) why += " Another relation prints the same English.";
            return new Outcome(test, Status.RANKED, millis, results, why, rejections, rank);
        }
        String best = test.expected().get(0);
        StringBuilder why = new StringBuilder("The expected translation is not among the " + results.size()
                                              + (results.size() == 1 ? " reading" : " readings") + " found. ");
        why.append(describe(best, top.kif));
        List<String> invented = Simplifier.invented(top);
        if (!invented.isEmpty()) why.append(" The top reading invents new terms: ").append(String.join(", ", invented)).append('.');
        if (!rejections.isEmpty())
            why.append(" The ProcessTypes sheet rejected ").append(rejections.size())
               .append(rejections.size() == 1 ? " interpretation." : " interpretations.");
        return new Outcome(test, Status.WRONG, millis, results, why.toString(), rejections, 0);
    }

    // ------------------------------------------------------------------ question-answer tests

    //=======================================
    /**
     * Run work on the test thread with the time limit. Side effect: on a time-out, the thread
     * and the test's parser are replaced.
     *
     * @param test the test, whose parser is discarded on a time-out
     * @param work the work
     * @param <T> the type of its result
     * @return the result, or null on a time-out
     * @throws ExecutionException if the work failed
     * @throws InterruptedException if the wait was interrupted
     */
    private <T> T timed(Test test, Callable<T> work) throws ExecutionException, InterruptedException {
        Future<T> future = exec.submit(work);
        try {
            return future.get(timeoutSecs, TimeUnit.SECONDS);
        } catch (TimeoutException error) {
            future.cancel(true);
            exec.shutdownNow();
            exec = Executors.newSingleThreadExecutor(daemon());
            parsers.remove(test.options());
            return null;
        }
    }

    //=======================================
    /**
     * Run a question test: translate its statements, read the question as the chat and
     * translate commands do, check the conjecture against any "=>" lines, and, with sigma-rs,
     * ask the prover and compare its answer with the "?>" lines.
     *
     * @param test the test
     * @param parser the parser for its options
     * @return the outcome
     */
    private Outcome runQuestion(Test test, Parser parser) {
        long start = System.nanoTime();
        List<String[]> facts = new ArrayList<>();
        Questions.Rewrite rewrite = Questions.rewrite(test.sentence());
        List<Questions.Reading> readings;
        try {
            Outcome failed = translateFacts(test, parser, facts, start);
            if (failed != null) return failed;
            if (rewrite.kind() == Questions.Kind.UNSUPPORTED || rewrite.kind() == Questions.Kind.NOT_A_QUESTION)
                return new Outcome(test, Status.NO_READING, ms(start), List.of(), rewrite.kind() == Questions.Kind.UNSUPPORTED
                                   ? rewrite.message() : "This is not read as a question.", List.of(), 0, facts, null);
            readings = timed(test, () -> Questions.readings(parser, rewrite, 3));
            if (readings == null) return new Outcome(test, Status.TIMEOUT, ms(start), List.of(),
                                                     "reading the question took longer than " + timeoutSecs + " s", List.of(), 0, facts, null);
        } catch (ExecutionException error) {
            return new Outcome(test, Status.ERROR, ms(start), List.of(), "the translator failed: " + error.getCause(), List.of(), 0, facts, null);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new Outcome(test, Status.ERROR, 0, List.of(), "interrupted", List.of(), 0, facts, null);
        }
        List<Parser.Result> conj = new ArrayList<>();
        for (Questions.Reading reading : readings)
            conj.add(new Parser.Result(Questions.conjecture(parser, rewrite, reading.result().kif), reading.result().score,
                                       reading.result().unknownTerms));
        if (conj.isEmpty()) {
            List<String> unknown = parser.unknownWords();
            return new Outcome(test, Status.NO_READING, ms(start), conj, "No statement form of the question has a reading"
                               + (unknown.isEmpty() ? "." : "; not in the lexicon: " + String.join(", ", unknown) + "."),
                               List.of(), 0, facts, null);
        }
        Verdict verdict = judgeConjecture(test, conj);
        return answerQuestion(test, parser, rewrite, readings, conj, facts, verdict, start);
    }

    //=======================================
    /**
     * Translate a question test's statements, keeping each one's best reading. Side effect:
     * adds {English, SUO-KIF} pairs to the list.
     *
     * @param test the test
     * @param parser the parser
     * @param facts the translations so far
     * @param start when the test started (System.nanoTime)
     * @return a failed outcome if a statement has no translation or runs too long, else null
     * @throws ExecutionException if the parser failed
     * @throws InterruptedException if the wait was interrupted
     */
    private Outcome translateFacts(Test test, Parser parser, List<String[]> facts, long start)
            throws ExecutionException, InterruptedException {
        for (String form : test.facts()) {
            List<Parser.Result> results = timed(test, () -> parser.parse(form));
            if (results == null) return new Outcome(test, Status.TIMEOUT, ms(start), List.of(),
                                                    "translating the statement \"" + form + "\" took longer than " + timeoutSecs + " s",
                                                    List.of(), 0, facts, null);
            if (results.isEmpty())
                return new Outcome(test, Status.NO_READING, ms(start), List.of(), "The statement \"" + form
                                   + "\" has no translation, so the question cannot be answered from it.", List.of(), 0, facts, null);
            facts.add(new String[]{form, results.get(0).kif});
        }
        return null;
    }

    /**
     * The judgement of a question's conjecture so far: the status, the rank of the expected
     * conjecture and the reasons.
     */
    private static final class Verdict {
        Status status = Status.PASS;
        int rank = 0;
        final StringBuilder why = new StringBuilder();
    }

    //=======================================
    /**
     * Judge a question's conjectures against the test's expected conjectures: wrong if none
     * matches, ranked lower if the match is not the first.
     *
     * @param test the test
     * @param conj the conjectures, best first
     * @return the verdict
     */
    private static Verdict judgeConjecture(Test test, List<Parser.Result> conj) {
        Verdict verdict = new Verdict();
        if (test.expected().isEmpty()) return verdict;
        for (int index = 0; index < conj.size() && verdict.rank == 0; index++)
            for (String expr : test.expected())
                if (KifCompare.equivalent(expr, conj.get(index).kif)) { verdict.rank = index + 1; break; }
        if (verdict.rank == 0) {
            verdict.status = Status.WRONG;
            verdict.why.append("The expected conjecture is not among the ").append(conj.size()).append(" readings of the question. ")
               .append(describe(test.expected().get(0), conj.get(0).kif)).append(' ');
        } else if (verdict.rank > 1) {
            verdict.status = Status.RANKED;
            verdict.why.append("The expected conjecture is reading ").append(verdict.rank).append(" of the question (the prover tries them in order). ");
        }
        return verdict;
    }

    //=======================================
    /**
     * Finish a question test: with no answers expected, the verdict on the conjecture stands;
     * without sigma-rs, the answer is unchecked; otherwise the prover is asked and its answer
     * compared with the expected ones. Side effect: runs the prover.
     *
     * @param test the test
     * @param parser the parser
     * @param rewrite the question, as rewritten into statement form
     * @param readings the question's readings
     * @param conj their conjectures
     * @param facts the statements' translations
     * @param verdict the judgement of the conjecture
     * @param start when the test started (System.nanoTime)
     * @return the outcome
     */
    private Outcome answerQuestion(Test test, Parser parser, Questions.Rewrite rewrite, List<Questions.Reading> readings,
                                   List<Parser.Result> conj, List<String[]> facts, Verdict verdict, long start) {
        Status status = verdict.status;
        int rank = verdict.rank;
        StringBuilder why = verdict.why;
        // the answer
        if (test.answers().isEmpty()) {
            if (test.expected().isEmpty()) return new Outcome(test, Status.UNCHECKED, ms(start), conj,
                                                           "no expected conjecture or answer given", List.of(), 0, facts, null);
            return new Outcome(test, status, ms(start), conj, why.toString().strip(), List.of(), rank, facts, null);
        }
        if (sigma == null) {
            why.append("The answer was not checked: give status --sigma PATH (and --sigma-db DIR) to ask sigma-rs's prover,"
                       + " or --sigma tools/mock_sigma.py for the toy prover.");
            return new Outcome(test, status == Status.PASS ? Status.UNCHECKED : status, ms(start), conj, why.toString().strip(),
                               List.of(), rank, facts, null);
        }
        Answerer.Answer answer;
        try {
            answer = ask(parser, rewrite, readings, facts);
        } catch (IOException error) {
            return new Outcome(test, Status.ERROR, ms(start), conj, "could not write the statements: " + error.getMessage(), List.of(), rank, facts, null);
        }
        boolean right = false;
        for (String expr : test.answers()) right |= Answerer.sameAnswer(expr, answer.text());
        if (answer.kind() == Answerer.Kind.ERROR)
            return new Outcome(test, Status.ERROR, ms(start), conj, why + answer.detail(), List.of(), rank, facts, answer.text());
        if (answer.kind() == Answerer.Kind.TIMEOUT && !right)
            return new Outcome(test, Status.TIMEOUT, ms(start), conj, why + "No answer: " + answer.detail() + ".", List.of(), rank, facts, answer.text());
        if (!right) {
            why.append("Expected the answer ").append(String.join(" or ", test.answers().stream().map(item -> "\"" + item + "\"").toList()))
               .append("; the prover's answer is \"").append(answer.text()).append("\"")
               .append(answer.proved() ? " (proved from \"" + answer.reading() + "\")." : " (" + answer.detail() + ").");
            return new Outcome(test, status == Status.WRONG ? Status.WRONG : Status.WRONG_ANSWER, ms(start), conj,
                               why.toString().strip(), List.of(), rank, facts, answer.text());
        }
        if (answer.proved() && status != Status.WRONG) why.append("Answered from \"").append(answer.reading()).append("\".");
        return new Outcome(test, status, ms(start), conj, why.toString().strip(), List.of(), rank, facts, answer.text());
    }

    //=======================================
    /**
     * Ask the prover a question from the statements, written to a temporary .kif file. Side
     * effects: runs the prover; the file is deleted afterwards.
     *
     * @param parser the parser
     * @param rewrite the question, as rewritten into statement form
     * @param readings the question's readings
     * @param facts the statements' translations
     * @return the prover's answer
     * @throws IOException if the file cannot be written
     */
    private Answerer.Answer ask(Parser parser, Questions.Rewrite rewrite, List<Questions.Reading> readings,
                                List<String[]> facts) throws IOException {
        Path kb = null;
        try {
            if (!facts.isEmpty()) {
                kb = Files.createTempFile("nl2kif-test-", ".kif");
                Answerer.writeFacts(kb, facts);
            }
            return Answerer.answer(sigma, rewrite, Answerer.asks(parser, rewrite, readings), facts, kb, proverTimeout, null);
        } finally {
            if (kb != null) try { Files.deleteIfExists(kb); } catch (IOException ignored) {}
        }
    }

    //=======================================
    /**
     * The time since a start.
     *
     * @param start the start (System.nanoTime)
     * @return the time, in milliseconds
     */
    private static double ms(long start) { return (System.nanoTime() - start) / 1e6; }

    //=======================================
    /**
     * Run a discourse test as the chat command does: each "&amp;" sentence is translated (its
     * best reading) and added to the discourse; then the test's sentence has its pronouns
     * resolved against them and is translated and judged.
     *
     * @param test the test
     * @param parser the parser for its options
     * @return the outcome, with how the pronouns were resolved
     */
    private Outcome runDiscourse(Test test, Parser parser) {
        long start = System.nanoTime();
        Discourse discourse = new Discourse(grammar);
        List<String[]> facts = new ArrayList<>();
        try {
            int count = 0;
            for (String earlier : test.discourse()) {
                count++;
                List<Parser.Result> results = timed(test, () -> parser.parse(earlier));
                if (results == null || results.isEmpty())
                    return new Outcome(test, Status.NO_READING, ms(start), List.of(), "The earlier sentence \"" + earlier + "\" has no translation.",
                                       List.of(), 0, facts, null);
                facts.add(new String[]{earlier, results.get(0).kif});
                discourse.add(count, earlier, results.get(0).kif, results.get(0).heads, Discourse.tenseOf(earlier, parser), parser);
            }
            Discourse.Rewrite rewrite = timed(test, () -> discourse.resolve(test.sentence(), parser, Discourse.tenseOf(test.sentence(), parser)));
            String text = rewrite == null ? test.sentence() : rewrite.sentence();
            List<Parser.Result> results = timed(test, () -> parser.parse(text));
            if (results == null) return new Outcome(test, Status.TIMEOUT, ms(start), List.of(), "timed out", List.of(), 0, facts, null);
            if (rewrite != null) {
                results = Discourse.keeping(results, rewrite.resolutions());
                List<Parser.Result> withPossessives = new ArrayList<>();
                for (Parser.Result result : results) {
                    String kif = discourse.applyPossessives(result.kif, rewrite.resolutions());
                    if (kif != null) withPossessives.add(new Parser.Result(kif, result.score, result.unknownTerms));
                }
                results = withPossessives;
            }
            Outcome outcome = judge(test, results, parser.rejections(), ms(start), parser);
            String how = rewrite == null ? "No pronoun was resolved." : "Read as \"" + text + "\"" + resolutions(rewrite) + ".";
            return new Outcome(test, outcome.status(), outcome.millis(), outcome.readings(), (how + " " + outcome.reason()).strip(), outcome.rejections(), outcome.rank(), facts, null);
        } catch (ExecutionException error) {
            return new Outcome(test, Status.ERROR, ms(start), List.of(), "the translator failed: " + error.getCause(), List.of(), 0, facts, null);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new Outcome(test, Status.ERROR, 0, List.of(), "interrupted", List.of(), 0, facts, null);
        }
    }

    //=======================================
    /**
     * Describe how a sentence's pronouns were resolved.
     *
     * @param rewrite the rewrite of the sentence
     * @return " (it = the dog, ...)", or "" if none was resolved
     */
    private static String resolutions(Discourse.Rewrite rewrite) {
        List<String> out = new ArrayList<>();
        for (Discourse.Resolution resolution : rewrite.resolutions()) out.add(resolution.pronoun() + " = " + resolution.referent().phrase());
        return out.isEmpty() ? "" : " (" + String.join(", ", out) + ")";
    }

    //=======================================
    /**
     * Describe how the translator's reading differs from the expected one: the atomic formulas
     * missing and those found instead.
     *
     * @param expected the expected translation
     * @param got the reading
     * @return the description
     */
    private static String describe(String expected, String got) {
        List<List<String>> diff;
        try {
            diff = KifCompare.difference(expected, got);
        } catch (RuntimeException error) {
            return "(The expected translation does not parse as KIF: " + error.getMessage() + ")";
        }
        List<String> missing = diff.get(0), extra = diff.get(1);
        if (missing.isEmpty() && extra.isEmpty())
            return "It has the same statements, arranged differently (quantifier scope, grouping or variable sharing).";
        StringBuilder sb = new StringBuilder();
        if (!missing.isEmpty()) sb.append("Missing: ").append(String.join(" ", missing)).append(". ");
        if (!extra.isEmpty()) sb.append("Instead: ").append(String.join(" ", extra)).append('.');
        return sb.toString().strip();
    }

    // ------------------------------------------------------------------ command

    /**
     * The options of the status command.
     */
    private static final class Options {
        Path grammarFile;
        final List<Path> files = new ArrayList<>();
        Path out = Path.of("status.html"), baseline = null;
        boolean selftest = false, noVampireQa = false;
        int timeout = 60, proverTimeout = 30;
        String sheetArg = null, sigmaExe = null, prover = null, vampirePath = null, vampireOptions = null;
        final List<String> sigmaArgs = new ArrayList<>();
    }

    //=======================================
    /**
     * The status command: read the tests, run them, write the page and print the count of
     * each status. Side effects: writes the page (and the baseline file, if asked); may load
     * SUMO into sigma-rs; exits with status 2 on a usage error.
     *
     * @param args the command line, starting with the command name and the grammar file
     * @throws IOException if a file cannot be read or written
     */
    static void statusCommand(String[] args) throws IOException {
        if (args.length < 2) {
            System.err.println("usage: status GRAMMAR [TESTFILE...] [-o status.html] [--selftest] [--timeout S]"
                               + " [--process-types FILE|none] [--baseline OUT] [--sigma PATH [--sigma-db DIR] [--prover NAME]"
                               + " [--prover-timeout S]]");
            System.exit(2);
        }
        Options options = parseOptions(args);
        long loadStart = System.nanoTime();
        Grammar grammar = Main.loadGrammar(options.grammarFile);
        double loadMs = (System.nanoTime() - loadStart) / 1e6;
        ProcessTypes defaultSheet = Main.loadProcessTypes(options.sheetArg, options.grammarFile);
        String sheet = defaultSheet == null ? "none" : defaultSheet.file.toString();

        List<Test> tests = new ArrayList<>();
        for (Path path : options.files) tests.addAll(readTests(path));
        if (options.selftest) tests.addAll(selftestCases(grammar));
        if (tests.isEmpty()) { System.err.println("no tests: give a test file, or --selftest"); System.exit(2); }

        TestStatus runner = new TestStatus(grammar, options.grammarFile, sheet, options.timeout);
        runner.proverTimeout = options.proverTimeout;
        if (options.sigmaExe != null) runner.setUpProver(options);
        else if (tests.stream().anyMatch(test -> !test.answers().isEmpty()))
            System.err.println("note: answers of question tests are not checked without --sigma PATH (they are reported unchecked)");
        runner.sheets.put(sheet, defaultSheet);
        // warm up the JIT and the grammar's caches, so the first test's time is not mostly start-up
        try { runner.parser("").parse("A man walks to a store."); } catch (RuntimeException ignored) {}

        long runStart = System.nanoTime();
        List<Outcome> outcomes = runner.runAll(tests);
        double runMs = (System.nanoTime() - runStart) / 1e6;
        runner.exec.shutdownNow();
        report(outcomes, options, sheet, loadMs, runMs);
    }

    //=======================================
    /**
     * Read the options of the status command; with no test file given, the default
     * tests/nl2kif-tests.txt is used (here or beside the grammar).
     *
     * @param args the command line
     * @return the options
     */
    private static Options parseOptions(String[] args) {
        Options options = new Options();
        options.grammarFile = Path.of(args[1]);
        for (int index = 2; index < args.length; index++) {
            switch (args[index]) {
                case "-o" -> options.out = Path.of(args[++index]);
                case "--selftest" -> options.selftest = true;
                case "--timeout" -> options.timeout = Integer.parseInt(args[++index]);
                case "--process-types" -> options.sheetArg = args[++index];
                case "--baseline" -> options.baseline = Path.of(args[++index]);
                case "--sigma" -> options.sigmaExe = args[++index];
                case "--sigma-db" -> { options.sigmaArgs.add("--db"); options.sigmaArgs.add(args[++index]); }
                case "--sigma-arg" -> options.sigmaArgs.add(args[++index]);
                case "--prover" -> options.prover = args[++index];
                case "--prover-timeout" -> options.proverTimeout = Integer.parseInt(args[++index]);
                case "--vampire" -> options.vampirePath = args[++index];
                case "--vampire-options" -> options.vampireOptions = args[++index];
                case "--no-vampire-qa" -> options.noVampireQa = true;
                default -> options.files.add(Path.of(args[index]));
            }
        }
        if (options.files.isEmpty()) {
            Path standard = Path.of("tests", "nl2kif-tests.txt");
            Path parent = options.grammarFile.toAbsolutePath().getParent();
            if (!Files.exists(standard) && parent != null) standard = parent.resolve("tests/nl2kif-tests.txt");
            if (Files.exists(standard)) options.files.add(standard);
        }
        return options;
    }

    //=======================================
    /**
     * Set up sigma-rs for the question tests: make its database match the grammar, check that
     * it runs, and configure Vampire's question answering. Side effects: may load SUMO into
     * sigma-rs; exits if sigma-rs cannot be used.
     *
     * @param options the status command's options
     * @throws IOException if sigma-rs's working folder cannot be made
     */
    private void setUpProver(Options options) throws IOException {
        String backend = null;
        try { if (options.prover != null) backend = SigmaRs.backendName(options.prover); }
        catch (IllegalArgumentException error) { System.err.println("error: " + error.getMessage()); System.exit(2); }
        SigmaSync.ensureOrExit(options.sigmaExe, options.sigmaArgs, grammar);      // the same .kif files as the grammar
        options.sigmaArgs.addAll(SigmaRs.projectFiles(grammar, options.grammarFile));
        sigma = new SigmaRs(options.sigmaExe, options.sigmaArgs, backend, options.proverTimeout);
        String version = sigma.version();
        if (version == null) {
            System.err.println("error: '" + options.sigmaExe + " --version' did not run; question answers need sigma-rs");
            System.exit(1);
        }
        System.err.println("answering question tests with " + version + " (" + sigma.describe() + ")");
        try { VampireQa.configure(sigma, options.vampirePath, options.vampireOptions, options.noVampireQa, backend, parser("")); }
        catch (IOException error) { System.err.println("note: " + error.getMessage()); }
    }

    //=======================================
    /**
     * Run every test, under a progress display. Side effect: logs each outcome.
     *
     * @param tests the tests
     * @return their outcomes, in order
     */
    private List<Outcome> runAll(List<Test> tests) {
        List<Outcome> outcomes = new ArrayList<>();
        int count = 0;
        try (Progress.Task task = Progress.start("running " + tests.size() + " tests")) {
            for (Test test : tests) {
                task.update((count + 1) + "/" + tests.size() + ": " + Main.abbreviate(test.sentence(), 40));
                Outcome outcome = run(test);
                outcomes.add(outcome);
                Progress.log(outcome.status() == Status.PASS ? 2 : 1, String.format("%-26s %7s  %s%s", outcome.status().label,
                    StatusPage.ms(outcome.millis()), test.sentence(), outcome.reason().isBlank() || outcome.status() == Status.PASS ? "" : "  -- " + outcome.reason()));
                if (Progress.verbosity() >= 3) Main.reportReadings(outcome.readings(), outcome.rejections());
                if (++count % 100 == 0 || count == tests.size()) Progress.log(0, String.format("  %d/%d tests", count, tests.size()));
            }
        }
        return outcomes;
    }

    //=======================================
    /**
     * Write the page and the baseline, and print the count of each status. Side effect: writes
     * the files.
     *
     * @param outcomes the outcomes
     * @param options the status command's options
     * @param sheet the ProcessTypes sheet used
     * @param loadMs the time taken to load the grammar
     * @param runMs the time taken to run the tests
     * @throws IOException if a file cannot be written
     */
    private static void report(List<Outcome> outcomes, Options options, String sheet, double loadMs, double runMs) throws IOException {
        Map<Status, Integer> counts = new EnumMap<>(Status.class);
        for (Outcome outcome : outcomes) counts.merge(outcome.status(), 1, Integer::sum);
        Files.writeString(options.out, StatusPage.html(outcomes, options.grammarFile, sheet, options.files, loadMs, runMs));
        System.out.println("status page written to " + options.out);
        counts.forEach((status, count) -> System.out.printf("  %-28s %d%n", status.label, count));
        if (options.baseline != null) {
            writeBaseline(options.baseline, outcomes);
            System.out.println("baseline written to " + options.baseline);
        }
    }

    //=======================================
    /**
     * Write the tests back with their current translations (and answers) as the expected
     * ones. Side effect: replaces the file.
     *
     * @param file the file
     * @param outcomes the outcomes
     * @throws IOException if the file cannot be written
     */
    private static void writeBaseline(Path file, List<Outcome> outcomes) throws IOException {
        StringBuilder sb = new StringBuilder("# NL2KIF tests: baseline of current translations, "
                                             + LocalDateTime.now().withNano(0) + "\n");
        String category = null, options = null;
        for (Outcome outcome : outcomes) {
            Test test = outcome.test();
            if (!test.category().equals(category) || !test.options().equals(options)) {
                sb.append("\n## category: ").append(test.category()).append('\n');
                if (!test.options().isBlank()) sb.append("## options: ").append(test.options()).append('\n');
                category = test.category();
                options = test.options();
            }
            if (test.note() != null) sb.append("# note: ").append(test.note()).append('\n');
            for (String form : test.facts()) sb.append("+ ").append(form).append('\n');
            sb.append(test.sentence()).append('\n');
            sb.append("=> ").append(outcome.readings().isEmpty() ? "(none)" : outcome.readings().get(0).kif).append('\n');
            if (outcome.answer() != null) sb.append("?> ").append(outcome.answer()).append('\n');
            else for (String answer : test.answers()) sb.append("?> ").append(answer).append('\n');
        }
        Files.writeString(file, sb.toString());
    }

    //=======================================
    /**
     * Make two made-up outcomes, for the demonstration page of {@link StatusPage}.
     *
     * @return a passing and a failing outcome
     */
    static List<Outcome> demoOutcomes() {
        Test pass = new Test("demo", 1, "Demonstration", "", "A man walks.",
                             List.of("(exists (?M ?W) (and (instance ?M Man) (instance ?W Walking) (agent ?W ?M)))"), null, false);
        Test fail = new Test("demo", 3, "Demonstration", "", "The glorp flies.", List.of("(exists (?G) (instance ?G Glorp))"),
                             "an unknown word", false);
        return List.of(
            new Outcome(pass, Status.PASS, 12.5, List.of(new Parser.Result(pass.expected().get(0), 3, List.of())), "", List.of(), 1),
            new Outcome(fail, Status.NO_READING, 4.0, List.of(), "Not in the lexicon: glorp.", List.of(), 0));
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("TestStatus class: run test problems and report how each translation compares with the expected one");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  r <testfile> - read a test file and print its tests, one per line");
        System.out.println("  t <grammar> \"<sentence>\" \"<expected formula>\" - run one test and print the outcome");
        System.out.println("  s <grammar> [testfile...] [status options] - the status command: run the tests and write");
        System.out.println("      status.html (options: -o FILE, --selftest, --timeout S, --process-types FILE|none,");
        System.out.println("      --baseline OUT, --sigma PATH, --sigma-db DIR, --prover NAME, --prover-timeout S)");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and its arguments; no arguments or -h prints the help
     * @throws IOException if a file cannot be read or written
     */
    public static void main(String[] args) throws IOException {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        switch (args[0]) {
            case "-r" -> {
                for (Test test : readTests(Path.of(args[1])))
                    System.out.println(test.line() + "\t" + test.category() + "\t" + test.sentence()
                                       + (test.expected().isEmpty() ? "" : "\t=> " + test.expected().get(0)));
            }
            case "-t" -> {
                if (args.length < 4) { showHelp(); return; }
                Path grammarFile = Path.of(args[1]);
                TestStatus runner = new TestStatus(Main.loadGrammar(grammarFile), grammarFile, null, 60);
                Outcome outcome = runner.run(new Test("command line", 0, "command line", "", args[2], List.of(args[3]), null, false));
                runner.exec.shutdownNow();
                System.out.println(outcome.status().label + (outcome.reason().isBlank() ? "" : ": " + outcome.reason()));
                if (!outcome.readings().isEmpty()) System.out.println("  " + outcome.readings().get(0).kif);
            }
            case "-s" -> {
                String[] command = new String[args.length];
                command[0] = "status";
                System.arraycopy(args, 1, command, 1, args.length - 1);
                statusCommand(command);
            }
            default -> showHelp();
        }
    }
}
