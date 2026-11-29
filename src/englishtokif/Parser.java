package englishtokif;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Translates restricted English into SUO-KIF.
 *
 * <h3>Sentence grammar</h3>
 * <pre>
 *   S      := "if" S "then" S  |  Disj
 *   Disj   := Conj ("or" Conj)*
 *   Conj   := Clause ("and" Clause)*
 *   Clause := a path through the template graph (see {@link Grammar}), a copula ("X is
 *             a Y", "X is red"), or an event clause built from a verb ("John walks to a store")
 * </pre>
 * "and" and "or" inside a template ("%1 and %2 overlapsSpatially") compete with sentence
 * coordination; the scores choose the better reading. Many constructions are read before
 * the grammar is tried: appositions, family relations, adverbs of frequency, modal verbs,
 * causes and purposes, comparisons, passives and others.
 *
 * <h3>Noun phrases in arguments</h3>
 * <ul>
 *  <li>a termFormat phrase: "my wheel" gives MyWheel;</li>
 *  <li>"a", "an" or "the" and a class noun: a new variable, "a table" gives ?T with
 *      (instance ?T Table);</li>
 *  <li>words that point to the speaker or the place: "I" and "me" give ?I (a Human), "you"
 *      gives ?YOU (a Human), "here" gives ?HERE and "there" gives ?THERE (an Object);</li>
 *  <li>"my" or "your" and a class noun: "my car" gives ?C with (instance ?C Car) (possesses ?I ?C);</li>
 *  <li>function terms read through the same graph: "the arcsine of 0.5" gives (ArcSineFn 0.5);</li>
 *  <li>numbers, ?variables and proper names; otherwise a new CamelCase symbol.</li>
 * </ul>
 *
 * <h3>Meaning and quantifier scope</h3>
 * Each clause yields a small box of discourse referents (the variables its noun phrases
 * introduce) and conditions on them, in the style of Discourse Representation Theory.
 * Conjoined clauses share one box, so all their variables are quantified together.
 * Negation scopes over the clause's indefinites ("a table") but not over presupposed ones
 * (I, you, here, there, my X, the X). In "if A then B", the variables introduced in A are
 * left free in the antecedent (SUO-KIF reads free variables as universally quantified) and
 * are visible in B; new variables in B are existentially quantified inside the consequent.
 *
 * Readings are scored: matched template words, known terms and arguments that fit the
 * relation's domain raise the score; invented symbols and domain mismatches lower it.
 * Results are returned best first.
 *
 * Major methods: {@link #parse} (all readings of a sentence) and the settings
 * {@link #allowUnknownTerms}, {@link #tenseMode}, {@link #processTypes} and
 * {@link #maxResults}. Uses a {@link Grammar} and its {@link Taxonomy}, and optionally a
 * {@link ProcessTypes} sheet. A parser keeps the state of the sentence it is reading
 * (its words, a table of the readings of each span of words, the rejections), so one
 * parser reads one sentence at a time.
 */
public class Parser {

    /**
     * One reading of the input: its SUO-KIF, its score, the new terms it invents, and the
     * noun each variable was named from ("?S" from "store"), for referring back to it.
     */
    public static final class Result {
        public final String kif;
        public final double score;
        public final List<String> unknownTerms;
        /** The word each variable was named from ("?S" -> "store"), where known: for referring back to it. */
        public Map<String, String> heads = Map.of();

        //=======================================
        /**
         * Make a reading.
         *
         * @param kif the formula
         * @param score the score
         * @param unknownTerms the new terms it invents
         */
        Result(String kif, double score, List<String> unknownTerms) {
            this.kif = kif; this.score = score; this.unknownTerms = unknownTerms;
        }

        //=======================================
        /**
         * Set the noun each variable was named from. Side effect: changes this reading.
         *
         * @param map the noun of each variable
         * @return this reading
         */
        Result withHeads(Map<String, String> map) { heads = map; return this; }

        //=======================================
        /**
         * Show the reading with its score and new terms.
         *
         * @return the text
         */
        @Override public String toString() {
            return kif + "   [score " + String.format("%.1f", score)
                   + (unknownTerms.isEmpty() ? "" : ", new terms: " + unknownTerms) + "]";
        }
    }

    // ------------------------------------------------------------------ meaning representation

    /**
     * How a noun phrase quantifies its referent. DEF: presupposed (I, you, here, there, the
     * X, my X), outside negation and other quantifiers; EXISTS: a, an, bare plurals (narrow
     * scope: inside the clause's negation); SOME: some (like EXISTS, but over negation: "some
     * X are not Y"); EVERY: every, each, all; NO: no; FEW: a few, several (a collection of more
     * than one, each member satisfying the clause).
     */
    enum Quant { DEF, EXISTS, SOME, EVERY, NO, FEW }

    /**
     * A discourse referent: a variable, its class, how it is quantified, whether it is
     * definite, the word position where it was introduced, and further conditions on it.
     */
    record Ref(String var, String cls, Quant quant, boolean definite, int pos, List<String> conds) {
        //=======================================
        /**
         * Decide whether the referent is presupposed, and so quantified outside negations and
         * other quantifiers.
         *
         * @return true for DEF
         */
        boolean presupposed() { return quant == Quant.DEF; }
    }

    /**
     * A reading of a span of words as one argument: its SUO-KIF, its score, the new terms it
     * invents, the referents it introduces, the constant it is (if one), the class of its
     * variable (if one), and for a class-valued term the class it is under.
     */
    record Term(String kif, double score, List<String> unknown, List<Ref> refs,
                String constant, String varClass, String classUnder) {
        //=======================================
        /**
         * Make a term that is not class-valued.
         *
         * @param kif the term
         * @param score its score
         * @param unknown the new terms it invents
         * @param refs the referents it introduces
         * @param constant the constant it is, or null
         * @param varClass the class of its variable, or null
         */
        Term(String kif, double score, List<String> unknown, List<Ref> refs, String constant, String varClass) {
            this(kif, score, unknown, refs, constant, varClass, null);
        }
    }

    /**
     * A condition of a box: an atomic formula, a negation, an implication, a disjunction, a
     * "few" collection, or a holdsDuring.
     */
    sealed interface Cond permits Atom, Not, Imp, Or, Few, HoldsDuring {}
    /**
     * An atomic formula, as text.
     */
    record Atom(String kif) implements Cond {}
    /**
     * The negation of a box.
     */
    record Not(Box box) implements Cond {}
    /**
     * An implication: "if" box, "then" box.
     */
    record Imp(Box antecedent, Box consequent) implements Cond {}
    /**
     * A disjunction of two boxes.
     */
    record Or(Box left, Box right) implements Cond {}
    /**
     * "a few X ...": a collection of more than one X, each member satisfying the scope.
     */
    record Few(Ref member, Box scope) implements Cond {}
    /**
     * (holdsDuring TIME FORMULA): the time over which a state holds.
     */
    record HoldsDuring(String time, Box formula) implements Cond {}
    /**
     * A box of Discourse Representation Theory: the referents it introduces and its
     * conditions.
     */
    record Box(List<Ref> refs, List<Cond> conds) {}

    /**
     * A reading of a span at sentence level: its box, score and new terms.
     */
    record Sem(Box box, double score, List<String> unknown) {}

    /**
     * A class noun with any adjectives before it: "red car" gives Automobile with
     * (attribute %V Red); the conditions use %V for the variable the noun phrase introduces.
     * attributeNoun marks a noun that names an attribute ("a carpenter").
     */
    record Nominal(String cls, double score, List<String> conds, boolean attributeNoun) {
        //=======================================
        /**
         * Make a nominal that is not an attribute noun.
         *
         * @param cls the class
         * @param score the score
         * @param conds the conditions, with %V for the variable
         */
        Nominal(String cls, double score, List<String> conds) { this(cls, score, conds, false); }
    }

    /**
     * A template match: the meaning of the path, the term of each argument, the score, the
     * new terms, the tense, and which words the template matched.
     */
    record Reading(Grammar.Accept accept, Map<Integer, Term> args, double score, List<String> unknown, int tense,
                   java.util.BitSet words) {}

    /**
     * A clause before its time is attached: its referents, conditions, polarity, tense, the
     * event variable for a process (null for a state), whether it is tenseless (a present-tense
     * statement about abstract things, such as "1 + 2 is greater than 2" or "all primates are
     * mammals", which holds at all times), its score and its new terms.
     */
    record CSem(List<Ref> refs, List<Cond> body, boolean negated, int tense, String event,
                boolean tenseless, double score, List<String> unknown) {}

    /**
     * A time phrase: "in 2024" gives the class (YearFn 2024), of which the time is an
     * instance; further conditions on the time, with %T for its variable; a score; and an
     * optional wrapper that makes the time term a part of the time ("(EveningFn %T)").
     */
    record DateSpec(String cls, String extra, double score, String wrap) {
        //=======================================
        /**
         * Make a time phrase with no wrapper.
         *
         * @param cls the class the time is an instance of
         * @param extra further conditions, with %T for the time, or null
         * @param score the score
         */
        DateSpec(String cls, String extra, double score) { this(cls, extra, score, null); }

        //=======================================
        /**
         * The time term: the variable, or a part of it ("(EveningFn ?D)").
         *
         * @param var the time's variable
         * @return the term
         */
        String term(String var) { return wrap == null ? var : wrap.replace("%T", var); }
    }

    // ------------------------------------------------------------------ vocabulary

    /**
     * Deictic words, and third-person pronouns: every "he", "him", "himself"
     * (and "his") in a sentence is the same person, a Human; likewise she/her
     * and they/them/their.
     */
    private static final Map<String, String[]> DEICTIC = Map.ofEntries(
        Map.entry("i", new String[]{"I", "Human"}),
        Map.entry("me", new String[]{"I", "Human"}),
        Map.entry("myself", new String[]{"I", "Human"}),
        Map.entry("you", new String[]{"YOU", "Human"}),
        Map.entry("yourself", new String[]{"YOU", "Human"}),
        Map.entry("here", new String[]{"HERE", "Object"}),
        Map.entry("there", new String[]{"THERE", "Object"}),
        Map.entry("he", new String[]{"HE", "Human"}),
        Map.entry("him", new String[]{"HE", "Human"}),
        Map.entry("himself", new String[]{"HE", "Human"}),
        Map.entry("she", new String[]{"SHE", "Human"}),
        Map.entry("her", new String[]{"SHE", "Human"}),
        Map.entry("herself", new String[]{"SHE", "Human"}),
        Map.entry("they", new String[]{"THEY", "Human"}),
        Map.entry("them", new String[]{"THEY", "Human"}),
        Map.entry("themselves", new String[]{"THEY", "Human"}),
        Map.entry("it", new String[]{"IT", "Object"}),
        Map.entry("itself", new String[]{"IT", "Object"}));
    private static final Map<String, String> POSSESSIVE = Map.of("my", "i", "your", "you", "his", "he", "her", "she",
                                                                 "their", "they", "its", "it");
    /** Nouns for a relation to the possessor: "her friend" -> (friend ?F ?SHE). {class, relation pattern}. */
    private static final Map<String, String[]> RELATIONAL = Map.of(
        "friend", new String[]{"Human", "(friend %X %O)"},
        "friends", new String[]{"Human", "(friend %X %O)"},
        "girlfriend", new String[]{"Woman", "(friend %O %X)"},
        "girlfriends", new String[]{"Woman", "(friend %O %X)"},
        "boyfriend", new String[]{"Man", "(friend %O %X)"},
        "boyfriends", new String[]{"Man", "(friend %O %X)"});
    private static final Set<String> DETERMINERS = Set.of(
        "a", "an", "the", "some", "every", "each", "all", "no", "several");
    private static final Map<String, Quant> QUANTIFIERS = Map.of(
        "a", Quant.EXISTS, "an", Quant.EXISTS, "some", Quant.SOME,
        "every", Quant.EVERY, "each", Quant.EVERY, "all", Quant.EVERY,
        "no", Quant.NO, "several", Quant.FEW);
    /** Pronouns that quantify: {quantifier, class, variable name}. */
    private static final Map<String, String[]> QUANTIFIED_PRONOUNS = Map.of(
        "everyone", new String[]{"EVERY", "Human", "H"}, "everybody", new String[]{"EVERY", "Human", "H"},
        "someone", new String[]{"SOME", "Human", "H"}, "somebody", new String[]{"SOME", "Human", "H"},
        "no one", new String[]{"NO", "Human", "H"}, "nobody", new String[]{"NO", "Human", "H"},
        "everything", new String[]{"EVERY", "Object", "X"}, "something", new String[]{"SOME", "Object", "X"},
        "nothing", new String[]{"NO", "Object", "X"});

    /** Words that cannot be part of an invented symbol. */
    private static final Set<String> FUNCTION_WORDS = Set.of(
        "a", "an", "the", "and", "or", "if", "then", "not", "is", "are", "am", "my", "your",
        "doesn't", "i", "me", "you", "some", "every", "each", "all", "no", "few", "several",
        "who", "whom", "whose", "which", "that", ",", "(", ")", "+", "-", "*", "/");
    private static final Pattern NUMBER = Pattern.compile("-?\\d+(\\.\\d+)?");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\?@[A-Za-z0-9]+");

    /**
     * How tense is written: not at all; relative to the constant Now; relative to the
     * clock's current minute.
     */
    public enum TenseMode { IGNORE, NOW, CLOCK }

    /** Tense codes: bits 0-1 the time (0 unset = present), bit 2 progressive, bit 3 a V-ing still expected. */
    static final int PRESENT = 1, PAST = 2, FUTURE = 3, PROGRESSIVE = 4, PENDING_ING = 8;
    private static final Set<String> BE_PRESENT = Set.of("is", "am", "are");
    private static final Set<String> BE_PAST = Set.of("was", "were");
    private static final String[] MONTHS = {"January", "February", "March", "April", "May", "June", "July",
        "August", "September", "October", "November", "December"};
    private static final String[] WEEKDAYS = {"Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"};
    private static final Set<String> TIME_PREPOSITIONS = Set.of("in", "on", "at", "during");
    /** SUMO's parts of a day; it has no NightFn, so night is evening. */
    private static final Map<String, String> PARTS_OF_DAY = Map.of("morning", "MorningFn", "afternoon", "AfternoonFn",
                                                                   "evening", "EveningFn", "night", "EveningFn");

    private static final int BEAM = 8;            // readings kept per span at sentence level
    private static final double CONNECTIVE = 1;   // score for if/then/and/or, like a template word
    private static final double KNOWN = 1;        // base score for a known term (plus 0.5 per word)
    /**
     * Weight of a word-sense prior (0..1, from termFormat, symbol names or
     * WordNet sense frequencies). Kept below 1, the value of one argument
     * type fit, so SUMO's type constraints override frequency guesses.
     */
    private static final double PRIOR_WEIGHT = 0.5;
    /**
     * Event clauses from WordNet verbs are only built when no template
     * matches the clause (templates are SUMO's curated wordings: "I want my
     * car" is (wants ?I MyCar), not an event), so they need no handicap
     * against templates; they compete with the copula on equal terms.
     */
    private static final double EVENT_PENALTY = 0;
    private static final Set<String> BE = Set.of("is", "are", "am", "was", "were", "be", "been", "being");
    /** Preposition -> SUMO case role for an event clause's trailing phrase. */
    private static final Map<String, String> PREPOSITION_ROLES = Map.of(
        "to", "destination", "into", "destination", "from", "origin", "with", "instrument",
        "in", "eventLocated", "at", "eventLocated");
    /** Roles tried for the subject of an event clause, with a small preference order. */
    private static final String[][] SUBJECT_ROLES = {{"agent", "0.2"}, {"experiencer", "0.1"}, {"patient", "0"}};

    private final Grammar grammar;
    private final Taxonomy tax;
    private boolean allowUnknownTerms = true;
    private int maxFunctionDepth = 3;
    private int maxResults = 10;

    //=======================================
    /**
     * Make a parser for a grammar.
     *
     * @param grammar the grammar
     */
    public Parser(Grammar grammar) { this.grammar = grammar; this.tax = grammar.taxonomy; }

    private TenseMode tenseMode = TenseMode.IGNORE;
    private ProcessTypes processTypes = null;
    /** Why interpretations were rejected, for the current sentence (in order, without repeats). */
    private java.util.LinkedHashSet<String> log = new java.util.LinkedHashSet<>();
    /** Rejections waiting to be logged: clause|process -> {score, message}; the best-scoring reading of the words wins. */
    private Map<String, Object[]> pendingRejections = new java.util.LinkedHashMap<>();
    /** clause|process -> best score of a reading the sheet accepted; rejected readings that score no better are not explained. */
    private Map<String, Double> acceptedProcesses = new HashMap<>();
    /** Sheet verb forms: base form of the first word -> (process, particle words that must follow). */
    private Map<String, List<String[]>> sheetVerbs = null;
    private java.time.LocalDateTime clock = null;

    //=======================================
    /**
     * Set whether a word that is not a known term may become a new symbol. Side effect:
     * changes this parser.
     *
     * @param flag true to allow new symbols
     * @return this parser
     */
    public Parser allowUnknownTerms(boolean flag) { allowUnknownTerms = flag; return this; }

    //=======================================
    /**
     * Set how tense is written. Side effect: changes this parser.
     *
     * @param mode the tense mode
     * @return this parser
     */
    public Parser tenseMode(TenseMode mode) { tenseMode = mode; return this; }

    //=======================================
    /**
     * The tense mode.
     *
     * @return the tense mode
     */
    public TenseMode currentTenseMode() { return tenseMode; }

    //=======================================
    /**
     * Set whether people are named with constants ("John" gives John, with (instance John
     * Human) and (names "John" John)) instead of a variable per sentence, so that separate
     * statements about John are about the same individual. Chat mode uses this. Side effect:
     * changes this parser.
     *
     * @param on true for constants
     * @return this parser
     */
    public Parser namedIndividuals(boolean on) { namedIndividuals = on; return this; }
    private boolean namedIndividuals = false;

    //=======================================
    /**
     * Restrict event clauses to the case roles and filler classes of a ProcessTypes sheet.
     * Side effect: changes this parser.
     *
     * @param sheet the sheet, or null to turn the restriction off
     * @return this parser
     */
    public Parser processTypes(ProcessTypes sheet) { processTypes = sheet; sheetVerbs = null; return this; }

    //=======================================
    /**
     * Explain the interpretations rejected (by the ProcessTypes sheet) while parsing the last
     * sentence: those whose words had no better accepted reading.
     *
     * @return the explanations, in order, without repeats
     */
    public List<String> rejections() {
        java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>(log);
        for (Map.Entry<String, Object[]> entry : pendingRejections.entrySet())
            if ((Double) entry.getValue()[0] > acceptedProcesses.getOrDefault(entry.getKey(), Double.NEGATIVE_INFINITY))
                all.add((String) entry.getValue()[1]);
        return new ArrayList<>(all);
    }

    //=======================================
    /**
     * Set the current time for the CLOCK tense mode. Side effect: changes this parser.
     *
     * @param time the time, or null for the system clock when parsing
     * @return this parser
     */
    public Parser clock(java.time.LocalDateTime time) { clock = time; return this; }

    //=======================================
    /**
     * Set how deeply function terms may nest. Side effect: changes this parser.
     *
     * @param depth the depth
     * @return this parser
     */
    public Parser maxFunctionDepth(int depth) { maxFunctionDepth = depth; return this; }

    //=======================================
    /**
     * Set how many readings are returned. Side effect: changes this parser.
     *
     * @param count the number
     * @return this parser
     */
    public Parser maxResults(int count) { maxResults = count; return this; }

    // per-call state
    private String[] toks;      // original case
    private String[] low;       // lower case, normalized
    private Map<String, Object> memo = new HashMap<>();
    private Map<String, String> varClass = new HashMap<>();   // placeholder -> noun it came from, for naming
    private Map<String, String> aliases = new HashMap<>();    // "the X" placeholder -> earlier variable it refers to
    private java.time.LocalDateTime now;

    // ------------------------------------------------------------------ entry points

    //=======================================
    /**
     * Find all readings of a sentence, best first. Appositions and family relations are read
     * first; an adverb before the verb is also read after its clause; at the top level, each
     * attribute is narrowed to its most specific relation, and readings with symbols that are
     * neither SUMO's nor explained as names are dropped. Side effect: the parser's state for
     * the sentence (rejections, unknown words, dropped terms) is replaced.
     *
     * @param sentence the sentence
     * @return the readings, best first; empty if nothing fits
     */
    public List<Result> parse(String sentence) {
        if (innerDepth == 0 && !inApposition) {
            List<Result> appositions = appositionReadings(sentence);
            if (!appositions.isEmpty()) return appositions;
        }
        if (innerDepth == 0 && !inKinship) {
            String rewritten = kinshipRewrite(sentence);
            if (rewritten != null) {
                inKinship = true;
                try {
                    List<Result> results = new ArrayList<>();
                    for (Result result : parse(rewritten)) if (Simplifier.invented(result).isEmpty()) results.add(result);
                    if (!results.isEmpty()) return results;
                } finally { inKinship = false; }
            }
        }
        List<Result> out = parse0(sentence);
        if (innerDepth == 0) {
            // "John quickly throws the ball": the adverb also read after its clause
            String moved = adverbAfterClause(sentence);
            if (moved != null) {
                // a reading of the words as written that invents nothing (a template such as
                // "X completely fills Y") stays first: the moved readings come below it
                boolean writtenOk = !out.isEmpty() && Simplifier.invented(out.get(0)).isEmpty();
                List<Result> movedResults = new ArrayList<>();
                for (Result result : parse0(moved))
                    movedResults.add(writtenOk ? new Result(result.kif, Math.min(result.score, out.get(0).score - 0.5), result.unknownTerms).withHeads(result.heads) : result);
                if (!movedResults.isEmpty()) {
                    Map<String, Result> all = new LinkedHashMap<>();
                    for (Result result : movedResults) all.merge(result.kif, result, (left, right) -> left.score >= right.score ? left : right);
                    for (Result result : out) all.merge(result.kif, result, (left, right) -> left.score >= right.score ? left : right);
                    out = new ArrayList<>(all.values());
                    out.sort(Comparator.comparingDouble((Result result) -> -result.score).thenComparing(result -> result.kif));
                    if (out.size() > maxResults) out = out.subList(0, maxResults);
                }
            }
        }
        if (innerDepth > 0) return out;
        // the most specific subrelation of attribute: (color ?C Green), (deviceState ?T DeviceOn);
        // and no reading with a term that is not SUMO's, the lexicon's, or a name it explains
        Map<String, Result> narrowed = new LinkedHashMap<>();
        dropped = new java.util.TreeSet<>();
        for (Result result : out) {
            List<String> bad = unknownSymbols(result.kif);
            if (!bad.isEmpty()) { dropped.addAll(bad); continue; }
            Result specific = new Result(specificAttributes(result.kif), result.score, result.unknownTerms).withHeads(result.heads);
            narrowed.merge(specific.kif, specific, (left, right) -> left.score >= right.score ? left : right);
        }
        return new ArrayList<>(narrowed.values());
    }

    private java.util.Set<String> dropped = new java.util.TreeSet<>();
    private java.util.Set<String> templateRelations;

    //=======================================
    /**
     * The terms of the readings that the last parse dropped because SUMO does not have them.
     *
     * @return the terms (empty if none)
     */
    public List<String> droppedTerms() { return new ArrayList<>(dropped); }

    //=======================================
    /**
     * Decide whether a word marks the past or the future in a verb group: "went", "walked",
     * "was" (past), "will" (future).
     *
     * @param word the word
     * @return "past", "future", or null if it marks neither
     */
    public String tenseOfWord(String word) {
        String item = word.toLowerCase();
        if (item.equals("will") || item.equals("shall")) return "future";
        if (Set.of("was", "were", "did", "had").contains(item)) return "past";
        if (item.endsWith("ing") || item.endsWith("s") && !item.endsWith("ss")) return null;
        List<String> list = verbLemmas(item);
        return !list.isEmpty() && !list.contains(item) ? "past" : null;
    }

    //=======================================
    /**
     * The grammar.
     *
     * @return the grammar
     */
    public Grammar grammar() { return grammar; }

    //=======================================
    /**
     * The singular forms of a word ("dogs" gives "dog").
     *
     * @param word the word
     * @return the forms
     */
    public List<String> singularsOf(String word) { return singulars(word.toLowerCase()); }

    //=======================================
    /**
     * Decide whether a word is a form of a verb ("ate", "fixes").
     *
     * @param word the word
     * @return true if it is a form of be or of a verb with WordNet senses
     */
    public boolean isVerbForm(String word) {
        String item = word.toLowerCase();
        if (BE_FORMS.contains(item)) return true;
        for (String lemma : verbLemmas(item)) if (!grammar.wordNetSenses('v', lemma).isEmpty()) return true;
        return false;
    }

    //=======================================
    /**
     * Decide whether a symbol is one of this project's own terms that sigma-rs would not know.
     * None is: the project's terms are declared in data/*.kif, which sigma-rs is given too.
     *
     * @param sym the symbol
     * @return false
     */
    public boolean isLexiconTerm(String sym) {
        return false;      // the project's terms are declared in data/*.kif, which sigma-rs is given too
    }

    private static final Pattern SYMBOL = Pattern.compile("(?<![?\\w$-])([A-Za-z][\\w-]*)");
    private static final Set<String> LOGICAL = Set.of("and", "or", "not", "exists", "forall", "=>", "<=>", "equal");

    /**
     * The symbols of a formula that are neither terms of the grammar's
     * taxonomy (SUMO, and the declarations in data/*.kif) nor constants for
     * names, which the formula itself introduces with (names "Roaring Creek"
     * RoaringCreek). A word WordNet maps to a term the loaded SUMO files do not
     * define is no term either.
     * A noun phrase never makes a term, so a reading with any such symbol,
     * whichever construction built it, is not a translation.
     */

    //=======================================
    /**
     * The symbols of a formula that are neither terms of the grammar's taxonomy (SUMO, and the
     * declarations in data/*.kif) nor relations with a template, nor constants for names that
     * the formula itself introduces with (names "Roaring Creek" RoaringCreek). A reading with
     * any such symbol, whichever construction built it, is not a translation.
     *
     * @param kif the formula
     * @return the symbols, in order of first occurrence
     */
    List<String> unknownSymbols(String kif) {
        if (templateRelations == null) {                 // relations SUMO gives English for (a format), declared or not
            templateRelations = new HashSet<>();
            for (Template template : grammar.templates()) templateRelations.add(template.relation);
        }
        List<String> out = new ArrayList<>();
        Matcher match = SYMBOL.matcher(kif.replaceAll("\"[^\"]*\"", "\"\""));
        while (match.find()) {
            String text = match.group(1);
            if (LOGICAL.contains(text) || tax.isKnown(text) || templateRelations.contains(text) || out.contains(text)) continue;
            if (kif.contains("\" " + text + ")")) continue;                 // (names "..." T): a proper noun
            out.add(text);
        }
        return out;
    }

    //=======================================
    /**
     * Read a sentence: an adverb of frequency first; otherwise the modal readings and the
     * plain readings, merged.
     *
     * @param sentence the sentence
     * @return the readings, best first
     */
    private List<Result> parse0(String sentence) {
        if (innerDepth == 0) {
            List<Result> freq = frequencyReadings(sentence);
            if (!freq.isEmpty()) return freq;          // "usually" is how likely, never a manner
        }
        List<Result> modal = innerDepth == 0 ? modalReadings(sentence) : List.of();
        List<Result> plain = parsePlain(sentence);
        if (modal.isEmpty()) return plain;
        Map<String, Result> all = new LinkedHashMap<>();
        for (Result result : modal) all.merge(result.kif, result, (left, right) -> left.score >= right.score ? left : right);
        for (Result result : plain) all.merge(result.kif, result, (left, right) -> left.score >= right.score ? left : right);
        List<Result> out = new ArrayList<>(all.values());
        out.sort(Comparator.comparingDouble((Result result) -> -result.score).thenComparing(result -> result.kif));
        return out.size() > maxResults ? out.subList(0, maxResults) : out;
    }

    // ------------------------------------------------------------------ kinship nouns

    private boolean inKinship;
    /** Nouns of family relations, each a SUMO relation of the same name with an "X is the N of Y" template. */
    static final Set<String> KINSHIP = Set.of("mother", "father", "parent", "son", "daughter", "brother", "sister",
        "sibling", "uncle", "aunt", "niece", "nephew", "grandfather", "grandmother", "grandparent", "husband", "wife", "spouse");

    //=======================================
    /**
     * Rewrite family relations as the relations they name: "Mary is John's mother." and
     * "John's mother is Mary." become "Mary is the mother of John."; "Mary is my mother."
     * becomes "Mary is the mother of me."; "Mary is a mother." becomes "Mary is the mother of
     * someone." (rather than an instance of an attribute).
     *
     * @param sentence the sentence
     * @return the rewrite, or null if the sentence is none of these
     */
    private String kinshipRewrite(String sentence) {
        String item = sentence.strip().replaceAll("[.!]$", "");
        String be = "(is|was|are|were|will be)";
        Matcher match = Pattern.compile("^(.+?) " + be + " (.+?)(?:'s|s') (\\w+)$").matcher(item);
        if (match.matches() && !match.group(3).contains(" of "))            // any noun: "Mary is John's friend" too
            return match.group(1) + " " + match.group(2) + " the " + match.group(4).toLowerCase() + " of " + ownerPhrase(match.group(3)) + ".";
        match = Pattern.compile("^(.+?)(?:'s|s') (\\w+) " + be + " (.+)$").matcher(item);
        if (match.matches() && match.group(1).split(" ").length <= 3)       // "John's mother is Mary.", "The professor's son is Mark."
            return capitalize(match.group(4)) + " " + match.group(3) + " the " + match.group(2).toLowerCase() + " of " + ownerPhrase(match.group(1)) + ".";
        match = Pattern.compile("(?i)^(.+?) " + be + " (my|your|our|his|her|their) (\\w+)$").matcher(item);   // "Mary is my mother."
        if (match.matches() && KINSHIP.contains(match.group(4).toLowerCase()))
            return match.group(1) + " " + match.group(2) + " the " + match.group(4).toLowerCase() + " of "
                   + Map.of("my", "me", "your", "you", "our", "us", "his", "him", "her", "her", "their", "them").get(match.group(3).toLowerCase()) + ".";
        match = Pattern.compile("(?i)^(.+?) " + be + " (?:a|an) (\\w+)$").matcher(item);
        if (match.matches() && KINSHIP.contains(match.group(3).toLowerCase()))
            return match.group(1) + " " + match.group(2) + " the " + match.group(3).toLowerCase() + " of someone.";
        return null;
    }

    //=======================================
    /**
     * Write the owner of a possessive in the middle of a sentence: "The professor" becomes
     * "the professor".
     *
     * @param owner the owner's words
     * @return the phrase
     */
    private static String ownerPhrase(String owner) {
        String out = owner.strip();
        if (out.matches("(?i)(the|a|an) .*")) return out.substring(0, 1).toLowerCase() + out.substring(1);
        return out;
    }

    // ------------------------------------------------------------------ appositions

    private boolean inApposition;
    private static final Set<String> APPOSITION_STARTS = Set.of("a", "an", "the", "my", "your", "his", "her", "its", "our", "their");
    private static final Set<String> NOT_IN_APPOSITION = Set.of("who", "whom", "whose", "which", "that", "is", "are", "was", "were",
        "and", "or", "but", "when", "where", "while", "if", "because", "although", "though", "since", "after", "before");

    //=======================================
    /**
     * Read a sentence with an apposition: "John, a carpenter, fixed the table quickly." has
     * NP2 ("a carpenter") after NP1 ("John"), between commas (or a comma and the end). The
     * sentence without it ("John fixed the table quickly.") and the copula "NP1 is NP2."
     * ("John is a carpenter.") are translated, and their formulas joined with NP1's variable
     * shared: ... (attribute ?JOHN Carpenter) .... A possessive NP2 is read as "the N of X"
     * ("the professor's son": the son of the professor). Side effect: marks the parser as
     * inside an apposition while it reads the parts.
     *
     * @param sentence the sentence
     * @return the readings, best first; empty if there is no apposition or either part has no
     *         translation (the language model's simplification is then the backup)
     */
    private List<Result> appositionReadings(String sentence) {
        List<String> terms = Tokenizer.tokenize(sentence);
        String end = sentence.strip().matches(".*[.!]$") ? sentence.strip().substring(sentence.strip().length() - 1) : ".";
        if (sentence.strip().endsWith("?")) return List.of();
        int[] span = appositionSpan(terms);
        if (span == null) return List.of();
        int comma = span[0], close = span[1];
        List<Integer> starts = appositionStarts(terms, comma);
        if (starts.isEmpty()) return List.of();
        List<String> main = new ArrayList<>(terms.subList(0, comma));
        if (close < terms.size()) main.addAll(terms.subList(close + 1, terms.size()));
        if (main.size() < 2 || FREQUENCY.containsKey(terms.get(0).toLowerCase())) return List.of();   // "Usually, the dog barks."
        String mainSentence = join(main) + end;
        String np2Text = appositionPredicate(join(terms.subList(comma + 1, close)));
        inApposition = true;
        try {
            List<Result> mains = parse(mainSentence);
            if (mains.isEmpty()) return List.of();
            for (int start : starts) {
                List<String> np1 = terms.subList(start, comma);
                List<Result> cops = parse(capitalize(join(np1)) + " is " + np2Text + ".");
                if (cops.isEmpty()) continue;
                List<Result> out = new ArrayList<>();
                for (Result result : mains.subList(0, Math.min(3, mains.size())))
                    for (Result copula : cops.subList(0, Math.min(2, cops.size()))) {
                        Result joined = joinApposition(result, copula, np1);
                        if (joined != null) out.add(joined);
                    }
                if (out.isEmpty()) continue;
                Map<String, Result> all = new LinkedHashMap<>();
                for (Result result : out) all.merge(result.kif, result, (left, right) -> left.score >= right.score ? left : right);
                out = new ArrayList<>(all.values());
                out.sort(Comparator.comparingDouble((Result result) -> -result.score).thenComparing(result -> result.kif));
                return out.size() > maxResults ? out.subList(0, maxResults) : out;
            }
            return List.of();
        } finally {
            inApposition = false;
        }
    }

    //=======================================
    /**
     * Find an apposition in a sentence: the first comma, and the second comma (or the end)
     * after a short noun phrase that starts with a determiner or has a possessive, and is not
     * a clause or a list.
     *
     * @param terms the sentence's tokens
     * @return {position of the first comma, position of the second}, or null if there is none
     */
    private static int[] appositionSpan(List<String> terms) {
        int comma = terms.indexOf(",");
        if (comma < 1) return null;
        int close = comma + 1;
        while (close < terms.size() && !terms.get(close).equals(",")) close++;
        List<String> np2 = terms.subList(comma + 1, close);
        if (np2.isEmpty() || np2.size() > 7) return null;
        boolean poss = false;
        for (String word : np2) {
            if (NOT_IN_APPOSITION.contains(word.toLowerCase())) return null;
            if (word.endsWith("'s") || word.endsWith("s'")) poss = true;
        }
        if (!APPOSITION_STARTS.contains(np2.get(0).toLowerCase()) && !poss) return null;
        if (close < terms.size() - 1 && Set.of("and", "or").contains(terms.get(close + 1).toLowerCase())) return null;   // a list
        if (close == terms.size() - 1) return null;
        return new int[]{comma, close};
    }

    //=======================================
    /**
     * Find where NP1 may start: within a run of capitalized words before the comma (each
     * start is tried), or at the nearest determiner within five words before it.
     *
     * @param terms the sentence's tokens
     * @param comma the position of the first comma
     * @return the possible starts, in order
     */
    private static List<Integer> appositionStarts(List<String> terms, int comma) {
        // NP1: the name, or the noun phrase from its determiner, just before the comma
        List<Integer> starts = new ArrayList<>();
        if (Character.isUpperCase(terms.get(comma - 1).charAt(0)) && !DETERMINERS.contains(terms.get(comma - 1).toLowerCase())) {
            int first = comma - 1;
            while (first > 0 && Character.isUpperCase(terms.get(first - 1).charAt(0)) && !DETERMINERS.contains(terms.get(first - 1).toLowerCase()))
                first--;
            for (int pos = first; pos < comma; pos++) starts.add(pos);
        } else {
            for (int pos = comma - 1; pos >= Math.max(0, comma - 5); pos--)
                if (APPOSITION_STARTS.contains(terms.get(pos).toLowerCase())) { starts.add(pos); break; }
        }
        return starts;
    }

    //=======================================
    /**
     * Make the predicate of the copula from NP2: "the professor's son" becomes "the son of the
     * professor", "my brother" becomes "the brother of me".
     *
     * @param np2Text the apposition's words
     * @return the predicate noun phrase
     */
    private static String appositionPredicate(String np2Text) {
        // the copula: "the professor's son" -> "the son of the professor"
        Matcher possessive = Pattern.compile("^(.*?)(?:'s|s') (.+)$").matcher(np2Text);
        if (possessive.matches()) {
            String owner = possessive.group(1);          // "the boys' mother": the owner is "the boys"
            String ownerText = owner.matches("(?i)(the|a|an) .*") ? owner.substring(0, 1).toLowerCase() + owner.substring(1) : owner;
            String pronoun = Map.of("my", "me", "your", "you", "his", "him", "her", "her", "its", "it", "our", "us", "their", "them")
                                .get(ownerText.toLowerCase());
            np2Text = "the " + possessive.group(2) + " of " + (pronoun != null ? pronoun : ownerText);
        }
        Matcher mine = Pattern.compile("(?i)^(my|your|our) (.+)$").matcher(np2Text);       // "my brother": the brother of me
        if (mine.matches())
            np2Text = "the " + mine.group(2) + " of " + Map.of("my", "me", "your", "you", "our", "us").get(mine.group(1).toLowerCase());
        return np2Text;
    }

    //=======================================
    /**
     * Join words into a sentence, with no space before punctuation.
     *
     * @param words the words
     * @return the text
     */
    private static String join(List<String> words) {
        return String.join(" ", words).replaceAll(" ([.,;!?])", "$1");
    }

    //=======================================
    /**
     * Find NP1's variable (or constant) in a translation: by its name, by the noun its
     * variable was named from, or as a SUMO constant.
     *
     * @param result the translation
     * @param np1 NP1's words
     * @return the variable or constant, or null
     */
    private String subjectIn(Result result, List<String> np1) {
        String text = String.join(" ", np1);
        Matcher match = Pattern.compile("\\(names \"" + Pattern.quote(text) + "\" (\\?[\\w-]+)\\)").matcher(result.kif);
        if (match.find()) return match.group(1);
        String head = np1.get(np1.size() - 1).toLowerCase();
        if (result.heads != null)
            for (Map.Entry<String, String> entry : result.heads.entrySet())
                if (entry.getValue() != null && (entry.getValue().equalsIgnoreCase(head) || singularsOf(head).contains(entry.getValue().toLowerCase())))
                    return entry.getKey();
        if (Character.isUpperCase(text.charAt(0))) {           // a SUMO constant: Scotland
            for (Object first : flatAtoms(KifCompare.parse(result.kif)))
                if (first instanceof List<?> list) for (Object item : list)
                    if (item instanceof String sym && !sym.startsWith("?") && !sym.startsWith("\"")
                        && (sym.equalsIgnoreCase(text.replace(" ", "")) || grammar.lookupTerm(Tokenizer.key(Tokenizer.tokenizeLower(text))).contains(sym)))
                        return sym;
        }
        return null;
    }

    //=======================================
    /**
     * List the conjuncts of a formula at its top: inside its outermost "exists" and "and".
     *
     * @param term the formula, as a tree
     * @return the conjuncts
     */
    private static List<Object> flatAtoms(Object term) {
        List<Object> out = new ArrayList<>();
        if (term instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof String head) {
            if (head.equals("and")) { for (Object item : list.subList(1, list.size())) out.addAll(flatAtoms(item)); return out; }
            if (head.equals("exists") && list.size() == 3) return flatAtoms(list.get(2));
        }
        out.add(term);
        return out;
    }

    //=======================================
    /**
     * The variables of a formula's outermost existential quantifier.
     *
     * @param term the formula, as a tree
     * @return the variables (none if it does not start with exists)
     */
    private static List<String> varsOf(Object term) {
        List<String> out = new ArrayList<>();
        if (term instanceof List<?> list && list.size() == 3 && "exists".equals(list.get(0)) && list.get(1) instanceof List<?> vars)
            for (Object value : vars) out.add((String) value);
        return out;
    }

    //=======================================
    /**
     * Rename variables in a tree.
     *
     * @param term the tree
     * @param renaming the new name of each variable renamed
     * @return the new tree
     */
    private static Object renameVars(Object term, Map<String, String> renaming) {
        if (term instanceof String text) return renaming.getOrDefault(text, text);
        List<Object> out = new ArrayList<>();
        for (Object item : (List<?>) term) out.add(renameVars(item, renaming));
        return out;
    }

    //=======================================
    /**
     * Join the main sentence's formula and the copula's into one, sharing NP1's variable: the
     * copula's other variables are renamed apart, and the variables are quantified together.
     *
     * @param main the main sentence's reading
     * @param cop the copula's reading
     * @param np1 NP1's words
     * @return the joined reading (scored as the main reading plus half the copula's), or null
     *         if NP1 is not found at the top of both
     */
    private Result joinApposition(Result main, Result cop, List<String> np1) {
        String mainVar = subjectIn(main, np1), copVar = subjectIn(cop, np1);
        if (mainVar == null || copVar == null || mainVar.startsWith("?") != copVar.startsWith("?")) return null;
        Object mainTree, copTree;
        try { mainTree = KifCompare.parse(main.kif); copTree = KifCompare.parse(cop.kif); } catch (RuntimeException error) { return null; }
        List<String> mainVars = varsOf(mainTree), copVars = varsOf(copTree);
        if (mainVar.startsWith("?") && !mainVars.contains(mainVar)) return null;              // not at the top: inside a negation, say
        if (copVar.startsWith("?") && !copVars.contains(copVar)) return null;
        Map<String, String> renaming = new HashMap<>();
        renaming.put(copVar, mainVar);
        Set<String> used = new HashSet<>(mainVars);
        Matcher varMatch = Pattern.compile("\\?[\\w-]+").matcher(main.kif);
        while (varMatch.find()) used.add(varMatch.group());
        for (String value : copVars) {
            if (value.equals(copVar)) continue;
            String fresh = value;
            for (int pos = 2; used.contains(fresh); pos++) fresh = value + pos;
            used.add(fresh);
            renaming.put(value, fresh);
        }
        List<String> vars = new ArrayList<>(mainVars);
        for (String value : copVars) if (!value.equals(copVar)) vars.add(renaming.get(value));
        LinkedHashSet<String> conj = new LinkedHashSet<>();
        for (Object item : flatAtoms(mainTree)) conj.add(KifCompare.str(item));
        for (Object item : flatAtoms(renameVars(copTree, renaming))) conj.add(KifCompare.str(item));
        String body = conj.size() == 1 ? conj.iterator().next() : "(and " + String.join(" ", conj) + ")";
        String kif = vars.isEmpty() ? body : "(exists (" + String.join(" ", vars) + ") " + body + ")";
        List<String> unknown = new ArrayList<>(main.unknownTerms);
        unknown.addAll(cop.unknownTerms);
        Map<String, String> heads = new HashMap<>();
        if (cop.heads != null)
            for (Map.Entry<String, String> entry : cop.heads.entrySet()) heads.put(renaming.getOrDefault(entry.getKey(), entry.getKey()), entry.getValue());
        if (main.heads != null) heads.putAll(main.heads);
        return new Result(kif, main.score + cop.score / 2, dedupe(unknown)).withHeads(heads);
    }

    // ------------------------------------------------------------------ adverbs of frequency

    /** Adverbs of frequency, and the ProbabilityAttribute each gives the event's happening. */
    static final Map<String, String> FREQUENCY = Map.ofEntries(
        Map.entry("usually", "Likely"), Map.entry("often", "Likely"), Map.entry("frequently", "Likely"),
        Map.entry("generally", "Likely"), Map.entry("normally", "Likely"), Map.entry("typically", "Likely"),
        Map.entry("commonly", "Likely"), Map.entry("mostly", "Likely"),
        Map.entry("rarely", "Unlikely"), Map.entry("infrequently", "Unlikely"), Map.entry("seldom", "Unlikely"),
        Map.entry("hardly ever", "Unlikely"), Map.entry("scarcely ever", "Unlikely"));

    //=======================================
    /**
     * Read a sentence with an adverb of frequency: "John usually eats bread.", "Usually, John
     * eats bread.", "John eats bread infrequently.". The clause without the adverb is F, and
     * the adverb says how likely it is: (modalAttribute F Likely) or (modalAttribute F
     * Unlikely). The subject stays outside, as with the other modal readings, so that a later
     * pronoun can refer to it; what the clause introduces stays inside. The clause is read
     * without tense: it says what is usual, not what happened once.
     *
     * @param sentence the sentence
     * @return the readings, best first; empty if the sentence has no adverb of frequency, has a
     *         negation ("does not usually", left to the other readings), or has a template whose
     *         own words include the adverb
     */
    private List<Result> frequencyReadings(String sentence) {
        List<String> words = new ArrayList<>(Tokenizer.tokenize(sentence));
        if (words.isEmpty() || words.get(words.size() - 1).equals("?")) return List.of();
        int[] found = findFrequencyAdverb(words);
        if (found == null) return List.of();
        int at = found[0], len = found[1];
        String attr = FREQUENCY.get(String.join(" ", words.subList(at, at + len)).toLowerCase());
        for (String word : words) if (word.equalsIgnoreCase("not") || word.equalsIgnoreCase("n't") || word.equalsIgnoreCase("never")) return List.of();
        if (templateHasAdverb(sentence, words.get(at).toLowerCase())) return List.of();
        String plain = withoutAdverb(words, at, len);
        if (plain == null) return List.of();
        List<Result> out = frequencyWithSubject(plain, attr);
        if (out.isEmpty()) out = frequencyWithoutSubject(plain, attr);
        out.sort(Comparator.comparingDouble((Result result) -> -result.score).thenComparing(result -> result.kif));
        return out.size() > maxResults ? out.subList(0, maxResults) : out;
    }

    //=======================================
    /**
     * Find the first adverb of frequency in a sentence, of one word ("usually") or two ("hardly
     * ever").
     *
     * @param words the sentence's tokens
     * @return {its position, its number of words}, or null if there is none
     */
    private static int[] findFrequencyAdverb(List<String> words) {
        for (int index = 0; index < words.size(); index++) {
            String word = words.get(index).toLowerCase();
            if (index + 1 < words.size() && FREQUENCY.containsKey(word + " " + words.get(index + 1).toLowerCase())) return new int[]{index, 2};
            if (FREQUENCY.containsKey(word)) return new int[]{index, 1};
        }
        return null;
    }

    //=======================================
    /**
     * Decide whether a template matches the sentence using the adverb as one of its own words
     * ("%1 is typically a part of %2"); that template is then the reading. Side effect: the
     * parser's state is set to the sentence's words.
     *
     * @param sentence the sentence
     * @param advWord the adverb, in lower case
     * @return true if a template uses it
     */
    private boolean templateHasAdverb(String sentence, String advWord) {
        // a template whose own words include the adverb ("%1 is typically a part of %2": typicalPart) is the reading
        normalize(Tokenizer.tokenize(sentence));
        memo = new HashMap<>();
        varClass = new HashMap<>();
        for (Reading reading : templateSpan(0, toks.length, 0, false))
            for (int pos = reading.words.nextSetBit(0); pos >= 0; pos = reading.words.nextSetBit(pos + 1))
                if (pos < toks.length && toks[pos].equalsIgnoreCase(advWord))
                    return true;        // (also when its argument types do not fit: the template is what was meant)
        return false;
    }

    //=======================================
    /**
     * Remove the adverb, and a comma it leaves behind, from a sentence.
     *
     * @param words the sentence's tokens
     * @param at the adverb's position
     * @param len the adverb's number of words
     * @return the sentence without it, or null if fewer than two words remain
     */
    private static String withoutAdverb(List<String> words, int at, int len) {
        List<String> rest = new ArrayList<>(words);
        for (int pos = 0; pos < len; pos++) rest.remove(at);
        if (at < rest.size() && rest.get(at).equals(",")) rest.remove(at);        // "Usually, John ..."
        if (at > 0 && at <= rest.size() && rest.get(at - 1).equals(",")
            && (at == rest.size() || Set.of(".", "!").contains(rest.get(at)))) rest.remove(at - 1);   // "..., usually."
        if (!rest.isEmpty() && at == 0) rest.set(0, capitalize(rest.get(0)));
        if (rest.size() < 2) return null;
        return String.join(" ", rest).replaceAll(" ([.,;!?])", "$1");
    }

    //=======================================
    /**
     * Read a sentence that had an adverb of frequency with its subject kept outside: the
     * subject is the words before the first verb. "It is rarely cold." is read as the weather.
     *
     * @param plain the sentence without the adverb
     * @param attr Likely or Unlikely
     * @return the readings (empty if no subject and verb are found)
     */
    private List<Result> frequencyWithSubject(String plain, String attr) {
        // the subject is what comes before the first verb
        List<String[]> pairs = Tokenizer.normalize(Tokenizer.tokenize(plain));
        int count = pairs.size();
        String[] tokens = new String[count], lower = new String[count];
        for (int index = 0; index < count; index++) { tokens[index] = pairs.get(index)[0]; lower[index] = pairs.get(index)[1]; }
        int end = count;
        while (end > 0 && Set.of(".", "!", ";").contains(tokens[end - 1])) end--;
        List<Result> out = new ArrayList<>();
        Result weather = lower[0].equals("it") ? weather(Tokenizer.tokenize(plain).toArray(new String[0])) : null;
        if (weather != null) {                                   // "It is rarely cold.": the weather here
            out.add(new Result("(modalAttribute " + weather.kif + " " + attr + ")", weather.score + 1.5, weather.unknownTerms));
            return out;
        }
        for (int mid = 1; mid < end && out.isEmpty(); mid++) {
            if (verbLemmas(lower[mid]).isEmpty() && !BE_FORMS.contains(lower[mid])) continue;
            if (DETERMINERS.contains(lower[mid - 1])) continue;                     // "the walk", "a drive"
            List<Result> results = modal(plain, tokens, lower, 0, mid, null, mid, end, "frequency:" + attr, false, Integer.MAX_VALUE);
            out.addAll(results);
            if (!results.isEmpty() || !Character.isUpperCase(tokens[0].charAt(0)) || mid > 3) break;
        }
        return out;
    }

    //=======================================
    /**
     * Read a sentence that had an adverb of frequency as a whole: (modalAttribute F Likely),
     * with F read without tense.
     *
     * @param plain the sentence without the adverb
     * @param attr Likely or Unlikely
     * @return the readings
     */
    private List<Result> frequencyWithoutSubject(String plain, String attr) {
        // no subject to keep outside ("It is raining."): the whole clause is the formula
        List<Result> inner;
        TenseMode saved = tenseMode;
        innerDepth++;
        try {
            tenseMode = TenseMode.IGNORE;
            inner = parsePlain(plain);
        } finally {
            tenseMode = saved;
            innerDepth--;
        }
        List<Result> out = new ArrayList<>();
        for (Result result : inner)
            out.add(new Result("(modalAttribute " + result.kif + " " + attr + ")", result.score + 1.5, result.unknownTerms).withHeads(result.heads));
        return out;
    }

    // ------------------------------------------------------------------ adverbs and adjectives

    /** Words ending in -ly that are not adverbs of manner placed before a verb. */
    private static final Set<String> NOT_MANNER = Set.of("only", "early", "likely", "unlikely", "family", "fly", "ally",
        "july", "italy", "really", "infrequently", "frequently", "generally", "normally", "typically", "commonly",
        "mostly", "seldom", "nearly", "rarely", "hardly", "barely", "merely", "simply", "truly", "usually",
        "actually", "certainly", "probably", "possibly", "clearly", "apparently", "obviously", "recently", "finally",
        "already", "daily", "weekly", "monthly", "yearly", "supply", "reply", "apply", "rely", "lily", "holy", "ugly",
        "silly", "jelly", "belly", "bully", "rally", "tally");

    //=======================================
    /**
     * Move an adverb of manner that comes just before a verb to the end of its clause (before
     * "and", "or", "but", a comma or the full stop), where it is read as (manner ?E Quick):
     * "John quickly throws the ball." becomes "John throws the ball quickly.".
     *
     * @param sentence the sentence
     * @return the new sentence, or null if there is no such adverb
     */
    private String adverbAfterClause(String sentence) {
        String[] tokens = Tokenizer.tokenize(sentence).toArray(new String[0]);
        for (int pos = 1; pos + 1 < tokens.length; pos++) {
            String word = tokens[pos].toLowerCase();
            if (!word.endsWith("ly") || word.length() < 4 || NOT_MANNER.contains(word)) continue;
            if (grammar.wordNetSenses('r', word).isEmpty() && adjectiveOfAdverb(word) == null) continue;
            String next = tokens[pos + 1].toLowerCase();
            if (verbLemmas(next).isEmpty() && !BE_FORMS.contains(next)) continue;
            if (DETERMINERS.contains(tokens[pos - 1].toLowerCase())) continue;          // "the lovely house"
            int end = pos + 1;
            while (end < tokens.length && !Set.of("and", "or", "but", ",", ";", ".", "!", "?", "then").contains(tokens[end].toLowerCase())) end++;
            List<String> out = new ArrayList<>(Arrays.asList(tokens));
            String adv = out.remove(pos);
            out.add(end - 1, adv);
            return String.join(" ", out).replaceAll(" ([.,;!?])", "$1");
        }
        return null;
    }

    //=======================================
    /**
     * The adjective an adverb is made from: quickly gives quick, happily happy, carefully
     * careful, gently gentle.
     *
     * @param adv the adverb
     * @return the adjective, or null if none is known
     */
    private String adjectiveOfAdverb(String adv) {
        if (!adv.endsWith("ly") || adv.length() < 4) return null;
        String stem = adv.substring(0, adv.length() - 2);
        List<String> candidates = new ArrayList<>();
        if (stem.endsWith("i")) candidates.add(stem.substring(0, stem.length() - 1) + "y");      // happily
        if (adv.endsWith("ally")) candidates.add(adv.substring(0, adv.length() - 4) + "al");    // ? "basically" -> basical (rare)
        if (adv.endsWith("bly") || adv.endsWith("ply") || adv.endsWith("tly") || adv.endsWith("dly") || adv.endsWith("gly"))
            candidates.add(adv.substring(0, adv.length() - 1) + "e");                              // gently -> gentle, simply
        candidates.add(stem);
        for (String candidate : candidates) if (!grammar.wordNetSenses('a', candidate).isEmpty() || tax.isKnown(capitalize(candidate))) return candidate;
        return null;
    }

    //=======================================
    /**
     * Make the first letter of a word upper case.
     *
     * @param word the word
     * @return the word, capitalized
     */
    private static String capitalize(String word) { return word.isEmpty() ? word : Character.toUpperCase(word.charAt(0)) + word.substring(1); }

    //=======================================
    /**
     * The SUMO attributes an adverb names: first the one named after its adjective (slowly
     * gives Slow, quickly Quick), then the adjective's WordNet senses that are attributes
     * (happily gives Happiness).
     *
     * @param adv the adverb
     * @return the attributes (empty if none)
     */
    private List<String> adverbAttributes(String adv) {
        List<String> out = new ArrayList<>();
        String adj = adjectiveOfAdverb(adv);
        if (adj == null) return out;
        String named = capitalize(adj);
        if (tax.isKnown(named) && !tax.isClass(named) && tax.isInstance(named, "Attribute")) out.add(named);
        for (Grammar.WnSense sense : grammar.wordNetSenses('a', adj))
            if (!sense.complement() && !tax.isClass(sense.term()) && tax.isInstance(sense.term(), "Attribute") && !out.contains(sense.term()))
                out.add(sense.term());
        return out;
    }

    private List<String> attributeRelations;

    //=======================================
    /**
     * Narrow each (attribute X V) of a formula to the most specific subrelation of attribute
     * that fits: the one whose own declared second argument type is the most specific class of
     * V, and whose first argument admits X. Colors give (color ?C Green), device states
     * (deviceState ?T DeviceOn).
     *
     * @param kif the formula
     * @return the new formula, or the same one when no subrelation fits
     */
    String specificAttributes(String kif) {
        if (!kif.contains("(attribute ")) return kif;
        Object term;
        try { term = KifCompare.parse(kif); } catch (RuntimeException error) { return kif; }
        Map<String, String> varCls = new HashMap<>();
        collectInstances(term, varCls);
        boolean[] changed = {false};
        Object result = narrowAttributes(term, varCls, changed);
        return changed[0] ? KifCompare.str(result) : kif;
    }

    //=======================================
    /**
     * Collect the class of each variable declared by (instance ?V C) in a formula, the first
     * one found for each.
     *
     * @param term the formula, as a tree
     * @param out where the classes are put (side effect: added to)
     */
    private static void collectInstances(Object term, Map<String, String> out) {
        if (!(term instanceof List<?> list) || list.isEmpty()) return;
        if (list.size() == 3 && "instance".equals(list.get(0)) && list.get(1) instanceof String var && list.get(2) instanceof String cls)
            out.putIfAbsent(var, cls);
        for (Object item : list) collectInstances(item, out);
    }

    //=======================================
    /**
     * Replace each (attribute X V) in a tree by its most specific relation.
     *
     * @param term the tree
     * @param varCls the class of each variable
     * @param changed set to true if anything was replaced (side effect)
     * @return the new tree
     */
    private Object narrowAttributes(Object term, Map<String, String> varCls, boolean[] changed) {
        if (!(term instanceof List<?> list) || list.isEmpty()) return term;
        if (list.size() == 3 && "attribute".equals(list.get(0)) && list.get(1) instanceof String thing && list.get(2) instanceof String value) {
            String rel = specificAttributeRelation(thing, value, varCls);
            if (rel != null) { changed[0] = true; return List.of(rel, thing, value); }
            return term;
        }
        List<Object> out = new ArrayList<>();
        for (Object obj : list) out.add(narrowAttributes(obj, varCls, changed));
        return out;
    }

    //=======================================
    /**
     * Find the most specific subrelation of attribute for a thing and a value.
     *
     * @param item the thing: a variable or constant
     * @param value the value: a variable or constant
     * @param varCls the class of each variable
     * @return the relation, or null if none fits
     */
    private String specificAttributeRelation(String item, String value, Map<String, String> varCls) {
        if (attributeRelations == null) attributeRelations = new ArrayList<>(tax.subrelationsOf("attribute"));
        String valueCls = value.startsWith("?") ? varCls.get(value) : null;
        if (value.startsWith("?") && valueCls == null) return null;
        if (!value.startsWith("?") && (!tax.isKnown(value) || tax.isClass(value))) return null;
        String best = null, bestDomain = null;
        for (String rel : attributeRelations) {
            String valueDomain = tax.ownDomain(rel, 2);
            if (valueDomain == null || valueDomain.equals("Attribute") || !tax.isKnown(valueDomain)) continue;
            boolean fits = value.startsWith("?") ? valueCls.equals(valueDomain) || tax.isSubclass(valueCls, valueDomain) : tax.isInstance(value, valueDomain);
            if (!fits) continue;
            String thingDomain = tax.domain(rel, 1);
            if (thingDomain != null && tax.isKnown(thingDomain)) {
                String thingCls = item.startsWith("?") ? varCls.get(item) : null;
                if (thingCls != null && tax.isKnown(thingCls) && !thingCls.equals(thingDomain) && !tax.isSubclass(thingCls, thingDomain)) continue;
                if (!item.startsWith("?") && tax.isKnown(item) && !tax.isClass(item) && !tax.isInstance(item, thingDomain)) continue;
            }
            if (best == null || tax.isSubclass(valueDomain, bestDomain)) { best = rel; bestDomain = valueDomain; }
        }
        return best;
    }

    // ------------------------------------------------------------------ definitions: "a saw is a tool", "used to"

    //=======================================
    /**
     * Read "A saw is a tool.": an indefinite subject and an indefinite class noun, the
     * definition of a kind: (subclass Saw HandTool). Both nouns must name classes of things
     * (not roles such as "doctor", which are attributes).
     *
     * @param rawWords the sentence's tokens
     * @return the reading, or null if the sentence is not one of these
     */
    private Result genericCopula(String[] rawWords) {
        String text = String.join(" ", rawWords).replaceAll("\\s*[.!]$", "");
        Matcher match = Pattern.compile("(?i)^(?:a|an)\\s+(.+?)\\s+is\\s+(?:a|an)\\s+([a-z][a-z -]*)$").matcher(text);
        if (!match.matches()) return null;
        String sub = classOfNoun(match.group(1).toLowerCase()), sup = classOfNoun(match.group(2).toLowerCase());
        if (sub == null || sup == null || sub.equals(sup)) return null;
        if (!tax.isKnown(sub) || !tax.isKnown(sup) || !tax.isClass(sub) || !tax.isClass(sup)) return null;
        if (tax.isSubclass(sub, "Attribute") || tax.isSubclass(sup, "Attribute")) return null;
        if (tax.isSubclass(sup, sub)) return null;                       // "an animal is a dog": not a definition
        if (roleNoun(match.group(2).toLowerCase()) || roleNoun(match.group(1).toLowerCase())) return null;   // "a man is a doctor"
        return new Result("(subclass " + sub + " " + sup + ")", 20, List.of());
    }

    //=======================================
    /**
     * Decide whether a noun names a role, an attribute of a person ("doctor": a Human with the
     * attribute Doctor).
     *
     * @param noun the noun
     * @return true if it does
     */
    private boolean roleNoun(String noun) {
        List<String> forms = new ArrayList<>(List.of(noun));
        forms.addAll(singulars(noun));
        for (String form : forms)
            for (String text : grammar.lookupTerm(form))
                if (!tax.isClass(text) && tax.isKnown(text) && tax.isInstance(text, "Attribute")) return true;
        return false;
    }

    /** Objects that say nothing about what a thing is used on: "used to cut things". */
    private static final Set<String> VAGUE_OBJECTS = Set.of("things", "thing", "stuff", "something", "anything",
        "objects", "items", "materials", "material");

    //=======================================
    /**
     * Read "A saw is used to cut things." or "Saws are used for cutting wood.": the thing is
     * the instrument of the process, and that is its purpose:
     * (=> (instance ?S Saw) (hasPurpose ?S (exists (?C) (and (instance ?C Cutting) (instrument ?C ?S))))).
     * A definite or named subject gives (hasPurpose X ...) for that one thing. Only for
     * Objects (the first argument of hasPurpose is Physical, and a process has no instrument).
     * A vague object ("things") is dropped.
     *
     * @param rawWords the sentence's tokens
     * @return the reading, or null if the sentence is not one of these
     */
    private Result usedFor(String[] rawWords) {
        String text = String.join(" ", rawWords).replaceAll("\\s*[.!]$", "");
        Matcher match = Pattern.compile("(?i)^(.+?)\\s+(?:is|are|was|were)\\s+(?:mainly\\s+|mostly\\s+|often\\s+|usually\\s+)?used\\s+(to|for)\\s+(.+)$")
                           .matcher(text);
        if (!match.matches()) return null;
        String subject = match.group(1);
        List<String> words = new ArrayList<>(Arrays.asList(match.group(3).split("\\s+")));
        String verb = words.remove(0).toLowerCase();
        if (match.group(2).equalsIgnoreCase("for") && !verb.endsWith("ing")) return null;       // "used for wood"
        List<String> lemmas = verbLemmas(verb);
        if (lemmas.isEmpty()) return null;
        dropVagueObject(words);
        UsedThing used = usedThing(subject);
        if (used == null) return null;
        String purpose = purposeWith(lemmas.get(0), words, used.thing);
        if (purpose == null) return null;
        if (used.opened == null)
            return new Result("(=> (instance " + used.thing + " " + used.cls + ") (hasPurpose " + used.thing + " " + purpose + "))", 20, List.of());
        used.opened.conj.add("(hasPurpose " + used.opened.patient + " " + purpose + ")");
        return new Result(used.opened.closed(), 20, List.of());
    }

    //=======================================
    /**
     * Remove a vague object ("things", "something") and a determiner left at the end of a verb
     * phrase. Side effect: changes the list.
     *
     * @param words the verb phrase's words after the verb
     */
    private static void dropVagueObject(List<String> words) {
        while (!words.isEmpty() && VAGUE_OBJECTS.contains(words.get(words.size() - 1).toLowerCase())
               && (words.size() == 1 || DETERMINERS.contains(words.get(words.size() - 2).toLowerCase())))
            words.remove(words.size() - 1);
        if (words.size() == 1 && VAGUE_OBJECTS.contains(words.get(0).toLowerCase())) words.clear();
        if (!words.isEmpty() && DETERMINERS.contains(words.get(words.size() - 1).toLowerCase())) words.remove(words.size() - 1);
    }

    /**
     * The subject of "used to": its class, its variable or constant, and for a particular thing
     * its noun phrase (null for a kind).
     */
    private record UsedThing(String cls, String thing, Open opened) {}

    //=======================================
    /**
     * Read the subject of "used to": a kind ("a saw", "saws") or a particular thing ("the saw",
     * "Excalibur"), which must be an Object.
     *
     * @param subject the subject's words
     * @return the subject, or null if it is neither
     */
    private UsedThing usedThing(String subject) {
        // the subject: a kind ("a saw", "saws") or a particular thing ("the saw", "Excalibur")
        String lowSubj = subject.toLowerCase();
        boolean generic = lowSubj.matches("^(a|an)\\s+.*") || !lowSubj.matches("^(the|this|that|my|your|his|her|its|our|their)\\s+.*")
                          && Character.isLowerCase(subject.charAt(0)) || lowSubj.matches("^[a-z]+s$");
        String noun = lowSubj.replaceFirst("^(a|an)\\s+", "");
        String cls = null;
        Open opened = null;
        if (generic) {
            cls = classOfNoun(noun);
            if (cls == null) for (String singular : singulars(noun)) if ((cls = classOfNoun(singular)) != null) break;
        }
        if (cls == null) {
            if (generic && !lowSubj.matches("^(a|an)\\s+.*") && Character.isLowerCase(subject.charAt(0)) && classOfNoun(noun) == null) return null;
            opened = nounPhrase(subject);
            if (opened == null) return null;
            cls = classOfTerm(opened);
        }
        if (cls == null || !tax.isKnown(cls) || !(cls.equals("Object") || tax.isSubclass(cls, "Object"))) return null;
        String thing = opened == null ? "?" + Character.toUpperCase(cls.charAt(0)) : opened.patient;
        if (thing.equals("?X")) thing = "?OBJ";
        return new UsedThing(cls, thing, opened);
    }

    //=======================================
    /**
     * Make the purpose formula of "used to": someone does the process with the thing as its
     * instrument.
     *
     * @param lemma the verb's base form
     * @param words the verb's object and the rest of the verb phrase
     * @param thing the variable or constant of the thing used
     * @return the formula, or null if the verb phrase cannot be read as a process
     */
    private String purposeWith(String lemma, List<String> words, String thing) {
        // the process, done by someone with the thing
        String clause = "?SOMEONE " + lemma + (words.isEmpty() ? "" : " " + String.join(" ", words));
        Result result = plainBest(clause);
        if (result == null) return null;
        Open process = open(result.kif);
        String event = varOf(process, this::isProcessClass);
        if (event == null) return null;
        process.vars.remove("?SOMEONE");
        process.conj.removeIf(conjunct -> conjunct.matches("^\\(\\w+ \\S+ \\?SOMEONE\\)$") || conjunct.startsWith("(instance ?SOMEONE "));
        if (process.vars.contains(thing)) { renameApart(process, new HashSet<>(Set.of(thing))); event = varOf(process, this::isProcessClass); }
        process.conj.add("(instrument " + event + " " + thing + ")");
        return process.closed();
    }

    /** "on", "off", "open", "closed" as device states. */
    private static final Map<String, String> DEVICE_STATES = Map.of("on", "DeviceOn", "off", "DeviceOff",
        "open", "DeviceOpen", "closed", "DeviceClosed", "switched on", "DeviceOn", "switched off", "DeviceOff",
        "turned on", "DeviceOn", "turned off", "DeviceOff");

    //=======================================
    /**
     * Read "The television is on.": (deviceState ?T DeviceOn), for a device; "not" negates it.
     * SUMO's device states are DeviceOn, DeviceOff, DeviceOpen and DeviceClosed (On is a
     * position: "on the table").
     *
     * @param rawWords the sentence's tokens
     * @return the reading, or null if the sentence is not one of these
     */
    private Result deviceState(String[] rawWords) {
        String text = String.join(" ", rawWords).replaceAll("\\s*[.!]$", "");
        Matcher match = Pattern.compile("(?i)^(.+?)\\s+(?:is|are|was|were)\\s+(not\\s+)?(on|off|open|closed|switched on|switched off|turned on|turned off)$")
                           .matcher(text);
        if (!match.matches()) return null;
        String state = tax.isKnown(DEVICE_STATES.get(match.group(3).toLowerCase())) ? DEVICE_STATES.get(match.group(3).toLowerCase()) : null;
        if (state == null) return null;
        Open opened = nounPhrase(match.group(1));
        if (opened == null) return null;
        String cls = classOfTerm(opened);
        if (cls == null || !tax.isKnown(cls) || !(cls.equals("Device") || tax.isSubclass(cls, "Device"))) return null;
        String atom = "(deviceState " + opened.patient + " " + state + ")";
        opened.conj.add(match.group(2) != null ? "(not " + atom + ")" : atom);
        return new Result(opened.closed(), 20, List.of());
    }

    //=======================================
    /**
     * Read a sentence with the sentence grammar alone (the templates, the copula and event
     * clauses), with none of the special constructions. Side effect: the parser's state for
     * the sentence (its words, the table of readings of spans, the log and the rejections) is
     * replaced.
     *
     * @param sentence the sentence
     * @return the readings, best first
     */
    private List<Result> parsePlain(String sentence) {
        normalize(Tokenizer.tokenize(sentence));
        memo = new HashMap<>();
        varClass = new HashMap<>();
        now = clock != null ? clock : java.time.LocalDateTime.now();
        log = new java.util.LinkedHashSet<>();
        pendingRejections = new java.util.LinkedHashMap<>();
        acceptedProcesses = new HashMap<>();
        if (toks.length == 0) return List.of();

        Map<String, Result> best = new LinkedHashMap<>();
        for (Sem sem : sentence(0, toks.length)) {
            aliases = new HashMap<>();
            String kif = nameVariables(resolveAliases(render(sem.box, new LinkedHashMap<>(), false, true)));
            Result result = new Result(kif, sem.score, dedupe(sem.unknown)).withHeads(lastHeads);
            best.merge(kif, result, (left, right) -> left.score >= right.score ? left : right);
        }
        List<Result> out = new ArrayList<>(best.values());
        out.sort(Comparator.comparingDouble((Result result) -> -result.score).thenComparing(result -> result.kif));
        return out.size() > maxResults ? out.subList(0, maxResults) : out;
    }

    //=======================================
    /**
     * The words of the last sentence parsed that the lexicon has no entry for at all: no SUMO
     * term or WordNet sense, and not a function word, number, name or word for the speaker or
     * the place. A sentence with no reading often has one of these.
     *
     * @return the words (empty if none)
     */
    public List<String> unknownWords() {
        List<String> out = new ArrayList<>();
        if (toks == null) return out;
        for (int mark = 0; mark < toks.length; mark++) {
            String word = low[mark];
            if (!Character.isLetter(word.charAt(0))) continue;
            if (FUNCTION_WORDS.contains(word) || DETERMINERS.contains(word) || QUANTIFIERS.containsKey(word) || BE.contains(word)
                    || DEICTIC.containsKey(word) || POSSESSIVE.containsKey(word) || CLAUSE_OPENERS.contains(word)) continue;
            if (grammar.firstName(word) != null || knownWord(mark)) continue;
            if (!grammar.lookupTerm(singularGuess(word)).isEmpty()) continue;
            if (!grammar.wordNetSenses('n', word).isEmpty()) continue;
            out.add(toks[mark]);
        }
        return out;
    }

    //=======================================
    /**
     * Fit a template's arguments to what their slots are: a Formula slot filled by a class of
     * processes ("prohibits smoking") gets the formula that one happens,
     * (exists (?S) (instance ?S Smoking)); a slot for a class (domainSubclass) filled by an
     * indefinite ("prevented an infection") gets the class itself, and the indefinite's
     * referent is dropped.
     *
     * @param rel the relation
     * @param args the term of each argument position
     * @param refs the referents of the reading (side effect: a dropped referent is removed)
     * @return the new arguments, or the same map if nothing changed
     */
    private Map<Integer, Term> coerceArgs(String rel, Map<Integer, Term> args, List<Ref> refs) {
        Map<Integer, Term> out = null;
        for (Map.Entry<Integer, Term> entry : args.entrySet()) {
            int count = entry.getKey();
            Term term = entry.getValue();
            String dom = tax.domain(rel, count), sub = tax.domainSubclass(rel, count);
            Term repl = null;
            if ("Formula".equals(dom) && term.constant != null && tax.isClass(term.constant) && tax.isSubclass(term.constant, "Process")) {
                String value = "?@nf" + count + term.constant;
                varClass.put(value, term.constant);
                repl = new Term("(exists (" + value + ") (instance " + value + " " + term.constant + "))", term.score, term.unknown,
                                term.refs, null, null);
            } else if (sub != null && term.constant == null && term.varClass != null && term.refs.size() == 1
                       && term.refs.get(0).var.equals(term.kif) && term.refs.get(0).quant == Quant.EXISTS && term.refs.get(0).conds.isEmpty()) {
                refs.remove(term.refs.get(0));
                repl = new Term(term.varClass, term.score, term.unknown, List.of(), term.varClass, null, term.varClass);
            }
            if (repl != null) {
                if (out == null) out = new HashMap<>(args);
                out.put(count, repl);
            }
        }
        return out == null ? args : out;
    }

    // ------------------------------------------------------------------ modality

    /** Nesting depth of modal analysis: the inner clause of a modal is parsed plainly. */
    private int innerDepth = 0;

    /** Verbs of wanting and liking: with an object, wants; with a verb phrase, desires. */
    private static final Set<String> ATTITUDES = Set.of("want", "wants", "wanted", "like", "likes", "liked",
        "love", "loves", "loved", "desire", "desires", "desired", "wish", "wishes", "wished", "enjoy", "enjoys", "enjoyed");

    //=======================================
    /**
     * Read "John wants eggs" or "John likes eggs": (wants John BirdEgg) when the object is a
     * bare plural or mass noun (a kind of thing); (wants John ?C) with (instance ?C Automobile)
     * for "a car". Side effect: the parser's state is set to the sentence's words.
     *
     * @param sentence the sentence
     * @param begin where the subject starts
     * @param until where the subject ends (the verb's position)
     * @param objStart where the object starts
     * @param end where the object ends
     * @return the readings
     */
    private List<Result> wantsObject(String sentence, int begin, int until, int objStart, int end) {
        normalize(Tokenizer.tokenize(sentence));
        memo = new HashMap<>();
        varClass = new HashMap<>();
        aliases = new HashMap<>();
        if (end > toks.length) return List.of();
        List<Term> agents = new ArrayList<>(readTerm(begin, until, 0));
        agents.sort(Comparator.comparingDouble((Term term) -> -term.score));
        boolean bare = !DETERMINERS.contains(low[objStart]) && !POSSESSIVE.containsKey(low[objStart]) && !QUANTIFIERS.containsKey(low[objStart])
                       && !DEICTIC.containsKey(low[objStart]) && Character.isLowerCase(toks[objStart].charAt(0));
        List<Term> objects = new ArrayList<>();
        if (bare) {
            for (Nominal nominal : nounClasses(objStart, end))
                objects.add(new Term(nominal.cls, KNOWN + 0.5 * (end - objStart) + nominal.score, List.of(), List.of(), nominal.cls, null, nominal.cls));
            String phrase = join(objStart, end);
            for (String sym : grammar.lookupTerm(phrase))
                if (tax.isClass(sym))
                    objects.add(new Term(sym, KNOWN + 0.5 * (end - objStart) + PRIOR_WEIGHT * grammar.prior(phrase, sym),
                                         List.of(), List.of(), sym, null, sym));
        } else objects.addAll(readTerm(objStart, end, 0));
        objects.sort(Comparator.comparingDouble((Term term) -> -term.score));
        List<Result> out = new ArrayList<>();
        for (Term agent : agents.subList(0, Math.min(3, agents.size())))
            for (Term object : objects.subList(0, Math.min(3, objects.size()))) {
                if (!(isA(agent, "CognitiveAgent") || isA(agent, "Human") || agent.varClass == null && agent.constant == null)) continue;
                List<Ref> refs = new ArrayList<>(agent.refs);
                refs.addAll(object.refs);
                aliases = new HashMap<>();
                Box box = quantify(refs, List.of(new Atom("(wants " + agent.kif + " " + object.kif + ")")), false);
                String kif = nameVariables(resolveAliases(render(box, new LinkedHashMap<>(), false, true)));
                List<String> unknown = new ArrayList<>(agent.unknown);
                unknown.addAll(object.unknown);
                out.add(new Result(kif, agent.score + object.score + 4, dedupe(unknown)));
            }
        return out;
    }

    // ------------------------------------------------------------------ causation with complex sides

    /**
     * A formula opened up: its existential variables and its conjuncts, with notes used while
     * building causes, effects and purposes (the event's variable, the bearer of a condition,
     * what the event acts on and its words), a score and the new terms.
     */
    private static final class Open {
        final List<String> vars = new ArrayList<>();
        final List<String> conj = new ArrayList<>();
        String event;          // the variable of the process that causes or is caused
        String bearer;         // GENERIC: the free variable a condition holds of
        String patient;        // what the event acts on (for "it")
        String patientText;    // the English for it ("the water")
        boolean generic;
        double score;
        final List<String> unknown = new ArrayList<>();

        //=======================================
        /**
         * Close the formula again: the conjuncts, under an existential quantifier for its
         * variables.
         *
         * @return the formula
         */
        String closed() {
            String body = conj.size() == 1 ? conj.get(0) : "(and " + String.join(" ", conj) + ")";
            return vars.isEmpty() ? body : "(exists (" + String.join(" ", vars) + ") " + body + ")";
        }
    }

    //=======================================
    /**
     * Split (exists (?A ?B) (and C1 C2 ...)) into its variables and conjuncts.
     *
     * @param kif the formula
     * @return the opened formula
     */
    private static Open open(String kif) {
        Open opened = new Open();
        Object term = KifCompare.parse(kif);
        if (term instanceof List<?> list && list.size() == 3 && "exists".equals(list.get(0)) && list.get(1) instanceof List<?> vars) {
            for (Object value : vars) opened.vars.add((String) value);
            term = list.get(2);
        }
        if (term instanceof List<?> list && !list.isEmpty() && "and".equals(list.get(0)))
            for (Object conjunct : list.subList(1, list.size())) opened.conj.add(KifCompare.str(conjunct));
        else opened.conj.add(KifCompare.str(term));
        return opened;
    }

    //=======================================
    /**
     * Find a variable declared (instance ?V C) with C passing a test.
     *
     * @param opened the opened formula
     * @param classTest the test on the class
     * @return the first such variable, or null
     */
    private String varOf(Open opened, java.util.function.Predicate<String> classTest) {
        for (String cond : opened.conj) {
            Matcher match = Pattern.compile("^\\(instance (\\?\\w+) (\\w+)\\)$").matcher(cond);
            if (match.matches() && opened.vars.contains(match.group(1)) && classTest.test(match.group(2))) return match.group(1);
        }
        return null;
    }

    //=======================================
    /**
     * Find the class a variable is declared an instance of.
     *
     * @param opened the opened formula
     * @param var the variable
     * @return the class, or null
     */
    private String classOf(Open opened, String var) {
        for (String cond : opened.conj) {
            Matcher match = Pattern.compile("^\\(instance " + Pattern.quote(var) + " (\\w+)\\)$").matcher(cond);
            if (match.matches()) return match.group(1);
        }
        return null;
    }

    //=======================================
    /**
     * Rename a variable in the conjuncts of an opened formula. Side effect: changes the
     * conjuncts.
     *
     * @param opened the opened formula
     * @param from the old name
     * @param to the new name
     */
    private static void renameVar(Open opened, String from, String to) {
        Pattern pattern = Pattern.compile(Pattern.quote(from) + "(?![\\w-])");
        opened.conj.replaceAll(conjunct -> pattern.matcher(conjunct).replaceAll(Matcher.quoteReplacement(to)));
        opened.vars.replaceAll(value -> value.equals(from) ? to : value);
        if (from.equals(opened.event)) opened.event = to;
        if (from.equals(opened.patient)) opened.patient = to;
    }

    //=======================================
    /**
     * Rename the variables of an opened formula that clash with names already used, so that
     * it can be joined with another. Side effect: changes the formula, and adds its variables'
     * names to used.
     *
     * @param opened the opened formula
     * @param used the names already used
     */
    private static void renameApart(Open opened, Set<String> used) {
        for (String value : new ArrayList<>(opened.vars)) {
            if (!used.contains(value)) { used.add(value); continue; }
            String word;
            int pos = 2;
            do { word = value.replaceAll("\\d+$", "") + pos++; } while (used.contains(word) || opened.vars.contains(word));
            renameVar(opened, value, word);
            used.add(word);
        }
    }

    //=======================================
    /**
     * Read a sentence with the sentence grammar alone (no modal or other special analysis).
     *
     * @param text the sentence
     * @return the best reading, or null if there is none
     */
    private Result plainBest(String text) {
        innerDepth++;
        try {
            List<Result> results = parsePlain(text);
            for (Result result : results) if (Simplifier.invented(result).isEmpty()) return result;    // new names are fine
            return null;
        } finally {
            innerDepth--;
        }
    }

    //=======================================
    /**
     * Read a noun phrase as conjuncts and the term that names it, through the carrier sentence
     * "?Q owns NP".
     *
     * @param np the noun phrase
     * @return the opened formula, with the term as its patient, or null if there is no reading
     */
    private Open nounPhrase(String np) {
        Result result = plainBest("?Q owns " + np);
        if (result == null) return null;
        Open opened = open(result.kif);
        String term = null;
        for (Iterator<String> cursor = opened.conj.iterator(); cursor.hasNext(); ) {
            String cond = cursor.next();
            Matcher match = Pattern.compile("^\\(possesses \\?Q (\\S+)\\)$").matcher(cond);
            if (match.matches()) { term = match.group(1); cursor.remove(); }
        }
        if (term == null) return null;
        opened.patient = term;              // reused here for "the thing the phrase names"
        opened.score = result.score;
        return opened;
    }

    private static final Pattern TEMPERATURE = Pattern.compile(
        "\\bto\\s+(\\d+(?:\\.\\d+)?)\\s*(?:°|º|\\?|\\uFFFD|degrees?\\s*)?\\s*(F|C|K|Fahrenheit|Celsius|Kelvin)\\b(?:\\s+degrees?)?",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern LOCATION = Pattern.compile("\\b(?:while\\s+)?in\\s+([A-Z][\\w.]*(?:\\s+[A-Z][\\w.]*)*)");

    //=======================================
    /**
     * Read the cause in "SUBJ caused OBJ": a gerund clause, a condition, or a thing.
     *
     * @param items the cause's words
     * @return the cause, with its event's variable, or null if it has no reading
     */
    private Open causeSide(String[] items) {
        if (items.length == 0) return null;
        String first = items[0].toLowerCase();
        if (first.endsWith("ing") && !verbLemmas(first).isEmpty() && items.length > 1) return gerundCause(items, first);
        Open condition = conditionCause(items);
        if (condition != null) return condition;
        return thingCause(items);
    }

    //=======================================
    /**
     * Read a gerund clause as a cause: "Heating the water while in Denver to 203°F". A place
     * ("in Denver") gives the event's location, and a temperature the measure of what it acts
     * on when it ends.
     *
     * @param items the cause's words
     * @param first the gerund, in lower case
     * @return the cause, or null if the clause has no reading
     */
    private Open gerundCause(String[] items, String first) {
        // a gerund clause: "Heating the water while in Denver to 203°F"
        String rest = String.join(" ", Arrays.copyOfRange(items, 1, items.length));
        String[] temp = null;
        Matcher tempMatch = TEMPERATURE.matcher(rest);
        if (tempMatch.find()) {
            String unit = tempMatch.group(2).toUpperCase();
            temp = new String[]{tempMatch.group(1), unit.startsWith("F") ? "FahrenheitDegree" : unit.startsWith("C") ? "CelsiusDegree" : "KelvinDegree"};
            rest = (rest.substring(0, tempMatch.start()) + rest.substring(tempMatch.end())).trim();
        }
        String location = null;
        Matcher locMatch = LOCATION.matcher(rest);
        if (locMatch.find()) {
            location = locMatch.group(1);
            rest = (rest.substring(0, locMatch.start()) + rest.substring(locMatch.end())).replaceAll("\\s+", " ").trim();
        }
        Result result = plainBest("?SOMEONE " + verbLemmas(first).get(0) + " " + rest);
        if (result == null) return null;
        Open opened = open(result.kif);
        opened.conj.removeIf(conjunct -> conjunct.contains("?SOMEONE"));          // the agent is not mentioned
        opened.event = varOf(opened, this::isProcessClass);
        if (opened.event == null) return null;
        for (String cond : opened.conj) {
            Matcher patientMatch = Pattern.compile("^\\(patient " + Pattern.quote(opened.event) + " (\\?\\w+)\\)$").matcher(cond);
            if (patientMatch.matches()) opened.patient = patientMatch.group(1);
        }
        opened.patientText = rest.replaceAll("^(.*?\\b(?:the|a|an|my|some)\\s+\\w+).*$", "$1");
        if (location != null) {
            String loc = locationTerm(location);
            if (loc != null) opened.conj.add("(eventLocated " + opened.event + " " + loc + ")");
        }
        if (temp != null && opened.patient != null)
            opened.conj.add("(holdsDuring (EndFn (WhenFn " + opened.event + ")) (measure " + opened.patient
                       + " (MeasureFn " + temp[0] + " " + temp[1] + ")))");
        opened.score = result.score + 2;
        return opened;
    }

    //=======================================
    /**
     * Read a condition as a cause: "high blood pressure" (an attribute such as a disease),
     * held by whoever is its bearer.
     *
     * @param items the cause's words
     * @return the cause, or null if the words name no attribute
     */
    private Open conditionCause(String[] items) {
        // a condition: "high blood pressure" (an attribute such as a disease)
        String phrase = String.join(" ", items);
        for (String sym : grammar.lookupTerm(phrase.toLowerCase().replaceAll("^(the|a|an)\\s+", "")))
            if (!tax.isClass(sym) && tax.isInstance(sym, "Attribute")) {
                Open opened = new Open();
                opened.generic = true;
                opened.bearer = "?X";
                opened.conj.add("(attribute ?X " + sym + ")");
                opened.score = KNOWN + 0.5 * items.length + 2;
                return opened;
            }
        return null;
    }

    //=======================================
    /**
     * Read a thing as a cause, maybe described by a participle: "the broken pipe" is a breaking
     * of a pipe; a thing that is not a process is involved in some process.
     *
     * @param items the cause's words
     * @return the cause, or null if the noun phrase has no reading
     */
    private Open thingCause(String[] items) {
        // a thing, maybe described by a participle: "the broken pipe" -> a breaking of a pipe
        List<String> words = new ArrayList<>(Arrays.asList(items));
        String participleClass = null;
        for (int index = 0; index < words.size() - 1; index++) {
            String lowWord = words.get(index).toLowerCase();
            if (!(lowWord.endsWith("en") || lowWord.endsWith("ed"))) continue;
            String process = processOfVerb(lowWord);
            if (process != null) { participleClass = process; words.remove(index); break; }
        }
        Open opened = nounPhrase(String.join(" ", words));
        if (opened == null) return null;
        String thing = opened.patient;
        opened.patient = null;
        if (participleClass != null) {
            opened.vars.add("?BR");
            opened.conj.add("(instance ?BR " + participleClass + ")");
            opened.conj.add("(patient ?BR " + thing + ")");
            opened.event = "?BR";
        } else if (thing.startsWith("?") && isProcessClass(String.valueOf(classOf(opened, thing)))) {
            opened.event = thing;
        } else {
            opened.vars.add("?INV");
            opened.conj.add("(instance ?INV Process)");
            opened.conj.add("(involvedInEvent ?INV " + thing + ")");
            opened.event = "?INV";
        }
        return opened;
    }

    //=======================================
    /**
     * Read what is caused in "SUBJ caused OBJ": a clause ("it to boil"), a nominal event
     * ("water damage to the house"), or for a condition a process in its bearer ("strokes").
     *
     * @param words the effect's words
     * @param cause the cause (for "it", and for the bearer of a condition)
     * @return the effect, with its event's variable, or null if it has no reading
     */
    private Open effectSide(String[] words, Open cause) {
        for (int tense = 1; tense < words.length - 1; tense++)
            if (words[tense].equalsIgnoreCase("to") && !verbLemmas(words[tense + 1].toLowerCase()).isEmpty())
                return clauseEffect(words, tense, cause);
        Open nominal = nominalEffect(words);
        if (nominal != null) return nominal == NO_EFFECT ? null : nominal;
        if (cause.generic) return processEffect(words, cause);
        return null;
    }

    /** Marks a nominal effect whose noun phrase has no reading, so that no other kind of effect is tried. */
    private static final Open NO_EFFECT = new Open();

    //=======================================
    /**
     * Read a clause as what is caused: "it to boil", "the water to boil". "It" is the thing the
     * cause acted on.
     *
     * @param words the effect's words
     * @param toPos the position of "to"
     * @param cause the cause
     * @return the effect, or null if the clause has no reading
     */
    private Open clauseEffect(String[] words, int toPos, Open cause) {
        // "it to boil", "the water to boil": the clause NP VP
        String np = String.join(" ", Arrays.copyOfRange(words, 0, toPos));
        boolean pronoun = np.matches("(?i)it|them|this|that");
        if (pronoun && (cause.patientText == null || cause.patient == null)) return null;
        Result result = plainBest((pronoun ? cause.patientText : np) + " "
                             + String.join(" ", Arrays.copyOfRange(words, toPos + 1, words.length)));
        if (result == null) return null;
        Open opened = open(result.kif);
        opened.event = varOf(opened, this::isProcessClass);
        if (opened.event == null) return null;
        if (pronoun) {                          // "it" is the thing the cause acted on
            String cls = classOf(cause, cause.patient);
            String same = cls == null ? null : varOf(opened, conjunct -> conjunct.equals(cls));
            if (same != null) {
                opened.conj.removeIf(conjunct -> conjunct.equals("(instance " + same + " " + cls + ")"));
                opened.vars.remove(same);
                renameVar(opened, same, cause.patient);
            }
        }
        opened.score = result.score;
        return opened;
    }

    //=======================================
    /**
     * Read a nominal event as what is caused: "water damage to the house" (an instance of
     * Damaging, with water as its instrument and the house as its patient).
     *
     * @param words the effect's words
     * @return the effect; null if the words name no process; NO_EFFECT if the phrase after
     *         the preposition has no reading
     */
    private Open nominalEffect(String[] words) {
        // a nominal event: "water damage to the house"
        int prep = words.length;
        for (int index = 1; index < words.length; index++)
            if (Set.of("to", "of", "on").contains(words[index].toLowerCase())) { prep = index; break; }
        int start = 0;
        while (start < prep && (DETERMINERS.contains(words[start].toLowerCase()) || QUANTIFIERS.containsKey(words[start].toLowerCase()))) start++;
        if (start >= prep) return null;
        String process = processOfNoun(words[prep - 1].toLowerCase());
        if (process == null) return null;
        Open opened = new Open();
        opened.vars.add("?EV");
        opened.conj.add("(instance ?EV " + process + ")");
        opened.event = "?EV";
        for (int index = start; index < prep - 1; index++) {              // "water" damage: what does it
            String instrumentCls = classOfNoun(words[index].toLowerCase());
            if (instrumentCls == null) continue;
            String instrumentVar = "?M" + index;
            opened.vars.add(instrumentVar);
            opened.conj.add("(instance " + instrumentVar + " " + instrumentCls + ")");
            opened.conj.add("(instrument ?EV " + instrumentVar + ")");
        }
        if (prep < words.length - 1) {                           // "to the house": what it acts on
            Open np = nounPhrase(String.join(" ", Arrays.copyOfRange(words, prep + 1, words.length)));
            if (np == null) return NO_EFFECT;
            opened.vars.addAll(np.vars);
            opened.conj.addAll(np.conj);
            opened.conj.add("(patient ?EV " + np.patient + ")");
        }
        opened.score = KNOWN + 0.5 * words.length;
        return opened;
    }

    //=======================================
    /**
     * Read a kind of process that happens to the bearer of a condition: "strokes".
     *
     * @param words the effect's words
     * @param cause the cause, a condition
     * @return the effect, or null if the words name no process
     */
    private Open processEffect(String[] words, Open cause) {
        // a kind of process caused in whoever has the condition: "strokes"
        Open opened = nounPhrase(String.join(" ", words));
        if (opened == null || !opened.patient.startsWith("?") || !isProcessClass(String.valueOf(classOf(opened, opened.patient)))) return null;
        opened.event = opened.patient;
        String cls = classOf(opened, opened.event);
        String role = tax.isSubclass(cls, "PathologicProcess") || tax.isSubclass(cls, "PsychologicalProcess")
                      ? "experiencer" : "patient";
        opened.conj.add("(" + role + " " + opened.event + " " + cause.bearer + ")");
        return opened;
    }

    //=======================================
    /**
     * Read "SUBJ caused OBJ", with a gerund clause, a condition, a thing or a nominal event on
     * either side: (causes CAUSE EFFECT) between their events, or for a condition
     * (causesProposition ...).
     *
     * @param subj the words before "caused"
     * @param obj the words after it
     * @return the reading, or null if either side has no reading
     */
    private Result causal(String[] subj, String[] obj) {
        Open cause, effect;
        try {
            cause = causeSide(subj);
            if (cause == null) return null;
            effect = effectSide(obj, cause);
            if (effect == null) return null;
        } catch (RuntimeException error) {
            return null;
        }
        if (cause.generic) {                  // the condition's bearer undergoes the caused process
            String cls = classOf(effect, effect.event);
            boolean linked = effect.conj.stream().anyMatch(conjunct -> conjunct.contains(cause.bearer));
            if (cls != null && !linked) {
                String role = tax.isSubclass(cls, "PathologicProcess") || tax.isSubclass(cls, "PsychologicalProcess")
                              ? "experiencer" : "patient";
                effect.conj.add("(" + role + " " + effect.event + " " + cause.bearer + ")");
            }
        }
        Set<String> used = new HashSet<>(cause.vars);
        if (cause.bearer != null) used.add(cause.bearer);
        renameApart(effect, used);
        String kif;
        if (cause.generic) {
            kif = "(causesProposition " + cause.closed() + " " + effect.closed() + ")";
        } else {
            Open all = new Open();
            all.vars.addAll(cause.vars);
            all.vars.addAll(effect.vars);
            all.conj.addAll(cause.conj);
            all.conj.addAll(effect.conj);
            all.conj.add("(causes " + cause.event + " " + effect.event + ")");
            kif = all.closed();
        }
        return new Result(kif, cause.score + effect.score + 6, List.of());
    }

    //=======================================
    /**
     * The process class a verb form names, preferring its exact WordNet mapping: "broken"
     * gives Breaking.
     *
     * @param form the verb form
     * @return the class, or null if it names none
     */
    private String processOfVerb(String form) {
        String best = null;
        double bestPrior = -1;
        for (String lemma : verbLemmas(form))
            for (Grammar.WnSense sense : grammar.wordNetSenses('v', lemma)) {
                if (!isProcessClass(sense.term())) continue;
                double value = sense.prior() * (sense.mark() == '=' ? 4 : 1);
                if (value > bestPrior) { bestPrior = value; best = sense.term(); }
            }
        return best;
    }

    //=======================================
    /**
     * The process class a noun names: "damage" gives Damaging.
     *
     * @param noun the noun
     * @return the class, or null if it names none
     */
    private String processOfNoun(String noun) {
        String best = null;
        double bestPrior = -1;
        // when the noun's most likely sense is not a process ("damage": an attribute), the process
        // it names is the one the verb names ("damage" -> Damaging); otherwise its own ("strokes" -> Stroke)
        String top = null;
        double termPrior = -1;
        for (String form : new LinkedHashSet<>(List.of(noun, singularGuess(noun))))
            for (String sym : grammar.lookupTerm(form))
                if (grammar.prior(form, sym) > termPrior) { termPrior = grammar.prior(form, sym); top = sym; }
        String verbal = top != null && !isProcessClass(top) ? processOfVerb(noun) : null;
        if (verbal != null)
            for (String form : new LinkedHashSet<>(List.of(noun, singularGuess(noun))))
                if (grammar.lookupTerm(form).contains(verbal)) return verbal;
        for (String form : new LinkedHashSet<>(List.of(noun, singularGuess(noun))))
            for (String sym : grammar.lookupTerm(form))
                if (isProcessClass(sym) && grammar.prior(form, sym) > bestPrior) { bestPrior = grammar.prior(form, sym); best = sym; }
        return best;
    }

    //=======================================
    /**
     * The most likely class a noun names: "water" gives Water.
     *
     * @param noun the noun
     * @return the class, or null if it names none
     */
    private String classOfNoun(String noun) {
        String best = null;
        double bestPrior = -1;
        String named = Character.toUpperCase(noun.charAt(0)) + noun.substring(1);
        for (String sym : grammar.lookupTerm(noun)) {
            if (!tax.isClass(sym)) continue;
            double value = grammar.prior(noun, sym) + (sym.equals(named) ? 0.5 : 0)          // "water" -> Water
                       + (sym.toLowerCase().startsWith(noun.replace(" ", "")) ? 0.5 : 0); // "christmas" -> ChristmasDay
            if (value > bestPrior) { bestPrior = value; best = sym; }
        }
        return best;
    }

    //=======================================
    /**
     * Read a place name: a SUMO constant ("Denver" gives DenverColorado), or else a named
     * individual.
     *
     * @param name the place name
     * @return the term
     */
    private String locationTerm(String name) {
        for (String sym : grammar.lookupTerm(name.toLowerCase())) if (!tax.isClass(sym)) return sym;
        return null;
    }

    // ------------------------------------------------------------------ comparison, measurement, quantity

    /** Gradable adjectives: {adjective, relation, direction (+1: more, -1: less)}. */
    private static final String[][] GRADABLE = {
        {"tall", "height", "+"}, {"short", "height", "-"}, {"long", "length", "+"}, {"wide", "width", "+"},
        {"narrow", "width", "-"}, {"deep", "depth", "+"}, {"shallow", "depth", "-"}, {"heavy", "weight", "+"},
        {"light", "weight", "-"}, {"expensive", "monetaryValue", "+"}, {"cheap", "monetaryValue", "-"},
        {"costly", "monetaryValue", "+"}, {"old", "age", "+"}, {"young", "age", "-"},
        {"big", "SIZE", "+"}, {"large", "SIZE", "+"}, {"small", "SIZE", "-"}, {"little", "SIZE", "-"}};
    private static final Map<String, String> COMPARATIVES = Map.ofEntries(
        Map.entry("taller", "tall"), Map.entry("shorter", "short"), Map.entry("longer", "long"), Map.entry("wider", "wide"),
        Map.entry("narrower", "narrow"), Map.entry("deeper", "deep"), Map.entry("heavier", "heavy"),
        Map.entry("lighter", "light"), Map.entry("cheaper", "cheap"), Map.entry("older", "old"),
        Map.entry("younger", "young"), Map.entry("bigger", "big"), Map.entry("larger", "large"),
        Map.entry("smaller", "small"));
    private static final Map<String, String> UNITS = Map.ofEntries(
        Map.entry("foot", "FootLength"), Map.entry("feet", "FootLength"), Map.entry("inch", "Inch"), Map.entry("inches", "Inch"),
        Map.entry("meter", "Meter"), Map.entry("meters", "Meter"), Map.entry("metre", "Meter"), Map.entry("metres", "Meter"),
        Map.entry("centimeter", "Centimeter"), Map.entry("centimeters", "Centimeter"), Map.entry("pound", "PoundMass"),
        Map.entry("pounds", "PoundMass"), Map.entry("kilogram", "Kilogram"), Map.entry("kilograms", "Kilogram"),
        Map.entry("kg", "Kilogram"), Map.entry("dollar", "UnitedStatesDollar"), Map.entry("dollars", "UnitedStatesDollar"),
        Map.entry("year", "YearDuration"), Map.entry("years", "YearDuration"));
    private static final List<String> NUMBER_WORDS = List.of("zero", "one", "two", "three", "four", "five", "six",
        "seven", "eight", "nine", "ten", "eleven", "twelve");

    //=======================================
    /**
     * Find a gradable adjective in the table GRADABLE.
     *
     * @param adj the adjective
     * @return {adjective, relation, direction (+ for more, - for less)}, or null if it is not
     *         gradable
     */
    private static String[] gradableOf(String adj) {
        for (String[] parts : GRADABLE) if (parts[0].equals(adj)) return parts;
        return null;
    }

    //=======================================
    /**
     * The relation that measures a gradable adjective for a kind of thing: SIZE is the
     * diameter of a heavenly body and the length of anything else.
     *
     * @param parts the adjective's entry in GRADABLE
     * @param cls the class of the thing
     * @return the relation
     */
    private String measureRelation(String[] parts, String cls) {
        if (!parts[1].equals("SIZE")) return parts[1];
        return cls != null && tax.isKnown(cls) && tax.isSubclass(cls, "AstronomicalBody") ? "diameter" : "measure";
    }

    //=======================================
    /**
     * The class a noun phrase's term is known to be an instance of.
     *
     * @param np the noun phrase
     * @return the class, or null if none is known
     */
    private String classOfTerm(Open np) {
        if (np.patient.startsWith("?")) return classOf(np, np.patient);
        for (String cond : np.conj)
            if (cond.startsWith("(instance " + np.patient + " ") && cond.endsWith(")"))
                return cond.substring(("(instance " + np.patient + " ").length(), cond.length() - 1);
        Set<String> classes = tax.classesOf(np.patient);
        return classes.isEmpty() ? null : classes.iterator().next();
    }

    //=======================================
    /**
     * Read gradable adjectives: "X is a small N" (X is likely smaller than an N in general),
     * "X is (very) tall" (likely taller than others of its kind; for people, grown people of
     * the same sex), "X was expensive" (more than others of its kind), "X is taller than Y"
     * (both measured, in the same unit, and compared), "X is six feet tall"
     * ((height X (MeasureFn 6 FootLength))).
     *
     * @param rawWords the sentence's tokens
     * @return the reading, or null if the sentence is not one of these
     */
    private Result gradable(String[] rawWords) {
        int be = -1;
        for (int pos = 1; pos < rawWords.length - 1; pos++) if (BE_FORMS.contains(rawWords[pos].toLowerCase())) { be = pos; break; }
        if (be < 0) return null;
        String[] rest = Arrays.copyOfRange(rawWords, be + 1, rawWords.length);
        List<String> lowRest = new ArrayList<>();
        for (String word : rest) lowRest.add(word.toLowerCase());
        while (!lowRest.isEmpty() && (lowRest.get(0).equals("very") || lowRest.get(0).equals("quite") || lowRest.get(0).equals("extremely"))) lowRest.remove(0);
        if (lowRest.isEmpty()) return null;
        String subject = String.join(" ", Arrays.copyOfRange(rawWords, 0, be));
        Open namedHead = namedWithHead(subject);
        if (lowRest.size() >= 3 && COMPARATIVES.containsKey(lowRest.get(0)) && lowRest.get(1).equals("than"))
            return comparative(subject, rest, lowRest);
        if (lowRest.size() == 3 && UNITS.containsKey(lowRest.get(1)) && gradableOf(lowRest.get(2)) != null)
            return measured(subject, lowRest);
        if (lowRest.size() >= 3 && (lowRest.get(0).equals("a") || lowRest.get(0).equals("an")) && gradableOf(lowRest.get(1)) != null)
            return comparedWithClass(subject, lowRest);
        if (lowRest.size() == 1 && gradableOf(lowRest.get(0)) != null)
            return comparedWithKind(namedHead != null ? namedHead : nounPhrase(subject), gradableOf(lowRest.get(0)));
        return null;
    }

    //=======================================
    /**
     * Read "X is taller than Y": both measured in the same unit and compared; for size, SUMO's
     * own (larger X Y) or (smaller X Y).
     *
     * @param subject the subject's words
     * @param rest the words after the verb
     * @param lowRest the words after the verb, in lower case and without "very"
     * @return the reading, or null if either noun phrase has no reading
     */
    private Result comparative(String subject, String[] rest, List<String> lowRest) {
        String[] parts = gradableOf(COMPARATIVES.get(lowRest.get(0)));
        Open opened = nounPhrase(subject), other = nounPhrase(String.join(" ", Arrays.copyOfRange(rest, rest.length - (lowRest.size() - 2), rest.length)));
        if (opened == null || other == null) return null;
        if (parts[1].equals("SIZE")) {                      // SUMO's own relations: (larger X Y), (smaller X Y)
            renameApart(other, new HashSet<>(opened.vars));
            Open all = merge(opened, other);
            all.conj.add("(" + (parts[2].equals("+") ? "larger " : "smaller ") + opened.patient + " " + other.patient + ")");
            return new Result(all.closed(), 20, List.of());
        }
        String rel = measureRelation(parts, classOfTerm(opened));
        renameApart(other, new HashSet<>(opened.vars));
        Open all = merge(opened, other);
        all.conj.add("(" + rel + " " + opened.patient + " (MeasureFn ?N1 ?U))");
        all.conj.add("(" + rel + " " + other.patient + " (MeasureFn ?N2 ?U))");
        all.conj.add(parts[2].equals("+") ? "(greaterThan ?N1 ?N2)" : "(greaterThan ?N2 ?N1)");
        all.vars.addAll(List.of("?N1", "?N2", "?U"));
        return new Result(all.closed(), 20, List.of());
    }

    //=======================================
    /**
     * Read "X is six feet tall": (height X (MeasureFn 6 FootLength)).
     *
     * @param subject the subject's words
     * @param lowRest the words after the verb, in lower case
     * @return the reading, or null if the number or the subject cannot be read
     */
    private Result measured(String subject, List<String> lowRest) {
        // "six feet tall"
        String num = lowRest.get(0).matches("\\d+(\\.\\d+)?") ? lowRest.get(0)
                   : NUMBER_WORDS.contains(lowRest.get(0)) ? String.valueOf(NUMBER_WORDS.indexOf(lowRest.get(0))) : null;
        if (num == null) return null;
        Open opened = nounPhrase(subject);
        if (opened == null) return null;
        String rel = measureRelation(gradableOf(lowRest.get(2)), classOfTerm(opened));
        opened.conj.add("(" + rel + " " + opened.patient + " (MeasureFn " + num + " " + UNITS.get(lowRest.get(1)) + "))");
        return new Result(opened.closed(), 20, List.of());
    }

    //=======================================
    /**
     * Read "X is a small asteroid": X is an asteroid, and likely smaller than an asteroid in
     * general.
     *
     * @param subject the subject's words
     * @param lowRest the words after the verb, in lower case
     * @return the reading, or null if the noun or the subject cannot be read
     */
    private Result comparedWithClass(String subject, List<String> lowRest) {
        // "a small asteroid"
        String[] parts = gradableOf(lowRest.get(1));
        String noun = String.join(" ", lowRest.subList(2, lowRest.size()));
        String cls = classOfNoun(noun);
        if (cls == null) return null;
        Open opened = nounPhrase(subject);
        if (opened == null) return null;
        String rel = measureRelation(parts, cls);
        String rule = "(=> (and (" + rel + " " + opened.patient + " (MeasureFn ?D1 ?U)) (instance ?A " + cls + ") (" + rel
                      + " ?A (MeasureFn ?D2 ?U))) (modalAttribute " + (parts[2].equals("-") ? "(greaterThan ?D2 ?D1)" : "(greaterThan ?D1 ?D2)")
                      + " Likely))";
        if (!opened.patient.startsWith("?") || !opened.conj.contains("(instance " + opened.patient + " " + cls + ")"))
            opened.conj.add("(instance " + opened.patient + " " + cls + ")");          // XJ6 is an asteroid
        opened.conj.add(rule);
        return new Result(opened.closed(), 20, List.of());
    }

    //=======================================
    /**
     * Read "X is (very) tall": likely taller than others of its kind (for people, grown people
     * of the same sex as the name suggests); for things, more than others of its kind.
     *
     * @param opened the subject, or null
     * @param parts the adjective's entry in GRADABLE
     * @return the reading, or null if the subject's class is not known
     */
    private Result comparedWithKind(Open opened, String[] parts) {
        // "very tall", "expensive"
        if (opened == null) return null;
        String cls = classOfTerm(opened);
        if (cls == null) return null;
        String rel = measureRelation(parts, cls);
        List<String> kind = new ArrayList<>(List.of("(instance ?Y " + cls + ")"));
        boolean person = tax.isKnown(cls) && tax.isSubclass(cls, "Human");
        if (person) {
            kind.add("(attribute ?Y FullyFormed)");
            String name = null;
            for (String cond : opened.conj) {
                Matcher nameMatch = Pattern.compile("^\\(names \"([^\" ]+)").matcher(cond);
                if (nameMatch.find()) name = nameMatch.group(1);
            }
            String gender = name == null ? null : grammar.gender(name.toLowerCase());
            if (gender != null) kind.add("(attribute ?Y " + (gender.equals("F") ? "Female" : "Male") + ")");
        }
        String cmp = parts[2].equals("+") ? "(greaterThan ?V1 ?V2)" : "(greaterThan ?V2 ?V1)";
        String rule = "(=> (and (" + rel + " " + opened.patient + " ?V1) " + String.join(" ", kind) + " (" + rel + " ?Y ?V2)) "
                      + (person ? "(modalAttribute " + cmp + " Likely)" : cmp) + ")";
        opened.conj.add(rule);
        return new Result(opened.closed(), 20, List.of());
    }

    //=======================================
    /**
     * Read a name followed by a class noun: "the Mars Pathfinder mission" is a named individual
     * (MarsPathfinderMission) of the noun's kind, a process if the noun names one.
     *
     * @param subject the subject's words
     * @return the noun phrase, or null if the words are not of this form
     */
    private Open namedWithHead(String subject) {
        Matcher match = Pattern.compile("^(?:[Tt]he\\s+)?((?!The\\s)(?:[A-Z][\\w-]*\\s+)+)([a-z]+)$").matcher(subject.trim());
        if (!match.matches()) return null;
        String head = match.group(2);
        String cls = processOfNoun(head);
        if (cls == null) cls = classOfNoun(head);
        if (cls == null) return null;
        String name = match.group(1).trim() + " " + head;
        StringBuilder sym = new StringBuilder();
        for (String word : name.split("\\s+")) sym.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1).replace("-", ""));
        Open opened = new Open();
        opened.patient = sym.toString();
        opened.conj.add("(instance " + opened.patient + " " + cls + ")");
        opened.conj.add("(names \"" + match.group(1).trim() + "\" " + opened.patient + ")");
        return opened;
    }

    //=======================================
    /**
     * Join two opened formulas: their variables and their conjuncts, without repeats.
     *
     * @param opened the first
     * @param other the second
     * @return the joined formula (a new one)
     */
    private static Open merge(Open opened, Open other) {
        Open all = new Open();
        all.vars.addAll(opened.vars);
        for (String value : other.vars) if (!all.vars.contains(value)) all.vars.add(value);
        all.conj.addAll(opened.conj);
        for (String cond : other.conj) if (!all.conj.contains(cond)) all.conj.add(cond);
        return all;
    }

    //=======================================
    /**
     * Read "X is neither A nor B": (and (not (attribute X A)) (not (attribute X B))).
     *
     * @param rawWords the sentence's tokens
     * @return the reading, or null if the sentence is not one of these
     */
    private Result neitherNor(String[] rawWords) {
        String text = String.join(" ", rawWords).replaceAll("[.!]$", "");
        Matcher match = Pattern.compile("(?i)^(.+?)\\s+(?:is|are|was|were)\\s+neither\\s+(\\w+)\\s+nor\\s+(\\w+)$").matcher(text);
        if (!match.matches()) return null;
        Open opened = nounPhrase(match.group(1));
        if (opened == null) return null;
        for (String adj : new String[]{match.group(2).toLowerCase(), match.group(3).toLowerCase()}) {
            String attr = null;
            for (Grammar.WnSense sense : grammar.wordNetSenses('a', adj))
                if (!tax.isClass(sense.term()) && tax.isInstance(sense.term(), "Attribute")) { attr = sense.term(); break; }
            if (attr == null) return null;
            opened.conj.add("(not (attribute " + opened.patient + " " + attr + "))");
        }
        return new Result(opened.closed(), 20, List.of());
    }

    //=======================================
    /**
     * Read "Felix bought too many onions": a collection of onions was bought, and someone
     * wanted Felix to have fewer of them instead.
     *
     * @param rawWords the sentence's tokens
     * @return the reading, or null if the sentence is not one of these
     */
    private Result tooMany(String[] rawWords) {
        for (int pos = 1; pos < rawWords.length - 2; pos++) {
            if (!(rawWords[pos].equalsIgnoreCase("too") && rawWords[pos + 1].equalsIgnoreCase("many"))) continue;
            String noun = String.join(" ", Arrays.copyOfRange(rawWords, pos + 2, rawWords.length)).toLowerCase().replaceAll("[.!]$", "");
            String cls = classOfNoun(singularGuess(noun));
            if (cls == null) cls = classOfNoun(noun);
            if (cls == null) return null;
            List<String> words = new ArrayList<>(Arrays.asList(rawWords));
            words.remove(pos + 1); words.remove(pos);
            Result result = plainBest(String.join(" ", words));
            if (result == null) return null;
            Open opened = open(result.kif);
            String owner = subjectTerm(opened);
            if (owner == null) return null;
            String item = null;
            for (String cond : opened.conj) {
                Matcher match = Pattern.compile("^\\(instance (\\?\\S+) (\\S+)\\)$").matcher(cond);
                if (match.matches() && !match.group(1).equals(owner) && tax.isKnown(match.group(2))
                    && (match.group(2).equals(cls) || tax.isSubclass(match.group(2), cls) || tax.isSubclass(cls, match.group(2)))) {
                    item = match.group(1); cls = match.group(2); opened.conj.remove(cond); break;
                }
            }
            if (item == null) return null;
            final String itemText = item;
            opened.vars.remove(itemText);
            opened.conj.replaceAll(conjunct -> conjunct.replaceAll(Pattern.quote(itemText) + "(?=[\\s)])", "?C"));
            opened.vars.addAll(List.of("?C", "?N", "?A"));
            opened.conj.add("(instance ?C Collection)");
            opened.conj.add("(memberCount ?C ?N)");
            opened.conj.add("(memberType ?C " + cls + ")");
            opened.conj.add("(desires ?A (exists (?C2 ?N2) (and (instance ?C2 Collection) (not (possesses " + owner + " ?C)) (possesses "
                       + owner + " ?C2) (memberCount ?C2 ?N2) (memberType ?C2 " + cls + ") (greaterThan ?N ?N2))))");
            return new Result(opened.closed(), result.score + 5, result.unknownTerms);
        }
        return null;
    }

    //=======================================
    /**
     * The agent (or else the first other role filler) of a clause's event.
     *
     * @param opened the clause
     * @return the term, or null if there is no event or no filler
     */
    private String subjectTerm(Open opened) {
        String expr = varOf(opened, this::isProcessClass);
        if (expr == null) return null;
        for (String cond : opened.conj) {
            Matcher match = Pattern.compile("^\\((agent|experiencer) " + Pattern.quote(expr) + " (\\S+)\\)$").matcher(cond);
            if (match.matches()) return match.group(2);
        }
        return null;
    }

    //=======================================
    /**
     * Read "He only sees her at Christmas and Easter": there is no such event at any other
     * time: (not (exists (...) (and EVENT (not (during (WhenFn ?E) ?C)) ...))).
     *
     * @param rawWords the sentence's tokens
     * @return the reading, or null if the sentence is not one of these
     */
    private Result onlyAt(String[] rawWords) {
        int only = -1, at = -1;
        for (int pos = 0; pos < rawWords.length; pos++) {
            if (rawWords[pos].equalsIgnoreCase("only") && only < 0) only = pos;
            if (only >= 0 && pos > only && (rawWords[pos].equalsIgnoreCase("at") || rawWords[pos].equalsIgnoreCase("on"))) { at = pos; }
        }
        if (only < 1 || at < 0 || at >= rawWords.length - 1) return null;
        List<String> clause = new ArrayList<>(Arrays.asList(rawWords).subList(0, at));
        clause.remove(only);
        Result result = plainBest(String.join(" ", clause));
        if (result == null) return null;
        Open opened = open(result.kif);
        String expr = varOf(opened, this::isProcessClass);
        if (expr == null) return null;
        String times = String.join(" ", Arrays.copyOfRange(rawWords, at + 1, rawWords.length)).replaceAll("[.!]$", "");
        int count = 0;
        for (String text : times.split("\\s*(?:,|\\band\\b|\\bor\\b)\\s*")) {
            if (text.isBlank()) continue;
            String cls = classOfNoun(text.trim().toLowerCase());
            if (cls == null) return null;
            String value = "?OCC" + (++count);
            opened.vars.add(value);
            opened.conj.add("(instance " + value + " " + cls + ")");
            opened.conj.add("(not (during (WhenFn " + expr + ") " + value + "))");
        }
        return new Result("(not " + opened.closed() + ")", result.score + 5, result.unknownTerms);
    }

    // ------------------------------------------------------------------ because of, purposes

    //=======================================
    /**
     * Read "He died because of the cold": the cause is a condition of the person (FeelingCold:
     * (causesProposition (attribute ?P FeelingCold) (experiencer ?D ?P))), an attribute such as
     * a disease, or a process that causes the event.
     *
     * @param rawWords the sentence's tokens
     * @return the readings (empty if the sentence is not one of these)
     */
    private List<Result> becauseOf(String[] rawWords) {
        List<Result> out = new ArrayList<>();
        for (int until = 1; until < rawWords.length - 2; until++) {
            if (!(rawWords[until].equalsIgnoreCase("because") && rawWords[until + 1].equalsIgnoreCase("of"))) continue;
            Result result = plainBest(String.join(" ", Arrays.copyOfRange(rawWords, 0, until)));
            if (result == null) return out;
            String np = String.join(" ", Arrays.copyOfRange(rawWords, until + 2, rawWords.length)).replaceAll("[.!]$", "")
                              .replaceAll("(?i)^(the|a|an|his|her|their)\\s+", "");
            Open opened = open(result.kif);
            String expr = varOf(opened, this::isProcessClass);
            if (expr == null) return out;
            String roleAtom = null, who = null;
            for (String cls : opened.conj) {
                Matcher match = Pattern.compile("^\\((agent|experiencer|patient) " + Pattern.quote(expr) + " (\\S+)\\)$").matcher(cls);
                if (match.matches()) { roleAtom = cls; who = match.group(2); break; }
            }
            String word = np.toLowerCase();
            String feeling = "Feeling" + Character.toUpperCase(word.charAt(0)) + word.substring(1);
            List<String> conditions = new ArrayList<>();
            if (tax.isKnown(feeling)) conditions.add(feeling);
            for (String sym : grammar.lookupTerm(word))
                if (!tax.isClass(sym) && tax.isInstance(sym, "Attribute") && !conditions.contains(sym)) conditions.add(sym);
            double score = result.score + 6;
            if (roleAtom != null)
                for (String cond : conditions) {
                    Open other = open(result.kif);
                    other.conj.remove(roleAtom);
                    other.conj.add("(causesProposition (attribute " + who + " " + cond + ") " + roleAtom + ")");
                    out.add(new Result(other.closed(), score--, result.unknownTerms));
                }
            for (String sym : grammar.lookupTerm(word))
                if (isProcessClass(sym)) {
                    Open other = open(result.kif);
                    other.vars.add("?CAUSE");
                    other.conj.add("(instance ?CAUSE " + sym + ")");
                    other.conj.add("(causes ?CAUSE " + expr + ")");
                    out.add(new Result(other.closed(), score - 1, result.unknownTerms));
                    break;
                }
            return out;
        }
        return out;
    }

    /** Verbs that take an infinitive complement: "to VP" after them is not a purpose. */
    private static final Set<String> INFINITIVE_VERBS = Set.of("allow", "permit", "let", "require", "forbid", "oblige",
        "force", "want", "like", "love", "hate", "prefer", "wish", "need", "ask", "tell", "order", "expect", "try",
        "attempt", "plan", "decide", "hope", "intend", "promise", "agree", "refuse", "begin", "start", "continue",
        "learn", "teach", "help", "enable", "encourage", "persuade", "cause", "seem", "appear", "have", "ought",
        "obliged", "allowed", "forbidden", "required", "able");

    /** Verbs whose purpose is a resulting state: "to save X" is for X not to be dead. */
    private static final Map<String, String> RESULT_STATES = Map.of(
        "save", "(not (attribute %O Dead))", "rescue", "(not (attribute %O Dead))", "kill", "(attribute %O Dead)",
        "heal", "(attribute %O Healthy)", "cure", "(attribute %O Healthy)");

    //=======================================
    /**
     * Read "He did it to save himself": the event has a purpose for its agent,
     * (hasPurposeForAgent ?P ?HE F) (SUMO's argument types are Physical, AutonomousAgent and
     * Formula). An infinitive after verbs such as "allow" is a complement, not a purpose.
     *
     * @param rawWords the sentence's tokens
     * @return the reading, or null if the sentence is not one of these
     */
    private Result purpose(String[] rawWords) {
        for (int tense = 2; tense < rawWords.length - 1; tense++) {
            if (!rawWords[tense].equalsIgnoreCase("to")) continue;
            String verb = rawWords[tense + 1].toLowerCase();
            if (verbLemmas(verb).isEmpty()) continue;
            String[] main = Arrays.copyOfRange(rawWords, 0, tense);
            boolean complement = false;                     // "allows John to drive": an infinitive complement, not a purpose
            for (String word : main) for (String lemma : verbLemmas(word.toLowerCase())) complement |= INFINITIVE_VERBS.contains(lemma);
            if (complement || BE_FORMS.contains(main[main.length - 1].toLowerCase())) continue;
            Open opened = purposeMain(String.join(" ", main));
            if (opened == null) return null;
            String formula = purposeFormula(verbLemmas(verb).get(0), Arrays.copyOfRange(rawWords, tense + 1, rawWords.length), opened.patient);
            if (formula == null) return null;
            opened.conj.add("(hasPurposeForAgent " + opened.event + " " + opened.patient + " " + formula + ")");
            return new Result(opened.closed(), opened.score, List.of());
        }
        return null;
    }

    //=======================================
    /**
     * Read the main clause of a purpose sentence: "he did it" is some process the subject
     * carries out; otherwise the clause's event and its agent.
     *
     * @param mainText the main clause
     * @return the clause, with its event, its agent as patient, and its score, or null if it
     *         has no reading
     */
    private Open purposeMain(String mainText) {
        // "did it": some process the subject carries out
        Matcher did = Pattern.compile("(?i)^(.+?)\\s+(?:did|does|do)\\s+(?:it|that|this|so)$").matcher(mainText);
        if (did.matches()) {
            Open opened = nounPhrase(did.group(1));
            if (opened == null) return null;
            String who = opened.patient;
            opened.vars.add("?ACT");
            opened.conj.add("(instance ?ACT Process)");
            opened.conj.add("(agent ?ACT " + who + ")");
            opened.event = "?ACT";
            opened.patient = who;
            opened.score += 4;
            return opened;
        }
        Result result = plainBest(mainText);
        if (result == null) return null;
        Open opened = open(result.kif);
        opened.event = varOf(opened, this::isProcessClass);
        opened.patient = subjectTerm(opened);
        if (opened.event == null || opened.patient == null) return null;
        opened.score = result.score + 4;
        return opened;
    }

    //=======================================
    /**
     * Make the formula of a purpose: a result state for verbs such as "save" ("save himself":
     * (not (attribute ?HE Dead))), or else the verb phrase read with the agent as its subject.
     *
     * @param lemma the verb's base form
     * @param vp the verb phrase's words
     * @param agent the agent's term
     * @return the formula, or null if it cannot be read
     */
    private String purposeFormula(String lemma, String[] vp, String agent) {
        if (RESULT_STATES.containsKey(lemma) && vp.length >= 2) {
            String objText = String.join(" ", Arrays.copyOfRange(vp, 1, vp.length)).replaceAll("[.!]$", "");
            String obj = objText.matches("(?i)himself|herself|themselves|myself|yourself|itself") ? agent : null;
            if (obj == null) {
                Open objPhrase = nounPhrase(objText);
                if (objPhrase == null || !objPhrase.vars.isEmpty()) return null;
                obj = objPhrase.patient;
            }
            return RESULT_STATES.get(lemma).replace("%O", obj);
        }
        Result result = plainBest(agent + " " + String.join(" ", vp));
        if (result == null) return null;
        Open inner = open(result.kif);
        inner.vars.remove(agent);
        inner.conj.removeIf(conjunct -> conjunct.startsWith("(instance " + agent + " "));
        return inner.closed();
    }

    // ------------------------------------------------------------------ weather, passive, event order

    private static final Pattern WEATHER = Pattern.compile("(?i)^it\\s*(?:'s|’s|\\s+is|\\s+was)\\s+(\\w+)(?:\\s+(today|now|tonight|yesterday))?\\s*[.!]?$");

    //=======================================
    /**
     * Read "It's cold today": (holdsDuring Now (attribute ?HERE ColdTemperature)).
     *
     * @param rawWords the sentence's tokens
     * @return the reading, or null if the sentence is not one of these
     */
    private Result weather(String[] rawWords) {
        Matcher match = WEATHER.matcher(String.join(" ", rawWords).replace(" 's", "'s"));
        if (!match.matches()) return null;
        String adj = match.group(1).toLowerCase(), when = match.group(2) == null ? "" : match.group(2).toLowerCase();
        String attr = null;
        for (Grammar.WnSense sense : grammar.wordNetSenses('a', adj))
            if (!tax.isClass(sense.term()) && (tax.isInstance(sense.term(), "TemperatureAttribute") || tax.isInstance(sense.term(), "WeatherAttribute")))
                { attr = sense.term(); break; }
        if (attr == null) return null;
        return situated(rawWords, "here", attr, when, 3);
    }

    //=======================================
    /**
     * Read "It's cold" the other way: the speaker feels cold (FeelingCold), if SUMO has such a
     * feeling.
     *
     * @param rawWords the sentence's tokens
     * @return the reading, or null if the sentence is not one of these
     */
    private Result feeling(String[] rawWords) {
        Matcher match = WEATHER.matcher(String.join(" ", rawWords).replace(" 's", "'s"));
        if (!match.matches()) return null;
        String adj = match.group(1).toLowerCase(), when = match.group(2) == null ? "" : match.group(2).toLowerCase();
        String form = "Feeling" + Character.toUpperCase(adj.charAt(0)) + adj.substring(1);
        if (!tax.isKnown(form)) return null;
        return situated(rawWords, "i", form, when, 2);
    }

    //=======================================
    /**
     * Make the reading of an attribute of the speaker or the place at a time: now, in the past
     * (some earlier time) or yesterday.
     *
     * @param rawWords the sentence's tokens (a "was" makes it past)
     * @param who the word for the bearer ("here" or "I")
     * @param attr the attribute
     * @param when "today", "yesterday" or empty
     * @param bonus added to the score
     * @return the reading
     */
    private Result situated(String[] rawWords, String who, String attr, String when, double bonus) {
        boolean past = String.join(" ", rawWords).toLowerCase().matches(".*\\bwas\\b.*") || when.equals("yesterday");
        Ref ref = deictic(who);
        String atom = "(attribute " + ref.var + " " + attr + ")";
        String kif;
        aliases = new HashMap<>();
        if (past) {
            String body = "(exists (?T) (and (instance ?T " + (when.equals("yesterday") ? "Day" : "TimeInterval") + ") "
                          + (when.equals("yesterday") ? "(exists (?D) (and (instance ?D Day) (during Now ?D) (meetsTemporally ?T ?D)))"
                                                      : "(earlier ?T Now)") + " (holdsDuring ?T " + atom + ")))";
            kif = nameVariables(render(quantify(List.of(ref), List.of(new Atom(body)), false), new LinkedHashMap<>(), false, true));
        } else {
            String body = !when.isEmpty() || tenseMode != TenseMode.IGNORE ? "(holdsDuring Now " + atom + ")" : atom;
            kif = nameVariables(render(quantify(List.of(ref), List.of(new Atom(body)), false), new LinkedHashMap<>(), false, true));
        }
        return new Result(kif, 10 + bonus, List.of());
    }

    private static final Set<String> BE_FORMS = Set.of("is", "are", "was", "were", "am", "be", "been");

    //=======================================
    /**
     * Read the passive: "X was VERBed [by Y] ..." is read as the active "Y VERBed X ...", with
     * the agent left out when there is no "by".
     *
     * @param rawWords the sentence's tokens
     * @return the reading, or null if the sentence is not one of these
     */
    private Result passive(String[] rawWords) {
        for (int mid = 1; mid < rawWords.length - 1; mid++) {
            if (!BE_FORMS.contains(rawWords[mid].toLowerCase())) continue;
            String part = rawWords[mid + 1].toLowerCase();
            if (part.endsWith("ing") || !(part.endsWith("ed") || part.endsWith("en") || part.endsWith("t") || part.endsWith("n")))
                return null;
            List<String> lemmas = verbLemmas(part);
            if (lemmas.isEmpty() || PASSIVE_DEONTIC.containsKey(part)) return null;
            // a template that uses the participle as one of its words ("is located") reads the sentence itself
            normalize(Tokenizer.tokenize(String.join(" ", rawWords)));
            memo = new HashMap<>();
            varClass = new HashMap<>();
            for (Reading reading : templateSpan(0, toks.length, 0, false))
                for (int pos = reading.words.nextSetBit(0); pos >= 0; pos = reading.words.nextSetBit(pos + 1))
                    if (low[pos].equals(part)) return null;
            String subject = String.join(" ", Arrays.copyOfRange(rawWords, 0, mid));
            List<String> rest = new ArrayList<>(Arrays.asList(rawWords).subList(mid + 2, rawWords.length));
            String agent = "?SOMEONE";
            int byPos = rest.stream().map(String::toLowerCase).toList().indexOf("by");
            if (byPos >= 0) {                                    // "by John": the agent, up to the next preposition or the end
                int end = byPos + 1;
                while (end < rest.size() && !TIME_PREPOSITIONS.contains(rest.get(end).toLowerCase())) end++;
                agent = String.join(" ", rest.subList(byPos + 1, end));
                List<String> kept = new ArrayList<>(rest.subList(0, byPos));
                kept.addAll(rest.subList(end, rest.size()));
                rest = kept;
            }
            boolean past = rawWords[mid].equalsIgnoreCase("was") || rawWords[mid].equalsIgnoreCase("were");
            String verb = past ? part : lemmas.get(0) + "s";
            Result result = plainBest(agent + " " + verb + " " + subject + (rest.isEmpty() ? "" : " " + String.join(" ", rest)));
            if (result == null) return null;
            String kif = result.kif;
            if (agent.equals("?SOMEONE")) {
                Open opened = open(kif);
                opened.conj.removeIf(conjunct -> conjunct.contains("?SOMEONE"));
                if (opened.conj.isEmpty()) return null;
                kif = opened.closed();
            }
            return new Result(kif, result.score + 1, result.unknownTerms);
        }
        return null;
    }

    private static final Set<String> PRONOUNS = Set.of("he", "she", "him", "her", "they", "them", "it");

    //=======================================
    /**
     * Read two clauses in order: "S1 after S2" gives both events and
     * (earlier (WhenFn E2) (WhenFn E1)); "before" the other way round; "while"
     * (overlapsTemporally (WhenFn E1) (WhenFn E2)). A pronoun in either clause refers to the
     * other clause's subject; the same named person in both clauses is one individual.
     *
     * @param first the words of the first clause
     * @param second the words of the second clause
     * @param connective "after", "before" or "while"
     * @return the reading, or null if either clause has no event
     */
    private Result temporalOrder(String[] first, String[] second, String connective) {
        String firstSubj = subjectWords(first), secondSubj = subjectWords(second);
        String firstText = resolvePronouns(first, secondSubj), secondText = resolvePronouns(second, firstSubj);
        List<Result> firstResults = parse(firstText), secondResults = parse(secondText);
        if (firstResults.isEmpty() || secondResults.isEmpty()) return null;
        Open firstOpen = open(firstResults.get(0).kif), secondOpen = open(secondResults.get(0).kif);
        firstOpen.event = varOf(firstOpen, this::isProcessClass);
        secondOpen.event = varOf(secondOpen, this::isProcessClass);
        if (firstOpen.event == null || secondOpen.event == null) return null;
        Set<String> used = new HashSet<>(firstOpen.vars);
        renameApart(secondOpen, used);
        // the same named individual in both clauses
        for (String cond : new ArrayList<>(secondOpen.conj)) {
            Matcher nameMatch = Pattern.compile("^\\(names (\"[^\"]*\") (\\?\\w+)\\)$").matcher(cond);
            if (!nameMatch.matches()) continue;
            for (String firstCond : firstOpen.conj) {
                Matcher sameMatch = Pattern.compile("^\\(names " + Pattern.quote(nameMatch.group(1)) + " (\\?\\w+)\\)$").matcher(firstCond);
                if (sameMatch.matches()) {
                    renameVar(secondOpen, nameMatch.group(2), sameMatch.group(1));
                    secondOpen.vars.remove(sameMatch.group(1));
                }
            }
        }
        Open all = new Open();
        all.vars.addAll(firstOpen.vars);
        for (String value : secondOpen.vars) if (!all.vars.contains(value)) all.vars.add(value);
        all.conj.addAll(firstOpen.conj);
        for (String cond : secondOpen.conj) if (!all.conj.contains(cond)) all.conj.add(cond);
        String firstTime = "(WhenFn " + firstOpen.event + ")", secondTime = "(WhenFn " + secondOpen.event + ")";
        all.conj.add(switch (connective) {
            case "after" -> "(earlier " + secondTime + " " + firstTime + ")";
            case "before" -> "(earlier " + firstTime + " " + secondTime + ")";
            default -> "(overlapsTemporally " + firstTime + " " + secondTime + ")";
        });
        List<String> unknown = new ArrayList<>(firstResults.get(0).unknownTerms);
        unknown.addAll(secondResults.get(0).unknownTerms);
        return new Result(all.closed(), firstResults.get(0).score + secondResults.get(0).score + 3, dedupe(unknown));
    }

    //=======================================
    /**
     * The words of a clause before its verb: "Bill was fired" gives "Bill".
     *
     * @param clause the clause's words
     * @return the subject's words, or null if no verb is found
     */
    private String subjectWords(String[] clause) {
        int pos = 0;
        while (pos < clause.length && !BE_FORMS.contains(clause[pos].toLowerCase())
               && (pos == 0 || verbLemmas(clause[pos].toLowerCase()).isEmpty() || Character.isUpperCase(clause[pos].charAt(0)))) pos++;
        return pos == 0 ? null : String.join(" ", Arrays.copyOfRange(clause, 0, pos));
    }

    //=======================================
    /**
     * Replace the pronouns of a clause by a noun phrase.
     *
     * @param clause the clause's words
     * @param antecedent the noun phrase, or null to leave the pronouns
     * @return the clause
     */
    private static String resolvePronouns(String[] clause, String antecedent) {
        List<String> out = new ArrayList<>();
        for (String word : clause) out.add(antecedent != null && PRONOUNS.contains(word.toLowerCase()) ? antecedent : word);
        return String.join(" ", out);
    }

    //=======================================
    /**
     * Read "S1 because S2": (causesProposition F2 F1), the reason first.
     *
     * @param effect the first clause
     * @param reason the second
     * @return the readings, from the two best readings of each clause
     */
    private List<Result> because(String effect, String reason) {
        List<Result> effects, reasons;
        innerDepth++;
        try {
            effects = parsePlain(effect);
            reasons = parsePlain(reason);
        } finally {
            innerDepth--;
        }
        List<Result> out = new ArrayList<>();
        for (Result result : effects.subList(0, Math.min(2, effects.size())))
            for (Result reasonResult : reasons.subList(0, Math.min(2, reasons.size()))) {
                List<String> unknown = new ArrayList<>(result.unknownTerms);
                unknown.addAll(reasonResult.unknownTerms);
                out.add(new Result("(causesProposition " + reasonResult.kif + " " + result.kif + ")", result.score + reasonResult.score + 2, dedupe(unknown)));
            }
        return out;
    }

    /** SUMO's alethic and deontic attributes used for modals. */
    static final String POSSIBILITY = "Possibility", OBLIGATION = "Obligation";

    private static final Set<String> MODALS_POSSIBLE = Set.of("can", "may", "could", "might");
    private static final Set<String> MODALS_OBLIGED = Set.of("must", "should", "ought");
    private static final Map<String, String> NEGATED_MODALS = Map.of(
        "cannot", "can", "can't", "can", "couldn't", "could", "mustn't", "must", "shouldn't", "should", "mightn't", "might");
    /** "X is allowed to ...", "X is required to ...", "X is forbidden to ...". */
    private static final Map<String, String> PASSIVE_DEONTIC = Map.ofEntries(
        Map.entry("allowed", "right"), Map.entry("permitted", "right"), Map.entry("authorized", "right"),
        Map.entry("entitled", "right"),
        Map.entry("required", "obligation"), Map.entry("obliged", "obligation"), Map.entry("obligated", "obligation"),
        Map.entry("ordered", "obligation"), Map.entry("forced", "obligation"),
        Map.entry("forbidden", "prohibition"), Map.entry("prohibited", "prohibition"), Map.entry("banned", "prohibition"));
    /** "Y allows X to ...", "Y requires X to ...", "Y forbids X to ...", any tense. */
    private static final Map<String, String> CONFERRING = new HashMap<>();
    static {
        for (String value : new String[]{"allow", "allows", "allowed", "permit", "permits", "permitted", "authorize",
                                     "authorizes", "authorized", "entitle", "entitles", "entitled", "let", "lets"})
            CONFERRING.put(value, "right");
        for (String value : new String[]{"require", "requires", "required", "oblige", "obliges", "obliged", "obligate",
                                     "obligates", "obligated", "order", "orders", "ordered", "force", "forces", "forced",
                                     "command", "commands", "commanded", "compel", "compels", "compelled"})
            CONFERRING.put(value, "obligation");
        for (String value : new String[]{"forbid", "forbids", "forbade", "forbidden", "prohibit", "prohibits", "prohibited",
                                     "ban", "bans", "banned"})
            CONFERRING.put(value, "prohibition");
    }

    //=======================================
    /**
     * Read the special constructions: "because", "used to", comparisons, purposes, the
     * weather, events in order, the passive, "caused", and modal verbs. Modal readings are
     * built around the plain reading of the inner clause F, with the subject replaced by a
     * variable:
     * <ul>
     *  <li>"John can drive." (an agent, an action with no object): (capability Driving agent John);</li>
     *  <li>"John can drive a car.", "A rock may fall.", "it can rain": (modalAttribute F Possibility);</li>
     *  <li>"John must pay.", "John should pay.": (holdsObligation John F);</li>
     *  <li>"The bill must be paid" and other subjects that are not agents: (modalAttribute F Obligation);</li>
     *  <li>"John is allowed to drive.": (holdsRight John F); "John is forbidden to drive.": (holdsObligation John (not F));</li>
     *  <li>"Mary allows John to drive.": (confersRight Mary John F); "Mary requires John to pay.":
     *      (confersObligation Mary John F); "Mary forbids John to drive.": (confersObligation Mary John (not F)).</li>
     * </ul>
     * "cannot", "must not" and the like negate the possibility, (not (modalAttribute F
     * Possibility)), the capability, or the obliged formula, (holdsObligation John (not F)).
     *
     * @param sentence the sentence
     * @return the readings (empty if there are none)
     */
    private List<Result> modalReadings(String sentence) {
        List<String> raw = Tokenizer.tokenize(sentence);              // unnormalized: "did not" stays two words
        String[] rawWords = raw.toArray(new String[0]);
        List<Result> because = becauseClause(rawWords);
        if (because != null) return new ArrayList<>(because);
        List<Result> out = new ArrayList<>();
        Result special = specialConstruction(rawWords);
        if (special != null) { out.add(special); return out; }
        List<Result> becauseOf = becauseOf(rawWords);
        if (!becauseOf.isEmpty()) { out.addAll(becauseOf); return out; }
        Result purpose = purpose(rawWords);
        if (purpose != null) out.add(purpose);
        // "It's cold today": the weather here, or how the speaker feels
        Result weather = weather(rawWords);
        if (weather != null) {
            out.add(weather);
            Result feel = feeling(rawWords);
            if (feel != null) out.add(feel);
            return out;
        }
        Result ordered = temporalClauses(rawWords);
        if (ordered != null) { out.add(ordered); return out; }
        // "Bill was fired", "The ball was kicked by John": the passive
        Result passive = passive(rawWords);
        if (passive != null) out.add(passive);
        Result caused = causalClause(rawWords);
        if (caused != null) out.add(caused);
        addModalWordReadings(sentence, out);
        return out;
    }

    //=======================================
    /**
     * Read "S1 because S2" or "Because S2, S1".
     *
     * @param rawWords the sentence's tokens
     * @return the readings, or null if the sentence is not one of these (including "because
     *         of", which is read elsewhere)
     */
    private List<Result> becauseClause(String[] rawWords) {
        // "S1 because S2", "Because S2, S1": (causesProposition F2 F1)
        for (int until = 0; until < rawWords.length; until++) {
            if (!rawWords[until].equalsIgnoreCase("because")) continue;
            if (until + 1 < rawWords.length && rawWords[until + 1].equalsIgnoreCase("of")) return null;       // "because of NP" is handled elsewhere
            int len = rawWords.length;
            String effect, reason;
            if (until == 0) {
                int comma = -1;
                for (int col = 1; col < len; col++) if (rawWords[col].equals(",")) { comma = col; break; }
                if (comma < 2 || comma >= len - 1) return null;
                reason = String.join(" ", Arrays.copyOfRange(rawWords, 1, comma));
                effect = String.join(" ", Arrays.copyOfRange(rawWords, comma + 1, len));
            } else if (until < len - 1) {
                effect = String.join(" ", Arrays.copyOfRange(rawWords, 0, until)).replaceAll("\\s*,$", "");
                reason = String.join(" ", Arrays.copyOfRange(rawWords, until + 1, len));
            } else return null;
            return because(effect, reason);
        }
        return null;
    }

    //=======================================
    /**
     * Try the constructions with a fixed shape: "used to", "a saw is a tool", device states,
     * gradable adjectives, "neither ... nor", "too many" and "only ... at".
     *
     * @param rawWords the sentence's tokens
     * @return the first reading found, or null
     */
    private Result specialConstruction(String[] rawWords) {
        // comparisons and measurements: "Kim is taller than Lee", "XJ6 is a small asteroid", "Kim is six feet tall",
        // "My coffee is neither cold nor hot"; and "too many", "only ... at"
        Result special = usedFor(rawWords);
        if (special == null) special = genericCopula(rawWords);
        if (special == null) special = deviceState(rawWords);
        if (special == null) special = gradable(rawWords);
        if (special == null) special = neitherNor(rawWords);
        if (special == null) special = tooMany(rawWords);
        if (special == null) special = onlyAt(rawWords);
        return special;
    }

    //=======================================
    /**
     * Read "S1 after S2", "After S2, S1", "S1 before S2" or "S1 while S2".
     *
     * @param rawWords the sentence's tokens
     * @return the reading, or null if the sentence is not one of these
     */
    private Result temporalClauses(String[] rawWords) {
        // "S1 after S2", "After S2, S1", "S1 before S2", "S1 while S2": two events in order
        for (int until = 0; until < rawWords.length; until++) {
            String connective = rawWords[until].toLowerCase();
            if (!(connective.equals("after") || connective.equals("before") || connective.equals("while"))) continue;
            String[] first, second;
            if (until == 0) {
                int comma = Arrays.asList(rawWords).indexOf(",");
                if (comma < 2) return null;
                second = Arrays.copyOfRange(rawWords, 1, comma);
                first = Arrays.copyOfRange(rawWords, comma + 1, rawWords.length);
            } else {
                first = Arrays.copyOfRange(rawWords, 0, until);
                second = Arrays.copyOfRange(rawWords, until + 1, rawWords.length);
            }
            if (first.length == 0 || second.length == 0) return null;
            return temporalOrder(first, second, connective);
        }
        return null;
    }

    //=======================================
    /**
     * Read "SUBJ caused OBJ", at the first form of "cause".
     *
     * @param rawWords the sentence's tokens
     * @return the reading, or null if the sentence is not one of these
     */
    private Result causalClause(String[] rawWords) {
        // "SUBJ caused OBJ": subjects and objects that are not simply processes
        for (int col = 1; col < rawWords.length - 1; col++) {
            String word = rawWords[col].toLowerCase();
            if (word.equals("cause") || word.equals("causes") || word.equals("caused"))
                return causal(Arrays.copyOfRange(rawWords, 0, col), Arrays.copyOfRange(rawWords, col + 1, rawWords.length));
        }
        return null;
    }

    //=======================================
    /**
     * Add the readings of the first modal word of a sentence: an attitude ("wants"), a modal
     * verb ("can", "must not"), a passive deontic verb ("is allowed to") or a conferring verb
     * ("allows X to"). Side effect: adds to out.
     *
     * @param sentence the sentence
     * @param out the readings so far
     */
    private void addModalWordReadings(String sentence, List<Result> out) {
        List<String[]> pairs = Tokenizer.normalize(Tokenizer.tokenize(sentence));
        int count = pairs.size();
        String[] tokens = new String[count], lower = new String[count];
        for (int index = 0; index < count; index++) { tokens[index] = pairs.get(index)[0]; lower[index] = pairs.get(index)[1]; }
        for (int mid = 1; mid < count - 1; mid++) {
            String word = lower[mid];
            if (ATTITUDES.contains(word)) {
                addAttitudeReadings(sentence, tokens, lower, mid, out);
                return;
            }
            boolean neg = false;
            String modal = null;
            int vp = mid + 1;
            if (NEGATED_MODALS.containsKey(word)) { modal = NEGATED_MODALS.get(word); neg = true; }
            else if (MODALS_POSSIBLE.contains(word) || MODALS_OBLIGED.contains(word)) {
                modal = word;
                if (word.equals("ought") && vp < count && lower[vp].equals("to")) vp++;
                if (vp < count && lower[vp].equals("not")) { neg = true; vp++; }
            }
            if (modal != null && vp < count) {
                out.addAll(modal(sentence, tokens, lower, 0, mid, null, vp, count, modal, neg, mid));
                return;                                     // the first modal word decides
            }
            // "X is allowed to VP", "X is not permitted to VP"
            if (Set.of("is", "are", "am", "was", "were").contains(word) && mid + 2 < count) {
                int pos = mid + 1;
                boolean notted = false;
                if (lower[pos].equals("not")) { notted = true; pos++; }
                if (pos + 1 < count && PASSIVE_DEONTIC.containsKey(lower[pos]) && (lower[pos + 1].equals("to") || lower[pos + 1].equals("from")) && pos + 2 < count) {
                    out.addAll(modal(sentence, tokens, lower, 0, mid, null, pos + 2, count, "passive:" + PASSIVE_DEONTIC.get(lower[pos]), notted, pos));
                    return;
                }
            }
            // "Y allows X to VP"
            if (CONFERRING.containsKey(word)) {
                for (int to = mid + 2; to < count - 1; to++)
                    if (lower[to].equals("to") || (lower[to].equals("from") && CONFERRING.get(word).equals("prohibition"))) {
                        out.addAll(modal(sentence, tokens, lower, mid + 1, to, new int[]{0, mid}, to + 1, count, "confer:" + CONFERRING.get(word), false, mid));
                        break;
                    }
            }
        }
    }

    //=======================================
    /**
     * Add the readings of an attitude verb: "John wants to eat eggs", "John likes eating
     * eggs", "John likes eggs". Side effect: adds to out.
     *
     * @param sentence the sentence
     * @param tokens the sentence's tokens
     * @param lower the tokens in lower case
     * @param mid the attitude verb's position
     * @param out the readings so far
     */
    private void addAttitudeReadings(String sentence, String[] tokens, String[] lower, int mid, List<Result> out) {
        // attitudes: "John wants to eat eggs", "John likes eating eggs", "John likes eggs"
        int count = tokens.length;
        if (lower[mid + 1].equals("to") && mid + 2 < count) {
            out.addAll(modal(sentence, tokens, lower, 0, mid, null, mid + 2, count, "desire", false, mid));
            return;
        }
        if (lower[mid + 1].endsWith("ing") && !verbLemmas(lower[mid + 1]).isEmpty()) {
            out.addAll(modal(sentence, tokens, lower, 0, mid, null, mid + 1, count, "desire", false, mid));
            if (!out.isEmpty()) return;
        }
        out.addAll(wantsObject(sentence, 0, mid, mid + 1, count));
    }

    //=======================================
    /**
     * Make the readings of one modal construction: the inner verb phrase is read without
     * tense with a variable as its subject, and the agent (and the grantor, for conferring
     * verbs) as terms of the sentence. A template that uses the modal word as one of its own
     * words competes, and a well-typed one wins outright. Side effect: the parser's state is
     * set to the sentence's words.
     *
     * @param sentence the sentence
     * @param tokens the sentence's tokens
     * @param items the tokens in lower case
     * @param begin where the agent starts
     * @param until where the agent ends
     * @param grantor {start, end} of the grantor, or null
     * @param vp where the inner verb phrase starts
     * @param end where it ends
     * @param kind the construction: a modal word, "desire", "frequency:Likely", "passive:right", "confer:obligation" and so on
     * @param neg whether it is negated
     * @param keyWord the position of the modal word
     * @return the readings (empty if the inner clause has no reading, or a template wins)
     */
    private List<Result> modal(String sentence, String[] tokens, String[] items, int begin, int until, int[] grantor,
                               int vp, int end, String kind, boolean neg, int keyWord) {
        // the inner clause, its subject a variable, without tense
        String agentVar = "?AGENT";
        String[] vpWords = Arrays.copyOfRange(tokens, vp, end);
        if (vpWords.length > 0 && vpWords[0].toLowerCase().endsWith("ing")) {       // "forbids John from smoking"
            List<String> lemmas = verbLemmas(vpWords[0].toLowerCase());
            if (!lemmas.isEmpty()) vpWords[0] = lemmas.get(0);
        }
        String inner = agentVar + " " + String.join(" ", vpWords);
        List<Result> innerReadings;
        TenseMode saved = tenseMode;
        innerDepth++;
        try {
            tenseMode = TenseMode.IGNORE;
            innerReadings = parsePlain(inner);
        } finally {
            tenseMode = saved;
            innerDepth--;
        }
        if (innerReadings.isEmpty()) return List.of();
        // the agent (and grantor) as terms of the whole sentence
        normalize(Tokenizer.tokenize(sentence));
        memo = new HashMap<>();
        varClass = new HashMap<>();
        if (until > toks.length || (grantor != null && grantor[1] > toks.length)) return List.of();
        // a template whose own words include the modal word ("%1 may have %2", "%2 requires customers
        // to wear %1") is a reading of its own: the modal analysis then only competes, it does not win outright
        double templatePenalty = 0;
        for (Reading reading : templateSpan(0, toks.length, 0, false)) {
            if (keyWord >= toks.length || !reading.words.get(keyWord) || reading.words.cardinality() < 2) continue;   // more than the bare verb
            boolean typed = true;
            for (Map.Entry<Integer, Term> entry : reading.args.entrySet()) if (misfit(reading.accept.relation, entry.getKey(), entry.getValue())) typed = false;
            if (typed) return List.of();                  // a well-typed template reading: the modal analysis is not needed
            templatePenalty = 2;
        }
        List<Term> agents = new ArrayList<>(readTerm(begin, until, 0));
        agents.sort(Comparator.comparingDouble((Term term) -> -term.score));
        List<Term> grantors = grantor == null ? Collections.singletonList(null) : new ArrayList<>(readTerm(grantor[0], grantor[1], 0));
        if (grantor != null) grantors.sort(Comparator.comparingDouble((Term term) -> -term.score));
        List<Result> out = new ArrayList<>();
        int innerCount = 0;
        for (Result innerReading : innerReadings) {
            if (!innerReading.kif.contains(agentVar) || ++innerCount > 3) continue;
            for (Term agent : agents.subList(0, Math.min(3, agents.size())))
                for (Term grantorTerm : grantors.subList(0, Math.min(3, grantors.size()))) {
                    Result result = compose(innerReading, agent, grantorTerm, kind, neg, agentVar);
                    if (result != null) out.add(templatePenalty == 0 ? result : new Result(result.kif, result.score - templatePenalty, result.unknownTerms));
                }
        }
        return out;
    }

    //=======================================
    /**
     * Make one modal reading from the inner clause, the agent and the grantor.
     *
     * @param inner the inner clause's reading, with agentVar as its subject
     * @param agent the agent's term
     * @param grantor the grantor's term, or null
     * @param kind the construction (see modal)
     * @param neg whether it is negated
     * @param agentVar the variable that stands for the agent in the inner clause
     * @return the reading, or null for an unknown kind
     */
    private Result compose(Result inner, Term agent, Term grantor, String kind, boolean neg, String agentVar) {
        String form = inner.kif.replace(agentVar, agent.kif);
        boolean isAgent = isA(agent, "CognitiveAgent") || isA(agent, "Human") || isA(agent, "Organization");
        double[] bonus = {1.5};
        String atom = modalAtom(inner, agent, grantor, kind, neg, agentVar, form, isAgent, bonus);
        if (atom == null) return null;
        if (kind.startsWith("confer:")) bonus[0] += 2.5;     // "Y requires X to VP": the construction itself is the evidence
        if ((kind.startsWith("passive:") || kind.startsWith("confer:")) && !isAgent) bonus[0] -= 1;   // rights belong to agents
        List<Ref> refs = new ArrayList<>(agent.refs);
        if (grantor != null) refs.addAll(grantor.refs);
        aliases = new HashMap<>();
        Box box = quantify(refs, List.of(new Atom(atom)), false);
        Set<String> reserved = new HashSet<>();
        Matcher varMatch = Pattern.compile("\\?[A-Z][A-Z0-9]*").matcher(form);
        while (varMatch.find()) reserved.add(varMatch.group());
        String kif = nameVariables(resolveAliases(render(box, new LinkedHashMap<>(), false, true)), reserved);
        List<String> unknown = new ArrayList<>(inner.unknownTerms);
        unknown.addAll(agent.unknown);
        if (grantor != null) unknown.addAll(grantor.unknown);
        double score = inner.score + agent.score + (grantor == null ? 0 : grantor.score) + bonus[0];
        return new Result(kif, score, dedupe(unknown));
    }

    //=======================================
    /**
     * Make the formula of a modal construction around the inner formula.
     *
     * @param inner the inner clause's reading
     * @param agent the agent's term
     * @param grantor the grantor's term, or null
     * @param kind the construction (see modal)
     * @param neg whether it is negated
     * @param agentVar the variable that stands for the agent in the inner clause
     * @param form the inner formula, with the agent put in
     * @param isAgent whether the agent is a CognitiveAgent, Human or Organization
     * @param bonus the score bonus (side effect: raised for capabilities and desires)
     * @return the formula, or null for an unknown kind
     */
    private String modalAtom(Result inner, Term agent, Term grantor, String kind, boolean neg, String agentVar,
                             String form, boolean isAgent, double[] bonus) {
        switch (kind) {
            case "can", "could" -> {
                String[] cap = isAgent ? capabilityOf(inner.kif, agentVar) : null;
                String atom;
                if (cap != null) {
                    atom = "(capability " + cap[0] + " " + cap[1] + " " + agent.kif + ")";
                    bonus[0] += 0.5;
                } else atom = "(modalAttribute " + form + " " + POSSIBILITY + ")";
                return neg ? "(not " + atom + ")" : atom;
            }
            case "frequency:Likely", "frequency:Unlikely" -> { return "(modalAttribute " + form + " " + kind.substring(10) + ")"; }
            case "may", "might" -> {
                return neg ? "(modalAttribute (not " + form + ") " + POSSIBILITY + ")" : "(modalAttribute " + form + " " + POSSIBILITY + ")";
            }
            case "must", "should", "ought" -> {
                String gloss = neg ? "(not " + form + ")" : form;
                return isAgent ? "(holdsObligation " + agent.kif + " " + gloss + ")" : "(modalAttribute " + gloss + " " + OBLIGATION + ")";
            }
            case "passive:right" -> {
                return neg ? "(not (holdsRight " + agent.kif + " " + form + "))" : "(holdsRight " + agent.kif + " " + form + ")";
            }
            case "passive:obligation" -> {
                return neg ? "(not (holdsObligation " + agent.kif + " " + form + "))" : "(holdsObligation " + agent.kif + " " + form + ")";
            }
            case "passive:prohibition" -> {
                return neg ? "(not (holdsObligation " + agent.kif + " (not " + form + ")))" : "(holdsObligation " + agent.kif + " (not " + form + "))";
            }
            case "desire" -> {
                bonus[0] += 1.5;
                return "(desires " + agent.kif + " " + form + ")";
            }
            case "confer:right" -> { return "(confersRight " + grantor.kif + " " + agent.kif + " " + form + ")"; }
            case "confer:obligation" -> { return "(confersObligation " + grantor.kif + " " + agent.kif + " " + form + ")"; }
            case "confer:prohibition" -> { return "(confersObligation " + grantor.kif + " " + agent.kif + " (not " + form + "))"; }
            default -> { return null; }
        }
    }

    //=======================================
    /**
     * Decide whether an inner clause is just an action with the agent in one role:
     * (exists (?E) (and (instance ?E Driving) (agent ?E ?AGENT))).
     *
     * @param kif the inner clause's formula
     * @param agentVar the agent's variable
     * @return {class, role}, or null if it is not
     */
    private String[] capabilityOf(String kif, String agentVar) {
        Matcher match = Pattern.compile("^\\(exists \\((\\?\\w+)\\) \\(and \\(instance \\1 (\\w+)\\) \\((\\w+) \\1 "
                                    + Pattern.quote(agentVar) + "\\)\\)\\)$").matcher(kif.strip());
        if (!match.matches()) return null;
        String cls = match.group(2), role = match.group(3);
        if (!tax.isClass(cls) || !tax.isSubclass(cls, "Process")) return null;
        return new String[]{cls, role};
    }

    //=======================================
    /**
     * SUMO's argument types, for describing the terms that answer a question.
     *
     * @return the types, read from the grammar's taxonomy
     */
    public VampireQa.Types types() {
        return new VampireQa.Types() {
            public String domain(String relation, int arg) { return tax.isKnown(relation) ? tax.domain(relation, arg) : null; }
            public boolean isSubclass(String sub, String sup) {
                return tax.isKnown(sub) && tax.isKnown(sup) && !sub.equals(sup) && tax.isSubclass(sub, sup);
            }
        };
    }

    //=======================================
    /**
     * Decide whether a symbol is a class of processes (events).
     *
     * @param sym the symbol
     * @return true if it is a subclass of Process
     */
    public boolean isProcessClass(String sym) { return tax.isClass(sym) && tax.isSubclass(sym, "Process"); }

    //=======================================
    /**
     * Translate a sentence by its best reading.
     *
     * @param sentence the sentence
     * @return the best reading's SUO-KIF, or null if there is none
     */
    public String translate(String sentence) {
        List<Result> results = parse(sentence);
        return results.isEmpty() ? null : results.get(0).kif;
    }

    //=======================================
    /**
     * Set the parser's words to a sentence's tokens. Contractions are folded as for templates
     * (see {@link Tokenizer#normalize}), and a comma just before "then", "and" or "or" is
     * dropped, so "If A, then B" and "A, B, and C" read the same as without it. Side effect:
     * sets the words and their lower-case forms.
     *
     * @param in the tokens
     */
    private void normalize(List<String> in) {
        List<String[]> pairs = Tokenizer.normalize(in);
        List<String> tokens = new ArrayList<>(), lowered = new ArrayList<>();
        for (int index = 0; index < pairs.size(); index++) {
            String lower = pairs.get(index)[1];
            String next = index + 1 < pairs.size() ? pairs.get(index + 1)[1] : "";
            if (lower.equals(",") && (next.equals("then") || next.equals("and") || next.equals("or"))) continue;
            tokens.add(pairs.get(index)[0]);
            lowered.add(lower);
        }
        toks = tokens.toArray(new String[0]);
        low = lowered.toArray(new String[0]);
    }

    // ------------------------------------------------------------------ sentence level

    //=======================================
    /**
     * Look up the readings of a span in the table of the sentence being read, computing and
     * storing them the first time. Side effect: adds to the table.
     *
     * @param key the span and the kind of reading
     * @param supplier computes the readings
     * @return the readings
     */
    @SuppressWarnings("unchecked")
    private <T> List<T> memoized(String key, java.util.function.Supplier<List<T>> supplier) {
        Object value = memo.get(key);
        if (value != null) return (List<T>) value;
        List<T> results = supplier.get();
        memo.put(key, results);
        return results;
    }

    //=======================================
    /**
     * Read a span as S := "if" S "then" S | Disj.
     *
     * @param index where the span starts
     * @param end where it ends
     * @return the readings
     */
    private List<Sem> sentence(int index, int end) {
        return memoized("S" + index + ":" + end, () -> {
            List<Sem> out = new ArrayList<>(disjunction(index, end));
            if (end - index >= 4 && low[index].equals("if")) {
                for (int mark = index + 2; mark < end - 1; mark++) {
                    if (!low[mark].equals("then")) continue;
                    for (Sem sem : sentence(index + 1, mark))
                        for (Sem rest : sentence(mark + 1, end))
                            out.add(new Sem(new Box(List.of(), List.of(new Imp(sem.box, rest.box))),
                                            sem.score + rest.score + 2 * CONNECTIVE, concat(sem.unknown, rest.unknown)));
                }
            }
            return beam(out);
        });
    }

    //=======================================
    /**
     * Read a span as Disj := Conj ("or" Conj)*.
     *
     * @param index where the span starts
     * @param end where it ends
     * @return the readings
     */
    private List<Sem> disjunction(int index, int end) {
        return memoized("D" + index + ":" + end, () -> {
            List<Sem> out = new ArrayList<>(conjunction(index, end));
            for (int mark = index + 1; mark < end - 1; mark++) {
                if (!low[mark].equals("or")) continue;
                for (Sem sem : conjunction(index, mark))
                    for (Sem rest : disjunction(mark + 1, end))
                        out.add(new Sem(new Box(List.of(), List.of(new Or(sem.box, rest.box))),
                                        sem.score + rest.score + CONNECTIVE, concat(sem.unknown, rest.unknown)));
            }
            return beam(out);
        });
    }

    //=======================================
    /**
     * Read a span as Conj := Clause ("and" Clause)*.
     *
     * @param index where the span starts
     * @param end where it ends
     * @return the readings
     */
    private List<Sem> conjunction(int index, int end) {
        return memoized("C" + index + ":" + end, () -> {
            List<Sem> out = new ArrayList<>(timedClause(index, end));
            for (int mark = index + 1; mark < end - 1; mark++) {
                if (!low[mark].equals("and")) continue;
                for (Sem sem : timedClause(index, mark))
                    for (Sem rest : conjunction(mark + 1, end))
                        out.add(new Sem(merge(sem.box, rest.box), sem.score + rest.score + CONNECTIVE,
                                        concat(sem.unknown, rest.unknown)));
            }
            return beam(out);
        });
    }

    //=======================================
    /**
     * Read a span as a clause before its time is attached: template paths, the copula, and
     * (for a verb no matching template has as one of its own words) event clauses from
     * WordNet.
     *
     * @param index where the span starts
     * @param end where it ends
     * @return the readings
     */
    private List<CSem> rawClause(int index, int end) {
        return memoized("K" + index + ":" + end, () -> {
            List<CSem> out = new ArrayList<>();
            java.util.BitSet templateWords = new java.util.BitSet();   // tokens some template matched as its own words
            for (Reading reading : templateSpan(index, end, 0, false)) {
                // "approves the bill": approves relates two agents, so the verb stays open for an event
                // reading, which the ProcessTypes sheet then vets (without a sheet, templates always win)
                boolean typed = true;
                for (Map.Entry<Integer, Term> entry : reading.args.entrySet())
                    if (processTypes != null && misfit(reading.accept.relation, entry.getKey(), entry.getValue())) typed = false;
                if (typed) templateWords.or(reading.words);
                List<Ref> refs = new ArrayList<>();
                boolean physical = false;
                for (Term term : new java.util.TreeMap<>(reading.args).values()) {
                    refs.addAll(term.refs);
                    physical |= possiblyPhysical(term);
                }
                Map<Integer, Term> args = coerceArgs(reading.accept.relation, reading.args, refs);
                Atom atom = new Atom(build(reading.accept, args));
                out.add(new CSem(refs, List.of(atom), reading.accept.negated, reading.tense, null, !physical, reading.score, reading.unknown));
            }
            copula(index, end, out);
            eventClause(index, end, templateWords, out);    // WordNet verbs fill in where no template covers the verb
            out.sort(Comparator.comparingDouble((CSem sem) -> -sem.score));
            return out.size() > BEAM ? new ArrayList<>(out.subList(0, BEAM)) : out;
        });
    }

    //=======================================
    /**
     * Read a span as a clause with no time phrase.
     *
     * @param index where the span starts
     * @param end where it ends
     * @return the readings, with their tense attached
     */
    private List<Sem> clause(int index, int end) {
        List<Sem> out = new ArrayList<>();
        for (CSem sem : rawClause(index, end)) out.add(finish(sem, null));
        return out;
    }

    //=======================================
    /**
     * Read a span as a clause, optionally with a time phrase after it ("... in 2024") or
     * before it ("In 2024, ...").
     *
     * @param index where the span starts
     * @param end where it ends
     * @return the readings
     */
    private List<Sem> timedClause(int index, int end) {
        return memoized("TC" + index + ":" + end, () -> {
            List<Sem> out = new ArrayList<>(clause(index, end));
            for (int depth = index + 1; depth < end; depth++) {
                if (!TIME_PREPOSITIONS.contains(low[depth]) && !isRelativeDay(low[depth]) && weekdayIndex(low[depth]) < 0
                    && !isRelativeTime(depth, end)) continue;
                for (DateSpec spec : datePhrase(depth, end))
                    for (CSem sem : rawClause(index, depth)) out.add(finish(sem, spec));
            }
            for (int depth = index + 1; depth < end - 1; depth++) {
                int start = low[depth].equals(",") ? depth + 1 : depth;
                if (start >= end) continue;
                for (DateSpec spec : datePhrase(index, depth))
                    for (CSem sem : rawClause(start, end)) out.add(finish(sem, spec));
            }
            return beam(out);
        });
    }

    //=======================================
    /**
     * Decide whether a filler could change over time. Abstract things (numbers, classes,
     * relations) cannot, so a statement only about them holds at all times.
     *
     * @param term the filler
     * @return true unless it is known to be abstract
     */
    private boolean possiblyPhysical(Term term) {
        if (term.constant != null) return !tax.isKnown(term.constant) || tax.isInstance(term.constant, "Physical");
        if (term.varClass != null) return !tax.isKnown(term.varClass) || tax.isSubclass(term.varClass, "Physical");
        return false;
    }

    //=======================================
    /**
     * Attach time to a clause. A process (an event clause) relates the event's time to now:
     * <pre>
     *   present (simple or progressive)  (during Now (WhenFn ?E))
     *   past                             (earlier (WhenFn ?E) Now)
     *   future                           (earlier Now (WhenFn ?E))
     *   with a date                      (during (WhenFn ?E) ?T) (instance ?T (YearFn 2024))
     * </pre>
     * A state is a formula, placed in time with holdsDuring:
     * <pre>
     *   present                          (holdsDuring Now formula)
     *   past / future                    ?T with (instance ?T TimeInterval) (earlier ?T Now) / (earlier Now ?T)
     *                                    and (holdsDuring ?T formula)
     *   with a date                      ?T with (instance ?T (YearFn 2024)), in place of the tense relation
     * </pre>
     * With TenseMode.IGNORE only dates are written. With CLOCK, Now is a variable ?NOW that is
     * an instance of the current minute.
     *
     * @param sem the clause
     * @param date its time phrase, or null
     * @return the clause's box, with its quantifiers
     */
    private Sem finish(CSem sem, DateSpec date) {
        List<Ref> refs = new ArrayList<>(sem.refs);
        List<Cond> body = new ArrayList<>(sem.body);
        double score = sem.score + (date != null ? date.score : 0);
        int time = (sem.tense & 3) == 0 ? PRESENT : sem.tense & 3;
        boolean useTense = tenseMode != TenseMode.IGNORE;
        String timeVar = "?@nt" + (sem.event != null ? sem.event.substring(4) : Integer.toHexString(System.identityHashCode(sem)));
        if (sem.event != null) {                                       // a process
            String when = "(WhenFn " + sem.event + ")";
            if (date != null) {
                varClass.put(timeVar, "Time");
                refs.add(new Ref(timeVar, date.cls, Quant.EXISTS, false, 200000, dateConds(date, timeVar)));
                body.add(new Atom("(during " + when + " " + date.term(timeVar) + ")"));
            } else if (useTense) {
                String name = nowTerm(refs);
                body.add(new Atom(switch (time) {
                    case PAST -> "(earlier " + when + " " + name + ")";
                    case FUTURE -> "(earlier " + name + " " + when + ")";
                    default -> "(during " + name + " " + when + ")";
                }));
            }
            return new Sem(quantify(refs, body, sem.negated), score, sem.unknown);
        }
        // a state
        if (date == null && (!useTense || (sem.tenseless && time == PRESENT)))
            return new Sem(quantify(refs, body, sem.negated), score, sem.unknown);
        if (date == null && time == PRESENT)
            return new Sem(quantifyState(refs, body, sem.negated, null, List.of(), nowTerm(refs)), score, sem.unknown);
        varClass.put(timeVar, "Time");
        List<Cond> conds = new ArrayList<>();
        if (date != null) for (String cond : dateConds(date, timeVar)) conds.add(new Atom(cond));
        else {
            String name = nowTerm(refs);
            conds.add(new Atom(time == PAST ? "(earlier " + timeVar + " " + name + ")" : "(earlier " + name + " " + timeVar + ")"));
        }
        Ref ref = new Ref(timeVar, date != null ? date.cls : "TimeInterval", Quant.EXISTS, false, 200000, List.of());
        return new Sem(quantifyState(refs, body, sem.negated, ref, conds, date != null ? date.term(timeVar) : null), score, sem.unknown);
    }

    //=======================================
    /**
     * The conditions on a time beyond its class (which its referent carries).
     *
     * @param dateSpec the time phrase
     * @param var the time's variable
     * @return the conditions
     */
    private static List<String> dateConds(DateSpec dateSpec, String var) {
        List<String> out = new ArrayList<>();
        if (dateSpec.extra == null) return out;
        String item = dateSpec.extra.replace("%T", var);
        if (item.startsWith("(and ")) {                 // several conditions: each its own conjunct
            Object term = KifCompare.parse(item);
            if (term instanceof List<?> list) { for (Object conjunct : list.subList(1, list.size())) out.add(KifCompare.str(conjunct)); return out; }
        }
        out.add(item);
        return out;
    }

    //=======================================
    /**
     * The term for now: "Now", or with TenseMode.CLOCK the variable ?NOW. Side effect: ?NOW is
     * added to refs as an instance of the current minute.
     *
     * @param refs the clause's referents
     * @return the term
     */
    private String nowTerm(List<Ref> refs) {
        if (tenseMode != TenseMode.CLOCK) return "Now";
        String value = "?@NOW";
        refs.add(new Ref(value, minuteExpr(now), Quant.DEF, false, -2, List.of()));
        return value;
    }

    //=======================================
    /**
     * Write a date as a SUMO day: (DayFn 25 (MonthFn November (YearFn 2024))).
     *
     * @param localDate the date
     * @return the term
     */
    private static String dayExpr(java.time.LocalDate localDate) {
        return "(DayFn " + localDate.getDayOfMonth() + " (MonthFn " + MONTHS[localDate.getMonthValue() - 1] + " (YearFn " + localDate.getYear() + ")))";
    }

    //=======================================
    /**
     * Write a time as a SUMO minute: (MinuteFn 30 (HourFn 15 (DayFn ...))).
     *
     * @param time the time
     * @return the term
     */
    private static String minuteExpr(java.time.LocalDateTime time) {
        return "(MinuteFn " + time.getMinute() + " (HourFn " + time.getHour() + " " + dayExpr(time.toLocalDate()) + "))";
    }

    //=======================================
    /**
     * Build the box of a state: presupposed referents outside; then every, no, a few, some;
     * then the time ?T (if any) with its conditions; then (holdsDuring time formula), where the
     * formula holds the indefinites ("a car"), the atomic formulas and the clause's negation.
     *
     * @param refs the clause's referents
     * @param body its conditions
     * @param negated whether the clause is negated
     * @param timeRef the time's referent, or null
     * @param timeConds the conditions on the time
     * @param timeConst the time as a constant (Now), when there is no time referent
     * @return the box
     */
    private static Box quantifyState(List<Ref> refs, List<Cond> body, boolean negated, Ref timeRef,
                                     List<Cond> timeConds, String timeConst) {
        List<Ref> outside = new ArrayList<>(), quantifiers = new ArrayList<>(), indefinites = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Ref ref : refs) {
            if (!seen.add(ref.var)) continue;
            if (ref.presupposed()) outside.add(ref);
            else (ref.quant == Quant.EXISTS ? indefinites : quantifiers).add(ref);
        }
        quantifiers.sort(Comparator.comparingInt(Ref::pos));
        indefinites.sort(Comparator.comparingInt(Ref::pos));
        Box formula = negated ? new Box(List.of(), List.of(new Not(new Box(indefinites, body))))
                              : new Box(indefinites, body);
        List<Cond> core = new ArrayList<>(timeConds);
        core.add(new HoldsDuring(timeConst != null ? timeConst : timeRef.var, formula));
        List<Ref> queue = new ArrayList<>(quantifiers);
        if (timeRef != null) queue.add(timeRef);
        Box inner = scope(queue, core);
        List<Ref> top = new ArrayList<>(outside);
        top.addAll(inner.refs);
        return new Box(top, inner.conds);
    }

    // ------------------------------------------------------------------ time phrases

    //=======================================
    /**
     * Decide whether a span is "last June", "next Tuesday" and the like.
     *
     * @param depth where the span starts
     * @param end where it ends
     * @return true if it is
     */
    private boolean isRelativeTime(int depth, int end) {
        return end - depth == 2 && (low[depth].equals("last") || low[depth].equals("next"))
               && (monthIndex(low[depth + 1]) >= 0 || weekdayIndex(low[depth + 1]) >= 0);
    }

    //=======================================
    /**
     * Decide whether a word is "today", "yesterday" or "tomorrow".
     *
     * @param word the word
     * @return true if it is
     */
    private static boolean isRelativeDay(String word) { return word.equals("today") || word.equals("yesterday") || word.equals("tomorrow"); }

    //=======================================
    /**
     * The number of a month's name, from 0: "november", "nov" and "nov." give 10.
     *
     * @param word the word
     * @return the number, or -1 if it is not a month
     */
    private static int monthIndex(String word) {
        String item = word.replace(".", "");
        for (int mid = 0; mid < 12; mid++) {
            String name = MONTHS[mid].toLowerCase();
            if (name.equals(item) || (item.length() == 3 && name.startsWith(item)) || (mid == 8 && item.equals("sept"))) return mid;
        }
        return -1;
    }

    //=======================================
    /**
     * The number of a day's name, from 0 for Monday.
     *
     * @param word the word, in lower case
     * @return the number, or -1 if it is not a day of the week
     */
    private static int weekdayIndex(String word) {
        for (int depth = 0; depth < 7; depth++) if (WEEKDAYS[depth].toLowerCase().equals(word)) return depth;
        return -1;
    }

    //=======================================
    /**
     * Read a span as a time phrase: "today", "yesterday" or "tomorrow"; "last June" or "next
     * Tuesday"; or in, on, at or during with a date or time:
     * <pre>
     *   2024                          (YearFn 2024)
     *   November                      November                 (a class: any November)
     *   November 2024                 (MonthFn November (YearFn 2024))
     *   November 25, 2024 / 25 November 2024 / 2024-11-25
     *                                 (DayFn 25 (MonthFn November (YearFn 2024)))
     *   Monday                        Monday
     *   3:30 pm, 3 pm, noon           (MinuteFn 30 (HourFn 15 Day)), and "at 3 pm on Monday" gives (HourFn 15 Monday)
     * </pre>
     * SUMO's YearFn, MonthFn, DayFn, HourFn and MinuteFn return classes (rangeSubclass), so a
     * time is an instance of them.
     *
     * @param index where the span starts
     * @param end where it ends
     * @return the readings (empty if the span is not a time phrase)
     */
    private List<DateSpec> datePhrase(int index, int end) {
        return memoized("DT" + index + ":" + end, () -> {
            if (end - index == 1 && isRelativeDay(low[index])) return new ArrayList<>(List.of(relativeDay(index)));
            // "last June", "next Tuesday": the most recent one before now, or the first one after
            if (end - index == 2 && (low[index].equals("last") || low[index].equals("next"))
                    && (monthIndex(low[index + 1]) >= 0 || weekdayIndex(low[index + 1]) >= 0))
                return new ArrayList<>(List.of(lastOrNext(index)));
            List<DateSpec> out = new ArrayList<>();
            double score = 1.5 * (end - index);                    // a time phrase outranks reading its words as an object
            // with a preposition ("on Tuesday", "at 3:50pm Tuesday"), or a bare day ("Saturday night")
            int from = TIME_PREPOSITIONS.contains(low[index]) && end - index >= 2 ? index + 1 : weekdayIndex(low[index]) >= 0 ? index : -1;
            if (from < 0) return out;
            for (String cls : dateExpr(from, end)) {
                int bar = cls.indexOf('|');
                out.add(bar < 0 ? new DateSpec(cls, null, score) : new DateSpec(cls.substring(0, bar), null, score, cls.substring(bar + 1)));
            }
            return out;
        });
    }

    //=======================================
    /**
     * Read "today", "yesterday" or "tomorrow": with TenseMode.CLOCK the day itself; otherwise
     * the day that contains now, or the day that meets it. Side effect: notes the class of a
     * new variable.
     *
     * @param index the word's position
     * @return the time phrase
     */
    private DateSpec relativeDay(int index) {
        double score = 2.5;
        int shift = low[index].equals("today") ? 0 : low[index].equals("yesterday") ? -1 : 1;
        if (tenseMode == TenseMode.CLOCK) return new DateSpec(dayExpr(now.toLocalDate().plusDays(shift)), null, score);
        if (shift == 0) return new DateSpec("Day", "(during Now %T)", score);
        String today = "?@nday" + index;
        varClass.put(today, "Day");
        String rel = shift < 0 ? "(meetsTemporally %T " + today + ")" : "(meetsTemporally " + today + " %T)";
        return new DateSpec("Day", "(exists (" + today + ") (and (instance " + today + " Day) (during Now "
                            + today + ") " + rel + "))", score);
    }

    //=======================================
    /**
     * Read "last June" or "next Tuesday": the most recent one before now, or the first one
     * after. With TenseMode.CLOCK this is a particular month or day. Side effect: notes the
     * class of a new variable.
     *
     * @param index the position of "last" or "next"
     * @return the time phrase
     */
    private DateSpec lastOrNext(int index) {
        boolean last = low[index].equals("last");
        boolean month = monthIndex(low[index + 1]) >= 0;
        String cls = month ? MONTHS[monthIndex(low[index + 1])] : WEEKDAYS[weekdayIndex(low[index + 1])];
        double score = 3.5;
        if (tenseMode == TenseMode.CLOCK) {
            java.time.LocalDate today = now.toLocalDate();
            if (month) {
                int monthNumber = monthIndex(low[index + 1]) + 1, year = today.getYear();
                if (last) { if (monthNumber >= today.getMonthValue()) year--; } else if (monthNumber <= today.getMonthValue()) year++;
                return new DateSpec("(MonthFn " + cls + " (YearFn " + year + "))", null, score);
            }
            java.time.DayOfWeek weekday = java.time.DayOfWeek.of(weekdayIndex(low[index + 1]) + 1);
            java.time.LocalDate day = last ? today.with(java.time.temporal.TemporalAdjusters.previous(weekday))
                                           : today.with(java.time.temporal.TemporalAdjusters.next(weekday));
            return new DateSpec(dayExpr(day), null, score);
        }
        String other = "?@nother" + index;
        varClass.put(other, cls);
        String extra = last
            ? "(and (earlier %T Now) (not (exists (" + other + ") (and (instance " + other + " " + cls
              + ") (earlier %T " + other + ") (earlier " + other + " Now)))))"
            : "(and (earlier Now %T) (not (exists (" + other + ") (and (instance " + other + " " + cls
              + ") (earlier Now " + other + ") (earlier " + other + " %T)))))";
        return new DateSpec(cls, extra, score);
    }

    //=======================================
    /**
     * The class expressions for a date or time.
     *
     * @param begin where the span starts
     * @param until where it ends
     * @return the expressions; one with a '|' carries a wrapper after it (see DateSpec)
     */
    private List<String> dateExpr(int begin, int until) {
        List<String> out = new ArrayList<>();
        List<String> words = new ArrayList<>(java.util.Arrays.asList(low).subList(begin, until));
        words.removeIf(item -> item.equals(","));
        int count = words.size();
        if (count == 0) return out;
        // a time of day, optionally followed by "on DATE"
        int onPos = words.indexOf("on");
        List<String> timePart = onPos > 0 ? words.subList(0, onPos) : words;
        int[] hourMinute = timeOfDay(timePart);
        if (hourMinute == null && onPos < 0)                                // "3:50pm Tuesday": a time, then the day
            for (int pos = 1; pos < count && hourMinute == null; pos++) {
                int[] values = timeOfDay(words.subList(0, pos));
                List<String> dirs = values == null ? List.of() : dayOrWeekday(words.subList(pos, count));
                if (!dirs.isEmpty()) {
                    String hour = "(HourFn " + values[0] + " " + dirs.get(0) + ")";
                    out.add(values[1] < 0 ? hour : "(MinuteFn " + values[1] + " " + hour + ")");
                    return out;
                }
            }
        // "Saturday night", "Monday morning": a part of a day, which is a function of the day
        if (count == 2 && weekdayIndex(words.get(0)) >= 0 && PARTS_OF_DAY.containsKey(words.get(1))) {
            out.add(WEEKDAYS[weekdayIndex(words.get(0))] + "|(" + PARTS_OF_DAY.get(words.get(1)) + " %T)");
            return out;
        }
        if (hourMinute != null) {
            String dayCls = "Day";
            if (onPos > 0) {
                List<String> rest = dayOrWeekday(words.subList(onPos + 1, count));
                if (rest.isEmpty()) return out;
                dayCls = rest.get(0);
            } else if (timePart.size() != count) return out;
            String hour = "(HourFn " + hourMinute[0] + " " + dayCls + ")";
            out.add(hourMinute[1] < 0 ? hour : "(MinuteFn " + hourMinute[1] + " " + hour + ")");
            return out;
        }
        if (count == 1 && words.get(0).matches("\\d{3,4}")) { out.add("(YearFn " + words.get(0) + ")"); return out; }
        if (count == 1 && monthIndex(words.get(0)) >= 0) { out.add(MONTHS[monthIndex(words.get(0))]); return out; }
        if (count == 2 && monthIndex(words.get(0)) >= 0 && words.get(1).matches("\\d{3,4}")) {
            out.add("(MonthFn " + MONTHS[monthIndex(words.get(0))] + " (YearFn " + words.get(1) + "))");
            return out;
        }
        out.addAll(dayOrWeekday(words));
        return out;
    }

    //=======================================
    /**
     * Read a day: "November 25 2024", "25 November 2024" and "2024-11-25" give a DayFn term;
     * "Monday" gives Monday.
     *
     * @param words the words, in lower case
     * @return the class expressions (empty if the words are not a day)
     */
    private static List<String> dayOrWeekday(List<String> words) {
        List<String> out = new ArrayList<>();
        int count = words.size();
        if (count == 1 && weekdayIndex(words.get(0)) >= 0) out.add(WEEKDAYS[weekdayIndex(words.get(0))]);
        else if (count == 1 && words.get(0).matches("\\d{4}-\\d{1,2}-\\d{1,2}")) {
            String[] fields = words.get(0).split("-");
            int mid = Integer.parseInt(fields[1]);
            if (mid >= 1 && mid <= 12)
                out.add("(DayFn " + Integer.parseInt(fields[2]) + " (MonthFn " + MONTHS[mid - 1] + " (YearFn " + fields[0] + ")))");
        } else if (count == 3) {
            String day = null, year = words.get(2);
            int mid = -1;
            if (monthIndex(words.get(0)) >= 0 && words.get(1).matches("\\d{1,2}(st|nd|rd|th)?")) { mid = monthIndex(words.get(0)); day = words.get(1); }
            else if (monthIndex(words.get(1)) >= 0 && words.get(0).matches("\\d{1,2}(st|nd|rd|th)?")) { mid = monthIndex(words.get(1)); day = words.get(0); }
            if (mid >= 0 && year.matches("\\d{3,4}"))
                out.add("(DayFn " + day.replaceAll("\\D", "") + " (MonthFn " + MONTHS[mid] + " (YearFn " + year + ")))");
        }
        return out;
    }

    //=======================================
    /**
     * Read a time of day: "3:30 pm", "3 pm", "15:30", "noon", "midnight".
     *
     * @param words the words, in lower case
     * @return {hour from 0 to 23, minute or -1}, or null if the words are not a time
     */
    private static int[] timeOfDay(List<String> words) {
        if (words.size() == 1 && words.get(0).equals("noon")) return new int[]{12, -1};
        if (words.size() == 1 && words.get(0).equals("midnight")) return new int[]{0, -1};
        if (words.isEmpty() || words.size() > 2) return null;
        java.util.regex.Matcher match = Pattern.compile("(\\d{1,2})(?::(\\d{2}))?(am|pm|a\\.m|p\\.m)?").matcher(words.get(0));
        if (!match.matches()) return null;
        if (match.group(3) != null && words.size() == 2) return null;           // "3:50pm Tuesday": the time is one word
        String suffix = match.group(3) != null ? match.group(3) : words.size() == 2 ? words.get(1).replace(".", "") : null;
        if (suffix != null) suffix = suffix.replace(".", "");
        if (words.size() == 2 && !"am".equals(suffix) && !"pm".equals(suffix)) return null;
        if (match.group(2) == null && suffix == null) return null;          // a bare number is not a time
        int hash = Integer.parseInt(match.group(1));
        int min = match.group(2) != null ? Integer.parseInt(match.group(2)) : -1;
        if ("pm".equals(suffix) && hash < 12) hash += 12;
        if ("am".equals(suffix) && hash == 12) hash = 0;
        if (hash > 23 || min > 59) return null;
        return new int[]{hash, min};
    }

    //=======================================
    /**
     * Wrap a clause's atomic formula in its noun phrases' quantifiers (see the next method).
     *
     * @param refs the referents
     * @param atom the formula
     * @param negated whether the clause is negated
     * @return the box
     */
    private static Box quantify(List<Ref> refs, Cond atom, boolean negated) {
        return quantify(refs, List.of(atom), negated);
    }

    //=======================================
    /**
     * Wrap a clause's conditions in its noun phrases' quantifiers. Presupposed referents go
     * outermost; the others take scope in the order of the words, so "every man owns a car" is
     * every(man, a(car, owns)). Under the clause's negation, every, no and a few keep wide
     * scope and the indefinites go inside the negation: "every man doesn't own a car" is
     * every(man, not(a(car, owns))).
     *
     * @param refs the referents
     * @param body the conditions
     * @param negated whether the clause is negated
     * @return the box
     */
    private static Box quantify(List<Ref> refs, List<Cond> body, boolean negated) {
        List<Ref> outside = new ArrayList<>(), scoped = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Ref ref : refs) if (seen.add(ref.var)) (ref.presupposed() ? outside : scoped).add(ref);
        scoped.sort(Comparator.comparingInt(Ref::pos));
        Box inner;
        if (!negated) {
            inner = scope(scoped, body);
        } else {
            List<Ref> quantifiers = new ArrayList<>(), indefinites = new ArrayList<>();
            for (Ref ref : scoped) (ref.quant == Quant.EXISTS ? indefinites : quantifiers).add(ref);
            inner = scope(quantifiers, List.of(new Not(new Box(indefinites, body))));
        }
        List<Ref> top = new ArrayList<>(outside);
        top.addAll(inner.refs);
        return new Box(top, inner.conds);
    }

    //=======================================
    /**
     * Nest conditions under quantifiers, the first referent outermost: an existential
     * referent joins the box; every gives an implication; no gives a negation; a few gives a
     * collection.
     *
     * @param refs the referents, in scope order
     * @param body the conditions
     * @return the box
     */
    private static Box scope(List<Ref> refs, List<Cond> body) {
        if (refs.isEmpty()) return new Box(List.of(), body);
        Ref ref = refs.get(0);
        Box in = scope(refs.subList(1, refs.size()), body);
        List<Ref> withR = new ArrayList<>();
        withR.add(ref);
        withR.addAll(in.refs);
        return switch (ref.quant) {
            case EVERY -> new Box(List.of(), List.of(new Imp(new Box(List.of(ref), List.of()), in)));
            case NO -> new Box(List.of(), List.of(new Not(new Box(withR, in.conds))));
            case FEW -> new Box(List.of(), List.of(new Few(ref, in)));
            default -> new Box(withR, in.conds);
        };
    }

    //=======================================
    /**
     * Read predicates with a fixed shape: "X is equidistant from A and B" gives
     * (distance X A (MeasureFn ?N1 ?U)) (distance X B (MeasureFn ?N2 ?U)) (equal ?N1 ?N2);
     * "X is ADJ at the wheel": X drives, and has the attribute: (instance ?DR Driving)
     * (agent ?DR X) (attribute X Asleep). Side effect: adds the readings to out.
     *
     * @param index where the subject starts
     * @param point where the subject ends
     * @param other where the predicate starts
     * @param end where the clause ends
     * @param negated whether the clause is negated
     * @param tense the tense of the form of "be"
     * @param out where the readings are put
     */
    private void specialPredicate(int index, int point, int other, int end, boolean negated, int tense, List<CSem> out) {
        if (low[other].equals("equidistant") && other + 3 < end && low[other + 1].equals("from")) {
            for (int begin = other + 3; begin < end - 1; begin++) {
                if (!low[begin].equals("and")) continue;
                for (Term thing : top(readTerm(index, point, 0), 2))
                    for (Term first : top(readTerm(other + 2, begin, 0), 2))
                        for (Term second : top(readTerm(begin + 1, end, 0), 2)) {
                            List<Ref> refs = new ArrayList<>(thing.refs);
                            refs.addAll(first.refs);
                            refs.addAll(second.refs);
                            String firstNum = "?@nq1x" + other, secondNum = "?@nq2x" + other, unitVar = "?@nqux" + other;
                            varClass.put(firstNum, "=N1"); varClass.put(secondNum, "=N2"); varClass.put(unitVar, "=U");
                            for (String value : new String[]{firstNum, secondNum, unitVar}) refs.add(new Ref(value, null, Quant.EXISTS, false, 100000 + other, List.of()));
                            List<Cond> body = List.of(new Atom("(distance " + thing.kif + " " + first.kif + " (MeasureFn " + firstNum + " " + unitVar + "))"),
                                                      new Atom("(distance " + thing.kif + " " + second.kif + " (MeasureFn " + secondNum + " " + unitVar + "))"),
                                                      new Atom("(equal " + firstNum + " " + secondNum + ")"));
                            List<String> unknown = new ArrayList<>(thing.unknown);
                            unknown.addAll(first.unknown);
                            unknown.addAll(second.unknown);
                            out.add(new CSem(refs, body, negated, tense, null, false, thing.score + first.score + second.score + 3, unknown));
                        }
                break;
            }
        }
        if (end - other >= 4 && low[end - 3].equals("at") && low[end - 2].equals("the") && low[end - 1].equals("wheel")) {
            String attr = null;
            String adj = join(other, end - 3);
            for (Grammar.WnSense sense : grammar.wordNetSenses('a', adj))
                if (sense.mark() == '=' && tax.isInstance(sense.term(), "Attribute")) { attr = sense.term(); break; }
            if (attr == null)
                for (String sym : grammar.lookupTerm(adj)) if (!tax.isClass(sym) && tax.isInstance(sym, "Attribute")) { attr = sym; break; }
            if (attr == null) return;
            for (Term thing : top(readTerm(index, point, 0), 2)) {
                List<Ref> refs = new ArrayList<>(thing.refs);
                String driving = "?@ndr" + other;
                varClass.put(driving, "=DR");
                refs.add(new Ref(driving, "Driving", Quant.EXISTS, false, 100000 + other, List.of()));
                List<Cond> body = List.of(new Atom("(agent " + driving + " " + thing.kif + ")"), new Atom("(attribute " + thing.kif + " " + attr + ")"));
                out.add(new CSem(refs, body, negated, tense, null, false, thing.score + (end - other) + 2, thing.unknown));
            }
        }
    }

    //=======================================
    /**
     * The best few terms.
     *
     * @param terms the terms
     * @param count how many
     * @return the terms with the highest scores, best first
     */
    private static List<Term> top(List<Term> terms, int count) {
        List<Term> list = new ArrayList<>(terms);
        list.sort(Comparator.comparingDouble((Term term) -> -term.score));
        return list.size() > count ? list.subList(0, count) : list;
    }

    //=======================================
    /**
     * Read the copula "SUBJ is/are (not) ...": with adjectives ("X is red"), fixed shapes, or a
     * class noun as predicate:
     * <pre>
     *   every/all X are Y                -> (subclass X Y)
     *   no X is Y, every X is not Y      -> (disjoint X Y)
     *   some X is Y, a few X are Y, I am a man, my wheel is a wheel -> instance, under the subject's quantifier
     * </pre>
     * Side effect: adds the readings to out.
     *
     * @param index where the clause starts
     * @param end where it ends
     * @param out where the readings are put
     */
    private void copula(int index, int end, List<CSem> out) {
        for (int mark = index + 1; mark < end - 1 && mark < index + 8; mark++) {
            int[] be = beGroup(mark, end);                       // {tokens, tense}
            if (be == null) continue;
            int other = mark + be[0];
            if (other >= end) continue;
            boolean negated = low[other].equals("not");
            if (negated) other++;
            if (other >= end) continue;
            adjectivePredicate(index, mark, other, end, negated, be[1], out);
            specialPredicate(index, mark, other, end, negated, be[1], out);
            boolean article = low[other].equals("a") || low[other].equals("an");
            if (article) other++;
            if (other >= end) continue;
            if (!article && singulars(low[end - 1]).isEmpty()) continue;   // "is a mammal" / "are mammals", not "is mammal"
            double words = (other - mark) + 1;                       // the copula words, plus a small bonus
            for (Nominal pred : predicateNoun(other, end))
                for (Term subj : readTerm(index, mark, 0)) {
                    double score = words + subj.score + pred.score;
                    List<String> unknown = new ArrayList<>(subj.unknown);
                    if (pred.cls.startsWith("+")) unknown.add(pred.cls.substring(1));
                    String cls = pred.cls.replaceFirst("^\\+", "");
                    Ref only = subj.refs.size() == 1 ? subj.refs.get(0) : null;
                    if (only != null && subj.kif.equals(only.var) && pred.conds.isEmpty()
                            && (only.quant == Quant.EVERY || only.quant == Quant.NO)) {
                        boolean disjoint = negated || only.quant == Quant.NO;
                        if (negated && only.quant == Quant.NO) continue;
                        String rel = disjoint ? "disjoint" : "subclass";
                        out.add(new CSem(List.of(), List.of(new Atom("(" + rel + " " + only.cls + " " + cls + ")")),
                                         false, be[1], null, true, score + 1, unknown));
                        continue;
                    }
                    List<Cond> body = new ArrayList<>();
                    if (!pred.attributeNoun) body.add(new Atom("(instance " + subj.kif + " " + cls + ")"));
                    for (String cond : pred.conds) body.add(new Atom(cond.replace("%V", subj.kif)));
                    out.add(new CSem(subj.refs, body, negated, be[1], null, !possiblyPhysical(subj), score + 1, unknown));
                }
        }
    }

    //=======================================
    /**
     * Find a form of "be" at a position: is, am or are (present), was or were (past), will be
     * (future).
     *
     * @param mark the position
     * @param end where the clause ends
     * @return {number of words, tense}, or null if there is none
     */
    private int[] beGroup(int mark, int end) {
        if (BE_PRESENT.contains(low[mark])) return new int[]{1, PRESENT};
        if (BE_PAST.contains(low[mark])) return new int[]{1, PAST};
        if (low[mark].equals("will") && mark + 1 < end && low[mark + 1].equals("be")) return new int[]{2, FUTURE};
        return null;
    }

    //=======================================
    /**
     * Read "X is red" or "X was not tall": one to three adjectives after the copula, with no
     * article. Side effect: adds the readings to out.
     *
     * @param index where the subject starts
     * @param mark where the form of "be" is
     * @param other where the adjectives start
     * @param end where the clause ends
     * @param negated whether the clause is negated
     * @param tense the tense of the form of "be"
     * @param out where the readings are put
     */
    private void adjectivePredicate(int index, int mark, int other, int end, boolean negated, int tense, List<CSem> out) {
        if (end - other > 3) return;
        List<List<String[]>> choices = new ArrayList<>();          // per adjective: {cond, prior}
        for (int begin = other; begin < end; begin++) {
            List<String[]> senses = attributeSenses('a', low[begin], "attribute", "%V", "a" + begin);
            if (senses.isEmpty()) return;
            choices.add(senses);
        }
        // "walking" after a form of be is first a progressive verb, so an -ing
        // adjective that is also a verb form starts behind the event reading
        double participle = 0;
        for (int begin = other; begin < end; begin++) if (low[begin].endsWith("ing") && !verbLemmas(low[begin]).isEmpty()) participle -= 2;
        for (List<String[]> combo : product(choices))
            for (Term subj : readTerm(index, mark, 0)) {
                double score = (other - mark) + 1 + subj.score + participle;
                List<Cond> body = new ArrayList<>();
                for (String[] cols : combo) {
                    body.add(new Atom(cols[0].replace("%V", subj.kif)));
                    score += 1 + PRIOR_WEIGHT * Double.parseDouble(cols[1]);
                }
                out.add(new CSem(subj.refs, body, negated, tense, null, !possiblyPhysical(subj), score, subj.unknown));
            }
    }

    //=======================================
    /**
     * The attribute readings of an adjective ('a') or adverb ('r') from WordNet, best first, at
     * most three. A sense mapped to an attribute instance (Red) gives (rel target Red); one
     * mapped to a class of attributes gives (exists (?A) (and (instance ?A C) (rel target
     * ?A))); a complement mapping negates it. Senses mapped to anything other than an attribute
     * are not used.
     *
     * @param pos 'a' for an adjective, 'r' for an adverb
     * @param word the word
     * @param rel the relation: attribute, manner and so on
     * @param target the term the attribute is of
     * @param key distinguishes the variables made for this word
     * @return {condition, prior} for each reading
     */
    private List<String[]> attributeSenses(char pos, String word, String rel, String target, String key) {
        List<Grammar.WnSense> senses = new ArrayList<>(grammar.wordNetSenses(pos, word));
        senses.sort(Comparator.comparingDouble((Grammar.WnSense sense) -> -sense.prior()));
        List<String[]> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (pos == 'r')                     // slowly -> Slow: the attribute named after its adjective comes first
            for (String arg : adverbAttributes(word))
                if (seen.add(arg)) out.add(new String[]{"(" + rel + " " + target + " " + arg + ")", "1.0"});
        int count = 0;
        for (Grammar.WnSense wnSense : senses) {
            String text = wnSense.term();
            boolean instance = tax.isInstance(text, "Attribute") && !tax.isClass(text);
            boolean cls = !instance && tax.isClass(text) && tax.isSubclass(text, "Attribute");
            if (!instance && !cls) continue;
            String cond;
            if (instance && !seen.add(text)) continue;
            if (instance) cond = "(" + rel + " " + target + " " + text + ")";
            else {
                String arg = "?@na" + key + "x" + (count++);
                varClass.put(arg, "Attribute");
                cond = "(exists (" + arg + ") (and (instance " + arg + " " + text + ") (" + rel + " " + target + " " + arg + ")))";
            }
            out.add(new String[]{wnSense.complement() ? "(not " + cond + ")" : cond, String.valueOf(wnSense.prior())});
            if (out.size() == 3) break;
        }
        return out;
    }

    //=======================================
    /**
     * All the ways of choosing one item from each of several lists (the Cartesian product).
     *
     * @param choices the lists
     * @return the choices, each a list with one item from each list
     */
    private static <T> List<List<T>> product(List<List<T>> choices) {
        List<List<T>> out = new ArrayList<>();
        out.add(new ArrayList<>());
        for (List<T> options : choices) {
            List<List<T>> next = new ArrayList<>();
            for (List<T> partial : out)
                for (T option : options) {
                    List<T> list = new ArrayList<>(partial);
                    list.add(option);
                    next.add(list);
                }
            out = next;
        }
        return out;
    }

    //=======================================
    /**
     * Read a class noun as the predicate of the copula; an invented class is marked with a
     * leading '+'.
     *
     * @param other where the noun phrase starts
     * @param end where it ends
     * @return the readings
     */
    private List<Nominal> predicateNoun(int other, int end) {
        List<Nominal> out = new ArrayList<>();
        for (Nominal nominal : nounClasses(other, end))
            out.add(new Nominal(nominal.cls, KNOWN + 0.5 * (end - other) + nominal.score, nominal.conds, nominal.attributeNoun));
        if (out.isEmpty() && allowUnknownTerms && inventable(other, end)) {
            String cls = camel(other, end, true);
            if (!cls.isEmpty()) out.add(new Nominal("+" + cls, -2 - 0.75 * (end - other - 1), List.of()));
        }
        return out;
    }

    // ------------------------------------------------------------------ event clauses (WordNet verbs)

    //=======================================
    /**
     * Read SUBJ [doesn't] VERB [[RECIPIENT] OBJ] [PREP NP] [ADVERB], tried only for a verb
     * that no matching template has as one of its own words: a template is SUMO's own wording
     * for its relation, so "crater covers leech" stays (covers Crater Leech), while "John is
     * walking" (where a template only matches "is") can still be a walking event. The verb's
     * WordNet senses give SUMO terms: a kind of Process gives an event variable, so "a man
     * walks to a store quickly" gives (exists (?M ?S ?W) (and (instance ?M Man) (instance ?S
     * Store) (instance ?W Walking) (agent ?W ?M) (destination ?W ?S) (manner ?W Quick))), with
     * the subject's role (agent, experiencer or patient) and every other role scored by how
     * their fillers fit the role's domain; a relation gives (relation SUBJ OBJ). Verb senses
     * mapped to anything else are not used. Side effect: adds the readings to out.
     *
     * @param index where the clause starts
     * @param end where it ends
     * @param templateWords the positions of words that matching templates use
     * @param out where the readings are put
     */
    private void eventClause(int index, int end, java.util.BitSet templateWords, List<CSem> out) {
        if (!grammar.lookupTerm(join(index, end)).isEmpty()) return;   // "connective tissue" is a noun, not "connective" + verb
        for (int mark = index + 1; mark < end; mark++) {
            for (int[] grantor : verbGroups(mark, end)) {                    // {verb index, negated, tense}
                int value = grantor[0];
                boolean negated = grantor[1] == 1;
                if (value >= end || BE.contains(low[value]) || FUNCTION_WORDS.contains(low[value])) continue;
                if (templateWords.get(value)) continue;     // a template has this verb: "I want my car" is (wants ...)
                if (value == mark && !grammar.lookupTerm(join(value - 1, value + 1)).isEmpty()) continue;  // "relative angle": a noun
                List<Term> subjects = null;
                java.util.Set<String> seen = new HashSet<>();
                for (Object[] sense : verbSenses(value, end)) {           // {WnSense, verb end index, source}
                    Grammar.WnSense wnSense = (Grammar.WnSense) sense[0];
                    int vEnd = (Integer) sense[1];
                    String text = wnSense.term();
                    if (!seen.add(text + "@" + vEnd)) continue;
                    boolean process = tax.isSubclass(text, "Process") && tax.isClass(text);
                    if (subjects == null) subjects = readTerm(index, mark, 0);
                    if (subjects.isEmpty()) break;
                    String verbText = String.join(" ", java.util.Arrays.copyOfRange(toks, mark, vEnd + 1));
                    for (Term subj : subjects)
                        eventRest(index, end, mark, value, vEnd, negated, grantor[2], wnSense, process, subj,
                                  verbText + "\" (" + sense[2] + ")", out);
                }
            }
        }
    }

    //=======================================
    /**
     * The senses of a verb: its WordNet senses (processes and relations, at most four per base
     * form), and the processes whose ProcessTypes verb form starts with this verb ("gets on",
     * "plays baseball"), with the words that must follow it.
     *
     * @param value the verb's position
     * @param end where the clause ends
     * @return {sense, position of the verb's last word, where the sense came from} for each
     */
    private List<Object[]> verbSenses(int value, int end) {
        List<Object[]> out = new ArrayList<>();
        for (String lemma : verbLemmas(low[value])) {
            List<Grammar.WnSense> senses = new ArrayList<>(grammar.wordNetSenses('v', lemma));
            if (!senses.isEmpty())                          // a preferred process that WordNet does not list for the verb
                for (String sym : grammar.lookupTerm(lemma)) {
                    double priorValue = grammar.prior(lemma, sym);
                    if (priorValue <= 1 || !tax.isClass(sym) || !tax.isSubclass(sym, "Process")) continue;
                    boolean listed = false;
                    for (Grammar.WnSense wnSense : senses) listed |= wnSense.term().equals(sym);
                    if (!listed) senses.add(new Grammar.WnSense(sym, '=', priorValue));
                }
            senses.sort(Comparator.comparingDouble((Grammar.WnSense sense) -> -sense.prior()));
            int used = 0;
            for (Grammar.WnSense wnSense : senses) {
                if (wnSense.complement()) continue;
                String text = wnSense.term();
                boolean process = tax.isSubclass(text, "Process") && tax.isClass(text);
                boolean relation = Character.isLowerCase(text.charAt(0)) && tax.isInstance(text, "Relation")
                                   && !text.equals("instance") && !text.equals("equal");
                if (!process && !relation) continue;
                if (++used > 4) break;
                if (process && namedAfter(text, lemma) && wnSense.prior() < 0.9)
                    wnSense = new Grammar.WnSense(text, wnSense.mark(), 0.9, wnSense.frames());
                double preferred = grammar.prior(lemma, text);        // data/word-preferences.csv: "fix" -> Repairing
                if (preferred > wnSense.prior() && preferred > 1) wnSense = new Grammar.WnSense(text, wnSense.mark(), preferred, wnSense.frames());
                out.add(new Object[]{wnSense, value, "WordNet sense of \"" + lemma + "\""});
            }
        }
        if (processTypes != null) {
            Map<String, List<String[]>> idx = sheetVerbIndex();
            java.util.Set<String> forms = new java.util.LinkedHashSet<>(verbCandidates(low[value]));
            forms.add(low[value]);
            for (String lemma : forms)
                for (String[] pair : idx.getOrDefault(lemma, List.of())) {
                    String[] particles = pair[1].isEmpty() ? new String[0] : pair[1].split(" ");
                    int pos = value + 1;
                    boolean accepted = true;
                    for (String word : particles) { if (pos >= end || !low[pos].equals(word)) { accepted = false; break; } pos++; }
                    if (!accepted) continue;
                    double prior = 0.1;     // below a WordNet sense of the same verb, even one with mismatched frames
                    for (Grammar.WnSense wnSense : grammar.wordNetSenses('v', lemma))
                        if (wnSense.term().equals(pair[0])) prior = Math.max(prior, wnSense.prior());
                    if (namedAfter(pair[0], lemma)) prior = Math.max(prior, 0.9);   // "graduate" -> Graduation
                    out.add(new Object[]{new Grammar.WnSense(pair[0], '=', prior), pos - 1,
                                         "ProcessTypes verb form of " + pair[0]});
                }
        }
        return out;
    }

    //=======================================
    /**
     * Decide whether a process class is named after a verb ("kick" and Kicking, "graduate" and
     * Graduation, "rob" and Robbing). Such a class is the verb's own meaning, and is preferred
     * to a broader WordNet mapping.
     *
     * @param cls the class
     * @param lemma the verb's base form
     * @return true if it is
     */
    private static boolean namedAfter(String cls, String lemma) {
        if (lemma.length() < 3) return false;
        String stem = lemma.endsWith("e") ? lemma.substring(0, lemma.length() - 1) : lemma;
        String cond = cls.toLowerCase();
        return cond.startsWith(stem) && cond.length() <= stem.length() + 5
               && (cond.endsWith("ing") || cond.endsWith("ion") || cond.endsWith("ment") || cond.equals(lemma));
    }

    //=======================================
    /**
     * Index the ProcessTypes sheet's verb forms by the base form of their first word. "gets
     * on" with the preposition "on" in the same row indexes "get" with no particles, so "on the
     * boat" stays a phrase for the row's indirect object; "plays baseball" (helper "plays")
     * indexes "play" with "baseball". Side effect: the index is kept for later calls.
     *
     * @return {process, words that must follow} for each base form
     */
    private Map<String, List<String[]>> sheetVerbIndex() {
        if (sheetVerbs != null) return sheetVerbs;
        sheetVerbs = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (Map.Entry<String, List<ProcessTypes.Row>> entry : processTypes.all().entrySet()) {
            String proc = entry.getKey();
            if (!tax.isClass(proc) || !tax.isSubclass(proc, "Process")) continue;
            for (ProcessTypes.Row row : entry.getValue()) {
                List<String> words = new ArrayList<>(Tokenizer.tokenizeLower(row.verbForm()));
                List<String> helper = Tokenizer.tokenizeLower(row.helper());
                if (!helper.isEmpty() && (words.isEmpty() || !words.get(0).equals(helper.get(0)))) {
                    List<String> elems = new ArrayList<>(helper);
                    elems.addAll(words);
                    words = elems;
                }
                if (words.isEmpty() || words.get(0).equals("it") || words.size() > 4) continue;
                String first = words.get(0);
                List<String> particles = new ArrayList<>(words.subList(1, words.size()));
                for (String prep : new String[]{firstWord(row.indirect().prep()), firstWord(row.object().prep())})
                    if (!particles.isEmpty() && particles.get(particles.size() - 1).equals(prep))
                        particles.remove(particles.size() - 1);
                String lemma = null;
                for (String cond : verbCandidates(first)) if (!grammar.wordNetSenses('v', cond).isEmpty()) { lemma = cond; break; }
                if (lemma == null) lemma = first.endsWith("s") && first.length() > 3 ? first.substring(0, first.length() - 1) : first;
                String key = lemma + "|" + proc + "|" + String.join(" ", particles);
                if (seen.add(key))
                    sheetVerbs.computeIfAbsent(lemma, unused -> new ArrayList<>()).add(new String[]{proc, String.join(" ", particles)});
            }
        }
        return sheetVerbs;
    }

    //=======================================
    /**
     * The first word of a text.
     *
     * @param text the text
     * @return the word (the whole text if it has one word)
     */
    private static String firstWord(String text) {
        String term = text.trim().toLowerCase();
        int space = term.indexOf(' ');
        return space < 0 ? term : term.substring(0, space);
    }

    //=======================================
    /**
     * Find the verb groups starting at a position:
     * <pre>
     *   walks / walk                        present
     *   walked / went                       past
     *   will walk                           future
     *   doesn't / didn't / will not walk    negated
     *   is / was / will be walking          progressive
     *   is not / was not / will not be walking
     * </pre>
     *
     * @param mark the position
     * @param end where the clause ends
     * @return {position of the main verb, 1 if negated else 0, tense} for each
     */
    private List<int[]> verbGroups(int mark, int end) {
        List<int[]> out = new ArrayList<>();
        String word = low[mark];
        boolean next = mark + 1 < end;
        switch (word) {
            case "doesn't" -> { if (next) out.add(new int[]{mark + 1, 1, PRESENT}); return out; }
            case "didn't" -> { if (next) out.add(new int[]{mark + 1, 1, PAST}); return out; }
            case "will" -> {
                if (next && low[mark + 1].equals("not") && mark + 2 < end) out.add(new int[]{mark + 2, 1, FUTURE});
                else if (next && low[mark + 1].equals("be") && mark + 2 < end) {
                    boolean neg = low[mark + 2].equals("not");
                    int value = mark + 2 + (neg ? 1 : 0);
                    if (value < end && low[value].endsWith("ing")) out.add(new int[]{value, neg ? 1 : 0, FUTURE | PROGRESSIVE});
                } else if (next) out.add(new int[]{mark + 1, 0, FUTURE});
                return out;
            }
            default -> { }
        }
        if (BE_PRESENT.contains(word) || BE_PAST.contains(word)) {
            int tense = (BE_PAST.contains(word) ? PAST : PRESENT) | PROGRESSIVE;
            boolean neg = next && low[mark + 1].equals("not");
            int value = mark + 1 + (neg ? 1 : 0);
            if (value < end && low[value].endsWith("ing")) out.add(new int[]{value, neg ? 1 : 0, tense});
            return out;
        }
        if (word.endsWith("ing")) return out;                       // a participle alone is not a finite verb
        out.add(new int[]{mark, 0, isPastForm(word) ? PAST : PRESENT});
        return out;
    }

    //=======================================
    /**
     * Decide whether a word is a past-tense form: "walked", or an irregular form from WordNet's
     * exceptions ("went") that is not an -s or -ing form.
     *
     * @param word the word
     * @return true if it is
     */
    private boolean isPastForm(String word) {
        if (word.endsWith("ing") || (word.endsWith("s") && !word.endsWith("ss"))) return false;
        if (word.endsWith("ed")) return true;
        for (String base : grammar.exceptionBases('v', word)) if (!base.equals(word)) return true;
        return false;
    }

    /** Prepositions an event clause's trailing phrase may start with when a ProcessTypes sheet is used. */
    private static final Set<String> ALL_PREPOSITIONS = Set.of("to", "into", "onto", "on", "from", "off", "with", "in",
        "at", "through", "along", "across", "over", "via", "by", "for", "about", "against", "toward", "towards");

    //=======================================
    /**
     * Read the rest of an event clause after the verb: an object (or a recipient and an
     * object), a prepositional phrase, an adverb. With a ProcessTypes sheet, the case roles
     * come from the process's rows, and readings no row admits are rejected and logged. Side
     * effect: adds the readings to out, and notes the class of the event's variable.
     *
     * @param index where the clause starts
     * @param inner where it ends
     * @param mark where the verb group starts
     * @param value the main verb's position
     * @param vEnd the position of the verb's last word
     * @param negated whether the clause is negated
     * @param tense the verb group's tense
     * @param sense the verb's sense
     * @param process whether the sense is a process (else a relation)
     * @param subj the subject's term
     * @param verbDesc where the sense came from, for explanations
     * @param out where the readings are put
     */
    private void eventRest(int index, int inner, int mark, int value, int vEnd, boolean negated, int tense, Grammar.WnSense sense,
                           boolean process, Term subj, String verbDesc, List<CSem> out) {
        EventFrame frame = new EventFrame();
        frame.index = index; frame.inner = inner; frame.value = value; frame.negated = negated; frame.tense = tense;
        frame.sense = sense; frame.process = process; frame.verbDesc = verbDesc; frame.out = out;
        frame.text = sense.term();
        frame.subj = asInstance(subj);
        frame.expr = "?@ne" + value;
        varClass.put(frame.expr, toks[value]);
        frame.base = frame.subj.score + (vEnd - mark) + 1 - EVENT_PENALTY;   // the verb group's words; + the verb's prior
        frame.subjText = words(index, mark);

        // trailing adverb (optional)
        List<String[]> advs = new ArrayList<>();
        advs.add(null);
        if (process && inner - 1 > vEnd) {
            List<String[]> args = attributeSenses('r', low[inner - 1], "manner", frame.expr, "r" + (inner - 1));
            if (!args.isEmpty()) advs.addAll(args);
        }
        for (String[] adv : advs) {
            int cEnd = adv == null ? inner : inner - 1;
            double advScore = adv == null ? 0 : 1 + PRIOR_WEIGHT * Double.parseDouble(adv[1]);
            for (int other = vEnd + 1; other <= cEnd; other++) {                 // object = [vEnd+1, other)
                boolean hasObj = other > vEnd + 1;
                List<Object[]> objs = objectChoices(vEnd, other, process);
                if (objs == null || objs.isEmpty()) continue;
                List<Object[]> pps = phraseChoices(other, cEnd, process);
                if (pps.isEmpty()) continue;
                if (!process && (!hasObj || other != cEnd || adv != null)) continue;   // relation: SUBJ VERB OBJ only
                for (Object[] pair : objs)
                    for (Object[] pp : pps) addEventReadings(frame, adv, advScore, pair, pp);
            }
        }
    }

    /**
     * What eventRest knows of the clause it is reading: the span, the verb sense, the subject,
     * the event variable, the base score, and where to put the readings.
     */
    private static final class EventFrame {
        int index, inner, value, tense;
        boolean negated, process;
        Grammar.WnSense sense;
        String text, expr, subjText, verbDesc;
        Term subj;
        double base;
        List<CSem> out;
    }

    //=======================================
    /**
     * The ways of reading the words after the verb up to a position as its object: none, one
     * object, or a recipient and an object ("gave John a book").
     *
     * @param vEnd the position of the verb's last word
     * @param other where the object ends
     * @param process whether the verb is a process
     * @return {recipient, object, recipient's words, object's words} for each, or null if the
     *         words are a time or a prepositional phrase
     */
    private List<Object[]> objectChoices(int vEnd, int other, boolean process) {
        // a single object, or two ("gave John a book": recipient, then patient): {rec, obj, recText, objText}
        List<Object[]> objs = new ArrayList<>();
        if (other == vEnd + 1) { objs.add(new Object[]{null, null, null, null}); return objs; }
        if (other == vEnd + 2 && isRelativeDay(low[vEnd + 1])) return null;   // "walked yesterday": a time
        if (other == vEnd + 3 && isRelativeTime(vEnd + 1, other)) return null;     // "flew last June": a time
        if (ALL_PREPOSITIONS.contains(low[vEnd + 1])) return null;          // "eats on Thursday": no object
        for (Term object : readTerm(vEnd + 1, other, 0))
            if (!isRelationName(object)) objs.add(new Object[]{null, object, null, words(vEnd + 1, other)});
        if (process)
            for (int row = vEnd + 2; row < other; row++) {
                if (!fullNounPhraseStart(row)) continue;   // "bites [a small child]", not "[a small] [child]"
                for (Term rec : readTerm(vEnd + 1, row, 0))
                    for (Term object : readTerm(row, other, 0))
                        objs.add(new Object[]{rec, object, words(vEnd + 1, row), words(row, other)});
            }
        return objs;
    }

    //=======================================
    /**
     * The ways of reading the words after the object: nothing, a preposition and its noun
     * phrase, or (with a sheet) two such phrases ("through the field to the house").
     *
     * @param other where the phrases start
     * @param cEnd where they end
     * @param process whether the verb is a process
     * @return {preposition, term, words} or {preposition, term, words, preposition, term,
     *         words} for each, with null for nothing
     */
    private List<Object[]> phraseChoices(int other, int cEnd, boolean process) {
        // either nothing follows the object, or PREP NP does: {prep, Term, text}, or two phrases: {prep, Term, text, prep2, Term2, text2}
        List<Object[]> pps = new ArrayList<>();
        if (other == cEnd) { pps.add(null); return pps; }
        if (!process) return pps;
        String prep = low[other];
        int npStart = other + 1;
        if (prep.equals("out") && other + 1 < cEnd && low[other + 1].equals("of")) { prep = "out of"; npStart = other + 2; }
        boolean known = processTypes != null ? ALL_PREPOSITIONS.contains(prep) || prep.equals("out of")
                                             : PREPOSITION_ROLES.containsKey(prep);
        if (known && npStart < cEnd)
            for (Term np : readTerm(npStart, cEnd, 0))
                if (!isRelationName(np)) pps.add(new Object[]{prep, np, words(npStart, cEnd)});
        // a second phrase: "through the field to the house"
        if (known && processTypes != null)
            for (int row = npStart + 1; row < cEnd - 1; row++) {
                if (!ALL_PREPOSITIONS.contains(low[row])) continue;
                for (Term np1 : top(readTerm(npStart, row, 0), 2))
                    for (Term np2 : top(readTerm(row + 1, cEnd, 0), 2))
                        if (!isRelationName(np1) && !isRelationName(np2) && !isTime(np2) && !isTime(np1))
                            pps.add(new Object[]{prep, np1, words(npStart, row), low[row], np2, words(row + 1, cEnd)});
            }
        return pps;
    }

    //=======================================
    /**
     * Make the readings of one choice of object and phrases: a relation's atomic formula, or
     * an event with its case roles from the sheet or the default rules. Side effect: adds to
     * the frame's readings.
     *
     * @param frame the clause
     * @param adv the adverb's {condition, prior}, or null
     * @param advScore the adverb's score
     * @param pair the object choice (see objectChoices)
     * @param pp the phrase choice (see phraseChoices), or null
     */
    private void addEventReadings(EventFrame frame, String[] adv, double advScore, Object[] pair, Object[] pp) {
        Term rec = asInstance((Term) pair[0]), obj = asInstance((Term) pair[1]);
        if (!frame.process && rec != null) return;
        Term subj = frame.subj;
        List<Ref> refs = new ArrayList<>(subj.refs);
        if (rec != null) refs.addAll(rec.refs);
        if (obj != null) refs.addAll(obj.refs);
        Term np = pp == null ? null : asInstance((Term) pp[1]);
        String prep = pp == null ? null : (String) pp[0];
        if (np != null) refs.addAll(np.refs);
        Term np2 = pp != null && pp.length > 3 ? asInstance((Term) pp[4]) : null;
        String prep2 = np2 == null ? null : (String) pp[3];
        if (np2 != null) refs.addAll(np2.refs);
        long shape = rec != null ? DITRANSITIVE : obj != null ? TRANSITIVE : INTRANSITIVE;
        double score = frame.base + advScore + (obj != null ? obj.score : 0) + (np != null ? 1 + np.score : 0)
                       + (np2 != null ? 1 + np2.score : 0)
                       + (rec != null ? rec.score : 0) + PRIOR_WEIGHT * framePrior(frame.sense, shape);
        List<String> unknown = new ArrayList<>(subj.unknown);
        if (rec != null) unknown.addAll(rec.unknown);
        if (obj != null) unknown.addAll(obj.unknown);
        if (np != null) unknown.addAll(np.unknown);
        String text = frame.text, expr = frame.expr;
        if (!frame.process) {
            double fit = fit(text, 1, subj) + fit(text, 2, obj);
            Atom atom = new Atom("(" + text + " " + subj.kif + " " + obj.kif + ")");
            boolean physical = possiblyPhysical(subj) || possiblyPhysical(obj);
            frame.out.add(new CSem(refs, List.of(atom), frame.negated, frame.tense, null, !physical, score + fit, unknown));
            return;
        }
        refs.add(new Ref(expr, text, Quant.EXISTS, false, 100000 + frame.value, List.of()));
        String clauseText = words(frame.index, frame.inner);
        List<Assign> assigns = processTypes == null ? null
            : assignRoles(text, subj, rec, obj, prep, np, frame.subjText, (String) pair[2], (String) pair[3],
                          pp == null ? null : (String) pp[2], frame.verbDesc, clauseText, score);
        if (assigns == null) assigns = defaultAssigns(text, obj, rec, prep, np);     // no sheet, or no rows for this process: as before
        for (Assign first : assigns) {
            Assign assign = secondPhrase(first, expr, text, prep, np, prep2, np2);
            if (assign != null)
                frame.out.add(eventReading(assign, expr, text, subj, rec, obj, np, adv, refs, frame.negated, frame.tense, score, unknown));
        }
    }

    //=======================================
    /**
     * The case roles without a sheet: each subject role (agent, experiencer, patient) with the
     * object as patient, the recipient as destination, and the phrase placed by its
     * preposition.
     *
     * @param text the process class
     * @param obj the object, or null
     * @param rec the recipient, or null
     * @param prep the preposition, or null
     * @param np the phrase's term, or null
     * @return the assignments
     */
    private List<Assign> defaultAssigns(String text, Term obj, Term rec, String prep, Term np) {
        List<Assign> out = new ArrayList<>();
        for (String[] role : SUBJECT_ROLES) {
            if (obj != null && role[0].equals("patient")) continue;      // the object is the patient
            String npRole = np == null ? null : PREPOSITION_ROLES.getOrDefault(prep, generalRule(prep, np, text));
            if (np != null && npRole == null) continue;
            out.add(new Assign(role[0], obj != null ? "patient" : null, rec != null ? "destination" : null,
                               npRole, List.of(), Double.parseDouble(role[1])));
        }
        return out;
    }

    //=======================================
    /**
     * Make a participant in an event an instance: a bare noun read as its class ("eats eggs",
     * "with bacon": BirdEgg, Bacon) becomes some instance of it, (exists (?E) (and (instance
     * ?E BirdEgg) ...)).
     *
     * @param term the participant, or null
     * @return the term, or the same term if it is not a class
     */
    private Term asInstance(Term term) {
        if (term == null || term.constant == null || !term.kif.equals(term.constant) || !tax.isClass(term.constant)) return term;
        String var = "?@ni" + term.constant;
        varClass.put(var, term.constant);
        Ref ref = new Ref(var, term.constant, Quant.EXISTS, false, 50000 + Math.abs(term.constant.hashCode() % 10000), List.of());
        List<Ref> refs = new ArrayList<>(term.refs);
        refs.add(ref);
        return new Term(var, term.score, term.unknown, refs, null, term.constant);
    }

    //=======================================
    /**
     * Place a second prepositional phrase by the general rules, and settle "through": the path
     * of a motion that goes somewhere ("through the field to the house"), else where it happens
     * ("ran through the fields": located).
     *
     * @param assign the assignment of roles
     * @param expr the event's variable
     * @param proc the process class
     * @param prep the first preposition, or null
     * @param np the first phrase's term, or null
     * @param prep2 the second preposition, or null
     * @param np2 the second phrase's term, or null
     * @return the assignment, or null if the second phrase cannot be placed
     */
    private Assign secondPhrase(Assign assign, String expr, String proc, String prep, Term np, String prep2, Term np2) {
        String secondRole = null;
        if (np2 != null) {
            secondRole = generalRule(prep2, np2, proc);
            if (secondRole == null) return null;
        }
        String npRole = assign.npRole();
        boolean goes = "destination".equals(secondRole) || "origin".equals(secondRole);
        if ("through".equals(prep) && "path".equals(npRole) && !goes) npRole = "located";
        if (np2 == null && java.util.Objects.equals(npRole, assign.npRole())) return assign;
        List<String> conds = new ArrayList<>(assign.conds());
        if (np2 != null) conds.add(roleAtom(secondRole, expr, np2.kif));
        return new Assign(assign.subjRole(), assign.objRole(), assign.recRole(), npRole, conds, assign.bonus());
    }

    /**
     * Case roles for an event clause's fillers, from a ProcessTypes row or the default rules:
     * the roles of the subject, object, recipient and prepositional phrase, conditions the row
     * adds, and a score bonus.
     */
    private record Assign(String subjRole, String objRole, String recRole, String npRole, List<String> conds, double bonus) {}

    //=======================================
    /**
     * Make the clause reading of an event from its fillers and their roles.
     *
     * @param assign the assignment of roles
     * @param expr the event's variable
     * @param text the process class
     * @param subj the subject
     * @param rec the recipient, or null
     * @param obj the object, or null
     * @param np the phrase's term, or null
     * @param adv the adverb's {condition, prior}, or null
     * @param refs the referents
     * @param negated whether the clause is negated
     * @param tense the tense
     * @param score the score
     * @param unknown the new terms
     * @return the clause
     */
    private CSem eventReading(Assign assign, String expr, String text, Term subj, Term rec, Term obj, Term np, String[] adv,
                              List<Ref> refs, boolean negated, int tense, double score, List<String> unknown) {
        List<Cond> body = new ArrayList<>();
        double fit = assign.bonus;

        body.add(new Atom(roleAtom(assign.subjRole, expr, subj.kif)));
        fit += roleFit(assign.subjRole, text, subj);
        if (obj != null) { body.add(new Atom(roleAtom(assign.objRole, expr, obj.kif))); fit += roleFit(assign.objRole, text, obj); }
        if (rec != null) { body.add(new Atom(roleAtom(assign.recRole, expr, rec.kif))); fit += roleFit(assign.recRole, text, rec); }
        if (np != null) { body.add(new Atom(roleAtom(assign.npRole, expr, np.kif))); fit += roleFit(assign.npRole, text, np); }
        for (String cond : assign.conds) body.add(new Atom(cond));
        if (adv != null) body.add(new Atom(adv[0]));
        return new CSem(refs, body, negated, tense, expr, false, score + fit, unknown);
    }

    //=======================================
    /**
     * Write (role ?E X); "causes" is a relation between processes, so it is (causes X ?E).
     *
     * @param role the role
     * @param expr the event's variable
     * @param filler the filler
     * @return the atomic formula
     */
    private static String roleAtom(String role, String expr, String filler) {
        return role.equals("causes") ? "(causes " + filler + " " + expr + ")" : "(" + role + " " + expr + " " + filler + ")";
    }

    //=======================================
    /**
     * Match an event clause's fillers against the ProcessTypes rows of the process (or of its
     * nearest ancestor that has rows). Each row that admits the subject, object, recipient and
     * prepositional phrase gives one assignment of case roles. A phrase whose preposition the
     * row does not name is placed by the general preposition rules. If no row admits the
     * reading, it is rejected and the reasons are kept for {@link #rejections}. Side effect:
     * notes the processes accepted and rejected for the clause.
     *
     * @param proc the process class
     * @param subj the subject
     * @param rec the recipient, or null
     * @param obj the object, or null
     * @param prep the preposition, or null
     * @param np the phrase's term, or null
     * @param subjText the subject's words
     * @param recText the recipient's words, or null
     * @param objText the object's words, or null
     * @param npText the phrase's words, or null
     * @param verbDesc where the verb's sense came from
     * @param clauseText the clause's words
     * @param score the reading's score
     * @return the assignments (empty if no row fits), or null if the sheet has no rows for the
     *         process or any ancestor (no restriction)
     */
    private List<Assign> assignRoles(String proc, Term subj, Term rec, Term obj, String prep, Term np,
                                     String subjText, String recText, String objText, String npText,
                                     String verbDesc, String clauseText, double score) {
        String gov = processTypes.governing(proc, tax);
        if (gov == null) return null;
        if (np != null && isTime(np)) return List.of();   // "on Thursday" says when, which the date reader handles
        Participants parts = new Participants(proc, subj, rec, obj, prep, np, subjText, recText, objText, npText);
        List<Assign> accepted = new ArrayList<>();
        List<String> reasons = new ArrayList<>();
        for (ProcessTypes.Row row : processTypes.rowsOf(gov)) {
            List<String> why = new ArrayList<>();
            Assign assign = fitRow(row, parts, why);
            if (why.isEmpty()) accepted.add(assign);
            else reasons.add("line " + row.line() + " (" + rowSummary(row) + "): " + String.join("; ", why));
        }
        String key = clauseText + "|" + proc;
        if (!accepted.isEmpty()) acceptedProcesses.merge(key, score, Math::max);
        else noteRejection(key, proc, gov, verbDesc, clauseText, score, reasons);
        return accepted;
    }

    /**
     * The process and the words of a clause that a ProcessTypes row is checked against: the
     * subject, recipient, object and prepositional phrase, as terms and as text.
     */
    private record Participants(String proc, Term subj, Term rec, Term obj, String prep, Term np,
                                String subjText, String recText, String objText, String npText) {}

    //=======================================
    /**
     * Check a clause against one ProcessTypes row.
     *
     * @param row the row
     * @param parts the clause's fillers
     * @param why the reasons the row does not fit (side effect: added to)
     * @return the assignment of roles (meaningful only if no reason was added)
     */
    private Assign fitRow(ProcessTypes.Row row, Participants parts, List<String> why) {
        List<String> conds = new ArrayList<>();
        double[] bonus = {0};
        String proc = parts.proc();
        // subject
        ProcessTypes.Slot subjSlot = row.subject();
        String subjRole = subjSlot.role();
        if (subjSlot.cls().isEmpty()) why.add("the row has no subject");
        else check(parts.subj(), subjSlot, "subject", parts.subjText(), why, conds);
        if (subjRole.isEmpty()) subjRole = isA(parts.subj(), "AutonomousAgent") ? "agent" : "patient";
        String[] objRoles = objectRoles(row, parts, why, conds, bonus);
        String npRole = phraseRole(row, parts, why, conds, bonus);
        // a row's role the process cannot have (Buying is no Transfer, so no objectTransferred): its patient
        return new Assign(fitRole(subjRole, proc), fitRole(objRoles[0], proc), fitRole(objRoles[1], proc), fitRole(npRole, proc), conds, bonus[0]);
    }

    //=======================================
    /**
     * Check the object, or the recipient and object, against a row.
     *
     * @param row the row
     * @param parts the clause's fillers
     * @param why the reasons the row does not fit (side effect: added to)
     * @param conds conditions the row adds (side effect: added to)
     * @param bonus the score bonus (side effect: raised for each filler that fits)
     * @return {object's role, recipient's role}, null where there is none
     */
    private String[] objectRoles(ProcessTypes.Row row, Participants parts, List<String> why, List<String> conds, double[] bonus) {
        // {object role, recipient role}
        String objRole = null, recRole = null;
        ProcessTypes.Slot objSlot = row.object(), indSlot = row.indirect();
        Term obj = parts.obj(), rec = parts.rec();
        String objText = parts.objText(), recText = parts.recText();
        if (obj != null && rec == null) {
            if (objSlot.isEmpty()) why.add("the row takes no object, but \"" + objText + "\" is one");
            else if (!objSlot.prep().isEmpty()) why.add("its object is introduced by \"" + objSlot.prep() + "\", not direct");
            else if (check(obj, objSlot, "object", objText, why, conds)) { objRole = role(objSlot, "patient"); bonus[0] += 0.5; }
        } else if (obj != null) {                           // recipient + object
            String indPrep = firstWord(indSlot.prep());
            if (!indSlot.isEmpty() && (indPrep.equals("to") || indPrep.equals("for")) && !objSlot.isEmpty() && objSlot.prep().isEmpty()) {
                if (check(rec, indSlot, "recipient", recText, why, conds) & check(obj, objSlot, "object", objText, why, conds)) {
                    recRole = role(indSlot, "destination"); objRole = role(objSlot, "patient"); bonus[0] += 1;
                }
            } else if (!objSlot.isEmpty() && (objSlot.role().equals("destination") || objSlot.role().equals("serviceRecipient"))) {
                if (check(rec, objSlot, "recipient", recText, why, conds)) { recRole = objSlot.role(); objRole = "patient"; bonus[0] += 0.5; }
            } else if (objSlot.isEmpty()) why.add("the row takes no object, but \"" + recText + "\" and \"" + objText + "\" would be two");
            else why.add("the row names no recipient (no \"to\" or \"for\" phrase) for \"" + recText + "\"");
        }
        return new String[]{objRole, recRole};
    }

    //=======================================
    /**
     * Check the prepositional phrase against a row: the row's own phrase with that
     * preposition, or the general preposition rules.
     *
     * @param row the row
     * @param parts the clause's fillers
     * @param why the reasons the row does not fit (side effect: added to)
     * @param conds conditions the row adds (side effect: added to)
     * @param bonus the score bonus (side effect: raised if the row names the phrase)
     * @return the phrase's role, or null if there is no phrase or it cannot be placed
     */
    private String phraseRole(ProcessTypes.Row row, Participants parts, List<String> why, List<String> conds, double[] bonus) {
        Term np = parts.np();
        String prep = parts.prep(), npText = parts.npText(), proc = parts.proc();
        if (np == null) return null;
        if (isTime(np)) {
            why.add("\"" + prep + " " + npText + "\" is a time, which is when the process happens, not one of its case roles");
            return null;
        }
        ProcessTypes.Slot objSlot = row.object(), indSlot = row.indirect();
        ProcessTypes.Slot match = null;
        if (!indSlot.isEmpty() && firstWord(indSlot.prep()).equals(prep)) match = indSlot;
        else if (parts.obj() == null && !objSlot.isEmpty() && firstWord(objSlot.prep()).equals(prep)) match = objSlot;
        if (match != null) {
            if (!check(np, match, "\"" + prep + "\" phrase", npText, why, conds)) return null;
            bonus[0] += 0.5;
            return role(match, generalRuleOr(prep, np, proc, "patient"));
        }
        String npRole = generalRule(prep, np, proc);
        if (npRole == null)
            why.add("the row has no \"" + prep + "\" phrase, and no general preposition rule places \""
                    + prep + " " + npText + "\" in " + proc);
        return npRole;
    }

    //=======================================
    /**
     * Keep the explanation of a rejected process for a clause, for the likeliest reading of
     * its words only. Side effect: changes the pending rejections.
     *
     * @param key the clause and process
     * @param proc the process
     * @param gov the class whose rows were used
     * @param verbDesc where the verb's sense came from
     * @param clauseText the clause's words
     * @param score the reading's score
     * @param reasons why each row does not fit
     */
    private void noteRejection(String key, String proc, String gov, String verbDesc, String clauseText, double score, List<String> reasons) {
        Object[] prev = pendingRejections.get(key);
        if (prev != null && (Double) prev[0] >= score) return;   // explain the likeliest reading of the words only
        StringBuilder builder = new StringBuilder();
        builder.append("\"").append(clauseText).append("\": rejected ").append(proc).append(" for \"")
               .append(verbDesc).append(" -- ");
        if (!gov.equals(proc)) builder.append("using the rows of its superclass ").append(gov).append(" -- ");
        builder.append(reasons.size() == 1 ? "the only row does not fit: " : "no row of " + reasons.size() + " fits: ");
        builder.append(String.join(" | ", reasons.subList(0, Math.min(4, reasons.size()))));
        if (reasons.size() > 4) builder.append(" | and ").append(reasons.size() - 4).append(" more rows");
        pendingRejections.put(key, new Object[]{score, builder.toString()});
    }

    //=======================================
    /**
     * Replace a role the process cannot have (Buying is not a Transfer, so it has no
     * objectTransferred) by patient.
     *
     * @param role the role, or null
     * @param proc the process
     * @return the role to use
     */
    private String fitRole(String role, String proc) {
        if (role == null || role.equals("causes")) return role;
        String domain = tax.domain(role, 1);
        if (domain == null || !tax.isKnown(domain) || tax.isSubclass(proc, domain) || proc.equals(domain)) return role;
        return role.equals("agent") ? role : "patient";
    }

    //=======================================
    /**
     * A slot's role, or a fallback if the row names none.
     *
     * @param slot the slot
     * @param fallback the role to use otherwise
     * @return the role
     */
    private static String role(ProcessTypes.Slot slot, String fallback) { return slot.role().isEmpty() ? fallback : slot.role(); }

    //=======================================
    /**
     * Describe a ProcessTypes row briefly, for explanations.
     *
     * @param row the row
     * @return the description
     */
    private static String rowSummary(ProcessTypes.Row row) {
        return "subject " + row.subject() + (row.object().isEmpty() ? "" : ", object " + row.object())
               + (row.indirect().isEmpty() ? "" : ", " + row.indirect());
    }

    //=======================================
    /**
     * Decide whether a filler fits a slot's class, and add the slot's attribute as a
     * condition. A filler or class this grammar does not know cannot be checked and is let
     * through; a more general noun ("an animal" for a Human slot) is let through too, since it
     * may denote one.
     *
     * @param term the filler
     * @param slot the slot
     * @param position what the filler is ("subject", "object" ...), for explanations
     * @param text the filler's words
     * @param why the reasons it does not fit (side effect: added to)
     * @param conds the conditions (side effect: added to)
     * @return true if it fits
     */
    private boolean check(Term term, ProcessTypes.Slot slot, String position, String text, List<String> why, List<String> conds) {
        String cls = slot.cls();
        if (!cls.isEmpty() && (tax.isKnown(cls) || cls.equals("Entity"))) {
            String what = null;
            if (term.constant != null && tax.isKnown(term.constant)) {
                if (!(tax.isInstance(term.constant, cls) || (tax.isClass(term.constant) && tax.isSubclass(term.constant, cls))))
                    what = term.constant;
            } else if (term.varClass != null && tax.isKnown(term.varClass)) {
                if (!tax.isSubclass(term.varClass, cls) && !tax.isSubclass(cls, term.varClass)) what = "a " + term.varClass;
            } else if (term.classUnder != null && tax.isKnown(term.classUnder)) {
                what = "a class";
            }
            if (what != null) {
                why.add("the " + position + " \"" + text + "\" is " + what.replaceFirst("^a ([AEIOU])", "an $1")
                        + ", not " + article(cls) + " " + cls);
                return false;
            }
        }
        if (!slot.attr().isEmpty()) conds.add("(attribute " + term.kif + " " + slot.attr() + ")");
        if (untypedName(term) && !cls.isEmpty() && !cls.equals("Entity"))      // "Smith approves": Smith is a Human
            conds.add("(instance " + term.kif + " " + cls + ")");
        return true;
    }

    //=======================================
    /**
     * The indefinite article for a class name.
     *
     * @param cls the class name
     * @return "an" before a vowel, else "a"
     */
    private static String article(String cls) { return "AEIOU".indexOf(cls.charAt(0)) >= 0 ? "an" : "a"; }

    //=======================================
    /**
     * Decide whether a filler is known not to fit an argument of a relation. A noun read as a
     * thing with an attribute ("the bill": an Object with the attribute LegislativeBill) is
     * classed only as an Object, which fits nearly anything; the attribute says what it is, so
     * it counts as a misfit wherever the relation asks for something narrower.
     *
     * @param rel the relation
     * @param count the argument's position
     * @param term the filler
     * @return true if it does not fit
     */
    private boolean misfit(String rel, int count, Term term) {
        int flags = fit(rel, count, term);
        if (flags < 0) return true;
        if (flags > 0 || term == null) return false;
        for (Ref ref : term.refs)
            if (ref.var.equals(term.kif) && "Object".equals(ref.cls) && tax.domain(rel, count) != null
                    && !tax.domain(rel, count).equals("Object") && !tax.isSubclass("Object", tax.domain(rel, count)))
                for (String cond : ref.conds) if (cond.startsWith("(attribute ")) return true;
        return false;
    }

    //=======================================
    /**
     * Decide whether a filler is a named individual whose type the name did not reveal
     * ("Kyiv", "Smith").
     *
     * @param term the filler
     * @return true if it is
     */
    private static boolean untypedName(Term term) {
        for (Ref ref : term.refs) if (ref.var.equals(term.kif) && ref.cls == null) return true;
        return false;
    }

    //=======================================
    /**
     * Decide whether a filler is a time (a day, a month, a year ...).
     *
     * @param term the filler
     * @return true if it is
     */
    private boolean isTime(Term term) {
        if (term.constant != null && tax.isKnown(term.constant))
            return tax.isInstance(term.constant, "TimePosition")
                   || (tax.isClass(term.constant) && tax.isSubclass(term.constant, "TimePosition"));
        return term.varClass != null && tax.isKnown(term.varClass) && tax.isSubclass(term.varClass, "TimePosition");
    }

    //=======================================
    /**
     * Decide whether a filler is an attribute ("caution"), not a thing.
     *
     * @param term the filler
     * @return true if it is
     */
    private boolean isAttributeFiller(Term term) {
        if (term.constant != null && tax.isKnown(term.constant)) return !tax.isClass(term.constant) && tax.isInstance(term.constant, "Attribute");
        return term.varClass != null && tax.isKnown(term.varClass) && tax.isSubclass(term.varClass, "Attribute");
    }

    //=======================================
    /**
     * Decide whether a filler is the name of a relation ("located", "part"). A relation is
     * not something an event happens to, at or with, so it cannot fill a case role: "John fly
     * to located at ?WHERE" has no reading with (destination ?F located).
     *
     * @param term the filler
     * @return true if it is
     */
    private boolean isRelationName(Term term) {
        return term != null && term.constant != null && term.kif.equals(term.constant) && tax.isKnown(term.constant)
               && Character.isLowerCase(term.constant.charAt(0)) && tax.isInstance(term.constant, "Relation");
    }

    //=======================================
    /**
     * Decide whether a filler is known to be an instance of a class.
     *
     * @param term the filler
     * @param cls the class
     * @return true if it is
     */
    private boolean isA(Term term, String cls) {
        if (term.constant != null && tax.isKnown(term.constant)) return tax.isInstance(term.constant, cls);
        if (term.varClass != null && tax.isKnown(term.varClass)) return tax.isSubclass(term.varClass, cls);
        return false;
    }

    //=======================================
    /**
     * The general preposition rules' role for a phrase, or a fallback.
     *
     * @param prep the preposition
     * @param np the phrase's term
     * @param proc the process class
     * @param fallback the role if no rule applies
     * @return the role
     */
    private String generalRuleOr(String prep, Term np, String proc, String fallback) {
        String rel = generalRule(prep, np, proc);
        return rel == null ? fallback : rel;
    }

    //=======================================
    /**
     * The general preposition rules (PrepositionRules.csv), for a phrase whose preposition the
     * process's rows do not name.
     *
     * @param prep the preposition
     * @param np the phrase's term
     * @param proc the process class
     * @return the role, or null if no rule applies
     */
    private String generalRule(String prep, Term np, String proc) {
        if (prep == null) return null;
        boolean agent = isA(np, "AutonomousAgent");
        boolean motion = tax.isSubclass(proc, "Motion");
        boolean exchange = tax.isSubclass(proc, "ChangeOfPossession") || tax.isSubclass(proc, "Transfer")
                           || tax.isSubclass(proc, "Communication");
        return switch (prep) {
            case "with" -> agent ? (tax.isSubclass(proc, "IntentionalProcess") || motion ? "agent" : null)   // "came with their girlfriends"
                         : isAttributeFiller(np) ? "manner" : "instrument";            // "with caution": a manner
            case "in", "at" -> "eventLocated";
            case "on" -> motion ? "destination" : "eventLocated";
            case "to" -> motion || exchange ? "destination" : null;
            case "toward", "towards" -> "destination";                    // "looking towards the beach"
            case "into", "onto" -> motion ? "destination" : null;
            case "from", "off", "out of" -> motion || exchange ? "origin" : null;
            case "through", "along", "across", "over", "via" -> motion ? "path" : null;
            case "by" -> agent ? "agent" : isA(np, "TransportationDevice") ? "instrument" : null;
            case "for" -> !agent ? null : tax.isSubclass(proc, "ServiceProcess") ? "serviceRecipient" : "benefits";
            case "about" -> tax.isSubclass(proc, "Communication") || tax.isSubclass(proc, "PsychologicalProcess") ? "refers" : null;
            case "against" -> tax.isSubclass(proc, "Contest") ? "contestParticipant" : null;
            default -> null;
        };
    }

    //=======================================
    /**
     * The original words of a span, joined with spaces.
     *
     * @param begin where the span starts
     * @param until where it ends
     * @return the words
     */
    private String words(int begin, int until) { return String.join(" ", java.util.Arrays.copyOfRange(toks, begin, until)); }

    //=======================================
    /**
     * Decide whether a noun phrase can start at a position as the second of two objects: a
     * determiner, possessive, quantifier, pronoun, number or capitalized name, not a bare
     * common noun.
     *
     * @param row the position
     * @return true if it can
     */
    private boolean fullNounPhraseStart(int row) {
        String word = low[row];
        return DETERMINERS.contains(word) || POSSESSIVE.containsKey(word) || DEICTIC.containsKey(word)
               || NUMBER.matcher(word).matches() || Character.isUpperCase(toks[row].charAt(0)) || toks[row].startsWith("?");
    }

    //=======================================
    /**
     * Make a set of WordNet verb frame numbers (bit n is frame n).
     *
     * @param numbers the frame numbers
     * @return the set, as bits
     */
    private static long frames(int... numbers) { long bits = 0; for (int frame : numbers) bits |= 1L << frame; return bits; }
    /** "Something/Somebody ----s", "... ----s PP", "... ----s to somebody", "... ----s on something". */
    private static final long INTRANSITIVE = frames(1, 2, 3, 4, 6, 7, 12, 13, 22, 23, 27);
    /** "Somebody ----s something/somebody", with or without a PP. */
    private static final long TRANSITIVE = frames(8, 9, 10, 11, 15, 16, 17, 18, 19, 20, 21, 31);
    /** "Somebody ----s somebody something". */
    private static final long DITRANSITIVE = frames(14);

    //=======================================
    /**
     * The prior of a verb sense for a clause shape: unchanged if WordNet lists a frame of that
     * shape for the sense (or no frames at all), else a tenth.
     *
     * @param wnSense the sense
     * @param shape the frames of the shape (intransitive, transitive, ditransitive)
     * @return the prior
     */
    private static double framePrior(Grammar.WnSense wnSense, long shape) {
        // an exact (=) mapping names the verb's own process; a subsuming (+) one only a broader class
        double value = wnSense.mark() == '=' ? wnSense.prior() * 1.25 : wnSense.prior();
        if (wnSense.frames() == 0 || (wnSense.frames() & shape) != 0) return value;
        return value / 3;            // WordNet lists no frame of this shape for the sense: less likely, not ruled out
    }

    //=======================================
    /**
     * The type fit of a case role: the filler's fit as argument 2. The event's class as
     * argument 1 only counts against the reading if it does not fit, so an event clause gains
     * no more per argument than a template does.
     *
     * @param role the role
     * @param process the process class
     * @param filler the filler
     * @return the fit
     */
    private double roleFit(String role, String process, Term filler) {
        return Math.min(0, tax.fit(role, 1, null, process, null)) + fit(role, 2, filler);
    }

    //=======================================
    /**
     * The type fit of a filler as an argument of a relation (see {@link Taxonomy#fit}).
     *
     * @param rel the relation
     * @param count the argument's position
     * @param term the filler, or null
     * @return the fit (0 for no filler)
     */
    private int fit(String rel, int count, Term term) {
        return term == null ? 0 : tax.fit(rel, count, term.constant, term.varClass, term.classUnder);
    }

    //=======================================
    /**
     * The base forms of a verb form that WordNet has verb senses for: "walks", "walked" and
     * "walking" give walk; "went" gives go.
     *
     * @param word the verb form
     * @return the base forms
     */
    private List<String> verbLemmas(String word) {
        List<String> out = new ArrayList<>();
        for (String cond : verbCandidates(word)) if (!grammar.wordNetSenses('v', cond).isEmpty()) out.add(cond);
        return out;
    }

    //=======================================
    /**
     * The possible base forms of a verb form, by WordNet's exceptions and regular inflection,
     * not checked against WordNet's verbs.
     *
     * @param word the verb form
     * @return the candidates
     */
    private java.util.Set<String> verbCandidates(String word) {
        java.util.LinkedHashSet<String> cands = new java.util.LinkedHashSet<>();
        cands.add(word);
        cands.addAll(grammar.exceptionBases('v', word));
        int count = word.length();
        if (word.endsWith("ies") && count > 4) cands.add(word.substring(0, count - 3) + "y");
        if (word.endsWith("es") && count > 3) cands.add(word.substring(0, count - 2));
        if (word.endsWith("s") && count > 2) cands.add(word.substring(0, count - 1));
        if (word.endsWith("ied") && count > 4) cands.add(word.substring(0, count - 3) + "y");
        if (word.endsWith("ed") && count > 3) {
            String stem = word.substring(0, count - 2);
            cands.add(stem);
            cands.add(stem + "e");
            if (stem.length() > 2 && stem.charAt(stem.length() - 1) == stem.charAt(stem.length() - 2))
                cands.add(stem.substring(0, stem.length() - 1));
        }
        if (word.endsWith("ing") && count > 4) {
            String stem = word.substring(0, count - 3);
            cands.add(stem);
            cands.add(stem + "e");
            if (stem.length() > 2 && stem.charAt(stem.length() - 1) == stem.charAt(stem.length() - 2))
                cands.add(stem.substring(0, stem.length() - 1));
        }
        return cands;
    }

    //=======================================
    /**
     * Join two boxes: their referents and their conditions.
     *
     * @param box the first
     * @param other the second
     * @return the joined box (a new one)
     */
    private static Box merge(Box box, Box other) {
        List<Ref> refs = new ArrayList<>(box.refs);
        refs.addAll(other.refs);
        List<Cond> conds = new ArrayList<>(box.conds);
        conds.addAll(other.conds);
        return new Box(refs, conds);
    }

    //=======================================
    /**
     * Keep the best readings: sort by score and keep at most BEAM. Side effect: sorts the
     * list.
     *
     * @param in the readings
     * @return the best ones
     */
    private static List<Sem> beam(List<Sem> in) {
        in.sort(Comparator.comparingDouble((Sem sem) -> -sem.score));
        return in.size() > BEAM ? new ArrayList<>(in.subList(0, BEAM)) : in;
    }

    // ------------------------------------------------------------------ template paths

    //=======================================
    /**
     * Read a span as one path through the template graph.
     *
     * @param from where the span starts
     * @param to where it ends
     * @param depth how deeply function terms are nested here
     * @param functionsOnly true when reading an argument (only function templates, and only
     *        positive ones); false for a clause (only relations, of either polarity)
     * @return the readings
     */
    private List<Reading> templateSpan(int from, int to, int depth, boolean functionsOnly) {
        return memoized("T" + from + ":" + to + ":" + depth + ":" + functionsOnly, () -> {
            List<Reading> out = new ArrayList<>();
            walk(grammar.root, from, to, depth, functionsOnly, new HashMap<>(), 0, new ArrayList<>(), 0,
                 new java.util.BitSet(), out);
            return out;
        });
    }

    //=======================================
    /**
     * Follow the template graph from a state over the words from a position: a template word
     * must match the next words, an argument slot takes the readings of a span as a term.
     * Side effect: adds the complete paths to out.
     *
     * @param state the graph state
     * @param pos the next word's position
     * @param end where the span ends
     * @param depth how deeply function terms are nested
     * @param functionsOnly whether only function templates are read
     * @param args the terms of the arguments so far (side effect: changed while walking, and
     *        restored)
     * @param score the score so far
     * @param unknown the new terms so far
     * @param tense the tense found so far
     * @param words the positions of the template's own words so far
     * @param out where the readings are put
     */
    private void walk(Grammar.State state, int pos, int end, int depth, boolean functionsOnly,
                      Map<Integer, Term> args, double score, List<String> unknown, int tense,
                      java.util.BitSet words, List<Reading> out) {
        if (functionsOnly ? !state.reachesFunction : !state.reachesRelation) return;
        if (pos == end && (tense & PENDING_ING) == 0)
            accept(state, depth, functionsOnly, args, score, unknown, tense, words, out);
        for (Map.Entry<String, Grammar.State> entry : state.edges.entrySet()) {
            String label = entry.getKey();
            Grammar.State next = entry.getValue();
            if (!Grammar.isArgLabel(label)) {
                if (pos < end)
                    for (WordMatch wordMatch : wordMatches(label, pos, end, tense)) {
                        words.set(pos, pos + wordMatch.tokens);
                        walk(next, pos + wordMatch.tokens, end, depth, functionsOnly, args, score + wordMatch.score, unknown, wordMatch.tense,
                             words, out);
                        words.clear(pos, pos + wordMatch.tokens);
                    }
                continue;
            }
            Template.Element slot = Template.Element.fromLabel(label);
            if (slot.isList()) {
                walkList(next, pos, end, depth, functionsOnly, args, slot.arg, 0, slot.delim, score, unknown, tense,
                         words, out);
                continue;
            }
            for (int offset = pos + 1; offset <= end; offset++) {
                if (!canFollow(next, offset, end)) continue;
                final int start = offset;
                for (Term term : slotTerms(slot, pos, offset, depth))
                    withArg(args, slot.arg, term, unknown,
                            () -> walk(next, start, end, depth, functionsOnly, args, score + term.score, unknown, tense,
                                       words, out));
            }
        }
    }

    /**
     * A way a template word can match the words at a position: how many words it takes, its
     * score, and the resulting tense.
     */
    private record WordMatch(int tokens, double score, int tense) {}

    //=======================================
    /**
     * Match a template word, which is written in the present tense, against tensed words:
     * <pre>
     *   "is"       is/am/are; was/were (past); will be (future)
     *   "doesn't"  doesn't; didn't (past); will not (future); is not / was not / will not be
     *              and a V-ing to come (negated progressive)
     *   a verb     owns/own; owned, went (past); will own (future); is/was/will be owning (progressive)
     * </pre>
     * The tense found must agree with any found earlier in the same template.
     *
     * @param label the template word
     * @param pos the position of the next word
     * @param end where the span ends
     * @param tense the tense found so far
     * @return the matches: how many words each takes, and the tense
     */
    private List<WordMatch> wordMatches(String label, int pos, int end, int tense) {
        List<WordMatch> out = new ArrayList<>(2);
        boolean pending = (tense & PENDING_ING) != 0;
        String tok = low[pos];
        double value = wordMatch(label, tok);
        if (value > 0 && !pending) out.add(new WordMatch(1, value, tense));
        boolean be = BE_PRESENT.contains(label);
        if (be) {
            if (pending) return out;
            if (BE_PAST.contains(tok)) addMatch(out, 1, tense, PAST);
            if (tok.equals("will") && at(pos + 1, end, "be")) addMatch(out, 2, tense, FUTURE);
            return out;
        }
        if (label.equals("doesn't")) {
            if (pending) return out;
            if (tok.equals("didn't")) addMatch(out, 1, tense, PAST);
            if (tok.equals("will") && at(pos + 1, end, "not")) addMatch(out, 2, tense, FUTURE);
            if (BE_PRESENT.contains(tok) && at(pos + 1, end, "not"))
                addMatch(out, 2, tense, PRESENT | PROGRESSIVE | PENDING_ING);
            if (BE_PAST.contains(tok) && at(pos + 1, end, "not"))
                addMatch(out, 2, tense, PAST | PROGRESSIVE | PENDING_ING);
            if (tok.equals("will") && at(pos + 1, end, "be") && at(pos + 2, end, "not"))
                addMatch(out, 3, tense, FUTURE | PROGRESSIVE | PENDING_ING);
            return out;
        }
        Set<String> lemmas = labelLemmas(label);
        if (lemmas.isEmpty()) return out;
        if (pending) {
            if (isIng(tok, lemmas)) out.add(new WordMatch(1, 1, tense & ~PENDING_ING));
            return out;
        }
        if (isPastForm(tok) && !lemmas.contains(tok) && sharesLemma(tok, lemmas)) addMatch(out, 1, tense, PAST);
        if (tok.equals("will") && pos + 1 < end && lemmas.contains(low[pos + 1])) addMatch(out, 2, tense, FUTURE);
        if (pos + 1 < end && isIng(low[pos + 1], lemmas)) {
            if (BE_PRESENT.contains(tok)) addMatch(out, 2, tense, PRESENT | PROGRESSIVE);
            if (BE_PAST.contains(tok)) addMatch(out, 2, tense, PAST | PROGRESSIVE);
        }
        if (tok.equals("will") && at(pos + 1, end, "be") && pos + 2 < end && isIng(low[pos + 2], lemmas))
            addMatch(out, 3, tense, FUTURE | PROGRESSIVE);
        return out;
    }

    //=======================================
    /**
     * Decide whether a word is at a position.
     *
     * @param pos the position
     * @param end where the span ends
     * @param word the word
     * @return true if it is there
     */
    private boolean at(int pos, int end, String word) { return pos < end && low[pos].equals(word); }

    //=======================================
    /**
     * Add a match if its tense agrees with the tense found so far. Side effect: adds to out.
     *
     * @param out the matches
     * @param tokens how many words it takes
     * @param tense the tense found so far
     * @param found the match's tense
     */
    private static void addMatch(List<WordMatch> out, int tokens, int tense, int found) {
        int merged = mergeTense(tense, found);
        if (merged >= 0) out.add(new WordMatch(tokens, tokens, merged));
    }

    //=======================================
    /**
     * Combine tense codes.
     *
     * @param old the tense found so far
     * @param found the new tense
     * @return the combined code, or -1 if they name different times
     */
    static int mergeTense(int old, int found) {
        int oldTime = old & 3, foundTime = found & 3;
        if (oldTime != 0 && foundTime != 0 && oldTime != foundTime) return -1;
        return (oldTime != 0 ? oldTime : foundTime) | ((old | found) & PROGRESSIVE) | (found & PENDING_ING);
    }

    private final Map<String, Set<String>> labelLemmaCache = new HashMap<>();

    //=======================================
    /**
     * The base forms of a template word if it is a verb ("owns" gives own), from WordNet or,
     * without it, by removing -s. Side effect: remembered for later calls.
     *
     * @param label the template word
     * @return the base forms
     */
    private Set<String> labelLemmas(String label) {
        return labelLemmaCache.computeIfAbsent(label, line -> {
            Set<String> out = new java.util.LinkedHashSet<>(verbLemmas(line));
            if (out.isEmpty() && grammar.wordNetSize('v') == 0 && line.length() > 3 && line.endsWith("s") && !line.endsWith("ss"))
                out.add(line.endsWith("es") ? line.substring(0, line.length() - 2) : line.substring(0, line.length() - 1));
            return out;
        });
    }

    //=======================================
    /**
     * Decide whether a word is the -ing form of one of some verbs.
     *
     * @param word the word
     * @param lemmas the verbs' base forms
     * @return true if it is
     */
    private boolean isIng(String word, Set<String> lemmas) {
        return word.endsWith("ing") && sharesLemma(word, lemmas);
    }

    //=======================================
    /**
     * Decide whether a word is a form of one of some verbs.
     *
     * @param word the word
     * @param lemmas the verbs' base forms
     * @return true if it is
     */
    private boolean sharesLemma(String word, Set<String> lemmas) {
        for (String candidate : verbCandidates(word)) if (lemmas.contains(candidate)) return true;
        return false;
    }

    //=======================================
    /**
     * Run a step with an argument bound to a term, then undo the binding. Side effect: args
     * and unknown are changed while the step runs.
     *
     * @param args the arguments
     * @param count the argument's position
     * @param term the term
     * @param unknown the new terms (the term's new terms are added while the step runs)
     * @param body the step
     */
    private static void withArg(Map<Integer, Term> args, int count, Term term, List<String> unknown, Runnable body) {
        args.put(count, term);
        int mark = unknown.size();
        unknown.addAll(term.unknown);
        body.run();
        while (unknown.size() > mark) unknown.remove(unknown.size() - 1);
        args.remove(count);
    }

    //=======================================
    /**
     * The readings of a span for an argument slot, honoring a suffix such as "%1s" or
     * "%2(s)".
     *
     * @param slot the slot
     * @param pos where the span starts
     * @param offset where it ends
     * @param depth how deeply function terms are nested
     * @return the readings
     */
    private List<Term> slotTerms(Template.Element slot, int pos, int offset, int depth) {
        if (slot.suffix.isEmpty()) return readTerm(pos, offset, depth);
        List<Term> out = new ArrayList<>();
        if (slot.optionalSuffix) out.addAll(readTerm(pos, offset, depth));
        String last = low[offset - 1];
        if (last.length() > slot.suffix.length() && last.endsWith(slot.suffix))
            out.addAll(readTermStripped(pos, offset, last.substring(0, last.length() - slot.suffix.length())));
        return out;
    }

    //=======================================
    /**
     * Read a list slot: two or more terms separated by the delimiter. With "," or "and" as
     * delimiter, either may separate any two items ("A, B and C"). Side effect: adds the
     * complete paths to out.
     *
     * @param next the state after the slot
     * @param pos the next word's position
     * @param end where the span ends
     * @param depth how deeply function terms are nested
     * @param functionsOnly whether only function templates are read
     * @param args the terms of the arguments so far
     * @param from the argument position of the first list item
     * @param count how many items there are so far
     * @param delim the delimiter
     * @param score the score so far
     * @param unknown the new terms so far
     * @param tense the tense found so far
     * @param words the positions of the template's own words so far
     * @param out where the readings are put
     */
    private void walkList(Grammar.State next, int pos, int end, int depth, boolean functionsOnly,
                          Map<Integer, Term> args, int from, int count, String delim,
                          double score, List<String> unknown, int tense, java.util.BitSet words,
                          List<Reading> out) {
        boolean commaOrAnd = delim.equals(",") || delim.equals("and");
        for (int offset = pos + 1; offset <= end; offset++) {
            boolean canEnd = count >= 1 && canFollow(next, offset, end);
            boolean canGoOn = offset < end - 1 && (low[offset].equals(delim) || (commaOrAnd && (low[offset].equals(",") || low[offset].equals("and"))));
            if (!canEnd && !canGoOn) continue;
            for (Term term : readTerm(pos, offset, depth)) {
                final int start = offset;
                withArg(args, from + count, term, unknown, () -> {
                    if (canEnd) walk(next, start, end, depth, functionsOnly, args, score + term.score, unknown, tense, words, out);
                    if (canGoOn) walkList(next, start + 1, end, depth, functionsOnly, args, from, count + 1, delim,
                                          score + term.score + 0.5, unknown, tense, words, out);
                });
            }
        }
    }

    //=======================================
    /**
     * Make the readings of a complete path: each relation the state accepts, with its
     * arguments fitted to their slots and scored by how they fit the relation's domains. Side
     * effect: adds to out.
     *
     * @param state the final graph state
     * @param depth how deeply function terms are nested
     * @param functionsOnly whether only function templates are read
     * @param args the terms of the arguments
     * @param score the score so far
     * @param unknown the new terms
     * @param tense the tense found
     * @param words the positions of the template's own words
     * @param out where the readings are put
     */
    private void accept(Grammar.State state, int depth, boolean functionsOnly,
                        Map<Integer, Term> args, double score, List<String> unknown, int tense,
                        java.util.BitSet words, List<Reading> out) {
        for (Grammar.Accept accepting : state.accepts) {
            if (accepting.isFunction() != functionsOnly) continue;
            if (functionsOnly && accepting.negated) continue;
            double value = score;
            boolean allFit = true;
            for (Map.Entry<Integer, Term> entry : args.entrySet()) {
                Term term = entry.getValue();
                int flags = tax.fit(accepting.relation, entry.getKey(), term.constant, term.varClass, term.classUnder);
                value += flags;
                if (flags < 1) allFit = false;
            }
            if (accepting.wordless && !allFit) continue;      // "%1 %2(s)" needs well-typed arguments
            value += nameBonus(accepting);
            out.add(new Reading(accepting, new HashMap<>(args), value, new ArrayList<>(unknown), tense, (java.util.BitSet) words.clone()));
        }
    }

    private final Map<String, Double> nameBonusCache = new HashMap<>();
    private static final Pattern LINKED = Pattern.compile("&%([A-Za-z0-9-]+)");

    //=======================================
    /**
     * Choose between relations that share one English template (part, temporalPart and
     * graphPart all print "%1 is %n a part of %2"): prefer the one whose name is the template's
     * linked word ("&%part" gives part), or the linked words run together ("&%proper &%part"
     * gives properPart).
     *
     * @param accept the relation and its template
     * @return the bonus
     */
    private double nameBonus(Grammar.Accept accept) {
        return nameBonusCache.computeIfAbsent(accept.relation + "\t" + accept.template, key -> {
            Matcher match = LINKED.matcher(accept.template);
            StringBuilder all = new StringBuilder();
            String rel = accept.relation.toLowerCase();
            while (match.find()) {
                String word = match.group(1).toLowerCase().replace("-", "");
                if (word.equals(rel)) return 0.25;
                all.append(word);
            }
            return all.toString().equals(rel) ? 0.25 : 0.0;
        });
    }

    //=======================================
    /**
     * Score a word against a template word: 1 for an exact match; 0.9 for agreement variants,
     * so that "I want" matches a template printed as "wants" and "I am" matches "is".
     *
     * @param label the template word
     * @param tok the word
     * @return the score, or 0 if they do not match
     */
    static double wordMatch(String label, String tok) {
        if (label.equals(tok)) return 1;
        switch (label) {
            case "is": return tok.equals("am") || tok.equals("are") ? 0.9 : 0;
            case "was": return tok.equals("were") ? 0.9 : 0;
            case "has": return tok.equals("have") ? 0.9 : 0;
            case "does": return tok.equals("do") ? 0.9 : 0;
            case "a": return tok.equals("an") ? 0.9 : 0;
            case "an": return tok.equals("a") ? 0.9 : 0;
            default:
        }
        if (label.length() > 3) {
            if (label.endsWith("es") && tok.equals(label.substring(0, label.length() - 2))) return 0.9;
            if (label.endsWith("s") && tok.equals(label.substring(0, label.length() - 1))) return 0.9;
        }
        return 0;
    }

    //=======================================
    /**
     * Decide whether a path could continue from a state at a position (to prune the search).
     *
     * @param state the state
     * @param pos the position
     * @param end where the span ends
     * @return true if it could
     */
    private boolean canFollow(Grammar.State state, int pos, int end) {
        if (pos == end) return state.isAccepting() || state.hasArgEdge();
        if (state.hasArgEdge()) return true;
        for (String label : state.edges.keySet())
            if (wordMatch(label, low[pos]) > 0 || !wordMatches(label, pos, end, 0).isEmpty()) return true;
        return false;
    }

    // ------------------------------------------------------------------ noun phrases

    //=======================================
    /**
     * All the readings of a span as one argument: a quantified pronoun ("everyone"), a word
     * for the speaker or the place, a person's name, a proper name, a number or variable, a
     * known phrase, a noun phrase, a bare plural, a function term, or (allowed) a new symbol.
     *
     * @param index where the span starts
     * @param pos where it ends
     * @param depth how deeply function terms are nested
     * @return the readings
     */
    private List<Term> readTerm(int index, int pos, int depth) {
        return memoized("A" + index + ":" + pos + ":" + depth, () -> {
            List<Term> out = new ArrayList<>();
            int len = pos - index;
            String first = low[index];
            Term pronoun = quantifiedPronoun(index, pos);
            if (pronoun != null) { out.add(pronoun); return out; }
            if (len == 1 && DEICTIC.containsKey(first)) {
                Ref ref = deictic(first);
                out.add(new Term(ref.var, KNOWN + 0.5, List.of(), List.of(ref), null, ref.cls));
            }
            firstNameTerm(index, pos, out);
            // a proper name that SUMO and WordNet don't know: "Narendra Modi", "Roaring Creek"
            namedEntity(index, pos, out);
            // number or variable
            if (len == 1 && NUMBER.matcher(toks[index]).matches())
                out.add(number(toks[index]));
            if (len == 1 && toks[index].startsWith("?") && toks[index].length() > 1)
                out.add(new Term(toks[index].toUpperCase(), 2, List.of(), List.of(), null, null));
            // the whole span is a known phrase: a constant
            String wholeKey = join(index, pos);
            List<String> whole = grammar.lookupTerm(wholeKey);
            for (String sym : whole)
                out.add(new Term(sym, KNOWN + 0.5 * len + PRIOR_WEIGHT * grammar.prior(wholeKey, sym),
                                 List.of(), List.of(), sym, null));
            // determiner or possessive + noun
            if (len >= 2 && whole.isEmpty() && (DETERMINERS.contains(first) || POSSESSIVE.containsKey(first)))
                nounPhrase(index, pos, out);
            if (whole.isEmpty() && !DETERMINERS.contains(first) && !POSSESSIVE.containsKey(first)
                    && !singulars(low[pos - 1]).isEmpty())
                barePlural(index, pos, out);
            if (depth < maxFunctionDepth) functionTerms(index, pos, depth, out);
            // invented constant for a bare unknown phrase
            if (out.isEmpty() && allowUnknownTerms && inventable(index, pos)) {
                String sym = camel(index, pos);
                if (!sym.isEmpty())
                    out.add(new Term(sym, -2 - 0.75 * (len - 1), List.of(sym), List.of(), sym, null));
            }
            return out;
        });
    }

    //=======================================
    /**
     * Read "everyone", "someone", "nobody", "no one" or "everything": a quantified person or
     * thing. Side effect: notes the class of its variable.
     *
     * @param index where the span starts
     * @param pos where it ends
     * @return the term, or null if the span is not one of these
     */
    private Term quantifiedPronoun(int index, int pos) {
        // "everyone", "someone", "nobody", "no one", "everything": a quantified person or thing
        int len = pos - index;
        String phrase = len == 1 ? low[index] : len == 2 ? low[index] + " " + low[index + 1] : null;
        if (phrase == null || !QUANTIFIED_PRONOUNS.containsKey(phrase)) return null;
        String[] parts = QUANTIFIED_PRONOUNS.get(phrase);
        String var = "?@n" + index + "x" + pos;
        varClass.put(var, "=" + parts[2]);
        Ref ref = new Ref(var, parts[1], Quant.valueOf(parts[0]), false, index, List.of());
        return new Term(var, KNOWN + 1, List.of(), List.of(ref), null, parts[1]);
    }

    //=======================================
    /**
     * Read a person's name: a capitalized first name, and up to two capitalized words after
     * it. In chat mode it is a constant; otherwise a variable with (names "John" ?JOHN). Side
     * effect: adds to out.
     *
     * @param index where the span starts
     * @param pos where it ends
     * @param out the readings
     */
    private void firstNameTerm(int index, int pos, List<Term> out) {
        // a person's name: a capitalized first name, and any capitalized words after it
        if (!Character.isUpperCase(toks[index].charAt(0)) || grammar.firstName(low[index]) == null) return;
        int len = pos - index;
        boolean allCaps = true;
        for (int mark = index; mark < pos; mark++) allCaps &= Character.isUpperCase(toks[mark].charAt(0)) && Character.isLetter(toks[mark].charAt(0));
        if (!allCaps || len > 3) return;
        String name = String.join(" ", java.util.Arrays.copyOfRange(toks, index, pos));
        if (namedIndividuals) {      // chat: one constant per name across statements
            Term term = individual(name, "Human", index, KNOWN + 0.5 * len + PRIOR_WEIGHT + 0.25);
            out.add(new Term(term.kif, term.score, List.of(), term.refs, null, "Human"));
            return;
        }
        String var = "?@nm" + name.replaceAll("[^A-Za-z0-9]", "");
        varClass.put(var, "=" + (len == 1 ? name.replaceAll("[^A-Za-z0-9]", "").toUpperCase()
                                          : NamedEntities.initials(name)));
        Ref ref = new Ref(var, "Human", Quant.DEF, false, index, List.of("(names \"" + name + "\" " + var + ")"));
        out.add(new Term(var, KNOWN + 0.5 * len + PRIOR_WEIGHT + 0.25, List.of(), List.of(ref), null, "Human"));
    }

    //=======================================
    /**
     * Read a bare plural: "cars" is an indefinite ?C with (instance ?C Automobile); an unknown
     * lower-case plural names a new class ("widgets" gives Widget). Side effect: adds to out.
     *
     * @param index where the span starts
     * @param pos where it ends
     * @param out the readings
     */
    private void barePlural(int index, int pos, List<Term> out) {
        // bare plural: "cars" -> an indefinite ?C, (instance ?C Automobile); an unknown
        // lower-case plural names a new class ("widgets" -> Widget), a capitalized one stays a name
        int len = pos - index;
        List<Nominal> classes = nounClasses(index, pos);
        List<String> unknown = List.of();
        double score = KNOWN + 0.5 * len - 0.25;
        if (classes.isEmpty() && allowUnknownTerms && inventable(index, pos)
                && Character.isLowerCase(toks[pos - 1].charAt(0))) {
            String cls = camel(index, pos, true);
            classes = List.of(new Nominal(cls, 0, List.of()));
            unknown = List.of(cls);
            score = -2 - 0.75 * (len - 1);
        }
        for (Nominal nominal : classes) {
            String var = "?@n" + index + "x" + pos;
            varClass.put(var, toks[pos - 1]);
            Ref ref = new Ref(var, nominal.cls, Quant.EXISTS, false, index, withVar(nominal.conds, var));
            out.add(new Term(var, score + nominal.score, unknown, List.of(ref), null, nominal.cls));
        }
    }

    //=======================================
    /**
     * Read a span as a nested function term ("the arcsine of 0.5"). Invented symbols inside
     * it cost extra, and the small fixed cost makes "X is not Y" prefer (not ...) over
     * (SenseInabilityFn Y). Side effect: adds to out.
     *
     * @param index where the span starts
     * @param pos where it ends
     * @param depth how deeply function terms are nested here
     * @param out the readings
     */
    private void functionTerms(int index, int pos, int depth, List<Term> out) {
        // nested function term; invented symbols inside it cost extra, and the
        // small fixed cost makes "X is not Y" prefer (not ...) over (SenseInabilityFn Y)
        for (Reading reading : templateSpan(index, pos, depth + 1, true)) {
            List<Ref> refs = new ArrayList<>();
            for (Term term : reading.args.values()) refs.addAll(term.refs);
            String fn = reading.accept.relation;               // typed by the function's range
            out.add(new Term(build(reading.accept, reading.args), reading.score - 0.5 - 2 * reading.unknown.size(),
                             reading.unknown, refs, null, tax.range(fn), tax.rangeSubclass(fn)));
        }
    }

    /** Clause boundaries: a capital after these may just start the clause. */
    private static final Set<String> CLAUSE_OPENERS = Set.of("if", "then", "and", "or", ",", ";", ":");

    //=======================================
    /**
     * Read a span as a proper name that SUMO and WordNet do not know (see NamedEntities). A
     * name with a kind ("Roaring Creek", "Lake Tahoe", "Acme Inc.") is a referent of that
     * class, named: (instance ?RC Creek) (names "Roaring Creek" ?RC). A person's full name is an
     * individual constant: (instance NarendraModi Human) (names "Narendra Modi"
     * NarendraModi). A single unknown capitalized word is a named individual of no stated
     * type, or more weakly a person. Side effect: adds to out.
     *
     * @param index where the span starts
     * @param pos where it ends
     * @param out the readings
     */
    private void namedEntity(int index, int pos, List<Term> out) {
        int len = pos - index;
        if (!nameSpan(index, pos)) return;
        String form = low[index];
        boolean firstName = grammar.firstName(form) != null;
        if (firstName && len == 1) return;                               // "John": the first-name rule
        double doubt = nameDoubt(index, pos, firstName);
        String firstBare = NamedEntities.bare(form), last = NamedEntities.bare(low[pos - 1]);
        boolean titled = len >= 2 && (NamedEntities.COURTESY_TITLES.contains(firstBare) || NamedEntities.OFFICE_TITLES.contains(firstBare));
        int startPos = titled ? index + 1 : index;
        if (titled && toks[startPos].equals(".")) startPos++;
        if (startPos >= pos) return;
        String name = words(startPos, pos).replaceAll("\\s+\\.", ".");
        // a name with a kind
        List<String[]> kinds = new ArrayList<>();            // {class, prior}
        if (len >= 2 && !titled) {
            if (NamedEntities.COMPANY_SUFFIXES.contains(last) && tax.isKnown("Corporation"))
                kinds.add(new String[]{"Corporation", "1"});
            else {
                kinds.addAll(kindsOf(low[pos - 1]));
                if (kinds.isEmpty() && NamedEntities.PLACE_PREFIXES.contains(firstBare)) kinds.addAll(kindsOf(firstBare));
            }
        }
        for (String[] kind : kinds) {
            String var = "?@ne" + index + "x" + pos;
            varClass.put(var, "=" + NamedEntities.initials(name));
            Ref ref = new Ref(var, kind[0], Quant.DEF, false, index, List.of("(names \"" + name + "\" " + var + ")"));
            out.add(new Term(var, KNOWN + 0.5 * len + 0.25 - doubt + PRIOR_WEIGHT * Double.parseDouble(kind[1]),
                             List.of(), List.of(ref), null, kind[0]));
        }
        if (!kinds.isEmpty() || (firstName && !titled)) return;        // "John Smith" is the first-name rule's
        // a person, or for one word an individual of unknown type
        boolean given = NamedEntities.EXTRA_GIVEN_NAMES.contains(form) || (titled && startPos < pos);
        int nameWords = pos - startPos;
        if (titled || nameWords >= 2) {
            if (nameWords > 4) return;
            out.add(person(name, index, KNOWN + 0.5 * len + (given ? 0.5 : 0.25) - doubt));
        } else {
            out.add(individual(name, null, index, KNOWN + 0.25 - doubt));     // typed, if at all, by the slot it fills
            if (given) out.add(person(name, index, KNOWN + 0.5 - doubt));
        }
    }

    //=======================================
    /**
     * Decide whether a span may be a proper name: capitalized words (and connectives such as
     * "of"), starting with no determiner or function word, and not a phrase SUMO or WordNet
     * has.
     *
     * @param index where the span starts
     * @param pos where it ends
     * @return true if it may
     */
    private boolean nameSpan(int index, int pos) {
        int len = pos - index;
        if (len > 6 || !NamedEntities.capitalized(toks[index]) || !NamedEntities.capitalized(toks[pos - 1])) return false;
        for (int mark = index; mark < pos; mark++)
            if (!NamedEntities.capitalized(toks[mark]) && !NamedEntities.CONNECTIVES.contains(low[mark])) return false;
        String form = low[index];
        if (DETERMINERS.contains(form) || POSSESSIVE.containsKey(form) || QUANTIFIERS.containsKey(form) || DEICTIC.containsKey(form)
                || FUNCTION_WORDS.contains(form) || BE.contains(form) || QUANTIFIED_PRONOUNS.containsKey(form)
                || (len >= 2 && QUANTIFIED_PRONOUNS.containsKey(form + " " + low[index + 1]))) return false;
        return grammar.lookupTerm(join(index, pos)).isEmpty();          // not if SUMO or WordNet has the whole name
    }

    //=======================================
    /**
     * How much to doubt that a span is a name: at the start of a clause a capital proves
     * nothing, so there some word must be unknown to the lexicon.
     *
     * @param index where the span starts
     * @param pos where it ends
     * @param firstName whether it starts with a known first name
     * @return the amount taken off the score (0 or 1.5)
     */
    private double nameDoubt(int index, int pos, boolean firstName) {
        // at the start of a clause a capital proves nothing: some word must be unknown to the lexicon
        boolean clauseStart = index == 0 || CLAUSE_OPENERS.contains(low[index - 1]);
        if (!clauseStart || firstName) return 0;
        for (int mark = index; mark < pos; mark++) if (!knownWord(mark)) return 0;
        return 1.5;                 // "Smith approves": a capital that may only start the sentence
    }

    //=======================================
    /**
     * Make a named person (see individual).
     *
     * @param name the name
     * @param pos where it was found
     * @param score the score
     * @return the term
     */
    private Term person(String name, int pos, double score) {
        return individual(name, "Human", pos, score);
    }

    //=======================================
    /**
     * Make a named individual: a constant, with (instance Sym cls) and (names "Name" Sym); with
     * no new symbols allowed, a variable instead.
     *
     * @param name the name
     * @param cls its class, or null
     * @param pos where it was found
     * @param score the score
     * @return the term
     */
    private Term individual(String name, String cls, int pos, double score) {
        String sym = name.replaceAll("[^A-Za-z0-9]", "");
        if (sym.isEmpty()) sym = "Name";
        if (!Character.isLetter(sym.charAt(0))) sym = "N" + sym;
        if (!allowUnknownTerms) {
            String var = "?@nm" + sym;
            varClass.put(var, "=" + (name.contains(" ") ? NamedEntities.initials(name) : sym.toUpperCase()));
            Ref ref = new Ref(var, cls == null ? "Entity" : cls, Quant.DEF, false, pos,
                            List.of("(names \"" + name + "\" " + var + ")"));
            return new Term(var, score, List.of(), List.of(ref), null, cls);
        }
        if (tax.isKnown(sym) && !(cls != null && tax.isInstance(sym, cls)))
            sym = sym + "1";                                          // don't capture a SUMO term of the same name
        Ref ref = new Ref(sym, cls, Quant.DEF, false, pos, List.of("(names \"" + name + "\" " + sym + ")"));
        return new Term(sym, score, List.of(sym), List.of(ref), null, cls);
    }

    //=======================================
    /**
     * The SUMO classes of physical things or agents that a common noun names, with their
     * priors ("creek" gives Creek).
     *
     * @param word the noun
     * @return {class, prior} for each
     */
    private List<String[]> kindsOf(String word) {
        List<String[]> out = new ArrayList<>();
        for (String sym : grammar.lookupTerm(word)) {
            if (!tax.isClass(sym)) continue;
            if (!(tax.isSubclass(sym, "Object") || tax.isSubclass(sym, "Agent") || tax.isSubclass(sym, "Region"))) continue;
            double prior = grammar.prior(word, sym);
            if (prior < 0.2) continue;
            out.add(new String[]{sym, Double.toString(prior)});
        }
        out.sort(Comparator.comparingDouble((String[] args) -> -Double.parseDouble(args[1])));
        return out.size() > 2 ? out.subList(0, 2) : out;
    }

    //=======================================
    /**
     * Decide whether the words of a span are all lower case.
     *
     * @param begin where the span starts
     * @param until where it ends
     * @return true if they are
     */
    private boolean lowerCase(int begin, int until) {
        for (int mark = begin; mark < until; mark++) if (!toks[mark].equals(low[mark])) return false;
        return true;
    }

    //=======================================
    /**
     * Decide whether the lexicon knows the word at a position as an ordinary word (any part
     * of speech).
     *
     * @param mark the position
     * @return true if it does
     */
    private boolean knownWord(int mark) {
        String word = low[mark];
        if (NamedEntities.CONNECTIVES.contains(word)) return true;
        if (!grammar.lookupTerm(word).isEmpty()) return true;
        for (char pos : new char[]{'a', 'r'}) if (!grammar.wordNetSenses(pos, word).isEmpty()) return true;
        for (String lemma : verbLemmas(word)) if (!grammar.wordNetSenses('v', lemma).isEmpty()) return true;
        return false;
    }

    //=======================================
    /**
     * Make a number term: an Integer, or a RealNumber if it has a decimal point.
     *
     * @param name the number as written
     * @return the term
     */
    private static Term number(String name) {
        return new Term(name, 2, List.of(), List.of(), null, name.contains(".") ? "RealNumber" : "Integer");
    }

    //=======================================
    /**
     * Read a known term or number whose last word had a suffix removed ("meters" becomes
     * "meter").
     *
     * @param index where the span starts
     * @param pos where it ends
     * @param lastStem the last word without its suffix
     * @return the readings
     */
    private List<Term> readTermStripped(int index, int pos, String lastStem) {
        List<Term> out = new ArrayList<>();
        if (pos - index == 1 && NUMBER.matcher(lastStem).matches()) out.add(number(lastStem));
        String phrase = (pos - index > 1 ? join(index, pos - 1) + " " : "") + lastStem;
        for (String sym : grammar.lookupTerm(phrase))
            out.add(new Term(sym, KNOWN + 0.5 * (pos - index) + PRIOR_WEIGHT * grammar.prior(phrase, sym),
                             List.of(), List.of(), sym, null));
        return out;
    }

    //=======================================
    /**
     * Decide whether a noun can name a kind of a symbol: a class in the taxonomy, or a
     * capitalized term not placed in it.
     *
     * @param sym the symbol
     * @return true if it can
     */
    private boolean nameable(String sym) {
        return tax.isClass(sym) || (!tax.isKnown(sym) && Character.isUpperCase(sym.charAt(0)));
    }

    //=======================================
    /**
     * Read a determiner or possessive and a noun: "a table", "some men", "every primate", "all
     * primates", "no car", "a few books", "the book", "my car". Side effect: adds to out.
     *
     * @param index where the span starts
     * @param pos where it ends
     * @param out the readings
     */
    private void nounPhrase(int index, int pos, List<Term> out) {
        String first = low[index];
        int noun = index + 1;
        Quant quant;
        boolean possessive = POSSESSIVE.containsKey(first);
        if (possessive || first.equals("the")) quant = Quant.DEF;
        else if (first.equals("a") && low[index + 1].equals("few")) { quant = Quant.FEW; noun = index + 2; }
        else quant = QUANTIFIERS.getOrDefault(first, Quant.EXISTS);
        if (noun >= pos) return;

        String var = "?@n" + index + "x" + pos;
        Ref owner = possessive ? deictic(POSSESSIVE.get(first)) : null;
        double known = KNOWN + 0.5 * (pos - index - 1);

        List<Nominal> classes = new ArrayList<>(nounClasses(noun, pos));
        if (possessive && pos - noun == 1 && RELATIONAL.containsKey(low[noun]))      // "her friend": a person, related
            classes = new ArrayList<>(List.of(new Nominal(RELATIONAL.get(low[noun])[0], 1, List.of())));
        String nounKey = join(noun, pos);
        if (!possessive && (quant == Quant.EXISTS || quant == Quant.SOME || quant == Quant.DEF))
            for (String sym : grammar.lookupTerm(nounKey))    // "the arcsine": a constant
                if (!nameable(sym) && !(lowerCase(noun, pos) && tax.isInstance(sym, "AutonomousAgent")))  // "the bill" is not Bill
                    out.add(new Term(sym, known - 0.5 + PRIOR_WEIGHT * grammar.prior(nounKey, sym),
                                     List.of(), List.of(), sym, null));
        List<String> unknown = List.of();
        if (classes.isEmpty() && allowUnknownTerms && inventable(noun, pos)
                && (out.isEmpty() || possessive)) {
            String cls = camel(noun, pos, true);
            if (cls.isEmpty()) return;
            classes.add(new Nominal(cls, 0, List.of()));
            unknown = List.of(cls);
            known = -2 - 0.75 * (pos - noun - 1);
        }
        for (Nominal nominal : classes) {
            List<String> conds = new ArrayList<>();
            String[] relational = possessive ? RELATIONAL.get(low[pos - 1]) : null;
            if (relational != null && !nominal.cls.equals(relational[0])) continue;
            if (relational != null) conds.add(relational[1].replace("%X", var).replace("%O", owner.var));
            else if (possessive) conds.add("(possesses " + owner.var + " " + var + ")");
            conds.addAll(withVar(nominal.conds, var));
            Ref ref = new Ref(var, nominal.cls, quant, first.equals("the"), index, conds);
            varClass.put(var, toks[pos - 1]);
            List<Ref> refs = possessive ? List.of(owner, ref) : List.of(ref);
            out.add(new Term(var, known + nominal.score + (possessive ? 0.5 : 0), unknown, refs, null, nominal.cls));
        }
    }

    //=======================================
    /**
     * The classes a noun phrase names, with any adjectives before the head noun: "red sports
     * cars" is the head "sports cars" (trying singular forms of the last word), or "red" and
     * the head "sports car". Each adjective must have an attribute sense in WordNet; each of
     * its (up to three) senses gives a reading. Scores carry the head's and the adjectives'
     * sense priors.
     *
     * @param index where the span starts
     * @param pos where it ends
     * @return the readings
     */
    private List<Nominal> nounClasses(int index, int pos) {
        return memoized("N" + index + ":" + pos, () -> {
            List<Nominal> out = new ArrayList<>();
            for (int mid = index; mid < pos && mid - index <= 3; mid++) {          // [i, m) adjectives, [m, k) head noun
                List<String[]> heads = headClasses(mid, pos);
                if (heads.isEmpty()) continue;
                List<List<String[]>> adjs = new ArrayList<>();
                boolean accepted = true;
                for (int begin = index; begin < mid && accepted; begin++) {
                    List<String[]> senses = attributeSenses('a', low[begin], "attribute", "%V", "a" + begin);
                    if (senses.isEmpty()) accepted = false; else adjs.add(senses);
                }
                if (!accepted) continue;
                for (String[] parts : heads)
                    for (List<String[]> combo : product(adjs)) {
                        double score = PRIOR_WEIGHT * Double.parseDouble(parts[1]);
                        List<String> conds = new ArrayList<>();
                        if (parts[2] != null) conds.add("(attribute %V " + parts[2] + ")");
                        for (String[] cols : combo) { conds.add(cols[0]); score += PRIOR_WEIGHT * Double.parseDouble(cols[1]); }
                        out.add(new Nominal(parts[0], score, conds, parts[2] != null));
                    }
            }
            return out;
        });
    }

    //=======================================
    /**
     * The classes of a head noun phrase, trying singular forms of its last word. A noun that
     * names an attribute in SUMO ("physicist" gives Physicist, an instance of Profession) gives
     * its holder's class (Human for a SocialRole such as a Position or Profession, else Object)
     * and the attribute.
     *
     * @param index where the span starts
     * @param pos where it ends
     * @return {class, prior, attribute or null} for each
     */
    private List<String[]> headClasses(int index, int pos) {
        List<String[]> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String head = pos - index > 1 ? join(index, pos - 1) + " " : "";
        List<String> forms = new ArrayList<>();
        forms.add(low[pos - 1]);
        forms.addAll(singulars(low[pos - 1]));
        for (String form : forms) {
            String key = head + form;
            for (String sym : grammar.lookupTerm(key)) {
                String prior = String.valueOf(grammar.prior(key, sym));
                if (nameable(sym) && seen.add(sym)) out.add(new String[]{sym, prior, null});
                else if (!tax.isClass(sym) && tax.isInstance(sym, "Attribute") && seen.add(sym))
                    out.add(new String[]{tax.isInstance(sym, "SocialRole") ? "Human" : "Object", prior, sym});
            }
        }
        return out;
    }

    //=======================================
    /**
     * Put a variable into conditions written with %V.
     *
     * @param conds the conditions
     * @param var the variable
     * @return the new conditions
     */
    private static List<String> withVar(List<String> conds, String var) {
        List<String> out = new ArrayList<>();
        for (String cond : conds) out.add(cond.replace("%V", var));
        return out;
    }

    private static final Map<String, String> IRREGULAR_PLURALS = Map.ofEntries(
        Map.entry("men", "man"), Map.entry("women", "woman"), Map.entry("people", "person"),
        Map.entry("children", "child"), Map.entry("mice", "mouse"), Map.entry("feet", "foot"),
        Map.entry("teeth", "tooth"), Map.entry("geese", "goose"), Map.entry("oxen", "ox"),
        Map.entry("data", "datum"), Map.entry("criteria", "criterion"), Map.entry("phenomena", "phenomenon"));

    //=======================================
    /**
     * The most likely singular of a word, for naming a new class ("boxes" gives "box",
     * "widgets" gives "widget").
     *
     * @param word the word
     * @return the singular
     */
    String singularGuess(String word) {
        String irr = IRREGULAR_PLURALS.get(word);
        if (irr != null) return irr;
        if (singulars(word).isEmpty()) return word;
        if (word.endsWith("ies") && word.length() > 4) return word.substring(0, word.length() - 3) + "y";
        if (word.matches(".*(ch|sh|x|z|ss)es")) return word.substring(0, word.length() - 2);
        return word.substring(0, word.length() - 1);
    }

    //=======================================
    /**
     * The possible singulars of an English plural ("primates" gives "primate").
     *
     * @param word the word
     * @return the singulars; empty if the word does not look plural
     */
    List<String> singulars(String word) {
        List<String> out = new ArrayList<>(grammar.exceptionBases('n', word));    // noun.exc: "men" -> man
        String irr = IRREGULAR_PLURALS.get(word);
        if (irr != null && !out.contains(irr)) out.add(irr);
        if (!out.isEmpty()) return out;
        if (word.length() < 3 || !word.endsWith("s") || word.endsWith("ss") || word.endsWith("us") || word.endsWith("is")) return out;
        if (word.endsWith("ies") && word.length() > 4) out.add(word.substring(0, word.length() - 3) + "y");
        if (word.endsWith("ves")) { out.add(word.substring(0, word.length() - 3) + "f"); out.add(word.substring(0, word.length() - 3) + "fe"); }
        if (word.endsWith("es")) out.add(word.substring(0, word.length() - 2));
        out.add(word.substring(0, word.length() - 1));
        return out;
    }

    //=======================================
    /**
     * Make the referent of a word for the speaker or the place: I, me, you, here, there.
     *
     * @param word the word, in lower case
     * @return the referent
     */
    private Ref deictic(String word) {
        String[] parts = DEICTIC.get(word);
        return new Ref("?@" + parts[0], parts[1], Quant.DEF, false, -1, List.of());
    }

    //=======================================
    /**
     * Decide whether the words of a span may name a new term. Only a proper noun may: every
     * word capitalized ("Roaring Creek", "XJ6"), none a function word. A common noun phrase is
     * never made into a term ("tool used" is not ToolUsed, "six legs" not SixLeg): a sentence
     * the grammar cannot read gets no reading instead, which the language model's
     * simplification can then rewrite. The first word of a sentence is capitalized anyway, so
     * there it counts only if the lexicon does not know it.
     *
     * @param index where the span starts
     * @param pos where it ends
     * @return true if they may
     */
    private boolean inventable(int index, int pos) {
        for (int mark = index; mark < pos; mark++) {
            if (FUNCTION_WORDS.contains(low[mark])) return false;
            char initial = toks[mark].charAt(0);
            if (!Character.isUpperCase(initial) && !Character.isDigit(initial)) return false;
            if (mark == 0 && Character.isUpperCase(initial) && knownWord(low[mark])) return false;
        }
        return true;
    }

    //=======================================
    /**
     * Decide whether the lexicon knows a word as an ordinary word (a SUMO term's phrase or a
     * WordNet sense).
     *
     * @param word the word
     * @return true if it does
     */
    private boolean knownWord(String word) {
        if (!grammar.lookupTerm(word).isEmpty()) return true;
        for (char pos : new char[]{'n', 'v', 'a', 'r'}) if (!grammar.wordNetSenses(pos, word).isEmpty()) return true;
        for (String singular : singulars(word)) if (!grammar.lookupTerm(singular).isEmpty()) return true;
        return !verbLemmas(word).isEmpty();
    }

    //=======================================
    /**
     * The lower-case words of a span, joined with spaces.
     *
     * @param index where the span starts
     * @param pos where it ends
     * @return the words
     */
    private String join(int index, int pos) { return String.join(" ", java.util.Arrays.copyOfRange(low, index, pos)); }

    // ------------------------------------------------------------------ output

    //=======================================
    /**
     * Write a relation's atomic formula from its arguments; a missing argument is ?ARGn.
     *
     * @param accept the relation
     * @param args the term of each argument position
     * @return the formula
     */
    private static String build(Grammar.Accept accept, Map<Integer, Term> args) {
        StringBuilder builder = new StringBuilder("(").append(accept.relation);
        int last = accept.arity;
        for (int count : args.keySet()) last = Math.max(last, count);
        for (int count = 1; count <= last; count++) {
            Term term = args.get(count);
            builder.append(' ').append(term == null ? "?ARG" + count : term.kif);
        }
        return builder.append(')').toString();
    }

    //=======================================
    /**
     * Write the SUO-KIF for a box. The variables already in scope are not quantified again. A
     * definite description ("the book") whose class matches a variable in scope refers to it
     * instead of introducing a new one. In an antecedent the box's own variables are left free
     * instead of existentially quantified, and are added to the bound variables so that the
     * consequent can refer to them. At the top (where no existential, negation or antecedent
     * encloses the box) an implication leaves its antecedent's variables free, since SUO-KIF
     * reads free variables as universally quantified at the top; anywhere else the universal
     * quantifier is written out: (forall (?X) (=> ...)).
     *
     * @param box the box
     * @param bound the variables in scope, with their classes (side effect: in an antecedent,
     *        the box's variables are added)
     * @param free true for an antecedent
     * @param outermost true at the top
     * @return the formula
     */
    private String render(Box box, Map<String, String> bound, boolean free, boolean outermost) {
        List<Ref> fresh = new ArrayList<>();
        Map<String, String> scope = new LinkedHashMap<>(bound);
        for (Ref ref : box.refs) {
            if (scope.containsKey(ref.var) || aliases.containsKey(ref.var)) continue;
            if (ref.definite) {
                String antecedent = null;
                for (Map.Entry<String, String> entry : scope.entrySet())
                    if (entry.getValue() != null && ref.cls != null
                        && (entry.getValue().equals(ref.cls) || tax.isSubclass(entry.getValue(), ref.cls))
                        && sameConds(ref, refByVar.get(entry.getKey()))) antecedent = entry.getKey();
                if (antecedent != null) { aliases.put(ref.var, antecedent); continue; }
            }
            scope.put(ref.var, ref.cls);
            refByVar.put(ref.var, ref);
            fresh.add(ref);
        }
        if (free) bound.putAll(scope);
        List<Ref> vars = new ArrayList<>();
        for (Ref ref : fresh) if (ref.var.startsWith("?")) vars.add(ref);   // a named individual's constant is not quantified
        boolean childOutermost = outermost && !free && vars.isEmpty();

        List<String> parts = new ArrayList<>();
        for (Ref ref : fresh) if (ref.cls != null) parts.add("(instance " + ref.var + " " + ref.cls + ")");
        for (Ref ref : fresh) parts.addAll(ref.conds);
        for (Cond cond : box.conds) parts.add(renderCond(cond, scope, childOutermost, free ? bound : null));
        String body = and(parts);
        if (free || vars.isEmpty()) return body;
        return "(exists (" + varList(vars) + ") " + body + ")";
    }

    /** Referents by variable, for matching definite descriptions to antecedents. */
    private final Map<String, Ref> refByVar = new HashMap<>();

    //=======================================
    /**
     * Decide whether a definite description can refer to an antecedent: its own conditions
     * ("the bill": (attribute ?B LegislativeBill)) must hold of the antecedent as well; with no
     * conditions any antecedent of a fitting class will do.
     *
     * @param ref the description's referent
     * @param antecedent the antecedent
     * @return true if it can
     */
    private static boolean sameConds(Ref ref, Ref antecedent) {
        if (ref.conds.isEmpty()) return true;
        if (antecedent == null) return false;
        Set<String> theirs = new HashSet<>();
        for (String cond : antecedent.conds) theirs.add(cond.replace(antecedent.var, "\u0000"));
        for (String cond : ref.conds) if (!theirs.contains(cond.replace(ref.var, "\u0000"))) return false;
        return true;
    }

    //=======================================
    /**
     * The variables of some referents, separated by spaces.
     *
     * @param refs the referents
     * @return the variables
     */
    private static String varList(List<Ref> refs) {
        StringBuilder vars = new StringBuilder();
        for (Ref ref : refs) vars.append(vars.length() == 0 ? "" : " ").append(ref.var);
        return vars.toString();
    }

    //=======================================
    /**
     * Write the SUO-KIF for a condition (see the next method).
     *
     * @param cond the condition
     * @param bound the variables in scope, with their classes
     * @param outermost true at the top
     * @return the formula
     */
    private String renderCond(Cond cond, Map<String, String> bound, boolean outermost) {
        return renderCond(cond, bound, outermost, null);
    }

    //=======================================
    /**
     * Write the SUO-KIF for a condition: an atomic formula, negation, implication,
     * disjunction, "a few", or holdsDuring. In an antecedent, the variables its holdsDuring
     * formulas introduce are left free there too (universally quantified) and made visible to
     * the consequent, so "the book" in "if a book was on a table then I wanted the book" still
     * refers back.
     *
     * @param cond the condition
     * @param bound the variables in scope, with their classes
     * @param outermost true at the top
     * @param exportTo where an antecedent's variables are put, or null
     * @return the formula
     */
    private String renderCond(Cond cond, Map<String, String> bound, boolean outermost, Map<String, String> exportTo) {
        if (cond instanceof Atom atom) return atom.kif;
        if (cond instanceof HoldsDuring holdsDuring)
            return "(holdsDuring " + holdsDuring.time + " "
                   + (exportTo != null ? render(holdsDuring.formula, exportTo, true, false) : render(holdsDuring.formula, bound, false, false)) + ")";
        if (cond instanceof Not not) return "(not " + render(not.box, bound, false, false) + ")";
        if (cond instanceof Or or) {
            List<String> parts = new ArrayList<>();
            flattenOr(or, bound, parts, outermost);
            return "(or " + String.join(" ", parts) + ")";
        }
        if (cond instanceof Few few) return renderFew(few, bound);
        Imp imp = (Imp) cond;
        Map<String, String> inner = new LinkedHashMap<>(bound);
        String ant = render(imp.antecedent, inner, true, false);
        String cons = render(imp.consequent, inner, false, outermost);
        String body = "(=> " + ant + " " + cons + ")";
        if (outermost) return body;
        List<String> vars = new ArrayList<>();
        for (String value : inner.keySet()) if (!bound.containsKey(value)) vars.add(value);
        return vars.isEmpty() ? body : "(forall (" + String.join(" ", vars) + ") " + body + ")";
    }

    //=======================================
    /**
     * Write "a few men own a car": (exists (?G) (and (instance ?G Collection) (greaterThan
     * (CardinalityFn ?G) 1) (forall (?M) (=> (member ?M ?G) (and (instance ?M Man)
     * ...scope...))))).
     *
     * @param few the condition
     * @param bound the variables in scope, with their classes
     * @return the formula
     */
    private String renderFew(Few few, Map<String, String> bound) {
        Ref ref = few.member;
        String gloss = ref.var.replace("?@n", "?@ng");
        varClass.put(gloss, "Group");
        Map<String, String> inner = new LinkedHashMap<>(bound);
        inner.put(gloss, "Collection");
        inner.put(ref.var, ref.cls);
        String scope = render(few.scope, inner, false, false);
        List<String> memberParts = new ArrayList<>();
        memberParts.add("(instance " + ref.var + " " + ref.cls + ")");
        if (scope.startsWith("(and ")) memberParts.add(scope.substring(5, scope.length() - 1));
        else memberParts.add(scope);
        return "(exists (" + gloss + ") (and (instance " + gloss + " Collection) (greaterThan (CardinalityFn " + gloss + ") 1)"
               + " (forall (" + ref.var + ") (=> (member " + ref.var + " " + gloss + ") " + and(memberParts) + "))))";
    }

    //=======================================
    /**
     * Replace each variable that was found to refer to another (a definite description and
     * its antecedent) by that other variable.
     *
     * @param kif the formula
     * @return the new formula
     */
    private String resolveAliases(String kif) {
        if (aliases.isEmpty()) return kif;
        Matcher match = PLACEHOLDER.matcher(kif);
        StringBuilder builder = new StringBuilder();
        while (match.find()) {
            String value = match.group();
            while (aliases.containsKey(value)) value = aliases.get(value);
            match.appendReplacement(builder, Matcher.quoteReplacement(value));
        }
        match.appendTail(builder);
        return builder.toString();
    }

    //=======================================
    /**
     * Collect the sides of nested disjunctions. Side effect: adds to parts.
     *
     * @param or the disjunction
     * @param bound the variables in scope, with their classes
     * @param parts the formulas of the sides
     * @param outermost true at the top
     */
    private void flattenOr(Or or, Map<String, String> bound, List<String> parts, boolean outermost) {
        for (Box side : List.of(or.left, or.right)) {
            if (side.refs.isEmpty() && side.conds.size() == 1 && side.conds.get(0) instanceof Or inner)
                flattenOr(inner, bound, parts, outermost);
            else parts.add(render(side, bound, false, outermost));
        }
    }

    //=======================================
    /**
     * Write a conjunction.
     *
     * @param parts the conjuncts
     * @return the formula (the conjunct itself if there is one)
     */
    private static String and(List<String> parts) {
        return parts.size() == 1 ? parts.get(0) : "(and " + String.join(" ", parts) + ")";
    }

    //=======================================
    /**
     * Replace placeholder variables with readable names: ?I, ?YOU, ?THERE, ?T ("a table"), ?C
     * ("a car"), ?T2 ....
     *
     * @param kif the formula
     * @return the new formula
     */
    private String nameVariables(String kif) { return nameVariables(kif, Set.of()); }

    //=======================================
    /**
     * Replace placeholder variables with readable names, avoiding some names (variables
     * already in the text).
     *
     * @param kif the formula
     * @param reserved the names to avoid
     * @return the new formula
     */
    private String nameVariables(String kif, Set<String> reserved) {
        Map<String, String> names = new LinkedHashMap<>();
        Set<String> used = new HashSet<>(reserved);
        Matcher match = PLACEHOLDER.matcher(kif);
        List<String> order = new ArrayList<>();
        while (match.find()) if (!order.contains(match.group())) order.add(match.group());
        for (String part : order)                         // deictic names first
            if (!part.startsWith("?@n")) { names.put(part, "?" + part.substring(2)); used.add("?" + part.substring(2)); }
        for (String part : order) {
            if (names.containsKey(part)) continue;
            String cls = varClass.getOrDefault(part, "X");
            String base = cls.startsWith("=") ? "?" + cls.substring(1) : "?" + Character.toUpperCase(cls.charAt(0));
            String name = base;
            for (int count = 2; used.contains(name); count++) name = base + count;
            used.add(name);
            names.put(part, name);
        }
        StringBuilder builder = new StringBuilder();
        match = PLACEHOLDER.matcher(kif);
        while (match.find()) match.appendReplacement(builder, Matcher.quoteReplacement(names.get(match.group())));
        match.appendTail(builder);
        lastHeads = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : names.entrySet()) {
            String word = varClass.get(entry.getKey());
            if (word != null && !word.startsWith("=") && Character.isLetter(word.charAt(0)) && !tax.isKnown(word))
                lastHeads.put(entry.getValue(), word.toLowerCase());
        }
        return builder.toString();
    }

    /** The head words of the variables last named. */
    private Map<String, String> lastHeads = new LinkedHashMap<>();

    //=======================================
    /**
     * Make a SUMO symbol from the words of a span: "my wheel" gives "MyWheel"; characters not
     * allowed in SUMO symbols are dropped.
     *
     * @param index where the span starts
     * @param pos where it ends
     * @return the symbol
     */
    private String camel(int index, int pos) { return camel(index, pos, false); }

    //=======================================
    /**
     * Make a SUMO symbol from the words of a span, optionally making a plural last word
     * singular ("widgets" gives Widget).
     *
     * @param index where the span starts
     * @param pos where it ends
     * @param singular whether to make the last word singular
     * @return the symbol
     */
    private String camel(int index, int pos, boolean singular) {
        StringBuilder builder = new StringBuilder();
        for (int mark = index; mark < pos; mark++) {
            String word = toks[mark];
            if (singular && mark == pos - 1) {
                String singularValue = singularGuess(low[mark]);
                if (!singularValue.equals(low[mark])) word = singularValue;
            }
            String clean = word.replaceAll("[^A-Za-z0-9-]", "");
            if (clean.isEmpty()) continue;
            builder.append(Character.toUpperCase(clean.charAt(0))).append(clean.substring(1));
        }
        if (builder.length() > 0 && !Character.isLetter(builder.charAt(0))) builder.insert(0, 'T');
        return builder.toString();
    }

    //=======================================
    /**
     * Join two lists.
     *
     * @param args the first
     * @param batch the second
     * @return the joined list (a new one)
     */
    private static List<String> concat(List<String> args, List<String> batch) {
        List<String> out = new ArrayList<>(args);
        out.addAll(batch);
        return out;
    }

    //=======================================
    /**
     * Remove repeats from a list, keeping the first of each.
     *
     * @param in the list
     * @return the new list
     */
    private static List<String> dedupe(List<String> in) { return new ArrayList<>(new LinkedHashSet<>(in)); }

    //=======================================
    /**
     * Print the command line interface.
     */
    public static void showHelp() {

        System.out.println("Parser class: translate restricted English sentences into SUO-KIF");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  p <grammar> \"<sentence>\" - print every reading of the sentence, best first, with its score");
        System.out.println("      and any new terms it invents");
        System.out.println("  t <grammar> <ProcessTypes.csv> \"<sentence>\" - the same, with the case roles of the sheet,");
        System.out.println("      and print the interpretations the sheet rejected");
        System.out.println("  n <grammar> \"<sentence>\" - print the readings with tense relative to Now");
        System.out.println("  u <grammar> \"<sentence>\" - print the words of the sentence that the lexicon does not know");
        System.out.println("  a <grammar> \"<sentence>\" - print the sentence with an adverb before its verb moved after its clause");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and its arguments; no arguments or -h prints the help
     * @throws IOException if the grammar or the sheet cannot be read
     */
    public static void main(String[] args) throws IOException {

        if (args == null || args.length < 3 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        Parser parser = new Parser(Main.loadGrammar(Path.of(args[1])));
        switch (args[0]) {
            case "-p" -> printReadings(parser, args[2]);
            case "-n" -> printReadings(parser.tenseMode(TenseMode.NOW), args[2]);
            case "-t" -> {
                if (args.length < 4) { showHelp(); return; }
                parser.processTypes(ProcessTypes.load(Path.of(args[2])));
                printReadings(parser, args[3]);
                for (String rejection : parser.rejections()) System.out.println("rejected: " + rejection);
            }
            case "-u" -> {
                parser.parse(args[2]);
                System.out.println(parser.unknownWords());
            }
            case "-a" -> {
                String moved = parser.adverbAfterClause(args[2]);
                System.out.println(moved == null ? "(no adverb before a verb)" : moved);
            }
            default -> showHelp();
        }
    }

    //=======================================
    /**
     * Print every reading of a sentence, and the terms of the readings that were dropped.
     *
     * @param parser the parser
     * @param sentence the sentence
     */
    private static void printReadings(Parser parser, String sentence) {
        List<Result> results = parser.parse(sentence);
        if (results.isEmpty()) System.out.println("(no reading)");
        for (Result result : results) System.out.println(result);
        if (!parser.droppedTerms().isEmpty()) System.out.println("dropped readings with unknown terms: " + parser.droppedTerms());
    }
}
