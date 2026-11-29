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
 * Tests of the command line of {@link KifReader}: one test per option.
 */
public class KifReaderTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(KifReader::main, "-h");
        assertTrue(help.out(), help.out().contains("KifReader class"));
        assertTrue(help.out(), help.out().contains(" c <file.kif>..."));
        assertTrue(help.out(), help.out().contains(" f <file.kif> <relation>"));
        assertTrue(help.out(), help.out().contains(" t <file.kif> <term>"));
        assertTrue(help.out(), help.out().contains(" w <file.kif>..."));
        assertEquals(help.out(), Cli.run(KifReader::main).out());
    }

    private static final String TINY = "test/data/tiny.kif";

    //=======================================
    /** -c counts the statements of each kind. */
    @Test public void count() {
        Cli.Output output = Cli.run(KifReader::main, "-c", TINY);
        assertTrue(output.toString(), output.out().contains("1 format, 6 termFormat"));
        assertTrue(output.toString(), output.out().contains("0 warnings"));
    }

    //=======================================
    /** -f prints the English format templates of a relation. */
    @Test public void formats() {
        assertEquals("%1 is %n a &%part of %2\n", Cli.run(KifReader::main, "-f", TINY, "part").out());
    }

    //=======================================
    /** -t prints the English names of a term. */
    @Test public void termFormats() {
        assertEquals("my wheel\n", Cli.run(KifReader::main, "-t", TINY, "MyWheel").out());
    }

    //=======================================
    /**
     * -w prints the warnings: none for a good file, one for an unterminated string.
     *
     * @throws Exception if the bad file cannot be written
     */
    @Test public void warnings() throws Exception {
        assertEquals("", Cli.run(KifReader::main, "-w", TINY).out());
        Path bad = temp.newFile("bad.kif").toPath();
        Files.writeString(bad, "(termFormat EnglishLanguage Foo \"foo)\n");
        assertFalse(Cli.run(KifReader::main, "-w", bad.toString()).out().isBlank());
    }
}
