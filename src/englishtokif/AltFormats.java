package englishtokif;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Checks candidate alternate wordings of SUMO format statements.
 *
 * <pre>java englishtokif.Main alt-formats GRAMMAR CANDIDATES.kif REPORT.tsv</pre>
 *
 * GRAMMAR must have been built with CANDIDATES.kif among its extra files.
 * For every candidate (and, as a baseline, the relation's own templates),
 * several SUMO statements are made from arguments of the relation's
 * argument types: people for agents, objects for objects, instances for
 * attributes, numbers, measures, classes and formulas. Each is rendered
 * as English, positive and negated, and parsed back. A candidate passes
 * the round trip when every rendering's best reading has the relation
 * with each argument in its place. The report lists every rendering, for
 * reading.
 */
final class AltFormats {

    record Sample(String phrase, String kind, String value) {}     // kind: cls, const, name, formula, num, measure, string

    private final Grammar g;
    private final Taxonomy tax;
    private final Parser parser;
    private final Map<String, String> phraseOf = new HashMap<>();

    AltFormats(Grammar g) {
        this.g = g;
        this.tax = g.taxonomy;
        this.parser = new Parser(g).allowUnknownTerms(false).maxResults(20);
        for (Map.Entry<String, List<String>> e : g.lexicon().entrySet()) {
            String phrase = e.getKey();
            if (phrase.contains("_") || phrase.length() > 20 || phrase.split(" ").length > 2) continue;
            if (phrase.length() < 4 || !phrase.matches("[a-z ]+")) continue;              // no "ltu", "vx"
            String head = phrase.substring(phrase.lastIndexOf(' ') + 1);
            boolean common = false;
            for (char pos : new char[]{'n', 'a'}) for (Grammar.WnSense ws : g.wordNetSenses(pos, phrase)) common |= ws.prior() >= 0.2;
            if (!common && g.wordNetSenses('n', head).isEmpty()) continue;
            for (String sym : e.getValue()) {
                double pr = quality(phrase, sym);
                String old = phraseOf.get(sym);
                if (old == null || pr > quality(old, sym) + 1e-9) phraseOf.put(sym, phrase);
            }
        }
    }

    /** How well a phrase names a symbol: its own name best ("walking" for Walking), then WordNet's prior. */
    private double quality(String phrase, String sym) {
        String own = Grammar.defaultPhrase(sym);
        double q = g.prior(phrase, sym);
        if (own != null && own.equalsIgnoreCase(phrase)) q += 2;
        for (Grammar.WnSense ws : g.wordNetSenses('n', phrase)) if (ws.term().equals(sym)) q += ws.prior();
        return q;
    }

    static void run(String[] args) throws IOException {
        Grammar g = Main.loadGrammar(Path.of(args[1]));
        Set<String> candidates = new LinkedHashSet<>();
        for (String l : Files.readAllLines(Path.of(args[2]))) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\(format EnglishLanguage (\\S+) \"(.*)\"\\)$").matcher(l.strip());
            if (m.matches()) candidates.add(m.group(1) + "\t" + m.group(2));
        }
        AltFormats a = new AltFormats(g);
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(Path.of(args[3])))) {
            out.println("status\tkind\trelation\tformat\tpolarity\tsumo\tenglish\treading");
            Map<String, List<Template>> byRel = new LinkedHashMap<>();
            for (Template t : g.templates()) byRel.computeIfAbsent(t.relation, k -> new ArrayList<>()).add(t);
            int n = 0;
            for (Map.Entry<String, List<Template>> e : byRel.entrySet()) {
                boolean any = false;
                for (Template t : e.getValue()) any |= candidates.contains(t.relation + "\t" + t.source);
                if (!any) continue;
                for (Template t : e.getValue()) {
                    boolean cand = candidates.contains(t.relation + "\t" + t.source);
                    if (!cand && !"EnglishWrittenLanguage".equals(t.language)) continue;
                    a.check(t, cand ? "candidate" : "original", out);
                    if (++n % 50 == 0) System.err.println(n + " templates checked");
                }
            }
        }
    }

    private void check(Template t, String kind, PrintWriter out) {
        SortedSet<Integer> printed = Main.printedArgs(t);
        if (printed.isEmpty()) return;
        int arity = printed.last();
        List<List<Sample>> pools = new ArrayList<>();
        for (int i = 1; i <= arity; i++) pools.add(samples(t.relation, i));
        for (int k = 0; k < 3; k++) {
            List<Sample> tuple = new ArrayList<>();
            Set<String> used = new HashSet<>();
            for (int i = 0; i < arity; i++) {
                List<Sample> p = pools.get(i);
                Sample s = p.get((k + i) % p.size());
                for (int j = 0; j < p.size() && used.contains(s.phrase()); j++) s = p.get((k + i + j + 1) % p.size());
                used.add(s.phrase());
                tuple.add(s);
            }
            List<String> phrases = new ArrayList<>();
            for (Sample s : tuple) phrases.add(s.phrase());
            String sumo = sumo(t.relation, tuple);
            for (boolean neg : new boolean[]{false, true}) {
                if (!Grammar.usable(t, neg)) continue;
                String english = tidy(Main.render(t, neg, phrases));
                String status, reading = "";
                if (t.isFunction()) status = "FN";
                else {
                    List<Parser.Result> rs;
                    try { rs = parser.parse(english); } catch (RuntimeException ex) { rs = List.of(); }
                    boolean ok = false;
                    if (!rs.isEmpty()) {
                        double best = rs.get(0).score;
                        for (Parser.Result r : rs) if (r.score >= best - 1e-9 && matches(r.kif, t.relation, tuple, printed, neg)) ok = true;
                        reading = rs.get(0).kif;
                    }
                    boolean among = false;
                    for (Parser.Result r : rs) among |= matches(r.kif, t.relation, tuple, printed, neg);
                    String other = rs.isEmpty() || ok ? null : competitor(rs.get(0).kif, t.relation, tuple, printed, neg);
                    status = ok ? "PASS" : other != null ? "OTHER:" + other : among ? "LOWER" : rs.isEmpty() ? "NONE" : "WRONG";
                }
                out.println(status + "\t" + kind + "\t" + t.relation + "\t" + t.source + "\t" + (neg ? "neg" : "pos") + "\t"
                            + (neg ? "(not " + sumo + ")" : sumo) + "\t" + english + "\t" + reading);
            }
        }
        out.flush();
    }

    private static String tidy(String s) {
        String x = s.replaceAll("&%", "").replaceAll("\\s+", " ").strip();
        return x.isEmpty() ? x : Character.toUpperCase(x.charAt(0)) + x.substring(1) + (x.endsWith(".") ? "" : ".");
    }

    private String sumo(String rel, List<Sample> tuple) {
        StringBuilder sb = new StringBuilder("(" + rel);
        int v = 0;
        for (Sample s : tuple) {
            sb.append(' ');
            switch (s.kind()) {
                case "cls" -> sb.append("?X").append(++v).append(":").append(s.value());
                case "name" -> sb.append(s.value());
                case "formula" -> sb.append("(" + s.phrase().replace(' ', '_') + ")");
                case "string" -> sb.append('"').append(s.value()).append('"');
                default -> sb.append(s.value());
            }
        }
        return sb.append(')').toString();
    }

    // ------------------------------------------------------------------ matching

    private boolean matches(String kif, String rel, List<Sample> tuple, SortedSet<Integer> printed, boolean neg) {
        Object t;
        try { t = KifCompare.parse(kif); } catch (RuntimeException e) { return false; }
        List<List<?>> atoms = new ArrayList<>(), negated = new ArrayList<>();
        Map<String, Set<String>> inst = new HashMap<>(), names = new HashMap<>();
        collect(t, false, atoms, negated, inst, names);
        for (List<?> a : neg ? negated : atoms) {
            if (a.isEmpty() || !rel.equals(a.get(0)) || a.size() - 1 < printed.last()) continue;
            boolean all = true;
            for (int i : printed) all &= argMatches(a.get(i), tuple.get(i - 1), inst, names);
            if (all) return true;
        }
        return false;
    }

    /** Another relation that the best reading puts these very arguments in, in place: the wording is ambiguous. */
    private String competitor(String kif, String rel, List<Sample> tuple, SortedSet<Integer> printed, boolean neg) {
        Object t;
        try { t = KifCompare.parse(kif); } catch (RuntimeException e) { return null; }
        List<List<?>> atoms = new ArrayList<>(), negated = new ArrayList<>();
        Map<String, Set<String>> inst = new HashMap<>(), names = new HashMap<>();
        collect(t, false, atoms, negated, inst, names);
        for (List<?> a : neg ? negated : atoms) {
            if (a.isEmpty() || !(a.get(0) instanceof String r) || r.equals(rel) || r.equals("instance") || r.equals("names")) continue;
            if (a.size() - 1 < printed.last()) continue;
            boolean all = true;
            for (int i : printed) all &= argMatches(a.get(i), tuple.get(i - 1), inst, names);
            if (all) return r;
        }
        return null;
    }

    private static void collect(Object t, boolean under, List<List<?>> atoms, List<List<?>> negated,
                                Map<String, Set<String>> inst, Map<String, Set<String>> names) {
        if (!(t instanceof List<?> l) || l.isEmpty()) return;
        Object h = l.get(0);
        if ("not".equals(h)) { for (Object x : l.subList(1, l.size())) collect(x, !under, atoms, negated, inst, names); return; }
        if ("and".equals(h) || "or".equals(h) || "=>".equals(h) || "<=>".equals(h) || "holdsDuring".equals(h)) {
            for (Object x : l.subList(1, l.size())) collect(x, under, atoms, negated, inst, names);
            return;
        }
        if (("exists".equals(h) || "forall".equals(h)) && l.size() == 3) { collect(l.get(2), under, atoms, negated, inst, names); return; }
        if ("instance".equals(h) && l.size() == 3 && l.get(1) instanceof String v && l.get(2) instanceof String c)
            inst.computeIfAbsent(v, k -> new HashSet<>()).add(c);
        if ("names".equals(h) && l.size() == 3 && l.get(2) instanceof String v && l.get(1) instanceof String n)
            names.computeIfAbsent(v, k -> new HashSet<>()).add(n.replace("\"", ""));
        (under ? negated : atoms).add(l);
        for (Object x : l.subList(1, l.size())) collect(x, under, atoms, negated, inst, names);   // nested formulas
    }

    private boolean argMatches(Object arg, Sample s, Map<String, Set<String>> inst, Map<String, Set<String>> names) {
        String a = arg instanceof String x ? x : null;
        switch (s.kind()) {
            case "formula": return arg instanceof List<?>;
            case "num": return s.value().equals(a) || (arg instanceof List<?> && KifCompare.str(arg).contains(" " + s.value()));
            case "measure": return arg instanceof List<?> && KifCompare.str(arg).contains(s.value())
                                   || (a != null && a.startsWith("?"));
            case "string": return a != null && a.replace("\"", "").equals(s.value());
            case "name":
                if (s.value().equals(a)) return true;
                return a != null && names.getOrDefault(a, Set.of()).contains(s.value());
            case "const": return s.value().equals(a);
            case "cls":
                if (a == null) return false;
                if (a.equals(s.value())) return true;
                for (String c : inst.getOrDefault(a, Set.of()))
                    if (c.equals(s.value()) || tax.isSubclass(c, s.value()) || tax.isSubclass(s.value(), c)) return true;
                return !a.startsWith("?") && tax.isInstance(a, s.value());
            default: return false;
        }
    }

    // ------------------------------------------------------------------ samples

    private List<Sample> samples(String rel, int arg) {
        String d = tax.domain(rel, arg);
        String ds = tax.domainSubclass(rel, arg);
        if (d == null && ds != null) return classSamples(ds);
        if (d == null) d = "Entity";
        List<Sample> hand = hand(d);
        if (hand != null) return hand;
        if (d.equals("Class") || d.equals("SetOrClass")) return classSamples("Object");
        if (tax.isSubclass(d, "Attribute") || d.equals("Attribute")) {
            List<Sample> out = attributeSamples(d);
            if (!out.isEmpty()) return out;
        }
        if (tax.isSubclass(d, "Relation") || d.equals("Relation")) return relationSamples(d);
        List<Sample> out = subclassSamples(d);
        if (!out.isEmpty()) return out;
        String own = Grammar.defaultPhrase(d);                 // "a placing under arrest", "a shipping"
        return List.of(new Sample(("aeiou".indexOf(own.charAt(0)) >= 0 ? "an " : "a ") + own, "cls", d));
    }

    private static List<Sample> hand(String d) {
        Sample john = new Sample("John", "name", "John"), mary = new Sample("Mary", "name", "Mary");
        return switch (d) {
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

    private List<Sample> subclassSamples(String d) {
        List<String[]> found = new ArrayList<>();
        if (phraseOf.containsKey(d)) found.add(new String[]{d, phraseOf.get(d)});
        for (String s : tax.symbols())
            if (!s.equals(d) && tax.isClass(s) && tax.isSubclass(s, d) && phraseOf.containsKey(s)) found.add(new String[]{s, phraseOf.get(s)});
        found.sort(Comparator.comparingDouble((String[] x) -> -quality(x[1], x[0])).thenComparing(x -> x[1].length()));
        List<Sample> out = new ArrayList<>();
        for (String[] f : found) {
            if (out.size() >= 3) break;
            String art = "aeiou".indexOf(f[1].charAt(0)) >= 0 ? "an " : "a ";
            out.add(new Sample(art + f[1], "cls", f[0]));
        }
        return out;
    }

    private List<Sample> classSamples(String d) {
        List<Sample> out = new ArrayList<>();
        for (Sample s : subclassSamples(d)) out.add(new Sample(s.phrase().replaceFirst("^an? ", ""), "const", s.value()));
        return out.isEmpty() ? List.of(new Sample("thing", "const", d)) : out;
    }

    private List<Sample> attributeSamples(String d) {
        List<String[]> found = new ArrayList<>();
        for (String s : tax.symbols())
            if (!tax.isClass(s) && tax.isInstance(s, d) && phraseOf.containsKey(s)) found.add(new String[]{s, phraseOf.get(s)});
        found.sort(Comparator.comparingDouble((String[] x) -> -quality(x[1], x[0])).thenComparing(x -> x[1].length()));
        List<Sample> out = new ArrayList<>();
        for (String[] f : found) { if (out.size() >= 3) break; out.add(new Sample(f[1], "const", f[0])); }
        return out;
    }

    private List<Sample> relationSamples(String d) {
        List<Sample> out = new ArrayList<>();
        for (String s : tax.symbols())
            if (out.size() < 2 && Character.isLowerCase(s.charAt(0)) && tax.isInstance(s, d) && phraseOf.containsKey(s))
                out.add(new Sample(phraseOf.get(s), "const", s));
        return out.isEmpty() ? List.of(new Sample("part", "const", "part")) : out;
    }
}
