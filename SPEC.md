# EyeProjector product specification (v0.4.3)

EyeProjector runs supported Android apps on a Phone-owned workspace and projects them directly to smart glasses. The Glasses provide the display, head pointer, native controls, camera and Bluetooth audio endpoint. A development computer may install or provision the system; it is not a media or input relay.

In v0.4.3 the Phone saves the projection display mode and camera source independently. Its **ADB** panel can connect to the paired Rokid over wireless debugging and restart the native pad and power helper after a Glasses reboot.

**v0.2 is Owner-accepted.** On 2026-10-28 the Owner accepted the managed-display experiment and v0.2 and authorized publication, merge and cleanup. The [v0.2 record](docs/runs/v0.2.md) distinguishes accepted device observations, implementation checks and remaining limits. [v0.1](https://github.com/code2hack/EyeProjector/releases/tag/v0.1) remains historical; its earlier limitations are not descriptions of the current managed path.

**v0.3 is an archival development checkpoint.** The Owner authorized its consolidation into main and the v0.4 redesign on 2026-11-03 (Asia/Singapore). The [v0.3 checkpoint](docs/versions/v0.3/CHECKPOINT.md) records its source, actual observations and remaining limits; it is not a claim that every old acceptance case passed.

The Owner authorized the v0.4 redesign around per-app lists of absolute screen positions and Normal, Anchor and Anchor Settings modes. v0.4.1 added per-device HID profiles and gesture-dependent timing. v0.4.2 lets Back, Home, Lock and Mode share a key through distinct gestures. [v0.4 plan](docs/versions/v0.4/README.md) · [v0.4.1 record](docs/runs/v0.4.1.md) · [v0.4.2 record](docs/runs/v0.4.2.md)

This document defines the current product contract. Platform provisioning and the manual Glasses shell bootstrap are documented in the [managed-display setup guide](docs/versions/v0.2/managed-display.md). Engineering procedures and agent coordination are documented in [RUNBOOK.md](RUNBOOK.md) and [AGENTS.md](AGENTS.md).

## Terms

| Term | Meaning |
| --- | --- |
| Phone | Android device hosting target apps, managed workspace, encoder and virtual camera. |
| Glasses | Receiving display with camera, audio, head tracking and native input. |
| Target app | An ordinary, unmodified Phone app opened in the projection workspace. |
| Managed source display | The app workspace owned by an Android VirtualDeviceManager device, with its own display, camera context and lock policy. |
| Capture mirror | A separate capture copy used by the legacy scrcpy video path. It is not the app workspace or positional-input target. |
| Projection session | Authenticated video/control transport, camera forwarding when requested, and their owned resources. |
| Virtual camera | Phone camera interface supplied with frames captured by the Glasses. |
| EyeProjector Home | The chosen-app icon grid rendered on the Phone's projection workspace. |
| Control panel | The Glasses-local connection and pointer/input settings UI. |
| Pin | Dedicate one selected physical Phone-connected HID device to EyeProjector by intercepting its input collections. |

## Architecture and Phone power

### Managed virtual-device execution

The Phone’s **Keep projecting when Phone locks** switch selects the display path. With the switch on, the authorized shell backend creates a managed source display through Android’s VirtualDeviceManager. Target apps, layout and positional input use that display. With the switch off, projection uses the legacy scrcpy display path. Either display mode accepts either camera choice.

The managed source renders directly into a MediaCodec AVC encoder. scrcpy supplies the control connection to that source with its video and audio lanes disabled. The legacy path captures a mirror, which can stop updating when the physical Phone screen turns off.

The managed source uses Android’s independent unlocked-display policy. On the accepted Fold6 configuration, projection and source-directed interaction continue while the physical Phone screens are off and the physical keyguard stays locked. Projection also works with the Phone unlocked.

Physical panel power, keyguard, aggregate device wakefulness and the managed display's own power group are separate facts. An awake app workspace still requires processor and network work. Working projection with locked, blank physical panels does not establish full-device suspend, DeviceIdle deep Doze or universal OEM compatibility.

With no saved display preference, managed projection defaults on at Android API 35 and later and off on earlier versions. An upgrade preserves the user’s existing camera choice. A new installation defaults to the Phone camera. The backend reads both settings at projection start. Changing either during an active projection retires the old session and starts a new one with the saved choices.

### Setup and privilege

The Phone uses Shizuku to run its projection backend with explicitly authorized Android shell privileges. The app guides the user through Shizuku installation, startup, authorization and recovery. An ordinary APK installation does not grant virtual-device, camera-registration or input-injection privileges.

Managed execution requires the actual platform APIs and a legitimate companion-device association owned by the authorized backend. Missing association, permission or platform capability must produce actionable setup status. The workspace's unlocked-display policy uses the required platform privilege; peer requests do not become arbitrary shell commands.

The shell backend obtains the system window manager directly through Binder during managed-display startup. This path was exercised on the Fold6 running Android 17 (API 37). The earlier ordinary-app virtual-camera preview results apply to the stock Android 16/QPR2 configuration. After reboot, Shizuku on the Phone and the shell helper on the Glasses may each need restarting.

### Direct transport

Phone and Glasses communicate directly on a reachable LAN, including the Phone hotspot configuration. Video, input and camera traffic do not pass through a development computer. Audio uses the devices' native Bluetooth connection.

Mutual TLS authenticates the paired endpoints before capture or control. Protocol versions, channel layouts, dimensions and payload bounds are validated. Missing or untrusted identity is rejected. Private keys, credentials, peer configuration and live device addresses remain outside public source and release records.

The main connection retains normal OS TCP buffering. Each complete wire header and payload is submitted in one application write, preserving framing without introducing a batching delay. TLS may split that write internally. Ping round-trip samples are diagnostics: a delayed sample alone must not terminate a healthy projection.

## Connection and everyday controls

### Pairing

Unpaired Glasses show a four-digit code and a five-minute countdown. Expiry rotates the code and restarts the countdown. The Phone's **Pair with display device** action accepts that code over the LAN. Each displayed code permits at most five pairing attempts; rotation resets the limit without interrupting an existing projection.

The four-digit EyeProjector pairing remembers a peer for video, control and camera forwarding. Stop and Disconnect preserve it. Forget removes it. Android wireless ADB authorizes the Phone app’s own key separately. System Bluetooth pairing is also independent.

| Device | Controls |
| --- | --- |
| Phone, unpaired | Pair with display device. |
| Phone, paired | Start, Stop, Forget, ADB and actual setup/connection status. |
| Phone projection settings | Independent, persisted **Keep projecting when Phone locks** and **Use Glasses camera** switches. |
| Phone app selection | Chosen-app icons, with + first; tap to open, hold for the app menu. |
| Phone HID setup | Select device/profile, Pin, assign Tap / Scroll down / Scroll up / Back / Home / Lock/Wake / Mode, Unpin, Reset selected profile. |
| Glasses, paired | Connect or Disconnect, Forget and actual connection status. |
| Glasses local settings | Separate X/Y pointer sensitivity, one **Reverse head motion** switch for both axes, scroll speed and head-motion scrolling. Bluetooth HID bindings are Phone-only. |

Host availability, remembered pairing, authenticated connection and usable projection are distinct states. The UI must not present a queued request as a completed connection or native operation.

### Rokid wireless ADB and helper recovery

Tapping **ADB** on the paired Phone asks the Rokid receiver to enable Android’s **Wireless debugging** and report its IP address and current TLS connection port. This optional request uses the authenticated EyeProjector control channel and can run before video starts. Enabling the switch requires a one-time `android.permission.WRITE_SECURE_SETTINGS` grant to the Rokid app. Android may also ask the user to approve the Wi-Fi network. The Phone reports a missing grant or a failed switch. When the endpoint becomes available, the Phone displays it and tries its app-private ADB key, creating one on first use.

If Android requires authorization for that key, the Phone shows a code field and the foreground Rokid receiver opens the **Wireless debugging** subpage. If the receiver is in the background, the Phone prompts the user to bring it forward. Projection wake retries leave Settings in front while the pairing request is active.

1. On the Rokid, the user taps **Pair device with pairing code** to display Android’s six-digit code.
2. On the Phone, the user types those digits. The Phone discovers the Rokid’s pairing port when available. Otherwise the user enters the port shown beside the code.
3. **Pair and connect** submits the code to the pairing port and clears the entry. After successful pairing, the Phone reconnects on the wireless **connection port**. Later connections reuse the saved key while Android trusts it.

The Phone enables the two maintenance controls after Android authenticates the ADB connection and the Rokid receiver confirms that it holds the current EyeProjector setup request.

| Phone control | Behavior |
| --- | --- |
| **Check/Start helper** | Checks the Rokid power listener and reports the native pad connection separately. If the power helper is missing, it starts `NativePadReader` from the installed Rokid EyeProjector APK under the authorized Android shell. It works over the verified wireless TLS connection or the verified connection on port 5555. |
| **Open and connect 5555** | Optionally switches Android’s ADB service to legacy, unencrypted TCP on port 5555. The Phone reconnects and verifies the same Rokid before reporting success. |

Leaving the Phone’s ADB panel closes its setup request and ADB connection. The Rokid helper runs in a separate shell process until reboot or process exit. [Phone helper instructions](README.md#start-the-rokid-helper-from-the-phone)

### Launch, wake and recovery

Opening EyeProjector on paired Glasses requests automatic connection. When projected controls are unavailable, only the active Phone HID profile’s **Lock/Wake** gesture can request wake or reconnection from a key press. A HID device reconnect remains a separate activation event. If the authenticated stream is still connected and the receiver advertises support, the Phone sends the wake request on that stream. The paired status exchange also reconciles pending requests. An enabled chosen-app notification can request wake and open its app. Overlapping requests share the existing session.

The Phone consumes the whole Lock/Wake gesture used to wake the glasses, including its repeats and release. The next distinct press operates the saved controls. While the glasses are asleep, other HID key presses, unassigned keys and learning gestures leave them asleep. With no Lock/Wake assignment, HID key presses cannot wake the glasses. Explicit Stop, Disconnect and app exit cancel the current activation and pending input; a subsequent allowed trigger can request a new activation.

The Rokid EyeProjector foreground service listens for Android `ACTION_SCREEN_OFF` and `ACTION_SCREEN_ON`. It samples the current interactive state at startup and on reconnection, and reports transitions to the Fold6 through the paired, authenticated EyeProjector connection. A built-in Lock, HID Lock or idle timeout pauses video when Android reports the Rokid asleep. An unsuccessful Lock request leaves an awake session streaming.

While the Rokid sleeps, the Fold6 suspends projection video capture, encoding and transmission. It retains the original projected display, app workspace and wake/control path. On wake it resumes with fresh, decodable video from that workspace. A duplicate or superseded state report cannot change a newer session. Stop or Disconnect while paused releases the original session. With **Keep projecting when Phone locks** enabled, locking the Fold6 continues projection to awake glasses.

Temporary Glasses Activity/Surface loss suspends or detaches local presentation/input while retaining the connection and Phone workspace. Sleep/wake and genuine transport/process failure are distinct: failure recovery releases the old owner before creating a replacement, and old input is not replayed into it.

### Chosen apps and notifications

Both launchers use the Phone's chosen-app list. EyeProjector Home is a taskbar-free icon grid; selecting an app opens it on the projection display. Apps retain their ordinary interfaces.

When projection is connected, native Rokid navigation and the corresponding Phone HID commands use these destinations.

| Current view | Back | Home |
| --- | --- | --- |
| EyeProjector projected icon grid | Open the Rokid control panel, retaining the workspace | Stay on the grid |
| Rokid control panel | Disconnect, release the original projection and exit to the Rokid system launcher | Return to the projected icon grid |

The control panel covers the entire Rokid viewport with opaque black, including during a live projection. Its controls, text and pointer remain visible. **Reverse head motion** is saved locally and defaults to off. Switching it keeps the pointer at its current position and reverses subsequent horizontal and vertical head movement together in the panel, Normal and Anchor Settings. When head-motion scrolling is enabled, turning on **Reverse head motion** also swaps the scroll directions at the upper and lower edges. At the same edge and speed, the page scrolls in the opposite direction from the default. A selected Anchor keeps its saved coordinates. Direct touch and HID directions retain their ordinary mapping.

Long-pressing a chosen Phone icon opens a menu headed by its app name, containing **Glasses notifications**, editable **Scale** with a slider, and **Remove**. Opening the menu or changing notification preference alone does not launch the app. Remove edits only the chosen-app list.

The per-app notification toggle persists independently of connection and app restart. On enables EyeProjector's new-notification wake/open route; Off disables that route without changing the Phone's OS notification settings. Chosen apps initially default to On unless the user saved another choice. Duplicate updates and listener reconnection do not become new notifications.

The Phone widget retains the shared Start/Stop path and actionable setup recovery. Its legacy **Panel off** control is not required by the current managed workflow: users may lock or blank the physical Phone normally. A separate Panel off repair was dropped once managed projection through physical-screen sleep worked.

## Camera and audio

### Glasses camera in ordinary apps

**Use Glasses camera** selects the camera source. With the switch on, the backend registers a Glasses-fed virtual camera. In managed mode it requests the virtual device’s custom camera policy and registers the camera for that device. With the switch off, EyeProjector skips the Glasses camera registration and leaves camera access to Android and the target app. The Phone UI reports the selected source. Actual routing depends on which camera the app opens.

Opening the virtual camera starts the required Glasses capture. It must not silently start the physical Phone camera as the producer for the Glasses-camera choice. Other apps independently using the physical Phone are outside that camera ownership.

With the managed display and Glasses camera selected, the live viewfinder follows this path.

**Glasses camera → Phone virtual camera → ordinary Phone app → managed-display video → Glasses.**

The app's viewfinder, shutter and other controls remain the actual projected UI, including controls drawn over its viewfinder. Photo/Add photo and supported continuous-video/call flows use the app's normal camera interfaces. No standalone Glasses shutter or replaced viewfinder image is required.

The Owner accepted the much faster returned preview and explicitly dropped the Glasses-local preview replacement. No precise end-to-end camera latency is claimed. Live previews were exercised in Douyin, Doubao, ChatGPT and WeChat; this does not establish every photo, video-call or app/OS combination.

Orientation and aspect must be correct without stretching or a per-app rotation workaround. Apps retaining an older camera/device context may need a fresh process after workspace recreation. The observed WeChat orientation issue became upright after a fresh app process; camera-context refresh remains a compatibility consideration.

Camera close, source replacement and interruption preserve original resource ownership until their actual retirement is observed. Pending/failed native cleanup is reported honestly rather than treated as successful release.

### Native Bluetooth output and automatic microphone

Projection does not forward audio. Media output and calls use the Phone/Glasses Bluetooth connection. Microphone capability and selected recording input are separate from successful A2DP playback.

While the backend is enabled, actual unsilenced microphone/voice recording activity drives automatic Glasses-microphone routing. The shell owner requests communication mode and the SCO communication endpoint matching Android's currently active Bluetooth HEADSET. It creates no dummy recorder or playback. Android and the target app retain routing priority; an unrelated available headset is not selected arbitrarily.

When recording ends, the backend disables or the owner closes, it releases only its own communication-device and mode requests. Idle projection does not retain communication mode. Recording through an unsupported profile or an app's own forced input must be reported as a compatibility limit.

The Owner confirmed automatic Glasses-microphone input for the exercised dictation and voice-message workflows. The earlier SCO-only comparison still used the Phone mic; the successful comparison also required communication mode. Broader recording/app/profile compatibility and numeric physical AV synchronization remain unmeasured.

## Input

### Pointer, native controls and Mode

The Phone hosts one authoritative per-app mode and Anchor list. The Glasses render that state and capture native input; Phone-connected HID controls use the same semantic operations. Mode is independent of the physical Rokid Function button.

The physical Function button's short press performs **Mode**. Its long press performs no action. Other Rokid bindings retain the v0.3 native behavior, including ordinary touchpad Tap/hold/drag, scrolling, contextual two-finger Back/Home and the existing native Lock behavior. Firmware brightness coexistence and shell-helper limitations remain documented. Long Function no longer opens a registration chooser; completed duplicate OEM reports must not advance Mode twice.

The mode cycle in an ordinary projected app is **Normal → Anchor → Anchor Settings → Normal**. If that app has no Anchors, skip Anchor: **Normal → Anchor Settings → Normal**. A learned HID Mode gesture advances the cycle exactly once, whether assigned to a short press, long press or multi-click.

Each app remembers its mode during the running EyeProjector instance. Switching to another app applies that app's current mode. EyeProjector Home always uses Normal and does not acquire its own Anchor mode. Restart initializes every app to Normal; only saved Anchor positions survive restart.

| Mode | Head pointer | Scroll up/down | Tap | Back |
| --- | --- | --- | --- | --- |
| Normal | Follows head motion using normal X/Y sensitivity | Ordinary page scrolling; held Scroll keys repeat | Existing ordinary Tap behavior | Ordinary contextual Back |
| Anchor | Fixed at selected saved Anchor, independent of head motion | Previous/next Anchor in creation order, with wrap; held Scroll keys repeat selection | Existing ordinary Tap at selected Anchor | Ordinary contextual Back |
| Anchor Settings | Follows head motion as in Normal | No action | Append current pointer position and save immediately, without app input | Remove newest Anchor and save immediately, without app Back; empty list does nothing |

In Anchor mode, entering selects the first Anchor by creation order. Scroll Down chooses the next and Scroll Up the previous. Head-motion page scrolling is disabled in Anchor mode regardless of its Normal-mode setting. In Normal, that saved head-motion scrolling setting retains its usual effect. Anchor Settings Scroll controls do nothing. Home and Lock retain their ordinary behavior; after navigation, apply the destination app's mode, and use Normal at EyeProjector Home.

### Coordinate Anchors and editing

An Anchor is only an **absolute screen position** on the projected app canvas. It does not identify an accessibility node or follow a control as the app layout changes. The same saved position is used through the existing projection/input coordinate mapping; no UI-tree matching, ancestor substitution, resource/label identity, clickable/action eligibility or automatic target relocation participates.

Each ordinary app has its own ordered list. Anchor Settings displays all saved positions, numbered by creation order. Tap appends to the end; Back removes from the end, giving last-in-first-out removal. Every successful add/remove is persisted immediately. A failed write must report failure rather than show an unsaved change as saved. Leaving Settings requires no additional save confirmation or chooser.

There are no Click/Hold Anchor types, held-Anchor contact toggle, registration long press or Click/Hold/Cancel menu. Tap uses its normal touch behavior at the current pointer. Ordinary user-held Tap/drag still owns its normal contact and terminal; removing the old Anchor Hold implementation must not break it.

There is no global keyboard-Anchor category. Keyboard visibility, current key labels and the IME package do not alter a coordinate Anchor. If a keyboard is shown at a saved point, an ordinary Tap affects whatever currently occupies that point; hidden keyboard controls are not invoked by identity and the keyboard is not opened automatically.

Old v0.3 descriptors do not contain the new coordinate lists. Do not guess positions by resolving old controls. New lists begin empty; historical preference data can remain inactive while source/evidence is archived. Preserve pairing, pin intent, permission choice and unrelated settings.

### Phone HID: pin, learn and operate

Bluetooth controllers connect to the Phone only. The pinned physical group and its input collections are dedicated to EyeProjector; unassigned inputs do not operate Android independently. Keep actual interception, saved pin intent, retry, explicit Unpin and profile reset, and wake/reconnection behavior distinct.

The assignment rows are **Tap, Scroll down, Scroll up, Back, Home, Lock/Wake and Mode**. Remove the Anchor row and combined Back/Lock/Home role. Back, Home and Lock are separate semantic actions rather than a built-in one/two/three-click navigation sequence.

| Assignment | Learning | Runtime |
| --- | --- | --- |
| Tap | Capture a single click only | Retain existing Tap/multi-tap/real hold/drag behavior |
| Scroll down / Scroll up | Capture a single click only | One direction action on press; holding repeats according to the active mode |
| Back / Home / Lock/Wake / Mode | Capture and distinguish short press, long press and multi-click | Resolve the key's assigned gesture set and perform exactly one matching action |

**Same-key gesture coexistence and timing (v0.4.2):** implemented by [#165](https://github.com/code2hack/EyeProjector/issues/165). Historical v0.4.1 checkpoints retain button-wide assignment exclusivity.

Within a device profile, **Back, Home, Lock/Wake and Mode** may assign different gestures of the same physical key to different actions. For example, short A → Back, long A → Home and double A → Mode coexist. A conflict is the same key plus the same gesture kind and multi-click count. Moving that exact key/gesture to another action replaces only the collided assignment; learning another gesture on A must leave its other assignments intact and visible. Each action row retains one learned binding.

**Tap, Scroll down and Scroll up keys are exclusive.** A physical key assigned to any of those actions cannot also serve another action or gesture. Assigning Tap/Scroll to a key moves that key from all previous assignments to the raw action. Assigning a discrete action on a raw-owned key replaces that raw assignment; subsequent distinct Back/Home/Lock/Mode gestures may coexist. Keep the existing move-on-conflict behavior and show the resulting rows accurately; no new confirmation flow is required.

Learning consumes its gesture without invoking the app or mode action, and still waits for the final quiet period to discover the complete gesture. Runtime evaluates all gestures assigned to the original key together. Waiting depends only on unresolved alternatives on that key:

| Assigned gesture pattern on one key | Runtime completion |
| --- | --- |
| SINGLE, with no longer assigned click pattern | Immediately on short release; this also applies when LONG shares the key |
| SINGLE and double-click | First short release waits through the 500 ms inter-click window; a qualifying second short release performs double only, while expiry after one performs single only |
| MULTI N, with no longer assigned click count still possible | Immediately on the Nth short release |
| MULTI N that is a prefix of a longer assigned click count | Wait only for that key's inter-click window; complete the longer gesture when resolved, or at expiry perform the binding for the exact completed count if assigned |
| LONG | At least 800 ms held, with one action on release and no short-prefix action |

An unbound completed click count performs no action. A single-only key remains immediate while another key has a pending ambiguity. A completed sequence retires before dispatch/reentry, so its next press begins a new sequence: four rapid clicks of a double-only binding produce two actions. One recognized long or multi-click sequence must not also invoke a shorter action. Tap and Scroll retain their existing learning/contact/repeat behaviors in the table; this change must not silently turn real Tap holds/drags or Scroll holds into deferred discrete commands.

Each physical HID device has its own persistent binding profile, including its learned gestures. Configuring one device does not overwrite another. Only one pinned device is active at a time; simultaneous HID operation is outside the current design. The existing device selection and Pin flow selects the corresponding profile. Unpinning or switching preserves saved profiles. Reset clears only the selected profile. Reconnect and restart restore the saved pin/profile intent. Profiles use actual stable device identity rather than transient Android input IDs; migration must retain recorded identities rather than guess them from whichever device is currently pinned.

Repeats, pending gestures and release tails belong to the original device, binding and press. Stop, connection/device loss, profile reset and device replacement retire that original input before another device/profile takes over; stale release/timer/learning callbacks must not operate the replacement. A later distinct input is handled normally. No invented action, default physical assignment or new hardware input grab is introduced.

Existing compatible Tap/Scroll bindings and pin intent are retained. Where a legacy single-button Anchor assignment is migrated, its short gesture becomes Mode. A legacy combined navigation assignment can preserve its single-click Back as Back; Home/Lock need explicit assignments and must not silently inherit multiple actions from one binding. The persistence migration must be explicit and tested, without resetting unrelated settings. Migration from the v0.4 global map retains each recorded device's bindings in its own profile, including mixed-device records, and keeps legacy data recoverable. Unpinning must not erase those records.

On awake glasses, the Phone sends a completed **Lock/Wake** gesture as the existing Lock command. On sleeping glasses, the same gesture requests wake once. If a button has short Back and long Lock/Wake, only the long press wakes the glasses. Existing saved Lock assignments retain their button and gesture under the new label. The binding applies to Phone HID only. The Rokid’s own gestures retain their native behavior. On the Rokid, the receiver asks its local shell helper to put the display to sleep. That helper also reads native pad and Function input. The separate ADB connection is for helper maintenance. [Rokid wireless ADB and helper recovery](#rokid-wireless-adb-and-helper-recovery)

### Per-app native layout scale

The icon long-press menu contains an editable numeric value and synchronized slider from **0.5× to 1.5×**. **1×** is the center and default. There is no extra Scale button below each icon and no pinch-panel navigation.

Dragging previews the requested value and commits on release. Numeric completion and discrete keyboard/accessibility adjustment commit an absolute value. The first committed edit selects/opens that app in the captured projection context; stale app/session work is not applied to a replacement.

Scale changes the app's **native projected layout**. Smaller values show smaller UI and more content across the Glasses; they do not add image margins or apply a crop/bitmap zoom. Requested profiles persist per app and restore on selection. Saved request and actual observed layout are distinct feedback. Invalid legacy values outside the supported range reset to 1×; an already settled identical restore avoids unnecessary reconfiguration.

The managed source captures the physical Phone density as its session baseline and changes only its own logical layout size, separately from fixed encoded-video geometry. No global Phone size/density, font scale or package-wide zoom setting is changed. Scaling must leave the physical Phone app view normal, survive the target app's process restart and return to the original projected baseline at 1×.

The Owner accepted the exercised WeChat 1× → 0.75× → Phone reopen/process restart → projected reopen → 1× sequence: **“Both views scale correctly now.”** This does not create independent app processes or guarantee arbitrary apps' global resource-cache behavior.

### Text entry and current-frame presentation

Focusing an editable field uses the real Phone IME on the projection display. Its visible keys must support normal insertion, deletion, selection and submission through the pointer/Tap route. The app layout must keep required keys reachable.

A completed decoded UI redraw must remain eligible for presentation when its target time has already passed. An age-only discard must not leave the final update of a static keyboard invisible. Late completed frames are presented promptly; future-frame pacing and ownership/Stop handling remain separate.

After that rendering correction, the Owner reported **“Typing is prompt and stays connected”** in the projected-keyboard follow-up. Earlier TCP/packet-write changes alone were insufficient. The result establishes the exercised keyboard behavior, not numeric optical latency or every app/IME operation.

## Lifecycle, compatibility and acceptance

Start, Stop, Connect, Disconnect and Forget share explicit ownership. Phone Stop, Glasses Disconnect, app exit and genuine failure release their owned sockets, capture/control children, virtual display, codecs, camera resources, input and sensor subscriptions. Async native retirement may remain pending; a submitted stop is not proof of release. Pairing and ordinary system Bluetooth state remain independent.

Opening the control panel from the projected icon grid and returning with Home preserve the live workspace. Back from the control panel explicitly disconnects. Rokid sleep pauses Phone video production. Temporary presentation detachment retains the connection and workspace. Actual peer, network or process loss follows recovery. No overall elapsed-time cutoff ends a healthy session. Startup and genuinely blocked resource operations retain their applicable finite bounds.

The Owner accepted v0.2 and the experiment and authorized publication/merge/cleanup after the camera, microphone, scaling and keyboard follow-ups. Run records retain the earlier failures and the distinction between implementation checks, device observations and Owner acceptance. Acceptance does not retroactively convert an old rejected candidate or an unexecuted matrix into a pass.

| Accepted observation | Scope |
| --- | --- |
| Managed projection with physical Phone off/locked | Exercised stock Fold6 configuration and source-directed input; not full-system deep suspend. |
| Ordinary-app Glasses camera preview | Exercised Douyin, Doubao, ChatGPT and WeChat contexts; upright WeChat after fresh app process. |
| Faster full-round-trip preview | Owner accepted the improvement; exact end-to-end camera latency unmeasured. |
| Automatic Glasses mic | Exercised dictation/voice-message inputs; system routing and endpoint compatibility still apply. |
| Projection-only native scale | Owner-confirmed WeChat appearance, restart stability and absolute return to 1×. |
| Native hold/head-drag | Owner accepted the approximately three-second native hold limit; longer HID hold works. |
| Keyboard follow-up | Owner-confirmed prompt typing and connection stability after late-frame rendering correction. |

Secure surfaces/DRM, app capture or multi-display policies, task reuse, camera-context caching, vendor IMEs, audio routing and OEM power behavior can limit compatibility. The current app workspace is not a cloned Android user or independent Application instance. Report specific unsupported combinations rather than claiming universal app/device support.

After a Rokid reboot or helper process loss, the user can start the helper again from the paired Phone or an authorized Glasses shell. Broader app, photo and video-call coverage, full DeviceIdle/deep-suspend behavior and precise optical, audio and camera latency remain open verification work.

### v0.4.3 device observations

On the Android 17 Fold6, the physical panel stayed off with keyguard showing while the same managed projection streamed moving content to the Rokid. The Rokid’s changing-frame count advanced from 93 to 213. Ordinary-app Glasses camera preview on Android 17 remains a separate device check.

On the physical pair, the Rokid enabled wireless debugging and reported its endpoint. When Android rejected the Phone key, the Fold6 showed the manual code field and the Rokid displayed the Wireless debugging subpage. The cold-start test reached its deadline after observing the prompt for 3.5 of the planned 7 seconds. A loopback ADB peer on the Fold6 verified wrong-code rejection, successful pairing and an authenticated connection with the saved key. First-time enrollment between the physical Fold6 and Rokid remains an open device check.
