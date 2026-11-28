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
final class KbFiles {
    private KbFiles() {}

    /** One file: what it is (sumo, development or project), where it is, its CRC32. */
    record Entry(String role, Path path, String checksum) {
        /** The line used to compare lists: role, file name relative to its set, checksum. */
        String key() { return role + "\t" + shortName() + "\t" + checksum; }

        String shortName() {
            return role.equals("development") ? "development/" + path.getFileName() : path.getFileName().toString();
        }
    }

    /** The project's own .kif files, in the order the grammar reads them. */
    static final List<String> PROJECT = List.of("extra-formats.kif", "extra-terms.kif", "tense.kif", "example.kif");

    /** SUMO's files in a checkout: the top level, and with development its development/ folder. */
    static List<Entry> sumo(Path dir, boolean development) throws IOException {
        List<Entry> out = new ArrayList<>();
        for (Path f : list(dir)) out.add(entry("sumo", f));
        if (development) {
            Path dev = dir.resolve("development");
            if (!Files.isDirectory(dev)) throw new IOException(dir + " has no development/ folder");
            for (Path f : list(dev)) out.add(entry("development", f));
        }
        return out;
    }

    /** The project's data/*.kif, from a data directory. */
    static List<Entry> project(Path dataDir) throws IOException {
        List<Entry> out = new ArrayList<>();
        for (String name : PROJECT) {
            Path f = dataDir.resolve(name);
            if (Files.isRegularFile(f)) out.add(entry("project", f));
        }
        return out;
    }

    private static List<Path> list(Path dir) throws IOException {
        try (var st = Files.list(dir)) {
            return st.filter(f -> f.getFileName().toString().endsWith(".kif"))
                     .filter(f -> !f.getFileName().toString().startsWith("tiny"))
                     .filter(Files::isRegularFile).sorted().toList();
        }
    }

    static Entry entry(String role, Path f) throws IOException {
        return new Entry(role, f.toAbsolutePath().normalize(), checksum(f));
    }

    static String checksum(Path f) throws IOException {
        CRC32 c = new CRC32();
        c.update(Files.readAllBytes(f));
        return Long.toHexString(c.getValue());
    }

    /** The comparable form of the files sigma-rs's database holds (SUMO's, not the project's). */
    static String manifest(List<Entry> entries) {
        StringBuilder sb = new StringBuilder();
        for (Entry e : entries) if (!e.role().equals("project")) sb.append(e.key()).append('\n');
        return sb.toString();
    }

    /**
     * How a grammar's recorded files differ from the files on disk now: SUMO
     * files added, removed or changed since the grammar was built. Empty: current.
     */
    static List<String> staleness(Grammar g) {
        List<String> out = new ArrayList<>();
        List<Entry> recorded = g.kbFiles();
        if (recorded.isEmpty()) { out.add("the grammar records no source files (it was built by an older nl2kif)"); return out; }
        Set<Path> dirs = new LinkedHashSet<>();
        for (Entry e : recorded) {
            if (!Files.isRegularFile(e.path())) { out.add(e.shortName() + " is gone (" + e.path() + ")"); continue; }
            try {
                if (!checksum(e.path()).equals(e.checksum())) out.add(e.shortName() + " has changed");
            } catch (IOException x) { out.add(e.shortName() + " cannot be read: " + x.getMessage()); }
            if (e.role().equals("sumo")) dirs.add(e.path().getParent());
        }
        // SUMO files added since (a git pull can add files)
        for (Path d : dirs)
            try {
                Set<String> have = new HashSet<>();
                for (Entry e : recorded) have.add(e.path().toString());
                for (Path f : list(d)) if (!have.contains(f.toAbsolutePath().normalize().toString())) out.add(f.getFileName() + " is new in " + d);
                if (g.development())
                    for (Path f : list(d.resolve("development")))
                        if (!have.contains(f.toAbsolutePath().normalize().toString())) out.add("development/" + f.getFileName() + " is new");
            } catch (IOException ignored) { }
        return out;
    }
}
