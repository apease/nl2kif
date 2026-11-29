package englishtokif;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Writes the results of the tests as one self-contained HTML page: summary cards, a bar of
 * the tests by status, a table by category, and every result, which the page's script lets
 * the reader filter by status, category or text and sort by time.
 *
 * Major method: {@link #html}, called by {@link TestStatus}'s status command with its
 * {@link TestStatus.Outcome}s. The class has no state.
 */
final class StatusPage {
    //=======================================
    /**
     * Not used: the class has only static methods.
     */
    private StatusPage() {}

    //=======================================
    /**
     * Write the page.
     *
     * @param outcomes the outcomes of the tests, in test order
     * @param grammar the grammar file used
     * @param sheet the ProcessTypes sheet used ("none" if none)
     * @param files the test files
     * @param loadMs the time taken to load the grammar, in milliseconds
     * @param runMs the time taken to run the tests, in milliseconds
     * @return the HTML text
     */
    static String html(List<TestStatus.Outcome> outcomes, Path grammar, String sheet, List<Path> files,
                       double loadMs, double runMs) {
        Map<TestStatus.Status, Integer> counts = countByStatus(outcomes);
        double maxTime = outcomes.stream().mapToDouble(TestStatus.Outcome::millis).max().orElse(1);
        StringBuilder builder = new StringBuilder(64 * 1024 + outcomes.size() * 1500);
        builder.append("<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\">\n")
         .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
         .append("<title>NL2KIF test performance status</title>\n<style>").append(CSS).append("</style></head><body>\n");
        header(builder, outcomes, grammar, sheet, files);
        cards(builder, outcomes, counts, maxTime, loadMs, runMs);
        statusBar(builder, counts);
        categoryTable(builder, outcomes);
        filters(builder, outcomes, counts);
        int index = 0;
        for (TestStatus.Outcome outcome : outcomes) result(builder, outcome, index++, maxTime);
        builder.append("</div></section></main>\n<script>").append(JS).append("</script></body></html>\n");
        return builder.toString();
    }

    //=======================================
    /**
     * Count the outcomes of each status.
     *
     * @param outcomes the outcomes
     * @return the count of each status (0 for those with none)
     */
    private static Map<TestStatus.Status, Integer> countByStatus(List<TestStatus.Outcome> outcomes) {
        Map<TestStatus.Status, Integer> counts = new EnumMap<>(TestStatus.Status.class);
        for (TestStatus.Status status : TestStatus.Status.values()) counts.put(status, 0);
        for (TestStatus.Outcome outcome : outcomes) counts.merge(outcome.status(), 1, Integer::sum);
        return counts;
    }

    //=======================================
    /**
     * Write the page's heading: the date, the grammar, the sheet and the test files. Side
     * effect: appends to the page.
     *
     * @param builder the page being written
     * @param outcomes the outcomes (to tell whether the template round trips were run)
     * @param grammar the grammar file
     * @param sheet the ProcessTypes sheet
     * @param files the test files
     */
    private static void header(StringBuilder builder, List<TestStatus.Outcome> outcomes, Path grammar, String sheet,
                               List<Path> files) {
        builder.append("<header><div class=\"wrap\"><h1>NL2KIF test performance status</h1><p class=\"meta\">")
         .append(esc(LocalDateTime.now().format(DateTimeFormatter.ofPattern("d MMMM yyyy, HH:mm"))))
         .append(" &middot; grammar <code>").append(esc(grammar.getFileName().toString())).append("</code>")
         .append(" &middot; ProcessTypes <code>").append(esc(Path.of(sheet).getFileName().toString())).append("</code>")
         .append(" &middot; tests from ");
        List<String> sources = new ArrayList<>();
        for (Path path : files) sources.add("<code>" + esc(path.toString()) + "</code>");
        if (outcomes.stream().anyMatch(obj -> obj.test().file().equals("selftest"))) sources.add("template round trips");
        builder.append(String.join(", ", sources)).append("</p></div></header>\n<main class=\"wrap\">\n");

    }

    //=======================================
    /**
     * Write the summary cards: the pass rate, the number of tests, those not passing, the
     * median time and the total time. Side effect: appends to the page.
     *
     * @param builder the page being written
     * @param outcomes the outcomes
     * @param counts the count of each status
     * @param maxTime the longest time of a test, in milliseconds
     * @param loadMs the time taken to load the grammar
     * @param runMs the time taken to run the tests
     */
    private static void cards(StringBuilder builder, List<TestStatus.Outcome> outcomes, Map<TestStatus.Status, Integer> counts,
                              double maxTime, double loadMs, double runMs) {
        int total = outcomes.size();
        int checked = total - counts.get(TestStatus.Status.UNCHECKED);
        int passed = counts.get(TestStatus.Status.PASS);
        double[] times = outcomes.stream().filter(outcome -> outcome.status() != TestStatus.Status.TIMEOUT)
                                 .mapToDouble(TestStatus.Outcome::millis).sorted().toArray();
        builder.append("<section class=\"cards\">");
        card(builder, checked == 0 ? "&ndash;" : pct(passed, checked), "pass rate",
             passed + " of " + checked + " checked tests translate (and answer) correctly");
        card(builder, Integer.toString(total), "tests", categories(outcomes).size() + " categories"
             + (counts.get(TestStatus.Status.UNCHECKED) > 0 ? ", " + counts.get(TestStatus.Status.UNCHECKED) + " unchecked" : ""));
        int failing = checked - passed;
        card(builder, Integer.toString(failing), "not passing",
             counts.get(TestStatus.Status.RANKED) + " ranked lower, " + (failing - counts.get(TestStatus.Status.RANKED))
             + " wrong or missing");
        card(builder, ms(median(times)), "median time per sentence",
             "95th percentile " + ms(percentile(times, 0.95)) + ", slowest " + ms(maxTime));
        card(builder, ms(runMs), "total translation time", "plus " + ms(loadMs) + " to load the grammar");
        builder.append("</section>\n");

    }

    //=======================================
    /**
     * Write the bar of the tests by status and its legend. Side effect: appends to the page.
     *
     * @param builder the page being written
     * @param counts the count of each status
     */
    private static void statusBar(StringBuilder builder, Map<TestStatus.Status, Integer> counts) {
        builder.append("<section><div class=\"bar\" role=\"img\" aria-label=\"tests by status\">");
        for (TestStatus.Status status : TestStatus.Status.values()) {
            int count = counts.get(status);
            if (count == 0) continue;
            builder.append("<span class=\"seg ").append(status.css).append("\" style=\"flex:").append(count).append("\" title=\"")
             .append(esc(status.label)).append(": ").append(count).append("\"></span>");
        }
        builder.append("</div><div class=\"legend\">");
        for (TestStatus.Status status : TestStatus.Status.values()) {
            int count = counts.get(status);
            if (count == 0) continue;
            builder.append("<span><i class=\"dot ").append(status.css).append("\"></i>").append(esc(status.label))
             .append(" <b>").append(count).append("</b></span>");
        }
        builder.append("</div></section>\n");

    }

    //=======================================
    /**
     * Write the table of results by category. Side effect: appends to the page.
     *
     * @param builder the page being written
     * @param outcomes the outcomes
     */
    private static void categoryTable(StringBuilder builder, List<TestStatus.Outcome> outcomes) {
        builder.append("<section><h2>By category</h2><div class=\"scroll\"><table class=\"cats\"><thead><tr>")
         .append("<th>Category</th><th class=\"num\">Tests</th><th class=\"num\">Pass</th>")
         .append("<th class=\"num\">Ranked lower</th><th class=\"num\">Wrong / none</th><th class=\"num\">Unchecked</th>")
         .append("<th>Pass rate</th><th class=\"num\">Median time</th><th class=\"num\">Slowest</th></tr></thead><tbody>");
        for (Map.Entry<String, List<TestStatus.Outcome>> entry : categories(outcomes).entrySet())
            categoryRow(builder, entry.getKey(), entry.getValue());
        builder.append("</tbody></table></div></section>\n");
    }

    //=======================================
    /**
     * Write one row of the category table. Side effect: appends to the page.
     *
     * @param builder the page being written
     * @param category the category
     * @param group the outcomes of its tests
     */
    private static void categoryRow(StringBuilder builder, String category, List<TestStatus.Outcome> group) {
        int passed = 0, ranked = 0, failed = 0, unchecked = 0;
        for (TestStatus.Outcome outcome : group) {
            switch (outcome.status()) {
                case PASS -> passed++;
                case RANKED -> ranked++;
                case UNCHECKED -> unchecked++;
                default -> failed++;
            }
        }
        int checked = group.size() - unchecked;
        double[] times = group.stream().mapToDouble(TestStatus.Outcome::millis).sorted().toArray();
        builder.append("<tr><td><a href=\"#\" data-cat-link=\"").append(esc(category)).append("\">").append(esc(category))
         .append("</a></td><td class=\"num\">").append(group.size()).append("</td><td class=\"num\">").append(passed)
         .append("</td><td class=\"num\">").append(zero(ranked)).append("</td><td class=\"num\">").append(zero(failed))
         .append("</td><td class=\"num\">").append(zero(unchecked)).append("</td><td><div class=\"mini\"><span style=\"width:")
         .append(checked == 0 ? 0 : Math.round(100.0 * passed / checked)).append("%\"></span></div> ").append(checked == 0 ? "&ndash;" : pct(passed, checked))
         .append("</td><td class=\"num\">").append(ms(median(times))).append("</td><td class=\"num\">")
         .append(ms(times.length == 0 ? 0 : times[times.length - 1])).append("</td></tr>");
    }

    //=======================================
    /**
     * Write the filter controls: a button per status, the category list, the search box and
     * the sort order. Side effect: appends to the page.
     *
     * @param builder the page being written
     * @param outcomes the outcomes
     * @param counts the count of each status
     */
    private static void filters(StringBuilder builder, List<TestStatus.Outcome> outcomes, Map<TestStatus.Status, Integer> counts) {
        int total = outcomes.size();
        int failing = total - counts.get(TestStatus.Status.UNCHECKED) - counts.get(TestStatus.Status.PASS);
        builder.append("<section><h2>Results</h2><div class=\"tools\"><div class=\"chips\" id=\"status-filter\">")
         .append("<button class=\"chip on\" data-status=\"all\">All <b>").append(total).append("</b></button>")
         .append("<button class=\"chip\" data-status=\"notpass\">Not passing <b>").append(failing).append("</b></button>");
        for (TestStatus.Status status : TestStatus.Status.values()) {
            int count = counts.get(status);
            if (count == 0) continue;
            builder.append("<button class=\"chip\" data-status=\"").append(status.name()).append("\"><i class=\"dot ").append(status.css)
             .append("\"></i>").append(esc(status.label)).append(" <b>").append(count).append("</b></button>");
        }
        builder.append("</div><div class=\"row\"><select id=\"cat\" aria-label=\"category\"><option value=\"\">All categories</option>");
        for (String category : categories(outcomes).keySet())
            builder.append("<option>").append(esc(category)).append("</option>");
        builder.append("</select><input id=\"q\" type=\"search\" placeholder=\"Search sentences, translations, reasons\" aria-label=\"search\">")
         .append("<select id=\"sort\" aria-label=\"sort\"><option value=\"order\">Test order</option>")
         .append("<option value=\"slow\">Slowest first</option></select>")
         .append("<button class=\"plain\" id=\"expand\">Expand shown</button></div>")
         .append("<p class=\"count\" id=\"count\"></p></div>\n<div id=\"list\">");

    }

    //=======================================
    /**
     * Write one test's result: a line with its status, sentence and time, which opens to show
     * the reason, the statements, the answer, the expected and actual translations, the other
     * readings, the ProcessTypes rejections and where the test is defined. Side effect:
     * appends to the page.
     *
     * @param builder the page being written
     * @param outcome the outcome
     * @param index the test's position, for the page's original order
     * @param maxTime the longest time of a test, for the time bar
     */
    private static void result(StringBuilder builder, TestStatus.Outcome outcome, int index, double maxTime) {
        TestStatus.Test test = outcome.test();
        List<Parser.Result> readings = outcome.readings();
        String top = readings.isEmpty() ? null : readings.get(0).kif;
        String search = (String.join(" ", test.facts()) + " " + test.sentence() + " " + (top == null ? "" : top) + " " + outcome.reason() + " "
                         + (test.note() == null ? "" : test.note()) + " " + (outcome.answer() == null ? "" : outcome.answer())).toLowerCase();
        builder.append("<details class=\"res\" data-i=\"").append(index).append("\" data-status=\"").append(outcome.status().name())
         .append("\" data-cat=\"").append(esc(test.category())).append("\" data-time=\"").append(String.format(Locale.ROOT, "%.3f", outcome.millis()))
         .append("\" data-text=\"").append(esc(search)).append("\"><summary>")
         .append("<span class=\"tag ").append(outcome.status().css).append("\">").append(esc(outcome.status().label)).append("</span>")
         .append("<span class=\"sent\">")
         .append(test.facts().isEmpty() && test.discourse().isEmpty() ? "" : "<span class=\"muted\">"
                 + esc(String.join(" ", test.discourse().isEmpty() ? test.facts() : test.discourse())) + " </span>")
         .append(esc(test.sentence()))
         .append("<small>").append(esc(test.category())).append(test.note() != null ? " &middot; " + esc(test.note()) : "").append("</small></span>")
         .append("<span class=\"time\"><span class=\"tbar\"><span style=\"width:")
         .append(Math.max(1, Math.round(100 * outcome.millis() / maxTime))).append("%\"></span></span>").append(ms(outcome.millis()))
         .append("</span></summary><div class=\"body\">");
        if (!outcome.reason().isBlank())
            builder.append("<p class=\"reason ").append(outcome.status().css).append("\">").append(esc(outcome.reason())).append("</p>");
        statements(builder, test, outcome);
        if (!test.answers().isEmpty() || outcome.answer() != null) {
            builder.append("<h4>Answer</h4><p>expected <b>").append(esc(test.answers().isEmpty() ? "(none given)" : String.join(" or ", test.answers())))
             .append("</b> &middot; the prover's answer <b>").append(outcome.answer() == null ? "not asked" : esc(outcome.answer())).append("</b></p>");
        }
        translations(builder, test, outcome);
        builder.append("<p class=\"muted src\">").append(esc(test.file())).append(test.line() > 0 ? ":" + test.line() : "")
         .append(test.options().isBlank() ? "" : " &middot; options <code>" + esc(test.options()) + "</code>")
         .append("</p></div></details>\n");
    }

    //=======================================
    /**
     * Write the earlier sentences of a discourse test, or the statements of a question test,
     * each with its translation. Side effect: appends to the page.
     *
     * @param builder the page being written
     * @param test the test
     * @param outcome its outcome
     */
    private static void statements(StringBuilder builder, TestStatus.Test test, TestStatus.Outcome outcome) {
        if (!test.discourse().isEmpty()) {
            builder.append("<h4>Discourse so far</h4><ol class=\"facts\">");
            for (int pos = 0; pos < test.discourse().size(); pos++) {
                builder.append("<li>").append(esc(test.discourse().get(pos)));
                if (pos < outcome.facts().size()) builder.append("<pre>").append(esc(outcome.facts().get(pos)[1])).append("</pre>");
                builder.append("</li>");
            }
            builder.append("</ol>");
        } else if (!test.facts().isEmpty()) {
            builder.append("<h4>Statements</h4><ol class=\"facts\">");
            for (int pos = 0; pos < test.facts().size(); pos++) {
                builder.append("<li>").append(esc(test.facts().get(pos)));
                if (pos < outcome.facts().size()) builder.append("<pre>").append(esc(outcome.facts().get(pos)[1])).append("</pre>");
                builder.append("</li>");
            }
            builder.append("</ol>");
        }
    }

    //=======================================
    /**
     * Write a result's expected translations, its translation, its other readings and its
     * ProcessTypes rejections. Side effect: appends to the page.
     *
     * @param builder the page being written
     * @param test the test
     * @param outcome its outcome
     */
    private static void translations(StringBuilder builder, TestStatus.Test test, TestStatus.Outcome outcome) {
        List<Parser.Result> readings = outcome.readings();
        String top = readings.isEmpty() ? null : readings.get(0).kif;
        if (!test.expected().isEmpty()) {
            builder.append("<h4>Expected").append(test.question() ? " conjecture" : "").append("</h4>");
            for (String expr : test.expected()) builder.append("<pre>").append(esc(expr)).append("</pre>");
        }
        builder.append("<h4>").append(test.question() ? "The question's conjecture" : "Translation").append("</h4>");
        if (top == null) builder.append("<p class=\"muted\">none</p>");
        else builder.append("<pre>").append(esc(top)).append("</pre><p class=\"muted\">score ")
              .append(String.format("%.1f", readings.get(0).score))
              .append(readings.get(0).unknownTerms.isEmpty() ? "" : " &middot; new terms: " + esc(String.join(", ", readings.get(0).unknownTerms)))
              .append("</p>");
        if (readings.size() > 1) {
            builder.append("<details class=\"inner\"><summary>Other readings (").append(readings.size() - 1).append(")</summary><ol start=\"2\">");
            for (int pos = 1; pos < readings.size(); pos++)
                builder.append("<li").append(pos + 1 == outcome.rank() ? " class=\"hit\"" : "").append("><pre>").append(esc(readings.get(pos).kif))
                 .append("</pre><span class=\"muted\">score ").append(String.format("%.1f", readings.get(pos).score))
                 .append(pos + 1 == outcome.rank() ? " &middot; the expected translation" : "").append("</span></li>");
            builder.append("</ol></details>");
        }
        if (!outcome.rejections().isEmpty()) {
            builder.append("<details class=\"inner\"><summary>ProcessTypes rejections (").append(outcome.rejections().size())
             .append(")</summary><ul class=\"rej\">");
            for (String rel : outcome.rejections()) builder.append("<li>").append(esc(rel)).append("</li>");
            builder.append("</ul></details>");
        }
    }

    //=======================================
    /**
     * Group the outcomes by category.
     *
     * @param outcomes the outcomes
     * @return the outcomes of each category, in order of first appearance
     */
    private static Map<String, List<TestStatus.Outcome>> categories(List<TestStatus.Outcome> outcomes) {
        Map<String, List<TestStatus.Outcome>> map = new LinkedHashMap<>();
        for (TestStatus.Outcome outcome : outcomes) map.computeIfAbsent(outcome.test().category(), key -> new ArrayList<>()).add(outcome);
        return map;
    }

    //=======================================
    /**
     * Write one summary card. Side effect: appends to the page.
     *
     * @param builder the page being written
     * @param big the large figure (HTML)
     * @param label what it is
     * @param sub a line of detail
     */
    private static void card(StringBuilder builder, String big, String label, String sub) {
        builder.append("<div class=\"card\"><div class=\"big\">").append(big).append("</div><div class=\"label\">")
         .append(esc(label)).append("</div><div class=\"sub\">").append(esc(sub)).append("</div></div>");
    }

    //=======================================
    /**
     * Write a percentage.
     *
     * @param part the part
     * @param whole the whole (not 0)
     * @return the rounded percentage, with "%"
     */
    private static String pct(int part, int whole) { return Math.round(100.0 * part / whole) + "%"; }

    //=======================================
    /**
     * Write a count, greying out zero.
     *
     * @param count the count
     * @return the HTML
     */
    private static String zero(int count) { return count == 0 ? "<span class=\"muted\">0</span>" : Integer.toString(count); }

    //=======================================
    /**
     * Write a time for the page.
     *
     * @param millis the time, in milliseconds
     * @return "N.N ms", "N ms", "N.N s" or "N s"
     */
    static String ms(double millis) {
        if (millis >= 10_000) return String.format("%.0f s", millis / 1000);
        if (millis >= 1000) return String.format("%.1f s", millis / 1000);
        if (millis >= 10) return String.format("%.0f ms", millis);
        return String.format("%.1f ms", millis);
    }

    //=======================================
    /**
     * The median of sorted values.
     *
     * @param sorted the values, in ascending order
     * @return the median, or 0 if there are none
     */
    private static double median(double[] sorted) { return percentile(sorted, 0.5); }

    //=======================================
    /**
     * A percentile of sorted values (the nearest-rank method).
     *
     * @param sorted the values, in ascending order
     * @param fraction the percentile, from 0 to 1
     * @return the value, or 0 if there are none
     */
    private static double percentile(double[] sorted, double fraction) {
        if (sorted.length == 0) return 0;
        return sorted[Math.min(sorted.length - 1, (int) Math.ceil(fraction * sorted.length) - 1 < 0 ? 0 : (int) Math.ceil(fraction * sorted.length) - 1)];
    }

    //=======================================
    /**
     * Escape text for HTML.
     *
     * @param text the text
     * @return the text with &amp;, &lt;, &gt; and double quotes escaped
     */
    static String esc(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("StatusPage class: write the HTML page of test results");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  d <out.html> - write a demonstration page with two made-up results");
        System.out.println("  m <milliseconds> - print a time as the page shows it");
        System.out.println("  (the page of real test results is written by the status command: see TestStatus)");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and its argument; no arguments or -h prints the help
     * @throws java.io.IOException if the page cannot be written
     */
    public static void main(String[] args) throws java.io.IOException {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        switch (args[0]) {
            case "-m" -> System.out.println(ms(Double.parseDouble(args[1])));
            case "-d" -> {
                List<TestStatus.Outcome> outcomes = TestStatus.demoOutcomes();
                java.nio.file.Files.writeString(Path.of(args[1]),
                    html(outcomes, Path.of("sumo.grammar"), "data/ProcessTypes.csv", List.of(Path.of("demo")), 1000, 20));
                System.out.println("written to " + args[1]);
            }
            default -> showHelp();
        }
    }

    private static final String CSS = """
        :root{--bg:#f7f7f5;--panel:#fff;--ink:#1d1f21;--muted:#6b6f76;--line:#e3e3df;--accent:#2f5bd3;
          --pass:#1f8a4c;--pass-bg:#e5f4ea;--warn:#a86a00;--warn-bg:#fbf0d9;--fail:#c2352b;--fail-bg:#fbe6e4;
          --error:#7a1f5c;--error-bg:#f4e3ef;--info:#5d6470;--info-bg:#eceef1;
          --mono:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace}
        @media (prefers-color-scheme:dark){:root{--bg:#16181b;--panel:#1f2226;--ink:#e7e8ea;--muted:#9aa0a8;--line:#30343a;
          --accent:#7ea2ff;--pass:#5cc98a;--pass-bg:#1c3326;--warn:#e3a94a;--warn-bg:#3a2e17;--fail:#f07a70;--fail-bg:#3d2220;
          --error:#e08ac6;--error-bg:#37202f;--info:#aab1bb;--info-bg:#2a2e34}}
        *{box-sizing:border-box}
        body{margin:0;background:var(--bg);color:var(--ink);font:15px/1.5 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
        .wrap{max-width:1180px;margin:0 auto;padding:0 24px}
        header{background:var(--panel);border-bottom:1px solid var(--line);padding:28px 0 20px}
        h1{margin:0 0 6px;font-size:26px;letter-spacing:-.01em}
        h2{font-size:18px;margin:36px 0 12px}
        h4{margin:14px 0 4px;font-size:12px;text-transform:uppercase;letter-spacing:.06em;color:var(--muted)}
        .meta{margin:0;color:var(--muted);font-size:13.5px}
        code{font-family:var(--mono);font-size:.92em}
        .cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(190px,1fr));gap:12px;margin-top:24px}
        .card{background:var(--panel);border:1px solid var(--line);border-radius:10px;padding:16px 18px}
        .big{font-size:30px;font-weight:650;letter-spacing:-.02em;font-variant-numeric:tabular-nums}
        .label{font-weight:600;margin-top:2px}.sub{color:var(--muted);font-size:13px;margin-top:4px}
        .bar{display:flex;height:14px;border-radius:7px;overflow:hidden;margin-top:24px;gap:2px;background:var(--line)}
        .seg.pass{background:var(--pass)}.seg.warn{background:var(--warn)}.seg.fail{background:var(--fail)}
        .seg.error{background:var(--error)}.seg.info{background:var(--info)}
        .legend{display:flex;flex-wrap:wrap;gap:16px;margin-top:10px;font-size:13.5px;color:var(--muted)}
        .legend b{color:var(--ink)}
        .dot{display:inline-block;width:9px;height:9px;border-radius:50%;margin-right:6px;vertical-align:baseline}
        .dot.pass{background:var(--pass)}.dot.warn{background:var(--warn)}.dot.fail{background:var(--fail)}
        .dot.error{background:var(--error)}.dot.info{background:var(--info)}
        .scroll{overflow-x:auto;background:var(--panel);border:1px solid var(--line);border-radius:10px}
        table{border-collapse:collapse;width:100%;font-size:14px}
        th,td{padding:9px 12px;border-bottom:1px solid var(--line);text-align:left;white-space:nowrap}
        th{font-size:12px;text-transform:uppercase;letter-spacing:.05em;color:var(--muted);font-weight:600}
        tr:last-child td{border-bottom:0}.num{text-align:right;font-variant-numeric:tabular-nums}
        td a{color:var(--accent);text-decoration:none}td a:hover{text-decoration:underline}
        .mini{display:inline-block;width:80px;height:6px;border-radius:3px;background:var(--fail-bg);vertical-align:middle;overflow:hidden}
        .mini span{display:block;height:100%;background:var(--pass)}
        .tools{position:sticky;top:0;z-index:2;background:var(--bg);padding:8px 0 4px}
        .chips{display:flex;flex-wrap:wrap;gap:6px}
        .chip,.plain,select,input{font:inherit;font-size:13.5px;border:1px solid var(--line);background:var(--panel);color:var(--ink);
          border-radius:999px;padding:5px 12px;cursor:pointer}
        .chip.on{border-color:var(--accent);box-shadow:inset 0 0 0 1px var(--accent)}
        .chip b{font-weight:600;margin-left:2px}
        .row{display:flex;flex-wrap:wrap;gap:8px;margin-top:8px}
        select,input{border-radius:8px}input{flex:1;min-width:220px;cursor:text}.plain{border-radius:8px}
        .count{color:var(--muted);font-size:13px;margin:8px 0 0}
        #list{margin-top:6px}
        .res{background:var(--panel);border:1px solid var(--line);border-radius:10px;margin:6px 0}
        .res>summary{display:grid;grid-template-columns:170px 1fr 130px;gap:14px;align-items:center;padding:10px 14px;
          cursor:pointer;list-style:none}
        .res>summary::-webkit-details-marker{display:none}
        .res[open]>summary{border-bottom:1px solid var(--line)}
        .tag{font-size:12px;font-weight:600;padding:3px 9px;border-radius:999px;justify-self:start;white-space:nowrap}
        .tag.pass{color:var(--pass);background:var(--pass-bg)}.tag.warn{color:var(--warn);background:var(--warn-bg)}
        .tag.fail{color:var(--fail);background:var(--fail-bg)}.tag.error{color:var(--error);background:var(--error-bg)}
        .tag.info{color:var(--info);background:var(--info-bg)}
        .sent{min-width:0}.sent small{display:block;color:var(--muted);font-size:12.5px;margin-top:1px}
        .time{display:flex;align-items:center;gap:8px;justify-content:flex-end;font-variant-numeric:tabular-nums;font-size:13.5px}
        .tbar{width:56px;height:5px;border-radius:3px;background:var(--line);overflow:hidden}
        .tbar span{display:block;height:100%;background:var(--accent);opacity:.7}
        .body{padding:4px 16px 14px}
        .reason{margin:10px 0 4px;padding:9px 12px;border-radius:8px;font-size:14px}
        .reason.pass{background:var(--pass-bg)}.reason.warn{background:var(--warn-bg)}.reason.fail{background:var(--fail-bg)}
        .reason.error{background:var(--error-bg)}.reason.info{background:var(--info-bg)}
        pre{font-family:var(--mono);font-size:12.5px;white-space:pre-wrap;word-break:break-word;margin:4px 0;
          background:var(--bg);border:1px solid var(--line);border-radius:6px;padding:8px 10px}
        .muted{color:var(--muted);font-size:12.5px;margin:2px 0}
        .inner{margin-top:10px}.inner>summary{cursor:pointer;color:var(--accent);font-size:13.5px}
        .inner ol,.inner ul{margin:6px 0;padding-left:22px}.hit pre{border-color:var(--warn)}
        .rej li{font-size:13px;margin:4px 0}.src{margin-top:12px}
        @media (max-width:700px){.res>summary{grid-template-columns:1fr;gap:6px}.time{justify-content:flex-start}}
        """;

    private static final String JS = """
        (function(){
          var list=document.getElementById('list'), items=[].slice.call(list.children);
          var status='all', cat='', q='', sort='order';
          function apply(){
            var shown=0;
            items.forEach(function(el){
              var s=el.dataset.status;
              var ok=(status==='all'||(status==='notpass'?(s!=='PASS'&&s!=='UNCHECKED'):s===status))
                &&(!cat||el.dataset.cat===cat)&&(!q||el.dataset.text.indexOf(q)>=0);
              el.hidden=!ok; if(ok)shown++;
            });
            document.getElementById('count').textContent='Showing '+shown+' of '+items.length+' tests';
          }
          function order(){
            var arr=items.slice();
            if(sort==='slow')arr.sort(function(a,b){return b.dataset.time-a.dataset.time;});
            else arr.sort(function(a,b){return a.dataset.i-b.dataset.i;});
            arr.forEach(function(el){list.appendChild(el);});
          }
          document.getElementById('status-filter').addEventListener('click',function(e){
            var b=e.target.closest('button'); if(!b)return;
            [].forEach.call(this.children,function(c){c.classList.toggle('on',c===b);});
            status=b.dataset.status; apply();
          });
          document.getElementById('cat').addEventListener('change',function(){cat=this.value;apply();});
          document.getElementById('q').addEventListener('input',function(){q=this.value.trim().toLowerCase();apply();});
          document.getElementById('sort').addEventListener('change',function(){sort=this.value;order();});
          document.getElementById('expand').addEventListener('click',function(){
            var open=this.textContent==='Expand shown';
            items.forEach(function(el){if(!el.hidden)el.open=open;});
            this.textContent=open?'Collapse all':'Expand shown';
          });
          [].forEach.call(document.querySelectorAll('[data-cat-link]'),function(a){
            a.addEventListener('click',function(e){e.preventDefault();cat=a.dataset.catLink;
              document.getElementById('cat').value=cat;apply();document.getElementById('q').scrollIntoView({behavior:'smooth'});});
          });
          apply();
        })();
        """;
}
