; Print the parameters of a BASIC SYS statement, e.g.   SYS 2071,123,"HELLO",1+2
; Run with RUN (no arguments), or type the SYS line at READY using the address LIST shows.

%zeropage basicsafe
%option no_sysinit
%import textio
%import sysargs

main {
    sub start() {
        ubyte count = sysargs.parse()
        txt.print("arguments: ")
        txt.print_ub(count)
        txt.nl()
        ubyte i = 0
        while i < count {
            txt.print_ub(i+1)
            txt.print(": ")
            if sysargs.is_string(i) {
                txt.print("string \"")
                uword s = sysargs.string(i)
                while peek(s) != 0 {
                    txt.chrout(peek(s))
                    s++
                }
                txt.chrout('"')
            } else {
                txt.print("number ")
                txt.print_uw(sysargs.number(i))
            }
            txt.nl()
            i++
        }
    }
}
