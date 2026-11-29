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
 * Chat mode: a conversation with a sigma-rs knowledge base in English.
 *
 * <ul>
 *   <li>A statement is translated to SUO-KIF. The best reading that passes
 *       sigma-rs's syntax and type checks is asserted: it is added to the chat's
 *       KIF file (~/.nl2kif/chat/NAME.kif) and that file is committed to the
 *       knowledge base with {@code sumo load}. A background process then asks a
 *       theorem prover whether the statement contradicts SUMO (and what was said
 *       before); a contradiction is announced as soon as it is found, with the
 *       file that records the proof.</li>
 *   <li>A question is turned into a conjecture (yes/no questions as they are;
 *       who/what/which/where with a variable for the answer), checked the same
 *       way, and posed to the prover. A proof gives "Yes", or the binding of the
 *       variable; a yes/no question that cannot be proved is tried negated, which
 *       can give "No". Every proof is written to a file. When the prover runs out
 *       of time, the user can try again with longer.</li>
 * </ul>
 * Commands start with a slash: /help, /facts, /retract N, /forget, /timeout S, /quit.
 */
public final class Chat {

    // ------------------------------------------------------------------ the chat's statements

    /** One asserted statement. */
    record Fact(int id, String time, String english, String kif) {}

    /** The chat's KIF file: one entry per statement, a comment line with its number and English, then the formula. */
    static final class Kb {
        final Path file;
        final List<Fact> facts = new ArrayList<>();
        int nextId = 1;
        private static final Pattern HEAD = Pattern.compile("^; #(\\d+) (\\S+) (.*)$");

        Kb(Path file) throws IOException {
            this.file = file;
            if (Files.exists(file)) {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    Matcher m = HEAD.matcher(lines.get(i));
                    if (!m.matches() || i + 1 >= lines.size()) continue;
                    int id = Integer.parseInt(m.group(1));
                    facts.add(new Fact(id, m.group(2), unquote(m.group(3)), lines.get(i + 1).strip()));
                    nextId = Math.max(nextId, id + 1);
                }
            }
        }

        void write() throws IOException {
            Files.createDirectories(file.toAbsolutePath().getParent());
            StringBuilder sb = new StringBuilder("; NL2KIF chat knowledge base: statements made in chat mode, asserted to sigma-rs.\n"
                + "; Each statement: a comment with its number, time and English, then its SUO-KIF.\n");
            for (Fact f : facts)
                sb.append("; #").append(f.id()).append(' ').append(f.time()).append(' ').append(Json.quote(f.english()))
                  .append('\n').append(f.kif()).append('\n');
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }

        Fact find(int id) {
            for (Fact f : facts) if (f.id() == id) return f;
            return null;
        }

        /** The English name of a constant, from (names "..." Constant) in the statements. */
        String nameOf(String constant) {
            Pattern p = Pattern.compile("\\(names \"([^\"]*)\" " + Pattern.quote(constant) + "\\)");
            for (Fact f : facts) {
                Matcher m = p.matcher(f.kif());
                if (m.find()) return m.group(1);
            }
            return null;
        }

