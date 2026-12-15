// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"github.com/blacktop/go-plist"
)

type cameraLens struct {
	Width, Height                       int
	PixelSize, FocalLength, LensFNumber *float64
	HasAutoFocus                        *bool
}

const cameraProfile = "System/Library/PrivateFrameworks/CMCapture.framework/D27/AVCaptureSession.plist"

// The iPad's (iPad14,1, board J310), which CMCapture itself reads there.
const padCameraProfile = "System/Library/PrivateFrameworks/CMCapture.framework/J310/AVCaptureSession.plist"

// The lens names the app's inventory uses, and what the guest provider makes of each: the stream
// byte its open of the kernel's device sends the app (iDroidStream) and the Fig port type its
// stream answers (iDroidPortType). Both back lenses are the back camera at a zoom ratio (the app's
// CameraLink.widestZoom and CameraLink.longestZoom): the ultra wide at its widest, the telephoto at
// its longest. Their D27 devices are the profile's own where it has them.
const (
	backCamera      = "Back Camera"
	ultraWideCamera = "Back Ultra Wide Camera"
	telephotoCamera = "Back Telephoto Camera"
	frontCamera     = "Front Camera"
)

// An iPad's only front camera (Center Stage), which becomes the "Front Camera".
const padFrontCamera = "Front Ultra Wide Camera"

var cameraLensKinds = map[string]struct {
	stream int
	port   string
}{
	backCamera:      {5, "PortTypeBack"},
	ultraWideCamera: {6, "PortTypeBackSuperWide"},
	telephotoCamera: {8, "PortTypeBackTelephoto"},
	frontCamera:     {7, "PortTypeFront"},
}

// profileLensName is the inventory's name of the D27 profile device `unique`, or "" for none: the
// wide lenses by their own names, and each back lens by any name that says so. A device named for
// two lenses at once (a "Back Dual Wide Camera", a "Back Triple Camera") is a virtual one over the
// others and is never a lens of its own.
func profileLensName(unique string) string {
	switch unique {
	case backCamera, frontCamera, ultraWideCamera, telephotoCamera:
		return unique
	}
	folded := strings.ToLower(strings.ReplaceAll(unique, " ", ""))
	if !strings.HasPrefix(folded, "back") || strings.Contains(folded, "dual") || strings.Contains(folded, "triple") {
		return ""
	}
	switch {
	case strings.Contains(folded, "ultrawide"), strings.Contains(folded, "superwide"):
		return ultraWideCamera
	case strings.Contains(folded, "tele"):
		return telephotoCamera
	}
	return ""
}

// A back lens the profile has no device of takes the back camera's: its keys and session presets,
// which this lens's own formats then replace. (An S24 Ultra's firmware has an ultra wide device
// without presets of its own; an iPhone 14's — the D27 profile — has no telephoto device at all.)
func cloneBackDevice(back map[string]any, unique string) map[string]any {
	clone := map[string]any{}
	for key, value := range back {
		clone[key] = value // the lens's own maps are replaced below
	}
	clone["uniqueName"] = unique
	return clone
}

// A device the profile was given and cannot use is taken back out of it.
func removeDevice(entries *[]map[string]any, at int) {
	*entries = append((*entries)[:at], (*entries)[at+1:]...)
}

