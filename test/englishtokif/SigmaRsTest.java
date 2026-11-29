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
 * Tests of the command line of {@link SigmaRs}: one test per option, with the mock
 * sigma-rs of tools/mock_sigma.py, whose verdicts follow toy rules.
 */
public class SigmaRsTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(SigmaRs::main, "-h");
        assertTrue(help.out(), help.out().contains("SigmaRs class"));
        assertTrue(help.out(), help.out().contains(" V <sigmaExe>"));
        assertTrue(help.out(), help.out().contains(" v <sigmaExe> <db> \"<formula>\""));
        assertTrue(help.out(), help.out().contains(" c <sigmaExe> <db> \"<formula>\""));
        assertTrue(help.out(), help.out().contains(" a <sigmaExe> <db> \"<conjecture>\""));
        assertTrue(help.out(), help.out().contains(" b <prover>"));
        assertEquals(help.out(), Cli.run(SigmaRs::main).out());
    }

    //=======================================
    /** -V prints sigma-rs's version. */
    @Test public void version() {
        assertTrue(Cli.run(SigmaRs::main, "-V", Cli.mockSigma()).out().contains("0.0.0-mock"));
    }

    //=======================================
    /** -v validates a formula: a good one has no errors, an unbalanced one has one. */
    @Test public void validate() {
        String db = temp.getRoot().toString();
        assertEquals("0 errors, 0 warnings\n", Cli.run(SigmaRs::main, "-v", Cli.mockSigma(), db, "(part MyWheel MyCar)").out());
        Cli.Output bad = Cli.run(SigmaRs::main, "-v", Cli.mockSigma(), db, "(part MyWheel");
        assertTrue(bad.toString(), bad.out().startsWith("1 error"));
    }

    //=======================================
    /** -c finds the toy contradiction of one constant that is both a Man and a Woman. */
    @Test public void contradiction() {
        Cli.Output output = Cli.run(SigmaRs::main, "-c", Cli.mockSigma(), temp.getRoot().toString(),
                                    "(and (instance Bob Man) (instance Bob Woman))");
        assertTrue(output.toString(), output.out().startsWith("CONTRADICTION"));
    }

    //=======================================
    /**
     * -a asks the prover: a conjecture that a loaded statement matches is proved, another is not.
     *
     * @throws Exception if the toy database cannot be written
     */
    @Test public void ask() throws Exception {
        Path db = temp.newFolder("db").toPath();
        Files.writeString(db.resolve("mock-facts.json"), "{\"/statements.kif\": \"(part MyWheel MyCar)\"}");
        assertTrue(Cli.run(SigmaRs::main, "-a", Cli.mockSigma(), db.toString(), "(part ?X MyCar)").out().startsWith("PROVED"));
        assertFalse(Cli.run(SigmaRs::main, "-a", Cli.mockSigma(), db.toString(), "(part ?X MyWheel)").out().startsWith("PROVED"));
    }

    //=======================================
    /** -b prints sigma-rs's backend name for a prover. */
    @Test public void backend() {
        assertEquals("subprocess\n", Cli.run(SigmaRs::main, "-b", "vampire").out());
        assertFalse(Cli.run(SigmaRs::main, "-b", "native").out().isBlank());
    }
}
