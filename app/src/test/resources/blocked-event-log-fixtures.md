# Blocked event-log offline fixtures

These cases are intentionally network/device-free and describe the persisted
queue transitions expected from `BlockedEventLog`.

## Same server, new enrollment authority

Initial authority: `("https://mdm.example.test", "generation-child-a")`

```json
{"event_id":"a1","origin":"https://mdm.example.test","generation":"generation-child-a"}
```

After 04 reports `("https://mdm.example.test", "generation-child-b")`, the
active queue is empty and the row is quarantined with `authority_changed`.
The origin being unchanged must not preserve the row.

## Delayed ACK after re-enrollment

A snapshot for `generation-child-a` submits `a1`. Before its response arrives,
04 reports `generation-child-b`. A later response accepting `a1` must not
remove or otherwise mutate child-b's active queue; reconciliation quarantines
the old row before ACK intersection.

## Failed durable write

Given an active queue and a preference editor whose `commit()` returns `false`,
enqueue, authority reconciliation, and ACK application leave the stored
active/quarantine blobs and overflow counter unchanged. DNS de-duplication is
updated only after the enqueue commit succeeds.

## Overflow

With 200 active rows, add a normal-priority observation. The oldest
normal-priority row is removed and `parent_event_overflow_count` increases by
one in the same preference-editor commit. If all rows are urgent, the oldest
urgent row is removed and the counter still increases. Evicting a row from the
bounded quarantine also increments this counter.
