; Prog8 definitions for the BBC Micro and the Acorn Electron.
; Everything goes through the documented MOS calls, so the same library works on both machines.

%option no_symbol_prefixing, ignore_unused

acorn {
    &uword  USERV       = $0200     ; user vector
    &uword  BRKV        = $0202     ; BRK (error) vector
    &uword  IRQ1V       = $0204     ; primary IRQ vector
    &uword  IRQ2V       = $0206     ; secondary IRQ vector
    &uword  EVENTV      = $0220     ; event vector

    &uword  NMI_VEC     = $FFFA
    &uword  RESET_VEC   = $FFFC
    &uword  IRQ_VEC     = $FFFE

    extsub $FFCE = OSFIND(ubyte action @A, uword nameptr @XY) clobbers(X,Y) -> ubyte @A         ; open or close a file
    extsub $FFD1 = OSGBPB(ubyte action @A, uword block @XY) clobbers(X,Y) -> bool @Pc, ubyte @A ; read/write a group of bytes
    extsub $FFD4 = OSBPUT(ubyte value @A, ubyte handle @Y)                                      ; write a byte to a file
    extsub $FFD7 = OSBGET(ubyte handle @Y) -> bool @Pc, ubyte @A                                ; read a byte, carry set = end of file
    extsub $FFDA = OSARGS(ubyte action @A, ubyte zpblock @X, ubyte handle @Y) -> ubyte @A       ; read/write open file details
    extsub $FFDD = OSFILE(ubyte action @A, uword block @XY) clobbers(X,Y) -> ubyte @A           ; load/save a whole file
    extsub $FFE0 = OSRDCH() -> bool @Pc, ubyte @A               ; wait for a character, carry set = error (Escape if A=27)
    extsub $FFE3 = OSASCI(ubyte character @A)                   ; write a character, CR also gives a line feed
    extsub $FFE7 = OSNEWL() clobbers(A)                         ; write a newline
    extsub $FFEE = OSWRCH(ubyte character @A)                   ; write a byte to the VDU drivers as is
    extsub $FFF1 = OSWORD(ubyte action @A, uword block @XY) clobbers(A,X,Y)
    extsub $FFF4 = OSBYTE(ubyte action @A, ubyte argx @X, ubyte argy @Y) clobbers(A) -> ubyte @X, ubyte @Y, bool @Pc
    extsub $FFF7 = OSCLI(uword command @XY) clobbers(A,X,Y)     ; the command must end in a CR ("\n"), see oscli()

    asmsub is_electron() clobbers(X,Y) -> bool @A {
        ; -- true on an Electron, false on a BBC Micro or Master
        %asm {{
            lda  #0
            ldx  #1
            jsr  OSBYTE         ; returns the machine type in X, 0 = Electron
            lda  #0
            cpx  #1
            rol  a
            eor  #1
            rts
        }}
    }

    sub oscli(str command) {
        ; -- run a star command (given without a newline at the end)
        ubyte length = 0
        while command[length] != 0
            length++
        command[length] = 13
        OSCLI(command)
        command[length] = 0
    }

    asmsub inkey() clobbers(X,Y) -> ubyte @A {
        ; -- get a key from the keyboard buffer without waiting, 0 = none
        %asm {{
            lda  #129
            ldx  #0
            ldy  #0
            jsr  OSBYTE
            bcs  +
            txa
            rts
+           cpy  #27            ; Escape has to be acknowledged
            bne  +
            lda  #126
            jsr  OSBYTE
            lda  #27
            rts
+           lda  #0
            rts
        }}
    }

    asmsub himem() clobbers(A) -> uword @XY {
        ; -- start of the screen memory in the current screen mode
        %asm {{
            lda  #132
            jmp  OSBYTE
        }}
    }

    asmsub mode_himem(ubyte screenmode @X) clobbers(A) -> uword @XY {
        ; -- start of the screen memory in the given screen mode, without selecting it
        %asm {{
            lda  #133
            jmp  OSBYTE
        }}
    }

    asmsub mode(ubyte screenmode @A) {
        ; -- select a screen mode. This clears that mode's screen memory, even if the program is in it:
        ;    see mode_himem(), sys.progend() and %memtop
        %asm {{
            pha
            lda  #22
            jsr  OSWRCH
            pla
            jmp  OSWRCH
        }}
    }

    sub gcol(ubyte action, ubyte colour) {
        ; -- select the graphics colour
        OSWRCH(18)
        OSWRCH(action)
        OSWRCH(colour)
    }

    sub plot(ubyte action, word x, word y) {
        ; -- PLOT, in graphics units: 0-1279 by 0-1023, with the origin at the bottom left
        OSWRCH(25)
        OSWRCH(action)
        OSWRCH(lsb(x))
        OSWRCH(msb(x))
        OSWRCH(lsb(y))
        OSWRCH(msb(y))
    }

    sub move(word x, word y) {
        plot(4, x, y)
    }

    sub draw(word x, word y) {
        plot(5, x, y)
    }
}

