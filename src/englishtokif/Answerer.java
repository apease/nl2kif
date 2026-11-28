package englishtokif;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Answers a question from SUMO plus a list of statements, with sigma-rs's
 * prover. The statements are given to the prover for this question only
 * (sigma-rs ask -f FILE), not committed. Used by translate mode (the
 * statements translated in the session) and by the regression tests
 * (a test's "+" statements).
 */
final class Answerer {
    private Answerer() {}

    enum Kind { YES, NO, VALUE, UNKNOWN, TIMEOUT, ERROR }

    /**
     * An answer. text: "yes", "no", the value found (a name, or
     * someone named "Adam"), or "unknown"; detail: the prover's words, or why
     * there is no answer; reading: the statement form of the question that
     * was proved (or the first tried).
     */
    record Answer(Kind kind, String text, String detail, String reading, String conjecture) {
        boolean proved() { return kind == Kind.YES || kind == Kind.NO || kind == Kind.VALUE; }
    }

    /** A question's readings, ready to ask: statement form, body (free answer variable), conjecture. */
    record Ask(String form, String body, String conjecture, String during) {
        Ask(String form, String body, String conjecture) { this(form, body, conjecture, null); }
    }

    /** The readings of a question as asks, best first. */
    static List<Ask> asks(Parser p, Questions.Rewrite rw, List<Questions.Reading> readings) {
        List<Ask> out = new ArrayList<>();
        for (Questions.Reading r : readings)
            out.add(new Ask(r.sentence(), r.result().kif, Questions.conjecture(p, rw, r.result().kif),
                            rw.kind() == Questions.Kind.WHEN ? Questions.whenDuringConjecture(p, r.result().kif) : null));
        return out;
    }

    /** Write statements ({English, KIF} pairs) to a KIF file for the prover. */
    static void writeFacts(Path file, List<String[]> facts) throws IOException {
        StringBuilder sb = new StringBuilder("; statements for nl2kif's questions\n");
        for (String[] st : facts) sb.append("; ").append(st[0].replace("\n", " ")).append('\n').append(st[1]).append('\n');
        Files.writeString(file, sb.toString());
    }

    /**
     * Ask each reading in turn until one is proved; a yes/no question that is
     * not proved is also asked the other way round. An answer the statements
     * describe without naming as a constant (?ADAM with (names "Adam" ?ADAM))
     * is asked again for its name.
     */
    static Answer answer(SigmaRs sigma, Questions.Rewrite rw, List<Ask> asks, List<String[]> facts, Path factsFile,
                         int timeout, PrintWriter log) {
        List<Path> extra = factsFile == null ? List.of() : List.of(factsFile);
        boolean timedOut = false;
        String lastDetail = "no reading to ask";
        for (Ask q : asks) {
            if (q.during() != null) {                 // "when": the time it was during, and what kind of time that is
                SigmaRs.AskResult d;
                try (Progress.Task t = Progress.start("asking the prover when (up to " + timeout + " s)")) {
                    d = sigma.ask(q.during(), timeout, extra);
                }
                if (log != null) log.println("   prover, \"" + q.form() + "\", when: " + d.detail() + (d.bindings().isEmpty() ? "" : " " + d.bindings()));
                if (d.answer() == SigmaRs.Answer.PROVED) {
                    String cls = valueOf(d.bindings(), "CLASS"), when = valueOf(d.bindings(), "WHEN");
                    if (cls != null) return new Answer(Kind.VALUE, "during " + cls, d.detail(), q.form(), q.during());
                    if (when != null && !SKOLEM.matcher(when).matches())
                        return new Answer(Kind.VALUE, "during " + when, d.detail(), q.form(), q.during());
                }
                timedOut |= d.answer() == SigmaRs.Answer.TIMEOUT;
            }
            SigmaRs.AskResult a;
            try (Progress.Task t = Progress.start("asking the prover (up to " + timeout + " s)")) {
                a = sigma.ask(q.conjecture(), timeout, extra);
            }
            if (log != null) {
                log.println("   prover, \"" + q.form() + "\": " + a.detail() + (a.bindings().isEmpty() ? "" : " " + a.bindings()));
                log.println(a.transcript().strip().indent(6).stripTrailing());
            }
            lastDetail = a.detail();
            switch (a.answer()) {
                case PROVED -> {
                    if (rw.kind() == Questions.Kind.YES_NO) return new Answer(Kind.YES, "yes", a.detail(), q.form(), q.conjecture());
                    if (log != null)
                        for (VampireQa.Skolem sk : a.skolems().values())
                            log.println("   " + sk.symbol() + ": " + sk.describe() + (sk.variable() == null ? "" : ", " + sk.variable())
                                        + " of " + (sk.source() == null ? "?" : sk.source()) + "; in " + sk.atoms());
                    String named = a.skolems().isEmpty() ? nameOfSkolem(sigma, rw, q.body(), a.bindings(), extra, timeout, log) : null;
                    if (named != null) return new Answer(Kind.VALUE, named, a.detail(), q.form(), q.conjecture());
                    if (a.bindings().isEmpty())
                        return new Answer(Kind.VALUE, rw.kind() == Questions.Kind.WHEN ? "it did happen, but the prover did not say when"
                                                       : "something fits, but the prover did not say what",
                                          a.detail(), q.form(), q.conjecture());
                    return new Answer(Kind.VALUE, bindings(a.bindings(), rw.variable(), facts, a.skolems()), a.detail(), q.form(), q.conjecture());
                }
                case TIMEOUT -> timedOut = true;
                case ERROR, INPUT_ERROR -> {
                    return new Answer(Kind.ERROR, "unknown", "the prover could not run: " + a.detail(), q.form(), q.conjecture());
                }
                default -> { }
            }
        }
        if (rw.kind() == Questions.Kind.YES_NO && !asks.isEmpty()) {
            Ask q = asks.get(0);
            String opposite = "(not " + q.body() + ")";
            SigmaRs.AskResult neg;
            try (Progress.Task t = Progress.start("asking the prover whether the opposite holds")) {
                neg = sigma.ask(opposite, timeout, extra);
            }
            if (log != null) log.println("   prover, the opposite: " + neg.detail());
            if (neg.answer() == SigmaRs.Answer.PROVED) return new Answer(Kind.NO, "no", neg.detail(), q.form(), opposite);
            timedOut |= neg.answer() == SigmaRs.Answer.TIMEOUT;
        }
        String first = asks.isEmpty() ? null : asks.get(0).form(), conj = asks.isEmpty() ? null : asks.get(0).conjecture();
        return timedOut ? new Answer(Kind.TIMEOUT, "unknown", "the prover ran out of time after " + timeout + " s", first, conj)
                        : new Answer(Kind.UNKNOWN, "unknown", "the prover found no proof (" + lastDetail + ")", first, conj);
    }

    private static final Pattern SKOLEM = Pattern.compile("(?i)e?sk\\w*|\\$\\w+");

    /** An unnamed answer's name, asked for with (names ?NAME VAR); null if it is not a Skolem constant or has none. */
    private static String nameOfSkolem(SigmaRs sigma, Questions.Rewrite rw, String body, Map<String, String> bindings,
                                       List<Path> extra, int timeout, PrintWriter log) {
        String var = rw.variable();
        if (rw.kind() != Questions.Kind.WH || var == null) return null;
        String value = mainValue(bindings, var);
        if (value == null || !SKOLEM.matcher(value).matches()) return null;
        String c = "(exists (" + var + " ?NAME) (and " + body + " (names ?NAME " + var + ")))";
        SigmaRs.AskResult a;
        try (Progress.Task t = Progress.start("asking the prover for its name")) { a = sigma.ask(c, timeout, extra); }
        if (log != null) log.println("   prover, its name: " + a.detail() + (a.bindings().isEmpty() ? "" : " " + a.bindings()));
        if (a.answer() != SigmaRs.Answer.PROVED) return null;
        String name = mainValue(a.bindings(), "?NAME");
        return name == null ? null : "someone named " + name;
    }

    /** The binding of exactly this variable (named with or without "?"), or null. */
    private static String valueOf(Map<String, String> bindings, String var) {
        for (Map.Entry<String, String> b : bindings.entrySet())
            if (b.getKey().replace("?", "").equalsIgnoreCase(var)) return b.getValue();
        return null;
    }

    private static String mainValue(Map<String, String> bindings, String var) {
        for (Map.Entry<String, String> b : bindings.entrySet())
            if (b.getKey().replace("?", "").equalsIgnoreCase(var.replace("?", ""))) return b.getValue();
        return bindings.size() == 1 ? bindings.values().iterator().next() : null;
    }

    /** The answer's bindings, with names from (names "..." X) in the statements; Skolem constants as unnamed. */
    static String bindings(Map<String, String> bindings, String variable, List<String[]> facts) {
        return bindings(bindings, variable, facts, Map.of());
    }

    /**
     * The answer's bindings in words. A Skolem constant from Vampire's proof is
     * described by its type and name ("an unnamed June", someone named "Adam"),
     * with the statement it came from when one of the given statements matches.
     */
    static String bindings(Map<String, String> bindings, String variable, List<String[]> facts,
                           Map<String, VampireQa.Skolem> skolems) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, String> b : bindings.entrySet()) {
            String value = b.getValue(), name = null;
            VampireQa.Skolem sk = skolems.get(value);
            if (sk != null) {
                String from = statementOf(sk, facts);
                String shown = sk.describe() + (from == null ? "" : " (from \"" + from + "\")");
                boolean main = variable != null && b.getKey().replace("?", "").equalsIgnoreCase(variable.replace("?", ""));
                if (main || bindings.size() == 1) parts.add(0, shown); else parts.add(b.getKey() + " = " + shown);
                continue;
            }
            Pattern np = Pattern.compile("\\(names \"([^\"]*)\" " + Pattern.quote(value) + "\\)");
            for (String[] st : facts) { Matcher m = np.matcher(st[1]); if (m.find()) { name = m.group(1); break; } }
            String shown = name == null ? value : name.replace(" ", "").equals(value) ? name : name + " (" + value + ")";
            if (name == null && SKOLEM.matcher(value).matches()) shown = "something not named (the prover's " + value + ")";
            boolean main = variable != null && b.getKey().replace("?", "").equalsIgnoreCase(variable.replace("?", ""));
            if (main || bindings.size() == 1) parts.add(0, shown);
            else parts.add(b.getKey() + " = " + shown);
        }
        return String.join(", ", parts);
    }

    /**
     * The statement a Skolem constant came from: the one whose translation has
     * the variable it replaced, with the same type, or else all its relations.
     */
    static String statementOf(VampireQa.Skolem sk, List<String[]> facts) {
        if (sk.variable() == null) return null;
        Pattern var = Pattern.compile(Pattern.quote(sk.variable()) + "(?![\\w-])");
        String best = null;
        for (String[] f : facts) {
            if (!var.matcher(f[1]).find()) continue;
            if (sk.type() != null && f[1].contains("(instance " + sk.variable() + " " + sk.type() + ")")) return f[0];
            boolean all = true;
            for (String atom : sk.atoms()) {
                String rel = atom.replaceFirst("^\\((\\S+).*", "$1");
                all &= f[1].contains("(" + rel + " ");
            }
            if (all && best == null) best = f[0];
        }
        return best;
    }

    /** Answers compared loosely: case, quotes, a final full stop and spacing don't matter. */
    static boolean sameAnswer(String expected, String got) {
        return norm(expected).equals(norm(got));
    }

    private static String norm(String s) {
        return s.replaceFirst("\\s*\\(from [^()]*\\)\\s*$", "")              // where an unnamed answer came from
                .toLowerCase().replace("\"", "").replaceAll("[.!]+$", "").replaceAll("\\s+", " ").strip();
    }
}
