%import textio

; A direct struct instance (as opposed to a pointer to a struct) lives at a
; fixed address, so its fields are accessed with absolute addressing.
; These are the access forms that used to build a zero page pointer for
; every single field access instead: plain stores from a variable, and
; augmented assignments other than inc/dec.

main {
    struct Player {
        ubyte lives
        uword score
    }

    Player player
    ubyte bonus

    sub start() {
        bonus = 2
        player.lives = 3            ; constant store
        player.score = 1000
        player.lives -= 1           ; augmented with a small amount
        player.score += 250
        player.lives += bonus       ; augmented from a variable
        player.score += bonus

        txt.print("lives=")
        txt.print_ub(player.lives)
        txt.print(" score=")
        txt.print_uw(player.score)
        txt.nl()
    }
}
