# EyeProjector v0.4.4

The Fold6 owns the projected Android workspace. After a hotspot interruption the paired Rokid should reconnect to the same virtual display and running app if the Phone still has them. If the workspace was lost, an outstanding request to project may start a fresh workspace. An explicit Stop, Disconnect, panel exit or Forget ends that request.

## Scope

- Keep the workspace independent of the media connection. Release the failed connection, its video producer and its input state. A sleeping receiver keeps video paused.
- On a fresh authenticated connection, identify the requested Phone owner and the new receiver attachment. Retire the prior attachment before accepting input or sending fresh video. The receiver resamples screen power and rebuilds its decoder from current geometry, configuration and a fresh keyframe.
- Recover from a lost failure notification and from a control reply that still describes the old stream as live. The Phone may keep a valid workspace while its old socket appears established. Connectivity loss alone does not mean the user pressed Stop.
- Exercise managed and legacy display ownership, deferred callbacks, repeated recovery, lost replies, genuine workspace loss and explicit exit. Test both applications together and record whether a check used host transport, Android, or physical hardware.

The integration branch is `version/v0.4.4`, based on released v0.4.3. Physical installation or interruption of an in-use hotspot is a separate device operation.

## Implementation

- The Phone retains the display and running task while replacing the media connection. It finishes a held touch on the original input target before letting the replacement use that display. [Phone workspace recovery, issue #182](https://github.com/code2hack/EyeProjector/issues/182)
- The Rokid obtains current state from the paired Phone, opens a new stream and rebuilds its decoder. Either app can stream to a v0.4.3 peer during an upgrade. Retaining the workspace across a media outage requires both apps to support the new attachment request. [Rokid reconnection, issue #183](https://github.com/code2hack/EyeProjector/issues/183)

The [v0.4.4 verification record](../../runs/v0.4.4.md) describes the hotspot reproduction and the Android results.
