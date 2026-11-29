package englishtokif;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One SUMO "format" template, which gives the English for a relation, such as
 * <pre>  (format EnglishLanguage part "%1 is %n a &amp;%part of %2")</pre>
 * The markup supported (as documented in english_format.kif):
 * <pre>
 *   %1, %2 ...        an argument
 *   %n                "not", in the negated form only
 *   %n{text}          text in the negated form only
 *   %p{text}          text in the positive form only
 *   &amp;%word            a link in SigmaKEE; read as the plain word
 *   %*{range}[delim]  a list of arguments: the range "2-" means argument 2 onward (by
 *                     default all); the delimiter is by default a space. The parser reads
 *                     two or more terms separated by the delimiter; with the delimiter ","
 *                     or "and", "and" may also join the last two ("A, B and C").
 *   %%                a literal percent sign
 *   %qp{text}, %qn{text}  text that SigmaKEE prints only for a question; dropped here,
 *                     since the input is statements. A question template that leaves an
 *                     argument out ("%qp{What} account is at %2") is not a statement and
 *                     is rejected.
 * </pre>
 * Text attached to an argument is a suffix on the last word of that argument: "%2th" (the
 * 2th element), "%1s" (plural), "%2(s)" (optional plural).
 *
 * {@link #expand} gives the sequence of words and arguments for one polarity; each such
 * sequence becomes one path of word transitions in the {@link Grammar}. Major methods:
 * {@link #expand}, {@link #isSupported} and {@link #hasNegatedForm}. Made by
 * {@link KifReader}; used by {@link Grammar} and {@link Parser}, which reads the paths back
 * with {@link Element#fromLabel}.
 */
public class Template {

    /**
     * When a piece of a template is printed: always, in the negated form only, or in the
     * positive form only.
     */
    public enum Cond { ALWAYS, NEG_ONLY, POS_ONLY }

    /**
     * A piece of a compiled template: literal text, or an argument (its number, or 0 for the
     * list), with when it is printed.
     */
    static final class Segment {
        final String text;   // literal text, or null for an argument / list
        final int arg;       // argument number, or 0 for the list
        final Cond cond;

        //=======================================
        /**
         * Make a piece.
         *
         * @param text the literal text, or null for an argument or the list
         * @param arg the argument number, or 0 for the list
         * @param cond when the piece is printed
         */
        Segment(String text, int arg, Cond cond) { this.text = text; this.arg = arg; this.cond = cond; }
    }

    /**
     * An element of an expanded template: a word, an argument, or a list of arguments. An
     * argument may carry a suffix glued to its last word, possibly optional.
     */
    public static final class Element {
        public final String word;     // lower case, or null for a slot
        public final int arg;         // argument number; for a list, the first argument
        public final String suffix;   // for an argument: text glued to its end ("" if none)
        public final boolean optionalSuffix;
        public final String delim;    // for a list slot, else null

        //=======================================
        /**
         * Make an element.
         *
         * @param word the word in lower case, or null for an argument or a list
         * @param arg the argument number; for a list, its first argument
         * @param suffix the text glued to the end of an argument ("" if none)
         * @param optional whether the suffix may be absent
         * @param delim the delimiter of a list, else null
         */
        private Element(String word, int arg, String suffix, boolean optional, String delim) {
            this.word = word; this.arg = arg; this.suffix = suffix; this.optionalSuffix = optional; this.delim = delim;
        }

        //=======================================
        /**
         * Make a word element.
         *
         * @param wordText the word
         * @return the element, with the word in lower case
         */
        public static Element word(String wordText) { return new Element(wordText.toLowerCase(), 0, "", false, null); }

        //=======================================
        /**
         * Make an argument element.
         *
         * @param number the argument number
         * @return the element
         */
        public static Element arg(int number) { return new Element(null, number, "", false, null); }

        //=======================================
        /**
         * Make a list element.
         *
         * @param from the first argument of the list
         * @param delim the delimiter between the list's terms
         * @return the element
         */
        public static Element list(int from, String delim) { return new Element(null, from, "", false, delim); }

        //=======================================
        /**
         * Make a copy of an argument element with a suffix.
         *
         * @param text the suffix
         * @param optional whether it may be absent
         * @return the new element
         */
        Element withSuffix(String text, boolean optional) { return new Element(null, arg, text.toLowerCase(), optional, null); }

        //=======================================
        /**
         * Decide whether the element is a single argument.
         *
         * @return true for an argument
         */
        public boolean isArg() { return word == null && delim == null; }

        //=======================================
        /**
         * Decide whether the element is a list of arguments.
         *
         * @return true for a list
         */
        public boolean isList() { return delim != null; }

        //=======================================
        /**
         * The label of the element's transition in the grammar: a word; "%n" for argument n;
         * "%n|suffix" or "%n|suffix?" for an argument with a suffix; "%*n|delim" for a list.
         *
         * @return the label
         */
        public String label() {
            if (isList()) return "%*" + arg + "|" + delim;
            if (isArg()) return suffix.isEmpty() ? "%" + arg : "%" + arg + "|" + suffix + (optionalSuffix ? "?" : "");
            return word;
        }

        //=======================================
        /**
         * Show the element as its label.
         *
         * @return the label
         */
        @Override public String toString() { return label(); }

        //=======================================
        /**
         * Read a transition label of the grammar back into an element (used by the parser).
         *
         * @param label the label
         * @return the element
         */
        public static Element fromLabel(String label) {
            if (label.startsWith("%*")) {
                int bar = label.indexOf('|');
                return list(Integer.parseInt(label.substring(2, bar)), label.substring(bar + 1));
            }
            if (label.length() > 1 && label.charAt(0) == '%' && Character.isDigit(label.charAt(1))) {
                int bar = label.indexOf('|');
                if (bar < 0) return arg(Integer.parseInt(label.substring(1)));
                String suffixText = label.substring(bar + 1);
                boolean optional = suffixText.endsWith("?");
                return arg(Integer.parseInt(label.substring(1, bar)))
                    .withSuffix(optional ? suffixText.substring(0, suffixText.length() - 1) : suffixText, optional);
            }
            return word(label);
        }
    }

    public final String language;
    public final String relation;
    public final String source;
    private final List<Segment> segments = new ArrayList<>();
    private int arity = 0;
    private int listFrom = 0;          // first argument of the %* list, 0 if none
    private String listDelim = " ";
    private boolean supported = true;
    private boolean hasQuestionMarkup = false;
    private String problem = null;

    private static final Pattern ARGNUM = Pattern.compile("%(\\d+)");
    private static final Pattern LIST = Pattern.compile("%\\*(?:\\{([^}]*)})?(?:\\[([^\\]]*)])?");
    private static final Pattern MARKER = Pattern.compile("«(\\d+|\\*)»");

    //=======================================
    /**
     * Compile a format template.
     *
     * @param language the SUMO language of the template
     * @param relation the relation (or function) it is for
     * @param source the format string
     */
    public Template(String language, String relation, String source) {
        this.language = language;
        this.relation = relation;
        this.source = source;
        compile();
    }

    //=======================================
    /**
     * The highest argument number the template prints.
     *
     * @return the arity (for a list, the arguments before it)
     */
    public int arity() { return arity; }

    //=======================================
    /**
     * Decide whether the template has a list of arguments.
     *
     * @return true if it has a %* list
     */
    public boolean hasList() { return listFrom > 0; }

    //=======================================
    /**
     * The first argument of the list.
     *
     * @return the argument number, or 0 if there is no list
     */
    public int listFrom() { return listFrom; }

    //=======================================
    /**
     * The delimiter of the list.
     *
     * @return the delimiter (a space by default)
     */
    public String listDelim() { return listDelim; }

    //=======================================
    /**
     * Decide whether the template can be used.
     *
     * @return false if it is malformed, has no arguments, or is a question form
     */
    public boolean isSupported() { return supported; }

    //=======================================
    /**
     * Why the template cannot be used.
     *
     * @return the reason, or null if it can be
     */
    public String problem() { return problem; }

    //=======================================
    /**
     * Decide whether the template is for a function (SUMO functions end with "Fn").
     *
     * @return true for a function
     */
    public boolean isFunction() { return relation.endsWith("Fn"); }

    //=======================================
    /**
     * Compile the format string into pieces, recording the arity and the list, or why it
     * cannot be used. Side effect: fills the template's pieces and fields.
     */
    private void compile() {
        StringBuilder text = new StringBuilder();
        int index = 0;
        while (index >= 0 && index < source.length()) {
            char ch = source.charAt(index);
            if (ch == '&' && index + 1 < source.length() && source.charAt(index + 1) == '%') { index += 2; continue; }
            if (ch != '%' || index + 1 >= source.length()) { text.append(ch); index++; continue; }
            char code = source.charAt(index + 1);
            if (Character.isDigit(code)) { flush(text); index = compileArgument(index); }
            else if (code == 'n' || code == 'p') { flush(text); index = compilePolarity(index, code); }
            else if (code == '*') index = compileList(index, text);
            else if (isQuestionMarkup(index)) index = compileQuestionMarkup(index);
            else if (code == '%') { text.append('%'); index += 2; }
            else { text.append(ch); index++; }
        }
        if (index < 0) return;
        flush(text);
        if (arity == 0 && listFrom == 0) { fail("template has no arguments"); return; }
        if (hasQuestionMarkup) checkStatesEveryArgument();
    }

    //=======================================
    /**
     * Compile an argument ("%N") at a position. Side effect: adds a piece and updates the
     * arity.
     *
     * @param index the position of the %
     * @return the position after the argument
     */
    private int compileArgument(int index) {
        Matcher match = ARGNUM.matcher(source);
        match.find(index);
        int number = Integer.parseInt(match.group(1));
        segments.add(new Segment(null, number, Cond.ALWAYS));
        arity = Math.max(arity, number);
        return match.end();
    }

    //=======================================
    /**
     * Compile "%n", "%n{text}" or "%p{text}" at a position. Side effect: adds a piece, or
     * marks the template unusable.
     *
     * @param index the position of the %
     * @param code 'n' or 'p'
     * @return the position after the markup, or -1 if a brace is not closed
     */
    private int compilePolarity(int index, char code) {
        Cond cond = code == 'n' ? Cond.NEG_ONLY : Cond.POS_ONLY;
        int after = index + 2;
        if (after < source.length() && source.charAt(after) == '{') {
            int close = source.indexOf('}', after);
            if (close < 0) { fail("unclosed {"); return -1; }
            String inner = source.substring(after + 1, close).replace("&%", "");
            segments.add(new Segment(inner, 0, cond));
            return close + 1;
        }
        if (code == 'n') segments.add(new Segment("not", 0, cond));
        return after;
    }

    //=======================================
    /**
     * Compile a list "%*{range}[delim]" at a position. Side effects: adds the text before it
     * and the list as pieces, and records the list; marks the template unusable if it has a
     * second list.
     *
     * @param index the position of the %
     * @param text the literal text not yet added
     * @return the position after the markup, or -1 on failure
     */
    private int compileList(int index, StringBuilder text) {
        if (listFrom > 0) { fail("more than one %* list"); return -1; }
        Matcher match = LIST.matcher(source);
        match.find(index);
        flush(text);
        String range = match.group(1), delim = match.group(2);
        listFrom = 1;
        if (range != null && !range.isBlank()) {
            Matcher num = Pattern.compile("\\d+").matcher(range);
            if (num.find()) listFrom = Integer.parseInt(num.group());
        }
        listDelim = delim == null || delim.isEmpty() ? " " : delim.trim().isEmpty() ? " " : delim.trim();
        segments.add(new Segment(null, 0, Cond.ALWAYS));
        arity = Math.max(arity, listFrom - 1);
        return match.end();
    }

    //=======================================
    /**
     * Decide whether "%qp{" or "%qn{" starts at a position.
     *
     * @param index the position of the %
     * @return true for question markup
     */
    private boolean isQuestionMarkup(int index) {
        return source.charAt(index + 1) == 'q' && index + 3 < source.length()
               && (source.charAt(index + 2) == 'p' || source.charAt(index + 2) == 'n') && source.charAt(index + 3) == '{';
    }

    //=======================================
    /**
     * Skip question markup at a position: a template whose question text starts with a
     * question word is a question form and cannot be used. Side effect: records that the
     * template has question markup, or marks it unusable.
     *
     * @param index the position of the %
     * @return the position after the markup, or -1 on failure
     */
    private int compileQuestionMarkup(int index) {
        int close = source.indexOf('}', index + 3);
        if (close < 0) { fail("unclosed {"); return -1; }
        hasQuestionMarkup = true;
        String query = source.substring(index + 4, close).trim().toLowerCase();
        if (query.matches("(what|where|who|whom|which|when|how)\\b.*")) {
            fail("question form (\"" + source.substring(index + 4, close) + " ...\")");
            return -1;
        }
        return close + 1;
    }

    //=======================================
    /**
     * Mark a template with question markup unusable if it leaves out an argument (it asks
     * for that argument instead of stating it). Side effect: may mark the template unusable.
     */
    private void checkStatesEveryArgument() {
        java.util.Set<Integer> printed = new java.util.HashSet<>();
        for (Segment segment : segments) if (segment.text == null && segment.arg > 0) printed.add(segment.arg);
        for (int number = 1; number <= arity; number++)
            if (!printed.contains(number) && !(listFrom > 0 && number >= listFrom)) {
                fail("question form (argument " + number + " is asked for, not stated)");
                return;
            }
    }

    //=======================================
    /**
     * Add the literal text collected so far as a piece. Side effect: adds the piece and
     * empties the text.
     *
     * @param text the text
     */
    private void flush(StringBuilder text) {
        if (text.length() > 0) {
            segments.add(new Segment(text.toString(), 0, Cond.ALWAYS));
            text.setLength(0);
        }
    }

    //=======================================
    /**
     * Mark the template unusable. Side effect: sets the reason.
     *
     * @param why the reason
     */
    private void fail(String why) { supported = false; problem = why; }

    //=======================================
    /**
     * Make the sequence of words and arguments for one polarity. The template is printed with
     * argument markers and split into tokens, so that a suffix such as "&amp;%want%p{s}" joins
     * its word ("wants" or "want") and text glued to an argument becomes its suffix.
     *
     * @param negated true for the negated form
     * @return the elements, in order
     */
    public List<Element> expand(boolean negated) {
        // Print the string for this polarity with slot markers, so that a
        // suffix such as "&%want%p{s}" joins its word ("wants" / "want").
        StringBuilder sb = new StringBuilder();
        for (Segment segment : segments) {
            if (segment.cond == Cond.NEG_ONLY && !negated) continue;
            if (segment.cond == Cond.POS_ONLY && negated) continue;
            if (segment.text != null) sb.append(segment.text);
            else if (segment.arg > 0) sb.append(" «").append(segment.arg).append('»');
            else sb.append(" «*» ");
        }
        List<Element> out = new ArrayList<>();
        List<String> pendingWords = new ArrayList<>();
        for (String word : Tokenizer.tokenize(sb.toString())) {
            Matcher match = MARKER.matcher(word);
            int last = 0;
            boolean any = false;
            while (match.find()) {
                any = true;
                if (match.start() > last) pendingWords.add(word.substring(last, match.start()));
                flushWords(pendingWords, out);
                out.add(match.group(1).equals("*") ? Element.list(listFrom, listDelim)
                                               : Element.arg(Integer.parseInt(match.group(1))));
                last = match.end();
            }
            String rest = word.substring(last);
            if (!any) { pendingWords.add(word); continue; }
            if (rest.isEmpty()) continue;
            Element prev = out.get(out.size() - 1);
            if (prev.isArg() && rest.equalsIgnoreCase("(s)")) {
                out.set(out.size() - 1, prev.withSuffix("s", true));
            } else if (prev.isArg() && Character.isLetter(rest.charAt(0))) {
                out.set(out.size() - 1, prev.withSuffix(rest, false));
            } else {
                pendingWords.addAll(Tokenizer.tokenize(rest.replace("(", " ( ").replace(")", " ) ")));
            }
        }
        flushWords(pendingWords, out);
        return out;
    }

    //=======================================
    /**
     * Add the words collected so far as word elements, normalized as the parser's input is.
     * Side effects: adds to the elements and empties the words.
     *
     * @param words the words
     * @param out the elements
     */
    private static void flushWords(List<String> words, List<Element> out) {
        if (words.isEmpty()) return;
        for (String[] parts : Tokenizer.normalize(words)) out.add(Element.word(parts[1]));
        words.clear();
    }

    //=======================================
    /**
     * Decide whether the template prints differently when negated.
     *
     * @return true if it has %n or %p markup
     */
    public boolean hasNegatedForm() {
        for (Segment segment : segments) if (segment.cond != Cond.ALWAYS) return true;
        return false;
    }

    //=======================================
    /**
     * Show the template as the format statement it came from.
     *
     * @return the statement
     */
    @Override public String toString() {
        return "(format " + language + " " + relation + " \"" + source + "\")";
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    public static void showHelp() {

        System.out.println("Template class: compile a SUMO format template into word and argument sequences");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  e <relation> \"<format>\" - print the positive and the negated sequences of the template,");
        System.out.println("      or why it cannot be used");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args -e, the relation and the format string; anything else prints the help
     */
    public static void main(String[] args) {

        if (args == null || args.length < 3 || !args[0].equals("-e")) {
            showHelp();
            return;
        }
        Template template = new Template("EnglishLanguage", args[1], args[2]);
        if (!template.isSupported()) {
            System.out.println("not usable: " + template.problem());
            return;
        }
        System.out.println("arity " + template.arity() + (template.hasList() ? ", list from argument " + template.listFrom() : ""));
        System.out.println("positive: " + template.expand(false));
        if (template.hasNegatedForm()) System.out.println("negated:  " + template.expand(true));
    }
}
