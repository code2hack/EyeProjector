# EyeProjector

EyeProjector runs supported Android apps on a Phone-owned workspace and projects them directly to smart glasses, with head pointing, native/HID input, a Glasses-fed virtual camera and native Bluetooth audio.

**v0.2 is Owner-accepted.** The managed-display path supports the exercised locked/blank physical Phone configuration, ordinary-app Glasses camera previews, automatic Glasses microphone routing and projection-only native layout scaling. The accepted keyboard fix presents completed late redraws instead of leaving a stale picture.

For current v0.3 development, Bluetooth input controllers connect **only to the Phone**. The Phone owns pinning, learned Tap/Scroll/Anchor bindings and the combined Back / Lock / Home key. The Glasses have no HID binding screen or local HID assignment runtime; they retain native Rokid input, receive completed Phone controls and show the Anchor chooser. Native Bluetooth audio is unchanged. Current v0.3 real-device acceptance remains pending.

## Start here

- [SPEC.md](SPEC.md): current behavior, controls and compatibility limits.
- [Managed-display setup](docs/versions/v0.2/managed-display.md): Shizuku/platform prerequisites and the current Glasses-local helper bootstrap.
- [v0.2 run record](docs/runs/v0.2.md): Owner acceptance and measured versus unmeasured scope.
- [v0.2 release](https://github.com/code2hack/EyeProjector/releases/tag/v0.2): published source and APKs.
- [RUNBOOK.md](RUNBOOK.md): engineering toolchain and baseline build/debug procedures.
- [AGENTS.md](AGENTS.md): agent roles, coordination and publication.

The build contains `directhost` (Phone), `directrg` (Glasses), `protocol` and `hostprobe` (controlled fixtures). The advanced managed/virtual-camera path requires supported Android framework APIs and an authorized backend. The stock native hold limit is approximately three seconds. Phone HID supports longer holds.

## Start the Rokid helper from the Phone

Open EyeProjector on both devices and tap **ADB** on the paired Phone. The Rokid receiver enables wireless debugging and sends its IP and active ADB connection port to the Phone. Enabling the switch requires the one-time Android `WRITE_SECURE_SETTINGS` grant for the Rokid receiver. Android may also ask to trust the current Wi-Fi network.

If Android asks to authorize the Phone’s ADB key, EyeProjector shows a code field on the Phone and opens **Wireless debugging** on the Rokid. On the glasses, choose **Pair device with pairing code**. Enter those six digits on the Phone and tap **Pair and connect**. If the pairing port is not discovered automatically, enter the port shown beside the code. Later connections use the saved key while it remains authorized.

After the Phone shows **ADB connected**, tap **Check/Start helper** to check the native pad and power helper and start it after a glasses reboot. **Open and connect 5555** optionally switches to Android’s legacy unencrypted TCP transport on the same glasses. The helper also works over the encrypted wireless connection.

Private identities, device addresses, credentials and development runtime records stay outside public source. Historical v0.1 behavior remains in [its run record](docs/runs/v0.1.md).
