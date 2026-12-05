# Native Mode and coordinate rendering checks

Run `python3 directrg/src/test/mode-routing/run.py --output-dir /absolute/new/path`.
The runner compiles the actual NativeFunctionInput, FunctionGestureRecognizer, PointerOverlay,
HeadPointerModel, NativePadShellContact and held-contact sources. It also compiles verbatim
ReceiverSessionOwner startup/attachment/retirement methods and ReceiverActivity binding/resume/focus/pause/destruction
methods using the existing source-extraction workflow. Android broadcast/clock/View/Canvas and raw sensor
acquisition are explicit host boundaries. It verifies short once/long no action, raw/OEM duplicate
handling, old-source retirement, pointer pinning and ordered numbered Settings markers.
The same runner covers saved local settings, both-axis head reversal with unequal X/Y gains
in every display rotation, no movement or old smoothing when switching direction, unchanged
settings updates, sensor restart, edge scrolling, and the startup-posture matrix. Reversing
head motion leaves an Anchor's displayed/input coordinate fixed. These are synthetic inputs,
not measurements of physical head movement or saved Android SharedPreferences after process restart.
The caller scenarios cover binding before resume, binding after focus, and retained raw listener/view
replacement. Local sockets and presentation are explicit host boundaries; no device helper is launched.

Recorded Canvas commands establish the source rendering path, not an Android/GPU or optical
measurement. Main compilation, installed artifacts and both-device E2E belong to the Manager.

## Panel compositor check (Manager device reservation)

After matching Android builds, the receiver instrumentation operation `panel-appearance` uses
`UiAutomation.takeScreenshot()` to include the composed video surface and Activity window.
First show a continuously bright moving image on the actual Phone projection display. Keep the
Glasses stationary for the pixel checks. The usual mostly black tap fixture or a static bright
image alone is insufficient: this check requires both bright pixels and changing pixels with
the panel closed, and checks them again after leaving the panel.

Run the operation through the normal reserved-device fixture workflow in RUNBOOK. With
`waitForGo=true`, launch that content on the actual session display and release the fixture
Go file before the check. Set `panelReturn=back` for this issue's original navigation base;
set `panelReturn=home` for the assembled v0.4.3 navigation from #173.

The report's `panelAppearance` object records bright/changing pixel counts before and after,
black background counts with the panel at the top and scrolled, and retained session, decoder
and Surface identities. The six `probe-<runId>-panel-*.png` files are compositor screenshots;
retain and inspect them for readable controls/text/pointer and full viewport coverage.
The background count excludes visible leaf controls and the pointer. A compositor capture
establishes Android display composition; physical projected visibility still needs observation.

On the real pair, separately verify the labeled **Reverse head motion** control defaults Off,
both yaw and pitch deltas reverse from the same starting point, toggling alone keeps position,
and the choice survives panel reopen and app process restart. Repeat with unequal sensitivities,
head scrolling enabled/disabled at both edges, a saved Anchor, Normal and Anchor Settings, and
ordinary touch and Phone HID Tap/Scroll. Their direct input directions must keep their mapping.
