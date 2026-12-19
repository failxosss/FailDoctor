# FailDoctor 2.0.0
**Author:** Failxos  
Read-only server diagnostics for Minecraft Paper/Purpur 1.21.x, Java 21.

## Instalace / Install
1. Stop your Minecraft server. Remove older FailDoctor JARs from plugins/ (keep the data folder).
2. Copy the new release JAR into plugins/ and start the server.
3. Run /fd scan from console or as an operator, then /fd gui or /fd errors.
4. Configure plugins/FailDoctor/config.yml. Version 2 automatically merges missing default keys into an existing config. Existing settings are preserved.
5. For Czech, set language: cs and run /fd reload. Menu and key command text / advice are localized; raw logs, technical terms, report data and some diagnostics stay in English.

## Commands
| Command | Action |
|---|---|
| /fd scan | Health snapshot + asynchronous descriptor/config checks |
| /fd errors [page] | Issues, most recently observed first |
| /fd check <plugin> [page] | Issues associated with that exact plugin |
| /fd gui | Paginated issue list with severity filters; click for details, profile and report |
| /fd profile | Main-thread plugin class observations |
| /fd plugins | Loaded plugin names, versions and enabled state |
| /fd monitor | Toggle periodic chat health summary; console shows current values |
| /fd report | Export UTF-8 diagnostic report |
| /fd dashboard | Local dashboard status |
| /fd reload | Reload settings without restarting |

Permissions: faildoctor.admin (all commands), faildoctor.alert (notifications); default OP.

## Features
- WARN/ERROR capture from Log4j after FailDoctor enables, with actual exception type and source frame when available.
- Attribution identifies logger / server-reported plugin or an unambiguous JAR class; not every attribution proves root cause.
- Unattributed errors are shown as Unknown. Repeated signatures aggregate counts, first and last seen.
- Severity classification: critical, error and warning. Historical records are **not** necessarily currently active; repeated scans can repeat the same finding.
- Atomic persistence in history.dat, default saves every 30 seconds if changed, as well as graceful shutdown. Bounded by max-issues and retention-days; unexpected shutdown can lose observations since last save.
- JVM heap/CPU, TPS/MSPT, disk free space, player counts, world loaded chunk counts and entities.
- Main thread sampled at configurable intervals (250 ms default). Only one uniquely attributed plugin frame is credited per sample; counts are not CPU percentages, timings or proof of causation.
- Stall detection based on delayed heartbeat. Reports sampled plugin frame, if present.
- Descriptor checks classic Bukkit plugin.yml JARs, loaded plugin / provided aliases, required dependencies, main class Java bytecode version, overlap in declared commands and YAML parsing of each plugin's default config.yml (up to 1 MiB). No custom schema validation.
- Auto scans and auto reports, report rotation, bounded log intake (200 events/s), bounded alert and async work queues. Intentionally skips excess diagnostic input to protect server.
- Optional Discord notifications with type/plugin/location, no exception message. Webhook delivery isolated from core I/O. No extra plugin dependencies.

## Optional private dashboard
Disabled by default. To enable set:
```yaml
dashboard:
  enabled: true
  port: 8765
```
Run /fd reload. From the server machine open http://127.0.0.1:8765/ in a browser. Login: admin; password: the generated random value in plugins/FailDoctor/dashboard-password.txt. The dashboard binds ONLY to IPv4 loopback, uses local HTTP Basic authentication, and is read-only. It shows recent charts, issue history, plugin observations, world metrics and loaded plugins; auto-refresh is 15 seconds. Do not expose it directly on the public internet. If the host supports secure SSH access, a secure local tunnel may be used. Shared Minecraft hosting without such access may not support viewing this dashboard remotely; in-game commands remain available. Do not share the password file or include it in reports. Dashboard auth and HTML escaping were tested in an isolated server.

## Discord
Set alerts.discord.enabled true, alerts.discord.webhook to your official https://discord.com/api/webhooks/... URL; keep the token private. Disabled by default, only fixed Discord host permitted. Cooldown and bounded queue reduce spam; live Discord delivery was not tested.

## Build
Install JDK 21 with Maven 3.9+, run mvn clean package. POM targets Paper API 1.21.1; the included release was compiled locally against Purpur 1.21.11 API and tested on that exact server. Code is unobfuscated. See tests/ for test evidence; fixture code is separate from the production JAR.

## Limitations
No promise of 100% detection, automated repair, precise plugin CPU attribution or every-version compatibility. Some startup messages occur before this plugin can attach. Root cause may need examination by the plugin author. Reports can include sensitive log message fragments despite basic best-effort redaction; review before sharing. Not a replacement for a full profiler. No real-player GUI interaction, live Discord endpoint, sustained multi-player stress test or other server builds verified. Folia, proxy and Spigot-only compatibility are not claimed.

## GitHub Actions
The ZIP includes `.github/workflows/build.yml`. Extract the ZIP and commit its contents (including the hidden `.github` directory) at the repository root next to `pom.xml`. GitHub Actions builds with Java 21 and Maven on push, pull request or manual workflow dispatch. Open **Actions → Build FailDoctor → your successful run → Artifacts → FailDoctor-JAR**. Unzip the downloaded artifact to obtain the JAR. If the repository already contains this source tree, adding the workflow at exactly `.github/workflows/build.yml` is sufficient. The workflow is not a release publisher and needs no write token. GitHub-hosted CI itself has not yet been executed for this package.
