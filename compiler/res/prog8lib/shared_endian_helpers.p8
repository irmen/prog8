;
; Endian helpers for all targets.
; This is the portable implementation, used on the little-endian targets
; (the 6502 ones and the virtual machine): the native peek/poke builtins
; already give the little-endian order there, and the big-endian variants
; are byte-reversed. The m68k targets use shared_m68k_endian_helpers instead,
; which is hand-written assembly.
;
sys {
    %option merge, ignore_unused

    sub bswap16(uword value) -> uword {
        ; swap the two bytes of a 16-bit value
        return mkword(lsb(value), msb(value))
    }

    sub bswap32(long value) -> long {
        ; reverse all four bytes of a 32-bit value
        return mklong2(bswap16(lsw(value)), bswap16(msw(value)))
    }

    sub read_le_uword(pointer addr) -> uword {
        ; read a 16-bit little-endian value from memory
        return peekw(addr)
    }

    sub read_be_uword(pointer addr) -> uword {
        ; read a 16-bit big-endian value from memory
        return mkword(peek(addr), peek(addr+1))
    }

    sub read_le_long(pointer addr) -> long {
        ; read a 32-bit little-endian value from memory
        return peekl(addr)
    }

    sub read_be_long(pointer addr) -> long {
        ; read a 32-bit big-endian value from memory
        return mklong(addr[0], addr[1], addr[2], addr[3])
    }

    sub bswap16_array(pointer addr, uword count) {
        ; swap the bytes of 'count' 16-bit words in place
        pointer p = addr
        repeat count {
            pokew(p, bswap16(peekw(p)))
            p += 2
        }
    }

    sub bswap32_array(pointer addr, uword count) {
        ; reverse the bytes of 'count' 32-bit longs in place
        pointer p = addr
        repeat count {
            pokel(p, bswap32(peekl(p)))
            p += 4
        }
    }
}
