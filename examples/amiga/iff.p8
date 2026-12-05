; Amiga ILBM/IFF image loader example
; supports lores/hires, interlace, EHB, HAM6 and HAM8 (AGA)
; requires kickstart 2.0+ (A600, A1200, etc)

%import dos
%import exec
%import graphics
%import custom
%import intuition
%import iffparse
%import utility
%import textio
%import compression

main {
    sub start() {

        long[] @shared screentags = [
            intuition.SA_Left,      0,
            intuition.SA_Top,       0,
            intuition.SA_Width,     320,   ; may be updated from image dimensions
            intuition.SA_Height,    256,   ; may be updated from image dimensions
            intuition.SA_Depth,     5,     ; may be updated from image depth
            intuition.SA_DisplayID, graphics.DEFAULT_MONITOR_ID | graphics.LORES_KEY, ; may be updated from image mode/CAMG
            intuition.SA_Type,      intuition.CUSTOMSCREEN,
            intuition.SA_ShowTitle, false,
            utility.TAG_DONE,       0
        ]

        long[] @shared windowtags = [
            intuition.WA_CustomScreen, 0,   ; set later
            intuition.WA_Left,         0,
            intuition.WA_Top,          0,
            intuition.WA_Width,        320, ; may be updated from image dimensions
            intuition.WA_Height,       256, ; may be updated from image dimensions
            intuition.WA_Backdrop,     true,
            intuition.WA_Borderless,   true,
            intuition.WA_Activate,     true,
            intuition.WA_RMBTrap,      true,
            intuition.WA_IDCMP,        intuition.IDCMP_MOUSEBUTTONS | intuition.IDCMP_RAWKEY,
            utility.TAG_DONE,          0
        ]

        if not iffparse.openlib() {
            txt.print("requires iffparse.library\n")
            sys.exit(1)
        }
        defer iffparse.closelib()

        str @shared imagefile = "?" * 60
        txt.print("name of iff file to load: ")
        void txt.input_chars(imagefile)

        bool ok = loadIFFimage(imagefile, screentags, windowtags)
        if not ok {
            txt.print("error: could not load iff image\n")
        }
    }

    struct BMHDheader {
        uword w, h                  ; Raster width and height in pixels
        word  x, y                  ; Pixel position on screen (usually 0,0)
        ubyte nPlanes               ; Number of bitplanes (1 to 8)
        ubyte masking               ; Masking technique (0=None, 1=HasMask, 2=HasTransparentColor)
        ubyte compression           ; Compression algorithm (0=None, 1=ByteRun1)
        ubyte pad1                  ; Reserved byte / alignment
        uword transparentColor      ; Transparent color choice
        ubyte xAspect, yAspect      ; Pixel aspect ratio
        word  pageWidth, pageHeight ; Source page size in pixels
    }

    sub loadIFFimage(str filename, ^^long stags, ^^long wtags) -> bool {
        const ID_ILBM = $494C424D  ; 'ILBM'
        const ID_BMHD = $424D4844  ; 'BMHD'
        const ID_CMAP = $434D4150  ; 'CMAP'
        const ID_CAMG = $43414D47  ; 'CAMG'
        const ID_BODY = $424F4459  ; 'BODY'

        ^^iffparse.IFFHandle iff = iffparse.AllocIFF()
        if iff==0
            return false
        defer iffparse.FreeIFF(iff)

        iff.Stream = dos.Open(filename, dos.MODE_OLDFILE)
        if iff.Stream==0
            return false
        defer void dos.Close(iff.Stream)

        iffparse.InitIFFasDOS(iff)
        if iffparse.OpenIFF(iff, iffparse.IFFF_READ) != 0
            return false
        defer iffparse.CloseIFF(iff)

        void iffparse.PropChunk(iff, ID_ILBM, ID_BMHD)
        void iffparse.PropChunk(iff, ID_ILBM, ID_CMAP)
        void iffparse.PropChunk(iff, ID_ILBM, ID_CAMG)
        void iffparse.StopChunk(iff, ID_ILBM, ID_BODY)
        if iffparse.ParseIFF(iff, iffparse.IFFPARSE_SCAN) !=0
            return false

        ^^iffparse.StoredProperty bmhd = iffparse.FindProp(iff, ID_ILBM, ID_BMHD)
        ^^iffparse.StoredProperty cmap = iffparse.FindProp(iff, ID_ILBM, ID_CMAP)
        ^^iffparse.StoredProperty camg = iffparse.FindProp(iff, ID_ILBM, ID_CAMG)
        if bmhd==0 or bmhd.Data==0
            return false

        ^^BMHDheader header = bmhd.Data
        uword width = header.w
        uword height = header.h
        ubyte depth = header.nPlanes
        long camgMode = 0
        if camg!=0 and camg.Data!=0 and camg.Size>=4 {
            ^^ubyte p = camg.Data
            camgMode = ((p[0] as long) << 24) | ((p[1] as long) << 16) | ((p[2] as long) << 8) | (p[3] as long)
        }

        bool ham = (camgMode & graphics.HAM_KEY) != 0
        bool ehb = (camgMode & graphics.EXTRAHALFBRITE_KEY) != 0
        bool hires = (camgMode & graphics.HIRES_KEY) != 0
        bool lace = (camgMode & $00000004) != 0

        ; If CAMG is missing, infer a reasonable mode from dimensions.
        if camg==0 or camg.Data==0 {
            hires = width > 368
            lace = height > 300
        }

        long displayId = graphics.DEFAULT_MONITOR_ID
        if hires
            displayId |= graphics.HIRES_KEY
        else
            displayId |= graphics.LORES_KEY
        if ham
            displayId |= graphics.HAM_KEY
        if ehb
            displayId |= graphics.EXTRAHALFBRITE_KEY
        if lace
            displayId |= $00000004

        print_metadata()

        if width==0 or height==0 or depth==0 or depth>8 {
            txt.print("unsupported depth/dimensions\n")
            return false
        }
        if ham and ehb {
            txt.print("invalid mode: HAM+EHB\n")
            return false
        }
        if ham and depth!=6 and depth!=8 {
            txt.print("HAM requires 6 (HAM6) or 8 (HAM8) planes\n")
            return false
        }
        if ehb and depth!=6 {
            txt.print("EHB requires 6 planes\n")
            return false
        }
        if ham and depth==8 and custom.detect_chipset()!=custom.CHIPSET::AGA {
            txt.print("HAM8 requires AGA chipset\n")
            return false
        }
        if depth>6 and custom.detect_chipset()!=custom.CHIPSET::AGA {
            txt.print(">6 planes requires AGA chipset\n")
            return false
        }
        if hires and depth>4 and custom.detect_chipset()!=custom.CHIPSET::AGA {
            txt.print("hires with >4 planes requires AGA chipset\n")
            return false
        }
        if header.compression!=0 and header.compression!=1 {
            txt.print("unsupported compression\n")
            return false
        }

        ^^iffparse.ContextNode cn = iffparse.CurrentChunk(iff)
        pointer bodyBuffer = exec.AllocVec(cn.Size, exec.MEMF_PUBLIC)
        if bodyBuffer==0
            return false
        defer exec.FreeVec(bodyBuffer)

        if iffparse.ReadChunkBytes(iff, bodyBuffer, cn.Size) != cn.Size
            return false

        ; update screen/window tags for this image
        stags[5] = width as long
        stags[7] = height as long
        stags[9] = depth as long
        stags[11] = displayId
        wtags[5] = width as long
        wtags[7] = height as long

        ^^intuition.Screen myScreen = intuition.OpenScreenTagList(0, stags)
        if myScreen==0 {
            txt.print("could not open screen\n")
            return false
        }
        defer void intuition.CloseScreen(myScreen)

        wtags[1] = myScreen
        ^^intuition.Window myWindow = intuition.OpenWindowTagList(0, wtags)
        if myWindow==0 {
            txt.print("could not open window\n")
            return false
        }
        defer intuition.CloseWindow(myWindow)

        if cmap!=0 and cmap.Data!=0
            setPalette(cmap, myScreen)
        decode(header, bodyBuffer, myScreen)
        sys.wait(200)
        return true

        sub print_metadata() {
            txt.print("IFF/ILBM: ")
            txt.print(filename)
            txt.nl()
            txt.print("  size: ")
            txt.print_uw(header.w)
            txt.print(" x ")
            txt.print_uw(header.h)
            txt.nl()
            txt.print("  position: ")
            txt.print_w(header.x)
            txt.print(",")
            txt.print_w(header.y)
            txt.nl()
            txt.print("  planes: ")
            txt.print_ub(header.nPlanes)
            txt.nl()
            txt.print("  masking: ")
            txt.print_ub(header.masking)
            txt.nl()
            txt.print("  compression: ")
            txt.print_ub(header.compression)
            when header.compression {
                0 -> txt.print(" (none)")
                1 -> txt.print(" (ByteRun1)")
            }
            txt.nl()
            txt.print("  transparent: ")
            txt.print_uw(header.transparentColor)
            txt.nl()
            txt.print("  aspect: ")
            txt.print_ub(header.xAspect)
            txt.print(":")
            txt.print_ub(header.yAspect)
            txt.nl()
            txt.print("  page: ")
            txt.print_w(header.pageWidth)
            txt.print(" x ")
            txt.print_w(header.pageHeight)
            txt.nl()
            txt.print("  CAMG: $")
            txt.print_ulhex(camgMode as long, false)
            txt.nl()
            txt.print("  mode:")
            if hires txt.print(" HIRES") else txt.print(" LORES")
            if lace txt.print(" LACE")
            if ham {
                if header.nPlanes==8
                    txt.print(" HAM8")
                else
                    txt.print(" HAM")
            }
            if ehb txt.print(" EHB")
            txt.nl()
            if cmap!=0 and cmap.Data!=0 {
                txt.print("  cmap colors: ")
                txt.print_uw(cmap.Size as uword / 3)
                txt.nl()
            } else {
                txt.print("  cmap: none\n")
            }
        }
    }

    sub decode(^^BMHDheader hdr, ^^ubyte body, ^^intuition.Screen scr) {
        uword bytesPerRow = ((hdr.w + 15) / 16) * 2
        ^^graphics.BitMap bm = intuition.GetScreenBitMap(scr)
        ubyte compressionType = hdr.compression

        for y in 0 to hdr.h-1 {
            for plane in 0 to hdr.nPlanes-1 {
                ^^ubyte target = bm.Planes[plane] + (y as uword)*bytesPerRow
                when compressionType {
                    0 -> {
                        sys.memcopy(body as long, target as long, bytesPerRow as long)
                        body += bytesPerRow
                    }
                    1 -> {
                        body = compression.decode_rle(body, target, bytesPerRow)
                    }
                }
            }
        }
    }

    sub setPalette(^^iffparse.StoredProperty iffcmap, ^^intuition.Screen scr) {
        ^^ubyte rgb = iffcmap.Data
        uword numcolors = iffcmap.Size as uword / 3
        if numcolors==0
            return
        pointer viewport = intuition.GetScreenViewPort(scr)
        ; CMAP holds packed RGB888 triples; load_iff_cmap converts per chipset.
        graphics.load_iff_cmap(viewport, rgb, min(numcolors, 256))
    }
}
