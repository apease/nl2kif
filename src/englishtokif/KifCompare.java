package englishtokif;

import java.util.*;

/**
 * Compares SUO-KIF formulas up to the names of variables, the order of the
 * arguments of and/or, and the order of quantified variables, and describes
 * how two formulas differ.
 */
final class KifCompare {
    private KifCompare() {}

    private static final Set<String> COMMUTATIVE = Set.of("and", "or");
    private static final Set<String> QUANTIFIERS = Set.of("exists", "forall");
    private static final Set<String> CONNECTIVES = Set.of("and", "or", "not", "=>", "<=>", "exists", "forall");

    /** Do the two formulas say the same thing, up to renaming and reordering? */
    static boolean equivalent(String a, String b) {
        try {
            return canonical(a).equals(canonical(b));
        } catch (RuntimeException e) {
            return a.trim().equals(b.trim());
        }
    }

    /** A canonical form: and/or arguments sorted, variables renamed ?V01, ?V02... in order of use. */
    static String canonical(String kif) {
        Object t = parse(kif);
        String prev = null;
        for (int i = 0; i < 6; i++) {
            t = rename(sortTree(t));
            String s = str(t);
            if (s.equals(prev)) break;
            prev = s;
        }
        return str(t);
    }

    /**
     * How b differs from a: the atomic statements (variables blanked) that
     * only one of them has. Empty lists when only the structure differs.
     */
    static List<List<String>> difference(String expected, String actual) {
        List<String> e = atoms(parse(expected)), a = atoms(parse(actual));
        List<String> missing = new ArrayList<>(e), extra = new ArrayList<>(a);
        for (String x : a) missing.remove(x);
        for (String x : e) extra.remove(x);
        return List.of(missing, extra);
    }

    // ------------------------------------------------------------------ trees

    static Object parse(String s) {
        int[] pos = {0};
        Object t = read(s, pos);
        skip(s, pos);
        if (pos[0] < s.length()) throw new IllegalArgumentException("text after the formula: " + s.substring(pos[0]));
        return t;
    }

    private static void skip(String s, int[] p) {
        while (p[0] < s.length() && Character.isWhitespace(s.charAt(p[0]))) p[0]++;
    }

    private static Object read(String s, int[] p) {
        skip(s, p);
        if (p[0] >= s.length()) throw new IllegalArgumentException("unexpected end of formula");
        char c = s.charAt(p[0]);
        if (c == '(') {
            p[0]++;
            List<Object> l = new ArrayList<>();
            while (true) {
                skip(s, p);
                if (p[0] >= s.length()) throw new IllegalArgumentException("missing )");
                if (s.charAt(p[0]) == ')') { p[0]++; return l; }
                l.add(read(s, p));
            }
        }
        if (c == ')') throw new IllegalArgumentException("unexpected )");
        int st = p[0];
        if (c == '"') {
            p[0]++;
            while (p[0] < s.length() && s.charAt(p[0]) != '"') { if (s.charAt(p[0]) == '\\') p[0]++; p[0]++; }
            p[0]++;
            return s.substring(st, Math.min(p[0], s.length()));
        }
        while (p[0] < s.length() && !Character.isWhitespace(s.charAt(p[0])) && "()".indexOf(s.charAt(p[0])) < 0) p[0]++;
        return s.substring(st, p[0]);
    }

    static String str(Object t) {
        if (t instanceof String s) return s;
        StringBuilder sb = new StringBuilder("(");
        for (Object o : (List<?>) t) {
            if (sb.length() > 1) sb.append(' ');
            sb.append(str(o));
        }
        return sb.append(')').toString();
    }

    private static boolean isVar(Object t) { return t instanceof String s && (s.startsWith("?") || s.startsWith("@")); }

    private static String head(Object t) {
        return t instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof String h ? h : null;
    }

    /** The formula with variables blanked: its shape. */
    private static String shape(Object t) {
        if (t instanceof String s) return isVar(s) ? "?" : s;
        StringBuilder sb = new StringBuilder("(");
        for (Object o : (List<?>) t) sb.append(shape(o)).append(' ');
        return sb.append(')').toString();
    }

    private static Object sortTree(Object t) {
        if (!(t instanceof List<?> l)) return t;
        List<Object> out = new ArrayList<>();
        for (Object o : l) out.add(sortTree(o));
        String h = head(t);
        if (h != null && COMMUTATIVE.contains(h)) {
            List<Object> args = new ArrayList<>(out.subList(1, out.size()));
            args.sort(Comparator.comparing((Object o) -> shape(o)).thenComparing(KifCompare::str));
            out = new ArrayList<>();
            out.add(h);
            out.addAll(args);
        }
        return out;
    }

    /** Rename variables by first use outside quantifier lists; sort each quantifier's list. */
    private static Object rename(Object t) {
        Map<String, String> names = new LinkedHashMap<>();
        collect(t, names);
        return apply(t, names);
    }

    private static void collect(Object t, Map<String, String> names) {
        if (t instanceof String s) {
            if (isVar(s) && !names.containsKey(s)) names.put(s, String.format("?V%02d", names.size() + 1));
            return;
        }
        List<?> l = (List<?>) t;
        boolean quant = QUANTIFIERS.contains(head(t));
        for (int i = 0; i < l.size(); i++) {
            if (quant && i == 1) continue;                 // the variable list: not a use
            collect(l.get(i), names);
        }
        if (quant && l.size() > 1) collect(l.get(1), names);   // declared but never used
    }

    private static Object apply(Object t, Map<String, String> names) {
        if (t instanceof String s) return names.getOrDefault(s, s);
        List<?> l = (List<?>) t;
        List<Object> out = new ArrayList<>();
        for (Object o : l) out.add(apply(o, names));
        if (QUANTIFIERS.contains(head(t)) && out.size() > 1 && out.get(1) instanceof List<?> vars) {
            List<Object> sorted = new ArrayList<>(vars);
            sorted.sort(Comparator.comparing(KifCompare::str));
            out.set(1, sorted);
        }
        return out;
    }

    /** Atomic statements, variables blanked. */
    private static List<String> atoms(Object t) {
        List<String> out = new ArrayList<>();
        atoms(t, out);
        return out;
    }

    private static void atoms(Object t, List<String> out) {
        if (!(t instanceof List<?> l) || l.isEmpty()) return;
        String h = head(t);
        if (h != null && CONNECTIVES.contains(h)) {
            for (int i = QUANTIFIERS.contains(h) ? 2 : 1; i < l.size(); i++) atoms(l.get(i), out);
            return;
        }
        if ("holdsDuring".equals(h) && l.size() == 3) {         // (holdsDuring TIME FORMULA): the formula's atoms too
            out.add("(holdsDuring " + blank(l.get(1)) + " ...)");
            atoms(l.get(2), out);
            return;
        }
        out.add(blank(t));
    }

    private static String blank(Object t) {
        if (t instanceof String s) return isVar(s) ? "?" : s;
        StringBuilder sb = new StringBuilder("(");
        for (Object o : (List<?>) t) {
            if (sb.length() > 1) sb.append(' ');
            sb.append(blank(o));
        }
        return sb.append(')').toString();
    }
}
