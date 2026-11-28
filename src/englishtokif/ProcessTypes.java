package englishtokif;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A ProcessTypes spreadsheet (CSV): for each SUMO process class, the classes
 * that may fill its subject, object and indirect object, the case role each
 * plays, the prepositions that introduce them, and the English verb form.
 *
 * Columns, as in the SUMO project's sheet:
 *   0 verb (the process class)   1 subject class   2 CaseRole
 *   3 object class   4 CaseRole   5 preposition (introducing the object, e.g. "laughs AT")
 *   6 indir. obj. class   7 CaseRole   8 preposition   9 helper verb   10 verb form
 * Optional columns, found by header name: "subject attribute", "object
 * attribute", "indir. obj. attribute" (a SUMO attribute the filler must have,
 * e.g. Human with attribute ComputerUser).
 *
 * A process with no rows of its own uses those of its nearest superclass
 * that has some, so a partial sheet still constrains its subclasses.
 */
public class ProcessTypes {

    /** One filler position: class, required attribute, case role, preposition (all may be empty). */
    public record Slot(String cls, String attr, String role, String prep) {
        public boolean isEmpty() { return cls.isEmpty() && role.isEmpty(); }
        @Override public String toString() {
            if (isEmpty()) return "-";
            return (prep.isEmpty() ? "" : prep + " ") + cls + (attr.isEmpty() ? "" : "@" + attr)
                   + (role.isEmpty() ? "" : " " + role);
        }
    }

    /** One row of the sheet. line is the CSV line number, for the log. */
    public record Row(int line, String process, Slot subject, Slot object, Slot indirect, String helper, String verbForm) {
        /** A row with no classes and no roles says nothing about fillers. */
        public boolean informative() { return !subject.isEmpty() || !object.isEmpty() || !indirect.isEmpty(); }
        @Override public String toString() {
            return "line " + line + ": " + process + " | subject " + subject + " | object " + object
                   + " | indirect " + indirect;
        }
    }

    public final Path file;
    private final Map<String, List<Row>> rows = new LinkedHashMap<>();
    private int rowCount;

    private ProcessTypes(Path file) { this.file = file; }

    public static ProcessTypes load(Path file) throws IOException {
        ProcessTypes pt = new ProcessTypes(file);
        List<List<String>> table = parseCsv(Files.readString(file, StandardCharsets.UTF_8));
        if (table.isEmpty()) throw new IOException(file + ": empty spreadsheet");
        List<String> header = table.get(0);
        int sa = header.indexOf("subject attribute"), oa = header.indexOf("object attribute"),
            ia = header.indexOf("indir. obj. attribute");
        for (int n = 1; n < table.size(); n++) {
            List<String> c = table.get(n);
            String verb = cell(c, 0);
            if (verb.isEmpty()) continue;
            Row r = new Row(n + 1, verb,
                new Slot(cell(c, 1), cell(c, sa), cell(c, 2), ""),
                new Slot(cell(c, 3), cell(c, oa), cell(c, 4), cell(c, 5)),
                new Slot(cell(c, 6), cell(c, ia), cell(c, 7), cell(c, 8)),
                cell(c, 9), cell(c, 10));
            pt.rows.computeIfAbsent(verb, k -> new ArrayList<>()).add(r);
            pt.rowCount++;
        }
        return pt;
    }

    private static String cell(List<String> c, int i) {
        return i >= 0 && i < c.size() ? c.get(i).trim() : "";
    }

    public int rowCount() { return rowCount; }
    public int processCount() { return rows.size(); }
    public Map<String, List<Row>> all() { return rows; }

    /** The process whose rows apply to proc: proc itself or its nearest ancestor with informative rows; null if none. */
    public String governing(String proc, Taxonomy tax) {
        Deque<String> todo = new ArrayDeque<>(List.of(proc));
        Set<String> seen = new HashSet<>();
        while (!todo.isEmpty()) {
            String p = todo.poll();
            if (!seen.add(p)) continue;
            List<Row> rs = rows.get(p);
            if (rs != null && rs.stream().anyMatch(Row::informative)) return p;
            todo.addAll(tax.subclassOf.getOrDefault(p, Set.of()));
        }
        return null;
    }

    public List<Row> rowsOf(String proc) {
        List<Row> out = new ArrayList<>();
        for (Row r : rows.getOrDefault(proc, List.of())) if (r.informative()) out.add(r);
        return out;
    }

    /** RFC 4180 CSV: quoted fields may contain commas, quotes ("") and newlines. */
    static List<List<String>> parseCsv(String s) {
        List<List<String>> out = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder f = new StringBuilder();
        boolean q = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (q) {
                if (c == '"' && i + 1 < s.length() && s.charAt(i + 1) == '"') { f.append('"'); i++; }
                else if (c == '"') q = false;
                else f.append(c);
            } else if (c == '"') q = true;
            else if (c == ',') { row.add(f.toString()); f.setLength(0); }
            else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n') i++;
                row.add(f.toString()); f.setLength(0);
                out.add(row); row = new ArrayList<>();
            } else f.append(c);
        }
        if (f.length() > 0 || !row.isEmpty()) { row.add(f.toString()); out.add(row); }
        return out;
    }
}
