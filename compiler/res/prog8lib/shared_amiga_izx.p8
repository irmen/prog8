; IZX image reader: OS-independent decoder core plus AmigaOS file helpers.
; Full format specification: docs/source/fileformats.rst in the Prog8 repo.
; Separate-plane only: each colour plane decompresses contiguously into its
; target.planes[i] buffer with the image row stride, and the mask is a separate
; plane. IZX has no interleaved mode; line-interleaved (stripe) bitmaps are not
; supported as decode targets.

%import compression
%import custom
%import dos
%import exec
%import graphics

izx {
    %option merge, ignore_unused

    const HEADER_SIZE = 60

    enum Options {
        AGA = 1,
        EHB = 2,
        HAM = 4
    }

    struct Header {
        uword width
        uword height
        word origin_x
        word origin_y
        uword num_planes
        uword options
        uword num_colors
        uword palette_size
        long payload_size
        long[9] plane_sizes
        ubyte has_mask
    }

    struct Target {
        pointer[8] planes
        pointer mask_plane
        pointer palette
    }

    private pointer open_file = 0
    private bool palette_consumed = false

    ; Parse and validate the 60-byte IZX header from memory.
    sub parse_header(^^ubyte data, ^^Header header) -> bool {
        if data == 0 or header == 0
            return false
        if peekl(data) != $495A5830          ; 'IZX0'
            return false

        header.width = peekw(data + 4)
        header.height = peekw(data + 6)
        header.origin_x = peekw(data + 8) as word
        header.origin_y = peekw(data + 10) as word
        header.num_planes = peekw(data + 12)
        header.options = peekw(data + 14)
        header.num_colors = peekw(data + 16)
        header.palette_size = peekw(data + 18)
        header.payload_size = peekl(data + 20)
        for i in 0 to 8
            header.plane_sizes[i] = peekl(data + 24 + i * 4)
        return validate_header(header)
    }

    ; Decode color planes and optional mask from the compressed stream data.
    sub decode_planes(pointer payload, ^^Header header, ^^Target target) -> bool {
        if payload == 0 or header == 0 or target == 0
            return false
        if not validate_header(header)
            return false

        pointer stream = payload
        for i in 0 to header.num_planes - 1 {
            if target.planes[i] == 0
                return false
            compression.unZX0(stream, target.planes[i])
            stream += header.plane_sizes[i]
        }
        if header.has_mask != 0 and target.mask_plane != 0
            compression.unZX0(stream, target.mask_plane)
        return true
    }

    ; Decode palette, color planes and optional mask into the target buffers.
    sub decode(^^ubyte data, ^^Header header, ^^Target target) -> bool {
        if data == 0 or header == 0 or target == 0
            return false
        if not parse_header(data, header)
            return false

        pointer stream = data + HEADER_SIZE
        if header.palette_size != 0 and target.palette != 0
            sys.memcopy(stream as long, target.palette as long, header.palette_size as long)
        stream += header.palette_size
        return decode_planes(stream, header, target)
    }

    ; Read and validate just the IZX header from a file.
    sub read_header(str filename, ^^Header header) -> bool {
        if header == 0
            return false
        pointer fh = dos.Open(filename, dos.MODE_OLDFILE)
        if fh == 0
            return false
        defer void dos.Close(fh)

        ubyte[HEADER_SIZE] header_bytes
        if not read_exact(fh, &header_bytes, HEADER_SIZE as long)
            return false
        return parse_header(&header_bytes as ^^ubyte, header)
    }

    ; Open a file, parse its header, and leave it open at the palette.
    sub open(str filename, ^^Header header) -> bool {
        close()
        if header == 0
            return false
        pointer fh = dos.Open(filename, dos.MODE_OLDFILE)
        if fh == 0
            return false

        ubyte[HEADER_SIZE] header_bytes
        if not read_exact(fh, &header_bytes, HEADER_SIZE as long) {
            void dos.Close(fh)
            return false
        }
        if not parse_header(&header_bytes as ^^ubyte, header) {
            void dos.Close(fh)
            return false
        }
        open_file = fh
        palette_consumed = header.palette_size == 0
        return true
    }

    ; Close the file opened by open(), if any.
    sub close() {
        if open_file != 0
            void dos.Close(open_file)
        open_file = 0
        palette_consumed = false
    }

    ; Read the raw palette bytes from the open file into the caller buffer.
    sub read_palette(^^Header header, pointer palette) -> bool {
        if open_file == 0 or header == 0
            return false
        if palette_consumed
            return header.palette_size == 0
        if header.palette_size == 0 {
            palette_consumed = true
            return true
        }
        if palette == 0
            return false
        if not read_exact(open_file, palette, header.palette_size as long)
            return false
        palette_consumed = true
        return true
    }

    ; Decode the remaining plane payload from the open file and close it.
    sub continue_load(^^Header header, ^^Target target) -> bool {
        if open_file == 0
            return false
        defer close()
        if header == 0 or target == 0
            return false
        if not validate_header(header)
            return false

        if not palette_consumed {
            if header.palette_size != 0 {
                if target.palette != 0 {
                    if not read_exact(open_file, target.palette, header.palette_size as long)
                        return false
                } else {
                    if not skip_exact(open_file, header.palette_size as long)
                        return false
                }
            }
            palette_consumed = true
        }

        long scratch_size = 0
        for i in 0 to header.num_planes - 1 {
            if target.planes[i] == 0
                return false
            if header.plane_sizes[i] > scratch_size
                scratch_size = header.plane_sizes[i]
        }
        if header.has_mask != 0 and target.mask_plane != 0 {
            if header.plane_sizes[8] > scratch_size
                scratch_size = header.plane_sizes[8]
        }
        if scratch_size <= 0
            return false

        pointer scratch = exec.AllocVec(scratch_size, exec.MEMF_PUBLIC)
        if scratch == 0
            return false
        defer exec.FreeVec(scratch)

        for i in 0 to header.num_planes - 1 {
            if not read_exact(open_file, scratch, header.plane_sizes[i])
                return false
            compression.unZX0(scratch, target.planes[i])
        }
        if header.has_mask != 0 and target.mask_plane != 0 {
            if not read_exact(open_file, scratch, header.plane_sizes[8])
                return false
            compression.unZX0(scratch, target.mask_plane)
        }
        return true
    }

    ; Open the file once, parse its header, then decode image and palette.
    sub load(str filename, ^^Target target) -> bool {
        if target == 0
            return false
        Header header
        if not open(filename, &header)
            return false
        return continue_load(&header, target)
    }

    ; Apply an IZX palette to a ViewPort (ECS LoadRGB4, AGA load_palette).
    sub load_palette(^^graphics.ViewPort vp, ^^Header header, pointer palette) {
        if header == 0 or palette == 0
            return
        uword count = base_palette_count(header)
        if count == 0
            return
        if (header.options & Options::AGA) != 0
            graphics.load_palette(vp, palette as ^^long, count)
        else
            graphics.LoadRGB4(vp, palette, count as word)
    }

    ; Apply an IZX palette directly to the COLORxx registers (bare metal).
    sub load_palette_bare(^^Header header, pointer palette) {
        if header == 0 or palette == 0
            return
        uword count = base_palette_count(header)
        if count == 0
            return
        if (header.options & Options::AGA) != 0 {
            for i in 0 to count - 1
                custom.set_aga_color(i as ubyte, peekl(palette + i*4))
        } else {
            count = min(count, 32)
            custom.load_colors_ocs(palette as ^^uword, count as ubyte)
        }
    }

    ; Number of base palette entries to load for the image's display mode.
    private sub base_palette_count(^^Header header) -> uword {
        uword count = header.num_colors
        if (header.options & Options::HAM) != 0 {
            if header.num_planes == 6
                count = min(count, 16)
            else
                count = min(count, 64)
        } else if (header.options & Options::EHB) != 0
            count = min(count, 32)
        return count
    }

    ; Check parsed header fields and stream sizes for consistency.
    private sub validate_header(^^Header header) -> bool {
        if header == 0
            return false
        if header.plane_sizes[8] != 0
            header.has_mask = 1
        else
            header.has_mask = 0

        uword num_planes = header.num_planes
        if header.width == 0 or header.height == 0 or num_planes == 0 or num_planes > 8
            return false

        uword options = header.options
        if (options & $FFF8) != 0
            return false
        bool aga = (options & Options::AGA) != 0
        bool ehb = (options & Options::EHB) != 0
        bool ham = (options & Options::HAM) != 0
        if ehb and ham
            return false
        if ehb and num_planes != 6
            return false
        if ham and num_planes != 6 and num_planes != 8
            return false
        if ham and num_planes == 8 and not aga
            return false

        uword expected
        if ehb
            expected = 32
        else if ham {
            if num_planes == 8
                expected = 64
            else
                expected = 16
        } else
            expected = (1 as uword) << (num_planes as ubyte)

        uword num_colors = header.num_colors
        uword palette_size = header.palette_size
        if num_colors == 0 {
            if palette_size != 0
                return false
        } else {
            uword entry_size = 2
            if aga
                entry_size = 4
            if num_colors != expected or palette_size != num_colors * entry_size
                return false
        }

        long total = 0
        for i in 0 to 7 {
            long stream_size = header.plane_sizes[i]
            if i < num_planes {
                if stream_size <= 0
                    return false
                total += stream_size
            } else {
                if stream_size != 0
                    return false
            }
        }
        long mask_size = header.plane_sizes[8]
        if mask_size < 0
            return false
        total += mask_size
        if total <= 0 or total != header.payload_size
            return false
        return true
    }

    ; Read exactly count bytes from a DOS file handle.
    private sub read_exact(pointer fh, pointer buffer, long count) -> bool {
        long done = 0
        while done < count {
            long n = dos.Read(fh, buffer + done, count - done)
            if n <= 0
                return false
            done += n
        }
        return true
    }

    ; Skip exactly count bytes from a DOS file handle.
    private sub skip_exact(pointer fh, long count) -> bool {
        ubyte[32] scratch
        while count > 0 {
            long chunk = count
            if chunk > 32
                chunk = 32
            if not read_exact(fh, &scratch, chunk)
                return false
            count -= chunk
        }
        return true
    }
}
