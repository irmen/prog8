strings {
    %option merge, no_symbol_prefixing, ignore_unused

    inline sub isdigit(ubyte char) -> bool {
        return char >= '0' and char <= '9'
    }

    sub isxdigit(ubyte char) -> bool {
        return (char >= '0' and char <= '9') or (char >= 'a' and char <= 'f') or (char >= 'A' and char <= 'F')
    }

    sub lowerchar(ubyte char) -> ubyte {
        if char >= 'A' and char <= 'Z'
            return char + 32
        return char
    }

    sub upperchar(ubyte char) -> ubyte {
        if char >= 'a' and char <= 'z'
            return char - 32
        return char
    }

    alias lowerchar_iso = strings.lowerchar
    alias upperchar_iso = strings.upperchar


    asmsub length(str string @A0) -> ubyte @D0 {
        ; Returns the number of bytes in the string up to the first 0-terminator.
        %asm {{
            moveq    #0,d0
            bra.s    .enter
.loop:
            addq.w   #1,d0
.enter:
            tst.b    (a0)+
            bne      .loop
            rts
        }}
    }

    asmsub compare(str st1 @D0, str st2 @D1) -> byte @D0 {
        ; Compares two strings for sorting, case-sensitively.
        ; Returns -1 (255 as byte), 0 or 1.
        ; Delegates to prog8_lib.strcmp (the canonical, always-available implementation).
        %asm {{
            jmp  prog8_lib.strcmp
        }}
    }

    asmsub hash(str string @D0) -> ubyte @D0 {
        ; 8-bit hashing function.
        ; hashcode = 179;  for each byte: ROL(hashcode) XOR byte
        %asm {{
            movea.l  d0,a0
            move.b   #179,d0
            moveq    #0,d1
            move.w   d1,ccr          ; clear flags (X=0 for roxl)
            bra      .enter
.loop:
            roxl.b   #1,d0
            eor.b    d1,d0
.enter:
            move.b   (a0)+,d1
            bne      .loop
            rts
        }}
    }

    asmsub copy(str source @D0, str target @D1) -> ubyte @D0 {
        ; Copy a string to another, overwriting that one.
        ; Returns the length of the string that was copied.
        %asm {{
            move.l   d2,-(sp)
            movea.l  d0,a0
            movea.l  d1,a1
            moveq    #0,d0
.loop:
            move.b   (a0)+,d2
            move.b   d2,(a1)+
            beq      .done
            addq.l   #1,d0
            bra.s    .loop
.done:
            move.l   (sp)+,d2
            rts
        }}
    }

    asmsub ncopy(str source @D0, str target @D1, ubyte maxlength @D2) -> ubyte @D0 {
        ; Copy a string to another, overwriting that one, but limited to the given length.
        ; Always null-terminates the result.
        ; Returns the length of the string that was copied.
        %asm {{
            move.l   d2,-(sp)
            movea.l  d0,a0
            movea.l  d1,a1
            moveq    #0,d0
            tst.b    d2
            beq      .zero
.loop:
            move.b   (a0)+,d1
            move.b   d1,(a1)+
            beq      .done
            addq.l   #1,d0
            subq.b   #1,d2
            bne      .loop
            ; maxlength bytes reached - null-terminate
            clr.b    (a1)
            move.l   (sp)+,d2
            rts
.zero:
            clr.b    (a1)
.done:
            move.l   (sp)+,d2
            rts
        }}
    }

    inline sub isupper(ubyte character) -> bool {
        return character >= 'A' and character <= 'Z'
    }

    inline sub islower(ubyte character) -> bool {
        return character >= 'a' and character <= 'z'
    }

    sub isletter(ubyte character) -> bool {
        return islower(character) or isupper(character)
    }

    inline sub isspace(ubyte character) -> bool {
        return character in [32, 13, 9, 10, 160]
    }

    inline sub isprint(ubyte character) -> bool {
        return (character >= 32 and character <= 127) or character >= 160
    }

    asmsub lower(str st @A0) -> ubyte @D0 {
        %asm {{
            moveq   #0,d0
.loop:
            move.b  (a0,d0.w),d1
            beq     .done
            cmp.b   #'A',d1
            bcs     .skip
            cmp.b   #'Z'+1,d1
            bcc     .skip
            add.b   #32,d1
            move.b  d1,(a0,d0.w)
.skip:
            addq.l  #1,d0
            bra     .loop
.done:
            rts
        }}
    }

    asmsub upper(str st @A0) -> ubyte @D0 {
        %asm {{
            moveq   #0,d0
.loop:
            move.b  (a0,d0.w),d1
            beq     .done
            cmp.b   #'a',d1
            bcs     .skip
            cmp.b   #'z'+1,d1
            bcc     .skip
            sub.b   #32,d1
            move.b  d1,(a0,d0.w)
.skip:
            addq.l  #1,d0
            bra     .loop
.done:
            rts
        }}
    }

    alias lower_iso = strings.lower
    alias upper_iso = strings.upper

    asmsub find(str st @A0, ubyte character @D2) -> ubyte @D0, bool @D1 {
        %asm {{
            moveq   #0,d0
            moveq   #0,d1
.loop:
            move.b  (a0,d0.w),d1
            beq     .notfound
            cmp.b   d2,d1
            beq     .found
            moveq   #0,d1
            addq.l  #1,d0
            bra     .loop
.found:
            moveq   #1,d1
            rts
.notfound:
            moveq   #-1,d0
            moveq   #0,d1
            rts
        }}
    }

    ; d0 must start 0; ensure: caller relies on d0=0? asmsub entry d0 may be garbage. Reset.
    ; Fix: reset d0 at entry.
    ; (handled below by overriding? can't have two. Instead adjust above impossible.) 

    asmsub find_eol(str st @A0) -> ubyte @D0, bool @D1 {
        %asm {{
            moveq   #0,d0
            moveq   #0,d1
.loop:
            move.b  (a0,d0.w),d1
            beq     .notfound
            cmp.b   #13,d1
            beq     .found
            cmp.b   #10,d1
            beq     .found
            moveq   #0,d1
            addq.l  #1,d0
            bra     .loop
.found:
            moveq   #1,d1
            rts
.notfound:
            moveq   #-1,d0
            moveq   #0,d1
            rts
        }}
    }

    asmsub rfind(str st @A0, ubyte character @D2) -> ubyte @D0, bool @D1 {
        %asm {{
            ; compute length
            move.l  a0,a1
            moveq   #0,d0
            moveq   #0,d1
.lenloop:
            tst.b   (a1,d0.w)
            beq     .len_done
            addq.l  #1,d0
            bra     .lenloop
.len_done:
            tst.l   d0
            beq     .notfound
            subq.l  #1,d0
.scan:
            move.b  (a0,d0.w),d1
            cmp.b   d2,d1
            beq     .found
            moveq   #0,d1
            tst.l   d0
            beq     .notfound
            subq.l  #1,d0
            bra     .scan
.found:
            moveq   #1,d1
            rts
.notfound:
            moveq   #-1,d0
            moveq   #0,d1
            rts
        }}
    }

    asmsub contains(str st @A0, ubyte character @D1) -> bool @D0 {
        %asm {{
.loop:
            move.b  (a0)+,d0
            beq     .notfound
            cmp.b   d1,d0
            bne     .loop
            moveq   #1,d0
            rts
.notfound:
            moveq   #0,d0
            rts
        }}
    }

    sub left(str source, ubyte slen, str target) {
        target[slen] = 0
        if slen == 0
            return
        ubyte ix
        for ix in 0 to slen-1 {
            target[ix] = source[ix]
        }
    }

    sub right(str source, ubyte slen, str target) {
        if slen == 0 {
            target[0] = 0
            return
        }
        ubyte offset = length(source) - slen
        ubyte ix
        for ix in 0 to slen-1 {
            target[ix] = source[ix + offset]
        }
        target[slen] = 0
    }

    sub slice(str source, ubyte start, ubyte slen, str target) {
        if slen == 0 {
            target[0] = 0
            return
        }
        ubyte ix
        for ix in 0 to slen-1 {
            target[ix] = source[ix + start]
        }
        target[slen] = 0
    }

    sub append(str target, str suffix) -> ubyte {
        ubyte tlen = length(target)
        return copy(suffix, target + tlen) + tlen
    }

    sub nappend(str target, str suffix, ubyte maxlength) -> ubyte {
        ubyte tlen = length(target)
        if maxlength < tlen
            return tlen
        maxlength -= tlen
        return ncopy(suffix, target + tlen, maxlength) + tlen
    }

    sub compare_nocase(str st1, str st2) -> byte {
        ubyte ix = 0
        repeat {
            ubyte c1 = lowerchar(st1[ix])
            ubyte c2 = lowerchar(st2[ix])
            if c1 == 0 and c2 == 0
                return 0
            if c1 < c2
                return -1
            if c1 > c2
                return 1
            ix++
        }
    }

    alias compare_nocase_iso = strings.compare_nocase

    sub findstr(str haystack, str needle) -> ubyte {
        ubyte haystack_len = length(haystack)
        ubyte needle_len = length(needle)
        if needle_len == 0 {
            sys.set_carry()
            return 0
        }
        if needle_len <= haystack_len {
            ubyte idx = 0
            ubyte limit = haystack_len - needle_len + 1
            repeat limit {
                if startswith(haystack + idx, needle) {
                    sys.set_carry()
                    return idx
                }
                idx++
            }
        }
        sys.clear_carry()
        return 255
    }

    sub startswith(str st, str prefix) -> bool {
        ubyte prefix_len = length(prefix)
        if prefix_len > length(st)
            return false
        push(st[prefix_len])
        st[prefix_len] = 0
        bool result = compare(st, prefix) == 0
        st[prefix_len] = pop()
        return result
    }

    sub endswith(str st, str suffix) -> bool {
        ubyte suffix_len = length(suffix)
        ubyte str_len = length(st)
        if suffix_len > str_len
            return false
        return compare(st + str_len - suffix_len, suffix) == 0
    }

    sub split(str s, ^^uword parts, ubyte maxparts) -> ubyte {
        if s == 0 or s[0] == 0
            return 0
        ubyte index = 0
        ubyte numparts = 0
        while numparts < maxparts {
            while s[index] != 0 and (strings.isspace(s[index]) or not strings.isprint(s[index]))
                index++
            if s[index] == 0
                break
            parts^^ = s + index
            numparts++
            parts++
            while s[index] != 0 and not strings.isspace(s[index])
                index++
            if s[index] == 0
                break
            if numparts < maxparts
                s[index] = 0
            index++
        }
        if numparts > 0 {
            parts--
            strings.strip(parts^^)
        }
        return numparts
    }

    sub strip(str s) {
        rstrip(s)
        lstrip(s)
    }

    sub rstrip(str s) {
        ubyte n = length(s)
        while n > 0 {
            ubyte c = s[n - 1]
            if isprint(c) and not isspace(c)
                break
            n--
        }
        s[n] = 0
    }

    sub lstrip(str s) {
        ^^ubyte result = lstripped(s)
        if result != s
            void copy(result, s)
    }

    sub trim(str s) {
        rtrim(s)
        ltrim(s)
    }

    sub rtrim(str s) {
        ubyte n = length(s)
        while n > 0 {
            if not isspace(s[n - 1])
                break
            n--
        }
        s[n] = 0
    }

    sub ltrim(str s) {
        ^^ubyte result = ltrimmed(s)
        if result != s
            void copy(result, s)
    }

    sub lstripped(str s) -> str {
        if s[0] == 0
            return s
        ubyte ix = 255
        ubyte c
        do {
            ix++
            c = s[ix]
        } until c == 0 or (isprint(c) and not isspace(c))
        return s + ix
    }

    sub ltrimmed(str s) -> str {
        if s[0] == 0
            return s
        ubyte ix = 255
        ubyte c
        do {
            ix++
            c = s[ix]
        } until not isspace(c)
        return s + ix
    }

    ^^ubyte last_token_source

    sub next_token(str source, str delimiters) -> str {
        if source == 0
            source = last_token_source
        else
            last_token_source = source

        ^^ubyte scan = last_token_source
        ^^ubyte dptr

        while scan^^ != 0 {
            dptr = delimiters
            while dptr^^ != 0 {
                if scan^^ == dptr^^
                    break
                dptr += 1
            }
            if dptr^^ == 0
                break
            scan += 1
        }
        last_token_source = scan
        if scan^^ == 0
            return 0

        source = scan
        while scan^^ != 0 {
            dptr = delimiters
            while dptr^^ != 0 {
                if scan^^ == dptr^^ {
                    scan^^ = 0
                    last_token_source = scan + 1
                    return source
                }
                dptr += 1
            }
            scan += 1
        }
        last_token_source = scan
        return source
    }

    sub pattern_match(str string, str pattern) -> bool {
        if pattern[0] == 0
            return string[0] == 0
        if pattern[0] == '*' {
            if pattern_match(string, pattern + 1)
                return true
            if string[0] != 0 and pattern_match(string + 1, pattern)
                return true
            return false
        }
        if string[0] == 0
            return false
        if pattern[0] == '?' or pattern[0] == string[0]
            return pattern_match(string + 1, pattern + 1)
        return false
    }

    sub pattern_match_nocase(str string, str lowercase_pattern, bool iso) -> bool {
        if lowercase_pattern[0] == 0
            return string[0] == 0
        if lowercase_pattern[0] == '*' {
            if pattern_match_nocase(string, lowercase_pattern + 1, iso)
                return true
            if string[0] != 0 and pattern_match_nocase(string + 1, lowercase_pattern, iso)
                return true
            return false
        }
        if string[0] == 0
            return false
        ubyte sc = string[0]
        ubyte pc = lowercase_pattern[0]
        if iso {
            sc = lowerchar_iso(sc)
            pc = lowerchar_iso(pc)
        } else {
            sc = lowerchar(sc)
            pc = lowerchar(pc)
        }
        if pc == '?' or pc == sc
            return pattern_match_nocase(string + 1, lowercase_pattern + 1, iso)
        return false
    }
}
