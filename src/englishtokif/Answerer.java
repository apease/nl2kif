package englishtokif;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Answers a question from SUMO and a list of statements, with the theorem prover of
 * sigma-rs. The statements are given to the prover for this question only (sigma-rs ask -f
 * FILE), not added to the knowledge base for good. Used by the translate command (the
 * statements translated in the session) and by the regression tests (a test's "+"
 * statements).
 *
 * Major methods: {@link #asks} (the question's readings, ready to ask), {@link #writeFacts},
 * {@link #answer}, {@link #bindings} and {@link #sameAnswer}. Uses {@link SigmaRs} to run
 * the prover and {@link Questions} for the conjectures; describes Vampire's Skolem
 * constants (the new constants a proof introduces for "something") with
 * {@link VampireQa.Skolem}.
 */
final class Answerer {
    //=======================================
    /**
     * Not used: the class has only static methods.
     */
    private Answerer() {}

    /**
     * The kind of an answer: yes, no, a value, unknown, no answer in the time allowed, or an
     * error.
     */
    enum Kind { YES, NO, VALUE, UNKNOWN, TIMEOUT, ERROR }

    /**
     * An answer: its kind; its text ("yes", "no", the value found, such as a name or someone
     * named "Adam", or "unknown"); the prover's words, or why there is no answer; the
     * statement form of the question that was proved (or the first one tried); and the
     * conjecture asked.
     */
    record Answer(Kind kind, String text, String detail, String reading, String conjecture) {
        //=======================================
        /**
         * Decide whether the answer was proved.
         *
         * @return true for yes, no and a value
         */
        boolean proved() { return kind == Kind.YES || kind == Kind.NO || kind == Kind.VALUE; }
    }

    /**
     * A reading of a question, ready to ask: its statement form, its body (with the answer
     * variable free), its conjecture, and for a "when" question the conjecture that asks for
     * the time (null otherwise).
     */
    record Ask(String form, String body, String conjecture, String during) {
        //=======================================
        /**
         * Make an ask with no "when" conjecture.
         *
         * @param form the statement form of the reading
         * @param body the formula with the answer variable free
         * @param conjecture the formula to prove
         */
        Ask(String form, String body, String conjecture) { this(form, body, conjecture, null); }
    }

    //=======================================
    /**
     * Make the asks of a question's readings, in order (best first).
     *
     * @param parser the parser, for the conjectures
     * @param rewrite the question, as rewritten into statement form
     * @param readings the readings of the question
     * @return one ask per reading
     */
    static List<Ask> asks(Parser parser, Questions.Rewrite rewrite, List<Questions.Reading> readings) {
        List<Ask> out = new ArrayList<>();
        for (Questions.Reading reading : readings)
            out.add(new Ask(reading.sentence(), reading.result().kif, Questions.conjecture(parser, rewrite, reading.result().kif),
                            rewrite.kind() == Questions.Kind.WHEN ? Questions.whenDuringConjecture(parser, reading.result().kif) : null));
        return out;
    }

    //=======================================
    /**
     * Write statements to a .kif file for the prover, each after its English as a comment.
     * Side effect: replaces the file.
     *
     * @param file the file
     * @param facts {English, SUO-KIF} pairs
     * @throws IOException if the file cannot be written
     */
    static void writeFacts(Path file, List<String[]> facts) throws IOException {
        StringBuilder sb = new StringBuilder("; statements for nl2kif's questions\n");
        for (String[] fact : facts) sb.append("; ").append(fact[0].replace("\n", " ")).append('\n').append(fact[1]).append('\n');
        Files.writeString(file, sb.toString());
    }

    //=======================================
    /**
     * Ask each reading of a question in turn until one is proved; a yes/no question that is
     * not proved is also asked the other way round. An answer that the statements describe
     * without naming it as a constant (?ADAM with (names "Adam" ?ADAM)) is asked again for its
     * name. Side effects: runs the prover, and writes what it said to the log.
     *
     * @param sigma the prover
     * @param rewrite the question, as rewritten into statement form
     * @param asks the readings to ask, best first
     * @param facts the statements, as {English, SUO-KIF} pairs, for naming the answer
     * @param factsFile the .kif file of the statements, given to the prover (null: none)
     * @param timeout the prover's time limit for each attempt, in seconds
     * @param log where to write the prover's words (null: nowhere)
     * @return the answer
     */
    static Answer answer(SigmaRs sigma, Questions.Rewrite rewrite, List<Ask> asks, List<String[]> facts, Path factsFile,
                         int timeout, PrintWriter log) {
        Session session = new Session(sigma, rewrite, facts, factsFile == null ? List.of() : List.of(factsFile), timeout, log);
        for (Ask ask : asks) {
            Answer found = ask.during() == null ? null : session.askWhen(ask);
            if (found == null) found = session.askReading(ask);
            if (found != null) return found;
        }
        if (rewrite.kind() == Questions.Kind.YES_NO && !asks.isEmpty()) {
            Answer opposite = session.askOpposite(asks.get(0));
            if (opposite != null) return opposite;
        }
        String first = asks.isEmpty() ? null : asks.get(0).form(), conjecture = asks.isEmpty() ? null : asks.get(0).conjecture();
        return session.timedOut
            ? new Answer(Kind.TIMEOUT, "unknown", "the prover ran out of time after " + timeout + " s", first, conjecture)
            : new Answer(Kind.UNKNOWN, "unknown", "the prover found no proof (" + session.lastDetail + ")", first, conjecture);
    }

    /**
     * One question being answered: the prover, the question, the statements, the extra files
     * for the prover, the time limit, the log, and what has happened so far (whether an
     * attempt ran out of time, and the prover's last words).
     */
    private static final class Session {
        final SigmaRs sigma;
        final Questions.Rewrite rewrite;
        final List<String[]> facts;
        final List<Path> extra;
        final int timeout;
        final PrintWriter log;
        boolean timedOut = false;
        String lastDetail = "no reading to ask";

        //=======================================
        /**
         * Start answering a question.
         *
         * @param sigma the prover
         * @param rewrite the question, as rewritten into statement form
         * @param facts the statements, as {English, SUO-KIF} pairs
         * @param extra the extra .kif files for the prover
         * @param timeout the prover's time limit for each attempt, in seconds
         * @param log where to write the prover's words (null: nowhere)
         */
        Session(SigmaRs sigma, Questions.Rewrite rewrite, List<String[]> facts, List<Path> extra, int timeout, PrintWriter log) {
            this.sigma = sigma;
            this.rewrite = rewrite;
            this.facts = facts;
            this.extra = extra;
            this.timeout = timeout;
            this.log = log;
        }

        //=======================================
        /**
         * For a "when" question: ask for the time the event was during and the kind of time it
         * is. Side effects: runs the prover, writes to the log, and notes a time-out.
         *
         * @param ask the reading, with its "when" conjecture
         * @return the answer "during ..." if the prover found the class or a named time, else null
         */
        Answer askWhen(Ask ask) {
            SigmaRs.AskResult result;
            try (Progress.Task task = Progress.start("asking the prover when (up to " + timeout + " s)")) {
                result = sigma.ask(ask.during(), timeout, extra);
            }
            if (log != null) log.println("   prover, \"" + ask.form() + "\", when: " + result.detail()
                                         + (result.bindings().isEmpty() ? "" : " " + result.bindings()));
            if (result.answer() == SigmaRs.Answer.PROVED) {
                String cls = valueOf(result.bindings(), "CLASS"), when = valueOf(result.bindings(), "WHEN");
                if (cls != null) return new Answer(Kind.VALUE, "during " + cls, result.detail(), ask.form(), ask.during());
                if (when != null && !SKOLEM.matcher(when).matches())
                    return new Answer(Kind.VALUE, "during " + when, result.detail(), ask.form(), ask.during());
            }
            timedOut |= result.answer() == SigmaRs.Answer.TIMEOUT;
            return null;
        }

        //=======================================
        /**
         * Ask the conjecture of one reading. Side effects: runs the prover, writes to the log,
         * and notes a time-out and the prover's words.
         *
         * @param ask the reading
         * @return the answer if it was proved or the prover could not run, else null
         */
        Answer askReading(Ask ask) {
            SigmaRs.AskResult result;
            try (Progress.Task task = Progress.start("asking the prover (up to " + timeout + " s)")) {
                result = sigma.ask(ask.conjecture(), timeout, extra);
            }
            if (log != null) {
                log.println("   prover, \"" + ask.form() + "\": " + result.detail() + (result.bindings().isEmpty() ? "" : " " + result.bindings()));
                log.println(result.transcript().strip().indent(6).stripTrailing());
            }
            lastDetail = result.detail();
            switch (result.answer()) {
                case PROVED -> { return proved(ask, result); }
                case TIMEOUT -> timedOut = true;
                case ERROR, INPUT_ERROR -> {
                    return new Answer(Kind.ERROR, "unknown", "the prover could not run: " + result.detail(), ask.form(), ask.conjecture());
                }
                default -> { }
            }
            return null;
        }

        //=======================================
        /**
         * Make the answer of a proved conjecture: "yes" for a yes/no question, else the values
         * found, named from the statements where they can be (asking the prover again for the
         * name of an unnamed Skolem constant). Side effects: may run the prover again, and writes
         * the Skolem constants to the log.
         *
         * @param ask the reading that was proved
         * @param result what the prover said
         * @return the answer
         */
        Answer proved(Ask ask, SigmaRs.AskResult result) {
            if (rewrite.kind() == Questions.Kind.YES_NO) return new Answer(Kind.YES, "yes", result.detail(), ask.form(), ask.conjecture());
            if (log != null)
                for (VampireQa.Skolem skolem : result.skolems().values())
                    log.println("   " + skolem.symbol() + ": " + skolem.describe() + (skolem.variable() == null ? "" : ", " + skolem.variable())
                                + " of " + (skolem.source() == null ? "?" : skolem.source()) + "; in " + skolem.atoms());
            String named = result.skolems().isEmpty() ? nameOfSkolem(sigma, rewrite, ask.body(), result.bindings(), extra, timeout, log) : null;
            if (named != null) return new Answer(Kind.VALUE, named, result.detail(), ask.form(), ask.conjecture());
            if (result.bindings().isEmpty())
                return new Answer(Kind.VALUE, rewrite.kind() == Questions.Kind.WHEN ? "it did happen, but the prover did not say when"
                                                                                    : "something fits, but the prover did not say what",
                                  result.detail(), ask.form(), ask.conjecture());
            return new Answer(Kind.VALUE, bindings(result.bindings(), rewrite.variable(), facts, result.skolems()), result.detail(),
                              ask.form(), ask.conjecture());
        }

        //=======================================
        /**
         * For a yes/no question that was not proved: ask whether its negation holds. Side effects:
         * runs the prover, writes to the log, and notes a time-out.
         *
         * @param ask the best reading
         * @return the answer "no" if the negation was proved, else null
         */
        Answer askOpposite(Ask ask) {
            String opposite = "(not " + ask.body() + ")";
            SigmaRs.AskResult result;
            try (Progress.Task task = Progress.start("asking the prover whether the opposite holds")) {
                result = sigma.ask(opposite, timeout, extra);
            }
            if (log != null) log.println("   prover, the opposite: " + result.detail());
            if (result.answer() == SigmaRs.Answer.PROVED) return new Answer(Kind.NO, "no", result.detail(), ask.form(), opposite);
            timedOut |= result.answer() == SigmaRs.Answer.TIMEOUT;
            return null;
        }
    }

    private static final Pattern SKOLEM = Pattern.compile("(?i)e?sk\\w*|\\$\\w+");

    //=======================================
    /**
     * Ask for the name of an answer that is a Skolem constant, with (names ?NAME VAR).
     *
     * @param sigma the prover
     * @param rewrite the question; only a wh-question with an answer variable is asked
     * @param body the formula with the answer variable free
     * @param bindings the values the prover found
     * @param extra the extra .kif files for the prover
     * @param timeout the prover's time limit, in seconds
     * @param log where to write the prover's words (null: nowhere)
     * @return "someone named NAME", or null if the value is not a Skolem constant or has no
     *         name
     */
    private static String nameOfSkolem(SigmaRs sigma, Questions.Rewrite rewrite, String body, Map<String, String> bindings,
                                       List<Path> extra, int timeout, PrintWriter log) {
        String var = rewrite.variable();
        if (rewrite.kind() != Questions.Kind.WH || var == null) return null;
        String value = mainValue(bindings, var);
        if (value == null || !SKOLEM.matcher(value).matches()) return null;
        String query = "(exists (" + var + " ?NAME) (and " + body + " (names ?NAME " + var + ")))";
        SigmaRs.AskResult askResult;
        try (Progress.Task task = Progress.start("asking the prover for its name")) { askResult = sigma.ask(query, timeout, extra); }
        if (log != null) log.println("   prover, its name: " + askResult.detail() + (askResult.bindings().isEmpty() ? "" : " " + askResult.bindings()));
        if (askResult.answer() != SigmaRs.Answer.PROVED) return null;
        String name = mainValue(askResult.bindings(), "?NAME");
        return name == null ? null : "someone named " + name;
    }

    //=======================================
    /**
     * The value of exactly this variable.
     *
     * @param bindings the values the prover found, by variable
     * @param var the variable, with or without "?"
     * @return the value, or null
     */
    private static String valueOf(Map<String, String> bindings, String var) {
        for (Map.Entry<String, String> entry : bindings.entrySet())
            if (entry.getKey().replace("?", "").equalsIgnoreCase(var)) return entry.getValue();
        return null;
    }

    //=======================================
    /**
     * The value of the answer variable, or the only value if there is just one.
     *
     * @param bindings the values the prover found, by variable
     * @param var the answer variable, with or without "?"
     * @return the value, or null
     */
    private static String mainValue(Map<String, String> bindings, String var) {
        for (Map.Entry<String, String> entry : bindings.entrySet())
            if (entry.getKey().replace("?", "").equalsIgnoreCase(var.replace("?", ""))) return entry.getValue();
        return bindings.size() == 1 ? bindings.values().iterator().next() : null;
    }

    //=======================================
    /**
     * Write the values found in words, with the names from (names "..." X) in the statements;
     * a Skolem constant is described as unnamed.
     *
     * @param bindings the values the prover found, by variable
     * @param variable the answer variable, or null
     * @param facts the statements, as {English, SUO-KIF} pairs
     * @return the values, the answer variable's first, separated by commas
     */
    static String bindings(Map<String, String> bindings, String variable, List<String[]> facts) {
        return bindings(bindings, variable, facts, Map.of());
    }

    //=======================================
    /**
     * Write the values found in words. A Skolem constant from Vampire's proof is described by
     * its type and name ("an unnamed June", someone named "Adam"), with the statement it came
     * from when one of the given statements matches.
     *
     * @param bindings the values the prover found, by variable
     * @param variable the answer variable, or null
     * @param facts the statements, as {English, SUO-KIF} pairs
     * @param skolems the Skolem constants of the proof, by symbol
     * @return the values, the answer variable's first, separated by commas
     */
    static String bindings(Map<String, String> bindings, String variable, List<String[]> facts,
                           Map<String, VampireQa.Skolem> skolems) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, String> entry : bindings.entrySet()) {
            String value = entry.getValue(), name = null;
            VampireQa.Skolem skolem = skolems.get(value);
            if (skolem != null) {
                String from = statementOf(skolem, facts);
                String shown = skolem.describe() + (from == null ? "" : " (from \"" + from + "\")");
                boolean main = variable != null && entry.getKey().replace("?", "").equalsIgnoreCase(variable.replace("?", ""));
                if (main || bindings.size() == 1) parts.add(0, shown); else parts.add(entry.getKey() + " = " + shown);
                continue;
            }
            Pattern namePattern = Pattern.compile("\\(names \"([^\"]*)\" " + Pattern.quote(value) + "\\)");
            for (String[] fact : facts) {
                Matcher match = namePattern.matcher(fact[1]);
                if (match.find()) { name = match.group(1); break; }
            }
            String shown = name == null ? value : name.replace(" ", "").equals(value) ? name : name + " (" + value + ")";
            if (name == null && SKOLEM.matcher(value).matches()) shown = "something not named (the prover's " + value + ")";
            boolean main = variable != null && entry.getKey().replace("?", "").equalsIgnoreCase(variable.replace("?", ""));
            if (main || bindings.size() == 1) parts.add(0, shown);
            else parts.add(entry.getKey() + " = " + shown);
        }
        return String.join(", ", parts);
    }

    //=======================================
    /**
     * Find the statement a Skolem constant came from: the one whose translation has the
     * variable it replaced with the same class, or else the first with all its relations.
     *
     * @param skolem the Skolem constant
     * @param facts the statements, as {English, SUO-KIF} pairs
     * @return the English of the statement, or null
     */
    static String statementOf(VampireQa.Skolem skolem, List<String[]> facts) {
        if (skolem.variable() == null) return null;
        Pattern var = Pattern.compile(Pattern.quote(skolem.variable()) + "(?![\\w-])");
        String best = null;
        for (String[] fields : facts) {
            if (!var.matcher(fields[1]).find()) continue;
            if (skolem.type() != null && fields[1].contains("(instance " + skolem.variable() + " " + skolem.type() + ")")) return fields[0];
            boolean all = true;
            for (String atom : skolem.atoms()) {
                String rel = atom.replaceFirst("^\\((\\S+).*", "$1");
                all &= fields[1].contains("(" + rel + " ");
            }
            if (all && best == null) best = fields[0];
        }
        return best;
    }

    //=======================================
    /**
     * Compare answers loosely: case, quotes, a final period, spacing, and a note of where an
     * unnamed answer came from do not matter.
     *
     * @param expected the answer expected
     * @param got the answer given
     * @return true if they are the same
     */
    static boolean sameAnswer(String expected, String got) {
        return norm(expected).equals(norm(got));
    }

    //=======================================
    /**
     * Normalize an answer for {@link #sameAnswer}.
     *
     * @param text the answer
     * @return the normalized text
     */
    private static String norm(String text) {
        return text.replaceFirst("\\s*\\(from [^()]*\\)\\s*$", "")              // where an unnamed answer came from
                .toLowerCase().replace("\"", "").replaceAll("[.!]+$", "").replaceAll("\\s+", " ").strip();
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("Answerer class: answer a question from SUMO and some statements, with sigma-rs's prover");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  a <grammar> <sigmaExe> <db> \"<question>\" \"<statement>\"... - translate the statements,");
        System.out.println("      read the question, and print the prover's answer");
        System.out.println("  s \"<expected>\" \"<answer>\" - say whether two answers are the same, compared loosely");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and its arguments; too few arguments or -h prints the help
     * @throws IOException if the grammar or a file cannot be read or written
     */
    public static void main(String[] args) throws IOException {

        if (args == null || args.length < 3 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        if (args[0].equals("-s")) {
            System.out.println(sameAnswer(args[1], args[2]) ? "the same" : "different");
            return;
        }
        if (!args[0].equals("-a") || args.length < 5) {
            showHelp();
            return;
        }
        Path grammarFile = Path.of(args[1]);
        Grammar grammar = Main.loadGrammar(grammarFile);
        Parser parser = new Parser(grammar);
        List<String[]> facts = new ArrayList<>();
        for (int index = 5; index < args.length; index++) {
            List<Parser.Result> results = parser.parse(args[index]);
            if (results.isEmpty()) { System.out.println("no translation of: " + args[index]); return; }
            facts.add(new String[]{args[index], results.get(0).kif});
            System.out.println(args[index] + "\n  " + results.get(0).kif);
        }
        List<String> sigmaArgs = new ArrayList<>(List.of("--db", args[3]));
        sigmaArgs.addAll(SigmaRs.projectFiles(grammar, grammarFile));
        SigmaRs sigma = new SigmaRs(args[2], sigmaArgs, null, 60);
        Questions.Rewrite rewrite = Questions.rewrite(args[4]);
        List<Questions.Reading> readings = Questions.readings(parser, rewrite, 3);
        if (readings.isEmpty()) { System.out.println("no reading of the question: " + args[4]); return; }
        Path factsFile = Files.createTempFile("nl2kif-answer-", ".kif");
        try {
            writeFacts(factsFile, facts);
            Answer reply = answer(sigma, rewrite, asks(parser, rewrite, readings), facts, factsFile, 60, null);
            System.out.println(args[4] + "\n  " + reply.text() + " (" + reply.detail() + ")");
        } finally {
            Files.deleteIfExists(factsFile);
        }
    }
}
