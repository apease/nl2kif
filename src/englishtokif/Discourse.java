package englishtokif;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The discourse of a chat, in the manner of Discourse Representation Theory:
 * each asserted statement is a discourse representation structure (DRS), a
 * box of discourse referents and the conditions on them. The referents a later
 * sentence can refer back to are the accessible ones: entities introduced at
 * the top of a box (not events, and not ones inside a negation, a conditional,
 * "every" or "or", which DRT makes inaccessible).
 *
 * A pronoun (he, him, she, her, it, they, them; possessives his, her, its,
 * their) in a new sentence is resolved against them:
 * <ol>
 *   <li>agreement: gender (a first name's, Man/Woman, a Male or Female attribute;
 *       "it" only for what is not a person), and number (a plural noun, a group);</li>
 *   <li>SUMO's types and relation constraints: each candidate is put in the
 *       pronoun's place ("He bought bread." -> "John bought bread.", "It barked."
 *       -> "The dog barked.") and the sentence is parsed again, so the grammar's
 *       types, the ProcessTypes rows and the relations' argument types decide
 *       which candidates make sense; a possessive is checked against the
 *       argument types of the relations its variable fills;</li>
 *   <li>tense and salience: a referent of the sentence just before, of a
 *       sentence in the same tense, and a subject (agent) rank higher.</li>
 * </ol>
 * The translation of the rewritten sentence carries the referent's identifying
 * conditions: (instance ?JOHN Human) (names "John" ?JOHN).
 */
final class Discourse {

    /** A discourse referent: an entity a statement introduced. */
    static final class Referent {
        final String label;          // x1, x2, ...
        final String var;            // its variable (or constant) in the statement's SUO-KIF
        final String cls;            // its most specific class
        final String name;           // the name it was given, or null
        final String head;           // the noun it was introduced by ("store"), or null
        String pluralHead;           // for a plural: the noun as it was ("dogs")
        String constantName;         // a SUMO constant's English ("Scotland"), said without "the"
        final char gender;           // 'M', 'F', '?' (a person or animal of unknown sex), 'N' (a thing)
        final boolean plural;
        final boolean subject;       // the agent of the statement's event
        final List<String> conditions;   // the atoms about it alone (instance, names, attribute)
        final int sentence;
        int lastMention;             // the sentence that last referred to it
        Referent(String label, String var, String cls, String name, String head, char gender, boolean plural,
                 boolean subject, List<String> conditions, int sentence) {
            this.label = label; this.var = var; this.cls = cls; this.name = name; this.head = head;
            this.gender = gender; this.plural = plural; this.subject = subject; this.conditions = conditions;
            this.sentence = sentence;
            this.lastMention = sentence;
        }

        /** How it can be said: its name, or "the" and its noun. */
        String phrase() {
            if (name != null) return name;
            if (constantName != null) return constantName;
            if (plural && pluralHead != null) return "the " + pluralHead;
            return "the " + (head != null ? head : words(cls));
        }

        String describe() {
            String g = switch (gender) { case 'M' -> "male"; case 'F' -> "female"; case 'N' -> "a thing"; default -> "sex unknown"; };
            return label + " = " + phrase() + "  ("
                   + cls + ", " + g + ", " + (plural ? "plural" : "singular") + (subject ? ", subject" : "") + ")";
        }
    }

    /** One statement's DRS. */
    record Box(int sentence, String english, String tense, List<Referent> referents, List<String> conditions) {
        String show() {
            StringBuilder sb = new StringBuilder();
            List<String> labels = new ArrayList<>();
            for (Referent r : referents) labels.add(r.label);
            sb.append("DRS of sentence ").append(sentence).append(" \"").append(english).append("\":\n");
            sb.append("      [ ").append(String.join(", ", labels)).append(" |\n");
            for (String c : conditions) sb.append("        ").append(c).append('\n');
            sb.append("      ]");
            return sb.toString();
        }
    }

    /** A pronoun resolved: the pronoun, the referent, the box it came from, and whether it is a possessive. */
    record Resolution(String pronoun, Referent referent, Box box, List<Referent> rivals, boolean possessive) {
        /** The pronoun's variable in a translation: ?HE, ?SHE, ?IT, ?THEY. */
        String variable() {
            return "?" + switch (PRONOUN_KIND.get(pronoun.toLowerCase())) { case "he" -> "HE"; case "she" -> "SHE"; case "it" -> "IT"; default -> "THEY"; };
        }
    }

