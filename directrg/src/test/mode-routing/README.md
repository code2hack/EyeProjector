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
head motion leaves an Anchor's displayed/input coordinate fixed. For edge scrolling, the runner
executes the Activity's startup preference reads, settings callback and edge tick with the real
settings controls and decodes `PASSIVE_SCROLL` payloads at the session's writer boundary.
It compares both signs at each fixed edge, speed, toggle, independent enable and center aim.
Ordinary scroll payloads keep their sign. The Android main queue, widgets and preference
storage are modeled on the host. Physical movement and app restart persistence need the device.
The caller scenarios cover binding before resume, binding after focus, and retained raw listener/view
replacement. Local sockets and presentation are explicit host boundaries; no device helper is launched.

Recorded Canvas commands establish the source rendering path, not an Android/GPU or optical
measurement. Main compilation, installed artifacts and both-device E2E belong to the Manager.

## Panel compositor check (Manager device reservation)

After matching Android builds, the receiver instrumentation operation `panel-appearance` uses
`UiAutomation.takeScreenshot()` to include the composed video surface and Activity window.
Run the normal reserved-device fixture workflow in RUNBOOK with `waitForGo=true`, a fresh
`runId`, and stationary Glasses. On the Phone, launch the matching build's `.FixtureActivity`
on the original session display with `--es panelAppearancePhase baseline`. Confirm the
foreground activity and display, and check `fixture-status.json` for the baseline phase and
advancing `drawnFrames`. This mode fills the projected image with a light background and a
moving magenta bar. Use the same source display throughout the trial.

- **Issue branch** — use `panelReturn=back` (default). Release `probe-<runId>.go` on the
  Rokid in the normal way. Back closes the panel and reveals the original magenta fixture.
- **Assembled version** — use `panelReturn=home`. The three Go files in Rokid app-private
  `files/` contain JSON and should be published atomically after each Phone observation.
  `displayId` is the actual Phone source display ID in every file. For `foreground`, use the
  fully qualified activity class from the Phone's foreground record, expanding shorthand.

| Go file | Before publishing | Required JSON fields in addition to numeric `displayId` |
| --- | --- | --- |
| `probe-<runId>.go` | Confirm the baseline fixture is foreground and drawing on the session display. | `"foreground":"com.code2hack.eyeprojector.directhost.FixtureActivity"`, `"panelAppearancePhase":"baseline"` |
| `probe-<runId>-panel-grid.go` | Wait for `probe-<runId>-panel-grid.wait.json` after Home. Confirm `ProjectedHomeActivity` is foreground on the original display. Preserve the Phone evidence. | `"foreground":"com.code2hack.eyeprojector.directhost.ProjectedHomeActivity"` |
| `probe-<runId>-panel-restore.go` | Wait for `probe-<runId>-panel-restore.wait.json`. Retrieve `probe-<runId>-panel-grid.png` and confirm the visible EyeProjector grid before changing the Phone. Start a fresh `.FixtureActivity` on the same display with `--es panelAppearancePhase restored` and confirm it is foreground and drawing. | `"foreground":"com.code2hack.eyeprojector.directhost.FixtureActivity"`, `"panelAppearancePhase":"restored"` |

The wait files share the original fixture setup deadline. The grid can be stationary. Its
identity comes from the Phone's foreground record and inspection of the composed grid PNG.
The restored fixture uses a cyan bar so old magenta footage cannot pass. Both fixture legs
require a bright band, displacement of the expected colored bar, and advancing Receiver
render counts. The standalone Back case requires fresh movement of the original bar.

The report's `panelAppearance` object records color and position counts, the Home observations
when applicable, black background counts with the panel at the top and scrolled, and retained
session, decoder and Surface identities. Retain the `probe-<runId>-panel-*.png` compositor
screenshots and inspect them for legible controls, text and pointer. The background count excludes
visible leaf controls and the pointer. Physical projected visibility still needs observation.

On the real pair, separately verify the labeled **Reverse head motion** control defaults Off,
both yaw and pitch deltas reverse from the same starting point, toggling alone keeps position,
and the choice survives panel reopen and app process restart. At each visual edge, compare
the two switch states at the same configured speed. The page should scroll in opposite
directions at equal speed. Disable head-motion scrolling and verify that neither edge scrolls.
Repeat pointer checks with unequal sensitivities, a saved Anchor, Normal and Anchor Settings.
Verify ordinary touch and Phone HID Tap/Scroll keep their direct input mappings.
