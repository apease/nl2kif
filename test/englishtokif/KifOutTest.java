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
 * Tests of the command line of {@link KifOut}: one test per option.
 */
public class KifOutTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(KifOut::main, "-h");
        assertTrue(help.out(), help.out().contains("KifOut class"));
        assertTrue(help.out(), help.out().contains(" d <file.kif>"));
        assertEquals(help.out(), Cli.run(KifOut::main).out());
    }

    //=======================================
    /**
     * -d writes a demonstration file with a sentence that has no translation and a question.
     *
     * @throws Exception if the file cannot be read
     */
    @Test public void demonstration() throws Exception {
        Path file = temp.getRoot().toPath().resolve("demo.kif");
        Cli.Output output = Cli.run(KifOut::main, "-d", file.toString());
        assertTrue(output.toString(), output.out().contains("2 sentences: 0 translated, 1 not, 1 question"));
        String text = Files.readString(file);
        assertTrue(text, text.contains("; sentence 1: The glorp flies."));
        assertTrue(text, text.contains("; sentence 2: Who owns a car?"));
    }
}
