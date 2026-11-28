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
 * State transition grammar compiled from SUMO format templates.
 *
 * The grammar is a directed graph of {@link State}s rooted at {@link #root}.
 * Each edge is labelled either with a literal word ("is", "part", "of") or
 * with an argument slot ("%1", "%2"). Every template, in its positive and (if
 * it has one) its negated form, is one path from the root to an accepting
 * state. Paths share prefixes, so templates that begin the same way
 * ("%1 is ...", "the ... of %1") share states and are explored together.
 *
 * An accepting state lists the relations whose template ends there, with
 * polarity and arity. Several relations can end at the same state when their
 * templates print identically (ImpairmentFn and SenseImpairmentFn both print
 * "impairment in %1"); the parser returns one reading for each.
 *
 * The grammar also holds the lexicon from termFormat statements: English
 * phrase -> SUMO symbol(s).
 */
public class Grammar {

    /** What a path through the graph means once it is complete. */
    public static final class Accept {
        public final String relation;
        public final boolean negated;
        public final int arity;
        public final String template;
        /** The template prints no words of its own (e.g. MeasureFn "%1 %2(s)"). */
        public final boolean wordless;
        public Accept(String relation, boolean negated, int arity, String template, boolean wordless) {
            this.relation = relation; this.negated = negated; this.arity = arity;
            this.template = template; this.wordless = wordless;
        }
        public boolean isFunction() { return relation.endsWith("Fn"); }
    }

    /** A node in the transition graph. */
    public static final class State {
        public final int id;
        /** Outgoing edges keyed by label: a lower-case word, or "%n" for argument n. */
        public final Map<String, State> edges = new LinkedHashMap<>();
        public final List<Accept> accepts = new ArrayList<>();
        /** Whether a function / a relation template ends at or below this state (set by computeReach). */
        boolean reachesFunction = true, reachesRelation = true;
        State(int id) { this.id = id; }
        public boolean isAccepting() { return !accepts.isEmpty(); }
        public boolean hasArgEdge() {
            for (String k : edges.keySet()) if (isArgLabel(k)) return true;
            return false;
        }
    }

    /** True for argument and list slots ("%1", "%2|s?", "%*2|,"); false for words. */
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

    /** A WordNet sense of a verb, adjective or adverb, mapped to SUMO. */
    public record WnSense(String term, char mark, double prior, long frames) {
        public WnSense(String term, char mark, double prior) { this(term, mark, prior, 0L); }
        /** ':' '[' ']' map the synset to the complement of the term. */
        public boolean complement() { return mark == ':' || mark == '[' || mark == ']'; }
    }
    /** WordNet lemma -> senses, by part of speech: 'v' verb, 'a' adjective, 'r' adverb. */
    private final Map<Character, Map<String, List<WnSense>>> wordnet = new HashMap<>();
    /** First names (FirstNames.csv): "john" -> "John". A name names a Human: (names "John" ?J). */
    private final Map<String, String> firstNames = new java.util.TreeMap<>();

    public void addFirstName(String name) { firstNames.put(name.toLowerCase(), name); }
    private final Map<String, String> genders = new java.util.TreeMap<>();
    /** A first name with its usual gender, "M" or "F" (from FirstNames.csv). */
    public void addFirstName(String name, String gender) {
        addFirstName(name);
        if (gender != null && !gender.isBlank()) genders.put(name.toLowerCase(), gender.trim().toUpperCase());
    }
    /** "M", "F", or null if the name's gender is not known. */
    public String gender(String lower) { return genders.get(lower); }
    public String firstName(String lower) { return firstNames.get(lower); }
    public int firstNameCount() { return firstNames.size(); }

    /** Irregular forms from noun.exc / verb.exc: 'n' or 'v' -> form -> base forms. */
    private final Map<Character, Map<String, List<String>>> exceptions = new HashMap<>();
    /** Original templates, kept for generating English and for saving. */
    private final List<Template> templates = new ArrayList<>();
    /** instance/subclass/domain facts from the ontology. */
    public final Taxonomy taxonomy = new Taxonomy();

    public Grammar() { root = newState(); }

    private State newState() {
        State s = new State(states.size());
        states.add(s);
        return s;
    }

    public List<State> states() { return Collections.unmodifiableList(states); }
    public List<Template> templates() { return Collections.unmodifiableList(templates); }
    public Map<String, List<String>> lexicon() { return Collections.unmodifiableMap(lexicon); }

    // ------------------------------------------------------------------ building

    /**
     * Add both polarities of a template as paths in the graph. A relation
     * form that prints no words at all (documentation "%n %3" when positive)
     * would match any phrase, so it is left out. A wordless function form
     * (MeasureFn "%1 %2(s)") is kept, flagged, and only accepted by the
     * parser when every argument fits its domain.
     * @return false if no path was added
     */
    public boolean addTemplate(Template t) {
        templates.add(t);
        boolean added = false;
        for (boolean neg : new boolean[]{false, true}) {
            if (!usable(t, neg)) continue;
            List<Template.Element> path = t.expand(neg);
            addPath(path, new Accept(t.relation, neg, t.arity(), t.source, wordless(t, path)));
            added = true;
        }
        return added;
    }

    /** No words besides slots and negation words ("not", "doesn't"). */
    static boolean wordless(Template t, List<Template.Element> path) {
        if (t.hasList()) return false;
        for (Template.Element e : path)
            if (!e.isArg() && !e.isList() && !e.word.equals("not") && !e.word.equals("doesn't")) return false;
        return true;
    }

    /** Whether one polarity of a template becomes a path in the graph. */
    public static boolean usable(Template t, boolean negated) {
        if (negated && (!t.hasNegatedForm() || t.isFunction())) return false;
        return t.isFunction() || !wordless(t, t.expand(negated));
    }

    private void addPath(List<Template.Element> path, Accept acc) {
        State cur = root;
        for (Template.Element e : path)
            cur = cur.edges.computeIfAbsent(e.label(), k -> newState());
        for (Accept a : cur.accepts)
            if (a.relation.equals(acc.relation) && a.negated == acc.negated) return;
        cur.accepts.add(acc);
    }

    /** Add a termFormat entry: English phrase for a SUMO symbol. */
    public void addTerm(String symbol, String phrase) { addTerm(symbol, phrase, 1.0); }

    /** Add a phrase for a symbol; if it is already there, keep the larger prior. */
    public void addTerm(String symbol, String phrase, double prior) {
        String key = Tokenizer.key(Tokenizer.tokenizeLower(phrase));
        if (key.isEmpty()) return;
        List<String> syms = lexicon.computeIfAbsent(key, k -> new ArrayList<>());
        if (!syms.contains(symbol)) syms.add(symbol);
        priors.merge(key + "\t" + symbol, prior, Math::max);
    }

    /**
     * Set a symbol's prior for a phrase outright, adding the entry if it is
     * missing: a preference (data/word-preferences.csv) can outrank a sense
     * that WordNet's frequencies favour.
     */
    public void preferTerm(String symbol, String phrase, double prior) {
        String key = Tokenizer.key(Tokenizer.tokenizeLower(phrase));
        if (key.isEmpty()) return;
        List<String> syms = lexicon.computeIfAbsent(key, k -> new ArrayList<>());
        syms.remove(symbol);
        syms.add(0, symbol);
        priors.put(key + "\t" + symbol, prior);
    }

    /** Prior of a symbol for a lower-cased phrase key (0 if not listed). */
    public double prior(String key, String symbol) {
        return priors.getOrDefault(key + "\t" + symbol, 0.0);
    }

    public void addWordNetSense(char pos, String lemma, WnSense sense) {
        wordnet.computeIfAbsent(pos, k -> new HashMap<>()).computeIfAbsent(lemma, k -> new ArrayList<>()).add(sense);
    }

    public List<WnSense> wordNetSenses(char pos, String lemma) {
        return wordnet.getOrDefault(pos, Map.of()).getOrDefault(lemma, List.of());
    }

    public int wordNetSize(char pos) { return wordnet.getOrDefault(pos, Map.of()).size(); }

    public void addException(char pos, String form, String base) {
        List<String> l = exceptions.computeIfAbsent(pos, k -> new HashMap<>()).computeIfAbsent(form, k -> new ArrayList<>());
        if (!l.contains(base)) l.add(base);
    }

    public List<String> exceptionBases(char pos, String form) {
        return exceptions.getOrDefault(pos, Map.of()).getOrDefault(form, List.of());
    }

    public List<String> lookupTerm(String key) {
        return lexicon.getOrDefault(key, Collections.emptyList());
    }

    /** First phrase found for a symbol, used when generating English. */
    public String phraseFor(String symbol) {
        for (Map.Entry<String, List<String>> e : lexicon.entrySet())
            if (e.getValue().contains(symbol)) return e.getKey();
        return null;
    }

    /** Add everything a reader found: templates, termFormats, taxonomy, domains. */
    public void addAll(KifReader r) {
        for (Template t : r.templates) addTemplate(t);
        for (KifReader.TermFormat tf : r.terms) addTerm(tf.symbol(), tf.phrase());
        for (KifReader.Pair p : r.instances) taxonomy.addInstance(p.a(), p.b());
        for (KifReader.Pair p : r.subclasses) taxonomy.addSubclass(p.a(), p.b());
        for (KifReader.Domain d : r.domains) taxonomy.addDomain(d.relation(), d.arg(), d.cls(), d.subclass());
        for (KifReader.Pair p : r.subAttributes) taxonomy.addSubAttribute(p.a(), p.b());
        for (KifReader.Pair p : r.subrelations) taxonomy.addSubrelation(p.a(), p.b());
        for (KifReader.Domain d : r.ranges) taxonomy.addRange(d.relation(), d.cls(), d.subclass());
        computeReach();
    }

    /**
     * Mark each state with whether any function / relation template can end
     * at or below it, so the parser can skip the parts of the graph that cannot
     * produce what it is looking for. The graph is a tree, so one post-order
     * pass suffices.
     */
    public void computeReach() {
        for (int i = states.size() - 1; i >= 0; i--) {
            State s = states.get(i);
            boolean fn = false, rel = false;
            for (Accept a : s.accepts) { if (a.isFunction()) fn = true; else rel = true; }
            for (State c : s.edges.values()) { fn |= c.reachesFunction; rel |= c.reachesRelation; }
            s.reachesFunction = fn;
            s.reachesRelation = rel;
        }
    }

    /**
     * Give every instance/subclass term that has no termFormat a phrase made
     * from its name: PositionalAttribute -> "positional attribute", On -> "on".
     * Returns how many phrases were added.
     */
    public int addDefaultPhrases() {
        java.util.Set<String> named = new java.util.HashSet<>();
        lexicon.values().forEach(named::addAll);
        int n = 0;
        for (String sym : new java.util.TreeSet<>(taxonomy.symbols())) {
            if (named.contains(sym)) continue;
            String phrase = defaultPhrase(sym);
            if (phrase.isEmpty() || STOPWORDS.contains(phrase)) continue;
            addTerm(sym, phrase, 0.5);
            n++;
        }
        return n;
    }

    /** Words that drive the sentence grammar and must never be read as terms. */
    static final java.util.Set<String> STOPWORDS = java.util.Set.of(
        "a", "an", "the", "and", "or", "if", "then", "not", "is", "are", "am", "of", "to", "in",
        "i", "me", "my", "you", "your", "here", "there");

    /** CamelCase symbol -> lower-case words. Trailing "Fn" is dropped. */
    public static String defaultPhrase(String sym) {
        String s = sym.endsWith("Fn") && sym.length() > 2 ? sym.substring(0, sym.length() - 2) : sym;
        s = s.replace('_', ' ')
             .replaceAll("([a-z0-9])([A-Z])", "$1 $2")
             .replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2");
        return s.toLowerCase().trim().replaceAll("\\s+", " ");
    }

    public static Grammar fromReader(KifReader r) {
        Grammar g = new Grammar();
        g.addAll(r);
        return g;
    }

    // ------------------------------------------------------------------ save / load

    /*
     * File format: UTF-8 text, one record per line, fields separated by TAB.
     *
     *   SUMO-GRAMMAR  1
     *   TEMPLATE  language  relation  template-string
     *   STATE     id
     *   EDGE      from-id  to-id  label            (word, %n, %n|suffix[?], or %*n|delim)
     *   ACCEPT    state-id  relation  POS|NEG  arity  template-string  WORDLESS|-
     *   TERM      symbol  phrase  prior
     *   WORDNET   v|a|r  lemma  SUMO-term  mark  prior  frames   (verb, adjective, adverb senses;
     *                                                    frames: bit n set = WordNet verb frame n, hex)
     *   EXCEPTION n|v  form  base                       (noun.exc, verb.exc)
     *   NAME      first-name                            (FirstNames.csv)
     *   INSTANCE  term  class
     *   SUBCLASS  class  parent
     *   DOMAIN    relation  n  class               (DOMAINSUB for domainSubclass)
     *   SUBATTRIBUTE  attribute  parent
     *   SUBRELATION   relation  parent
     *   RANGE     function  class                  (RANGESUB for rangeSubclass)
     *
     * Lines starting with # are comments. The graph is stored exactly as
     * built, so loading does not recompile templates.
     */

    /** The .kif files the grammar was built from (KbFiles), and whether SUMO's development/ files were among them. */
    private final List<KbFiles.Entry> kbFiles = new ArrayList<>();
    private boolean development;
    public List<KbFiles.Entry> kbFiles() { return Collections.unmodifiableList(kbFiles); }
    public boolean development() { return development; }
    public void setKbFiles(List<KbFiles.Entry> files, boolean dev) { kbFiles.clear(); kbFiles.addAll(files); development = dev; }

    private static final String MAGIC = "SUMO-GRAMMAR";
    private static final int VERSION = 1;

    public void save(Path file) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            w.write(MAGIC + "\t" + VERSION + "\n");
            w.write("# English -> SUO-KIF state transition grammar: "
                    + states.size() + " states, " + templates.size() + " templates, "
                    + lexicon.size() + " term phrases, " + taxonomy.size() + " taxonomy terms\n");
            w.write(row("KBOPTION", "development", String.valueOf(development)));
            // file names relative to their set (SUMO's checkout, or the grammar's folder for data/*.kif),
            // so that a grammar copied to another machine still names the same files
            Path sumoDir = null;
            for (KbFiles.Entry e : kbFiles) if (e.role().equals("sumo")) { sumoDir = e.path().getParent(); break; }
            if (sumoDir != null) w.write(row("KBOPTION", "sumodir", sumoDir.toString()));
            Path here = file.toAbsolutePath().getParent();
            for (KbFiles.Entry e : kbFiles)
                w.write(row("KBFILE", e.role(), e.role().equals("project") && here != null && e.path().startsWith(here)
                                                  ? here.relativize(e.path()).toString() : e.shortName(), e.checksum()));
            for (Template t : templates)
                w.write(row("TEMPLATE", t.language, t.relation, t.source));
            for (State s : states) w.write(row("STATE", String.valueOf(s.id)));
            for (State s : states)
                for (Map.Entry<String, State> e : s.edges.entrySet())
                    w.write(row("EDGE", String.valueOf(s.id), String.valueOf(e.getValue().id), e.getKey()));
            for (State s : states)
                for (Accept a : s.accepts)
                    w.write(row("ACCEPT", String.valueOf(s.id), a.relation, a.negated ? "NEG" : "POS",
                                String.valueOf(a.arity), a.template, a.wordless ? "WORDLESS" : "-"));
            for (Map.Entry<String, List<String>> e : lexicon.entrySet())
                for (String sym : e.getValue())
                    w.write(row("TERM", sym, e.getKey(), fmt(prior(e.getKey(), sym))));
            for (Map.Entry<Character, Map<String, List<WnSense>>> p : new java.util.TreeMap<>(wordnet).entrySet())
                for (Map.Entry<String, List<WnSense>> e : new java.util.TreeMap<>(p.getValue()).entrySet())
                    for (WnSense ws : e.getValue())
                        w.write(row("WORDNET", String.valueOf(p.getKey()), e.getKey(), ws.term(),
                                    String.valueOf(ws.mark()), fmt(ws.prior()), Long.toHexString(ws.frames())));
            for (Map.Entry<Character, Map<String, List<String>>> p : new java.util.TreeMap<>(exceptions).entrySet())
                for (Map.Entry<String, List<String>> e : new java.util.TreeMap<>(p.getValue()).entrySet())
                    for (String base : e.getValue())
                        w.write(row("EXCEPTION", String.valueOf(p.getKey()), e.getKey(), base));
            for (String name : firstNames.values()) {
                String gd = genders.get(name.toLowerCase());
                w.write(gd == null ? row("NAME", name) : row("NAME", name, gd));
            }
            for (String[] r : taxonomy.instanceRows()) w.write(row("INSTANCE", r[0], r[1]));
            for (String[] r : taxonomy.subclassRows()) w.write(row("SUBCLASS", r[0], r[1]));
            for (String[] r : taxonomy.subAttributeRows()) w.write(row("SUBATTRIBUTE", r[0], r[1]));
            for (String[] r : taxonomy.subrelationRows()) w.write(row("SUBRELATION", r[0], r[1]));
            for (Map.Entry<String, String> e : taxonomy.range.entrySet()) w.write(row("RANGE", e.getKey(), e.getValue()));
            for (Map.Entry<String, String> e : taxonomy.rangeSubclass.entrySet())
                w.write(row("RANGESUB", e.getKey(), e.getValue()));
            for (Map.Entry<String, String> e : taxonomy.domain.entrySet())
                w.write(row("DOMAIN", e.getKey().split("#")[0], e.getKey().split("#")[1], e.getValue()));
            for (Map.Entry<String, String> e : taxonomy.domainSubclass.entrySet())
                w.write(row("DOMAINSUB", e.getKey().split("#")[0], e.getKey().split("#")[1], e.getValue()));
        }
    }

    public static Grammar load(Path file) throws IOException {
        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String first = r.readLine();
            if (first == null || !first.startsWith(MAGIC))
                throw new IOException(file + " is not a grammar file (missing " + MAGIC + " header)");
            Grammar g = new Grammar();               // creates state 0 = root
            List<String[]> kbRows = new ArrayList<>();
            String line;
            int n = 1;
            while ((line = r.readLine()) != null) {
                n++;
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] f = line.split("\t", -1);
                try {
                    switch (f[0]) {
                        case "TEMPLATE" -> g.templates.add(new Template(f[1], f[2], f[3]));
                        case "KBOPTION" -> {
                            if (f[1].equals("development")) g.development = Boolean.parseBoolean(f[2]);
                            if (f[1].equals("sumodir")) g.recordedSumoDir = f[2];
                        }
                        case "KBFILE" -> kbRows.add(f);
                        case "STATE" -> {
                            int id = Integer.parseInt(f[1]);
                            while (g.states.size() <= id) g.newState();
                        }
                        case "EDGE" -> g.state(f[1]).edges.put(f[3], g.state(f[2]));
                        case "ACCEPT" -> g.state(f[1]).accepts.add(
                            new Accept(f[2], f[3].equals("NEG"), Integer.parseInt(f[4]), f[5],
                                       f.length > 6 && f[6].equals("WORDLESS")));
                        case "TERM" -> g.addTerm(f[1], f[2], f.length > 3 ? Double.parseDouble(f[3]) : 1.0);
                        case "WORDNET" -> g.addWordNetSense(f[1].charAt(0), f[2],
                            new WnSense(f[3], f[4].charAt(0), Double.parseDouble(f[5]),
                                        f.length > 6 ? Long.parseUnsignedLong(f[6], 16) : 0L));
                        case "EXCEPTION" -> g.addException(f[1].charAt(0), f[2], f[3]);
                        case "NAME" -> g.addFirstName(f[1], f.length > 2 ? f[2] : null);
                        case "INSTANCE" -> g.taxonomy.addInstance(f[1], f[2]);
                        case "SUBCLASS" -> g.taxonomy.addSubclass(f[1], f[2]);
                        case "SUBATTRIBUTE" -> g.taxonomy.addSubAttribute(f[1], f[2]);
                        case "SUBRELATION" -> g.taxonomy.addSubrelation(f[1], f[2]);
                        case "RANGE", "RANGESUB" -> g.taxonomy.addRange(f[1], f[2], f[0].equals("RANGESUB"));
                        case "DOMAIN", "DOMAINSUB" -> g.taxonomy.addDomain(
                            f[1], Integer.parseInt(f[2]), f[3], f[0].equals("DOMAINSUB"));
                        default -> throw new IOException("unknown record " + f[0]);
                    }
                } catch (RuntimeException ex) {
                    throw new IOException(file + ":" + n + ": bad record: " + line, ex);
                }
            }
            g.computeReach();
            g.resolveKbFiles(file, kbRows);
            return g;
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
        for (Path c : candidates) if (Files.isRegularFile(c.resolve("Merge.kif"))) { sumoDir = c.toAbsolutePath().normalize(); break; }
        if (sumoDir == null && recordedSumoDir != null) sumoDir = Path.of(recordedSumoDir);
        for (String[] f : rows) {
            Path p = Path.of(f[2]);
            if (!p.isAbsolute())
                p = f[1].equals("project") ? (base == null ? p : base.resolve(p))
                  : (sumoDir == null ? p : sumoDir.resolve(p));
            kbFiles.add(new KbFiles.Entry(f[1], p.normalize(), f[3]));
        }
    }

    private State state(String id) {
        int i = Integer.parseInt(id);
        if (i >= states.size()) throw new IllegalArgumentException("state " + i + " not declared");
        return states.get(i);
    }

    private static String fmt(double d) {
        String s = String.format(java.util.Locale.ROOT, "%.4f", d);
        return s.replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    private static String row(String... fields) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) sb.append('\t');
            sb.append(fields[i].replace('\t', ' ').replace('\n', ' '));
        }
        return sb.append('\n').toString();
    }

    // ------------------------------------------------------------------ inspection

    /** Readable dump of the graph, for debugging. */
    public String describe() {
        StringBuilder sb = new StringBuilder();
        for (State s : states) {
            sb.append("q").append(s.id);
            for (Accept a : s.accepts)
                sb.append("  [accept ").append(a.negated ? "not " : "").append(a.relation).append("]");
            sb.append('\n');
            for (Map.Entry<String, State> e : s.edges.entrySet())
                sb.append("    --").append(e.getKey()).append("--> q").append(e.getValue().id).append('\n');
        }
        return sb.toString();
    }
}
