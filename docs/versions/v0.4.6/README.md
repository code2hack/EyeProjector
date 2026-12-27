# EyeProjector v0.4.6

On December 27 the Owner approved two changes for slow or failed wake. Battery saving takes priority over latency. The [v0.4.5 release](../../runs/v0.4.5.md) is the baseline.

## Scope

- [#195](https://github.com/code2hack/EyeProjector/issues/195) makes Phone activation saves incremental, including notification demand changes. Preserve existing installs, durable history, ordering, cancellation, retry and restart behavior.
- [#196](https://github.com/code2hack/EyeProjector/issues/196) improves recovery when the retained media connection becomes unresponsive after sleep or a network interruption. Keep a working session, reattach to the current workspace when necessary, and respect Stop, cancellation and ownership changes.

The Manager investigates Wi-Fi and Bluetooth wake capability on the installed firmware. This investigation does not authorize adding a new transport, increasing background polling, or changing the system power policy. Keep the existing video pause and Lock/Wake-only HID semantics.

## Verification and delivery

The two issues can proceed independently. Each receives an independent source and evidence review. Verify the assembled branch with Android builds, tests, synthetic long-history upgrades and paired Android connection loss and recovery checks. Distinguish application recovery from the firmware waking the CPU. Record evidence and limits in the [run record](../../runs/v0.4.6.md). Personal device updates and final publication to main follow Owner direction.
