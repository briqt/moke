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

| Role | Event types |
| --- | --- |
| Input | `register`, `ready`, `refresh`, `freshPane`, `validate`, `rename`, `kill`, `create`, `detach`, `eof`, `close`, `createRequested`, `selectRequested`, `routeChanged`, `networkInvalidated`, `track`, `cancel` |
| Input (reply or replay control) | `observed`, `operated`, `scrollReply`, `lateOpen`, `releaseRead`, `fork` |
| Effect | `observe`, `operate`, `published`, `broadcast`, `openTemp`, `openSession`, `disposeTemp`, `rememberPrepare`, `scrollWrite` |
| Synchronous call | `issue`, `claimTicket`, `invalidateTicket`, `isCurrent`, `canReuse`, `claim`, `rememberCommit` |
| Assertion only | `return`, `finalState`, `scrollAttempt`, `managementDuringScroll`, `scrollFailure` |

Use `id` as the source connection for requests. In case 7, `"id":"shared"`
identifies the host issuing a ticket before a connection exists. Each
`selectRequested` freezes `selection.target` for that host in `reuseOrOpen`
mode. Match internal steps once when replaying a combined operation.
In particular, `invalidateTicket` records the ticket check inside the adjacent
`networkInvalidated` operation. The rename broadcast includes the source.

Match `observe` and `operate` at bridge entry. Feed reply frames to the pending
call on that connection. Null means no reply. `releaseRead` lifts a barrier.
The observation ID in `BEGIN` and `END` is `r_<generation>_<clockHex>`
(decimal read generation, unsigned lowercase hex nanoseconds, here `a`).
Each actual read consumes a generation even on failure. Coalesced calls
consume none. A replayer may substitute its pending request ID in both records.

Match `return` by request name alone within its connection, in occurrence order
for repeated names. Ignore its position relative to publications. In cases
4 and 5, `finalState` requires the last state published in the branch after
settlement to match the full projection, with zero control writes.

Compare every `published` row, including equal states and external updates.
`seq` starts at 1 across connections. The host derives two fields per connection.
All sampled panes already match the connection scope, so omitting the scope
filter here gives the same result.

- `revision` starts at zero with a null key. Increment it whenever the key
  changes between publications. The key is the full binding paired with pane
  ID, or null without a current pane. Generation alone does not change it.
- `directory` is true for a current pane with a path starting with a single
  slash, exactly one pane in the window, no active mode and a shell command
  (remove a leading dash and use the basename, always `sh` in these traces).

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
