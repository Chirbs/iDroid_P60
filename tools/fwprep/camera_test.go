// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestCameraInstallAndUpgrade(t *testing.T) {
	root := t.TempDir()
	profilePath := filepath.Join(root, cameraProfile)
	if err := os.MkdirAll(filepath.Dir(profilePath), 0755); err != nil {
		t.Fatal(err)
	}
	var devices []any
	for _, name := range []string{"Back Camera", "Front Camera"} {
		devices = append(devices, map[string]any{"uniqueName": name, "MultiStream": map[string]any{"AVCaptureSessionPresets": map[string]any{"Common": map[string]any{}, "Photo": map[string]any{}, "Video": map[string]any{}}}})
	}
	if err := writePlist(profilePath, map[string]any{
		"AVCaptureDevices": devices,
		"AVCaptureDeviceCommonSettings": map[string]any{
			"initialMemoryPoolSizeDistributionsMB": map[string]any{"Default": 100, "RealTime": 200, "WriteCombine": 50},
			"BackgroundBlurSupported":              true,
			"SemanticRenderingVersion":             3,
			"softISPSupported":                     true,
		},
	}); err != nil {
		t.Fatal(err)
	}
	tree := filepath.Join(t.TempDir(), "DeviceTree")
	if err := os.WriteFile(tree, tinyTree(), 0644); err != nil {
		t.Fatal(err)
	}
	if err := installRegistry(root, tree); err != nil {
		t.Fatal(err)
	}
	// Older local IPSW installs retain only the generated registry.
	if err := os.Remove(filepath.Join(root, registryDir, registryTree)); err != nil {
		t.Fatal(err)
	}
	module := filepath.Join(t.TempDir(), "provider")
	caps := filepath.Join(t.TempDir(), "caps.json")
	run := func(payload, inventory string) {
		t.Helper()
		if err := os.WriteFile(module, []byte(payload), 0644); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(caps, []byte(inventory), 0644); err != nil {
			t.Fatal(err)
		}
		if err := cameraCmd([]string{root, module, caps}); err != nil {
			t.Fatal(err)
		}
	}
	read := func(path string) []byte {
		t.Helper()
		b, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		return b
	}
	original := read(profilePath)
	// Both are what fwprep needs (a back camera and a front one); the second is the same
	// inventory written again, as a boot's rewrite of the profile is.
	rear := `{"Back Camera":{"width":4096,"height":3072},"Front Camera":{"width":3264,"height":2448}}`
	both := rear
	run("first", rear)
	registry := filepath.Join(root, registryDir, registryFile)
	first := read(registry)
	run("first", rear)
	if !bytes.Equal(first, read(registry)) {
		t.Fatal("second boot changed service IDs or duplicated services")
	}
	pref := filepath.Join(root, "private/var/mobile/Library/Preferences/com.apple.camera.plist")
	var defaults struct {
		CAMUserPreferenceCaptureEncodingBehavior                           int
		CAMUserPreferenceDidPerformSpatialOverCaptureHighEfficiencyUpgrade bool
	}
	if _, err := plist.Unmarshal(read(pref), &defaults); err != nil || defaults.CAMUserPreferenceCaptureEncodingBehavior != 1 || !defaults.CAMUserPreferenceDidPerformSpatialOverCaptureHighEfficiencyUpgrade {
		t.Fatalf("first-launch encoding preferences = %+v, error %v", defaults, err)
	}
	if err := writePlist(pref, map[string]any{"CAMUserPreferenceCaptureEncodingBehavior": 2, "other": true}); err != nil {
		t.Fatal(err)
	}
	chosen := read(pref)
	run("updated", both)
	if !bytes.Equal(chosen, read(pref)) {
		t.Fatal("upgrade replaced user preferences")
	}
	if !bytes.Equal(original, read(profilePath+".idroid-original")) {
		t.Fatal("upgrade replaced source profile")
	}
	if string(read(filepath.Join(root, "System/Library/MediaCapture/ISP.mediacapture"))) != "updated" {
		t.Fatal("provider was not upgraded")
	}
	var got map[string]any
	if _, err := plist.Unmarshal(read(profilePath), &got); err != nil {
		t.Fatal(err)
	}
	if len(got["AVCaptureDevices"].([]any)) != 2 {
		t.Fatal("upgrade lost the front camera")
	}
	common := got["AVCaptureDeviceCommonSettings"].(map[string]any)
	pools := common["initialMemoryPoolSizeDistributionsMB"].(map[string]any)
	if pools["RealTime"] != uint64(24) || common["BackgroundBlurSupported"] != false || common["SemanticRenderingVersion"] != uint64(0) {
		t.Fatalf("common camera settings not trimmed: %#v", common)
	}
	for _, class := range []string{"AppleCamera", "AppleM2ScalerCSCDriver"} {
		if !bytes.Contains(first, []byte(class)) {
			t.Fatalf("missing registry class %s", class)
		}
	}
}

