%import dos
%import exec
%import graphics
%import intuition
%import textio
%import utility
%import compression

; load and display a zx0-compressed image.
; you can create those with the special converter script that comes with prog8

main {
    ; screen tags; size and depth are set from the image before opening
    long[] @shared screentags = [
        intuition.SA_Left,      0,
        intuition.SA_Top,       0,
        intuition.SA_Width,     320,
        intuition.SA_Height,    256,
        intuition.SA_Depth,     5,     ; updated from image plane count
        intuition.SA_DisplayID, graphics.DEFAULT_MONITOR_ID | graphics.LORES_KEY, ; updated from EHB/HAM options
        intuition.SA_Type,      intuition.CUSTOMSCREEN,
        intuition.SA_ShowTitle, false,
        utility.TAG_DONE,     0
    ]

    sub start() {

        str @shared imagefile = "?" * 60
        txt.print("name of izx file to load: ")
        void txt.input_chars(imagefile)

        if not izx.readHeader(imagefile) {
            txt.print("error: could not read izx image header\n")
            return
        }
        defer izx.closeFile()
        if izx.numPlanes==0 or izx.numPlanes>8 {
            txt.print("error: unsupported plane count (1-8)\n")
            return
        }
        if izx.imageWidth==0 or izx.imageHeight==0 {
            txt.print("error: image has zero size\n")
            return
        }

        bool ehb = (izx.options & izx.Options::EHB) != 0
        bool ham = (izx.options & izx.Options::HAM) != 0
        bool aga = (izx.options & izx.Options::AGA) != 0
        print_metadata()
        if ehb and ham {
            txt.print("error: EHB and HAM are mutually exclusive\n")
            return
        }
        if ehb and izx.numPlanes!=6 {
            txt.print("error: EHB requires 6 bitplanes\n")
            return
        }
        if ham and izx.numPlanes!=6 and izx.numPlanes!=8 {
            txt.print("error: HAM requires 6 or 8 bitplanes\n")
            return
        }
        if ham and izx.numPlanes==8 and not aga {
            txt.print("error: HAM8 requires AGA option\n")
            return
        }

        ; Always lores: ECS hires supports at most 4 planes, so >4-plane
        ; files (EHB/HAM/64+ colors) are lores-only on OCS/ECS by design.
        long displayId = graphics.DEFAULT_MONITOR_ID | graphics.LORES_KEY
        if ham
            displayId |= graphics.HAM_KEY
        if ehb
            displayId |= graphics.EXTRAHALFBRITE_KEY

        ; only the base palette is meaningful in HAM/EHB modes
        uword colorsToLoad = izx.numColors
        if ham {
            if izx.numPlanes==6
                colorsToLoad = min(colorsToLoad, 16)
            else
                colorsToLoad = min(colorsToLoad, 64)
        } else if ehb {
            colorsToLoad = min(colorsToLoad, 32)
        }

        ; fixed 320x256 screen; the decoder clips the image to it so
        ; nothing is ever written outside the screen edges.
        screentags[9] = izx.numPlanes as long
        screentags[11] = displayId
        long[] @shared windowtags = [
            intuition.WA_CustomScreen, 0,       ; set later
            intuition.WA_Left,         0 ,
            intuition.WA_Top,          0 ,
            intuition.WA_Width,        320 ,
            intuition.WA_Height,       256 ,
            intuition.WA_Backdrop,     true,
            intuition.WA_Borderless,   true,
            intuition.WA_Activate,     true,
            intuition.WA_RMBTrap,      true,
            intuition.WA_IDCMP,        intuition.IDCMP_MOUSEBUTTONS | intuition.IDCMP_RAWKEY,
            utility.TAG_DONE,        0
        ]

        ; open custom screen
        ^^intuition.Screen myScreen = intuition.OpenScreenTagList(0, screentags)
        if myScreen!=0 {
            izx.clearPalette()
            ^^graphics.ViewPort vp = intuition.GetScreenViewPort(myScreen)
            ; AGA palettes are stored packed and need LoadRGB32 (via load_palette);
            ; ECS palettes are $0RGB words for LoadRGB4.
            graphics.LoadRGB4(vp, izx.palette, 32)

            ; now open a window to be able to set mouse cursor, handle mouse clicks, keyboard presses, etc.
            windowtags[1] = myScreen
            ^^intuition.Window myWindow = intuition.OpenWindowTagList(0, windowtags)

            if myWindow!=0 {

                ^^graphics.BitMap bm = intuition.GetScreenBitMap(myScreen)
                if izx.readPlanes(&bm.Planes) {
                    if aga
                        graphics.load_palette(vp, izx.palette as ^^long, colorsToLoad)
                    else
                        graphics.LoadRGB4(vp, izx.palette, colorsToLoad as word)
                    sys.wait(200)
                } else {
                    txt.print("error: could not load izx image\n")
                }

                intuition.CloseWindow(myWindow)
            }
            void intuition.CloseScreen(myScreen)
        }

        sub print_metadata() {
            txt.print("IZX: ")
            txt.print(imagefile)
            txt.nl()
            txt.print("  size: ")
            txt.print_uw(izx.imageWidth)
            txt.print(" x ")
            txt.print_uw(izx.imageHeight)
            txt.nl()
            txt.print("  origin: ")
            txt.print_w(izx.originX)
            txt.print(",")
            txt.print_w(izx.originY)
            txt.nl()
            txt.print("  planes: ")
            txt.print_uw(izx.numPlanes)
            if izx.hasMask!=0
                txt.print(" + mask")
            txt.nl()
            txt.print("  options: $")
            txt.print_uwhex(izx.options, false)
            if aga txt.print(" AGA")
            if ehb txt.print(" EHB")
            if ham {
                if izx.numPlanes==8
                    txt.print(" HAM8")
                else
                    txt.print(" HAM")
            }
            txt.nl()
            txt.print("  palette entries: ")
            txt.print_uw(izx.numColors)
            txt.print(" (")
            txt.print_uw(peekw(izx.header + 18))
            txt.print(" bytes)")
            txt.nl()
            txt.print("  payload: ")
            txt.print_l(peekl(izx.header + 20))
            txt.print(" bytes, stride ")
            txt.print_uw((izx.imageWidth + 15) / 16 * 2)
            txt.nl()
            txt.print("  streams:")
            for i in 0 to izx.numPlanes-1 {
                txt.print(" ")
                txt.print_l(peekl(izx.header + 24 + i*4))
            }
            if izx.hasMask!=0 {
                txt.print(" + ")
                txt.print_l(peekl(izx.header + 24 + 32))
            }
            txt.nl()
        }
    }
}


