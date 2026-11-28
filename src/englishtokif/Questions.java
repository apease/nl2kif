package englishtokif;

import java.util.*;

/**
 * Turns English questions into the declarative sentences the parser reads,
 * with KIF variables standing for what is asked:
 * <ul>
 *   <li>yes/no: "Is John a man?" → "John is a man"; "Does John own a car?" →
 *       "John own a car" (agreement is not checked); "Will Mary walk?" → "Mary will walk";</li>
 *   <li>who/what: "Who owns a car?" → "?WHO owns a car"; "What does John own?" →
 *       "John own ?WHAT"; "Who did Mary give a book to?" → "Mary give a book to ?WHO";</li>
 *   <li>which/what + noun: "Which man owns a car?" → "?MAN is a man and ?MAN owns a car";</li>
 *   <li>where: "Where is the book?" → "the book is located at ?WHERE".</li>
 * </ul>
 * Where the subject ends is not known in advance, so every placement of the
 * auxiliary and of the variable is offered; the caller parses them all and
 * keeps the best reading.
 */
final class Questions {
    private Questions() {}

    enum Kind { YES_NO, WH, WHEN, NOT_A_QUESTION, UNSUPPORTED }

    /** The rewrites of a question, its answer variable (WH only), and a message for UNSUPPORTED. */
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

    static boolean looksLikeQuestion(String s) {
        String t = s.strip();
        if (t.endsWith("?")) return true;
        String first = t.split("\\s+")[0].toLowerCase();
        return WH.contains(first) || UNSUPPORTED_WH.contains(first) || first.equals("when")
               || ((BE.contains(first) || DO.contains(first) || MODAL.contains(first)) && t.split("\\s+").length > 2
                   && !t.endsWith("."));
    }

    static Rewrite rewrite(String question) {
        String q = question.strip().replaceAll("[?.!]+$", "").strip();
        List<String> w = new ArrayList<>(Arrays.asList(q.split("\\s+")));
        if (w.isEmpty() || w.get(0).isEmpty()) return new Rewrite(Kind.NOT_A_QUESTION, List.of(), null, null);
        String first = w.get(0).toLowerCase();
        if (UNSUPPORTED_WH.contains(first) || (first.equals("how") && w.size() > 1))
            return new Rewrite(Kind.UNSUPPORTED, List.of(), null,
                "\"" + w.get(0) + "\" questions are not supported yet. Ask a yes/no question, or one with who, what, which, where or when.");
        if (UNSUPPORTED_MODALS.contains(first))
            return new Rewrite(Kind.UNSUPPORTED, List.of(), null,
                "Questions with \"" + w.get(0) + "\" (possibility, obligation) are not supported yet.");

        String var = null, noun = null;
        boolean when = first.equals("when");
        if (when) {
            w.remove(0);                       // "When did John walk?": the statement, asked for its time
            if (w.isEmpty() || !(BE.contains(w.get(0).toLowerCase()) || DO.contains(w.get(0).toLowerCase())
                                 || MODAL.contains(w.get(0).toLowerCase())))
                return new Rewrite(Kind.UNSUPPORTED, List.of(), null, "Ask \"When did/does/is ...?\"");
        } else if (WH.contains(first)) {
            w.remove(0);
            var = switch (first) { case "who", "whom" -> "?WHO"; case "where" -> "?WHERE"; default -> "?WHAT"; };
            // "which man ...", "what car ...": a noun right after which/what restricts the answer
            if ((first.equals("which") || first.equals("what")) && !w.isEmpty()) {
                String n = w.get(0).toLowerCase();
                if (!BE.contains(n) && !DO.contains(n) && !MODAL.contains(n) && Character.isLetter(n.charAt(0))) {
                    noun = w.remove(0);
                    var = "?" + noun.toUpperCase().replaceAll("[^A-Z0-9]", "");
                }
            }
        } else if (!(BE.contains(first) || DO.contains(first) || MODAL.contains(first))) {
            return new Rewrite(Kind.NOT_A_QUESTION, List.of(), null, null);
        }
        String aux = null;
        if (!w.isEmpty() && (BE.contains(w.get(0).toLowerCase()) || DO.contains(w.get(0).toLowerCase())
                             || MODAL.contains(w.get(0).toLowerCase())))
            aux = w.remove(0).toLowerCase();
        boolean keepAux = aux != null && !DO.contains(aux);      // do-support disappears in the statement
        if (aux != null && BE.contains(aux) && !w.isEmpty() && w.get(0).equalsIgnoreCase("there")) w.remove(0);  // "is there a book ..."

        LinkedHashSet<String> out = new LinkedHashSet<>();
        List<String> rest = w;
        if (var == null) {                                        // yes/no: put the auxiliary back after the subject
            if (!keepAux) out.add(String.join(" ", rest));
            else for (int k = 1; k <= rest.size(); k++) out.add(join(insert(rest, k, aux)));
        } else if (!rest.isEmpty() && STRANDED.contains(rest.get(rest.size() - 1).toLowerCase())) {
            // a stranded preposition takes the variable: "Where did John fly to?" -> "John fly to ?WHERE",
            // "Who did Mary give a book to?" -> "Mary give a book to ?WHO"; no other placement or preposition
            addAux(out, insert(rest, rest.size(), var), keepAux ? aux : null, 1);
        } else {
            for (int p = 0; p <= rest.size(); p++) {
                List<String> withVar = insert(rest, p, var);
                if (first.equals("where") && p > 0) {             // "the book is located at ?WHERE", "John eats in ?WHERE"
                    for (String prep : new String[]{"to", "located at", "located in", "in", "at"}) {   // "to": where a motion went
                        List<String> x = new ArrayList<>(rest.subList(0, p));
                        x.addAll(Arrays.asList(prep.split(" ")));
                        x.add(var);
                        x.addAll(rest.subList(p, rest.size()));
                        addAux(out, x, keepAux ? aux : null, p == 0 ? 1 : 0);
                    }
                } else {
                    addAux(out, withVar, keepAux ? aux : null, p == 0 ? 1 : 0);
                }
                if (out.size() > MAX_CANDIDATES) break;
            }
        }
        List<String> candidates = new ArrayList<>();
        for (String c : out) {
            String s = c.strip();
            if (s.isEmpty()) continue;
            if (noun != null) s = var + " is a " + noun + " and " + s;
            candidates.add(s);
        }
        if (when) return new Rewrite(Kind.WHEN, candidates, "?WHEN", null);
        return new Rewrite(var == null ? Kind.YES_NO : Kind.WH, candidates, var, null);
    }