%import shared_sys_functions

sys {
    ; ------- lowlevel system routines --------

    const ubyte target = 65         ;  compilation target specifier.  65=Acorn BBC Micro and Electron (use acorn.is_electron() to tell them apart), 255=virtual, 128=C128, 64=C64, 32=PET, 16=CommanderX16, 8=atari800XL, 7=Neo6502

    const ubyte SIZEOF_BOOL  = sizeof(bool)
    const ubyte SIZEOF_BYTE  = sizeof(byte)
    const ubyte SIZEOF_UBYTE = sizeof(ubyte)
    const ubyte SIZEOF_WORD  = sizeof(word)
    const ubyte SIZEOF_UWORD = sizeof(uword)
    const ubyte SIZEOF_LONG  = sizeof(long)
    const ubyte SIZEOF_POINTER = sizeof(&sys.wait)
    const ubyte SIZEOF_FLOAT = 0    ; undefined, no floats supported
    const byte  MIN_BYTE     = -128
    const byte  MAX_BYTE     = 127
    const ubyte MIN_UBYTE    = 0
    const ubyte MAX_UBYTE    = 255
    const word  MIN_WORD     = -32768
    const word  MAX_WORD     = 32767
    const uword MIN_UWORD    = 0
    const uword MAX_UWORD    = 65535
    ; MIN_FLOAT and MAX_FLOAT are defined in the floats module if imported


    asmsub  reset_system()  {
        ; Soft-reset the system back to initial power-on Basic prompt.
        %asm {{
            sei
            jmp  (acorn.RESET_VEC)
        }}
    }

    asmsub wait(uword jiffies @AY) clobbers(A,X,Y) {
        ; --- wait the given number of vertical syncs. Note: these are 1/50th seconds here, not 1/60th.
        %asm {{
            sta  P8ZP_SCRATCH_W1
            sty  P8ZP_SCRATCH_W1+1
_loop       lda  P8ZP_SCRATCH_W1
            ora  P8ZP_SCRATCH_W1+1
            beq  _done
            jsr  waitvsync
            lda  P8ZP_SCRATCH_W1
            bne  +
            dec  P8ZP_SCRATCH_W1+1
+           dec  P8ZP_SCRATCH_W1
            jmp  _loop
_done       rts
        }}
    }

    asmsub waitvsync() clobbers(A,X,Y) {
        ; --- wait till the next vertical sync
        %asm {{
            lda  #19
            jmp  acorn.OSBYTE
        }}
    }

    asmsub set_irq(uword handler @AY) clobbers(A,X,Y) {
        ; Install a handler that runs on every vertical sync (50Hz), through the MOS's vsync event.
        ; The MOS always does its own IRQ work too, whatever boolean the handler returns.
        ; The handler must be short and can't call the MOS's output routines.
        ; Call restore_irq() before the program exits.
        %asm {{
            php
            sei
            sta  _vector
            sty  _vector+1
            lda  _installed
            bne  +
            lda  acorn.EVENTV
            sta  _old_eventv
            lda  acorn.EVENTV+1
            sta  _old_eventv+1
            inc  _installed
+           lda  #<_event_handler
            sta  acorn.EVENTV
            lda  #>_event_handler
            sta  acorn.EVENTV+1
            plp
            lda  #14            ; enable event 4, vertical sync
            ldx  #4
            jmp  acorn.OSBYTE

_event_handler
            cmp  #4
            beq  +
            jmp  (_old_eventv)
+           php
            pha
            txa
            pha
            tya
            pha
            cld
            jsr  sys.save_prog8_internals
            jsr  _run_custom
            jsr  sys.restore_prog8_internals
            pla
            tay
            pla
            tax
            pla
            plp
            rts

_run_custom jmp  (_vector)

            .section BSS
_vector     .word ?
_old_eventv .word ?
_installed  .byte ?
            .send BSS
            ; !notreached!
        }}
    }

    asmsub restore_irq() clobbers(A,X,Y) {
        ; Remove the handler that set_irq() installed.
        %asm {{
            lda  sys.set_irq._installed
            beq  +
            lda  #13            ; disable event 4
            ldx  #4
            jsr  acorn.OSBYTE
            php
            sei
            lda  sys.set_irq._old_eventv
            sta  acorn.EVENTV
            lda  sys.set_irq._old_eventv+1
            sta  acorn.EVENTV+1
            lda  #0
            sta  sys.set_irq._installed
            plp
+           rts
        }}
    }

    sub disable_caseswitch() {
        ; no-op
    }

    sub enable_caseswitch() {
        ; no-op
    }

    asmsub exit(ubyte returnvalue @A) {
        ; -- immediately exit the program with a return code in the A register
        %asm {{
            sta  p8_sys_startup.cleanup_at_exit._exitcode
            ldx  prog8_lib.orig_stackpointer
            txs
            jmp  p8_sys_startup.cleanup_at_exit
        }}
    }

    asmsub exit2(ubyte resulta @A, ubyte resultx @X, ubyte resulty @Y) {
        ; -- immediately exit the program with result values in the A, X and Y registers.
        %asm {{
            sta  p8_sys_startup.cleanup_at_exit._exitcode
            stx  p8_sys_startup.cleanup_at_exit._exitcodeX
            sty  p8_sys_startup.cleanup_at_exit._exitcodeY
            ldx  prog8_lib.orig_stackpointer
            txs
            jmp  p8_sys_startup.cleanup_at_exit
        }}
    }

    asmsub exit3(ubyte resulta @A, ubyte resultx @X, ubyte resulty @Y, bool carry @Pc) {
        ; -- immediately exit the program with result values in the A, X and Y registers, and the Carry flag in the status register.
        %asm {{
            sta  p8_sys_startup.cleanup_at_exit._exitcode
            lda  #0
            rol  a
            sta  p8_sys_startup.cleanup_at_exit._exitcarry
            stx  p8_sys_startup.cleanup_at_exit._exitcodeX
            sty  p8_sys_startup.cleanup_at_exit._exitcodeY
            ldx  prog8_lib.orig_stackpointer
            txs
            jmp  p8_sys_startup.cleanup_at_exit
        }}
    }

    inline asmsub push_returnaddress(uword address @XY) {
        %asm {{
            ; push like JSR would:  address-1,  MSB first then LSB
            cpx  #0
            bne  +
            dey
+           dex
            tya
            pha
            txa
            pha
        }}
    }

    asmsub get_as_returnaddress(uword address @XY) -> uword @AX {
        %asm {{
            ; return the address like JSR would push onto the stack:  address-1,  MSB first then LSB
            cpx  #0
            bne  +
            dey
+           dex
            tya
            rts
        }}
    }

    sub cpu_is_65816() -> bool {
        ; Returns true when you have a 65816 cpu, false when it's a 6502.
        return false
    }

}