izx {
    ; IZX header, palette, then compressed planes.
    ; Full format specification: docs/source/fileformats.rst in the Prog8 repo.
    const HEADER_SIZE = 60
    const TOTAL_COMPRESSED_SIZE_OFFSET = 20
    const MAX_PALETTE_SIZE = 256 * 4

    uword imageWidth
    uword imageHeight
    word originX
    word originY
    uword numPlanes          ; color planes (mask, if any, is a separate stream)
    uword options            ; header option bits
    ubyte hasMask            ; plane_sizes[8] != 0: mask stream follows the color planes

    enum Options {
        AGA = 1,     ; palette entries are packed 0x00RRGGBB (AGA)
        EHB = 2,     ; extra half-brite display (6 planes)
        HAM = 4      ; hold-and-modify display (6 or 8 planes)
    }
    uword numColors          ; palette entries for the color planes (2^numPlanes, or 0)

    pointer header = memory("izx_header", HEADER_SIZE, 0)
    pointer palette = memory("izx_palette", MAX_PALETTE_SIZE, 0)
    pointer izxFile          ; the open input file, held between readHeader() and readPlanes()

    sub closeFile() {
        ; release the input file if it is still open (readPlanes() closes it itself)
        if izxFile != 0
            void dos.Close(izxFile)
        izxFile = 0
    }

    sub clearPalette() {
        sys.memset(palette, MAX_PALETTE_SIZE, 0)
    }

    sub readHeader(str filename) -> bool {
        ; parse just the 60-byte header into the module variables above.
        ; On success the file stays open (positioned after the header) so that
        ; readPlanes() can continue reading from it; closeFile() releases it.
        bool success = false
        izxFile = dos.Open(filename, dos.MODE_OLDFILE)
        if izxFile != 0 {
            if dos.Read(izxFile, header, HEADER_SIZE) == HEADER_SIZE {
                if peekl(header) == $495A5830 {         ; 'IZX0'
                    imageWidth = peekw(header + 4)
                    imageHeight = peekw(header + 6)
                    originX = peekw(header + 8) as word
                    originY = peekw(header + 10) as word
                    numPlanes = peekw(header + 12)
                    options = peekw(header + 14)
                    numColors = peekw(header + 16)
                    if peekl(header + 24 + 32) != 0
                        hasMask = 1
                    else
                        hasMask = 0
                    success = true
                }
            }
            if not success {
                void dos.Close(izxFile)
                izxFile = 0
            }
        }
        return success
    }

    sub readPlanes(^^long bitplanepointers) -> bool {
        ; Decode into the given screen planes, clipping the image to the
        ; 320x256 screen so nothing is ever written outside the screen edges.
        ; bitplanepointers must have room for numPlanes screen planes
        ; (320/8 = 40 bytes per row).
        ; The 60-byte header and its fields were already read by readHeader(),
        ; which left izxFile open and positioned right after the header.
        const uword SCREEN_WIDTH = 320
        const uword SCREEN_HEIGHT = 256
        const uword SCREEN_STRIDE = 40
        bool success = false
        if izxFile != 0 {
            uword paletteSize = peekw(header + 18)
            if paletteSize <= MAX_PALETTE_SIZE
                    and numPlanes != 0 and numPlanes <= 8
                    and imageWidth != 0 and imageHeight != 0 {
                ; clip to the screen edges
                uword srcStride = (imageWidth + 15) / 16 * 2
                uword copyRows = imageHeight
                if copyRows > SCREEN_HEIGHT
                    copyRows = SCREEN_HEIGHT
                uword copyBytes = srcStride
                if copyBytes > SCREEN_STRIDE
                    copyBytes = SCREEN_STRIDE

                ; palette follows the header
                clearPalette()
                long bytesRead = dos.Read(izxFile, palette, paletteSize)
                if bytesRead == paletteSize {
                    ; buffer all compressed planes before decoding
                    long compressedSize = peekl(header + TOTAL_COMPRESSED_SIZE_OFFSET)
                    if compressedSize > 0 and bitplanepointers != 0 {
                        pointer compressedBuffer = exec.AllocVec(compressedSize, exec.MEMF_PUBLIC)
                        pointer tempPlane = exec.AllocVec(srcStride as long * imageHeight as long, exec.MEMF_PUBLIC)
                        if compressedBuffer != 0 and tempPlane != 0 {
                            bytesRead = dos.Read(izxFile, compressedBuffer, compressedSize)
                            if bytesRead == compressedSize {
                                ; the per-stream sizes in the header must add up to the
                                ; payload size; refuse to decode when they do not. Note
                                ; that raw ZX0 streams carry no length field, so unZX0()
                                ; cannot be bounded: these checks catch structurally
                                ; broken headers, but genuinely corrupt stream data can
                                ; still write past the temp buffer. Validate input files
                                ; with scripts/amiga-export-izx.py --info.
                                long streamsTotal = 0
                                for i in 0 to numPlanes - 1
                                    streamsTotal += peekl(header + 24 + i * 4)
                                if hasMask != 0
                                    streamsTotal += peekl(header + 24 + 32)
                                if streamsTotal == compressedSize {
                                    pointer compressedPlane = compressedBuffer
                                    for plane in 0 to numPlanes - 1 {
                                        long streamSize = peekl(header + 24 + plane * 4)
                                        long bitplane = peekp(bitplanepointers)
                                        ; decode one plane into the temp buffer,
                                        ; then copy the visible rows clipped to 40 bytes
                                        if bitplane != 0 {
                                            compression.unZX0(compressedPlane, tempPlane)
                                            pointer src = tempPlane
                                            long dest = bitplane
                                            for row in 0 to copyRows-1 {
                                                sys.memcopy(src as long, dest, copyBytes as long)
                                                src += srcStride
                                                dest += SCREEN_STRIDE
                                            }
                                        }
                                        compressedPlane += streamSize
                                        bitplanepointers++
                                    }
                                    ; a mask stream after the color planes is not
                                    ; image data: skip it here (use it as the
                                    ; blitter cookie-cut mask instead).
                                    success = true
                                }
                            }
                            exec.FreeVec(compressedBuffer)
                            exec.FreeVec(tempPlane)
                        }
                    }
                }
            }
            void dos.Close(izxFile)
            izxFile = 0
        }
        return success
    }

}
