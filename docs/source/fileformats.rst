.. _fileformats:

***********************
Supported File Formats
***********************
.. index:: pair: File formats; Overview

Prog8 does not define a single project format. What it ships is a set of
loaders and writers in the standard library, plus host-side converter tools,
for data files that are native to the supported hardware. It also carries the
specification of the IZX image format, which is defined only in this
repository.

This chapter collects those formats in one place. Every section starts with
the platforms it applies to, because most of them are target specific:
a BMX image is only useful on the Commander X16, and an IZX image only on the
Amiga. Formats that are plain data (WAV, PackBits, ZX0) work wherever the
corresponding code runs.

The chapter covers data files that a Prog8 program reads or writes at run
time, and the tools that produce them.


Levels of support
^^^^^^^^^^^^^^^^^
.. index:: single: File formats; Support levels

Not every format is supported to the same degree, and the difference matters
when you are deciding what to use:

Library support
    A module in the standard library loads or saves the format on the target
    itself. Example: ``bmx`` on the Commander X16, ZX0 decompression on the
    6502 targets.

Example support
    The format is handled correctly, but only by example code that you copy or
    adapt. There is no library module for it. Example: loading raw Amiga
    BOB/sprite data blobs.

Host-side support
    A script in the repository converts to or from the format on the
    development machine. The target program only sees the resulting raw data.
    Example: ``scripts/bmx.py``, ``scripts/amiga-export-izx.py``.

The support level is stated for each format below. Formats marked as
*example* or *host-side* are not covered by the library API stability
guarantees.


Platform key
^^^^^^^^^^^^
**Commander X16 only**
    The ``cx16`` target. The format depends on VERA features (bitmap modes,
    palette layout, VRAM access).

**CBM 6502 targets**
    ``c64``, ``c128`` and ``pet32``, unless noted otherwise.

**Amiga only**
    ``amiga500`` and ``amiga1200``. These need AmigaOS and/or the custom
    chipset (Paula, blitter, copper).

**All targets**
    Every Prog8 target, 6502 and m68k alike, including ``virtual``.

**Host-side**
    Runs on the development machine, not on the target.


Overview
^^^^^^^^
=====================  ===  ============  =======  =======  =======
Format                 X16  C64/C128/PET  Amiga    qemu68k  virtual
=====================  ===  ============  =======  =======  =======
BMX                    R/W
IZX                                       R
IFF                                       R (ex.)
Amiga BOB/sprite data                     R (ex.)
WAV                    R    R             R        R        R
IMA-ADPCM              R                  R        R
ProTracker MOD                            R
PackBits RLE           R/W  R/W           R/W      R/W      R/W
ZX0                    R    R             R        R
TSCrunch               R    R
LZSA                   R
=====================  ===  ============  =======  =======  =======

``R`` = readable, ``W`` = writable; an empty cell means the format is not
supported.
``(ex.)`` marks example-only support. Formats marked as *example* or *host-side*
above are not covered by the library API stability guarantees. Compression
formats are always decoded by Prog8 code, but are usually *compressed* by a
host-side tool.


Bitmap images
^^^^^^^^^^^^^

BMX (Commander X16 only)
""""""""""""""""""""""""
**Support:** library, read and write. **Specification:** the
`BMX file format specification <https://cx16forum.com/forum/viewtopic.php?t=6945>`_
on the cx16 forum; the layout is repeated here for convenience.

BMX is the Commander X16 bitmap format. The ``bmx`` library module reads and
writes it, and is designed to move the pixel data straight between the file
and VERA VRAM without an intermediate buffer. Only *uncompressed* BMX files
are supported; ``bmx.compression`` must be 0.

The file starts with a 32-byte block: a 16-byte header followed by 16 reserved
zero bytes.