cx16 {
    ; the sixteen virtual 16-bit registers that the CX16 has defined in the zeropage
    ; they are simulated on the Acorn machines as well, at $50-$6f in the zeropage
    &uword r0  = $50
    &uword r1  = $52
    &uword r2  = $54
    &uword r3  = $56
    &uword r4  = $58
    &uword r5  = $5a
    &uword r6  = $5c
    &uword r7  = $5e
    &uword r8  = $60
    &uword r9  = $62
    &uword r10 = $64
    &uword r11 = $66
    &uword r12 = $68
    &uword r13 = $6a
    &uword r14 = $6c
    &uword r15 = $6e

    ; signed word versions
    &word r0s  = $50
    &word r1s  = $52
    &word r2s  = $54
    &word r3s  = $56
    &word r4s  = $58
    &word r5s  = $5a
    &word r6s  = $5c
    &word r7s  = $5e
    &word r8s  = $60
    &word r9s  = $62
    &word r10s = $64
    &word r11s = $66
    &word r12s = $68
    &word r13s = $6a
    &word r14s = $6c
    &word r15s = $6e

    ; signed long versions
    &long r0r1sl  = $50
    &long r2r3sl  = $54
    &long r4r5sl  = $58
    &long r6r7sl  = $5c
    &long r8r9sl  = $60
    &long r10r11sl = $64
    &long r12r13sl = $68
    &long r14r15sl = $6c

    ; ubyte versions (low and high bytes)
    &ubyte r0L  = $50
    &ubyte r1L  = $52
    &ubyte r2L  = $54
    &ubyte r3L  = $56
    &ubyte r4L  = $58
    &ubyte r5L  = $5a
    &ubyte r6L  = $5c
    &ubyte r7L  = $5e
    &ubyte r8L  = $60
    &ubyte r9L  = $62
    &ubyte r10L = $64
    &ubyte r11L = $66
    &ubyte r12L = $68
    &ubyte r13L = $6a
    &ubyte r14L = $6c
    &ubyte r15L = $6e

    &ubyte r0H  = $51
    &ubyte r1H  = $53
    &ubyte r2H  = $55
    &ubyte r3H  = $57
    &ubyte r4H  = $59
    &ubyte r5H  = $5b
    &ubyte r6H  = $5d
    &ubyte r7H  = $5f
    &ubyte r8H  = $61
    &ubyte r9H  = $63
    &ubyte r10H = $65
    &ubyte r11H = $67
    &ubyte r12H = $69
    &ubyte r13H = $6b
    &ubyte r14H = $6d
    &ubyte r15H = $6f

    ; signed byte versions (low and high bytes)
    &byte r0sL  = $50
    &byte r1sL  = $52
    &byte r2sL  = $54
    &byte r3sL  = $56
    &byte r4sL  = $58
    &byte r5sL  = $5a
    &byte r6sL  = $5c
    &byte r7sL  = $5e
    &byte r8sL  = $60
    &byte r9sL  = $62
    &byte r10sL = $64
    &byte r11sL = $66
    &byte r12sL = $68
    &byte r13sL = $6a
    &byte r14sL = $6c
    &byte r15sL = $6e

    &byte r0sH  = $51
    &byte r1sH  = $53
    &byte r2sH  = $55
    &byte r3sH  = $57
    &byte r4sH  = $59
    &byte r5sH  = $5b
    &byte r6sH  = $5d
    &byte r7sH  = $5f
    &byte r8sH  = $61
    &byte r9sH  = $63
    &byte r10sH = $65
    &byte r11sH = $67
    &byte r12sH = $69
    &byte r13sH = $6b
    &byte r14sH = $6d
    &byte r15sH = $6f

    ; boolean versions
    &bool r0bL  = $50
    &bool r1bL  = $52
    &bool r2bL  = $54
    &bool r3bL  = $56
    &bool r4bL  = $58
    &bool r5bL  = $5a
    &bool r6bL  = $5c
    &bool r7bL  = $5e
    &bool r8bL  = $60
    &bool r9bL  = $62
    &bool r10bL = $64
    &bool r11bL = $66
    &bool r12bL = $68
    &bool r13bL = $6a
    &bool r14bL = $6c
    &bool r15bL = $6e

    &bool r0bH  = $51
    &bool r1bH  = $53
    &bool r2bH  = $55
    &bool r3bH  = $57
    &bool r4bH  = $59
    &bool r5bH  = $5b
    &bool r6bH  = $5d
    &bool r7bH  = $5f
    &bool r8bH  = $61
    &bool r9bH  = $63
    &bool r10bH = $65
    &bool r11bH = $67
    &bool r12bH = $69
    &bool r13bH = $6b
    &bool r14bH = $6d
    &bool r15bH = $6f

    asmsub save_virtual_registers() clobbers(A,Y) {
        %asm {{
            ldy  #31
    -       lda  cx16.r0,y
            sta  _cx16_vreg_storage,y
            dey
            bpl  -
            rts

            .section BSS
    _cx16_vreg_storage
            .word ?,?,?,?,?,?,?,?
            .word ?,?,?,?,?,?,?,?
            .send BSS
            ; !notreached!
        }}
    }

    asmsub restore_virtual_registers() clobbers(A,Y) {
        %asm {{
            ldy  #31
    -       lda  save_virtual_registers._cx16_vreg_storage,y
            sta  cx16.r0,y
            dey
            bpl  -
            rts
        }}
    }
}

p8_sys_startup {
    ; program startup and shutdown machinery. Needs to reside in normal system ram.

    asmsub  init_system()  {
        ; Initializes the machine to a sane starting state.
        ; Called automatically by the loader program logic.
        ; Selects MODE 7, which gives MODE 6 on the Electron as it has no teletext mode.
        %asm {{
            lda  #7
            jmp  acorn.mode
        }}
    }

    asmsub  init_system_phase2()  {
        %asm {{
            cld
            clc
            clv
            rts
        }}
    }

    asmsub  cleanup_at_exit() {
        ; executed when the main subroutine does rts
        %asm {{
            lda  _exitcarry
            lsr  a
            lda  _exitcode
            ldx  _exitcodeX
            ldy  _exitcodeY
            rts

            .section BSS
_exitcarry  .byte ?
_exitcode   .byte ?
_exitcodeX  .byte ?
_exitcodeY  .byte ?
            .send BSS

            ; !notreached!
        }}
    }
}
