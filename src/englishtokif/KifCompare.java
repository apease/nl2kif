package englishtokif;

import java.util.*;

/**
 * Compares SUO-KIF formulas up to the names of their variables, the order of the
 * arguments of conjunctions and disjunctions, and the order of quantified variables, and
 * describes how two formulas differ.
 *
 * Formulas are read into trees: a String for a constant, a variable or a string literal,
 * and a List for a parenthesized expression. Major methods: {@link #equivalent},
 * {@link #canonical} and {@link #difference}. Used by {@link TestStatus} to judge
 * translations against the expected ones, and by others that compare formulas. The class
 * has no state.
 */
final class KifCompare {
    //=======================================
    /**
     * Not used: the class has only static methods.
     */
    private KifCompare() {}

    private static final Set<String> COMMUTATIVE = Set.of("and", "or");
    private static final Set<String> QUANTIFIERS = Set.of("exists", "forall");
    private static final Set<String> CONNECTIVES = Set.of("and", "or", "not", "=>", "<=>", "exists", "forall");

    //=======================================
    /**
     * Decide whether two formulas are the same up to renaming variables and reordering the
     * arguments of "and" and "or" and the variables of quantifiers.
     *
     * @param first a formula
     * @param second another formula
     * @return true if their canonical forms are equal (or, if either cannot be read, if their
     *         texts are equal)
     */
    static boolean equivalent(String first, String second) {
        try {
            return canonical(first).equals(canonical(second));
        } catch (RuntimeException error) {
            return first.trim().equals(second.trim());
        }
    }

    //=======================================
    /**
     * Put a formula in a canonical form: the arguments of "and" and "or" sorted, each
     * quantifier's variables sorted, and the variables renamed ?V01, ?V02, ... in order of
     * first use. Sorting and renaming are repeated until the form no longer changes (at most
     * six rounds).
     *
     * @param kif the formula
     * @return the canonical form, as text
     * @throws IllegalArgumentException if the formula cannot be read
     */
    static String canonical(String kif) {
        Object term = parse(kif);
        String prev = null;
        for (int index = 0; index < 6; index++) {
            term = rename(sortTree(term));
            String text = str(term);
            if (text.equals(prev)) break;
            prev = text;
        }
        return str(term);
    }

    //=======================================
    /**
     * Describe how one formula differs from another: the atomic formulas (with their
     * variables blanked out) that only one of them has.
     *
     * @param expected the expected formula
     * @param actual the formula found
     * @return two lists: the atomic formulas missing from actual, and the extra ones in it;
     *         both empty when only the structure differs
     */
    static List<List<String>> difference(String expected, String actual) {
        List<String> expectedAtoms = atoms(parse(expected)), actualAtoms = atoms(parse(actual));
        List<String> missing = new ArrayList<>(expectedAtoms), extra = new ArrayList<>(actualAtoms);
        for (String item : actualAtoms) missing.remove(item);
        for (String item : expectedAtoms) extra.remove(item);
        return List.of(missing, extra);
    }

    // ------------------------------------------------------------------ trees

    //=======================================
    /**
     * Read a formula into a tree.
     *
     * @param text the formula
     * @return the tree: a String or a List of trees
     * @throws IllegalArgumentException if the text is not one well-formed expression
     */
    static Object parse(String text) {
        int[] pos = {0};
        Object term = read(text, pos);
        skip(text, pos);
        if (pos[0] < text.length()) throw new IllegalArgumentException("text after the formula: " + text.substring(pos[0]));
        return term;
    }

    //=======================================
    /**
     * Skip whitespace. Side effect: moves the position past it.
     *
     * @param text the text
     * @param span a one-element array holding the position
     */
    private static void skip(String text, int[] span) {
        while (span[0] < text.length() && Character.isWhitespace(text.charAt(span[0]))) span[0]++;
    }

