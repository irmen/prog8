main {
    sub start() {
        &ubyte[256] area1 = $0444
        &ubyte[2222] area2 = $2222

        uword @shared idx = 99

        area1[10] = 99
        area2[10] = 99
        area2[888] = 88
        area1[idx] ++
        area2[idx]++
        area1[idx] =22
        area2[idx]=22

;        ubyte @shared idxb = 3
;
;        &ubyte[40][25] screen = $0400
;        screen[4][6] = 33
;        screen[idxb][idxb] = 44
    }
}
