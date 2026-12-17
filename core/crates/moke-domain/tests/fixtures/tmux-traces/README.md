# tmux event traces

Each UTF-8 JSON Lines file starts with empty state. Replay in line order with a
fixed clock of 10 ns. The connection key is `(stamp, id, epoch)`. All connections
start alive, use the supplied owner nonce, require proof and have no launch intent.
A non-null `register.seed` supplies a verified observation at generation 1 with
its witnessed current and last binding. Seeding consumes no read. The temporary
connection receives an explicit ready event. Other connections start ready.

Each row has `id`, cumulative `counts` and exactly one event body.

- `recorded` captures a call, publication, bridge exchange or return from the
  coordinator, ticket table, reuse policy or scroll tracker under test.
- `expected` describes composition across those components or a separate
  contract case. These rows include external invalidation, broadcast delivery,
  temporary ownership, preference assignment and independent scroll writes.
  They make no claim about actual network, storage or screen activity.
- `counts` spans all connections. Missing keys are zero. `read` and `write`
  count bridge entries. `preflight`, `scroll`, `tempOpen`, `tempClose` and
  `remember` count startup probes, independent scroll writes, temporary opens,
  releases and successful preference assignments separately.
- An `expected.fork` event (type `fork`) starts a separate suffix. Replay the
  first `after` lines, inclusive of that one-based line number, then use the
  suffix with the restored counters. Only the listed outcomes are constrained
  in that suffix. The scroll overlap case runs inline.

## Replay

Dispatch `register`, `refresh`, `freshPane`, `validate`, `rename`, `kill`,
`create`, `detach`, `eof` and `close` on the named connection. Keep the original
selection across validation and mutation. Match `observe` and `operate` at
bridge entry. Feed `observed` and `operated` frames to the pending call on that
connection. Null means no reply. `releaseRead` lifts a barrier. Check each
`return` by request name, including immediate returns during a pending read.
These are component boundaries. When replaying a combined operation, match
its internal steps once, including the rename broadcast back to its source.

Compare every `published` row, even equal states. `seq` starts at 1 across
connections. `revision` is the per-connection attachment input revision.
`directory` reports whether the current pane can supply a directory key.
State carries phase, presence, optional reason and problem codes, true flags,
snapshot generation, server, ordered sessions, current and last bindings and
usable pane. Omitted optional fields are absent. Arrays use these positions.

| Value | Fields in order |
| --- | --- |
| server string | PID, start seconds, birth ticks, device, inode, boot ID, socket path separated by pipes |
| session | ID, creation seconds, name, windows, clients |
| target | server string, ID, creation seconds, name |
| selection.client | PID, creation seconds, TTY |
| binding | target, owner nonce, PID, UID, birth ticks, TTY, client PID, creation seconds, TTY |
| pane | generation, ID, title, path, command, in mode, window pane count |

## Cases

1. Lose and recover the same pane, then invalidate the route.
2. Coalesce overlapping refreshes while a fresh pane waits for a new read.
3. Deliver an acknowledged rename to both connections before an old read returns.
4. End the current session across EOF. Also reject a write before bridge entry.
5. Close locally before the reply. Also close before bridge entry.
6. Create through a temporary connection after target loss. Also cancel before ownership transfers.
7. Check shared host tickets with a late old result. The first issue seeds the old
   connection's ticket. Ticket calls probe the table independently of route admission.
   Also issue a new ticket between preparation and assignment while retaining reuse.
8. Hold the first scroll write through a management action, lose its reply,
   reattach to the same session, then switch away and back. Only `track` invokes
   the tracker. Expect three attempts.

`TmuxTraceTest` writes fresh traces to `app/build/tmux-traces/` and checks each
line against these resources. Review differences before replacing fixtures.
