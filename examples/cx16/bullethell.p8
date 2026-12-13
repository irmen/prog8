%import textio
%import math
%import sprites
%import palette
%zeropage basicsafe
%encoding iso

; Bullet-hell pattern demo in the spirit of Ikaruga, using all 128
; VERA hardware sprites as bullets. (Sprite 0 included, so the mouse
; cursor is not available in this demo.)
;
; The bullets are sprayed by two "invisible cannons": there is no
; cannon sprite, the bullet streams simply emerge from two empty
; points on the screen that drift around slowly.
;   - white shade (light polarity): a cannon at the center-left fires
;     a wider 8-stream fan of bullets that fly off in straight lines
;     along the direction they were fired in. The cannon rotates
;     counter-clockwise (a quarter step per frame, so a bullet's
;     stream stays close to a straight line), so the fan sweeps
;     around while every bullet keeps its own straight trajectory.
;   - red shade (dark polarity): a cannon at the lower right fires an
;     8-stream fan that spreads out over roughly 90 degrees, and the
;     whole fan slowly rotates clockwise, spraying petals of bullets
;     in all directions.
;
; Bullets are simulated honestly: each one remembers the cannon
; position and direction it was fired with, then flies straight
; along that direction (no forces act on it afterwards), despawns
; at its maximum range and immediately respawns at the cannon with
; the cannon's current aim. The initial distances are staggered, and
; the simulation is warmed up for a few hundred frames before the
; first display, so both fans are already fully developed on the
; first frame.
;
; Distances are stored in half-pixel units. That keeps the
; dx*dist product below the signed 16-bit overflow limit
; (127 * 256 fits, 127 * 512 would wrap).
;
; Every bullet shares one 16x16 sprite bitmap in VRAM (uploaded once,
; only 128 bytes). The shade comes from the per-sprite palette offset:
; offset 1 is the light palette, offset 2 is the dark palette, and the
; sprite pixels select dark/main/highlight via indices 1, 2 and 3.
; Index 0 is transparent, so the bullets are round.
;
; Per frame, all positions are computed in RAM and then flushed to the
; VERA sprite registers with a single sprites.pos_batch() call instead
; of 128 individual sprites.pos() calls.