    //=======================================
    /**
     * Read one expression at the position. Side effect: moves the position past it.
     *
     * @param text the text
     * @param span a one-element array holding the position
     * @return the expression's tree
     * @throws IllegalArgumentException at the end of the text or at an unmatched parenthesis
     */
    private static Object read(String text, int[] span) {
        skip(text, span);
        if (span[0] >= text.length()) throw new IllegalArgumentException("unexpected end of formula");
        char ch = text.charAt(span[0]);
        if (ch == '(') {
            span[0]++;
            List<Object> list = new ArrayList<>();
            while (true) {
                skip(text, span);
                if (span[0] >= text.length()) throw new IllegalArgumentException("missing )");
                if (text.charAt(span[0]) == ')') { span[0]++; return list; }
                list.add(read(text, span));
            }
        }
        if (ch == ')') throw new IllegalArgumentException("unexpected )");
        int start = span[0];
        if (ch == '"') {
            span[0]++;
            while (span[0] < text.length() && text.charAt(span[0]) != '"') { if (text.charAt(span[0]) == '\\') span[0]++; span[0]++; }
            span[0]++;
            return text.substring(start, Math.min(span[0], text.length()));
        }
        while (span[0] < text.length() && !Character.isWhitespace(text.charAt(span[0])) && "()".indexOf(text.charAt(span[0])) < 0) span[0]++;
        return text.substring(start, span[0]);
    }

    //=======================================
    /**
     * Write a tree as text, with single spaces.
     *
     * @param term the tree
     * @return the formula's text
     */
    static String str(Object term) {
        if (term instanceof String text) return text;
        StringBuilder sb = new StringBuilder("(");
        for (Object obj : (List<?>) term) {
            if (sb.length() > 1) sb.append(' ');
            sb.append(str(obj));
        }
        return sb.append(')').toString();
    }

    //=======================================
    /**
     * Decide whether a tree is a variable (?X) or a row variable (@ROW).
     *
     * @param term the tree
     * @return true for a variable
     */
    private static boolean isVar(Object term) {
        return term instanceof String name && (name.startsWith("?") || name.startsWith("@"));
    }

    //=======================================
    /**
     * The operator or predicate of an expression.
     *
     * @param term the tree
     * @return its first element if it is a non-empty list starting with a constant, else null
     */
    private static String head(Object term) {
        return term instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof String first ? first : null;
    }

    //=======================================
    /**
     * Write a tree with its variables blanked out, used to sort the arguments of "and" and
     * "or" by structure first.
     *
     * @param term the tree
     * @return the text, with each variable written as "?"
     */
    private static String shape(Object term) {
        if (term instanceof String text) return isVar(text) ? "?" : text;
        StringBuilder sb = new StringBuilder("(");
        for (Object obj : (List<?>) term) sb.append(shape(obj)).append(' ');
        return sb.append(')').toString();
    }

    //=======================================
    /**
     * Sort the arguments of every "and" and "or" in a tree, by shape and then by text.
     *
     * @param term the tree
     * @return a new tree with the arguments sorted
     */
    private static Object sortTree(Object term) {
        if (!(term instanceof List<?> list)) return term;
        List<Object> out = new ArrayList<>();
        for (Object obj : list) out.add(sortTree(obj));
        String header = head(term);
        if (header != null && COMMUTATIVE.contains(header)) {
            List<Object> args = new ArrayList<>(out.subList(1, out.size()));
            args.sort(Comparator.comparing((Object obj) -> shape(obj)).thenComparing(KifCompare::str));
            out = new ArrayList<>();
            out.add(header);
            out.addAll(args);
        }
        return out;
    }

    //=======================================
    /**
     * Rename the variables of a tree in order of first use (uses in quantifier lists count
     * last) and sort each quantifier's list of variables.
     *
     * @param term the tree
     * @return a new tree
     */
    private static Object rename(Object term) {
        Map<String, String> names = new LinkedHashMap<>();
        collect(term, names);
        return apply(term, names);
    }

