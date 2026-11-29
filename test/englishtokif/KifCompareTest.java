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
 * Tests of the command line of {@link KifCompare}: one test per option.
 */
public class KifCompareTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(KifCompare::main, "-h");
        assertTrue(help.out(), help.out().contains("KifCompare class"));
        assertTrue(help.out(), help.out().contains(" c \"<formula>\""));
        assertTrue(help.out(), help.out().contains(" e \"<formula>\" \"<formula>\""));
        assertTrue(help.out(), help.out().contains(" d \"<expected>\" \"<actual>\""));
        assertEquals(help.out(), Cli.run(KifCompare::main).out());
    }

    //=======================================
    /** -c prints the canonical form: conjuncts sorted, variables renamed in order. */
    @Test public void canonical() {
        assertEquals("(and (a ?V01) (b ?V02))\n", Cli.run(KifCompare::main, "-c", "(and (b ?X) (a ?Y))").out());
    }

    //=======================================
    /** -e says whether two formulas are the same up to renaming. */
    @Test public void equivalent() {
        assertEquals("equivalent\n", Cli.run(KifCompare::main, "-e", "(exists (?A) (p ?A))", "(exists (?B) (p ?B))").out());
        assertEquals("different\n", Cli.run(KifCompare::main, "-e", "(p A)", "(p B)").out());
    }

    //=======================================
    /** -d prints the atomic formulas only one of the two has. */
    @Test public void difference() {
        Cli.Output output = Cli.run(KifCompare::main, "-d", "(and (p A) (q B))", "(and (p A) (r C))");
        assertTrue(output.toString(), output.out().contains("missing: (q B)"));
        assertTrue(output.toString(), output.out().contains("extra:   (r C)"));
    }
}