main {
    const ubyte NUM_BULLETS = 128        ; sprites 0..127
    const ubyte NUM_WHITE = 64           ; sprites 0..63, white cannon fan
    const word WHITE_RANGE = 128         ; white despawn range in half-pixels (~256px, 8 streams of 8, staggered every 32px)
    const ubyte WHITE_SPEED = 2          ; half-pixels per frame (= 4px/frame)
    const word RED_RANGE = 128           ; red despawn range in half-pixels (~256px, 8 streams of 8, staggered every 32px)
    const ubyte RED_SPEED = 2
    const ubyte BULLET_BANK = 1
    const uword BULLET_DATA = $2000      ; VRAM bank 1, well clear of the text layer and palette

    ; NOTE: bx/by must stay "split" word arrays (the default), pos_batch() requires that layout.
    word[NUM_BULLETS] bx
    word[NUM_BULLETS] by
    word[NUM_BULLETS] dist               ; distance travelled since firing
    word[NUM_BULLETS] sx                 ; cannon position at firing time (spawn origin)
    word[NUM_BULLETS] sy
    ubyte[NUM_BULLETS] ang               ; firing direction, 0..255 = full turn, 0 = right, 64 = down
    ubyte[NUM_BULLETS] spread            ; fixed fan offset per stream

    uword frame16 = 0                    ; drives cannon drift (16-bit, so phases stay continuous across wraps)
    ubyte red_rot = 0                    ; red fan rotation, 0..255 = full turn, clockwise
    ubyte white_rot = 0                  ; white fan rotation, counter-clockwise
    word cannon_wx = 205                 ; white cannon (invisible) position
    word cannon_wy = 225
    word cannon_rx = 465                 ; red cannon (invisible) position
    word cannon_ry = 300

    ; 16x16 bullet, 4 bits per pixel, 2 pixels per byte.
    ; pixel 0 = transparent, 1 = dark outline, 2 = main color, 3 = highlight
    ubyte[128] bullet = [
        $00, $00, $01, $11, $11, $10, $00, $00,
        $00, $01, $22, $22, $22, $21, $10, $00,
        $00, $12, $33, $32, $22, $22, $21, $00,
        $01, $23, $33, $32, $22, $22, $22, $10,
        $01, $23, $33, $22, $22, $22, $22, $10,
        $12, $33, $32, $22, $22, $22, $22, $21,
        $12, $22, $22, $22, $22, $22, $22, $21,
        $12, $22, $22, $22, $22, $22, $22, $21,
        $12, $22, $22, $22, $22, $22, $22, $21,
        $12, $22, $22, $22, $22, $22, $22, $21,
        $12, $22, $22, $22, $22, $22, $22, $21,
        $01, $22, $22, $22, $22, $22, $22, $10,
        $01, $22, $22, $22, $22, $22, $22, $10,
        $00, $12, $22, $22, $22, $22, $21, $00,
        $00, $01, $22, $22, $22, $21, $10, $00,
        $00, $00, $01, $11, $11, $10, $00, $00
    ]

    sub start() {
        copy_bullet_to_vram()
        setup_palettes()
        update_cannons()

        ubyte i
        ubyte stream
        word soff
        for i in 0 to NUM_WHITE-1 {
            sprites.init(i, BULLET_BANK, BULLET_DATA, sprites.SIZE_16, sprites.SIZE_16, sprites.COLORS_16, 1)
            stream = i >> 3                            ; 0..7
            dist[i] = ((i & 7) as word) * 16
            soff = (stream as word) * 12 - 42          ; white fan spread offsets: -42..+42 angle units
            spread[i] = soff as ubyte
            sx[i] = cannon_wx
            sy[i] = cannon_wy
            ang[i] = white_rot + spread[i]
        }
        for i in NUM_WHITE to NUM_BULLETS-1 {
            sprites.init(i, BULLET_BANK, BULLET_DATA, sprites.SIZE_16, sprites.SIZE_16, sprites.COLORS_16, 2)
            stream = (i - NUM_WHITE) >> 3              ; 0..7
            dist[i] = (((i - NUM_WHITE) & 7) as word) * 16
            soff = (stream as word) * 9 - 32           ; red fan spread offsets: -32..+31 angle units
            spread[i] = soff as ubyte
            sx[i] = cannon_rx
            sy[i] = cannon_ry
            ang[i] = red_rot + spread[i]
        }

;        repeat 220 {
;            update_cannons()
;            advance_bullets()
;        }

        compute_positions()
        sprites.pos_batch(0, NUM_BULLETS, &bx, &by)

        repeat {
            update_cannons()
            advance_bullets()
            compute_positions()
            sys.waitvsync()
            sprites.pos_batch(0, NUM_BULLETS, &bx, &by)
        }
    }

    sub update_cannons() {
        frame16++
        red_rot++
        if (frame16 & 3) == 0
            white_rot--
        ubyte sph = (frame16 >> 1) as ubyte
        cannon_wx = 205 + ((math.sin8(sph) as word * 12) >> 7)
        cannon_wy = 225 + ((math.cos8(sph) as word * 20) >> 7)
        cannon_rx = 465 + ((math.sin8(frame16 as ubyte) as word * 30) >> 7)
        cannon_ry = 300 + ((math.cos8(frame16 as ubyte) as word * 24) >> 7)
    }

    sub advance_bullets() {
        ubyte i
        for i in 0 to NUM_BULLETS-1 {
            if i < NUM_WHITE {
                dist[i] += WHITE_SPEED
                if dist[i] > WHITE_RANGE {
                    dist[i] -= WHITE_RANGE
                    sx[i] = cannon_wx
                    sy[i] = cannon_wy
                    ang[i] = white_rot + spread[i]
                }
            } else {
                dist[i] += RED_SPEED
                if dist[i] > RED_RANGE {
                    dist[i] -= RED_RANGE
                    sx[i] = cannon_rx
                    sy[i] = cannon_ry
                    ang[i] = red_rot + spread[i]
                }
            }
        }
    }

    sub compute_positions() {
        ubyte i
        for i in 0 to NUM_BULLETS-1 {
            word dx = math.cos8(ang[i])                ; keep the signed trig values in word vars
            word dy = math.sin8(ang[i])
            ; -4 keeps the 16x16 sprite's centre where the 8x8 sprite's centre was
            bx[i] = sx[i] + ((dx * dist[i]) >> 6) - 4
            by[i] = sy[i] + ((dy * dist[i]) >> 6) - 4
        }
    }

    sub copy_bullet_to_vram() {
        cx16.vaddr(BULLET_BANK, BULLET_DATA, 0, 1)
        ubyte i
        for i in 0 to len(bullet)-1
            cx16.VERA_DATA0 = bullet[i]
    }

    sub setup_palettes() {
        ; palette offset 1 = light shade (white polarity), color indices 17, 18, 19
        palette.set_color(17, $89a)
        palette.set_color(18, $def)
        palette.set_color(19, $fff)
        ; palette offset 2 = dark shade (red polarity), color indices 33, 34, 35
        palette.set_color(33, $600)
        palette.set_color(34, $e22)
        palette.set_color(35, $f99)
    }
}
