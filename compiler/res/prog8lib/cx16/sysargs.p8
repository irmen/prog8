; Parameters of a BASIC SYS statement, e.g.   SYS 2071,123,"HELLO",1+2
; Call parse() from start(). It reads the arguments from the BASIC text pointer, so the program
; needs %zeropage basicsafe, which keeps the compiler out of $ee and BASIC's zeropage cells.
; parse() switches to the BASIC ROM bank with interrupts off, and restores the previous bank.
; Numbers are evaluated by BASIC's FRMNUM. At most MAXARGS arguments are kept, and strings
; share a STRBUFSIZE byte buffer; a string is cut short when the buffer is full.

%option ignore_unused

sysargs {
    %option private_symbols

    const ubyte MAXARGS = 8
    const ubyte STRBUFSIZE = 128
    const ubyte BASIC_ROMBANK = 4

    &uword txtptr = $00ee

    bool[MAXARGS] isstr
    uword[MAXARGS] values
    ubyte[STRBUFSIZE] strbuf
    ubyte nstr

    extsub $d512 = chkcom() clobbers(A,X,Y)     ; BASIC: skip the ',' under TXTPTR
    extsub $d33b = frmnum() clobbers(A,X,Y)     ; BASIC: evaluate a numeric expression into FAC1

    asmsub getadr() clobbers(X) -> uword @ AY {
        %asm {{
            jsr  $fe0c          ; BASIC: GETADR, low byte in Y, high byte in A
            sta  P8ZP_SCRATCH_B1
            tya
            ldy  P8ZP_SCRATCH_B1
            rts
        }}
    }

    public sub parse() -> ubyte {
        sys.set_irqd()
        cx16.push_rombank(BASIC_ROMBANK)
        ubyte count = parse_args()
        cx16.pop_rombank()
        sys.clear_irqd()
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
