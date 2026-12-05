#!/usr/bin/env python3
"""
IZX image format - exporter and inspection tool.

IZX is a planar image format for Amiga OCS/ECS/AGA hardware: a 60-byte
big-endian header, an optional ECS/AGA palette, and one ZX0-compressed stream
per bitplane (plus an optional cookie-cut mask), so the decoded data can be
copied straight into BitMap planes.

The full specification lives in the Prog8 manual, docs/source/fileformats.rst
in the Prog8 repository. Files normally use the .izx extension; the four magic
bytes in the header remain 'IZX0'.

Converts images (PNG, BMP and anything else Pillow reads, plus IFF ILBM/PBM
parsed natively) into IZX, and inspects or decodes existing files:

    amiga-export-izx.py input.png output.izx [--aga] [--max-colors 32] ...
    amiga-export-izx.py existing.izx --info
    amiga-export-izx.py existing.izx --display

Needs Pillow and the 'salvador' executable (ZX0 compressor). IFF input is
decoded by this script itself, no external converter tool. HAM6 output
(--ham) additionally needs the 'abc2' converter on PATH.
"""

import argparse
import os
import struct
import subprocess
import sys
from dataclasses import dataclass, field
from enum import IntFlag
from PIL import Image

if __package__:
    from .cx16images import BAYER_4X4, BAYER_8X8, apply_ordered_dither
else:
    from cx16images import BAYER_4X4, BAYER_8X8, apply_ordered_dither


class IZXOption(IntFlag):
    """Bits in the header's 16-bit options field."""
    AGA = 0x0001   # palette entries are packed 0x00RRGGBB (AGA), else 16-bit $0RGB (ECS)
    EHB = 0x0002   # display with extra half-brite (6 planes)
    HAM = 0x0004   # display in hold-and-modify (6 or 8 planes)


# HAM6 can be generated with --ham (external abc2 tool); HAM8/SHAM are
# recognized but not generated. EHB can be generated with --ehb.
# No hires/interlace bits: the displaying system may choose the display resolution as it sees fit.
VALID_OPTIONS = IZXOption.AGA | IZXOption.EHB | IZXOption.HAM
INVALID_OPTIONS = 0xFFFF & ~int(VALID_OPTIONS)


