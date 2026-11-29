/**
 * NL2KIF: translates restricted English into SUO-KIF, the logic of the SUMO ontology,
 * and answers questions about what has been said with a theorem prover.
 *
 * <h2>What the package does</h2>
 * The English that can be read is defined by SUMO itself. Each relation's English
 * template (its <code>format</code> and <code>termFormat</code> statements, such as
 * "%1 is %n a part of %2") is compiled, with WordNet's mappings of English words to
 * SUMO terms, into a <em>grammar</em>: a graph of template words and argument slots,
 * a lexicon of phrases for terms, and SUMO's class hierarchy and argument types. The
 * parser reads a sentence through that graph and through a small sentence grammar
 * ("if ... then", "and", "or", the copula, event clauses built from verbs, and a number
 * of fixed constructions), and gives each reading as a SUO-KIF formula with a score.
 * Sentences the parser cannot read well can be rewritten into simpler English by a
 * language model and read again. Statements are added to a knowledge base in a theorem
 * prover, and questions are answered by proving them, or their negation, from it.
 *
 * <h2>Classes used from outside the package</h2>
 * <ul>
 *  <li>{@link englishtokif.Main}: the command line (build, translate, selftest, chat,
 *      status and the tools for the scripts).</li>
 *  <li>{@link englishtokif.Grammar}: builds, saves and loads a grammar; with
 *      {@link englishtokif.KifReader} (reads .kif files), {@link englishtokif.Template}
 *      (one English template), {@link englishtokif.Taxonomy} (SUMO's classes and argument
 *      types) and {@link englishtokif.WordNet} (WordNet's mappings to SUMO).</li>
 *  <li>{@link englishtokif.Parser}: translates a sentence into its readings, using
 *      {@link englishtokif.Tokenizer}, {@link englishtokif.NamedEntities} and optionally a
 *      {@link englishtokif.ProcessTypes} sheet of case roles.</li>
 *  <li>{@link englishtokif.Simplifier}: rewrites hard sentences with a language model
 *      reached through {@link englishtokif.LlmClient}: by default the Frontier model LLM,
 *      once the user has authorized it ({@link englishtokif.Frontier}, which also watches its
 *      token budget and switches to the local model at 95%).</li>
 *  <li>{@link englishtokif.SigmaRs} and {@link englishtokif.VampireQa}: the theorem
 *      provers, with {@link englishtokif.KbFiles} and {@link englishtokif.SigmaSync}
 *      (which knowledge base files the prover is given) and
 *      {@link englishtokif.Answerer} (answers a question by proof).</li>
 *  <li>{@link englishtokif.Chat}: the conversational mode; with
 *      {@link englishtokif.Discourse} (pronouns and definite descriptions that refer to
 *      earlier sentences) and {@link englishtokif.Questions} (questions into
 *      conjectures).</li>
 *  <li>{@link englishtokif.TestStatus} and {@link englishtokif.StatusPage}: run the test
 *      problems and write the HTML status page.</li>
 *  <li>{@link englishtokif.Progress}: progress and timing messages for long runs.</li>
 * </ul>
 * The other classes are helpers: {@link englishtokif.KifOut} (writes the .kif output
 * file), {@link englishtokif.Transcript} (the permanent record of
 * translations, and whether each was right), {@link englishtokif.KifCompare}
 * (parses, prints and compares formulas), {@link englishtokif.AltFormats} (checks
 * candidate alternate wordings of the templates) and {@link englishtokif.Json} (reads and writes JSON).
 *
 * <p>Every class has a command line, for use as a utility and for testing:
 * <code>java -cp build englishtokif.CLASS -h</code> prints it.</p>
 *
 * <h2>Interactions with other software</h2>
 * The package uses only the Java standard library; it interacts with no other Java
 * packages. It reads SUMO's .kif files and WordNet's mapping files to build a grammar,
 * and the data files of this project (data/*.kif, data/ProcessTypes.csv,
 * data/PrepositionRules.csv). It runs these programs as separate processes, or talks to
 * them over the network:
 * <ul>
 *  <li>sigma-rs, a SUMO reasoning server, which checks formulas and holds the knowledge
 *      base the statements are added to;</li>
 *  <li>the Vampire theorem prover, which proves the conjectures questions become;</li>
 *  <li>a language model, which simplifies sentences the parser cannot read: FrontierLlm, through
 *      the provider's Messages API over the internet (with the user's authorization), or a local
 *      one (an Ollama model, an OpenAI-compatible server, or a command).</li>
 * </ul>
 */
package englishtokif;
