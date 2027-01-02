# Amiga line-interleaved bitmap support in the bare-metal helpers

Status: gap analysis and design notes. Nothing in this document is implemented yet.

## Motivation

The Amiga bare-metal helpers in `compiler/res/prog8lib/shared_amiga_*.p8` assume
the traditional bitmap layout: one contiguous block per bitplane, with `depth`
independent plane pointers and a modulo that advances from one row of a plane
to the next row of the same plane.

A line-interleaved (stripe-interleaved) layout stores all plane stripes for one
scanline next to each other:

```text
line y:
    plane 0 stripe [rowBytes] | plane 1 stripe [rowBytes] | ... | plane N-1 stripe [rowBytes]
line y+1:
    plane 0 stripe [rowBytes] | plane 1 stripe [rowBytes] | ... | plane N-1 stripe [rowBytes]
```

where `rowBytes = bitmap_width / 8`. The total memory footprint is unchanged
(`depth * rowBytes * bitmap_height`), but the hardware needs a different
pointer/modulo setup:

```text
BPLxPT[p] = base + p * rowBytes
BPL1MOD = BPL2MOD = depth * rowBytes - fetchedBytesPerLine
```

The modulo subtracts the bytes the hardware fetches automatically during the
line. For a 320-wide lores screen with 5 bitplanes:

- `rowBytes = 40`
- `fetchedBytesPerLine = 40` on both OCS (20 words) and AGA FMODE=1 (10 longwords)
- `BPLxMOD = 5 * 40 - 40 = 160`
- `BPLxPT = base + 0, 40, 80, 120, 160`

This is natively displayable on OCS and AGA without per-line copper tricks.

The main drawing benefit is that all planes of a tile participate in one
blit. A 16x16x5-plane tile is 80 words (160 bytes). With source data packed
as five plane words per tile row, the whole tile is copied by one blit:

```text
width = 1 word
height = 16 * 5 = 80 lines
src_mod = 0
dst_mod = rowBytes - 2 = 38
```

Each blit row advances by `2 + 38 = 40` bytes, so it walks through plane 0 to
plane 4 of pixel row 0, then lands on plane 0 of pixel row 1 at offset 200.
This is one blit setup per tile instead of five separate per-plane blits. The
blitter data volume (80 words x 4 ticks) does not change, only the setup and
busy-wait overhead. It is especially useful on Amiga 500 (OCS), where setup
overhead is a significant part of a small blit.

## Current gaps in the helpers

### `custom.compute_display()`

`compute_display()` computes standard separate-plane registers. Both the OCS
and AGA branches do:

```text
regs.bpl1mod = rowBytes - fetchedBytesPerLine
regs.bpl2mod = regs.bpl1mod
```

It has no layout flag and cannot produce the interleaved modulo. There is no
`DISPLAY_INTERLEAVED` mode bit (bit 3 of the `DISPLAY_*` flags is free).

Required changes:

- Add a `DISPLAY_INTERLEAVED` mode flag (or an equivalent layout argument).
- Compute `regs.bpl1mod = depth * rowBytes - fetchedBytesPerLine` for that mode
  and use the same value for `regs.bpl2mod`.
- Keep the existing OCS/AGA fetch calculations: OCS fetches `wpl * 2` bytes
  per line, AGA FMODE=1 fetches `ceil(view_width / 32) * 4` bytes per line.
- Check that the resulting modulo fits in a signed 16-bit register; for very
  wide backing bitmaps the interleaved line stride can exceed the positive
  range.
- Check AGA 32-bit fetch alignment: plane stripes start at `p * rowBytes`, so
  widths that are only 16-pixel aligned can make later stripes word-aligned
  but not longword-aligned. A 320-pixel screen has 40-byte stripes, which are
  8-byte aligned. Narrow or non-32-pixel-aligned widths need a defined rule or
  a validation error on AGA.
- Update the `compute_display()` comments and `docs/source/amigalibraries.rst`.
  The current text correctly says standard non-interleaved bitmaps only.

### `playfield`

`playfield` is the main gap because it owns allocation, clearing, plane
pointers, scrolling and double buffering. All of those assume one full plane
per `BitMap.Planes[]` entry.

Current assumptions:

- `create()` on Kickstart 1.3 calls `InitBitMap()` plus one `AllocRaster()`
  per plane. On Kickstart 3.0+ it calls `AllocBitMap()` with only
  `BMF_CLEAR | BMF_DISPLAYABLE`; the source comment explicitly says it does
  not interleave so `Planes[]` stays one pointer per plane.
