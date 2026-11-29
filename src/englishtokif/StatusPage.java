package englishtokif;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Renders the test performance status as one self-contained HTML page. */
final class StatusPage {
    private StatusPage() {}

    static String html(List<TestStatus.Outcome> outcomes, Path grammar, String sheet, List<Path> files,
                       double loadMs, double runMs) {
        Map<TestStatus.Status, Integer> counts = new EnumMap<>(TestStatus.Status.class);
        for (TestStatus.Status s : TestStatus.Status.values()) counts.put(s, 0);
        for (TestStatus.Outcome o : outcomes) counts.merge(o.status(), 1, Integer::sum);
        int total = outcomes.size();
        int checked = total - counts.get(TestStatus.Status.UNCHECKED);
        int passed = counts.get(TestStatus.Status.PASS);
        double[] times = outcomes.stream().filter(o -> o.status() != TestStatus.Status.TIMEOUT)
                                 .mapToDouble(TestStatus.Outcome::millis).sorted().toArray();
        double maxTime = outcomes.stream().mapToDouble(TestStatus.Outcome::millis).max().orElse(1);

        StringBuilder h = new StringBuilder(64 * 1024 + outcomes.size() * 1500);
        h.append("<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\">\n")
         .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
         .append("<title>NL2KIF test performance status</title>\n<style>").append(CSS).append("</style></head><body>\n");

        // header
        h.append("<header><div class=\"wrap\"><h1>NL2KIF test performance status</h1><p class=\"meta\">")
         .append(esc(LocalDateTime.now().format(DateTimeFormatter.ofPattern("d MMMM yyyy, HH:mm"))))
         .append(" &middot; grammar <code>").append(esc(grammar.getFileName().toString())).append("</code>")
         .append(" &middot; ProcessTypes <code>").append(esc(Path.of(sheet).getFileName().toString())).append("</code>")
         .append(" &middot; tests from ");
        List<String> src = new ArrayList<>();
        for (Path f : files) src.add("<code>" + esc(f.toString()) + "</code>");
        if (outcomes.stream().anyMatch(o -> o.test().file().equals("selftest"))) src.add("template round trips");
        h.append(String.join(", ", src)).append("</p></div></header>\n<main class=\"wrap\">\n");

        // summary cards
        h.append("<section class=\"cards\">");
        card(h, checked == 0 ? "&ndash;" : pct(passed, checked), "pass rate",
             passed + " of " + checked + " checked tests translate (and answer) correctly");
        card(h, Integer.toString(total), "tests", categories(outcomes).size() + " categories"
             + (counts.get(TestStatus.Status.UNCHECKED) > 0 ? ", " + counts.get(TestStatus.Status.UNCHECKED) + " unchecked" : ""));
        int failing = checked - passed;
        card(h, Integer.toString(failing), "not passing",
             counts.get(TestStatus.Status.RANKED) + " ranked lower, " + (failing - counts.get(TestStatus.Status.RANKED))
             + " wrong or missing");
        card(h, ms(median(times)), "median time per sentence",
             "95th percentile " + ms(percentile(times, 0.95)) + ", slowest " + ms(maxTime));
        card(h, ms(runMs), "total translation time", "plus " + ms(loadMs) + " to load the grammar");
        h.append("</section>\n");

        // status bar
        h.append("<section><div class=\"bar\" role=\"img\" aria-label=\"tests by status\">");
        for (TestStatus.Status s : TestStatus.Status.values()) {
            int c = counts.get(s);
            if (c == 0) continue;
            h.append("<span class=\"seg ").append(s.css).append("\" style=\"flex:").append(c).append("\" title=\"")
             .append(esc(s.label)).append(": ").append(c).append("\"></span>");
        }
        h.append("</div><div class=\"legend\">");
        for (TestStatus.Status s : TestStatus.Status.values()) {
            int c = counts.get(s);
            if (c == 0) continue;
            h.append("<span><i class=\"dot ").append(s.css).append("\"></i>").append(esc(s.label))
             .append(" <b>").append(c).append("</b></span>");
        }
        h.append("</div></section>\n");

        // by category
        h.append("<section><h2>By category</h2><div class=\"scroll\"><table class=\"cats\"><thead><tr>")
         .append("<th>Category</th><th class=\"num\">Tests</th><th class=\"num\">Pass</th>")
         .append("<th class=\"num\">Ranked lower</th><th class=\"num\">Wrong / none</th><th class=\"num\">Unchecked</th>")
         .append("<th>Pass rate</th><th class=\"num\">Median time</th><th class=\"num\">Slowest</th></tr></thead><tbody>");
        for (Map.Entry<String, List<TestStatus.Outcome>> e : categories(outcomes).entrySet()) {
            List<TestStatus.Outcome> os = e.getValue();
            int p = 0, r = 0, f = 0, u = 0;
            for (TestStatus.Outcome o : os) {
                switch (o.status()) {
                    case PASS -> p++;
                    case RANKED -> r++;
                    case UNCHECKED -> u++;
                    default -> f++;
                }
            }
            int c = os.size() - u;
            double[] ts = os.stream().mapToDouble(TestStatus.Outcome::millis).sorted().toArray();
            h.append("<tr><td><a href=\"#\" data-cat-link=\"").append(esc(e.getKey())).append("\">").append(esc(e.getKey()))
             .append("</a></td><td class=\"num\">").append(os.size()).append("</td><td class=\"num\">").append(p)
             .append("</td><td class=\"num\">").append(zero(r)).append("</td><td class=\"num\">").append(zero(f))
             .append("</td><td class=\"num\">").append(zero(u)).append("</td><td><div class=\"mini\"><span style=\"width:")
             .append(c == 0 ? 0 : Math.round(100.0 * p / c)).append("%\"></span></div> ").append(c == 0 ? "&ndash;" : pct(p, c))
             .append("</td><td class=\"num\">").append(ms(median(ts))).append("</td><td class=\"num\">")
             .append(ms(ts.length == 0 ? 0 : ts[ts.length - 1])).append("</td></tr>");
        }
        h.append("</tbody></table></div></section>\n");

        // filters
        h.append("<section><h2>Results</h2><div class=\"tools\"><div class=\"chips\" id=\"status-filter\">")
         .append("<button class=\"chip on\" data-status=\"all\">All <b>").append(total).append("</b></button>")
         .append("<button class=\"chip\" data-status=\"notpass\">Not passing <b>").append(failing).append("</b></button>");
        for (TestStatus.Status s : TestStatus.Status.values()) {
            int c = counts.get(s);
            if (c == 0) continue;
            h.append("<button class=\"chip\" data-status=\"").append(s.name()).append("\"><i class=\"dot ").append(s.css)
             .append("\"></i>").append(esc(s.label)).append(" <b>").append(c).append("</b></button>");
        }
        h.append("</div><div class=\"row\"><select id=\"cat\" aria-label=\"category\"><option value=\"\">All categories</option>");
        for (String c : categories(outcomes).keySet())
            h.append("<option>").append(esc(c)).append("</option>");
        h.append("</select><input id=\"q\" type=\"search\" placeholder=\"Search sentences, translations, reasons\" aria-label=\"search\">")
         .append("<select id=\"sort\" aria-label=\"sort\"><option value=\"order\">Test order</option>")
         .append("<option value=\"slow\">Slowest first</option></select>")
         .append("<button class=\"plain\" id=\"expand\">Expand shown</button></div>")
         .append("<p class=\"count\" id=\"count\"></p></div>\n<div id=\"list\">");

        // results
        int i = 0;
        for (TestStatus.Outcome o : outcomes) {
            TestStatus.Test t = o.test();
            List<Parser.Result> rs = o.readings();
            String top = rs.isEmpty() ? null : rs.get(0).kif;
            String search = (String.join(" ", t.facts()) + " " + t.sentence() + " " + (top == null ? "" : top) + " " + o.reason() + " "
                             + (t.note() == null ? "" : t.note()) + " " + (o.answer() == null ? "" : o.answer())).toLowerCase();
            h.append("<details class=\"res\" data-i=\"").append(i++).append("\" data-status=\"").append(o.status().name())
             .append("\" data-cat=\"").append(esc(t.category())).append("\" data-time=\"").append(String.format(Locale.ROOT, "%.3f", o.millis()))
             .append("\" data-text=\"").append(esc(search)).append("\"><summary>")
             .append("<span class=\"tag ").append(o.status().css).append("\">").append(esc(o.status().label)).append("</span>")
             .append("<span class=\"sent\">")
             .append(t.facts().isEmpty() && t.discourse().isEmpty() ? "" : "<span class=\"muted\">"
                     + esc(String.join(" ", t.discourse().isEmpty() ? t.facts() : t.discourse())) + " </span>")
             .append(esc(t.sentence()))
             .append("<small>").append(esc(t.category())).append(t.note() != null ? " &middot; " + esc(t.note()) : "").append("</small></span>")
             .append("<span class=\"time\"><span class=\"tbar\"><span style=\"width:")
             .append(Math.max(1, Math.round(100 * o.millis() / maxTime))).append("%\"></span></span>").append(ms(o.millis()))
             .append("</span></summary><div class=\"body\">");
            if (!o.reason().isBlank())
                h.append("<p class=\"reason ").append(o.status().css).append("\">").append(esc(o.reason())).append("</p>");
            if (!t.discourse().isEmpty()) {
                h.append("<h4>Discourse so far</h4><ol class=\"facts\">");
                for (int k = 0; k < t.discourse().size(); k++) {
                    h.append("<li>").append(esc(t.discourse().get(k)));
                    if (k < o.facts().size()) h.append("<pre>").append(esc(o.facts().get(k)[1])).append("</pre>");
                    h.append("</li>");
                }
                h.append("</ol>");
            } else if (!t.facts().isEmpty()) {
                h.append("<h4>Statements</h4><ol class=\"facts\">");
                for (int k = 0; k < t.facts().size(); k++) {
                    h.append("<li>").append(esc(t.facts().get(k)));
                    if (k < o.facts().size()) h.append("<pre>").append(esc(o.facts().get(k)[1])).append("</pre>");
                    h.append("</li>");
                }
                h.append("</ol>");
            }
            if (!t.answers().isEmpty() || o.answer() != null) {
                h.append("<h4>Answer</h4><p>expected <b>").append(esc(t.answers().isEmpty() ? "(none given)" : String.join(" or ", t.answers())))
                 .append("</b> &middot; the prover's answer <b>").append(o.answer() == null ? "not asked" : esc(o.answer())).append("</b></p>");
            }
            if (!t.expected().isEmpty()) {
                h.append("<h4>Expected").append(t.question() ? " conjecture" : "").append("</h4>");
                for (String e : t.expected()) h.append("<pre>").append(esc(e)).append("</pre>");
            }
            h.append("<h4>").append(t.question() ? "The question's conjecture" : "Translation").append("</h4>");
            if (top == null) h.append("<p class=\"muted\">none</p>");
            else h.append("<pre>").append(esc(top)).append("</pre><p class=\"muted\">score ")
                  .append(String.format("%.1f", rs.get(0).score))
                  .append(rs.get(0).unknownTerms.isEmpty() ? "" : " &middot; new terms: " + esc(String.join(", ", rs.get(0).unknownTerms)))
                  .append("</p>");
            if (rs.size() > 1) {
                h.append("<details class=\"inner\"><summary>Other readings (").append(rs.size() - 1).append(")</summary><ol start=\"2\">");
                for (int k = 1; k < rs.size(); k++)
                    h.append("<li").append(k + 1 == o.rank() ? " class=\"hit\"" : "").append("><pre>").append(esc(rs.get(k).kif))
                     .append("</pre><span class=\"muted\">score ").append(String.format("%.1f", rs.get(k).score))
                     .append(k + 1 == o.rank() ? " &middot; the expected translation" : "").append("</span></li>");
                h.append("</ol></details>");
            }
            if (!o.rejections().isEmpty()) {
                h.append("<details class=\"inner\"><summary>ProcessTypes rejections (").append(o.rejections().size())
                 .append(")</summary><ul class=\"rej\">");
                for (String r : o.rejections()) h.append("<li>").append(esc(r)).append("</li>");
                h.append("</ul></details>");
            }
            h.append("<p class=\"muted src\">").append(esc(t.file())).append(t.line() > 0 ? ":" + t.line() : "")
             .append(t.options().isBlank() ? "" : " &middot; options <code>" + esc(t.options()) + "</code>")
             .append("</p></div></details>\n");
        }
        h.append("</div></section></main>\n<script>").append(JS).append("</script></body></html>\n");
        return h.toString();
    }

