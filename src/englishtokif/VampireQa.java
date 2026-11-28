package englishtokif;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Question answering with Vampire's answer literals. sigma-rs writes the
 * question as a TPTP problem (sumo ask CONJECTURE -k FILE, with SUMO and any
 * statement files); Vampire is run on it with --question_answering
 * answer_literal, and its answer line
 * <pre>% SZS answers Tuple [[s__Scotland]|_] for PROBLEM</pre>
 * (or [[X->s__Scotland]|_]) gives the bindings of the conjecture's outermost
 * existential variables, in order.
 *
 * An answer that is a Skolem constant or function (sK0, sK3(s__Adam)) is
 * something the axioms say exists without naming it. Its meaning is found in
 * the proof (--proof tptp): the skolemisation step that introduced the symbol
 * (inference(skolemisation,[...,new_symbols(skolem,[sK0])],[PREMISE])), the
 * statement it came from (the input formula the premise descends from), the
 * variable it replaced there, and the atoms it appears in. Its type is the
 * class of an (instance sK0 C) atom, else the most specific of the argument
 * types SUMO's domain declarations give for the positions it fills.
 */
final class VampireQa {

    /** What the proof says about a Skolem symbol. */
    record Skolem(String symbol, String type, String name, String variable, String source, List<String> atoms) {
        /** In words: someone named "Adam", an unnamed June, something unnamed. */
        String describe() {
            String t = type == null ? null : type;
            if (name != null) return (t == null || t.equals("Human") ? "someone" : article(t) + " " + t) + " named \"" + name + "\"";
            if (t != null) return "an unnamed " + t;
            return "something unnamed";
        }

        private static String article(String t) { return "AEIOU".indexOf(Character.toUpperCase(t.charAt(0))) >= 0 ? "an" : "a"; }
    }

    /** The outcome: the usual ask result, and what each Skolem answer stands for. */
    record Result(SigmaRs.AskResult ask, Map<String, Skolem> skolems) {}

    /** Argument types: SUMO's domain declarations and subclass relation (from the parser's taxonomy). */
    interface Types {
        String domain(String relation, int arg);
        boolean isSubclass(String sub, String sup);
    }

    private final String vampire;
    private final List<String> options;
    private final Types types;

    /**
     * @param vampire  the Vampire binary
     * @param options  Vampire options; --question_answering answer_literal by default. -t and
     *                 --proof tptp are added unless given.
     */
    VampireQa(String vampire, List<String> options, Types types) {
        this.vampire = vampire;
        this.options = List.copyOf(options);
        this.types = types;
    }

    static final List<String> DEFAULT_OPTIONS = List.of("--question_answering", "answer_literal");

    /**
     * Set up question answering for sigma-rs's asks, unless turned off or the
     * prover chosen is not Vampire: the Vampire binary given, else "vampire" on
     * the PATH, else ~/.sigmakee/bin/vampire. Says what it did on stderr. Null: off.
     */
    static VampireQa configure(SigmaRs sigma, String vampirePath, String optionString, boolean off, String backend,
                               Parser parser) {
        if (off) return null;
        if (backend != null && !backend.equals("subprocess")) {
            System.err.println("note: question answering with answer literals needs Vampire; the " + backend
                               + " prover is used for questions as before");
            return null;
        }
        List<String> opts = optionString == null ? DEFAULT_OPTIONS
                          : Arrays.asList(optionString.strip().split("\\s+"));
        List<String> candidates = new ArrayList<>();
        if (vampirePath != null) candidates.add(vampirePath);
        else {
            candidates.add("vampire");
            candidates.add(Path.of(System.getProperty("user.home"), ".sigmakee", "bin", "vampire").toString());
        }
        for (String c : candidates) {
            VampireQa qa = new VampireQa(c, opts, parser.types());
            String v = qa.version(sigma);
            if (v != null) {
                sigma.questionAnswering(qa);
                System.err.println("questions: " + v + " with " + String.join(" ", opts) + " (" + c + ")");
                return qa;
            }
        }
        System.err.println("note: Vampire " + (vampirePath != null ? "(" + vampirePath + ") " : "")
                           + "did not run, so questions are asked through sigma-rs's ask without answer literals"
                           + (vampirePath == null ? " (put vampire on the PATH, or give --vampire PATH)" : ""));
        return null;
    }

    String describe() { return vampire + " " + String.join(" ", options); }

    /** Vampire's version line, or null if it does not run. */
    String version(SigmaRs sigma) {
        SigmaRs.Output o = sigma.exec(new ArrayList<>(List.of(vampire, "--version")), 30);
        return o.ran() && o.exit() == 0 && !o.stdout().isBlank() ? o.stdout().strip().split("\\R")[0] : null;
    }