- `free_bitmap()` frees either one `AllocBitMap` or every plane with
  `FreeRaster()` plus the `BitMap` struct. It has no branch for a single
  contiguous interleaved block.
- `pf_stride` is set to `bitmap.BytesPerRow` and is used both as row-clear
  length and as the vertical scroll stride.
- `clear_bitmap()` loops over planes and rows clearing `pf_stride` bytes at
  `Planes[p] + row * pf_stride`. On an interleaved buffer that overlaps
  stripes and runs past the end of the allocation.
- `scroll_split()` computes the vertical viewport offset as
  `yline * pf_stride`. Interleaved vertical scrolling needs
  `yline * depth * rowBytes`.
- `show()`, `patch_copper()` and `patch_copper_at()` write `Planes[p]` plus
  the scroll offset. If `Planes[p]` already points at the stripe base
  (`base + p * rowBytes`) and the vertical offset uses the full interleaved
  line stride, those routines work without knowing about interleaving.

Required changes:

- Add an interleaved mode to the playfield API, most naturally by passing
  `custom.DISPLAY_INTERLEAVED` in the existing `mode` argument.
- Allocate one contiguous chip-RAM block of
  `depth * rowBytes * bitmap_height` bytes instead of one allocation per
  plane. For the Kickstart 1.3 path this likely means one `exec.AllocMem()`
  with chip/clear flags (and a matching free). On Kickstart 3.0+,
  `graphics.AllocBitMap()` has a `BMF_INTERLEAVED` flag, but its exact
  `Planes[]`, `BytesPerRow` and layout behavior across Kickstart versions
  should be verified before relying on it; a uniform manual allocation path
  may be simpler and safer.
- Populate `bitmap.Planes[p] = base + p * rowBytes` so existing copper slot
  patching and plane-table consumers see the right stripe bases.
- Track row width separately from the full line stride. Interleaved vertical
  movement and row-to-row addressing use `depth * rowBytes`, while clearing
  one stripe row needs only `rowBytes`. Do not overload `pf_stride` for both.
- Update `clear_bitmap()` to clear the whole contiguous block (or each stripe
  row) correctly, including `create_backplane()` buffers.
- Update `free_bitmap()`/`destroy_backplane()`/`destroy()` to free the single
  block once and not each `Planes[p]`.
- Update `scroll_split()` and therefore `scroll_to()`/`patch_copper_at()` to
  use `yline * depth * rowBytes` for the vertical offset. Horizontal coarse
  and fine scrolling stay the same because every stripe pointer gets the same
  horizontal byte offset.
- Double buffering can keep using `create_backplane()` and `flip()` once
  allocation, freeing and clearing know about interleaving. `flip_copper()`
  should continue to work because it re-patches `Planes[p]`.
- Validate stripe alignment for AGA fetch mode and overflow of the total
  allocation size.
- Update playfield docs, which currently state that stripe-interleaved
  layouts are not handled.

### `blitter`

The blitter module is already documented as being for non-interleaved planar
screens. It has no interleaved screen-mode setup, but its low-level calls pass
caller-supplied modulos through, so some uses work with an interleaved screen
without code changes:

- `copy_rect()` can already perform the 80-line single-word tile copy:
  `copy_rect(src, dst, 1, 80, 0, rowBytes - 2, MINTERM_A_ONLY, false)`.
- `fill_rect()`, `masked_blit()` and `erase()` also take caller-supplied
  modulos and can write one interleaved region if the caller supplies the
  correct data and modulos.
- `fill_rect()` can clear/fill all planes of a region with height
  `pixel_height * depth` and modulo `rowBytes - width_bytes`.

The real gaps are the higher-level helpers and shared assumptions:

- `draw_bob()` loops one masked blit per plane through `Planes[]` and expects
  plane-major source data plus one shared mask. That does not produce a single
  interleaved blit. An interleaved variant needs row-interleaved source data
  (all plane words for each pixel row, then the next pixel row), a mask layout
  matching that sequence (the mask row repeated for each plane), and
  destination modulo `rowBytes - width_bytes` across the combined rows.
  `mobs.Bob` would need either a new viewer/layout flag or a separate
  interleaved draw routine; existing Bob descriptors should not silently change
  meaning.