    /** A rewritten sentence and its resolutions. */
    record Rewrite(String sentence, List<Resolution> resolutions) {}

    private final List<Box> boxes = new ArrayList<>();
    private int nextLabel = 1;
    private final Grammar grammar;
    private final Taxonomy tax;

    Discourse(Grammar grammar) {
        this.grammar = grammar;
        this.tax = grammar.taxonomy;
    }

    List<Box> boxes() { return Collections.unmodifiableList(boxes); }
    void clear() { boxes.clear(); nextLabel = 1; }

    // ------------------------------------------------------------------ pronouns

    private static final Map<String, String> PRONOUN_KIND = Map.ofEntries(
        Map.entry("he", "he"), Map.entry("him", "he"), Map.entry("himself", "he"), Map.entry("his", "he"),
        Map.entry("she", "she"), Map.entry("her", "she"), Map.entry("herself", "she"), Map.entry("hers", "she"),
        Map.entry("it", "it"), Map.entry("itself", "it"), Map.entry("its", "it"),
        Map.entry("they", "they"), Map.entry("them", "they"), Map.entry("themselves", "they"), Map.entry("their", "they"));
    private static final Set<String> POSSESSIVES = Set.of("his", "its", "their");

    /** The pronouns of a sentence, with their word positions. */
    static List<int[]> pronouns(String[] words) {
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < words.length; i++) if (PRONOUN_KIND.containsKey(words[i].toLowerCase())) out.add(new int[]{i});
        return out;
    }

    /** Does a referent agree with a pronoun in gender and number? */
    private boolean agrees(Referent r, String kind) {
        boolean person = tax.isSubclass(r.cls, "Human") || r.cls.equals("Human");
        boolean animal = tax.isSubclass(r.cls, "Animal");
        return switch (kind) {
            case "he" -> !r.plural && (r.gender == 'M' || (r.gender == '?' && (person || animal)));
            case "she" -> !r.plural && (r.gender == 'F' || (r.gender == '?' && (person || animal)));
            case "it" -> !r.plural && !person;
            case "they" -> r.plural;
            default -> false;
        };
    }

    /**
     * Resolve the pronouns of a sentence: for each, the candidates that agree are
     * put in its place and the sentence parsed; the candidate whose reading
     * scores best (with the bonuses for recency, tense and salience) is chosen.
     * Possessives ("his car") are rewritten to the referent too ("John's car"
     * is not read, so "the car of John" is not tried): for them only agreement,
     * recency and salience count. Null if the sentence has no pronoun that a
     * referent agrees with.
     */
    Rewrite resolve(String sentence, Parser parser, String tense) {
        return resolve(sentence, parser, tense, (x, r) -> {
            for (Parser.Result res : parser.parse(x))
                if (Simplifier.invented(res).isEmpty() && keeps(res.kif, r)) return res.score;
            return Double.NaN;
        });
    }

    /** The tense of a sentence: past, future or present. */
    static String tenseOf(String sentence, Parser parser) {
        for (String w : sentence.split("[\\s.,;:!?]+")) {
            if (w.isEmpty()) continue;
            String t = parser.tenseOfWord(w);
            if (t != null) return t;
        }
        return "present";
    }

    /**
     * As resolve(sentence, parser, tense), scoring each candidate's rewrite of
     * the sentence with the scorer (NaN: no reading, so the candidate does not fit).
     */
    Rewrite resolve(String sentence, Parser parser, String tense,
                    java.util.function.BiFunction<String, Referent, Double> scorer) {
        if (boxes.isEmpty()) return null;
        String[] words = sentence.strip().split("\\s+");
        List<Resolution> done = new ArrayList<>();
        boolean changed = false;
        for (int i = 0; i < words.length; i++) {
            String w = words[i].replaceAll("[.,;:!?]+$", "");
            String punct = words[i].substring(w.length());
            // "the professor": a named referent described so before ("John is a professor.")
            if (w.equalsIgnoreCase("the") && punct.isEmpty() && i + 1 < words.length) {
                String nw = words[i + 1], noun = nw.replaceAll("[.,;:!?]+$", ""), tail = nw.substring(noun.length()), poss = "";
                if (noun.endsWith("'s")) { poss = "'s"; noun = noun.substring(0, noun.length() - 2); }
                String after = i + 2 < words.length ? words[i + 2].replaceAll("[.,;:!?]+$", "") : "";
                boolean nounEnds = i + 2 >= words.length || !tail.isEmpty() || !poss.isEmpty()
                                   || parser.isVerbForm(after) || !isNounAhead(after, parser);
                Referent r = nounEnds ? describedBy(noun.toLowerCase(), parser) : null;
                if (r == null && nounEnds) {               // "the table" again: the same referent, said the same way
                    Referent same = sameHead(noun.toLowerCase(), parser);
                    if (same != null) {
                        changed = true;
                        done.add(new Resolution("the " + noun, same, boxOf(same), List.of(), false));
                        i++;
                        continue;
                    }
                }
                if (r != null) {
                    words[i] = (i == 0 ? capitalize(r.phrase()) : r.phrase()) + poss + tail;
                    words[i + 1] = "";
                    changed = true;
                    done.add(new Resolution("the " + noun, r, boxOf(r), List.of(), false));
                    i++;
                    continue;
                }
            }
            String kind = PRONOUN_KIND.get(w.toLowerCase());
            if (kind == null) continue;
            if (w.equalsIgnoreCase("it") && i + 1 < words.length && words[i + 1].matches("(?i)is|was|'s") && i == 0
                && sentence.toLowerCase().matches("^it(?:'s| is| was) (?:cold|hot|warm|raining|snowing|sunny|windy|cloudy|dark|late|early)\\b.*"))
                continue;                                       // "It is cold": the weather, not a referent
            List<Referent> cands = new ArrayList<>();
            for (int b = boxes.size() - 1; b >= 0; b--)
                for (Referent r : boxes.get(b).referents()) if (agrees(r, kind) && !cands.contains(r)) cands.add(r);
            if (cands.isEmpty()) continue;
            boolean possessive = POSSESSIVES.contains(w.toLowerCase()) || (w.equalsIgnoreCase("her") && i + 1 < words.length
                                  && !words[i + 1].matches("(?i)[.,;:!?]?") && isNounAhead(words[i + 1], parser));
            boolean reflexive = w.toLowerCase().endsWith("self") || w.toLowerCase().endsWith("selves");
            Referent best = null;
            double bestScore = Double.NEGATIVE_INFINITY;
            List<Referent> rivals = new ArrayList<>();
            for (Referent r : cands) {
                // two pronouns of one sentence are different things ("She fed it."), unless one is reflexive
                boolean taken = false;
                for (Resolution d : done) taken |= d.referent() == r;
                if (taken && !reflexive) continue;
                double bonus = salience(r, tense) + agreementBonus(r, kind);
                double score;
                if (possessive) score = bonus;
                else {
                    String[] trial = words.clone();
                    trial[i] = (i == 0 ? capitalize(r.phrase()) : r.phrase()) + punct;
                    if (i == 0 && r.name == null && r.constantName == null) trial[i] = "The " + r.phrase().substring(4) + punct;
                    double sc = scorer.apply(String.join(" ", trial), r);
                    if (Double.isNaN(sc)) continue;                  // SUMO's types rule it out
                    score = sc + bonus;
                }
                if (best == null || score > bestScore + 1e-9) { if (best != null) rivals.add(best); best = r; bestScore = score; }
                else rivals.add(r);
            }
            if (best == null) continue;
            if (!possessive) {                 // a possessive stays: its variable is replaced in the translation
                String replacement = best.phrase();
                if (i == 0) replacement = best.name == null && best.constantName == null ? "The " + best.phrase().substring(4) : capitalize(replacement);
                words[i] = replacement + punct;
            }
            changed = true;
            done.add(new Resolution(w, best, boxOf(best), rivals, possessive));
        }
        if (!changed) return null;
        StringBuilder out = new StringBuilder();
        for (String w : words) if (!w.isEmpty()) out.append(out.length() == 0 ? "" : " ").append(w);
        return new Rewrite(out.toString(), done);
    }

    /** The most recent unnamed singular referent introduced by this noun ("the table" after "a table"). */
    private Referent sameHead(String noun, Parser parser) {
        Set<String> forms = new HashSet<>(List.of(noun));
        for (int b = boxes.size() - 1; b >= 0; b--)
            for (Referent r : boxes.get(b).referents())
                if (r.name == null && r.constantName == null && !r.plural && r.head != null && forms.contains(r.head.toLowerCase()))
                    return r;
        return null;
    }

    /**
     * The most recent named referent (or SUMO constant) that a noun describes:
     * one with (attribute ?X T) or (instance ?X T) for a SUMO term T of the
     * noun, other than its own most general class. "the professor" after
     * "John is a professor." is John. Null if there is none.
     */
    private Referent describedBy(String noun, Parser parser) {
        Set<String> terms = new HashSet<>();
        List<String> forms = new ArrayList<>(List.of(noun));
        forms.addAll(parser.singularsOf(noun));
        for (String f : forms) {
            for (Grammar.WnSense ws : parser.grammar().wordNetSenses('n', f)) terms.add(ws.term());
            terms.addAll(parser.grammar().lookupTerm(f));
        }
        terms.removeAll(Set.of("Human", "Object", "Entity", "Physical", "Agent", "CognitiveAgent", "Animal", "Organism"));
        if (terms.isEmpty()) return null;
        for (int b = boxes.size() - 1; b >= 0; b--)
            for (Referent r : boxes.get(b).referents()) {
                if (r.name == null && r.constantName == null) continue;
                for (String c : r.conditions)
                    for (String t : terms)
                        if (c.equals("(attribute " + r.var + " " + t + ")") || (c.equals("(instance " + r.var + " " + t + ")") && !t.equals(r.cls)))
                            return r;
            }
        return null;
    }


    /**
     * A translation with each possessive's variable (?HE in (possesses ?HE ?C))
     * replaced by its referent: a fresh variable with the referent's conditions
     * ((instance ?JOHN Human) (names "John" ?JOHN)), or the constant itself.
     * Null if a relation's argument type rules the referent out.
     */
    String applyPossessives(String kif, List<Resolution> rs) {
        String out = kif;
        for (Resolution r : rs) {
            if (!r.possessive()) continue;
            String v = r.variable();
            if (!Pattern.compile(Pattern.quote(v) + "(?![\\w-])").matcher(out).find()) continue;
            Referent ref = r.referent();
            if (!fitsArguments(out, v, ref.cls)) return null;
            String target = ref.var.startsWith("?") ? fresh(out, ref.var) : ref.var;
            out = out.replaceAll(Pattern.quote(v) + "(?![\\w-])", Matcher.quoteReplacement(target));
            String own = String.join(" ", ref.conditions).replaceAll(Pattern.quote(ref.var) + "(?![\\w-])", Matcher.quoteReplacement(target));
            String instanceAtom = "\\(instance " + Pattern.quote(target) + " [A-Za-z]+\\)";
            if (ref.var.startsWith("?")) out = out.replaceFirst(instanceAtom, Matcher.quoteReplacement(own));
            else {                                   // a constant: no variable to quantify
                out = out.replaceFirst("\\s*" + instanceAtom, "");
                out = out.replaceAll("\\(exists \\(([^()]*?)\\b" + Pattern.quote(target) + "\\b\\s*", "(exists ($1");
            }
        }
        return out;
    }

    /** Do the relations the variable fills admit the class? */
    private boolean fitsArguments(String kif, String var, String cls) {
        Object t;
        try { t = KifCompare.parse(kif); } catch (RuntimeException e) { return true; }
        List<List<?>> atoms = new ArrayList<>();
        collect(t, atoms);
        for (List<?> a : atoms) {
            if (a.isEmpty() || !(a.get(0) instanceof String rel) || rel.equals("instance")) continue;
            for (int k = 1; k < a.size(); k++) {
                if (!var.equals(a.get(k))) continue;
                String d = tax.domain(rel, k);
                if (d != null && tax.isKnown(d) && !d.equals(cls) && !tax.isSubclass(cls, d)
                    && !(tax.isClass(d) && tax.isSubclass(d, cls))) return false;
            }
        }
        return true;
    }

    private static void collect(Object t, List<List<?>> out) {
        if (!(t instanceof List<?> l) || l.isEmpty()) return;
        if (l.get(0) instanceof String h && Set.of("and", "or", "not", "=>", "<=>").contains(h)) {
            for (Object x : l.subList(1, l.size())) collect(x, out);
        } else if (l.get(0) instanceof String h && (h.equals("exists") || h.equals("forall")) && l.size() == 3) {
            collect(l.get(2), out);
        } else {
            out.add(l);
            for (Object x : l) collect(x, out);
        }
    }

    private static String fresh(String kif, String base) {
        String v = base;
        for (int n = 2; Pattern.compile(Pattern.quote(v) + "(?![\\w-])").matcher(kif).find(); n++) v = base + n;
        return v;
    }

    private boolean isNounAhead(String w, Parser parser) {
        String x = w.toLowerCase().replaceAll("[.,;:!?]+$", "");
        return !grammar.lookupTerm(x).isEmpty() && grammar.wordNetSenses('v', x).isEmpty();
    }

    /**
     * How well a candidate agrees: a person of the pronoun's known sex best; a
     * person of unknown sex less; an animal of unknown sex for he or she only
     * when no person fits ("the dog ... he").
     */
    private double agreementBonus(Referent r, String kind) {
        boolean person = tax.isSubclass(r.cls, "Human") || r.cls.equals("Human");
        if (kind.equals("he") || kind.equals("she")) {
            if (r.gender == 'M' || r.gender == 'F') return 2.0;
            return person ? 0.5 : -4.0;
        }
        return 0;
    }

    /**
     * Does a reading keep the referent as what it was: its name, or an instance
     * of its class? ("John ate the dog." must not read the dog as a hot dog.)
     */
    static boolean keeps(String kif, Referent r) {
        if (r.name != null) return kif.contains("(names \"" + r.name + "\" ");
        if (!r.var.startsWith("?")) return kif.contains(r.var);
        return Pattern.compile("\\(instance \\?[\\w-]+ " + Pattern.quote(r.cls) + "\\)").matcher(kif).find();
    }

    /** The readings that keep every resolved referent (all of them, if none does). */
    static List<Parser.Result> keeping(List<Parser.Result> rs, List<Resolution> resolved) {
        List<Parser.Result> out = new ArrayList<>();
        for (Parser.Result r : rs) {
            boolean all = true;
            for (Resolution x : resolved) if (!x.possessive()) all &= keeps(r.kif, x.referent());
            if (all) out.add(r);
        }
        return out.isEmpty() ? rs : out;
    }

    /** Recency, tense and salience: the sentence before counts most; a subject more than an object. */
    private double salience(Referent r, String tense) {
        int last = boxes.get(boxes.size() - 1).sentence();
        Box b = boxOf(r);
        double s = -1.0 * (last - r.lastMention);           // each sentence back costs a point
        if (b != null && tense != null && tense.equals(b.tense())) s += 0.3;
        if (r.subject) s += 0.5;
        return s;
    }

    /** The latest DRS that has the referent: the one a reference to it uses. */
    private Box boxOf(Referent r) {
        for (int i = boxes.size() - 1; i >= 0; i--) if (boxes.get(i).referents().contains(r)) return boxes.get(i);
        return null;
    }

    private static String capitalize(String s) { return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1); }

    /** "RetailStore" -> "retail store". */
    static String words(String cls) {
        return cls.replaceAll("([a-z])([A-Z])", "$1 $2").toLowerCase();
    }

    // ------------------------------------------------------------------ building the DRS

    /**
     * Add an asserted statement's DRS: its accessible entity referents (not
     * events), each with class, name, gender and number. Returns the box.
     */
    Box add(int sentence, String english, String kif, Map<String, String> heads, String tense, Parser parser) {
        return add(sentence, english, kif, heads, tense, parser, List.of());
    }

    /**
     * As add(...), where some of the statement's entities are referents already in
     * the discourse: those a pronoun was resolved to, and people named the same.
     * They are mentioned again (and become the most recent), not added anew.
     */
    Box add(int sentence, String english, String kif, Map<String, String> heads, String tense, Parser parser,
            List<Resolution> resolved) {
        Object t;
        try { t = KifCompare.parse(kif); } catch (RuntimeException e) { return null; }
        List<Object> top = new ArrayList<>();
        Set<String> vars = new LinkedHashSet<>();
        accessible(t, top, vars);
        List<String> conditions = new ArrayList<>();
        for (Object a : top) conditions.add(KifCompare.str(a));
        // the things referred to: top-level variables, and constants given a class or a name
        Map<String, List<List<?>>> about = new LinkedHashMap<>();
        for (Object a : top)
            if (a instanceof List<?> l && l.size() >= 2)
                for (int k = 1; k < l.size(); k++)
                    if (l.get(k) instanceof String x && (vars.contains(x) || isEntityConstant(x, l)))
                        about.computeIfAbsent(x, z -> new ArrayList<>()).add(l);
        List<Referent> refs = new ArrayList<>();
        mentioned = new ArrayList<>();
        for (Map.Entry<String, List<List<?>>> e : about.entrySet()) {
            String x = e.getKey();
            String cls = null, name = null;
            char gender = '?';
            boolean subject = false;
            List<String> own = new ArrayList<>();
            for (List<?> l : e.getValue()) {
                String rel = String.valueOf(l.get(0));
                if (rel.equals("instance") && l.size() == 3 && x.equals(l.get(1)) && l.get(2) instanceof String c) {
                    if (cls == null || tax.isSubclass(c, cls)) cls = c;
                    own.add(KifCompare.str(l));
                } else if (rel.equals("names") && l.size() == 3 && x.equals(l.get(2)) && l.get(1) instanceof String n) {
                    name = n.replaceAll("^\"|\"$", "");
                    own.add(KifCompare.str(l));
                } else if (rel.equals("attribute") && l.size() == 3 && x.equals(l.get(1))) {
                    if ("Male".equals(l.get(2))) gender = 'M';
                    if ("Female".equals(l.get(2))) gender = 'F';
                    own.add(KifCompare.str(l));
                } else if (rel.equals("agent") && l.size() == 3 && x.equals(l.get(2))) subject = true;
            }
            if (cls == null && !x.startsWith("?")) {              // a SUMO constant: Scotland
                Set<String> cs = tax.classesOf(x);
                if (!cs.isEmpty()) cls = cs.iterator().next();
            }
            if (cls == null || isEvent(cls)) continue;            // events are not referred to by pronouns
            if (gender == '?') gender = genderOf(cls, name);
            boolean plural = tax.isSubclass(cls, "Group") || tax.isSubclass(cls, "Collection")
                             || pluralHead(heads.get(x), parser);
            String head = heads.get(x);
            if (head == null) head = headIn(english, cls, parser);    // "bread", for BreadOrBiscuit
            String asWritten = head;
            if (head != null && plural) head = singular(head, parser);
            Referent known = earlier(name, cls, head, resolved);
            if (known != null) {
                known.lastMention = sentence;
                for (String c : own) {                 // what this sentence adds: "John is a professor."
                    String k = known.var.equals(x) ? c : c.replaceAll(Pattern.quote(x) + "(?![\\w-])", Matcher.quoteReplacement(known.var));
                    if (!known.conditions.contains(k)) known.conditions.add(k);
                }
                mentioned.add(known); refs.add(known); continue;
            }
            Referent nr = new Referent("x" + nextLabel++, x, cls, name, head, gender, plural, subject, own, sentence);
            if (plural) nr.pluralHead = asWritten;
            if (!x.startsWith("?") && name == null) {             // a SUMO constant: its English, as written
                String w = headIn(english, x, parser);
                nr.constantName = w != null ? Arrays.stream(w.split(" ")).map(Discourse::capitalize)
                                                      .reduce((a, b) -> a + " " + b).orElse(x) : x;
            }
            refs.add(nr);
        }
        Box b = new Box(sentence, english, tense, refs, conditions);
        boxes.add(b);
        return b;
    }

    /** The referents the last add() found already in the discourse. */
    private List<Referent> mentioned = new ArrayList<>();
    List<Referent> mentioned() { return mentioned; }

    /** A referent already in the discourse that this entity is: one a pronoun was resolved to, or a person of the same name. */
    private Referent earlier(String name, String cls, String head, List<Resolution> resolved) {
        for (Resolution r : resolved) {
            Referent x = r.referent();
            if (name != null ? name.equals(x.name) : x.name == null && Objects.equals(x.cls, cls)
                                                     && (x.head == null || head == null || x.head.equals(head))) return x;
        }
        if (name != null)
            for (int b = boxes.size() - 1; b >= 0; b--)
                for (Referent x : boxes.get(b).referents()) if (name.equals(x.name)) return x;
        return null;
    }

    /** The conjuncts at the top of a formula (inside exists, and, holdsDuring): DRT's accessible ones. */
    private static void accessible(Object t, List<Object> atoms, Set<String> vars) {
        if (!(t instanceof List<?> l) || l.isEmpty()) return;
        Object h = l.get(0);
        if ("exists".equals(h) && l.size() == 3) {
            if (l.get(1) instanceof List<?> vs) for (Object v : vs) vars.add(String.valueOf(v));
            accessible(l.get(2), atoms, vars);
        } else if ("and".equals(h)) {
            for (Object x : l.subList(1, l.size())) accessible(x, atoms, vars);
        } else if ("holdsDuring".equals(h) && l.size() == 3) {
            accessible(l.get(2), atoms, vars);
        } else if (h instanceof String s && Set.of("not", "=>", "<=>", "or", "forall").contains(s)) {
            // not accessible
        } else atoms.add(l);
    }

    private boolean isEntityConstant(String x, List<?> atom) {
        if (x.startsWith("?") || x.startsWith("\"") || !Character.isUpperCase(x.charAt(0))) return false;
        if (tax.isClass(x)) return false;
        String rel = String.valueOf(atom.get(0));
        if (rel.equals("instance") || rel.equals("names")) return true;
        return tax.isKnown(x) && !tax.isInstance(x, "Attribute") && !tax.isInstance(x, "Relation")
               && !tax.isInstance(x, "TimePosition");
    }

    private boolean isEvent(String cls) {
        return cls.equals("Process") || tax.isSubclass(cls, "Process") || tax.isSubclass(cls, "TimePosition")
               || cls.equals("TimeInterval") || tax.isSubclass(cls, "Attribute");
    }

    /** A first name's sex, or Man/Woman/Boy/Girl and the like; '?' for other people and animals, 'N' for things. */
    private char genderOf(String cls, String name) {
        if (name != null) {
            String g = grammar.gender(name.split("\\s+")[0].toLowerCase());
            if ("M".equals(g)) return 'M';
            if ("F".equals(g)) return 'F';
        }
        for (String c : new String[]{"Man", "Boy", "Male"}) if (cls.equals(c) || tax.isSubclass(cls, c)) return 'M';
        for (String c : new String[]{"Woman", "Girl", "Female"}) if (cls.equals(c) || tax.isSubclass(cls, c)) return 'F';
        if (cls.equals("Human") || tax.isSubclass(cls, "Human") || tax.isSubclass(cls, "Animal")) return '?';
        return 'N';
    }

    /** A word of the sentence that names the class: the noun the referent was introduced by. */
    private String headIn(String english, String cls, Parser parser) {
        String[] ws = english.toLowerCase().split("[^a-z'-]+");
        for (int n = 2; n >= 1; n--)                              // "ice cream" before "cream"
            for (int i = 0; i + n <= ws.length; i++) {
                String phrase = String.join(" ", Arrays.copyOfRange(ws, i, i + n));
                if (phrase.isBlank()) continue;
                List<String> forms = new ArrayList<>(List.of(phrase));
                if (n == 1) forms.addAll(parser.singularsOf(phrase));
                for (String f : forms) if (grammar.lookupTerm(f).contains(cls)) return phrase;
            }
        return null;
    }

    private boolean pluralHead(String head, Parser parser) {
        if (head == null) return false;
        String sg = singular(head, parser);
        return !sg.equals(head);
    }

    private String singular(String head, Parser parser) {
        for (String s : parser.singularsOf(head)) if (!s.equals(head) && !grammar.lookupTerm(s).isEmpty()) return s;
        return head;
    }
}
