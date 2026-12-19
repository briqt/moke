# Renderer comparison

Record and compare ordered Canvas calls across two revisions. Use the project JDK, Android SDK, verified core artifacts and an external directory of synthetic traces. Transcripts contain text. Keep them outside version control.

```bash
export TRACES=/path/to/synthetic/traces
export RENDER_WORK="$(mktemp -d)"
export EXTENDED=true
./gradlew --offline :app:compileDebugKotlin
bash terminal-view/renderer-check/run.sh freeze
# After rebuilding the core and debug Kotlin classes for the candidate:
bash terminal-view/renderer-check/run.sh compare
```

Both runs load the native engine, generated bindings and application glyph painter. A run builds the engine's frame example with the locked Rust toolchain; the example draws each terminal and the host renders its frames. The host substitutes deterministic text metrics and records drawing commands at the origin. Comparison is byte-for-byte. Pixel coverage and frame timing require separate tests.
