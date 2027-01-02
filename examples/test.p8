%import textio
main {
    inline sub BIT(ubyte shift) -> uword {
        return 1 << shift
    }
    inline sub BIT2(ubyte shift) -> uword {
        return BIT(shift) + 1
    }
    const uword foo = BIT(3)
    const uword bar = BIT2(3)

    sub start() {
        txt.iso()
        txt.print_uw(foo)   ; 8
        txt.nl()
        txt.print_uw(bar)   ; 9
        txt.nl()
    }
}
