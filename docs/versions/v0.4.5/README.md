# EyeProjector v0.4.5

This version starts at v0.4.4 on `main`. The two changes share the existing workspace and input routes.

## HID Mode and anchor visibility

Teach Mode with one short tap. During projection a short press toggles Normal and Anchor. With no anchors it stays in Normal. Holding the same button for at least 800 ms and releasing it once opens Anchor Settings from either mode. A short press in Settings returns to Normal. The physical Rokid Function button keeps its existing behavior. EyeProjector Home stays in Normal.

Mode uses the single and long gestures of its key. Preserve unrelated assignments and distinct multi-click gestures. Honor existing Tap and Scroll exclusivity. An older non-single Mode record can be upgraded when both gestures are free. If another action already owns either gesture, preserve that action and let the user reassign Mode without losing the profile.

Show a larger circle at the selected Anchor and larger numbered circles at saved positions in Settings. The moving head pointer keeps its normal size. The visual change preserves the stored positions and tap coordinates.

## Projected Home

Show one chosen app name at a time in large bold type, centered on a black screen. Scroll down for the next app and up for the previous one, wrapping at both ends. Tap anywhere on the selection to launch it. Successful projected app use moves the app to the front. Preserve recency across reopening and restarts. Other apps follow their existing chosen-list order. Viewing a name alone does not count as use.

Keep the Phone's chosen-app management and the Rokid control panel independent. Preserve Home and Back destinations, per-app scaling, connection recovery and original-session ownership. Exercise empty, single and multiple choices, long names, unavailable apps and failed launches.

## Delivery

The two issues can proceed in parallel. Each has an independent review. The Manager verifies them together on `version/v0.4.5` and records results in the [run record](../../runs/v0.4.5.md). Personal device updates and final publication to main follow Owner direction.
