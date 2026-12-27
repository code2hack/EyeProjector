# Activation and upgrade checks

Run the directhost JVM tests for ActivationStore, SessionAttemptStore, SessionController,
RetainedWorkspaceActivation and RetainedWorkspaceCancellation. Run the paired client,
retained receiver and media recovery tests on directrg. Use the paired apps for Android
verification. Keep each installation's existing signing key, pairing and application data.

## Prepare independent Phone fixtures

Use separate disposable debug installations or restore an isolated test snapshot between
runs. Record the original package hashes, pairing identity and a saved app, HID profile
and notification setting. Keep the fixture files private. The generator creates both
Phone stores with 45,000 retired records and one current owner. The incremental variant
includes an uncommitted tail after the selected prefix.

```sh
python3 directhost/src/test/activation/upgrade_fixture.py "$RUN/legacy"
python3 directhost/src/test/activation/upgrade_fixture.py "$RUN/incremental" --incremental
python3 directhost/src/test/activation/upgrade_fixture.py "$RUN/stop" --incremental --pending-stop
```

With the selected test Phone reserved and its installed package stopped, copy only the
fixture's files. Set `PHONE` to the reserved serial and `FIXTURE` to one of the directories.
Use a fresh, isolated installation for each variant so no unrelated sidecar is included.

```sh
pkg=com.code2hack.eyeprojector.directhost
adb -s "$PHONE" shell am force-stop "$pkg"
for file in "$FIXTURE"/*; do
    name=${file##*/}
    adb -s "$PHONE" exec-in run-as "$pkg" sh -c "'cat > files/$name'" < "$file"
done
adb -s "$PHONE" install -r "$PHONE_APK"
adb -s "$PHONE" shell monkey -p "$pkg" -c android.intent.category.LAUNCHER 1
```

The test Phone must use the same signature and a debuggable build for `run-as`.
Start the paired receiver only after inspecting the recovered Phone state. The synthetic
owner is absent on a clean installation. Wait for authoritative release before expecting
a new owner. To test a *surviving* owner, use an actual paired projection and restart only
the Phone app process. For pending Stop, interrupt the app process after saving Stop
and before the backend confirms release. Observe the original owner through release.

## Inspect the upgrade

Read only the activation files with the writer idle. Verify `format=current-v2` in
both Phone files and that the `.base` and `.history` files disappeared after successful
conversion. While a legacy receiver is paired, a temporary `.legacy-ids` file may
contain exact retired opaque IDs. Its count is in `legacyKeys`. Check that its bytes
and inode are stable during ordinary wake and that the first ordered STATUS removes
it. A failed load must leave the input files intact. Inspect the receiver's
`files/receiver-activation.properties` separately. Confirm pairing and user settings
through the apps.

```sh
adb -s "$PHONE" shell run-as "$pkg" cat files/activation.properties
adb -s "$PHONE" shell run-as "$pkg" cat files/session-attempts.properties
adb -s "$GLASSES" shell run-as com.code2hack.eyeprojector.directrg cat files/receiver-activation.properties
```

The activation head records `current`, `desired`, `attempt`, `owner`, `baseline`,
`stoppingOwner` when pending, the receiver incarnation, `triggerGeneration` and the
reserved `wake` base. The session head records the live owner, baseline, admission
generation and pending Stop. The live revision is in the directive. A Phone restart
reserves a higher base, and explicit wakes advance from it in memory.

For either active fixture expect `fixture-H` to remain desired. A missing backend can
receive a new owner after release. For the Stop fixture expect no replacement until
a new explicit trigger. Reopen after migration and retry a delayed old cancellation.
The fixtures include a retired mapped launch and an unmapped canceled launch. Replay
both and the first two retired admissions before and after the first ordered request.
A surviving original launch must continue to resolve to its original activation.
Check both mixed upgrade orders. Start the older receiver in a fresh process and
confirm the first opaque STATUS has an OBSERVED receipt for the active owner.
With an older receiver, issue a real wake, sleep,
restart the Phone process and observe that the receiver retains its entire previous
demand. A later genuine wake must advance beyond that demand. With an ordered receiver
the new base is a presentation rebind and must leave the display asleep.

## Compare steady state

Capture file hashes, lengths, modification times and inodes with a stable owner and
receiver. Monitor create, modify, rename and delete events on the activation files
and their temporary files, including the paired STATUS and presentation exchanges.
Repeat idle, sleep, Lock/Wake and enabled notification wake. Expect zero activation
writes on these paths. Verify the same display, workspace and owner, a fresh live
revision on a genuine wake, and one notification launch. Compare a process restart
while asleep with the first real wake after that restart.

Repeat launch, cancellation, release and new launch. Confirm that completed sessions
do not accumulate. Reopen Glasses in distinct Android tasks while retaining the same
Phone workspace. The receiver should keep the current launch and latest presentation
task, along with any unresolved cancellation. Lose a launch reply and disconnect offline, then restart both apps
and confirm that reconciliation cancels the original projection. Run the same upgrade
against both previous formats and record source, APK hashes, installed bytes, actual
device identities and results separately from the JVM evidence.
