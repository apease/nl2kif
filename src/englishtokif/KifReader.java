package englishtokif;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Reads the statements the translator needs from SUO-KIF files such as Merge.kif:
 * <pre>
 *   (format Lang rel "string")          the English template of a relation
 *   (termFormat Lang Term "string")     the English name of a term
 *   (instance Term Class)               the class hierarchy
 *   (subclass Class Parent)
 *   (domain rel n Class)                argument types, used to rank readings
 *   (domainSubclass rel n Class)
 *   (range fn Class), (rangeSubclass fn Class)   what a function returns
 *   (subAttribute Attr Parent)                    the attribute hierarchy
 *   (subrelation rel parent)                      argument types are inherited along it
 * </pre>
 * The file is read as real S-expressions: comments (from ; to the end of the line) and
 * string literals (which may span lines and contain \" escapes) are handled, so that a
 * statement inside a comment or a documentation string is never picked up. Only top-level
 * statements whose arguments are constants are kept; those inside rules mention variables
 * and are skipped.
 *
 * A string that runs into the start of another top-level statement before it is closed is
 * treated as unterminated: the statement is skipped with a warning and reading resumes at
 * the next statement.
 *
 * Major methods: {@link #read} and {@link #readString}; the statements read are in the
 * public lists. Used by {@link Grammar} when it builds a grammar; makes {@link Template}s
 * of the format statements.
 */
public class KifReader {

    /**
     * A termFormat statement: the language, the term and its English name.
     */
    public record TermFormat(String language, String symbol, String phrase) {}
    /**
     * A binary statement with two constant arguments (instance, subclass, subAttribute or
     * subrelation): its first and second argument.
     */
    public record Pair(String first, String second) {}
    /**
     * A domain, domainSubclass, range or rangeSubclass statement: the relation, the argument
     * number (0 for a range), the class, and whether the argument is a subclass of it rather
     * than an instance.
     */
    public record Domain(String relation, int arg, String cls, boolean subclass) {}

    public final List<Template> templates = new ArrayList<>();
    public final List<TermFormat> terms = new ArrayList<>();
    public final List<Pair> instances = new ArrayList<>();
    public final List<Pair> subclasses = new ArrayList<>();
    public final List<Domain> domains = new ArrayList<>();
    public final List<Pair> subAttributes = new ArrayList<>();
    public final List<Pair> subrelations = new ArrayList<>();
    /** Function ranges; Domain.arg is 0, Domain.subclass marks rangeSubclass. */
    public final List<Domain> ranges = new ArrayList<>();
    public final List<String> warnings = new ArrayList<>();

    private final Predicate<String> languageFilter;

    //=======================================
    /**
     * Make a reader that keeps the format and termFormat statements of some languages only.
     *
     * @param languageFilter which languages to keep, by their SUMO names
     */
    public KifReader(Predicate<String> languageFilter) { this.languageFilter = languageFilter; }

    //=======================================
    /**
     * Read a file and add its statements to the lists. Side effect: adds to the public lists
     * and to the warnings.
     *
     * @param file the .kif file
     * @return this reader
     * @throws IOException if the file cannot be read
     */
    public KifReader read(Path file) throws IOException {
        return readString(Files.readString(file, StandardCharsets.UTF_8), file.getFileName().toString());
    }

    // ------------------------------------------------------------------ S-expressions

    /**
     * A string literal, kept apart from constants.
     */
    record Str(String value) {}

    /**
     * Raised when a string literal runs into the start of another statement: where to resume.
     */
    private static final class Truncated extends RuntimeException {
        final int resumeAt;

        //=======================================
        /**
         * Make the signal of an unterminated string.
         *
         * @param resumeAt the position of the next statement
         */
        Truncated(int resumeAt) { super(null, null, false, false); this.resumeAt = resumeAt; }
    }

    private static final Pattern STATEMENT_START = Pattern.compile(
        "\\((format|termFormat|instance|subclass|documentation|domain|domainSubclass|subrelation|=>|<=>)[\\s)]");

    private String text;
    private int pos;

    //=======================================
    /**
     * Read SUO-KIF text and add its statements to the lists. Side effects: adds to the public
     * lists and to the warnings; the text and the position are kept in the reader while it
     * reads.
     *
     * @param text the SUO-KIF text
     * @param sourceName the file's name, for warnings
     * @return this reader
     */
    public KifReader readString(String text, String sourceName) {
        this.text = text;
        this.pos = 0;
        while (true) {
            skipSpace();
            if (pos >= text.length()) break;
            char ch = text.charAt(pos);
            if (ch != '(') { pos++; continue; }
            int start = pos;
            try {
                pos++;
                List<Object> form = readList();
                handle(form, sourceName, start);
            } catch (Truncated truncated) {
                warnings.add(sourceName + ":" + lineOf(start) + ": unterminated string, statement skipped");
                pos = truncated.resumeAt;
            } catch (IndexOutOfBoundsException eof) {
                warnings.add(sourceName + ":" + lineOf(start) + ": unexpected end of file");
                break;
            }
        }
        return this;
    }

    //=======================================
    /**
     * Skip whitespace and comments. Side effect: moves the position past them.
     */
    private void skipSpace() {
        while (pos < text.length()) {
            char ch = text.charAt(pos);
            if (ch == ';') {
                while (pos < text.length() && text.charAt(pos) != '\n') pos++;
            } else if (Character.isWhitespace(ch)) {
                pos++;
            } else break;
        }
    }

    //=======================================
    /**
     * Read the rest of a parenthesized expression; the position is just after its opening
     * parenthesis. Side effect: moves the position past the closing parenthesis.
     *
     * @return the elements: Strings for constants and variables, {@link Str} for string
     *         literals, Lists for expressions
     * @throws IndexOutOfBoundsException at the end of the text
     * @throws Truncated at an unterminated string
     */
    private List<Object> readList() {
        List<Object> out = new ArrayList<>();
        while (true) {
            skipSpace();
            char ch = text.charAt(pos);                      // throws at EOF
            if (ch == ')') { pos++; return out; }
            if (ch == '(') { pos++; out.add(readList()); }
            else if (ch == '"') { pos++; out.add(readStr()); }
            else out.add(readAtom());
        }
    }

    //=======================================
    /**
     * Read the rest of a string literal; the position is just after its opening quote. Line
     * breaks inside it, with the spaces around them, become single spaces. Side effect: moves
     * the position past the closing quote.
     *
     * @return the string literal
     * @throws Truncated if a line inside the string starts another statement
     */
    private Str readStr() {
        StringBuilder sb = new StringBuilder();
        while (true) {
            char ch = text.charAt(pos++);
            if (ch == '\\' && pos < text.length()) { sb.append(text.charAt(pos++)); continue; }
            if (ch == '"') return new Str(sb.toString().replaceAll("\\s*\\n\\s*", " "));
            if (ch == '\n' && STATEMENT_START.matcher(text).region(pos, text.length()).lookingAt())
                throw new Truncated(pos);
            sb.append(ch);
        }
    }

    //=======================================
    /**
     * Read a constant or a variable. Side effect: moves the position past it.
     *
     * @return its text
     */
    private String readAtom() {
        int start = pos;
        while (pos < text.length()) {
            char ch = text.charAt(pos);
            if (Character.isWhitespace(ch) || ch == '(' || ch == ')' || ch == '"' || ch == ';') break;
            pos++;
        }
        return text.substring(start, pos);
    }

    //=======================================
    /**
     * The line number of a position in the text, computed only for warnings.
     *
     * @param offset the position
     * @return the line number, from 1
     */
    private int lineOf(int offset) {
        int count = 1;
        for (int index = 0; index < offset && index < text.length(); index++) if (text.charAt(index) == '\n') count++;
        return count;
    }

    // ------------------------------------------------------------------ statements

    //=======================================
    /**
     * Decide whether an element is a constant (not a variable, a row variable, a string or an
     * expression).
     *
     * @param obj the element
     * @return true for a constant
     */
    private static boolean isConstant(Object obj) {
        return obj instanceof String name && !name.isEmpty() && name.charAt(0) != '?' && name.charAt(0) != '@';
    }

    //=======================================
    /**
     * Keep a top-level statement if it is one of the kinds read and its arguments are
     * constants. A format statement whose template cannot be used is skipped with a warning.
     * Side effect: adds to the public lists and to the warnings.
     *
     * @param fields the statement's elements
     * @param src the file's name, for warnings
     * @param offset the statement's position, for warnings
     */
    private void handle(List<Object> fields, String src, int offset) {
        if (fields.isEmpty() || !(fields.get(0) instanceof String head)) return;
        switch (head) {
            case "format", "termFormat" -> {
                if (fields.size() != 4 || !isConstant(fields.get(1)) || !isConstant(fields.get(2))
                        || !(fields.get(3) instanceof Str str)) return;
                String lang = (String) fields.get(1), name = (String) fields.get(2);
                if (!languageFilter.test(lang)) return;
                if (head.equals("termFormat")) {
                    terms.add(new TermFormat(lang, name, str.value()));
                } else {
                    Template template = new Template(lang, name, str.value());
                    if (template.isSupported()) templates.add(template);
                    else warnings.add(src + ":" + lineOf(offset) + ": " + name + ": " + template.problem() + ", skipped");
                }
            }
            case "instance", "subclass", "subAttribute", "subrelation" -> {
                if (fields.size() != 3 || !isConstant(fields.get(1)) || !isConstant(fields.get(2))) return;
                Pair pair = new Pair((String) fields.get(1), (String) fields.get(2));
                switch (head) {
                    case "instance" -> instances.add(pair);
                    case "subclass" -> subclasses.add(pair);
                    case "subAttribute" -> subAttributes.add(pair);
                    default -> subrelations.add(pair);
                }
            }
            case "range", "rangeSubclass" -> {
                if (fields.size() != 3 || !isConstant(fields.get(1)) || !isConstant(fields.get(2))) return;
                ranges.add(new Domain((String) fields.get(1), 0, (String) fields.get(2), head.equals("rangeSubclass")));
            }
            case "domain", "domainSubclass" -> {
                if (fields.size() != 4 || !isConstant(fields.get(1)) || !isConstant(fields.get(3))
                        || !(fields.get(2) instanceof String argNum) || !argNum.matches("\\d+")) return;
                domains.add(new Domain((String) fields.get(1), Integer.parseInt(argNum), (String) fields.get(3),
                                       head.equals("domainSubclass")));
            }
            default -> { }
        }
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    public static void showHelp() {

        System.out.println("KifReader class: read the statements the translator needs from SUO-KIF files");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  c <file.kif>... - count the statements of each kind read from the files");
        System.out.println("  f <file.kif> <relation> - print the English format templates of a relation");
        System.out.println("  t <file.kif> <term> - print the English names (termFormat) of a term");
        System.out.println("  w <file.kif>... - print the warnings, such as unterminated strings");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option, the files and the name looked up; no arguments or -h prints the
     *         help
     * @throws IOException if a file cannot be read
     */
    public static void main(String[] args) throws IOException {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        KifReader reader = new KifReader(lang -> lang.equals("EnglishLanguage") || lang.equals("EnglishWrittenLanguage"));
        switch (args[0]) {
            case "-c", "-w" -> {
                for (int index = 1; index < args.length; index++) reader.read(Path.of(args[index]));
                if (args[0].equals("-w")) { reader.warnings.forEach(System.out::println); return; }
                System.out.println(reader.templates.size() + " format, " + reader.terms.size() + " termFormat, "
                    + reader.instances.size() + " instance, " + reader.subclasses.size() + " subclass, "
                    + reader.subAttributes.size() + " subAttribute, " + reader.subrelations.size() + " subrelation, "
                    + reader.domains.size() + " domain/domainSubclass, " + reader.ranges.size() + " range/rangeSubclass, "
                    + reader.warnings.size() + " warnings");
            }
            case "-f", "-t" -> {
                if (args.length < 3) { showHelp(); return; }
                reader.read(Path.of(args[1]));
                if (args[0].equals("-f")) {
                    for (Template template : reader.templates)
                        if (template.relation.equals(args[2])) System.out.println(template.source);
                } else {
                    for (TermFormat term : reader.terms)
                        if (term.symbol().equals(args[2])) System.out.println(term.phrase());
                }
            }
            default -> showHelp();
        }
    }
}
