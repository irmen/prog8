%import floats
%import textio
%import strings
%import emudbg
%zeropage basicsafe

main {
    sub start() {
        txt.lowercase()
        run_tests()
    }

    private const ubyte MAX_DIGITS = 9      ; MFLPT5 holds 9 significant digits exactly (integers below 2^32)
    private const ubyte NO_DIGIT = 255

    ; powers of ten by binary exponent: 10^1, 10^2, 10^4, 10^8, 10^16, 10^32
    private float[6] pow10_table = [10.0, 100.0, 10000.0, 1.0e8, 1.0e16, 1.0e32]

    private sub pow10_scale(float value, word exponent) -> float {
        ; value * 10^exponent, one multiply or divide per set bit of |exponent| (at most 6)
        uword bits = abs(exponent) as uword
        ubyte i = 0
        while bits != 0 {
            if (bits & 1) != 0 {
                if exponent < 0
                    value /= pow10_table[i]
                else
                    value *= pow10_table[i]
            }
            bits >>= 1
            i++
        }
        return value
    }

    sub parse(str stringptr) -> float {
        ; -- Parse string to MFLPT5 float. Uses 9 significant digits (the rest only moves the decimal point),
        ;    overflow saturates to +-MAX_FLOAT, underflow gives 0.0. Only the FP math entries are used:
        ;    no VAL_1, no BASIC zero page and no string heap.
        float mantissa
        word decimal_exp     ; tracks decimal point position
        ubyte digits         ; significant digits accumulated in mantissa, at most MAX_DIGITS
        ubyte round_digit    ; first digit dropped by the MAX_DIGITS cap
        bool negative

        mantissa = 0.0
        decimal_exp = 0
        digits = 0
        round_digit = NO_DIGIT

        ; 1-2. Combined: Skip whitespace, parse sign
        repeat {
            when @(stringptr) {
                0 -> return 0.0  ; empty string
                '-' -> negative=true
                '+', ' ' -> { /* skip */ }
                else -> break
            }
            stringptr++
        }

        ; Skip leading zeros
        while @(stringptr) == '0' {
            stringptr++
        }

        ; 3-5. Combined: Parse integer part, decimal part, and explicit exponent
        repeat {
            cx16.r0L = @(stringptr)
            if strings.isdigit(cx16.r0L) {
                if digits < MAX_DIGITS {
                    add_digit_to_mantissa()
                    digits++
                } else {
                    decimal_exp++
                    if round_digit == NO_DIGIT
                        round_digit = cx16.r0L - '0'
                }
            } else if cx16.r0L == '.' {
                stringptr++
                ; Handle leading zeros after decimal (only when mantissa is still 0)
                if mantissa == 0 {
                    while @(stringptr) == '0' {
                        decimal_exp--
                        stringptr++
                    }
                }
                ; Read decimal digits
                repeat {
                    cx16.r0L = @(stringptr)
                    if strings.isdigit(cx16.r0L) {
                        if digits < MAX_DIGITS {
                            add_digit_to_mantissa()
                            digits++
                            decimal_exp--
                        } else if round_digit == NO_DIGIT {
                            round_digit = cx16.r0L - '0'
                        }
                    } else {
                        break
                    }
                    stringptr++
                }
                continue  ; Continue main loop
            } else if cx16.r0L == 'e' or cx16.r0L == 'E' {
                ; Handle explicit exponent (saturates at 9999, which is out of range either way)
                stringptr++
                bool exp_neg = false
                word exp_val = 0
                repeat {
                    cx16.r0L = @(stringptr)
                    when cx16.r0L {
                        0 -> break
                        '+', ' ' -> { /* skip */ }
                        '-' -> exp_neg=true
                        else -> {
                            if strings.isdigit(cx16.r0L) {
                                if exp_val < 1000 {
                                    exp_val *= 10
                                    exp_val += cx16.r0L - '0'
                                }
                            } else {
                                break
                            }
                        }
                    }
                    stringptr++
                }
                if exp_neg
                    decimal_exp -= exp_val
                else
                    decimal_exp += exp_val
                break  ; Done parsing
            } else if cx16.r0L != ' ' {
                break  ; Invalid character
            }
            stringptr++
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
                mul10_mantissa()
        } else if decimal_exp != 0
            mantissa = pow10_scale(mantissa, decimal_exp)

        if negative
            mantissa = -mantissa

        return floats.normalize(mantissa)

        private asmsub mul10_mantissa() clobbers (A,X,Y) {
            %asm {{
                lda  #<p8v_mantissa
                ldy  #>p8v_mantissa
                jsr  floats.MOVFM
                jsr  floats.MUL10
                ldx  #<p8v_mantissa
                ldy  #>p8v_mantissa
                jmp  floats.MOVMF
            }}
        }

        private asmsub add_digit_to_mantissa() clobbers (A,X,Y) {
;            mantissa *= 10
;            mantissa += (cx16.r0L - '0') as float
            %asm {{
                lda  #<p8v_mantissa
                ldy  #>p8v_mantissa
                jsr  floats.MOVFM
                jsr  floats.MUL10
                jsr  floats.MOVAF
                lda  cx16.r0L
                sec
                sbc  #'0'
                tay
                lda  #0
                jsr  floats.GIVAYF
                jsr  floats.FADDT
                ldx  #<p8v_mantissa
                ldy  #>p8v_mantissa
                jmp  floats.MOVMF
            }}
        }
    }

    private sub run_tests() {
        ; === MFLPT5 EDGE CASES ===
        ; Maximum representable value (exponent=255, mantissa=all 1s)
        test("1.7014118345e+38", 1.7014118345e+38)
        test("-1.7014118345e+38", -1.7014118345e+38)
        ; Just below maximum
        test("1.7014118344e+38", 1.7014118344e+38)
        test("-1.7014118344e+38", -1.7014118344e+38)
        ; Near overflow boundary
        test("1.7e+38", 1.7e+38)
        test("-1.7e+38", -1.7e+38)
        test("1.6e+38", 1.6e+38)
        test("1.5e+38", 1.5e+38)
        test("1.0e+38", 1.0e+38)
        test("5e+37", 5.0e+37)
        test("9.999999e+37", 9.999999e+37)
        test("1.7e38", 1.7e+38)
        test("-1.7e38", -1.7e+38)
        test("1e-38", 1.0e-38)
        test("5e-39", 5.0e-39)
        test("3e-39", 3.0e-39)

        test("9.999999e-39", 9.999999e-39)
        test("1e-37", 1.0e-37)
        test("1e-36", 1.0e-36)
        test("1e-35", 1.0e-35)

        ; Zero variations (exponent=0)
        test("0", 0.0)
        test("0.0", 0.0)
        test("0.00", 0.0)
        test("0.000", 0.0)
        test(".0", 0.0)
        test("-0", 0.0)
        test("-0.0", 0.0)
        test("0e0", 0.0)
        test("0.0e0", 0.0)
        test("0e10", 0.0)
        test("0e-10", 0.0)
        test("0.00000000000000000001", 0.0)  ; Underflows to zero

        ; === Very small numbers ===
        test("1e-30", 1.0e-30)
        test("1.23e-30", 1.23e-30)
        test("0.0000001", 0.0000001)
        test("0.000000001", 0.000000001)
        test("1.0e-20", 1.0e-20)

        ; === Very large numbers ===
        test("9.999999e+37", 9.999999e+37)

        ; === Powers of 2 boundaries (exponent transitions) ===
        test("0.5", 0.5)       ; 2^-1, exp=127
        test("0.25", 0.25)     ; 2^-2, exp=126
        test("0.125", 0.125)   ; 2^-3, exp=125
        test("0.0625", 0.0625) ; 2^-4, exp=124
        test("1.0", 1.0)       ; 2^0, exp=128
        test("2.0", 2.0)       ; 2^1, exp=129
        test("4.0", 4.0)       ; 2^2, exp=130
        test("8.0", 8.0)       ; 2^3, exp=131
        test("16.0", 16.0)     ; 2^4, exp=132
        test("32.0", 32.0)     ; 2^5, exp=133
        test("64.0", 64.0)     ; 2^6, exp=134
        test("128.0", 128.0)   ; 2^7, exp=135
        test("256.0", 256.0)   ; 2^8, exp=136
        test("512.0", 512.0)   ; 2^9, exp=137
        test("1024.0", 1024.0) ; 2^10, exp=138
        test("65536.0", 65536.0) ; 2^16, exp=144
        test("16777216.0", 16777216.0) ; 2^24, exp=152

        ; === Numbers around 1.0 (mantissa precision tests) ===
        test("1", 1.0)
        test("1.0", 1.0)
        test("1.00", 1.0)
        test("1.000", 1.0)
        test("0.999999", 0.999999)
        test("1.000001", 1.000001)
        test("0.9999999999", 0.9999999999)
        test("1.0000000001", 1.0000000001)
        test("1e0", 1.0)
        test("1.0e0", 1.0)

        ; === Powers of 10 ===
        test("10", 10.0)
        test("100", 100.0)
        test("1000", 1000.0)
        test("10000", 10000.0)
        test("100000", 100000.0)
        test("1000000", 1000000.0)
        test("0.1", 0.1)
        test("0.01", 0.01)
        test("0.001", 0.001)
        test("0.0001", 0.0001)
        test("0.00001", 0.00001)
        test("0.000001", 0.000001)
        test("1e1", 10.0)
        test("1e2", 100.0)
        test("1e3", 1000.0)
        test("1e-1", 0.1)
        test("1e-2", 0.01)
        test("1e-3", 0.001)

        ; === Leading zeros ===
        test("000123", 123.0)
        test("000.123", 0.123)
        test("00123.456", 123.456)
        test("00000000000000000000123", 123.0)
        test("000000000000000000000.123", 0.123)

        ; === Trailing zeros ===
        test("1.000", 1.0)
        test("1.2300", 1.23)
        test("123.456000", 123.456)
        test("0.1000", 0.1)
        test("0.1000000000", 0.1)

        ; === Pure decimal (no integer part) ===
        test(".5", 0.5)
        test(".123", 0.123)
        test(".999999", 0.999999)
        test("-.5", -0.5)
        test("-.123", -0.123)
        test("-.999999", -0.999999)
        test(".1", 0.1)
        test(".01", 0.01)
        test(".001", 0.001)

        ; === Integer numbers ===
        test("123", 123.0)
        test("999999", 999999.0)
        test("123456789", 123456789.0)
        test("2147483647", 2147483647.0)
        test("4294967295", 4294967295.0)
        test("-123", -123.0)
        test("-999999", -999999.0)
        test("-123456789", -123456789.0)

        ; === Scientific notation (positive exp) ===
        test("1e0", 1.0)
        test("1e1", 10.0)
        test("1e2", 100.0)
        test("1e10", 1.0e+10)
        test("1e20", 1.0e+20)
        test("1e30", 1.0e+30)
        test("1.5e0", 1.5)
        test("1.5e1", 15.0)
        test("1.5e10", 1.5e+10)
        test("1.5e20", 1.5e+20)
        test("1.23456e10", 1.23456e+10)
        test("9.99999e30", 9.99999e+30)
        test("+1e10", 1.0e+10)
        test("+1.5e+10", 1.5e+10)

        ; === Scientific notation (negative exp) ===
        test("1e-1", 0.1)
        test("1e-5", 1.0e-5)
        test("1e-10", 1.0e-10)
        test("1e-20", 1.0e-20)
        test("1e-30", 1.0e-30)
        test("1.5e-1", 0.15)
        test("1.5e-5", 1.5e-5)
        test("1.5e-10", 1.5e-10)
        test("1.23456e-10", 1.23456e-10)
        test("9.99999e-30", 9.99999e-30)

        ; === Scientific notation (uppercase E) ===
        test("1E10", 1.0e+10)
        test("1.5E10", 1.5e+10)
        test("1.5E-10", 1.5e-10)
        test("1.5E+10", 1.5e+10)

        ; === Numbers with spaces ===
        test("  123", 123.0)
        test("123  ", 123.0)
        test("  123  ", 123.0)
        test("1 2 3", 123.0)
        test("  1.23e10  ", 1.23e+10)

        ; === Negative numbers ===
        test("-1", -1.0)
        test("-1.0", -1.0)
        test("-0.5", -0.5)
        test("-123.456", -123.456)
        test("-1e10", -1.0e+10)
        test("-1.5e-10", -1.5e-10)
        test("+1", 1.0)
        test("+1.0", 1.0)
        test("+0.5", 0.5)
        test("+123.456", 123.456)
        test("+1e10", 1.0e+10)
        test("+1.5e-10", 1.5e-10)

        ; === Mixed decimal and exponent ===
        test("123.456e10", 1.23456e+12)
        test("123.456e-10", 1.23456e-8)
        test("0.00123e5", 123.0)
        test("123000e-5", 1.23)
        test("1.23e2", 123.0)
        test("12.3e1", 123.0)
        test("123e0", 123.0)
        test("1230e-1", 123.0)
        test("12300e-2", 123.0)

        ; === Many decimal places (precision tests) ===
        test("0.123456789", 0.123456789)
        test("0.123456789012345", 0.123456789012345)
        test("3.14159265358979", 3.14159265358979)
        test("2.71828182845904", 2.71828182845904)
        test("1.41421356237309", 1.41421356237309)
        test("0.33333333333333", 0.33333333333333)
        test("0.66666666666666", 0.66666666666666)

        ; === DIGIT CAP: only the first 9 significant digits count, the rest move the decimal point ===
        test_rel("0.1234567890123456789012345678901", 0.1234567890123456789)
        test_rel("3.14159265358979323846264338327950288", 3.14159265358979323846)
        test_rel("1234567890123456789", 1.234567890123456789e18)
        test_rel("123456789012345678901234567890", 1.23456789012345678e29)
        test_rel("2147483647.99", 2147483647.99)
        test_rel("0.1234567895", 0.1234567895)        ; rounds up on the dropped 5
        test_rel("0.1234567894", 0.1234567894)        ; rounds down
        test_rel("0.99999999999999999", 1.0)          ; carry out of the 9 digit mantissa

        ; === RANGE: overflow saturates to +-MAX_FLOAT, underflow gives 0.0 ===
        test_rel("1e39", sys.MAX_FLOAT)
        test_rel("-1e39", sys.MIN_FLOAT)
        test_rel("2e38", sys.MAX_FLOAT)
        test_rel("1.8e38", sys.MAX_FLOAT)
        test_rel("-1.8e38", sys.MIN_FLOAT)
        test_rel("1.7014118346e38", sys.MAX_FLOAT)    ; just above MAX_FLOAT
        test_rel("1e130", sys.MAX_FLOAT)              ; exponent past the old byte range
        test_rel("1e300", sys.MAX_FLOAT)
        test_rel("1e99999", sys.MAX_FLOAT)            ; exponent saturates
        test_rel("1e-45", 0.0)
        test_rel("-1e-300", 0.0)
        test_rel("1e-99999", 0.0)
        test_rel("1e-39", 0.0)                        ; below the smallest MFLPT5 value (about 2.9e-39)
        test_rel("5e-39", 5.0e-39)
        test_rel("1e-38", 1.0e-38)
        test_rel("1.7e38", 1.7e38)
        test_rel("1.6e38", 1.6e38)
        test_rel("1.0e38", 1.0e38)
        test_rel("1e38", 1.0e38)
        test_rel("9.99999999e37", 9.99999999e37)
        test_rel("1e20", 1.0e20)
        test_rel("1e-20", 1.0e-20)
        test_rel("1.5e-30", 1.5e-30)
        test_rel("0.000000000000000000000000000000000001", 1.0e-36)

        ; === EXPONENT: wide decimal point position, leading zeros in exponent ===
        test_rel("0.00000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000001", 0.0)
        test_rel("0.00000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000001e131", 1.0)
        test_rel("1e0010", 1.0e10)
        test_rel("1e-0", 1.0)

        report()

        ; === COMPARISON WITH floats.parse() LIBRARY ===
        txt.nl()
        txt.print("=== Comparing with floats.parse() library ===")
        txt.nl()

        ; Test various inputs against library routine
        testlib("0")
        testlib("1")
        testlib("123")
        testlib("123.456")
        testlib("0.123456789")
        testlib("1e10")
        testlib("1.23e-10")
        testlib("-456.789")
        testlib("3.14159265358979")
        testlib("2.71828182845904")
        testlib("1.7014118345e+38")
        testlib("-1.7014118345e+38")
        testlib("1e-38")
        testlib("9.999999e+37")
        testlib("1.7e38")
        testlib("-1.7e38")
        testlib("0.5")
        testlib("0.25")
        testlib("0.1")
        testlib("10")
        testlib("1000000")
        testlib("123456789")
        testlib("2147483647")
        testlib("4294967295")
        testlib(".5")
        testlib(".123")
        testlib("1.5e20")
        testlib("1.5e-20")
        testlib("  123  ")
        testlib("1.23e10")
        testlib("-0.001")
        testlib("65536")
        testlib("16777216")
        testlib("12345678901234")
        testlib("123456789.987654321")
        testlib("0.1234567895")
        testlib("2147483647.5")
        testlib("1.0e38")
        testlib("1e-30")

        txt.nl()
        txt.print("Final results:")
        txt.nl()
        report()

        sweep()
        perf_test()
    }

    private uword tests_run
    private uword tests_passed
    private uword tests_failed

    private sub test(str repr, float expected) {
        ; Use tolerance for float comparison (5-byte MFLPT5 has ~7-8 digits precision)
        check(repr, expected, 1.0e-5 + 1.0e-5 * abs(expected))
    }

    ; purely relative tolerance: tiny values are compared properly, an expected 0.0 must give exactly 0.0
    private sub test_rel(str repr, float expected) {
        check(repr, expected, 1.0e-6 * abs(expected))
    }

    private sub check(str repr, float expected, float tolerance) {
        float result = parse(repr)
        float diff = result - expected
        if diff < 0
            diff = -diff
        tests_run++
        if diff <= tolerance {
            tests_passed++
            txt.print("PASS: ")
            txt.print(repr)
            txt.spc()
            floats.print(result)
        } else {
            tests_failed++
            txt.print("FAIL: ")
            txt.print(repr)
            txt.spc()
            txt.print("expected=")
            floats.print(expected)
            txt.spc()
            txt.print("got=")
            floats.print(result)
        }
        txt.nl()
    }

    ; Test that compares our parse() against the library floats.parse()
    private sub testlib(str repr) {
        float our_result = parse(repr)
        float lib_result = floats.parse(repr)
        float diff = our_result - lib_result
        if diff < 0
            diff = -diff
        float tolerance = 1.0e-6 + 1.0e-6 * abs(lib_result)
        tests_run++
        if diff <= tolerance {
            tests_passed++
            txt.print("PASS: ")
            txt.print(repr)
            txt.spc()
            floats.print(our_result)
            txt.print(" (matches floats.parse)")
        } else {
            tests_failed++
            txt.print("MISMATCH: ")
            txt.print(repr)
            txt.spc()
            txt.print("parse()=")
            floats.print(our_result)
            txt.spc()
            txt.print("floats.parse()=")
            floats.print(lib_result)
        }
        txt.nl()
    }

    private sub report() {
        txt.nl()
        txt.print("Tests run: ")
        txt.print_uw(tests_run)
        txt.spc()
        txt.print("Passed: ")
        txt.print_uw(tests_passed)
        txt.spc()
        txt.print("Failed: ")
        txt.print_uw(tests_failed)
        txt.nl()
        if tests_failed > 0 {
            txt.print("ERROR: Some tests failed!")
        } else {
            txt.print("All tests passed!")
        }
        txt.nl()
    }

    ; === PERFORMANCE TEST ===

    ; VAL_1 takes its string from BASIC's string heap and never gives it back, so a
    ; benchmark loop would walk fretop down through this program's own ram. Aim the heap
    ; at heap_buffer instead, and put fretop back before every call.
    private const uword FRETOP = $03e7
    private const uword STREND = $03e5

    private const ubyte BENCH_SECONDS = 5
    private const long CYCLES_PER_SECOND = 8000000
    private const long JIFFIES_PER_SECOND = 60

    private str[] bench_inputs = ["123.456", "-0.001", "3.14159265358979", "1.5e20", "1e-38", "2147483647", "0.5", "  123  "]

    private ubyte[256] heap_buffer
    private uword saved_fretop
    private uword saved_strend
    private float bench_result
    private long bench_start
    private long bench_budget
    private long bench_elapsed

    private sub clock_now() -> long {
        ; the jiffy clock stands still when nothing generates vsync irqs (headless emulator)
        if emudbg.is_emulator()
            return emudbg.cpu_cycles()
        return cbm.RDTIML()
    }

    private sub clock_rate() -> long {
        if emudbg.is_emulator()
            return CYCLES_PER_SECOND
        return JIFFIES_PER_SECOND
    }

    private sub bench(bool use_rom) -> long {
        long count = 0
        bench_start = clock_now()
        while clock_now() - bench_start < bench_budget {
            for s in bench_inputs {
                if use_rom {
                    pokew(FRETOP, &heap_buffer + sizeof(heap_buffer))
                    bench_result = floats.parse(s)
                } else {
                    bench_result = parse(s)
                }
            }
            count += len(bench_inputs)
        }
        bench_elapsed = clock_now() - bench_start
        return count
    }

    private sub report_bench(str name, long count, long elapsed) {
        float f_count = count as float
        float f_elapsed = elapsed as float
        float rate = clock_rate() as float
        float seconds = f_elapsed / rate
        float per_second = f_count / seconds
        float us_per_parse = 1000000.0 / per_second
        float cycles_per_parse = f_elapsed / f_count
        txt.print(name)
        txt.print(": ")
        txt.print_l(count)
        txt.print(" parses in ")
        floats.print(seconds)
        txt.print(" s, ")
        floats.print(per_second)
        txt.print("/s, ")
        floats.print(us_per_parse)
        txt.print(" us/parse")
        if emudbg.is_emulator() {
            txt.print(", ")
            floats.print(cycles_per_parse)
            txt.print(" cycles/parse")
        }
        txt.nl()
    }

    private sub perf_test() {
        bench_budget = BENCH_SECONDS * clock_rate()
        saved_strend = peekw(STREND)
        saved_fretop = peekw(FRETOP)
        pokew(STREND, &heap_buffer)

        txt.nl()
        txt.print("=== performance test: ")
        txt.print_uw(len(bench_inputs))
        txt.print(" inputs, ")
        txt.print_ub(BENCH_SECONDS)
        txt.print(" seconds per routine ===")
        txt.nl()

        long rom_count = bench(true)
        long rom_elapsed = bench_elapsed
        pokew(STREND, saved_strend)
        pokew(FRETOP, saved_fretop)

        long our_count = bench(false)
        long our_elapsed = bench_elapsed

        report_bench("floats.parse (rom val1)", rom_count, rom_elapsed)
        report_bench("parse() (prog8)", our_count, our_elapsed)

        float our_parses = our_count as float
        float rom_parses = rom_count as float
        float speedup = our_parses / rom_parses
        txt.print("speed ratio parse()/floats.parse: ")
        floats.print(speedup)
        txt.nl()
        txt.print("last parsed value: ")
        floats.print(bench_result)
        txt.nl()
    }

    ; === RANGE SWEEP: every power of ten from 1e-38 to 1e38, parse() against the ROM floats.parse() ===
    private str[] sweep_mantissas = ["1", "9.87654321", "1.7014118", "9.99999999"]
    private str sweep_text = "0000000000000000000000000000000"

    private sub sweep_build(str mantissa, byte exponent) {
        ubyte n = 0
        ubyte i = 0
        while mantissa[i] != 0 {
            sweep_text[n] = mantissa[i]
            n++
            i++
        }
        sweep_text[n] = 'e'
        n++
        ubyte magnitude = abs(exponent) as ubyte
        if exponent < 0 {
            sweep_text[n] = '-'
            n++
        }
        if magnitude >= 10 {
            sweep_text[n] = '0' + magnitude / 10
            n++
        }
        sweep_text[n] = '0' + magnitude % 10
        n++
        sweep_text[n] = 0
    }

    private sub rom_parse(str value) -> float {
        pokew(FRETOP, &heap_buffer + sizeof(heap_buffer))
        return floats.parse(value)
    }

    ; the top decade: mantissas that stay below MAX_FLOAT (1.7014118e38)
    private str[] sweep_top = ["1", "1.1", "1.3", "1.5", "1.6", "1.7"]
    private uword sweep_checked
    private uword sweep_mismatches

    private sub sweep_case(str m, byte exponent) {
        sweep_build(m, exponent)
        float ours = parse(sweep_text)
        float rom = rom_parse(sweep_text)
        float diff = abs(ours - rom)
        sweep_checked++
        if diff > 1.0e-6 * abs(rom) {
            sweep_mismatches++
            txt.print("SWEEP MISMATCH: ")
            txt.print(sweep_text)
            txt.spc()
            floats.print(ours)
            txt.spc()
            floats.print(rom)
            txt.nl()
        }
    }

    private sub sweep() {
        saved_strend = peekw(STREND)
        saved_fretop = peekw(FRETOP)
        pokew(STREND, &heap_buffer)

        sweep_checked = 0
        sweep_mismatches = 0
        byte exponent
        for exponent in -38 to 37 {
            for m in sweep_mantissas {
                sweep_case(m, exponent)
            }
        }
        for m in sweep_top {
            sweep_case(m, 38)
        }

        pokew(STREND, saved_strend)
        pokew(FRETOP, saved_fretop)
        txt.nl()
        txt.print("Range sweep: ")
        txt.print_uw(sweep_checked)
        txt.print(" inputs, ")
        txt.print_uw(sweep_mismatches)
        txt.print(" mismatches against floats.parse()")
        txt.nl()
    }
}
