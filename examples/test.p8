%import textio

main {
    struct Lram { ^^bool lo_bool }
    Lram lram
    bool @shared b

    sub start() {
        b = false
        lram.lo_bool = &b
        blk2.set()
        txt.print_bool(b)
        txt.print("\n")
    }
}

blk2 {
    alias lo_bool = main.lram.lo_bool

    sub set() {
        lo_bool^^ = true
    }
}
