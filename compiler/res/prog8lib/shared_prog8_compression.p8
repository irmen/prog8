; data compression routines implemented in plain Prog8, without machine code.
; Used by targets that don't have (or don't need) an assembly implementation.

compression {

    %option ignore_unused, merge


    sub encode_rle(^^ubyte data, uword size, ^^ubyte target, bool is_last_block) -> uword {
        ; -- Compress the given data block using ByteRun1 aka PackBits RLE encoding.
        ;    Returns the size of the compressed RLE data. Worst case result storage size needed = (size + (size+126) / 127) + 1.
        ;    is_last_block = usually true, but you can set it to false if you want to concatenate multiple
        ;                    compressed blocks (for instance if the source data is >64Kb)
        uword idx = 0
        uword literals_start = 0
        ubyte literals_length = 0
        ^^ubyte orig_target = target

        while idx < size {
            ; count the run of equal bytes that starts here, at most 128
            uword runlength = 1
            while runlength < 128 and idx+runlength < size and data[idx+runlength]==data[idx]
                runlength++

            if runlength > 1 {
                ; a replicate run
                if literals_length > 0 {
                    target = output_rle_literals(data, literals_start, literals_length, target)
                    literals_length = 0
                }
                @(target) = (257 - runlength) as ubyte       ; 1-runlength, e.g. -1 for 2 bytes
                target++
                @(target) = data[idx]
                target++
                idx += runlength
            } else {
                ; add more to the literals run
                if literals_length == 128 {
                    target = output_rle_literals(data, literals_start, literals_length, target)
                    literals_length = 0
                }
                if literals_length == 0
                    literals_start = idx
                literals_length++
                idx++
            }
        }

        if literals_length > 0
            target = output_rle_literals(data, literals_start, literals_length, target)

        if is_last_block {
            @(target) = 128
            target++
        }

        return (target - orig_target) as uword
    }


    private sub output_rle_literals(^^ubyte data, uword start, ubyte count, ^^ubyte target) -> ^^ubyte {
        ; writes a literal packet of 1..128 bytes, returns the updated target pointer
        @(target) = count - 1
        target++
        uword i
        for i in 0 to (count as uword)-1 {
            @(target) = data[start+i]
            target++
        }
        return target
    }

}
