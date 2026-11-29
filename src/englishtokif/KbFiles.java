package englishtokif;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.CRC32;

/**
 * The .kif files of the knowledge base, which the grammar and sigma-rs must
 * both load: SUMO's top-level files (not the tiny*.kif test subsets), with
 * --development also SUMO's development/ files, and this project's
 * data/*.kif. The grammar records them (KBFILE rows) with checksums; sigma-rs's
 * database gets a stamp file with the same list (see SigmaSync), so the two
 * can be compared whenever nl2kif starts.
 */
/**
 * The .kif files of the knowledge base, which the grammar and the sigma-rs theorem prover
 * must both load: SUMO's top-level files (not the tiny*.kif test subsets), with the
 * --development option also SUMO's development/ files, and this project's data/*.kif. The
 * grammar records the files with their checksums (its KBFILE rows), and the sigma-rs
 * database gets a stamp file with the same list (see {@link SigmaSync}), so that the two
 * can be compared whenever NL2KIF starts.
 *
 * Major methods: {@link #sumo} and {@link #project} list the files, {@link #manifest} makes
 * the comparable list, and {@link #staleness} compares a {@link Grammar}'s record with the
 * files on disk. The class has no state.
 */
final class KbFiles {
    //=======================================
    /**
     * Not used: the class has only static methods.
     */
    private KbFiles() {}

    /**
     * One file of the knowledge base: its role (sumo, development or project), its path and
     * its CRC32 checksum.
     */
    record Entry(String role, Path path, String checksum) {
        //=======================================
        /**
         * The line used to compare lists of files.
         *
         * @return the role, the file name relative to its set and the checksum, separated by tabs
         */
        String key() { return role + "\t" + shortName() + "\t" + checksum; }

        //=======================================
        /**
         * The file's name relative to its set of files.
         *
         * @return "development/NAME" for a development file, else the bare file name
         */
        String shortName() {
            return role.equals("development") ? "development/" + path.getFileName() : path.getFileName().toString();
        }
    }

    /** The project's own .kif files, in the order the grammar reads them. */
    static final List<String> PROJECT = List.of("extra-formats.kif", "extra-terms.kif", "tense.kif", "example.kif");

    //=======================================
    /**
     * List SUMO's .kif files in a checkout: the top-level files, and with development also
     * those in its development/ folder.
     *
     * @param dir the SUMO checkout
     * @param development whether to include the development/ files
     * @return one entry per file, each with its checksum, sorted by name within each set
     * @throws IOException if a folder cannot be listed, a file cannot be read, or
     *         development is asked for and there is no development/ folder
     */
    static List<Entry> sumo(Path dir, boolean development) throws IOException {
        List<Entry> out = new ArrayList<>();
        for (Path path : list(dir)) out.add(entry("sumo", path));
        if (development) {
            Path dev = dir.resolve("development");
            if (!Files.isDirectory(dev)) throw new IOException(dir + " has no development/ folder");
            for (Path path : list(dev)) out.add(entry("development", path));
        }
        return out;
    }

    /** The project's data/*.kif, from a data directory. */

    //=======================================
    /**
     * List the project's own .kif files that exist in a data folder, in the order in which
     * the grammar reads them.
     *
     * @param dataDir the project's data folder
     * @return one entry per file found, each with its checksum
     * @throws IOException if a file cannot be read
     */
    static List<Entry> project(Path dataDir) throws IOException {
        List<Entry> out = new ArrayList<>();
        for (String name : PROJECT) {
            Path path = dataDir.resolve(name);
            if (Files.isRegularFile(path)) out.add(entry("project", path));
        }
        return out;
    }

    //=======================================
    /**
     * List the .kif files directly in a folder, leaving out the tiny*.kif test subsets.
     *
     * @param dir the folder
     * @return the files, sorted by name
     * @throws IOException if the folder cannot be listed
     */
    private static List<Path> list(Path dir) throws IOException {
        try (var st = Files.list(dir)) {
            return st.filter(file -> file.getFileName().toString().endsWith(".kif"))
                     .filter(file -> !file.getFileName().toString().startsWith("tiny"))
                     .filter(Files::isRegularFile).sorted().toList();
        }
    }

