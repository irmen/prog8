%import textio
%zeropage basicsafe

; Note: this program is compatible with the BBC Micro and the Acorn Electron.

main {
    sub start() {
        txt.print("Hello from Prog8 on the ")
        if acorn.is_electron()
            txt.print("Electron")
        else
            txt.print("BBC Micro")
        txt.print("!\n\nScreen size: ")
        txt.print_ub(txt.width())
        txt.chrout('x')
        txt.print_ub(txt.height())
        txt.print("\nProgram: ")
        txt.print_uwhex(sys.progstart(), true)
        txt.chrout('-')
        txt.print_uwhex(sys.progend(), true)

        txt.print("\n\nFirst prime numbers:\n")
        uword candidate
        for candidate in 2 to 200 {
            if is_prime(candidate) {
                txt.print_uw(candidate)
                txt.spc()
            }
        }
        txt.nl()
    }

    sub is_prime(uword n) -> bool {
        uword divisor = 2
        while divisor * divisor <= n {
            if n % divisor == 0
                return false
            divisor++
        }
        return true
    }
}
