# EyeProjector v0.4.3

The December 5 implementation extends the existing v0.4.3 display, camera and wireless ADB work. The Owner approved the navigation table and asked the Rokid service to report Android screen-off and screen-on events. The integration branch is `version/v0.4.3`. Its starting commit for this work is `8d2b833273a21d6b4b637ca11db5715cf4affc7e`.

| Issue | Outcome |
| --- | --- |
| [#172](https://github.com/code2hack/EyeProjector/issues/172) | An opaque black Rokid control panel and one saved switch that reverses both axes of head movement and the direction of head-motion edge scrolling. |
| [#173](https://github.com/code2hack/EyeProjector/issues/173) | Consistent Back and Home destinations for the projected grid and local panel. Back from the panel disconnects and returns to the Rokid launcher. |
| [#174](https://github.com/code2hack/EyeProjector/issues/174) | The Rokid reports Android sleep and wake. The Phone pauses and resumes capture, encoding and video transmission while preserving the original workspace and wake path. |
| [#178](https://github.com/code2hack/EyeProjector/issues/178) | Only the active Phone HID profile’s Lock/Wake gesture can wake sleeping glasses from a key press. Existing Lock assignments carry forward. |

Each issue can start from the same branch. #172 owns panel appearance and pointer settings, #173 owns navigation and explicit exit, #174 owns power reporting and the video session, and #178 owns Phone HID key admission and the binding label. The Manager integrates the independently reviewed changes and verifies their behavior together.

## Verification

Run the affected host and Android checks. On a matched Phone and Rokid, verify panel opacity over bright video, pointer direction and persistence, all four navigation transitions, and original-session disconnect. With moving content, compare capture, encoder, video transport and visible output across sleep and wake. Check native Lock, HID Lock, idle sleep, Fold6 screen lock, wake by Lock/Wake, continued sleep after other HID gestures and Stop while paused. Record which cases were exercised on each display path. [Run record](../../runs/v0.4.3.md)