func TestCameraUltraWide(t *testing.T) {
	presets := func() map[string]any {
		return map[string]any{"AVCaptureSessionPresets": map[string]any{"Common": map[string]any{}, "Photo": map[string]any{}}}
	}
	profile := func(names ...string) []byte {
		var devices []any
		for _, name := range names {
			devices = append(devices, map[string]any{"uniqueName": name, "MultiStream": presets()})
		}
		b, err := plist.Marshal(map[string]any{"AVCaptureDevices": devices}, plist.BinaryFormat)
		if err != nil {
			t.Fatal(err)
		}
		return b
	}
	lens := cameraLens{Width: 4080, Height: 3060}
	three := map[string]cameraLens{"Back Camera": lens, "Front Camera": lens, ultraWideCamera: lens}
	out, err := configureCameraProfile(profile("Back Camera", "Back Dual Wide Camera", "Back Ultra Wide Camera", "Front Camera"), three)
	if err != nil {
		t.Fatal(err)
	}
	var got struct{ AVCaptureDevices []map[string]any }
	if _, err := plist.Unmarshal(out, &got); err != nil {
		t.Fatal(err)
	}
	streams := map[string]uint64{}
	for _, d := range got.AVCaptureDevices {
		streams[d["uniqueName"].(string)] = d["iDroidStream"].(uint64)
	}
	if len(streams) != 3 || streams["Back Camera"] != 5 || streams["Back Ultra Wide Camera"] != 6 || streams["Front Camera"] != 7 {
		t.Fatalf("streams = %v", streams)
	}
	// A profile without an ultra wide device gets one from the back camera's, as any back lens
	// the profile has no device of does.
	if out, err = configureCameraProfile(profile("Back Camera", "Front Camera"), three); err != nil {
		t.Fatal(err)
	}
	var threeDevices struct{ AVCaptureDevices []map[string]any }
	if _, err := plist.Unmarshal(out, &threeDevices); err != nil || len(threeDevices.AVCaptureDevices) != 3 {
		t.Fatalf("without the device: %d devices, error %v", len(threeDevices.AVCaptureDevices), err)
	}
	for _, d := range threeDevices.AVCaptureDevices {
		if d["uniqueName"] == ultraWideCamera && d["iDroidStream"] != uint64(6) {
			t.Fatalf("the added ultra wide is not stream 6: %v", d["iDroidStream"])
		}
	}
	// The inventory of a phone with one back lens keeps the profile's two.
	if out, err = configureCameraProfile(profile("Back Camera", "Front Camera"), map[string]cameraLens{"Back Camera": lens, "Front Camera": lens}); err != nil {
		t.Fatal(err)
	}
	var two struct{ AVCaptureDevices []map[string]any }
	if _, err := plist.Unmarshal(out, &two); err != nil || len(two.AVCaptureDevices) != 2 {
		t.Fatalf("one back lens: %d devices, error %v", len(two.AVCaptureDevices), err)
	}
	for name, want := range map[string]string{"Back SuperWide Camera": ultraWideCamera, "Back Dual Wide Camera": "", "Back Triple Camera": "", "Front Camera": "Front Camera", "Back Telephoto Camera": telephotoCamera} {
		if got := profileLensName(name); got != want {
			t.Errorf("profileLensName(%q) = %q, want %q", name, got, want)
		}
	}
}

