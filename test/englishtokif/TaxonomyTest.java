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
 * Tests of the command line of {@link Taxonomy}: one test per option.
 */
public class TaxonomyTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(Taxonomy::main, "-h");
        assertTrue(help.out(), help.out().contains("Taxonomy class"));
        assertTrue(help.out(), help.out().contains(" s <grammar> <Class>"));
        assertTrue(help.out(), help.out().contains(" c <grammar> <term>"));
        assertTrue(help.out(), help.out().contains(" d <grammar> <relation> <n>"));
        assertTrue(help.out(), help.out().contains(" f <grammar> <relation> <n> <constant>"));
        assertTrue(help.out(), help.out().contains(" r <grammar> <relation>"));
        assertEquals(help.out(), Cli.run(Taxonomy::main).out());
    }

    //=======================================
    /** -s prints the superclasses of a class, the class first. */
    @Test public void superclasses() {
        Cli.Output output = Cli.run(Taxonomy::main, "-s", Cli.sumoGrammar(), "Automobile");
        assertTrue(output.toString(), output.out().startsWith("[Automobile, "));
        assertTrue(output.toString(), output.out().contains("Vehicle"));
        assertTrue(output.toString(), output.out().contains("Entity]"));
    }

    //=======================================
    /** -c prints the classes a term is an instance of. */
    @Test public void classesOfTerm() {
        Cli.Output output = Cli.run(Taxonomy::main, "-c", Cli.sumoGrammar(), "DenverColorado");
        assertTrue(output.toString(), output.out().contains("City"));
    }

    //=======================================
    /** -d prints the domain of an argument of a relation. */
    @Test public void domain() {
        assertEquals("domain Object, domainSubclass null\n", Cli.run(Taxonomy::main, "-d", Cli.sumoGrammar(), "part", "1").out());
    }

    //=======================================
    /** -f prints how well a constant fits an argument: 1 for a fit. */
    @Test public void fit() {
        assertEquals("1\n", Cli.run(Taxonomy::main, "-f", Cli.sumoGrammar(), "part", "1", "MyWheel").out());
    }

    //=======================================
    /** -r prints the subrelations of a relation. */
    @Test public void subrelations() {
        Cli.Output output = Cli.run(Taxonomy::main, "-r", Cli.sumoGrammar(), "part");
        assertTrue(output.toString(), output.out().contains("properPart"));
    }
}