    /** Ask one conjecture: the problem from sigma-rs, the proof search by Vampire. */
    Result ask(SigmaRs sigma, String conjecture, int timeout, List<Path> extraFiles) {
        Path problem;
        try {
            problem = sigma.writeProblem(conjecture, timeout, extraFiles);
        } catch (IOException e) {
            return new Result(new SigmaRs.AskResult(SigmaRs.Answer.ERROR, Map.of(), "", e.getMessage()), Map.of());
        }
        try {
            List<String> cmd = new ArrayList<>(List.of(vampire));
            cmd.addAll(options);
            if (!options.contains("-t") && !options.contains("--time_limit")) cmd.addAll(List.of("-t", Integer.toString(timeout)));
            if (!options.contains("--proof") && !options.contains("-p")) cmd.addAll(List.of("--proof", "tptp"));
            cmd.add(problem.toString());
            SigmaRs.Output o = sigma.exec(cmd, timeout + 60);
            if (!o.ran()) return new Result(new SigmaRs.AskResult(SigmaRs.Answer.ERROR, Map.of(), "",
                                                                  "cannot run Vampire (" + vampire + "): " + o.failure()), Map.of());
            return parse(conjecture, o.stdout() + (o.stderr().isBlank() ? "" : "\n" + o.stderr()));
        } finally {
            try { Files.deleteIfExists(problem); } catch (IOException ignored) {}
        }
    }

    // ------------------------------------------------------------------ Vampire's output

    private static final Pattern STATUS = Pattern.compile("^% SZS status (\\w+)", Pattern.MULTILINE);
    private static final Pattern ANSWERS = Pattern.compile("^% SZS answers Tuple \\[(.*)\\] for ", Pattern.MULTILINE);
    static final Pattern SKOLEM = Pattern.compile("^sK\\d+(?:\\(.*\\))?$|^\\$?sk\\w*$");

    Result parse(String conjecture, String output) {
        Matcher sm = STATUS.matcher(output);
        String status = sm.find() ? sm.group(1) : null;
        SigmaRs.Answer a = status == null ? (output.contains("Time limit reached") ? SigmaRs.Answer.TIMEOUT : SigmaRs.Answer.ERROR)
                         : switch (status) {
                               case "Theorem", "Unsatisfiable", "ContradictoryAxioms" -> SigmaRs.Answer.PROVED;
                               case "CounterSatisfiable", "Satisfiable" -> SigmaRs.Answer.DISPROVED;
                               case "Timeout", "ResourceOut" -> SigmaRs.Answer.TIMEOUT;
                               case "InputError", "SyntaxError", "TypeError" -> SigmaRs.Answer.INPUT_ERROR;
                               default -> SigmaRs.Answer.UNKNOWN;     // GaveUp, Incomplete, Unknown
                           };
        String detail = status != null ? status : firstLines(output, 3);
        Map<String, String> bindings = new LinkedHashMap<>();
        Map<String, Skolem> skolems = new LinkedHashMap<>();
        Matcher am = ANSWERS.matcher(output);
        if (a == SigmaRs.Answer.PROVED && am.find()) {
            List<String> vars = outerVariables(conjecture);
            List<String> tuple = firstTuple(am.group(1));
            Proof proof = Proof.read(output);
            for (int i = 0; i < tuple.size(); i++) {
                String entry = tuple.get(i), var = i < vars.size() ? vars.get(i) : null, value = entry;
                int arrow = topLevelArrow(entry);
                if (arrow >= 0) {                                // X->value: the variable is named
                    String named = "?" + entry.substring(0, arrow).strip().replaceFirst("^V__", "");
                    for (String cv : vars) if (cv.equalsIgnoreCase(named)) named = cv;
                    if (vars.contains(named) || var == null) var = named;    // Vampire's own X0: by position
                    value = entry.substring(arrow + 2).strip();
                }
                if (var == null || value.equals("_") || value.isEmpty()) continue;
                String v = value.strip();
                if (SKOLEM.matcher(v).matches()) {
                    Skolem s = proof.skolem(v, types);
                    skolems.put(v, s);
                    bindings.put(var, v);
                } else bindings.put(var, kif(v));
            }
            detail += ", answer " + am.group(0).replaceFirst("^% SZS answers ", "").replaceFirst(" for .*$", "");
        } else if (a == SigmaRs.Answer.PROVED) detail += " (no answer tuple: is --question_answering answer_literal set?)";
        return new Result(new SigmaRs.AskResult(a, bindings, output, detail), skolems);
    }

