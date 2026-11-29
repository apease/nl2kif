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
 * Tests of the command line of {@link Chat}: one test per option. The chat itself runs
 * in a new process (it ends the process on errors), with the tiny grammar, the mock
 * sigma-rs and the mock Vampire.
 */
public class ChatTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(Chat::main, "-h");
        assertTrue(help.out(), help.out().contains("Chat class"));
        assertTrue(help.out(), help.out().contains(" c <grammar> [chat options]"));
        assertTrue(help.out(), help.out().contains(" f <chat.kif>"));
        assertTrue(help.out(), help.out().contains(" n <chat.kif> <constant>"));
        assertEquals(help.out(), Cli.run(Chat::main).out());
    }

    //=======================================
    /**
     * -c holds a chat: two statements asserted, a yes-no question and a what-question
     * answered, and the statements kept in the chat's .kif file.
     *
     * @throws Exception if the chat cannot be run
     */
    @Test public void chat() throws Exception {
        Path dir = temp.getRoot().toPath();
        String input = "My wheel is a part of my car.\nIs my wheel a part of my car?\nWhat is a part of my car?\n/quit\n";
        Cli.Output output = Cli.fork(input, "Chat", "-c", Cli.tinyGrammar(), "--name", "test",
                                     "--sigma", Cli.mockSigma(), "--sigma-db", dir.resolve("db").toString(),
                                     "--vampire", Cli.mockVampire(), "--chat-dir", dir.resolve("chats").toString(),
                                     "--process-types", "none");
        assertEquals(output.toString(), 0, output.exit());
        assertTrue(output.toString(), output.out().contains("#1 asserted: (part MyWheel MyCar)"));
        assertTrue(output.toString(), output.out().contains("Yes."));
        assertTrue(output.toString(), output.out().contains("MyWheel."));
        String kb = Files.readString(dir.resolve("chats/test.kif"));
        assertTrue(kb, kb.contains("(part MyWheel MyCar)"));
    }

    //=======================================
    /** -f prints the statements of a chat's knowledge base file (test/data/chat.kif). */
    @Test public void facts() {
        Cli.Output output = Cli.run(Chat::main, "-f", "test/data/chat.kif");
        assertTrue(output.toString(), output.out().startsWith("#1 Kim owns a car.\n"));
        assertTrue(output.toString(), output.out().contains("#2 My wheel is a part of my car.\n    (part MyWheel MyCar)"));
    }

    //=======================================
    /** -n prints the English name of a constant, or says it has none. */
    @Test public void nameOf() {
        assertEquals("Kim\n", Cli.run(Chat::main, "-n", "test/data/chat.kif", "Kim").out());
        assertTrue(Cli.run(Chat::main, "-n", "test/data/chat.kif", "MyWheel").out().contains("has no name"));
    }
}
