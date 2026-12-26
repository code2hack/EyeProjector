# EyeProjector v0.4.5

The Owner requested two changes to v0.4.4 on December 26, 2026. These decisions replace the earlier three-step HID Mode cycle and projected icon grid for this version.

## HID Mode and anchor visibility

[Issue #187](https://github.com/code2hack/EyeProjector/issues/187) covers the Mode binding, pointer and anchor markers.

Teach Mode with one short tap. During projection a short press toggles Normal and Anchor. With no saved positions it stays in Normal. Hold the same button for 400 ms to open Anchor Settings from either mode. Release does nothing further. A short press in Settings returns to Normal. The physical Rokid Function button keeps its existing behavior. EyeProjector Home stays in Normal.

Mode uses the single and long gestures of its key. Preserve unrelated assignments and distinct multi-click gestures. Honor existing Tap and Scroll exclusivity. An older non-single Mode record can be upgraded when both gestures are free. If another action owns either gesture, preserve it and let the user reassign Mode without losing the profile.

Show a larger circle at the selected Anchor and larger numbered circles at saved positions in Settings. The moving head pointer keeps its normal size. Preserve stored positions and tap coordinates.

## HID hold timing

The Owner’s [timing amendment in #192](https://github.com/code2hack/EyeProjector/issues/192) supersedes the earlier 800 ms release rule. For a long binding, dispatch once while the key is held, 400 ms after the original press. This applies to Mode, Back, Home and Lock/Wake. For example, a short release of a shared Back/Home button goes Back, and holding it opens Home without waiting for release. Ignore repeats and the final release after a completed hold. If the timer is delayed, a qualifying release can complete the action once.

Binding setup also recognizes a long press at 400 ms. Mode still requires one short tap to assign. Keep the 500 ms multi-click window and the existing rules for mixed sequences. Tap continues to send a touch down, movement and release so the app controls long-touch behavior. Scroll repeat and native Rokid controls keep their own timing.

## Projected Home

[Issue #188](https://github.com/code2hack/EyeProjector/issues/188) covers the launch pad and recent use. Show one chosen app name at a time in large bold type, centered on black. Scroll down for the next app and up for the previous one, wrapping at both ends.

The Owner clarified that the launch pad must work without aiming. Disable the head pointer, tracking and edge scrolling while projected Home is visible. Tap opens the current selection directly, including from the blank margins. Keep manual scrolling and navigation available. Restore the normal pointer behavior in apps and the local control panel.

Successful projected app launches move the app to the front for the next visit to Home. Preserve recency across reopening and restarts. Other apps follow their existing chosen-list order. Viewing a name alone does not count as use. Keep the Phone's chosen-app management separate. Preserve per-app scaling, connection recovery and Home and Back destinations.

## Retained session wake

[Issue #170](https://github.com/code2hack/EyeProjector/issues/170) also covers the Owner’s report that waking is slow even when sleep is quick. Avoid rebuilding the connection history for a change to the wake counter alone. Keep the existing file format, save the new revision before sending it, and preserve the original workspace. Only the assigned Lock/Wake gesture can wake the glasses from HID input. Sleep still pauses capture, encoding and video transmission.

## Delivery

Each issue has an independent review. The Manager verifies them together on `version/v0.4.5` and records results in the [run record](../../runs/v0.4.5.md). Personal device updates and final publication to main follow Owner direction.
