%import textio
%zeropage basicsafe

; Verifies the signed divmod() builtin and the signed remainder operator (%) on
; this compilation target. Division truncates toward zero and the remainder takes
; the sign of the dividend, on every target.
;
; The reference table below was validated against the virtual machine and the
; m68k targets, which is why this program prints the same results everywhere:
;     prog8c -target virtual -emu examples/signed-divmod.p8
;     prog8c -target qemu68k -emu examples/signed-divmod.p8
;     prog8c -target cx16 -emu examples/signed-divmod.p8
;
; Exits with status 0 when every check passed, 1 otherwise.

main {
    const byte CB3 = 3
    const byte CBN3 = -3
    const word CW3 = 3
    const word CWN3 = -3

    ; byte reference cases: dividend, divisor, quotient, remainder
    byte[16] BDIV = [  7,    7,   -7,   -7,  100,  100, -100, -100,  127, -128, -128,   1,  -5,   5, -1, 0]
    byte[16] BDVS = [  3,   -3,    3,   -3,    7,   -7,    7,   -7,    1,    3,   -1, -128,   2,  -2,  1, -7]
    byte[16] BQUO = [  2,   -2,   -2,    2,   14,  -14,  -14,   14,  127,  -42, -128,   0,  -2,  -2, -1, 0]
    byte[16] BREm = [  1,    1,   -1,   -1,    2,    2,   -2,   -2,    0,   -2,    0,   1,  -1,   1,  0, 0]

    ; word reference cases: dividend, divisor, quotient, remainder
    ; NOTE: the 16-bit overflow case (-32768 / -1) is not included: the m68k targets
    ; leave its result undefined because the DIVS instruction overflows there.
    word[15] WDIV = [ 1000,  1000, -1000, -1000, 32767, -32768,
                     30000, -30000, 30000, -30000, 12345, -12345,      0,  -300, 30000]
    word[15] WDVS = [    7,    -7,     7,    -7,    -3,      3,
                         7,     7,    -7,    -7,   100,    100,     -1,    -2,     -1]
    word[15] WQUO = [  142,  -142,  -142,   142, -10922, -10922,
                      4285, -4285, -4285,  4285,   123,   -123,      0,   150, -30000]
    word[15] WREM = [    6,     6,    -6,    -6,     1,     -2,
                         5,    -5,     5,    -5,    45,    -45,      0,     0,      0]

    uword checks
    uword caseinfo
    ubyte failures

    sub start() {
        ubyte i
        for i in 0 to len(BDIV)-1 {
            caseinfo = i
            bytecase(BDIV[i], BDVS[i], BQUO[i], BREm[i])
        }
        for i in 0 to len(WDIV)-1 {
            caseinfo = 100 + i
            wordcase(WDIV[i], WDVS[i], WQUO[i], WREM[i])
        }
        immediate_cases()
        long_cases()

        if failures == 0 {
            txt.print("ALL OK: ")
            txt.print_uw(checks)
            txt.print(" checks\n")
            sys.exit(0)
        } else {
            txt.print("FAILED: ")
            txt.print_ub(failures)
            txt.print(" of ")
            txt.print_uw(checks)
            txt.print(" checks failed\n")
            sys.exit(1)
        }
    }

    sub bytecase(byte dividend, byte divisor, byte expected_quotient, byte expected_remainder) {
        byte q
        byte r
        q, r = divmod(dividend, divisor)
        chkb(q, expected_quotient)
        chkb(r, expected_remainder)
        q = dividend / divisor
        chkb(q, expected_quotient)
        r = dividend % divisor
        chkb(r, expected_remainder)
        q = dividend
        q /= divisor
        chkb(q, expected_quotient)
        r = dividend
        r %= divisor
        chkb(r, expected_remainder)

        if divisor == CB3 {
            q, r = divmod(dividend, CB3)
            chkb(q, expected_quotient)
            chkb(r, expected_remainder)
            q = dividend / CB3
            chkb(q, expected_quotient)
            r = dividend % CB3
            chkb(r, expected_remainder)
            q = dividend
            q /= CB3
            chkb(q, expected_quotient)
            r = dividend
            r %= CB3
            chkb(r, expected_remainder)
        }
    }

    sub wordcase(word dividend, word divisor, word expected_quotient, word expected_remainder) {
        word q
        word r
        q, r = divmod(dividend, divisor)
        chkw(q, expected_quotient)
        chkw(r, expected_remainder)
        q = dividend / divisor
        chkw(q, expected_quotient)
        r = dividend % divisor
        chkw(r, expected_remainder)
        q = dividend
        q /= divisor
        chkw(q, expected_quotient)
        r = dividend
        r %= divisor
        chkw(r, expected_remainder)

        if divisor == CW3 {
            q, r = divmod(dividend, CW3)
            chkw(q, expected_quotient)
            chkw(r, expected_remainder)
            q = dividend / CW3
            chkw(q, expected_quotient)
            r = dividend % CW3
            chkw(r, expected_remainder)
            q = dividend
            q /= CW3
            chkw(q, expected_quotient)
            r = dividend
            r %= CW3
            chkw(r, expected_remainder)
        }
    }

    sub immediate_cases() {
        ; negative compile-time divisors
        byte @shared b = -7
        word @shared w = -1000
        byte q
        byte r
        word wq
        word wr

        q, r = divmod(b, CBN3)
        chkb(q, 2)
        chkb(r, -1)
        b = 7
        q = b / CBN3
        chkb(q, -2)
        r = b % CBN3
        chkb(r, 1)
        q = b
        q /= CBN3
        chkb(q, -2)
        r = b
        r %= CBN3
        chkb(r, 1)

        wq, wr = divmod(w, CWN3)
        chkw(wq, 333)
        chkw(wr, -1)
        w = 1000
        wq = w / CWN3
        chkw(wq, -333)
        wr = w % CWN3
        chkw(wr, 1)
        wq = w
        wq /= CWN3
        chkw(wq, -333)
        wr = w
        wr %= CWN3
        chkw(wr, 1)
    }

    sub long_cases() {
        caseinfo = 199
        longcase(-100000, 7, -5)
        longcase(100000, -7, 5)
        longcase(-100000, -7, -5)
        longcase(100000, 7, 5)
        longcase(-7, 3, -1)
        longcase(7, -3, 1)
        longcase(-1, 5, -1)
        longcase(0, -4, 0)
        longcase(2000000000, 1000000007, 999999993)
        longcase(-2000000000, 1000000007, -999999993)
        longcase(-123456789, 1000, -789)
        longcase(70000, -65536, 4464)
    }

    sub longcase(long dividend, long divisor, long expected) {
        long @shared lr
        caseinfo++
        lr = dividend % divisor
        chkl(lr, expected)
        lr = dividend
        lr %= divisor
        chkl(lr, expected)
    }

    sub chkl(long actual, long expected) {
        checks++
        if actual != expected {
            failures++
            txt.print("FAIL in case ")
            txt.print_uw(caseinfo)
            txt.print(": got ")
            txt.print_l(actual)
            txt.print(" expected ")
            txt.print_l(expected)
            txt.nl()
        }
    }

    sub chkb(byte actual, byte expected) {
        checks++
        if actual != expected {
            failures++
            txt.print("FAIL in case ")
            txt.print_uw(caseinfo)
            txt.print(": got ")
            txt.print_b(actual)
            txt.print(" expected ")
            txt.print_b(expected)
            txt.nl()
        }
    }

    sub chkw(word actual, word expected) {
        checks++
        if actual != expected {
            failures++
            txt.print("FAIL in case ")
            txt.print_uw(caseinfo)
            txt.print(": got ")
            txt.print_w(actual)
            txt.print(" expected ")
            txt.print_w(expected)
            txt.nl()
        }
    }
}
