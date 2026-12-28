main {
    struct L { long x }
    L[2] @shared sal
    long @nozp @shared lv2
    &ubyte sink = $c000
    sub start() {
        lv2 = sal[0].x
        sink = lv2 as ubyte
    }
}