    private static Map<String, List<TestStatus.Outcome>> categories(List<TestStatus.Outcome> os) {
        Map<String, List<TestStatus.Outcome>> m = new LinkedHashMap<>();
        for (TestStatus.Outcome o : os) m.computeIfAbsent(o.test().category(), k -> new ArrayList<>()).add(o);
        return m;
    }

    private static void card(StringBuilder h, String big, String label, String sub) {
        h.append("<div class=\"card\"><div class=\"big\">").append(big).append("</div><div class=\"label\">")
         .append(esc(label)).append("</div><div class=\"sub\">").append(esc(sub)).append("</div></div>");
    }

    private static String pct(int a, int b) { return Math.round(100.0 * a / b) + "%"; }
    private static String zero(int n) { return n == 0 ? "<span class=\"muted\">0</span>" : Integer.toString(n); }

    static String ms(double ms) {
        if (ms >= 10_000) return String.format("%.0f s", ms / 1000);
        if (ms >= 1000) return String.format("%.1f s", ms / 1000);
        if (ms >= 10) return String.format("%.0f ms", ms);
        return String.format("%.1f ms", ms);
    }

    private static double median(double[] sorted) { return percentile(sorted, 0.5); }

    private static double percentile(double[] sorted, double q) {
        if (sorted.length == 0) return 0;
        return sorted[Math.min(sorted.length - 1, (int) Math.ceil(q * sorted.length) - 1 < 0 ? 0 : (int) Math.ceil(q * sorted.length) - 1)];
    }

    static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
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
