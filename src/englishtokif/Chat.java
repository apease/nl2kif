package englishtokif;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/**
 * The chat command: a conversation in English with a sigma-rs knowledge base.
 * <ul>
 *   <li>A statement is translated to SUO-KIF. The best reading that passes the sigma-rs
 *       syntactic and type checks is asserted: it is added to the chat's .kif file
 *       (~/.nl2kif/chat/NAME.kif) and that file is added to the knowledge base with
 *       {@code sumo load}. A background thread then asks a theorem prover whether the
 *       statement contradicts SUMO (and what was said before); a contradiction is
 *       announced as soon as it is found, with the file that records the proof.</li>
 *   <li>A question is turned into a conjecture (yes/no questions as they are;
 *       who/what/which/where with a variable for the answer), checked the same way, and
 *       posed to the prover. A proof gives "Yes", or the value of the variable; a yes/no
 *       question that cannot be proved is tried negated, which can give "No". Every proof
 *       is written to a file. When the prover runs out of time, the user can try again for
 *       longer.</li>
 *   <li>Pronouns refer back to the people and things of earlier statements, through a
 *       {@link Discourse}.</li>
 * </ul>
 * Commands start with a slash: /help, /facts, /retract N, /forget, /timeout S, /proofs,
 * /drs, /quit.
 *
 * Major methods: {@link #chatCommand} (the command, called from {@link Main}) and
 * {@link #run} (the conversation). Uses {@link Parser}, {@link SigmaRs}, {@link Questions},
 * {@link Discourse}, {@link Simplifier} (optionally) and {@link Answerer}. Output from the
 * background checks is printed without breaking the prompt.
 */
public final class Chat {

    // ------------------------------------------------------------------ the chat's statements

    /**
     * One asserted statement: its number, its time, its English and its SUO-KIF.
     */
    record Fact(int id, String time, String english, String kif) {}

    /**
     * The chat's .kif file: one entry per statement, a comment line with its number, time and
     * English, then the formula.
     */
    static final class Kb {
        final Path file;
        final List<Fact> facts = new ArrayList<>();
        int nextId = 1;
        private static final Pattern HEAD = Pattern.compile("^; #(\\d+) (\\S+) (.*)$");

        //=======================================
        /**
         * Open a chat's file, reading the statements it already has.
         *
         * @param file the .kif file (it may not exist yet)
         * @throws IOException if the file exists but cannot be read
         */
        Kb(Path file) throws IOException {
            this.file = file;
            if (Files.exists(file)) {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int index = 0; index < lines.size(); index++) {
                    Matcher match = HEAD.matcher(lines.get(index));
                    if (!match.matches() || index + 1 >= lines.size()) continue;
                    int id = Integer.parseInt(match.group(1));
                    facts.add(new Fact(id, match.group(2), unquote(match.group(3)), lines.get(index + 1).strip()));
                    nextId = Math.max(nextId, id + 1);
                }
            }
        }

        //=======================================
        /**
         * Write the statements to the file, replacing it in one step. Side effect: creates the
         * folder if needed and replaces the file.
         *
         * @throws IOException if the file cannot be written
         */
        void write() throws IOException {
            Files.createDirectories(file.toAbsolutePath().getParent());
            StringBuilder sb = new StringBuilder("; NL2KIF chat knowledge base: statements made in chat mode, asserted to sigma-rs.\n"
                + "; Each statement: a comment with its number, time and English, then its SUO-KIF.\n");
            for (Fact fact : facts)
                sb.append("; #").append(fact.id()).append(' ').append(fact.time()).append(' ').append(Json.quote(fact.english()))
                  .append('\n').append(fact.kif()).append('\n');
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }

        //=======================================
        /**
         * Find a statement by its number.
         *
         * @param id the number
         * @return the statement, or null
         */
        Fact find(int id) {
            for (Fact fact : facts) if (fact.id() == id) return fact;
            return null;
        }

        //=======================================
        /**
         * Find the English name of a constant, from (names "..." Constant) in the statements.
         *
         * @param constant the constant
         * @return the name, or null
         */
        String nameOf(String constant) {
            Pattern pattern = Pattern.compile("\\(names \"([^\"]*)\" " + Pattern.quote(constant) + "\\)");
            for (Fact fact : facts) {
                Matcher match = pattern.matcher(fact.kif());
                if (match.find()) return match.group(1);
            }
            return null;
        }

