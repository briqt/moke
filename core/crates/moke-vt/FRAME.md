# VTF1 · TerminalEngine and DrawSource

New `VtSession` calls are stubs returning `Unavailable`. The session owns `TerminalEngine`. The app injects one engine before transport start. The view borrows a read-only `DrawSource` for one draw (header, row, cluster, run, overlay and text slices). Use reusable line scratch, no per-cell allocations or FFI. Legacy rows need no serialization.

## Part layout, in order

Packed little-endian. Counts, indices and byte lengths are u32 unless specified. IDs, epochs, generations, revisions, versions, sequence and shift are nonnegative i64 except sessionId. Strings are length-prefixed strict UTF-8. Ranges are half-open.

| Record | Fields |
|---|---|
| Header | ASCII `VTF1`, total bytes, zero-based part, part count, first window row index, part row count, baseId, stamp, metadata, rows |
| Stamp | sessionId string, binding, frameId, alternate u8 (0/1), screenEpoch, layoutEpoch, historyGeneration, shift, textVersion, viewRevision, windowId, firstRow/rowCount/columns/terminalRows i32, fractionQ16 u16 |
| Metadata | last included event sequence, palette version, input generation, encoding revision, history depth i32, cursor row/column i32, shape u8 (block/underline/bar 0–2), flags u8 (bits 0–3 cursor enabled/blink permitted/reverse/mouse tracking), 259 ARGB u32 colors (256–258 foreground/background/cursor) |
| Row | payload bytes (0 reuses row), flags u8 (bits 0–1 wrap/final pad), counts of UTF-16 units, clusters, runs, overlays and links, then those arrays in order |
| Cluster | first column, UTF-16LE start/end units, width u8 (1/2, tail belongs to leader), borrow mask u8 (bits 0–1 cursor hidden/shown), primitive u8 and two u8 arguments. Only the final wrap pad has empty text |
| Run | column start/end, ARGB u32 foreground/background pairs for hidden then shown cursor, flags u8 (bits 0–4 bold/italic/strike/invisible/blink), underline u8 (none/single/double/curly/dotted/dashed 0–5), underline ARGB u32, row-local link i32 (−1 absent) |
| Overlay / link | Overlay kind u8 (selection/match/focus/tap 0–3), column start/end. Link state u8 (0 unavailable, 1 complete followed by target string) |

Active rows start at zero, oldest history at `−history`. Absolute top is `shift + firstRow` per screen generation. Fetch `min(terminalRows + int(fractionQ16 > 0), terminalRows − firstRow)` rows. Translate by `−fractionQ16/65536` lines, clip at bottom and invert for hits.

## Publish and draw

`framePart` starts with pendingId and part zero. Continue by returned frameId and increasing part, repeating stamp, base and metadata. Validate lengths, tags, indices, UTF-16 boundaries, contiguous row/column coverage and cluster-aligned runs before `publishFrame(stamp)` and atomic swap. Limit parts to 256 rows, 65,536 cells and 8 MiB. Split between rows. Cap the assembled window including retained rows at 1,048,576 cells and 64 MiB. Permanent excess returns `Limit`.

Only the last published frameId qualifies as baseId. Zero requests full. Changed binding/session/screen/layout/history generation/shift/window or geometry forces full. Drop stale or corrupt candidates and retry full once, then report failure. Retain one candidate and one published snapshot, with owned rows and original tables, no frame chains. Reuse requires identical text, wrap, padding, resolved colors, links, styles, overlays and both borrow states. Invalidate on palette/reverse changes and resend affected rows including neighbors for cursor or overlay changes.

Rust brightens indexed ink 0–7 and applies fake bold for bold/blink. Swap on `(reverse OR visible block cursor OR selected) XOR inverse`. Selection overrides tap, focus overrides match. Focus skips dim and overrides ink except under selection/block cursor. Other dim ink uses 2/3 intensity. Clear with same-frame background (foreground in reverse), then backgrounds, search, cursor, ink. Invisible suppresses ink and decorations. Initially draw single underlines in ink color. Cursor hits either half of wide clusters. Host selects blink phase.

Only single scalars use `CellGlyph` primitives. IDs and arguments are 0 text, 1 box (packed L/R/U/D two-bit arms, dash count), 2 arc (right/down bits), 3 diagonal (slash/backslash bits), 4 block (top/right/bottom/left 0–3, eighths), 5 quadrant mask (TL/TR/BL/BR), 6 shade (quarter level), 7 powerline (left/outline/rounded bits). Unused arguments are zero. Rust admits single-width non-ASCII symbols/private-use glyphs beside compatible plain spaces without cursor or overlay conflicts. Host measures and scales ink.

## Session calls

- Serialize `applyMutation`, input and publication on the main thread. Deliver events exactly once in sequence despite dropped frames. Directory points carry screen, generation and shift at receipt (null invalidates). Require visible ownership and the same visibility epoch throughout OSC 52 and on delivery. Keep per-screen anchors, translate by shift, evict beyond history and remap on reflow. Repaint alone preserves coordinates.
- `updateOverlay`, `copySelection`, `visibleText`, `recognizeAt` and `findText` require published stamps. Remap only proven translations. Selection endpoints are inclusive. Clamp accessibility to viewport. Resolve OSC 8 in the same hit. Complete targets follow open/forward policy, unavailable forbids opening or inheriting targets, absent permits text rules. Separate label and target copy. Revalidate evidence, binding, spans and actions. Search in bounded continuations on a stable snapshot keyed by query/binding/text version. Focus changes only view revision.
- `encodeInput` checks encoding revision. Use symbolic physical keys without `KEYCODE_`, fixture extra-key names, flags 1 NumLock/2 Shift/4 Ctrl/8 Alt and one-based mouse positions. Null means unhandled. `scrollRoute` decides local/arrows/wheel/ignore. Input generation changes cancel old scroll tokens synchronously. Preserve FIFO, recheck tokens before writing, separate composer CR, never count replies. Recheck attachments immediately before whole-paste acceptance and count only success.
- `detachView` revokes interactions, retaining grid. Drain before EOF, preserve history. Dispose idempotently even without EOF, including previews. Normalize headless zero pixels to 1×1. Fall back only before transport and feed. Distinguish `Stale`, `Bounds`, `Limit`, `Closed` and `Unavailable` from empty results.