func cameraCmd(args []string) error {
	if len(args) != 3 {
		return fmt.Errorf("camera needs ROOT PROVIDER CAPABILITIES.json")
	}
	var lenses map[string]cameraLens
	inventory, err := os.ReadFile(args[2])
	if err != nil {
		return err
	}
	if err := json.Unmarshal(inventory, &lenses); err != nil {
		return err
	}
	for name, lens := range lenses {
		if _, known := cameraLensKinds[name]; !known || lens.Width <= 0 || lens.Height <= 0 ||
			lens.Width > 4096 || lens.Height > 4096 || lens.Width*lens.Height > 4096*3072 || (lens.Width|lens.Height)&1 != 0 {
			return fmt.Errorf("unsupported camera %q geometry %dx%d", name, lens.Width, lens.Height)
		}
	}
	root := args[0]
	// An iPad root has its own board's profile (and, after this, our D27 copy of it).
	path := filepath.Join(root, padCameraProfile)
	if _, err := os.Stat(path); os.IsNotExist(err) {
		path = filepath.Join(root, cameraProfile)
	}
	original := path + ".idroid-original"
	source, err := os.ReadFile(original)
	if os.IsNotExist(err) {
		source, err = os.ReadFile(path)
		if err == nil {
			err = writeFileAtomic(original, source)
		}
	}
	if err != nil {
		return err
	}
	profile, err := configureCameraProfile(source, lenses)
	if err != nil {
		return err
	}
	module, err := os.ReadFile(args[1])
	if err != nil {
		return err
	}
	if len(module) == 0 {
		return fmt.Errorf("empty camera provider")
	}
	target := filepath.Join(root, "System/Library/MediaCapture/ISP.mediacapture")
	if err = os.MkdirAll(filepath.Dir(target), 0755); err != nil {
		return err
	}
	if err = writeCameraFile(target, module); err != nil {
		return err
	}
	if err = writeCameraFile(path, profile); err != nil {
		return err
	}
	if provided := filepath.Join(root, cameraProfile); provided != path {
		if err = os.MkdirAll(filepath.Dir(provided), 0755); err != nil {
			return err
		}
		if err = writeCameraFile(provided, profile); err != nil {
			return err
		}
	}
	if err = defaultCameraEncoding(root); err != nil {
		return err
	}
	return publishCameraServices(filepath.Join(root, registryDir, registryFile))
}

