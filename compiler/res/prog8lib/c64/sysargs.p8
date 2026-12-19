; Parameters of a BASIC SYS statement, e.g.   SYS 2071,123,"HELLO",1+2
; Call parse() from start(). It reads the arguments from the BASIC text pointer, so the program
; needs %zeropage basicsafe, which keeps the compiler out of TXTPTR ($7a) and BASIC's CHRGET code
; ($73-$8a). parse() switches the BASIC ROM in and restores the previous
; memory configuration afterwards. Numbers are evaluated by BASIC's FRMNUM. At most MAXARGS
; arguments are kept, and strings share a STRBUFSIZE byte buffer; a string is cut short when the
; buffer is full.

%option ignore_unused

sysargs {
    %option private_symbols

    const ubyte MAXARGS = 8
    const ubyte STRBUFSIZE = 128

    &uword txtptr = $007a

    bool[MAXARGS] isstr
    uword[MAXARGS] values
    ubyte[STRBUFSIZE] strbuf
    ubyte nstr

    extsub $aefd = chkcom() clobbers(A,X,Y)     ; BASIC: skip the ',' under TXTPTR
    extsub $ad8a = frmnum() clobbers(A,X,Y)     ; BASIC: evaluate a numeric expression into FAC1

    asmsub getadr() clobbers(X) -> uword @ AY {
        %asm {{
            jsr  $b7f7          ; BASIC: GETADR, low byte in Y, high byte in A
            sta  P8ZP_SCRATCH_B1
            tya
            ldy  P8ZP_SCRATCH_B1
            rts
        }}
    }

    public sub parse() -> ubyte {
        ubyte banks = c64.getbanks()
        c64.banks(%111)             ; BASIC, KERNAL and I/O visible
        ubyte count = parse_args()
        c64.banks(banks)
        return count
    }

    sub parse_args() -> ubyte {
        ubyte count = 0
        nstr = 0
        while count < MAXARGS {
            ubyte c = skip_spaces()
            if c == 0 or c == ':'
                break
            chkcom()
            bool quoted = skip_spaces() == '"'
            isstr[count] = quoted
            if quoted {
                values[count] = nstr
                txtptr++
                c = peek(txtptr)
                while c != '"' and c != 0 {
                    if nstr < STRBUFSIZE - 1 {
                        strbuf[nstr] = c
                        nstr++
                    }
                    txtptr++
                    c = peek(txtptr)
                }
                if c == '"'
                    txtptr++
                strbuf[nstr] = 0
                if nstr < STRBUFSIZE - 1
                    nstr++
            } else {
                frmnum()
                values[count] = getadr()
            }
            count++
        }
        return count
    }

    public sub is_string(ubyte index) -> bool {
        return isstr[index]
    }

    public sub number(ubyte index) -> uword {
        return values[index]
    }

    public sub string(ubyte index) -> uword {
        uword base = &strbuf as uword
        return base + values[index]
    }

    sub skip_spaces() -> ubyte {
        while peek(txtptr) == ' '
            txtptr++
        return peek(txtptr)
    }
}
