# Queue simulation tests

Runs the app's real queue code on a desktop JVM, with fake engines, files and
network, so the scheduling and persistence can be checked without a phone:

```
cd tests/queue-sim
gradle run                 # everything, about three minutes
gradle run --args=Kill     # only tests whose name contains "Kill"
```

What it covers: five files with the first readable before the last starts;
killing the app mid-batch and mid-file and resuming from the last saved part
with nothing redone; rate limits and dropped connections; the offline
fallback; cancel, retry and reorder; duplicate detection; atomic writes; the
resampler and silence trimming; the Groq client against a local server;
the crash-safe recording file (ADTS frames, trimming a cut-off end); a
recording interrupted by the app being killed, recovered and transcribed;
automatic retry of a failed file and Retry by hand; analysis running after
naming, and waiting without a key; the analysis requests (one for a short
lesson, parts then a summary for a long one, saved parts not asked for
again); the export in Markdown, text and Word (order, headers, counts, a
valid .docx); and a before/after timing comparison under the free plan's
limits.
