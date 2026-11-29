package englishtokif;

import java.util.*;

/**
 * Turns English questions into the statements the parser reads, with SUO-KIF variables
 * standing for what is asked:
 * <ul>
 *   <li>yes/no: "Is John a man?" gives "John is a man"; "Does John own a car?" gives
 *       "John own a car" (agreement is not checked); "Will Mary walk?" gives "Mary will walk";</li>
 *   <li>who/what: "Who owns a car?" gives "?WHO owns a car"; "What does John own?" gives
 *       "John own ?WHAT"; "Who did Mary give a book to?" gives "Mary give a book to ?WHO";</li>
 *   <li>which/what with a noun: "Which man owns a car?" gives "?MAN is a man and ?MAN owns
 *       a car";</li>
 *   <li>where: "Where is the book?" gives "the book is located at ?WHERE";</li>
 *   <li>when: "When did John walk?" gives "John walk", asked for the time of the walk.</li>
 * </ul>
 * Where the subject ends is not known in advance, so every placement of the auxiliary verb
 * and of the variable is offered; the caller parses them all and keeps the best reading.
 *
 * Major methods: {@link #rewrite}, {@link #readings} (with a {@link Parser}) and
 * {@link #conjecture} (the formula to prove, existentially quantifying the answer
 * variable). Used by {@link Main}, {@link Chat}, {@link TestStatus}, {@link Simplifier}
 * and {@link Answerer}. The class has no state.
 */
final class Questions {
    //=======================================
    /**
     * Not used: the class has only static methods.
     */
    private Questions() {}

    /**
     * The kind of a question: yes/no, wh (who, what, which, where), when, not a question, or
     * not supported (why, how, would ...).
     */
    enum Kind { YES_NO, WH, WHEN, NOT_A_QUESTION, UNSUPPORTED }

    /**
     * The statement forms of a question: its kind, the candidate statements, its answer
     * variable (wh and when questions only), and a message for an unsupported question.
     */
    record Rewrite(Kind kind, List<String> candidates, String variable, String message) {}

    private static final Set<String> BE = Set.of("is", "are", "am", "was", "were");
    private static final Set<String> DO = Set.of("do", "does", "did");
    /** Auxiliaries that stay in the statement: "Will Mary walk?" -> "Mary will walk"; "Can John drive?" -> "John can drive". */
    private static final Set<String> MODAL = Set.of("will", "can", "could", "may", "might", "must", "should");
    private static final Set<String> UNSUPPORTED_MODALS = Set.of("would", "shall");
    private static final Set<String> WH = Set.of("who", "whom", "what", "which", "where");
    private static final Set<String> UNSUPPORTED_WH = Set.of("why", "how", "whose");
    private static final int MAX_CANDIDATES = 160;
    /** Prepositions that can end a question: "Where did John fly to?", "What is the book on?" */
    private static final Set<String> STRANDED = Set.of("to", "from", "in", "into", "at", "on", "onto", "with", "for",
        "about", "by", "of", "through", "toward", "towards", "over", "under", "near", "against", "out");

    //=======================================
    /**
     * Decide whether a text looks like a question: it ends with "?", or starts with a question
     * word, or starts with an auxiliary verb and has more than two words and no final period.
     *
     * @param text the text
     * @return true if it looks like a question
     */
    static boolean looksLikeQuestion(String text) {
        String stripped = text.strip();
        if (stripped.endsWith("?")) return true;
        String first = stripped.split("\\s+")[0].toLowerCase();
        return WH.contains(first) || UNSUPPORTED_WH.contains(first) || first.equals("when")
               || (isAuxiliary(first) && stripped.split("\\s+").length > 2 && !stripped.endsWith("."));
    }

    //=======================================
    /**
     * Decide whether a word is an auxiliary verb that can start a question (be, do, or a modal
     * such as will or can).
     *
     * @param word the word
     * @return true for an auxiliary verb
     */
    private static boolean isAuxiliary(String word) {
        String lower = word.toLowerCase();
        return BE.contains(lower) || DO.contains(lower) || MODAL.contains(lower);
    }

