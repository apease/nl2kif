package englishtokif;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One SUMO "format" template, e.g.
 *   (format EnglishLanguage part "%1 is %n a &%part of %2")
 *
 * Supported markup (as documented in english_format.kif):
 *
 *   %1, %2 ...        argument slot
 *   %n                "not", negated form only
 *   %n{text}          text, negated form only
 *   %p{text}          text, positive form only
 *   &%word            hyperlink marker in SigmaKEE; printed as plain "word"
 *   %*{range}[delim]  a list of arguments: range "2-" means argument 2 onward
 *                     (default: all); delim defaults to a space. The parser
 *                     reads two or more terms separated by the delimiter;
 *                     with delimiter "," or "and", "and" may also join the
 *                     last two ("A, B and C").
 *   %%                a literal percent sign
 *   %qp{text}, %qn{text}  text printed only when SigmaKEE renders a question;
 *                     dropped here, since the input is statements. A question
 *                     template that leaves an argument out ("%qp{What}
 *                     account is at %2") is not a statement and is rejected.
 *
 * Text attached to an argument is a suffix on that argument's last word:
 * "%2th" (2th element), "%1s" (plural), "%2(s)" (optional plural).
 *
 * {@link #expand(boolean)} gives the word / slot sequence for one polarity;
 * that sequence becomes one path in the grammar graph.
 */
public class Template {

    public enum Cond { ALWAYS, NEG_ONLY, POS_ONLY }

    /** A piece of a compiled template. */
    static final class Segment {
        final String text;   // literal text, or null for an argument / list
        final int arg;       // argument number, or 0 for the list
        final Cond cond;
        Segment(String text, int arg, Cond cond) { this.text = text; this.arg = arg; this.cond = cond; }
    }

    /** An element of an expanded template: a word, an argument slot, or a list slot. */
    public static final class Element {
        public final String word;     // lower case, or null for a slot
        public final int arg;         // argument number; for a list, the first argument
        public final String suffix;   // for an argument: text glued to its end ("" if none)
        public final boolean optionalSuffix;
        public final String delim;    // for a list slot, else null

        private Element(String word, int arg, String suffix, boolean opt, String delim) {
            this.word = word; this.arg = arg; this.suffix = suffix; this.optionalSuffix = opt; this.delim = delim;
        }
        public static Element word(String w) { return new Element(w.toLowerCase(), 0, "", false, null); }
        public static Element arg(int n) { return new Element(null, n, "", false, null); }
        public static Element list(int from, String delim) { return new Element(null, from, "", false, delim); }
        Element withSuffix(String s, boolean opt) { return new Element(null, arg, s.toLowerCase(), opt, null); }

        public boolean isArg() { return word == null && delim == null; }
        public boolean isList() { return delim != null; }

        /**
         * Edge label in the grammar graph: a word; "%n"; "%n|suffix" or
         * "%n|suffix?" for an argument with a suffix; "%*n|delim" for a list.
         */
        public String label() {
            if (isList()) return "%*" + arg + "|" + delim;
            if (isArg()) return suffix.isEmpty() ? "%" + arg : "%" + arg + "|" + suffix + (optionalSuffix ? "?" : "");
            return word;
        }
        @Override public String toString() { return label(); }

        /** Parse a graph edge label back into an element (used by the parser). */
        public static Element fromLabel(String label) {
            if (label.startsWith("%*")) {
                int bar = label.indexOf('|');
                return list(Integer.parseInt(label.substring(2, bar)), label.substring(bar + 1));
            }
            if (label.length() > 1 && label.charAt(0) == '%' && Character.isDigit(label.charAt(1))) {
                int bar = label.indexOf('|');
                if (bar < 0) return arg(Integer.parseInt(label.substring(1)));
                String suf = label.substring(bar + 1);
                boolean opt = suf.endsWith("?");
                return arg(Integer.parseInt(label.substring(1, bar)))
                    .withSuffix(opt ? suf.substring(0, suf.length() - 1) : suf, opt);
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

    public Template(String language, String relation, String source) {
        this.language = language;
        this.relation = relation;
        this.source = source;
        compile();
    }

    public int arity() { return arity; }
    public boolean hasList() { return listFrom > 0; }
    public int listFrom() { return listFrom; }
    public String listDelim() { return listDelim; }
    public boolean isSupported() { return supported; }
    public String problem() { return problem; }
    public boolean isFunction() { return relation.endsWith("Fn"); }

    private void compile() {
        String s = source;
        StringBuilder text = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '&' && i + 1 < s.length() && s.charAt(i + 1) == '%') { i += 2; continue; }
            if (c != '%' || i + 1 >= s.length()) { text.append(c); i++; continue; }
            char d = s.charAt(i + 1);
            if (Character.isDigit(d)) {
                Matcher m = ARGNUM.matcher(s);
                m.find(i);
                flush(text);
                int n = Integer.parseInt(m.group(1));
                segments.add(new Segment(null, n, Cond.ALWAYS));
                arity = Math.max(arity, n);
                i = m.end();
            } else if (d == 'n' || d == 'p') {
                flush(text);
                Cond cond = d == 'n' ? Cond.NEG_ONLY : Cond.POS_ONLY;
                int j = i + 2;
                if (j < s.length() && s.charAt(j) == '{') {
                    int close = s.indexOf('}', j);
                    if (close < 0) { fail("unclosed {"); return; }
                    String inner = s.substring(j + 1, close).replace("&%", "");
                    segments.add(new Segment(inner, 0, cond));
                    i = close + 1;
                } else {
                    if (d == 'n') segments.add(new Segment("not", 0, cond));
                    i = j;
                }
            } else if (d == '*') {
                if (listFrom > 0) { fail("more than one %* list"); return; }
                Matcher m = LIST.matcher(s);
                m.find(i);
                flush(text);
                String range = m.group(1), delim = m.group(2);
                listFrom = 1;
                if (range != null && !range.isBlank()) {
                    Matcher num = Pattern.compile("\\d+").matcher(range);
                    if (num.find()) listFrom = Integer.parseInt(num.group());
                }
                listDelim = delim == null || delim.isEmpty() ? " " : delim.trim().isEmpty() ? " " : delim.trim();
                segments.add(new Segment(null, 0, Cond.ALWAYS));
                arity = Math.max(arity, listFrom - 1);
                i = m.end();
            } else if (d == 'q' && i + 3 < s.length() && (s.charAt(i + 2) == 'p' || s.charAt(i + 2) == 'n')
                       && s.charAt(i + 3) == '{') {
                int close = s.indexOf('}', i + 3);
                if (close < 0) { fail("unclosed {"); return; }
                hasQuestionMarkup = true;
                String q = s.substring(i + 4, close).trim().toLowerCase();
                if (q.matches("(what|where|who|whom|which|when|how)\\b.*")) {
                    fail("question form (\"" + s.substring(i + 4, close) + " ...\")");
                    return;
                }
                i = close + 1;
            } else if (d == '%') {
                text.append('%');
                i += 2;
            } else {
                text.append(c);
                i++;
            }
        }
        flush(text);
        if (arity == 0 && listFrom == 0) { fail("template has no arguments"); return; }
        if (hasQuestionMarkup) {
            java.util.Set<Integer> printed = new java.util.HashSet<>();
            for (Segment seg : segments) if (seg.text == null && seg.arg > 0) printed.add(seg.arg);
            for (int n = 1; n <= arity; n++)
                if (!printed.contains(n) && !(listFrom > 0 && n >= listFrom)) {
                    fail("question form (argument " + n + " is asked for, not stated)");
                    return;
                }
        }
    }

    private void flush(StringBuilder text) {
        if (text.length() > 0) {
            segments.add(new Segment(text.toString(), 0, Cond.ALWAYS));
            text.setLength(0);
        }
    }

    private void fail(String why) { supported = false; problem = why; }

    /** The sequence of words and slots for one polarity. */
    public List<Element> expand(boolean negated) {
        // Print the string for this polarity with slot markers, so that a
        // suffix such as "&%want%p{s}" joins its word ("wants" / "want").
        StringBuilder sb = new StringBuilder();
        for (Segment seg : segments) {
            if (seg.cond == Cond.NEG_ONLY && !negated) continue;
            if (seg.cond == Cond.POS_ONLY && negated) continue;
            if (seg.text != null) sb.append(seg.text);
            else if (seg.arg > 0) sb.append(" «").append(seg.arg).append('»');
            else sb.append(" «*» ");
        }
        List<Element> out = new ArrayList<>();
        List<String> pendingWords = new ArrayList<>();
        for (String tok : Tokenizer.tokenize(sb.toString())) {
            Matcher m = MARKER.matcher(tok);
            int last = 0;
            boolean any = false;
            while (m.find()) {
                any = true;
                if (m.start() > last) pendingWords.add(tok.substring(last, m.start()));
                flushWords(pendingWords, out);
                out.add(m.group(1).equals("*") ? Element.list(listFrom, listDelim)
                                               : Element.arg(Integer.parseInt(m.group(1))));
                last = m.end();
            }
            String rest = tok.substring(last);
            if (!any) { pendingWords.add(tok); continue; }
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

    private static void flushWords(List<String> words, List<Element> out) {
        if (words.isEmpty()) return;
        for (String[] p : Tokenizer.normalize(words)) out.add(Element.word(p[1]));
        words.clear();
    }

    /** True if the template prints differently when negated. */
    public boolean hasNegatedForm() {
        for (Segment seg : segments) if (seg.cond != Cond.ALWAYS) return true;
        return false;
    }

    @Override public String toString() {
        return "(format " + language + " " + relation + " \"" + source + "\")";
    }
}