class ZX0Codec:
    """ZX0 compression via salvador, and decompression mirroring unZX0."""

    class _BitReader:
        """MSB-first bit reader with independent byte-aligned reads (mirrors salvador)."""

        def __init__(self, data):
            self._data = data
            self._pos = 0
            self._bits = 0
            self._mask = 0

        def read_bit(self):
            if self._mask == 0:
                if self._pos >= len(self._data):
                    return -1
                self._bits = self._data[self._pos]
                self._pos += 1
                self._mask = 128
            bit = 1 if self._bits & 128 else 0
            self._bits = (self._bits << 1) & 0xFF
            self._mask >>= 1
            return bit

        def read_byte(self):
            if self._pos >= len(self._data):
                return -1
            byte = self._data[self._pos]
            self._pos += 1
            return byte

    @staticmethod
    def compress(data_bytes):
        """Compress raw bytes using salvador executable (ZX0 format)."""
        import tempfile
        with tempfile.NamedTemporaryFile(prefix="izx_plane_", suffix=".raw", delete=False) as f:
            temp_raw = f.name
            f.write(data_bytes)
        temp_zx0 = temp_raw + ".zx0"

        try:
            subprocess.run(
                ["salvador", temp_raw, temp_zx0],
                check=True,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            with open(temp_zx0, "rb") as f:
                compressed_data = f.read()
        except FileNotFoundError:
            raise SystemExit("error: 'salvador' executable not found on PATH (needed for ZX0 compression)")
        finally:
            if os.path.exists(temp_raw):
                os.remove(temp_raw)
            if os.path.exists(temp_zx0):
                os.remove(temp_zx0)

        return compressed_data

    @staticmethod
    def _read_elias(reader):
        value = 1
        while True:
            bit = reader.read_bit()
            if bit != 0:
                if bit < 0:
                    raise ValueError("truncated ZX0 stream in Elias code")
                return value
            data = reader.read_bit()
            if data < 0:
                raise ValueError("truncated ZX0 stream in Elias code")
            value = (value << 1) | data

    @staticmethod
    def _read_elias_prefix(reader, first_bit):
        # First length bit comes from the offset LSB; a set bit means length 1.
        if first_bit != 0:
            return 1
        value = (1 << 1) | reader.read_bit()
        while True:
            bit = reader.read_bit()
            if bit != 0:
                if bit < 0:
                    raise ValueError("truncated ZX0 stream in Elias code")
                return value
            data = reader.read_bit()
            if data < 0:
                raise ValueError("truncated ZX0 stream in Elias code")
            value = (value << 1) | data

    @staticmethod
    def _read_offset_msb(reader):
        # Offset high byte accumulates from $FE (see unZX0 in
        # compiler/res/prog8lib/shared_m68k_compression.p8); it is stored
        # incremented, so $FF marks end-of-data.
        value = 0xFE
        while True:
            bit = reader.read_bit()
            if bit < 0:
                raise ValueError("truncated ZX0 stream in offset")
            if bit != 0:
                value = (value + 1) & 0xFF
                return None if value == 0 else value
            data = reader.read_bit()
            if data < 0:
                raise ValueError("truncated ZX0 stream in offset")
            value = ((value << 1) | data) & 0xFF

    @staticmethod
    def decompress(data):
        """Decompress ZX0 data, as produced by salvador and decoded by unZX0.

        Faithful transliteration of the 68000 unZX0 routine in
        compiler/res/prog8lib/shared_m68k_compression.p8 (Einar Saukas' format).
        """
        reader = ZX0Codec._BitReader(data)
        out = bytearray()
        offset = 1
        first = True
        while True:
            if first:
                first = False
                is_match = 0
            else:
                is_match = reader.read_bit()
                if is_match < 0:
                    raise ValueError("truncated ZX0 stream")
            if is_match == 0:
                for _ in range(ZX0Codec._read_elias(reader)):
                    byte = reader.read_byte()
                    if byte < 0:
                        raise ValueError("truncated ZX0 literals")
                    out.append(byte)
                is_match = reader.read_bit()
                if is_match < 0:
                    raise ValueError("truncated ZX0 stream")
            if is_match:
                high = ZX0Codec._read_offset_msb(reader)
                if high is None:
                    break
                low = reader.read_byte()
                if low < 0:
                    raise ValueError("truncated ZX0 offset")
                # Negative 16-bit offset halved: the stored low byte's bit 0 is
                # a length bit, the remaining 15 bits are the offset magnitude.
                # (Arithmetic shift, like the 68k asr.l: floor for negatives.)
                offset = -((((high << 8) | low) - 0x10000) >> 1)
                length = ZX0Codec._read_elias_prefix(reader, low & 1) + 1
            else:
                length = ZX0Codec._read_elias(reader)
            if offset > len(out):
                raise ValueError("invalid ZX0 offset")
            for _ in range(length):
                out.append(out[len(out) - offset])
        return bytes(out)


@dataclass
class IFFImage:
    """Decoded IFF ILBM image: raw bitplanes plus display metadata."""
    width: int
    height: int
    origin: tuple = (0, 0)
    planes: int = 1
    ehb: bool = False
    ham: bool = False
    palette: list = field(default_factory=list)   # flat CMAP bytes (RGB888 triples)
    plane_data: list = field(default_factory=list)  # one bytearray per color plane
    mask_data: bytearray | None = None
    stride: int = 0                               # padded bytes per plane row

    def to_pil(self):
        """Reconstruct a PIL image from the bitplanes (plain indexed mode)."""
        indices = bytearray(self.width * self.height)
        for y in range(self.height):
            for x in range(self.width):
                byte, bit = x // 8, 7 - (x % 8)
                index = 0
                for plane in range(self.planes):
                    if self.plane_data[plane][y * self.stride + byte] & (1 << bit):
                        index |= 1 << plane
                indices[y * self.width + x] = index
        palette = list(self.palette)
        palette += [0] * (768 - len(palette))
        img = Image.frombytes("P", (self.width, self.height), bytes(indices))
        img.putpalette(palette[:768])
        if self.mask_data is not None:
            alpha = bytearray(self.width * self.height)
            for y in range(self.height):
                for x in range(self.width):
                    byte, bit = x // 8, 7 - (x % 8)
                    alpha[y * self.width + x] = 255 if (self.mask_data[y * self.stride + byte] & (1 << bit)) else 0
            img = img.convert("RGBA")
            img.putalpha(Image.frombytes("L", (self.width, self.height), bytes(alpha)))
        return img


class IFFDecoder:
    """Native IFF ILBM/PBM chunk parser (no external converter tool)."""

    @staticmethod
    def iter_chunks(data):
        if len(data) < 12 or data[:4] != b"FORM" or data[8:12] not in (b"ILBM", b"PBM "):
            return
        pos = 12
        while pos + 8 <= len(data):
            chunk_id = data[pos : pos + 4]
            size = struct.unpack(">I", data[pos + 4 : pos + 8])[0]
            if pos + 8 + size > len(data):
                break
            yield chunk_id, data[pos + 8 : pos + 8 + size]
            pos += 8 + size + (size & 1)

    @staticmethod
    def decode_byterun1(data, start, expected_size):
        """Decode ByteRun1 from data[start:] into exactly expected_size output bytes.

        Returns (output_bytes, index_after_consumed_input). ByteRun1 rows have
        variable compressed length, so callers cannot assume a fixed input stride.
        """
        out = bytearray()
        pos = start
        while pos < len(data) and len(out) < expected_size:
            control = data[pos]
            pos += 1
            if control == 128:
                continue
            if control < 128:
                count = control + 1
                out.extend(data[pos : pos + count])
                pos += count
            else:
                out.extend(bytes([data[pos]]) * (257 - control))
                pos += 1
        if len(out) != expected_size:
            raise ValueError(f"ByteRun1 stream decoded to {len(out)} bytes, expected {expected_size}")
        return bytes(out), pos

    @staticmethod
    def read_ilbm(input_path):
        """Parse an IFF ILBM file into an IFFImage, or None if not ILBM.

        Decodes BMHD, CMAP and BODY (raw or ByteRun1, plane-interleaved, plus the
        optional HasMask plane). CAMG, when present, marks EHB/HAM so those images
        can be re-exported losslessly instead of being flattened to RGB.
        """
        with open(input_path, "rb") as f:
            head = f.read(12)
        if len(head) < 12 or head[:4] != b"FORM" or head[8:12] != b"ILBM":
            return None
        with open(input_path, "rb") as f:
            data = f.read()
        chunks = {}
        for chunk_id, payload in IFFDecoder.iter_chunks(data):
            chunks.setdefault(chunk_id, payload)
        if b"BMHD" not in chunks or b"BODY" not in chunks:
            return None
        bmhd = chunks[b"BMHD"]
        if len(bmhd) < 20:
            return None
        (width, height, origin_x, origin_y, planes, masking, compression, _pad,
         _transparent, _xaspect, _yaspect, _page_width, _page_height) = struct.unpack(">HHhhBBBBHBBhh", bmhd[:20])
        mode = struct.unpack(">I", chunks[b"CAMG"][:4])[0] if b"CAMG" in chunks and len(chunks[b"CAMG"]) >= 4 else 0
        ehb = bool(mode & 0x0080)
        ham = bool(mode & 0x0800)
        if not 1 <= planes <= 8 or width < 1 or height < 1 or compression not in (0, 1):
            raise ValueError(f"unsupported ILBM file '{input_path}'")

        stride = ((width + 15) // 16) * 2
        body = chunks[b"BODY"]
        pos = 0

        def next_row():
            nonlocal pos
            if compression == 1:
                row, pos = IFFDecoder.decode_byterun1(body, pos, stride)
            else:
                row = body[pos : pos + stride]
                if len(row) != stride:
                    raise ValueError(f"truncated BODY in '{input_path}'")
                pos += stride
            return row

        plane_data = [bytearray(stride * height) for _ in range(planes)]
        mask_data = bytearray(stride * height) if masking == 1 else None
        for y in range(height):
            if mask_data is not None:
                # ILBM HasMask: the mask plane row precedes the color plane rows.
                mask_data[y * stride : (y + 1) * stride] = next_row()
            for plane in range(planes):
                plane_data[plane][y * stride : (y + 1) * stride] = next_row()

        return IFFImage(
            width=width,
            height=height,
            origin=(origin_x, origin_y),
            planes=planes,
            ehb=ehb,
            ham=ham,
            palette=list(chunks.get(b"CMAP", b"")),
            plane_data=plane_data,
            mask_data=mask_data,
            stride=stride,
        )

    @staticmethod
    def read_pbm(input_path):
        """Parse an IFF PBM (packed-pixel) file into a PIL image, or None if not PBM.

        PBM has no bitplanes: BMHD's plane field is bytes per pixel (1 = 8-bit
        indexed with CMAP, 3 = 24-bit RGB). Rows are padded to an even byte count.
        """
        with open(input_path, "rb") as f:
            head = f.read(12)
        if len(head) < 12 or head[:4] != b"FORM" or head[8:12] != b"PBM ":
            return None
        with open(input_path, "rb") as f:
            data = f.read()
        chunks = {}
        for chunk_id, payload in IFFDecoder.iter_chunks(data):
            chunks.setdefault(chunk_id, payload)
        bmhd = chunks.get(b"BMHD")
        body = chunks.get(b"BODY")
        if bmhd is None or body is None or len(bmhd) < 20:
            return None
        (width, height, _ox, _oy, nbytes, masking, compression, _pad,
         _transparent, _xaspect, _yaspect, _pw, _ph) = struct.unpack(">HHhhBBBBHBBhh", bmhd[:20])
        if nbytes not in (1, 3) or width < 1 or height < 1 or compression not in (0, 1):
            raise ValueError(f"unsupported PBM file '{input_path}'")
        if masking != 0:
            print(f"warning: PBM masking type {masking} not supported; ignoring mask", file=sys.stderr)
        row_bytes = width * nbytes
        stride = (row_bytes + 1) & ~1
        pos = 0
        raw = bytearray()
        for _y in range(height):
            if compression == 1:
                row, pos = IFFDecoder.decode_byterun1(body, pos, stride)
            else:
                row = body[pos : pos + stride]
                if len(row) != stride:
                    raise ValueError(f"truncated PBM BODY in '{input_path}'")
                pos += stride
            raw.extend(row[:row_bytes])
        if nbytes == 1:
            palette = list(chunks.get(b"CMAP", b""))
            palette += [0] * (768 - len(palette))
            img = Image.frombytes("P", (width, height), bytes(raw))
            img.putpalette(palette[:768])
            return img
        return Image.frombytes("RGB", (width, height), bytes(raw))


class IZXEncoder:
    """Convert images (Pillow, ILBM, PBM) into IZX planar files."""

    def __init__(self, force_aga=False, max_colors=256, dither="none", no_palette=False,
                 origin=(0, 0), mask_from_alpha=False, ehb=False, ham=False):
        self.force_aga = force_aga
        self.max_colors = max_colors
        self.dither = dither
        self.no_palette = no_palette
        self.origin = origin
        self.mask_from_alpha = mask_from_alpha
        self.ehb = ehb
        self.ham = ham

    @staticmethod
    def expected_palette_entries(options, num_planes):
        """Number of base palette entries an IZX file carries for its mode."""
        if options & IZXOption.EHB:
            return 32
        if options & IZXOption.HAM:
            return 16 if num_planes == 6 else 64
        return 1 << num_planes

    @staticmethod
    def channel_8to4(color: int) -> int:
        """Accurate conversion of a single 8-bit color channel value to 4 bits."""
        return (color * 15 + 135) >> 8

    @staticmethod
    def sort_palette_dark_to_light(img):
        """Sort a paletted image by luminance and move black to palette index 0."""
        palette = img.getpalette() or []
        _, max_value = img.getextrema()
        colors = []
        for index in range(max_value + 1):
            offset = index * 3
            rgb = palette[offset : offset + 3]
            colors.append(tuple((rgb + [0, 0, 0])[:3]))

        def sort_key(index):
            r, g, b = colors[index]
            luminance = 299 * r + 587 * g + 114 * b
            return (0 if (r, g, b) == (0, 0, 0) else 1, luminance, r, g, b)

        order = sorted(range(len(colors)), key=sort_key)
        remap = [0] * len(colors)
        for new_index, old_index in enumerate(order):
            remap[old_index] = new_index

        pixels = bytes(remap[index] for index in img.tobytes())
        sorted_img = Image.frombytes("P", img.size, pixels)
        sorted_palette = [component for index in order for component in colors[index]]
        sorted_palette.extend([0] * (768 - len(sorted_palette)))
        sorted_img.putpalette(sorted_palette)
        return sorted_img

    @staticmethod
    def build_ecs_palette(palette_rgb, num_colors):
        """Build a flat UWORD array suitable for LoadRGB4(ViewPort, table, count).

        Format: $0RGB (16 bits per color, accurately converted using channel_8to4)
        """
        ecs_table = bytearray()
        for i in range(num_colors):
            r = IZXEncoder.channel_8to4(palette_rgb[i * 3])
            g = IZXEncoder.channel_8to4(palette_rgb[i * 3 + 1])
            b = IZXEncoder.channel_8to4(palette_rgb[i * 3 + 2])
            rgb12 = ((r & 0x0F) << 8) | ((g & 0x0F) << 4) | (b & 0x0F)
            ecs_table.extend(struct.pack(">H", rgb12))
        return bytes(ecs_table)

    @staticmethod
    def build_aga_palette(palette_rgb, num_colors):
        """Build a flat ULONG array of ARGB 32-bit colors (0x00RRGGBB).

        Format: 32 bits per color (Alpha=0x00, Red=8bit, Green=8bit, Blue=8bit)
        """
        aga_table = bytearray()
        for i in range(num_colors):
            r8 = palette_rgb[i * 3]
            g8 = palette_rgb[i * 3 + 1]
            b8 = palette_rgb[i * 3 + 2]
            argb32 = (r8 << 16) | (g8 << 8) | b8
            aga_table.extend(struct.pack(">I", argb32))
        return bytes(aga_table)

    def export(self, input_path, output_path):
        if self.ehb and self.ham:
            raise ValueError("--ehb and --ham are mutually exclusive")
        source = IFFDecoder.read_ilbm(input_path)
        if source is not None:
            if source.ehb or source.ham:
                # EHB/HAM: keep the raw bitplanes + base palette, tag the mode.
                self._export_mode(source, output_path)
                return
            img = source.to_pil()
        else:
            img = IFFDecoder.read_pbm(input_path)
            if img is None:
                img = Image.open(input_path)
        if self.ham:
            self._export_ham(img, output_path)
        elif self.ehb:
            self._export_ehb(img, output_path)
        else:
            self._export_indexed(img, output_path)

    def _warn_unless_aga_hires(self, num_planes, options):
        # ECS/OCS hires supports at most 4 bitplanes; anything more needs AGA.
        # IZX records no display mode, so this is a warning, not an error: the
        # file is perfectly displayable in lores (or scrolled). The display
        # path enforces the rule when it picks a mode.
        if num_planes > 4 and not (options & IZXOption.AGA):
            print(f"warning: {num_planes} planes without the AGA option: "
                  f"lores-only on ECS/OCS; hires display needs AGA",
                  file=sys.stderr)

    def _export_mode(self, source, output_path):
        """Write EHB/HAM IZX directly from raw ILBM bitplanes."""
        options = IZXOption(0)
        if source.ehb:
            options |= IZXOption.EHB
        if source.ham:
            options |= IZXOption.HAM
        if self.force_aga or (source.ham and source.planes == 8):
            options |= IZXOption.AGA
        self._warn_unless_aga_hires(source.planes, options)
        num_colors = self.expected_palette_entries(int(options), source.planes)
        palette_rgb = list(source.palette) + [0] * (num_colors * 3 - len(source.palette))
        palette_rgb = palette_rgb[: num_colors * 3]

        compressed_planes = [ZX0Codec.compress(bytes(plane)) for plane in source.plane_data]
        mask_data = ZX0Codec.compress(bytes(source.mask_data)) if source.mask_data is not None else None
        self._write_file(
            output_path,
            width=source.width,
            height=source.height,
            origin=source.origin,
            num_planes=source.planes,
            options=options,
            num_palette_entries=num_colors,
            palette_bytes=self.build_aga_palette(palette_rgb, num_colors) if options & IZXOption.AGA else self.build_ecs_palette(palette_rgb, num_colors),
            compressed_planes=compressed_planes,
            mask_data=mask_data,
        )
        print(f"Image: {source.width}x{source.height} (stride {((source.width + 15) // 16) * 2} bytes/row), "
              f"Planes: {source.planes} [{options.name or 'indexed'}]")
        print(f"Saved '{output_path}' ({os.path.getsize(output_path)} bytes total)")

    def _composited_rgb(self, img, mask_pixels):
        """Flatten transparency onto an opaque background, return an RGB image."""
        if img.mode == "RGB":
            return img
        if img.mode in ("RGBA", "LA") or (img.mode == "P" and "transparency" in img.info):
            background = Image.new("RGB", img.size, (0, 0, 0) if mask_pixels else (255, 255, 255))
            rgba = img if img.mode == "RGBA" else img.convert("RGBA")
            background.paste(rgba, mask=rgba.split()[3])
            return background
        return img.convert("RGB")

    def _export_ham(self, img, output_path):
        """Generate a 6-plane HAM6 image via the external abc2 tool."""
        import tempfile
        mask_pixels = self._extract_mask_pixels(img)
        rgb = self._composited_rgb(img, mask_pixels)
        with tempfile.TemporaryDirectory(prefix="izx_ham_") as tmpdir:
            src_png = os.path.join(tmpdir, "src.png")
            iff_path = os.path.join(tmpdir, "ham.iff")
            rgb.save(src_png)
            cmd = ["abc2", src_png, "-ham", "-iff", iff_path]
            dither_flag = {"fs": "-floyd", "ordered4": "-bayer", "ordered8": "-bayer"}.get(self.dither)
            if dither_flag:
                cmd.append(dither_flag)
            try:
                subprocess.run(cmd, check=True, capture_output=True, text=True)
            except FileNotFoundError:
                raise SystemExit("error: 'abc2' executable not found on PATH (needed for --ham HAM encoding)")
            except subprocess.CalledProcessError as e:
                detail = (e.stderr or e.stdout or "").strip().splitlines()
                detail = detail[-1] if detail else "abc2 failed"
                raise RuntimeError(f"'abc2 -ham' failed: {detail}")
            source = IFFDecoder.read_ilbm(iff_path)
            if source is None or not source.ham:
                raise RuntimeError("abc2 did not produce a HAM ILBM file as expected")
            if mask_pixels is not None and len(mask_pixels) == source.width * source.height:
                # abc2 encodes no mask; planarize the captured one ourselves.
                width, height = source.width, source.height
                stride = ((width + 15) // 16) * 2
                raw = bytearray()
                for y in range(height):
                    current, bits = 0, 0
                    for x in range(width):
                        current = (current << 1) | (1 if mask_pixels[y * width + x] else 0)
                        bits += 1
                        if bits == 8:
                            raw.append(current)
                            current, bits = 0, 0
                    if bits:
                        raw.append(current << (8 - bits))
                    if len(raw) % 2 != 0:
                        raw.append(0)
                source.mask_data = raw
            self._export_mode(source, output_path)

    def _export_ehb(self, img, output_path):
        """Generate a 6-plane EHB image from any input: 32 base colors + halves."""
        if self.max_colors != 256:
            print("note: --max-colors is ignored with --ehb (always 32 base colors)",
                  file=sys.stderr)
        mask_pixels = self._extract_mask_pixels(img)
        rgb = self._composited_rgb(img, mask_pixels)

        # Base palette: 32 colors, canonical order (black at 0).
        base_img = rgb.quantize(colors=32, method=Image.Quantize.MEDIANCUT, dither=Image.Dither.NONE)
        base_img = self.sort_palette_dark_to_light(base_img)
        base_pal = base_img.getpalette()[: 32 * 3]
        base_pal += [0] * (32 * 3 - len(base_pal))
        base = [tuple(base_pal[i * 3 : i * 3 + 3]) for i in range(32)]
        ehb64 = base + [(r // 2, g // 2, b // 2) for (r, g, b) in base]

        # The quantized image has at most 32 distinct colors: map each unique
        # RGB value once to its nearest EHB color, then remap all pixels.
        uniques = set()
        raw = base_img.convert("RGB").tobytes()
        for i in range(0, len(raw), 3):
            uniques.add((raw[i], raw[i + 1], raw[i + 2]))
        nearest = {}
        for color in uniques:
            best, best_dist = 0, None
            for j, (er, eg, eb) in enumerate(ehb64):
                dist = (color[0] - er) ** 2 + (color[1] - eg) ** 2 + (color[2] - eb) ** 2
                if best_dist is None or dist < best_dist:
                    best, best_dist = j, dist
            nearest[color] = best
        indices = bytearray(nearest[(raw[i], raw[i + 1], raw[i + 2])]
                            for i in range(0, len(raw), 3))

        width, height = base_img.size
        options = IZXOption.EHB | (IZXOption.AGA if self.force_aga else IZXOption(0))
        self._warn_unless_aga_hires(6, options)
        print(f"Image: {width}x{height} (stride {((width + 15) // 16) * 2} bytes/row), "
              f"Planes: 6 [{options.name or 'EHB'}]")

        compressed_planes = []
        for plane in range(6):
            raw_bytes = self._plane_to_raw(bytes(indices), width, height, plane)
            c_data = ZX0Codec.compress(raw_bytes)
            compressed_planes.append(c_data)
            print(f"  Plane {plane + 1}: {len(raw_bytes)} -> {len(c_data)} bytes")

        mask_data = self._compress_mask(mask_pixels, width, height)

        if self.no_palette:
            num_palette_entries = 0
            palette_bytes = b""
        else:
            num_palette_entries = 32
            flat_base = [c for triple in base for c in triple]
            palette_bytes = (self.build_aga_palette(flat_base, 32) if options & IZXOption.AGA
                             else self.build_ecs_palette(flat_base, 32))
        self._write_file(
            output_path,
            width=width,
            height=height,
            origin=self.origin,
            num_planes=6,
            options=options,
            num_palette_entries=num_palette_entries,
            palette_bytes=palette_bytes,
            compressed_planes=compressed_planes,
            mask_data=mask_data,
        )
        print(f"\nSaved '{output_path}' ({os.path.getsize(output_path)} bytes total)")

    def _export_indexed(self, img, output_path):
        mask_pixels = self._extract_mask_pixels(img)
        img = self._quantize_image(img, mask_pixels)

        width, height = img.size

        # Scanlines are padded to a 16-bit word boundary in the plane streams.

        # Determine required bitplanes (color planes; mask appended later)
        _, max_val = img.getextrema()
        color_planes = max_val.bit_length() if max_val > 0 else 1

        # Plain indexed image: AGA is the only option here (EHB has its own path).
        options = IZXOption.AGA if (self.force_aga or color_planes > 5) else IZXOption(0)
        mode_str = "AGA (32-bit ARGB)" if options & IZXOption.AGA else "ECS (16-bit $0RGB)"
        self._warn_unless_aga_hires(color_planes, options)

        print(
            f"Image: {width}x{height} (stride {((width + 15) // 16) * 2} bytes/row), "
            f"Planes: {color_planes} [{mode_str}]"
        )

        pixel_bytes = img.tobytes()
        compressed_planes = []
        for plane in range(color_planes):
            raw_bytes = self._plane_to_raw(pixel_bytes, width, height, plane)
            c_data = ZX0Codec.compress(bytes(raw_bytes))
            compressed_planes.append(c_data)
            print(f"  Plane {plane + 1}: {len(raw_bytes)} -> {len(c_data)} bytes")

        mask_data = self._compress_mask(mask_pixels, width, height)

        num_planes = len(compressed_planes)
        if num_planes > 8:
            raise ValueError(f"too many color planes ({num_planes}, max 8); reduce colors")

        # Extract Palette Data (unless omitted: palette supplied externally)
        if self.no_palette:
            num_palette_entries = 0
            palette_bytes = b""
        else:
            num_palette_entries = 1 << color_planes
            raw_palette_rgb = img.getpalette()[: num_palette_entries * 3]
            raw_palette_rgb += [0] * (num_palette_entries * 3 - len(raw_palette_rgb))
            if options & IZXOption.AGA:
                palette_bytes = self.build_aga_palette(raw_palette_rgb, num_palette_entries)
            else:
                palette_bytes = self.build_ecs_palette(raw_palette_rgb, num_palette_entries)

        self._write_file(
            output_path,
            width=width,
            height=height,
            origin=self.origin,
            num_planes=num_planes,
            options=options,
            num_palette_entries=num_palette_entries,
            palette_bytes=palette_bytes,
            compressed_planes=compressed_planes,
            mask_data=mask_data,
        )

        file_size = os.path.getsize(output_path)
        print(f"\nSaved '{output_path}' ({file_size} bytes total)")
        print(f"Header: 60 | Palette: {len(palette_bytes)} ({num_palette_entries} entries) | Streams: {sum(len(p) for p in compressed_planes) + (len(mask_data) if mask_data else 0)}")

    def _extract_mask_pixels(self, img):
        # Capture the alpha channel as the cookie-cut mask before compositing
        # (mask bit 1 = pixel visible).
        if not self.mask_from_alpha:
            return None
        if img.mode in ("RGBA", "LA"):
            alpha = img.split()[-1]
            return [1 if a >= 128 else 0 for a in
                    (alpha.get_flattened_data() if hasattr(alpha, "get_flattened_data") else alpha.getdata())]
        if img.mode == "P" and "transparency" in img.info:
            alpha = img.info["transparency"]
            if isinstance(alpha, bytes):
                return [1 if a >= 128 else 0 for a in alpha[: img.size[0] * img.size[1]]]
            return [1 if i != alpha else 0 for i in
                    (img.get_flattened_data() if hasattr(img, "get_flattened_data") else img.getdata())]
        print("warning: --mask-from-alpha given but image has no alpha channel; no mask stored",
              file=sys.stderr)
        return None

    def _quantize_image(self, img, mask_pixels):
        # Quantize to a paletted image, compositing transparency first.
        # Mirrors the original export flow: P input skips quantization and is
        # only sorted; anything else goes through MEDIANCUT (+ dither).
        if img.mode == "P":
            return self.sort_palette_dark_to_light(img)
        if img.mode in ("RGBA", "LA") or (img.mode == "P" and "transparency" in img.info):
            # Opaque background for compositing: black when the alpha channel
            # doubles as the mask (avoids white fringes), white otherwise.
            background = Image.new("RGB", img.size, (0, 0, 0) if mask_pixels else (255, 255, 255))
            if img.mode != "RGBA":
                img = img.convert("RGBA")
            background.paste(img, mask=img.split()[3])
            img = background

        if self.dither == "fs":
            # Pillow ignores dither in quantize() unless a palette is passed
            # (https://github.com/python-pillow/Pillow/issues/5836): derive the
            # palette first, then quantize into it with dithering enabled.
            palette_img = img.quantize(
                colors=self.max_colors,
                method=Image.Quantize.MEDIANCUT,
            )
            img = img.quantize(
                colors=self.max_colors,
                method=Image.Quantize.MEDIANCUT,
                palette=palette_img,
                dither=Image.Dither.FLOYDSTEINBERG,
            )
        elif self.dither in ("ordered4", "ordered8"):
            matrix = BAYER_4X4 if self.dither == "ordered4" else BAYER_8X8
            palette_img = img.quantize(
                colors=self.max_colors,
                method=Image.Quantize.MEDIANCUT,
            )
            img = apply_ordered_dither(img, palette_img, matrix)
        else:
            img = img.quantize(
                colors=self.max_colors,
                method=Image.Quantize.MEDIANCUT,
                dither=Image.Dither.NONE,
            )
        return self.sort_palette_dark_to_light(img)

    @staticmethod
    def _plane_to_raw(pixel_bytes, width, height, plane):
        plane_mask = 1 << plane
        raw_bytes = bytearray()
        for y in range(height):
            row_start = y * width
            row_pixels = pixel_bytes[row_start : row_start + width]
            current_byte = 0
            bit_count = 0
            for pixel in row_pixels:
                bit = 1 if (pixel & plane_mask) else 0
                current_byte = (current_byte << 1) | bit
                bit_count += 1
                if bit_count == 8:
                    raw_bytes.append(current_byte)
                    current_byte = 0
                    bit_count = 0
            if bit_count > 0:
                current_byte <<= 8 - bit_count
                raw_bytes.append(current_byte)
            # Pad scanline to 16-bit word boundary
            if len(raw_bytes) % 2 != 0:
                raw_bytes.append(0)
        return raw_bytes

    @staticmethod
    def _compress_mask(mask_pixels, width, height):
        if mask_pixels is None:
            return None
        # Compress the cookie-cut mask as its own stream (mask bit 1 = visible).
        raw_bytes = bytearray()
        for y in range(height):
            row_start = y * width
            current_byte = 0
            bit_count = 0
            for bit in mask_pixels[row_start : row_start + width]:
                current_byte = (current_byte << 1) | (1 if bit else 0)
                bit_count += 1
                if bit_count == 8:
                    raw_bytes.append(current_byte)
                    current_byte = 0
                    bit_count = 0
            if bit_count > 0:
                current_byte <<= 8 - bit_count
                raw_bytes.append(current_byte)
            # Pad scanline to 16-bit word boundary
            if len(raw_bytes) % 2 != 0:
                raw_bytes.append(0)
        mask_data = ZX0Codec.compress(bytes(raw_bytes))
        print(f"  Mask plane: {len(raw_bytes)} -> {len(mask_data)} bytes")
        return mask_data

    @staticmethod
    def _write_file(output_path, width, height, origin, num_planes, options,
                    num_palette_entries, palette_bytes, compressed_planes, mask_data):
        # Build Fixed 60-Byte Binary Header (Big-Endian)
        plane_sizes = [0] * 9
        for i in range(num_planes):
            plane_sizes[i] = len(compressed_planes[i])
        if mask_data is not None:
            plane_sizes[8] = len(mask_data)
        compressed_payload_size = sum(plane_sizes)

        header = struct.pack(
            ">4sHHhhHHHHI9I",
            b"IZX0",
            width,  # actual pixel width; scanlines padded to 16-bit boundary
            height,
            origin[0],  # hotspot/anchor X
            origin[1],  # hotspot/anchor Y
            num_planes,  # color planes only; mask (if any) lives in plane_sizes[8]
            int(options),  # header option bits (IZXOption)
            num_palette_entries,  # 2^num_planes, or 0 if omitted (palette supplied externally)
            len(palette_bytes),  # Byte count of palette block (0 if omitted)
            compressed_payload_size,  # total compressed plane-stream payload (excludes header, palette)
            *plane_sizes,
        )

        with open(output_path, "wb") as f:
            f.write(header)
            f.write(palette_bytes)
            for c_data in compressed_planes:
                f.write(c_data)
            if mask_data is not None:
                f.write(mask_data)


class IZXDecoder:
    """Read IZX files back: decode to PIL images, or show header metadata."""

    @staticmethod
    def decode(input_path):
        """Decode an IZX file back into a PIL image (RGB, or RGBA when a mask plane is present)."""
        with open(input_path, "rb") as f:
            data = f.read()
        if len(data) < 60 or data[:4] != b"IZX0":
            raise ValueError(f"not an IZX file: {input_path}")
        (magic, width, height, origin_x, origin_y, num_planes, options,
         num_entries, palette_size, payload_size, *plane_sizes) = struct.unpack(">4sHHhhHHHHI9I", data[:60])
        header_size = 60
        if options & INVALID_OPTIONS:
            raise ValueError(f"invalid IZX header in {input_path}: unknown option bits {options & INVALID_OPTIONS:#06x}")
        has_mask = plane_sizes[8] != 0
        color_planes = num_planes
        if width < 1 or height < 1:
            raise ValueError(f"invalid IZX dimensions in {input_path}: {width}x{height}")
        # Scanlines are padded to a 16-bit word boundary.
        raw_stride = ((width + 15) // 16) * 2
        if not 1 <= num_planes <= 8 or color_planes < 1:
            raise ValueError(f"invalid IZX header in {input_path}")
        if num_entries != IZXEncoder.expected_palette_entries(options, num_planes) and num_entries != 0:
            raise ValueError(f"invalid IZX header in {input_path}")
        if num_entries == 0 and palette_size != 0:
            raise ValueError(f"invalid IZX header in {input_path}: palette entries is 0 but palette size is {palette_size}")
        if header_size + palette_size + payload_size != len(data):
            raise ValueError(f"size mismatch in {input_path}")

        offset = header_size + palette_size
        raw_planes = []
        for i in range(num_planes):
            comp = data[offset : offset + plane_sizes[i]]
            offset += plane_sizes[i]
            raw = ZX0Codec.decompress(comp)
            if len(raw) != height * raw_stride:
                raise ValueError(f"plane {i + 1} decompresses to {len(raw)} bytes, expected {height * raw_stride}")
            raw_planes.append(raw)
        if has_mask:
            comp = data[offset : offset + plane_sizes[8]]
            raw_mask = ZX0Codec.decompress(comp)
            if len(raw_mask) != height * raw_stride:
                raise ValueError(f"mask plane decompresses to {len(raw_mask)} bytes, expected {height * raw_stride}")

        pixels = bytearray(width * height)
        mask = bytearray(width * height)
        for y in range(height):
            for x in range(width):
                byte = x // 8
                bit = 7 - (x % 8)
                index = 0
                for plane in range(color_planes):
                    if raw_planes[plane][y * raw_stride + byte] & (1 << bit):
                        index |= 1 << plane
                pixels[y * width + x] = index
                if has_mask:
                    if raw_mask[y * raw_stride + byte] & (1 << bit):
                        mask[y * width + x] = 255

        palette = data[header_size : header_size + palette_size]
        rgb = bytearray()
        if not palette:
            # No palette stored (supplied externally): synthesize a grayscale ramp so --display still shows image structure.
            levels = (1 << color_planes) - 1
            for i in range(1 << color_planes):
                g = i * 255 // levels if levels else 0
                rgb.extend((g, g, g))
        elif options & IZXOption.AGA:
            for (color,) in struct.iter_unpack(">I", palette):
                rgb.extend(((color >> 16) & 0xFF, (color >> 8) & 0xFF, color & 0xFF))
        else:
            for (color,) in struct.iter_unpack(">H", palette):
                rgb.extend((((color >> 8) & 0xF) * 255 // 15,
                            ((color >> 4) & 0xF) * 255 // 15,
                            (color & 0xF) * 255 // 15))
        rgb.extend([0] * (768 - len(rgb)))

        ehb = bool(options & IZXOption.EHB)
        ham = bool(options & IZXOption.HAM)
        if ham:
            base_colors = [tuple(rgb[i * 3 : i * 3 + 3])
                           for i in range(IZXEncoder.expected_palette_entries(options, num_planes))]
            rgb_pixels = bytearray(width * height * 3)
            previous = (0, 0, 0)
            for y in range(height):
                for x in range(width):
                    code = pixels[y * width + x]
                    if num_planes == 6:
                        control, data = code >> 4, code & 0x0F
                        level = data * 17
                    else:
                        control, data = code >> 6, code & 0x3F
                        level = data * 4
                    if control == 0:
                        color = base_colors[data]
                    else:
                        modified = list(previous)
                        modified[control - 1] = min(255, level)
                        color = tuple(modified)
                    offset = (y * width + x) * 3
                    rgb_pixels[offset : offset + 3] = bytes(color)
                    previous = color
            img = Image.frombytes("RGB", (width, height), bytes(rgb_pixels))
        else:
            if ehb:
                for i in range(32):
                    rgb[(32 + i) * 3 : (33 + i) * 3] = bytes(v // 2 for v in rgb[i * 3 : i * 3 + 3])
            img = Image.frombytes("P", (width, height), bytes(pixels))
            img.putpalette(list(rgb))
        if has_mask:
            # Masked-out pixels become transparent (mask bit 1 = visible).
            alpha = Image.frombytes("L", (width, height), bytes(mask))
            img = img.convert("RGBA")
            img.putalpha(alpha)
            return img
        return img.convert("RGB")

    @staticmethod
    def show_info(input_path):
        """Parse an existing IZX file and display its header/palette metadata."""
        with open(input_path, "rb") as f:
            data = f.read()

        if len(data) < 60:
            print(f"Error: '{input_path}' is too small to be an IZX file.", file=sys.stderr)
            sys.exit(1)

        (magic, width, height, origin_x, origin_y, num_planes, options,
         num_entries, palette_size, payload_size, *plane_sizes) = struct.unpack(">4sHHhhHHHHI9I", data[:60])
        header_size = 60
        has_mask = plane_sizes[8] != 0
        color_planes = num_planes

        errors = []
        if magic != b"IZX0":
            errors.append(f"bad magic {magic!r} (expected b'IZX0')")
        if not 1 <= num_planes <= 8:
            errors.append(f"bitplane count {num_planes} out of range 1..8")
        if options & INVALID_OPTIONS:
            errors.append(f"unknown option bits {options & INVALID_OPTIONS:#06x}")
        ehb = bool(options & IZXOption.EHB)
        ham = bool(options & IZXOption.HAM)
        if ehb and ham:
            errors.append("EHB and HAM options are mutually exclusive")
        if ehb and num_planes != 6:
            errors.append(f"EHB requires 6 bitplanes, got {num_planes}")
        if ham and num_planes not in (6, 8):
            errors.append(f"HAM requires 6 or 8 bitplanes, got {num_planes}")
        if ham and num_planes == 8 and not options & IZXOption.AGA:
            errors.append("HAM8 requires the AGA option")
        if num_entries != 0 and num_entries != IZXEncoder.expected_palette_entries(options, num_planes) and 1 <= num_planes <= 8:
            errors.append(f"palette entries {num_entries} != {IZXEncoder.expected_palette_entries(options, num_planes)}")
        expected_palette = num_entries * (4 if options & IZXOption.AGA else 2)
        if palette_size != expected_palette:
            errors.append(f"palette size {palette_size} != {expected_palette} for {num_entries} entries")
        if sum(plane_sizes[:num_planes]) + (plane_sizes[8] if has_mask else 0) != payload_size:
            errors.append("plane sizes do not add up to the payload size")
        if any(s != 0 for s in plane_sizes[num_planes:8]):
            errors.append("unused plane size slots are not zero")
        if header_size + palette_size + payload_size != len(data):
            errors.append(
                f"file size {len(data)} != {header_size} + {palette_size} + {payload_size} "
                "(header + palette + streams)"
            )
        mode_str = "AGA (32-bit ARGB)" if options & IZXOption.AGA else "ECS (16-bit $0RGB)"
        if errors:
            print(f"File: {input_path} ({len(data)} bytes)")
            print(f"Magic: {magic!r}")
            print("Invalid IZX file:", file=sys.stderr)
            for e in errors:
                print(f"  - {e}", file=sys.stderr)
            sys.exit(1)

        print(f"File: {input_path} ({len(data)} bytes)")
        print(f"Magic: {magic!r}")
        print(f"Dimensions: {width}x{height} (stride {((width + 15) // 16) * 2} bytes/row)")
        option_names = [opt.name for opt in IZXOption if options & opt]
        print(f"Options: {options:#06x} ({', '.join(option_names) if option_names else 'none'})")
        if has_mask:
            print(f"Bitplanes: {num_planes} [{mode_str}] + cookie-cut mask")
        else:
            print(f"Bitplanes: {num_planes} [{mode_str}]")
        print(f"Origin: ({origin_x}, {origin_y})")
        if num_entries == 0:
            print("Palette entries: 0 (omitted, palette supplied externally)")
        else:
            print(f"Palette entries: {num_entries} ({palette_size} bytes)")


def main():
    parser = argparse.ArgumentParser(
        prog="amiga-export-izx",
        description="Convert image files (PNG/BMP/etc.) into the IZX planar compressed Amiga format.",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )

    # Positional Arguments
    parser.add_argument(
        "input",
        type=str,
        help="Path to source image file",
    )
    parser.add_argument(
        "output",
        type=str,
        nargs="?",
        default=None,
        help="Path for target IZX destination file (not needed with --info)",
    )

    # Optional Arguments
    parser.add_argument(
        "-aga",
        "--aga",
        action="store_true",
        help="Force 32-bit ARGB palette mode (automatically enabled if bitplanes > 5)",
    )
    mode_group = parser.add_mutually_exclusive_group()
    mode_group.add_argument(
        "-ehb",
        "--ehb",
        action="store_true",
        help="Encode as Extra Half-Brite: 6 planes, 32 base colors plus halves",
    )
    mode_group.add_argument(
        "-ham",
        "--ham",
        action="store_true",
        help="Encode as Amiga HAM6 via the external 'abc2' tool "
        "(HAM8 and SHAM variants are passed through losslessly, not generated)",
    )
    parser.add_argument(
        "-c",
        "--max-colors",
        type=int,
        default=256,
        choices=range(2, 257),
        metavar="[2-256]",
        help="Max colors for quantization palette reduction (default: 256)",
    )
    parser.add_argument(
        "-d",
        "--dither",
        nargs="?",
        const="fs",
        default="none",
        choices=("none", "fs", "ordered4", "ordered8"),
        metavar="MODE",
        help="Dithering when quantizing: none, fs (Floyd-Steinberg), "
        "ordered4 (4x4 Bayer), ordered8 (8x8 Bayer). "
        "Bare --dither means fs. (default: none)",
    )
    parser.add_argument(
        "--no-palette",
        action="store_true",
        help="Omit the palette from the file (0 entries, 0 bytes; "
        "palette is supplied externally, e.g. shared across BOBs)",
    )
    parser.add_argument(
        "--origin",
        nargs=2,
        type=int,
        default=(0, 0),
        metavar=("X", "Y"),
        help="Hotspot/anchor origin stored in the header (default: 0 0)",
    )
    parser.add_argument(
        "--mask-from-alpha",
        action="store_true",
        help="Store the image alpha channel as a cookie-cut mask stream "
        "(size in plane_sizes[8]; mask bit 1 = pixel visible)",
    )
    parser.add_argument(
        "--info",
        action="store_true",
        help="Show the metadata of an existing IZX file instead of converting",
    )
    parser.add_argument(
        "--display",
        action="store_true",
        help="Decode an existing IZX file and display it instead of converting",
    )

    if len(sys.argv) == 1:
        parser.print_help()
        return

    args = parser.parse_args()

    if not os.path.exists(args.input):
        parser.error(f"Input image file '{args.input}' does not exist.")
    if args.info:
        IZXDecoder.show_info(args.input)
        return
    if args.display:
        img = IZXDecoder.decode(args.input)
        img = img.resize((img.size[0] * 2, img.size[1] * 2), Image.NEAREST)
        print(f"Displaying {img.size[0]}x{img.size[1]} image from '{args.input}'")
        img.show()
        return
    if not args.output:
        parser.error("Output file is required (or use --info for metadata only).")

    try:
        encoder = IZXEncoder(
            force_aga=args.aga,
            max_colors=args.max_colors,
            dither=args.dither,
            no_palette=args.no_palette,
            origin=tuple(args.origin),
            mask_from_alpha=args.mask_from_alpha,
            ehb=args.ehb,
            ham=args.ham,
        )
        encoder.export(
            input_path=args.input,
            output_path=args.output,
        )
    except Exception as e:
        print(f"Error during export: {e}", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
