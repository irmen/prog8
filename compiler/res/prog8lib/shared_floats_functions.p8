
sys {
    %option merge, ignore_unused       ; add some constants to sys

    const float  MAX_FLOAT = 1.7014118345e+38         ; bytes: 255,127,255,255,255
    const float  MIN_FLOAT = -1.7014118345e+38        ; bytes: 255,255,255,255,255
}

txt {
    %option merge, ignore_unused       ; add function to txt

    alias print_f = floats.print
}

math {
    %option merge, ignore_unused       ; add functions to math

    alias lerpf = floats.lerp
    alias lerpf_fast = floats.lerp_fast
    alias interpolatef = floats.interpolate
}

floats {
    ; the floating point functions shared across compiler targets
    %option merge, no_symbol_prefixing, ignore_unused

    const float  π         = 3.141592653589793
    const float  PI        = π
    const float  TWOPI     = 2*π
    const float  E         = 2.718281828459045
    const float  EPSILON   = 2.938735878e-39          ; bytes: 1,0,0,0,0


asmsub print(float value @FAC1) clobbers(A,X,Y) {
	; ---- prints the floating point value (without a newline). No leading space (unlike BASIC)!
	%asm {{
	    jsr  tostr
		ldy  #0
-		lda  (P8ZP_SCRATCH_W1),y
		beq  +
		jsr  cbm.CHROUT
		iny
		bne  -
+		rts
	}}
}

asmsub tostr(float value @FAC1) clobbers(X) -> str @AY {
    ; ---- converts the floating point value to a string. No leading space!
    %asm {{
        jsr  FOUT
		sta  P8ZP_SCRATCH_W1
		sty  P8ZP_SCRATCH_W1+1
		ldy  #0
		lda  (P8ZP_SCRATCH_W1),y
		cmp  #' '
		bne  +
		inc  P8ZP_SCRATCH_W1
		bne  +
		inc  P8ZP_SCRATCH_W1+1
+		lda  P8ZP_SCRATCH_W1
		ldy  P8ZP_SCRATCH_W1+1
		rts
    }}
}

inline asmsub pow(float base @FAC2, float power @FAC1) -> float @FAC1 {
    %asm{{
        jsr floats.FPWRT
    }}
}

inline asmsub sin(float angle @FAC1) -> float @FAC1 {
    %asm {{
        jsr  floats.SIN
    }}
}

inline asmsub cos(float angle @FAC1) -> float @FAC1 {
    %asm {{
        jsr  floats.COS
    }}
}

inline asmsub tan(float value @FAC1) -> float @FAC1 {
    %asm {{
        jsr  floats.TAN
    }}
}

inline asmsub atan(float value @FAC1) -> float @FAC1 {
    %asm {{
        jsr  floats.ATN
    }}
}

; two-argument arctangent that returns an angle in the correct quadrant
; for the signs of x and y, normalized to the range [0, 2π]
sub atan2(float y, float x) -> float {
    float atn
    if x == 0 {
        atn = π/2
        if y == 0 return 0
        if y < 0 {
            atn += π
        }
    } else {
        atn = atan(y / x)
    }
    if x < 0 atn += π
    if atn < 0 atn += 2*π
    return atn
}

; reciprocal functions
sub secant(float value) -> float { return 1.0 / cos(value) }
sub csc(float value)    -> float { return 1.0 / sin(value) }
sub cot(float value)    -> float { return 1.0 / tan(value) }

inline asmsub ln(float value @FAC1) -> float @FAC1 {
    %asm {{
        jsr  floats.LOG
    }}
}

asmsub log2(float value @FAC1) -> float @FAC1 {
    %asm {{
        jsr  LOG
        jsr  MOVEF
        lda  #<FL_LOG2_const
        ldy  #>FL_LOG2_const
        jsr  MOVFM
        jmp  FDIVT

FL_LOG2_const	.byte  $80, $31, $72, $17, $f8	; log(2)
        ; !notreached!
    }}
}

asmsub rad(float angle @FAC1) -> float @FAC1 {
    ; -- convert degrees to radians (d * pi / 180)
    %asm {{
        lda  #<_pi_div_180
        ldy  #>_pi_div_180
        jmp  FMULT
_pi_div_180	.byte 123, 14, 250, 53, 18		; pi / 180
        ; !notreached!
    }}
}

asmsub deg(float angle @FAC1) -> float @FAC1 {
    ; -- convert radians to degrees (d * 180 / pi)
    %asm {{
        lda  #<_one_over_pi_div_180
        ldy  #>_one_over_pi_div_180
        jmp  FMULT
_one_over_pi_div_180	.byte 134, 101, 46, 224, 211		; 180 / pi
        ; !notreached!
    }}
}

inline asmsub round(float value @FAC1) -> float @FAC1 {
    %asm {{
        jsr  floats.FADDH
        jsr  floats.INT
    }}
}

inline asmsub floor(float value @FAC1) -> float @FAC1 {
    %asm {{
        jsr  floats.INT
    }}
}

asmsub ceil(float value @FAC1) -> float @FAC1 {
    ; -- ceil: tr = int(f); if tr==f -> return  else return tr+1
    %asm {{
        ldx  #<fmath_float1
        ldy  #>fmath_float1
        jsr  MOVMF
        jsr  INT
        lda  #<fmath_float1
        ldy  #>fmath_float1
        jsr  FCOMP
        cmp  #0
        beq  +
        lda  #<FL_ONE_const
        ldy  #>FL_ONE_const
        jsr  FADD
+       rts
    }}
}

asmsub rndseed(float seed @FAC1) {
    ; make sure fp seed is always negative (or zero)
    %asm {{
        jsr  SIGN
        cmp  #0
        beq  +
        bmi  +
        jsr  NEGOP
+       lda  #-1
        jmp  floats.RND
    }}
}


sub minf(float f1, float f2) -> float {
    %asm {{
        lda  #<f1
        ldy  #>f1
        jsr  MOVFM
        lda  #<f2
        ldy  #>f2
        jsr  FCOMP
        bmi  +
        lda  #<f2
        ldy  #>f2
        jmp  MOVFM
+       rts
    }}
}


sub maxf(float f1, float f2) -> float {
    %asm {{
        lda  #<f1
        ldy  #>f1
        jsr  MOVFM
        lda  #<f2
        ldy  #>f2
        jsr  FCOMP
        bpl  +
        lda  #<f2
        ldy  #>f2
        jmp  MOVFM
+       rts
    }}
}


sub clampf(float value, float minimum, float maximum) -> float {
    %asm {{
        lda  #<value
        ldy  #>value
        jsr  MOVFM
        lda  #<maximum
        ldy  #>maximum
        jsr  FCOMP
        cmp  #1
        beq  _return_max
        lda  #<minimum
        ldy  #>minimum
        jsr  FCOMP
        cmp  #255
        beq  _return_min
        rts
_return_max
        lda  #<maximum
        ldy  #>maximum
        jmp  MOVFM
_return_min
        lda  #<minimum
        ldy  #>minimum
        jmp  MOVFM
    }}
}

sub mod(float value, float divisor) -> float {
    %asm {{
        ; FAC = divisor
        lda  #<divisor
        ldy  #>divisor
        jsr  MOVFM

        ; FDIV mem: FAC = mem / FAC = value / divisor
        lda  #<value
        ldy  #>value
        jsr  FDIV

        ; INT: FAC = floor(value / divisor)
        jsr  INT

        ; FMULT mem: FAC *= divisor
        lda  #<divisor
        ldy  #>divisor
        jsr  FMULT

        ; FSUB mem: FAC = mem - FAC = value - product
        lda  #<value
        ldy  #>value
        jsr  FSUB

        rts
    }}
}

sub lerp(float v0, float v1, float t) -> float {
    ; Linear interpolation (LERP)
    ; Precise method, which guarantees v = v1 when t = 1.
    ; returns an interpolation between two inputs (v0, v1) for a parameter t in the closed unit interval [0, 1]
    return (1 - t) * v0 + t * v1
}

sub lerp_fast(float v0, float v1, float t) -> float {
    ; Linear interpolation (LERP)
    ; Imprecise (but slightly faster) method, which does not guarantee v = v1 when t = 1
    ; returns an interpolation between two inputs (v0, v1) for a parameter t in the closed unit interval [0, 1]
    return v0 + t * (v1 - v0)
}

sub interpolate(float v, float inputMin, float inputMax, float outputMin, float outputMax) -> float {
    ; Interpolate a value v in interval [inputMin, inputMax] to output interval [outputMin, outputMax]
    if outputMin==outputMax
        return outputMin
    v = (v - inputMin) / (inputMax - inputMin)
    return v * (outputMax - outputMin) + outputMin
}

    asmsub internal_long_AY_to_FAC() {
        ; Used by the compiler to cast a long to a float in FAC
        ; convert the long pointed to by AY into a float and store it in FAC
        %asm {{
            sta  cx16.r1L
            sty  cx16.r1H
            lda  #<floats_temp_var
            ldy  #>floats_temp_var
            jsr  internal_long_R1_to_float_AY
            lda  #<floats_temp_var
            ldy  #>floats_temp_var
            jmp  MOVFM
        }}
    }

    private sub internal_long_R1_to_float_AY() {
        ; Used by the compiler to cast a long to a float variable:
        ; make the float pointed to by AY equal to the long pointed to by R1  (as float)
        %asm {{
            sta  cx16.r0L
            sty  cx16.r0H
        }}

        long value = peekl(cx16.r1)
        ^^ubyte @zp vptr = &value

        if value==0 {
            sys.memset(cx16.r0, sizeof(float), 0)
            return
        }

        ; Determine the sign and work with the absolute value
        bool is_negative = value < 0
        if is_negative
            value = -value

        ; Calculate the exponent by finding the highest set bit
        ubyte highest_bit_pos = internal_get_vptr_highest_bit_pos(vptr)
        ; For the normalized mantissa, the highest bit is an implicit 1 followed by the rest
        ; So we shift the absolute value to get the proper mantissa representation
        value <<= 31 - highest_bit_pos

        ; Store the exponent
        cx16.r0[0] = highest_bit_pos + 129

        ; Store the mantissa with the sign bit
        cx16.r0[1] = vptr[3] & $7f
        if is_negative
            cx16.r0[1] |= $80
        cx16.r0[2] = vptr[2]
        cx16.r0[3] = vptr[1]
        cx16.r0[4] = vptr[0]
        return
    }

    private sub internal_get_vptr_highest_bit_pos(^^ubyte vptr) -> ubyte {
        ; note: separate subroutine not nested in internal_long_R1_to_float_AY so that 64tass can optimize it out if not used
        if vptr[3]==0
            if vptr[2]==0
                if vptr[1]==0
                    if vptr[0]==0 return 0
                    else return highest_bit_in_byte(vptr[0])
                else return 8+highest_bit_in_byte(vptr[1])
            else return 16+highest_bit_in_byte(vptr[2])
        else return 24+highest_bit_in_byte(vptr[3])
    }

    private asmsub highest_bit_in_byte(ubyte value @A) -> ubyte @Y {
        ; note: separate subroutine not nested in internal_get_vptr_highest_bit_pos so that 64tass can optimize it out if not used
        %asm {{
            ldy  #0
-           lsr  a
            beq  +
            iny
            bne  -
+           rts
        }}
    }

    private const ubyte MAX_DIGITS = 9      ; MFLPT5 holds 9 significant digits exactly (integers below 2^32)
    private const ubyte NO_DIGIT = 255

    ; powers of ten by binary exponent: 10^1, 10^2, 10^4, 10^8, 10^16, 10^32
    private float[6] pow10_table = [10.0, 100.0, 10000.0, 1.0e8, 1.0e16, 1.0e32]

    sub parse(str value) -> float {
        ; -- Parse a string value of a number to float, using the FP math entries only.
        ;    Keeps 9 significant digits (the rest only moves the decimal point), overflow saturates
        ;    to +-MAX_FLOAT and underflow gives 0.0. Spaces are skipped, and parsing stops at the first
        ;    other invalid character (so "12a34" gives 12.0).
        float mantissa
        word decimal_exp     ; tracks decimal point position
        ubyte digits         ; significant digits accumulated in mantissa, at most MAX_DIGITS
        ubyte round_digit    ; first digit dropped by the MAX_DIGITS cap
        ubyte ch
        bool negative

        mantissa = 0.0
        decimal_exp = 0
        digits = 0
        round_digit = NO_DIGIT

        ; 1-2. Combined: Skip whitespace, parse sign
        repeat {
            when @(value) {
                0 -> return 0.0  ; empty string
                '-' -> negative=true
                '+', ' ' -> { /* skip */ }
                else -> break
            }
            value++
        }

        ; Skip leading zeros
        while @(value) == '0' {
            value++
        }

        ; 3-5. Combined: Parse integer part, decimal part, and explicit exponent
        repeat {
            ch = @(value)
            if is_digit(ch) {
                if digits < MAX_DIGITS {
                    add_digit(ch)
                    digits++
                } else {
                    decimal_exp++
                    if round_digit == NO_DIGIT
                        round_digit = ch - '0'
                }
            } else if ch == '.' {
                value++
                ; Handle leading zeros after decimal (only when mantissa is still 0)
                if mantissa == 0 {
                    while @(value) == '0' {
                        decimal_exp--
                        value++
                    }
                }
                ; Read decimal digits
                repeat {
                    ch = @(value)
                    if is_digit(ch) {
                        if digits < MAX_DIGITS {
                            add_digit(ch)
                            digits++
                            decimal_exp--
                        } else if round_digit == NO_DIGIT {
                            round_digit = ch - '0'
                        }
                    } else {
                        break
                    }
                    value++
                }
                continue  ; Continue main loop
            } else if ch == 'e' or ch == 'E' {
                ; Handle explicit exponent (saturates at 9999, which is out of range either way)
                value++
                bool exp_neg = false
                word exp_val = 0
                repeat {
                    ch = @(value)
                    when ch {
                        0 -> break
                        '+', ' ' -> { /* skip */ }
                        '-' -> exp_neg=true
                        else -> {
                            if is_digit(ch) {
                                if exp_val < 1000 {
                                    exp_val *= 10
                                    exp_val += ch - '0'
                                }
                            } else {
                                break
                            }
                        }
                    }
                    value++
                }
                if exp_neg
                    decimal_exp -= exp_val
                else
                    decimal_exp += exp_val
                break  ; Done parsing
            } else if ch != ' ' {
                break  ; Invalid character
            }
            value++
        }

        ; 6. Handle zero
        if mantissa == 0
            return 0.0

        if round_digit != NO_DIGIT and round_digit >= 5
            mantissa += 1.0

        ; value < 10^magnitude, and the MFLPT5 range is about 2.9e-39 .. 1.7e38
        word magnitude = decimal_exp + digits
        if magnitude > 39
            mantissa = sys.MAX_FLOAT
        else if magnitude <= -39
            return 0.0
        else if magnitude >= 38 {
            ; MUL10, not FMULT: the ROM's FMULT raises overflow on in-range products
            mantissa = pow10_scale(mantissa, decimal_exp - 1)
            if mantissa > 1.7014118345e37
                mantissa = sys.MAX_FLOAT
            else
                mul10_var(&mantissa)
        } else if decimal_exp != 0
            mantissa = pow10_scale(mantissa, decimal_exp)

        if negative
            mantissa = -mantissa

        return mantissa

        inline sub is_digit(ubyte c) -> bool {
            return c >= '0' and c <= '9'
        }

        sub pow10_scale(float x, word exponent) -> float {
            ; x * 10^exponent, one multiply or divide per set bit of |exponent| (at most 6)
            uword bits = abs(exponent) as uword
            ubyte i = 0
            while bits != 0 {
                if (bits & 1) != 0 {
                    if exponent < 0
                        x /= pow10_table[i]
                    else
                        x *= pow10_table[i]
                }
                bits >>= 1
                i++
            }
            return x
        }

        sub add_digit(ubyte digit) {
            mul10_var(&mantissa)
            mantissa += (digit - '0') as float
        }

        asmsub mul10_var(uword addr @AY) clobbers(A,X,Y) {
            ; fac1 = mantissa at addr * 10, stored back at addr
            %asm {{
                sta  P8ZP_SCRATCH_W1
                sty  P8ZP_SCRATCH_W1+1
                jsr  floats.MOVFM
                jsr  floats.MUL10
                ldx  P8ZP_SCRATCH_W1
                ldy  P8ZP_SCRATCH_W1+1
                jmp  floats.MOVMF
            }}
        }
    }
}
