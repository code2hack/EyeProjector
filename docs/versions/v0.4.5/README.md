# EyeProjector v0.4.5

The Owner requested two changes to v0.4.4 on December 26, 2026. These decisions replace the earlier three-step HID Mode cycle and projected icon grid for this version.

## HID Mode and anchor visibility

[Issue #187](https://github.com/code2hack/EyeProjector/issues/187) covers the Mode binding, pointer and anchor markers.

Teach Mode with one short tap. During projection a short press toggles Normal and Anchor. With no saved positions it stays in Normal. Holding the same button for at least 800 ms and releasing it once opens Anchor Settings from either mode. A short press in Settings returns to Normal. The physical Rokid Function button keeps its existing behavior. EyeProjector Home stays in Normal.

Mode uses the single and long gestures of its key. Preserve unrelated assignments and distinct multi-click gestures. Honor existing Tap and Scroll exclusivity. An older non-single Mode record can be upgraded when both gestures are free. If another action owns either gesture, preserve it and let the user reassign Mode without losing the profile.

Show a larger circle at the selected Anchor and larger numbered circles at saved positions in Settings. The moving head pointer keeps its normal size. Preserve stored positions and tap coordinates.

## Projected Home

[Issue #188](https://github.com/code2hack/EyeProjector/issues/188) covers the launch pad and recent use. Show one chosen app name at a time in large bold type, centered on black. Scroll down for the next app and up for the previous one, wrapping at both ends.

The Owner clarified that the launch pad must work without aiming. Disable the head pointer, tracking and edge scrolling while projected Home is visible. Tap opens the current selection directly, including from the blank margins. Keep manual scrolling and navigation available. Restore the normal pointer behavior in apps and the local control panel.

Successful projected app launches move the app to the front for the next visit to Home. Preserve recency across reopening and restarts. Other apps follow their existing chosen-list order. Viewing a name alone does not count as use. Keep the Phone's chosen-app management separate. Preserve per-app scaling, connection recovery and Home and Back destinations.

## Delivery

The two issues have independent reviews. The Manager verifies them together on `version/v0.4.5` and records results in the [run record](../../runs/v0.4.5.md). Personal device updates and final publication to main follow Owner direction.
