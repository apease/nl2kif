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
 * Tests of the command line of {@link ProcessTypes}: one test per option.
 */
public class ProcessTypesTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(ProcessTypes::main, "-h");
        assertTrue(help.out(), help.out().contains("ProcessTypes class"));
        assertTrue(help.out(), help.out().contains(" c <sheet.csv>"));
        assertTrue(help.out(), help.out().contains(" r <sheet.csv> <Process>"));
        assertTrue(help.out(), help.out().contains(" g <sheet.csv> <grammar> <Process>"));
        assertEquals(help.out(), Cli.run(ProcessTypes::main).out());
    }

    private static final String SHEET = "data/ProcessTypes.csv";

    //=======================================
    /** -c counts the rows and the process classes of the sheet. */
    @Test public void count() {
        Cli.Output output = Cli.run(ProcessTypes::main, "-c", SHEET);
        assertTrue(output.toString(), output.out().matches("\\d+ rows for \\d+ process classes\\n"));
    }

    //=======================================
    /** -r prints the rows of a process class. */
    @Test public void rows() {
        Cli.Output output = Cli.run(ProcessTypes::main, "-r", SHEET, "Walking");
        assertTrue(output.toString(), output.out().contains("Walking | subject Human agent"));
    }

    //=======================================
    /** -g prints the class whose rows govern a process, and those rows. */
    @Test public void governing() {
        Cli.Output output = Cli.run(ProcessTypes::main, "-g", SHEET, Cli.sumoGrammar(), "Running");
        assertTrue(output.toString(), output.out().startsWith("governed by Running"));
        assertTrue(output.toString(), output.out().contains("Running | subject"));
    }
}