    //=======================================
    /**
     * Make the entry of one file, reading the file to compute its checksum.
     *
     * @param role sumo, development or project
     * @param path the file
     * @return the entry, with the file's absolute, normalized path
     * @throws IOException if the file cannot be read
     */
    static Entry entry(String role, Path path) throws IOException {
        return new Entry(role, path.toAbsolutePath().normalize(), checksum(path));
    }

    //=======================================
    /**
     * Compute the CRC32 checksum of a file.
     *
     * @param path the file
     * @return the checksum in hexadecimal
     * @throws IOException if the file cannot be read
     */
    static String checksum(Path path) throws IOException {
        CRC32 crc32 = new CRC32();
        crc32.update(Files.readAllBytes(path));
        return Long.toHexString(crc32.getValue());
    }

    //=======================================
    /**
     * Make the comparable list of the SUMO files (not the project's) that the sigma-rs
     * database holds.
     *
     * @param entries the files
     * @return one line per SUMO or development file, as given by {@link Entry#key}
     */
    static String manifest(List<Entry> entries) {
        StringBuilder sb = new StringBuilder();
        for (Entry entry : entries) if (!entry.role().equals("project")) sb.append(entry.key()).append('\n');
        return sb.toString();
    }

    //=======================================
    /**
     * Compare the files a grammar was built from with the files on disk now: files gone,
     * changed, or added to SUMO since the grammar was built. Reads every recorded file.
     *
     * @param grammar the grammar, with its record of files
     * @return one description per difference; empty if the grammar is current
     */
    static List<String> staleness(Grammar grammar) {
        List<String> out = new ArrayList<>();
        List<Entry> recorded = grammar.kbFiles();
        if (recorded.isEmpty()) { out.add("the grammar records no source files (it was built by an older nl2kif)"); return out; }
        Set<Path> dirs = new LinkedHashSet<>();
        for (Entry entry : recorded) {
            if (!Files.isRegularFile(entry.path())) { out.add(entry.shortName() + " is gone (" + entry.path() + ")"); continue; }
            try {
                if (!checksum(entry.path()).equals(entry.checksum())) out.add(entry.shortName() + " has changed");
            } catch (IOException error) { out.add(entry.shortName() + " cannot be read: " + error.getMessage()); }
            if (entry.role().equals("sumo")) dirs.add(entry.path().getParent());
        }
        // SUMO files added since (a git pull can add files)
        for (Path sumoDir : dirs)
            try {
                Set<String> have = new HashSet<>();
                for (Entry entry : recorded) have.add(entry.path().toString());
                for (Path file : list(sumoDir)) if (!have.contains(file.toAbsolutePath().normalize().toString())) out.add(file.getFileName() + " is new in " + sumoDir);
                if (grammar.development())
                    for (Path file : list(sumoDir.resolve("development")))
                        if (!have.contains(file.toAbsolutePath().normalize().toString())) out.add("development/" + file.getFileName() + " is new");
            } catch (IOException ignored) { }
        return out;
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("KbFiles class: the .kif files of the knowledge base, with their checksums");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  s <sumoDir> - list SUMO's top-level .kif files with their checksums");
        System.out.println("  d <sumoDir> - the same, with SUMO's development/ files too");
        System.out.println("  p <dataDir> - list the project's own .kif files with their checksums");
        System.out.println("  g <grammar> - say how the files a grammar was built from have changed since");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and a folder or grammar file; no arguments or -h prints the help
     * @throws IOException if a file or folder cannot be read
     */
    public static void main(String[] args) throws IOException {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        Path dir = Path.of(args[1]);
        switch (args[0]) {
            case "-s", "-d" -> System.out.print(manifest(sumo(dir, args[0].equals("-d"))));
            case "-p" -> project(dir).forEach(entry -> System.out.println(entry.key()));
            case "-g" -> {
                List<String> changes = staleness(Main.loadGrammar(dir));
                if (changes.isEmpty()) System.out.println("current: the files are as they were when the grammar was built");
                changes.forEach(change -> System.out.println("stale: " + change));
            }
            default -> showHelp();
        }
    }
}