- Shifted BOBs use the Jones trick and an extra destination word. With
  interleaved stripes, that extra word must not spill into the next plane
  stripe incorrectly, and the source/mask sequence and modulo adjustments need
  careful testing.
- The blitter height field is 10 bits (max 1023 rows). Because interleaved
  rows count planes as extra blit rows, the maximum pixel height for a single
  blit is `floor(1023 / depth)`: 204 lines for 5 planes and 127 lines for 8
  planes. Tall BOBs or full-screen region fills need splitting into bands.
- Line and polygon helpers (`line_init()`, `line_draw()`, `line_color()`,
  `area_fill()`) still operate on one plane at a time. They can be called per
  plane with a stripe base pointer and a line-to-line stride of
  `depth * rowBytes`, but no helper selects or documents the interleaved
  configuration.
- The module comment and `docs/source/amigalibraries.rst` should document the
  one-blit `copy_rect()` recipe for opaque tiles, the max-height limit, and
  that `draw_bob()` remains separate-plane only until an interleaved BOB
  layout is defined.

### `copper`

`copper` has no layout restriction itself. `move()`, `attach_planes()` and
`set_planes()` are layout-agnostic, and `set_planes()` can patch an array of
stripe base pointers just as easily as separate plane pointers.

The only coupling is `base_list()`, which emits the `DisplayRegs` fields
verbatim. If `custom.compute_display()` returns interleaved `BPLxMOD` values,
`base_list()` automatically emits them. Callers that override the modulos
manually can already do so today. No copper code change is required for the
feature, but its docs/comments should explain the inherited modulo behavior
rather than implying that copper cannot display interleaved layouts.

### `gfxtext`

`gfxtext` caches `pitch`, `depth` and `planes[8]`, and draws at
`planes[p] + y * pitch + xByte`. With a caller-built plane array pointing at
stripe bases (`base + p * rowBytes`) and `pitch = depth * rowBytes`, the
address calculation can work for interleaved displays, but the module does not
construct or derive that setup, and its docs now correctly state that it
assumes separate planes and has no interleaved mode.

To make it a supported path:

- Add a convenience initializer or documented recipe that takes an interleaved
  bitmap/buffer and fills `planes[p]` with stripe bases and `pitch` with
  `depth * rowBytes`.
- Check the right-edge spill behavior for shifted glyphs. `draw_glyph()` writes
  two bytes for shifted glyphs and performs no clipping. On an interleaved
  layout, the spill byte at the end of a plane stripe lands in the next plane
  stripe rather than the next row of the same plane. Keep the existing
  no-clipping requirement, and document that caller coordinates must leave
  room, or reject out-of-range positions.

## AmigaOS screen and graphics APIs

The operating system can create interleaved bitmaps on newer systems, but the
prog8 wrappers do not expose that path through the friendly helpers and it
does not cover the old targets.

- `intuition.OpenScreenTagList()` (V36+) accepts `intuition.SA_Interleaved`.
  `easygfx.fullscreen()` uses the older `OpenScreen(NewScreen)` path and has no
  tag-list option, so interleaved screens currently require calling
  `OpenScreenTagList()` directly. On Kickstart 3.0+ Intuition can fall back to
  a non-interleaved screen if contiguous chip RAM is unavailable, so callers
  must check the resulting flags with `graphics.GetBitMapAttr(bm,
  graphics.BMA_FLAGS)`.
- `graphics.AllocBitMap()` (V39) accepts
  `graphics.BMF_INTERLEAVED | graphics.BMF_DISPLAYABLE | graphics.BMF_CLEAR`.
  The binding constants and `GetBitMapAttr()` exist. On the original OCS
  chipset `BMF_INTERLEAVED` is ignored by the OS allocator (it requires ECS or
  AGA), and Kickstart 1.3 has no `AllocBitMap()` at all. This is an OS
  allocator limitation, not a hardware display limitation: the OCS display and
  blitter still display a manually allocated interleaved bitmap.
- For an interleaved OS `BitMap`, `BytesPerRow` is the total line stride
  (`depth * rowBytes`; for 320x5 it is 200), `Planes[p]` points at
  `base + p * rowBytes`, and the OS enforces display/bitmap constraints such
  as AGA 8-byte row alignment, blitter row limits (`BytesPerRow <= 4095`) and
  height limits (`height <= 32768 / depth` for blitter access). `SA_BitMap`
  with `CUSTOMBITMAP` can attach a caller-created bitmap to a screen.
