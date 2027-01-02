; Prog8 definitions for the Text I/O and Screen routines for the BBC Micro and the Acorn Electron.
; They use the MOS's VDU drivers, so they work in every screen mode and within the current text window size.
; Characters are plain ASCII. There is no color matrix, so there are no routines to read or change just the
; color of a character that is already on the screen (getclr, setclr, clear_screencolors).

%import syslib
%import conv

txt {

    %option no_symbol_prefixing, ignore_unused

extsub $FFE3 = chrout(ubyte character @ A)    ; this is OSASCI: '\n' gives a new line. Use acorn.OSWRCH for VDU codes with parameters.

sub clear_screen() {
    chrout(12)
}

sub cls() {
    chrout(12)
}

sub home() {
    chrout(30)
}

sub nl() {
    chrout('\n')
}

sub spc() {
    chrout(' ')
}

sub bell() {
    chrout(7)
}

sub color(ubyte txtcol) {
    ; ---- set the text color. These are the MOS's logical colors, not the Commodore ones.
    ;      In a two color mode: 0=black 1=white. No effect in MODE 7, print the teletext codes 129-135 there.
    acorn.OSWRCH(17)
    acorn.OSWRCH(txtcol)
}

sub color2(ubyte txtcol, ubyte bgcol) {
    color(txtcol)
    color(bgcol | 128)
}

sub lowercase() {
    ; no-op, both cases are always available
}

sub uppercase() {
    ; no-op, both cases are always available
}

sub cursor_on() {
    vdu_cursor(1)
}

sub cursor_off() {
    vdu_cursor(0)
}

sub vdu_cursor(ubyte state) {
    acorn.OSWRCH(23)
    acorn.OSWRCH(1)
    acorn.OSWRCH(state)
    repeat 7
        acorn.OSWRCH(0)
}

asmsub get_cursor() clobbers(A) -> ubyte @X, ubyte @Y {
    ; ---- get the cursor column in X and row in Y
    %asm {{
        lda  #134
        jmp  acorn.OSBYTE
    }}
}

asmsub get_column() clobbers(X,Y) -> ubyte @A {
    %asm {{
        jsr  get_cursor
        txa
        rts
    }}
}

asmsub get_row() clobbers(X,Y) -> ubyte @A {
    %asm {{
        jsr  get_cursor
        tya
        rts
    }}
}

asmsub plot(ubyte col @X, ubyte rownum @Y) clobbers(A) {
    ; ---- set the cursor position
    %asm {{
        lda  #31
        jsr  acorn.OSWRCH
        txa
        jsr  acorn.OSWRCH
        tya
        jmp  acorn.OSWRCH
    }}
}

asmsub column(ubyte col @A) clobbers(A,X,Y) {
    ; ---- set the cursor on the given column (starting with 0) on the current line
    %asm {{
        pha
        jsr  get_cursor
        pla
        tax
        jmp  plot
    }}
}

asmsub row(ubyte rownum @A) clobbers(A,X,Y) {
    ; ---- set the cursor on the given row (starting with 0), in the current column
    %asm {{
        pha
        jsr  get_cursor
        pla
        tay
        jmp  plot
    }}
}

asmsub size() clobbers(A) -> ubyte @X, ubyte @Y {
    ; -- returns the text screen (window) width in X and height in Y (number of columns and rows)
    %asm {{
        lda  #160               ; read VDU variables: 8=left 9=bottom 10=right 11=top of the text window
        ldx  #8
        jsr  acorn.OSBYTE
        stx  P8ZP_SCRATCH_B1
        sty  P8ZP_SCRATCH_REG
        lda  #160
        ldx  #10
        jsr  acorn.OSBYTE
        sty  P8ZP_SCRATCH_W1
        txa
        sec
        sbc  P8ZP_SCRATCH_B1
        tax
        inx
        lda  P8ZP_SCRATCH_REG
        sec
        sbc  P8ZP_SCRATCH_W1
        tay
        iny
        rts
    }}
}

asmsub width() clobbers(X,Y) -> ubyte @A {
    ; -- returns the text screen width (number of columns)
    %asm {{
        jsr  size
        txa
        rts
    }}
}

asmsub height() clobbers(X,Y) -> ubyte @A {
    ; -- returns the text screen height (number of rows)
    %asm {{
        jsr  size
        tya
        rts
    }}
}

sub setchr(ubyte col, ubyte rownum, ubyte character) {
    ; ---- put a character on the screen at the given position, the cursor stays where it is
    ;      Note: a character in the bottom right corner scrolls the screen, the MOS always does that.
    ubyte old_col
    ubyte old_row
    old_col, old_row = get_cursor()
    plot(col, rownum)
    acorn.OSWRCH(character)
    plot(old_col, old_row)
}

sub getchr(ubyte col, ubyte rownum) -> ubyte {
    ; ---- get the character on the screen at the given position (0 if it isn't recognised)
    ubyte old_col
    ubyte old_row
    old_col, old_row = get_cursor()
    plot(col, rownum)
    ubyte character = read_char()
    plot(old_col, old_row)
    return character
}

asmsub read_char() clobbers(X,Y) -> ubyte @A {
    ; ---- get the character under the cursor
    %asm {{
        lda  #135
        jsr  acorn.OSBYTE
        txa
        rts
    }}
}

sub setcc(ubyte col, ubyte rownum, ubyte character, ubyte charcolor) {
    ; ---- set char+color at the given position on the screen. This also changes the current text color.
    color(charcolor)
    setchr(col, rownum, character)
}

sub fill_screen(ubyte character, ubyte txtcolor) {
    ; ---- fill the character screen with the given character and color. This also changes the current text color.
    color(txtcolor)
    clear_screenchars(character)
}

sub clear_screenchars(ubyte character) {
    ; ---- fill the character screen with the given character, in the current color
    ;      The bottom right corner stays empty, because a character there scrolls the screen.
    ubyte w
    ubyte h
    w, h = size()
    clear_screen()
    repeat h-1 {
        repeat w
            acorn.OSWRCH(character)
    }
    repeat w-1
        acorn.OSWRCH(character)
    home()
}

sub scroll_up() {
    ; ---- scroll the whole screen 1 character up, the bottom row becomes empty
    ubyte old_col
    ubyte old_row
    old_col, old_row = get_cursor()
    plot(0, height()-1)
    acorn.OSWRCH(10)
    plot(old_col, old_row)
}

sub scroll_down() {
    ; ---- scroll the whole screen 1 character down, the top row becomes empty
    ubyte old_col
    ubyte old_row
    old_col, old_row = get_cursor()
    home()
    acorn.OSWRCH(11)
    plot(old_col, old_row)
}

asmsub  print (str text @ AY) clobbers(A,Y)  {
    ; ---- print zero terminated string from A/Y
    ; note: the compiler contains an optimization that will replace
    ;       a call to this subroutine with a string argument of just one char,
    ;       by just one call to CHROUT of that single char.
    %asm {{
        sta  P8ZP_SCRATCH_W2
        sty  P8ZP_SCRATCH_W2+1
        ldy  #0
-        lda  (P8ZP_SCRATCH_W2),y
        beq  +
        jsr  chrout
        iny
        bne  -
+        rts
    }}
}

asmsub  print_ub0  (ubyte value @ A) clobbers(A,X,Y)  {
    ; ---- print the ubyte in A in decimal form, with left padding 0s (3 positions total)
    %asm {{
        jsr  conv.internal_ubyte2decimal
        pha
        tya
        jsr  chrout
        txa
        jsr  chrout
        pla
        jmp  chrout
    }}
}

asmsub  print_ub  (ubyte value @ A) clobbers(A,X,Y)  {
    ; ---- print the ubyte in A in decimal form, without left padding 0s
    %asm {{
        jsr  conv.internal_ubyte2decimal
_print_byte_digits
        pha
        cpy  #'0'
        beq  +
        tya
        jsr  chrout
        txa
        jsr  chrout
        jmp  _ones
+       cpx  #'0'
        beq  _ones
        txa
        jsr  chrout
_ones   pla
        jmp  chrout
    }}
}

asmsub  print_b  (byte value @ A) clobbers(A,X,Y)  {
    ; ---- print the byte in A in decimal form, without left padding 0s
    %asm {{
        pha
        cmp  #0
        bpl  +
        lda  #'-'
        jsr  chrout
+        pla
        jsr  conv.internal_byte2decimal
        jmp  print_ub._print_byte_digits
    }}
}

asmsub  print_ubhex  (ubyte value @ A, bool prefix @ Pc) clobbers(A,X,Y)  {
    ; ---- print the ubyte in A in hex form (if Carry is set, a radix prefix '$' is printed as well)
    %asm {{
        bcc  +
        pha
        lda  #'$'
        jsr  chrout
        pla
+        jsr  conv.internal_ubyte2hex
        jsr  chrout
        tya
        jmp  chrout
    }}
}

asmsub  print_ubbin  (ubyte value @ A, bool prefix @ Pc) clobbers(A,X,Y)  {
    ; ---- print the ubyte in A in binary form (if Carry is set, a radix prefix '%' is printed as well)
    %asm {{
        sta  P8ZP_SCRATCH_B1
        bcc  +
        lda  #'%'
        jsr  chrout
+        ldy  #8
-        lda  #'0'
        asl  P8ZP_SCRATCH_B1
        bcc  +
        lda  #'1'
+        jsr  chrout
        dey
        bne  -
        rts
    }}
}

asmsub  print_uwbin  (uword value @ AY, bool prefix @ Pc) clobbers(A,X,Y)  {
    ; ---- print the uword in A/Y in binary form (if Carry is set, a radix prefix '%' is printed as well)
    %asm {{
        pha
        tya
        jsr  print_ubbin
        pla
        clc
        jmp  print_ubbin
    }}
}

asmsub  print_uwhex  (uword value @ AY, bool prefix @ Pc) clobbers(A,X,Y)  {
    ; ---- print the uword in A/Y in hexadecimal form (4 digits)
    ;      (if Carry is set, a radix prefix '$' is printed as well)
    %asm {{
        pha
        tya
        jsr  print_ubhex
        pla
        clc
        jmp  print_ubhex
    }}
}

asmsub  print_uw0  (uword value @ AY) clobbers(A,X,Y)  {
    ; ---- print the uword in A/Y in decimal form, with left padding 0s (5 positions total)
    %asm {{
        jsr  conv.internal_uword2decimal
        ldy  #0
-        lda  conv.internal_uword2decimal.decTenThousands,y
        beq  +
        jsr  chrout
        iny
        bne  -
+        rts
    }}
}

asmsub  print_uw  (uword value @ AY) clobbers(A,X,Y)  {
    ; ---- print the uword in A/Y in decimal form, without left padding 0s
    %asm {{
        jsr  conv.internal_uword2decimal
        ldy  #0
-        lda  conv.internal_uword2decimal.decTenThousands,y
        beq  _allzero
        cmp  #'0'
        bne  _gotdigit
        iny
        bne  -

_gotdigit
        jsr  chrout
        iny
        lda  conv.internal_uword2decimal.decTenThousands,y
        bne  _gotdigit
        rts
_allzero
        lda  #'0'
        jmp  chrout
    }}
}

asmsub  print_w  (word value @ AY) clobbers(A,X,Y)  {
    ; ---- print the (signed) word in A/Y in decimal form, without left padding 0's
    %asm {{
        cpy  #0
        bpl  +
        pha
        lda  #'-'
        jsr  chrout
        tya
        eor  #255
        tay
        pla
        eor  #255
        clc
        adc  #1
        bcc  +
        iny
+        jmp  print_uw
    }}
}

sub print_bool(bool value) {
    if value
        print("true")
    else
        print("false")
}

sub print_l(long value) {
    ; ---- print the (signed) long in decimal form, without left padding 0's
    print(conv.str_l(value))
}

sub print_ulhex(long value, bool prefix) {
    ; ---- print the long in hexadecimal form (8 digits)
    print_uwhex(msw(value), prefix)
    print_uwhex(lsw(value), false)
}

asmsub input_chars(^^ubyte buffer @ AY) clobbers(A,X) -> ubyte @ Y {
    ; ---- Input a string (max. 80 chars) from the keyboard, the buffer needs room for 81.
    ;      Returns length in Y. (string is terminated with a 0 byte as well). Escape gives an empty string.
    %asm {{
        sta  _block
        sta  P8ZP_SCRATCH_W2
        sty  _block+1
        sty  P8ZP_SCRATCH_W2+1
        lda  #80
        sta  _block+2
        lda  #32
        sta  _block+3
        lda  #126
        sta  _block+4
        lda  #0
        ldx  #<_block
        ldy  #>_block
        jsr  acorn.OSWORD
        bcc  +
        lda  #126               ; acknowledge Escape
        jsr  acorn.OSBYTE
        ldy  #0
+       lda  #0
        sta  (P8ZP_SCRATCH_W2),y
        rts

        .section BSS
_block  .fill 5
        .send BSS
        ; !notreached!
    }}
}

asmsub waitkey() clobbers(X,Y) -> ubyte @A {
    ; ---- wait for a key, Escape gives 27
    %asm {{
        jsr  acorn.OSRDCH
        bcc  +
        lda  #126               ; acknowledge Escape
        jsr  acorn.OSBYTE
        lda  #27
+       rts
    }}
}

}
