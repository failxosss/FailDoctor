package cz.failxos.faildoctor;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.lang.management.ManagementFactory;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.server.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

public final class FailDoctor extends JavaPlugin implements Listener, TabExecutor {
    private static final String P = "§8[§dFailDoctor§8] §r";
    private final Map<String,Issue> issues = new LinkedHashMap<>();
    private final Map<String,Long> alertTimes = new LinkedHashMap<>();
    private final ConcurrentLinkedQueue<Issue> alerts = new ConcurrentLinkedQueue<>();
    private volatile Map<String,String> owners = Map.of();
    private volatile Set<String> pluginNames = Set.of();
    private volatile long heartbeat = System.nanoTime();
    private volatile Snapshot snapshot = new Snapshot("Waiting for first sample", List.of());
    private volatile Settings settings;
    private ThreadPoolExecutor worker, discordWorker;
    private HistoryStore store;
    private Dashboard dashboard;
    private BukkitTask autoScanTask, autoReportTask, indexTask;
    private ScheduledFuture<?> profilingTask;
    private volatile int retentionDays=30, saveSeconds=30, maxReports=30, profileMs=250;
    private volatile boolean profileEnabled=true;
    private volatile long lastSave=0;
    private volatile boolean dirty=false;
    private final java.util.concurrent.atomic.AtomicBoolean scanBusy=new java.util.concurrent.atomic.AtomicBoolean();
    private final Map<String,Long> profileCounts=new HashMap<>();
    private long observedSamples=0;
    private final ArrayDeque<Metric> trend=new ArrayDeque<>();
    private volatile List<Metric> trendView=List.of();
    private volatile List<String> profileView=List.of();
    private volatile String profileSummary="Waiting for samples";
    private volatile List<String> pluginView=List.of();
    record Metric(long time,double tps,double mspt,double heap,double cpu,double disk) {}
    private ThreadPoolExecutor executor(String name,int limit){
        return new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(limit),r->{Thread t=new Thread(r,name);t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
    }
    private boolean submit(Runnable r){
        if(closed)return false;
        try{worker.execute(r);return true;}catch(RejectedExecutionException ex){return false;}
    }
    private ScheduledExecutorService sampler;
    private BukkitTask heartbeatTask, monitorTask, alertTask;
    private AbstractAppender appender;
    private LoggerContext logging;
    private Thread serverThread;
    private volatile boolean closed;
    private volatile boolean cs;
    private final Map<UUID,Integer> monitoring = new HashMap<>();

    record Settings(int interval,double tps,double mspt,int heap,int disk,int stall,int chunks,int max,int cooldown,boolean chat,URI webhook) {}
    record Snapshot(String headline,List<String> lines) {}
    record Issue(String plugin,String type,String location,String message,String advice,String confidence,int count,Instant first,Instant last) {
        Issue bump(Issue newer) { return new Issue(plugin,type,location,newer.message,newer.advice,confidence,count==Integer.MAX_VALUE?count:count+1,first,newer.last); }
        String key() { return plugin+"|"+type+"|"+location; }
    }
    private String tr(String en,String cz) { return cs?cz:en; }
    static String safe(String value) {
        if(value==null) return "";
        String s=value.substring(0,Math.min(value.length(),8192)).replaceAll("(?i)https?://[^\\s]+","[URL redacted]")
            .replaceAll("(?i)(password|passwd|token|secret|api[-_ ]?key|authorization)(\\s*[:=]\\s*)[^\\s,;]+","$1$2[redacted]")
            .replaceAll("(?i)jdbc:[^\\s]+","[JDBC redacted]")
            .replaceAll("[\\p{Cntrl}§]"," ");
        return s.substring(0,Math.min(450,s.length()));
    }
    @Override public void onEnable() {
        saveDefaultConfig();
        getConfig().options().copyDefaults(true);saveConfig();
        settings=loadSettings();
        serverThread=Thread.currentThread();
        worker=executor("FailDoctor-IO",16);
        discordWorker=executor("FailDoctor-Discord",32);
        store=new HistoryStore(getDataFolder().toPath().resolve("history.dat"));
        try{for(Issue issue:store.read(settings.max,retentionDays))issues.put(issue.key(),issue);}
        catch(Exception ex){
            getLogger().warning("History could not be loaded: "+ex.getClass().getSimpleName());
            try{Path failed=getDataFolder().toPath().resolve("history.dat");if(Files.exists(failed))Files.move(failed,failed.resolveSibling("history-corrupt-"+System.currentTimeMillis()+".dat"));}
            catch(IOException backupError){getLogger().warning("Could not preserve unreadable history; history storage disabled.");store=null;}
        }
        lastSave=System.currentTimeMillis();
        sampler=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"FailDoctor-Sampler");t.setDaemon(true);return t;});
        getServer().getPluginManager().registerEvents(this,this);
        Objects.requireNonNull(getCommand("faildoctor")).setExecutor(this);
        getCommand("faildoctor").setTabCompleter(this);
        index();
        installAppender();
        heartbeatTask=getServer().getScheduler().runTaskTimer(this,()->heartbeat=System.nanoTime(),1,1);
        monitorTask=getServer().getScheduler().runTaskTimer(this,this::collect,20,20L*settings.interval);
        alertTask=getServer().getScheduler().runTaskTimer(this,this::dispatch,20,20);
        startProfiling();
        sampler.scheduleWithFixedDelay(this::periodicSave,1,1,TimeUnit.SECONDS);
        scheduleMaintenance();
        startDashboard();
        getServer().getScheduler().runTaskLater(this,()->{index(); scanFiles();},40);
        getLogger().info("FailDoctor ready. Log capture: "+(appender!=null?"active":"unavailable"));
    }
    private Settings loadSettings() {
        retentionDays=clamp(getConfig().getInt("history.retention-days",30),1,365);
        saveSeconds=clamp(getConfig().getInt("history.save-seconds",30),5,300);
        maxReports=clamp(getConfig().getInt("reports.max-files",30),1,365);
        profileEnabled=getConfig().getBoolean("profiling.enabled",true);
        profileMs=clamp(getConfig().getInt("profiling.sample-ms",250),100,2000);
        cs=getConfig().getString("language","en").equalsIgnoreCase("cs");
        URI hook=null;
        if(getConfig().getBoolean("alerts.discord.enabled")) {
            try {
                URI uri=URI.create(getConfig().getString("alerts.discord.webhook",""));
                if(!"https".equals(uri.getScheme()) || !"discord.com".equalsIgnoreCase(uri.getHost()) ||
                    uri.getPort()!=-1 || uri.getRawUserInfo()!=null || uri.getRawQuery()!=null || uri.getRawFragment()!=null ||
                    !uri.getRawPath().matches("/api/webhooks/[0-9]+/[a-zA-Z0-9_-]+")) throw new IllegalArgumentException();
                hook=uri;
            } catch(Exception e) { getLogger().warning("Discord webhook disabled: invalid official URL."); }
        }
        return new Settings(clamp(getConfig().getInt("monitor.interval-seconds",10),5,300),
            Math.max(1,Math.min(20,getConfig().getDouble("monitor.low-tps",18))),
            Math.max(10,getConfig().getDouble("monitor.high-mspt",50)),
            clamp(getConfig().getInt("monitor.heap-percent",90),50,100),
            clamp(getConfig().getInt("monitor.disk-free-percent",10),1,50),
            clamp(getConfig().getInt("monitor.stall-sample-ms",750),250,10000),
            clamp(getConfig().getInt("monitor.chunk-warning",1500),100,100000),
            clamp(getConfig().getInt("monitor.max-issues",200),20,1000),
            clamp(getConfig().getInt("monitor.alert-cooldown-seconds",120),30,3600),
            getConfig().getBoolean("alerts.in-game",true),hook);
    }
    private static int clamp(int x,int a,int b){return Math.max(a,Math.min(b,x));}
    @Override public void onDisable() {
        closed=true;
        if(logging!=null&&appender!=null) {
            logging.getConfiguration().getRootLogger().removeAppender(appender.getName());
            logging.updateLoggers();appender.stop();
        }
        if(dashboard!=null){dashboard.close();dashboard=null;}
        if(sampler!=null){sampler.shutdownNow();try{sampler.awaitTermination(1500,TimeUnit.MILLISECONDS);}catch(InterruptedException ex){Thread.currentThread().interrupt();}}
        if(discordWorker!=null)discordWorker.shutdownNow();
        if(worker!=null)worker.shutdownNow();
        if(store!=null)try{store.write(history());}catch(IOException ex){getLogger().warning("History save failed: "+ex.getClass().getSimpleName());}
    }
    private void index() {
        if(closed)return;
        Map<String,String> mainNames=new HashMap<>();
        Map<Path,String> jars=new HashMap<>();
        Set<String> names=new HashSet<>();
        for(Plugin p:getServer().getPluginManager().getPlugins()){
            names.add(p.getName()); mainNames.put(p.getClass().getName(),p.getName());
            try {
                Path path=Path.of(p.getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
                if(Files.isRegularFile(path)) jars.put(path,p.getName());
            }catch(Exception ignored){}
        }
        pluginNames=Set.copyOf(names);
        pluginView=Arrays.stream(getServer().getPluginManager().getPlugins()).map(p->p.getName()+" "+p.getDescription().getVersion()+" | "+(p.isEnabled()?"Enabled":"Disabled")).sorted().toList();
        Map<String,String> initial=new HashMap<>(owners);
        initial.putAll(mainNames);owners=Map.copyOf(initial);
        submit(()->{
            Map<String,String> map=new HashMap<>(mainNames);
            Set<String> ambiguous=new HashSet<>();
            for(var entry:jars.entrySet()) try(JarFile jar=new JarFile(entry.getKey().toFile())){
                var it=jar.entries();int n=0;
                while(it.hasMoreElements()&&n++<200000){
                    String name=it.nextElement().getName();
                    if(!name.endsWith(".class")||name.startsWith("META-INF/"))continue;
                    String cls=name.substring(0,name.length()-6).replace('/','.');
                    String existing=map.putIfAbsent(cls,entry.getValue());
                    if(existing!=null&&!existing.equals(entry.getValue()))ambiguous.add(cls);
                }
            }catch(IOException ignored){}
            ambiguous.forEach(map::remove);if(!closed)owners=Map.copyOf(map);
        });
    }
    private void queueIndex(){
        if(closed||indexTask!=null)return;
        indexTask=getServer().getScheduler().runTaskLater(this,()->{indexTask=null;index();},20);
    }
    @EventHandler public void enabled(PluginEnableEvent e){queueIndex();}
    @EventHandler public void disabled(PluginDisableEvent e){if(!e.getPlugin().equals(this))queueIndex();}
    private void installAppender() {
        try {
            logging=(LoggerContext)LogManager.getContext(false);
            appender=new AbstractAppender("FailDoctor-"+UUID.randomUUID(),null,null,true,Property.EMPTY_ARRAY) {
                @Override public void append(LogEvent event) {
                    try { capture(event); } catch(RuntimeException ignored) {}
                }
            };
            appender.start();
            logging.getConfiguration().getRootLogger().addAppender(appender,Level.WARN,null);
            logging.updateLoggers();
        }catch(Exception|LinkageError ex){appender=null;getLogger().warning("Log capture unavailable: "+ex.getClass().getSimpleName());}
    }
    private long logWindow=0;private int logTaken=0;
    private final java.util.concurrent.atomic.AtomicLong droppedLogs=new java.util.concurrent.atomic.AtomicLong();
    private synchronized boolean allowLog(){
        long now=System.nanoTime();
        if(now-logWindow>=1_000_000_000L){logWindow=now;logTaken=0;}
        if(logTaken++>=200){droppedLogs.incrementAndGet();return false;}return true;
    }
    private static final Pattern BRACKET=Pattern.compile("^\\[([^]\\r\\n]+)]");
    private void capture(LogEvent e) {
        if(closed||!e.getLevel().isMoreSpecificThan(Level.WARN))return;
        String raw=e.getMessage()==null?"":e.getMessage().getFormattedMessage();
        if(raw==null||raw.startsWith("[FailDoctor]")||"FailDoctor".equals(e.getLoggerName()))return;
        if(!allowLog())return;
        if(raw.length()>8192)raw=raw.substring(0,8192);
        Throwable original=e.getThrown();
        Throwable t=original;
        for(int i=0;t!=null&&t.getCause()!=null&&t.getCause()!=t&&i<12;i++)t=t.getCause();
        String plugin="Unknown",confidence="Unattributed";
        StackTraceElement frame=null;
        Matcher bracket=BRACKET.matcher(raw);
        if(bracket.find()&&pluginNames.contains(bracket.group(1))) {plugin=bracket.group(1);confidence="Logger prefix";}
        if(e.getLoggerName()!=null&&pluginNames.contains(e.getLoggerName())){plugin=e.getLoggerName();confidence="Plugin logger";}
        for(String name:pluginNames) {
            if(raw.contains(" to "+name+" v")||raw.contains("Plugin "+name+" v")||raw.startsWith("Error occurred while enabling "+name+" ")||raw.startsWith("Error occurred while disabling "+name+" ")){
                plugin=name;confidence="Server identified plugin";break;
            }
        }
        for(Throwable q:new Throwable[]{t,original}) if(q!=null)for(StackTraceElement f:q.getStackTrace()){
            String owner=owners.get(f.getClassName());
            if(owner!=null&&(plugin.equals("Unknown")||plugin.equals(owner))){
                if(plugin.equals("Unknown")){plugin=owner;confidence="Unique plugin class in stack";}
                frame=f;break;
            }
        }
        if(plugin.equals(getName()))return;
        String type=t!=null?t.getClass().getSimpleName():e.getLevel().name();
        // Keep unknown warnings out; unknown errors remain visible, never falsely assigned.
        if(plugin.equals("Unknown")&&t==null&&!e.getLevel().isMoreSpecificThan(Level.ERROR))return;
        String location=frame!=null?frame.toString():(t!=null&&t.getStackTrace().length>0?t.getStackTrace()[0].toString():"No stack trace");
        String message=safe(t!=null?t.getMessage():raw);
        if(t!=null&&frame==null&&!plugin.equals("Unknown"))confidence+="; frame not verified as plugin-owned";
        // Distinguish no-stack warning families without storing arbitrary user content as a key.
        if(t==null)location+=" / "+Integer.toHexString(message.hashCode());
        record(plugin,type,safe(location),message,advice(type,message),confidence);
    }
    static String advice(String type,String message){
        String s=(type+" "+message).toLowerCase(Locale.ROOT);
        if(s.contains("unsupportedclassversion"))return "Check the plugin's required Java version against java -version.";
        if(s.contains("nosuchmethod")||s.contains("nosuchfield")||s.contains("abstractmethod"))return "Check server/API and dependency versions; this may be a binary compatibility issue.";
        if(s.contains("classnotfound")||s.contains("noclassdeffound")||s.contains("unknowndependency"))return "Check required dependencies and supported versions.";
        if(s.contains("sql")||s.contains("connection refused")||s.contains("communications link"))return "Check database availability, credentials and network configuration; never share credentials.";
        if(s.contains("yaml")||s.contains("invalidconfiguration"))return "Validate YAML indentation, quoting and expected keys.";
        if(s.contains("nullpointer"))return "Inspect the indicated frame and its inputs; ask the plugin author if the cause is unclear.";
        if(s.contains("outofmemory"))return "Investigate heap usage and memory allocation; the allocation site may not be the cause.";
        if(s.contains("permission")||s.contains("accessdenied"))return "Check required permissions and file ownership.";
        return "Review the message and indicated frame; check the plugin documentation and report reproducible errors to the author.";
    }
    private synchronized void record(String plugin,String type,String location,String message,String advice,String confidence){
        if(closed)return;
        Instant now=Instant.now();Issue issue=new Issue(plugin,type,location,safe(message),advice,confidence,1,now,now);
        String key=issue.key();Issue prior=issues.remove(key);
        if(prior!=null)issue=prior.bump(issue);
        issues.put(key,issue);dirty=true;
        while(issues.size()>settings.max)issues.remove(issues.keySet().iterator().next());
        long current=System.currentTimeMillis();
        if(current-alertTimes.getOrDefault(key,0L)>=settings.cooldown*1000L){
            alertTimes.remove(key);alertTimes.put(key,current);
            while(alertTimes.size()>settings.max*2)alertTimes.remove(alertTimes.keySet().iterator().next());
            if(alerts.size()<100)alerts.offer(issue);
        }
    }
    private synchronized List<Issue> history(){
        Instant cutoff=Instant.now().minus(Duration.ofDays(retentionDays));
        if(issues.values().removeIf(i->i.last.isBefore(cutoff)))dirty=true;
        while(issues.size()>settings.max){issues.remove(issues.keySet().iterator().next());dirty=true;}
        List<Issue> result=new ArrayList<>(issues.values());Collections.reverse(result);return result;
    }
    private void periodicSave(){
        if(closed||store==null||System.currentTimeMillis()-lastSave<saveSeconds*1000L)return;
        lastSave=System.currentTimeMillis();
        List<Issue> data;
        synchronized(this){data=history();if(!dirty)return;dirty=false;}
        try{synchronized(store){if(!closed)store.write(data);}}catch(IOException ex){dirty=true;getLogger().warning("History autosave failed: "+ex.getClass().getSimpleName());}
    }
    private void scheduleMaintenance(){
        if(autoScanTask!=null)autoScanTask.cancel();
        if(autoReportTask!=null)autoReportTask.cancel();
        int scan=getConfig().getInt("scan.automatic-minutes",15),report=getConfig().getInt("reports.automatic-minutes",60);
        if(scan>0){long ticks=1200L*clamp(scan,1,1440);autoScanTask=getServer().getScheduler().runTaskTimer(this,this::scanFiles,ticks,ticks);}
        if(report>0){long ticks=1200L*clamp(report,1,1440);autoReportTask=getServer().getScheduler().runTaskTimer(this,()->report(null),ticks,ticks);}
    }
    static String severity(Issue i){
        String t=i.type.toLowerCase(Locale.ROOT);
        if(t.contains("outofmemory")||t.contains("java version")||t.contains("missing required")||t.contains("disabled plugin")||t.contains("low disk"))return "CRITICAL";
        if(t.contains("exception")||t.contains("error")||t.contains("invalid")||t.contains("unreadable")||t.contains("stall"))return "ERROR";
        return "WARNING";
    }
    private void startDashboard(){
        if(dashboard!=null){dashboard.close();dashboard=null;}
        if(!getConfig().getBoolean("dashboard.enabled",false))return;
        int port=clamp(getConfig().getInt("dashboard.port",8765),1024,65535);
        try{dashboard=new Dashboard(port,getDataFolder().toPath(),this::dashboardPage);getLogger().info("Local dashboard: http://127.0.0.1:"+port+" (admin; password in dashboard-password.txt)");}
        catch(Exception|LinkageError ex){getLogger().warning("Dashboard unavailable: "+ex.getClass().getSimpleName());}
    }
    private void startProfiling(){if(profilingTask!=null)profilingTask.cancel(false);profilingTask=sampler.scheduleWithFixedDelay(this::sampleTick,profileMs,profileMs,TimeUnit.MILLISECONDS);}
    private void sampleTick(){
        if(closed)return;
        try{
            if(profileEnabled){
                String owner=null;
                for(StackTraceElement f:serverThread.getStackTrace()){
                    String found=owners.get(f.getClassName());
                    if(found!=null&&!found.equals(getName())){owner=found;break;}
                }
                synchronized(profileCounts){
                    observedSamples++;
                    if(owner!=null)profileCounts.merge(owner,1L,Long::sum);
                }
            }
            if(System.nanoTime()-heartbeat>=settings.stall*1_000_000L)sampleStall();
        }catch(RuntimeException ignored){}
    }
    private void publishProfile(){
        synchronized(profileCounts){
            long total=observedSamples;
            profileSummary="Main-thread samples: "+total+" (not CPU share or causal proof)";
            profileView=profileCounts.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed()).limit(25)
                .map(e->String.format(Locale.ROOT,"%s: %d / %d samples (%.1f%%)",e.getKey(),e.getValue(),total,total==0?0:100.0*e.getValue()/total)).toList();
        }
    }
    private long lastStallSample=0;
    private void sampleStall(){
        long now=System.nanoTime();if(now-lastStallSample<1_000_000_000L)return;lastStallSample=now;
        if(closed)return;
        long ms=(System.nanoTime()-heartbeat)/1_000_000;
        if(ms<settings.stall)return;
        for(StackTraceElement f:serverThread.getStackTrace()){
            String owner=owners.get(f.getClassName());
            if(owner!=null&&!owner.equals(getName())){
                record(owner,"Main-thread stall sample",f.toString(),"Tick heartbeat delayed "+ms+" ms; plugin observed on server thread.","Investigate repeated samples with a profiler (e.g. spark). A sample is not proof of root cause.","Sample, not causal proof");return;
            }
        }
    }
    private void collect(){
        Runtime r=Runtime.getRuntime();long used=r.totalMemory()-r.freeMemory(),max=r.maxMemory();
        double hp=100.0*used/max,tps=getServer().getTPS()[0],mspt=getServer().getAverageTickTime();
        File disk=getDataFolder();long total=disk.getTotalSpace(),free=disk.getUsableSpace();
        double dp=total>0?100.0*free/total:-1;
        double cpu=-1;var bean=ManagementFactory.getOperatingSystemMXBean();
        if(bean instanceof com.sun.management.OperatingSystemMXBean os)cpu=os.getProcessCpuLoad()*100;
        String headline=String.format(Locale.ROOT,"TPS %.2f | MSPT %.2f | Heap %.0f%%",tps,mspt,hp);
        List<String> lines=new ArrayList<>();
        lines.add(headline);lines.add(String.format(Locale.ROOT,"Heap %d/%d MiB | JVM CPU %s | Disk free %s",used/1048576,max/1048576,cpu<0?"n/a":String.format(Locale.ROOT,"%.1f%%",cpu),dp<0?"n/a":String.format(Locale.ROOT,"%.1f%%",dp)));
        lines.add("Log events skipped by overload protection: "+droppedLogs.get());
        lines.add("Players: "+getServer().getOnlinePlayers().size()+" | Plugins: "+pluginNames.size()+" | Java: "+System.getProperty("java.version"));
        for(World w:getServer().getWorlds()){
            int chunks=w.getLoadedChunks().length;
            lines.add("World "+w.getName()+": "+chunks+" loaded chunks, "+w.getEntityCount()+" entities");
            if(chunks>=settings.chunks)record("Server","Loaded chunks",w.getName(),chunks+" loaded chunks","Review view distance, chunk tickets and player distribution.","Measured");
        }
        if(tps<settings.tps||mspt>settings.mspt)record("Server","Performance","TPS/MSPT",headline,"Use a profiler to find expensive tasks; TPS alone does not identify a plugin.","Measured");
        if(hp>=settings.heap)record("Server","Heap pressure","JVM",headline,"Review memory trend and profiler before increasing RAM.","Measured");
        if(dp>=0&&dp<settings.disk)record("Server","Low disk space","Plugin filesystem",String.format(Locale.ROOT,"%.1f%% free",dp),"Review backups, logs and available storage.","Measured");
        snapshot=new Snapshot(headline,List.copyOf(lines));
        trend.addLast(new Metric(System.currentTimeMillis(),tps,mspt,hp,cpu,dp));
        while(trend.size()>120)trend.removeFirst();trendView=List.copyOf(trend);
        publishProfile();
        for(Player p:getServer().getOnlinePlayers())if(monitoring.containsKey(p.getUniqueId())&&p.hasPermission("faildoctor.admin"))p.sendMessage(P+headline);
        monitoring.keySet().removeIf(id->getServer().getPlayer(id)==null);
    }
    private void scanFiles(){
        if(!scanBusy.compareAndSet(false,true))return;
        Set<String> available=pluginNames.stream().map(s->s.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        for(Plugin p:getServer().getPluginManager().getPlugins())for(String alias:p.getDescription().getProvides())available.add(alias.toLowerCase(Locale.ROOT));
        Map<String,List<String>> commands=new TreeMap<>();
        List<Map.Entry<String,Path>> configs=new ArrayList<>();
        for(Plugin p:getServer().getPluginManager().getPlugins()){
            if(!p.isEnabled())record(p.getName(),"Disabled plugin","Plugin manager","Plugin is not enabled.","Check startup errors and dependencies.","Measured");
            Map<String,Map<String,Object>> cmds=p.getDescription().getCommands();
            if(cmds!=null)for(String cmd:cmds.keySet())commands.computeIfAbsent(cmd.toLowerCase(Locale.ROOT),k->new ArrayList<>()).add(p.getName());
            configs.add(Map.entry(p.getName(),p.getDataFolder().toPath().resolve("config.yml")));
        }
        for(var entry:commands.entrySet())if(entry.getValue().size()>1)record("Server","Command overlap",entry.getKey(),String.join(", ",entry.getValue()),"Check command ownership and use namespaced commands. Duplicate declarations may be intentional.","Declared overlap");
        Path plugins=getDataFolder().toPath().getParent();
        if(!submit(()->{
            try {
            try(var stream=Files.list(plugins)){
                for(Path jar:stream.filter(p->p.toString().endsWith(".jar")).limit(2000).toList()){
                    try(JarFile jf=new JarFile(jar.toFile())){
                        var en=jf.getJarEntry("plugin.yml");
                        if(en==null||en.getSize()>262144)continue;
                        PluginDescriptionFile desc;
                        try(InputStream in=jf.getInputStream(en)){desc=new PluginDescriptionFile(in);}
                        var mainEntry=jf.getJarEntry(desc.getMain().replace('.','/')+".class");
                        if(mainEntry!=null)try(DataInputStream classIn=new DataInputStream(jf.getInputStream(mainEntry))){
                            if(classIn.readInt()==0xCAFEBABE){classIn.readUnsignedShort();int major=classIn.readUnsignedShort();int running=Runtime.version().feature()+44;
                                if(major>running)record(desc.getName(),"Java version mismatch",desc.getMain(),"Main class requires Java "+(major-44)+"; running Java "+Runtime.version().feature(),"Use a plugin build compatible with the installed Java version.","Class file header");}
                        }
                        for(String dep:desc.getDepend())if(!available.contains(dep.toLowerCase(Locale.ROOT)))record(desc.getName(),"Missing required dependency",dep,"Dependency not found among loaded plugin names.","Install a compatible dependency or verify provided aliases.","Descriptor check; aliases may satisfy");
                    }catch(Exception ex){record(jar.getFileName().toString(),"Unreadable plugin descriptor","plugin.yml",ex.getClass().getSimpleName(),"Check JAR integrity and descriptor syntax.","Descriptor check");}
                }
            }catch(IOException ignored){}
            for(var entry:configs)try{
                Path path=entry.getValue();if(!Files.isRegularFile(path)||Files.size(path)>1048576)continue;
                YamlConfiguration yaml=new YamlConfiguration();yaml.load(path.toFile());
            }catch(Exception ex){record(entry.getKey(),"Invalid or unreadable YAML","config.yml",ex.getClass().getSimpleName(),"Check YAML syntax and file access. Values are not included.","File parse check");}
            }finally{scanBusy.set(false);}
        }))scanBusy.set(false);
    }
    private void dispatch(){
        for(int i=0;i<5;i++){
            Issue issue=alerts.poll();if(issue==null)break;
            String line=issue.plugin+" | "+issue.type+" | "+issue.location;
            if(settings.chat)for(Player p:getServer().getOnlinePlayers())if(p.hasPermission("faildoctor.alert"))p.sendMessage(P+"§e"+line+" §7(/fd errors)");
            URI hook=settings.webhook;
            if(hook!=null)try{discordWorker.execute(()->sendDiscord(hook,line));}catch(RejectedExecutionException ignored){}
        }
    }
    private void sendDiscord(URI hook,String line){
        try {
            // Fixed destination, no user message, stack trace or configuration values sent.
            String s=safe(line).replace("\\","\\\\").replace("\"","\\\"");
            String body="{\"content\":\"FailDoctor: "+s+"\",\"allowed_mentions\":{\"parse\":[]}}";
            HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
            HttpRequest req=HttpRequest.newBuilder(hook).timeout(Duration.ofSeconds(8)).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
            int status=client.send(req,HttpResponse.BodyHandlers.discarding()).statusCode();
            if(status<200||status>=300)getLogger().warning("Discord alert failed (HTTP "+status+").");
        }catch(Exception e){getLogger().warning("Discord alert delivery failed: "+e.getClass().getSimpleName());}
    }
    private static String czechAdvice(Issue i){
        String type=(i.type+" "+i.message).toLowerCase(Locale.ROOT);
        if(type.contains("unsupportedclassversion")||type.contains("java version"))return "Ověř požadovanou verzi Javy a verzi sestavení pluginu.";
        if(type.contains("nosuchmethod")||type.contains("nosuchfield")||type.contains("abstractmethod"))return "Ověř kompatibilitu verzí serveru, API a závislostí.";
        if(type.contains("classnotfound")||type.contains("noclassdeffound")||type.contains("missing required"))return "Ověř požadované závislosti a jejich podporované verze.";
        if(type.contains("sql")||type.contains("connection refused"))return "Ověř dostupnost databáze, síť a přihlašovací údaje. Nesdílej hesla.";
        if(type.contains("yaml")||type.contains("invalidconfiguration"))return "Zkontroluj odsazení YAML, uvozovky a správné názvy klíčů.";
        if(type.contains("nullpointer"))return "Zkontroluj uvedený řádek a vstupní hodnoty. Pokud příčina není jasná, kontaktuj autora pluginu.";
        if(type.contains("outofmemory")||type.contains("heap"))return "Prověř vývoj obsazení paměti pomocí profileru; nepřidávej RAM naslepo.";
        if(type.contains("disk"))return "Zkontroluj velikost záloh, logů a volné místo na disku.";
        if(type.contains("stall")||type.contains("performance"))return "Ověř opakované vzorky profilerem, například spark. Vzorek není důkaz příčiny.";
        if(type.contains("disabled plugin"))return "Zkontroluj chyby při startu a požadované závislosti.";
        if(type.contains("permission")||type.contains("accessdenied"))return "Zkontroluj potřebná oprávnění a vlastníka souboru.";
        return "Zkontroluj uvedenou zprávu a místo chyby. Ověř dokumentaci pluginu, případně předej reprodukovatelnou chybu autorovi.";
    }
    private void detail(CommandSender sender,Issue i){
        sender.sendMessage(P+"§e["+severity(i)+"] "+i.plugin+" §7| "+i.type+" (x"+i.count+")");
        sender.sendMessage("§7"+tr("Evidence: ","Důkaz: ")+i.confidence);
        sender.sendMessage("§f"+i.location);
        sender.sendMessage("§7"+i.message);
        sender.sendMessage("§a"+(cs?czechAdvice(i):i.advice));
        sender.sendMessage("§7"+i.last);
    }
    private void list(CommandSender sender,String filter,int page){
        List<Issue> rows=history().stream().filter(i->filter.isBlank()||i.plugin.equalsIgnoreCase(filter)).toList();
        if(rows.isEmpty()){sender.sendMessage(P+tr("No recorded issues for this selection.","Pro tento výběr nejsou zaznamenané problémy."));return;}
        int pages=(rows.size()+4)/5;page=Math.max(1,Math.min(page,pages));
        sender.sendMessage(P+tr("Issues ","Problémy ")+page+"/"+pages);
        for(Issue i:rows.subList((page-1)*5,Math.min(page*5,rows.size())))detail(sender,i);
    }
    private void report(CommandSender sender){
        List<Issue> data=history();Snapshot metrics=snapshot;
        String version=getServer().getVersion();
        if(!submit(()->{
            try{
                Path dir=getDataFolder().toPath().resolve("reports");Files.createDirectories(dir);
                Path file=dir.resolve("report-"+Instant.now().toEpochMilli()+"-"+UUID.randomUUID().toString().substring(0,8)+".txt");
                List<String> out=new ArrayList<>();out.add("FailDoctor 2.0.0 | "+Instant.now());out.add("Server: "+version);out.addAll(metrics.lines);
                out.add("Log capture: "+(appender!=null));out.add(profileSummary);out.addAll(profileView);out.add("Retained issues (including past sessions); heuristic advice is not proof.");
                for(Issue i:data){out.add("");out.add(severity(i)+" | "+i.plugin+" | "+i.type+" | count="+i.count+" | "+i.confidence);out.add(i.location);out.add(i.message);out.add(i.advice);out.add("First: "+i.first+" Last: "+i.last);}
                Files.write(file,out,StandardCharsets.UTF_8,StandardOpenOption.CREATE_NEW);
                try(var paths=Files.list(dir)){
                    List<Path> reports=paths.filter(f->f.getFileName().toString().matches("report-[0-9]+-[a-f0-9]{8}\\.txt")).sorted(Comparator.reverseOrder()).toList();
                    for(int i=maxReports;i<reports.size();i++)Files.deleteIfExists(reports.get(i));
                }
                if(sender!=null&&!closed)getServer().getScheduler().runTask(this,()->sender.sendMessage(P+"§aReport: plugins/FailDoctor/reports/"+file.getFileName()));
            }catch(Exception ex){if(sender!=null&&!closed)getServer().getScheduler().runTask(this,()->sender.sendMessage(P+"§cReport failed: "+ex.getClass().getSimpleName()));else getLogger().warning("Automatic report failed: "+ex.getClass().getSimpleName());}
        })&&sender!=null)sender.sendMessage(P+"§cReport queue busy; try again.");
    }
    private String dashboardPage(){
        return DashboardPage.render(snapshot,history(),trendView,profileSummary,profileView,pluginView,cs);
    }
    private static final class DoctorMenu implements InventoryHolder {
        Inventory inventory; final List<Issue> items; final int page; final String filter;
        DoctorMenu(List<Issue> items,int page,String filter){this.items=items;this.page=page;this.filter=filter;}
        @Override public Inventory getInventory(){return inventory;}
    }
    private ItemStack item(Material m,String name,List<String> lore){
        ItemStack it=new ItemStack(m);ItemMeta meta=it.getItemMeta();meta.setDisplayName(name);meta.setLore(lore);it.setItemMeta(meta);return it;
    }
    private void gui(Player p,int page){gui(p,page,"ALL");}
    private void gui(Player p,int page,String filter){
        List<Issue> data=history().stream().filter(i->filter.equals("ALL")||severity(i).equals(filter)).toList();int max=Math.max(0,(data.size()-1)/45);page=Math.max(0,Math.min(page,max));
        DoctorMenu menu=new DoctorMenu(data,page,filter);Inventory inv=Bukkit.createInventory(menu,54,"§5FailDoctor §8| "+(page+1)+"/"+(max+1));menu.inventory=inv;
        for(int j=0;j<45&&page*45+j<data.size();j++){
            Issue i=data.get(page*45+j);
            inv.setItem(j,item(severity(i).equals("CRITICAL")?Material.REDSTONE_BLOCK:severity(i).equals("ERROR")?Material.REDSTONE:Material.PAPER,"§e"+i.plugin+" §7x"+i.count,List.of("§f"+i.type,"§7"+severity(i)+" • "+i.confidence,"§7"+tr("Click for details","Klikni pro detail"))));
        }
        inv.setItem(45,item(Material.ARROW,"§d"+tr("Previous","Předchozí"),List.of()));
        inv.setItem(46,item(Material.BOOK,"§d"+tr("All issues","Všechny problémy"),List.of("§7"+(filter.equals("ALL")?"✓":""))));
        inv.setItem(47,item(Material.REDSTONE_BLOCK,"§c"+tr("Critical","Kritické"),List.of("§7"+(filter.equals("CRITICAL")?"✓":""))));
        inv.setItem(48,item(Material.REDSTONE,"§c"+tr("Errors","Chyby"),List.of("§7"+(filter.equals("ERROR")?"✓":""))));
        inv.setItem(50,item(Material.PAPER,"§e"+tr("Warnings","Varování"),List.of("§7"+(filter.equals("WARNING")?"✓":""))));
        inv.setItem(51,item(Material.CLOCK,"§d"+tr("Profiler","Vzorkování"),List.of("§7"+profileSummary)));
        inv.setItem(52,item(Material.WRITABLE_BOOK,"§d"+tr("Export report","Export reportu"),List.of()));
        inv.setItem(49,item(Material.COMPASS,"§d"+tr("Server health","Stav serveru"),List.of("§7"+snapshot.headline,"§7"+tr("Click to refresh","Klikni pro aktualizaci"))));
        inv.setItem(53,item(Material.ARROW,"§d"+tr("Next","Další"),List.of()));p.openInventory(inv);
    }
    @EventHandler public void click(InventoryClickEvent e){
        if(!(e.getView().getTopInventory().getHolder() instanceof DoctorMenu menu))return;
        e.setCancelled(true);if(!(e.getWhoClicked() instanceof Player p)||!p.hasPermission("faildoctor.admin"))return;
        int slot=e.getRawSlot();
        if(slot<0||slot>=54)return;
        if(slot==45||slot==49||slot==53){int next=menu.page+(slot==45?-1:slot==53?1:0);getServer().getScheduler().runTask(this,()->{if(p.isOnline()&&p.hasPermission("faildoctor.admin"))gui(p,next,menu.filter);});}
        else if(slot==46||slot==47||slot==48||slot==50){
            String filter=switch(slot){case 47->"CRITICAL";case 48->"ERROR";case 50->"WARNING";default->"ALL";};
            getServer().getScheduler().runTask(this,()->{if(p.isOnline()&&p.hasPermission("faildoctor.admin"))gui(p,0,filter);});
        }else if(slot==51){p.sendMessage(P+profileSummary);profileView.forEach(p::sendMessage);}
        else if(slot==52){report(p);}
        else if(slot<45&&menu.page*45+slot<menu.items.size()){Issue issue=menu.items.get(menu.page*45+slot);getServer().getScheduler().runTask(this,()->{if(p.isOnline()&&p.hasPermission("faildoctor.admin")){p.closeInventory();detail(p,issue);}});}
    }
    @EventHandler public void drag(InventoryDragEvent e){if(e.getView().getTopInventory().getHolder() instanceof DoctorMenu)e.setCancelled(true);}
    @Override public boolean onCommand(CommandSender sender,Command cmd,String label,String[] args){
        if(!sender.hasPermission("faildoctor.admin"))return true;
        String sub=args.length==0?"help":args[0].toLowerCase(Locale.ROOT);
        switch(sub){
            case "scan" -> {collect();index();scanFiles();sender.sendMessage(P+tr("Scan queued; file checks run in background.","Kontrola spuštěna; kontrola souborů probíhá na pozadí."));for(String s:snapshot.lines)sender.sendMessage("§7"+s);sender.sendMessage(P+"Log capture: "+(appender!=null)+" | Issues: "+history().size());}
            case "errors" -> {int page=1;if(args.length>1)try{page=Integer.parseInt(args[1]);}catch(NumberFormatException ignored){}list(sender,"",page);}
            case "check" -> {if(args.length<2){sender.sendMessage(P+"/fd check <plugin>");break;}int page=1;if(args.length>2)try{page=Integer.parseInt(args[2]);}catch(NumberFormatException ignored){}list(sender,args[1],page);}
            case "gui" -> {if(sender instanceof Player p)gui(p,0);else sender.sendMessage(P+tr("Players only.","Pouze pro hráče."));}
            case "report" -> report(sender);
            case "monitor" -> {if(sender instanceof Player p){if(monitoring.remove(p.getUniqueId())==null){monitoring.put(p.getUniqueId(),1);sender.sendMessage(P+"Monitor ON");}else sender.sendMessage(P+"Monitor OFF");}else for(String s:snapshot.lines)sender.sendMessage(s);}
            case "profile" -> {sender.sendMessage(P+profileSummary);profileView.forEach(sender::sendMessage);}
            case "plugins" -> pluginView.forEach(sender::sendMessage);
            case "dashboard" -> sender.sendMessage(P+(dashboard==null?"Dashboard disabled. Enable dashboard.enabled in config.yml.":"Local dashboard: http://127.0.0.1:"+getConfig().getInt("dashboard.port",8765)+" (admin; password in dashboard-password.txt)"));
            case "reload" -> {reloadConfig();settings=loadSettings();scheduleMaintenance();startDashboard();startProfiling();monitorTask.cancel();monitorTask=getServer().getScheduler().runTaskTimer(this,this::collect,20,20L*settings.interval);sender.sendMessage(P+"Config reloaded.");}
            default -> sender.sendMessage(P+"/fd scan | errors [page] | check <plugin> | gui | report | monitor | profile | plugins | dashboard | reload");
        }return true;
    }
    @Override public List<String> onTabComplete(CommandSender sender,Command cmd,String alias,String[] args){
        if(!sender.hasPermission("faildoctor.admin"))return List.of();
        Collection<String> options=args.length==1?List.of("scan","errors","check","gui","report","monitor","profile","plugins","dashboard","reload"):args.length==2&&args[0].equalsIgnoreCase("check")?pluginNames:List.of();
        String prefix=args[args.length-1].toLowerCase(Locale.ROOT);return options.stream().filter(s->s.toLowerCase(Locale.ROOT).startsWith(prefix)).sorted().toList();
    }
}