    /** The conjecture's outermost existential variables, in order: (exists (?A) (exists (?B ?C) ...)) -> ?A ?B ?C. */
    static List<String> outerVariables(String conjecture) {
        List<String> out = new ArrayList<>();
        Object t;
        try { t = KifCompare.parse(conjecture); } catch (RuntimeException e) { return out; }
        while (t instanceof List<?> l && l.size() == 3 && "exists".equals(l.get(0)) && l.get(1) instanceof List<?> vs) {
            for (Object v : vs) out.add(v.toString());
            t = l.get(2);
        }
        return out;
    }

    /** The first answer tuple of "[a,b]|_" or "[a,b],[c,d]" (or "∀X0.[X->X0]|_"). */
    static List<String> firstTuple(String s) {
        String t = s.strip();
        int open = t.indexOf('[');
        if (open < 0) return List.of();
        int depth = 0, end = -1;
        for (int i = open; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '[' || c == '(') depth++;
            else if (c == ']' || c == ')') { depth--; if (depth == 0) { end = i; break; } }
        }
        if (end < 0) return List.of();
        return splitTop(t.substring(open + 1, end));
    }

    private static List<String> splitTop(String s) {
        List<String> out = new ArrayList<>();
        int depth = 0, start = 0;
        boolean sq = false, dq = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'' && !dq) sq = !sq;
            else if (c == '"' && !sq) dq = !dq;
            else if (sq || dq) continue;
            else if (c == '(' || c == '[') depth++;
            else if (c == ')' || c == ']') depth--;
            else if (c == ',' && depth == 0) { out.add(s.substring(start, i).strip()); start = i + 1; }
        }
        if (start < s.length() || !out.isEmpty()) out.add(s.substring(start).strip());
        return out;
    }

    private static int topLevelArrow(String s) {
        int depth = 0;
        for (int i = 0; i + 1 < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(' || c == '[') depth++;
            else if (c == ')' || c == ']') depth--;
            else if (depth == 0 && c == '-' && s.charAt(i + 1) == '>') return i;
        }
        return -1;
    }

    // ------------------------------------------------------------------ TPTP terms back to KIF

    /** A TPTP term as KIF: s__Scotland -> Scotland, s__MonthFn(s__June,...) -> (MonthFn June ...), V__X -> ?X. */
    static String kif(String tptp) {
        Term t = Term.parse(tptp);
        return t == null ? symbol(tptp.strip()) : t.kif();
    }

    /** A TPTP symbol as a SUMO one: the s__ prefix, and the __m suffix of a relation used as a term, removed. */
    static String symbol(String s) {
        if (s.startsWith("'") && s.endsWith("'") && s.length() > 1) s = s.substring(1, s.length() - 1);
        if (s.startsWith("V__")) return "?" + s.substring(3);
        if (s.startsWith("s__")) s = s.substring(3);
        if (s.endsWith("__m")) s = s.substring(0, s.length() - 3);
        return s;
    }

    /** A parsed TPTP term or atom: a name and arguments. */
    record Term(String name, List<Term> args) {
        String kif() {
            if (args.isEmpty()) return name.startsWith("\"") ? name : symbol(name);
            StringBuilder sb = new StringBuilder("(").append(symbol(name));
            for (Term a : args) sb.append(' ').append(a.kif());
            return sb.append(')').toString();
        }

        static Term parse(String s) {
            int[] pos = {0};
            Term t = term(s, pos);
            return t;
        }

        /** Every application (atom or function term) in a TPTP formula, with its arguments. */
        static List<Term> applications(String formula) {
            List<Term> out = new ArrayList<>();
            int[] pos = {0};
            while (pos[0] < formula.length()) {
                char c = formula.charAt(pos[0]);
                if (Character.isLetter(c) || c == '$') {
                    Term t = term(formula, pos);
                    if (t != null) collect(t, out);
                } else if (c == '\'' || c == '"') {
                    term(formula, pos);
                } else pos[0]++;
            }
            return out;
        }

        private static void collect(Term t, List<Term> out) {
            if (t.args.isEmpty()) return;
            out.add(t);
            for (Term a : t.args) collect(a, out);
        }

        private static Term term(String s, int[] pos) {
            skip(s, pos);
            if (pos[0] >= s.length()) return null;
            int start = pos[0];
            char c = s.charAt(start);
            if (c == '\'' || c == '"') {
                int e = s.indexOf(c, start + 1);
                while (e > 0 && s.charAt(e - 1) == '\\') e = s.indexOf(c, e + 1);
                pos[0] = e < 0 ? s.length() : e + 1;
                return new Term(s.substring(start, pos[0]), List.of());
            }
            while (pos[0] < s.length() && (Character.isLetterOrDigit(s.charAt(pos[0])) || "_$.-".indexOf(s.charAt(pos[0])) >= 0)) pos[0]++;
            if (pos[0] == start) { pos[0]++; return null; }
            String name = s.substring(start, pos[0]);
            skip(s, pos);
            List<Term> args = new ArrayList<>();
            if (pos[0] < s.length() && s.charAt(pos[0]) == '(') {
                pos[0]++;
                while (pos[0] < s.length()) {
                    Term a = term(s, pos);
                    if (a != null) args.add(a);
                    skip(s, pos);
                    if (pos[0] >= s.length()) break;
                    char d = s.charAt(pos[0]);
                    pos[0]++;
                    if (d == ')') break;
                    if (d != ',') { // not a term list (a formula in parentheses): give up on this one
                        return new Term(name, List.of());
                    }
                }
            }
            return new Term(name, args);
        }

        private static void skip(String s, int[] pos) {
            while (pos[0] < s.length() && Character.isWhitespace(s.charAt(pos[0]))) pos[0]++;
        }

        String raw() {
            if (args.isEmpty()) return name;
            StringBuilder sb = new StringBuilder(name).append('(');
            for (int i = 0; i < args.size(); i++) sb.append(i > 0 ? "," : "").append(args.get(i).raw());
            return sb.append(')').toString();
        }
    }

    // ------------------------------------------------------------------ the proof

    /** A TSTP proof: its steps by name. */
    static final class Proof {
        record Step(String id, String role, String formula, String inference, List<String> parents, List<String> newSymbols, String source) {}

        final Map<String, Step> steps = new LinkedHashMap<>();
        private static final Pattern NEW_SYMBOLS = Pattern.compile("new_symbols\\(skolem,\\[([^\\]]*)\\]\\)");

        static Proof read(String output) {
            Proof p = new Proof();
            int start = output.indexOf("% SZS output start");
            String text = start < 0 ? output : output.substring(start);
            // fof(NAME,ROLE,FORMULA,ANNOTATION). possibly over several lines
            StringBuilder cur = null;
            for (String line : text.split("\\R")) {
                String l = line.strip();
                if (cur == null && (l.startsWith("fof(") || l.startsWith("tff(") || l.startsWith("cnf("))) cur = new StringBuilder();
                if (cur == null) continue;
                cur.append(l).append(' ');
                if (l.endsWith(").")) { p.add(cur.toString().strip()); cur = null; }
            }
            return p;
        }

        private void add(String fof) {
            String body = fof.substring(4, fof.length() - 2);            // inside fof( ... ).
            List<String> parts = splitTop(body);
            if (parts.size() < 3) return;
            String id = parts.get(0), role = parts.get(1), formula = parts.get(2);
            String annotation = parts.size() > 3 ? String.join(",", parts.subList(3, parts.size())) : "";
            String inference = null, source = null;
            List<String> parents = new ArrayList<>(), symbols = new ArrayList<>();
            if (annotation.startsWith("inference(")) {
                List<String> inf = splitTop(annotation.substring("inference(".length(), annotation.lastIndexOf(')')));
                inference = inf.isEmpty() ? null : inf.get(0);
                if (inf.size() >= 3) {
                    String ps = inf.get(inf.size() - 1);
                    for (String q : splitTop(ps.replaceAll("^\\[|\\]$", ""))) if (!q.isBlank()) parents.add(q.strip());
                }
                Matcher m = NEW_SYMBOLS.matcher(annotation);
                while (m.find()) for (String x : m.group(1).split(",")) if (!x.isBlank()) symbols.add(x.strip());
            } else if (annotation.startsWith("file(")) {
                List<String> f = splitTop(annotation.substring("file(".length(), annotation.lastIndexOf(')')));
                source = f.size() > 1 ? f.get(1) : null;
            }
            steps.put(id, new Step(id, role, formula, inference, parents, symbols, source));
        }

        /** The step that introduced the symbol: one that names it as a new Skolem symbol, else its first skolemisation step. */
        Step introducing(String symbol) {
            for (Step s : steps.values()) if (s.newSymbols().contains(symbol)) return s;
            for (Step s : steps.values())
                if (s.inference() != null && s.inference().startsWith("skolem") && mentions(s.formula(), symbol)) return s;
            for (Step s : steps.values()) if (mentions(s.formula(), symbol)) return s;
            return null;
        }

        /** The input formula a step descends from (an axiom, hypothesis or conjecture), following first parents. */
        Step input(Step s) {
            Set<String> seen = new HashSet<>();
            Deque<Step> todo = new ArrayDeque<>(List.of(s));
            while (!todo.isEmpty()) {
                Step x = todo.poll();
                if (!seen.add(x.id())) continue;
                if (x.inference() == null && !x.role().equals("plain")) return x;
                for (String p : x.parents()) { Step ps = steps.get(p); if (ps != null) todo.add(ps); }
            }
            return null;
        }

        private static boolean mentions(String formula, String symbol) {
            return Pattern.compile("(?<![\\w$])" + Pattern.quote(symbol) + "(?![\\w])").matcher(formula).find();
        }

        /** What the proof says about a Skolem answer. */
        Skolem skolem(String value, Types types) {
            String symbol = value.contains("(") ? value.substring(0, value.indexOf('(')) : value;
            Step intro = introducing(symbol);
            if (intro == null) return new Skolem(symbol, null, null, null, null, List.of());
            List<String> atoms = new ArrayList<>();
            Set<String> classes = new LinkedHashSet<>(), domains = new LinkedHashSet<>();
            String name = null;
            for (Term app : Term.applications(intro.formula())) {
                for (int k = 0; k < app.args().size(); k++) {
                    if (!app.args().get(k).name().equals(symbol)) continue;
                    String rel = symbol(app.name());
                    atoms.add(app.kif().replace(app.args().get(k).kif(), symbol));
                    List<Term> args = app.args();
                    if ((rel.equals("instance")) && k == 0 && args.size() == 2 && args.get(1).args().isEmpty())
                        classes.add(symbol(args.get(1).name()));
                    else if (rel.equals("names") && k == 1 && args.get(0).name().startsWith("\""))
                        name = args.get(0).name().substring(1, args.get(0).name().length() - 1);
                    else if (types != null) {
                        String d = types.domain(rel, k + 1);
                        if (d != null) domains.add(d);
                    }
                }
            }
            String type = mostSpecific(classes, types);
            if (type == null) type = mostSpecific(domains, types);
            // the statement it came from, and the variable it replaced there
            Step in = input(intro);
            String source = in == null ? null : kifFormula(in.formula());
            String variable = in == null ? null : replacedVariable(intro.formula(), in.formula(), symbol);
            return new Skolem(symbol, type, name, variable, source, atoms);
        }

        /** The variable of the input formula in the place of the symbol: the same atom with a variable there. */
        private static String replacedVariable(String withSymbol, String original, String symbol) {
            List<Term> orig = Term.applications(original);
            for (Term app : Term.applications(withSymbol))
                for (int k = 0; k < app.args().size(); k++) {
                    if (!app.args().get(k).name().equals(symbol)) continue;
                    for (Term o : orig) {
                        if (!o.name().equals(app.name()) || o.args().size() != app.args().size()) continue;
                        Term ov = o.args().get(k);
                        if (!ov.args().isEmpty() || !(ov.name().startsWith("V__") || Character.isUpperCase(ov.name().charAt(0))
                                                      && !ov.name().startsWith("s__"))) continue;
                        boolean rest = true;
                        for (int j = 0; j < o.args().size() && rest; j++)
                            if (j != k && !o.args().get(j).raw().equals(app.args().get(j).raw())
                                && !(o.args().get(j).args().isEmpty() && o.args().get(j).name().startsWith("V__"))) rest = false;
                        if (rest) return symbol(ov.name()).startsWith("?") ? symbol(ov.name()) : "?" + ov.name();
                    }
                }
            return null;
        }
    }

    /** The most specific of some classes (one that is a subclass of all the others, else the first). */
    static String mostSpecific(Collection<String> classes, Types types) {
        String best = null;
        for (String c : classes) {
            if (best == null) { best = c; continue; }
            if (types != null && types.isSubclass(c, best)) best = c;
        }
        return best;
    }

    /** A TPTP formula, readably: its atoms as KIF, connectives as they are. */
    static String kifFormula(String tptp) {
        StringBuilder sb = new StringBuilder();
        int[] pos = {0};
        while (pos[0] < tptp.length()) {
            char c = tptp.charAt(pos[0]);
            if (Character.isLetter(c) || c == '\'' || c == '"') {
                int start = pos[0];
                Term t = Term.term(tptp, pos);
                sb.append(t == null ? tptp.substring(start, pos[0]) : t.kif());
            } else { sb.append(c); pos[0]++; }
        }
        return sb.toString().replaceAll("\\s+", " ").strip();
    }

    private static String firstLines(String s, int n) {
        String[] ls = s.strip().split("\\R");
        return String.join(" / ", Arrays.asList(ls).subList(0, Math.min(n, ls.length)));
    }
}
