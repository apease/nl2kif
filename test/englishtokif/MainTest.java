package englishtokif;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Tests of the command line of {@link Main}: one test per command, and the main options
 * of translate. Each runs in a new process, since Main ends the process on errors and
 * keeps the settings of translate in static fields.
 */
public class MainTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /**
     * -h prints the help screen with every command; no arguments print the full usage and
     * end with status 1.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void help() throws Exception {
        Cli.Output help = Cli.fork("", "Main", "-h");
        for (String command : new String[]{"--version", "build <out.grammar>", "translate <grammar>", "selftest <grammar>",
                                           "chat <grammar>", "status <grammar>", "alt-formats <grammar>", "sync-sigma <grammar>",
                                           "kb-check <grammar>", "dump <grammar>"})
            assertTrue(command, help.out().contains(command));
        Cli.Output usage = Cli.fork("", "Main");
        assertEquals(1, usage.exit());
        assertTrue(usage.toString(), (usage.out() + usage.err()).contains("--strict"));
    }

    //=======================================
    /**
     * --version prints the version.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void version() throws Exception {
        assertEquals("nl2kif " + Main.VERSION + "\n", Cli.fork("", "Main", "--version").out());
    }

    //=======================================
    /**
     * build compiles .kif files and WordNet into a grammar that the parser reads.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void build() throws Exception {
        String grammar = temp.getRoot().toPath().resolve("b.grammar").toString();
        Cli.Output output = Cli.fork("", "Main", "build", grammar, "test/data/tiny.kif", "--wordnet", "test/data/WordNetMappings");
        assertEquals(output.toString(), 0, output.exit());
        assertTrue(output.toString(), (output.out() + output.err()).contains("1 templates"));
        assertTrue(Cli.run(Parser::main, "-p", grammar, "Crater is a part of leech.").out().startsWith("(part Crater Leech)"));
    }

    //=======================================
    /**
     * build --no-wordnet builds a grammar without WordNet.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void buildWithoutWordNet() throws Exception {
        String grammar = temp.getRoot().toPath().resolve("n.grammar").toString();
        Cli.Output output = Cli.fork("", "Main", "build", grammar, "test/data/tiny.kif", "--no-wordnet");
        assertEquals(output.toString(), 0, output.exit());
        assertFalse(output.toString(), (output.out() + output.err()).contains("WordNet ("));
    }

    //=======================================
    /**
     * The translate options: sentences as arguments with -n, --tense, --log and --no-transcript.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void translate() throws Exception {
        Path log = temp.getRoot().toPath().resolve("t.log");
        Cli.Output output = Cli.fork("", "Main", "translate", Cli.sumoGrammar(), "--no-transcript", "--log", log.toString(),
                                     "-n", "2", "--tense", "now", "John walks.");
        assertEquals(output.toString(), 0, output.exit());
        assertTrue(output.toString(), output.out().contains("  1 => "));
        assertTrue(output.toString(), output.out().contains("  2 => "));
        assertTrue(output.toString(), output.out().contains("(during Now (WhenFn ?W))"));
        assertTrue(Files.exists(log));
    }

    //=======================================
    /**
     * translate reads standard input when no sentence is given, and --kif-out writes the .kif file.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void translateStdinKifOut() throws Exception {
        Path dir = temp.getRoot().toPath(), kif = dir.resolve("out.kif");
        Cli.Output output = Cli.fork("My wheel is a part of my car.\nThe glorp flies.\n", "Main", "translate", Cli.sumoGrammar(),
                                     "--no-transcript", "--log", dir.resolve("t.log").toString(), "--kif-out", kif.toString(),
                                     "--source", "a unit test", "--process-types", "none");
        assertEquals(output.toString(), 0, output.exit());
        assertTrue(output.toString(), output.out().contains("=> (part MyWheel MyCar)"));
        String text = Files.readString(kif);
        assertTrue(text, text.contains("; source: a unit test"));
        assertTrue(text, text.contains("(part MyWheel MyCar)"));
        assertTrue(text, text.contains("glorp"));
    }

    //=======================================
    /**
     * translate --strict gives no reading that invents a symbol.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void translateStrict() throws Exception {
        Path log = temp.getRoot().toPath().resolve("t.log");
        Cli.Output loose = Cli.fork("", "Main", "translate", Cli.sumoGrammar(), "--no-transcript", "--log", log.toString(),
                                    "Zorbania is a part of my car.");
        Cli.Output strict = Cli.fork("", "Main", "translate", Cli.sumoGrammar(), "--no-transcript", "--log", log.toString(),
                                     "--strict", "Zorbania is a part of my car.");
        assertTrue(loose.toString(), loose.out().contains("Zorbania"));
        assertFalse(strict.toString(), strict.out().contains("=> (part Zorbania"));
    }

    //=======================================
    /**
     * translate --validate checks the readings with sigma-rs (the mock, with the tiny grammar,
     * whose SUMO files are loaded into it first).
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void translateValidate() throws Exception {
        Path dir = temp.getRoot().toPath();
        Cli.Output output = Cli.fork("", "Main", "translate", Cli.tinyGrammar(), "--no-transcript", "--log", dir.resolve("t.log").toString(),
                                     "--process-types", "none", "--validate", "--sigma", Cli.mockSigma(), "--sigma-db", dir.resolve("db").toString(),
                                     "My wheel is a part of my car.");
        assertEquals(output.toString(), 0, output.exit());
        assertTrue(output.toString(), output.out().contains("(part MyWheel MyCar)"));
        assertTrue(output.toString(), output.out().contains("{sigma-rs: 0 errors, 0 warnings}"));
    }

    //=======================================
    /**
     * translate --llm with --simplify always uses the model's rewrite (a command that always
     * replies "John walks to a store.").
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void translateLlm() throws Exception {
        Path log = temp.getRoot().toPath().resolve("t.log");
        Cli.Output output = Cli.fork("", "Main", "translate", Cli.sumoGrammar(), "--no-transcript", "--log", log.toString(),
                                     "--llm", "command:echo John walks to a store.", "--simplify", "always",
                                     "John, who is tall, strolls to the shop.");
        assertEquals(output.toString(), 0, output.exit());
        assertTrue(output.toString(), output.out().contains("(instance ?W Walking)"));
    }

    //=======================================
    /**
     * selftest writes English from every template and parses it back.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void selftest() throws Exception {
        Cli.Output output = Cli.fork("", "Main", "selftest", Cli.tinyGrammar());
        assertTrue(output.toString(), output.out().contains("PASS crater is a part of leech"));
        assertTrue(output.toString(), output.out().contains("2 passed"));
    }

    //=======================================
    /**
     * chat holds a conversation with the mock sigma-rs and the mock Vampire.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void chat() throws Exception {
        Path dir = temp.getRoot().toPath();
        Cli.Output output = Cli.fork("My wheel is a part of my car.\nIs my wheel a part of my car?\n/quit\n", "Main", "chat",
                                     Cli.tinyGrammar(), "--name", "main", "--sigma", Cli.mockSigma(),
                                     "--sigma-db", dir.resolve("db").toString(), "--vampire", Cli.mockVampire(),
                                     "--chat-dir", dir.resolve("chats").toString(), "--process-types", "none");
        assertEquals(output.toString(), 0, output.exit());
        assertTrue(output.toString(), output.out().contains("asserted: (part MyWheel MyCar)"));
        assertTrue(output.toString(), output.out().contains("Yes."));
    }

    //=======================================
    /**
     * status runs the test problems and writes the page.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void status() throws Exception {
        Path page = temp.getRoot().toPath().resolve("status.html");
        Cli.Output output = Cli.fork("", "Main", "status", Cli.tinyGrammar(), "test/data/tests.txt", "-o", page.toString(),
                                     "--process-types", "none");
        assertEquals(output.toString(), 0, output.exit());
        assertTrue(output.toString(), output.out().contains("Wrong translation            1"));
        assertTrue(Files.exists(page));
    }

    //=======================================
    /**
     * alt-formats checks candidate wordings and writes the report.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void altFormats() throws Exception {
        Path dir = temp.getRoot().toPath();
        String grammar = dir.resolve("c.grammar").toString();
        Cli.fork("", "Main", "build", grammar, "test/data/tiny.kif", "test/data/candidates.kif", "--wordnet", "test/data/WordNetMappings");
        Path report = dir.resolve("report.tsv");
        Cli.Output output = Cli.fork("", "Main", "alt-formats", grammar, "test/data/candidates.kif", report.toString());
        assertEquals(output.toString(), 0, output.exit());
        assertTrue(Files.readString(report).contains("one of the parts of"));
    }

    //=======================================
    /**
     * sync-sigma loads the grammar's SUMO files into the mock sigma-rs.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void syncSigma() throws Exception {
        String db = temp.getRoot().toPath().resolve("db").toString();
        Cli.Output output = Cli.fork("", "Main", "sync-sigma", Cli.tinyGrammar(), "--sigma", Cli.mockSigma(), "--sigma-db", db);
        assertEquals(output.toString(), 0, output.exit());
        assertTrue(output.toString(), (output.out() + output.err()).contains("have the same 1 .kif files"));
    }

    //=======================================
    /**
     * kb-check says whether the grammar is current with its SUMO files.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void kbCheck() throws Exception {
        Cli.Output output = Cli.fork("", "Main", "kb-check", Cli.tinyGrammar());
        assertTrue(output.toString(), output.out().startsWith("current: 1 .kif files"));
    }

    //=======================================
    /**
     * dump prints the state transition graph.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void dump() throws Exception {
        Cli.Output output = Cli.fork("", "Main", "dump", Cli.tinyGrammar());
        assertTrue(output.toString(), output.out().startsWith("q0"));
    }

    //=======================================
    /**
     * A verbosity option may come before the command.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void verbosity() throws Exception {
        Cli.Output output = Cli.fork("", "Main", "-vv", "kb-check", Cli.tinyGrammar());
        assertTrue(output.toString(), output.out().startsWith("current:"));
    }

    //=======================================
    /**
     * translate uses Frontier model LLM by default once it is authorized: notices at 50%, 75% and 90%
     * of its token budget, and the local model of --llm at 95%.
     *
     * @throws Exception if the mock server or the process cannot be run
     */
    @Test public void translateFrontier() throws Exception {
        Path dir = temp.getRoot().toPath(), home = Cli.authorizedHome(dir.resolve("home"));
        String input = "John, who is tall, strolls to the shop.\nMary, who is short, strolls to the shop.\n"
                       + "Bob, who is old, strolls to the shop.\nKim, who is young, strolls to the shop.\n"
                       + "Ann, who is happy, strolls to the shop.\n";
        try (Cli.MockFrontier mock = Cli.mockFrontier("0.55,0.8,0.92,0.97", false)) {
            Cli.Output output = Cli.fork(Map.of("nl2kif.home", home.toString(), "nl2kif.anthropic.url", mock.url()), input,
                                         "Main", "translate", Cli.sumoGrammar(), "--no-transcript", "--log", dir.resolve("t.log").toString(),
                                         "--simplify", "always", "--llm", "command:echo Mary walks to a store.");
            assertEquals(output.toString(), 0, output.exit());
            String all = output.out() + output.err();
            assertTrue(all, all.contains("simplifying with Frontier model LLM "));
            assertTrue(all, all.contains("notice: 50% of Frontier model LLM's token budget"));
            assertTrue(all, all.contains("notice: 75% of Frontier model LLM's token budget"));
            assertTrue(all, all.contains("notice: 90% of Frontier model LLM's token budget"));
            assertTrue(all, all.contains("so the local model is used instead"));
            assertTrue(all, output.out().contains("simplified: John walks to a store."));   // Frontier model LLM's rewrite
            assertTrue(all, output.out().contains("simplified: Mary walks to a store."));   // the local model's, after 95%
        }
    }

    //=======================================
    /**
     * translate --no-frontier uses only the local model, even when Frontier model LLM is authorized; and
     * without an authorization the local model is used, with a note saying why.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void translateNoFrontier() throws Exception {
        Path dir = temp.getRoot().toPath(), home = Cli.authorizedHome(dir.resolve("home"));
        String[] args = {"translate", Cli.sumoGrammar(), "--no-transcript", "--log", dir.resolve("t.log").toString(),
                         "--simplify", "always", "--llm", "command:echo Mary walks to a store.", "Bob, who is old, strolls to the shop."};
        String[] noFrontier = java.util.Arrays.copyOf(args, args.length + 1);
        noFrontier[args.length] = "--no-frontier";
        Cli.Output local = Cli.fork(Map.of("nl2kif.home", home.toString()), "", "Main", noFrontier);
        assertTrue(local.toString(), local.out().contains("simplified: Mary walks to a store."));
        assertFalse(local.toString(), local.err().contains("Frontier model LLM"));
        Cli.Output unauthorized = Cli.fork("", "Main", args);
        assertTrue(unauthorized.toString(), unauthorized.err().contains("note: FrontierLlm is not used because it is not authorized"));
        assertTrue(unauthorized.toString(), unauthorized.out().contains("simplified: Mary walks to a store."));
    }
}
