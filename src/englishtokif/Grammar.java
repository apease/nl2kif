package englishtokif;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The state transition grammar compiled from SUMO's format templates.
 *
 * The grammar is a directed graph of {@link State}s rooted at {@link #root}. Each
 * transition is labelled either with a literal word ("is", "part", "of") or with an
 * argument ("%1", "%2"). Every template, in its positive and (if it has one) its negated
 * form, is one path from the root to an accepting state. Paths share prefixes, so
 * templates that begin the same way ("%1 is ...", "the ... of %1") share states and are
 * explored together.
 *
 * An accepting state lists the relations whose template ends there, with polarity and
 * arity. Several relations can end at the same state when their templates print the same
 * words (ImpairmentFn and SenseImpairmentFn both print "impairment in %1"); the parser
 * returns one reading for each.
 *
 * The grammar also holds the lexicon: English phrases with the SUMO symbols they name
 * (from termFormat statements, symbol names and WordNet), with a prior for each; the
 * WordNet senses of verbs, adjectives and adverbs; irregular word forms; first names; the
 * {@link Taxonomy}; and the list of .kif files it was built from.
 *
 * Major methods: {@link #addTemplate}, {@link #addTerm}, {@link #addAll} (building, from a
 * {@link KifReader}), {@link #save} and {@link #load} (the grammar file), and the lookups
 * {@link #lookupTerm}, {@link #prior} and {@link #wordNetSenses}. Built by {@link Main}'s
 * build command, with {@link WordNet}; read by {@link Parser}.
 */
public class Grammar {

    /**
     * What a path through the graph means once it is complete: the relation (or function),
     * whether the form is negated, the arity, the template, and whether the template prints
     * no words of its own (as MeasureFn's "%1 %2(s)").
     */
    public static final class Accept {
        public final String relation;
        public final boolean negated;
        public final int arity;
        public final String template;
        /** The template prints no words of its own (e.g. MeasureFn "%1 %2(s)"). */
        public final boolean wordless;

        //=======================================
        /**
         * Make the meaning of a path.
         *
         * @param relation the relation or function
         * @param negated whether the path is the negated form
         * @param arity the template's arity
         * @param template the format string
         * @param wordless whether the template prints no words besides arguments and negation
         */
        public Accept(String relation, boolean negated, int arity, String template, boolean wordless) {
            this.relation = relation; this.negated = negated; this.arity = arity;
            this.template = template; this.wordless = wordless;
        }

        //=======================================
        /**
         * Decide whether the path is for a function (SUMO functions end with "Fn").
         *
         * @return true for a function
         */
        public boolean isFunction() { return relation.endsWith("Fn"); }
    }

    /**
     * A state of the transition graph: its number, its outgoing transitions keyed by label (a
     * lower-case word, or "%n" for argument n), the meanings of the paths that end there, and
     * whether a function or a relation template ends at or below it.
     */
    public static final class State {
        public final int id;
        /** Outgoing edges keyed by label: a lower-case word, or "%n" for argument n. */
        public final Map<String, State> edges = new LinkedHashMap<>();
        public final List<Accept> accepts = new ArrayList<>();
        /** Whether a function / a relation template ends at or below this state (set by computeReach). */
        boolean reachesFunction = true, reachesRelation = true;

        //=======================================
        /**
         * Make a state.
         *
         * @param id its number
         */
        State(int id) { this.id = id; }

        //=======================================
        /**
         * Decide whether a path ends at this state.
         *
         * @return true if the state has meanings
         */
        public boolean isAccepting() { return !accepts.isEmpty(); }

        //=======================================
        /**
         * Decide whether the state has an argument transition.
         *
         * @return true if some outgoing label is an argument or a list
         */
        public boolean hasArgEdge() {
            for (String key : edges.keySet()) if (isArgLabel(key)) return true;
            return false;
        }
    }

    //=======================================
    /**
     * Decide whether a transition label is an argument or a list ("%1", "%2|s?", "%*2|,")
     * rather than a word.
     *
     * @param label the label
     * @return true for an argument or a list
     */
    static boolean isArgLabel(String label) {
        return label.length() > 1 && label.charAt(0) == '%'
               && (Character.isDigit(label.charAt(1)) || label.charAt(1) == '*');
    }

    public final State root;
    private final List<State> states = new ArrayList<>();
    /** Lower-cased phrase -> SUMO symbols that print as that phrase. */
    private final Map<String, List<String>> lexicon = new LinkedHashMap<>();
    /**
     * How strongly a phrase suggests a symbol, 0..1, keyed "phrase\tsymbol".
     * termFormat: 1. Phrase made from the symbol's name: 0.5. WordNet: the
     * share of the word's sense-tagged occurrences (SemCor counts in
     * index.sense, smoothed) whose synset maps to the symbol.
     */
    private final Map<String, Double> priors = new HashMap<>();

    /**
     * A WordNet sense of a verb, adjective or adverb, mapped to SUMO: the SUMO term, the
     * mapping mark, the prior, and for a verb its sentence frames (bit n set for frame n).
     */
    public record WnSense(String term, char mark, double prior, long frames) {
        //=======================================
        /**
         * Make a sense with no verb frames.
         *
         * @param term the SUMO term
         * @param mark the mapping mark (=, +, @, or :, [, ] for the complement)
         * @param prior the sense's share of the word's weight
         */
        public WnSense(String term, char mark, double prior) { this(term, mark, prior, 0L); }

        //=======================================
        /**
         * Decide whether the sense maps to the complement of the term.
         *
         * @return true for the marks :, [ and ]
         */
        public boolean complement() { return mark == ':' || mark == '[' || mark == ']'; }
    }
    /** WordNet lemma -> senses, by part of speech: 'v' verb, 'a' adjective, 'r' adverb. */
    private final Map<Character, Map<String, List<WnSense>>> wordnet = new HashMap<>();
    /** First names (FirstNames.csv): "john" -> "John". A name names a Human: (names "John" ?J). */
    private final Map<String, String> firstNames = new java.util.TreeMap<>();

    //=======================================
    /**
     * Add a first name. Side effect: adds to the grammar.
     *
     * @param name the name, as written
     */
    public void addFirstName(String name) { firstNames.put(name.toLowerCase(), name); }
    private final Map<String, String> genders = new java.util.TreeMap<>();

    //=======================================
    /**
     * Add a first name with its usual sex, "M" or "F" (from FirstNames.csv). Side effect: adds
     * to the grammar.
     *
     * @param name the name, as written
     * @param gender "M", "F", or null or blank if not known
     */
    public void addFirstName(String name, String gender) {
        addFirstName(name);
        if (gender != null && !gender.isBlank()) genders.put(name.toLowerCase(), gender.trim().toUpperCase());
    }

    //=======================================
    /**
     * The usual sex of a first name.
     *
     * @param lower the name, in lower case
     * @return "M", "F", or null if not known
     */
    public String gender(String lower) { return genders.get(lower); }

    //=======================================
    /**
     * Look up a first name.
     *
     * @param lower the name, in lower case
     * @return the name as written, or null if it is not a first name
     */
    public String firstName(String lower) { return firstNames.get(lower); }

    //=======================================
    /**
     * The number of first names.
     *
     * @return the count
     */
    public int firstNameCount() { return firstNames.size(); }

    /** Irregular forms from noun.exc / verb.exc: 'n' or 'v' -> form -> base forms. */
    private final Map<Character, Map<String, List<String>>> exceptions = new HashMap<>();
    /** Original templates, kept for generating English and for saving. */
    private final List<Template> templates = new ArrayList<>();
    /** instance/subclass/domain facts from the ontology. */
    public final Taxonomy taxonomy = new Taxonomy();

    //=======================================
    /**
     * Make an empty grammar, with its root state.
     */
    public Grammar() { root = newState(); }

    //=======================================
    /**
     * Add a new state to the graph. Side effect: adds the state.
     *
     * @return the state
     */
    private State newState() {
        State state = new State(states.size());
        states.add(state);
        return state;
    }

    //=======================================
    /**
     * The states of the graph.
     *
     * @return the states, by number (not modifiable)
     */
    public List<State> states() { return Collections.unmodifiableList(states); }

    //=======================================
    /**
     * The templates the grammar was built from.
     *
     * @return the templates (not modifiable)
     */
    public List<Template> templates() { return Collections.unmodifiableList(templates); }

    //=======================================
    /**
     * The lexicon.
     *
     * @return each lower-case phrase with the symbols it names (not modifiable)
     */
    public Map<String, List<String>> lexicon() { return Collections.unmodifiableMap(lexicon); }

    // ------------------------------------------------------------------ building

    //=======================================
    /**
     * Add both polarities of a template as paths in the graph. A relation form that prints no
     * words at all (documentation's "%n %3" when positive) would match any phrase, so it is
     * left out. A wordless function form (MeasureFn's "%1 %2(s)") is kept, flagged, and only
     * accepted by the parser when every argument fits its domain. Side effect: adds the
     * template, states and meanings.
     *
     * @param template the template
     * @return false if no path was added
     */
    public boolean addTemplate(Template template) {
        templates.add(template);
        boolean added = false;
        for (boolean negated : new boolean[]{false, true}) {
            if (!usable(template, negated)) continue;
            List<Template.Element> path = template.expand(negated);
            addPath(path, new Accept(template.relation, negated, template.arity(), template.source, wordless(template, path)));
            added = true;
        }
        return added;
    }

    //=======================================
    /**
     * Decide whether a path prints no words besides arguments and the negation words "not"
     * and "doesn't".
     *
     * @param template the template (a template with a list is never wordless)
     * @param path the path
     * @return true if it is wordless
     */
    static boolean wordless(Template template, List<Template.Element> path) {
        if (template.hasList()) return false;
        for (Template.Element element : path)
            if (!element.isArg() && !element.isList() && !element.word.equals("not") && !element.word.equals("doesn't")) return false;
        return true;
    }

    //=======================================
    /**
     * Decide whether one polarity of a template becomes a path in the graph.
     *
     * @param template the template
     * @param negated the polarity
     * @return true if the path is added
     */
    public static boolean usable(Template template, boolean negated) {
        if (negated && (!template.hasNegatedForm() || template.isFunction())) return false;
        return template.isFunction() || !wordless(template, template.expand(negated));
    }

    //=======================================
    /**
     * Add a path to the graph, ending with its meaning (once per relation and polarity). Side
     * effect: adds states and the meaning.
     *
     * @param path the elements of the path
     * @param meaning what the path means
     */
    private void addPath(List<Template.Element> path, Accept meaning) {
        State state = root;
        for (Template.Element element : path)
            state = state.edges.computeIfAbsent(element.label(), key -> newState());
        for (Accept accept : state.accepts)
            if (accept.relation.equals(meaning.relation) && accept.negated == meaning.negated) return;
        state.accepts.add(meaning);
    }

    //=======================================
    /**
     * Add an English phrase for a SUMO symbol, with prior 1 (a termFormat statement). Side
     * effect: adds to the lexicon.
     *
     * @param symbol the symbol
     * @param phrase the phrase
     */
    public void addTerm(String symbol, String phrase) { addTerm(symbol, phrase, 1.0); }

    //=======================================
    /**
     * Add an English phrase for a SUMO symbol; if the pair is already there, keep the larger
     * prior. Side effect: adds to the lexicon.
     *
     * @param symbol the symbol
     * @param phrase the phrase (normalized as the parser's input is)
     * @param prior how strongly the phrase suggests the symbol, from 0 to 1
     */
    public void addTerm(String symbol, String phrase, double prior) {
        String key = Tokenizer.key(Tokenizer.tokenizeLower(phrase));
        if (key.isEmpty()) return;
        List<String> symbols = lexicon.computeIfAbsent(key, unused -> new ArrayList<>());
        if (!symbols.contains(symbol)) symbols.add(symbol);
        priors.merge(key + "\t" + symbol, prior, Math::max);
    }

    //=======================================
    /**
     * Set a symbol's prior for a phrase outright, adding the entry if it is missing and
     * putting the symbol first: a preference (data/word-preferences.csv) can outrank a sense
     * that WordNet's frequencies favour. Side effect: changes the lexicon.
     *
     * @param symbol the symbol
     * @param phrase the phrase
     * @param prior the prior
     */
    public void preferTerm(String symbol, String phrase, double prior) {
        String key = Tokenizer.key(Tokenizer.tokenizeLower(phrase));
        if (key.isEmpty()) return;
        List<String> symbols = lexicon.computeIfAbsent(key, unused -> new ArrayList<>());
        symbols.remove(symbol);
        symbols.add(0, symbol);
        priors.put(key + "\t" + symbol, prior);
    }

    //=======================================
    /**
     * The prior of a symbol for a phrase.
     *
     * @param key the phrase, lower-cased and normalized
     * @param symbol the symbol
     * @return the prior, or 0 if the pair is not listed
     */
    public double prior(String key, String symbol) {
        return priors.getOrDefault(key + "\t" + symbol, 0.0);
    }

    //=======================================
    /**
     * Add a WordNet sense of a verb, adjective or adverb. Side effect: adds to the grammar.
     *
     * @param pos the part of speech: v, a or r
     * @param lemma the word
     * @param sense the sense
     */
    public void addWordNetSense(char pos, String lemma, WnSense sense) {
        wordnet.computeIfAbsent(pos, key -> new HashMap<>()).computeIfAbsent(lemma, key -> new ArrayList<>()).add(sense);
    }

    //=======================================
    /**
     * The WordNet senses of a word.
     *
     * @param pos the part of speech: v, a or r
     * @param lemma the word
     * @return the senses (none if it has none)
     */
    public List<WnSense> wordNetSenses(char pos, String lemma) {
        return wordnet.getOrDefault(pos, Map.of()).getOrDefault(lemma, List.of());
    }

    //=======================================
    /**
     * The number of words with WordNet senses of a part of speech.
     *
     * @param pos v, a or r
     * @return the count
     */
    public int wordNetSize(char pos) { return wordnet.getOrDefault(pos, Map.of()).size(); }

    //=======================================
    /**
     * Add an irregular form of a word (from noun.exc or verb.exc). Side effect: adds to the
     * grammar.
     *
     * @param pos n or v
     * @param form the irregular form ("went")
     * @param base its base form ("go")
     */
    public void addException(char pos, String form, String base) {
        List<String> list = exceptions.computeIfAbsent(pos, key -> new HashMap<>()).computeIfAbsent(form, key -> new ArrayList<>());
        if (!list.contains(base)) list.add(base);
    }

    //=======================================
    /**
     * The base forms of an irregular form.
     *
     * @param pos n or v
     * @param form the form
     * @return the base forms (none if it is not irregular)
     */
    public List<String> exceptionBases(char pos, String form) {
        return exceptions.getOrDefault(pos, Map.of()).getOrDefault(form, List.of());
    }

    //=======================================
    /**
     * The symbols a phrase names.
     *
     * @param key the phrase, lower-cased and normalized
     * @return the symbols (none if the phrase is not in the lexicon)
     */
    public List<String> lookupTerm(String key) {
        return lexicon.getOrDefault(key, Collections.emptyList());
    }

    //=======================================
    /**
     * The first phrase found for a symbol, used when writing English.
     *
     * @param symbol the symbol
     * @return the phrase, or null
     */
    public String phraseFor(String symbol) {
        for (Map.Entry<String, List<String>> entry : lexicon.entrySet())
            if (entry.getValue().contains(symbol)) return entry.getKey();
        return null;
    }

    //=======================================
    /**
     * Add everything a reader found: templates, termFormats, the hierarchies, domains and
     * ranges; then mark which states reach functions and relations. Side effect: adds to the
     * grammar and its taxonomy.
     *
     * @param kifReader the reader
     */
    public void addAll(KifReader kifReader) {
        for (Template template : kifReader.templates) addTemplate(template);
        for (KifReader.TermFormat termFormat : kifReader.terms) addTerm(termFormat.symbol(), termFormat.phrase());
        for (KifReader.Pair pair : kifReader.instances) taxonomy.addInstance(pair.first(), pair.second());
        for (KifReader.Pair pair : kifReader.subclasses) taxonomy.addSubclass(pair.first(), pair.second());
        for (KifReader.Domain domain : kifReader.domains) taxonomy.addDomain(domain.relation(), domain.arg(), domain.cls(), domain.subclass());
        for (KifReader.Pair pair : kifReader.subAttributes) taxonomy.addSubAttribute(pair.first(), pair.second());
        for (KifReader.Pair pair : kifReader.subrelations) taxonomy.addSubrelation(pair.first(), pair.second());
        for (KifReader.Domain domain : kifReader.ranges) taxonomy.addRange(domain.relation(), domain.cls(), domain.subclass());
        computeReach();
    }

    //=======================================
    /**
     * Mark each state with whether any function or relation template can end at or below it,
     * so that the parser can skip the parts of the graph that cannot give what it is looking
     * for. The graph is a tree whose states are numbered in the order made, so one pass from
     * the last state to the first suffices. Side effect: sets the marks.
     */
    public void computeReach() {
        for (int index = states.size() - 1; index >= 0; index--) {
            State state = states.get(index);
            boolean function = false, relation = false;
            for (Accept accept : state.accepts) { if (accept.isFunction()) function = true; else relation = true; }
            for (State next : state.edges.values()) { function |= next.reachesFunction; relation |= next.reachesRelation; }
            state.reachesFunction = function;
            state.reachesRelation = relation;
        }
    }

    //=======================================
    /**
     * Give every symbol of the taxonomy that has no phrase one made from its name:
     * PositionalAttribute gives "positional attribute", On gives "on". Side effect: adds to
     * the lexicon, with prior 0.5.
     *
     * @return the number of phrases added
     */
    public int addDefaultPhrases() {
        java.util.Set<String> named = new java.util.HashSet<>();
        lexicon.values().forEach(named::addAll);
        int count = 0;
        for (String sym : new java.util.TreeSet<>(taxonomy.symbols())) {
            if (named.contains(sym)) continue;
            String phrase = defaultPhrase(sym);
            if (phrase.isEmpty() || STOPWORDS.contains(phrase)) continue;
            addTerm(sym, phrase, 0.5);
            count++;
        }
        return count;
    }

    /** Words that drive the sentence grammar and must never be read as terms. */
    static final java.util.Set<String> STOPWORDS = java.util.Set.of(
        "a", "an", "the", "and", "or", "if", "then", "not", "is", "are", "am", "of", "to", "in",
        "i", "me", "my", "you", "your", "here", "there");

    //=======================================
    /**
     * Make lower-case words from a CamelCase symbol; a final "Fn" is dropped.
     *
     * @param sym the symbol
     * @return the words
     */
    public static String defaultPhrase(String sym) {
        String text = sym.endsWith("Fn") && sym.length() > 2 ? sym.substring(0, sym.length() - 2) : sym;
        text = text.replace('_', ' ')
             .replaceAll("([a-z0-9])([A-Z])", "$1 $2")
             .replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2");
        return text.toLowerCase().trim().replaceAll("\\s+", " ");
    }

    //=======================================
    /**
     * Build a grammar from what a reader found.
     *
     * @param kifReader the reader
     * @return the grammar
     */
    public static Grammar fromReader(KifReader kifReader) {
        Grammar grammar = new Grammar();
        grammar.addAll(kifReader);
        return grammar;
    }

    // ------------------------------------------------------------------ save / load

    // The file format is described at save().

    /** The .kif files the grammar was built from (KbFiles), and whether SUMO's development/ files were among them. */
    private final List<KbFiles.Entry> kbFiles = new ArrayList<>();
    private boolean development;

    //=======================================
    /**
     * The .kif files the grammar was built from.
     *
     * @return the files (not modifiable)
     */
    public List<KbFiles.Entry> kbFiles() { return Collections.unmodifiableList(kbFiles); }

    //=======================================
    /**
     * Whether SUMO's development/ files were among the files.
     *
     * @return true if they were
     */
    public boolean development() { return development; }

    //=======================================
    /**
     * Record the .kif files the grammar was built from. Side effect: replaces the record.
     *
     * @param files the files
     * @param dev whether SUMO's development/ files were among them
     */
    public void setKbFiles(List<KbFiles.Entry> files, boolean dev) {
        kbFiles.clear();
        kbFiles.addAll(files);
        development = dev;
    }

    private static final String MAGIC = "SUMO-GRAMMAR";
    private static final int VERSION = 1;

    //=======================================
    /**
     * Write the grammar to a file. The format: UTF-8 text, one record per line, fields
     * separated by tabs:
     * <pre>
     *   SUMO-GRAMMAR  1
     *   KBOPTION  development|sumodir  value
     *   KBFILE    role  file  checksum
     *   TEMPLATE  language  relation  template-string
     *   STATE     id
     *   EDGE      from-id  to-id  label            (word, %n, %n|suffix[?], or %*n|delim)
     *   ACCEPT    state-id  relation  POS|NEG  arity  template-string  WORDLESS|-
     *   TERM      symbol  phrase  prior
     *   WORDNET   v|a|r  lemma  SUMO-term  mark  prior  frames   (frames: bit n = verb frame n, hex)
     *   EXCEPTION n|v  form  base                  (noun.exc, verb.exc)
     *   NAME      first-name  [M|F]                (FirstNames.csv)
     *   INSTANCE  term  class
     *   SUBCLASS  class  parent
     *   SUBATTRIBUTE  attribute  parent
     *   SUBRELATION   relation  parent
     *   RANGE     function  class                  (RANGESUB for rangeSubclass)
     *   DOMAIN    relation  n  class               (DOMAINSUB for domainSubclass)
     * </pre>
     * Lines starting with # are comments. The graph is stored exactly as built, so loading
     * does not compile the templates again. Side effect: replaces the file.
     *
     * @param file the grammar file
     * @throws IOException if the file cannot be written
     */
    public void save(Path file) throws IOException {
        try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            writer.write(MAGIC + "\t" + VERSION + "\n");
            writer.write("# English -> SUO-KIF state transition grammar: "
                    + states.size() + " states, " + templates.size() + " templates, "
                    + lexicon.size() + " term phrases, " + taxonomy.size() + " taxonomy terms\n");
            saveKbFiles(writer, file);
            saveGraph(writer);
            saveWords(writer);
            saveTaxonomy(writer);
        }
    }

    //=======================================
    /**
     * Write the record of the .kif files: whether development/ was used, SUMO's folder, and
     * each file relative to its set (SUMO's checkout, or the grammar's folder for data/*.kif),
     * so that a grammar copied to another machine still names the same files.
     *
     * @param writer the grammar file being written
     * @param file the grammar file's path
     * @throws IOException if the file cannot be written
     */
    private void saveKbFiles(BufferedWriter writer, Path file) throws IOException {
        writer.write(row("KBOPTION", "development", String.valueOf(development)));
        // file names relative to their set (SUMO's checkout, or the grammar's folder for data/*.kif),
        // so that a grammar copied to another machine still names the same files
        Path sumoDir = null;
        for (KbFiles.Entry entry : kbFiles) if (entry.role().equals("sumo")) { sumoDir = entry.path().getParent(); break; }
        if (sumoDir != null) writer.write(row("KBOPTION", "sumodir", sumoDir.toString()));
        Path here = file.toAbsolutePath().getParent();
        for (KbFiles.Entry entry : kbFiles)
            writer.write(row("KBFILE", entry.role(), entry.role().equals("project") && here != null && entry.path().startsWith(here)
                                              ? here.relativize(entry.path()).toString() : entry.shortName(), entry.checksum()));
    }

    //=======================================
    /**
     * Write the templates, the states, the transitions and the meanings.
     *
     * @param writer the grammar file being written
     * @throws IOException if the file cannot be written
     */
    private void saveGraph(BufferedWriter writer) throws IOException {
        for (Template template : templates)
            writer.write(row("TEMPLATE", template.language, template.relation, template.source));
        for (State state : states) writer.write(row("STATE", String.valueOf(state.id)));
        for (State state : states)
            for (Map.Entry<String, State> entry : state.edges.entrySet())
                writer.write(row("EDGE", String.valueOf(state.id), String.valueOf(entry.getValue().id), entry.getKey()));
        for (State state : states)
            for (Accept accept : state.accepts)
                writer.write(row("ACCEPT", String.valueOf(state.id), accept.relation, accept.negated ? "NEG" : "POS",
                            String.valueOf(accept.arity), accept.template, accept.wordless ? "WORDLESS" : "-"));
    }

    //=======================================
    /**
     * Write the lexicon, the WordNet senses, the irregular forms and the first names.
     *
     * @param writer the grammar file being written
     * @throws IOException if the file cannot be written
     */
    private void saveWords(BufferedWriter writer) throws IOException {
        for (Map.Entry<String, List<String>> entry : lexicon.entrySet())
            for (String sym : entry.getValue())
                writer.write(row("TERM", sym, entry.getKey(), fmt(prior(entry.getKey(), sym))));
        for (Map.Entry<Character, Map<String, List<WnSense>>> entry : new java.util.TreeMap<>(wordnet).entrySet())
            for (Map.Entry<String, List<WnSense>> lemma : new java.util.TreeMap<>(entry.getValue()).entrySet())
                for (WnSense sense : lemma.getValue())
                    writer.write(row("WORDNET", String.valueOf(entry.getKey()), lemma.getKey(), sense.term(),
                                String.valueOf(sense.mark()), fmt(sense.prior()), Long.toHexString(sense.frames())));
        for (Map.Entry<Character, Map<String, List<String>>> entry : new java.util.TreeMap<>(exceptions).entrySet())
            for (Map.Entry<String, List<String>> form : new java.util.TreeMap<>(entry.getValue()).entrySet())
                for (String base : form.getValue())
                    writer.write(row("EXCEPTION", String.valueOf(entry.getKey()), form.getKey(), base));
        for (String name : firstNames.values()) {
            String gender = genders.get(name.toLowerCase());
            writer.write(gender == null ? row("NAME", name) : row("NAME", name, gender));
        }
    }

    //=======================================
    /**
     * Write the hierarchies, the ranges and the domains.
     *
     * @param writer the grammar file being written
     * @throws IOException if the file cannot be written
     */
    private void saveTaxonomy(BufferedWriter writer) throws IOException {
        for (String[] items : taxonomy.instanceRows()) writer.write(row("INSTANCE", items[0], items[1]));
        for (String[] items : taxonomy.subclassRows()) writer.write(row("SUBCLASS", items[0], items[1]));
        for (String[] items : taxonomy.subAttributeRows()) writer.write(row("SUBATTRIBUTE", items[0], items[1]));
        for (String[] items : taxonomy.subrelationRows()) writer.write(row("SUBRELATION", items[0], items[1]));
        for (Map.Entry<String, String> entry : taxonomy.range.entrySet()) writer.write(row("RANGE", entry.getKey(), entry.getValue()));
        for (Map.Entry<String, String> entry : taxonomy.rangeSubclass.entrySet())
            writer.write(row("RANGESUB", entry.getKey(), entry.getValue()));
        for (Map.Entry<String, String> entry : taxonomy.domain.entrySet())
            writer.write(row("DOMAIN", entry.getKey().split("#")[0], entry.getKey().split("#")[1], entry.getValue()));
        for (Map.Entry<String, String> entry : taxonomy.domainSubclass.entrySet())
            writer.write(row("DOMAINSUB", entry.getKey().split("#")[0], entry.getKey().split("#")[1], entry.getValue()));
    }

    //=======================================
    /**
     * Read a grammar file written by {@link #save}, and find where its recorded .kif files are
     * on this machine.
     *
     * @param file the grammar file
     * @return the grammar
     * @throws IOException if the file cannot be read or is not a grammar, or a record is bad
     */
    public static Grammar load(Path file) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String first = reader.readLine();
            if (first == null || !first.startsWith(MAGIC))
                throw new IOException(file + " is not a grammar file (missing " + MAGIC + " header)");
            Grammar grammar = new Grammar();               // creates state 0 = root
            List<String[]> kbRows = new ArrayList<>();
            String line;
            int count = 1;
            while ((line = reader.readLine()) != null) {
                count++;
                if (line.isEmpty() || line.startsWith("#")) continue;
                try {
                    grammar.readRecord(line.split("\t", -1), kbRows);
                } catch (RuntimeException error) {
                    throw new IOException(file + ":" + count + ": bad record: " + line, error);
                }
            }
            grammar.computeReach();
            grammar.resolveKbFiles(file, kbRows);
            return grammar;
        }
    }

    //=======================================
    /**
     * Read one record of a grammar file into this grammar. Side effect: adds to the grammar.
     *
     * @param fields the record's fields
     * @param kbRows the KBFILE records, kept to be resolved at the end
     * @throws IOException for an unknown record type
     */
    private void readRecord(String[] fields, List<String[]> kbRows) throws IOException {
        switch (fields[0]) {
            case "TEMPLATE" -> templates.add(new Template(fields[1], fields[2], fields[3]));
            case "KBOPTION" -> {
                if (fields[1].equals("development")) development = Boolean.parseBoolean(fields[2]);
                if (fields[1].equals("sumodir")) recordedSumoDir = fields[2];
            }
            case "KBFILE" -> kbRows.add(fields);
            case "STATE" -> {
                int id = Integer.parseInt(fields[1]);
                while (states.size() <= id) newState();
            }
            case "EDGE" -> state(fields[1]).edges.put(fields[3], state(fields[2]));
            case "ACCEPT" -> state(fields[1]).accepts.add(
                new Accept(fields[2], fields[3].equals("NEG"), Integer.parseInt(fields[4]), fields[5],
                           fields.length > 6 && fields[6].equals("WORDLESS")));
            case "TERM" -> addTerm(fields[1], fields[2], fields.length > 3 ? Double.parseDouble(fields[3]) : 1.0);
            case "WORDNET" -> addWordNetSense(fields[1].charAt(0), fields[2],
                new WnSense(fields[3], fields[4].charAt(0), Double.parseDouble(fields[5]),
                            fields.length > 6 ? Long.parseUnsignedLong(fields[6], 16) : 0L));
            case "EXCEPTION" -> addException(fields[1].charAt(0), fields[2], fields[3]);
            case "NAME" -> addFirstName(fields[1], fields.length > 2 ? fields[2] : null);
            case "INSTANCE" -> taxonomy.addInstance(fields[1], fields[2]);
            case "SUBCLASS" -> taxonomy.addSubclass(fields[1], fields[2]);
            case "SUBATTRIBUTE" -> taxonomy.addSubAttribute(fields[1], fields[2]);
            case "SUBRELATION" -> taxonomy.addSubrelation(fields[1], fields[2]);
            case "RANGE", "RANGESUB" -> taxonomy.addRange(fields[1], fields[2], fields[0].equals("RANGESUB"));
            case "DOMAIN", "DOMAINSUB" -> taxonomy.addDomain(
                fields[1], Integer.parseInt(fields[2]), fields[3], fields[0].equals("DOMAINSUB"));
            default -> throw new IOException("unknown record " + fields[0]);
        }
    }

    private String recordedSumoDir;

    /**
     * Where the recorded files are on this machine: SUMO's files in the
     * checkout the grammar was built from if it is here, else $SUMO_DIR,
     * ~/.nl2kif/sumo, or a sumo folder beside the grammar's; data/*.kif next to
     * the grammar. (Whether they still have the recorded contents is
     * KbFiles.staleness's business.) An absolute path, from an older grammar,
     * is kept as it is.
     */

    //=======================================
    /**
     * Find where the recorded files are on this machine: SUMO's files in the checkout the
     * grammar was built from if it is here, else in $SUMO_DIR, ~/.nl2kif/sumo, or a sumo
     * folder beside the grammar's; data/*.kif next to the grammar. (Whether they still have
     * the recorded contents is for {@link KbFiles#staleness} to say.) An absolute path, from
     * an older grammar, is kept as it is. Side effect: fills the record of files.
     *
     * @param file the grammar file
     * @param rows the KBFILE records
     */
    private void resolveKbFiles(Path file, List<String[]> rows) {
        Path base = file.toAbsolutePath().getParent();
        List<Path> candidates = new ArrayList<>();
        if (recordedSumoDir != null) candidates.add(Path.of(recordedSumoDir));
        String env = System.getenv("SUMO_DIR");
        if (env != null && !env.isBlank()) candidates.add(Path.of(env));
        String home = System.getProperty("user.home");
        String nl2kifHome = System.getenv("NL2KIF_HOME");
        candidates.add(nl2kifHome != null && !nl2kifHome.isBlank() ? Path.of(nl2kifHome, "sumo") : Path.of(home, ".nl2kif", "sumo"));
        if (base != null && base.getParent() != null) candidates.add(base.getParent().resolve("sumo"));
        Path sumoDir = null;
        for (Path path : candidates) if (Files.isRegularFile(path.resolve("Merge.kif"))) { sumoDir = path.toAbsolutePath().normalize(); break; }
        if (sumoDir == null && recordedSumoDir != null) sumoDir = Path.of(recordedSumoDir);
        for (String[] fields : rows) {
            Path path = Path.of(fields[2]);
            if (!path.isAbsolute())
                path = fields[1].equals("project") ? (base == null ? path : base.resolve(path))
                  : (sumoDir == null ? path : sumoDir.resolve(path));
            kbFiles.add(new KbFiles.Entry(fields[1], path.normalize(), fields[3]));
        }
    }

    //=======================================
    /**
     * Get a state by its number, as written in the file.
     *
     * @param id the number, as text
     * @return the state
     * @throws IllegalArgumentException if the state was not declared
     */
    private State state(String id) {
        int index = Integer.parseInt(id);
        if (index >= states.size()) throw new IllegalArgumentException("state " + index + " not declared");
        return states.get(index);
    }

    //=======================================
    /**
     * Write a prior with at most four decimals and no trailing zeros.
     *
     * @param value the prior
     * @return the text
     */
    private static String fmt(double value) {
        String text = String.format(java.util.Locale.ROOT, "%.4f", value);
        return text.replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    //=======================================
    /**
     * Write one record: the fields separated by tabs (tabs and line breaks inside them become
     * spaces), with a final line break.
     *
     * @param fields the fields
     * @return the line
     */
    private static String row(String... fields) {
        StringBuilder sb = new StringBuilder();
        for (int index = 0; index < fields.length; index++) {
            if (index > 0) sb.append('\t');
            sb.append(fields[index].replace('\t', ' ').replace('\n', ' '));
        }
        return sb.append('\n').toString();
    }

    // ------------------------------------------------------------------ inspection

    //=======================================
    /**
     * Write the whole graph readably, for debugging.
     *
     * @return one line per state with its meanings, and one per transition
     */
    public String describe() {
        StringBuilder sb = new StringBuilder();
        for (State state : states) {
            sb.append("q").append(state.id);
            for (Accept accept : state.accepts)
                sb.append("  [accept ").append(accept.negated ? "not " : "").append(accept.relation).append("]");
            sb.append('\n');
            for (Map.Entry<String, State> entry : state.edges.entrySet())
                sb.append("    --").append(entry.getKey()).append("--> q").append(entry.getValue().id).append('\n');
        }
        return sb.toString();
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    public static void showHelp() {

        System.out.println("Grammar class: the state transition grammar compiled from SUMO's format templates");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  s <grammar> - print the size of the grammar");
        System.out.println("  t <grammar> \"<phrase>\" - print the SUMO symbols of an English phrase, with their priors");
        System.out.println("  w <grammar> <v|a|r> <word> - print the WordNet senses of a verb, adjective or adverb");
        System.out.println("  d <grammar> - print the whole graph of states and transitions (long)");
        System.out.println("  p <Symbol> - print the English phrase made from a symbol's name");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and its arguments; no arguments or -h prints the help
     * @throws IOException if the grammar cannot be read
     */
    public static void main(String[] args) throws IOException {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        if (args[0].equals("-p")) { System.out.println(defaultPhrase(args[1])); return; }
        Grammar grammar = Main.loadGrammar(Path.of(args[1]));
        switch (args[0]) {
            case "-s" -> System.out.println(grammar.states().size() + " states, " + grammar.templates().size() + " templates, "
                + grammar.lexicon().size() + " term phrases, " + grammar.taxonomy.size() + " taxonomy terms, "
                + grammar.firstNameCount() + " first names");
            case "-t" -> {
                if (args.length < 3) { showHelp(); return; }
                String key = Tokenizer.key(Tokenizer.tokenizeLower(args[2]));
                for (String symbol : grammar.lookupTerm(key)) System.out.println(symbol + "\t" + grammar.prior(key, symbol));
            }
            case "-w" -> {
                if (args.length < 4) { showHelp(); return; }
                for (WnSense sense : grammar.wordNetSenses(args[2].charAt(0), args[3].toLowerCase()))
                    System.out.println(sense.term() + "\t" + sense.mark() + "\t" + sense.prior());
            }
            case "-d" -> System.out.print(grammar.describe());
            default -> showHelp();
        }
    }
}