        //=======================================
        /**
         * Read a JSON string literal, as the comment lines store the English.
         *
         * @param text the literal
         * @return the string, or the text itself if it is not a literal
         */
        private static String unquote(String text) {
            try { return (String) Json.parse(text); } catch (RuntimeException error) { return text; }
        }
    }

    // ------------------------------------------------------------------ console with asynchronous messages

    private final Object out = new Object();
    private volatile boolean atPrompt = false;
    private static final String PROMPT = "nl2kif> ";

    //=======================================
    /**
     * Print a line of the conversation. Side effect: writes to standard output.
     *
     * @param text the line
     */
    private void say(String text) {
        synchronized (out) {
            Progress.println(System.out, text);
        }
    }

    //=======================================
    /**
     * Print a message from a background check on its own lines, then the prompt again if the
     * user was at it. Side effect: writes to standard output.
     *
     * @param text the message
     */
    private void announce(String text) {
        synchronized (out) {
            if (atPrompt) System.out.print("\r\n");
            Progress.println(System.out, text);
            if (atPrompt) System.out.print(PROMPT);
            System.out.flush();
        }
    }

    //=======================================
    /**
     * Print a prompt and read the user's line. Side effect: records whether the user is at the
     * prompt.
     *
     * @param in the input
     * @param prompt the prompt
     * @return the line, or null at the end of input
     * @throws IOException if the input cannot be read
     */
    private String read(BufferedReader in, String prompt) throws IOException {
        synchronized (out) {
            System.out.print(prompt);
            System.out.flush();
            atPrompt = true;
        }
        String line = in.readLine();
        atPrompt = false;
        return line;
    }

    // ------------------------------------------------------------------ state

    private final Parser parser;
    private final SigmaRs sigma;
    private final Kb kb;
    private final Path proofDir;
    private final Simplifier simplifier;
    private int timeout;
    private final int candidates;
    private int questions = 0;
    private final ExecutorService checks = Executors.newFixedThreadPool(2, result -> {
        Thread thread = new Thread(result, "nl2kif-contradiction-check");
        thread.setDaemon(true);
        return thread;
    });
    private final List<Future<?>> pending = new ArrayList<>();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    //=======================================
    /**
     * Make a chat.
     *
     * @param parser the parser
     * @param sigma the sigma-rs client
     * @param kb the chat's .kif file
     * @param proofDir where proofs are written
     * @param simplifier the language model simplifier, or null
     * @param timeout the prover's time limit, in seconds
     * @param candidates how many readings sigma-rs checks before one is chosen
     */
    Chat(Parser parser, SigmaRs sigma, Kb kb, Path proofDir, Simplifier simplifier, int timeout, int candidates) {
        this.parser = parser;
        this.sigma = sigma;
        this.kb = kb;
        this.proofDir = proofDir;
        this.simplifier = simplifier;
        this.timeout = timeout;
        this.candidates = candidates;
        this.discourse = new Discourse(parser.grammar());
    }

    // ------------------------------------------------------------------ the loop

    //=======================================
    /**
     * Hold the conversation until the user quits or the input ends, then wait for the
     * background checks to finish. Side effects: asserts and retracts statements in the
     * knowledge base, writes proofs, prints the conversation.
     *
     * @param in the user's input
     * @throws IOException if the input or a file cannot be read or written
     */
    void run(BufferedReader in) throws IOException {
        say("Chat with SUMO" + (kb.facts.isEmpty() ? "" : " (" + kb.facts.size() + " earlier statements in " + kb.file + ")")
            + ". Make statements, ask questions (end them with ?), or type /help.");
        while (true) {
            String line = read(in, PROMPT);
            if (line == null) { say(""); break; }
            line = line.strip();
            if (line.isEmpty()) continue;
            try {
                if (line.startsWith("/")) { if (!command(line)) break; }
                else if (Questions.looksLikeQuestion(line)) question(line, in);
                else statement(line);
            } catch (RuntimeException error) {
                say("  Something went wrong: " + error);
            }
        }
        int running = 0;
        for (Future<?> future : pending) if (!future.isDone()) running++;
        if (running > 0) {
            say("Waiting for " + running + " contradiction check(s) to finish (Ctrl-C to stop)...");
            for (Future<?> future : pending) {
                try { future.get(); } catch (InterruptedException | ExecutionException ignored) {}
            }
        }
        checks.shutdownNow();
    }

    //=======================================
    /**
     * Carry out a slash command. Side effects: as the command does (retracting statements,
     * changing the time limit, printing).
     *
     * @param line the command line
     * @return false for /quit, else true
     * @throws IOException if the chat's file cannot be written
     */
    private boolean command(String line) throws IOException {
        String[] words = line.split("\\s+");
        switch (words[0].toLowerCase()) {
            case "/quit", "/exit", "/q" -> { return false; }
            case "/help", "/?" -> say(HELP);
            case "/facts", "/kb" -> {
                if (kb.facts.isEmpty()) say("  No statements yet.");
                for (Fact fact : kb.facts) say("  #" + fact.id() + "  " + fact.english() + "\n       " + fact.kif());
            }
            case "/retract" -> {
                if (words.length < 2) { say("  Usage: /retract N   (N from /facts)"); break; }
                int id;
                try { id = Integer.parseInt(words[1].replace("#", "")); } catch (NumberFormatException error) { say("  Not a number: " + words[1]); break; }
                Fact fact = kb.find(id);
                if (fact == null) { say("  There is no statement #" + id + "."); break; }
                kb.facts.remove(fact);
                if (commit()) say("  Retracted #" + id + ": " + fact.english());
                else { kb.facts.add(fact); kb.facts.sort(Comparator.comparingInt(Fact::id)); kb.write(); }
            }
            case "/forget" -> {
                List<Fact> removed = new ArrayList<>(kb.facts);
                kb.facts.clear();
                if (commit()) { say("  Retracted all " + removed.size() + " statements."); discourse.clear(); }
                else { kb.facts.addAll(removed); kb.write(); }
            }
            case "/timeout" -> {
                if (words.length < 2) { say("  The prover's time limit is " + timeout + " s."); break; }
                try { timeout = Math.max(1, Integer.parseInt(words[1])); say("  Time limit set to " + timeout + " s."); }
                catch (NumberFormatException error) { say("  Not a number: " + words[1]); }
            }
            case "/proofs" -> say("  Proofs are written to " + proofDir);
            case "/drs" -> {
                if (discourse.boxes().isEmpty()) say("  The discourse is empty: no statement has been made in this chat yet.");
                for (Discourse.Box box : discourse.boxes()) {
                    say("  " + box.show());
                    for (Discourse.Referent referent : box.referents()) say("      " + referent.describe());
                }
            }
            default -> say("  Unknown command " + words[0] + ". Type /help.");
        }
        return true;
    }

    // ------------------------------------------------------------------ statements

    //=======================================
    /**
     * Assert a statement: resolve its pronouns, translate it (simplifying it first, if a
     * language model is set and the translation is poor), and assert the readings chosen.
     * Side effects: as for {@link #assertReadings}.
     *
     * @param english the statement
     * @throws IOException if the chat's file cannot be written
     */
    private void statement(String english) throws IOException {
        // co-reference: pronouns resolved against the discourse's DRSs, by agreement, SUMO's types and salience
        String tense = Discourse.tenseOf(english, parser);
        Discourse.Rewrite resolved;
        try (Progress.Task task = Progress.start("resolving references")) { resolved = discourse.resolve(english, parser, tense); }
        String text = english;
        if (resolved != null) {
            showResolutions(resolved);
            if (!resolved.sentence().equals(english)) { text = resolved.sentence(); say("  (read as: " + text + ")"); }
        }
        current = resolved;
        currentTense = tense;
        List<Parser.Result> results;
        try (Progress.Task task = Progress.start("translating")) { results = parser.parse(text); }
        if (resolved != null) results = Discourse.keeping(results, resolved.resolutions());      // the referents stay what they are
        Main.reportReadings(results, parser.rejections());
        String sentence = text;
        boolean poor = results.isEmpty() || !Simplifier.invented(results.get(0)).isEmpty();
        if (poor && simplifier != null) {
            Simplifier.Outcome outcome = simplifier.process(text);
            if (outcome.simplified() && outcome.chosen().sentences().size() == 1) {
                sentence = outcome.chosen().sentences().get(0).sentence();
                results = outcome.chosen().sentences().get(0).results();
                say("  (simplified: " + sentence + ")");
            } else if (outcome.simplified()) {
                say("  (simplified into " + outcome.chosen().sentences().size() + " sentences; asserting each)");
                for (Simplifier.Parsed parsed : outcome.chosen().sentences()) assertReadings(english, parsed.sentence(), parsed.results());
                return;
            }
        }
        assertReadings(english, sentence, results);
    }

    //=======================================
    /**
     * Assert the best reading of a sentence that passes the sigma-rs checks, replacing
     * possessives by their referents; add its box to the discourse; and start the background
     * contradiction check. Side effects: changes the chat's file and the knowledge base, adds
     * to the discourse, starts a background check, prints what happened.
     *
     * @param english the user's statement
     * @param sentence the sentence translated (a rewrite of the statement, perhaps)
     * @param results its readings, best first
     * @throws IOException if the chat's file cannot be written
     */
    private void assertReadings(String english, String sentence, List<Parser.Result> results) throws IOException {
        if (results.isEmpty()) {
            List<String> unknown = parser.unknownWords();
            say("  I can't translate that" + (unknown.isEmpty() ? "." : ": I don't know " + String.join(", ", unknown) + ".")
                + " Nothing was asserted.");
            return;
        }
        Chosen chosen = choose(results);
        if (chosen == null) return;
        if (chosen.kif.matches("(?s).*\\?(WHO|WHAT|WHERE)\\b.*")) { say("  That looks like a question; end it with \"?\"."); return; }
        if (current != null) {                          // possessives: "his car" -> the referent's car
            String withRefs = discourse.applyPossessives(chosen.kif, current.resolutions());
            if (withRefs == null) say("  (a possessive's referent does not fit the relations it is in, so it is left unresolved)");
            else chosen = new Chosen(withRefs, chosen.warnings, chosen.heads);
        }
        Fact fact = new Fact(kb.nextId, LocalDateTime.now().withNano(0).toString(), english, chosen.kif);
        kb.facts.add(fact);
        if (!commit()) { kb.facts.remove(fact); kb.write(); return; }
        kb.nextId++;
        say("  #" + fact.id() + " asserted: " + fact.kif()
            + (chosen.warnings > 0 ? "   (" + chosen.warnings + " sigma-rs warning" + (chosen.warnings == 1 ? "" : "s") + ")" : ""));
        // the statement's DRS: its entities become discourse referents
        Discourse.Box box = discourse.add(fact.id(), english, fact.kif(), chosen.heads, currentTense, parser,
                                          current == null ? List.of() : current.resolutions());
        if (box != null)
            for (Discourse.Referent referent : box.referents())
                if (discourse.mentioned().contains(referent)) say("     DRS: " + referent.label + " (" + referent.phrase() + ") mentioned again");
                else say("     DRS: + " + referent.describe());
        say("     checking it against SUMO in the background...");
        pending.add(checks.submit(() -> contradictionCheck(fact)));
    }

    //=======================================
    /**
     * Write the chat's file and load it into the knowledge base; on failure, say why. Side
     * effects: replaces the file and changes the knowledge base.
     *
     * @return true if sigma-rs loaded it
     * @throws IOException if the file cannot be written
     */
    private boolean commit() throws IOException {
        kb.write();
        SigmaRs.Output output = sigma.load(kb.file);
        if (output.ran() && output.exit() == 0) return true;
        say("  sigma-rs could not commit the statement to the knowledge base, so nothing changed.");
        String msg = !output.ran() ? output.failure() : (output.stderr().isBlank() ? output.stdout() : output.stderr());
        for (String line : msg.strip().split("\\R")) if (!line.isBlank()) say("    " + line);
        return false;
    }

    /**
     * The reading chosen to assert: its formula, its number of sigma-rs warnings, and the
     * nouns that introduced its variables.
     */
    private record Chosen(String kif, int warnings, Map<String, String> heads) {}

    //=======================================
    /**
     * Choose the first reading (in the parser's order) that sigma-rs accepts with no errors,
     * preferring one with no warnings among the first readings checked. Side effects: runs
     * sigma-rs; prints the errors if none passes.
     *
     * @param results the readings, best first
     * @return the reading chosen, or null if none passes
     */
    private Chosen choose(List<Parser.Result> results) {
        Chosen best = null;
        SigmaRs.Validation firstErrors = null;
        String firstKif = null;
        for (int index = 0; index < Math.min(candidates, results.size()); index++) {
            SigmaRs.Validation validation = sigma.validate(results.get(index).kif);
            if (!validation.ran()) { say("  sigma-results could not check the translation: " + validation.failure()); return null; }
            if (validation.errors() == 0) {
                if (best == null || validation.warnings() < best.warnings) best = new Chosen(results.get(index).kif, validation.warnings(), results.get(index).heads);
                if (validation.warnings() == 0) break;
            } else if (firstErrors == null) { firstErrors = validation; firstKif = results.get(index).kif; }
        }
        if (best == null) {
            say("  The translation fails sigma-results's checks, so it was not used:");
            say("    " + firstKif);
            for (String msg : firstErrors.messages()) say("    " + msg);
        }
        return best;
    }

    // ------------------------------------------------------------------ contradiction checks (background)

    //=======================================
    /**
     * The background check of a statement: ask the prover for a contradiction with SUMO and
     * the earlier statements, and announce one, with its proof written to a file. Side
     * effects: runs the prover, may write a file and print a message.
     *
     * @param fact the statement
     */
    private void contradictionCheck(Fact fact) {
        SigmaRs.Consistency consistency = sigma.checkConsistency(fact.kif(), "chat statement #" + fact.id() + ": " + fact.english());
        switch (consistency.verdict()) {
            case CONTRADICTION -> {
                Path file = proofDir.resolve("contradiction-" + fact.id() + "-" + LocalDateTime.now().format(STAMP) + ".txt");
                StringBuilder sb = new StringBuilder();
                sb.append("Contradiction found for chat statement #").append(fact.id()).append('\n')
                  .append("English:  ").append(fact.english()).append('\n')
                  .append("SUO-KIF:  ").append(fact.kif()).append('\n')
                  .append("Checked:  ").append(LocalDateTime.now().withNano(0)).append(" with ").append(sigma.describe()).append("\n\n");
                int count = 0;
                for (List<SigmaRs.Axiom> axioms : consistency.contradictions()) {
                    sb.append("Contradiction ").append(++count).append(" follows from:\n");
                    for (SigmaRs.Axiom axiom : axioms) sb.append("  ").append(axiom).append('\n');
                    sb.append('\n');
                }
                sb.append("Derivation (sumo audit --proof kif):\n\n").append(sigma.contradictionProof(fact.kif(), fact.english())).append('\n');
                String where = write(file, sb.toString());
                announce("\n  !! Statement #" + fact.id() + " (\"" + fact.english() + "\") contradicts SUMO"
                         + (kb.facts.size() > 1 ? " and/or earlier statements" : "") + ".\n"
                         + "    Proof: " + where + "\n"
                         + (kb.find(fact.id()) != null ? "    /retract " + fact.id() + " withdraws it." : "    (It has since been retracted.)"));
            }
            case NO_CONTRADICTION_FOUND -> { /* quiet: no news is good news */ }
            case ERROR -> announce("\n  (The contradiction check for #" + fact.id() + " could not run: " + consistency.detail() + ")");
        }
    }

    // ------------------------------------------------------------------ questions

    //=======================================
    /**
     * Answer a question: resolve its pronouns, read it (simplifying it first, if needed and a
     * language model is set), keep the readings whose conjectures pass the sigma-rs checks,
     * and ask them in turn until one settles it. A sentence that is not a question after all
     * is asserted. Side effects: runs sigma-rs and the prover, writes proof files, prints the
     * answer.
     *
     * @param english the question
     * @param in the user's input, for offers to try again for longer
     * @throws IOException if the input cannot be read
     */
    private void question(String english, BufferedReader in) throws IOException {
        english = resolveQuestion(english);
        Questions.Rewrite rewrite = Questions.rewrite(english);
        if (rewrite.kind() == Questions.Kind.UNSUPPORTED) { say("  " + rewrite.message()); return; }
        if (rewrite.kind() == Questions.Kind.NOT_A_QUESTION) { statement(english); return; }
        // the best readings that mention the answer variable and invent nothing
        List<Questions.Reading> readings = Questions.readings(parser, rewrite, 3);
        if (readings.isEmpty() && simplifier != null) {           // the LLM may simplify it, keeping it a question
            Simplifier.Outcome outcome = simplifier.process(english);
            if (outcome.simplified()) {
                Questions.Rewrite simpler = Questions.rewrite(outcome.chosen().text());
                if (simpler.kind() == rewrite.kind()) {
                    readings = Questions.readings(parser, simpler, 3);
                    if (!readings.isEmpty()) { rewrite = simpler; say("  (simplified: " + outcome.chosen().text() + ")"); }
                }
            }
        }
        if (readings.isEmpty()) { say("  I can't translate that question. Try rephrasing it, e.g. \"Does John own a car?\" or \"Who owns a car?\""); return; }
        boolean when = rewrite.kind() == Questions.Kind.WHEN;
        List<String[]> asks = asks(rewrite, readings, when);
        if (asks == null) return;
        if (asks.isEmpty()) { say("  The question's translations all fail sigma-rs's checks."); return; }
        for (int pos = 0; pos < asks.size(); pos++) {
            boolean last = pos == asks.size() - 1;
            if (answer(english, rewrite, asks.get(pos)[0], asks.get(pos)[1], asks.get(pos)[2], when, in, last)) return;
        }
    }

    //=======================================
    /**
     * Resolve the pronouns of a question ("Where did he go?" becomes "Where did John go?"),
     * scoring each candidate by the readings of the question it gives. Side effect: prints how
     * the pronouns were resolved.
     *
     * @param english the question
     * @return the question rewritten, or as it was
     */
    private String resolveQuestion(String english) {
        // pronouns in a question refer back too: "Where did he go?" -> "Where did John go?"
        Discourse.Rewrite resolved;
        try (Progress.Task task = Progress.start("resolving references")) {
            resolved = discourse.resolve(english, parser, Discourse.tenseOf(english, parser), (trial, referent) -> {
                Questions.Rewrite rewrite = Questions.rewrite(trial);
                if (rewrite.kind() == Questions.Kind.UNSUPPORTED || rewrite.kind() == Questions.Kind.NOT_A_QUESTION) return Double.NaN;
                for (Questions.Reading reading : Questions.readings(parser, rewrite, 3))
                    if (Discourse.keeps(reading.result().kif, referent)) return reading.result().score;
                return Double.NaN;
            });
        }
        if (resolved == null || resolved.sentence().equals(english)) return english;
        showResolutions(resolved);
        say("  (read as: " + resolved.sentence() + ")");
        return resolved.sentence();
    }

    //=======================================
    /**
     * Make the asks of a question's readings: those whose conjectures pass the sigma-rs
     * checks, each with its sentence, body and conjecture (for "when", the conjecture that
     * asks for the time it was during first). Side effects: runs sigma-rs; prints the errors
     * if every reading fails.
     *
     * @param rewrite the question
     * @param readings its readings, best first
     * @param when whether it is a "when" question
     * @return the asks, or null if sigma-rs could not run or every reading failed with errors
     */
    private List<String[]> asks(Questions.Rewrite rewrite, List<Questions.Reading> readings, boolean when) {
        List<String[]> asks = new ArrayList<>();                  // {sentence, body, conjecture}
        for (Questions.Reading reading : readings) {
            String conj = Questions.conjecture(parser, rewrite, reading.result().kif);
            SigmaRs.Validation validation = sigma.validate(conj);
            if (!validation.ran()) { say("  sigma-rs could not check the question: " + validation.failure()); return null; }
            if (validation.errors() > 0) {
                if (asks.isEmpty() && reading == readings.get(readings.size() - 1)) {
                    say("  The question's translation fails sigma-rs's checks:\n    " + conj);
                    for (String msg : validation.messages()) say("    " + msg);
                    return null;
                }
                continue;
            }
            String during = when ? Questions.whenDuringConjecture(parser, reading.result().kif) : null;
            if (during != null) asks.add(new String[]{reading.sentence(), reading.result().kif, during});   // the time it was during, and its class
            asks.add(new String[]{reading.sentence(), reading.result().kif, conj});
        }
        return asks;
    }

    //=======================================
    /**
     * Ask the prover one reading of a question; for a yes/no question not proved, also ask its
     * negation. Side effects: runs the prover, writes a proof file, prints the answer, and may
     * ask the user whether to try again for longer.
     *
     * @param english the question
     * @param rewrite the question, as rewritten into statement form
     * @param bestSentence the reading's statement form
     * @param body the formula with the answer variable free
     * @param conjecture the formula to prove
     * @param when whether it is a "when" question
     * @param in the user's input
     * @param last whether this is the last reading to try
     * @return true if this settled the question (an answer, a "no", an error, or the user
     *         leaving it); false if the prover found nothing and the next reading may be tried
     */
    private boolean answer(String english, Questions.Rewrite rewrite, String bestSentence, String body, String conjecture,
                           boolean when, BufferedReader in, boolean last) throws IOException {
        int number = ++questions;
        say("  read as \"" + bestSentence + "\": " + conjecture);
        int limit = timeout;
        while (true) {
            if (Progress.verbosity() >= 1) say("  asking the prover (up to " + limit + " s)...");
            SigmaRs.AskResult result;
            try (Progress.Task task = Progress.start("asking the prover (up to " + limit + " s)")) { result = sigma.ask(conjecture, limit); }
            Progress.log(1, "prover: " + result.detail() + (result.bindings().isEmpty() ? "" : " " + result.bindings()));
            SigmaRs.AskResult opposite = null;
            if (rewrite.kind() == Questions.Kind.YES_NO && result.answer() != SigmaRs.Answer.PROVED
                    && result.answer() != SigmaRs.Answer.ERROR && result.answer() != SigmaRs.Answer.INPUT_ERROR) {
                try (Progress.Task task = Progress.start("asking the prover whether the opposite holds")) {
                    opposite = sigma.ask("(not " + body + ")", limit);          // can it prove the opposite?
                }
                Progress.log(1, "prover, negated: " + opposite.detail());
            }
            if (result.answer() == SigmaRs.Answer.PROVED) {
                sayProved(number, english, rewrite, bestSentence, conjecture, result, when);
                return true;
            }
            if (opposite != null && opposite.answer() == SigmaRs.Answer.PROVED) {
                Path file = proofFile(number, english, bestSentence, "(not " + body + ")", opposite, "no");
                say("  No.");
                say("    Proof: " + file);
                return true;
            }
            boolean timedOut = result.answer() == SigmaRs.Answer.TIMEOUT || (opposite != null && opposite.answer() == SigmaRs.Answer.TIMEOUT);
            if (result.answer() == SigmaRs.Answer.ERROR || result.answer() == SigmaRs.Answer.INPUT_ERROR) {
                say("  The prover could not run: " + result.detail());
                return true;
            }
            if (!timedOut) {
                if (!last) { Progress.log(1, "no proof for \"" + bestSentence + "\"; trying the next reading"); return false; }
                say("  I don't know: the prover found no proof" + (rewrite.kind() == Questions.Kind.YES_NO ? " either way" : "")
                    + " from SUMO and what you have told me (" + result.detail() + ").");
                proofFile(number, english, bestSentence, conjecture, result, "unknown");
                return true;
            }
            int longer = limit * 4;
            String reply = read(in, "  The prover ran out of time after " + limit + " s. Try again for " + longer + " s? [y/N] ");
            if (reply == null || !reply.strip().toLowerCase().startsWith("y")) { say("  OK, left unanswered."); return true; }
            limit = longer;
        }
    }

    //=======================================
    /**
     * Print the answer of a proved conjecture and write its proof file. Side effects: writes
     * the file and prints the answer.
     *
     * @param number the question's number
     * @param english the question
     * @param rewrite the question, as rewritten into statement form
     * @param bestSentence the reading's statement form
     * @param conjecture the formula proved
     * @param result what the prover said
     * @param when whether it is a "when" question
     */
    private void sayProved(int number, String english, Questions.Rewrite rewrite, String bestSentence, String conjecture,
                           SigmaRs.AskResult result, boolean when) {
        Path file = proofFile(number, english, bestSentence, conjecture, result, "yes");
        if (rewrite.kind() == Questions.Kind.YES_NO) say("  Yes.");
        else if (when && classOf(result.bindings()) != null) say("  During " + classOf(result.bindings()) + ".");
        else if (when && result.bindings().isEmpty())
            say("  It did happen, but the prover did not say when.");
        else if (result.bindings().isEmpty())
            say("  Yes, something fits, but the prover did not say what (try another prover with --prover).");
        else say("  " + answers(result.bindings(), rewrite.variable(), result.skolems()));
        say("    Proof: " + file);
    }

    //=======================================
    /**
     * The value of the ?CLASS variable of a "when" answer.
     *
     * @param bindings the values found
     * @return the class, or null
     */
    private static String classOf(Map<String, String> bindings) {
        for (Map.Entry<String, String> entry : bindings.entrySet())
            if (entry.getKey().replace("?", "").equalsIgnoreCase("CLASS")) return entry.getValue();
        return null;
    }

    //=======================================
    /**
     * Make the conjecture of a "when" question (see {@link Questions#whenConjecture}).
     *
     * @param kif the reading of the statement form
     * @return the formula to prove
     */
    String whenConjecture(String kif) { return Questions.whenConjecture(parser, kif); }

    // ------------------------------------------------------------------ discourse

    private final Discourse discourse;
    private Discourse.Rewrite current;           // the resolutions of the statement being asserted
    private String currentTense = "present";

    //=======================================
    /**
     * Print each pronoun's referent and the box it was taken from, with the other
     * candidates. Side effect: prints.
     *
     * @param resolved the rewrite of the sentence
     */
    private void showResolutions(Discourse.Rewrite resolved) {
        for (Discourse.Resolution resolution : resolved.resolutions()) {
            say("  \"" + resolution.pronoun() + "\" refers to " + resolution.referent().label + " (" + resolution.referent().phrase() + "), from the "
                + (resolution.box() == null ? "discourse" : resolution.box().show()));
            if (!resolution.rivals().isEmpty()) {
                List<String> others = new ArrayList<>();
                for (Discourse.Referent rival : resolution.rivals()) {
                    String shown = rival.label + " (" + rival.phrase() + ")";
                    if (rival != resolution.referent() && !others.contains(shown)) others.add(shown);
                }
                if (!others.isEmpty()) say("    (also possible, but less likely: " + String.join(", ", others) + ")");
            }
        }
    }

    //=======================================
    /**
     * Write the values found in words, with the names the statements give them.
     *
     * @param bindings the values, by variable
     * @param variable the answer variable, or null
     * @return the answer, ending with a period
     */
    private String answers(Map<String, String> bindings, String variable) { return answers(bindings, variable, Map.of()); }

    //=======================================
    /**
     * Write the values found in words: names from the statements, and Skolem constants
     * described by their class, name and the statement they came from.
     *
     * @param bindings the values, by variable
     * @param variable the answer variable, or null
     * @param skolems the Skolem constants of the proof, by symbol
     * @return the answer, ending with a period
     */
    private String answers(Map<String, String> bindings, String variable, Map<String, VampireQa.Skolem> skolems) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, String> entry : bindings.entrySet()) {
            String value = entry.getValue();
            VampireQa.Skolem skolem = skolems.get(value);
            if (skolem != null) {                       // from Vampire's proof: its type, name and statement
                List<String[]> facts = new ArrayList<>();
                for (Fact fact : kb.facts) facts.add(new String[]{"#" + fact.id() + " " + fact.english(), fact.kif()});
                String from = Answerer.statementOf(skolem, facts);
                String shown = skolem.describe() + (from == null ? "" : " (from " + from + ")");
                boolean main = variable != null && entry.getKey().replace("?", "").equalsIgnoreCase(variable.replace("?", ""));
                parts.add(main || bindings.size() == 1 ? shown : entry.getKey() + " = " + shown);
                continue;
            }
            String name = kb.nameOf(value);
            String shown = name == null ? value : name.replace(" ", "").equals(value) ? name : name + " (" + value + ")";
            if (name == null && value.matches("(?i)e?sk\\w*|\\$\\w+"))       // a Skolem constant: an unnamed something
                shown = "something not named in the knowledge base (the prover's " + value + ")";
            boolean main = variable != null && entry.getKey().replace("?", "").equalsIgnoreCase(variable.replace("?", ""));
            parts.add(main || bindings.size() == 1 ? shown : entry.getKey() + " = " + shown);
        }
        return String.join(", ", parts) + ".";
    }

    //=======================================
    /**
     * Write a question's proof (or the prover's attempt) to a file. Side effect: writes the
     * file.
     *
     * @param number the question's number
     * @param english the question
     * @param sentence the reading's statement form
     * @param conjecture the formula asked
     * @param askResult what the prover said
     * @param verdict yes, no or unknown
     * @return the file
     */
    private Path proofFile(int number, String english, String sentence, String conjecture, SigmaRs.AskResult askResult, String verdict) {
        Path file = proofDir.resolve("question-" + number + "-" + LocalDateTime.now().format(STAMP) + ".txt");
        String text = "Question " + number + ": " + english + "\n"
            + "Read as:     " + sentence + "\n"
            + "Conjecture:  " + conjecture + "\n"
            + "Answer:      " + verdict + (askResult.bindings().isEmpty() ? "" : "  " + askResult.bindings()) + "\n"
            + "Prover:      " + sigma.describe() + "\n"
            + "Asked:       " + LocalDateTime.now().withNano(0) + "\n\n"
            + "sigma-rs output:\n\n" + askResult.transcript() + "\n";
        write(file, text);
        return file;
    }

    //=======================================
    /**
     * Write a text file. Side effect: creates the folder if needed and writes the file.
     *
     * @param file the file
     * @param text its contents
     * @return the file's path, or a note of why it could not be written
     */
    private String write(Path file, String text) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, text, StandardCharsets.UTF_8);
            return file.toString();
        } catch (IOException error) {
            return "(could not write " + file + ": " + error.getMessage() + ")";
        }
    }

    private static final String HELP = """
          Make a statement to assert it, or ask a question ending in "?".
            John owns a car.                 translated, checked by sigma-rs, asserted, then checked
                                             for contradictions with SUMO in the background
            Does John own a car?             yes / no / I don't know, with the proof in a file
            Who owns a car?   What does John own?   Which man owns a car?   Where is the book?
          Commands:
            /facts          the statements asserted so far, with their numbers
            /retract N      withdraw statement N        /forget   withdraw them all
            /timeout S      the prover's time limit     /proofs   where proofs are written
            /drs            the discourse: each statement's DRS and its referents
            /quit           leave (Ctrl-D too)
          Pronouns (he, she, it, they, his, her, its, their) refer back to the people and things of
          earlier statements: by gender, number, SUMO's types, tense and how recently they were mentioned.""";

    // ------------------------------------------------------------------ command line

    /**
     * The options of the chat command.
     */
    private static final class Options {
        Path grammarFile, home = Path.of(System.getProperty("user.home"), ".nl2kif", "chat");
        String name = "chat", sigmaExe = "sumo", prover = null, sheetArg = null, llmSpec = null, llmUrl = null;
        String vampirePath = null, vampireOptions = null;
        boolean noVampireQa = false, named = false;
        final List<String> sigmaArgs = new ArrayList<>();
        int timeout = 30, candidates = 5;
        Parser.TenseMode tense = Parser.TenseMode.IGNORE;
        final Frontier.Settings frontier = new Frontier.Settings();
    }

    //=======================================
    /**
     * The chat command: load the grammar, make the sigma-rs database match it, set up the
     * parser, Vampire and the language model, reload the chat's earlier statements into the
     * knowledge base, and hold the conversation on standard input. Side effects: as for
     * {@link #run}; exits on a usage error or if sigma-rs does not run.
     *
     * @param args the command line, starting with the command name and the grammar file
     * @throws IOException if a file cannot be read or written
     */
    static void chatCommand(String[] args) throws IOException {
        if (args.length < 2) {
            System.err.println("usage: chat GRAMMAR [--name NAME] [--sigma PATH] [--sigma-db DIR] [--sigma-arg ARG]... "
                               + "[--prover NAME] [--prover-timeout S] [--tense ...] [--process-types FILE|none] [--llm SPEC]");
            System.exit(2);
        }
        Options options = parseOptions(args);
        String backend = null;
        try { if (options.prover != null) backend = SigmaRs.backendName(options.prover); }
        catch (IllegalArgumentException error) { System.err.println("error: " + error.getMessage()); System.exit(2); }
        Grammar grammar = Main.loadGrammar(options.grammarFile);
        // the same .kif files as the grammar: SUMO's in the database, the project's with -f
        SigmaSync.ensureOrExit(options.sigmaExe, options.sigmaArgs, grammar);
        options.sigmaArgs.addAll(SigmaRs.projectFiles(grammar, options.grammarFile));
        SigmaRs sigma = new SigmaRs(options.sigmaExe, options.sigmaArgs, backend, options.timeout);
        String version = sigma.version();
        if (version == null) {
            System.err.println("error: chat mode needs sigma-rs, and '" + options.sigmaExe + " --version' did not run.\n"
                + "  -> install it (./start.sh does), or give its path with --sigma PATH");
            System.exit(1);
        }
        ProcessTypes sheet = Main.loadProcessTypes(options.sheetArg, options.grammarFile);
        Parser parser = new Parser(grammar).allowUnknownTerms(true).maxResults(Math.max(options.candidates, 5)).tenseMode(options.tense)
                                .processTypes(sheet).namedIndividuals(options.named);
        VampireQa.configure(sigma, options.vampirePath, options.vampireOptions, options.noVampireQa, backend, parser);
        Simplifier simplifier = null;
        LlmClient local = options.llmSpec == null ? null : LlmClient.of(options.llmSpec, options.llmUrl, java.time.Duration.ofSeconds(120));
        LlmClient llm = Frontier.client(options.frontier, local, System.err);    // Frontier model LLM when authorized, else the local model
        if (llm != null) {
            simplifier = new Simplifier(llm, parser, Simplifier.loadPrompt(null, options.grammarFile));
            System.err.println("simplifying with " + llm.describe());
        }
        Kb kb = new Kb(options.home.resolve(options.name + ".kif"));
        Chat chat = new Chat(parser, sigma, kb, options.home.resolve("proofs"), simplifier, options.timeout, options.candidates);
        System.err.println("sigma-rs: " + version + " (" + sigma.describe() + ")");
        if (!kb.facts.isEmpty()) {                         // make sure the knowledge base has this chat's statements
            SigmaRs.Output output = sigma.load(kb.file);
            if (!output.ran() || output.exit() != 0)
                System.err.println("warning: could not commit " + kb.file + " to the knowledge base: "
                                   + (output.ran() ? output.stderr().strip() : output.failure()));
        }
        chat.run(Main.STDIN);
    }

    //=======================================
    /**
     * Read the options of the chat command. Side effect: exits with status 2 on an unknown
     * option.
     *
     * @param args the command line
     * @return the options
     */
    private static Options parseOptions(String[] args) {
        Options options = new Options();
        options.grammarFile = Path.of(args[1]);
        for (int index = 2; index < args.length; index++) {
            int frontierWords = options.frontier.parse(args, index);    // --frontier, --no-frontier, --frontier-model ...
            if (frontierWords > 0) {
                index += frontierWords - 1;
                continue;
            }
            switch (args[index]) {
                case "--name" -> options.name = args[++index].replaceAll("[^A-Za-z0-9_-]", "_");
                case "--sigma" -> options.sigmaExe = args[++index];
                case "--sigma-db" -> { options.sigmaArgs.add("--db"); options.sigmaArgs.add(args[++index]); }
                case "--sigma-arg" -> options.sigmaArgs.add(args[++index]);
                case "--prover" -> options.prover = args[++index];
                case "--prover-timeout" -> options.timeout = Integer.parseInt(args[++index]);
                case "--validate-candidates" -> options.candidates = Integer.parseInt(args[++index]);
                case "--tense" -> options.tense = Parser.TenseMode.valueOf(args[++index].toUpperCase());
                case "--process-types" -> options.sheetArg = args[++index];
                case "--llm" -> options.llmSpec = args[++index];
                case "--llm-url" -> options.llmUrl = args[++index];
                case "--chat-dir" -> options.home = Path.of(args[++index]);
                case "--vampire" -> options.vampirePath = args[++index];
                case "--vampire-options" -> options.vampireOptions = args[++index];
                case "--no-vampire-qa" -> options.noVampireQa = true;
                case "--named-individuals" -> options.named = true;
                default -> { System.err.println("chat: unknown option " + args[index]); System.exit(2); }
            }
        }
        return options;
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("Chat class: a conversation in English with a sigma-rs knowledge base");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  c <grammar> [chat options] - start a chat (options: --name NAME, --sigma PATH,");
        System.out.println("      --sigma-db DIR, --prover NAME, --prover-timeout S, --tense MODE,");
        System.out.println("      --process-types FILE|none, --llm SPEC, --chat-dir DIR, --no-frontier,");
        System.out.println("      --frontier-model MODEL, --frontier-url URL)");
        System.out.println("  f <chat.kif> - print the statements of a chat's knowledge base file");
        System.out.println("  n <chat.kif> <constant> - print the English name of a constant in a chat's statements");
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
            case "-c" -> {
                String[] command = args.clone();
                command[0] = "chat";
                chatCommand(command);
            }
            case "-f" -> {
                Kb kb = new Kb(Path.of(args[1]));
                for (Fact fact : kb.facts) System.out.println("#" + fact.id() + " " + fact.english() + "\n    " + fact.kif());
            }
            case "-n" -> {
                if (args.length < 3) { showHelp(); return; }
                String name = new Kb(Path.of(args[1])).nameOf(args[2]);
                System.out.println(name == null ? args[2] + " has no name in " + args[1] : name);
            }
            default -> showHelp();
        }
    }
}