        private static String unquote(String s) {
            try { return (String) Json.parse(s); } catch (RuntimeException e) { return s; }
        }
    }

    // ------------------------------------------------------------------ console with asynchronous messages

    private final Object out = new Object();
    private volatile boolean atPrompt = false;
    private static final String PROMPT = "nl2kif> ";

    private void say(String text) {
        synchronized (out) {
            Progress.println(System.out, text);
        }
    }

    /** A message from a background check: printed on its own lines, then the prompt again. */
    private void announce(String text) {
        synchronized (out) {
            if (atPrompt) System.out.print("\r\n");
            Progress.println(System.out, text);
            if (atPrompt) System.out.print(PROMPT);
            System.out.flush();
        }
    }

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
    private final ExecutorService checks = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "nl2kif-contradiction-check");
        t.setDaemon(true);
        return t;
    });
    private final List<Future<?>> pending = new ArrayList<>();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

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
            } catch (RuntimeException e) {
                say("  Something went wrong: " + e);
            }
        }
        int running = 0;
        for (Future<?> f : pending) if (!f.isDone()) running++;
        if (running > 0) {
            say("Waiting for " + running + " contradiction check(s) to finish (Ctrl-C to stop)...");
            for (Future<?> f : pending) {
                try { f.get(); } catch (InterruptedException | ExecutionException ignored) {}
            }
        }
        checks.shutdownNow();
    }

    private boolean command(String line) throws IOException {
        String[] w = line.split("\\s+");
        switch (w[0].toLowerCase()) {
            case "/quit", "/exit", "/q" -> { return false; }
            case "/help", "/?" -> say(HELP);
            case "/facts", "/kb" -> {
                if (kb.facts.isEmpty()) say("  No statements yet.");
                for (Fact f : kb.facts) say("  #" + f.id() + "  " + f.english() + "\n       " + f.kif());
            }
            case "/retract" -> {
                if (w.length < 2) { say("  Usage: /retract N   (N from /facts)"); break; }
                int id;
                try { id = Integer.parseInt(w[1].replace("#", "")); } catch (NumberFormatException e) { say("  Not a number: " + w[1]); break; }
                Fact f = kb.find(id);
                if (f == null) { say("  There is no statement #" + id + "."); break; }
                kb.facts.remove(f);
                if (commit()) say("  Retracted #" + id + ": " + f.english());
                else { kb.facts.add(f); kb.facts.sort(Comparator.comparingInt(Fact::id)); kb.write(); }
            }
            case "/forget" -> {
                List<Fact> old = new ArrayList<>(kb.facts);
                kb.facts.clear();
                if (commit()) { say("  Retracted all " + old.size() + " statements."); discourse.clear(); }
                else { kb.facts.addAll(old); kb.write(); }
            }
            case "/timeout" -> {
                if (w.length < 2) { say("  The prover's time limit is " + timeout + " s."); break; }
                try { timeout = Math.max(1, Integer.parseInt(w[1])); say("  Time limit set to " + timeout + " s."); }
                catch (NumberFormatException e) { say("  Not a number: " + w[1]); }
            }
            case "/proofs" -> say("  Proofs are written to " + proofDir);
            case "/drs" -> {
                if (discourse.boxes().isEmpty()) say("  The discourse is empty: no statement has been made in this chat yet.");
                for (Discourse.Box b : discourse.boxes()) {
                    say("  " + b.show());
                    for (Discourse.Referent r : b.referents()) say("      " + r.describe());
                }
            }
            default -> say("  Unknown command " + w[0] + ". Type /help.");
        }
        return true;
    }

    // ------------------------------------------------------------------ statements

    private void statement(String english) throws IOException {
        // co-reference: pronouns resolved against the discourse's DRSs, by agreement, SUMO's types and salience
        String tense = Discourse.tenseOf(english, parser);
        Discourse.Rewrite drw;
        try (Progress.Task t = Progress.start("resolving references")) { drw = discourse.resolve(english, parser, tense); }
        String text = english;
        if (drw != null) {
            showResolutions(drw);
            if (!drw.sentence().equals(english)) { text = drw.sentence(); say("  (read as: " + text + ")"); }
        }
        current = drw;
        currentTense = tense;
        List<Parser.Result> rs;
        try (Progress.Task t = Progress.start("translating")) { rs = parser.parse(text); }
        if (drw != null) rs = Discourse.keeping(rs, drw.resolutions());      // the referents stay what they are
        Main.reportReadings(rs, parser.rejections());
        String sentence = text;
        boolean poor = rs.isEmpty() || !Simplifier.invented(rs.get(0)).isEmpty();
        if (poor && simplifier != null) {
            Simplifier.Outcome o = simplifier.process(text);
            if (o.simplified() && o.chosen().sentences().size() == 1) {
                sentence = o.chosen().sentences().get(0).sentence();
                rs = o.chosen().sentences().get(0).results();
                say("  (simplified: " + sentence + ")");
            } else if (o.simplified()) {
                say("  (simplified into " + o.chosen().sentences().size() + " sentences; asserting each)");
                for (Simplifier.Parsed p : o.chosen().sentences()) assertReadings(english, p.sentence(), p.results());
                return;
            }
        }
        assertReadings(english, sentence, rs);
    }

    private void assertReadings(String english, String sentence, List<Parser.Result> rs) throws IOException {
        if (rs.isEmpty()) {
            List<String> unknown = parser.unknownWords();
            say("  I can't translate that" + (unknown.isEmpty() ? "." : ": I don't know " + String.join(", ", unknown) + ".")
                + " Nothing was asserted.");
            return;
        }
        Chosen c = choose(rs);
        if (c == null) return;
        if (c.kif.matches("(?s).*\\?(WHO|WHAT|WHERE)\\b.*")) { say("  That looks like a question; end it with \"?\"."); return; }
        if (current != null) {                          // possessives: "his car" -> the referent's car
            String withRefs = discourse.applyPossessives(c.kif, current.resolutions());
            if (withRefs == null) say("  (a possessive's referent does not fit the relations it is in, so it is left unresolved)");
            else c = new Chosen(withRefs, c.warnings, c.heads);
        }
        Fact f = new Fact(kb.nextId, LocalDateTime.now().withNano(0).toString(), english, c.kif);
        kb.facts.add(f);
        if (!commit()) { kb.facts.remove(f); kb.write(); return; }
        kb.nextId++;
        say("  #" + f.id() + " asserted: " + f.kif()
            + (c.warnings > 0 ? "   (" + c.warnings + " sigma-rs warning" + (c.warnings == 1 ? "" : "s") + ")" : ""));
        // the statement's DRS: its entities become discourse referents
        Discourse.Box box = discourse.add(f.id(), english, f.kif(), c.heads, currentTense, parser,
                                          current == null ? List.of() : current.resolutions());
        if (box != null)
            for (Discourse.Referent r : box.referents())
                if (discourse.mentioned().contains(r)) say("     DRS: " + r.label + " (" + r.phrase() + ") mentioned again");
                else say("     DRS: + " + r.describe());
        say("     checking it against SUMO in the background...");
        pending.add(checks.submit(() -> contradictionCheck(f)));
    }

    /** Write the chat file and commit it to the knowledge base; on failure explain. */
    private boolean commit() throws IOException {
        kb.write();
        SigmaRs.Output o = sigma.load(kb.file);
        if (o.ran() && o.exit() == 0) return true;
        say("  sigma-rs could not commit the statement to the knowledge base, so nothing changed.");
        String msg = !o.ran() ? o.failure() : (o.stderr().isBlank() ? o.stdout() : o.stderr());
        for (String l : msg.strip().split("\\R")) if (!l.isBlank()) say("    " + l);
        return false;
    }

    private record Chosen(String kif, int warnings, Map<String, String> heads) {}

    /**
     * The first reading (in the parser's order) that sigma-rs accepts with no
     * errors, preferring one with no warnings among the first `candidates`.
     * Null if none passes; the errors are shown.
     */
    private Chosen choose(List<Parser.Result> rs) {
        Chosen best = null;
        SigmaRs.Validation firstErrors = null;
        String firstKif = null;
        for (int i = 0; i < Math.min(candidates, rs.size()); i++) {
            SigmaRs.Validation v = sigma.validate(rs.get(i).kif);
            if (!v.ran()) { say("  sigma-rs could not check the translation: " + v.failure()); return null; }
            if (v.errors() == 0) {
                if (best == null || v.warnings() < best.warnings) best = new Chosen(rs.get(i).kif, v.warnings(), rs.get(i).heads);
                if (v.warnings() == 0) break;
            } else if (firstErrors == null) { firstErrors = v; firstKif = rs.get(i).kif; }
        }
        if (best == null) {
            say("  The translation fails sigma-rs's checks, so it was not used:");
            say("    " + firstKif);
            for (String m : firstErrors.messages()) say("    " + m);
        }
        return best;
    }

    // ------------------------------------------------------------------ contradiction checks (background)

    private void contradictionCheck(Fact f) {
        SigmaRs.Consistency c = sigma.checkConsistency(f.kif(), "chat statement #" + f.id() + ": " + f.english());
        switch (c.verdict()) {
            case CONTRADICTION -> {
                Path file = proofDir.resolve("contradiction-" + f.id() + "-" + LocalDateTime.now().format(STAMP) + ".txt");
                StringBuilder sb = new StringBuilder();
                sb.append("Contradiction found for chat statement #").append(f.id()).append('\n')
                  .append("English:  ").append(f.english()).append('\n')
                  .append("SUO-KIF:  ").append(f.kif()).append('\n')
                  .append("Checked:  ").append(LocalDateTime.now().withNano(0)).append(" with ").append(sigma.describe()).append("\n\n");
                int n = 0;
                for (List<SigmaRs.Axiom> axioms : c.contradictions()) {
                    sb.append("Contradiction ").append(++n).append(" follows from:\n");
                    for (SigmaRs.Axiom a : axioms) sb.append("  ").append(a).append('\n');
                    sb.append('\n');
                }
                sb.append("Derivation (sumo audit --proof kif):\n\n").append(sigma.contradictionProof(f.kif(), f.english())).append('\n');
                String where = write(file, sb.toString());
                announce("\n  !! Statement #" + f.id() + " (\"" + f.english() + "\") contradicts SUMO"
                         + (kb.facts.size() > 1 ? " and/or earlier statements" : "") + ".\n"
                         + "    Proof: " + where + "\n"
                         + (kb.find(f.id()) != null ? "    /retract " + f.id() + " withdraws it." : "    (It has since been retracted.)"));
            }
            case NO_CONTRADICTION_FOUND -> { /* quiet: no news is good news */ }
            case ERROR -> announce("\n  (The contradiction check for #" + f.id() + " could not run: " + c.detail() + ")");
        }
    }

    // ------------------------------------------------------------------ questions

    private void question(String english, BufferedReader in) throws IOException {
        // pronouns in a question refer back too: "Where did he go?" -> "Where did John go?"
        Discourse.Rewrite drw;
        try (Progress.Task t = Progress.start("resolving references")) {
            drw = discourse.resolve(english, parser, Discourse.tenseOf(english, parser), (x, ref) -> {
                Questions.Rewrite qr = Questions.rewrite(x);
                if (qr.kind() == Questions.Kind.UNSUPPORTED || qr.kind() == Questions.Kind.NOT_A_QUESTION) return Double.NaN;
                for (Questions.Reading rd : Questions.readings(parser, qr, 3))
                    if (Discourse.keeps(rd.result().kif, ref)) return rd.result().score;
                return Double.NaN;
            });
        }
        if (drw != null && !drw.sentence().equals(english)) {
            showResolutions(drw);
            english = drw.sentence();
            say("  (read as: " + english + ")");
        }
        Questions.Rewrite rw = Questions.rewrite(english);
        if (rw.kind() == Questions.Kind.UNSUPPORTED) { say("  " + rw.message()); return; }
        if (rw.kind() == Questions.Kind.NOT_A_QUESTION) { statement(english); return; }
        // the best readings that mention the answer variable and invent nothing
        List<Questions.Reading> readings = Questions.readings(parser, rw, 3);
        if (readings.isEmpty() && simplifier != null) {           // the LLM may simplify it, keeping it a question
            Simplifier.Outcome o = simplifier.process(english);
            if (o.simplified()) {
                Questions.Rewrite rw2 = Questions.rewrite(o.chosen().text());
                if (rw2.kind() == rw.kind()) {
                    readings = Questions.readings(parser, rw2, 3);
                    if (!readings.isEmpty()) { rw = rw2; say("  (simplified: " + o.chosen().text() + ")"); }
                }
            }
        }
        if (readings.isEmpty()) { say("  I can't translate that question. Try rephrasing it, e.g. \"Does John own a car?\" or \"Who owns a car?\""); return; }
        boolean when = rw.kind() == Questions.Kind.WHEN;
        // the readings sigma-rs accepts, best first
        List<String[]> asks = new ArrayList<>();                  // {sentence, body, conjecture}
        for (Questions.Reading r : readings) {
            String conj = Questions.conjecture(parser, rw, r.result().kif);
            SigmaRs.Validation v = sigma.validate(conj);
            if (!v.ran()) { say("  sigma-rs could not check the question: " + v.failure()); return; }
            if (v.errors() > 0) {
                if (asks.isEmpty() && r == readings.get(readings.size() - 1)) {
                    say("  The question's translation fails sigma-rs's checks:\n    " + conj);
                    for (String m : v.messages()) say("    " + m);
                    return;
                }
                continue;
            }
            String during = when ? Questions.whenDuringConjecture(parser, r.result().kif) : null;
            if (during != null) asks.add(new String[]{r.sentence(), r.result().kif, during});   // the time it was during, and its class
            asks.add(new String[]{r.sentence(), r.result().kif, conj});
        }
        if (asks.isEmpty()) { say("  The question's translations all fail sigma-rs's checks."); return; }
        for (int k = 0; k < asks.size(); k++) {
            boolean last = k == asks.size() - 1;
            if (answer(english, rw, asks.get(k)[0], asks.get(k)[1], asks.get(k)[2], when, in, last)) return;
        }
    }

    /**
     * Ask the prover one reading of a question. True if that settled it (an
     * answer, a "no", an error, or the user leaving it); false if the prover
     * found nothing and another reading may be tried (unless this is the last).
     */
    private boolean answer(String english, Questions.Rewrite rw, String bestSentence, String body, String conjecture,
                           boolean when, BufferedReader in, boolean last) throws IOException {
        int qn = ++questions;
        say("  read as \"" + bestSentence + "\": " + conjecture);
        int limit = timeout;
        while (true) {
            if (Progress.verbosity() >= 1) say("  asking the prover (up to " + limit + " s)...");
            SigmaRs.AskResult a;
            try (Progress.Task t = Progress.start("asking the prover (up to " + limit + " s)")) { a = sigma.ask(conjecture, limit); }
            Progress.log(1, "prover: " + a.detail() + (a.bindings().isEmpty() ? "" : " " + a.bindings()));
            SigmaRs.AskResult neg = null;
            if (rw.kind() == Questions.Kind.YES_NO && a.answer() != SigmaRs.Answer.PROVED
                    && a.answer() != SigmaRs.Answer.ERROR && a.answer() != SigmaRs.Answer.INPUT_ERROR) {
                try (Progress.Task t = Progress.start("asking the prover whether the opposite holds")) {
                    neg = sigma.ask("(not " + body + ")", limit);          // can it prove the opposite?
                }
                Progress.log(1, "prover, negated: " + neg.detail());
            }
            if (a.answer() == SigmaRs.Answer.PROVED) {
                Path file = proofFile(qn, english, bestSentence, conjecture, a, "yes");
                if (rw.kind() == Questions.Kind.YES_NO) say("  Yes.");
                else if (when && classOf(a.bindings()) != null) say("  During " + classOf(a.bindings()) + ".");
                else if (when && a.bindings().isEmpty())
                    say("  It did happen, but the prover did not say when.");
                else if (a.bindings().isEmpty())
                    say("  Yes, something fits, but the prover did not say what (try another prover with --prover).");
                else say("  " + answers(a.bindings(), rw.variable(), a.skolems()));
                say("    Proof: " + file);
                return true;
            }
            if (neg != null && neg.answer() == SigmaRs.Answer.PROVED) {
                Path file = proofFile(qn, english, bestSentence, "(not " + body + ")", neg, "no");
                say("  No.");
                say("    Proof: " + file);
                return true;
            }
            boolean timedOut = a.answer() == SigmaRs.Answer.TIMEOUT || (neg != null && neg.answer() == SigmaRs.Answer.TIMEOUT);
            if (a.answer() == SigmaRs.Answer.ERROR || a.answer() == SigmaRs.Answer.INPUT_ERROR) {
                say("  The prover could not run: " + a.detail());
                return true;
            }
            if (!timedOut) {
                if (!last) { Progress.log(1, "no proof for \"" + bestSentence + "\"; trying the next reading"); return false; }
                say("  I don't know: the prover found no proof" + (rw.kind() == Questions.Kind.YES_NO ? " either way" : "")
                    + " from SUMO and what you have told me (" + a.detail() + ").");
                proofFile(qn, english, bestSentence, conjecture, a, "unknown");
                return true;
            }
            int longer = limit * 4;
            String ans = read(in, "  The prover ran out of time after " + limit + " s. Try again for " + longer + " s? [y/N] ");
            if (ans == null || !ans.strip().toLowerCase().startsWith("y")) { say("  OK, left unanswered."); return true; }
            limit = longer;
        }
    }

    private static String classOf(Map<String, String> bindings) {
        for (Map.Entry<String, String> b : bindings.entrySet())
            if (b.getKey().replace("?", "").equalsIgnoreCase("CLASS")) return b.getValue();
        return null;
    }

    String whenConjecture(String kif) { return Questions.whenConjecture(parser, kif); }

    // ------------------------------------------------------------------ discourse

    private final Discourse discourse;
    private Discourse.Rewrite current;           // the resolutions of the statement being asserted
    private String currentTense = "present";

    /** Print each pronoun's referent and the DRS it was taken from. */
    private void showResolutions(Discourse.Rewrite drw) {
        for (Discourse.Resolution r : drw.resolutions()) {
            say("  \"" + r.pronoun() + "\" refers to " + r.referent().label + " (" + r.referent().phrase() + "), from the "
                + (r.box() == null ? "discourse" : r.box().show()));
            if (!r.rivals().isEmpty()) {
                List<String> others = new ArrayList<>();
                for (Discourse.Referent x : r.rivals()) if (x != r.referent() && !others.contains(x.label + " (" + x.phrase() + ")"))
                    others.add(x.label + " (" + x.phrase() + ")");
                if (!others.isEmpty()) say("    (also possible, but less likely: " + String.join(", ", others) + ")");
            }
        }
    }

    private String answers(Map<String, String> bindings, String variable) { return answers(bindings, variable, Map.of()); }

    private String answers(Map<String, String> bindings, String variable, Map<String, VampireQa.Skolem> skolems) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, String> b : bindings.entrySet()) {
            String value = b.getValue();
            VampireQa.Skolem sk = skolems.get(value);
            if (sk != null) {                       // from Vampire's proof: its type, name and statement
                List<String[]> facts = new ArrayList<>();
                for (Fact f : kb.facts) facts.add(new String[]{"#" + f.id() + " " + f.english(), f.kif()});
                String from = Answerer.statementOf(sk, facts);
                String shown = sk.describe() + (from == null ? "" : " (from " + from + ")");
                boolean main = variable != null && b.getKey().replace("?", "").equalsIgnoreCase(variable.replace("?", ""));
                parts.add(main || bindings.size() == 1 ? shown : b.getKey() + " = " + shown);
                continue;
            }
            String name = kb.nameOf(value);
            String shown = name == null ? value : name.replace(" ", "").equals(value) ? name : name + " (" + value + ")";
            if (name == null && value.matches("(?i)e?sk\\w*|\\$\\w+"))       // a Skolem constant: an unnamed something
                shown = "something not named in the knowledge base (the prover's " + value + ")";
            boolean main = variable != null && b.getKey().replace("?", "").equalsIgnoreCase(variable.replace("?", ""));
            parts.add(main || bindings.size() == 1 ? shown : b.getKey() + " = " + shown);
        }
        return String.join(", ", parts) + ".";
    }

    private Path proofFile(int qn, String english, String sentence, String conjecture, SigmaRs.AskResult a, String verdict) {
        Path file = proofDir.resolve("question-" + qn + "-" + LocalDateTime.now().format(STAMP) + ".txt");
        String text = "Question " + qn + ": " + english + "\n"
            + "Read as:     " + sentence + "\n"
            + "Conjecture:  " + conjecture + "\n"
            + "Answer:      " + verdict + (a.bindings().isEmpty() ? "" : "  " + a.bindings()) + "\n"
            + "Prover:      " + sigma.describe() + "\n"
            + "Asked:       " + LocalDateTime.now().withNano(0) + "\n\n"
            + "sigma-rs output:\n\n" + a.transcript() + "\n";
        write(file, text);
        return file;
    }

    private String write(Path file, String text) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, text, StandardCharsets.UTF_8);
            return file.toString();
        } catch (IOException e) {
            return "(could not write " + file + ": " + e.getMessage() + ")";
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

    static void main(String[] args) throws IOException {
        if (args.length < 2) {
            System.err.println("usage: chat GRAMMAR [--name NAME] [--sigma PATH] [--sigma-db DIR] [--sigma-arg ARG]... "
                               + "[--prover NAME] [--prover-timeout S] [--tense ...] [--process-types FILE|none] [--llm SPEC]");
            System.exit(2);
        }
        Path grammarFile = Path.of(args[1]);
        String name = "chat", sigmaExe = "sumo", prover = null, sheetArg = null, llmSpec = null, llmUrl = null;
        String vampirePath = null, vampireOptions = null;
        boolean noVampireQa = false, named = false;
        List<String> sigmaArgs = new ArrayList<>();
        int timeout = 30, candidates = 5;
        Parser.TenseMode tense = Parser.TenseMode.IGNORE;
        Path home = Path.of(System.getProperty("user.home"), ".nl2kif", "chat");
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "--name" -> name = args[++i].replaceAll("[^A-Za-z0-9_-]", "_");
                case "--sigma" -> sigmaExe = args[++i];
                case "--sigma-db" -> { sigmaArgs.add("--db"); sigmaArgs.add(args[++i]); }
                case "--sigma-arg" -> sigmaArgs.add(args[++i]);
                case "--prover" -> prover = args[++i];
                case "--prover-timeout" -> timeout = Integer.parseInt(args[++i]);
                case "--validate-candidates" -> candidates = Integer.parseInt(args[++i]);
                case "--tense" -> tense = Parser.TenseMode.valueOf(args[++i].toUpperCase());
                case "--process-types" -> sheetArg = args[++i];
                case "--llm" -> llmSpec = args[++i];
                case "--llm-url" -> llmUrl = args[++i];
                case "--chat-dir" -> home = Path.of(args[++i]);
                case "--vampire" -> vampirePath = args[++i];
                case "--vampire-options" -> vampireOptions = args[++i];
                case "--no-vampire-qa" -> noVampireQa = true;
                case "--named-individuals" -> named = true;
                default -> { System.err.println("chat: unknown option " + args[i]); System.exit(2); }
            }
        }
        String backend = null;
        try { if (prover != null) backend = SigmaRs.backendName(prover); }
        catch (IllegalArgumentException e) { System.err.println("error: " + e.getMessage()); System.exit(2); }
        Grammar g = Main.loadGrammar(grammarFile);
        // the same .kif files as the grammar: SUMO's in the database, the project's with -f
        SigmaSync.ensureOrExit(sigmaExe, sigmaArgs, g);
        sigmaArgs.addAll(SigmaRs.projectFiles(g, grammarFile));
        SigmaRs sigma = new SigmaRs(sigmaExe, sigmaArgs, backend, timeout);
        String version = sigma.version();
        if (version == null) {
            System.err.println("error: chat mode needs sigma-rs, and '" + sigmaExe + " --version' did not run.\n"
                + "  -> install it (./start.sh does), or give its path with --sigma PATH");
            System.exit(1);
        }
        ProcessTypes pt = Main.loadProcessTypes(sheetArg, grammarFile);
        Parser p = new Parser(g).allowUnknownTerms(true).maxResults(Math.max(candidates, 5)).tenseMode(tense)
                                .processTypes(pt).namedIndividuals(named);
        VampireQa.configure(sigma, vampirePath, vampireOptions, noVampireQa, backend, p);
        Simplifier simplifier = null;
        if (llmSpec != null)
            simplifier = new Simplifier(LlmClient.of(llmSpec, llmUrl, java.time.Duration.ofSeconds(120)), p,
                                        Simplifier.loadPrompt(null, grammarFile));
        Kb kb = new Kb(home.resolve(name + ".kif"));
        Chat chat = new Chat(p, sigma, kb, home.resolve("proofs"), simplifier, timeout, candidates);
        System.err.println("sigma-rs: " + version + " (" + sigma.describe() + ")");
        if (!kb.facts.isEmpty()) {                         // make sure the knowledge base has this chat's statements
            SigmaRs.Output o = sigma.load(kb.file);
            if (!o.ran() || o.exit() != 0)
                System.err.println("warning: could not commit " + kb.file + " to the knowledge base: "
                                   + (o.ran() ? o.stderr().strip() : o.failure()));
        }
        chat.run(Main.STDIN);
    }
}
