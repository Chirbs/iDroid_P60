# 10-bit video (`MTLPixelFormatRGB10_420_2P_PACKED`, 546)

The camera's capture process (`cameracaptured`) is refused its colour pipeline: it makes a
render pipeline state whose colour attachment 0 is `MTLPixelFormatRGB10_420_2P_PACKED`
(raw 546, `x420`/`xf20` CoreVideo surfaces) and the translator answers
`NotImplemented(Format)`. The pipeline is `fragmentTransformYUV`; without it the capture
renders nothing, so the camera records no video.

```
reims-vgpu: newRenderPipelineStateWithDescriptor:error:: metal2vulkan-runtime refused it
  (the translator refused the feature Format, needing NotImplemented, at the color attachment 0,
   attachment format 546) … fragment 6da9637a8315260a.metallib #6 fragmentTransformYUV
```

This is a **missing format implementation, not a bug** — the same class of gap as the
`fixed_frag_lph_cph` (`TwoPlaneBlend`) refusal behind the WebKit search spinner. It is not
fixed by an environment toggle or a driver setting; the format has to be held.

## Where the format stops today

In the pinned tree (`metal2vulkan 88dec0fc4` + this tree's series), in the order the runtime asks:

| Step | Where | Answer for 546 | Why |
| --- | --- | --- | --- |
| Is the format held at all? | `crates/metal2vulkan-runtime/src/pixel_format_info.rs:580` | yes, `[1, 515, 8, 8]`, `0x07830015` | Metal's own capability table: sampled, render, no blend, no MSAA residency |
| Read/write usage | `crates/metal2vulkan-runtime/src/texture.rs` `new_texture`, `formats::vk_format` | `SampledImage` yes | `bind::YCbCrCodes::of` maps `(Codes, 10, packed)` to `YCbCrOutput::Codes` |
| **Render pipeline** | `crates/metal2vulkan/src/metal/format/mod.rs:936` `ycbcr_repr` | **refused** | `ycbcr_renders` is false for it (`mod.rs:2124`, `!f.packed`), and `ycbcr_pass_refused` puts it in `FormatEmulation::YCbCrPassRefused`, whose pipeline the runtime refuses at pass start |
| Texture over a surface | `crates/metal2vulkan-runtime/src/texture.rs:8643` `plane_formats` | **not held as planes** | `crates/metal2vulkan/src/metal/format/planes.rs:48` takes only 8-bit unpacked 420/444 and 10-bit unpacked 420 |
| Second plane in a shader | `crates/metal2vulkan/src/lower/texture/planes.rs` (`declare`, `held_formats`) | never reached | the walk is over `plane_formats` |
| Render into two planes | `crates/metal2vulkan-runtime/src/pass.rs:1091`, `texture.rs:324` `renders_planes` | no | only `RGB8_444_2P` and `RGB8_420_2P` |

The packed layout itself **is** modelled: `bind::ycbcr_convert` documents it as measured (three
10-bit codes to a little-endian 32-bit word at its bits 0, 10 and 20; a luma code `x` in word
`⌊x / 3⌋`; the chroma pair `x` as codes `2x` (Cb) and `2x + 1` (Cr)), and `YCbCrCodes` carries
`packed`/`bytes: 4`. What is missing is not the knowledge of the bytes — it is holding them.

## Why there is a refusal at all

Upstream refuses it deliberately, not for want of an idea: on an Apple M4 under macOS 27.0.1 (and
an M3 Max under 26.7), Metal itself *makes* the pipeline and then **fails the pass** — the command
buffer ends in `Hang` in most runs and `InnocentVictim` in the rest, the pass changes 39 or 40 bytes
of two luma rows and none of the chroma plane, and the values vary between runs. The note is at
`metal2vulkan/src/metal/format/mod.rs:2127–2138` (`ycbcr_pass_refused`). No rule reproduces those
bytes, so an *exact* store into a packed plane has no measured form.

That matters for the plan below: a store has to be defined by this tree (a documented, honest
choice), exactly as the pinned tree already did for the `RGB8_420_2P` chroma store ("Metal's own
rule for that store is unmeasured" — patch 0036 of the series this pin superseded, now upstream).

## What the camera actually asks

From the host log the capture is a **1× per frame** path, not a 60 Hz target:

```
gpu-host: the GPU: 24362 cameracaptured: 7 command buffers in 1.95 s, 0.0 ms of the GPU's time;
          posted 39 (109 KiB): 0 render passes, 0 draws, 30 blit and 3 compute encoders, 433 dispatches
```

Zero render passes, zero draws: what renders today is refused. The call counters show
`558` calls/s with `4/0x105` at `499 × 497.4 ms` — the capture is blocked on something else
(its own waits), not on render throughput. So the store helper's cost is not the constraint;
**correctness of the bytes handed back to iOS** is.

That last point is the one that limits how far a blind patch can go: if the plane bytes that
iOS reads are not exactly Metal's, the recorded file is wrong (or iOS rejects it), and no test
run here can tell. This document is therefore written to be honest about which parts are
mechanical and which parts need a byte-for-byte measurement on a real device.

## The series, as it would have to be

Each step is one patch in `gpu/patches/metal2vulkan` (the series is checked by
`.github/workflows/gpu-patches.yml`: every commit must `cargo check --tests` on every committed
profile, and `scripts/test-gpu-patches.sh series` must read the patch back byte for byte).

1. **Hold the codes — `PackedWord`.** `plane_formats` gains the ten packed formats
   (`RGB10_420_2P_PACKED`, `YCBCR10_*_PACKED`, the `_sRGB` twins) over `R32Uint` luma and chroma
   planes; `YCbCrCodes` already says 4 bytes per three codes. Every read/sample/gather/decode path
   in `lower/texture/planes.rs` (`codes`, `as_ten`, `codes_texel`, `codes_values`,
   `converted_codes`, `chroma_axis`) gains the packed arm: `word = texel / 3`,
   `code = (word >> (10 * (texel % 3))) & 0x3ff`.
2. **Render a pipeline into it.** `ycbcr_renders` learns about a packed 420 format whose pipeline
   is made in `R32G32B32A32_SFLOAT` (`YCbCrRendered`), and `ycbcr_pass_refused` shrinks to the
   formats this tree does not render. This step alone would turn the camera's refusal into a
   pipeline that compiles.
3. **Render into its planes.** `renders_planes` gains the packed 420 format; `pass.rs:1106` stops
   hard-coding `pf == RGB84202P` and reads the subsampling from `ycbcr_format(pf).subsampling`;
   `own/samples.rs` gains `LoadRgb104202pPacked`, `StoreRgb104202pPackedLuma` and
   `StoreRgb104202pPackedChroma`, which read and write one 10-bit code in a word (a read-modify-
   write of the two neighbouring codes in the same word, since three codes share four bytes).
4. **The store: whole words, never a read-modify-write.** Three codes share one 32-bit word, so a
   naive store of texel `x` would touch the neighbours' codes in the same word, and two draws
   writing adjacent texels would race. The way out is that the helper already owns an image of
   floats covering the whole texture: the store computes **all three codes of a word** from that
   image and writes the word once, so no word is read for writing.

   That form is also bit-exact for the parts of the texture a pass does not touch, which is what
   makes it safe: `code → code / 1023 → round(· · 1023)` is the identity on all 1024 codes, so a
   plane word loaded into the image and stored back is the same word it was. The pinned tree's
   "an `RGB8_420_2P` pass that renders less than the whole texture loads it first" rule is what
   guarantees the outside-area texels came from the planes rather than from a clear.

   The two rules this tree then has to define are the luma and chroma *values* of a texel the pass
   did draw: luma `round(clamp(G) · 1023)` at its own slot, and the 4:2:0 chroma store the 2×2 mean
   of R and B, `round(mean · 1023)` — the pinned tree's 8-bit rule, one code-width wider. Both go into
   `bind::ycbcr_convert`'s module docs as *this tree's* rule, not as Metal's. One residue stays
   unmeasured: a row whose width is not a multiple of 3 has a last word with 1 or 2 codes, and what
   Metal leaves in the unused bits is unknown (this tree would leave them as they were — the image
   loaded them, so the round-trip preserves them).
5. **Tests.** Translator unit tests for the packed decode in `metal/format/tests.rs`, SPIR-V
   validity of each new helper draw on every committed profile (`pipeline/own/samples.rs`'s
   `ycbcr_draws_are_valid_on_every_committed_profile`), and a runtime device test for a pass into
   a packed 420 surface (16×16 and 15×9, clear, load and store, bytes past the planes untouched),
   in the shape of the pinned tree's `RGB8_420_2P` one.

Steps 1–2 and 5 are mechanical and can be written and compiled here. Step 3's store (step 4) is
where correctness leaves what this sandbox can prove: it needs either a measurement of Metal's
packed store or an acceptance that the recorded file is this tree's, not Metal's.

## What is verified where

- **Here:** the patches apply to the pinned commit, read back as saved, and every commit compiles
  with its tests (`scripts/test-gpu-patches.sh`; the `GPU patches` workflow runs the same on
  push).
- **On the device:** a pass into a packed surface, byte for byte in the regions the test reads.
- **Only a real capture shows:** whether `cameracaptured`'s `fragmentTransformYUV` output, written
  to an `x420` surface, produces a video iOS keeps. That is the acceptance test for "the camera
  records", and it cannot be faked here.

## Status

| Step | Patch | State |
| --- | --- | --- |
| 0 — hold the format at all | `0041` | **written**: `YCbCrCodes::of` answered `None` for a packed format read as codes, so 546's representation was `NotImplemented` before any of the steps below ran — the refusal the camera actually hits. The code twins now read as codes. |
| 2 — render a pipeline into it | `0040` | **in, CI-validated** (`series`: applies, reads as saved; `commits`: compiles): `ycbcr_renders` takes the packed 4:2:0 formats, so their representation has an `R32G32B32A32_SFLOAT` attachment candidate (`FormatEmulation::YCbCrRendered`) and a pipeline over one compiles. The store and load helpers of the pinned tree already render through an `R32G32B32A32_SFLOAT` image of floats, which is the format a packed attachment is filled with too, so step 3 extends those helpers rather than inventing a pipeline. |
| 1 — hold the codes as planes | `0042` | **written**: `plane_formats` names the packed code formats' planes as `R32Uint` words (`packed_words`: 3 codes to 4 bytes), and `new_ycbcr_texture` makes each plane `ceil(codes / 3)` words wide, so the camera's `x420` surface is held (640 luma codes a row are 214 words, 856 bytes). Still to come for a shader to read one: the translator's word decode (`PLANE_CLASS`, `shape_bits`, the arms in `lower/texture/planes.rs`) — until then a texture of the format is held and refused a shader's read. | `plane_formats` gains the packed formats over `R32Uint` planes, `PLANE_CLASS`/`handle_kind`/`shape_bits` a word-per-texel shape, the decode arms in `lower/texture/planes.rs`, and the runtime's `new_ycbcr_texture` |
| 3 — render into the planes | — | after 1: `renders_planes`, `pass.rs`'s hard-coded `pf == RGB84202P`, and the three packed helper shaders |
| 4 — the store's rule | — | the rule is written down (`packed_renders`' doc); the shader comes with step 3 |
| 5 — tests | — | the translator's unit tests come with 1 and 2; the device test with 3 |

Until 1 is in, a texture of the format is still refused (`Gap::TextureFormat`, cause `NotPlanes`),
so the camera's pass would stop at the surface rather than at the pipeline.

**What the log's refusal was.** The `NotImplemented(Format)` at attachment 546 is decided in
`ycbcr_repr`'s `YCbCrCodes::of` lookup, not in `ycbcr_renders`: a packed format read as codes got
`None`, `repr` fell to `NotImplemented`, and the representation had no attachment candidate. So
`0041` (the lookup) is the fix for the refusal, and `0040` (the render rule) is the fix for the
pass that comes after it.

The `GPU patches` workflow (`.github/workflows/gpu-patches.yml`) is the gate each step has to
pass: it clones the pinned commits, applies the whole series, checks that the patches read back
as `scripts/gpu-sources.sh save` would write them, and runs `cargo check --tests` on every commit
of the series. A step that does not compile there is not ready, and this sandbox has no Rust
toolchain of its own — by choice: the workflow is the compiler.

## The stop that hangs (cameracaptured, SIGTRAP)

Seen on the fork build `0.6-188`, four times in one session, each time the camera graph was
stopped — leaving Video, leaving Photo, and on the way out:

```
ikernel: guest breakpoint (brk) (/usr/libexec/cameracaptured pid N): signal 5 code 1
  x16 "StopTime"  x17 "Back Cam"  x12-x18 "Back Camera"
  CMCapture's message: Timed out stopping in the camera capture graph (possible hang in Back Camera)
ikernel: guest process ends on signal 5
```

The message is the daemon's own timeout, not a fault of ours at the trap site; the guest then
keeps drawing the blurred placeholder it drew while the camera was being set up. The builds
before it (`ikernel.txt`, `ikernel-2.txt`, `ikernel-3.txt`) have the same camera crashes but no
`Timed out stopping` at all, which is what pointed at the change between them.

The cause is in `guest/camera/provider.m`, `stop_stream`. It used to shut both halves of the
capture socket down; it was narrowed to `SHUT_WR` (so the app reads the end of a capture as an
end, not a reset), which leaves the **read** half open. `pump()` reads that same socket through
the descriptor `start_stream` handed it, so it stayed in `read_all()` with nothing to arrive,
while `stop_stream` waited for it — and CMCapture's wait for the capture graph ran out first.

The fix, in the same file: after the drain, `shutdown(fd, SHUT_RD)` as well, and the wait for the
pump bounded by `kPumpStopMs` (the frame in flight, not forever). If a stop is still slow after
this, the next log's `camera-provider stopped after N frames` and the absence of the timeout line
tell it apart from a second cause.

The GPU refusals in `gpu-host.log` (`StyleEngine::Apply`,
`H13FastPostDemosaicProc::postDemosaicProcStage_dotFix`, `rwppCornerResponseShort`) are real and
still open — see the steps above — but they are not this trap: they fail while a still is being
processed, and this one happens on the way *out* of the graph.
