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
 * Tests of the command line of {@link AltFormats}: one test per option, with the tiny
 * knowledge base and a candidate wording of part (test/data/candidates.kif).
 */
public class AltFormatsTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(AltFormats::main, "-h");
        assertTrue(help.out(), help.out().contains("AltFormats class"));
        assertTrue(help.out(), help.out().contains(" c <grammar> <candidates.kif> <report.tsv>"));
        assertTrue(help.out(), help.out().contains(" s <grammar> <relation> <n>"));
        assertEquals(help.out(), Cli.run(AltFormats::main).out());
    }

    //=======================================
    /**
     * -c renders and parses back every candidate, and writes the report.
     *
     * @throws Exception if the grammar cannot be built or the report read
     */
    @Test public void check() throws Exception {
        Path dir = temp.getRoot().toPath();
        String grammar = dir.resolve("c.grammar").toString();
        Cli.run(Main::main, "build", grammar, "test/data/tiny.kif", "test/data/candidates.kif", "--wordnet", "test/data/WordNetMappings");
        Path report = dir.resolve("report.tsv");
        Cli.Output output = Cli.run(AltFormats::main, "-c", grammar, "test/data/candidates.kif", report.toString());
        assertEquals(output.toString(), 0, output.exit());
        String text = Files.readString(report);
        assertTrue(text, text.startsWith("status\tkind\trelation\tformat"));
        assertTrue(text, text.contains("candidate\tpart\t%1 is %n one of the parts of %2\tpos"));
        assertTrue(text, text.contains("\tneg\t"));
    }

    //=======================================
    /** -s prints the sample arguments made for an argument of a relation. */
    @Test public void samples() {
        Cli.Output output = Cli.run(AltFormats::main, "-s", Cli.sumoGrammar(), "part", "1");
        assertTrue(output.toString(), output.out().startsWith("Sample[phrase="));
    }
}
