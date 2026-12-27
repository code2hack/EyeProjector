# EyeProjector v0.4.6

On December 27 the Owner approved two changes for slow or failed wake. Battery saving takes priority over latency. The [v0.4.5 release](../../runs/v0.4.5.md) is the baseline.

## Initial scope

- [#195](https://github.com/code2hack/EyeProjector/issues/195) makes Phone activation saves incremental, including notification demand changes. Preserve existing installs, durable history, ordering, cancellation, retry and restart behavior.
- [#196](https://github.com/code2hack/EyeProjector/issues/196) improves recovery when the retained media connection becomes unresponsive after sleep or a network interruption. Keep a working session, reattach to the current workspace when necessary, and respect Stop, cancellation and ownership changes.

The initial investigation measured Wi-Fi and Bluetooth wake capability. The Owner then authorized the following extension in the same version.

## Approved extension

The Owner superseded full activation history retention and approved Bluetooth as the primary wake transport. The existing battery priority, video pause and Lock/Wake-only HID semantics continue to apply.

- [#200](https://github.com/code2hack/EyeProjector/issues/200) keeps current projection intent, session generation and unresolved cancellation across restart. Use memory for ordinary wake requests. A surviving workspace stays available after an outage. A lost workspace can start afresh if projection is still wanted. Preserve explicit Stop and late-message behavior. Verify both prior storage formats and bounded state across repeated starts.
- [#201](https://github.com/code2hack/EyeProjector/issues/201) delivers wake over Bluetooth first using the paired peer, with automatic Wi-Fi fallback. Video stays on Wi-Fi. Keep the existing trust and input semantics, avoid continuous CPU locks or additional polling, and cover duplicate, stale and failed wake requests on both apps.

## Rokid permission setup

The Owner requested that the Phone handle Bluetooth wake permission on the glasses. [#204](https://github.com/code2hack/EyeProjector/issues/204) adds this step to the existing ADB button. After connecting to the paired Rokid and verifying its identity, grant the Rokid app Nearby devices access for Bluetooth connections and refresh its listener. Report the result on the Phone. Keep manual ADB pairing available when Android requires it, and keep Wi-Fi wake and the other ADB actions available when the permission cannot be granted.

## Verification and delivery

The two issues can proceed independently. Each receives an independent source and evidence review. Verify the assembled branch with Android builds, tests, synthetic long-history upgrades and paired Android connection loss and recovery checks. Distinguish application recovery from the firmware waking the CPU. Record evidence and limits in the [run record](../../runs/v0.4.6.md). Personal device updates and final publication to main follow Owner direction.