    //=======================================
    /**
     * Rewrite a question as candidate statements, with a variable for what is asked.
     *
     * @param question the question
     * @return its kind and statement forms (none for an unsupported question or a
     *         non-question)
     */
    static Rewrite rewrite(String question) {
        String query = question.strip().replaceAll("[?.!]+$", "").strip();
        List<String> words = new ArrayList<>(Arrays.asList(query.split("\\s+")));
        if (words.isEmpty() || words.get(0).isEmpty()) return new Rewrite(Kind.NOT_A_QUESTION, List.of(), null, null);
        String first = words.get(0).toLowerCase();
        Rewrite refused = refusal(words, first);
        if (refused != null) return refused;

        String var = null, noun = null;
        boolean when = first.equals("when");
        if (when) {
            words.remove(0);                       // "When did John walk?": the statement, asked for its time
            if (words.isEmpty() || !isAuxiliary(words.get(0)))
                return new Rewrite(Kind.UNSUPPORTED, List.of(), null, "Ask \"When did/does/is ...?\"");
        } else if (WH.contains(first)) {
            words.remove(0);
            var = switch (first) { case "who", "whom" -> "?WHO"; case "where" -> "?WHERE"; default -> "?WHAT"; };
            // "which man ...", "what car ...": a noun right after which/what restricts the answer
            if ((first.equals("which") || first.equals("what")) && !words.isEmpty()) {
                String name = words.get(0).toLowerCase();
                if (!isAuxiliary(name) && Character.isLetter(name.charAt(0))) {
                    noun = words.remove(0);
                    var = "?" + noun.toUpperCase().replaceAll("[^A-Z0-9]", "");
                }
            }
        } else if (!isAuxiliary(first)) {
            return new Rewrite(Kind.NOT_A_QUESTION, List.of(), null, null);
        }
        String aux = !words.isEmpty() && isAuxiliary(words.get(0)) ? words.remove(0).toLowerCase() : null;
        boolean keepAux = aux != null && !DO.contains(aux);      // do-support disappears in the statement
        if (aux != null && BE.contains(aux) && !words.isEmpty() && words.get(0).equalsIgnoreCase("there")) words.remove(0);  // "is there a book ..."

        List<String> candidates = new ArrayList<>();
        for (String form : placements(words, var, aux, keepAux, first.equals("where"))) {
            String text = form.strip();
            if (text.isEmpty()) continue;
            if (noun != null) text = var + " is a " + noun + " and " + text;
            candidates.add(text);
        }
        if (when) return new Rewrite(Kind.WHEN, candidates, "?WHEN", null);
        return new Rewrite(var == null ? Kind.YES_NO : Kind.WH, candidates, var, null);
    }

    //=======================================
    /**
     * Refuse the questions that are not supported yet: why, how, whose, and those with the
     * modals would and shall.
     *
     * @param words the words of the question
     * @param first the first word, in lower case
     * @return the refusal, or null if the question may be supported
     */
    private static Rewrite refusal(List<String> words, String first) {
        if (UNSUPPORTED_WH.contains(first) || (first.equals("how") && words.size() > 1))
            return new Rewrite(Kind.UNSUPPORTED, List.of(), null,
                "\"" + words.get(0) + "\" questions are not supported yet. Ask a yes/no question, or one with who, what, which, where or when.");
        if (UNSUPPORTED_MODALS.contains(first))
            return new Rewrite(Kind.UNSUPPORTED, List.of(), null,
                "Questions with \"" + words.get(0) + "\" (possibility, obligation) are not supported yet.");
        return null;
    }