    //=======================================
    /**
     * Give each variable of a tree a new name, in order of first use outside the quantifiers'
     * variable lists; variables that are declared but not used come last. Side effect: adds
     * to the map.
     *
     * @param term the tree
     * @param names the new name of each variable found so far
     */
    private static void collect(Object term, Map<String, String> names) {
        if (term instanceof String text) {
            if (isVar(text) && !names.containsKey(text)) names.put(text, String.format("?V%02d", names.size() + 1));
            return;
        }
        List<?> list = (List<?>) term;
        boolean quant = QUANTIFIERS.contains(head(term));
        for (int index = 0; index < list.size(); index++) {
            if (quant && index == 1) continue;                 // the variable list: not a use
            collect(list.get(index), names);
        }
        if (quant && list.size() > 1) collect(list.get(1), names);   // declared but never used
    }

    //=======================================
    /**
     * Rename the variables of a tree and sort each quantifier's list of variables.
     *
     * @param term the tree
     * @param names the new name of each variable
     * @return a new tree
     */
    private static Object apply(Object term, Map<String, String> names) {
        if (term instanceof String text) return names.getOrDefault(text, text);
        List<?> list = (List<?>) term;
        List<Object> out = new ArrayList<>();
        for (Object obj : list) out.add(apply(obj, names));
        if (QUANTIFIERS.contains(head(term)) && out.size() > 1 && out.get(1) instanceof List<?> vars) {
            List<Object> sorted = new ArrayList<>(vars);
            sorted.sort(Comparator.comparing(KifCompare::str));
            out.set(1, sorted);
        }
        return out;
    }

    //=======================================
    /**
     * List the atomic formulas of a tree, with their variables blanked out.
     *
     * @param term the tree
     * @return the atomic formulas, in order
     */
    private static List<String> atoms(Object term) {
        List<String> out = new ArrayList<>();
        atoms(term, out);
        return out;
    }

    //=======================================
    /**
     * Add the atomic formulas of a tree to a list, looking inside the logical operators and
     * quantifiers; for (holdsDuring TIME FORMULA), the time and the formula's atomic formulas
     * are both listed. Side effect: adds to the list.
     *
     * @param term the tree
     * @param out the list
     */
    private static void atoms(Object term, List<String> out) {
        if (!(term instanceof List<?> list) || list.isEmpty()) return;
        String header = head(term);
        if (header != null && CONNECTIVES.contains(header)) {
            for (int index = QUANTIFIERS.contains(header) ? 2 : 1; index < list.size(); index++) atoms(list.get(index), out);
            return;
        }
        if ("holdsDuring".equals(header) && list.size() == 3) {         // (holdsDuring TIME FORMULA): the formula's atoms too
            out.add("(holdsDuring " + blank(list.get(1)) + " ...)");
            atoms(list.get(2), out);
            return;
        }
        out.add(blank(term));
    }

    //=======================================
    /**
     * Write a tree as text with its variables blanked out.
     *
     * @param term the tree
     * @return the text, with each variable written as "?"
     */
    private static String blank(Object term) {
        if (term instanceof String text) return isVar(text) ? "?" : text;
        StringBuilder sb = new StringBuilder("(");
        for (Object obj : (List<?>) term) {
            if (sb.length() > 1) sb.append(' ');
            sb.append(blank(obj));
        }
        return sb.append(')').toString();
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("KifCompare class: compare SUO-KIF formulas up to renaming and reordering");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  c \"<formula>\" - print the canonical form of the formula");
        System.out.println("  e \"<formula>\" \"<formula>\" - say whether the two formulas are equivalent");
        System.out.println("  d \"<expected>\" \"<actual>\" - print the atomic formulas only one of them has");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and the formulas; no arguments or -h prints the help
     */
    public static void main(String[] args) {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        switch (args[0]) {
            case "-c" -> System.out.println(canonical(args[1]));
            case "-e", "-d" -> {
                if (args.length < 3) { showHelp(); return; }
                if (args[0].equals("-e")) System.out.println(equivalent(args[1], args[2]) ? "equivalent" : "different");
                else {
                    List<List<String>> diff = difference(args[1], args[2]);
                    diff.get(0).forEach(atom -> System.out.println("missing: " + atom));
                    diff.get(1).forEach(atom -> System.out.println("extra:   " + atom));
                }
            }
            default -> showHelp();
        }
    }
}