======  ========  ===========================================
Offset  Type      Meaning
======  ========  ===========================================
0x00    3 bytes   ``BMX`` magic
0x03    ubyte     version, must be 1
0x04    ubyte     bits per pixel: 1, 2, 4 or 8
0x05    ubyte     VERA colour depth
0x06    uword     width in pixels (little endian)
0x08    uword     height in pixels (little endian)
0x0A    ubyte     number of palette entries, 0 means 256
0x0B    ubyte     palette start index
0x0C    uword     offset of the bitmap data (little endian)
0x0E    ubyte     compression: 0 = none (only 0 is supported)
0x0F    ubyte     border colour
0x10    16 bytes  reserved, zero
======  ========  ===========================================

After the header block comes the palette: two bytes per entry in VERA's 12-bit
format (low byte holds green in bits 7-4 and blue in bits 3-0, high byte holds
red in bits 3-0). The bitmap rows follow immediately, ``(width * bpp + 7) / 8``
bytes per row, tightly packed with no padding.

See :ref:`the bmx library section <library-bmx>` for its routines; images
wider than 640 pixels are rejected.

Tool and example: ``scripts/bmx.py`` converts images to BMX and back
(``tobmx``, ``topng``, ``info``, ``show``; options for 1/2/4/8 bpp, 320x240 or
640x480, dithering, and preserving the default 16 colours). The
``examples/cx16/showbmx.p8`` example shows the library calls.