// D27 on an S24 Ultra: the ultra wide device has no session presets of its own. It takes the
// back camera's names.
func TestCameraUltraWideWithoutPresets(t *testing.T) {
	device := func(name string, presets bool) map[string]any {
		multi := map[string]any{}
		if presets {
			multi["AVCaptureSessionPresets"] = map[string]any{"Common": map[string]any{}, "Photo": map[string]any{}, "High": map[string]any{}}
		}
		return map[string]any{"uniqueName": name, "MultiStream": multi}
	}
	lens := cameraLens{Width: 4080, Height: 3060}
	three := map[string]cameraLens{"Back Camera": lens, "Front Camera": lens, ultraWideCamera: lens}
	build := func(devices ...any) []map[string]any {
		b, err := plist.Marshal(map[string]any{"AVCaptureDevices": devices}, plist.BinaryFormat)
		if err != nil {
			t.Fatal(err)
		}
		out, err := configureCameraProfile(b, three)
		if err != nil {
			t.Fatal(err)
		}
		var got struct{ AVCaptureDevices []map[string]any }
		if _, err := plist.Unmarshal(out, &got); err != nil {
			t.Fatal(err)
		}
		return got.AVCaptureDevices
	}
	got := build(device("Back Camera", true), device("Back Ultra Wide Camera", false), device("Front Camera", true))
	if len(got) != 3 {
		t.Fatalf("%d devices, want 3", len(got))
	}
	for _, d := range got {
		if d["uniqueName"] != "Back Ultra Wide Camera" {
			continue
		}
		presets := d["MultiStream"].(map[string]any)["AVCaptureSessionPresets"].(map[string]any)
		if _, ok := presets["Photo"]; !ok || len(presets) != 3 {
			t.Fatalf("ultra wide presets = %v", presets)
		}
	}
}

// D27 on an iPhone 14 has no telephoto device at all: the lens the app reports as the back
// camera's longest zoom takes the back camera's device, with its own port type and format.
func TestCameraTelephotoAdded(t *testing.T) {
	presets := func() map[string]any {
		return map[string]any{"AVCaptureSessionPresets": map[string]any{
			"Common": map[string]any{}, "Photo": map[string]any{}, "High": map[string]any{"MinFrameRate": 24}}}
	}
	var devices []any
	for _, name := range []string{"Back Camera", "Back Dual Wide Camera", "Front Camera"} {
		devices = append(devices, map[string]any{"uniqueName": name, "MultiStream": presets(),
			"stillImageNoiseReductionAndFusionScheme": 3, "hasAutoFocus": true})
	}
	source, err := plist.Marshal(map[string]any{"AVCaptureDevices": devices}, plist.BinaryFormat)
	if err != nil {
		t.Fatal(err)
	}
	wide := cameraLens{Width: 4032, Height: 3024}
	tele := cameraLens{Width: 3088, Height: 2316}
	lenses := map[string]cameraLens{"Back Camera": wide, ultraWideCamera: wide, telephotoCamera: tele, "Front Camera": wide}
	out, err := configureCameraProfile(source, lenses)
	if err != nil {
		t.Fatal(err)
	}
	var got struct{ AVCaptureDevices []map[string]any }
	if _, err := plist.Unmarshal(out, &got); err != nil {
		t.Fatal(err)
	}
	var teleDevice map[string]any
	streams := map[string]uint64{}
	for _, d := range got.AVCaptureDevices {
		name, _ := d["uniqueName"].(string)
		streams[name] = d["iDroidStream"].(uint64)
		if name == telephotoCamera {
			teleDevice = d
		}
	}
	if len(got.AVCaptureDevices) != 4 {
		t.Fatalf("%d devices, want 4: %v", len(got.AVCaptureDevices), streams)
	}
	if streams[telephotoCamera] != 8 || streams[ultraWideCamera] != 6 || streams["Back Camera"] != 5 || streams["Front Camera"] != 7 {
		t.Fatalf("streams = %v", streams)
	}
	if teleDevice["iDroidPortType"] != "PortTypeBackTelephoto" {
		t.Fatalf("telephoto port = %v", teleDevice["iDroidPortType"])
	}
	// The lens's own geometry, not the back camera's, and the back camera's presets at its rates.
	multi := teleDevice["MultiStream"].(map[string]any)
	formats := multi["FigCaptureStreamFormats"].(map[string]any)
	format := formats["3088x2316"].(map[string]any)
	if format["SensorWidth"] != uint64(3088) || format["SensorHeight"] != uint64(2316) {
		t.Fatalf("telephoto format = %v", formats)
	}
	sessions := multi["AVCaptureSessionPresets"].(map[string]any)
	if photo := sessions["Photo"].(map[string]any); photo["DeviceFormat"] != "3088x2316" {
		t.Fatalf("telephoto photo preset = %v", photo)
	}
	if high, ok := sessions["High"].(map[string]any); !ok || high["DeviceFormat"] == nil {
		t.Fatalf("the back camera's preset %q was not taken: %v", "High", sessions)
	}
	if teleDevice["stillImageNoiseReductionAndFusionScheme"] != uint64(0) {
		t.Fatalf("telephoto kept the wide camera's fusion scheme")
	}
	// The inventory without it adds none.
	out, err = configureCameraProfile(source, map[string]cameraLens{"Back Camera": wide, "Front Camera": wide})
	if err != nil {
		t.Fatal(err)
	}
	var two struct{ AVCaptureDevices []map[string]any }
	if _, err := plist.Unmarshal(out, &two); err != nil || len(two.AVCaptureDevices) != 2 {
		t.Fatalf("without the telephoto lens: %d devices, error %v", len(two.AVCaptureDevices), err)
	}
	// And a profile that has the lens's own device keeps that one: no second telephoto is made.
	var named []any
	for _, name := range []string{"Back Camera", "Back Ultra Wide Camera", "Back Telephoto Camera", "Front Camera"} {
		named = append(named, map[string]any{"uniqueName": name, "MultiStream": presets()})
	}
	source, err = plist.Marshal(map[string]any{"AVCaptureDevices": named}, plist.BinaryFormat)
	if err != nil {
		t.Fatal(err)
	}
	if out, err = configureCameraProfile(source, lenses); err != nil {
		t.Fatal(err)
	}
	var all struct{ AVCaptureDevices []map[string]any }
	if _, err := plist.Unmarshal(out, &all); err != nil || len(all.AVCaptureDevices) != 4 {
		t.Fatalf("an existing telephoto device was duplicated: %d devices, error %v", len(all.AVCaptureDevices), err)
	}
}

