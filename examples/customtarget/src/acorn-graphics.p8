%import textio
%import math
%zeropage basicsafe
%memtop $5800       ; start of the MODE 4 screen

; Line graphics through the MOS. Compatible with the BBC Micro and the Acorn Electron.

main {
    sub start() {
        acorn.mode(4)
        txt.print("Prog8 graphics")

        ubyte angle
        for angle in 0 to 252 step 4 {
            acorn.move(640, 480)
            acorn.draw(640 + (math.sin8(angle) as word) * 4, 480 + (math.cos8(angle) as word) * 3)
        }
        txt.plot(0, 30)
    }
}
