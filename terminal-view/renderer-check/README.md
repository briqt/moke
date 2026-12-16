# Renderer comparison

Run from the repository root with JDK 25, Bash, GNU coreutils and the Android 37.2 SDK. Set `TRACES` to an absolute path containing synthetic replay files. Output includes rendered text, so use only synthetic inputs and keep output outside version control.

```bash
export TRACES=/path/to/synthetic/traces
export RENDER_WORK="$(mktemp -d)"
SOURCE_ROOT=/path/to/pre-interface/checkout bash terminal-view/renderer-check/run.sh freeze
bash terminal-view/renderer-check/run.sh compare
```

The default baseline adapter calls the old renderer. To freeze the current Java engine instead, omit `SOURCE_ROOT` and set `BASE_ADAPTER=current`. Select a candidate by setting `ADAPTER` to a directory containing an `Adapter.java` with the shape of [current/Adapter.java](current/Adapter.java). The comparison uses a separate class loader and output directory for each implementation. Each freeze needs a fresh output directory.

The harness reconstructs the grid for each `show` and `find`, adds targeted style, history, cursor, overlay and graphic frames, then compares the ordered Canvas transcripts byte for byte. Text is recorded as UTF-16 units. The host Paint, path and clip implementations supply deterministic metrics and geometry. They do not rasterize pixels.

After the comparison, both implementations warm up for 200 batches each. Five pairs alternate which runs first. Each measurement draws 200 batches of the same preloaded frames into a counting Canvas, excluding playback, recording I/O and setup. Timings use the monotonic clock and allocation counts come from the drawing thread's ThreadMXBean. Device frame times and hardware rendering require separate measurement.

For a native comparison, first build the core and compile the debug Kotlin classes.
Use a fresh output directory and the same synthetic inputs for both commands.

```bash
./gradlew :app:compileDebugKotlin
export RENDER_WORK="$(mktemp -d)" EXTENDED=true
BASE_ADAPTER=current bash terminal-view/renderer-check/run.sh freeze
ADAPTER=vt bash terminal-view/renderer-check/run.sh compare
```

Omit `EXTENDED` to run the original 65 frames. The extended set includes the previous 78 frames plus a grid-aligned italic letter and overhanging symbol case. The native adapter loads the generated bindings and host library, and compares drawing calls without timing. The two known differences are erased-cell attributes and grapheme clustering with mode 2027. The exception list requires the frame name and exact hashes of both transcripts. Any other difference fails.
