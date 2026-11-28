package englishtokif;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits English text into word tokens. The same tokenizer and the same
 * normalization are used for template literals, termFormat phrases and user
 * input, so that all three are compared on equal terms.
 *
 * Rules:
 *   - split on whitespace;
 *   - strip sentence punctuation . ; : ! ? and double quotes from word edges;
 *   - a comma at the end of a word becomes its own token "," (lists use it);
 *   - an opening parenthesis at the start and a closing one at the end of a
 *     word become their own tokens, so "(1 + 2)" is ( 1 + 2 ); parentheses
 *     inside a word are kept, so "dB(A)" stays one token.
 *
 * {@link #normalize} folds contractions into the forms the templates use,
 * keeping tense: "don't", "does not", "do not" -> "doesn't"; "did not" ->
 * "didn't"; "isn't" -> "is not"; "wasn't" -> "was not"; "won't" -> "will
 * not"; "will not be" / "won't be" -> "will be not" (so it lines up with
 * "is not"); "I'm" -> "I am".
 */
public final class Tokenizer {

    private static final String EDGE_PUNCT = ".;:!?\"";

    /** A KIF variable token, with any punctuation after it: "?WHO", "?X1,". */
    private static final java.util.regex.Pattern KIF_VARIABLE =
        java.util.regex.Pattern.compile("(\\?[A-Za-z][A-Za-z0-9_-]*)([.,;:!?\"]*)");

    private Tokenizer() {}

    /** Tokens in their original case. */
    public static List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        for (String raw : text.trim().split("\\s+")) {
            java.util.regex.Matcher v = KIF_VARIABLE.matcher(raw);
            if (v.matches()) {                       // a SUO-KIF variable, as in questions: "?WHO owns a car"
                out.add(v.group(1));
                if (v.group(2).equals(",")) out.add(",");
                continue;
            }
            String t = strip(raw);
            List<String> tail = new ArrayList<>();
            boolean changed = true;
            while (changed && !t.isEmpty()) {
                changed = false;
                if (t.length() > 1 && t.charAt(0) == '(') { out.add("("); t = t.substring(1); changed = true; }
                if (!t.isEmpty() && t.endsWith(",")) { tail.add(0, ","); t = t.substring(0, t.length() - 1); changed = true; }
                if (t.length() > 1 && t.endsWith(")") && t.indexOf('(') < 0) {
                    tail.add(0, ")"); t = t.substring(0, t.length() - 1); changed = true;
                }
                t = strip(t);
            }
            if (!t.isEmpty()) out.add(t);
            out.addAll(tail);
        }
        return out;
    }

    /** Lower-cased, normalized tokens: used as keys for matching. */
    public static List<String> tokenizeLower(String text) {
        List<String[]> pairs = normalize(tokenize(text));
        List<String> out = new ArrayList<>();
        for (String[] p : pairs) out.add(p[1]);
        return out;
    }

    /**
     * Contraction folding. Returns {original, lower-case normalized} pairs so
     * the parser can keep original spelling for new symbol names.
     */
    public static List<String[]> normalize(List<String> in) {
        List<String[]> out = new ArrayList<>();
        for (int i = 0; i < in.size(); i++) {
            String w = in.get(i), lw = w.toLowerCase().replace('’', '\'');
            String next = i + 1 < in.size() ? in.get(i + 1).toLowerCase() : "";
            switch (lw) {
                case "don't", "doesn't" -> out.add(new String[]{w, "doesn't"});
                case "didn't" -> out.add(new String[]{w, "didn't"});
                case "do", "does", "did" -> {
                    if (next.equals("not")) { out.add(new String[]{w, lw.equals("did") ? "didn't" : "doesn't"}); i++; }
                    else out.add(new String[]{w, lw});
                }
                case "wasn't" -> { out.add(new String[]{"was", "was"}); out.add(new String[]{"not", "not"}); }
                case "weren't" -> { out.add(new String[]{"were", "were"}); out.add(new String[]{"not", "not"}); }
                case "won't", "will" -> {
                    boolean neg = lw.equals("won't") || next.equals("not");
                    int skip = lw.equals("will") && next.equals("not") ? 1 : 0;
                    String after = i + 1 + skip < in.size() ? in.get(i + 1 + skip).toLowerCase() : "";
                    out.add(new String[]{w, "will"});
                    if (neg && after.equals("be")) {            // will not be -> will be not
                        out.add(new String[]{"be", "be"});
                        out.add(new String[]{"not", "not"});
                        i += 1 + skip;
                    } else if (neg) {
                        out.add(new String[]{"not", "not"});
                        i += skip;
                    }
                }
                case "isn't" -> { out.add(new String[]{"is", "is"}); out.add(new String[]{"not", "not"}); }
                case "aren't" -> { out.add(new String[]{"are", "are"}); out.add(new String[]{"not", "not"}); }
                case "i'm" -> { out.add(new String[]{"I", "i"}); out.add(new String[]{"am", "am"}); }
                default -> out.add(new String[]{w, lw});
            }
        }
        return out;
    }

    static String strip(String s) {
        int b = 0, e = s.length();
        while (b < e && EDGE_PUNCT.indexOf(s.charAt(b)) >= 0) b++;
        while (e > b && EDGE_PUNCT.indexOf(s.charAt(e - 1)) >= 0) e--;
        return s.substring(b, e);
    }

    /** Join tokens into a lookup key. */
    public static String key(List<String> toks) {
        return String.join(" ", toks).toLowerCase();
    }
}