IZX (Amiga only)
""""""""""""""""
**Support:** library, read only (AmigaOS loader plus bare-metal decoder
routines). **Specification:** this section. Files normally use the ``.izx``
extension, but the four magic bytes are still ``IZX0``.

IZX is a planar image format for Amiga OCS/ECS/AGA hardware. It stores an
optional hardware palette and one ZX0-compressed stream per bitplane, so the
decoded data can be copied directly into ``BitMap`` planes with no conversion.
The ``izx`` module on ``amiga500`` and ``amiga1200`` (shared implementation
``shared_amiga_izx.p8``) provides both the in-memory decoder and file helpers.
The low-level routines make no OS calls, allocate no memory and keep no hidden
buffers: the caller supplies the image data and all destination buffers. They
can therefore also be used on bare metal after ``custom.grab_system()``; the
module imports ``dos``, ``exec``, ``graphics`` and ``custom`` only for the
helpers, which are dropped when unused. IZX has no interleaved bitmap mode and
the decoder assumes separate-plane destinations: each colour plane stream is
written contiguously to its own plane buffer, not scattered into line-interleaved
stripes.

The low-level public API is:

* ``const HEADER_SIZE`` and ``enum Options { AGA=1, EHB=2, HAM=4 }``.
* ``struct Header`` with fields ``width``, ``height``, ``origin_x``,
  ``origin_y``, ``num_planes``, ``options``, ``num_colors``, ``palette_size``,
  ``payload_size``, ``long[9] plane_sizes`` and ``has_mask``.
* ``struct Target`` with ``pointer[8] planes``, ``pointer mask_plane`` and
  ``pointer palette``.
* ``parse_header(^^ubyte data, ^^Header header) -> bool`` validates the
  header without decoding image data.
* ``decode(^^ubyte data, ^^Header header, ^^Target target) -> bool`` decodes
  the payload. The destination bitmaps are assumed to have the same dimensions
  and stride as the IZX image, so there is no temp plane and no clipping:
  colour planes are decoded straight into ``target.planes[i]``. The palette is
  copied into ``target.palette`` when that pointer is nonzero (raw bytes: ECS
  big-endian ``$0RGB`` words, AGA big-endian ``0x00RRGGBB`` longs); a zero
  pointer skips the palette. The optional mask stream is decoded into
  ``target.mask_plane`` when nonzero; a zero pointer skips it.
  ``compression.unZX0`` has no bounds check; ``decode`` relies on the
  structural header checks instead, such as the per-stream sizes summing to
  ``payload_size``. All routines return a boolean success flag.
* ``decode_planes(pointer payload, ^^Header header, ^^Target target) -> bool``
  decodes from the first compressed plane stream without touching the palette,
  for callers that split palette and plane handling themselves.

The module also provides the AmigaOS file and palette helpers. File loading can
be staged like ``bmx`` so the palette is available before plane decoding:
``open(str filename, ^^Header header) -> bool`` parses the header and leaves
the file open at the palette; ``read_palette(^^Header header,
pointer palette) -> bool`` reads the raw palette bytes sequentially without
closing the file; ``continue_load(^^Header header, ^^Target target) -> bool``
then reads and decodes the compressed plane streams one at a time (using a
scratch buffer sized to the largest stream) and closes the file; ``close()``
closes an open file after an aborted load. The module keeps a single open file
handle, so only one staged load can be active at a time. No seek or reopen is
needed. ``read_header(str filename, ^^Header header) -> bool`` reads just the
header and closes the file, and ``load(str filename, ^^Target target) -> bool``
remains as a one-shot load-parse-decode convenience routine.

The API is split into separate subroutines because the format and use cases are
staged. The palette is stored before the compressed streams, so the caller can
read and apply it with ``load_palette`` or ``load_palette_bare`` before
``continue_load`` touches the planes. Each step consumes bytes sequentially from
one open file handle, without seeking or reopening. Separating
``continue_load`` also allows decoding one compressed plane stream at a time
with a scratch buffer sized to the largest stream instead of buffering the whole
payload, while callers that only need metadata or the palette can stop after
``read_header`` or ``read_palette``. Palette application is kept separate
because a ViewPort and bare-metal COLORxx registers need different code.

``load_palette(^^graphics.ViewPort vp, ^^Header header, pointer palette)``
applies an already-read palette with ``LoadRGB4`` on ECS or
``graphics.load_palette`` on AGA and clamps the base colours for EHB/HAM.
For bare-metal use ``load_palette_bare(^^Header header, pointer palette)``
writes the COLORxx registers directly through ``custom.set_aga_color`` on AGA
or ``custom.load_colors_ocs`` on ECS/OCS. The library never opens screens or
windows. See :ref:`amigaos-libraries` for the detailed description.

IZX is meant as a build/release artifact, not an interchange format. It is produced
off-system by ``scripts/amiga-export-izx.py``, which accepts any image format
Pillow can read (PNG, BMP, ...), plus IFF ILBM/PBM decoded natively, then
quantizes and dithers it and compresses every bitplane with the external
``salvador`` ZX0 compressor. The target program only decodes the result with
the ``izx`` library (on top of the ``compression`` decoder), so the expensive
work stays on the build machine and the runtime carries nothing but the
decompressor. There is no on-system encoder; IZX files are not meant to be
edited or re-saved on the Amiga.

IZX currently has no chunky or packed-pixel variant for RTG screens or software
renderers; it stores planar images only. The Amiga chipset displays planar
bitmaps, so the decoded planes go straight into chip RAM.

The header is 60 bytes, big endian:

======  ========  ===========================================
Offset  Type      Meaning
======  ========  ===========================================
0x00    4 bytes   ``IZX0`` magic
0x04    uword     width in pixels
0x06    uword     height in pixels
0x08    sword     origin X (hotspot, usually 0)
0x0A    sword     origin Y (hotspot, usually 0)
0x0C    uword     number of colour bitplanes, 1 to 8
0x0E    uword     options bit field (see below)
0x10    uword     palette entries (2^planes, 32 for EHB, 16/64 for HAM, or 0 = external)
0x12    uword     palette size in bytes (0 if omitted)
0x14    ulong     total compressed payload size
0x18    ulong[9]  compressed size per plane; index 8 = mask
======  ========  ===========================================

The options field has these bits:

======  ======  ==========================================================
Bit     Value   Meaning
======  ======  ==========================================================
0       $0001   ``AGA``: palette entries are packed ``0x00RRGGBB``
1       $0002   ``EHB``: display with extra half-brite (6 planes)
2       $0004   ``HAM``: display in hold-and-modify (6 or 8 planes)
======  ======  ==========================================================

``EHB`` and ``HAM`` are mutually exclusive. ``HAM`` with 8 planes requires
``AGA``. In ``HAM``/``EHB`` mode only the base palette is meaningful
(16 colours for HAM6, 32 for EHB, 64 for HAM8); the remaining entries are
ignored by the display.

There are no hires or interlace option bits: the displaying system may
choose the display configuration as it sees fit. Note that more than 4
planes without ``AGA`` is lores-only on ECS/OCS (hires display needs AGA);
the converter warns about such files, and the readers enforce a
displayable mode.

The palette follows the header:

* **ECS mode** (``AGA`` clear): an array of uwords in ``$0RGB`` format,
  four bits per channel. The exporter converts 8-bit channels with
  ``(value * 15 + 135) >> 8``.
* **AGA mode** (``AGA`` set): an array of ulongs in packed
  ``0x00RRGGBB`` format, one per colour. This is *not* the 32-bit table
  ``LoadRGB32`` expects; convert it before loading (on ECS the corresponding
  call is ``LoadRGB4``).

The colour plane streams follow the palette, concatenated in plane order.
Each stream decompresses to a plane whose rows are padded to a 16-bit word
boundary, so the stride is ``ceil(width / 16) * 2`` bytes and the plane size is
``stride * height``. The streams are raw (headerless) ZX0 as produced by
``salvador`` (see the ZX0 section below).

One stream per plane is deliberate. When the destination is a separate plane
buffer and its stride matches the image stride, a plane decompresses straight
into it, with no row de-interleaving and no copy through a temp buffer. The
streams are plane-major, so a line-interleaved destination requires a scatter
step or a future format/decoder extension. The per-plane sizes in the header
also let a loader seek, skip, or stream individual planes, and decode one plane
at a time with only one plane of working memory.

If ``plane_sizes[8]`` is nonzero, a cookie-cut mask stream follows the colour
planes. It uses the same row layout, one bit per pixel, with a set bit meaning
"pixel visible". It is not image data: use it as a blitter mask, or skip it.

The exporter sorts the palette by luminance and moves black to index 0, which
matches the usual Amiga convention that pen 0 is transparent.

Tool and example: ``scripts/amiga-export-izx.py`` converts PNG/BMP and IFF
ILBM/PBM input to IZX. IFF is decoded natively by the script (no external
tools): plain indexed ILBM and PBM are reconstructed into the normal
quantize path, while EHB/HAM ILBM keeps its raw bitplanes and base palette so
it exports as IZX with the ``EHB``/``HAM`` options set. ``--ehb`` encodes any
input as Extra Half-Brite (6 planes, 32 base colors plus halves, computed
natively), and ``--ham`` encodes HAM6 via the external ``abc2`` tool
(HAM8 output is not generated, only passed through). Options: ``--aga``
(forced for more than 5 planes),
``--max-colors``, ``--dither none|fs|ordered4|ordered8``, ``--no-palette``,
``--origin X Y``, ``--mask-from-alpha``, ``--info`` and ``--display``. It needs
the ``salvador`` executable for ZX0 compression. ``examples/amiga/izxviewer.p8``
uses the ``izx`` library: it opens a screen or window matching the image
dimensions, loads the file through the library, and skips the optional mask in
the demo. The decoder assumes separate-plane destination bitmaps match the
image size and stride, with no clipping and no temp plane.

IFF (Amiga only)
""""""""""""""""
**Support:** library (container handling, palette), example (ILBM image),
read only.

