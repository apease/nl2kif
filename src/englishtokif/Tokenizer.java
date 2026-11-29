package englishtokif;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits English text into tokens: words, numbers and the few punctuation marks that the
 * grammar uses. The same splitting and the same normalization are applied to the English
 * of the format templates, to the English names of terms and to the user's input, so that
 * all three are compared on equal terms.
 *
 * Rules:
 *   - split on whitespace;
 *   - strip the sentence punctuation . ; : ! ? and double quotes from the edges of words;
 *   - a comma at the end of a word becomes its own token "," (lists use it);
 *   - an opening parenthesis at the start and a closing one at the end of a word become
 *     their own tokens, so "(1 + 2)" is ( 1 + 2 ); parentheses inside a word are kept, so
 *     "dB(A)" stays one token;
 *   - a SUO-KIF variable such as "?WHO" is one token.
 *
 * {@link #normalize} folds contractions into the forms the templates use, keeping the
 * tense: "don't", "does not", "do not" become "doesn't"; "did not" becomes "didn't";
 * "isn't" becomes "is not"; "wasn't" becomes "was not"; "won't" becomes "will not";
 * "will not be" and "won't be" become "will be not" (so that they line up with "is not");
 * "I'm" becomes "I am".
 *
 * Major methods: {@link #tokenize}, {@link #tokenizeLower}, {@link #normalize} and
 * {@link #key}. Used by {@link Grammar} (to build the grammar's word paths), by
 * {@link Parser} (to read sentences) and by the classes that compare English text.
 * The class has no state.
 */
public final class Tokenizer {

    private static final String EDGE_PUNCT = ".;:!?\"";

    /** A KIF variable token, with any punctuation after it: "?WHO", "?X1,". */
    private static final java.util.regex.Pattern KIF_VARIABLE =
        java.util.regex.Pattern.compile("(\\?[A-Za-z][A-Za-z0-9_-]*)([.,;:!?\"]*)");

    //=======================================
    /**
     * Not used: the class has only static methods.
     */
    private Tokenizer() {}

    //=======================================
    /**
     * Split text into tokens, keeping their original case.
     *
     * @param text the English text; null gives no tokens
     * @return the tokens, in order
     */
    public static List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        for (String raw : text.trim().split("\\s+")) {
            java.util.regex.Matcher match = KIF_VARIABLE.matcher(raw);
            if (match.matches()) {                       // a SUO-KIF variable, as in questions: "?WHO owns a car"
                out.add(match.group(1));
                if (match.group(2).equals(",")) out.add(",");
                continue;
            }
            String word = strip(raw);
            List<String> tail = new ArrayList<>();
            boolean changed = true;
            while (changed && !word.isEmpty()) {
                changed = false;
                if (word.length() > 1 && word.charAt(0) == '(') { out.add("("); word = word.substring(1); changed = true; }
                if (!word.isEmpty() && word.endsWith(",")) { tail.add(0, ","); word = word.substring(0, word.length() - 1); changed = true; }
                if (word.length() > 1 && word.endsWith(")") && word.indexOf('(') < 0) {
                    tail.add(0, ")"); word = word.substring(0, word.length() - 1); changed = true;
                }
                word = strip(word);
            }
            if (!word.isEmpty()) out.add(word);
            out.addAll(tail);
        }
        return out;
    }

    //=======================================
    /**
     * Split text into lower-case normalized tokens, as used for matching against the grammar.
     *
     * @param text the English text
     * @return the normalized tokens, in order (contractions folded as described for the class)
     */
    public static List<String> tokenizeLower(String text) {
        List<String[]> pairs = normalize(tokenize(text));
        List<String> out = new ArrayList<>();
        for (String[] parts : pairs) out.add(parts[1]);
        return out;
    }

    //=======================================
    /**
     * Fold contractions and lower-case the tokens. The original spelling is kept beside each
     * normalized form, so that callers can still use it, for example to name a new constant.
     * A token may become two ("isn't" becomes "is" and "not") and two may become one ("does
     * not" becomes "doesn't").
     *
     * @param in the tokens, as returned by {@link #tokenize}
     * @return pairs {original spelling, lower-case normalized form}, in order
     */
    public static List<String[]> normalize(List<String> in) {
        List<String[]> out = new ArrayList<>();
        for (int index = 0; index < in.size(); index++) {
            String word = in.get(index), lower = word.toLowerCase().replace('’', '\'');
            String next = index + 1 < in.size() ? in.get(index + 1).toLowerCase() : "";
            switch (lower) {
                case "don't", "doesn't" -> out.add(new String[]{word, "doesn't"});
                case "didn't" -> out.add(new String[]{word, "didn't"});
                case "do", "does", "did" -> {
                    if (next.equals("not")) { out.add(new String[]{word, lower.equals("did") ? "didn't" : "doesn't"}); index++; }
                    else out.add(new String[]{word, lower});
                }
                case "wasn't" -> { out.add(new String[]{"was", "was"}); out.add(new String[]{"not", "not"}); }
                case "weren't" -> { out.add(new String[]{"were", "were"}); out.add(new String[]{"not", "not"}); }
                case "won't", "will" -> {
                    boolean neg = lower.equals("won't") || next.equals("not");
                    int skip = lower.equals("will") && next.equals("not") ? 1 : 0;
                    String after = index + 1 + skip < in.size() ? in.get(index + 1 + skip).toLowerCase() : "";
                    out.add(new String[]{word, "will"});
                    if (neg && after.equals("be")) {            // will not be -> will be not
                        out.add(new String[]{"be", "be"});
                        out.add(new String[]{"not", "not"});
                        index += 1 + skip;
                    } else if (neg) {
                        out.add(new String[]{"not", "not"});
                        index += skip;
                    }
                }
                case "isn't" -> { out.add(new String[]{"is", "is"}); out.add(new String[]{"not", "not"}); }
                case "aren't" -> { out.add(new String[]{"are", "are"}); out.add(new String[]{"not", "not"}); }
                case "i'm" -> { out.add(new String[]{"I", "i"}); out.add(new String[]{"am", "am"}); }
                default -> out.add(new String[]{word, lower});
            }
        }
        return out;
    }

    //=======================================
    /**
     * Remove sentence punctuation (. ; : ! ? and double quotes) from both ends of a word.
     *
     * @param text the word
     * @return the word without the punctuation at its ends (possibly empty)
     */
    static String strip(String text) {
        int begin = 0, end = text.length();
        while (begin < end && EDGE_PUNCT.indexOf(text.charAt(begin)) >= 0) begin++;
        while (end > begin && EDGE_PUNCT.indexOf(text.charAt(end - 1)) >= 0) end--;
        return text.substring(begin, end);
    }

    //=======================================
    /**
     * Join tokens into the lower-case lookup key used by the grammar's tables.
     *
     * @param words the tokens
     * @return the tokens joined by single spaces, in lower case
     */
    public static String key(List<String> words) {
        return String.join(" ", words).toLowerCase();
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    public static void showHelp() {

        System.out.println("Tokenizer class: split English text into words and punctuation marks");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  t \"<text>\" - print the tokens of the text, one per line");
        System.out.println("  n \"<text>\" - print each token with its lower-case normalized form");
        System.out.println("  k \"<text>\" - print the lookup key of the text");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and the text; no arguments or -h prints the help
     */
    public static void main(String[] args) {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        String text = String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length));
        switch (args[0]) {
            case "-t" -> tokenize(text).forEach(System.out::println);
            case "-n" -> normalize(tokenize(text)).forEach(pair -> System.out.println(pair[0] + "\t" + pair[1]));
            case "-k" -> System.out.println(key(tokenize(text)));
            default -> showHelp();
        }
    }
}
