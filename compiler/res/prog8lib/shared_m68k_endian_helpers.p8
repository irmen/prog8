;
; Endian helpers for the m68k targets (big-endian memory).
; The memory readers use byte accesses only, so they also work on unaligned addresses.
;
sys {
    %option merge, ignore_unused

    inline asmsub bswap16(uword value @D0) -> uword @D0 {
        ; swap the two bytes of a 16-bit value
        %asm {{
            rol.w   #8,d0
        }}
    }

    inline asmsub bswap32(long value @D0) -> long @D0 {
        ; reverse all four bytes of a 32-bit value (68000-compatible)
        %asm {{
            rol.w   #8,d0
            swap    d0
            rol.w   #8,d0
        }}
    }

    inline asmsub read_le_uword(pointer addr @A0) -> uword @D0 {
        ; read a 16-bit little-endian value from memory
        %asm {{
            moveq   #0,d0
            move.b  1(a0),d0
            lsl.w   #8,d0
            move.b  (a0),d0
        }}
    }

    inline asmsub read_be_uword(pointer addr @A0) -> uword @D0 {
        ; read a 16-bit big-endian value from memory
        %asm {{
            moveq   #0,d0
            move.b  (a0),d0
            lsl.w   #8,d0
            move.b  1(a0),d0
        }}
    }

    inline asmsub read_le_long(pointer addr @A0) -> long @D0 {
        ; read a 32-bit little-endian value from memory
        %asm {{
            moveq   #0,d0
            move.b  3(a0),d0
            lsl.w   #8,d0
            move.b  2(a0),d0
            swap    d0
            move.b  1(a0),d0
            lsl.w   #8,d0
            move.b  (a0),d0
        }}
    }

    inline asmsub read_be_long(pointer addr @A0) -> long @D0 {
        ; read a 32-bit big-endian value from memory
        %asm {{
            moveq   #0,d0
            move.b  (a0),d0
            lsl.w   #8,d0
            move.b  1(a0),d0
            swap    d0
            move.b  2(a0),d0
            lsl.w   #8,d0
            move.b  3(a0),d0
        }}
    }

    asmsub bswap16_array(pointer addr @A0, uword count @D1) {
        ; swap the bytes of 'count' 16-bit words in place. addr must be word-aligned.
        %asm {{
            tst.w   d1
            beq.s   .done
            subq.w  #1,d1
        .loop:
            move.w  (a0),d0
            rol.w   #8,d0
            move.w  d0,(a0)+
            dbra    d1,.loop
        .done:
            rts
        }}
    }

    asmsub bswap32_array(pointer addr @A0, uword count @D1) {
        ; reverse the bytes of 'count' 32-bit longs in place. addr must be word-aligned.
        %asm {{
            tst.w   d1
            beq.s   .done
            subq.w  #1,d1
        .loop:
            move.l  (a0),d0
            rol.w   #8,d0
            swap    d0
            rol.w   #8,d0
            move.l  d0,(a0)+
            dbra    d1,.loop
        .done:
            rts
        }}
    }
}
