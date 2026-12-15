# Camera2 capture on the D27 guest

Build the arm64e guest provider with `scripts/build-camera.sh` before
`scripts/build-apk.sh`. The APK carries the provider. Before booting a new or
existing firmware root, the app enumerates front and rear Camera2 YUV outputs.

## The lenses

The guest's graph offers the lenses this phone has, by the byte the kernel's camera device
carries (fwprep's `iDroidStream`; the app's `CameraLink`):

| Byte | The guest's device | What the app opens |
| --- | --- | --- |
| 5 | Back Camera | the phone's logical back camera |
| 6 | Back Ultra Wide Camera | that camera's shortest-focal-length physical camera, by its own id |
| 8 | Back Telephoto Camera | that camera's longest-focal-length physical camera, by its own id |
| 7 | Front Camera | the front camera |

Each is a stream of its own: `FigCaptureStream` with the port type the graph matches it by
(`PortTypeBack`, `PortTypeBackSuperWide`, `PortTypeBackTelephoto`, `PortTypeFront`), so the
Camera app's lens ring offers whichever the phone can serve. The profile keeps a lens only where
it can be served: fwprep leaves out a lens whose device, session presets or geometry it cannot
give the stream, and the app answers with no camera at all where Camera2 does not reach the lens
(a telephoto that is not a physical camera of the back camera, say).

The ultra wide and the telephoto are the logical back camera's own physical cameras
(`getPhysicalCameraIds()`), each streamed from its own id. They are deliberately not reached by
asking the logical camera for a `CONTROL_ZOOM_RATIO` below 1x or above its longest lens: that is
a request for the phone's own HAL to switch lenses inside a capture request, and this phone's HAL
stops delivering frames when it is asked to — the graph then hangs and CMCapture ends the daemon
on a breakpoint (the "Timed out stopping in the camera capture graph" trap). Opening the physical
camera is a lens of its own with no HAL switch, which is also why a lens change is a new Camera2
device rather than a zoom.

A phone whose back camera is not logical (no physical cameras named, or all of them at the same
focal length) therefore has one back lens, its 1x. `CameraLink.beyondPhysicalId` is the rule: the
shortest focal length is the ultra wide, the longest the telephoto.

## The rest

fwprep configures the D27 capture profile from that root, installs the provider
and publishes its IOKit services. The app keeps the profile found on first setup alongside the
configured file so later upgrades can regenerate either lens. It selects JPEG
when the guest user has not previously chosen an encoding. A first camera request prompts for
Android camera access.

The bridge sends NV12 preview and still buffers over a local socket. If Camera2
rejects the paired streams, it uses preview frames for still capture. The guest
preview sink converts NV12 without changing other compositor layers.

On a foreground device, close the guest Camera and run
`python3 spikes/camera/test-stream.py --package dev.idroid.panel` to exercise each lens the
inventory has (back, front, and the ultra wide and telephoto where the app found them).
