package englishtokif;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Tests of the command line of {@link KbFiles}: one test per option, with a small
 * SUMO-like folder made for each test.
 */
public class KbFilesTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(KbFiles::main, "-h");
        assertTrue(help.out(), help.out().contains("KbFiles class"));
        assertTrue(help.out(), help.out().contains(" s <sumoDir>"));
        assertTrue(help.out(), help.out().contains(" d <sumoDir>"));
        assertTrue(help.out(), help.out().contains(" p <dataDir>"));
        assertTrue(help.out(), help.out().contains(" g <grammar>"));
        assertEquals(help.out(), Cli.run(KbFiles::main).out());
    }

    //=======================================
    /**
     * A folder with Merge.kif and development/Dev.kif.
     *
     * @return the folder
     * @throws Exception if it cannot be made
     */
    private Path sumoFolder() throws Exception {
        Path dir = temp.newFolder("sumo").toPath();
        Files.copy(Path.of("test/data/tiny.kif"), dir.resolve("Merge.kif"));
        Files.createDirectories(dir.resolve("development"));
        Files.copy(Path.of("test/data/candidates.kif"), dir.resolve("development/Dev.kif"));
        return dir;
    }

    //=======================================
    /**
     * -s lists the top-level .kif files with checksums.
     *
     * @throws Exception if the folder cannot be made
     */
    @Test public void sumoFiles() throws Exception {
        Cli.Output output = Cli.run(KbFiles::main, "-s", sumoFolder().toString());
        assertTrue(output.toString(), output.out().matches("sumo\\tMerge\\.kif\\t[0-9a-f]+\\n"));
    }

    //=======================================
    /**
     * -d lists the development/ files too.
     *
     * @throws Exception if the folder cannot be made
     */
    @Test public void developmentFiles() throws Exception {
        Cli.Output output = Cli.run(KbFiles::main, "-d", sumoFolder().toString());
        assertTrue(output.toString(), output.out().contains("sumo\tMerge.kif\t"));
        assertTrue(output.toString(), output.out().contains("development\tdevelopment/Dev.kif\t"));
    }

    //=======================================
    /** -p lists the project's own .kif files. */
    @Test public void projectFiles() {
        Cli.Output output = Cli.run(KbFiles::main, "-p", "data");
        assertTrue(output.toString(), output.out().contains("project\textra-formats.kif\t"));
        assertTrue(output.toString(), output.out().contains("project\ttense.kif\t"));
    }

    //=======================================
    /**
     * -g says whether the files a grammar was built from have changed: the tiny grammar's
     * have not.
     *
     * @throws Exception if the tiny grammar cannot be built
     */
    @Test public void grammarFiles() throws Exception {
        Cli.Output output = Cli.run(KbFiles::main, "-g", Cli.tinyGrammar());
        assertTrue(output.toString(), output.out().startsWith("current:"));
    }
}
