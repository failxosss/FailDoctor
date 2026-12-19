package cz.failxos.faildoctor;
import java.util.*;
import static cz.failxos.faildoctor.Dashboard.esc;

final class DashboardPage {
    private static String num(double x){return x<0||!Double.isFinite(x)?"N/A":String.format(Locale.ROOT,"%.1f",x);}
    private static String t(boolean cs,String en,String cz){return cs?cz:en;}
    private static String metric(String name,String value){return "<section class=metric><span>"+name+"</span><strong>"+value+"</strong></section>";}
    static String render(FailDoctor.Snapshot snapshot,List<FailDoctor.Issue> issues,List<FailDoctor.Metric> trend,String profile,List<String> samples,List<String> plugins,boolean cs){
        StringBuilder h=new StringBuilder(24000);
        h.append("""
        <!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><meta http-equiv="refresh" content="15"><title>FailDoctor · Server health</title>
        <style>
        *{box-sizing:border-box}body{margin:0;background:#111018;color:#f2effa;font:15px system-ui,sans-serif;line-height:1.55}main{max-width:1180px;margin:auto;padding:32px 22px 64px}header{display:flex;align-items:center;justify-content:space-between;margin-bottom:25px;gap:12px}h1{font-size:30px;letter-spacing:-.06em;margin:0}h1 b{color:#b59bff}h2{font-size:17px;margin:0 0 14px}small,.muted,span{color:#aaa2bd}a{color:#b59bff}header a{border:1px solid #494054;padding:8px 14px;border-radius:8px;text-decoration:none}.metrics{display:grid;grid-template-columns:repeat(4,1fr);gap:12px}.metric,.panel{background:#1b1925;border:1px solid #332f43;border-radius:14px;padding:18px}.metric span{display:block;font-size:12px}.metric strong{display:block;font-size:30px;letter-spacing:-.04em;margin-top:8px}.panel{margin-top:16px}.charts{display:grid;grid-template-columns:1fr 1fr;gap:16px}.barplot{height:102px;display:flex;gap:3px;align-items:flex-end;border-bottom:1px solid #4b435b;padding:0 0 3px}.barplot i{background:#b59bff;flex:1;min-width:0;border-radius:2px 2px 0 0}.mspt i{background:#6dd6c0}.issue{border-top:1px solid #332f43;padding:13px 0;overflow-wrap:anywhere}.issue:first-of-type{border-top:0}.issue h3{margin:4px 0;font-size:15px}.badge{display:inline-block;font-size:11px;font-weight:700;padding:3px 8px;border-radius:6px;color:#ffdd93;background:#423519}.ERROR,.CRITICAL{color:#ffb4bc;background:#49252e}.issue p{margin:7px 0;color:#e0dbea}code{color:#c4b8dd;white-space:pre-wrap;overflow-wrap:anywhere;font-size:12px}ul{padding-left:20px;margin:0}footer{margin-top:20px;color:#aaa2bd;font-size:12px}@media(max-width:680px){.metrics{grid-template-columns:1fr 1fr}.charts{grid-template-columns:1fr}.metric strong{font-size:24px}main{padding:20px 14px}header{align-items:flex-start}}
        </style></head><body><main><header><div><h1>Fail<b>Doctor</b></h1><small>""");
        h.append(t(cs,"Private server diagnostics","Soukromá diagnostika serveru")).append("</small></div><a href=\"/\">").append(t(cs,"Refresh","Obnovit")).append("</a></header><div class=metrics>");
        FailDoctor.Metric m=trend.isEmpty()?null:trend.get(trend.size()-1);
        h.append(metric("TPS",m==null?"—":num(m.tps()))).append(metric("MSPT",m==null?"—":num(m.mspt()))).append(metric("JVM heap",m==null?"—":num(m.heap())+"%")).append(metric("JVM CPU",m==null?"—":num(m.cpu())+(m.cpu()<0?"":"%"))).append("</div><div class=charts>");
        h.append("<section class=panel><h2>TPS · ").append(t(cs,"recent samples","poslední vzorky")).append("</h2><div class=barplot>");
        for(var x:trend)bar(h,x.tps(),20);
        h.append("</div><small>0–20 TPS</small></section><section class=panel><h2>MSPT · ").append(t(cs,"recent samples","poslední vzorky")).append("</h2><div class=\"barplot mspt\">");
        double top=Math.max(50,trend.stream().mapToDouble(FailDoctor.Metric::mspt).filter(Double::isFinite).max().orElse(50));
        for(var x:trend)bar(h,x.mspt(),top);
        h.append("</div><small>0–").append(num(top)).append(" ms</small></section></div>");
        h.append("<section class=panel><h2>").append(t(cs,"Recent diagnostic issues","Zaznamenané problémy")).append(" · ").append(issues.size()).append("</h2><small>").append(t(cs,"Historical records, not necessarily active problems.","Historické záznamy, ne nutně aktuální problémy.")).append("</small>");
        if(issues.isEmpty())h.append("<p>").append(t(cs,"No issues recorded.","Žádné zaznamenané problémy.")).append("</p>");
        for(var i:issues.stream().limit(100).toList()){
            String sev=FailDoctor.severity(i);
            h.append("<article class=issue><span class=\"badge ").append(sev).append("\">").append(sev).append("</span> <small>×").append(i.count()).append(" · ").append(esc(i.last().toString())).append("</small><h3>").append(esc(i.plugin())).append(" — ").append(esc(i.type())).append("</h3><small>").append(esc(i.confidence())).append("</small><br><code>").append(esc(i.location())).append("</code><p>").append(esc(i.message())).append("</p><small>").append(esc(i.advice())).append("</small></article>");
        }
        h.append("</section><div class=charts><section class=panel><h2>").append(t(cs,"Main-thread observations","Vzorkování hlavního vlákna")).append("</h2><p class=muted>").append(esc(profile)).append("</p><ul>");
        for(String row:samples)h.append("<li>").append(esc(row)).append("</li>");
        h.append("</ul></section><section class=panel><h2>").append(t(cs,"Server & worlds","Server a světy")).append("</h2><ul>");
        for(String row:snapshot.lines())h.append("<li>").append(esc(row)).append("</li>");
        h.append("</ul></section></div><section class=panel><h2>").append(t(cs,"Loaded plugins","Načtené pluginy")).append(" · ").append(plugins.size()).append("</h2><ul>");
        for(String row:plugins)h.append("<li>").append(esc(row)).append("</li>");
        h.append("</ul></section><footer>FailDoctor 2.0.0 · ").append(t(cs,"Read-only · Auto-refresh every 15 seconds · Local connection only","Pouze čtení · Obnovení každých 15 sekund · Pouze lokální připojení")).append("</footer></main></body></html>");
        return h.toString();
    }
    private static void bar(StringBuilder h,double n,double top){
        int percent=Double.isFinite(n)?(int)Math.max(1,Math.min(100,n*100/top)):1;
        h.append("<i title=\"").append(num(n)).append("\" style=\"height:").append(percent).append("%\"></i>");
    }
}