func configureCameraProfile(source []byte, lenses map[string]cameraLens) ([]byte, error) {
	var profile map[string]any
	if _, err := plist.Unmarshal(source, &profile); err != nil {
		return nil, err
	}
	devices, _ := profile["AVCaptureDevices"].([]any)
	// The profile's back camera, which its other back lenses are built from, and whether it has
	// a front camera of its own (an iPad's is named otherwise).
	var backDevice map[string]any
	hasFront := false
	for _, entry := range devices {
		device, _ := entry.(map[string]any)
		switch unique, _ := device["uniqueName"].(string); unique {
		case backCamera:
			backDevice = device
		case frontCamera:
			hasFront = true
		}
	}
	if backDevice == nil && len(lenses) > 0 {
		return nil, fmt.Errorf("the D27 firmware has no D27 back camera")
	}
	var active []any
	seen := map[string]bool{}
	// The lenses the profile has no device of, by the name it takes there. The back camera's
	// device is their starting point; each takes its own formats below.
	added := map[string]map[string]any{}
	var entries []map[string]any
	for _, entry := range devices {
		entries = append(entries, entry.(map[string]any))
	}
	for _, name := range []string{ultraWideCamera, telephotoCamera} {
		if _, ok := lenses[name]; !ok {
			continue
		}
		present := false
		for _, device := range entries {
			if unique, _ := device["uniqueName"].(string); profileLensName(unique) == name {
				present = true
			}
		}
		if !present {
			device := cloneBackDevice(backDevice, name)
			entries = append(entries, device)
			added[name] = device
			fmt.Fprintf(os.Stderr, "camera: the D27 profile has no %s; the back camera's device stands in\n", name)
		}
	}
	for i := 0; i < len(entries); i++ {
		device := entries[i]
		unique, _ := device["uniqueName"].(string)
		name := profileLensName(unique)
		if unique == padFrontCamera && !hasFront {
			// Presented as the phone's front camera: under its own name, with the phone's port
			// type, iPadOS never opened it. Its distortion correction is the Apple ISP's.
			name = frontCamera
			device["uniqueName"] = name
			delete(device, "geometricDistortionCorrection")
			delete(device, "GeometricDistortionCorrectionExpandsImageDimensions")
		}
		lens, ok := lenses[name]
		if !ok || seen[name] {
			continue
		}
		seen[name] = true
		multi, _ := device["MultiStream"].(map[string]any)
		presets, _ := multi["AVCaptureSessionPresets"].(map[string]any)
		if len(presets) == 0 && (name == ultraWideCamera || name == telephotoCamera) {
			// A device with no presets of its own (an S24 Ultra's ultra wide, and every lens the
			// profile had no device of): the back camera's names, each set to this lens's own
			// format and rates below.
			backMulti, _ := backDevice["MultiStream"].(map[string]any)
			backPresets, _ := backMulti["AVCaptureSessionPresets"].(map[string]any)
			presets = map[string]any{}
			for p := range backPresets {
				presets[p] = map[string]any{}
			}
		}
		if len(presets) == 0 {
			if name == ultraWideCamera || name == telephotoCamera { // optional: only this lens is left out
				fmt.Fprintf(os.Stderr, "camera: %s has no D27 session presets; left out\n", name)
				delete(seen, name)
				// A device added above is the only one with this name (the profile had none), so
				// the lens's presence in `added` is what says the entry is ours to take back.
				if _, isAdded := added[name]; isAdded {
					delete(added, name)
					removeDevice(&entries, i)
					i--
				}
				continue
			}
			return nil, fmt.Errorf("%s has no D27 session presets", name)
		}
		format := fmt.Sprintf("%dx%d", lens.Width, lens.Height)
		video := format
		formats := map[string]any{"Common": map[string]any{}, format: map[string]any{
			"Width": lens.Width, "Height": lens.Height, "CaptureStreamFormat": format, "MaxFrameRateOverride": 30}}
		if lens.Width >= 1280 && lens.Height >= 720 {
			video = "720p30"
			formats[video] = map[string]any{"Width": 1280, "Height": 720, "CaptureStreamFormat": format, "MaxFrameRateOverride": 30}
		}
		for p := range presets {
			if p == "Common" {
				continue
			}
			f := video
			if strings.Contains(p, "Photo") {
				f = format
			}
			presets[p] = map[string]any{"DeviceFormat": f, "MinFrameRate": 15, "MaxFrameRate": 30}
		}
		device["stillImageNoiseReductionAndFusionScheme"] = 0
		device["MultiStream"] = map[string]any{"AVCaptureSessionPresets": presets, "AVCaptureDeviceFormats": formats,
			"FigCaptureStreamFormats": map[string]any{format: map[string]any{"SensorWidth": lens.Width, "SensorHeight": lens.Height, "MaxFrameRate": 30}}}
		if lens.HasAutoFocus != nil {
			device["hasAutoFocus"] = *lens.HasAutoFocus
			if !*lens.HasAutoFocus {
				device["smoothAutoFocusSupported"] = false
			}
		}
		props := map[string]any{}
		for key, value := range map[string]*float64{"PixelSize": lens.PixelSize, "FocalLength": lens.FocalLength, "LensFNumber": lens.LensFNumber} {
			if value != nil {
				props[key] = *value
			}
		}
		device["iDroidLensProperties"] = props
		kind := cameraLensKinds[name]
		device["iDroidStream"] = kind.stream
		device["iDroidPortType"] = kind.port
		active = append(active, device)
	}
	// The back camera and the front one are what the graph needs; a back lens it cannot be given
	// (no device, no session presets, no geometry the stream takes) is left out of the profile
	// alone, and the guest's graph then offers the lenses it has.
	if !seen[backCamera] || !seen[frontCamera] {
		return nil, fmt.Errorf("no matching D27 profile for the available lenses")
	}
	profile["AVCaptureDevices"] = active
	// Trim the firmware's large initial camera memory pools and turn off Apple-ISP/Neural
	// effects (Portrait blur/lighting, SemanticRendering, SoftISP, SmartCamera) that the
	// Camera2 NV12 passthrough never uses, so cameracaptured fits alongside iOS on 8 GB
	// phones without pinning hundreds of megabytes or prewarming unused compute shaders.
	if common, ok := profile["AVCaptureDeviceCommonSettings"].(map[string]any); ok {
		if _, ok := common["initialMemoryPoolSizeDistributionsMB"].(map[string]any); ok {
			common["initialMemoryPoolSizeDistributionsMB"] = map[string]any{
				"Default": 8, "RealTime": 24, "WriteCombine": 4,
			}
		}
		for _, k := range []string{
			"BackgroundBlurSupported", "BackgroundReplacementSupported",
			"ReactionEffectsSupported", "StudioLightingSupported",
			"smartCameraSupported", "softISPSupported",
			"livePhotoVitalityScoringSupported", "objectDetectionSupported",
			"faceTrackingSupported",
		} {
			if _, ok := common[k]; ok {
				common[k] = false
			}
		}
		if _, ok := common["SemanticRenderingVersion"]; ok {
			common["SemanticRenderingVersion"] = 0
		}
	}
	return plist.Marshal(profile, plist.BinaryFormat)
}

