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
 * A ProcessTypes spreadsheet (a CSV file): for each SUMO process class, the classes that
 * may fill its subject, object and indirect object, the case role (the binary relation
 * between the process and the filler, such as agent or patient) that each plays, the
 * prepositions that introduce them, and the English verb form.
 *
 * Columns, as in the SUMO project's sheet:
 *   0 verb (the process class)   1 subject class   2 case role
 *   3 object class   4 case role   5 preposition (introducing the object, as in "laughs AT")
 *   6 indirect object class   7 case role   8 preposition   9 helper verb   10 verb form
 * Optional columns, found by their header: "subject attribute", "object attribute" and
 * "indir. obj. attribute" (a SUMO attribute the filler must have, such as Human with the
 * attribute ComputerUser).
 *
 * A process class with no rows of its own uses those of its nearest superclass that has
 * some, so that a partial sheet still constrains the subclasses.
 *
 * Major methods: {@link #load} reads a sheet, {@link #governing} finds the class whose rows
 * apply to a process class, and {@link #rowsOf} gives those rows. Used by {@link Parser},
 * which rejects readings whose fillers do not fit, with a {@link Taxonomy} for the class
 * hierarchy.
 */
public class ProcessTypes {

    /**
     * One filler position of a row: the class, a required attribute, the case role and the
     * preposition (each may be empty).
     */
    public record Slot(String cls, String attr, String role, String prep) {
        //=======================================
        /**
         * Decide whether the position says nothing.
         *
         * @return true if the position has neither a class nor a case role
         */
        public boolean isEmpty() { return cls.isEmpty() && role.isEmpty(); }

        //=======================================
        /**
         * Show the position as "PREPOSITION CLASS@ATTRIBUTE ROLE", leaving out the empty parts.
         *
         * @return the text, or "-" for an empty position
         */
        @Override public String toString() {
            if (isEmpty()) return "-";
            return (prep.isEmpty() ? "" : prep + " ") + cls + (attr.isEmpty() ? "" : "@" + attr)
                   + (role.isEmpty() ? "" : " " + role);
        }
    }

    /**
     * One row of the sheet: its line number in the file (for messages), the process class, the
     * subject, object and indirect object positions, the helper verb and the verb form.
     */
    public record Row(int line, String process, Slot subject, Slot object, Slot indirect, String helper, String verbForm) {
        //=======================================
        /**
         * Decide whether the row constrains the fillers.
         *
         * @return false for a row with no classes and no case roles
         */
        public boolean informative() { return !subject.isEmpty() || !object.isEmpty() || !indirect.isEmpty(); }

        //=======================================
        /**
         * Show the row on one line, with its line number.
         *
         * @return the text
         */
        @Override public String toString() {
            return "line " + line + ": " + process + " | subject " + subject + " | object " + object
                   + " | indirect " + indirect;
        }
    }

    public final Path file;
    private final Map<String, List<Row>> rows = new LinkedHashMap<>();
    private int rowCount;

    //=======================================
    /**
     * Make an empty sheet for a file; {@link #load} fills it.
     *
     * @param file the file the sheet is read from
     */
    private ProcessTypes(Path file) { this.file = file; }

    //=======================================
    /**
     * Read a sheet from a CSV file. Rows with an empty first column are skipped.
     *
     * @param file the CSV file
     * @return the sheet
     * @throws IOException if the file cannot be read or is empty
     */
    public static ProcessTypes load(Path file) throws IOException {
        ProcessTypes sheet = new ProcessTypes(file);
        List<List<String>> table = parseCsv(Files.readString(file, StandardCharsets.UTF_8));
        if (table.isEmpty()) throw new IOException(file + ": empty spreadsheet");
        List<String> header = table.get(0);
        int subjectAttr = header.indexOf("subject attribute"), objectAttr = header.indexOf("object attribute"),
            indirectAttr = header.indexOf("indir. obj. attribute");
        for (int rowIndex = 1; rowIndex < table.size(); rowIndex++) {
            List<String> cells = table.get(rowIndex);
            String verb = cell(cells, 0);
            if (verb.isEmpty()) continue;
            Row row = new Row(rowIndex + 1, verb,
                new Slot(cell(cells, 1), cell(cells, subjectAttr), cell(cells, 2), ""),
                new Slot(cell(cells, 3), cell(cells, objectAttr), cell(cells, 4), cell(cells, 5)),
                new Slot(cell(cells, 6), cell(cells, indirectAttr), cell(cells, 7), cell(cells, 8)),
                cell(cells, 9), cell(cells, 10));
            sheet.rows.computeIfAbsent(verb, key -> new ArrayList<>()).add(row);
            sheet.rowCount++;
        }
        return sheet;
    }

    //=======================================
    /**
     * Get one cell of a row.
     *
     * @param cells the cells of the row
     * @param index the column, or -1 for a column the sheet lacks
     * @return the cell's text without surrounding whitespace, or "" if there is no such cell
     */
    private static String cell(List<String> cells, int index) {
        return index >= 0 && index < cells.size() ? cells.get(index).trim() : "";
    }

    //=======================================
    /**
     * The number of rows read.
     *
     * @return the number of non-empty rows
     */
    public int rowCount() { return rowCount; }

    //=======================================
    /**
     * The number of process classes with rows.
     *
     * @return the number of distinct process classes in the first column
     */
    public int processCount() { return rows.size(); }

    //=======================================
    /**
     * All rows, by process class.
     *
     * @return the rows of each process class, in the order of the sheet (the sheet's own map)
     */
    public Map<String, List<Row>> all() { return rows; }

    //=======================================
    /**
     * Find the class whose rows apply to a process class: the class itself if it has
     * informative rows, else its nearest superclass that has some (searched breadth first).
     *
     * @param proc the SUMO process class
     * @param tax the class hierarchy
     * @return the governing class, or null if neither the class nor any superclass has
     *         informative rows
     */
    public String governing(String proc, Taxonomy tax) {
        Deque<String> todo = new ArrayDeque<>(List.of(proc));
        Set<String> seen = new HashSet<>();
        while (!todo.isEmpty()) {
            String cls = todo.poll();
            if (!seen.add(cls)) continue;
            List<Row> clsRows = rows.get(cls);
            if (clsRows != null && clsRows.stream().anyMatch(Row::informative)) return cls;
            todo.addAll(tax.subclassOf.getOrDefault(cls, Set.of()));
        }
        return null;
    }

    //=======================================
    /**
     * The informative rows of one process class (not of its superclasses).
     *
     * @param proc the SUMO process class
     * @return the rows, in the order of the sheet
     */
    public List<Row> rowsOf(String proc) {
        List<Row> out = new ArrayList<>();
        for (Row row : rows.getOrDefault(proc, List.of())) if (row.informative()) out.add(row);
        return out;
    }

    //=======================================
    /**
     * Read CSV text as defined by RFC 4180: quoted fields may contain commas, doubled quotes
     * ("") and line breaks.
     *
     * @param text the CSV text
     * @return the rows, each a list of cells
     */
    static List<List<String>> parseCsv(String text) {
        List<List<String>> out = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder builder = new StringBuilder();
        boolean quoted = false;
        for (int index = 0; index < text.length(); index++) {
            char ch = text.charAt(index);
            if (quoted) {
                if (ch == '"' && index + 1 < text.length() && text.charAt(index + 1) == '"') { builder.append('"'); index++; }
                else if (ch == '"') quoted = false;
                else builder.append(ch);
            } else if (ch == '"') quoted = true;
            else if (ch == ',') { row.add(builder.toString()); builder.setLength(0); }
            else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && index + 1 < text.length() && text.charAt(index + 1) == '\n') index++;
                row.add(builder.toString()); builder.setLength(0);
                out.add(row); row = new ArrayList<>();
            } else builder.append(ch);
        }
        if (builder.length() > 0 || !row.isEmpty()) { row.add(builder.toString()); out.add(row); }
        return out;
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    public static void showHelp() {

        System.out.println("ProcessTypes class: read a ProcessTypes spreadsheet of the fillers of process classes");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  c <sheet.csv> - count the rows and the process classes of the sheet");
        System.out.println("  r <sheet.csv> <Process> - print the informative rows of a process class");
        System.out.println("  g <sheet.csv> <grammar> <Process> - print the class whose rows govern the process,");
        System.out.println("      using the grammar's class hierarchy, and those rows");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option, the sheet and the further arguments; no arguments or -h prints
     *         the help
     * @throws IOException if the sheet or the grammar cannot be read
     */
    public static void main(String[] args) throws IOException {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        ProcessTypes sheet = load(Path.of(args[1]));
        switch (args[0]) {
            case "-c" -> System.out.println(sheet.rowCount() + " rows for " + sheet.processCount() + " process classes");
            case "-r" -> { if (args.length > 2) sheet.rowsOf(args[2]).forEach(System.out::println); else showHelp(); }
            case "-g" -> {
                if (args.length < 4) { showHelp(); return; }
                String governing = sheet.governing(args[3], Main.loadGrammar(Path.of(args[2])).taxonomy);
                System.out.println(governing == null ? "no class above " + args[3] + " has rows" : "governed by " + governing);
                if (governing != null) sheet.rowsOf(governing).forEach(System.out::println);
            }
            default -> showHelp();
        }
    }
}
