%import floats
%import textio

floatparse_tests {
    sub run_tests() {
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


        txt.nl()
        txt.print("Final results:")
        txt.nl()
        report()

        sweep()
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
        float result = floats.parse(repr)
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

    ; === RANGE SWEEP: each decade 1e-38..1e38 written two ways (m e k, and 10m e k-1) must parse to the same value ===
    private str[] sweep_mantissas = ["1", "9.87654321", "1.7014118", "9.99999999"]
    private str[] sweep_shifted = ["10", "98.7654321", "17.014118", "99.9999999"]
    private str[] sweep_top = ["1", "1.1", "1.3", "1.5", "1.6", "1.7"]
    private str[] sweep_top_shifted = ["10", "11", "13", "15", "16", "17"]
    private str sweep_a = "0000000000000000000000000000000"
    private str sweep_b = "0000000000000000000000000000000"
    private uword sweep_checked
    private uword sweep_mismatches

    private sub sweep_build(str buf, str mantissa, byte exponent) {
        ubyte n = 0
        ubyte i = 0
        while mantissa[i] != 0 {
            buf[n] = mantissa[i]
            n++
            i++
        }
        buf[n] = 'e'
        n++
        ubyte magnitude = abs(exponent) as ubyte
        if exponent < 0 {
            buf[n] = '-'
            n++
        }
        if magnitude >= 10 {
            buf[n] = '0' + magnitude / 10
            n++
        }
        buf[n] = '0' + magnitude % 10
        n++
        buf[n] = 0
    }

    private sub sweep_pair(str m, str shifted, byte exponent) {
        sweep_build(sweep_a, m, exponent)
        sweep_build(sweep_b, shifted, exponent - 1)
        float a = floats.parse(sweep_a)
        float b = floats.parse(sweep_b)
        sweep_checked++
        if abs(a - b) > 1.0e-6 * abs(b) {
            sweep_mismatches++
            txt.print("SWEEP MISMATCH: ")
            txt.print(sweep_a)
            txt.spc()
            floats.print(a)
            txt.print(" vs ")
            txt.print(sweep_b)
            txt.spc()
            floats.print(b)
            txt.nl()
        }
    }

    private sub sweep() {
        sweep_checked = 0
        sweep_mismatches = 0
        byte exponent
        ubyte i
        for exponent in -38 to 37 {
            for i in 0 to len(sweep_mantissas) - 1 {
                sweep_pair(sweep_mantissas[i], sweep_shifted[i], exponent)
            }
        }
        for i in 0 to len(sweep_top) - 1 {
            sweep_pair(sweep_top[i], sweep_top_shifted[i], 38)
        }

        txt.nl()
        txt.print("Range sweep: ")
        txt.print_uw(sweep_checked)
        txt.print(" inputs, ")
        txt.print_uw(sweep_mismatches)
        txt.print(" mismatches (decimal point placement)")
        txt.nl()
    }
}