IFF is the Amiga's container format: a file is a tree of forms and chunks, and
the form determines what it holds. ILBM is a bitmap, 8SVX is sampled sound,
ANIM is an animation, SMUS is a score, and there are many more. Prog8 does not
implement the individual forms, but it provides the container handling and the
ILBM pieces:

* ``iffparse`` wraps ``iffparse.library`` and lets you scan any IFF file,
  whatever its form, chunk by chunk. Kickstart 2.0 or later is required;
  see :ref:`amigaos-libraries`.
* Palette chunks store packed RGB888 entries, not the chipset's native
  palette words: convert them when loading (on AGA into 32-bit color
  registers, on ECS into 16-bit ``$0RGB`` entries).
* ``examples/amiga/iff.p8`` decodes a 320x256 ILBM image: BMHD, CMAP and
  BODY, uncompressed or ByteRun1 compressed.
* On ``amiga1200`` (AmigaOS 3.1, V40) the ``datatypes`` module can open whole
  files in any form the OS has a datatype for, including 8SVX sounds, which it
  can play with ``DTM_TRIGGER``. See ``examples/amiga/datatype.p8``;
  ``examples/amiga/example.8svx`` is a bundled sound to try it with.

Writing IFF is not supported; use an external tool if you need to produce it.
IFF input is however accepted by ``scripts/amiga-export-izx.py``.


