package englishtokif;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The types of SUMO: its class, attribute and relation hierarchies and the argument types
 * of its relations. The {@link Parser} uses them to tell class nouns ("a table") from
 * individuals ("my wheel") and to prefer readings whose arguments fit their relations'
 * argument types.
 *
 * The statements used, with the SUMO axioms that give them their meaning here:
 * <pre>
 *   (instance T C), (subclass C P)       the instances of C are instances of P
 *   (subAttribute A1 A2)                 with (instance A2 C), gives (instance A1 C)
 *   (domain R n C)                       argument n of R is an instance of C
 *   (domainSubclass R n C)               argument n of R is a subclass of C
 *   (subrelation R1 R2)                  R1 inherits the domain and domainSubclass of R2
 *   (range F C), (rangeSubclass F C)     what function F returns: an instance or a subclass of C
 * </pre>
 *
 * Major methods: {@link #isClass}, {@link #superclasses}, {@link #classesOf},
 * {@link #isInstance}, {@link #domain} and {@link #fit}. Filled by {@link Grammar} when it
 * is built or loaded (and by {@link WordNet} with new individuals). The superclass and
 * class lists are cached; any addition clears the caches.
 */
public class Taxonomy {

    final Map<String, Set<String>> instanceOf = new LinkedHashMap<>();
    final Map<String, Set<String>> subclassOf = new LinkedHashMap<>();
    final Map<String, Set<String>> subAttributeOf = new LinkedHashMap<>();
    final Map<String, Set<String>> subrelationOf = new LinkedHashMap<>();
    /** "rel#n" -> class. */
    final Map<String, String> domain = new LinkedHashMap<>();
    final Map<String, String> domainSubclass = new LinkedHashMap<>();
    final Map<String, String> range = new LinkedHashMap<>();
    final Map<String, String> rangeSubclass = new LinkedHashMap<>();

    private final Map<String, Set<String>> ancestorCache = new HashMap<>();
    private final Map<String, Set<String>> classesCache = new HashMap<>();

    //=======================================
    /**
     * Clear the cached superclass and class lists after an addition.
     */
    private void changed() { ancestorCache.clear(); classesCache.clear(); }

    //=======================================
    /**
     * Add an (instance TERM CLASS) statement.
     *
     * @param term the term
     * @param cls its class
     */
    public void addInstance(String term, String cls) { add(instanceOf, term, cls); }

    //=======================================
    /**
     * Add a (subclass CLASS PARENT) statement.
     *
     * @param cls the class
     * @param parent its superclass
     */
    public void addSubclass(String cls, String parent) { add(subclassOf, cls, parent); }

    //=======================================
    /**
     * Add a (subAttribute ATTRIBUTE PARENT) statement.
     *
     * @param attr the attribute
     * @param parent the more general attribute
     */
    public void addSubAttribute(String attr, String parent) { add(subAttributeOf, attr, parent); }

    //=======================================
    /**
     * Add a (subrelation RELATION PARENT) statement.
     *
     * @param rel the relation
     * @param parent the more general relation
     */
    public void addSubrelation(String rel, String parent) { add(subrelationOf, rel, parent); }

    //=======================================
    /**
     * Add a parent to one of the hierarchies and clear the caches.
     *
     * @param map the hierarchy: each term's parents
     * @param child the term
     * @param parent its parent
     */
    private void add(Map<String, Set<String>> map, String child, String parent) {
        map.computeIfAbsent(child, key -> new LinkedHashSet<>()).add(parent);
        changed();
    }

    //=======================================
    /**
     * Add a domain or domainSubclass statement.
     *
     * @param rel the relation
     * @param arg the argument number, from 1
     * @param cls the class
     * @param subclass true for domainSubclass (the argument is a subclass of the class)
     */
    public void addDomain(String rel, int arg, String cls, boolean subclass) {
        (subclass ? domainSubclass : domain).put(rel + "#" + arg, cls);
    }

    //=======================================
    /**
     * Add a range or rangeSubclass statement.
     *
     * @param fn the function
     * @param cls the class
     * @param subclass true for rangeSubclass (the value is a subclass of the class)
     */
    public void addRange(String fn, String cls, boolean subclass) {
        (subclass ? rangeSubclass : range).put(fn, cls);
    }

    //=======================================
    /**
     * Decide whether a symbol is in one of the hierarchies.
     *
     * @param sym the symbol
     * @return true if it is the first argument of an instance, subclass or subAttribute statement
     */
    public boolean isKnown(String sym) {
        return instanceOf.containsKey(sym) || subclassOf.containsKey(sym) || subAttributeOf.containsKey(sym);
    }

    //=======================================
    /**
     * Decide whether a symbol is used as a class: it has a superclass, is Entity, or is an
     * instance of Class or SetOrClass.
     *
     * @param sym the symbol
     * @return true for a class
     */
    public boolean isClass(String sym) {
        if (subclassOf.containsKey(sym) || sym.equals("Entity")) return true;
        for (String cls : classesOf(sym))
            if (cls.equals("Class") || cls.equals("SetOrClass")) return true;
        return false;
    }

    //=======================================
    /**
     * All superclasses of a class, including the class itself and Entity (cached).
     *
     * @param cls the class
     * @return the classes, nearest first
     */
    public Set<String> superclasses(String cls) {
        Set<String> cached = ancestorCache.get(cls);
        if (cached != null) return cached;
        Set<String> seen = closure(cls, subclassOf);
        seen.add("Entity");
        ancestorCache.put(cls, seen);
        return seen;
    }

    //=======================================
    /**
     * Every class a term is an instance of: its own classes, those of the attributes it is a
     * subAttribute of, and all their superclasses (cached).
     *
     * @param term the term
     * @return the classes
     */
    public Set<String> classesOf(String term) {
        Set<String> cached = classesCache.get(term);
        if (cached != null) return cached;
        Set<String> out = new LinkedHashSet<>();
        for (String attr : closure(term, subAttributeOf))
            for (String cls : instanceOf.getOrDefault(attr, Set.of()))
                out.addAll(superclasses(cls));
        classesCache.put(term, out);
        return out;
    }

    //=======================================
    /**
     * Everything reachable from a term by following parents, the term included.
     *
     * @param start the term
     * @param parents each term's parents
     * @return the terms reached, in the order found
     */
    private static Set<String> closure(String start, Map<String, Set<String>> parents) {
        Set<String> seen = new LinkedHashSet<>();
        Deque<String> todo = new ArrayDeque<>(List.of(start));
        while (!todo.isEmpty()) {
            String node = todo.pop();
            if (seen.add(node)) todo.addAll(parents.getOrDefault(node, Set.of()));
        }
        return seen;
    }

    //=======================================
    /**
     * Decide whether one class is under another (or the same).
     *
     * @param cls the class
     * @param ancestor the possible superclass
     * @return true if ancestor is among the superclasses of cls
     */
    public boolean isSubclass(String cls, String ancestor) {
        return superclasses(cls).contains(ancestor);
    }

    //=======================================
    /**
     * Decide whether a term is an instance of a class.
     *
     * @param term the term
     * @param cls the class
     * @return true if cls is Entity or among the classes of the term
     */
    public boolean isInstance(String term, String cls) {
        return cls.equals("Entity") || classesOf(term).contains(cls);
    }

    //=======================================
    /**
     * The domain of an argument of a relation, inherited through subrelation if the relation
     * has none of its own.
     *
     * @param rel the relation
     * @param arg the argument number, from 1
     * @return the class, or null if none is known
     */
    public String domain(String rel, int arg) { return inherited(domain, rel, arg); }

    //=======================================
    /**
     * The domainSubclass of an argument of a relation, inherited through subrelation if the
     * relation has none of its own.
     *
     * @param rel the relation
     * @param arg the argument number, from 1
     * @return the class, or null if none is known
     */
    public String domainSubclass(String rel, int arg) { return inherited(domainSubclass, rel, arg); }

    //=======================================
    /**
     * The domain declared for an argument of the relation itself, not inherited.
     *
     * @param rel the relation
     * @param arg the argument number, from 1
     * @return the class, or null
     */
    public String ownDomain(String rel, int arg) { return domain.get(rel + "#" + arg); }

    //=======================================
    /**
     * Every relation below a relation in the subrelation hierarchy (not the relation itself).
     *
     * @param rel the relation
     * @return the subrelations, sorted by name
     */
    public Set<String> subrelationsOf(String rel) {
        Set<String> out = new java.util.TreeSet<>();
        for (String relation : subrelationOf.keySet()) if (!relation.equals(rel) && closure(relation, subrelationOf).contains(rel)) out.add(relation);
        return out;
    }

    //=======================================
    /**
     * The range of a function.
     *
     * @param fn the function
     * @return the class its values are instances of, or null
     */
    public String range(String fn) { return range.get(fn); }

    //=======================================
    /**
     * The rangeSubclass of a function.
     *
     * @param fn the function
     * @return the class its values are subclasses of, or null
     */
    public String rangeSubclass(String fn) { return rangeSubclass.get(fn); }

    //=======================================
    /**
     * Find the domain or domainSubclass of an argument, looking at the relation first and
     * then at the relations above it.
     *
     * @param map the declared classes, keyed "relation#n"
     * @param rel the relation
     * @param arg the argument number
     * @return the class, or null
     */
    private String inherited(Map<String, String> map, String rel, int arg) {
        for (String relation : closure(rel, subrelationOf)) {
            String cls = map.get(relation + "#" + arg);
            if (cls != null) return cls;
        }
        return null;
    }

    //=======================================
    /**
     * Judge how well a filler fits an argument of a relation.
     *
     * @param rel the relation
     * @param arg the argument number, from 1
     * @param constant the SUMO constant in the argument, or null
     * @param instanceOf the class the filler is known to be an instance of (a variable's
     *        class, a number's type, a function's range), or null
     * @param classUnder for a filler that is a class (the value of a rangeSubclass function),
     *        the class it is under, or null
     * @return +1 if it fits, -1 if it is known not to fit, 0 if nothing is known
     */
    public int fit(String rel, int arg, String constant, String instanceOf, String classUnder) {
        String sub = domainSubclass(rel, arg);
        if (sub != null) {
            if (constant != null) {
                if (!isKnown(constant)) return 0;
                return isSubclass(constant, sub) ? 1 : -1;
            }
            if (classUnder != null) return compatible(classUnder, sub);
            return 0;
        }
        String dom = domain(rel, arg);
        if (dom == null) return 0;
        if (constant != null) {
            if (!isKnown(constant)) return 0;
            return isInstance(constant, dom) ? 1 : -1;
        }
        if (instanceOf != null) return compatible(instanceOf, dom);
        return 0;
    }

    //=======================================
    /**
     * Judge a class against a required class.
     *
     * @param cls the filler's class
     * @param required the class required
     * @return +1 if cls is under required; 0 if it is more general (it may still fit) or
     *         unknown; else -1
     */
    private int compatible(String cls, String required) {
        if (!isKnown(cls) && !cls.equals("Entity")) return 0;
        if (isSubclass(cls, required)) return 1;
        return isSubclass(required, cls) ? 0 : -1;
    }

    //=======================================
    /**
     * The number of symbols in the hierarchies.
     *
     * @return the size of {@link #symbols}
     */
    public int size() { return symbols().size(); }

    //=======================================
    /**
     * All symbols that are first arguments of instance, subclass or subAttribute statements.
     *
     * @return a new set of the symbols
     */
    public Set<String> symbols() {
        Set<String> items = new HashSet<>(instanceOf.keySet());
        items.addAll(subclassOf.keySet());
        items.addAll(subAttributeOf.keySet());
        return items;
    }

    //=======================================
    /**
     * The instance statements, for saving the grammar.
     *
     * @return {term, class} pairs
     */
    List<String[]> instanceRows() { return rows(instanceOf); }

    //=======================================
    /**
     * The subclass statements, for saving the grammar.
     *
     * @return {class, parent} pairs
     */
    List<String[]> subclassRows() { return rows(subclassOf); }

    //=======================================
    /**
     * The subAttribute statements, for saving the grammar.
     *
     * @return {attribute, parent} pairs
     */
    List<String[]> subAttributeRows() { return rows(subAttributeOf); }

    //=======================================
    /**
     * The subrelation statements, for saving the grammar.
     *
     * @return {relation, parent} pairs
     */
    List<String[]> subrelationRows() { return rows(subrelationOf); }

    //=======================================
    /**
     * List a hierarchy as pairs.
     *
     * @param map each term's parents
     * @return {term, parent} pairs
     */
    private static List<String[]> rows(Map<String, Set<String>> map) {
        List<String[]> out = new ArrayList<>();
        map.forEach((key, values) -> values.forEach(value -> out.add(new String[]{key, value})));
        return out;
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    public static void showHelp() {

        System.out.println("Taxonomy class: SUMO's class, attribute and relation hierarchies and argument types");
        System.out.println("  options (with a leading '-'), each after a grammar file, whose taxonomy is used:");
        System.out.println("  h - show this help screen");
        System.out.println("  s <grammar> <Class> - print the superclasses of a class");
        System.out.println("  c <grammar> <term> - print the classes a term is an instance of");
        System.out.println("  d <grammar> <relation> <n> - print the domain of argument n of a relation");
        System.out.println("  f <grammar> <relation> <n> <constant> - print how well a constant fits argument n");
        System.out.println("  r <grammar> <relation> - print the subrelations of a relation");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option, the grammar file and the names looked up; too few arguments or
     *         -h prints the help
     * @throws java.io.IOException if the grammar cannot be read
     */
    public static void main(String[] args) throws java.io.IOException {

        if (args == null || args.length < 3 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        Taxonomy tax = Main.loadGrammar(java.nio.file.Path.of(args[1])).taxonomy;
        String name = args[2];
        switch (args[0]) {
            case "-s" -> System.out.println(tax.superclasses(name));
            case "-c" -> System.out.println(tax.classesOf(name));
            case "-d", "-f" -> {
                if (args.length < (args[0].equals("-d") ? 4 : 5)) { showHelp(); return; }
                int arg = Integer.parseInt(args[3]);
                if (args[0].equals("-d"))
                    System.out.println("domain " + tax.domain(name, arg) + ", domainSubclass " + tax.domainSubclass(name, arg));
                else System.out.println(tax.fit(name, arg, args[4], null, null));
            }
            case "-r" -> System.out.println(tax.subrelationsOf(name));
            default -> showHelp();
        }
    }
}
