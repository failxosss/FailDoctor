# Acceptance tests
Environment: Purpur 1.21.11, Java 21. Three isolated local starts, running the same release JAR.

| Check | Result |
|---|---|
| Startup and log appender | PASS |
| Real scheduled-task exception, correct owner, Probe.java:6 | PASS |
| Repeated errors aggregated, count=2 | PASS |
| Invalid YAML detected in DoctorProbe/config.yml | PASS |
| Manual command scan/check/profile/report | PASS |
| Dashboard with missing or incorrect credentials: HTTP 401 | PASS |
| Dashboard authenticated: HTTP 200 | PASS |
| Malicious-looking synthetic HTML string escaped in dashboard | PASS |
| Restart with DoctorProbe removed still shows its original history | PASS |
| SlowProbe test stall recorded with source frame | PASS |
| SlowProbe main thread sampling observations | PASS |
| 240 repeated warnings, 200 processed and 40 skipped by overload limit | PASS |
| Config migration from original defaults, dashboard stays off | PASS |
| /fd reload | PASS |
| Scheduled report after 1200 ticks at accelerated 100 TPS; rotation to one file | PASS |
| Shutdown | PASS |

The test reports are snapshots from the isolated server. dashboard-test.html is a static test response; it contains synthetic messages, no credentials. Fixtures are intentionally faulty, for isolated tests only, and not included in production JAR. Local server reported unrelated external authentication DNS errors due to network restrictions and world-generator warnings.

Not validated: real-player GUI interactions, live Discord delivery, many simultaneous players, other Minecraft/server versions, long-term memory/performance profiling or web access through a remote host.