Sprites and BOBs (Amiga only)
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
**Support:** example, read only data blobs; created by a host-side tool.

Amiga BOBs and hardware sprites are not stored in a container format. They are
raw chip-RAM data, usually included in the program as binary blobs with
``%asmbinary`` (see :ref:`directives`). The memory layouts are documented in
:ref:`amiga-moving-objects`; the short version:

* BOBs store complete bitplanes consecutively, rows left-justified with the
  leftmost pixel in bit 15 of the first word, mask stored separately
  (:ref:`amiga-bobs`).
* Hardware sprites use the POS/CTL word pairs and per-line data words
  (:ref:`amiga-hardware-sprites`).

``scripts/amiga-bobspriteconv.py`` produces this data from an image. It has a
``bob`` subcommand (``--depth 1..8``, optional ``--palette ocs|aga``) and a
``sprite`` subcommand (``--mode ecs|aga``, ``--colors 4|16``). Images are never
resized; transparency is always pen 0, selected from the source alpha,
``--transparent-color`` or ``--transparent-index``. It writes raw ``.bin``
files plus ready-to-use Prog8 include snippets. The example data files in
``examples/amiga`` (``monster.bin``, ``ball.bin`` and their ``_mask.bin``
counterparts) were made with it.


Audio samples
^^^^^^^^^^^^^

WAV (all targets)
"""""""""""""""""
**Support:** library, read only.

``wavfile`` parses the RIFF/WAVE header of a WAV file that is already in
memory and exposes the header fields (sample rate, bit depth, format tag,
channel count, block alignment, data offset and size). It recognises PCM,
IMA-ADPCM, IEEE float, A-law, mu-law and DVI ADPCM in the ``Format`` enum,
but it does not decode any of them. Reading the sample data and playing it is
up to your program.

On the Commander X16 the sample rate can be converted to a VERA rate with the
formula in the module's header. PCM encoding is not Amiga-native: 8-bit PCM
WAV is unsigned (silence = ``$80``) and 16-bit PCM WAV is signed
little-endian, while Paula plays signed 8-bit samples and the 14-bit path
consumes native big-endian 16-bit words. The header parser never converts
sample data, so m68k programs must convert it before playback; the module has
mono and stereo helpers for both widths (16-bit PCM needs a byte swap, not a
sign flip) and a de-interleave helper for data that is already big-endian.
See :ref:`the wavfile library section <library-wavfile>` for the routines,
the chip-RAM requirements and the unsupported sample formats.
The ``sound`` module converts a sample rate into a Paula period
(:ref:`amigaos-libraries`).

Examples: ``examples/amiga/stream-wav.p8`` and ``examples/amiga/wavc.p8``.

IMA-ADPCM (Commander X16 and m68k)
""""""""""""""""""""""""""""""""""
**Support:** library, read only.

The ``adpcm`` module decodes IMA ADPCM, mono or stereo. One byte holds two
16-bit samples, so the data is four times smaller than raw PCM at about 13
bits of precision. Prog8 only accepts the 256-byte block variant (some tools
default to other block sizes), and the decoder output is 16-bit PCM. See
:ref:`the adpcm library section <library-adpcm>` for the decoder routines,
the per-target output locations and the ffmpeg command that produces
compatible files.

Example: ``examples/amiga/adpcmbench.p8`` decodes the bundled
``small-adpcm-mono.wav`` and ``small-adpcm-stereo.wav``.

