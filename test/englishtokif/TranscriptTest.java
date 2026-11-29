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
 * Tests of the command line of {@link Transcript}: one test per option.
 */
public class TranscriptTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(Transcript::main, "-h");
        assertTrue(help.out(), help.out().contains("Transcript class"));
        assertTrue(help.out(), help.out().contains(" f - "));
        assertTrue(help.out(), help.out().contains(" r <file> \"<sentence>\" \"<formula>\"..."));
        assertTrue(help.out(), help.out().contains(" a <file> \"<sentence>\" \"<formula>\"..."));
        assertEquals(help.out(), Cli.run(Transcript::main).out());
    }

    //=======================================
    /** -f prints the default transcript file, in the folder .nl2kif of the home folder. */
    @Test public void defaultFile() {
        Cli.Output output = Cli.run(Transcript::main, "-f");
        assertTrue(output.toString(), output.out().strip().endsWith("transcript.txt"));
        assertTrue(output.toString(), output.out().contains(".nl2kif"));
    }

    //=======================================
    /**
     * -r adds an entry with its readings, not judged.
     *
     * @throws Exception if the transcript cannot be read
     */
    @Test public void record() throws Exception {
        Path file = temp.getRoot().toPath().resolve("transcript.txt");
        Cli.Output output = Cli.run(Transcript::main, "-r", file.toString(), "John walks.", "(walks John)", "(runs John)");
        assertTrue(output.toString(), output.out().contains("1 translation added"));
        String text = Files.readString(file);
        assertTrue(text, text.contains("# note: not judged"));
        assertTrue(text, text.contains("# reading 2: (runs John)\nJohn walks.\n"));
    }

    //=======================================
    /**
     * -a asks which readings are correct, reading the answer from standard input: "1"
     * confirms the first and marks the second wrong.
     *
     * @throws Exception if the transcript cannot be read
     */
    @Test public void ask() throws Exception {
        Path file = temp.getRoot().toPath().resolve("transcript.txt");
        Cli.Output output = Cli.runWithInput("1\n", Transcript::main, "-a", file.toString(), "Mary walks.", "(walks Mary)", "(runs Mary)");
        assertTrue(output.toString(), output.out().contains("Which translations are correct?"));
        String text = Files.readString(file);
        assertTrue(text, text.contains("=> (walks Mary)"));
        assertTrue(text, text.contains("!> (runs Mary)"));
    }
}