    //=======================================
    /**
     * Make the statement forms of a question: for a yes/no question, the auxiliary verb at
     * each position after the first word; for a question with a stranded preposition ("Where
     * did John fly to?"), the variable after it; otherwise the variable (with "to", "located
     * at", "located in", "in" or "at" before it for "where") at each position, and the
     * auxiliary verb after it. At most about 160 forms are made.
     *
     * @param rest the words after the question word and the auxiliary verb
     * @param var the answer variable, or null for a yes/no question
     * @param aux the auxiliary verb, or null
     * @param keepAux whether the auxiliary verb stays in the statement (do and did do not)
     * @param where whether the question word is "where"
     * @return the statement forms, in order, without repeats
     */
    private static Set<String> placements(List<String> rest, String var, String aux, boolean keepAux, boolean where) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (var == null) {                                        // yes/no: put the auxiliary back after the subject
            if (!keepAux) out.add(String.join(" ", rest));
            else for (int pos = 1; pos <= rest.size(); pos++) out.add(join(insert(rest, pos, aux)));
        } else if (!rest.isEmpty() && STRANDED.contains(rest.get(rest.size() - 1).toLowerCase())) {
            // a stranded preposition takes the variable: "Where did John fly to?" -> "John fly to ?WHERE",
            // "Who did Mary give a book to?" -> "Mary give a book to ?WHO"; no other placement or preposition
            addAux(out, insert(rest, rest.size(), var), keepAux ? aux : null, 1);
        } else {
            for (int mark = 0; mark <= rest.size(); mark++) {
                if (where && mark > 0) {             // "the book is located at ?WHERE", "John eats in ?WHERE"
                    for (String prep : new String[]{"to", "located at", "located in", "in", "at"}) {   // "to": where a motion went
                        List<String> items = new ArrayList<>(rest.subList(0, mark));
                        items.addAll(Arrays.asList(prep.split(" ")));
                        items.add(var);
                        items.addAll(rest.subList(mark, rest.size()));
                        addAux(out, items, keepAux ? aux : null, 0);
                    }
                } else {
                    addAux(out, insert(rest, mark, var), keepAux ? aux : null, mark == 0 ? 1 : 0);
                }
                if (out.size() > MAX_CANDIDATES) break;
            }
        }
        return out;
    }

    //=======================================
    /**
     * Add a statement with the auxiliary verb at each position from a minimum. Side effect:
     * adds to the set.
     *
     * @param out the statement forms
     * @param words the words of the statement without the auxiliary verb
     * @param aux the auxiliary verb, or null to add the words as they are
     * @param min the first position for the auxiliary verb (at least 1)
     */
    private static void addAux(Set<String> out, List<String> words, String aux, int min) {
        if (aux == null) { out.add(join(words)); return; }
        for (int pos = Math.max(1, min); pos <= words.size(); pos++) out.add(join(insert(words, pos, aux)));
    }

    //=======================================
    /**
     * Insert a word into a copy of a list of words.
     *
     * @param words the words
     * @param at the position
     * @param word the word to insert
     * @return the new list
     */
    private static List<String> insert(List<String> words, int at, String word) {
        List<String> items = new ArrayList<>(words);
        items.add(at, word);
        return items;
    }

    //=======================================
    /**
     * Join words with spaces.
     *
     * @param words the words
     * @return the text
     */
    private static String join(List<String> words) { return String.join(" ", words); }

    // ------------------------------------------------------------------ reading a question, and its conjecture

    /**
     * One reading of a question: the parser's reading of one of its statement forms, and that
     * form.
     */
    record Reading(Parser.Result result, String sentence) {}

    //=======================================
    /**
     * Find the best readings of a question, best first, one per distinct translation: each
     * statement form is parsed and its best reading kept if it mentions the answer variable
     * (for wh questions) and invents no new terms. "Where did Adam fly?" has readings for
     * "Adam fly to ?WHERE" (a destination) and "Adam fly in ?WHERE" (where it happened), so a
     * caller can try more than one. For a "when" question, tense is ignored while parsing,
     * since the time is what is asked. Side effect: the parser's tense mode is changed during
     * the call and restored after it.
     *
     * @param parser the parser
     * @param rewrite the question's statement forms
     * @param max the largest number of readings to return
     * @return the readings, best first
     */
    static List<Reading> readings(Parser parser, Rewrite rewrite, int max) {
        List<Reading> all = new ArrayList<>();
        boolean when = rewrite.kind() == Kind.WHEN;
        Parser.TenseMode saved = parser.currentTenseMode();
        if (when) parser.tenseMode(Parser.TenseMode.IGNORE);     // the time is what is asked
        try {
            Progress.log(2, rewrite.candidates().size() + " statement forms of the question");
            for (String form : rewrite.candidates()) {
                List<Parser.Result> results;
                try (Progress.Task task = Progress.start("reading the question")) { results = parser.parse(form); }
                if (!results.isEmpty()) Progress.log(3, String.format("  [%.1f] %s  =>  %s", results.get(0).score, form, results.get(0).kif));
                for (Parser.Result result : results) {
                    if (!Simplifier.invented(result).isEmpty()) continue;
                    if (rewrite.kind() == Kind.WH && !result.kif.contains(rewrite.variable())) continue;
                    all.add(new Reading(result, form));
                    break;                          // the parser's own best for this rewrite
                }
            }
        } finally {
            parser.tenseMode(saved);
        }
        all.sort(Comparator.comparingDouble((Reading reading) -> -reading.result().score));
        List<Reading> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Reading reading : all) if (seen.add(reading.result().kif) && out.size() < max) out.add(reading);
        return out;
    }

    //=======================================
    /**
     * Make the conjecture that asks a "when" question for the time the event was during and
     * the class of that time: "Adam flew to Scotland last June" states (during (WhenFn ?F) ?T)
     * (instance ?T June), so the conjecture binds ?CLASS to June. For a state, the time is
     * that of its holdsDuring.
     *
     * @param parser the parser, which knows the process classes
     * @param kif the reading of the statement form
     * @return the conjecture, or null if the reading cannot be read as a formula
     */
    static String whenDuringConjecture(Parser parser, String kif) {
        Object term;
        try { term = KifCompare.parse(kif); } catch (RuntimeException error) { return null; }
        String event = eventVariable(parser, term);
        if (event == null) return "(exists (?WHEN ?CLASS) (and (holdsDuring ?WHEN " + kif + ") (instance ?WHEN ?CLASS)))";
        Object withTime = addTime(term, event, "(during (WhenFn " + event + ") ?WHEN)");
        return "(exists (?WHEN ?CLASS) (and " + KifCompare.str(withTime) + " (instance ?WHEN ?CLASS)))";
    }

    //=======================================
    /**
     * Make the conjecture for a reading: the reading with its answer variable existentially
     * quantified, or for a "when" question the time asked for.
     *
     * @param parser the parser, which knows the process classes
     * @param rewrite the question
     * @param kif the reading of the statement form
     * @return the formula to prove
     */
    static String conjecture(Parser parser, Rewrite rewrite, String kif) {
        if (rewrite.kind() == Kind.WHEN) return whenConjecture(parser, kif);
        return rewrite.variable() == null ? kif : "(exists (" + rewrite.variable() + ") " + kif + ")";
    }

    //=======================================
    /**
     * Make the conjecture of a "when" question. For an event, the time asked for is the
     * process's WhenFn: (equal ?WHEN (WhenFn ?E)), placed where ?E is quantified. For a state
     * (no event), it is the time at which the formula holds: (holdsDuring ?WHEN FORMULA).
     *
     * @param parser the parser, which knows the process classes
     * @param kif the reading of the statement form
     * @return the formula to prove
     */
    static String whenConjecture(Parser parser, String kif) {
        Object term;
        try { term = KifCompare.parse(kif); } catch (RuntimeException error) { return "(exists (?WHEN) (holdsDuring ?WHEN " + kif + "))"; }
        String event = eventVariable(parser, term);
        if (event == null) return "(exists (?WHEN) (holdsDuring ?WHEN " + kif + "))";
        Object withTime = addTime(term, event, "(equal ?WHEN (WhenFn " + event + "))");
        return "(exists (?WHEN) " + KifCompare.str(withTime) + ")";
    }

    //=======================================
    /**
     * Find the event of a reading: a variable that is an instance of a process class and is an
     * argument of another relation.
     *
     * @param parser the parser, which knows the process classes
     * @param term the reading, as a tree
     * @return the variable, or null
     */
    private static String eventVariable(Parser parser, Object term) {
        List<List<?>> atoms = new ArrayList<>();
        collectAtoms(term, atoms);
        for (List<?> atom : atoms)
            if (atom.size() == 3 && "instance".equals(atom.get(0)) && atom.get(1) instanceof String var && var.startsWith("?")
                    && atom.get(2) instanceof String cls && parser.isProcessClass(cls))
                for (List<?> other : atoms)
                    if (other != atom && other.size() >= 3 && var.equals(other.get(1)) && !"instance".equals(other.get(0))) return var;
        return null;
    }

    //=======================================
    /**
     * List the atomic formulas of a tree, looking inside the logical operators and quantifiers.
     * Side effect: adds to the list.
     *
     * @param term the tree
     * @param out the atomic formulas
     */
    private static void collectAtoms(Object term, List<List<?>> out) {
        if (!(term instanceof List<?> list) || list.isEmpty()) return;
        Object head = list.get(0);
        if (head instanceof String op && Set.of("and", "or", "not", "=>", "exists", "forall").contains(op)) {
            for (int index = op.equals("exists") || op.equals("forall") ? 2 : 1; index < list.size(); index++) collectAtoms(list.get(index), out);
        } else out.add(list);
    }

    //=======================================
    /**
     * Add an atomic formula beside the conjuncts in the scope of the quantifier that binds a
     * variable, or conjoin it at the top if no quantifier does.
     *
     * @param term the formula, as a tree
     * @param var the variable
     * @param atom the atomic formula, as text
     * @return the new tree
     */
    private static Object addTime(Object term, String var, String atom) {
        Object first = KifCompare.parse(atom);
        Object result = addTimeInScope(term, var, first);
        if (result != null) return result;
        return List.of("and", term, first);
    }

    //=======================================
    /**
     * Add an atomic formula to the body of the first existential quantifier that binds a
     * variable.
     *
     * @param term the formula, as a tree
     * @param var the variable
     * @param atom the atomic formula, as a tree
     * @return the new tree, or null if no existential quantifier binds the variable
     */
    private static Object addTimeInScope(Object term, String var, Object atom) {
        if (!(term instanceof List<?> list) || list.isEmpty()) return null;
        if ("exists".equals(list.get(0)) && list.size() == 3 && list.get(1) instanceof List<?> vars && vars.contains(var)) {
            Object body = list.get(2);
            List<Object> conjunction = new ArrayList<>();
            if (body instanceof List<?> bodyList && !bodyList.isEmpty() && "and".equals(bodyList.get(0))) conjunction.addAll(bodyList);
            else { conjunction.add("and"); conjunction.add(body); }
            conjunction.add(atom);
            return List.of("exists", vars, conjunction);
        }
        List<Object> out = new ArrayList<>();
        boolean changed = false;
        for (Object obj : list) {
            Object result = changed ? null : addTimeInScope(obj, var, atom);
            if (result != null) { out.add(result); changed = true; } else out.add(obj);
        }
        return changed ? out : null;
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("Questions class: turn English questions into statements with a variable for what is asked");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  l \"<text>\" - say whether the text looks like a question");
        System.out.println("  r \"<question>\" - print the kind of question and its statement forms");
        System.out.println("  q <grammar> \"<question>\" - print the best readings of the question and their conjectures");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and its arguments; no arguments or -h prints the help
     * @throws java.io.IOException if the grammar cannot be read
     */
    public static void main(String[] args) throws java.io.IOException {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        switch (args[0]) {
            case "-l" -> System.out.println(looksLikeQuestion(args[1]) ? "a question" : "not a question");
            case "-r" -> {
                Rewrite rewrite = rewrite(args[1]);
                System.out.println(rewrite.kind() + (rewrite.variable() == null ? "" : " " + rewrite.variable())
                                   + (rewrite.message() == null ? "" : ": " + rewrite.message()));
                rewrite.candidates().forEach(form -> System.out.println("  " + form));
            }
            case "-q" -> {
                if (args.length < 3) { showHelp(); return; }
                Parser parser = new Parser(Main.loadGrammar(java.nio.file.Path.of(args[1])));
                Rewrite rewrite = rewrite(args[2]);
                for (Reading reading : readings(parser, rewrite, 5))
                    System.out.println(reading.sentence() + "\n  " + conjecture(parser, rewrite, reading.result().kif));
            }
            default -> showHelp();
        }
    }
}