func writeCameraFile(path string, data []byte) error {
	old, err := os.ReadFile(path)
	if err == nil && bytes.Equal(old, data) {
		return nil
	}
	if err != nil && !os.IsNotExist(err) {
		return err
	}
	return writeFileAtomic(path, data)
}

// The D27 software capture path can encode JPEG. Only seed the default when
// the guest user has not already selected a capture format.
func defaultCameraEncoding(root string) error {
	path := filepath.Join(root, "private/var/mobile/Library/Preferences/com.apple.camera.plist")
	prefs := map[string]any{}
	raw, err := os.ReadFile(path)
	if err == nil {
		if _, err = plist.Unmarshal(raw, &prefs); err != nil {
			return err
		}
	} else if !os.IsNotExist(err) {
		return err
	}
	if _, ok := prefs["CAMUserPreferenceCaptureEncodingBehavior"]; ok {
		return nil
	}
	prefs["CAMUserPreferenceCaptureEncodingBehavior"] = 1
	// CameraUI otherwise migrates Most Compatible back to High Efficiency
	// on first launch, requesting a file type the software encoder lacks.
	prefs["CAMUserPreferenceDidPerformSpatialOverCaptureHighEfficiencyUpgrade"] = true
	out, err := plist.Marshal(prefs, plist.BinaryFormat)
	if err != nil {
		return err
	}
	if err = os.MkdirAll(filepath.Dir(path), 0755); err != nil {
		return err
	}
	return writeFileAtomic(path, out)
}

func publishCameraServices(path string) error {
	tree, err := readRegistry(path)
	if err != nil {
		return err
	}
	_, children, _ := registryNodes(tree)
	for _, child := range children {
		platform, services, _ := registryNodes(child)
		class, _ := platform.get("class")
		if class != vStr("AppleARMPE") {
			continue
		}
		ids := &ids{maxRegistryID(tree) + 1}
		for _, s := range cameraServices(ids) {
			idx := -1
			for i, entry := range services {
				node, _, _ := registryNodes(entry)
				cls, _ := node.get("class")
				if cls == vStr(s.class) {
					id, _ := node.get("id")
					v, ok := id.(vNum)
					if !ok {
						return fmt.Errorf("invalid %s service ID", s.class)
					}
					s.id = uint64(v)
					idx = i
					break
				}
			}
			if idx < 0 {
				services = append(services, nodeValue(s))
			} else {
				services[idx] = nodeValue(s)
			}
		}
		platform.set("children", services)
		return writeCameraFile(path, serializeRegistry(tree))
	}
	return fmt.Errorf("camera registry has no AppleARMPE")
}
