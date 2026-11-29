package englishtokif;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Question answering with the answer literals of the Vampire theorem prover. sigma-rs
 * writes the question as a TPTP problem (sumo ask CONJECTURE -k FILE, with SUMO and any
 * statement files); Vampire is run on it with --question_answering answer_literal, and
 * its answer line
 * <pre>% SZS answers Tuple [[s__Scotland]|_] for PROBLEM</pre>
 * (or [[X-&gt;s__Scotland]|_]) gives the values of the conjecture's outermost existentially
 * quantified variables, in order.
 *
 * An answer that is a Skolem constant or function (sK0, sK3(s__Adam)) is something the
 * axioms say exists without naming it. Its meaning is found in the proof (--proof tptp):
 * the skolemisation step that introduced the symbol
 * (inference(skolemisation,[...,new_symbols(skolem,[sK0])],[PREMISE])), the statement it
 * came from (the input formula the premise descends from), the variable it replaced there,
 * and the atomic formulas it appears in. Its type is the class of an (instance sK0 C)
 * atomic formula, else the most specific of the argument types that SUMO's domain
 * statements give for the positions it fills.
 *
 * Major methods: {@link #configure} (sets a {@link SigmaRs} client to ask through Vampire),
 * {@link #ask} and {@link #parse}. Used by {@link SigmaRs#ask}; its {@link Skolem}s are
 * described by {@link Answerer} and {@link Chat}.
 */
final class VampireQa {

    /**
     * What the proof says about a Skolem symbol: the symbol, its class, its name (from a names
     * statement), the variable it replaced, the statement it came from, and the atomic
     * formulas it appears in.
     */
    record Skolem(String symbol, String type, String name, String variable, String source, List<String> atoms) {
        //=======================================
        /**
         * Describe the Skolem constant in words: someone named "Adam", an unnamed June, something
         * unnamed.
         *
         * @return the description
         */
        String describe() {
            if (name != null) return (type == null || type.equals("Human") ? "someone" : article(type) + " " + type) + " named \"" + name + "\"";
            if (type != null) return "an unnamed " + type;
            return "something unnamed";
        }

        //=======================================
        /**
         * The indefinite article of a word.
         *
         * @param text the word
         * @return "an" before a vowel, else "a"
         */
        private static String article(String text) { return "AEIOU".indexOf(Character.toUpperCase(text.charAt(0))) >= 0 ? "an" : "a"; }
    }

    /**
     * The outcome of a question: the usual answer of {@link SigmaRs#ask}, and what each Skolem
     * answer stands for.
     */
    record Result(SigmaRs.AskResult ask, Map<String, Skolem> skolems) {}

    /**
     * The argument types needed to type a Skolem constant: SUMO's domain statements and the
     * subclass relation (from the parser's taxonomy).
     */
    interface Types {
        //=======================================
        /**
         * The domain of an argument of a relation.
         *
         * @param relation the relation
         * @param arg the argument number, from 1
         * @return the class, or null
         */
        String domain(String relation, int arg);

        //=======================================
        /**
         * Decide whether one class is under another.
         *
         * @param sub the class
         * @param sup the possible superclass
         * @return true if it is
         */
        boolean isSubclass(String sub, String sup);
    }

    private final String vampire;
    private final List<String> options;
    private final Types types;

    //=======================================
    /**
     * Make a question answering setup.
     *
     * @param vampire the Vampire program
     * @param options Vampire's options (by default --question_answering answer_literal); -t
     *        and --proof tptp are added unless given
     * @param types the argument types (null: Skolem constants are typed only by their
     *        instance statements)
     */
    VampireQa(String vampire, List<String> options, Types types) {
        this.vampire = vampire;
        this.options = List.copyOf(options);
        this.types = types;
    }

    static final List<String> DEFAULT_OPTIONS = List.of("--question_answering", "answer_literal");

    //=======================================
    /**
     * Set up question answering for a sigma-rs client, unless it is turned off or the prover
     * chosen is not Vampire: the Vampire program given, else "vampire" on the PATH, else
     * ~/.sigmakee/bin/vampire, whichever runs first. Side effects: sets the client to ask
     * through Vampire; says what it did on standard error.
     *
     * @param sigma the sigma-rs client
     * @param vampirePath the Vampire program given by the user, or null
     * @param optionString Vampire's options as one string, or null for the default
     * @param off whether question answering is turned off
     * @param backend the prover chosen for sigma-rs, or null
     * @param parser the parser, whose taxonomy types Skolem constants
     * @return the setup, or null if it is off or Vampire does not run
     */
    static VampireQa configure(SigmaRs sigma, String vampirePath, String optionString, boolean off, String backend,
                               Parser parser) {
        if (off) return null;
        if (backend != null && !backend.equals("subprocess")) {
            System.err.println("note: question answering with answer literals needs Vampire; the " + backend
                               + " prover is used for questions as before");
            return null;
        }
        List<String> optionList = optionString == null ? DEFAULT_OPTIONS
                                : Arrays.asList(optionString.strip().split("\\s+"));
        List<String> candidates = new ArrayList<>();
        if (vampirePath != null) candidates.add(vampirePath);
        else {
            candidates.add("vampire");
            candidates.add(Path.of(System.getProperty("user.home"), ".sigmakee", "bin", "vampire").toString());
        }
        for (String candidate : candidates) {
            VampireQa qa = new VampireQa(candidate, optionList, parser.types());
            String value = qa.version(sigma);
            if (value != null) {
                sigma.questionAnswering(qa);
                System.err.println("questions: " + value + " with " + String.join(" ", optionList) + " (" + candidate + ")");
                return qa;
            }
        }
        System.err.println("note: Vampire " + (vampirePath != null ? "(" + vampirePath + ") " : "")
                           + "did not run, so questions are asked through sigma-rs's ask without answer literals"
                           + (vampirePath == null ? " (put vampire on the PATH, or give --vampire PATH)" : ""));
        return null;
    }

    //=======================================
    /**
     * Describe the setup, for messages.
     *
     * @return the program and its options
     */
    String describe() { return vampire + " " + String.join(" ", options); }

    //=======================================
    /**
     * Ask Vampire for its version. Side effect: runs Vampire.
     *
     * @param sigma the sigma-rs client, which runs the command
     * @return its first version line, or null if it does not run
     */
    String version(SigmaRs sigma) {
        SigmaRs.Output output = sigma.exec(new ArrayList<>(List.of(vampire, "--version")), 30);
        return output.ran() && output.exit() == 0 && !output.stdout().isBlank() ? output.stdout().strip().split("\\R")[0] : null;
    }

    //=======================================
    /**
     * Ask one conjecture: the problem written by sigma-rs, the proof searched for by Vampire.
     * Side effects: runs sigma-rs and Vampire; the problem file is deleted afterwards.
     *
     * @param sigma the sigma-rs client
     * @param conjecture the conjecture
     * @param timeout the time limit, in seconds
     * @param extraFiles .kif files read for this question only
     * @return the answer, with the values found and the Skolem constants explained
     */
    Result ask(SigmaRs sigma, String conjecture, int timeout, List<Path> extraFiles) {
        Path problem;
        try {
            problem = sigma.writeProblem(conjecture, timeout, extraFiles);
        } catch (IOException error) {
            return new Result(new SigmaRs.AskResult(SigmaRs.Answer.ERROR, Map.of(), "", error.getMessage()), Map.of());
        }
        try {
            List<String> command = new ArrayList<>(List.of(vampire));
            command.addAll(options);
            if (!options.contains("-t") && !options.contains("--time_limit")) command.addAll(List.of("-t", Integer.toString(timeout)));
            if (!options.contains("--proof") && !options.contains("-p")) command.addAll(List.of("--proof", "tptp"));
            command.add(problem.toString());
            SigmaRs.Output output = sigma.exec(command, timeout + 60);
            if (!output.ran()) return new Result(new SigmaRs.AskResult(SigmaRs.Answer.ERROR, Map.of(), "",
                                                                  "cannot run Vampire (" + vampire + "): " + output.failure()), Map.of());
            return parse(conjecture, output.stdout() + (output.stderr().isBlank() ? "" : "\n" + output.stderr()));
        } finally {
            try { Files.deleteIfExists(problem); } catch (IOException ignored) {}
        }
    }

    // ------------------------------------------------------------------ Vampire's output

    private static final Pattern STATUS = Pattern.compile("^% SZS status (\\w+)", Pattern.MULTILINE);
    private static final Pattern ANSWERS = Pattern.compile("^% SZS answers Tuple \\[(.*)\\] for ", Pattern.MULTILINE);
    static final Pattern SKOLEM = Pattern.compile("^sK\\d+(?:\\(.*\\))?$|^\\$?sk\\w*$");

    //=======================================
    /**
     * Read Vampire's output: the SZS status, the answer tuple, and the proof for the Skolem
     * constants among the answers.
     *
     * @param conjecture the conjecture asked
     * @param output what Vampire printed
     * @return the answer, with the values found by variable and the Skolem constants explained
     */
    Result parse(String conjecture, String output) {
        Matcher statusMatch = STATUS.matcher(output);
        String status = statusMatch.find() ? statusMatch.group(1) : null;
        SigmaRs.Answer answer = status == null ? (output.contains("Time limit reached") ? SigmaRs.Answer.TIMEOUT : SigmaRs.Answer.ERROR)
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
        Matcher answerMatch = ANSWERS.matcher(output);
        if (answer == SigmaRs.Answer.PROVED && answerMatch.find()) {
            List<String> vars = outerVariables(conjecture);
            List<String> tuple = firstTuple(answerMatch.group(1));
            Proof proof = Proof.read(output);
            for (int index = 0; index < tuple.size(); index++) {
                String entry = tuple.get(index), var = index < vars.size() ? vars.get(index) : null, value = entry;
                int arrow = topLevelArrow(entry);
                if (arrow >= 0) {                                // X->value: the variable is named
                    String named = "?" + entry.substring(0, arrow).strip().replaceFirst("^V__", "");
                    for (String candidate : vars) if (candidate.equalsIgnoreCase(named)) named = candidate;
                    if (vars.contains(named) || var == null) var = named;    // Vampire's own X0: by position
                    value = entry.substring(arrow + 2).strip();
                }
                if (var == null || value.equals("_") || value.isEmpty()) continue;
                String answerValue = value.strip();
                if (SKOLEM.matcher(answerValue).matches()) {
                    skolems.put(answerValue, proof.skolem(answerValue, types));
                    bindings.put(var, answerValue);
                } else bindings.put(var, kif(answerValue));
            }
            detail += ", answer " + answerMatch.group(0).replaceFirst("^% SZS answers ", "").replaceFirst(" for .*$", "");
        } else if (answer == SigmaRs.Answer.PROVED) detail += " (no answer tuple: is --question_answering answer_literal set?)";
        return new Result(new SigmaRs.AskResult(answer, bindings, output, detail), skolems);
    }

    //=======================================
    /**
     * The conjecture's outermost existentially quantified variables, in order: (exists (?A)
     * (exists (?B ?C) ...)) gives ?A ?B ?C.
     *
     * @param conjecture the conjecture
     * @return the variables (none if it cannot be read)
     */
    static List<String> outerVariables(String conjecture) {
        List<String> out = new ArrayList<>();
        Object term;
        try { term = KifCompare.parse(conjecture); } catch (RuntimeException error) { return out; }
        while (term instanceof List<?> list && list.size() == 3 && "exists".equals(list.get(0)) && list.get(1) instanceof List<?> vars) {
            for (Object value : vars) out.add(value.toString());
            term = list.get(2);
        }
        return out;
    }

    //=======================================
    /**
     * The first answer tuple of "[a,b]|_" or "[a,b],[c,d]" (or "∀X0.[X-&gt;X0]|_").
     *
     * @param text the text of the answer line inside its outer brackets
     * @return the elements of the first tuple
     */
    static List<String> firstTuple(String text) {
        String stripped = text.strip();
        int open = stripped.indexOf('[');
        if (open < 0) return List.of();
        int depth = 0, end = -1;
        for (int index = open; index < stripped.length(); index++) {
            char ch = stripped.charAt(index);
            if (ch == '[' || ch == '(') depth++;
            else if (ch == ']' || ch == ')') { depth--; if (depth == 0) { end = index; break; } }
        }
        if (end < 0) return List.of();
        return splitTop(stripped.substring(open + 1, end));
    }

    //=======================================
    /**
     * Split text at the commas that are not inside brackets, parentheses or quotes.
     *
     * @param text the text
     * @return the parts, without surrounding whitespace
     */
    private static List<String> splitTop(String text) {
        List<String> out = new ArrayList<>();
        int depth = 0, start = 0;
        boolean inSingle = false, inDouble = false;
        for (int index = 0; index < text.length(); index++) {
            char ch = text.charAt(index);
            if (ch == '\'' && !inDouble) inSingle = !inSingle;
            else if (ch == '"' && !inSingle) inDouble = !inDouble;
            else if (inSingle || inDouble) continue;
            else if (ch == '(' || ch == '[') depth++;
            else if (ch == ')' || ch == ']') depth--;
            else if (ch == ',' && depth == 0) { out.add(text.substring(start, index).strip()); start = index + 1; }
        }
        if (start < text.length() || !out.isEmpty()) out.add(text.substring(start).strip());
        return out;
    }

    //=======================================
    /**
     * Find a "-&gt;" that is not inside brackets or parentheses.
     *
     * @param text the text
     * @return its position, or -1
     */
    private static int topLevelArrow(String text) {
        int depth = 0;
        for (int index = 0; index + 1 < text.length(); index++) {
            char ch = text.charAt(index);
            if (ch == '(' || ch == '[') depth++;
            else if (ch == ')' || ch == ']') depth--;
            else if (depth == 0 && ch == '-' && text.charAt(index + 1) == '>') return index;
        }
        return -1;
    }

    // ------------------------------------------------------------------ TPTP terms back to KIF

    //=======================================
    /**
     * Write a TPTP term as SUO-KIF: s__Scotland gives Scotland, s__MonthFn(s__June,...) gives
     * (MonthFn June ...), V__X gives ?X.
     *
     * @param tptp the TPTP term
     * @return the SUO-KIF term
     */
    static String kif(String tptp) {
        Term term = Term.parse(tptp);
        return term == null ? symbol(tptp.strip()) : term.kif();
    }

    //=======================================
    /**
     * Write a TPTP symbol as a SUMO one: the s__ prefix, and the __m suffix of a relation used
     * as a term, are removed; a V__ variable becomes ?X.
     *
     * @param text the TPTP symbol
     * @return the SUMO symbol
     */
    static String symbol(String text) {
        if (text.startsWith("'") && text.endsWith("'") && text.length() > 1) text = text.substring(1, text.length() - 1);
        if (text.startsWith("V__")) return "?" + text.substring(3);
        if (text.startsWith("s__")) text = text.substring(3);
        if (text.endsWith("__m")) text = text.substring(0, text.length() - 3);
        return text;
    }

    /**
     * A TPTP term or atomic formula, read: a name and its arguments.
     */
    record Term(String name, List<Term> args) {
        //=======================================
        /**
         * Write the term as SUO-KIF.
         *
         * @return the SUO-KIF term
         */
        String kif() {
            if (args.isEmpty()) return name.startsWith("\"") ? name : symbol(name);
            StringBuilder sb = new StringBuilder("(").append(symbol(name));
            for (Term term : args) sb.append(' ').append(term.kif());
            return sb.append(')').toString();
        }

        //=======================================
        /**
         * Read a TPTP term.
         *
         * @param text the text
         * @return the term, or null if none starts the text
         */
        static Term parse(String text) {
            int[] pos = {0};
            return term(text, pos);
        }

        //=======================================
        /**
         * List every application (atomic formula or function term) in a TPTP formula, with its
         * arguments.
         *
         * @param formula the TPTP formula
         * @return the applications, outer ones first
         */
        static List<Term> applications(String formula) {
            List<Term> out = new ArrayList<>();
            int[] pos = {0};
            while (pos[0] < formula.length()) {
                char ch = formula.charAt(pos[0]);
                if (Character.isLetter(ch) || ch == '$') {
                    Term parsed = term(formula, pos);
                    if (parsed != null) collect(parsed, out);
                } else if (ch == '\'' || ch == '"') {
                    term(formula, pos);
                } else pos[0]++;
            }
            return out;
        }

        //=======================================
        /**
         * Add a term's applications, and those of its arguments, to a list. Side effect: adds to
         * the list.
         *
         * @param term the term
         * @param out the applications
         */
        private static void collect(Term term, List<Term> out) {
            if (term.args.isEmpty()) return;
            out.add(term);
            for (Term arg : term.args) collect(arg, out);
        }

        //=======================================
        /**
         * Read a TPTP term at a position: a quoted name, or a name with optional arguments in
         * parentheses. Side effect: moves the position past it.
         *
         * @param text the text
         * @param pos a one-element array holding the position
         * @return the term, or null if no term starts there
         */
        private static Term term(String text, int[] pos) {
            skip(text, pos);
            if (pos[0] >= text.length()) return null;
            int start = pos[0];
            char ch = text.charAt(start);
            if (ch == '\'' || ch == '"') {
                int endPos = text.indexOf(ch, start + 1);
                while (endPos > 0 && text.charAt(endPos - 1) == '\\') endPos = text.indexOf(ch, endPos + 1);
                pos[0] = endPos < 0 ? text.length() : endPos + 1;
                return new Term(text.substring(start, pos[0]), List.of());
            }
            while (pos[0] < text.length() && (Character.isLetterOrDigit(text.charAt(pos[0])) || "_$.-".indexOf(text.charAt(pos[0])) >= 0)) pos[0]++;
            if (pos[0] == start) { pos[0]++; return null; }
            String name = text.substring(start, pos[0]);
            skip(text, pos);
            List<Term> args = new ArrayList<>();
            if (pos[0] < text.length() && text.charAt(pos[0]) == '(') {
                pos[0]++;
                while (pos[0] < text.length()) {
                    Term arg = term(text, pos);
                    if (arg != null) args.add(arg);
                    skip(text, pos);
                    if (pos[0] >= text.length()) break;
                    char next = text.charAt(pos[0]);
                    pos[0]++;
                    if (next == ')') break;
                    if (next != ',') { // not a term list (a formula in parentheses): give up on this one
                        return new Term(name, List.of());
                    }
                }
            }
            return new Term(name, args);
        }

        //=======================================
        /**
         * Skip whitespace. Side effect: moves the position past it.
         *
         * @param text the text
         * @param pos a one-element array holding the position
         */
        private static void skip(String text, int[] pos) {
            while (pos[0] < text.length() && Character.isWhitespace(text.charAt(pos[0]))) pos[0]++;
        }

        //=======================================
        /**
         * Write the term back as TPTP.
         *
         * @return the text
         */
        String raw() {
            if (args.isEmpty()) return name;
            StringBuilder sb = new StringBuilder(name).append('(');
            for (int index = 0; index < args.size(); index++) sb.append(index > 0 ? "," : "").append(args.get(index).raw());
            return sb.append(')').toString();
        }
    }

    // ------------------------------------------------------------------ the proof

    /**
     * A proof in the TSTP format: its steps by name.
     */
    static final class Proof {
        /**
         * One step of a proof: its name, role, formula, inference rule, parent steps, the new
         * Skolem symbols it introduced, and for an input formula its source.
         */
        record Step(String id, String role, String formula, String inference, List<String> parents, List<String> newSymbols, String source) {}

        final Map<String, Step> steps = new LinkedHashMap<>();
        private static final Pattern NEW_SYMBOLS = Pattern.compile("new_symbols\\(skolem,\\[([^\\]]*)\\]\\)");

        //=======================================
        /**
         * Read the proof part of Vampire's output (from "% SZS output start"), joining steps that
         * run over several lines.
         *
         * @param output what Vampire printed
         * @return the proof
         */
        static Proof read(String output) {
            Proof proof = new Proof();
            int start = output.indexOf("% SZS output start");
            String text = start < 0 ? output : output.substring(start);
            // fof(NAME,ROLE,FORMULA,ANNOTATION). possibly over several lines
            StringBuilder pending = null;
            for (String line : text.split("\\R")) {
                String trimmed = line.strip();
                if (pending == null && (trimmed.startsWith("fof(") || trimmed.startsWith("tff(") || trimmed.startsWith("cnf(")))
                    pending = new StringBuilder();
                if (pending == null) continue;
                pending.append(trimmed).append(' ');
                if (trimmed.endsWith(").")) { proof.add(pending.toString().strip()); pending = null; }
            }
            return proof;
        }

        //=======================================
        /**
         * Read one step and add it to the proof. Side effect: adds to the steps.
         *
         * @param fof the step's text, "fof(NAME,ROLE,FORMULA,ANNOTATION)."
         */
        private void add(String fof) {
            String body = fof.substring(4, fof.length() - 2);            // inside fof( ... ).
            List<String> parts = splitTop(body);
            if (parts.size() < 3) return;
            String id = parts.get(0), role = parts.get(1), formula = parts.get(2);
            String annotation = parts.size() > 3 ? String.join(",", parts.subList(3, parts.size())) : "";
            String inference = null, source = null;
            List<String> parents = new ArrayList<>(), symbols = new ArrayList<>();
            if (annotation.startsWith("inference(")) {
                List<String> fields = splitTop(annotation.substring("inference(".length(), annotation.lastIndexOf(')')));
                inference = fields.isEmpty() ? null : fields.get(0);
                if (fields.size() >= 3) {
                    String parentList = fields.get(fields.size() - 1);
                    for (String parent : splitTop(parentList.replaceAll("^\\[|\\]$", ""))) if (!parent.isBlank()) parents.add(parent.strip());
                }
                Matcher match = NEW_SYMBOLS.matcher(annotation);
                while (match.find()) for (String item : match.group(1).split(",")) if (!item.isBlank()) symbols.add(item.strip());
            } else if (annotation.startsWith("file(")) {
                List<String> fields = splitTop(annotation.substring("file(".length(), annotation.lastIndexOf(')')));
                source = fields.size() > 1 ? fields.get(1) : null;
            }
            steps.put(id, new Step(id, role, formula, inference, parents, symbols, source));
        }

        //=======================================
        /**
         * Find the step that introduced a Skolem symbol: one that names it as a new symbol, else
         * its first skolemisation step, else the first step that mentions it.
         *
         * @param symbol the symbol
         * @return the step, or null
         */
        Step introducing(String symbol) {
            for (Step step : steps.values()) if (step.newSymbols().contains(symbol)) return step;
            for (Step step : steps.values())
                if (step.inference() != null && step.inference().startsWith("skolem") && mentions(step.formula(), symbol)) return step;
            for (Step step : steps.values()) if (mentions(step.formula(), symbol)) return step;
            return null;
        }

        //=======================================
        /**
         * Find the input formula a step descends from (an axiom, hypothesis or conjecture),
         * searching its parents breadth first.
         *
         * @param step the step
         * @return the input step, or null
         */
        Step input(Step step) {
            Set<String> seen = new HashSet<>();
            Deque<Step> todo = new ArrayDeque<>(List.of(step));
            while (!todo.isEmpty()) {
                Step current = todo.poll();
                if (!seen.add(current.id())) continue;
                if (current.inference() == null && !current.role().equals("plain")) return current;
                for (String parent : current.parents()) {
                    Step parentStep = steps.get(parent);
                    if (parentStep != null) todo.add(parentStep);
                }
            }
            return null;
        }

        //=======================================
        /**
         * Decide whether a formula mentions a symbol.
         *
         * @param formula the TPTP formula
         * @param symbol the symbol
         * @return true if it occurs as a whole name
         */
        private static boolean mentions(String formula, String symbol) {
            return Pattern.compile("(?<![\\w$])" + Pattern.quote(symbol) + "(?![\\w])").matcher(formula).find();
        }

        //=======================================
        /**
         * Explain a Skolem answer from the proof: its class, its name, the statement it came from,
         * the variable it replaced, and the atomic formulas it appears in.
         *
         * @param value the answer, a Skolem constant or function term
         * @param types the argument types, or null
         * @return the explanation
         */
        Skolem skolem(String value, Types types) {
            String symbol = value.contains("(") ? value.substring(0, value.indexOf('(')) : value;
            Step intro = introducing(symbol);
            if (intro == null) return new Skolem(symbol, null, null, null, null, List.of());
            List<String> atoms = new ArrayList<>();
            Set<String> classes = new LinkedHashSet<>(), domains = new LinkedHashSet<>();
            String name = null;
            for (Term application : Term.applications(intro.formula())) {
                for (int pos = 0; pos < application.args().size(); pos++) {
                    if (!application.args().get(pos).name().equals(symbol)) continue;
                    String rel = symbol(application.name());
                    atoms.add(application.kif().replace(application.args().get(pos).kif(), symbol));
                    List<Term> args = application.args();
                    if ((rel.equals("instance")) && pos == 0 && args.size() == 2 && args.get(1).args().isEmpty())
                        classes.add(symbol(args.get(1).name()));
                    else if (rel.equals("names") && pos == 1 && args.get(0).name().startsWith("\""))
                        name = args.get(0).name().substring(1, args.get(0).name().length() - 1);
                    else if (types != null) {
                        String domain = types.domain(rel, pos + 1);
                        if (domain != null) domains.add(domain);
                    }
                }
            }
            String type = mostSpecific(classes, types);
            if (type == null) type = mostSpecific(domains, types);
            // the statement it came from, and the variable it replaced there
            Step origin = input(intro);
            String source = origin == null ? null : kifFormula(origin.formula());
            String variable = origin == null ? null : replacedVariable(intro.formula(), origin.formula(), symbol);
            return new Skolem(symbol, type, name, variable, source, atoms);
        }

        //=======================================
        /**
         * Find the variable of the input formula in the place of a symbol: the same atomic formula
         * with a variable there and the other arguments the same.
         *
         * @param withSymbol the formula with the symbol
         * @param original the input formula
         * @param symbol the symbol
         * @return the variable as ?NAME, or null
         */
        private static String replacedVariable(String withSymbol, String original, String symbol) {
            List<Term> originals = Term.applications(original);
            for (Term application : Term.applications(withSymbol))
                for (int pos = 0; pos < application.args().size(); pos++) {
                    if (!application.args().get(pos).name().equals(symbol)) continue;
                    for (Term term : originals) {
                        if (!term.name().equals(application.name()) || term.args().size() != application.args().size()) continue;
                        Term candidateVar = term.args().get(pos);
                        if (!candidateVar.args().isEmpty() || !(candidateVar.name().startsWith("V__") || Character.isUpperCase(candidateVar.name().charAt(0))
                                                      && !candidateVar.name().startsWith("s__"))) continue;
                        boolean sameRest = true;
                        for (int end = 0; end < term.args().size() && sameRest; end++)
                            if (end != pos && !term.args().get(end).raw().equals(application.args().get(end).raw())
                                && !(term.args().get(end).args().isEmpty() && term.args().get(end).name().startsWith("V__"))) sameRest = false;
                        if (sameRest) return symbol(candidateVar.name()).startsWith("?") ? symbol(candidateVar.name()) : "?" + candidateVar.name();
                    }
                }
            return null;
        }
    }

    //=======================================
    /**
     * Choose the most specific of some classes: one that is a subclass of the others, else
     * the first.
     *
     * @param classes the classes
     * @param types the subclass relation, or null
     * @return the class, or null if there are none
     */
    static String mostSpecific(Collection<String> classes, Types types) {
        String best = null;
        for (String cls : classes) {
            if (best == null) { best = cls; continue; }
            if (types != null && types.isSubclass(cls, best)) best = cls;
        }
        return best;
    }

    //=======================================
    /**
     * Write a TPTP formula readably: its atomic formulas as SUO-KIF, its connectives as they
     * are.
     *
     * @param tptp the TPTP formula
     * @return the text
     */
    static String kifFormula(String tptp) {
        StringBuilder sb = new StringBuilder();
        int[] pos = {0};
        while (pos[0] < tptp.length()) {
            char ch = tptp.charAt(pos[0]);
            if (Character.isLetter(ch) || ch == '\'' || ch == '"') {
                int start = pos[0];
                Term term = Term.term(tptp, pos);
                sb.append(term == null ? tptp.substring(start, pos[0]) : term.kif());
            } else { sb.append(ch); pos[0]++; }
        }
        return sb.toString().replaceAll("\\s+", " ").strip();
    }

    //=======================================
    /**
     * The first lines of a text, on one line.
     *
     * @param text the text
     * @param count the number of lines
     * @return the lines, joined by " / "
     */
    private static String firstLines(String text, int count) {
        String[] lines = text.strip().split("\\R");
        return String.join(" / ", Arrays.asList(lines).subList(0, Math.min(count, lines.length)));
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("VampireQa class: question answering with Vampire's answer literals");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  k \"<TPTP term>\" - print a TPTP term as SUO-KIF (s__June -> June)");
        System.out.println("  o \"<conjecture>\" - print the conjecture's outermost existential variables");
        System.out.println("  p <vampireOutput.txt> \"<conjecture>\" - read Vampire's output for a conjecture and print");
        System.out.println("      the answer, the values found and what each Skolem constant stands for");
        System.out.println("  v <vampire> - print Vampire's version");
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
            case "-k" -> System.out.println(kif(args[1]));
            case "-o" -> System.out.println(outerVariables(args[1]));
            case "-p" -> {
                if (args.length < 3) { showHelp(); return; }
                Result result = new VampireQa("vampire", DEFAULT_OPTIONS, null).parse(args[2], Files.readString(Path.of(args[1])));
                System.out.println(result.ask().answer() + " (" + result.ask().detail() + ") " + result.ask().bindings());
                result.skolems().values().forEach(skolem -> System.out.println("  " + skolem.symbol() + ": " + skolem.describe()
                    + (skolem.source() == null ? "" : ", from " + skolem.source())));
            }
            case "-v" -> {
                String version = new VampireQa(args[1], DEFAULT_OPTIONS, null).version(new SigmaRs("sumo", List.of(), null, 30));
                System.out.println(version == null ? args[1] + " --version did not run" : version);
            }
            default -> showHelp();
        }
    }
}
