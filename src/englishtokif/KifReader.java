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
 * Reads the statements the translator needs from SUO-KIF files such as
 * Merge.kif:
 *
 *   (format Lang rel "string")          English template for a relation
 *   (termFormat Lang Term "string")     English phrase for a term
 *   (instance Term Class)               taxonomy
 *   (subclass Class Parent)
 *   (domain rel n Class)                argument types, used to rank readings
 *   (domainSubclass rel n Class)
 *   (range fn Class), (rangeSubclass fn Class)   what a function returns
 *   (subAttribute Attr Parent)                    attribute hierarchy
 *   (subrelation rel parent)                      domain inheritance
 *
 * The file is read as real S-expressions: comments (; to end of line) and
 * string literals (which may span lines and contain \" escapes) are handled,
 * so a statement inside a comment or a documentation string is never picked
 * up. Only top-level statements whose arguments are constants are kept;
 * those inside rules mention variables and are skipped.
 *
 * A string that runs into the start of another top-level statement before
 * it is closed is treated as truncated: the statement is skipped with a
 * warning and reading resumes at the next statement.
 */
public class KifReader {

    public record TermFormat(String language, String symbol, String phrase) {}
    public record Pair(String a, String b) {}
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

    public KifReader(Predicate<String> languageFilter) { this.languageFilter = languageFilter; }

    public KifReader read(Path file) throws IOException {
        return readString(Files.readString(file, StandardCharsets.UTF_8), file.getFileName().toString());
    }

    // ------------------------------------------------------------------ S-expressions

    /** A string literal, kept apart from atoms. */
    record Str(String value) {}

    private static final class Truncated extends RuntimeException {
        final int resumeAt;
        Truncated(int resumeAt) { super(null, null, false, false); this.resumeAt = resumeAt; }
    }

    private static final Pattern STATEMENT_START = Pattern.compile(
        "\\((format|termFormat|instance|subclass|documentation|domain|domainSubclass|subrelation|=>|<=>)[\\s)]");

    private String text;
    private int pos;

    public KifReader readString(String text, String sourceName) {
        this.text = text;
        this.pos = 0;
        while (true) {
            skipSpace();
            if (pos >= text.length()) break;
            char c = text.charAt(pos);
            if (c != '(') { pos++; continue; }
            int start = pos;
            try {
                pos++;
                List<Object> form = readList();
                handle(form, sourceName, start);
            } catch (Truncated t) {
                warnings.add(sourceName + ":" + lineOf(start) + ": unterminated string, statement skipped");
                pos = t.resumeAt;
            } catch (IndexOutOfBoundsException eof) {
                warnings.add(sourceName + ":" + lineOf(start) + ": unexpected end of file");
                break;
            }
        }
        return this;
    }

    private void skipSpace() {
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (c == ';') {
                while (pos < text.length() && text.charAt(pos) != '\n') pos++;
            } else if (Character.isWhitespace(c)) {
                pos++;
            } else break;
        }
    }

    private List<Object> readList() {
        List<Object> out = new ArrayList<>();
        while (true) {
            skipSpace();
            char c = text.charAt(pos);                      // throws at EOF
            if (c == ')') { pos++; return out; }
            if (c == '(') { pos++; out.add(readList()); }
            else if (c == '"') { pos++; out.add(readStr()); }
            else out.add(readAtom());
        }
    }

    private Str readStr() {
        StringBuilder sb = new StringBuilder();
        while (true) {
            char c = text.charAt(pos++);
            if (c == '\\' && pos < text.length()) { sb.append(text.charAt(pos++)); continue; }
            if (c == '"') return new Str(sb.toString().replaceAll("\\s*\\n\\s*", " "));
            if (c == '\n' && STATEMENT_START.matcher(text).region(pos, text.length()).lookingAt())
                throw new Truncated(pos);
            sb.append(c);
        }
    }

    private String readAtom() {
        int b = pos;
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (Character.isWhitespace(c) || c == '(' || c == ')' || c == '"' || c == ';') break;
            pos++;
        }
        return text.substring(b, pos);
    }

    /** Line number of an offset; only computed for warnings. */
    private int lineOf(int offset) {
        int n = 1;
        for (int i = 0; i < offset && i < text.length(); i++) if (text.charAt(i) == '\n') n++;
        return n;
    }

    // ------------------------------------------------------------------ statements

    private static boolean isConstant(Object o) {
        return o instanceof String s && !s.isEmpty() && s.charAt(0) != '?' && s.charAt(0) != '@';
    }

    private void handle(List<Object> f, String src, int offset) {
        if (f.isEmpty() || !(f.get(0) instanceof String head)) return;
        switch (head) {
            case "format", "termFormat" -> {
                if (f.size() != 4 || !isConstant(f.get(1)) || !isConstant(f.get(2))
                        || !(f.get(3) instanceof Str s)) return;
                String lang = (String) f.get(1), name = (String) f.get(2);
                if (!languageFilter.test(lang)) return;
                if (head.equals("termFormat")) {
                    terms.add(new TermFormat(lang, name, s.value()));
                } else {
                    Template t = new Template(lang, name, s.value());
                    if (t.isSupported()) templates.add(t);
                    else warnings.add(src + ":" + lineOf(offset) + ": " + name + ": " + t.problem() + ", skipped");
                }
            }
            case "instance", "subclass", "subAttribute", "subrelation" -> {
                if (f.size() != 3 || !isConstant(f.get(1)) || !isConstant(f.get(2))) return;
                Pair p = new Pair((String) f.get(1), (String) f.get(2));
                switch (head) {
                    case "instance" -> instances.add(p);
                    case "subclass" -> subclasses.add(p);
                    case "subAttribute" -> subAttributes.add(p);
                    default -> subrelations.add(p);
                }
            }
            case "range", "rangeSubclass" -> {
                if (f.size() != 3 || !isConstant(f.get(1)) || !isConstant(f.get(2))) return;
                ranges.add(new Domain((String) f.get(1), 0, (String) f.get(2), head.equals("rangeSubclass")));
            }
            case "domain", "domainSubclass" -> {
                if (f.size() != 4 || !isConstant(f.get(1)) || !isConstant(f.get(3))
                        || !(f.get(2) instanceof String n) || !n.matches("\\d+")) return;
                domains.add(new Domain((String) f.get(1), Integer.parseInt(n), (String) f.get(3),
                                       head.equals("domainSubclass")));
            }
            default -> { }
        }
    }
}
