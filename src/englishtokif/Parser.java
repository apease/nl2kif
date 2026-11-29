package englishtokif;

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
 *   Clause := a path through the template graph (see {@link Grammar})
 * </pre>
 * "and"/"or" inside a template ("%1 and %2 overlapsSpatially") compete with
 * sentence coordination; the scorer picks the better reading.
 *
 * <h3>Noun phrases in argument slots</h3>
 * <ul>
 *  <li>a termFormat phrase: "my wheel" -> MyWheel</li>
 *  <li>"a"/"an"/"the" + class noun: a new variable, "a table" -> ?T with (instance ?T Table)</li>
 *  <li>deictic words: "I"/"me" -> ?I (a Human), "you" -> ?YOU (a Human),
 *      "here" -> ?HERE and "there" -> ?THERE (an Object)</li>
 *  <li>"my"/"your" + class noun: "my car" -> ?C with (instance ?C Car) (possesses ?I ?C)</li>
 *  <li>function terms parsed through the same graph: "the arcsine of 0.5" -> (ArcSineFn 0.5)</li>
 *  <li>numbers and ?variables; otherwise a new CamelCase symbol</li>
 * </ul>
 *
 * <h3>Meaning and quantifier scope</h3>
 * Each clause yields a small box of discourse referents and conditions, in
 * the style of Discourse Representation Theory. Conjoined clauses share one
 * box, so all their variables are quantified together. Negation scopes over
 * the clause's indefinites ("a table") but not over presupposed ones (I, you,
 * here, there, my X, the X). In "if A then B", the variables introduced in A
 * are left free in the antecedent (SUO-KIF reads free variables as
 * universally quantified) and are visible in B; new variables in B are
 * existentially quantified inside the consequent.
 *
 * Readings are scored: matched template words, known terms and arguments
 * that fit the relation's domain raise the score; invented symbols and
 * domain mismatches lower it. Results are returned best first.
 */
public class Parser {

    /** One reading of the input. */
    public static final class Result {
        public final String kif;
        public final double score;
        public final List<String> unknownTerms;
        /** The word each variable was named from ("?S" -> "store"), where known: for referring back to it. */
        public Map<String, String> heads = Map.of();
        Result(String kif, double score, List<String> unknownTerms) {
            this.kif = kif; this.score = score; this.unknownTerms = unknownTerms;
        }
        Result withHeads(Map<String, String> h) { heads = h; return this; }
        @Override public String toString() {
            return kif + "   [score " + String.format("%.1f", score)
                   + (unknownTerms.isEmpty() ? "" : ", new terms: " + unknownTerms) + "]";
        }
    }

    // ------------------------------------------------------------------ meaning representation

    /** A discourse referent: a variable, its class, and extra conditions on it. */
    /**
     * How a noun phrase quantifies its referent.
     * DEF: presupposed (I, you, here, there, the X, my X), outside negation and other quantifiers;
     * EXISTS: a, an, bare plurals (narrow scope: inside a clause's negation);
     * SOME: some (like EXISTS, but scopes over negation: "some X are not Y");
     * EVERY: every, each, all; NO: no;
     * FEW: a few, several (a collection of more than one, each member satisfying the clause).
     */
    enum Quant { DEF, EXISTS, SOME, EVERY, NO, FEW }

    /** A discourse referent: a variable, its class, how it is quantified, and extra conditions on it. */
    record Ref(String var, String cls, Quant quant, boolean definite, int pos, List<String> conds) {
        boolean presupposed() { return quant == Quant.DEF; }
    }

    /** A reading of a token span as one argument. */
    record Term(String kif, double score, List<String> unknown, List<Ref> refs,
                String constant, String varClass, String classUnder) {
        /** Most fillers are not class-valued. */
        Term(String kif, double score, List<String> unknown, List<Ref> refs, String constant, String varClass) {
            this(kif, score, unknown, refs, constant, varClass, null);
        }
    }

    sealed interface Cond permits Atom, Not, Imp, Or, Few, HoldsDuring {}
    record Atom(String kif) implements Cond {}
    record Not(Box box) implements Cond {}
    record Imp(Box antecedent, Box consequent) implements Cond {}
    record Or(Box left, Box right) implements Cond {}
    /** "a few X ...": a collection of more than one X, each member satisfying scope. */
    record Few(Ref member, Box scope) implements Cond {}
    /** (holdsDuring time formula): a state's temporal extent. */
    record HoldsDuring(String time, Box formula) implements Cond {}
    record Box(List<Ref> refs, List<Cond> conds) {}

    /** A reading of a span at sentence level. */
    record Sem(Box box, double score, List<String> unknown) {}

    /**
     * A class noun with any adjectives before it: "red car" -> Automobile with
     * (attribute %V Red). conds use %V for the variable the noun phrase introduces.
     */
    record Nominal(String cls, double score, List<String> conds, boolean attributeNoun) {
        Nominal(String cls, double score, List<String> conds) { this(cls, score, conds, false); }
    }

    /** A template match: which relation, with which argument terms, in which tense. */
    record Reading(Grammar.Accept accept, Map<Integer, Term> args, double score, List<String> unknown, int tense,
                   java.util.BitSet words) {}

    /**
     * A clause before its time is attached: referents, conditions, polarity,
     * tense, and the event variable for a process (null for a state).
     * tenseless: a present-tense statement about abstract things ("1 + 2 is
     * greater than 2", "all primates are mammals"), which holds at all times.
     */
    record CSem(List<Ref> refs, List<Cond> body, boolean negated, int tense, String event,
                boolean tenseless, double score, List<String> unknown) {}

    /**
     * A time phrase: "in 2024" -> class (YearFn 2024), the time is an instance of
     * it; extra: further conditions on the time, with %T for its variable.
     */
    record DateSpec(String cls, String extra, double score, String wrap) {
        DateSpec(String cls, String extra, double score) { this(cls, extra, score, null); }
        /** The time term: the variable, or a part of it ("(EveningFn ?D)"). */
        String term(String var) { return wrap == null ? var : wrap.replace("%T", var); }
    }

    // ------------------------------------------------------------------ vocabulary

    /** Deictic word -> variable id and class. */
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

    /** How tense is rendered: not at all; relative to the constant Now; relative to the clock's current minute. */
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

    public Parser allowUnknownTerms(boolean b) { allowUnknownTerms = b; return this; }
    public Parser tenseMode(TenseMode m) { tenseMode = m; return this; }
    public TenseMode currentTenseMode() { return tenseMode; }

    /**
     * Restrict event clauses to the case roles and filler classes of a
     * ProcessTypes spreadsheet; null turns the restriction off.
     */
    /**
     * Name people with constants ("John" -> John, with (instance John Human)
     * and (names "John" John)) instead of a variable per sentence, so that
     * separate statements about John are about the same individual. Chat mode
     * uses this.
     */
    public Parser namedIndividuals(boolean on) { namedIndividuals = on; return this; }
    private boolean namedIndividuals = false;

    public Parser processTypes(ProcessTypes pt) { processTypes = pt; sheetVerbs = null; return this; }

    /** Explanations of the interpretations rejected while parsing the last sentence. */
    public List<String> rejections() {
        java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>(log);
        for (Map.Entry<String, Object[]> e : pendingRejections.entrySet())
            if ((Double) e.getValue()[0] > acceptedProcesses.getOrDefault(e.getKey(), Double.NEGATIVE_INFINITY))
                all.add((String) e.getValue()[1]);
        return new ArrayList<>(all);
    }
    /** The current time for TenseMode.CLOCK; default: the system clock when parsing. */
    public Parser clock(java.time.LocalDateTime t) { clock = t; return this; }
    public Parser maxFunctionDepth(int d) { maxFunctionDepth = d; return this; }
    public Parser maxResults(int n) { maxResults = n; return this; }

    // per-call state
    private String[] toks;      // original case
    private String[] low;       // lower case, normalized
    private Map<String, Object> memo = new HashMap<>();
    private Map<String, String> varClass = new HashMap<>();   // placeholder -> noun it came from, for naming
    private Map<String, String> aliases = new HashMap<>();    // "the X" placeholder -> earlier variable it refers to
    private java.time.LocalDateTime now;

    // ------------------------------------------------------------------ entry points