- Gap if the OS path should be first-class too: expose an interleaved option
  or tag-list helper in `easygfx` and document the tag-list recipe, while
  keeping `playfield`/bare-metal allocation independent of V39 and ECS/AGA.

## IZX image loading

IZX does not currently have an interleaved bitmap mode. The format stores an
optional palette followed by one ZX0 stream per colour bitplane (plus an
optional mask stream). Each stream decompresses to a row-major plane buffer
with stride `ceil(width / 16) * 2` and size `stride * height`; the header
options only define `AGA`, `EHB` and `HAM` (other option bits are rejected by
`validate_header()`).

The `izx` library has the same separate-plane assumption:

- `Target` has `pointer[8] planes`, `mask_plane` and `palette`, with no base
  pointer, row stride or layout mode.
- `decode_planes()` and `continue_load()` call
  `compression.unZX0(stream, target.planes[i])` for each plane. A ZX0 output
  is a contiguous plane, so pointing `target.planes[i]` at interleaved stripe
  bases would overwrite the following stripes and run past the allocation.
  The mask is also one plane stream, not a per-plane replicated mask.

Possible approaches, in increasing scope:

1. Keep the file format unchanged and add an interleaved destination API
   (`InterleavedTarget` or separate `load_interleaved`/`continue_load_interleaved`
   routines taking base, rowBytes and depth). Decode each plane to a scratch
   plane buffer, then scatter rows to
   `base + y * depth * rowBytes + p * rowBytes`. This preserves per-plane
   streaming and needs one plane of scratch memory plus a row copy. The
   palette helpers are already layout-independent.
2. Make the ZX0 decoder row-stride aware so plane streams scatter directly
   into striped memory without scratch. That is a decoder change rather than
   an IZX file-format change and is more intricate because literals and
   matches cross stripe rows.
3. Extend the IZX format, for example with a new option bit, to store a
   row-interleaved raster (or per-stripe streams) that unZX0 can write directly
   into an interleaved screen. This removes the scatter copy but breaks the
   one-stream-per-plane design, per-plane streaming and one-plane scratch
   behaviour, and needs exporter and decoder specification changes.

IZX is a whole-image format, not a tile/sprite atlas: it has no tile metadata
and does not produce the 16x16x5 packed source words needed by the single-blit
tile path. Tile source packing remains a separate export/build step; IZX
support for interleaved screens is mainly about loading full-screen images
into an interleaved `playfield`.

## Existing manual workaround

A caller can already assemble most of this without library changes:

1. Allocate one contiguous chip-RAM block and build a plane pointer array
   with `base + p * rowBytes`.
2. Call `custom.compute_display()` for the mode, then override
   `regs.bpl1mod` and `regs.bpl2mod` with
   `depth * rowBytes - fetchedBytesPerLine`.
3. Use `copper.base_list()`/`set_planes()` or direct `BPLxPT` writes with the
   stripe plane pointers.
4. Use `blitter.copy_rect()` for one-blit opaque tile copies.
5. Pass stripe pointers and total line pitch to `gfxtext.init()` if text is
   needed.

What is missing is first-class support: allocation, freeing, clearing,
scrolling, double buffering, safe BOB drawing, validation, documentation and
examples for the interleaved layout. Making the existing helpers handle it
would let games use the single-blit tile path without every project
reimplementing that manual setup.

## Suggested implementation order

1. Add `DISPLAY_INTERLEAVED` to `custom.compute_display()` and cover the OCS
   and AGA modulo calculations with tests/checks.
2. Add interleaved allocation, clearing, scrolling and freeing to `playfield`,
   including back buffer support and alignment/overflow validation.
3. Update `docs/source/amigalibraries.rst` and library block comments, plus
   add a small example or probe that renders tiles on OCS and AGA.
4. Document the existing `blitter.copy_rect()` tile recipe and add an
   interleaved BOB helper/layout only if a real caller needs masked BOBs.
5. Add the `gfxtext` initializer convenience if text on interleaved screens
   should be first-class.
6. If full-screen images must load straight into interleaved screens, add the
   `izx` interleaved destination/scatter loader (or define a format extension),
   and expose an OS interleaved tag-list path if `easygfx` needs it.

Testing needs real emulation or hardware, especially for AGA FMODE=1 and
chip-RAM bus behavior; vamos does not model chip-RAM contention and is not
enough for performance validation.
