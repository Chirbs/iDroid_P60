# Camera2 capture on the D27 guest

Build the arm64e guest provider with `scripts/build-camera.sh` before
`scripts/build-apk.sh`. The APK carries the provider. Before booting a new or
existing firmware root, the app enumerates front and rear Camera2 YUV outputs.

## The lenses

The guest's graph offers the lenses this phone has, by the byte the kernel's camera device
carries (fwprep's `iDroidStream`; the app's `CameraLink`):

| Byte | The guest's device | What the app opens |
| --- | --- | --- |
| 5 | Back Camera | the back camera at 1x |
| 6 | Back Ultra Wide Camera | the back camera at its widest zoom (a logical camera that reaches below 1x switches to its ultra wide lens) |
| 8 | Back Telephoto Camera | the back camera at its longest lens (the zoom whose ratio is the telephoto's focal length over the wide one) |
| 7 | Front Camera | the front camera |

Each is a stream of its own: `FigCaptureStream` with the port type the graph matches it by
(`PortTypeBack`, `PortTypeBackSuperWide`, `PortTypeBackTelephoto`, `PortTypeFront`), so the
Camera app's lens ring offers whichever the phone can serve. The profile keeps a lens only where
it can be served: fwprep leaves out a lens whose device, session presets or geometry it cannot
give the stream, and the app answers with no camera at all where Camera2 does not reach the lens
(a telephoto that is not a physical camera of the back camera, say).

The ultra wide and the telephoto are the back camera at a zoom, not a sensor of their own: the
colour and the picture come from the graph's Back stream, and the lens is what the back camera
does there. A phone whose back camera is not logical (no physical cameras named, or all of the
same focal length) therefore has one back lens, and its 1x. It is `CameraLink.longestZoom` and
`CameraLink.widestZoom` that decide, from `LENS_INFO_AVAILABLE_FOCAL_LENGTHS` and the physical
cameras' own.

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
