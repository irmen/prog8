%import textio
%zeropage basicsafe
%option no_sysinit

; The documentation for custom key handlers can be found here:
; https://github.com/X16Community/x16-docs/blob/master/X16%20Reference%20-%2003%20-%20Editor.md#custom-keyboard-keynum-code-handler

main {

    bool @shared stop_program
    ubyte @shared last_key = 0

    sub start() {
        stop_program = false
        txt.print("custom key handler test - press keys! esc to quit!\n")

        sys.set_irqd()
        uword old_keyhdl = cx16.KEYHDL
        cx16.KEYHDL = &keyboard_handler
        sys.clear_irqd()

        while not stop_program {
            sys.set_irqd()
            ubyte k = last_key
            last_key = 0
            sys.clear_irqd()
            if k != 0
                handle_key(k)
        }

        sys.set_irqd()
        cx16.KEYHDL = old_keyhdl
        sys.clear_irqd()
    }

    sub handle_key(ubyte keynum) {
        txt.print_ubhex(keynum, true)
        txt.spc()
        if keynum & $80 !=0
            txt.chrout('u')
        else
            txt.chrout('d')
        txt.nl()
    }

    sub keyboard_handler(ubyte keynum) -> ubyte {
        ; NOTE: this handler routine expects the keynum in A and return value in A
        ;       which is thankfully how prog8 translates this subroutine's calling convention.
        ; NOTE: keep the handler short and do not call slow/screen I/O here; it runs in the
        ;       keyboard scan/IRQ context and heavy work can freeze the machine when typing fast.

        last_key = keynum
        if keynum==$6e {
            ; escape stops the program
            main.stop_program = true
        }
        return 0        ; By returning 0 (in A) we will eat this key event. Return the original keynum value to pass it through.
    }
}
