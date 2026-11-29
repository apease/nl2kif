package englishtokif;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Checks candidate alternate wordings of SUMO format statements:
 * <pre>java englishtokif.Main alt-formats GRAMMAR CANDIDATES.kif REPORT.tsv</pre>
 * The grammar must have been built with CANDIDATES.kif among its extra files. For every
 * candidate (and, as a baseline, the relation's own English templates), several SUMO
 * statements are made from arguments of the relation's argument types: people for agents,
 * objects for objects, instances for attributes, numbers, measures, classes and formulas.
 * Each is written as English, positive and negated, and parsed back. A rendering passes
 * the round trip when a best reading has the relation with each argument in its place.
 * The report lists every rendering, for reading, with its status: PASS, OTHER:relation
 * (another relation has the arguments: the wording is ambiguous), LOWER (the right reading
 * is not among the best), WRONG, NONE (no reading) or FN (a function; written only).
 *
 * Major methods: {@link #run} (the alt-formats command), {@link #check} (one template) and
 * {@link #samples} (the sample arguments). Uses a {@link Grammar}, a {@link Parser} and the
 * grammar's {@link Taxonomy}; called from {@link Main}.
 */
final class AltFormats {

    /**
     * A sample argument: its English phrase, its kind (cls for an instance of a class, const,
     * name, formula, num, measure or string) and its SUMO value.
     */
    record Sample(String phrase, String kind, String value) {}     // kind: cls, const, name, formula, num, measure, string

    private final Grammar grammar;
    private final Taxonomy tax;
    private final Parser parser;
    private final Map<String, String> phraseOf = new HashMap<>();

    //=======================================
    /**
     * Make a checker for a grammar, choosing a short common English phrase for each SUMO
     * symbol to use in the sample sentences.
     *
     * @param grammar the grammar, built with the candidates
     */
    AltFormats(Grammar grammar) {
        this.grammar = grammar;
        this.tax = grammar.taxonomy;
        this.parser = new Parser(grammar).allowUnknownTerms(false).maxResults(20);
        for (Map.Entry<String, List<String>> entry : grammar.lexicon().entrySet()) {
            String phrase = entry.getKey();
            if (phrase.contains("_") || phrase.length() > 20 || phrase.split(" ").length > 2) continue;
            if (phrase.length() < 4 || !phrase.matches("[a-z ]+")) continue;              // no "ltu", "vx"
            String head = phrase.substring(phrase.lastIndexOf(' ') + 1);
            boolean common = false;
            for (char pos : new char[]{'n', 'a'})
                for (Grammar.WnSense sense : grammar.wordNetSenses(pos, phrase)) common |= sense.prior() >= 0.2;
            if (!common && grammar.wordNetSenses('n', head).isEmpty()) continue;
            for (String sym : entry.getValue()) {
                double score = quality(phrase, sym);
                String earlier = phraseOf.get(sym);
                if (earlier == null || score > quality(earlier, sym) + 1e-9) phraseOf.put(sym, phrase);
            }
        }
    }

    //=======================================
    /**
     * Judge how well a phrase names a symbol: its own name is best ("walking" for Walking),
     * then WordNet's prior.
     *
     * @param phrase the phrase
     * @param sym the symbol
     * @return the score; higher is better
     */
    private double quality(String phrase, String sym) {
        String own = Grammar.defaultPhrase(sym);
        double value = grammar.prior(phrase, sym);
        if (own != null && own.equalsIgnoreCase(phrase)) value += 2;
        for (Grammar.WnSense sense : grammar.wordNetSenses('n', phrase)) if (sense.term().equals(sym)) value += sense.prior();
        return value;
    }

    //=======================================
    /**
     * The alt-formats command: check every candidate of a file and write the report. Only
     * relations with a candidate are checked, with their candidates and their own
     * EnglishWrittenLanguage templates. Side effects: writes the report and prints progress on
     * standard error.
     *
     * @param args the command line: the command name, the grammar, the candidates file and
     *        the report file
     * @throws IOException if a file cannot be read or written
     */
    static void run(String[] args) throws IOException {
        Grammar grammar = Main.loadGrammar(Path.of(args[1]));
        Set<String> candidates = new LinkedHashSet<>();
        for (String line : Files.readAllLines(Path.of(args[2]))) {
            java.util.regex.Matcher match = java.util.regex.Pattern.compile("^\\(format EnglishLanguage (\\S+) \"(.*)\"\\)$").matcher(line.strip());
            if (match.matches()) candidates.add(match.group(1) + "\t" + match.group(2));
        }
        AltFormats altFormats = new AltFormats(grammar);
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(Path.of(args[3])))) {
            out.println("status\tkind\trelation\tformat\tpolarity\tsumo\tenglish\treading");
            Map<String, List<Template>> byRel = new LinkedHashMap<>();
            for (Template template : grammar.templates()) byRel.computeIfAbsent(template.relation, key -> new ArrayList<>()).add(template);
            int count = 0;
            for (Map.Entry<String, List<Template>> entry : byRel.entrySet()) {
                boolean any = false;
                for (Template template : entry.getValue()) any |= candidates.contains(template.relation + "\t" + template.source);
                if (!any) continue;
                for (Template template : entry.getValue()) {
                    boolean isCandidate = candidates.contains(template.relation + "\t" + template.source);
                    if (!isCandidate && !"EnglishWrittenLanguage".equals(template.language)) continue;
                    altFormats.check(template, isCandidate ? "candidate" : "original", out);
                    if (++count % 50 == 0) System.err.println(count + " templates checked");
                }
            }
        }
    }

    //=======================================
    /**
     * Check one template: make three sample statements, write each as English (positive, and
     * negated if the template has a negated form), parse it back, and report the outcome.
     * Side effect: writes one report line per rendering.
     *
     * @param template the template
     * @param kind "candidate" or "original", for the report
     * @param out the report
     */
    private void check(Template template, String kind, PrintWriter out) {
        SortedSet<Integer> printed = Main.printedArgs(template);
        if (printed.isEmpty()) return;
        int arity = printed.last();
        List<List<Sample>> pools = new ArrayList<>();
        for (int index = 1; index <= arity; index++) pools.add(samples(template.relation, index));
        for (int pos = 0; pos < 3; pos++) {
            List<Sample> tuple = new ArrayList<>();
            Set<String> used = new HashSet<>();
            for (int index = 0; index < arity; index++) {
                List<Sample> parts = pools.get(index);
                Sample sample = parts.get((pos + index) % parts.size());
                for (int end = 0; end < parts.size() && used.contains(sample.phrase()); end++) sample = parts.get((pos + index + end + 1) % parts.size());
                used.add(sample.phrase());
                tuple.add(sample);
            }
            List<String> phrases = new ArrayList<>();
            for (Sample sample : tuple) phrases.add(sample.phrase());
            String sumo = sumo(template.relation, tuple);
            for (boolean negated : new boolean[]{false, true}) {
                if (!Grammar.usable(template, negated)) continue;
                String english = tidy(Main.render(template, negated, phrases));
                String[] judged = template.isFunction() ? new String[]{"FN", ""} : judge(english, template, tuple, printed, negated);
                out.println(judged[0] + "\t" + kind + "\t" + template.relation + "\t" + template.source + "\t"
                            + (negated ? "neg" : "pos") + "\t" + (negated ? "(not " + sumo + ")" : sumo) + "\t" + english
                            + "\t" + judged[1]);
            }
        }
        out.flush();
    }

    //=======================================
    /**
     * Parse one rendering back and judge it.
     *
     * @param english the rendering
     * @param template the template it was made from
     * @param tuple the sample arguments, in order
     * @param printed the argument numbers the template prints
     * @param negated whether the rendering is the negated form
     * @return the status and the best reading (empty if none)
     */
    private String[] judge(String english, Template template, List<Sample> tuple, SortedSet<Integer> printed, boolean negated) {
        List<Parser.Result> results;
        try { results = parser.parse(english); } catch (RuntimeException error) { results = List.of(); }
        boolean passed = false;
        String reading = "";
        if (!results.isEmpty()) {
            double best = results.get(0).score;
            for (Parser.Result result : results)
                if (result.score >= best - 1e-9 && matches(result.kif, template.relation, tuple, printed, negated)) passed = true;
            reading = results.get(0).kif;
        }
        boolean among = false;
        for (Parser.Result result : results) among |= matches(result.kif, template.relation, tuple, printed, negated);
        String other = results.isEmpty() || passed ? null : competitor(results.get(0).kif, template.relation, tuple, printed, negated);
        String status = passed ? "PASS" : other != null ? "OTHER:" + other : among ? "LOWER" : results.isEmpty() ? "NONE" : "WRONG";
        return new String[]{status, reading};
    }

    //=======================================
    /**
     * Make a rendering a sentence: drop the link markers, tidy the spaces, capitalize it and
     * end it with a period.
     *
     * @param text the rendering
     * @return the sentence
     */
    private static String tidy(String text) {
        String item = text.replaceAll("&%", "").replaceAll("\\s+", " ").strip();
        return item.isEmpty() ? item : Character.toUpperCase(item.charAt(0)) + item.substring(1) + (item.endsWith(".") ? "" : ".");
    }

    //=======================================
    /**
     * Write the sample statement, for the report: classes as ?Xn:Class, formulas as (words).
     *
     * @param rel the relation
     * @param tuple the sample arguments
     * @return the statement
     */
    private String sumo(String rel, List<Sample> tuple) {
        StringBuilder sb = new StringBuilder("(" + rel);
        int varNum = 0;
        for (Sample sample : tuple) {
            sb.append(' ');
            switch (sample.kind()) {
                case "cls" -> sb.append("?X").append(++varNum).append(":").append(sample.value());
                case "name" -> sb.append(sample.value());
                case "formula" -> sb.append("(" + sample.phrase().replace(' ', '_') + ")");
                case "string" -> sb.append('"').append(sample.value()).append('"');
                default -> sb.append(sample.value());
            }
        }
        return sb.append(')').toString();
    }

    // ------------------------------------------------------------------ matching

    //=======================================
    /**
     * Decide whether a reading has the relation with each sample argument in its place, under
     * a negation for the negated form.
     *
     * @param kif the reading
     * @param rel the relation
     * @param tuple the sample arguments
     * @param printed the argument numbers the template prints
     * @param negated whether the rendering is the negated form
     * @return true if it does
     */
    private boolean matches(String kif, String rel, List<Sample> tuple, SortedSet<Integer> printed, boolean negated) {
        Object term;
        try { term = KifCompare.parse(kif); } catch (RuntimeException error) { return false; }
        List<List<?>> atoms = new ArrayList<>(), negatedAtoms = new ArrayList<>();
        Map<String, Set<String>> inst = new HashMap<>(), names = new HashMap<>();
        collect(term, false, atoms, negatedAtoms, inst, names);
        for (List<?> args : negated ? negatedAtoms : atoms) {
            if (args.isEmpty() || !rel.equals(args.get(0)) || args.size() - 1 < printed.last()) continue;
            boolean all = true;
            for (int index : printed) all &= argMatches(args.get(index), tuple.get(index - 1), inst, names);
            if (all) return true;
        }
        return false;
    }

    //=======================================
    /**
     * Find another relation that the reading puts the very same arguments in: then the wording
     * is ambiguous.
     *
     * @param kif the reading
     * @param rel the relation being checked
     * @param tuple the sample arguments
     * @param printed the argument numbers the template prints
     * @param negated whether the rendering is the negated form
     * @return the other relation, or null
     */
    private String competitor(String kif, String rel, List<Sample> tuple, SortedSet<Integer> printed, boolean negated) {
        Object term;
        try { term = KifCompare.parse(kif); } catch (RuntimeException error) { return null; }
        List<List<?>> atoms = new ArrayList<>(), negatedAtoms = new ArrayList<>();
        Map<String, Set<String>> inst = new HashMap<>(), names = new HashMap<>();
        collect(term, false, atoms, negatedAtoms, inst, names);
        for (List<?> args : negated ? negatedAtoms : atoms) {
            if (args.isEmpty() || !(args.get(0) instanceof String relation) || relation.equals(rel) || relation.equals("instance") || relation.equals("names")) continue;
            if (args.size() - 1 < printed.last()) continue;
            boolean all = true;
            for (int index : printed) all &= argMatches(args.get(index), tuple.get(index - 1), inst, names);
            if (all) return relation;
        }
        return null;
    }

    //=======================================
    /**
     * Collect the atomic formulas of a reading, split by whether they are under a negation,
     * and the classes and names of its variables. Side effect: adds to the lists and maps.
     *
     * @param term the reading, as a tree
     * @param under whether the term is under a negation
     * @param atoms the atomic formulas not under a negation
     * @param negated the atomic formulas under a negation
     * @param inst the classes of each variable
     * @param names the names of each variable
     */
    private static void collect(Object term, boolean under, List<List<?>> atoms, List<List<?>> negated,
                                Map<String, Set<String>> inst, Map<String, Set<String>> names) {
        if (!(term instanceof List<?> list) || list.isEmpty()) return;
        Object head = list.get(0);
        if ("not".equals(head)) { for (Object item : list.subList(1, list.size())) collect(item, !under, atoms, negated, inst, names); return; }
        if ("and".equals(head) || "or".equals(head) || "=>".equals(head) || "<=>".equals(head) || "holdsDuring".equals(head)) {
            for (Object item : list.subList(1, list.size())) collect(item, under, atoms, negated, inst, names);
            return;
        }
        if (("exists".equals(head) || "forall".equals(head)) && list.size() == 3) { collect(list.get(2), under, atoms, negated, inst, names); return; }
        if ("instance".equals(head) && list.size() == 3 && list.get(1) instanceof String var && list.get(2) instanceof String cls)
            inst.computeIfAbsent(var, key -> new HashSet<>()).add(cls);
        if ("names".equals(head) && list.size() == 3 && list.get(2) instanceof String var && list.get(1) instanceof String name)
            names.computeIfAbsent(var, key -> new HashSet<>()).add(name.replace("\"", ""));
        (under ? negated : atoms).add(list);
        for (Object item : list.subList(1, list.size())) collect(item, under, atoms, negated, inst, names);   // nested formulas
    }

    //=======================================
    /**
     * Decide whether an argument of an atomic formula is the sample argument: the same
     * constant, a variable of a related class, a variable with the sample name, a formula, or
     * a number or measure of the sample value.
     *
     * @param arg the argument
     * @param sample the sample argument
     * @param inst the classes of each variable
     * @param names the names of each variable
     * @return true if they match
     */
    private boolean argMatches(Object arg, Sample sample, Map<String, Set<String>> inst, Map<String, Set<String>> names) {
        String atom = arg instanceof String text ? text : null;
        switch (sample.kind()) {
            case "formula": return arg instanceof List<?>;
            case "num": return sample.value().equals(atom) || (arg instanceof List<?> && KifCompare.str(arg).contains(" " + sample.value()));
            case "measure": return arg instanceof List<?> && KifCompare.str(arg).contains(sample.value())
                                   || (atom != null && atom.startsWith("?"));
            case "string": return atom != null && atom.replace("\"", "").equals(sample.value());
            case "name":
                if (sample.value().equals(atom)) return true;
                return atom != null && names.getOrDefault(atom, Set.of()).contains(sample.value());
            case "const": return sample.value().equals(atom);
            case "cls":
                if (atom == null) return false;
                if (atom.equals(sample.value())) return true;
                for (String cls : inst.getOrDefault(atom, Set.of()))
                    if (cls.equals(sample.value()) || tax.isSubclass(cls, sample.value()) || tax.isSubclass(sample.value(), cls)) return true;
                return !atom.startsWith("?") && tax.isInstance(atom, sample.value());
            default: return false;
        }
    }

    // ------------------------------------------------------------------ samples

    //=======================================
    /**
     * Make sample arguments for an argument of a relation, from its domain: hand-picked ones
     * for common classes, else classes, attributes, relations or subclasses of the domain.
     *
     * @param rel the relation
     * @param arg the argument number
     * @return the samples (at least one)
     */
    private List<Sample> samples(String rel, int arg) {
        String domainCls = tax.domain(rel, arg);
        String domainSub = tax.domainSubclass(rel, arg);
        if (domainCls == null && domainSub != null) return classSamples(domainSub);
        if (domainCls == null) domainCls = "Entity";
        List<Sample> hand = hand(domainCls);
        if (hand != null) return hand;
        if (domainCls.equals("Class") || domainCls.equals("SetOrClass")) return classSamples("Object");
        if (tax.isSubclass(domainCls, "Attribute") || domainCls.equals("Attribute")) {
            List<Sample> out = attributeSamples(domainCls);
            if (!out.isEmpty()) return out;
        }
        if (tax.isSubclass(domainCls, "Relation") || domainCls.equals("Relation")) return relationSamples(domainCls);
        List<Sample> out = subclassSamples(domainCls);
        if (!out.isEmpty()) return out;
        String own = Grammar.defaultPhrase(domainCls);                 // "a placing under arrest", "a shipping"
        return List.of(new Sample(("aeiou".indexOf(own.charAt(0)) >= 0 ? "an " : "a ") + own, "cls", domainCls));
    }

    //=======================================
    /**
     * The hand-picked samples for common classes.
     *
     * @param cls the domain class
     * @return the samples, or null if the class has none
     */
    private static List<Sample> hand(String cls) {
        Sample john = new Sample("John", "name", "John"), mary = new Sample("Mary", "name", "Mary");
        return switch (cls) {
            case "AutonomousAgent", "CognitiveAgent", "Human", "Agent" -> List.of(john, mary, new Sample("a doctor", "cls", "Human"));
            case "Organism", "Animal" -> List.of(john, mary, new Sample("a dog", "cls", "DomesticDog"));
            case "Process" -> List.of(new Sample("a walk", "cls", "Walking"), new Sample("the repair", "cls", "Repairing"),
                                      new Sample("a meeting", "cls", "Meeting"));
            case "Object", "Physical", "SelfConnectedObject", "CorpuscularObject", "Entity" ->
                List.of(new Sample("a house", "cls", "House"), new Sample("the car", "cls", "Automobile"),
                        new Sample("a chair", "cls", "Chair"));
            case "Formula", "Proposition", "Sentence" -> List.of(new Sample("John walks", "formula", ""),
                new Sample("Mary sings", "formula", ""), new Sample("the dog barks", "formula", ""));
            case "RealNumber", "Number", "Integer", "PositiveInteger", "NonnegativeInteger", "PositiveRealNumber" ->
                List.of(new Sample("5", "num", "5"), new Sample("12", "num", "12"), new Sample("3", "num", "3"));
            case "LengthMeasure" -> List.of(new Sample("5 meters", "measure", "5"), new Sample("2 miles", "measure", "2"));
            case "TimeDuration" -> List.of(new Sample("3 hours", "measure", "3"), new Sample("2 days", "measure", "2"));
            case "CurrencyMeasure" -> List.of(new Sample("10 dollars", "measure", "10"), new Sample("5 euros", "measure", "5"));
            case "MassMeasure" -> List.of(new Sample("5 kilograms", "measure", "5"));
            case "VolumeMeasure" -> List.of(new Sample("2 liters", "measure", "2"));
            case "PhysicalQuantity", "ConstantQuantity" -> List.of(new Sample("5 kilograms", "measure", "5"), new Sample("3 meters", "measure", "3"));
            case "PlaneAngleMeasure" -> List.of(new Sample("30 degrees", "measure", "30"));
            case "Language", "HumanLanguage" -> List.of(new Sample("English", "const", "EnglishLanguage"),
                                                        new Sample("French", "const", "FrenchLanguage"));
            case "SymbolicString" -> List.of(new Sample("\"Bob\"", "string", "Bob"), new Sample("\"Rex\"", "string", "Rex"));
            case "Nation", "GeopoliticalArea", "GeographicArea" -> List.of(new Sample("France", "const", "France"),
                                                                            new Sample("Scotland", "const", "Scotland"));
            case "Organization" -> List.of(new Sample("the company", "cls", "Corporation"), new Sample("the army", "cls", "Army"));
            case "Day" -> List.of(new Sample("Monday", "cls", "Monday"));
            default -> null;
        };
    }

    //=======================================
    /**
     * Up to three subclasses of a class (the class itself included) with good phrases, as
     * instances ("a dog").
     *
     * @param cls the class
     * @return the samples, best first
     */
    private List<Sample> subclassSamples(String cls) {
        List<String[]> found = new ArrayList<>();
        if (phraseOf.containsKey(cls)) found.add(new String[]{cls, phraseOf.get(cls)});
        for (String text : tax.symbols())
            if (!text.equals(cls) && tax.isClass(text) && tax.isSubclass(text, cls) && phraseOf.containsKey(text)) found.add(new String[]{text, phraseOf.get(text)});
        found.sort(Comparator.comparingDouble((String[] items) -> -quality(items[1], items[0])).thenComparing(item -> item[1].length()));
        List<Sample> out = new ArrayList<>();
        for (String[] fields : found) {
            if (out.size() >= 3) break;
            String article = "aeiou".indexOf(fields[1].charAt(0)) >= 0 ? "an " : "a ";
            out.add(new Sample(article + fields[1], "cls", fields[0]));
        }
        return out;
    }

    //=======================================
    /**
     * Up to three subclasses of a class, as class names, for an argument that is a class.
     *
     * @param cls the class
     * @return the samples (or "thing" for the class itself if none has a phrase)
     */
    private List<Sample> classSamples(String cls) {
        List<Sample> out = new ArrayList<>();
        for (Sample sample : subclassSamples(cls)) out.add(new Sample(sample.phrase().replaceFirst("^an? ", ""), "const", sample.value()));
        return out.isEmpty() ? List.of(new Sample("thing", "const", cls)) : out;
    }

    //=======================================
    /**
     * Up to three attributes that are instances of a class, with good phrases.
     *
     * @param cls the attribute class
     * @return the samples, best first
     */
    private List<Sample> attributeSamples(String cls) {
        List<String[]> found = new ArrayList<>();
        for (String text : tax.symbols())
            if (!tax.isClass(text) && tax.isInstance(text, cls) && phraseOf.containsKey(text)) found.add(new String[]{text, phraseOf.get(text)});
        found.sort(Comparator.comparingDouble((String[] items) -> -quality(items[1], items[0])).thenComparing(item -> item[1].length()));
        List<Sample> out = new ArrayList<>();
        for (String[] fields : found) { if (out.size() >= 3) break; out.add(new Sample(fields[1], "const", fields[0])); }
        return out;
    }

    //=======================================
    /**
     * Up to two relations that are instances of a class.
     *
     * @param cls the relation class
     * @return the samples (or the relation part if none has a phrase)
     */
    private List<Sample> relationSamples(String cls) {
        List<Sample> out = new ArrayList<>();
        for (String text : tax.symbols())
            if (out.size() < 2 && Character.isLowerCase(text.charAt(0)) && tax.isInstance(text, cls) && phraseOf.containsKey(text))
                out.add(new Sample(phraseOf.get(text), "const", text));
        return out.isEmpty() ? List.of(new Sample("part", "const", "part")) : out;
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("AltFormats class: check candidate alternate wordings of SUMO format statements");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  c <grammar> <candidates.kif> <report.tsv> - render and parse back every candidate");
        System.out.println("      (the grammar must have been built with the candidates file) and write the report");
        System.out.println("  s <grammar> <relation> <n> - print the sample arguments made for argument n of a relation");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and its arguments; too few arguments or -h prints the help
     * @throws IOException if a file cannot be read or written
     */
    public static void main(String[] args) throws IOException {

        if (args == null || args.length < 4 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        switch (args[0]) {
            case "-c" -> run(new String[]{"alt-formats", args[1], args[2], args[3]});
            case "-s" -> {
                AltFormats altFormats = new AltFormats(Main.loadGrammar(Path.of(args[1])));
                altFormats.samples(args[2], Integer.parseInt(args[3])).forEach(System.out::println);
            }
            default -> showHelp();
        }
    }
}