func TestProfileLensNameTelephoto(t *testing.T) {
	for name, want := range map[string]string{
		"Back Telephoto Camera":  telephotoCamera,
		"Back Super Telephoto":   telephotoCamera,
		"Back Tele Camera":       telephotoCamera,
		"Back Triple Camera":     "",
		"Back Dual Wide Camera":  "",
		"Front Telephoto Camera": "",
	} {
		if got := profileLensName(name); got != want {
			t.Errorf("profileLensName(%q) = %q, want %q", name, got, want)
		}
	}
}

// An iPad's firmware: its profile is J310's, its front camera the ultra wide one, and the
// provider still reads the D27 path.
func TestCameraPadProfile(t *testing.T) {
	root := t.TempDir()
	pad := filepath.Join(root, padCameraProfile)
	if err := os.MkdirAll(filepath.Dir(pad), 0755); err != nil {
		t.Fatal(err)
	}
	var devices []any
	for _, name := range []string{"Back Camera", "Front Ultra Wide Camera", "Front Virtual Camera"} {
		devices = append(devices, map[string]any{"uniqueName": name, "MultiStream": map[string]any{"AVCaptureSessionPresets": map[string]any{"Common": map[string]any{}, "Photo": map[string]any{}}}})
	}
	if err := writePlist(pad, map[string]any{"AVCaptureDevices": devices}); err != nil {
		t.Fatal(err)
	}
	tree := filepath.Join(t.TempDir(), "DeviceTree")
	if err := os.WriteFile(tree, tinyTree(), 0644); err != nil {
		t.Fatal(err)
	}
	if err := installRegistry(root, tree); err != nil {
		t.Fatal(err)
	}
	module := filepath.Join(t.TempDir(), "provider")
	caps := filepath.Join(t.TempDir(), "caps.json")
	if err := os.WriteFile(module, []byte("provider"), 0644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(caps, []byte(`{"Back Camera":{"width":4096,"height":3072},"Front Camera":{"width":3840,"height":2160}}`), 0644); err != nil {
		t.Fatal(err)
	}
	for boot := 0; boot < 2; boot++ {
		if err := cameraCmd([]string{root, module, caps}); err != nil {
			t.Fatal(err)
		}
		want, err := os.ReadFile(pad)
		if err != nil {
			t.Fatal(err)
		}
		got, err := os.ReadFile(filepath.Join(root, cameraProfile))
		if err != nil || !bytes.Equal(got, want) {
			t.Fatalf("boot %d: the provider's copy differs from the iPad's profile (%v)", boot, err)
		}
		var profile map[string]any
		if _, err := plist.Unmarshal(got, &profile); err != nil {
			t.Fatal(err)
		}
		var found []string
		for _, entry := range profile["AVCaptureDevices"].([]any) {
			d := entry.(map[string]any)
			found = append(found, fmt.Sprint(d["uniqueName"], "=", d["iDroidStream"]))
		}
		if got := strings.Join(found, ","); got != "Back Camera=5,Front Camera=7" {
			t.Fatalf("boot %d: devices %s", boot, got)
		}
	}
}