    /** Add a sentence with the auxiliary at each position from min (none if aux is null). */
    private static void addAux(Set<String> out, List<String> words, String aux, int min) {
        if (aux == null) { out.add(join(words)); return; }
        for (int k = Math.max(1, min); k <= words.size(); k++) out.add(join(insert(words, k, aux)));
    }

    private static List<String> insert(List<String> words, int at, String w) {
        List<String> x = new ArrayList<>(words);
        x.add(at, w);
        return x;
    }

    private static String join(List<String> w) { return String.join(" ", w); }

    // ------------------------------------------------------------------ reading a question, and its conjecture

    /** One reading of a question: the parse of one of its statement forms. */
    record Reading(Parser.Result result, String sentence) {}

    /**
     * The best readings of a question, best first, one per distinct translation:
     * each rewrite is parsed and its best reading kept if it mentions the answer
     * variable (for who/what/where) and invents no new terms. "Where did Adam fly?"
     * has readings for "Adam fly to ?WHERE" (a destination) and "Adam fly in ?WHERE"
     * (where it happened), so a caller can try more than one.
     */
    static List<Reading> readings(Parser parser, Rewrite rw, int max) {
        List<Reading> all = new ArrayList<>();
        boolean when = rw.kind() == Kind.WHEN;
        Parser.TenseMode saved = parser.currentTenseMode();
        if (when) parser.tenseMode(Parser.TenseMode.IGNORE);     // the time is what is asked
        try {
            Progress.log(2, rw.candidates().size() + " statement forms of the question");
            for (String cand : rw.candidates()) {
                List<Parser.Result> cr;
                try (Progress.Task t = Progress.start("reading the question")) { cr = parser.parse(cand); }
                if (!cr.isEmpty()) Progress.log(3, String.format("  [%.1f] %s  =>  %s", cr.get(0).score, cand, cr.get(0).kif));
                for (Parser.Result r : cr) {
                    if (!Simplifier.invented(r).isEmpty()) continue;
                    if (rw.kind() == Kind.WH && !r.kif.contains(rw.variable())) continue;
                    all.add(new Reading(r, cand));
                    break;                          // the parser's own best for this rewrite
                }
            }
        } finally {
            parser.tenseMode(saved);
        }
        all.sort(Comparator.comparingDouble((Reading r) -> -r.result().score));
        List<Reading> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Reading r : all) if (seen.add(r.result().kif) && out.size() < max) out.add(r);
        return out;
    }

    /**
     * A "when" question asked for the time the event was during and that
     * time's class: "Adam flew to Scotland last June" states (during (WhenFn ?F) ?T)
     * (instance ?T June), so this binds ?CLASS to June. For a state, the time of
     * its holdsDuring. Null if the reading has no event and is no formula.
     */
    static String whenDuringConjecture(Parser parser, String kif) {
        Object t;
        try { t = KifCompare.parse(kif); } catch (RuntimeException e) { return null; }
        String event = eventVariable(parser, t);
        if (event == null) return "(exists (?WHEN ?CLASS) (and (holdsDuring ?WHEN " + kif + ") (instance ?WHEN ?CLASS)))";
        Object withTime = addTime(t, event, "(during (WhenFn " + event + ") ?WHEN)");
        return "(exists (?WHEN ?CLASS) (and " + KifCompare.str(withTime) + " (instance ?WHEN ?CLASS)))";
    }

    /** The conjecture for a reading: the answer variable quantified, or the time asked for. */
    static String conjecture(Parser parser, Rewrite rw, String kif) {
        if (rw.kind() == Kind.WHEN) return whenConjecture(parser, kif);
        return rw.variable() == null ? kif : "(exists (" + rw.variable() + ") " + kif + ")";
    }

    /**
     * A "when" question as a conjecture. For an event, the time asked for is
     * the process's WhenFn: (equal ?WHEN (WhenFn ?E)), placed where ?E is
     * quantified. For a state (no event), it is the time at which the formula
     * holds: (holdsDuring ?WHEN FORMULA).
     */
    static String whenConjecture(Parser parser, String kif) {
        Object t;
        try { t = KifCompare.parse(kif); } catch (RuntimeException e) { return "(exists (?WHEN) (holdsDuring ?WHEN " + kif + "))"; }
        String event = eventVariable(parser, t);
        if (event == null) return "(exists (?WHEN) (holdsDuring ?WHEN " + kif + "))";
        Object withTime = addTime(t, event, "(equal ?WHEN (WhenFn " + event + "))");
        return "(exists (?WHEN) " + KifCompare.str(withTime) + ")";
    }

    /** A variable that is an instance of a Process class and fills a role: the event. */
    private static String eventVariable(Parser parser, Object t) {
        List<List<?>> atoms = new ArrayList<>();
        collectAtoms(t, atoms);
        for (List<?> a : atoms)
            if (a.size() == 3 && "instance".equals(a.get(0)) && a.get(1) instanceof String v && v.startsWith("?")
                    && a.get(2) instanceof String c && parser.isProcessClass(c))
                for (List<?> b : atoms)
                    if (b != a && b.size() >= 3 && v.equals(b.get(1)) && !"instance".equals(b.get(0))) return v;
        return null;
    }

    private static void collectAtoms(Object t, List<List<?>> out) {
        if (!(t instanceof List<?> l) || l.isEmpty()) return;
        Object h = l.get(0);
        if (h instanceof String s && Set.of("and", "or", "not", "=>", "exists", "forall").contains(s)) {
            for (int i = s.equals("exists") || s.equals("forall") ? 2 : 1; i < l.size(); i++) collectAtoms(l.get(i), out);
        } else out.add(l);
    }

    /** Add an atom beside the conjuncts in the scope of the quantifier that binds the variable (or at the top). */
    private static Object addTime(Object t, String var, String atom) {
        Object a = KifCompare.parse(atom);
        Object r = addTime0(t, var, a);
        if (r != null) return r;
        return List.of("and", t, a);
    }

    private static Object addTime0(Object t, String var, Object atom) {
        if (!(t instanceof List<?> l) || l.isEmpty()) return null;
        if ("exists".equals(l.get(0)) && l.size() == 3 && l.get(1) instanceof List<?> vars && vars.contains(var)) {
            Object body = l.get(2);
            List<Object> nb = new ArrayList<>();
            if (body instanceof List<?> bl && !bl.isEmpty() && "and".equals(bl.get(0))) nb.addAll(bl);
            else { nb.add("and"); nb.add(body); }
            nb.add(atom);
            return List.of("exists", vars, nb);
        }
        List<Object> out = new ArrayList<>();
        boolean changed = false;
        for (Object o : l) {
            Object r = changed ? null : addTime0(o, var, atom);
            if (r != null) { out.add(r); changed = true; } else out.add(o);
        }
        return changed ? out : null;
    }

    /** "?WHO = John" as "John"; several variables: "?X = a, ?Y = b". */
}
