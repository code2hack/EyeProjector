# Phone activation storage checks

Run `ActivationStoreTest`, `SessionAttemptStoreTest`, `SessionControllerTest`,
`RetainedWorkspaceActivationTest` and `RetainedWorkspaceCancellationTest` in the
directhost JVM suite. The store tests cover legacy loading, partial writes, retries,
repeated wakes and an interrupted upgrade. Use the actual Phone actor for wake ordering.

## Inspecting an isolated upgrade

Use the Phone app's private files directory in an isolated test installation. Seed
`activation.properties` and `session-attempts.properties` with the v0.4.5 writers
before upgrading. Preserve a copy of the complete original fixture for comparisons.
The stores upgrade independently on the first changed commit. Reading a legacy
file alone leaves it in its original format.

| File | Contents after its first changed commit |
| --- | --- |
| Original `.properties` path | Atomic commit record. Activation uses `attempts=history-v1` and session uses `count=history-v1`. |
| Original path plus `.base` | Original Properties bytes when `base=true`. The upgrade moves the original file with a same-directory atomic rename. |
| Original path plus `.history` | Changed records through `historyBytes`. A zero length allows the file to be absent. |

Inspect the current activation with the head's `current`, `desired`, `wake`,
`attempt`, `owner`, `goal` and optional `demand` fields. The session head contains
the current `owner`, `baseline`, `stopOwner` and `stopUnresolved` fields when applicable.
For full history, use `ActivationStore(file).read()` and `SessionAttemptStore(file).read()`
in the Phone test process. They combine the selected base and committed records.
Read a consistent fixture with the writer idle. Copy all selected files together
for an independent process reopen. If the process stops after the move and before
publication, the original path is absent. The new reader then uses the complete
legacy state in `.base` and ignores unpublished history. The next changed commit
publishes the head.

The v0.4.5 readers reject upgraded heads because their count fields now identify
the format. During an interrupted move they would treat the missing original
path as empty. Downgrading an upgraded or interrupted installation is unsupported.
Use a separate original fixture for a v0.4.5 comparison.

## Comparing work

Use about 45,000 retired attempt identities in each store and a current owner.
On the same owner, exercise the first wake after upgrade, repeated HID wakes,
changed notification demand, a new alias and a remote intent. Check that the wake
directive matches a fresh store read at delivery. The original base hashes should
match the seed. Wakes and demand-only changes should keep `historyBytes` constant.
Identical observations should issue zero writes. Compare bytes written during each
operation, including temporary head writes. File size alone misses replacement work.

Cancel the original trigger, restore with Stop pending, verify release and admit a
replacement. Reopen in a separate process and check every original binding, canceled
identity, alias and consumed control, plus the new owner. Retry an old cancellation
and check that the replacement survives. For interrupted writes append a partial
record after the committed offset in a test copy. Reopen and commit another change,
then verify the recovered state again. The writer replaces the unpublished suffix.