    /** All readings of a sentence, best first. Empty if nothing fits. */
    public List<Result> parse(String sentence) {
        if (innerDepth == 0 && !inApposition) {
            List<Result> ap = appositionReadings(sentence);
            if (!ap.isEmpty()) return ap;
        }
        if (innerDepth == 0 && !inKinship) {
            String k = kinshipRewrite(sentence);
            if (k != null) {
                inKinship = true;
                try {
                    List<Result> rs = new ArrayList<>();
                    for (Result r : parse(k)) if (Simplifier.invented(r).isEmpty()) rs.add(r);
                    if (!rs.isEmpty()) return rs;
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
                List<Result> m = new ArrayList<>();
                for (Result r : parse0(moved))
                    m.add(writtenOk ? new Result(r.kif, Math.min(r.score, out.get(0).score - 0.5), r.unknownTerms).withHeads(r.heads) : r);
                if (!m.isEmpty()) {
                    Map<String, Result> all = new LinkedHashMap<>();
                    for (Result r : m) all.merge(r.kif, r, (a, b) -> a.score >= b.score ? a : b);
                    for (Result r : out) all.merge(r.kif, r, (a, b) -> a.score >= b.score ? a : b);
                    out = new ArrayList<>(all.values());
                    out.sort(Comparator.comparingDouble((Result r) -> -r.score).thenComparing(r -> r.kif));
                    if (out.size() > maxResults) out = out.subList(0, maxResults);
                }
            }
        }
        if (innerDepth > 0) return out;
        // the most specific subrelation of attribute: (color ?C Green), (deviceState ?T DeviceOn);
        // and no reading with a term that is not SUMO's, the lexicon's, or a name it explains
        Map<String, Result> narrowed = new LinkedHashMap<>();
        dropped = new java.util.TreeSet<>();
        for (Result r : out) {
            List<String> bad = unknownSymbols(r.kif);
            if (!bad.isEmpty()) { dropped.addAll(bad); continue; }
            Result n = new Result(specificAttributes(r.kif), r.score, r.unknownTerms).withHeads(r.heads);
            narrowed.merge(n.kif, n, (a, b) -> a.score >= b.score ? a : b);
        }
        return new ArrayList<>(narrowed.values());
    }

    private java.util.Set<String> dropped = new java.util.TreeSet<>();
    private java.util.Set<String> templateRelations;

    /** Terms of the readings the last parse dropped because they are not SUMO's (empty if none). */
    public List<String> droppedTerms() { return new ArrayList<>(dropped); }

    /**
     * Is the symbol one of this project's own lexicon terms that SUMO lacks
     * (data/example.kif's MyCar, ...)? sigma-rs is not given those files, so
     * its "unknown symbol" for them is no objection. A SUMO term it does not
     * know is one.
     */
    /** Is the word a past or future marker of a verb group: "went", "walked", "was", "will"? null: neither. */
    public String tenseOfWord(String w) {
        String x = w.toLowerCase();
        if (x.equals("will") || x.equals("shall")) return "future";
        if (Set.of("was", "were", "did", "had").contains(x)) return "past";
        if (x.endsWith("ing") || x.endsWith("s") && !x.endsWith("ss")) return null;
        List<String> l = verbLemmas(x);
        return !l.isEmpty() && !l.contains(x) ? "past" : null;
    }

    public Grammar grammar() { return grammar; }

    /** The singular forms of a word ("dogs" -> "dog"). */
    public List<String> singularsOf(String w) { return singulars(w.toLowerCase()); }

    /** Is the word a form of a verb ("ate", "fixes")? */
    public boolean isVerbForm(String w) {
        String x = w.toLowerCase();
        if (BE_FORMS.contains(x)) return true;
        for (String lemma : verbLemmas(x)) if (!grammar.wordNetSenses('v', lemma).isEmpty()) return true;
        return false;
    }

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
    List<String> unknownSymbols(String kif) {
        if (templateRelations == null) {                 // relations SUMO gives English for (a format), declared or not
            templateRelations = new HashSet<>();
            for (Template tp : grammar.templates()) templateRelations.add(tp.relation);
        }
        List<String> out = new ArrayList<>();
        Matcher m = SYMBOL.matcher(kif.replaceAll("\"[^\"]*\"", "\"\""));
        while (m.find()) {
            String t = m.group(1);
            if (LOGICAL.contains(t) || tax.isKnown(t) || templateRelations.contains(t) || out.contains(t)) continue;
            if (kif.contains("\" " + t + ")")) continue;                 // (names "..." T): a proper noun
            out.add(t);
        }
        return out;
    }

    private List<Result> parse0(String sentence) {
        if (innerDepth == 0) {
            List<Result> freq = frequencyReadings(sentence);
            if (!freq.isEmpty()) return freq;          // "usually" is how likely, never a manner
        }
        List<Result> modal = innerDepth == 0 ? modalReadings(sentence) : List.of();
        List<Result> plain = parsePlain(sentence);
        if (modal.isEmpty()) return plain;
        Map<String, Result> all = new LinkedHashMap<>();
        for (Result r : modal) all.merge(r.kif, r, (a, b) -> a.score >= b.score ? a : b);
        for (Result r : plain) all.merge(r.kif, r, (a, b) -> a.score >= b.score ? a : b);
        List<Result> out = new ArrayList<>(all.values());
        out.sort(Comparator.comparingDouble((Result r) -> -r.score).thenComparing(r -> r.kif));
        return out.size() > maxResults ? out.subList(0, maxResults) : out;
    }

    // ------------------------------------------------------------------ kinship nouns

    private boolean inKinship;
    /** Nouns of family relations, each a SUMO relation of the same name with an "X is the N of Y" template. */
    static final Set<String> KINSHIP = Set.of("mother", "father", "parent", "son", "daughter", "brother", "sister",
        "sibling", "uncle", "aunt", "niece", "nephew", "grandfather", "grandmother", "grandparent", "husband", "wife", "spouse");

    /**
     * Kinship nouns as the relations they name:
     * "Mary is John's mother." and "John's mother is Mary." -> "Mary is the mother of John.";
     * "Mary is a mother." -> "Mary is the mother of someone." (not an instance of BiologicalAttribute).
     * Null if the sentence is none of these.
     */
    private String kinshipRewrite(String sentence) {
        String x = sentence.strip().replaceAll("[.!]$", "");
        String be = "(is|was|are|were|will be)";
        Matcher m = Pattern.compile("^(.+?) " + be + " (.+?)(?:'s|s') (\\w+)$").matcher(x);
        if (m.matches() && !m.group(3).contains(" of "))            // any noun: "Mary is John's friend" too
            return m.group(1) + " " + m.group(2) + " the " + m.group(4).toLowerCase() + " of " + ownerPhrase(m.group(3)) + ".";
        m = Pattern.compile("^(.+?)(?:'s|s') (\\w+) " + be + " (.+)$").matcher(x);
        if (m.matches() && m.group(1).split(" ").length <= 3)       // "John's mother is Mary.", "The professor's son is Mark."
            return capitalize(m.group(4)) + " " + m.group(3) + " the " + m.group(2).toLowerCase() + " of " + ownerPhrase(m.group(1)) + ".";
        m = Pattern.compile("(?i)^(.+?) " + be + " (my|your|our|his|her|their) (\\w+)$").matcher(x);   // "Mary is my mother."
        if (m.matches() && KINSHIP.contains(m.group(4).toLowerCase()))
            return m.group(1) + " " + m.group(2) + " the " + m.group(4).toLowerCase() + " of "
                   + Map.of("my", "me", "your", "you", "our", "us", "his", "him", "her", "her", "their", "them").get(m.group(3).toLowerCase()) + ".";
        m = Pattern.compile("(?i)^(.+?) " + be + " (?:a|an) (\\w+)$").matcher(x);
        if (m.matches() && KINSHIP.contains(m.group(3).toLowerCase()))
            return m.group(1) + " " + m.group(2) + " the " + m.group(3).toLowerCase() + " of someone.";
        return null;
    }

    private static String ownerPhrase(String owner) {
        String o = owner.strip();
        if (o.matches("(?i)(the|a|an) .*")) return o.substring(0, 1).toLowerCase() + o.substring(1);
        return o;
    }

    // ------------------------------------------------------------------ appositions

    private boolean inApposition;
    private static final Set<String> APPOSITION_STARTS = Set.of("a", "an", "the", "my", "your", "his", "her", "its", "our", "their");
    private static final Set<String> NOT_IN_APPOSITION = Set.of("who", "whom", "whose", "which", "that", "is", "are", "was", "were",
        "and", "or", "but", "when", "where", "while", "if", "because", "although", "though", "since", "after", "before");

    /**
     * "John, a carpenter, fixed the table quickly.": an apposition NP2 after
     * NP1, between commas (or a comma and the end). The sentence without it
     * ("John fixed the table quickly.") and the copula "NP1 is NP2." ("John is
     * a carpenter.") are translated, and their formulas joined with NP1's
     * variable shared: ... (attribute ?JOHN Carpenter) ... A possessive NP2 is
     * read as "the N of X" ("the professor's son": the son of the professor).
     * Empty if there is no apposition, or either part has no translation (the
     * LLM's simplification is then the backup).
     */
    private List<Result> appositionReadings(String sentence) {
        List<String> t = Tokenizer.tokenize(sentence);
        String end = sentence.strip().matches(".*[.!]$") ? sentence.strip().substring(sentence.strip().length() - 1) : ".";
        if (sentence.strip().endsWith("?")) return List.of();
        int i = t.indexOf(",");
        if (i < 1) return List.of();
        int j = i + 1;
        while (j < t.size() && !t.get(j).equals(",")) j++;
        List<String> np2 = t.subList(i + 1, j);
        if (np2.isEmpty() || np2.size() > 7) return List.of();
        boolean poss = false;
        for (String w : np2) {
            if (NOT_IN_APPOSITION.contains(w.toLowerCase())) return List.of();
            if (w.endsWith("'s") || w.endsWith("s'")) poss = true;
        }
        if (!APPOSITION_STARTS.contains(np2.get(0).toLowerCase()) && !poss) return List.of();
        if (j < t.size() - 1 && Set.of("and", "or").contains(t.get(j + 1).toLowerCase())) return List.of();   // a list
        if (j == t.size() - 1) return List.of();
        // NP1: the name, or the noun phrase from its determiner, just before the comma
        List<Integer> starts = new ArrayList<>();
        if (Character.isUpperCase(t.get(i - 1).charAt(0)) && !DETERMINERS.contains(t.get(i - 1).toLowerCase())) {
            int st = i - 1;
            while (st > 0 && Character.isUpperCase(t.get(st - 1).charAt(0)) && !DETERMINERS.contains(t.get(st - 1).toLowerCase())) st--;
            for (int k = st; k < i; k++) starts.add(k);
        } else {
            for (int k = i - 1; k >= Math.max(0, i - 5); k--)
                if (APPOSITION_STARTS.contains(t.get(k).toLowerCase())) { starts.add(k); break; }
        }
        if (starts.isEmpty()) return List.of();
        List<String> main = new ArrayList<>(t.subList(0, i));
        if (j < t.size()) main.addAll(t.subList(j + 1, t.size()));
        if (main.size() < 2 || FREQUENCY.containsKey(t.get(0).toLowerCase())) return List.of();   // "Usually, the dog barks."
        String mainSentence = join(main) + end;
        // the copula: "the professor's son" -> "the son of the professor"
        String np2Text = join(np2);
        Matcher pm = Pattern.compile("^(.*?)(?:'s|s') (.+)$").matcher(np2Text);
        if (pm.matches()) {
            String owner = pm.group(1);
            if (owner.endsWith("s") && np2Text.contains(owner + "' ")) owner = owner;      // "the boys' mother"
            String ownerText = owner.matches("(?i)(the|a|an) .*") ? owner.substring(0, 1).toLowerCase() + owner.substring(1) : owner;
            String poss2 = Map.of("my", "me", "your", "you", "his", "him", "her", "her", "its", "it", "our", "us", "their", "them")
                              .get(ownerText.toLowerCase());
            np2Text = "the " + pm.group(2) + " of " + (poss2 != null ? poss2 : ownerText);
        }
        Matcher mine = Pattern.compile("(?i)^(my|your|our) (.+)$").matcher(np2Text);       // "my brother": the brother of me
        if (mine.matches())
            np2Text = "the " + mine.group(2) + " of " + Map.of("my", "me", "your", "you", "our", "us").get(mine.group(1).toLowerCase());
        inApposition = true;
        try {
            List<Result> mains = parse(mainSentence);
            if (mains.isEmpty()) return List.of();
            for (int st : starts) {
                List<String> np1 = t.subList(st, i);
                String np1Text = join(np1);
                String cop = capitalize(np1Text) + " is " + np2Text + ".";
                List<Result> cops = parse(cop);
                if (cops.isEmpty()) continue;
                List<Result> out = new ArrayList<>();
                for (Result m : mains.subList(0, Math.min(3, mains.size())))
                    for (Result c : cops.subList(0, Math.min(2, cops.size()))) {
                        Result r = joinApposition(m, c, np1);
                        if (r != null) out.add(r);
                    }
                if (out.isEmpty()) continue;
                Map<String, Result> all = new LinkedHashMap<>();
                for (Result r : out) all.merge(r.kif, r, (a, b) -> a.score >= b.score ? a : b);
                out = new ArrayList<>(all.values());
                out.sort(Comparator.comparingDouble((Result r) -> -r.score).thenComparing(r -> r.kif));
                return out.size() > maxResults ? out.subList(0, maxResults) : out;
            }
            return List.of();
        } finally {
            inApposition = false;
        }
    }

    private static String join(List<String> words) {
        return String.join(" ", words).replaceAll(" ([.,;!?])", "$1");
    }

    /** The variable (or constant) NP1 is in a translation: by its name, its constant, or its head noun. */
    private String subjectIn(Result r, List<String> np1) {
        String text = String.join(" ", np1);
        Matcher m = Pattern.compile("\\(names \"" + Pattern.quote(text) + "\" (\\?[\\w-]+)\\)").matcher(r.kif);
        if (m.find()) return m.group(1);
        String head = np1.get(np1.size() - 1).toLowerCase();
        if (r.heads != null)
            for (Map.Entry<String, String> e : r.heads.entrySet())
                if (e.getValue() != null && (e.getValue().equalsIgnoreCase(head) || singularsOf(head).contains(e.getValue().toLowerCase())))
                    return e.getKey();
        if (Character.isUpperCase(text.charAt(0))) {           // a SUMO constant: Scotland
            for (Object a : flatAtoms(KifCompare.parse(r.kif)))
                if (a instanceof List<?> l) for (Object x : l)
                    if (x instanceof String sx && !sx.startsWith("?") && !sx.startsWith("\"")
                        && (sx.equalsIgnoreCase(text.replace(" ", "")) || grammar.lookupTerm(Tokenizer.key(Tokenizer.tokenizeLower(text))).contains(sx)))
                        return sx;
        }
        return null;
    }

    private static List<Object> flatAtoms(Object t) {
        List<Object> out = new ArrayList<>();
        if (t instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof String h) {
            if (h.equals("and")) { for (Object x : l.subList(1, l.size())) out.addAll(flatAtoms(x)); return out; }
            if (h.equals("exists") && l.size() == 3) return flatAtoms(l.get(2));
        }
        out.add(t);
        return out;
    }

    private static List<String> varsOf(Object t) {
        List<String> out = new ArrayList<>();
        if (t instanceof List<?> l && l.size() == 3 && "exists".equals(l.get(0)) && l.get(1) instanceof List<?> vs)
            for (Object v : vs) out.add((String) v);
        return out;
    }

    private static Object renameVars(Object t, Map<String, String> ren) {
        if (t instanceof String s) return ren.getOrDefault(s, s);
        List<Object> out = new ArrayList<>();
        for (Object x : (List<?>) t) out.add(renameVars(x, ren));
        return out;
    }

    /** The two formulas as one, NP1's variable shared; null if NP1 is not found in both. */
    private Result joinApposition(Result main, Result cop, List<String> np1) {
        String a = subjectIn(main, np1), b = subjectIn(cop, np1);
        if (a == null || b == null || a.startsWith("?") != b.startsWith("?")) return null;
        Object mt, ct;
        try { mt = KifCompare.parse(main.kif); ct = KifCompare.parse(cop.kif); } catch (RuntimeException e) { return null; }
        List<String> mv = varsOf(mt), cv = varsOf(ct);
        if (a.startsWith("?") && !mv.contains(a)) return null;              // not at the top: inside a negation, say
        if (b.startsWith("?") && !cv.contains(b)) return null;
        Map<String, String> ren = new HashMap<>();
        ren.put(b, a);
        Set<String> used = new HashSet<>(mv);
        Matcher vm = Pattern.compile("\\?[\\w-]+").matcher(main.kif);
        while (vm.find()) used.add(vm.group());
        for (String v : cv) {
            if (v.equals(b)) continue;
            String nv = v;
            for (int k = 2; used.contains(nv); k++) nv = v + k;
            used.add(nv);
            ren.put(v, nv);
        }
        List<String> vars = new ArrayList<>(mv);
        for (String v : cv) if (!v.equals(b)) vars.add(ren.get(v));
        LinkedHashSet<String> conj = new LinkedHashSet<>();
        for (Object x : flatAtoms(mt)) conj.add(KifCompare.str(x));
        for (Object x : flatAtoms(renameVars(ct, ren))) conj.add(KifCompare.str(x));
        String body = conj.size() == 1 ? conj.iterator().next() : "(and " + String.join(" ", conj) + ")";
        String kif = vars.isEmpty() ? body : "(exists (" + String.join(" ", vars) + ") " + body + ")";
        List<String> unknown = new ArrayList<>(main.unknownTerms);
        unknown.addAll(cop.unknownTerms);
        Map<String, String> heads = new HashMap<>();
        if (cop.heads != null) for (Map.Entry<String, String> e : cop.heads.entrySet()) heads.put(ren.getOrDefault(e.getKey(), e.getKey()), e.getValue());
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

    /**
     * "John usually eats bread.", "Usually, John eats bread.", "John eats bread
     * infrequently.": the clause without the adverb is F, and the adverb says
     * how likely it is: (modalAttribute F Likely) or (modalAttribute F Unlikely).
     * The subject stays outside, as with the other modals, so a later pronoun
     * can refer to it; what the clause introduces stays inside. The clause is
     * read without tense: it says what is usual, not what happened once.
     * Empty if the sentence has no adverb of frequency (or a negation,
     * "does not usually", which is left to the other readings).
     */
    private List<Result> frequencyReadings(String sentence) {
        List<String> rt = new ArrayList<>(Tokenizer.tokenize(sentence));
        if (rt.isEmpty() || rt.get(rt.size() - 1).equals("?")) return List.of();
        String attr = null;
        int at = -1, len = 0;
        for (int i = 0; i < rt.size() && attr == null; i++) {
            String w = rt.get(i).toLowerCase();
            if (i + 1 < rt.size() && FREQUENCY.containsKey(w + " " + rt.get(i + 1).toLowerCase())) {
                attr = FREQUENCY.get(w + " " + rt.get(i + 1).toLowerCase()); at = i; len = 2;
            } else if (FREQUENCY.containsKey(w)) { attr = FREQUENCY.get(w); at = i; len = 1; }
        }
        if (attr == null) return List.of();
        for (String w : rt) if (w.equalsIgnoreCase("not") || w.equalsIgnoreCase("n't") || w.equalsIgnoreCase("never")) return List.of();
        // a template whose own words include the adverb ("%1 is typically a part of %2": typicalPart) is the reading
        normalize(Tokenizer.tokenize(sentence));
        memo = new HashMap<>();
        varClass = new HashMap<>();
        String advWord = rt.get(at).toLowerCase();
        for (Reading r : templateSpan(0, toks.length, 0, false)) {
            boolean covers = false;
            for (int k = r.words.nextSetBit(0); k >= 0; k = r.words.nextSetBit(k + 1))
                if (k < toks.length && toks[k].equalsIgnoreCase(advWord)) covers = true;
            if (covers) return List.of();       // (also when its argument types do not fit: the template is what was meant)
        }
        for (int k = 0; k < len; k++) rt.remove(at);
        if (at < rt.size() && rt.get(at).equals(",")) rt.remove(at);        // "Usually, John ..."
        if (at > 0 && at <= rt.size() && rt.get(at - 1).equals(",")
            && (at == rt.size() || Set.of(".", "!").contains(rt.get(at)))) rt.remove(at - 1);   // "..., usually."
        if (!rt.isEmpty() && at == 0) rt.set(0, capitalize(rt.get(0)));
        String plain = String.join(" ", rt).replaceAll(" ([.,;!?])", "$1");
        if (rt.size() < 2) return List.of();
        // the subject is what comes before the first verb
        List<String[]> pairs = Tokenizer.normalize(Tokenizer.tokenize(plain));
        int n = pairs.size();
        String[] t = new String[n], l = new String[n];
        for (int i = 0; i < n; i++) { t[i] = pairs.get(i)[0]; l[i] = pairs.get(i)[1]; }
        int end = n;
        while (end > 0 && Set.of(".", "!", ";").contains(t[end - 1])) end--;
        List<Result> out = new ArrayList<>();
        Result weather = l[0].equals("it") ? weather(Tokenizer.tokenize(plain).toArray(new String[0])) : null;
        if (weather != null) {                                   // "It is rarely cold.": the weather here
            out.add(new Result("(modalAttribute " + weather.kif + " " + attr + ")", weather.score + 1.5, weather.unknownTerms));
            return out;
        }
        for (int m = 1; m < end && out.isEmpty(); m++) {
            if (verbLemmas(l[m]).isEmpty() && !BE_FORMS.contains(l[m])) continue;
            if (DETERMINERS.contains(l[m - 1])) continue;                     // "the walk", "a drive"
            List<Result> rs = modal(plain, t, l, 0, m, null, m, end, "frequency:" + attr, false, Integer.MAX_VALUE);
            out.addAll(rs);
            if (!rs.isEmpty() || !Character.isUpperCase(t[0].charAt(0)) || m > 3) break;
        }
        if (out.isEmpty()) {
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
            for (Result r : inner)
                out.add(new Result("(modalAttribute " + r.kif + " " + attr + ")", r.score + 1.5, r.unknownTerms).withHeads(r.heads));
        }
        out.sort(Comparator.comparingDouble((Result r) -> -r.score).thenComparing(r -> r.kif));
        return out.size() > maxResults ? out.subList(0, maxResults) : out;
    }

    // ------------------------------------------------------------------ adverbs and adjectives

    /** Words ending in -ly that are not adverbs of manner placed before a verb. */
    private static final Set<String> NOT_MANNER = Set.of("only", "early", "likely", "unlikely", "family", "fly", "ally",
        "july", "italy", "really", "infrequently", "frequently", "generally", "normally", "typically", "commonly",
        "mostly", "seldom", "nearly", "rarely", "hardly", "barely", "merely", "simply", "truly", "usually",
        "actually", "certainly", "probably", "possibly", "clearly", "apparently", "obviously", "recently", "finally",
        "already", "daily", "weekly", "monthly", "yearly", "supply", "reply", "apply", "rely", "lily", "holy", "ugly",
        "silly", "jelly", "belly", "bully", "rally", "tally");

    /**
     * "John quickly throws the ball." -> "John throws the ball quickly.": an
     * adverb of manner just before a verb, moved to the end of its clause
     * (before "and", "or", "but", a comma or the full stop), where it is read
     * as (manner ?E Quick). Null if there is none.
     */
    private String adverbAfterClause(String sentence) {
        String[] t = Tokenizer.tokenize(sentence).toArray(new String[0]);
        for (int k = 1; k + 1 < t.length; k++) {
            String w = t[k].toLowerCase();
            if (!w.endsWith("ly") || w.length() < 4 || NOT_MANNER.contains(w)) continue;
            if (grammar.wordNetSenses('r', w).isEmpty() && adjectiveOfAdverb(w) == null) continue;
            String next = t[k + 1].toLowerCase();
            if (verbLemmas(next).isEmpty() && !BE_FORMS.contains(next)) continue;
            if (DETERMINERS.contains(t[k - 1].toLowerCase())) continue;          // "the lovely house"
            int end = k + 1;
            while (end < t.length && !Set.of("and", "or", "but", ",", ";", ".", "!", "?", "then").contains(t[end].toLowerCase())) end++;
            List<String> out = new ArrayList<>(Arrays.asList(t));
            String adv = out.remove(k);
            out.add(end - 1, adv);
            return String.join(" ", out).replaceAll(" ([.,;!?])", "$1");
        }
        return null;
    }

    /** The adjective an adverb is made from: quickly -> quick, happily -> happy, carefully -> careful, gently -> gentle. */
    private String adjectiveOfAdverb(String adv) {
        if (!adv.endsWith("ly") || adv.length() < 4) return null;
        String stem = adv.substring(0, adv.length() - 2);
        List<String> cands = new ArrayList<>();
        if (stem.endsWith("i")) cands.add(stem.substring(0, stem.length() - 1) + "y");      // happily
        if (adv.endsWith("ally")) cands.add(adv.substring(0, adv.length() - 4) + "al");    // ? "basically" -> basical (rare)
        if (adv.endsWith("bly") || adv.endsWith("ply") || adv.endsWith("tly") || adv.endsWith("dly") || adv.endsWith("gly"))
            cands.add(adv.substring(0, adv.length() - 1) + "e");                              // gently -> gentle, simply
        cands.add(stem);
        for (String c : cands) if (!grammar.wordNetSenses('a', c).isEmpty() || tax.isKnown(capitalize(c))) return c;
        return null;
    }

    private static String capitalize(String w) { return w.isEmpty() ? w : Character.toUpperCase(w.charAt(0)) + w.substring(1); }

    /**
     * The SUMO attributes an adverb names: first the one named after its
     * adjective (slowly -> Slow, quickly -> Quick), then the adjective's
     * WordNet senses that are attributes (happily -> Happiness).
     */
    private List<String> adverbAttributes(String adv) {
        List<String> out = new ArrayList<>();
        String adj = adjectiveOfAdverb(adv);
        if (adj == null) return out;
        String named = capitalize(adj);
        if (tax.isKnown(named) && !tax.isClass(named) && tax.isInstance(named, "Attribute")) out.add(named);
        for (Grammar.WnSense ws : grammar.wordNetSenses('a', adj))
            if (!ws.complement() && !tax.isClass(ws.term()) && tax.isInstance(ws.term(), "Attribute") && !out.contains(ws.term()))
                out.add(ws.term());
        return out;
    }

    private List<String> attributeRelations;

    /**
     * attribute narrowed to its most specific subrelation that fits: the one
     * whose own declared second-argument type is the most specific class of
     * the value, and whose first argument admits the thing. Colors give
     * (color ?C Green), device states (deviceState ?T DeviceOn). Unchanged when
     * no subrelation fits.
     */
    String specificAttributes(String kif) {
        if (!kif.contains("(attribute ")) return kif;
        Object t;
        try { t = KifCompare.parse(kif); } catch (RuntimeException e) { return kif; }
        Map<String, String> varCls = new HashMap<>();
        collectInstances(t, varCls);
        boolean[] changed = {false};
        Object r = narrowAttributes(t, varCls, changed);
        return changed[0] ? KifCompare.str(r) : kif;
    }

    private static void collectInstances(Object t, Map<String, String> out) {
        if (!(t instanceof List<?> l) || l.isEmpty()) return;
        if (l.size() == 3 && "instance".equals(l.get(0)) && l.get(1) instanceof String v && l.get(2) instanceof String c)
            out.putIfAbsent(v, c);
        for (Object x : l) collectInstances(x, out);
    }

    private Object narrowAttributes(Object t, Map<String, String> varCls, boolean[] changed) {
        if (!(t instanceof List<?> l) || l.isEmpty()) return t;
        if (l.size() == 3 && "attribute".equals(l.get(0)) && l.get(1) instanceof String x && l.get(2) instanceof String v) {
            String rel = specificAttributeRelation(x, v, varCls);
            if (rel != null) { changed[0] = true; return List.of(rel, x, v); }
            return t;
        }
        List<Object> out = new ArrayList<>();
        for (Object o : l) out.add(narrowAttributes(o, varCls, changed));
        return out;
    }

    private String specificAttributeRelation(String x, String v, Map<String, String> varCls) {
        if (attributeRelations == null) attributeRelations = new ArrayList<>(tax.subrelationsOf("attribute"));
        String valueCls = v.startsWith("?") ? varCls.get(v) : null;
        if (v.startsWith("?") && valueCls == null) return null;
        if (!v.startsWith("?") && (!tax.isKnown(v) || tax.isClass(v))) return null;
        String best = null, bestDomain = null;
        for (String rel : attributeRelations) {
            String d2 = tax.ownDomain(rel, 2);
            if (d2 == null || d2.equals("Attribute") || !tax.isKnown(d2)) continue;
            boolean fits = v.startsWith("?") ? valueCls.equals(d2) || tax.isSubclass(valueCls, d2) : tax.isInstance(v, d2);
            if (!fits) continue;
            String d1 = tax.domain(rel, 1);
            if (d1 != null && tax.isKnown(d1)) {
                String xc = x.startsWith("?") ? varCls.get(x) : null;
                if (xc != null && tax.isKnown(xc) && !xc.equals(d1) && !tax.isSubclass(xc, d1)) continue;
                if (!x.startsWith("?") && tax.isKnown(x) && !tax.isClass(x) && !tax.isInstance(x, d1)) continue;
            }
            if (best == null || tax.isSubclass(d2, bestDomain)) { best = rel; bestDomain = d2; }
        }
        return best;
    }

    // ------------------------------------------------------------------ definitions: "a saw is a tool", "used to"

    /**
     * "A saw is a tool.": an indefinite subject and an indefinite class noun,
     * a definition of a kind: (subclass Saw HandTool). Both nouns must name
     * classes of things (not roles such as "doctor", which are attributes).
     */
    private Result genericCopula(String[] rt) {
        String text = String.join(" ", rt).replaceAll("\\s*[.!]$", "");
        Matcher m = Pattern.compile("(?i)^(?:a|an)\\s+(.+?)\\s+is\\s+(?:a|an)\\s+([a-z][a-z -]*)$").matcher(text);
        if (!m.matches()) return null;
        String sub = classOfNoun(m.group(1).toLowerCase()), sup = classOfNoun(m.group(2).toLowerCase());
        if (sub == null || sup == null || sub.equals(sup)) return null;
        if (!tax.isKnown(sub) || !tax.isKnown(sup) || !tax.isClass(sub) || !tax.isClass(sup)) return null;
        if (tax.isSubclass(sub, "Attribute") || tax.isSubclass(sup, "Attribute")) return null;
        if (tax.isSubclass(sup, sub)) return null;                       // "an animal is a dog": not a definition
        if (roleNoun(m.group(2).toLowerCase()) || roleNoun(m.group(1).toLowerCase())) return null;   // "a man is a doctor"
        return new Result("(subclass " + sub + " " + sup + ")", 20, List.of());
    }

    /** Does the noun name a role, an attribute of a person ("doctor": Human with the attribute Doctor)? */
    private boolean roleNoun(String noun) {
        List<String> forms = new ArrayList<>(List.of(noun));
        forms.addAll(singulars(noun));
        for (String f : forms)
            for (String t : grammar.lookupTerm(f))
                if (!tax.isClass(t) && tax.isKnown(t) && tax.isInstance(t, "Attribute")) return true;
        return false;
    }

    /** Objects that say nothing about what a thing is used on: "used to cut things". */
    private static final Set<String> VAGUE_OBJECTS = Set.of("things", "thing", "stuff", "something", "anything",
        "objects", "items", "materials", "material");

    /**
     * "A saw is used to cut things." / "Saws are used for cutting wood.": the
     * thing is the instrument of the process, and that is its purpose:
     * (=> (instance ?S Saw) (hasPurpose ?S (exists (?C) (and (instance ?C Cutting) (instrument ?C ?S))))).
     * A definite or named subject gives (hasPurpose X ...) for that one. Only for
     * Objects (hasPurpose's first argument is Physical; a process has no instrument).
     * A vague object ("things") is dropped.
     */
    private Result usedFor(String[] rt) {
        String text = String.join(" ", rt).replaceAll("\\s*[.!]$", "");
        Matcher m = Pattern.compile("(?i)^(.+?)\\s+(?:is|are|was|were)\\s+(?:mainly\\s+|mostly\\s+|often\\s+|usually\\s+)?used\\s+(to|for)\\s+(.+)$")
                           .matcher(text);
        if (!m.matches()) return null;
        String subject = m.group(1), vp = m.group(3);
        List<String> w = new ArrayList<>(Arrays.asList(vp.split("\\s+")));
        String verb = w.remove(0).toLowerCase();
        if (m.group(2).equalsIgnoreCase("for") && !verb.endsWith("ing")) return null;       // "used for wood"
        List<String> lemmas = verbLemmas(verb);
        if (lemmas.isEmpty()) return null;
        while (!w.isEmpty() && VAGUE_OBJECTS.contains(w.get(w.size() - 1).toLowerCase())
               && (w.size() == 1 || DETERMINERS.contains(w.get(w.size() - 2).toLowerCase()) || w.size() == 1))
            w.remove(w.size() - 1);
        if (w.size() == 1 && VAGUE_OBJECTS.contains(w.get(0).toLowerCase())) w.clear();
        if (!w.isEmpty() && DETERMINERS.contains(w.get(w.size() - 1).toLowerCase())) w.remove(w.size() - 1);
        // the subject: a kind ("a saw", "saws") or a particular thing ("the saw", "Excalibur")
        String lowSubj = subject.toLowerCase();
        boolean generic = lowSubj.matches("^(a|an)\\s+.*") || !lowSubj.matches("^(the|this|that|my|your|his|her|its|our|their)\\s+.*")
                          && Character.isLowerCase(subject.charAt(0)) || lowSubj.matches("^[a-z]+s$");
        String noun = lowSubj.replaceFirst("^(a|an)\\s+", "");
        String cls = null;
        Open x = null;
        if (generic) {
            cls = classOfNoun(noun);
            if (cls == null) for (String sg : singulars(noun)) if ((cls = classOfNoun(sg)) != null) break;
        }
        if (cls == null) {
            if (generic && !lowSubj.matches("^(a|an)\\s+.*") && Character.isLowerCase(subject.charAt(0)) && classOfNoun(noun) == null) return null;
            x = nounPhrase(subject);
            if (x == null) return null;
            cls = classOfTerm(x);
            generic = false;
        }
        if (cls == null || !tax.isKnown(cls) || !(cls.equals("Object") || tax.isSubclass(cls, "Object"))) return null;
        String thing = generic ? "?" + Character.toUpperCase(cls.charAt(0)) : x.patient;
        if (thing.equals("?X")) thing = "?OBJ";
        // the process, done by someone with the thing
        String clause = "?SOMEONE " + lemmas.get(0) + (w.isEmpty() ? "" : " " + String.join(" ", w));
        Result r = plainBest(clause);
        if (r == null) return null;
        Open o = open(r.kif);
        String e = varOf(o, this::isProcessClass);
        if (e == null) return null;
        o.vars.remove("?SOMEONE");
        o.conj.removeIf(c -> c.matches("^\\(\\w+ \\S+ \\?SOMEONE\\)$") || c.startsWith("(instance ?SOMEONE "));
        if (o.vars.contains(thing)) { renameApart(o, new HashSet<>(Set.of(thing))); e = varOf(o, this::isProcessClass); }
        o.conj.add("(instrument " + e + " " + thing + ")");
        String purpose = o.closed();
        if (generic)
            return new Result("(=> (instance " + thing + " " + cls + ") (hasPurpose " + thing + " " + purpose + "))", 20, List.of());
        x.conj.add("(hasPurpose " + x.patient + " " + purpose + ")");
        return new Result(x.closed(), 20, List.of());
    }

    /** "on", "off", "open", "closed" as device states. */
    private static final Map<String, String> DEVICE_STATES = Map.of("on", "DeviceOn", "off", "DeviceOff",
        "open", "DeviceOpen", "closed", "DeviceClosed", "switched on", "DeviceOn", "switched off", "DeviceOff",
        "turned on", "DeviceOn", "turned off", "DeviceOff");

    /**
     * "The television is on." -> (deviceState ?T DeviceOn), for a device;
     * "not" negates it. SUMO's device states are DeviceOn, DeviceOff,
     * DeviceOpen and DeviceClosed (On is a position: "on the table").
     */
    private Result deviceState(String[] rt) {
        String text = String.join(" ", rt).replaceAll("\\s*[.!]$", "");
        Matcher m = Pattern.compile("(?i)^(.+?)\\s+(?:is|are|was|were)\\s+(not\\s+)?(on|off|open|closed|switched on|switched off|turned on|turned off)$")
                           .matcher(text);
        if (!m.matches()) return null;
        String state = tax.isKnown(DEVICE_STATES.get(m.group(3).toLowerCase())) ? DEVICE_STATES.get(m.group(3).toLowerCase()) : null;
        if (state == null) return null;
        Open x = nounPhrase(m.group(1));
        if (x == null) return null;
        String cls = classOfTerm(x);
        if (cls == null || !tax.isKnown(cls) || !(cls.equals("Device") || tax.isSubclass(cls, "Device"))) return null;
        String atom = "(deviceState " + x.patient + " " + state + ")";
        x.conj.add(m.group(2) != null ? "(not " + atom + ")" : atom);
        return new Result(x.closed(), 20, List.of());
    }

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
        for (Sem s : sentence(0, toks.length)) {
            aliases = new HashMap<>();
            String kif = nameVariables(resolveAliases(render(s.box, new LinkedHashMap<>(), false, true)));
            Result r = new Result(kif, s.score, dedupe(s.unknown)).withHeads(lastHeads);
            best.merge(kif, r, (a, b) -> a.score >= b.score ? a : b);
        }
        List<Result> out = new ArrayList<>(best.values());
        out.sort(Comparator.comparingDouble((Result r) -> -r.score).thenComparing(r -> r.kif));
        return out.size() > maxResults ? out.subList(0, maxResults) : out;
    }

    /**
     * Words of the sentence (as last parsed) that the lexicon has no entry for
     * at all: no SUMO term or WordNet sense, not a function word, number, name
     * or deictic. A sentence with no reading often has one of these.
     */
    public List<String> unknownWords() {
        List<String> out = new ArrayList<>();
        if (toks == null) return out;
        for (int p = 0; p < toks.length; p++) {
            String w = low[p];
            if (!Character.isLetter(w.charAt(0))) continue;
            if (FUNCTION_WORDS.contains(w) || DETERMINERS.contains(w) || QUANTIFIERS.containsKey(w) || BE.contains(w)
                    || DEICTIC.containsKey(w) || POSSESSIVE.containsKey(w) || CLAUSE_OPENERS.contains(w)) continue;
            if (grammar.firstName(w) != null || knownWord(p)) continue;
            if (!grammar.lookupTerm(singularGuess(w)).isEmpty()) continue;
            if (!grammar.wordNetSenses('n', w).isEmpty()) continue;
            out.add(toks[p]);
        }
        return out;
    }

    /**
     * Fit template arguments to what their slot is:
     * <ul>
     *   <li>a Formula slot filled by a class of processes ("prohibits smoking") gets the formula
     *       that one happens: (exists (?S) (instance ?S Smoking));</li>
     *   <li>a slot for a class (domainSubclass) filled by an indefinite ("prevented an infection")
     *       gets the class itself, and the indefinite's referent is dropped.</li>
     * </ul>
     */
    private Map<Integer, Term> coerceArgs(String rel, Map<Integer, Term> args, List<Ref> refs) {
        Map<Integer, Term> out = null;
        for (Map.Entry<Integer, Term> e : args.entrySet()) {
            int n = e.getKey();
            Term t = e.getValue();
            String dom = tax.domain(rel, n), sub = tax.domainSubclass(rel, n);
            Term repl = null;
            if ("Formula".equals(dom) && t.constant != null && tax.isClass(t.constant) && tax.isSubclass(t.constant, "Process")) {
                String v = "?@nf" + n + t.constant;
                varClass.put(v, t.constant);
                repl = new Term("(exists (" + v + ") (instance " + v + " " + t.constant + "))", t.score, t.unknown,
                                t.refs, null, null);
            } else if (sub != null && t.constant == null && t.varClass != null && t.refs.size() == 1
                       && t.refs.get(0).var.equals(t.kif) && t.refs.get(0).quant == Quant.EXISTS && t.refs.get(0).conds.isEmpty()) {
                refs.remove(t.refs.get(0));
                repl = new Term(t.varClass, t.score, t.unknown, List.of(), t.varClass, null, t.varClass);
            }
            if (repl != null) {
                if (out == null) out = new HashMap<>(args);
                out.put(n, repl);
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

    /**
     * "John wants eggs", "John likes eggs": (wants John BirdEgg) when the object
     * is a bare plural or mass noun (a kind of thing); (wants John ?C) with
     * (instance ?C Automobile) for "a car".
     */
    private List<Result> wantsObject(String sentence, int a, int b, int o, int end) {
        normalize(Tokenizer.tokenize(sentence));
        memo = new HashMap<>();
        varClass = new HashMap<>();
        aliases = new HashMap<>();
        if (end > toks.length) return List.of();
        List<Term> agents = new ArrayList<>(readTerm(a, b, 0));
        agents.sort(Comparator.comparingDouble((Term x) -> -x.score));
        boolean bare = !DETERMINERS.contains(low[o]) && !POSSESSIVE.containsKey(low[o]) && !QUANTIFIERS.containsKey(low[o])
                       && !DEICTIC.containsKey(low[o]) && Character.isLowerCase(toks[o].charAt(0));
        List<Term> objects = new ArrayList<>();
        if (bare) {
            for (Nominal nm : nounClasses(o, end))
                objects.add(new Term(nm.cls, KNOWN + 0.5 * (end - o) + nm.score, List.of(), List.of(), nm.cls, null, nm.cls));
            String phrase = join(o, end);
            for (String sym : grammar.lookupTerm(phrase))
                if (tax.isClass(sym))
                    objects.add(new Term(sym, KNOWN + 0.5 * (end - o) + PRIOR_WEIGHT * grammar.prior(phrase, sym),
                                         List.of(), List.of(), sym, null, sym));
        } else objects.addAll(readTerm(o, end, 0));
        objects.sort(Comparator.comparingDouble((Term x) -> -x.score));
        List<Result> out = new ArrayList<>();
        for (Term ag : agents.subList(0, Math.min(3, agents.size())))
            for (Term ob : objects.subList(0, Math.min(3, objects.size()))) {
                if (!(isA(ag, "CognitiveAgent") || isA(ag, "Human") || ag.varClass == null && ag.constant == null)) continue;
                List<Ref> refs = new ArrayList<>(ag.refs);
                refs.addAll(ob.refs);
                aliases = new HashMap<>();
                Box box = quantify(refs, List.of(new Atom("(wants " + ag.kif + " " + ob.kif + ")")), false);
                String kif = nameVariables(resolveAliases(render(box, new LinkedHashMap<>(), false, true)));
                List<String> unknown = new ArrayList<>(ag.unknown);
                unknown.addAll(ob.unknown);
                out.add(new Result(kif, ag.score + ob.score + 4, dedupe(unknown)));
            }
        return out;
    }

    // ------------------------------------------------------------------ causation with complex sides

    /** A formula opened up: its existential variables and its conjuncts. */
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

        String closed() {
            String body = conj.size() == 1 ? conj.get(0) : "(and " + String.join(" ", conj) + ")";
            return vars.isEmpty() ? body : "(exists (" + String.join(" ", vars) + ") " + body + ")";
        }
    }

    /** Split (exists (?A ?B) (and C1 C2 ...)) into its variables and conjuncts. */
    private static Open open(String kif) {
        Open o = new Open();
        Object t = KifCompare.parse(kif);
        if (t instanceof List<?> l && l.size() == 3 && "exists".equals(l.get(0)) && l.get(1) instanceof List<?> vs) {
            for (Object v : vs) o.vars.add((String) v);
            t = l.get(2);
        }
        if (t instanceof List<?> l && !l.isEmpty() && "and".equals(l.get(0)))
            for (Object c : l.subList(1, l.size())) o.conj.add(KifCompare.str(c));
        else o.conj.add(KifCompare.str(t));
        return o;
    }

    /** The variable declared (instance ?V C) with C satisfying the test, or null. */
    private String varOf(Open o, java.util.function.Predicate<String> classTest) {
        for (String c : o.conj) {
            Matcher m = Pattern.compile("^\\(instance (\\?\\w+) (\\w+)\\)$").matcher(c);
            if (m.matches() && o.vars.contains(m.group(1)) && classTest.test(m.group(2))) return m.group(1);
        }
        return null;
    }

    private String classOf(Open o, String var) {
        for (String c : o.conj) {
            Matcher m = Pattern.compile("^\\(instance " + Pattern.quote(var) + " (\\w+)\\)$").matcher(c);
            if (m.matches()) return m.group(1);
        }
        return null;
    }

    private static void renameVar(Open o, String from, String to) {
        Pattern p = Pattern.compile(Pattern.quote(from) + "(?![\\w-])");
        o.conj.replaceAll(c -> p.matcher(c).replaceAll(Matcher.quoteReplacement(to)));
        o.vars.replaceAll(v -> v.equals(from) ? to : v);
        if (from.equals(o.event)) o.event = to;
        if (from.equals(o.patient)) o.patient = to;
    }

    /** Rename o's variables that clash with names already used. */
    private static void renameApart(Open o, Set<String> used) {
        for (String v : new ArrayList<>(o.vars)) {
            if (!used.contains(v)) { used.add(v); continue; }
            String w;
            int k = 2;
            do { w = v.replaceAll("\\d+$", "") + k++; } while (used.contains(w) || o.vars.contains(w));
            renameVar(o, v, w);
            used.add(w);
        }
    }

    /** Parse a sentence plainly (no modal analysis), best reading or null. */
    private Result plainBest(String text) {
        innerDepth++;
        try {
            List<Result> rs = parsePlain(text);
            for (Result r : rs) if (Simplifier.invented(r).isEmpty()) return r;    // new names are fine
            return null;
        } finally {
            innerDepth--;
        }
    }

    /** A noun phrase as conjuncts and the term that names it, via the carrier "?Q owns NP". */
    private Open nounPhrase(String np) {
        Result r = plainBest("?Q owns " + np);
        if (r == null) return null;
        Open o = open(r.kif);
        String term = null;
        for (Iterator<String> it = o.conj.iterator(); it.hasNext(); ) {
            String c = it.next();
            Matcher m = Pattern.compile("^\\(possesses \\?Q (\\S+)\\)$").matcher(c);
            if (m.matches()) { term = m.group(1); it.remove(); }
        }
        if (term == null) return null;
        o.patient = term;              // reused here for "the thing the phrase names"
        o.score = r.score;
        return o;
    }

    private static final Pattern TEMPERATURE = Pattern.compile(
        "\\bto\\s+(\\d+(?:\\.\\d+)?)\\s*(?:°|º|\\?|\\uFFFD|degrees?\\s*)?\\s*(F|C|K|Fahrenheit|Celsius|Kelvin)\\b(?:\\s+degrees?)?",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern LOCATION = Pattern.compile("\\b(?:while\\s+)?in\\s+([A-Z][\\w.]*(?:\\s+[A-Z][\\w.]*)*)");

    /** The causing side. */
    private Open causeSide(String[] w) {
        if (w.length == 0) return null;
        String first = w[0].toLowerCase();
        // a gerund clause: "Heating the water while in Denver to 203°F"
        if (first.endsWith("ing") && !verbLemmas(first).isEmpty() && w.length > 1) {
            String rest = String.join(" ", Arrays.copyOfRange(w, 1, w.length));
            String[] temp = null;
            Matcher tm = TEMPERATURE.matcher(rest);
            if (tm.find()) {
                String u = tm.group(2).toUpperCase();
                temp = new String[]{tm.group(1), u.startsWith("F") ? "FahrenheitDegree" : u.startsWith("C") ? "CelsiusDegree" : "KelvinDegree"};
                rest = (rest.substring(0, tm.start()) + rest.substring(tm.end())).trim();
            }
            String location = null;
            Matcher lm = LOCATION.matcher(rest);
            if (lm.find()) {
                location = lm.group(1);
                rest = (rest.substring(0, lm.start()) + rest.substring(lm.end())).replaceAll("\\s+", " ").trim();
            }
            Result r = plainBest("?SOMEONE " + verbLemmas(first).get(0) + " " + rest);
            if (r == null) return null;
            Open o = open(r.kif);
            o.conj.removeIf(c -> c.contains("?SOMEONE"));          // the agent is not mentioned
            o.event = varOf(o, this::isProcessClass);
            if (o.event == null) return null;
            for (String c : o.conj) {
                Matcher pm = Pattern.compile("^\\(patient " + Pattern.quote(o.event) + " (\\?\\w+)\\)$").matcher(c);
                if (pm.matches()) o.patient = pm.group(1);
            }
            o.patientText = rest.replaceAll("^(.*?\\b(?:the|a|an|my|some)\\s+\\w+).*$", "$1");
            if (location != null) {
                String loc = locationTerm(location);
                if (loc != null) o.conj.add("(eventLocated " + o.event + " " + loc + ")");
            }
            if (temp != null && o.patient != null)
                o.conj.add("(holdsDuring (EndFn (WhenFn " + o.event + ")) (measure " + o.patient
                           + " (MeasureFn " + temp[0] + " " + temp[1] + ")))");
            o.score = r.score + 2;
            return o;
        }
        String phrase = String.join(" ", w);
        // a condition: "high blood pressure" (an attribute such as a disease)
        for (String sym : grammar.lookupTerm(phrase.toLowerCase().replaceAll("^(the|a|an)\\s+", "")))
            if (!tax.isClass(sym) && tax.isInstance(sym, "Attribute")) {
                Open o = new Open();
                o.generic = true;
                o.bearer = "?X";
                o.conj.add("(attribute ?X " + sym + ")");
                o.score = KNOWN + 0.5 * w.length + 2;
                return o;
            }
        // a thing, maybe described by a participle: "the broken pipe" -> a breaking of a pipe
        List<String> words = new ArrayList<>(Arrays.asList(w));
        String participleClass = null;
        for (int i = 0; i < words.size() - 1; i++) {
            String lw = words.get(i).toLowerCase();
            if (!(lw.endsWith("en") || lw.endsWith("ed"))) continue;
            String pc = processOfVerb(lw);
            if (pc != null) { participleClass = pc; words.remove(i); break; }
        }
        Open o = nounPhrase(String.join(" ", words));
        if (o == null) return null;
        String thing = o.patient;
        o.patient = null;
        if (participleClass != null) {
            o.vars.add("?BR");
            o.conj.add("(instance ?BR " + participleClass + ")");
            o.conj.add("(patient ?BR " + thing + ")");
            o.event = "?BR";
        } else if (thing.startsWith("?") && isProcessClass(String.valueOf(classOf(o, thing)))) {
            o.event = thing;
        } else {
            o.vars.add("?INV");
            o.conj.add("(instance ?INV Process)");
            o.conj.add("(involvedInEvent ?INV " + thing + ")");
            o.event = "?INV";
        }
        return o;
    }

    /** The caused side, given the cause (for "it", and for the bearer of a condition). */
    private Open effectSide(String[] w, Open cause) {
        // "it to boil", "the water to boil": the clause NP VP
        for (int t = 1; t < w.length - 1; t++) {
            if (!w[t].equalsIgnoreCase("to") || verbLemmas(w[t + 1].toLowerCase()).isEmpty()) continue;
            String np = String.join(" ", Arrays.copyOfRange(w, 0, t));
            boolean pronoun = np.matches("(?i)it|them|this|that");
            if (pronoun && (cause.patientText == null || cause.patient == null)) return null;
            Result r = plainBest((pronoun ? cause.patientText : np) + " "
                                 + String.join(" ", Arrays.copyOfRange(w, t + 1, w.length)));
            if (r == null) return null;
            Open o = open(r.kif);
            o.event = varOf(o, this::isProcessClass);
            if (o.event == null) return null;
            if (pronoun) {                          // "it" is the thing the cause acted on
                String cls = classOf(cause, cause.patient);
                String same = cls == null ? null : varOf(o, c -> c.equals(cls));
                if (same != null) {
                    o.conj.removeIf(c -> c.equals("(instance " + same + " " + cls + ")"));
                    o.vars.remove(same);
                    renameVar(o, same, cause.patient);
                }
            }
            o.score = r.score;
            return o;
        }
        // a nominal event: "water damage to the house"
        int pp = w.length;
        for (int i = 1; i < w.length; i++)
            if (Set.of("to", "of", "on").contains(w[i].toLowerCase())) { pp = i; break; }
        int start = 0;
        while (start < pp && (DETERMINERS.contains(w[start].toLowerCase()) || QUANTIFIERS.containsKey(w[start].toLowerCase()))) start++;
        if (start < pp) {
            String head = w[pp - 1].toLowerCase();
            String pc = processOfNoun(head);
            if (pc != null) {
                Open o = new Open();
                o.vars.add("?EV");
                o.conj.add("(instance ?EV " + pc + ")");
                o.event = "?EV";
                for (int i = start; i < pp - 1; i++) {              // "water" damage: what does it
                    String mc = classOfNoun(w[i].toLowerCase());
                    if (mc == null) continue;
                    String mv = "?M" + i;
                    o.vars.add(mv);
                    o.conj.add("(instance " + mv + " " + mc + ")");
                    o.conj.add("(instrument ?EV " + mv + ")");
                }
                if (pp < w.length - 1) {                           // "to the house": what it acts on
                    Open np = nounPhrase(String.join(" ", Arrays.copyOfRange(w, pp + 1, w.length)));
                    if (np == null) return null;
                    String thing = np.patient;
                    o.vars.addAll(np.vars);
                    o.conj.addAll(np.conj);
                    o.conj.add("(patient ?EV " + thing + ")");
                }
                o.score = KNOWN + 0.5 * w.length;
                return o;
            }
        }
        // a kind of process caused in whoever has the condition: "strokes"
        if (cause.generic) {
            Open o = nounPhrase(String.join(" ", w));
            if (o == null || !o.patient.startsWith("?") || !isProcessClass(String.valueOf(classOf(o, o.patient)))) return null;
            o.event = o.patient;
            String cls = classOf(o, o.event);
            String role = tax.isSubclass(cls, "PathologicProcess") || tax.isSubclass(cls, "PsychologicalProcess")
                          ? "experiencer" : "patient";
            o.conj.add("(" + role + " " + o.event + " " + cause.bearer + ")");
            return o;
        }
        return null;
    }

    /** "SUBJ caused OBJ" with a gerund clause, a condition, a thing or a nominal on either side. */
    private Result causal(String[] subj, String[] obj) {
        Open cause, effect;
        try {
            cause = causeSide(subj);
            if (cause == null) return null;
            effect = effectSide(obj, cause);
            if (effect == null) return null;
        } catch (RuntimeException e) {
            return null;
        }
        if (cause.generic) {                  // the condition's bearer undergoes the caused process
            String cls = classOf(effect, effect.event);
            boolean linked = effect.conj.stream().anyMatch(c -> c.contains(cause.bearer));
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

    /** The process class a verb form names (its exact WordNet mapping if it has one): "broken" -> Breaking. */
    private String processOfVerb(String form) {
        String best = null;
        double bp = -1;
        for (String lemma : verbLemmas(form))
            for (Grammar.WnSense ws : grammar.wordNetSenses('v', lemma)) {
                if (!isProcessClass(ws.term())) continue;
                double p = ws.prior() * (ws.mark() == '=' ? 4 : 1);
                if (p > bp) { bp = p; best = ws.term(); }
            }
        return best;
    }

    /** The process class a noun names, if any: "damage" -> Damaging. */
    private String processOfNoun(String noun) {
        String best = null;
        double bp = -1;
        // when the noun's most likely sense is not a process ("damage": an attribute), the process
        // it names is the one the verb names ("damage" -> Damaging); otherwise its own ("strokes" -> Stroke)
        String top = null;
        double tp = -1;
        for (String form : new LinkedHashSet<>(List.of(noun, singularGuess(noun))))
            for (String sym : grammar.lookupTerm(form))
                if (grammar.prior(form, sym) > tp) { tp = grammar.prior(form, sym); top = sym; }
        String verbal = top != null && !isProcessClass(top) ? processOfVerb(noun) : null;
        if (verbal != null)
            for (String form : new LinkedHashSet<>(List.of(noun, singularGuess(noun))))
                if (grammar.lookupTerm(form).contains(verbal)) return verbal;
        for (String form : new LinkedHashSet<>(List.of(noun, singularGuess(noun))))
            for (String sym : grammar.lookupTerm(form))
                if (isProcessClass(sym) && grammar.prior(form, sym) > bp) { bp = grammar.prior(form, sym); best = sym; }
        return best;
    }

    /** The most likely class a noun names: "water" -> Water. */
    private String classOfNoun(String noun) {
        String best = null;
        double bp = -1;
        String named = Character.toUpperCase(noun.charAt(0)) + noun.substring(1);
        for (String sym : grammar.lookupTerm(noun)) {
            if (!tax.isClass(sym)) continue;
            double p = grammar.prior(noun, sym) + (sym.equals(named) ? 0.5 : 0)          // "water" -> Water
                       + (sym.toLowerCase().startsWith(noun.replace(" ", "")) ? 0.5 : 0); // "christmas" -> ChristmasDay
            if (p > bp) { bp = p; best = sym; }
        }
        return best;
    }

    /** A place name: a SUMO constant ("Denver" -> DenverColorado), else a named individual. */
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

    private static String[] gradableOf(String adj) {
        for (String[] g : GRADABLE) if (g[0].equals(adj)) return g;
        return null;
    }

    /** The measured relation for an adjective, given the kind of thing: SIZE is diameter for heavenly bodies. */
    private String measureRelation(String[] g, String cls) {
        if (!g[1].equals("SIZE")) return g[1];
        return cls != null && tax.isKnown(cls) && tax.isSubclass(cls, "AstronomicalBody") ? "diameter" : "measure";
    }

    /** The class a term is known to be an instance of. */
    private String classOfTerm(Open np) {
        if (np.patient.startsWith("?")) return classOf(np, np.patient);
        for (String c : np.conj)
            if (c.startsWith("(instance " + np.patient + " ") && c.endsWith(")"))
                return c.substring(("(instance " + np.patient + " ").length(), c.length() - 1);
        Set<String> cs = tax.classesOf(np.patient);
        return cs.isEmpty() ? null : cs.iterator().next();
    }

    /**
     * "X is a small N": X is likely smaller than an N in general;
     * "X is (very) tall": likely taller than others of its kind (people: of the same sex, grown);
     * "X was expensive": more than others of its kind;
     * "X is taller than Y": both measured, in the same unit, compared;
     * "X is six feet tall": (height X (MeasureFn 6 FootLength)).
     */
    private Result gradable(String[] rt) {
        int be = -1;
        for (int k = 1; k < rt.length - 1; k++) if (BE_FORMS.contains(rt[k].toLowerCase())) { be = k; break; }
        if (be < 0) return null;
        String[] rest = Arrays.copyOfRange(rt, be + 1, rt.length);
        List<String> lw = new ArrayList<>();
        for (String r : rest) lw.add(r.toLowerCase());
        while (!lw.isEmpty() && (lw.get(0).equals("very") || lw.get(0).equals("quite") || lw.get(0).equals("extremely"))) lw.remove(0);
        if (lw.isEmpty()) return null;
        String subject = String.join(" ", Arrays.copyOfRange(rt, 0, be));
        Open namedHead = namedWithHead(subject);
        // comparative
        if (lw.size() >= 3 && COMPARATIVES.containsKey(lw.get(0)) && lw.get(1).equals("than")) {
            String[] g = gradableOf(COMPARATIVES.get(lw.get(0)));
            Open x = nounPhrase(subject), y = nounPhrase(String.join(" ", Arrays.copyOfRange(rest, rest.length - (lw.size() - 2), rest.length)));
            if (x == null || y == null) return null;
            if (g[1].equals("SIZE")) {                      // SUMO's own relations: (larger X Y), (smaller X Y)
                renameApart(y, new HashSet<>(x.vars));
                Open all = merge(x, y);
                all.conj.add("(" + (g[2].equals("+") ? "larger " : "smaller ") + x.patient + " " + y.patient + ")");
                return new Result(all.closed(), 20, List.of());
            }
            String rel = measureRelation(g, classOfTerm(x));
            renameApart(y, new HashSet<>(x.vars));
            Open all = merge(x, y);
            all.conj.add("(" + rel + " " + x.patient + " (MeasureFn ?N1 ?U))");
            all.conj.add("(" + rel + " " + y.patient + " (MeasureFn ?N2 ?U))");
            all.conj.add(g[2].equals("+") ? "(greaterThan ?N1 ?N2)" : "(greaterThan ?N2 ?N1)");
            all.vars.addAll(List.of("?N1", "?N2", "?U"));
            return new Result(all.closed(), 20, List.of());
        }
        // measured: "six feet tall"
        if (lw.size() == 3 && UNITS.containsKey(lw.get(1)) && gradableOf(lw.get(2)) != null) {
            String num = lw.get(0).matches("\\d+(\\.\\d+)?") ? lw.get(0)
                       : NUMBER_WORDS.contains(lw.get(0)) ? String.valueOf(NUMBER_WORDS.indexOf(lw.get(0))) : null;
            if (num == null) return null;
            Open x = nounPhrase(subject);
            if (x == null) return null;
            String rel = measureRelation(gradableOf(lw.get(2)), classOfTerm(x));
            x.conj.add("(" + rel + " " + x.patient + " (MeasureFn " + num + " " + UNITS.get(lw.get(1)) + "))");
            return new Result(x.closed(), 20, List.of());
        }
        // "a small asteroid": compared with the class
        if (lw.size() >= 3 && (lw.get(0).equals("a") || lw.get(0).equals("an")) && gradableOf(lw.get(1)) != null) {
            String[] g = gradableOf(lw.get(1));
            String noun = String.join(" ", lw.subList(2, lw.size()));
            String cls = classOfNoun(singularGuess(noun).isEmpty() ? noun : noun);
            if (cls == null) cls = classOfNoun(noun);
            if (cls == null) return null;
            Open x = nounPhrase(subject);
            if (x == null) return null;
            String rel = measureRelation(g, cls);
            String rule = "(=> (and (" + rel + " " + x.patient + " (MeasureFn ?D1 ?U)) (instance ?A " + cls + ") (" + rel
                          + " ?A (MeasureFn ?D2 ?U))) (modalAttribute " + (g[2].equals("-") ? "(greaterThan ?D2 ?D1)" : "(greaterThan ?D1 ?D2)")
                          + " Likely))";
            if (!x.patient.startsWith("?") || !x.conj.contains("(instance " + x.patient + " " + cls + ")"))
                x.conj.add("(instance " + x.patient + " " + cls + ")");          // XJ6 is an asteroid
            x.conj.add(rule);
            return new Result(x.closed(), 20, List.of());
        }
        // "very tall", "expensive": compared with others of its kind
        if (lw.size() == 1 && gradableOf(lw.get(0)) != null) {
            String[] g = gradableOf(lw.get(0));
            Open x = namedHead != null ? namedHead : nounPhrase(subject);
            if (x == null) return null;
            String cls = classOfTerm(x);
            if (cls == null) return null;
            String rel = measureRelation(g, cls);
            List<String> kind = new ArrayList<>(List.of("(instance ?Y " + cls + ")"));
            boolean person = tax.isKnown(cls) && tax.isSubclass(cls, "Human");
            if (person) {
                kind.add("(attribute ?Y FullyFormed)");
                String name = null;
                for (String c : x.conj) {
                    Matcher nm = Pattern.compile("^\\(names \"([^\" ]+)").matcher(c);
                    if (nm.find()) name = nm.group(1);
                }
                String gd = name == null ? null : grammar.gender(name.toLowerCase());
                if (gd != null) kind.add("(attribute ?Y " + (gd.equals("F") ? "Female" : "Male") + ")");
            }
            String cmp = g[2].equals("+") ? "(greaterThan ?V1 ?V2)" : "(greaterThan ?V2 ?V1)";
            String rule = "(=> (and (" + rel + " " + x.patient + " ?V1) " + String.join(" ", kind) + " (" + rel + " ?Y ?V2)) "
                          + (person ? "(modalAttribute " + cmp + " Likely)" : cmp) + ")";
            x.conj.add(rule);
            return new Result(x.closed(), 20, List.of());
        }
        return null;
    }

    /**
     * "the Mars Pathfinder mission": a named individual (MarsPathfinderMission)
     * of the head noun's kind, a process if the noun names one.
     */
    private Open namedWithHead(String subject) {
        Matcher m = Pattern.compile("^(?:[Tt]he\\s+)?((?!The\\s)(?:[A-Z][\\w-]*\\s+)+)([a-z]+)$").matcher(subject.trim());
        if (!m.matches()) return null;
        String head = m.group(2);
        String cls = processOfNoun(head);
        if (cls == null) cls = classOfNoun(head);
        if (cls == null) return null;
        String name = m.group(1).trim() + " " + head;
        StringBuilder sym = new StringBuilder();
        for (String w : name.split("\\s+")) sym.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1).replace("-", ""));
        Open o = new Open();
        o.patient = sym.toString();
        o.conj.add("(instance " + o.patient + " " + cls + ")");
        o.conj.add("(names \"" + m.group(1).trim() + "\" " + o.patient + ")");
        return o;
    }

    private static Open merge(Open a, Open b) {
        Open all = new Open();
        all.vars.addAll(a.vars);
        for (String v : b.vars) if (!all.vars.contains(v)) all.vars.add(v);
        all.conj.addAll(a.conj);
        for (String c : b.conj) if (!all.conj.contains(c)) all.conj.add(c);
        return all;
    }

    /** "X is neither A nor B": (and (not (attribute X A)) (not (attribute X B))). */
    private Result neitherNor(String[] rt) {
        String text = String.join(" ", rt).replaceAll("[.!]$", "");
        Matcher m = Pattern.compile("(?i)^(.+?)\\s+(?:is|are|was|were)\\s+neither\\s+(\\w+)\\s+nor\\s+(\\w+)$").matcher(text);
        if (!m.matches()) return null;
        Open x = nounPhrase(m.group(1));
        if (x == null) return null;
        for (String adj : new String[]{m.group(2).toLowerCase(), m.group(3).toLowerCase()}) {
            String attr = null;
            for (Grammar.WnSense ws : grammar.wordNetSenses('a', adj))
                if (!tax.isClass(ws.term()) && tax.isInstance(ws.term(), "Attribute")) { attr = ws.term(); break; }
            if (attr == null) return null;
            x.conj.add("(not (attribute " + x.patient + " " + attr + "))");
        }
        return new Result(x.closed(), 20, List.of());
    }

    /**
     * "Felix bought too many onions": a collection of onions was bought, and
     * someone wanted Felix to have fewer of them instead.
     */
    private Result tooMany(String[] rt) {
        for (int k = 1; k < rt.length - 2; k++) {
            if (!(rt[k].equalsIgnoreCase("too") && rt[k + 1].equalsIgnoreCase("many"))) continue;
            String noun = String.join(" ", Arrays.copyOfRange(rt, k + 2, rt.length)).toLowerCase().replaceAll("[.!]$", "");
            String cls = classOfNoun(singularGuess(noun));
            if (cls == null) cls = classOfNoun(noun);
            if (cls == null) return null;
            List<String> words = new ArrayList<>(Arrays.asList(rt));
            words.remove(k + 1); words.remove(k);
            Result r = plainBest(String.join(" ", words));
            if (r == null) return null;
            Open o = open(r.kif);
            String owner = subjectTerm(o);
            if (owner == null) return null;
            String item = null;
            for (String c : o.conj) {
                Matcher m = Pattern.compile("^\\(instance (\\?\\S+) (\\S+)\\)$").matcher(c);
                if (m.matches() && !m.group(1).equals(owner) && tax.isKnown(m.group(2))
                    && (m.group(2).equals(cls) || tax.isSubclass(m.group(2), cls) || tax.isSubclass(cls, m.group(2)))) {
                    item = m.group(1); cls = m.group(2); o.conj.remove(c); break;
                }
            }
            if (item == null) return null;
            final String it = item;
            o.vars.remove(it);
            o.conj.replaceAll(c -> c.replaceAll(Pattern.quote(it) + "(?=[\\s)])", "?C"));
            o.vars.addAll(List.of("?C", "?N", "?A"));
            o.conj.add("(instance ?C Collection)");
            o.conj.add("(memberCount ?C ?N)");
            o.conj.add("(memberType ?C " + cls + ")");
            o.conj.add("(desires ?A (exists (?C2 ?N2) (and (instance ?C2 Collection) (not (possesses " + owner + " ?C)) (possesses "
                       + owner + " ?C2) (memberCount ?C2 ?N2) (memberType ?C2 " + cls + ") (greaterThan ?N ?N2))))");
            return new Result(o.closed(), r.score + 5, r.unknownTerms);
        }
        return null;
    }

    /** The agent (or other first role filler) of the clause's event. */
    private String subjectTerm(Open o) {
        String e = varOf(o, this::isProcessClass);
        if (e == null) return null;
        for (String c : o.conj) {
            Matcher m = Pattern.compile("^\\((agent|experiencer) " + Pattern.quote(e) + " (\\S+)\\)$").matcher(c);
            if (m.matches()) return m.group(2);
        }
        return null;
    }

    /**
     * "He only sees her at Christmas and Easter": there is no such event at any
     * other time: (not (exists (...) (and EVENT (not (during (WhenFn ?E) ?C)) (not (during (WhenFn ?E) ?E2))))).
     */
    private Result onlyAt(String[] rt) {
        int only = -1, at = -1;
        for (int k = 0; k < rt.length; k++) {
            if (rt[k].equalsIgnoreCase("only") && only < 0) only = k;
            if (only >= 0 && k > only && (rt[k].equalsIgnoreCase("at") || rt[k].equalsIgnoreCase("on"))) { at = k; }
        }
        if (only < 1 || at < 0 || at >= rt.length - 1) return null;
        List<String> clause = new ArrayList<>(Arrays.asList(rt).subList(0, at));
        clause.remove(only);
        Result r = plainBest(String.join(" ", clause));
        if (r == null) return null;
        Open o = open(r.kif);
        String e = varOf(o, this::isProcessClass);
        if (e == null) return null;
        String times = String.join(" ", Arrays.copyOfRange(rt, at + 1, rt.length)).replaceAll("[.!]$", "");
        int n = 0;
        for (String t : times.split("\\s*(?:,|\\band\\b|\\bor\\b)\\s*")) {
            if (t.isBlank()) continue;
            String cls = classOfNoun(t.trim().toLowerCase());
            if (cls == null) return null;
            String v = "?OCC" + (++n);
            o.vars.add(v);
            o.conj.add("(instance " + v + " " + cls + ")");
            o.conj.add("(not (during (WhenFn " + e + ") " + v + "))");
        }
        return new Result("(not " + o.closed() + ")", r.score + 5, r.unknownTerms);
    }

    // ------------------------------------------------------------------ because of, purposes

    /**
     * "He died because of the cold": the cause is a condition of the person
     * (FeelingCold: (causesProposition (attribute ?P FeelingCold) (experiencer ?D ?P))),
     * an attribute such as a disease, or a process that causes the event.
     */
    private List<Result> becauseOf(String[] rt) {
        List<Result> out = new ArrayList<>();
        for (int b = 1; b < rt.length - 2; b++) {
            if (!(rt[b].equalsIgnoreCase("because") && rt[b + 1].equalsIgnoreCase("of"))) continue;
            Result r = plainBest(String.join(" ", Arrays.copyOfRange(rt, 0, b)));
            if (r == null) return out;
            String np = String.join(" ", Arrays.copyOfRange(rt, b + 2, rt.length)).replaceAll("[.!]$", "")
                              .replaceAll("(?i)^(the|a|an|his|her|their)\\s+", "");
            Open o = open(r.kif);
            String e = varOf(o, this::isProcessClass);
            if (e == null) return out;
            String roleAtom = null, who = null;
            for (String c : o.conj) {
                Matcher m = Pattern.compile("^\\((agent|experiencer|patient) " + Pattern.quote(e) + " (\\S+)\\)$").matcher(c);
                if (m.matches()) { roleAtom = c; who = m.group(2); break; }
            }
            String word = np.toLowerCase();
            String feeling = "Feeling" + Character.toUpperCase(word.charAt(0)) + word.substring(1);
            List<String> conditions = new ArrayList<>();
            if (tax.isKnown(feeling)) conditions.add(feeling);
            for (String sym : grammar.lookupTerm(word))
                if (!tax.isClass(sym) && tax.isInstance(sym, "Attribute") && !conditions.contains(sym)) conditions.add(sym);
            double score = r.score + 6;
            if (roleAtom != null)
                for (String cond : conditions) {
                    Open x = open(r.kif);
                    x.conj.remove(roleAtom);
                    x.conj.add("(causesProposition (attribute " + who + " " + cond + ") " + roleAtom + ")");
                    out.add(new Result(x.closed(), score--, r.unknownTerms));
                }
            for (String sym : grammar.lookupTerm(word))
                if (isProcessClass(sym)) {
                    Open x = open(r.kif);
                    x.vars.add("?CAUSE");
                    x.conj.add("(instance ?CAUSE " + sym + ")");
                    x.conj.add("(causes ?CAUSE " + e + ")");
                    out.add(new Result(x.closed(), score - 1, r.unknownTerms));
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

    /**
     * "He did it to save himself": the event has a purpose for its agent,
     * (hasPurposeForAgent ?P (not (attribute ?HE Dead)) ?HE) in SUMO's argument order
     * (hasPurposeForAgent THING FORMULA AGENT) is written (hasPurposeForAgent ?P ?HE F)? No: SUMO's
     * domains are 1 Physical, 2 AutonomousAgent, 3 Formula, so it is (hasPurposeForAgent ?P ?HE F).
     */
    private Result purpose(String[] rt) {
        for (int t = 2; t < rt.length - 1; t++) {
            if (!rt[t].equalsIgnoreCase("to")) continue;
            String verb = rt[t + 1].toLowerCase();
            if (verbLemmas(verb).isEmpty()) continue;
            String[] main = Arrays.copyOfRange(rt, 0, t);
            boolean complement = false;                     // "allows John to drive": an infinitive complement, not a purpose
            for (String w : main) for (String l : verbLemmas(w.toLowerCase())) complement |= INFINITIVE_VERBS.contains(l);
            if (complement || BE_FORMS.contains(main[main.length - 1].toLowerCase())) continue;
            String mainText = String.join(" ", main);
            Open o;
            double score;
            // "did it": some process the subject carries out
            Matcher did = Pattern.compile("(?i)^(.+?)\\s+(?:did|does|do)\\s+(?:it|that|this|so)$").matcher(mainText);
            if (did.matches()) {
                o = nounPhrase(did.group(1));
                if (o == null) return null;
                String who = o.patient;
                o.vars.add("?ACT");
                o.conj.add("(instance ?ACT Process)");
                o.conj.add("(agent ?ACT " + who + ")");
                o.event = "?ACT";
                o.patient = who;
                score = o.score + 4;
            } else {
                Result r = plainBest(mainText);
                if (r == null) return null;
                o = open(r.kif);
                o.event = varOf(o, this::isProcessClass);
                o.patient = subjectTerm(o);
                if (o.event == null || o.patient == null) return null;
                score = r.score + 4;
            }
            String agent = o.patient;
            String lemma = verbLemmas(verb).get(0);
            String[] vp = Arrays.copyOfRange(rt, t + 1, rt.length);
            String formula;
            if (RESULT_STATES.containsKey(lemma) && vp.length >= 2) {
                String objText = String.join(" ", Arrays.copyOfRange(vp, 1, vp.length)).replaceAll("[.!]$", "");
                String obj = objText.matches("(?i)himself|herself|themselves|myself|yourself|itself") ? agent : null;
                if (obj == null) {
                    Open on = nounPhrase(objText);
                    if (on == null || !on.vars.isEmpty()) return null;
                    obj = on.patient;
                }
                formula = RESULT_STATES.get(lemma).replace("%O", obj);
            } else {
                String subj = agent.startsWith("?") ? agent : agent;
                Result f = plainBest(subj + " " + String.join(" ", vp));
                if (f == null) return null;
                Open fo = open(f.kif);
                fo.vars.remove(agent);
                fo.conj.removeIf(c -> c.startsWith("(instance " + agent + " "));
                formula = fo.closed();
            }
            o.conj.add("(hasPurposeForAgent " + o.event + " " + agent + " " + formula + ")");
            return new Result(o.closed(), score, List.of());
        }
        return null;
    }

    // ------------------------------------------------------------------ weather, passive, event order

    private static final Pattern WEATHER = Pattern.compile("(?i)^it\\s*(?:'s|’s|\\s+is|\\s+was)\\s+(\\w+)(?:\\s+(today|now|tonight|yesterday))?\\s*[.!]?$");

    /** "It's cold today": (holdsDuring Now (attribute ?HERE ColdTemperature)). */
    private Result weather(String[] rt) {
        Matcher m = WEATHER.matcher(String.join(" ", rt).replace(" 's", "'s"));
        if (!m.matches()) return null;
        String adj = m.group(1).toLowerCase(), when = m.group(2) == null ? "" : m.group(2).toLowerCase();
        String attr = null;
        for (Grammar.WnSense ws : grammar.wordNetSenses('a', adj))
            if (!tax.isClass(ws.term()) && (tax.isInstance(ws.term(), "TemperatureAttribute") || tax.isInstance(ws.term(), "WeatherAttribute")))
                { attr = ws.term(); break; }
        if (attr == null) return null;
        return situated(rt, "here", attr, when, 3);
    }

    /** The other reading of "It's cold": the speaker feels cold (FeelingCold), if SUMO has such a feeling. */
    private Result feeling(String[] rt) {
        Matcher m = WEATHER.matcher(String.join(" ", rt).replace(" 's", "'s"));
        if (!m.matches()) return null;
        String adj = m.group(1).toLowerCase(), when = m.group(2) == null ? "" : m.group(2).toLowerCase();
        String f = "Feeling" + Character.toUpperCase(adj.charAt(0)) + adj.substring(1);
        if (!tax.isKnown(f)) return null;
        return situated(rt, "i", f, when, 2);
    }

    private Result situated(String[] rt, String who, String attr, String when, double bonus) {
        boolean past = String.join(" ", rt).toLowerCase().matches(".*\\bwas\\b.*") || when.equals("yesterday");
        Ref r = deictic(who);
        String atom = "(attribute " + r.var + " " + attr + ")";
        String kif;
        aliases = new HashMap<>();
        if (past) {
            String body = "(exists (?T) (and (instance ?T " + (when.equals("yesterday") ? "Day" : "TimeInterval") + ") "
                          + (when.equals("yesterday") ? "(exists (?D) (and (instance ?D Day) (during Now ?D) (meetsTemporally ?T ?D)))"
                                                      : "(earlier ?T Now)") + " (holdsDuring ?T " + atom + ")))";
            kif = nameVariables(render(quantify(List.of(r), List.of(new Atom(body)), false), new LinkedHashMap<>(), false, true));
        } else {
            String body = !when.isEmpty() || tenseMode != TenseMode.IGNORE ? "(holdsDuring Now " + atom + ")" : atom;
            kif = nameVariables(render(quantify(List.of(r), List.of(new Atom(body)), false), new LinkedHashMap<>(), false, true));
        }
        return new Result(kif, 10 + bonus, List.of());
    }

    private static final Set<String> BE_FORMS = Set.of("is", "are", "was", "were", "am", "be", "been");

    /**
     * The passive: "X was VERBed [by Y] ..." is read as the active "Y VERBed X ...",
     * with the agent left out when there is no "by".
     */
    private Result passive(String[] rt) {
        for (int m = 1; m < rt.length - 1; m++) {
            if (!BE_FORMS.contains(rt[m].toLowerCase())) continue;
            String part = rt[m + 1].toLowerCase();
            if (part.endsWith("ing") || !(part.endsWith("ed") || part.endsWith("en") || part.endsWith("t") || part.endsWith("n")))
                return null;
            List<String> lemmas = verbLemmas(part);
            if (lemmas.isEmpty() || PASSIVE_DEONTIC.containsKey(part)) return null;
            // a template that uses the participle as one of its words ("is located") reads the sentence itself
            normalize(Tokenizer.tokenize(String.join(" ", rt)));
            memo = new HashMap<>();
            varClass = new HashMap<>();
            for (Reading r : templateSpan(0, toks.length, 0, false))
                for (int k = r.words.nextSetBit(0); k >= 0; k = r.words.nextSetBit(k + 1))
                    if (low[k].equals(part)) return null;
            String subject = String.join(" ", Arrays.copyOfRange(rt, 0, m));
            List<String> rest = new ArrayList<>(Arrays.asList(rt).subList(m + 2, rt.length));
            String agent = "?SOMEONE";
            int by = rest.stream().map(String::toLowerCase).toList().indexOf("by");
            if (by >= 0) {                                    // "by John": the agent, up to the next preposition or the end
                int end = by + 1;
                while (end < rest.size() && !TIME_PREPOSITIONS.contains(rest.get(end).toLowerCase())) end++;
                agent = String.join(" ", rest.subList(by + 1, end));
                List<String> kept = new ArrayList<>(rest.subList(0, by));
                kept.addAll(rest.subList(end, rest.size()));
                rest = kept;
            }
            boolean past = rt[m].equalsIgnoreCase("was") || rt[m].equalsIgnoreCase("were");
            String verb = past ? part : lemmas.get(0) + "s";
            Result r = plainBest(agent + " " + verb + " " + subject + (rest.isEmpty() ? "" : " " + String.join(" ", rest)));
            if (r == null) return null;
            String kif = r.kif;
            if (agent.equals("?SOMEONE")) {
                Open o = open(kif);
                o.conj.removeIf(c -> c.contains("?SOMEONE"));
                if (o.conj.isEmpty()) return null;
                kif = o.closed();
            }
            return new Result(kif, r.score + 1, r.unknownTerms);
        }
        return null;
    }

    private static final Set<String> PRONOUNS = Set.of("he", "she", "him", "her", "they", "them", "it");

    /**
     * "S1 after S2": both events, and (earlier (WhenFn E2) (WhenFn E1));
     * "before": the other way round; "while": (overlapsTemporally (WhenFn E1) (WhenFn E2)).
     * A pronoun in either clause refers to the other clause's subject; the same
     * named person in both clauses is one individual.
     */
    private Result temporalOrder(String[] s1, String[] s2, String connective) {
        String subj1 = subjectWords(s1), subj2 = subjectWords(s2);
        String t1 = resolvePronouns(s1, subj2), t2 = resolvePronouns(s2, subj1);
        List<Result> r1 = parse(t1), r2 = parse(t2);
        if (r1.isEmpty() || r2.isEmpty()) return null;
        Open a = open(r1.get(0).kif), b = open(r2.get(0).kif);
        a.event = varOf(a, this::isProcessClass);
        b.event = varOf(b, this::isProcessClass);
        if (a.event == null || b.event == null) return null;
        Set<String> used = new HashSet<>(a.vars);
        renameApart(b, used);
        // the same named individual in both clauses
        for (String c : new ArrayList<>(b.conj)) {
            Matcher nm = Pattern.compile("^\\(names (\"[^\"]*\") (\\?\\w+)\\)$").matcher(c);
            if (!nm.matches()) continue;
            for (String ca : a.conj) {
                Matcher am = Pattern.compile("^\\(names " + Pattern.quote(nm.group(1)) + " (\\?\\w+)\\)$").matcher(ca);
                if (am.matches()) {
                    renameVar(b, nm.group(2), am.group(1));
                    b.vars.remove(am.group(1));
                }
            }
        }
        Open all = new Open();
        all.vars.addAll(a.vars);
        for (String v : b.vars) if (!all.vars.contains(v)) all.vars.add(v);
        all.conj.addAll(a.conj);
        for (String c : b.conj) if (!all.conj.contains(c)) all.conj.add(c);
        String w1 = "(WhenFn " + a.event + ")", w2 = "(WhenFn " + b.event + ")";
        all.conj.add(switch (connective) {
            case "after" -> "(earlier " + w2 + " " + w1 + ")";
            case "before" -> "(earlier " + w1 + " " + w2 + ")";
            default -> "(overlapsTemporally " + w1 + " " + w2 + ")";
        });
        List<String> unknown = new ArrayList<>(r1.get(0).unknownTerms);
        unknown.addAll(r2.get(0).unknownTerms);
        return new Result(all.closed(), r1.get(0).score + r2.get(0).score + 3, dedupe(unknown));
    }

    /** The words of a clause before its verb: "Bill was fired" -> "Bill". */
    private String subjectWords(String[] clause) {
        int k = 0;
        while (k < clause.length && !BE_FORMS.contains(clause[k].toLowerCase())
               && (k == 0 || verbLemmas(clause[k].toLowerCase()).isEmpty() || Character.isUpperCase(clause[k].charAt(0)))) k++;
        return k == 0 ? null : String.join(" ", Arrays.copyOfRange(clause, 0, k));
    }

    private static String resolvePronouns(String[] clause, String antecedent) {
        List<String> out = new ArrayList<>();
        for (String w : clause) out.add(antecedent != null && PRONOUNS.contains(w.toLowerCase()) ? antecedent : w);
        return String.join(" ", out);
    }

    /** "S1 because S2": (causesProposition F2 F1), the reason first. */
    private List<Result> because(String s1, String s2) {
        List<Result> r1, r2;
        innerDepth++;
        try {
            r1 = parsePlain(s1);
            r2 = parsePlain(s2);
        } finally {
            innerDepth--;
        }
        List<Result> out = new ArrayList<>();
        for (Result a : r1.subList(0, Math.min(2, r1.size())))
            for (Result b : r2.subList(0, Math.min(2, r2.size()))) {
                List<String> unknown = new ArrayList<>(a.unknownTerms);
                unknown.addAll(b.unknownTerms);
                out.add(new Result("(causesProposition " + b.kif + " " + a.kif + ")", a.score + b.score + 2, dedupe(unknown)));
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
        for (String v : new String[]{"allow", "allows", "allowed", "permit", "permits", "permitted", "authorize",
                                     "authorizes", "authorized", "entitle", "entitles", "entitled", "let", "lets"})
            CONFERRING.put(v, "right");
        for (String v : new String[]{"require", "requires", "required", "oblige", "obliges", "obliged", "obligate",
                                     "obligates", "obligated", "order", "orders", "ordered", "force", "forces", "forced",
                                     "command", "commands", "commanded", "compel", "compels", "compelled"})
            CONFERRING.put(v, "obligation");
        for (String v : new String[]{"forbid", "forbids", "forbade", "forbidden", "prohibit", "prohibits", "prohibited",
                                     "ban", "bans", "banned"})
            CONFERRING.put(v, "prohibition");
    }

    /**
     * Readings of modal sentences, built around the plain reading of the
     * inner clause F (the subject replaced by a variable):
     * <ul>
     *   <li>"John can drive." (an agent, an action with no object): (capability Driving agent John);</li>
     *   <li>"John can drive a car.", "A rock may fall.", "it can rain": (modalAttribute F Possibility);</li>
     *   <li>"John must pay.", "John should pay.": (holdsObligation John F);</li>
     *   <li>"The bill must be paid" style subjects that are not agents: (modalAttribute F Obligation);</li>
     *   <li>"John is allowed to drive.": (holdsRight John F); "John is forbidden to drive.": (holdsObligation John (not F));</li>
     *   <li>"Mary allows John to drive.": (confersRight Mary John F); "Mary requires John to pay.":
     *       (confersObligation Mary John F); "Mary forbids John to drive.": (confersObligation Mary John (not F)).</li>
     * </ul>
     * "cannot", "must not" and the like negate the possibility (not (modalAttribute F Possibility)),
     * (not (capability ...)), or the obliged formula (holdsObligation John (not F)).
     */
    private List<Result> modalReadings(String sentence) {
        List<String[]> pairs = Tokenizer.normalize(Tokenizer.tokenize(sentence));
        int n = pairs.size();
        String[] t = new String[n], l = new String[n];
        for (int i = 0; i < n; i++) { t[i] = pairs.get(i)[0]; l[i] = pairs.get(i)[1]; }
        List<Result> out = new ArrayList<>();
        // "S1 because S2", "Because S2, S1": (causesProposition F2 F1)
        List<String> raw = Tokenizer.tokenize(sentence);              // unnormalized: "did not" stays two words
        String[] rt = raw.toArray(new String[0]);
        for (int b = 0; b < rt.length; b++) {
            if (!rt[b].equalsIgnoreCase("because")) continue;
            if (b + 1 < rt.length && rt[b + 1].equalsIgnoreCase("of")) break;       // "because of NP" is handled below
            int rn = rt.length;
            String s1, s2;
            if (b == 0) {
                int comma = -1;
                for (int c = 1; c < rn; c++) if (rt[c].equals(",")) { comma = c; break; }
                if (comma < 2 || comma >= rn - 1) break;
                s2 = String.join(" ", Arrays.copyOfRange(rt, 1, comma));
                s1 = String.join(" ", Arrays.copyOfRange(rt, comma + 1, rn));
            } else if (b < rn - 1) {
                s1 = String.join(" ", Arrays.copyOfRange(rt, 0, b)).replaceAll("\\s*,$", "");
                s2 = String.join(" ", Arrays.copyOfRange(rt, b + 1, rn));
            } else break;
            out.addAll(because(s1, s2));
            return out;
        }
        // comparisons and measurements: "Kim is taller than Lee", "XJ6 is a small asteroid", "Kim is six feet tall",
        // "My coffee is neither cold nor hot"; and "too many", "only ... at", "because of", purposes
        Result special = usedFor(rt);
        if (special == null) special = genericCopula(rt);
        if (special == null) special = deviceState(rt);
        if (special == null) special = gradable(rt);
        if (special == null) special = neitherNor(rt);
        if (special == null) special = tooMany(rt);
        if (special == null) special = onlyAt(rt);
        if (special != null) { out.add(special); return out; }
        List<Result> becauseOf = becauseOf(rt);
        if (!becauseOf.isEmpty()) { out.addAll(becauseOf); return out; }
        Result purpose = purpose(rt);
        if (purpose != null) out.add(purpose);
        // "It's cold today": the weather here, or how the speaker feels
        Result weather = weather(rt);
        if (weather != null) {
            out.add(weather);
            Result feel = feeling(rt);
            if (feel != null) out.add(feel);
            return out;
        }
        // "S1 after S2", "After S2, S1", "S1 before S2", "S1 while S2": two events in order
        for (int b = 0; b < rt.length; b++) {
            String cw = rt[b].toLowerCase();
            if (!(cw.equals("after") || cw.equals("before") || cw.equals("while"))) continue;
            String[] s1, s2;
            if (b == 0) {
                int comma = Arrays.asList(rt).indexOf(",");
                if (comma < 2) break;
                s2 = Arrays.copyOfRange(rt, 1, comma);
                s1 = Arrays.copyOfRange(rt, comma + 1, rt.length);
            } else {
                s1 = Arrays.copyOfRange(rt, 0, b);
                s2 = Arrays.copyOfRange(rt, b + 1, rt.length);
            }
            if (s1.length == 0 || s2.length == 0) break;
            Result r = temporalOrder(s1, s2, cw);
            if (r != null) { out.add(r); return out; }
            break;
        }
        // "Bill was fired", "The ball was kicked by John": the passive
        Result passive = passive(rt);
        if (passive != null) out.add(passive);
        // "SUBJ caused OBJ": subjects and objects that are not simply processes
        for (int c = 1; c < rt.length - 1; c++) {
            String cw = rt[c].toLowerCase();
            if (cw.equals("cause") || cw.equals("causes") || cw.equals("caused")) {
                Result r = causal(Arrays.copyOfRange(rt, 0, c), Arrays.copyOfRange(rt, c + 1, rt.length));
                if (r != null) out.add(r);
                break;
            }
        }
        for (int m = 1; m < n - 1; m++) {
            String w = l[m];
            boolean neg = false;
            String modal = null;
            // attitudes: "John wants to eat eggs", "John likes eating eggs", "John likes eggs"
            if (ATTITUDES.contains(w)) {
                if (l[m + 1].equals("to") && m + 2 < n) {
                    out.addAll(modal(sentence, t, l, 0, m, null, m + 2, n, "desire", false, m));
                    break;
                }
                if (l[m + 1].endsWith("ing") && !verbLemmas(l[m + 1]).isEmpty()) {
                    out.addAll(modal(sentence, t, l, 0, m, null, m + 1, n, "desire", false, m));
                    if (!out.isEmpty()) break;
                }
                out.addAll(wantsObject(sentence, 0, m, m + 1, n));
                break;
            }
            int vp = m + 1;
            if (NEGATED_MODALS.containsKey(w)) { modal = NEGATED_MODALS.get(w); neg = true; }
            else if (MODALS_POSSIBLE.contains(w) || MODALS_OBLIGED.contains(w)) {
                modal = w;
                if (w.equals("ought") && vp < n && l[vp].equals("to")) vp++;
                if (vp < n && l[vp].equals("not")) { neg = true; vp++; }
            }
            if (modal != null && vp < n) {
                out.addAll(modal(sentence, t, l, 0, m, null, vp, n, modal, neg, m));
                break;                                     // the first modal word decides
            }
            // "X is allowed to VP", "X is not permitted to VP"
            if ((w.equals("is") || w.equals("are") || w.equals("am") || w.equals("was") || w.equals("were")) && m + 2 < n) {
                int k = m + 1;
                boolean notted = false;
                if (l[k].equals("not")) { notted = true; k++; }
                if (k + 1 < n && PASSIVE_DEONTIC.containsKey(l[k]) && (l[k + 1].equals("to") || l[k + 1].equals("from")) && k + 2 < n) {
                    out.addAll(modal(sentence, t, l, 0, m, null, k + 2, n, "passive:" + PASSIVE_DEONTIC.get(l[k]), notted, k));
                    break;
                }
            }
            // "Y allows X to VP"
            if (CONFERRING.containsKey(w)) {
                for (int to = m + 2; to < n - 1; to++)
                    if (l[to].equals("to") || (l[to].equals("from") && CONFERRING.get(w).equals("prohibition"))) {
                        out.addAll(modal(sentence, t, l, m + 1, to, new int[]{0, m}, to + 1, n, "confer:" + CONFERRING.get(w), false, m));
                        break;
                    }
            }
        }
        return out;
    }

    /**
     * One modal reading: the agent is tokens [a, b), the grantor (for conferring
     * verbs) tokens grantor[0..1), the inner verb phrase tokens [vp, end).
     */
    private List<Result> modal(String sentence, String[] t, String[] l, int a, int b, int[] grantor,
                               int vp, int end, String kind, boolean neg, int keyWord) {
        // the inner clause, its subject a variable, without tense
        String agentVar = "?AGENT";
        String[] vpWords = Arrays.copyOfRange(t, vp, end);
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
        if (b > toks.length || (grantor != null && grantor[1] > toks.length)) return List.of();
        // a template whose own words include the modal word ("%1 may have %2", "%2 requires customers
        // to wear %1") is a reading of its own: the modal analysis then only competes, it does not win outright
        double templatePenalty = 0;
        for (Reading r : templateSpan(0, toks.length, 0, false)) {
            if (keyWord >= toks.length || !r.words.get(keyWord) || r.words.cardinality() < 2) continue;   // more than the bare verb
            boolean typed = true;
            for (Map.Entry<Integer, Term> e : r.args.entrySet()) if (misfit(r.accept.relation, e.getKey(), e.getValue())) typed = false;
            if (typed) return List.of();                  // a well-typed template reading: the modal analysis is not needed
            templatePenalty = 2;
        }
        List<Term> agents = new ArrayList<>(readTerm(a, b, 0));
        agents.sort(Comparator.comparingDouble((Term x) -> -x.score));
        List<Term> grantors = grantor == null ? Collections.singletonList(null) : new ArrayList<>(readTerm(grantor[0], grantor[1], 0));
        if (grantor != null) grantors.sort(Comparator.comparingDouble((Term x) -> -x.score));
        List<Result> out = new ArrayList<>();
        int innerCount = 0;
        for (Result in : innerReadings) {
            if (!in.kif.contains(agentVar) || ++innerCount > 3) continue;
            for (Term ag : agents.subList(0, Math.min(3, agents.size())))
                for (Term gr : grantors.subList(0, Math.min(3, grantors.size()))) {
                    Result r = compose(in, ag, gr, kind, neg, agentVar);
                    if (r != null) out.add(templatePenalty == 0 ? r : new Result(r.kif, r.score - templatePenalty, r.unknownTerms));
                }
        }
        return out;
    }

    private Result compose(Result inner, Term agent, Term grantor, String kind, boolean neg, String agentVar) {
        String f = inner.kif.replace(agentVar, agent.kif);
        boolean isAgent = isA(agent, "CognitiveAgent") || isA(agent, "Human") || isA(agent, "Organization");
        String atom;
        double bonus = 1.5;
        switch (kind) {
            case "can", "could" -> {
                String[] cap = isAgent ? capabilityOf(inner.kif, agentVar) : null;
                if (cap != null) {
                    atom = "(capability " + cap[0] + " " + cap[1] + " " + agent.kif + ")";
                    bonus += 0.5;
                } else atom = "(modalAttribute " + f + " " + POSSIBILITY + ")";
                if (neg) atom = "(not " + atom + ")";
            }
            case "frequency:Likely", "frequency:Unlikely" -> atom = "(modalAttribute " + f + " " + kind.substring(10) + ")";
            case "may", "might" -> atom = neg ? "(modalAttribute (not " + f + ") " + POSSIBILITY + ")"
                                              : "(modalAttribute " + f + " " + POSSIBILITY + ")";
            case "must", "should", "ought" -> {
                String g = neg ? "(not " + f + ")" : f;
                atom = isAgent ? "(holdsObligation " + agent.kif + " " + g + ")"
                               : "(modalAttribute " + g + " " + OBLIGATION + ")";
            }
            case "passive:right" -> atom = neg ? "(not (holdsRight " + agent.kif + " " + f + "))"
                                               : "(holdsRight " + agent.kif + " " + f + ")";
            case "passive:obligation" -> atom = neg ? "(not (holdsObligation " + agent.kif + " " + f + "))"
                                                    : "(holdsObligation " + agent.kif + " " + f + ")";
            case "passive:prohibition" -> atom = neg ? "(not (holdsObligation " + agent.kif + " (not " + f + ")))"
                                                     : "(holdsObligation " + agent.kif + " (not " + f + "))";
            case "desire" -> {
                atom = "(desires " + agent.kif + " " + f + ")";
                bonus += 1.5;
            }
            case "confer:right" -> atom = "(confersRight " + grantor.kif + " " + agent.kif + " " + f + ")";
            case "confer:obligation" -> atom = "(confersObligation " + grantor.kif + " " + agent.kif + " " + f + ")";
            case "confer:prohibition" -> atom = "(confersObligation " + grantor.kif + " " + agent.kif + " (not " + f + "))";
            default -> { return null; }
        }
        if (kind.startsWith("confer:")) bonus += 2.5;     // "Y requires X to VP": the construction itself is the evidence
        if ((kind.startsWith("passive:") || kind.startsWith("confer:")) && !isAgent) bonus -= 1;   // rights belong to agents
        List<Ref> refs = new ArrayList<>(agent.refs);
        if (grantor != null) refs.addAll(grantor.refs);
        aliases = new HashMap<>();
        Box box = quantify(refs, List.of(new Atom(atom)), false);
        Set<String> reserved = new HashSet<>();
        Matcher vm = Pattern.compile("\\?[A-Z][A-Z0-9]*").matcher(f);
        while (vm.find()) reserved.add(vm.group());
        String kif = nameVariables(resolveAliases(render(box, new LinkedHashMap<>(), false, true)), reserved);
        List<String> unknown = new ArrayList<>(inner.unknownTerms);
        unknown.addAll(agent.unknown);
        if (grantor != null) unknown.addAll(grantor.unknown);
        double score = inner.score + agent.score + (grantor == null ? 0 : grantor.score) + bonus;
        return new Result(kif, score, dedupe(unknown));
    }

    /**
     * {class, role} if the inner clause is just an action with the agent in
     * one role: (exists (?E) (and (instance ?E Driving) (agent ?E ?AGENT))).
     */
    private String[] capabilityOf(String kif, String agentVar) {
        Matcher m = Pattern.compile("^\\(exists \\((\\?\\w+)\\) \\(and \\(instance \\1 (\\w+)\\) \\((\\w+) \\1 "
                                    + Pattern.quote(agentVar) + "\\)\\)\\)$").matcher(kif.strip());
        if (!m.matches()) return null;
        String cls = m.group(2), role = m.group(3);
        if (!tax.isClass(cls) || !tax.isSubclass(cls, "Process")) return null;
        return new String[]{cls, role};
    }

    /** Is the symbol a class of processes (events)? */
    /** SUMO's argument types, for describing Skolem answers. */
    public VampireQa.Types types() {
        return new VampireQa.Types() {
            public String domain(String relation, int arg) { return tax.isKnown(relation) ? tax.domain(relation, arg) : null; }
            public boolean isSubclass(String sub, String sup) {
                return tax.isKnown(sub) && tax.isKnown(sup) && !sub.equals(sup) && tax.isSubclass(sub, sup);
            }
        };
    }

    public boolean isProcessClass(String sym) { return tax.isClass(sym) && tax.isSubclass(sym, "Process"); }

    /** The best reading, or null. */
    public String translate(String sentence) {
        List<Result> rs = parse(sentence);
        return rs.isEmpty() ? null : rs.get(0).kif;
    }

    /**
     * Contractions are folded as for templates (see {@link Tokenizer#normalize}).
     * A comma just before "then", "and" or "or" is dropped, so "If A, then B"
     * and "A, B, and C" read the same as without it.
     */
    private void normalize(List<String> in) {
        List<String[]> pairs = Tokenizer.normalize(in);
        List<String> o = new ArrayList<>(), l = new ArrayList<>();
        for (int i = 0; i < pairs.size(); i++) {
            String lw = pairs.get(i)[1];
            String next = i + 1 < pairs.size() ? pairs.get(i + 1)[1] : "";
            if (lw.equals(",") && (next.equals("then") || next.equals("and") || next.equals("or"))) continue;
            o.add(pairs.get(i)[0]);
            l.add(lw);
        }
        toks = o.toArray(new String[0]);
        low = l.toArray(new String[0]);
    }

    // ------------------------------------------------------------------ sentence level

    @SuppressWarnings("unchecked")
    private <T> List<T> memoized(String key, java.util.function.Supplier<List<T>> f) {
        Object v = memo.get(key);
        if (v != null) return (List<T>) v;
        List<T> r = f.get();
        memo.put(key, r);
        return r;
    }

    /** S := "if" S "then" S | Disj */
    private List<Sem> sentence(int i, int j) {
        return memoized("S" + i + ":" + j, () -> {
            List<Sem> out = new ArrayList<>(disjunction(i, j));
            if (j - i >= 4 && low[i].equals("if")) {
                for (int p = i + 2; p < j - 1; p++) {
                    if (!low[p].equals("then")) continue;
                    for (Sem a : sentence(i + 1, p))
                        for (Sem c : sentence(p + 1, j))
                            out.add(new Sem(new Box(List.of(), List.of(new Imp(a.box, c.box))),
                                            a.score + c.score + 2 * CONNECTIVE, concat(a.unknown, c.unknown)));
                }
            }
            return beam(out);
        });
    }

    /** Disj := Conj ("or" Conj)* */
    private List<Sem> disjunction(int i, int j) {
        return memoized("D" + i + ":" + j, () -> {
            List<Sem> out = new ArrayList<>(conjunction(i, j));
            for (int p = i + 1; p < j - 1; p++) {
                if (!low[p].equals("or")) continue;
                for (Sem a : conjunction(i, p))
                    for (Sem b : disjunction(p + 1, j))
                        out.add(new Sem(new Box(List.of(), List.of(new Or(a.box, b.box))),
                                        a.score + b.score + CONNECTIVE, concat(a.unknown, b.unknown)));
            }
            return beam(out);
        });
    }

    /** Conj := Clause ("and" Clause)* */
    private List<Sem> conjunction(int i, int j) {
        return memoized("C" + i + ":" + j, () -> {
            List<Sem> out = new ArrayList<>(timedClause(i, j));
            for (int p = i + 1; p < j - 1; p++) {
                if (!low[p].equals("and")) continue;
                for (Sem a : timedClause(i, p))
                    for (Sem b : conjunction(p + 1, j))
                        out.add(new Sem(merge(a.box, b.box), a.score + b.score + CONNECTIVE,
                                        concat(a.unknown, b.unknown)));
            }
            return beam(out);
        });
    }

    /** Clause readings of a span: template paths, the copula, and (failing a template) WordNet event clauses. */
    private List<CSem> rawClause(int i, int j) {
        return memoized("K" + i + ":" + j, () -> {
            List<CSem> out = new ArrayList<>();
            java.util.BitSet templateWords = new java.util.BitSet();   // tokens some template matched as its own words
            for (Reading r : templateSpan(i, j, 0, false)) {
                // "approves the bill": approves relates two agents, so the verb stays open for an event
                // reading, which the ProcessTypes sheet then vets (without a sheet, templates always win)
                boolean typed = true;
                for (Map.Entry<Integer, Term> a : r.args.entrySet())
                    if (processTypes != null && misfit(r.accept.relation, a.getKey(), a.getValue())) typed = false;
                if (typed) templateWords.or(r.words);
                List<Ref> refs = new ArrayList<>();
                boolean physical = false;
                for (Term t : new java.util.TreeMap<>(r.args).values()) {
                    refs.addAll(t.refs);
                    physical |= possiblyPhysical(t);
                }
                Map<Integer, Term> args = coerceArgs(r.accept.relation, r.args, refs);
                Atom atom = new Atom(build(r.accept, args));
                out.add(new CSem(refs, List.of(atom), r.accept.negated, r.tense, null, !physical, r.score, r.unknown));
            }
            copula(i, j, out);
            eventClause(i, j, templateWords, out);    // WordNet verbs fill in where no template covers the verb
            out.sort(Comparator.comparingDouble((CSem c) -> -c.score));
            return out.size() > BEAM ? new ArrayList<>(out.subList(0, BEAM)) : out;
        });
    }

    /** A clause with no time phrase. */
    private List<Sem> clause(int i, int j) {
        List<Sem> out = new ArrayList<>();
        for (CSem c : rawClause(i, j)) out.add(finish(c, null));
        return out;
    }

    /** A clause, optionally with a time phrase after it ("... in 2024") or before it ("In 2024, ..."). */
    private List<Sem> timedClause(int i, int j) {
        return memoized("TC" + i + ":" + j, () -> {
            List<Sem> out = new ArrayList<>(clause(i, j));
            for (int d = i + 1; d < j; d++) {
                if (!TIME_PREPOSITIONS.contains(low[d]) && !isRelativeDay(low[d]) && weekdayIndex(low[d]) < 0
                    && !isRelativeTime(d, j)) continue;
                for (DateSpec spec : datePhrase(d, j))
                    for (CSem c : rawClause(i, d)) out.add(finish(c, spec));
            }
            for (int d = i + 1; d < j - 1; d++) {
                int start = low[d].equals(",") ? d + 1 : d;
                if (start >= j) continue;
                for (DateSpec spec : datePhrase(i, d))
                    for (CSem c : rawClause(start, j)) out.add(finish(c, spec));
            }
            return beam(out);
        });
    }

    /** Could this filler change over time? Abstract things (numbers, classes, relations) cannot. */
    private boolean possiblyPhysical(Term t) {
        if (t.constant != null) return !tax.isKnown(t.constant) || tax.isInstance(t.constant, "Physical");
        if (t.varClass != null) return !tax.isKnown(t.varClass) || tax.isSubclass(t.varClass, "Physical");
        return false;
    }

    /**
     * Attach time to a clause.
     * A process (an event clause) relates the event's time to now:
     *   present (simple or progressive)  (during Now (WhenFn ?E))
     *   past                             (earlier (WhenFn ?E) Now)
     *   future                           (earlier Now (WhenFn ?E))
     *   with a date                      (during (WhenFn ?E) ?T) (instance ?T (YearFn 2024))
     * A state is a formula, placed in time with holdsDuring:
     *   present                          (holdsDuring Now formula)
     *   past / future                    ?T with (instance ?T TimeInterval) (earlier ?T Now) / (earlier Now ?T)
     *                                    and (holdsDuring ?T formula)
     *   with a date                      ?T with (instance ?T (YearFn 2024)), in place of the tense relation
     * With TenseMode.IGNORE only dates are rendered. With CLOCK, Now is a
     * variable ?NOW that is an instance of the current minute.
     */
    private Sem finish(CSem c, DateSpec date) {
        List<Ref> refs = new ArrayList<>(c.refs);
        List<Cond> body = new ArrayList<>(c.body);
        double score = c.score + (date != null ? date.score : 0);
        int time = (c.tense & 3) == 0 ? PRESENT : c.tense & 3;
        boolean useTense = tenseMode != TenseMode.IGNORE;
        String tv = "?@nt" + (c.event != null ? c.event.substring(4) : Integer.toHexString(System.identityHashCode(c)));
        if (c.event != null) {                                       // a process
            String when = "(WhenFn " + c.event + ")";
            if (date != null) {
                varClass.put(tv, "Time");
                refs.add(new Ref(tv, date.cls, Quant.EXISTS, false, 200000, dateConds(date, tv)));
                body.add(new Atom("(during " + when + " " + date.term(tv) + ")"));
            } else if (useTense) {
                String n = nowTerm(refs);
                body.add(new Atom(switch (time) {
                    case PAST -> "(earlier " + when + " " + n + ")";
                    case FUTURE -> "(earlier " + n + " " + when + ")";
                    default -> "(during " + n + " " + when + ")";
                }));
            }
            return new Sem(quantify(refs, body, c.negated), score, c.unknown);
        }
        // a state
        if (date == null && (!useTense || (c.tenseless && time == PRESENT)))
            return new Sem(quantify(refs, body, c.negated), score, c.unknown);
        if (date == null && time == PRESENT)
            return new Sem(quantifyState(refs, body, c.negated, null, List.of(), nowTerm(refs)), score, c.unknown);
        varClass.put(tv, "Time");
        List<Cond> conds = new ArrayList<>();
        if (date != null) for (String dc : dateConds(date, tv)) conds.add(new Atom(dc));
        else {
            String n = nowTerm(refs);
            conds.add(new Atom(time == PAST ? "(earlier " + tv + " " + n + ")" : "(earlier " + n + " " + tv + ")"));
        }
        Ref t = new Ref(tv, date != null ? date.cls : "TimeInterval", Quant.EXISTS, false, 200000, List.of());
        return new Sem(quantifyState(refs, body, c.negated, t, conds, date != null ? date.term(tv) : null), score, c.unknown);
    }

    /** Conditions on a time beyond its class (which its referent carries). */
    private static List<String> dateConds(DateSpec d, String var) {
        List<String> out = new ArrayList<>();
        if (d.extra == null) return out;
        String x = d.extra.replace("%T", var);
        if (x.startsWith("(and ")) {                 // several conditions: each its own conjunct
            Object t = KifCompare.parse(x);
            if (t instanceof List<?> l) { for (Object c : l.subList(1, l.size())) out.add(KifCompare.str(c)); return out; }
        }
        out.add(x);
        return out;
    }

    /** "Now", or with TenseMode.CLOCK the variable ?NOW, added to refs as an instance of the current minute. */
    private String nowTerm(List<Ref> refs) {
        if (tenseMode != TenseMode.CLOCK) return "Now";
        String v = "?@NOW";
        refs.add(new Ref(v, minuteExpr(now), Quant.DEF, false, -2, List.of()));
        return v;
    }

    private static String dayExpr(java.time.LocalDate d) {
        return "(DayFn " + d.getDayOfMonth() + " (MonthFn " + MONTHS[d.getMonthValue() - 1] + " (YearFn " + d.getYear() + ")))";
    }

    private static String minuteExpr(java.time.LocalDateTime t) {
        return "(MinuteFn " + t.getMinute() + " (HourFn " + t.getHour() + " " + dayExpr(t.toLocalDate()) + "))";
    }

    /**
     * A state: presupposed referents outside; then every/no/a few/some; then
     * the time ?T (if any) with its conditions; then (holdsDuring time formula),
     * where the formula holds the indefinites ("a car"), the atoms, and the
     * clause's negation.
     */
    private static Box quantifyState(List<Ref> refs, List<Cond> body, boolean negated, Ref timeRef,
                                     List<Cond> timeConds, String timeConst) {
        List<Ref> outside = new ArrayList<>(), quantifiers = new ArrayList<>(), indefinites = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Ref r : refs) {
            if (!seen.add(r.var)) continue;
            if (r.presupposed()) outside.add(r);
            else (r.quant == Quant.EXISTS ? indefinites : quantifiers).add(r);
        }
        quantifiers.sort(Comparator.comparingInt(Ref::pos));
        indefinites.sort(Comparator.comparingInt(Ref::pos));
        Box formula = negated ? new Box(List.of(), List.of(new Not(new Box(indefinites, body))))
                              : new Box(indefinites, body);
        List<Cond> core = new ArrayList<>(timeConds);
        core.add(new HoldsDuring(timeConst != null ? timeConst : timeRef.var, formula));
        List<Ref> q = new ArrayList<>(quantifiers);
        if (timeRef != null) q.add(timeRef);
        Box inner = scope(q, core);
        List<Ref> top = new ArrayList<>(outside);
        top.addAll(inner.refs);
        return new Box(top, inner.conds);
    }

    // ------------------------------------------------------------------ time phrases

    /** "last June", "next Tuesday" over [d, j). */
    private boolean isRelativeTime(int d, int j) {
        return j - d == 2 && (low[d].equals("last") || low[d].equals("next"))
               && (monthIndex(low[d + 1]) >= 0 || weekdayIndex(low[d + 1]) >= 0);
    }

    private static boolean isRelativeDay(String w) { return w.equals("today") || w.equals("yesterday") || w.equals("tomorrow"); }

    /** "november", "nov", "nov." -> 10; else -1. */
    private static int monthIndex(String w) {
        String x = w.replace(".", "");
        for (int m = 0; m < 12; m++) {
            String name = MONTHS[m].toLowerCase();
            if (name.equals(x) || (x.length() == 3 && name.startsWith(x)) || (m == 8 && x.equals("sept"))) return m;
        }
        return -1;
    }

    private static int weekdayIndex(String w) {
        for (int d = 0; d < 7; d++) if (WEEKDAYS[d].toLowerCase().equals(w)) return d;
        return -1;
    }

    /**
     * A time phrase over [i, j): "today" / "yesterday" / "tomorrow", or
     * in/on/at/during + a date or time:
     *   2024                          (YearFn 2024)
     *   November                      November                 (a class: any November)
     *   November 2024                 (MonthFn November (YearFn 2024))
     *   November 25, 2024 / 25 November 2024 / 2024-11-25
     *                                 (DayFn 25 (MonthFn November (YearFn 2024)))
     *   Monday                        Monday
     *   3:30 pm, 3 pm, noon           (MinuteFn 30 (HourFn 15 Day)), and "at 3 pm on Monday" -> (HourFn 15 Monday)
     * SUMO's YearFn, MonthFn, DayFn, HourFn and MinuteFn return classes
     * (rangeSubclass), so a time is an instance of them.
     */
    private List<DateSpec> datePhrase(int i, int j) {
        return memoized("DT" + i + ":" + j, () -> {
            List<DateSpec> out = new ArrayList<>();
            double sc = 1.5 * (j - i);                    // a time phrase outranks reading its words as an object
            if (j - i == 1 && isRelativeDay(low[i])) {
                sc = 2.5;
                int shift = low[i].equals("today") ? 0 : low[i].equals("yesterday") ? -1 : 1;
                if (tenseMode == TenseMode.CLOCK)
                    out.add(new DateSpec(dayExpr(now.toLocalDate().plusDays(shift)), null, sc));
                else if (shift == 0) out.add(new DateSpec("Day", "(during Now %T)", sc));
                else {
                    String today = "?@nday" + i;
                    varClass.put(today, "Day");
                    String rel = shift < 0 ? "(meetsTemporally %T " + today + ")" : "(meetsTemporally " + today + " %T)";
                    out.add(new DateSpec("Day", "(exists (" + today + ") (and (instance " + today + " Day) (during Now "
                                         + today + ") " + rel + "))", sc));
                }
                return out;
            }
            // "last June", "next Tuesday": the most recent one before now, or the first one after
            if (j - i == 2 && (low[i].equals("last") || low[i].equals("next"))
                    && (monthIndex(low[i + 1]) >= 0 || weekdayIndex(low[i + 1]) >= 0)) {
                boolean last = low[i].equals("last");
                boolean month = monthIndex(low[i + 1]) >= 0;
                String cls = month ? MONTHS[monthIndex(low[i + 1])] : WEEKDAYS[weekdayIndex(low[i + 1])];
                sc = 3.5;
                if (tenseMode == TenseMode.CLOCK) {
                    java.time.LocalDate d = now.toLocalDate();
                    if (month) {
                        int m = monthIndex(low[i + 1]) + 1, y = d.getYear();
                        if (last) { if (m >= d.getMonthValue()) y--; } else if (m <= d.getMonthValue()) y++;
                        out.add(new DateSpec("(MonthFn " + cls + " (YearFn " + y + "))", null, sc));
                    } else {
                        java.time.DayOfWeek dow = java.time.DayOfWeek.of(weekdayIndex(low[i + 1]) + 1);
                        java.time.LocalDate t = last ? d.with(java.time.temporal.TemporalAdjusters.previous(dow))
                                                     : d.with(java.time.temporal.TemporalAdjusters.next(dow));
                        out.add(new DateSpec(dayExpr(t), null, sc));
                    }
                } else {
                    String other = "?@nother" + i;
                    varClass.put(other, cls);
                    String extra = last
                        ? "(and (earlier %T Now) (not (exists (" + other + ") (and (instance " + other + " " + cls
                          + ") (earlier %T " + other + ") (earlier " + other + " Now)))))"
                        : "(and (earlier Now %T) (not (exists (" + other + ") (and (instance " + other + " " + cls
                          + ") (earlier Now " + other + ") (earlier " + other + " %T)))))";
                    out.add(new DateSpec(cls, extra, sc));
                }
                return out;
            }
            // with a preposition ("on Tuesday", "at 3:50pm Tuesday"), or a bare day ("Saturday night")
            int from = TIME_PREPOSITIONS.contains(low[i]) && j - i >= 2 ? i + 1 : weekdayIndex(low[i]) >= 0 ? i : -1;
            if (from < 0) return out;
            for (String cls : dateExpr(from, j)) {
                int bar = cls.indexOf('|');
                out.add(bar < 0 ? new DateSpec(cls, null, sc) : new DateSpec(cls.substring(0, bar), null, sc, cls.substring(bar + 1)));
            }
            return out;
        });
    }

    /** Class expressions for a date or time over [a, b). */
    private List<String> dateExpr(int a, int b) {
        List<String> out = new ArrayList<>();
        List<String> w = new ArrayList<>(java.util.Arrays.asList(low).subList(a, b));
        w.removeIf(x -> x.equals(","));
        int n = w.size();
        if (n == 0) return out;
        // a time of day, optionally followed by "on DATE"
        int on = w.indexOf("on");
        List<String> timePart = on > 0 ? w.subList(0, on) : w;
        int[] hm = timeOfDay(timePart);
        if (hm == null && on < 0)                                // "3:50pm Tuesday": a time, then the day
            for (int k = 1; k < n && hm == null; k++) {
                int[] t = timeOfDay(w.subList(0, k));
                List<String> d = t == null ? List.of() : dayOrWeekday(w.subList(k, n));
                if (!d.isEmpty()) {
                    String hour = "(HourFn " + t[0] + " " + d.get(0) + ")";
                    out.add(t[1] < 0 ? hour : "(MinuteFn " + t[1] + " " + hour + ")");
                    return out;
                }
            }
        // "Saturday night", "Monday morning": a part of a day, which is a function of the day
        if (n == 2 && weekdayIndex(w.get(0)) >= 0 && PARTS_OF_DAY.containsKey(w.get(1))) {
            out.add(WEEKDAYS[weekdayIndex(w.get(0))] + "|(" + PARTS_OF_DAY.get(w.get(1)) + " %T)");
            return out;
        }
        if (hm != null) {
            String dayCls = "Day";
            if (on > 0) {
                List<String> rest = dayOrWeekday(w.subList(on + 1, n));
                if (rest.isEmpty()) return out;
                dayCls = rest.get(0);
            } else if (timePart.size() != n) return out;
            String hour = "(HourFn " + hm[0] + " " + dayCls + ")";
            out.add(hm[1] < 0 ? hour : "(MinuteFn " + hm[1] + " " + hour + ")");
            return out;
        }
        if (n == 1 && w.get(0).matches("\\d{3,4}")) { out.add("(YearFn " + w.get(0) + ")"); return out; }
        if (n == 1 && monthIndex(w.get(0)) >= 0) { out.add(MONTHS[monthIndex(w.get(0))]); return out; }
        if (n == 2 && monthIndex(w.get(0)) >= 0 && w.get(1).matches("\\d{3,4}")) {
            out.add("(MonthFn " + MONTHS[monthIndex(w.get(0))] + " (YearFn " + w.get(1) + "))");
            return out;
        }
        out.addAll(dayOrWeekday(w));
        return out;
    }

    /** "November 25 2024", "25 November 2024", "2024-11-25" -> DayFn; "Monday" -> Monday. */
    private static List<String> dayOrWeekday(List<String> w) {
        List<String> out = new ArrayList<>();
        int n = w.size();
        if (n == 1 && weekdayIndex(w.get(0)) >= 0) out.add(WEEKDAYS[weekdayIndex(w.get(0))]);
        else if (n == 1 && w.get(0).matches("\\d{4}-\\d{1,2}-\\d{1,2}")) {
            String[] f = w.get(0).split("-");
            int m = Integer.parseInt(f[1]);
            if (m >= 1 && m <= 12)
                out.add("(DayFn " + Integer.parseInt(f[2]) + " (MonthFn " + MONTHS[m - 1] + " (YearFn " + f[0] + ")))");
        } else if (n == 3) {
            String day = null, year = w.get(2);
            int m = -1;
            if (monthIndex(w.get(0)) >= 0 && w.get(1).matches("\\d{1,2}(st|nd|rd|th)?")) { m = monthIndex(w.get(0)); day = w.get(1); }
            else if (monthIndex(w.get(1)) >= 0 && w.get(0).matches("\\d{1,2}(st|nd|rd|th)?")) { m = monthIndex(w.get(1)); day = w.get(0); }
            if (m >= 0 && year.matches("\\d{3,4}"))
                out.add("(DayFn " + day.replaceAll("\\D", "") + " (MonthFn " + MONTHS[m] + " (YearFn " + year + ")))");
        }
        return out;
    }

    /** "3:30 pm", "3 pm", "15:30", "noon", "midnight" -> {hour 0-23, minute or -1}; else null. */
    private static int[] timeOfDay(List<String> w) {
        if (w.size() == 1 && w.get(0).equals("noon")) return new int[]{12, -1};
        if (w.size() == 1 && w.get(0).equals("midnight")) return new int[]{0, -1};
        if (w.isEmpty() || w.size() > 2) return null;
        java.util.regex.Matcher m = Pattern.compile("(\\d{1,2})(?::(\\d{2}))?(am|pm|a\\.m|p\\.m)?").matcher(w.get(0));
        if (!m.matches()) return null;
        if (m.group(3) != null && w.size() == 2) return null;           // "3:50pm Tuesday": the time is one word
        String suffix = m.group(3) != null ? m.group(3) : w.size() == 2 ? w.get(1).replace(".", "") : null;
        if (suffix != null) suffix = suffix.replace(".", "");
        if (w.size() == 2 && !"am".equals(suffix) && !"pm".equals(suffix)) return null;
        if (m.group(2) == null && suffix == null) return null;          // a bare number is not a time
        int h = Integer.parseInt(m.group(1));
        int min = m.group(2) != null ? Integer.parseInt(m.group(2)) : -1;
        if ("pm".equals(suffix) && h < 12) h += 12;
        if ("am".equals(suffix) && h == 12) h = 0;
        if (h > 23 || min > 59) return null;
        return new int[]{h, min};
    }

    /**
     * Wrap a clause's atom in its noun phrases' quantifiers. Presupposed
     * referents go outermost; the others take scope in surface order, so
     * "every man owns a car" is every(man, a(car, owns)). Under clause
     * negation, every/no/a few keep wide scope and the indefinites go inside
     * the negation: "every man doesn't own a car" is every(man, not(a(car, owns))).
     */
    private static Box quantify(List<Ref> refs, Cond atom, boolean negated) {
        return quantify(refs, List.of(atom), negated);
    }

    private static Box quantify(List<Ref> refs, List<Cond> body, boolean negated) {
        List<Ref> outside = new ArrayList<>(), scoped = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Ref r : refs) if (seen.add(r.var)) (r.presupposed() ? outside : scoped).add(r);
        scoped.sort(Comparator.comparingInt(Ref::pos));
        Box inner;
        if (!negated) {
            inner = scope(scoped, body);
        } else {
            List<Ref> quantifiers = new ArrayList<>(), indefinites = new ArrayList<>();
            for (Ref r : scoped) (r.quant == Quant.EXISTS ? indefinites : quantifiers).add(r);
            inner = scope(quantifiers, List.of(new Not(new Box(indefinites, body))));
        }
        List<Ref> top = new ArrayList<>(outside);
        top.addAll(inner.refs);
        return new Box(top, inner.conds);
    }

    private static Box scope(List<Ref> refs, List<Cond> body) {
        if (refs.isEmpty()) return new Box(List.of(), body);
        Ref r = refs.get(0);
        Box in = scope(refs.subList(1, refs.size()), body);
        List<Ref> withR = new ArrayList<>();
        withR.add(r);
        withR.addAll(in.refs);
        return switch (r.quant) {
            case EVERY -> new Box(List.of(), List.of(new Imp(new Box(List.of(r), List.of()), in)));
            case NO -> new Box(List.of(), List.of(new Not(new Box(withR, in.conds))));
            case FEW -> new Box(List.of(), List.of(new Few(r, in)));
            default -> new Box(withR, in.conds);
        };
    }

    /**
     * The copula with a class noun as predicate: "SUBJ is/are (not) (a|an) NOUN".
     *   every/all X are Y      -> (subclass X Y)
     *   no X is Y, every X is not Y -> (disjoint X Y)
     *   some X is Y, a few X are Y, I am a man, my wheel is a wheel -> instance, under the subject's quantifier
     */
    /**
     * Predicates with a fixed shape:
     * "X is equidistant from A and B": (distance X A (MeasureFn ?N1 ?U)) (distance X B (MeasureFn ?N2 ?U)) (equal ?N1 ?N2);
     * "X is ADJ at the wheel": X drives, and has the attribute: (instance ?DR Driving) (agent ?DR X) (attribute X Asleep).
     */
    private void specialPredicate(int i, int p, int q, int j, boolean negated, int tense, List<CSem> out) {
        if (low[q].equals("equidistant") && q + 3 < j && low[q + 1].equals("from")) {
            for (int a = q + 3; a < j - 1; a++) {
                if (!low[a].equals("and")) continue;
                for (Term s : top(readTerm(i, p, 0), 2))
                    for (Term x : top(readTerm(q + 2, a, 0), 2))
                        for (Term y : top(readTerm(a + 1, j, 0), 2)) {
                            List<Ref> refs = new ArrayList<>(s.refs);
                            refs.addAll(x.refs);
                            refs.addAll(y.refs);
                            String n1 = "?@nq1x" + q, n2 = "?@nq2x" + q, u = "?@nqux" + q;
                            varClass.put(n1, "=N1"); varClass.put(n2, "=N2"); varClass.put(u, "=U");
                            for (String v : new String[]{n1, n2, u}) refs.add(new Ref(v, null, Quant.EXISTS, false, 100000 + q, List.of()));
                            List<Cond> body = List.of(new Atom("(distance " + s.kif + " " + x.kif + " (MeasureFn " + n1 + " " + u + "))"),
                                                      new Atom("(distance " + s.kif + " " + y.kif + " (MeasureFn " + n2 + " " + u + "))"),
                                                      new Atom("(equal " + n1 + " " + n2 + ")"));
                            List<String> unknown = new ArrayList<>(s.unknown);
                            unknown.addAll(x.unknown);
                            unknown.addAll(y.unknown);
                            out.add(new CSem(refs, body, negated, tense, null, false, s.score + x.score + y.score + 3, unknown));
                        }
                break;
            }
        }
        if (j - q >= 4 && low[j - 3].equals("at") && low[j - 2].equals("the") && low[j - 1].equals("wheel")) {
            String attr = null;
            String adj = join(q, j - 3);
            for (Grammar.WnSense ws : grammar.wordNetSenses('a', adj))
                if (ws.mark() == '=' && tax.isInstance(ws.term(), "Attribute")) { attr = ws.term(); break; }
            if (attr == null)
                for (String sym : grammar.lookupTerm(adj)) if (!tax.isClass(sym) && tax.isInstance(sym, "Attribute")) { attr = sym; break; }
            if (attr == null) return;
            for (Term s : top(readTerm(i, p, 0), 2)) {
                List<Ref> refs = new ArrayList<>(s.refs);
                String dr = "?@ndr" + q;
                varClass.put(dr, "=DR");
                refs.add(new Ref(dr, "Driving", Quant.EXISTS, false, 100000 + q, List.of()));
                List<Cond> body = List.of(new Atom("(agent " + dr + " " + s.kif + ")"), new Atom("(attribute " + s.kif + " " + attr + ")"));
                out.add(new CSem(refs, body, negated, tense, null, false, s.score + (j - q) + 2, s.unknown));
            }
        }
    }

    private static List<Term> top(List<Term> ts, int n) {
        List<Term> l = new ArrayList<>(ts);
        l.sort(Comparator.comparingDouble((Term x) -> -x.score));
        return l.size() > n ? l.subList(0, n) : l;
    }

    private void copula(int i, int j, List<CSem> out) {
        for (int p = i + 1; p < j - 1 && p < i + 8; p++) {
            int[] be = beGroup(p, j);                       // {tokens, tense}
            if (be == null) continue;
            int q = p + be[0];
            if (q >= j) continue;
            boolean negated = low[q].equals("not");
            if (negated) q++;
            if (q >= j) continue;
            adjectivePredicate(i, p, q, j, negated, be[1], out);
            specialPredicate(i, p, q, j, negated, be[1], out);
            boolean article = low[q].equals("a") || low[q].equals("an");
            if (article) q++;
            if (q >= j) continue;
            if (!article && singulars(low[j - 1]).isEmpty()) continue;   // "is a mammal" / "are mammals", not "is mammal"
            double words = (q - p) + 1;                       // the copula words, plus a small bonus
            for (Nominal pred : predicateNoun(q, j))
                for (Term subj : readTerm(i, p, 0)) {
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
                    for (String c : pred.conds) body.add(new Atom(c.replace("%V", subj.kif)));
                    out.add(new CSem(subj.refs, body, negated, be[1], null, !possiblyPhysical(subj), score + 1, unknown));
                }
        }
    }

    /** A form of "be" at p: is/am/are (present), was/were (past), will be (future). {tokens, tense} or null. */
    private int[] beGroup(int p, int j) {
        if (BE_PRESENT.contains(low[p])) return new int[]{1, PRESENT};
        if (BE_PAST.contains(low[p])) return new int[]{1, PAST};
        if (low[p].equals("will") && p + 1 < j && low[p + 1].equals("be")) return new int[]{2, FUTURE};
        return null;
    }

    /** "X is red", "X was not tall": one to three adjectives, no article. */
    private void adjectivePredicate(int i, int p, int q, int j, boolean negated, int tense, List<CSem> out) {
        if (j - q > 3) return;
        List<List<String[]>> choices = new ArrayList<>();          // per adjective: {cond, prior}
        for (int a = q; a < j; a++) {
            List<String[]> senses = attributeSenses('a', low[a], "attribute", "%V", "a" + a);
            if (senses.isEmpty()) return;
            choices.add(senses);
        }
        // "walking" after a form of be is first a progressive verb, so an -ing
        // adjective that is also a verb form starts behind the event reading
        double participle = 0;
        for (int a = q; a < j; a++) if (low[a].endsWith("ing") && !verbLemmas(low[a]).isEmpty()) participle -= 2;
        for (List<String[]> combo : product(choices))
            for (Term subj : readTerm(i, p, 0)) {
                double score = (q - p) + 1 + subj.score + participle;
                List<Cond> body = new ArrayList<>();
                for (String[] c : combo) {
                    body.add(new Atom(c[0].replace("%V", subj.kif)));
                    score += 1 + PRIOR_WEIGHT * Double.parseDouble(c[1]);
                }
                out.add(new CSem(subj.refs, body, negated, tense, null, !possiblyPhysical(subj), score, subj.unknown));
            }
    }

    /**
     * Attribute readings of an adjective ('a') or adverb ('r') from WordNet:
     * {condition with target, prior}, best first, at most three. A sense
     * mapped to an attribute instance (Red) gives (rel target Red); one mapped
     * to a class of attributes gives (exists (?A) (and (instance ?A C) (rel target ?A)));
     * a complement mapping (':' '[') negates it. Senses mapped to anything
     * other than an attribute are not used here.
     */
    private List<String[]> attributeSenses(char pos, String word, String rel, String target, String key) {
        List<Grammar.WnSense> senses = new ArrayList<>(grammar.wordNetSenses(pos, word));
        senses.sort(Comparator.comparingDouble((Grammar.WnSense w) -> -w.prior()));
        List<String[]> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (pos == 'r')                     // slowly -> Slow: the attribute named after its adjective comes first
            for (String a : adverbAttributes(word))
                if (seen.add(a)) out.add(new String[]{"(" + rel + " " + target + " " + a + ")", "1.0"});
        int n = 0;
        for (Grammar.WnSense ws : senses) {
            String t = ws.term();
            boolean instance = tax.isInstance(t, "Attribute") && !tax.isClass(t);
            boolean cls = !instance && tax.isClass(t) && tax.isSubclass(t, "Attribute");
            if (!instance && !cls) continue;
            String c;
            if (instance && !seen.add(t)) continue;
            if (instance) c = "(" + rel + " " + target + " " + t + ")";
            else {
                String a = "?@na" + key + "x" + (n++);
                varClass.put(a, "Attribute");
                c = "(exists (" + a + ") (and (instance " + a + " " + t + ") (" + rel + " " + target + " " + a + ")))";
            }
            out.add(new String[]{ws.complement() ? "(not " + c + ")" : c, String.valueOf(ws.prior())});
            if (out.size() == 3) break;
        }
        return out;
    }

    private static <T> List<List<T>> product(List<List<T>> choices) {
        List<List<T>> out = new ArrayList<>();
        out.add(new ArrayList<>());
        for (List<T> options : choices) {
            List<List<T>> next = new ArrayList<>();
            for (List<T> partial : out)
                for (T o : options) {
                    List<T> l = new ArrayList<>(partial);
                    l.add(o);
                    next.add(l);
                }
            out = next;
        }
        return out;
    }

    /** A class noun as the predicate of the copula; an invented class is marked with a leading '+'. */
    private List<Nominal> predicateNoun(int q, int j) {
        List<Nominal> out = new ArrayList<>();
        for (Nominal n : nounClasses(q, j))
            out.add(new Nominal(n.cls, KNOWN + 0.5 * (j - q) + n.score, n.conds, n.attributeNoun));
        if (out.isEmpty() && allowUnknownTerms && inventable(q, j)) {
            String cls = camel(q, j, true);
            if (!cls.isEmpty()) out.add(new Nominal("+" + cls, -2 - 0.75 * (j - q - 1), List.of()));
        }
        return out;
    }

    // ------------------------------------------------------------------ event clauses (WordNet verbs)

    /**
     * SUBJ [doesn't] VERB [[RECIPIENT] OBJ] [PREP NP] [ADVERB], tried only
     * for a verb that no matching template has as one of its own words: a
     * template is SUMO's own wording for its relation, so "crater covers
     * leech" stays (covers Crater Leech), while "John is walking" (where a
     * template only matches "is") can still be a walking event. The verb's WordNet senses give SUMO terms:
     *  - a kind of Process: a Davidsonian event,
     *      "a man walks to a store quickly" ->
     *      (exists (?M ?S ?W) (and (instance ?M Man) (instance ?S Store) (instance ?W Walking)
     *        (agent ?W ?M) (destination ?W ?S) (manner ?W Quick)))
     *    The subject's role (agent, experiencer or patient) and every other role
     *    are scored by how their arguments fit the role's domain;
     *  - a relation: (relation SUBJ OBJ).
     * Verb senses mapped to anything else are not used.
     */
    private void eventClause(int i, int j, java.util.BitSet templateWords, List<CSem> out) {
        if (!grammar.lookupTerm(join(i, j)).isEmpty()) return;   // "connective tissue" is a noun, not "connective" + verb
        for (int p = i + 1; p < j; p++) {
            for (int[] g : verbGroups(p, j)) {                    // {verb index, negated, tense}
                int v = g[0];
                boolean negated = g[1] == 1;
                if (v >= j || BE.contains(low[v]) || FUNCTION_WORDS.contains(low[v])) continue;
                if (templateWords.get(v)) continue;     // a template has this verb: "I want my car" is (wants ...)
                if (v == p && !grammar.lookupTerm(join(v - 1, v + 1)).isEmpty()) continue;  // "relative angle": a noun
                List<Term> subjects = null;
                java.util.Set<String> seen = new HashSet<>();
                for (Object[] sense : verbSenses(v, j)) {           // {WnSense, verb end index, source}
                    Grammar.WnSense ws = (Grammar.WnSense) sense[0];
                    int vEnd = (Integer) sense[1];
                    String t = ws.term();
                    if (!seen.add(t + "@" + vEnd)) continue;
                    boolean process = tax.isSubclass(t, "Process") && tax.isClass(t);
                    if (subjects == null) subjects = readTerm(i, p, 0);
                    if (subjects.isEmpty()) break;
                    String verbText = String.join(" ", java.util.Arrays.copyOfRange(toks, p, vEnd + 1));
                    for (Term subj : subjects)
                        eventRest(i, j, p, v, vEnd, negated, g[2], ws, process, subj,
                                  verbText + "\" (" + sense[2] + ")", out);
                }
            }
        }
    }

    /**
     * Senses of the verb at v: its WordNet senses (Processes and relations,
     * at most four per lemma), and processes whose ProcessTypes verb form
     * starts with this verb ("gets on", "plays baseball"), with the words
     * that must follow it. Each: {WnSense, index of the verb's last word, source}.
     */
    private List<Object[]> verbSenses(int v, int j) {
        List<Object[]> out = new ArrayList<>();
        for (String lemma : verbLemmas(low[v])) {
            List<Grammar.WnSense> senses = new ArrayList<>(grammar.wordNetSenses('v', lemma));
            if (!senses.isEmpty())                          // a preferred process that WordNet does not list for the verb
                for (String sym : grammar.lookupTerm(lemma)) {
                    double pr = grammar.prior(lemma, sym);
                    if (pr <= 1 || !tax.isClass(sym) || !tax.isSubclass(sym, "Process")) continue;
                    boolean listed = false;
                    for (Grammar.WnSense ws : senses) listed |= ws.term().equals(sym);
                    if (!listed) senses.add(new Grammar.WnSense(sym, '=', pr));
                }
            senses.sort(Comparator.comparingDouble((Grammar.WnSense w) -> -w.prior()));
            int used = 0;
            for (Grammar.WnSense ws : senses) {
                if (ws.complement()) continue;
                String t = ws.term();
                boolean process = tax.isSubclass(t, "Process") && tax.isClass(t);
                boolean relation = Character.isLowerCase(t.charAt(0)) && tax.isInstance(t, "Relation")
                                   && !t.equals("instance") && !t.equals("equal");
                if (!process && !relation) continue;
                if (++used > 4) break;
                if (process && namedAfter(t, lemma) && ws.prior() < 0.9)
                    ws = new Grammar.WnSense(t, ws.mark(), 0.9, ws.frames());
                double preferred = grammar.prior(lemma, t);        // data/word-preferences.csv: "fix" -> Repairing
                if (preferred > ws.prior() && preferred > 1) ws = new Grammar.WnSense(t, ws.mark(), preferred, ws.frames());
                out.add(new Object[]{ws, v, "WordNet sense of \"" + lemma + "\""});
            }
        }
        if (processTypes != null) {
            Map<String, List<String[]>> idx = sheetVerbIndex();
            java.util.Set<String> forms = new java.util.LinkedHashSet<>(verbCandidates(low[v]));
            forms.add(low[v]);
            for (String lemma : forms)
                for (String[] e : idx.getOrDefault(lemma, List.of())) {
                    String[] particles = e[1].isEmpty() ? new String[0] : e[1].split(" ");
                    int k = v + 1;
                    boolean ok = true;
                    for (String w : particles) { if (k >= j || !low[k].equals(w)) { ok = false; break; } k++; }
                    if (!ok) continue;
                    double prior = 0.1;     // below a WordNet sense of the same verb, even one with mismatched frames
                    for (Grammar.WnSense ws : grammar.wordNetSenses('v', lemma))
                        if (ws.term().equals(e[0])) prior = Math.max(prior, ws.prior());
                    if (namedAfter(e[0], lemma)) prior = Math.max(prior, 0.9);   // "graduate" -> Graduation
                    out.add(new Object[]{new Grammar.WnSense(e[0], '=', prior), k - 1,
                                         "ProcessTypes verb form of " + e[0]});
                }
        }
        return out;
    }

    /**
     * Is the process class named after the verb ("kick" -> Kicking,
     * "graduate" -> Graduation, "rob" -> Robbing)? Such a class is the verb's
     * own meaning, and is preferred to a broader WordNet mapping.
     */
    private static boolean namedAfter(String cls, String lemma) {
        if (lemma.length() < 3) return false;
        String stem = lemma.endsWith("e") ? lemma.substring(0, lemma.length() - 1) : lemma;
        String c = cls.toLowerCase();
        return c.startsWith(stem) && c.length() <= stem.length() + 5
               && (c.endsWith("ing") || c.endsWith("ion") || c.endsWith("ment") || c.equals(lemma));
    }

    /**
     * Index the sheet's verb forms by the base form of their first word.
     * "gets on" with the preposition "on" in the same row indexes "get" with
     * no particles, so "on the boat" stays a phrase for the row's indirect
     * object; "plays baseball" (helper "plays") indexes "play" + "baseball".
     */
    private Map<String, List<String[]>> sheetVerbIndex() {
        if (sheetVerbs != null) return sheetVerbs;
        sheetVerbs = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (Map.Entry<String, List<ProcessTypes.Row>> e : processTypes.all().entrySet()) {
            String proc = e.getKey();
            if (!tax.isClass(proc) || !tax.isSubclass(proc, "Process")) continue;
            for (ProcessTypes.Row r : e.getValue()) {
                List<String> words = new ArrayList<>(Tokenizer.tokenizeLower(r.verbForm()));
                List<String> helper = Tokenizer.tokenizeLower(r.helper());
                if (!helper.isEmpty() && (words.isEmpty() || !words.get(0).equals(helper.get(0)))) {
                    List<String> w = new ArrayList<>(helper);
                    w.addAll(words);
                    words = w;
                }
                if (words.isEmpty() || words.get(0).equals("it") || words.size() > 4) continue;
                String first = words.get(0);
                List<String> particles = new ArrayList<>(words.subList(1, words.size()));
                for (String prep : new String[]{firstWord(r.indirect().prep()), firstWord(r.object().prep())})
                    if (!particles.isEmpty() && particles.get(particles.size() - 1).equals(prep))
                        particles.remove(particles.size() - 1);
                String lemma = null;
                for (String c : verbCandidates(first)) if (!grammar.wordNetSenses('v', c).isEmpty()) { lemma = c; break; }
                if (lemma == null) lemma = first.endsWith("s") && first.length() > 3 ? first.substring(0, first.length() - 1) : first;
                String key = lemma + "|" + proc + "|" + String.join(" ", particles);
                if (seen.add(key))
                    sheetVerbs.computeIfAbsent(lemma, k -> new ArrayList<>()).add(new String[]{proc, String.join(" ", particles)});
            }
        }
        return sheetVerbs;
    }

    private static String firstWord(String s) {
        String t = s.trim().toLowerCase();
        int sp = t.indexOf(' ');
        return sp < 0 ? t : t.substring(0, sp);
    }

    /**
     * Verb groups starting at p, as {main verb index, negated 0/1, tense}:
     *   walks / walk                  present        walked / went        past
     *   will walk                     future         doesn't / didn't / will not walk   negated
     *   is / was / will be walking    progressive    is not / was not / will be not walking
     */
    private List<int[]> verbGroups(int p, int j) {
        List<int[]> out = new ArrayList<>();
        String w = low[p];
        boolean next = p + 1 < j;
        switch (w) {
            case "doesn't" -> { if (next) out.add(new int[]{p + 1, 1, PRESENT}); return out; }
            case "didn't" -> { if (next) out.add(new int[]{p + 1, 1, PAST}); return out; }
            case "will" -> {
                if (next && low[p + 1].equals("not") && p + 2 < j) out.add(new int[]{p + 2, 1, FUTURE});
                else if (next && low[p + 1].equals("be") && p + 2 < j) {
                    boolean neg = low[p + 2].equals("not");
                    int v = p + 2 + (neg ? 1 : 0);
                    if (v < j && low[v].endsWith("ing")) out.add(new int[]{v, neg ? 1 : 0, FUTURE | PROGRESSIVE});
                } else if (next) out.add(new int[]{p + 1, 0, FUTURE});
                return out;
            }
            default -> { }
        }
        if (BE_PRESENT.contains(w) || BE_PAST.contains(w)) {
            int tense = (BE_PAST.contains(w) ? PAST : PRESENT) | PROGRESSIVE;
            boolean neg = next && low[p + 1].equals("not");
            int v = p + 1 + (neg ? 1 : 0);
            if (v < j && low[v].endsWith("ing")) out.add(new int[]{v, neg ? 1 : 0, tense});
            return out;
        }
        if (w.endsWith("ing")) return out;                       // a participle alone is not a finite verb
        out.add(new int[]{p, 0, isPastForm(w) ? PAST : PRESENT});
        return out;
    }

    /** A past-tense form: "walked", or an irregular form from verb.exc ("went") that is not -s or -ing. */
    private boolean isPastForm(String w) {
        if (w.endsWith("ing") || (w.endsWith("s") && !w.endsWith("ss"))) return false;
        if (w.endsWith("ed")) return true;
        for (String base : grammar.exceptionBases('v', w)) if (!base.equals(w)) return true;
        return false;
    }

    /** Prepositions an event clause's trailing phrase may start with when a ProcessTypes sheet is used. */
    private static final Set<String> ALL_PREPOSITIONS = Set.of("to", "into", "onto", "on", "from", "off", "with", "in",
        "at", "through", "along", "across", "over", "via", "by", "for", "about", "against", "toward", "towards");

    /**
     * The rest of an event clause after the verb (its group starts at p, its
     * last word is vEnd): object (or recipient and object), prepositional
     * phrase, adverb. With a ProcessTypes sheet, the case roles come from the
     * process's rows and readings no row admits are rejected and logged.
     */
    private void eventRest(int i, int j, int p, int v, int vEnd, boolean negated, int tense, Grammar.WnSense ws,
                           boolean process, Term subj, String verbDesc, List<CSem> out) {
        String t = ws.term();
        subj = asInstance(subj);
        String e = "?@ne" + v;
        varClass.put(e, toks[v]);
        double base = subj.score + (vEnd - p) + 1 - EVENT_PENALTY;   // the verb group's words; + the verb's prior
        String subjText = words(i, p);

        // trailing adverb (optional)
        List<String[]> advs = new ArrayList<>();
        advs.add(null);
        int end = j;
        if (process && j - 1 > vEnd) {
            List<String[]> a = attributeSenses('r', low[j - 1], "manner", e, "r" + (j - 1));
            if (!a.isEmpty()) advs.addAll(a);
        }
        for (String[] adv : advs) {
            int cEnd = adv == null ? end : end - 1;
            double advScore = adv == null ? 0 : 1 + PRIOR_WEIGHT * Double.parseDouble(adv[1]);
            for (int q = vEnd + 1; q <= cEnd; q++) {                 // object = [vEnd+1, q)
                boolean hasObj = q > vEnd + 1;
                // a single object, or two ("gave John a book": recipient, then patient): {rec, obj, recText, objText}
                List<Object[]> objs = new ArrayList<>();
                if (!hasObj) objs.add(new Object[]{null, null, null, null});
                else if (q == vEnd + 2 && isRelativeDay(low[vEnd + 1])) continue;   // "walked yesterday": a time
                else if (q == vEnd + 3 && isRelativeTime(vEnd + 1, q)) continue;     // "flew last June": a time
                else if (ALL_PREPOSITIONS.contains(low[vEnd + 1])) continue;          // "eats on Thursday": no object
                else {
                    for (Term o : readTerm(vEnd + 1, q, 0))
                        if (!isRelationName(o)) objs.add(new Object[]{null, o, null, words(vEnd + 1, q)});
                    if (process)
                        for (int r = vEnd + 2; r < q; r++) {
                            if (!fullNounPhraseStart(r)) continue;   // "bites [a small child]", not "[a small] [child]"
                            for (Term rec : readTerm(vEnd + 1, r, 0))
                                for (Term o : readTerm(r, q, 0))
                                    objs.add(new Object[]{rec, o, words(vEnd + 1, r), words(r, q)});
                        }
                }
                if (objs.isEmpty()) continue;
                // either nothing follows the object, or PREP NP does: {prep, Term, text}
                List<Object[]> pps = new ArrayList<>();
                if (q == cEnd) pps.add(null);
                else if (process) {
                    String prep = low[q];
                    int npStart = q + 1;
                    if (prep.equals("out") && q + 1 < cEnd && low[q + 1].equals("of")) { prep = "out of"; npStart = q + 2; }
                    boolean known = processTypes != null ? ALL_PREPOSITIONS.contains(prep) || prep.equals("out of")
                                                         : PREPOSITION_ROLES.containsKey(prep);
                    if (known && npStart < cEnd)
                        for (Term np : readTerm(npStart, cEnd, 0))
                            if (!isRelationName(np)) pps.add(new Object[]{prep, np, words(npStart, cEnd)});
                    // a second phrase: "through the field to the house"
                    if (known && processTypes != null)
                        for (int r = npStart + 1; r < cEnd - 1; r++) {
                            if (!ALL_PREPOSITIONS.contains(low[r])) continue;
                            for (Term np1 : top(readTerm(npStart, r, 0), 2))
                                for (Term np2 : top(readTerm(r + 1, cEnd, 0), 2))
                                    if (!isRelationName(np1) && !isRelationName(np2) && !isTime(np2) && !isTime(np1)) pps.add(new Object[]{prep, np1, words(npStart, r), low[r], np2, words(r + 1, cEnd)});
                        }
                }
                if (pps.isEmpty()) continue;
                if (!process && (!hasObj || q != cEnd || adv != null)) continue;   // relation: SUBJ VERB OBJ only
                for (Object[] pair : objs)
                    for (Object[] pp : pps) {
                        Term rec = asInstance((Term) pair[0]), obj = asInstance((Term) pair[1]);
                        if (!process && rec != null) continue;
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
                        double sc = base + advScore + (obj != null ? obj.score : 0) + (np != null ? 1 + np.score : 0)
                                    + (np2 != null ? 1 + np2.score : 0)
                                    + (rec != null ? rec.score : 0) + PRIOR_WEIGHT * framePrior(ws, shape);
                        List<String> unknown = new ArrayList<>(subj.unknown);
                        if (rec != null) unknown.addAll(rec.unknown);
                        if (obj != null) unknown.addAll(obj.unknown);
                        if (np != null) unknown.addAll(np.unknown);
                        if (!process) {
                            double fit = fit(t, 1, subj) + fit(t, 2, obj);
                            Atom atom = new Atom("(" + t + " " + subj.kif + " " + obj.kif + ")");
                            boolean physical = possiblyPhysical(subj) || possiblyPhysical(obj);
                            out.add(new CSem(refs, List.of(atom), negated, tense, null, !physical, sc + fit, unknown));
                            continue;
                        }
                        refs.add(new Ref(e, t, Quant.EXISTS, false, 100000 + v, List.of()));
                        String clauseText = words(i, j);
                        List<Assign> assigns = processTypes == null ? null
                            : assignRoles(t, subj, rec, obj, prep, np, subjText, (String) pair[2], (String) pair[3],
                                          pp == null ? null : (String) pp[2], verbDesc, clauseText, sc);
                        if (assigns == null) {                  // no sheet, or no rows for this process: as before
                            for (String[] role : SUBJECT_ROLES) {
                                if (obj != null && role[0].equals("patient")) continue;      // the object is the patient
                                String npRole = np == null ? null : PREPOSITION_ROLES.getOrDefault(prep, generalRule(prep, np, t));
                                if (np != null && npRole == null) continue;
                                Assign a = new Assign(role[0], obj != null ? "patient" : null, rec != null ? "destination" : null,
                                                      npRole, List.of(), Double.parseDouble(role[1]));
                                a = secondPhrase(a, e, t, prep, np, prep2, np2);
                                if (a != null) out.add(eventReading(a, e, t, subj, rec, obj, np, adv, refs, negated, tense, sc, unknown));
                            }
                        } else {
                            for (Assign a0 : assigns) {
                                Assign a = secondPhrase(a0, e, t, prep, np, prep2, np2);
                                if (a != null) out.add(eventReading(a, e, t, subj, rec, obj, np, adv, refs, negated, tense, sc, unknown));
                            }
                        }
                    }
            }
        }
    }

    /**
     * A participant in an event is an instance: a bare noun read as its class
     * ("eats eggs", "with bacon": BirdEgg, Bacon) becomes some instance of it,
     * (exists (?E) (and (instance ?E BirdEgg) ...)).
     */
    private Term asInstance(Term f) {
        if (f == null || f.constant == null || !f.kif.equals(f.constant) || !tax.isClass(f.constant)) return f;
        String var = "?@ni" + f.constant;
        varClass.put(var, f.constant);
        Ref r = new Ref(var, f.constant, Quant.EXISTS, false, 50000 + Math.abs(f.constant.hashCode() % 10000), List.of());
        List<Ref> refs = new ArrayList<>(f.refs);
        refs.add(r);
        return new Term(var, f.score, f.unknown, refs, null, f.constant);
    }

    /**
     * Place a second prepositional phrase by the general rules, and settle
     * "through": the path of a motion that goes somewhere ("through the field
     * to the house"), else where it happens ("ran through the fields": located).
     */
    private Assign secondPhrase(Assign a, String e, String proc, String prep, Term np, String prep2, Term np2) {
        String role2 = null;
        if (np2 != null) {
            role2 = generalRule(prep2, np2, proc);
            if (role2 == null) return null;
        }
        String npRole = a.npRole();
        boolean goes = "destination".equals(role2) || "origin".equals(role2);
        if ("through".equals(prep) && "path".equals(npRole) && !goes) npRole = "located";
        if (np2 == null && java.util.Objects.equals(npRole, a.npRole())) return a;
        List<String> conds = new ArrayList<>(a.conds());
        if (np2 != null) conds.add(roleAtom(role2, e, np2.kif));
        return new Assign(a.subjRole(), a.objRole(), a.recRole(), npRole, conds, a.bonus());
    }

    /** Case roles for an event clause's fillers, from a ProcessTypes row or the default rules. */
    private record Assign(String subjRole, String objRole, String recRole, String npRole, List<String> conds, double bonus) {}

    private CSem eventReading(Assign a, String e, String t, Term subj, Term rec, Term obj, Term np, String[] adv,
                              List<Ref> refs, boolean negated, int tense, double sc, List<String> unknown) {
        List<Cond> body = new ArrayList<>();
        double fit = a.bonus;

        body.add(new Atom(roleAtom(a.subjRole, e, subj.kif)));
        fit += roleFit(a.subjRole, t, subj);
        if (obj != null) { body.add(new Atom(roleAtom(a.objRole, e, obj.kif))); fit += roleFit(a.objRole, t, obj); }
        if (rec != null) { body.add(new Atom(roleAtom(a.recRole, e, rec.kif))); fit += roleFit(a.recRole, t, rec); }
        if (np != null) { body.add(new Atom(roleAtom(a.npRole, e, np.kif))); fit += roleFit(a.npRole, t, np); }
        for (String c : a.conds) body.add(new Atom(c));
        if (adv != null) body.add(new Atom(adv[0]));
        return new CSem(refs, body, negated, tense, e, false, sc + fit, unknown);
    }

    /** (role ?E X); "causes" is a relation between processes: (causes X ?E). */
    private static String roleAtom(String role, String e, String filler) {
        return role.equals("causes") ? "(causes " + filler + " " + e + ")" : "(" + role + " " + e + " " + filler + ")";
    }

    /**
     * Match an event clause's fillers against the ProcessTypes rows of the
     * process (or of its nearest ancestor that has rows). Each row that admits
     * the subject, object, recipient and prepositional phrase gives one
     * assignment of case roles. A phrase whose preposition the row does not
     * name is placed by the general preposition rules. If no row admits the
     * reading, it is rejected and the reasons are logged. Returns null if the
     * sheet has no rows for the process or any ancestor (no restriction).
     */
    private List<Assign> assignRoles(String proc, Term subj, Term rec, Term obj, String prep, Term np,
                                     String subjText, String recText, String objText, String npText,
                                     String verbDesc, String clauseText, double score) {
        String gov = processTypes.governing(proc, tax);
        if (gov == null) return null;
        if (np != null && isTime(np)) return List.of();   // "on Thursday" says when, which the date reader handles
        List<Assign> ok = new ArrayList<>();
        List<String> reasons = new ArrayList<>();
        for (ProcessTypes.Row r : processTypes.rowsOf(gov)) {
            List<String> why = new ArrayList<>();
            List<String> conds = new ArrayList<>();
            double bonus = 0;
            // subject
            ProcessTypes.Slot ss = r.subject();
            String sRole = ss.role();
            if (ss.cls().isEmpty()) why.add("the row has no subject");
            else check(subj, ss, "subject", subjText, why, conds);
            if (sRole.isEmpty()) sRole = isA(subj, "AutonomousAgent") ? "agent" : "patient";
            // object(s)
            String oRole = null, rRole = null, nRole = null;
            ProcessTypes.Slot os = r.object(), is = r.indirect();
            if (obj != null && rec == null) {
                if (os.isEmpty()) why.add("the row takes no object, but \"" + objText + "\" is one");
                else if (!os.prep().isEmpty()) why.add("its object is introduced by \"" + os.prep() + "\", not direct");
                else if (check(obj, os, "object", objText, why, conds)) { oRole = role(os, "patient"); bonus += 0.5; }
            } else if (obj != null) {                           // recipient + object
                String ip = firstWord(is.prep());
                if (!is.isEmpty() && (ip.equals("to") || ip.equals("for")) && !os.isEmpty() && os.prep().isEmpty()) {
                    if (check(rec, is, "recipient", recText, why, conds) & check(obj, os, "object", objText, why, conds)) {
                        rRole = role(is, "destination"); oRole = role(os, "patient"); bonus += 1;
                    }
                } else if (!os.isEmpty() && (os.role().equals("destination") || os.role().equals("serviceRecipient"))) {
                    if (check(rec, os, "recipient", recText, why, conds)) { rRole = os.role(); oRole = "patient"; bonus += 0.5; }
                } else if (os.isEmpty()) why.add("the row takes no object, but \"" + recText + "\" and \"" + objText + "\" would be two");
                else why.add("the row names no recipient (no \"to\" or \"for\" phrase) for \"" + recText + "\"");
            }
            // prepositional phrase
            if (np != null && isTime(np))
                why.add("\"" + prep + " " + npText + "\" is a time, which is when the process happens, not one of its case roles");
            else if (np != null) {
                ProcessTypes.Slot match = null;
                if (!is.isEmpty() && firstWord(is.prep()).equals(prep)) match = is;
                else if (obj == null && !os.isEmpty() && firstWord(os.prep()).equals(prep)) match = os;
                if (match != null) {
                    if (check(np, match, "\"" + prep + "\" phrase", npText, why, conds)) {
                        nRole = role(match, generalRuleOr(prep, np, proc, "patient")); bonus += 0.5;
                    }
                } else {
                    nRole = generalRule(prep, np, proc);
                    if (nRole == null)
                        why.add("the row has no \"" + prep + "\" phrase, and no general preposition rule places \""
                                + prep + " " + npText + "\" in " + proc);
                }
            }
            // a row's role the process cannot have (Buying is no Transfer, so no objectTransferred): its patient
            sRole = fitRole(sRole, proc); oRole = fitRole(oRole, proc); rRole = fitRole(rRole, proc); nRole = fitRole(nRole, proc);
            if (why.isEmpty()) ok.add(new Assign(sRole, oRole, rRole, nRole, conds, bonus));
            else reasons.add("line " + r.line() + " (" + rowSummary(r) + "): " + String.join("; ", why));
        }
        String key = clauseText + "|" + proc;
        if (!ok.isEmpty()) acceptedProcesses.merge(key, score, Math::max);
        else {
            Object[] prev = pendingRejections.get(key);
            if (prev != null && (Double) prev[0] >= score) return ok;   // explain the likeliest reading of the words only
            StringBuilder m = new StringBuilder();
            m.append("\"").append(clauseText).append("\": rejected ").append(proc).append(" for \"")
             .append(verbDesc).append(" -- ");
            if (!gov.equals(proc)) m.append("using the rows of its superclass ").append(gov).append(" -- ");
            m.append(reasons.size() == 1 ? "the only row does not fit: " : "no row of " + reasons.size() + " fits: ");
            m.append(String.join(" | ", reasons.subList(0, Math.min(4, reasons.size()))));
            if (reasons.size() > 4) m.append(" | and ").append(reasons.size() - 4).append(" more rows");
            pendingRejections.put(key, new Object[]{score, m.toString()});
        }
        return ok;
    }

    private String fitRole(String role, String proc) {
        if (role == null || role.equals("causes")) return role;
        String d = tax.domain(role, 1);
        if (d == null || !tax.isKnown(d) || tax.isSubclass(proc, d) || proc.equals(d)) return role;
        return role.equals("agent") ? role : "patient";
    }

    private static String role(ProcessTypes.Slot s, String dflt) { return s.role().isEmpty() ? dflt : s.role(); }

    private static String rowSummary(ProcessTypes.Row r) {
        return "subject " + r.subject() + (r.object().isEmpty() ? "" : ", object " + r.object())
               + (r.indirect().isEmpty() ? "" : ", " + r.indirect());
    }

    /**
     * Does the filler fit the slot's class? Adds the slot's attribute as a
     * condition. A filler or class this grammar does not know cannot be
     * checked and is let through; a more general noun ("an animal" for a Human
     * slot) is let through too, since it may denote one.
     */
    private boolean check(Term t, ProcessTypes.Slot s, String position, String text, List<String> why, List<String> conds) {
        String cls = s.cls();
        if (!cls.isEmpty() && (tax.isKnown(cls) || cls.equals("Entity"))) {
            String what = null;
            if (t.constant != null && tax.isKnown(t.constant)) {
                if (!(tax.isInstance(t.constant, cls) || (tax.isClass(t.constant) && tax.isSubclass(t.constant, cls))))
                    what = t.constant;
            } else if (t.varClass != null && tax.isKnown(t.varClass)) {
                if (!tax.isSubclass(t.varClass, cls) && !tax.isSubclass(cls, t.varClass)) what = "a " + t.varClass;
            } else if (t.classUnder != null && tax.isKnown(t.classUnder)) {
                what = "a class";
            }
            if (what != null) {
                why.add("the " + position + " \"" + text + "\" is " + what.replaceFirst("^a ([AEIOU])", "an $1")
                        + ", not " + article(cls) + " " + cls);
                return false;
            }
        }
        if (!s.attr().isEmpty()) conds.add("(attribute " + t.kif + " " + s.attr() + ")");
        if (untypedName(t) && !cls.isEmpty() && !cls.equals("Entity"))      // "Smith approves": Smith is a Human
            conds.add("(instance " + t.kif + " " + cls + ")");
        return true;
    }

    private static String article(String cls) { return "AEIOU".indexOf(cls.charAt(0)) >= 0 ? "an" : "a"; }

    /**
     * Is the filler known not to fit argument n of rel? A noun read as a thing
     * with an attribute ("the bill": an Object with the attribute
     * LegislativeBill) is classed only as an Object, which fits nearly
     * anything; the attribute says what it is, so it counts as a misfit
     * wherever the relation asks for something narrower.
     */
    private boolean misfit(String rel, int n, Term t) {
        int f = fit(rel, n, t);
        if (f < 0) return true;
        if (f > 0 || t == null) return false;
        for (Ref r : t.refs)
            if (r.var.equals(t.kif) && "Object".equals(r.cls) && tax.domain(rel, n) != null
                    && !tax.domain(rel, n).equals("Object") && !tax.isSubclass("Object", tax.domain(rel, n)))
                for (String c : r.conds) if (c.startsWith("(attribute ")) return true;
        return false;
    }

    /** A named individual whose type the name did not reveal ("Kyiv", "Smith"). */
    private static boolean untypedName(Term t) {
        for (Ref r : t.refs) if (r.var.equals(t.kif) && r.cls == null) return true;
        return false;
    }

    /** Is the filler a time (a day, a month, a year...)? */
    private boolean isTime(Term t) {
        if (t.constant != null && tax.isKnown(t.constant))
            return tax.isInstance(t.constant, "TimePosition")
                   || (tax.isClass(t.constant) && tax.isSubclass(t.constant, "TimePosition"));
        return t.varClass != null && tax.isKnown(t.varClass) && tax.isSubclass(t.varClass, "TimePosition");
    }

    /** An attribute ("caution"), not a thing. */
    private boolean isAttributeFiller(Term t) {
        if (t.constant != null && tax.isKnown(t.constant)) return !tax.isClass(t.constant) && tax.isInstance(t.constant, "Attribute");
        return t.varClass != null && tax.isKnown(t.varClass) && tax.isSubclass(t.varClass, "Attribute");
    }

    /**
     * Is the filler the name of a relation ("located", "part")? A relation is
     * not something an event happens to, at or with, so it cannot fill a case
     * role: "John fly to located at ?WHERE" has no reading with (destination ?F located).
     */
    private boolean isRelationName(Term t) {
        return t != null && t.constant != null && t.kif.equals(t.constant) && tax.isKnown(t.constant)
               && Character.isLowerCase(t.constant.charAt(0)) && tax.isInstance(t.constant, "Relation");
    }

    /** Is the filler known to be an instance of cls? */
    private boolean isA(Term t, String cls) {
        if (t.constant != null && tax.isKnown(t.constant)) return tax.isInstance(t.constant, cls);
        if (t.varClass != null && tax.isKnown(t.varClass)) return tax.isSubclass(t.varClass, cls);
        return false;
    }

    private String generalRuleOr(String prep, Term np, String proc, String dflt) {
        String r = generalRule(prep, np, proc);
        return r == null ? dflt : r;
    }

    /**
     * The general preposition rules (PrepositionRules.csv), for a phrase
     * whose preposition the process's rows do not name. null: no rule applies.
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

    /** Original words [a, b). */
    private String words(int a, int b) { return String.join(" ", java.util.Arrays.copyOfRange(toks, a, b)); }

    /**
     * Whether a noun phrase can start at token r as the second of two objects:
     * a determiner, possessive, quantifier, pronoun, number or capitalized
     * name, not a bare common noun.
     */
    private boolean fullNounPhraseStart(int r) {
        String w = low[r];
        return DETERMINERS.contains(w) || POSSESSIVE.containsKey(w) || DEICTIC.containsKey(w)
               || NUMBER.matcher(w).matches() || Character.isUpperCase(toks[r].charAt(0)) || toks[r].startsWith("?");
    }

    /** WordNet verb frames per clause shape (bit n = frame n). */
    private static long frames(int... ns) { long m = 0; for (int n : ns) m |= 1L << n; return m; }
    /** "Something/Somebody ----s", "... ----s PP", "... ----s to somebody", "... ----s on something". */
    private static final long INTRANSITIVE = frames(1, 2, 3, 4, 6, 7, 12, 13, 22, 23, 27);
    /** "Somebody ----s something/somebody", with or without a PP. */
    private static final long TRANSITIVE = frames(8, 9, 10, 11, 15, 16, 17, 18, 19, 20, 21, 31);
    /** "Somebody ----s somebody something". */
    private static final long DITRANSITIVE = frames(14);

    /**
     * The prior of a verb sense for a clause shape: unchanged if WordNet lists
     * a frame of that shape for the sense (or no frames at all), else a tenth.
     */
    private static double framePrior(Grammar.WnSense ws, long shape) {
        // an exact (=) mapping names the verb's own process; a subsuming (+) one only a broader class
        double p = ws.mark() == '=' ? ws.prior() * 1.25 : ws.prior();
        if (ws.frames() == 0 || (ws.frames() & shape) != 0) return p;
        return p / 3;            // WordNet lists no frame of this shape for the sense: less likely, not ruled out
    }

    /**
     * Type fit of a case role: the filler's fit as argument 2; the event's
     * class as argument 1 only counts against the reading if it does not fit,
     * so an event clause gains no more per argument than a template does.
     */
    private double roleFit(String role, String process, Term filler) {
        return Math.min(0, tax.fit(role, 1, null, process, null)) + fit(role, 2, filler);
    }

    private int fit(String rel, int n, Term t) {
        return t == null ? 0 : tax.fit(rel, n, t.constant, t.varClass, t.classUnder);
    }

    /** Base forms of a verb form that WordNet has verb senses for: "walks", "walked", "walking" -> walk; "went" -> go. */
    private List<String> verbLemmas(String w) {
        List<String> out = new ArrayList<>();
        for (String c : verbCandidates(w)) if (!grammar.wordNetSenses('v', c).isEmpty()) out.add(c);
        return out;
    }

    /** Possible base forms of a verb form, by verb.exc and regular inflection, unchecked. */
    private java.util.Set<String> verbCandidates(String w) {
        java.util.LinkedHashSet<String> cands = new java.util.LinkedHashSet<>();
        cands.add(w);
        cands.addAll(grammar.exceptionBases('v', w));
        int n = w.length();
        if (w.endsWith("ies") && n > 4) cands.add(w.substring(0, n - 3) + "y");
        if (w.endsWith("es") && n > 3) cands.add(w.substring(0, n - 2));
        if (w.endsWith("s") && n > 2) cands.add(w.substring(0, n - 1));
        if (w.endsWith("ied") && n > 4) cands.add(w.substring(0, n - 3) + "y");
        if (w.endsWith("ed") && n > 3) {
            String stem = w.substring(0, n - 2);
            cands.add(stem);
            cands.add(stem + "e");
            if (stem.length() > 2 && stem.charAt(stem.length() - 1) == stem.charAt(stem.length() - 2))
                cands.add(stem.substring(0, stem.length() - 1));
        }
        if (w.endsWith("ing") && n > 4) {
            String stem = w.substring(0, n - 3);
            cands.add(stem);
            cands.add(stem + "e");
            if (stem.length() > 2 && stem.charAt(stem.length() - 1) == stem.charAt(stem.length() - 2))
                cands.add(stem.substring(0, stem.length() - 1));
        }
        return cands;
    }

    private static Box merge(Box a, Box b) {
        List<Ref> refs = new ArrayList<>(a.refs);
        refs.addAll(b.refs);
        List<Cond> conds = new ArrayList<>(a.conds);
        conds.addAll(b.conds);
        return new Box(refs, conds);
    }

    private static List<Sem> beam(List<Sem> in) {
        in.sort(Comparator.comparingDouble((Sem s) -> -s.score));
        return in.size() > BEAM ? new ArrayList<>(in.subList(0, BEAM)) : in;
    }

    // ------------------------------------------------------------------ template paths

    /**
     * Readings of tokens [from, to) as one template path.
     * functionsOnly: true when reading an argument (only Fn templates, positive);
     * false for a clause (only relations, either polarity).
     */
    private List<Reading> templateSpan(int from, int to, int depth, boolean functionsOnly) {
        return memoized("T" + from + ":" + to + ":" + depth + ":" + functionsOnly, () -> {
            List<Reading> out = new ArrayList<>();
            walk(grammar.root, from, to, depth, functionsOnly, new HashMap<>(), 0, new ArrayList<>(), 0,
                 new java.util.BitSet(), out);
            return out;
        });
    }

    private void walk(Grammar.State st, int pos, int end, int depth, boolean functionsOnly,
                      Map<Integer, Term> args, double score, List<String> unknown, int tense,
                      java.util.BitSet words, List<Reading> out) {
        if (functionsOnly ? !st.reachesFunction : !st.reachesRelation) return;
        if (pos == end && (tense & PENDING_ING) == 0)
            accept(st, depth, functionsOnly, args, score, unknown, tense, words, out);
        for (Map.Entry<String, Grammar.State> e : st.edges.entrySet()) {
            String label = e.getKey();
            Grammar.State next = e.getValue();
            if (!Grammar.isArgLabel(label)) {
                if (pos < end)
                    for (WordMatch m : wordMatches(label, pos, end, tense)) {
                        words.set(pos, pos + m.tokens);
                        walk(next, pos + m.tokens, end, depth, functionsOnly, args, score + m.score, unknown, m.tense,
                             words, out);
                        words.clear(pos, pos + m.tokens);
                    }
                continue;
            }
            Template.Element slot = Template.Element.fromLabel(label);
            if (slot.isList()) {
                walkList(next, pos, end, depth, functionsOnly, args, slot.arg, 0, slot.delim, score, unknown, tense,
                         words, out);
                continue;
            }
            for (int k = pos + 1; k <= end; k++) {
                if (!canFollow(next, k, end)) continue;
                final int kk = k;
                for (Term t : slotTerms(slot, pos, k, depth))
                    withArg(args, slot.arg, t, unknown,
                            () -> walk(next, kk, end, depth, functionsOnly, args, score + t.score, unknown, tense,
                                       words, out));
            }
        }
    }

    /** A way a template word can match the input from pos: how many tokens, score, and resulting tense. */
    private record WordMatch(int tokens, double score, int tense) {}

    /**
     * Matches of a template word, which is written in the present tense,
     * against tensed input:
     *   "is"       is/am/are; was/were (past); will be (future)
     *   "doesn't"  doesn't; didn't (past); will not (future);
     *              is not / was not / will be not + a V-ing to come (negated progressive)
     *   a verb     owns/own; owned, went (past); will own (future);
     *              is/was/will be owning (progressive)
     * The tense found must agree with any found earlier in the same template.
     */
    private List<WordMatch> wordMatches(String label, int pos, int end, int tense) {
        List<WordMatch> out = new ArrayList<>(2);
        boolean pending = (tense & PENDING_ING) != 0;
        String tok = low[pos];
        double m = wordMatch(label, tok);
        if (m > 0 && !pending) out.add(new WordMatch(1, m, tense));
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

    private boolean at(int k, int end, String w) { return k < end && low[k].equals(w); }

    private static void addMatch(List<WordMatch> out, int tokens, int tense, int found) {
        int merged = mergeTense(tense, found);
        if (merged >= 0) out.add(new WordMatch(tokens, tokens, merged));
    }

    /** Combine tense codes; -1 if they name different times. */
    static int mergeTense(int old, int found) {
        int a = old & 3, b = found & 3;
        if (a != 0 && b != 0 && a != b) return -1;
        return (a != 0 ? a : b) | ((old | found) & PROGRESSIVE) | (found & PENDING_ING);
    }

    private final Map<String, Set<String>> labelLemmaCache = new HashMap<>();

    /** Base forms of a template word if it is a verb ("owns" -> own), from WordNet or, without it, by stripping -s. */
    private Set<String> labelLemmas(String label) {
        return labelLemmaCache.computeIfAbsent(label, l -> {
            Set<String> out = new java.util.LinkedHashSet<>(verbLemmas(l));
            if (out.isEmpty() && grammar.wordNetSize('v') == 0 && l.length() > 3 && l.endsWith("s") && !l.endsWith("ss"))
                out.add(l.endsWith("es") ? l.substring(0, l.length() - 2) : l.substring(0, l.length() - 1));
            return out;
        });
    }

    private boolean isIng(String tok, Set<String> lemmas) {
        return tok.endsWith("ing") && sharesLemma(tok, lemmas);
    }

    private boolean sharesLemma(String tok, Set<String> lemmas) {
        for (String c : verbCandidates(tok)) if (lemmas.contains(c)) return true;
        return false;
    }

    /** Run body with argument n bound to t, then undo. */
    private static void withArg(Map<Integer, Term> args, int n, Term t, List<String> unknown, Runnable body) {
        args.put(n, t);
        int mark = unknown.size();
        unknown.addAll(t.unknown);
        body.run();
        while (unknown.size() > mark) unknown.remove(unknown.size() - 1);
        args.remove(n);
    }

    /** Readings of [pos, k) for an argument slot, honouring a suffix such as "%1s" or "%2(s)". */
    private List<Term> slotTerms(Template.Element slot, int pos, int k, int depth) {
        if (slot.suffix.isEmpty()) return readTerm(pos, k, depth);
        List<Term> out = new ArrayList<>();
        if (slot.optionalSuffix) out.addAll(readTerm(pos, k, depth));
        String last = low[k - 1];
        if (last.length() > slot.suffix.length() && last.endsWith(slot.suffix))
            out.addAll(readTermStripped(pos, k, last.substring(0, last.length() - slot.suffix.length())));
        return out;
    }

    /**
     * A list slot: two or more terms separated by the delimiter. With "," or
     * "and" as delimiter, either may separate any two items ("A, B and C").
     */
    private void walkList(Grammar.State next, int pos, int end, int depth, boolean functionsOnly,
                          Map<Integer, Term> args, int from, int count, String delim,
                          double score, List<String> unknown, int tense, java.util.BitSet words,
                          List<Reading> out) {
        boolean commaOrAnd = delim.equals(",") || delim.equals("and");
        for (int k = pos + 1; k <= end; k++) {
            boolean canEnd = count >= 1 && canFollow(next, k, end);
            boolean canGoOn = k < end - 1 && (low[k].equals(delim) || (commaOrAnd && (low[k].equals(",") || low[k].equals("and"))));
            if (!canEnd && !canGoOn) continue;
            for (Term t : readTerm(pos, k, depth)) {
                final int kk = k;
                withArg(args, from + count, t, unknown, () -> {
                    if (canEnd) walk(next, kk, end, depth, functionsOnly, args, score + t.score, unknown, tense, words, out);
                    if (canGoOn) walkList(next, kk + 1, end, depth, functionsOnly, args, from, count + 1, delim,
                                          score + t.score + 0.5, unknown, tense, words, out);
                });
            }
        }
    }

    private void accept(Grammar.State st, int depth, boolean functionsOnly,
                        Map<Integer, Term> args, double score, List<String> unknown, int tense,
                        java.util.BitSet words, List<Reading> out) {
        for (Grammar.Accept a : st.accepts) {
            if (a.isFunction() != functionsOnly) continue;
            if (functionsOnly && a.negated) continue;
            double s = score;
            boolean allFit = true;
            for (Map.Entry<Integer, Term> e : args.entrySet()) {
                Term t = e.getValue();
                int f = tax.fit(a.relation, e.getKey(), t.constant, t.varClass, t.classUnder);
                s += f;
                if (f < 1) allFit = false;
            }
            if (a.wordless && !allFit) continue;      // "%1 %2(s)" needs well-typed arguments
            s += nameBonus(a);
            out.add(new Reading(a, new HashMap<>(args), s, new ArrayList<>(unknown), tense, (java.util.BitSet) words.clone()));
        }
    }

    private final Map<String, Double> nameBonusCache = new HashMap<>();
    private static final Pattern LINKED = Pattern.compile("&%([A-Za-z0-9-]+)");

    /**
     * Several relations can share one English template (part, temporalPart
     * and graphPart all print "%1 is %n a part of %2"). Prefer the one whose
     * name is the template's hyperlinked word ("&%part" -> part), or the
     * linked words run together ("&%proper &%part" -> properPart).
     */
    private double nameBonus(Grammar.Accept a) {
        return nameBonusCache.computeIfAbsent(a.relation + "\t" + a.template, key -> {
            Matcher m = LINKED.matcher(a.template);
            StringBuilder all = new StringBuilder();
            String rel = a.relation.toLowerCase();
            while (m.find()) {
                String w = m.group(1).toLowerCase().replace("-", "");
                if (w.equals(rel)) return 0.25;
                all.append(w);
            }
            return all.toString().equals(rel) ? 0.25 : 0.0;
        });
    }

    /**
     * 1 for an exact match; 0.9 for agreement variants, so that "I want"
     * matches a template printed as "wants" and "I am" matches "is".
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

    /** Prune: could the path continue from state s at token k? */
    private boolean canFollow(Grammar.State s, int k, int end) {
        if (k == end) return s.isAccepting() || s.hasArgEdge();
        if (s.hasArgEdge()) return true;
        for (String label : s.edges.keySet())
            if (wordMatch(label, low[k]) > 0 || !wordMatches(label, k, end, 0).isEmpty()) return true;
        return false;
    }

    // ------------------------------------------------------------------ noun phrases

    /** All readings of tokens [i, k) as a single argument. */
    private List<Term> readTerm(int i, int k, int depth) {
        return memoized("A" + i + ":" + k + ":" + depth, () -> {
            List<Term> out = new ArrayList<>();
            int len = k - i;
            String first = low[i];

            // deictic pronoun
            // "everyone", "someone", "nobody", "no one", "everything": a quantified person or thing
            String qp = len == 1 ? first : len == 2 ? first + " " + low[i + 1] : null;
            if (qp != null && QUANTIFIED_PRONOUNS.containsKey(qp)) {
                String[] q = QUANTIFIED_PRONOUNS.get(qp);
                String var = "?@n" + i + "x" + k;
                varClass.put(var, "=" + q[2]);
                Ref r = new Ref(var, q[1], Quant.valueOf(q[0]), false, i, List.of());
                out.add(new Term(var, KNOWN + 1, List.of(), List.of(r), null, q[1]));
                return out;
            }
            if (len == 1 && DEICTIC.containsKey(first)) {
                Ref r = deictic(first);
                out.add(new Term(r.var, KNOWN + 0.5, List.of(), List.of(r), null, r.cls));
            }
            // a person's name: a capitalized first name, and any capitalized words after it
            if (Character.isUpperCase(toks[i].charAt(0)) && grammar.firstName(low[i]) != null) {
                boolean allCaps = true;
                for (int p = i; p < k; p++) allCaps &= Character.isUpperCase(toks[p].charAt(0)) && Character.isLetter(toks[p].charAt(0));
                if (allCaps && len <= 3 && namedIndividuals) {      // chat: one constant per name across statements
                    String name = String.join(" ", java.util.Arrays.copyOfRange(toks, i, k));
                    Term t = individual(name, "Human", i, KNOWN + 0.5 * len + PRIOR_WEIGHT + 0.25);
                    out.add(new Term(t.kif, t.score, List.of(), t.refs, null, "Human"));
                } else if (allCaps && len <= 3) {
                    String name = String.join(" ", java.util.Arrays.copyOfRange(toks, i, k));
                    String var = "?@nm" + name.replaceAll("[^A-Za-z0-9]", "");
                    varClass.put(var, "=" + (len == 1 ? name.replaceAll("[^A-Za-z0-9]", "").toUpperCase()
                                                      : NamedEntities.initials(name)));
                    Ref r = new Ref(var, "Human", Quant.DEF, false, i, List.of("(names \"" + name + "\" " + var + ")"));
                    out.add(new Term(var, KNOWN + 0.5 * len + PRIOR_WEIGHT + 0.25, List.of(), List.of(r), null, "Human"));
                }
            }
            // a proper name that SUMO and WordNet don't know: "Narendra Modi", "Roaring Creek"
            namedEntity(i, k, out);

            // number or variable
            if (len == 1 && NUMBER.matcher(toks[i]).matches())
                out.add(number(toks[i]));
            if (len == 1 && toks[i].startsWith("?") && toks[i].length() > 1)
                out.add(new Term(toks[i].toUpperCase(), 2, List.of(), List.of(), null, null));

            // the whole span is a known phrase: a constant
            String wholeKey = join(i, k);
            List<String> whole = grammar.lookupTerm(wholeKey);
            for (String sym : whole)
                out.add(new Term(sym, KNOWN + 0.5 * len + PRIOR_WEIGHT * grammar.prior(wholeKey, sym),
                                 List.of(), List.of(), sym, null));

            // determiner or possessive + noun
            if (len >= 2 && whole.isEmpty() && (DETERMINERS.contains(first) || POSSESSIVE.containsKey(first)))
                nounPhrase(i, k, out);

            // bare plural: "cars" -> an indefinite ?C, (instance ?C Automobile); an unknown
            // lower-case plural names a new class ("widgets" -> Widget), a capitalized one stays a name
            if (whole.isEmpty() && !DETERMINERS.contains(first) && !POSSESSIVE.containsKey(first)
                    && !singulars(low[k - 1]).isEmpty()) {
                List<Nominal> classes = nounClasses(i, k);
                List<String> unknown = List.of();
                double sc = KNOWN + 0.5 * len - 0.25;
                if (classes.isEmpty() && allowUnknownTerms && inventable(i, k)
                        && Character.isLowerCase(toks[k - 1].charAt(0))) {
                    String cls = camel(i, k, true);
                    classes = List.of(new Nominal(cls, 0, List.of()));
                    unknown = List.of(cls);
                    sc = -2 - 0.75 * (len - 1);
                }
                for (Nominal nm : classes) {
                    String var = "?@n" + i + "x" + k;
                    varClass.put(var, toks[k - 1]);
                    Ref r = new Ref(var, nm.cls, Quant.EXISTS, false, i, withVar(nm.conds, var));
                    out.add(new Term(var, sc + nm.score, unknown, List.of(r), null, nm.cls));
                }
            }

            // nested function term; invented symbols inside it cost extra, and the
            // small fixed cost makes "X is not Y" prefer (not ...) over (SenseInabilityFn Y)
            if (depth < maxFunctionDepth)
                for (Reading r : templateSpan(i, k, depth + 1, true)) {
                    List<Ref> refs = new ArrayList<>();
                    for (Term t : r.args.values()) refs.addAll(t.refs);
                    String fn = r.accept.relation;               // typed by the function's range
                    out.add(new Term(build(r.accept, r.args), r.score - 0.5 - 2 * r.unknown.size(),
                                     r.unknown, refs, null, tax.range(fn), tax.rangeSubclass(fn)));
                }

            // invented constant for a bare unknown phrase
            if (out.isEmpty() && allowUnknownTerms && inventable(i, k)) {
                String sym = camel(i, k);
                if (!sym.isEmpty())
                    out.add(new Term(sym, -2 - 0.75 * (len - 1), List.of(sym), List.of(), sym, null));
            }
            return out;
        });
    }

    /** Clause boundaries: a capital after these may just start the clause. */
    private static final Set<String> CLAUSE_OPENERS = Set.of("if", "then", "and", "or", ",", ";", ":");

    /**
     * Readings of [i, k) as a proper name SUMO and WordNet don't know (see
     * NamedEntities). A name with a kind ("Roaring Creek", "Lake Tahoe",
     * "Acme Inc.") is a referent of that class, named: (instance ?RC Creek)
     * (names "Roaring Creek" ?RC). A person's full name is an individual
     * constant: (instance NarendraModi Human) (names "Narendra Modi"
     * NarendraModi). A single unknown capitalized word is a named individual
     * of no stated type, or more weakly a person.
     */
    private void namedEntity(int i, int k, List<Term> out) {
        int len = k - i;
        if (len > 6 || !NamedEntities.capitalized(toks[i]) || !NamedEntities.capitalized(toks[k - 1])) return;
        for (int p = i; p < k; p++)
            if (!NamedEntities.capitalized(toks[p]) && !NamedEntities.CONNECTIVES.contains(low[p])) return;
        String f = low[i];
        if (DETERMINERS.contains(f) || POSSESSIVE.containsKey(f) || QUANTIFIERS.containsKey(f) || DEICTIC.containsKey(f)
                || FUNCTION_WORDS.contains(f) || BE.contains(f) || QUANTIFIED_PRONOUNS.containsKey(f)
                || (len >= 2 && QUANTIFIED_PRONOUNS.containsKey(f + " " + low[i + 1]))) return;
        if (!grammar.lookupTerm(join(i, k)).isEmpty()) return;          // SUMO or WordNet has the whole name
        boolean firstName = grammar.firstName(f) != null;
        if (firstName && len == 1) return;                               // "John": the first-name rule
        // at the start of a clause a capital proves nothing: some word must be unknown to the lexicon
        boolean clauseStart = i == 0 || CLAUSE_OPENERS.contains(low[i - 1]);
        double doubt = 0;                 // "Smith approves": a capital that may only start the sentence
        if (clauseStart && !firstName) {
            boolean unknownWord = false;
            for (int p = i; p < k; p++) if (!knownWord(p)) unknownWord = true;
            if (!unknownWord) doubt = 1.5;
        }
        String f0 = NamedEntities.bare(f), last = NamedEntities.bare(low[k - 1]);
        boolean titled = len >= 2 && (NamedEntities.COURTESY_TITLES.contains(f0) || NamedEntities.OFFICE_TITLES.contains(f0));
        int s = titled ? i + 1 : i;
        if (titled && toks[s].equals(".")) s++;
        if (s >= k) return;
        String name = words(s, k).replaceAll("\\s+\\.", ".");
        String why;

        // a name with a kind
        List<String[]> kinds = new ArrayList<>();            // {class, prior}
        if (len >= 2 && !titled) {
            if (NamedEntities.COMPANY_SUFFIXES.contains(last) && tax.isKnown("Corporation"))
                kinds.add(new String[]{"Corporation", "1"});
            else {
                kinds.addAll(kindsOf(low[k - 1]));
                if (kinds.isEmpty() && NamedEntities.PLACE_PREFIXES.contains(f0)) kinds.addAll(kindsOf(f0));
            }
        }
        for (String[] kind : kinds) {
            String var = "?@ne" + i + "x" + k;
            varClass.put(var, "=" + NamedEntities.initials(name));
            Ref r = new Ref(var, kind[0], Quant.DEF, false, i, List.of("(names \"" + name + "\" " + var + ")"));
            out.add(new Term(var, KNOWN + 0.5 * len + 0.25 - doubt + PRIOR_WEIGHT * Double.parseDouble(kind[1]),
                             List.of(), List.of(r), null, kind[0]));
        }
        if (!kinds.isEmpty() || (firstName && !titled)) return;        // "John Smith" is the first-name rule's

        // a person, or for one word an individual of unknown type
        boolean given = NamedEntities.EXTRA_GIVEN_NAMES.contains(f) || (titled && s < k);
        int words = k - s;
        if (titled || words >= 2) {
            if (words > 4) return;
            out.add(person(name, i, KNOWN + 0.5 * len + (given ? 0.5 : 0.25) - doubt));
        } else {
            out.add(individual(name, null, i, KNOWN + 0.25 - doubt));     // typed, if at all, by the slot it fills
            if (given) out.add(person(name, i, KNOWN + 0.5 - doubt));
        }
    }

    /** A named person: an individual constant, or with --strict (no new symbols) a variable. */
    private Term person(String name, int pos, double score) {
        return individual(name, "Human", pos, score);
    }

    private Term individual(String name, String cls, int pos, double score) {
        String sym = name.replaceAll("[^A-Za-z0-9]", "");
        if (sym.isEmpty()) sym = "Name";
        if (!Character.isLetter(sym.charAt(0))) sym = "N" + sym;
        if (!allowUnknownTerms) {
            String var = "?@nm" + sym;
            varClass.put(var, "=" + (name.contains(" ") ? NamedEntities.initials(name) : sym.toUpperCase()));
            Ref r = new Ref(var, cls == null ? "Entity" : cls, Quant.DEF, false, pos,
                            List.of("(names \"" + name + "\" " + var + ")"));
            return new Term(var, score, List.of(), List.of(r), null, cls);
        }
        if (tax.isKnown(sym) && !(cls != null && tax.isInstance(sym, cls)))
            sym = sym + "1";                                          // don't capture a SUMO term of the same name
        Ref r = new Ref(sym, cls, Quant.DEF, false, pos, List.of("(names \"" + name + "\" " + sym + ")"));
        return new Term(sym, score, List.of(sym), List.of(r), null, cls);
    }

    /** SUMO classes of physical things or agents that a common noun names, with their priors ("creek" → Creek). */
    private List<String[]> kindsOf(String word) {
        List<String[]> out = new ArrayList<>();
        for (String sym : grammar.lookupTerm(word)) {
            if (!tax.isClass(sym)) continue;
            if (!(tax.isSubclass(sym, "Object") || tax.isSubclass(sym, "Agent") || tax.isSubclass(sym, "Region"))) continue;
            double prior = grammar.prior(word, sym);
            if (prior < 0.2) continue;
            out.add(new String[]{sym, Double.toString(prior)});
        }
        out.sort(Comparator.comparingDouble((String[] a) -> -Double.parseDouble(a[1])));
        return out.size() > 2 ? out.subList(0, 2) : out;
    }

    /** Are the tokens [a, b) all lower-case? */
    private boolean lowerCase(int a, int b) {
        for (int p = a; p < b; p++) if (!toks[p].equals(low[p])) return false;
        return true;
    }

    /** Does the lexicon know the word at p as an ordinary word (any part of speech)? */
    private boolean knownWord(int p) {
        String w = low[p];
        if (NamedEntities.CONNECTIVES.contains(w)) return true;
        if (!grammar.lookupTerm(w).isEmpty()) return true;
        for (char pos : new char[]{'a', 'r'}) if (!grammar.wordNetSenses(pos, w).isEmpty()) return true;
        for (String lemma : verbLemmas(w)) if (!grammar.wordNetSenses('v', lemma).isEmpty()) return true;
        return false;
    }

    private static Term number(String n) {
        return new Term(n, 2, List.of(), List.of(), null, n.contains(".") ? "RealNumber" : "Integer");
    }

    /** A known term or number whose last word had a suffix removed ("meters" -> "meter"). */
    private List<Term> readTermStripped(int i, int k, String lastStem) {
        List<Term> out = new ArrayList<>();
        if (k - i == 1 && NUMBER.matcher(lastStem).matches()) out.add(number(lastStem));
        String phrase = (k - i > 1 ? join(i, k - 1) + " " : "") + lastStem;
        for (String sym : grammar.lookupTerm(phrase))
            out.add(new Term(sym, KNOWN + 0.5 * (k - i) + PRIOR_WEIGHT * grammar.prior(phrase, sym),
                             List.of(), List.of(), sym, null));
        return out;
    }

    /** A symbol a noun can name a kind of: a class in the taxonomy, or an unplaced capitalized term. */
    private boolean nameable(String sym) {
        return tax.isClass(sym) || (!tax.isKnown(sym) && Character.isUpperCase(sym.charAt(0)));
    }

    /**
     * Determiner or possessive + noun: "a table", "some men", "every primate",
     * "all primates", "no car", "a few books", "the book", "my car".
     */
    private void nounPhrase(int i, int k, List<Term> out) {
        String first = low[i];
        int noun = i + 1;
        Quant quant;
        boolean possessive = POSSESSIVE.containsKey(first);
        if (possessive || first.equals("the")) quant = Quant.DEF;
        else if (first.equals("a") && low[i + 1].equals("few")) { quant = Quant.FEW; noun = i + 2; }
        else quant = QUANTIFIERS.getOrDefault(first, Quant.EXISTS);
        if (noun >= k) return;

        String var = "?@n" + i + "x" + k;
        Ref owner = possessive ? deictic(POSSESSIVE.get(first)) : null;
        double known = KNOWN + 0.5 * (k - i - 1);

        List<Nominal> classes = new ArrayList<>(nounClasses(noun, k));
        if (possessive && k - noun == 1 && RELATIONAL.containsKey(low[noun]))      // "her friend": a person, related
            classes = new ArrayList<>(List.of(new Nominal(RELATIONAL.get(low[noun])[0], 1, List.of())));
        String nounKey = join(noun, k);
        if (!possessive && (quant == Quant.EXISTS || quant == Quant.SOME || quant == Quant.DEF))
            for (String sym : grammar.lookupTerm(nounKey))    // "the arcsine": a constant
                if (!nameable(sym) && !(lowerCase(noun, k) && tax.isInstance(sym, "AutonomousAgent")))  // "the bill" is not Bill
                    out.add(new Term(sym, known - 0.5 + PRIOR_WEIGHT * grammar.prior(nounKey, sym),
                                     List.of(), List.of(), sym, null));
        List<String> unknown = List.of();
        if (classes.isEmpty() && allowUnknownTerms && inventable(noun, k)
                && (out.isEmpty() || possessive)) {
            String cls = camel(noun, k, true);
            if (cls.isEmpty()) return;
            classes.add(new Nominal(cls, 0, List.of()));
            unknown = List.of(cls);
            known = -2 - 0.75 * (k - noun - 1);
        }
        for (Nominal nm : classes) {
            List<String> conds = new ArrayList<>();
            String[] relational = possessive ? RELATIONAL.get(low[k - 1]) : null;
            if (relational != null && !nm.cls.equals(relational[0])) continue;
            if (relational != null) conds.add(relational[1].replace("%X", var).replace("%O", owner.var));
            else if (possessive) conds.add("(possesses " + owner.var + " " + var + ")");
            conds.addAll(withVar(nm.conds, var));
            Ref r = new Ref(var, nm.cls, quant, first.equals("the"), i, conds);
            varClass.put(var, toks[k - 1]);
            List<Ref> refs = possessive ? List.of(owner, r) : List.of(r);
            out.add(new Term(var, known + nm.score + (possessive ? 0.5 : 0), unknown, refs, null, nm.cls));
        }
    }

    /**
     * Classes a noun phrase names, with any adjectives before the head noun:
     * "red sports cars" -> head "sports cars" (trying singular forms of the
     * last word), or "red" + head "sports car"... Each adjective must have an
     * attribute sense in WordNet; each of its (up to three) senses gives a
     * reading. Scores carry the head's and the adjectives' sense priors.
     */
    private List<Nominal> nounClasses(int i, int k) {
        return memoized("N" + i + ":" + k, () -> {
            List<Nominal> out = new ArrayList<>();
            for (int m = i; m < k && m - i <= 3; m++) {          // [i, m) adjectives, [m, k) head noun
                List<String[]> heads = headClasses(m, k);
                if (heads.isEmpty()) continue;
                List<List<String[]>> adjs = new ArrayList<>();
                boolean ok = true;
                for (int a = i; a < m && ok; a++) {
                    List<String[]> senses = attributeSenses('a', low[a], "attribute", "%V", "a" + a);
                    if (senses.isEmpty()) ok = false; else adjs.add(senses);
                }
                if (!ok) continue;
                for (String[] h : heads)
                    for (List<String[]> combo : product(adjs)) {
                        double sc = PRIOR_WEIGHT * Double.parseDouble(h[1]);
                        List<String> conds = new ArrayList<>();
                        if (h[2] != null) conds.add("(attribute %V " + h[2] + ")");
                        for (String[] c : combo) { conds.add(c[0]); sc += PRIOR_WEIGHT * Double.parseDouble(c[1]); }
                        out.add(new Nominal(h[0], sc, conds, h[2] != null));
                    }
            }
            return out;
        });
    }

    /**
     * {class, prior, attribute} for a head noun phrase, trying singular forms
     * of its last word. A noun that names an attribute in SUMO ("physicist" ->
     * Physicist, an instance of Profession) gives its holder's class (Human
     * for a SocialRole such as a Position or Profession, else Object) plus the attribute.
     */
    private List<String[]> headClasses(int i, int k) {
        List<String[]> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String head = k - i > 1 ? join(i, k - 1) + " " : "";
        List<String> forms = new ArrayList<>();
        forms.add(low[k - 1]);
        forms.addAll(singulars(low[k - 1]));
        for (String f : forms) {
            String key = head + f;
            for (String sym : grammar.lookupTerm(key)) {
                String pr = String.valueOf(grammar.prior(key, sym));
                if (nameable(sym) && seen.add(sym)) out.add(new String[]{sym, pr, null});
                else if (!tax.isClass(sym) && tax.isInstance(sym, "Attribute") && seen.add(sym))
                    out.add(new String[]{tax.isInstance(sym, "SocialRole") ? "Human" : "Object", pr, sym});
            }
        }
        return out;
    }

    private static List<String> withVar(List<String> conds, String var) {
        List<String> out = new ArrayList<>();
        for (String c : conds) out.add(c.replace("%V", var));
        return out;
    }

    private static final Map<String, String> IRREGULAR_PLURALS = Map.ofEntries(
        Map.entry("men", "man"), Map.entry("women", "woman"), Map.entry("people", "person"),
        Map.entry("children", "child"), Map.entry("mice", "mouse"), Map.entry("feet", "foot"),
        Map.entry("teeth", "tooth"), Map.entry("geese", "goose"), Map.entry("oxen", "ox"),
        Map.entry("data", "datum"), Map.entry("criteria", "criterion"), Map.entry("phenomena", "phenomenon"));

    /** The most likely singular, for naming a new class ("boxes" -> "box", "widgets" -> "widget"). */
    String singularGuess(String w) {
        String irr = IRREGULAR_PLURALS.get(w);
        if (irr != null) return irr;
        if (singulars(w).isEmpty()) return w;
        if (w.endsWith("ies") && w.length() > 4) return w.substring(0, w.length() - 3) + "y";
        if (w.matches(".*(ch|sh|x|z|ss)es")) return w.substring(0, w.length() - 2);
        return w.substring(0, w.length() - 1);
    }

    /** Possible singulars of an English plural ("primates" -> "primate"); empty if not plural-looking. */
    List<String> singulars(String w) {
        List<String> out = new ArrayList<>(grammar.exceptionBases('n', w));    // noun.exc: "men" -> man
        String irr = IRREGULAR_PLURALS.get(w);
        if (irr != null && !out.contains(irr)) out.add(irr);
        if (!out.isEmpty()) return out;
        if (w.length() < 3 || !w.endsWith("s") || w.endsWith("ss") || w.endsWith("us") || w.endsWith("is")) return out;
        if (w.endsWith("ies") && w.length() > 4) out.add(w.substring(0, w.length() - 3) + "y");
        if (w.endsWith("ves")) { out.add(w.substring(0, w.length() - 3) + "f"); out.add(w.substring(0, w.length() - 3) + "fe"); }
        if (w.endsWith("es")) out.add(w.substring(0, w.length() - 2));
        out.add(w.substring(0, w.length() - 1));
        return out;
    }

    private Ref deictic(String word) {
        String[] d = DEICTIC.get(word);
        return new Ref("?@" + d[0], d[1], Quant.DEF, false, -1, List.of());
    }

    /**
     * May the words [i, k) name a new term? Only a proper noun: every word
     * capitalized ("Roaring Creek", "XJ6"), none a function word. A common noun
     * phrase is never made into a term ("tool used" is not ToolUsed, "six legs"
     * not SixLeg): a sentence the grammar cannot read gets no reading instead,
     * which the LLM simplifier can then rewrite. The first word of a sentence is
     * capitalized anyway, so there it counts only if the lexicon doesn't know it.
     */
    private boolean inventable(int i, int k) {
        for (int p = i; p < k; p++) {
            if (FUNCTION_WORDS.contains(low[p])) return false;
            char c = toks[p].charAt(0);
            if (!Character.isUpperCase(c) && !Character.isDigit(c)) return false;
            if (p == 0 && Character.isUpperCase(c) && knownWord(low[p])) return false;
        }
        return true;
    }

    /** Does the lexicon know the word as an ordinary word (a SUMO term's phrase or a WordNet sense)? */
    private boolean knownWord(String w) {
        if (!grammar.lookupTerm(w).isEmpty()) return true;
        for (char pos : new char[]{'n', 'v', 'a', 'r'}) if (!grammar.wordNetSenses(pos, w).isEmpty()) return true;
        for (String sg : singulars(w)) if (!grammar.lookupTerm(sg).isEmpty()) return true;
        return !verbLemmas(w).isEmpty();
    }

    private String join(int i, int k) { return String.join(" ", java.util.Arrays.copyOfRange(low, i, k)); }

    // ------------------------------------------------------------------ output

    private static String build(Grammar.Accept a, Map<Integer, Term> args) {
        StringBuilder sb = new StringBuilder("(").append(a.relation);
        int last = a.arity;
        for (int n : args.keySet()) last = Math.max(last, n);
        for (int n = 1; n <= last; n++) {
            Term t = args.get(n);
            sb.append(' ').append(t == null ? "?ARG" + n : t.kif);
        }
        return sb.append(')').toString();
    }

    /**
     * SUO-KIF for a box. bound maps the variables already in scope to their
     * classes; they are not quantified again. A definite description ("the
     * book") whose class matches a variable in scope refers to it instead of
     * introducing a new one. With free = true (an antecedent) the box's own
     * variables are left free instead of existentially quantified, and are
     * added to bound so that the consequent can refer to them.
     *
     * outermost is true while no existential, negation or antecedent encloses
     * this box. There an implication leaves its antecedent's variables free,
     * since SUO-KIF reads free variables as universally quantified at the top.
     * Anywhere else the universal is written out: (forall (?X) (=> ...)).
     */
    private String render(Box b, Map<String, String> bound, boolean free, boolean outermost) {
        List<Ref> fresh = new ArrayList<>();
        Map<String, String> scope = new LinkedHashMap<>(bound);
        for (Ref r : b.refs) {
            if (scope.containsKey(r.var) || aliases.containsKey(r.var)) continue;
            if (r.definite) {
                String antecedent = null;
                for (Map.Entry<String, String> e : scope.entrySet())
                    if (e.getValue() != null && r.cls != null
                        && (e.getValue().equals(r.cls) || tax.isSubclass(e.getValue(), r.cls))
                        && sameConds(r, refByVar.get(e.getKey()))) antecedent = e.getKey();
                if (antecedent != null) { aliases.put(r.var, antecedent); continue; }
            }
            scope.put(r.var, r.cls);
            refByVar.put(r.var, r);
            fresh.add(r);
        }
        if (free) bound.putAll(scope);
        List<Ref> vars = new ArrayList<>();
        for (Ref r : fresh) if (r.var.startsWith("?")) vars.add(r);   // a named individual's constant is not quantified
        boolean childOutermost = outermost && !free && vars.isEmpty();

        List<String> parts = new ArrayList<>();
        for (Ref r : fresh) if (r.cls != null) parts.add("(instance " + r.var + " " + r.cls + ")");
        for (Ref r : fresh) parts.addAll(r.conds);
        for (Cond c : b.conds) parts.add(renderCond(c, scope, childOutermost, free ? bound : null));
        String body = and(parts);
        if (free || vars.isEmpty()) return body;
        return "(exists (" + varList(vars) + ") " + body + ")";
    }

    /** Referents by variable, for matching definite descriptions to antecedents. */
    private final Map<String, Ref> refByVar = new HashMap<>();

    /**
     * Can a definite description refer to an antecedent? Its own conditions
     * ("the bill": (attribute ?B LegislativeBill)) must hold of the antecedent
     * as well; with no conditions any antecedent of a fitting class will do.
     */
    private static boolean sameConds(Ref r, Ref antecedent) {
        if (r.conds.isEmpty()) return true;
        if (antecedent == null) return false;
        Set<String> theirs = new HashSet<>();
        for (String c : antecedent.conds) theirs.add(c.replace(antecedent.var, "\u0000"));
        for (String c : r.conds) if (!theirs.contains(c.replace(r.var, "\u0000"))) return false;
        return true;
    }

    private static String varList(List<Ref> refs) {
        StringBuilder vars = new StringBuilder();
        for (Ref r : refs) vars.append(vars.length() == 0 ? "" : " ").append(r.var);
        return vars.toString();
    }

    private String renderCond(Cond c, Map<String, String> bound, boolean outermost) {
        return renderCond(c, bound, outermost, null);
    }

    /**
     * exportTo: in an antecedent, the variables its holdsDuring formulas
     * introduce are left free there too (universally quantified) and made
     * visible to the consequent, so "the book" in "if a book was on a table
     * then I wanted the book" still refers back.
     */
    private String renderCond(Cond c, Map<String, String> bound, boolean outermost, Map<String, String> exportTo) {
        if (c instanceof Atom a) return a.kif;
        if (c instanceof HoldsDuring h)
            return "(holdsDuring " + h.time + " "
                   + (exportTo != null ? render(h.formula, exportTo, true, false) : render(h.formula, bound, false, false)) + ")";
        if (c instanceof Not n) return "(not " + render(n.box, bound, false, false) + ")";
        if (c instanceof Or o) {
            List<String> parts = new ArrayList<>();
            flattenOr(o, bound, parts, outermost);
            return "(or " + String.join(" ", parts) + ")";
        }
        if (c instanceof Few f) return renderFew(f, bound);
        Imp imp = (Imp) c;
        Map<String, String> inner = new LinkedHashMap<>(bound);
        String ant = render(imp.antecedent, inner, true, false);
        String cons = render(imp.consequent, inner, false, outermost);
        String body = "(=> " + ant + " " + cons + ")";
        if (outermost) return body;
        List<String> vars = new ArrayList<>();
        for (String v : inner.keySet()) if (!bound.containsKey(v)) vars.add(v);
        return vars.isEmpty() ? body : "(forall (" + String.join(" ", vars) + ") " + body + ")";
    }

    /**
     * "a few men own a car":
     * (exists (?G) (and (instance ?G Collection) (greaterThan (CardinalityFn ?G) 1)
     *   (forall (?M) (=> (member ?M ?G) (and (instance ?M Man) ...scope...)))))
     */
    private String renderFew(Few f, Map<String, String> bound) {
        Ref m = f.member;
        String g = m.var.replace("?@n", "?@ng");
        varClass.put(g, "Group");
        Map<String, String> inner = new LinkedHashMap<>(bound);
        inner.put(g, "Collection");
        inner.put(m.var, m.cls);
        String scope = render(f.scope, inner, false, false);
        List<String> memberParts = new ArrayList<>();
        memberParts.add("(instance " + m.var + " " + m.cls + ")");
        if (scope.startsWith("(and ")) memberParts.add(scope.substring(5, scope.length() - 1));
        else memberParts.add(scope);
        return "(exists (" + g + ") (and (instance " + g + " Collection) (greaterThan (CardinalityFn " + g + ") 1)"
               + " (forall (" + m.var + ") (=> (member " + m.var + " " + g + ") " + and(memberParts) + "))))";
    }

    private String resolveAliases(String kif) {
        if (aliases.isEmpty()) return kif;
        Matcher m = PLACEHOLDER.matcher(kif);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String v = m.group();
            while (aliases.containsKey(v)) v = aliases.get(v);
            m.appendReplacement(sb, Matcher.quoteReplacement(v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private void flattenOr(Or o, Map<String, String> bound, List<String> parts, boolean outermost) {
        for (Box side : List.of(o.left, o.right)) {
            if (side.refs.isEmpty() && side.conds.size() == 1 && side.conds.get(0) instanceof Or inner)
                flattenOr(inner, bound, parts, outermost);
            else parts.add(render(side, bound, false, outermost));
        }
    }

    private static String and(List<String> parts) {
        return parts.size() == 1 ? parts.get(0) : "(and " + String.join(" ", parts) + ")";
    }

    /** Replace placeholders with readable names: ?I, ?YOU, ?THERE, ?T ("a table"), ?C ("a car"), ?T2 ... */
    private String nameVariables(String kif) { return nameVariables(kif, Set.of()); }

    /** As nameVariables(kif), avoiding the names in reserved (variables already in the text). */
    private String nameVariables(String kif, Set<String> reserved) {
        Map<String, String> names = new LinkedHashMap<>();
        Set<String> used = new HashSet<>(reserved);
        Matcher m = PLACEHOLDER.matcher(kif);
        List<String> order = new ArrayList<>();
        while (m.find()) if (!order.contains(m.group())) order.add(m.group());
        for (String p : order)                         // deictic names first
            if (!p.startsWith("?@n")) { names.put(p, "?" + p.substring(2)); used.add("?" + p.substring(2)); }
        for (String p : order) {
            if (names.containsKey(p)) continue;
            String cls = varClass.getOrDefault(p, "X");
            String base = cls.startsWith("=") ? "?" + cls.substring(1) : "?" + Character.toUpperCase(cls.charAt(0));
            String name = base;
            for (int n = 2; used.contains(name); n++) name = base + n;
            used.add(name);
            names.put(p, name);
        }
        StringBuilder sb = new StringBuilder();
        m = PLACEHOLDER.matcher(kif);
        while (m.find()) m.appendReplacement(sb, Matcher.quoteReplacement(names.get(m.group())));
        m.appendTail(sb);
        lastHeads = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : names.entrySet()) {
            String word = varClass.get(e.getKey());
            if (word != null && !word.startsWith("=") && Character.isLetter(word.charAt(0)) && !tax.isKnown(word))
                lastHeads.put(e.getValue(), word.toLowerCase());
        }
        return sb.toString();
    }

    /** The head words of the variables last named. */
    private Map<String, String> lastHeads = new LinkedHashMap<>();

    /** "my wheel" -> "MyWheel"; drops characters not allowed in SUMO symbols. */
    private String camel(int i, int k) { return camel(i, k, false); }

    /** As camel(i, k); with singular = true a plural last word is made singular ("widgets" -> Widget). */
    private String camel(int i, int k, boolean singular) {
        StringBuilder sb = new StringBuilder();
        for (int p = i; p < k; p++) {
            String w = toks[p];
            if (singular && p == k - 1) {
                String sg = singularGuess(low[p]);
                if (!sg.equals(low[p])) w = sg;
            }
            String clean = w.replaceAll("[^A-Za-z0-9-]", "");
            if (clean.isEmpty()) continue;
            sb.append(Character.toUpperCase(clean.charAt(0))).append(clean.substring(1));
        }
        if (sb.length() > 0 && !Character.isLetter(sb.charAt(0))) sb.insert(0, 'T');
        return sb.toString();
    }

    private static List<String> concat(List<String> a, List<String> b) {
        List<String> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    private static List<String> dedupe(List<String> in) { return new ArrayList<>(new LinkedHashSet<>(in)); }
}
