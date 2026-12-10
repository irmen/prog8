%import floats
%import textio
%import emudbg
%import floatparse_tests
%zeropage basicsafe

main {
    sub start() {
        txt.lowercase()
        floatparse_tests.run_tests()
        perf_test()
    }

    private const ubyte BENCH_SECONDS = 5
    private const long CYCLES_PER_SECOND = 8000000
    private const long JIFFIES_PER_SECOND = 60

    private str[] bench_inputs = ["123.456", "-0.001", "3.14159265358979", "1.5e20", "1e-38", "2147483647", "0.5", "  123  "]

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

    private sub bench() -> long {
        long count = 0
        bench_start = clock_now()
        while clock_now() - bench_start < bench_budget {
            for s in bench_inputs {
                bench_result = floats.parse(s)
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

        txt.nl()
        txt.print("=== performance test: ")
        txt.print_uw(len(bench_inputs))
        txt.print(" inputs, ")
        txt.print_ub(BENCH_SECONDS)
        txt.print(" seconds ===")
        txt.nl()

        long count = bench()
        report_bench("floats.parse", count, bench_elapsed)
        txt.print("last parsed value: ")
        floats.print(bench_result)
        txt.nl()
    }
}
