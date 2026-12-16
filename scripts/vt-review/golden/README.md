# Terminal behavior fixtures

Read each UTF-8 TSV with Rust `include_str!`, skip the header and split lines on tabs.
Integers are decimal unless marked hex. Hex byte strings use lowercase, `-` means
no result and `_` means zero bytes. Every case starts with a fresh terminal.
The fixtures contain synthetic data only. No Android or JVM code is needed to read them.

* `inputs.tsv` contains four matrices. Columns after the parameters are indexed from zero.
  * `key` takes Android KeyEvent ID, symbolic name and mode mask (1 cursor application, 2 keypad
    application). The 16 results use bits 1 NumLock, 2 Shift, 4 Ctrl, 8 Alt.
    Shift+PageUp/PageDown are local (including combinations with other modifiers).
    The system Back key is marked platform. Neither submits bytes. System keys,
    Fn, language switch, dead-key composition and ACTION_MULTIPLE are dispatched
    before this matrix. A missing result lets the host continue character processing.
  * `char` takes a Unicode scalar after dead-key composition. Its eight results
    use 1 Ctrl, 2 Alt, 4 physical source. This includes UTF-8 submission.
  * `mouse` takes tracking mode (0, 1000, 1002, 1003), SGR (0/1), x and y on a
    240×240 grid. Results are press then release for buttons 0, 32, 64 and 65,
    before gesture routing. Coordinates start at one and are clamped before encoding.
  * `paste` takes UTF-8 hex. Results use bracketed mode off then on.
* `extra.tsv` takes a key and cursor application flag. Each header names the
  Ctrl/Alt/Shift state before and after consumption (0 off, 1 once, 2 locked).
  Chars and macros carry UTF-8 hex. Combo steps are comma separated, with
  optional C- or S- prefixes. An unmodified single step inherits modifiers.
* `events.tsv` uses 16×4 cells, 8×16 pixels, 2000 total rows. Fields are case,
  primary-only flag, input hex, scroll-input generation delta, ordered events and final state.
  Final state lists 1, 66, 1004, 1007, 2004, 5, 25, alternate screen, 6, 7,
  69, effective mouse mode and effective mouse format (0 for default).
  Mode IDs are DEC numbers (Java aliases 1003 to 1002). Saves and restores record the
  action even when the bit remains unchanged. Screen 0 is primary. A reset is
  atomic and produces a palette invalidation. Color callbacks list changed
  index=ARGB hex pairs, possibly none. Directory fields are screen, zero-based
  row, column, cumulative scroll shift at receipt and URI hex. Titles and replies
  carry hex. Directory samples stay below the history cap.
* `links.tsv` records input for a 32×4 grid and the Java first-row label.
  The final two columns specify expected link state and target at (0,0).
  Java has no link metadata. These are separate target expectations. A complete
  URI still requires action-policy checks. An unavailable target must never
  inherit the previous URI or launch the visible label.

Run `python3 scripts/vt-review/golden/freeze.py` to compare against the original
encoders with the project JDK, Android SDK and local Gradle compiler cache.
The generator reads the original Java and Kotlin sources from freeze point
`ee4f3f8` (required locally) and checks all four TSVs and the symbol table.
Only `--write` replaces fixtures. The comparison below also replays `inputs.tsv`
through the current LegacyEngine, including all 824 `encodeUnbound` results.

`bash scripts/vt-review/golden/compare.sh` runs the production build, reusing
verified artifacts when current. Prepare the locked inputs as described in
[CONTRIBUTING](../../../CONTRIBUTING.md). The Rust test reads the production
`apply_mutation` stream with whole, bytewise and 32 deterministic chunkings.
It checks contiguous sequence numbers, each event and generation delta, and
the final frame sequence and input generation. The production observer records
executed operations, including operations within one CSI
or OSC. The observer samples the executed state, including the mouse encoder's
event and format enums. Reset emits one invalidation. Colors are diffs of
actual snapshots, including empty invalidations. The comparison fails on any
difference outside the exact cases in observe.rs, or if any case did not run.

Accepted xterm differences, per XTerm Control Sequences (DECSET, DECRST,
Mouse Tracking, OSC 104) and xterm charproc.c ReallyReset and mouse dispatch:

- Java ignores DECSET 9. X10 reports only ordinary button presses without
  modifier bits. It suppresses motion, release and wheel reports, including
  under extended coordinate formats. Smart and wheel gestures do nothing.
  See xterm button.c rev 1.686 (SendMousePosition, EditorButton, EmitButtonCode),
  charproc.c rev 1.2157 (Btn4Down/Btn5Down) and scrollbar.c rev 1.225
  (AmountToScroll). The X10 cases are covered separately by Rust tests.
- 1002 and 1003 select distinct motion modes. Resetting 1000 stops tracking
  even after enabling 1002. Mouse encodings 1005 and 1015 affect the format.
- RIS returns to primary. DECSTR resets application keys, margins, origin,
  wrap and visibility while preserving tracking, format, focus, alternate
  scroll, bracketed paste and reverse video. Reset invalidates gestures once.
- 12 and 2026 are display-only and omitted from the input event stream.
  Repeated color writes and argument-free OSC 104 retain their callbacks.

The same command runs the input and extra-key matrices, OSC 8 targets,
lifecycle, VTF1 reader and differential tests in an isolated target directory.
Set `MOKE_VT_BENCH=1` for five alternating pairs of release
measurements. For the optional renderer comparison, set `MOKE_VT_REPLAY` to
an absolute directory containing `palette`, `java.dump` and `traces/` from the
existing host replay. The comparison reads the box-drawing table from the same
freeze point via `freeze.py --cell-glyph` and generates a symbol list with the project
JDK. To reuse an existing list, set `GOLDEN_SYMBOLS` to its path. Use one decimal
scalar value per line, including values ≥128 for which `Character.getType` is
PRIVATE_USE, MATH_SYMBOL, CURRENCY_SYMBOL, MODIFIER_SYMBOL or OTHER_SYMBOL.
The reference reader evaluates the Java dump independently of the producer.
Keep all captured input and dumps outside the checkout.

To verify the checked-in borrow table, run from the repository root:

```sh
python3 scripts/vt-review/golden/symbols.py | cmp - core/crates/moke-vt/src/engine/symbols.rs
```
