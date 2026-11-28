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
 * Types from SUMO, used by the parser to tell class nouns ("a table") from
 * individuals ("my wheel") and to prefer readings whose arguments fit the
 * relation's argument types.
 *
 * Statements used, with the SUMO axioms that give them their meaning here:
 *   (instance T C), (subclass C P)       C's instances are P's instances
 *   (subAttribute A1 A2)                 with (instance A2 C), gives (instance A1 C)
 *   (domain R n C)                       argument n of R is an instance of C
 *   (domainSubclass R n C)               argument n of R is a subclass of C
 *   (subrelation R1 R2)                  R1 inherits R2's domain and domainSubclass
 *   (range F C), (rangeSubclass F C)     what function F returns: an instance / a subclass of C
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

    private void changed() { ancestorCache.clear(); classesCache.clear(); }

    public void addInstance(String term, String cls) { add(instanceOf, term, cls); }
    public void addSubclass(String cls, String parent) { add(subclassOf, cls, parent); }
    public void addSubAttribute(String attr, String parent) { add(subAttributeOf, attr, parent); }
    public void addSubrelation(String rel, String parent) { add(subrelationOf, rel, parent); }

    private void add(Map<String, Set<String>> m, String a, String b) {
        m.computeIfAbsent(a, k -> new LinkedHashSet<>()).add(b);
        changed();
    }

    public void addDomain(String rel, int arg, String cls, boolean subclass) {
        (subclass ? domainSubclass : domain).put(rel + "#" + arg, cls);
    }

    public void addRange(String fn, String cls, boolean subclass) {
        (subclass ? rangeSubclass : range).put(fn, cls);
    }

    public boolean isKnown(String sym) {
        return instanceOf.containsKey(sym) || subclassOf.containsKey(sym) || subAttributeOf.containsKey(sym);
    }

    /** A symbol used as a class: it has a superclass, or is an instance of a kind of Class. */
    public boolean isClass(String sym) {
        if (subclassOf.containsKey(sym) || sym.equals("Entity")) return true;
        for (String c : classesOf(sym))
            if (c.equals("Class") || c.equals("SetOrClass")) return true;
        return false;
    }

    /** All superclasses of cls, including cls itself and Entity. */
    public Set<String> superclasses(String cls) {
        Set<String> cached = ancestorCache.get(cls);
        if (cached != null) return cached;
        Set<String> seen = closure(cls, subclassOf);
        seen.add("Entity");
        ancestorCache.put(cls, seen);
        return seen;
    }

    /**
     * Every class term is an instance of: its direct classes, those of the
     * attributes it is a subAttribute of, and all their superclasses.
     */
    public Set<String> classesOf(String term) {
        Set<String> cached = classesCache.get(term);
        if (cached != null) return cached;
        Set<String> out = new LinkedHashSet<>();
        for (String t : closure(term, subAttributeOf))
            for (String c : instanceOf.getOrDefault(t, Set.of()))
                out.addAll(superclasses(c));
        classesCache.put(term, out);
        return out;
    }

    private static Set<String> closure(String start, Map<String, Set<String>> parents) {
        Set<String> seen = new LinkedHashSet<>();
        Deque<String> todo = new ArrayDeque<>(List.of(start));
        while (!todo.isEmpty()) {
            String c = todo.pop();
            if (seen.add(c)) todo.addAll(parents.getOrDefault(c, Set.of()));
        }
        return seen;
    }

    public boolean isSubclass(String cls, String ancestor) {
        return superclasses(cls).contains(ancestor);
    }

    public boolean isInstance(String term, String cls) {
        return cls.equals("Entity") || classesOf(term).contains(cls);
    }

    /** domain of rel's argument n, inherited through subrelation if rel has none of its own. */
    public String domain(String rel, int arg) { return inherited(domain, rel, arg); }
    public String domainSubclass(String rel, int arg) { return inherited(domainSubclass, rel, arg); }
    /** The domain declared for rel's argument n itself, not inherited from a superrelation. */
    public String ownDomain(String rel, int arg) { return domain.get(rel + "#" + arg); }

    /** Every relation below rel in the subrelation hierarchy (not rel itself). */
    public Set<String> subrelationsOf(String rel) {
        Set<String> out = new java.util.TreeSet<>();
        for (String r : subrelationOf.keySet()) if (!r.equals(rel) && closure(r, subrelationOf).contains(rel)) out.add(r);
        return out;
    }

    public String range(String fn) { return range.get(fn); }
    public String rangeSubclass(String fn) { return rangeSubclass.get(fn); }

    private String inherited(Map<String, String> m, String rel, int arg) {
        for (String r : closure(rel, subrelationOf)) {
            String c = m.get(r + "#" + arg);
            if (c != null) return c;
        }
        return null;
    }

    /**
     * How well a filler fits argument n of rel:
     * +1 it fits, -1 it is known not to fit, 0 nothing is known.
     *
     * @param constant  the SUMO constant in the slot, or null
     * @param instanceOf the class the filler is known to be an instance of (a
     *                  variable's restriction, a number's type, a function's range), or null
     * @param classUnder for a class-valued filler (a rangeSubclass function), the class it is under
     */
    public int fit(String rel, int n, String constant, String instanceOf, String classUnder) {
        String sub = domainSubclass(rel, n);
        if (sub != null) {
            if (constant != null) {
                if (!isKnown(constant)) return 0;
                return isSubclass(constant, sub) ? 1 : -1;
            }
            if (classUnder != null) return compatible(classUnder, sub);
            return 0;
        }
        String dom = domain(rel, n);
        if (dom == null) return 0;
        if (constant != null) {
            if (!isKnown(constant)) return 0;
            return isInstance(constant, dom) ? 1 : -1;
        }
        if (instanceOf != null) return compatible(instanceOf, dom);
        return 0;
    }

    /** +1 if cls is under required, 0 if it is more general (it may still fit) or unknown, else -1. */
    private int compatible(String cls, String required) {
        if (!isKnown(cls) && !cls.equals("Entity")) return 0;
        if (isSubclass(cls, required)) return 1;
        return isSubclass(required, cls) ? 0 : -1;
    }

    public int size() { return symbols().size(); }

    /** All symbols that are first arguments of instance, subclass or subAttribute. */
    public Set<String> symbols() {
        Set<String> s = new HashSet<>(instanceOf.keySet());
        s.addAll(subclassOf.keySet());
        s.addAll(subAttributeOf.keySet());
        return s;
    }

    List<String[]> instanceRows() { return rows(instanceOf); }
    List<String[]> subclassRows() { return rows(subclassOf); }
    List<String[]> subAttributeRows() { return rows(subAttributeOf); }
    List<String[]> subrelationRows() { return rows(subrelationOf); }

    private static List<String[]> rows(Map<String, Set<String>> m) {
        List<String[]> out = new ArrayList<>();
        m.forEach((k, vs) -> vs.forEach(v -> out.add(new String[]{k, v})));
        return out;
    }
}