Music (Amiga only)
^^^^^^^^^^^^^^^^^^
**Support:** library (playback), read only.

``ptplayer`` replays ProTracker MOD files from memory. Playback uses Paula
through the custom chipset, so it is Amiga only and not available on
``qemu68k``. The module does not parse or convert the file, it hands it to
the replay routine; see :ref:`amigaos-libraries` for the player API and the
`MOD format description <https://moddingwiki.shikadi.net/wiki/MOD_Format>`_
for the file layout. Example: ``examples/amiga/modplay.p8``.


Data compression
^^^^^^^^^^^^^^^^

PackBits / ByteRun1 RLE (all targets)
"""""""""""""""""""""""""""""""""""""
**Support:** library, read and write on all targets.

This is the RLE encoding used by MacPaint and by IFF ILBM images. The
``compression`` module encodes and decodes it on every target, and on the X16
it can decode straight into VERA VRAM. Blocks can be concatenated. See
:ref:`the compression library section <library-compression>` for the
routines and the per-target address-width differences.

ZX0 (6502 and m68k targets)
"""""""""""""""""""""""""""
**Support:** library, decode only; compression is host-side.

ZX0 is Einar Saukas' LZ compression format. The ``compression`` module
decodes it on the 6502 and m68k targets (see
:ref:`the compression library section <library-compression>`); the decoders
are memory-only, not bank- or I/O-aware, so they cannot decompress directly
into VRAM.

The 6502 decoder requires the *classic* ZX0 format, so compress with
``salvador -classic``. The m68k decoder takes raw headerless data as salvador
produces it by default. ``scripts/zx0-compress-prefix-size.py`` compresses a
file and prepends a big-endian 32-bit original-size field, which is convenient
when you also need to know how much to allocate.

ZX0 is also what the IZX image planes use. It has the best compression ratio of
the formats listed here and decompresses faster than LZSA, but RLE and TSCrunch
are faster still.

TSCrunch (6502 targets)
"""""""""""""""""""""""""
**Support:** library, decode only; compression is host-side.

The ``compression`` module decodes TSCrunch with near-RLE speed but better
ratios, and the in-place decoder variant saves a buffer when the compressed
data is already loaded (see
:ref:`the compression library section <library-compression>`). That variant
expects a PRG-style file with a two-byte load address and data compressed
with the TSCrunch tool's ``-i`` option. Both are memory-only and not bank or
I/O aware. See `TSCrunch <https://github.com/tonysavon/TSCrunch>`_.

LZSA (Commander X16 only)
"""""""""""""""""""""""""
**Support:** X16 kernal, decode only; compression is host-side.

The X16 kernal provides LZSA decompression in ROM, exposed by the ``cx16``
module (including a streaming variant that pulls bytes from a callback). This
is the only compression format implemented by the machine itself; it is fast,
though RLE still decodes faster. There is no compressor in Prog8, so use the
X16 LZSA tool chain to create the data. Note that the kernal accepts its own
LZSA variant, not arbitrary LZSA1/LZSA2 streams.


Converter scripts
^^^^^^^^^^^^^^^^^
.. index:: single: File formats; Converter scripts

===============================  =======================  =================================  ===========
Script                           Input                    Output                             Platform
===============================  =======================  =================================  ===========
``bmx.py``                       PNG, BMP and similar     BMX, and BMX back to PNG           X16
``amiga-export-izx.py``          images (incl. IFF ILBM)  IZX, ``--info`` / ``--display``    Amiga
``amiga-bobspriteconv.py``       images                   BOB/sprite ``.bin`` plus includes  Amiga
``zx0-compress-prefix-size.py``  any file                 ZX0 with size prefix               all targets
===============================  =======================  =================================  ===========

The image converter scripts need Pillow, and they share the palette and
dithering helpers in ``scripts/cx16images.py``. ``bmx.py`` and
``amiga-export-izx.py`` also have a ``show``/``--display`` mode that renders an
existing file, which is handy to verify a conversion.
