%import graphics
%import intuition
%import izx
%import textio
%import utility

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
    long[] @shared windowtags = [
        intuition.WA_CustomScreen, 0,       ; set later
        intuition.WA_Left,         0,
        intuition.WA_Top,          0,
        intuition.WA_Width,        320,
        intuition.WA_Height,       256,
        intuition.WA_Backdrop,     true,
        intuition.WA_Borderless,   true,
        intuition.WA_Activate,     true,
        intuition.WA_RMBTrap,      true,
        intuition.WA_IDCMP,        intuition.IDCMP_MOUSEBUTTONS | intuition.IDCMP_RAWKEY,
        utility.TAG_DONE,        0
    ]

    ubyte[1024] palette
    izx.Header header
    izx.Target target

    sub start() {
        str @shared imagefile = "?" * 60
        txt.print("name of izx file to load: ")
        void txt.input_chars(imagefile)

        if not izx.open(imagefile, &header) {
            txt.print("error: could not read izx image header\n")
            return
        }
        defer izx.close()
        print_metadata(imagefile)
        if not izx.read_palette(&header, &palette) {
            txt.print("error: could not read izx palette\n")
            return
        }

        bool ehb = (header.options & izx.Options::EHB) != 0
        bool ham = (header.options & izx.Options::HAM) != 0

        ; Always lores: ECS hires supports at most 4 planes, so >4-plane
        ; files (EHB/HAM/64+ colors) are lores-only on OCS/ECS by design.
        long displayId = graphics.DEFAULT_MONITOR_ID | graphics.LORES_KEY
        if ham
            displayId |= graphics.HAM_KEY
        if ehb
            displayId |= graphics.EXTRAHALFBRITE_KEY

        ; destination bitmaps must match the image dimensions and stride
        screentags[5] = header.width as long
        screentags[7] = header.height as long
        screentags[9] = header.num_planes as long
        screentags[11] = displayId
        windowtags[7] = header.width as long
        windowtags[9] = header.height as long

        ^^intuition.Screen myScreen = intuition.OpenScreenTagList(0, screentags)
        if myScreen != 0 {
            ^^graphics.ViewPort vp = intuition.GetScreenViewPort(myScreen)
            windowtags[1] = myScreen
            ^^intuition.Window myWindow = intuition.OpenWindowTagList(0, windowtags)
            if myWindow != 0 {
                ^^graphics.BitMap bm = intuition.GetScreenBitMap(myScreen)
                target.palette = 0
                target.mask_plane = 0
                for i in 0 to 7 {
                    if i < header.num_planes
                        target.planes[i] = bm.Planes[i]
                    else
                        target.planes[i] = 0
                }
                izx.load_palette(vp, &header, &palette)
                if izx.continue_load(&header, &target) {
                    sys.wait(200)
                } else {
                    txt.print("error: could not load izx image\n")
                }
                intuition.CloseWindow(myWindow)
            } else {
                txt.print("error: could not open window\n")
            }
            void intuition.CloseScreen(myScreen)
        } else {
            txt.print("error: could not open screen\n")
        }
    }

    sub print_metadata(str filename) {
        bool ehb = (header.options & izx.Options::EHB) != 0
        bool ham = (header.options & izx.Options::HAM) != 0
        bool aga = (header.options & izx.Options::AGA) != 0
        txt.print("IZX: ")
        txt.print(filename)
        txt.nl()
        txt.print("  size: ")
        txt.print_uw(header.width)
        txt.print(" x ")
        txt.print_uw(header.height)
        txt.nl()
        txt.print("  origin: ")
        txt.print_w(header.origin_x)
        txt.print(",")
        txt.print_w(header.origin_y)
        txt.nl()
        txt.print("  planes: ")
        txt.print_uw(header.num_planes)
        if header.has_mask != 0
            txt.print(" + mask")
        txt.nl()
        txt.print("  options: $")
        txt.print_uwhex(header.options, false)
        if aga txt.print(" AGA")
        if ehb txt.print(" EHB")
        if ham {
            if header.num_planes == 8
                txt.print(" HAM8")
            else
                txt.print(" HAM")
        }
        txt.nl()
        txt.print("  palette entries: ")
        txt.print_uw(header.num_colors)
        txt.print(" (")
        txt.print_uw(header.palette_size)
        txt.print(" bytes)")
        txt.nl()
        txt.print("  payload: ")
        txt.print_l(header.payload_size)
        txt.print(" bytes, stride ")
        txt.print_uw((header.width + 15) / 16 * 2)
        txt.nl()
        txt.print("  streams:")
        for i in 0 to header.num_planes - 1 {
            txt.print(" ")
            txt.print_l(header.plane_sizes[i])
        }
        if header.has_mask != 0 {
            txt.print(" + ")
            txt.print_l(header.plane_sizes[8])
        }
        txt.nl()
    }
}
