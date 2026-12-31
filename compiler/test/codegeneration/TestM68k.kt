package prog8tests.codegeneration

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import prog8.code.target.Amiga1200Target
import prog8.code.target.Amiga500Target
import prog8.code.target.Qemu68kTarget
import prog8tests.helpers.ErrorReporterForTests
import prog8tests.helpers.compileText

class TestM68k : FunSpec({

    val outputDir = tempdir().toPath()

    fun subAsm(asm: String, label: String): List<String> {
        val start = asm.indexOf("; ---- Subroutine: $label")
        val end = asm.indexOf("; End of subroutine: $label")
        check(start >= 0 && end > start) { "missing subroutine $label in assembly" }
        return asm.substring(start, end).lines().map { it.substringBefore(';').trim() }
    }

    test("void subroutine returning the result of a void function call compiles") {
        // Regression test: "return voidfunc(args)" inside a void subroutine is valid Prog8.
        // The optimizer only rewrites this to "voidfunc(args); return" when it can inline the
        // caller, so in general it reaches the IR codegen as a Return whose value expression is a
        // void function call. The m68k/IR backend must translate the call for its side effects and
        // then return void instead of dying with 'no IR datatype for undefined'.
        val src = """
main {
    ubyte flag

    sub start() {
        flag = 1
        benchmark(flag)
    }

    sub benchmark(ubyte f) {
        when f {
            1 -> return helper(f)
            else -> {
            }
        }
    }

    sub helper(ubyte x) {
    }
}
"""
        compileText(Amiga500Target(), optimize = false, src, outputDir, writeAssembly = true, assemble = false) shouldNotBe null
        compileText(Amiga500Target(), optimize = true, src, outputDir, writeAssembly = true, assemble = false) shouldNotBe null
        compileText(Qemu68kTarget(), optimize = false, src, outputDir, writeAssembly = true, assemble = false) shouldNotBe null
        compileText(Qemu68kTarget(), optimize = true, src, outputDir, writeAssembly = true, assemble = false) shouldNotBe null
    }

    test("call arguments in swapped hardware registers preserve both values") {
        // The results arrive in D3 then D2, while consume expects them in D2 then D3.
        val src = """
main {
    asmsub first_value() -> uword @D3 {
        %asm {{
            move.w  #$1111,d3
            rts
        }}
    }

    asmsub second_value() -> uword @D2 {
        %asm {{
            move.w  #$2222,d2
            rts
        }}
    }

    asmsub consume(uword first @D2, uword second @D3) {
        %asm {{
            move.w  d2,d0
            add.w   d3,d0
            rts
        }}
    }

    sub start() {
        consume(first_value(), second_value())
    }
}
"""
        val result = compileText(Amiga500Target(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
        val start = asm.substring(
            asm.indexOf("; ---- Subroutine: p8b_main.p8s_start"),
            asm.indexOf("; End of subroutine: p8b_main.p8s_start")
        )
        val lines = start.lines().map { it.substringBefore(';').trim() }
        val firstCall = lines.indexOf("bsr  p8b_main.p8s_first_value")
        val secondCall = lines.indexOf("bsr  p8b_main.p8s_second_value")
        val saveFirst = lines.indexOf("move.l  d3,d0")
        val moveSecondToD3 = lines.indexOf("move.w  d2,d3")
        val moveFirstToD2 = lines.indexOf("move.w  d0,d2")
        val consumeCall = lines.indexOf("bsr  p8b_main.p8s_consume")

        firstCall shouldBeGreaterThan -1
        secondCall shouldBeGreaterThan firstCall
        // Break the D3/D2 cycle with D0: save the first argument, install the second, then restore the first.
        saveFirst shouldBeGreaterThan secondCall
        moveSecondToD3 shouldBeGreaterThan saveFirst
        moveFirstToD2 shouldBeGreaterThan moveSecondToD3
        consumeCall shouldBeGreaterThan moveFirstToD2
    }

    test("module sub returning uword computed from a long expression assembles on qemu68k") {
        // Regression test for a m68k backend bug: a module-level sub whose return
        // type is uword, but whose return expression is a 'long' value cast to uword,
        // caused the return-value slot to be sized as a single byte (.b) instead of a
        // word. This made the assembler emit invalid 'move.l d0, mod.sub.b' and fail.
        val src = """
%zeropage basicsafe

bugrepro {
    %option no_symbol_prefixing

    sub env_samples(ubyte param) -> uword {
        long b = (param as long) * 100000 / 65025
        return ((param as long) * b) as uword
    }

    sub useit(ubyte p) -> uword {
        return env_samples(p)
    }
}

main {
    uword @shared sink
    sub start() {
        sink = bugrepro.useit(100)
    }
}
"""
        val result = compileText(Qemu68kTarget(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
    }

    test("variables whose scoped name ends with vasm size extension assemble on qemu68k") {
        // Regression test for vasm size-extension clash: a scoped symbol such as
        // "mymod.b" is emitted as a label `mymod.b:` and operands `move.b mymod.b,...`.
        // Vasm interprets trailing ".b/.w/.l/.s/.d/.x/.p/.q" as a size extension, yielding
        // "bad size extension", "label redefined" and "unknown mnemonic <.b:>" errors.
        // The m68k backend must mangle the last dot when the suffix is a size extension.
        val src = """
mymod {
    %option no_symbol_prefixing
    ubyte b
    uword w
    ubyte l
    ubyte s
    ubyte d
    ubyte x
    ubyte p
    ubyte q
    ubyte w2
    ubyte l2

    sub use() {
        b = 1
        w = 1000
        l = 2
        s = 3
        d = 4
        x = 5
        p = 6
        q = 7
        w2 = 8
        l2 = 9
    }
}

main {
    sub start() {
        mymod.use()
    }
}
"""
        val result = compileText(Qemu68kTarget(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null

        // Also verify that the mangled names don't contain a trailing size extension
        // and that the assembler didn't treat them as size overrides.
        // The raw names would be "mymod.b", "mymod.w", etc.; the emitted asm must use "mymod_b" etc.
        val asm = outputDir.toFile().walkTopDown()
            .filter { it.extension == "asm" }
            .map { it.readText() }
            .joinToString("\n")
        // there must be no bare label `mymod.b:` (would be mis-parsed as size extension)
        // we check the asm lines after fix contain the mangled form
        // use lines.any with exact label to avoid dumping whole asm on failure
        val lines = asm.lines().map { it.trim() }
        // mangled labels should exist
        lines.any { it == "mymod_b:" } shouldNotBe false
        lines.any { it == "mymod_w:" } shouldNotBe false
        lines.any { it == "mymod_l:" } shouldNotBe false
        lines.any { it == "mymod_s:" } shouldNotBe false
        lines.any { it == "mymod_d:" } shouldNotBe false
        lines.any { it == "mymod_x:" } shouldNotBe false
        lines.any { it == "mymod_p:" } shouldNotBe false
        lines.any { it == "mymod_q:" } shouldNotBe false
        // raw size-extension labels must NOT exist (they would trigger vasm errors)
        lines.any { it == "mymod.b:" } shouldNotBe true
        lines.any { it == "mymod.w:" } shouldNotBe true
        lines.any { it == "mymod.l:" } shouldNotBe true
    }

    test("local variables named after size extensions assemble on qemu68k") {
        // Local variable `b` inside a sub becomes scoped name `mymod2.sub.b` which also
        // ends with ".b". This is the exact pattern of the original bugrepro (long b local).
        val src = """
%zeropage basicsafe

mymod2 {
    sub foo(ubyte param) -> uword {
        ubyte b = param
        uword w = b as uword
        ubyte l = b
        ubyte s = 1
        return w
    }
}

main {
    uword @shared sink
    sub start() {
        sink = mymod2.foo(42)
    }
}
"""
        val result = compileText(Qemu68kTarget(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
    }

    test("long/pointer type casts and assignments on 32-bit target") {
        val src = """
            main {
                sub start() {
                    uword @shared uw = 12345
                    long @shared lg
                    ^^ubyte @shared typedptr

                    lg = uw
                    uw = lg as uword

                    lg = typedptr
                    typedptr = lg as ^^ubyte

                    typedptr = uw as ^^ubyte
                    uw = typedptr as uword

                    lg = uw as ^^ubyte as long

                    long @shared lresult = uw + 5
                    uw = lresult as uword

                    uw = subRetLong() as uword
                    lg = subRetUword()
                }
                sub subRetLong() -> long {
                    long @shared val_ = 99999
                    return val_
                }
                sub subRetUword() -> uword {
                    uword @shared val_ = 54321
                    return val_
                }
            }"""
        compileText(Qemu68kTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Qemu68kTarget(), true, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Amiga500Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Amiga500Target(), true, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("long/pointer indexing and type errors on 32-bit target") {
        val src = """
            main {
                sub start() {
                    long @shared lptr
                    ubyte @shared idx

                    lptr[10] = 42
                    lptr[idx] = idx
                    ubyte @shared a = lptr[10]
                    ubyte @shared b = lptr[idx]
                }
            }"""
        compileText(Qemu68kTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Qemu68kTarget(), true, src, outputDir, writeAssembly = false) shouldNotBe null

        val srcUword = """
            main {
                sub start() {
                    uword @shared uptr
                    ubyte @shared dummy = uptr[10]
                }
            }"""
        val errorsUword = ErrorReporterForTests()
        compileText(Qemu68kTarget(), false, srcUword, outputDir, writeAssembly = false, errors = errorsUword) shouldBe null
        errorsUword.errors.any { it.contains("indexing requires an iterable, address long, or pointer variable") } shouldBe true

        val srcWord = """
            main {
                sub start() {
                    word @shared wptr
                    ubyte @shared dummy = wptr[10]
                }
            }"""
        val errorsWord = ErrorReporterForTests()
        compileText(Qemu68kTarget(), false, srcWord, outputDir, writeAssembly = false, errors = errorsWord) shouldBe null
        errorsWord.errors.any { it.contains("indexing requires an iterable, address long, or pointer variable") } shouldBe true

        val srcUbyte = """
            main {
                sub start() {
                    ubyte @shared bptr
                    ubyte @shared dummy = bptr[10]
                }
            }"""
        val errorsUbyte = ErrorReporterForTests()
        compileText(Qemu68kTarget(), false, srcUbyte, outputDir, writeAssembly = false, errors = errorsUbyte) shouldBe null
        errorsUbyte.errors.any { it.contains("indexing requires an iterable, address long, or pointer variable") } shouldBe true

        val srcByte = """
            main {
                sub start() {
                    byte @shared bptr
                    ubyte @shared dummy = bptr[10]
                }
            }"""
        val errorsByte = ErrorReporterForTests()
        compileText(Qemu68kTarget(), false, srcByte, outputDir, writeAssembly = false, errors = errorsByte) shouldBe null
        errorsByte.errors.any { it.contains("indexing requires an iterable, address long, or pointer variable") } shouldBe true

        val srcNarrow = """
            main {
                sub start() {
                    long @shared lg = 999
                    uword @shared uw
                    uw = lg
                }
            }"""
        val errorsNarrow = ErrorReporterForTests()
        compileText(Qemu68kTarget(), false, srcNarrow, outputDir, writeAssembly = false, errors = errorsNarrow) shouldBe null
        errorsNarrow.errors.any { it.contains("doesn't match target type") } shouldBe true
    }

    test("m68k normal return preserves the target cleanup path") {
        val src = """
            main {
                sub start() {
                }
            }"""
        for (target in listOf(Amiga500Target(), Qemu68kTarget())) {
            val result = compileText(target, optimize = true, src, outputDir, writeAssembly = true, assemble = false)
            result shouldNotBe null
            val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
            val exitRoutine = if (target is Qemu68kTarget)
                "p8_sys_startup.terminate"
            else
                "p8_sys_startup.cleanup_at_exit"
            asm.lines().any { it.trim() == "bra  $exitRoutine" } shouldBe true
        }
    }

    test("qemu68k exit halts after running separate cleanup") {
        val src = """
            main {
                sub start() {
                    sys.exit(0)
                }
            }"""
        val result = compileText(Qemu68kTarget(), optimize = true, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()

        fun subLines(name: String): List<String> {
            val start = asm.indexOf("; ---- Subroutine: $name")
            val end = asm.indexOf("; End of subroutine: $name", start)
            start shouldBeGreaterThan -1
            end shouldBeGreaterThan start
            return asm.substring(start, end).lines()
                .map { it.substringBefore(';').trim() }
                .filter { it.isNotEmpty() }
        }

        val exitLines = subLines("sys.exit")
        exitLines.any { it.startsWith("jmp") && it.contains("p8_sys_startup.terminate") } shouldBe true

        val terminateLines = subLines("p8_sys_startup.terminate")
        val cleanupCall = terminateLines.indexOfFirst {
            (it.startsWith("jsr") || it.startsWith("bsr")) && it.contains("p8_sys_startup.cleanup_at_exit")
        }
        val haltWrite = terminateLines.indexOfFirst { it.startsWith("move.l") && it.contains("qemu.CTRL_CMD_HALT") }
        val stop = terminateLines.indexOfFirst { it.matches(Regex("stop\\s+#0")) }
        cleanupCall shouldBeGreaterThan -1
        haltWrite shouldBeGreaterThan cleanupCall
        stop shouldBeGreaterThan haltWrite

        val cleanupLines = subLines("p8_sys_startup.cleanup_at_exit")
        cleanupLines.none { it.contains("qemu.CTRL_CMD_HALT") || it.matches(Regex("stop\\s+#0")) } shouldBe true
        cleanupLines.last() shouldBe "rts"

        asm.lines().any { it.trim() == "bra  p8_sys_startup.terminate" } shouldBe true
    }

    test("large constant index on long pointer compiles on qemu68k") {
        val src = """
            main {
                sub start() {
                    long @shared lptr
                    lptr[999999] = 42
                    ubyte @shared val_ = lptr[999999]
                }
            }"""
        compileText(Qemu68kTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("pointer indexed load and store use indexed indirect memory on m68k") {
        val src = """
            main {
                uword[8] @shared values = [1,2,3,4,5,6,7,8]
                uword @shared result
                sub get(^^uword p, uword i) -> uword {
                    return p[i]
                }
                sub put(^^uword p, uword i, uword v) {
                    p[i] = v
                }
                sub start() {
                    uword i
                    i = 3
                    result = get(&values, i)
                    put(&values, i, result + 1)
                }
            }"""
        for (target in listOf(Qemu68kTarget(), Amiga500Target())) {
            val compiled = compileText(target, optimize = true, src, outputDir, writeAssembly = true, assemble = false)
            compiled shouldNotBe null
            val res = compiled!!
            val p8ir = res.compilationOptions.outputDir.resolve("${res.compilerAst.name}.p8ir").toFile().readText()
            val loadPattern = Regex("""loadi\.w r\d+\.w,\[r\d+\.p\+r\d+\.w\*2]""")
            val storePattern = Regex("""storei\.w r\d+\.w,\[r\d+\.p\+r\d+\.w\*2]""")
            loadPattern.containsMatchIn(p8ir) shouldBe true
            storePattern.containsMatchIn(p8ir) shouldBe true

            val asm = res.compilationOptions.outputDir.resolve("${res.compilerAst.name}.asm").toFile().readText()
            val lines = asm.lines().map { it.trim() }
            if (target is Qemu68kTarget) {
                lines.any { it.contains(".l*2)") } shouldBe true
            } else {
                lines.any { it.matches(Regex("""add\.l\s+d\d+,d\d+""")) } shouldBe true
                lines.any { it.contains(",d0.l)") } shouldBe true
            }
        }
    }

    test("pointer post-increment fuses to (a0)+ on qemu68k") {
        // #3.6: loadm+loadi+incm and loadm+storei+incm on same pointer variable
        // should fuse to loadp_inc/storep_inc and lower to m68k (a0)+
        val src = """
            main {
                sub start() {
                    ubyte[4] @shared src = [1,2,3,4]
                    ubyte[4] @shared dst = [0,0,0,0]
                    pointer pSrc = &src
                    pointer pDst = &dst
                    ubyte i
                    for i in 0 to 3 {
                        @(pDst) = @(pSrc)
                        pSrc++
                        pDst++
                    }
                    ubyte @shared dummy = dst[0]
                }
            }"""
        // without optimization the peephole is disabled, so no post-inc fusion
        val resNoOpt = compileText(Qemu68kTarget(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        resNoOpt shouldNotBe null
        // with optimization the IR should contain the new post-inc ops
        val resOpt = compileText(Qemu68kTarget(), optimize = true, src, outputDir, writeAssembly = true, assemble = false)
        resOpt shouldNotBe null
        val optimized = resOpt!!
        val p8ir = optimized.compilationOptions.outputDir.resolve("${optimized.compilerAst.name}.p8ir").toFile().readText()
        // check that the optimized IR uses the fused ops (single type specifier, no second type field)
        p8ir.contains("loadp_inc.b") shouldBe true
        p8ir.contains("storep_inc.b") shouldBe true
        // and that the m68k assembly uses post-increment addressing (a0)+
        val asm = optimized.compilationOptions.outputDir.resolve("${optimized.compilerAst.name}.asm").toFile().readText()
        val lines = asm.lines().map { it.trim() }
        lines.any { it.contains("(a0)+") } shouldBe true
        // cx16 must still compile (fallback lowers loadp_inc to $22 indirect + inc)
        val resCx16 = compileText(prog8.code.target.Cx16Target(), optimize = true, src, outputDir, writeAssembly = true, assemble = false)
        resCx16 shouldNotBe null
    }

    test("pointer pre-decrement fuses to -(a0) on qemu68k") {
        // #5.5: decm+loadm+loadi and decm+loadm+storei on same pointer variable
        // should fuse to loadp_dec/storep_dec and lower to m68k -(a0)
        val src = """
            main {
                sub start() {
                    ubyte[4] @shared src = [1,2,3,4]
                    ubyte[4] @shared dst = [0,0,0,0]
                    pointer pSrc = &src
                    pointer pDst = &dst
                    ubyte i
                    for i in 0 to 3 {
                        pSrc--
                        pDst--
                        @(pDst) = @(pSrc)
                    }
                    ubyte @shared dummy = dst[0]
                }
            }"""
        // without optimization the peephole is disabled, so no pre-dec fusion
        val resNoOpt = compileText(Qemu68kTarget(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        resNoOpt shouldNotBe null
        // with optimization the IR should contain the new pre-dec ops
        val resOpt = compileText(Qemu68kTarget(), optimize = true, src, outputDir, writeAssembly = true, assemble = false)
        resOpt shouldNotBe null
        val optimized = resOpt!!
        val p8ir = optimized.compilationOptions.outputDir.resolve("${optimized.compilerAst.name}.p8ir").toFile().readText()
        p8ir.contains("loadp_dec.b") shouldBe true
        p8ir.contains("storep_dec.b") shouldBe true
        // and that the m68k assembly uses pre-decrement addressing -(a0)
        val asm = optimized.compilationOptions.outputDir.resolve("${optimized.compilerAst.name}.asm").toFile().readText()
        val lines = asm.lines().map { it.trim() }
        lines.any { it.contains("-(a0)") } shouldBe true
        // cx16 must still compile (fallback lowers loadp_dec to decrement + $22 indirect)
        val resCx16 = compileText(prog8.code.target.Cx16Target(), optimize = true, src, outputDir, writeAssembly = true, assemble = false)
        resCx16 shouldNotBe null
    }

    test("typed word pointer pre-decrement fuses subim to -(a0) on qemu68k") {
        val src = """
            main {
                sub start() {
                    uword[4] @shared src = [1,2,3,4]
                    uword[4] @shared dst = [0,0,0,0]
                    ^^uword pSrc = &src
                    ^^uword pDst = &dst
                    uword @shared x
                    pSrc--
                    x = pSrc^^
                    pDst--
                    pDst^^ = x
                }
            }"""
        val resOpt = compileText(Qemu68kTarget(), optimize = true, src, outputDir, writeAssembly = true, assemble = false)
        resOpt shouldNotBe null
        val optimized = resOpt!!
        val p8ir = optimized.compilationOptions.outputDir.resolve("${optimized.compilerAst.name}.p8ir").toFile().readText()
        p8ir.contains("loadp_dec.w") shouldBe true
        p8ir.contains("storep_dec.w") shouldBe true
        val asm = optimized.compilationOptions.outputDir.resolve("${optimized.compilerAst.name}.asm").toFile().readText()
        asm.lines().any { it.trim().contains("-(a0)") } shouldBe true
    }

    test("struct and union type symbols are emitted for inline asm on m68k") {
        // The m68k codegen must emit vasm RS structure definitions for struct/union sizes and
        // member offsets, using the same dotted scoped names as the 64tass-based backends, so
        // that inline asm can reference them. Offsets use the packed layout (no alignment padding).
        val src = """
main {
    struct Sprite {
        ubyte flags
        uword xpos
        ubyte[8] name
    }
    union Fill {
        uword combined
        ubyte[2] bytes
    }
    struct Arrays {
        ubyte[5] bytes
        uword[4] words
        long[2] longs
    }

    sub start() {
        ^^Sprite sp = 4
        sp.flags = 1
        sp.xpos = 2
        ^^Fill ff = 6
        ff.combined = 3
        ^^Arrays ar = 8
        ar.words[0] = 1
    }
}
"""
        for (target in listOf(Amiga500Target(), Qemu68kTarget())) {
            for (opt in listOf(false, true)) {
                val result = compileText(target, optimize = opt, src, outputDir, writeAssembly = true, assemble = false)
                result shouldNotBe null
                val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
                val lines = asm.lines().map { it.trim() }
                lines.any { it == "RSRESET" } shouldBe true
                lines.any { it == "p8b_main.p8t_Sprite.p8v_flags RS.B 1" } shouldBe true
                lines.any { it == "p8b_main.p8t_Sprite.p8v_xpos RS.W 1" } shouldBe true
                lines.any { it == "p8b_main.p8t_Sprite.p8v_name RS.B 8" } shouldBe true
                lines.any { it == "p8b_main.p8t_Sprite_size RS.B 0" } shouldBe true
                lines.any { it == "p8b_main.p8t_Fill.p8v_combined RS.W 1" } shouldBe true
                lines.any { it == "p8b_main.p8t_Fill.p8v_bytes RS.B 2" } shouldBe true
                lines.any { it == "RSSET 2" } shouldBe true
                lines.any { it == "p8b_main.p8t_Fill_size RS.B 0" } shouldBe true
                lines.any { it == "p8b_main.p8t_Arrays.p8v_bytes RS.B 5" } shouldBe true
                lines.any { it == "p8b_main.p8t_Arrays.p8v_words RS.W 4" } shouldBe true
                lines.any { it == "p8b_main.p8t_Arrays.p8v_longs RS.L 2" } shouldBe true
                lines.any { it == "p8b_main.p8t_Arrays_size RS.B 0" } shouldBe true
                lines.none { it.contains("p8t_Sprite") && it.contains(" equ ") } shouldBe true
            }
        }
    }

    test("no struct type symbols are emitted when there are no struct definitions") {
        val src = """
main {
    sub start() {
    }
}
"""
        val result = compileText(Qemu68kTarget(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
        val lines = asm.lines().map { it.trim() }
        lines.count { it == "RSRESET" } shouldBe 0
        lines.count { it.contains("_size equ") } shouldBe 0
    }

    test("struct type symbols use unprefixed names in no_symbol_prefixing blocks") {
        val src = """
mymod {
    %option no_symbol_prefixing
    struct Point {
        ubyte x
        ubyte y
    }
    ^^Point @shared p
    sub use() {
        p.x = 1
    }
}
main {
    sub start() {
        mymod.use()
    }
}
"""
        val result = compileText(Qemu68kTarget(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
        val lines = asm.lines().map { it.trim() }
        lines.any { it == "mymod.Point.p8v_x RS.B 1" } shouldBe true
        lines.any { it == "mymod.Point.p8v_y RS.B 1" } shouldBe true
        lines.any { it == "mymod.Point_size RS.B 0" } shouldBe true
    }

    test("struct field offsets above 255 are emitted correctly on m68k") {
        // Regression test: m68k allows structs up to ARRAY_SIZE_LIMIT (32768) bytes, so
        // field offsets can exceed 255. This used to crash in StStruct.getField.
        val src = """
main {
    struct Big {
        ubyte[300] pad
        uword val
    }

    sub start() {
        ^^Big b = 4000
        b.val = 1
    }
}
"""
        for (target in listOf(Amiga500Target(), Qemu68kTarget())) {
            val result = compileText(target, optimize = false, src, outputDir, writeAssembly = true, assemble = false)
            result shouldNotBe null
            val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
            val lines = asm.lines().map { it.trim() }
            lines.any { it == "p8b_main.p8t_Big.p8v_pad RS.B 300" } shouldBe true
            lines.any { it == "p8b_main.p8t_Big.p8v_val RS.W 1" } shouldBe true
            lines.any { it == "p8b_main.p8t_Big_size RS.B 0" } shouldBe true
        }
    }

    test("status flag return is saved and register return read first on m68k") {
        // Regression test: a multi-assign returning both a status flag and a register value
        // used to let the flag extraction (which uses D0 as scratch for ROXL) clobber the
        // register return. The single flag is now extracted first, before anything can
        // clobber the status bits, so no PUSHST/POPST is needed at all.
        val src = """
main {
    inline asmsub f(ubyte arg @D0) -> bool @Pc, ubyte @D0 {
        %asm {{
            moveq #42, d0
            cmp.b #42, d0
        }}
    }

    sub start() {
        bool c
        ubyte v
        c, v = f(42)
    }
}
"""
        val result = compileText(Qemu68kTarget(), optimize = false, src, outputDir, writeAssembly = true, assemble = false, irComments = true)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
        // scope to the start subroutine region
        val start = asm.indexOf("; ---- Subroutine: p8b_main.p8s_start")
        val end = asm.indexOf("; ---- Subroutine:", start + 1).let { if (it < 0) asm.length else it }
        val lines = asm.substring(start, end).lines().map { it.trim() }
        // no PUSHST/POPST needed anymore, no d0 round-trip
        lines.count { it == "move  ccr,-(sp)" } shouldBe 0
        lines.count { it == "move  (sp)+,ccr" } shouldBe 0
        lines.count { it == "move  ccr, d0" } shouldBe 0
        lines.count { it == "move.b  d0, -(sp)" } shouldBe 0
        // the flag extraction (roxl) now comes before the register return read (loadhr)
        val loadhrIdx = lines.indexOfFirst { it.startsWith("; loadhr.b") }
        val roxlIdx = lines.indexOfFirst { it.contains("roxl") }
        loadhrIdx shouldBeGreaterThan -1
        roxlIdx shouldBeGreaterThan -1
        (roxlIdx < loadhrIdx) shouldBe true
    }

    test("struct type symbols are emitted in the header before program start") {
        val src = """
main {
    struct Point {
        ubyte x
        ubyte y
    }
    ^^Point @shared p
    sub start() {
        p.x = 1
    }
}
"""
        val result = compileText(Qemu68kTarget(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
        val lines = asm.lines().map { it.trim() }
        val sizeIdx = lines.indexOfFirst { it == "p8b_main.p8t_Point_size RS.B 0" }
        val startIdx = lines.indexOfFirst { it == "prog8_program_start:" }
        sizeIdx shouldBeGreaterThan -1
        startIdx shouldBeGreaterThan -1
        (sizeIdx < startIdx) shouldBe true
    }

    test("subroutine calling assembly that overwrites a5 keeps the static convention") {
        // A5 is the frame pointer of a framed subroutine. An asmsub that clobbers it without
        // preserving it would silently invalidate the caller's frame slots (and its `unlk a5`),
        // so such a caller must not be given a stack frame at all.
        val src = """
main {
    inline asmsub clobberframepointer() {
        %asm {{
            moveq #1, d0
            lea.l some_label(PC),a5
some_label:
            rts
        }}
    }

    sub start() {
        ubyte localvar
        clobberframepointer()
        localvar = 1
    }
}
"""
        val result = compileText(Amiga500Target(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
        val start = asm.indexOf("; ---- Subroutine: p8b_main.p8s_start")
        val end = asm.indexOf("; End of subroutine: p8b_main.p8s_start")
        val lines = asm.substring(start, end).lines().map { it.trim() }
        lines.none { it.startsWith("link  a5") } shouldBe true
        lines.none { it.startsWith("unlk") } shouldBe true
        // the local keeps its static cell, so no frame-relative access at all
        lines.any { it.contains("p8b_main.p8s_start.p8v_localvar") } shouldBe true
    }

    test("subroutine calling assembly that preserves a5 gets a stack frame") {
        // the same program, but the asmsub saves and restores a5, so the frame stays valid
        val src = """
main {
    inline asmsub preserveframepointer() {
        %asm {{
            move.l a5,-(sp)
            moveq #1, d0
            lea.l some_label(PC),a5
some_label:
            move.l (sp)+,a5
            rts
        }}
    }

    sub start() {
        ubyte[1] localvar
        preserveframepointer()
        localvar[0] = 1
    }
}
"""
        val result = compileText(Amiga500Target(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
        val start = asm.indexOf("; ---- Subroutine: p8b_main.p8s_start")
        val end = asm.indexOf("; End of subroutine: p8b_main.p8s_start")
        val lines = asm.substring(start, end).lines().map { it.trim() }
        lines.count { it.startsWith("link  a5") } shouldBe 1
        lines.count { it.startsWith("unlk") } shouldBe 1
        lines.any { it.contains("-1(a5)") } shouldBe true
    }

    test("custom.grab_system preserves the frame pointer register a5") {
        // grab_system needs a5 to pass the VBR-reading helper to exec.Supervisor(), and A5 is now
        // the frame pointer of the calling subroutine, so it must be saved and restored.
        val src = """
%import custom

main {
    sub start() {
        custom.grab_system(true)
        custom.restore_system()
    }
}
"""
        val result = compileText(Amiga500Target(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
        val grab = asm.substring(asm.indexOf("custom.grab_system:"), asm.indexOf("; End of subroutine: custom.grab_system"))
        grab.lines().map { it.substringBefore(';').trim() }.let { lines ->
            lines.count { it == "move.l  a5,-(sp)" } shouldBe 1
            lines.count { it.startsWith("move.l") && it.endsWith("(sp)+,a5") } shouldBe 1
        }
    }

    test("adpcm stereo block decoder preserves the frame pointer register a5") {
        // the stereo loop kernel uses A5 as its outer loop counter, but A5 is now the frame pointer
        // of every framed Prog8 subroutine, so it must save and restore it around the loop.
        val src = """
%import adpcm

main {
    pointer inbuf = memory("inbuf", 256, 0)
    pointer outbuf = memory("outbuf", 1024, 0)

    sub start() {
        adpcm.decode_block_stereo(inbuf, outbuf)
    }
}
"""
        val result = compileText(Amiga500Target(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
        val kernel = asm.substring(
            asm.indexOf("p8b_adpcm.p8s_decode_block_stereo_loop:"),
            asm.indexOf("; End of subroutine: p8b_adpcm.p8s_decode_block_stereo_loop")
        )
        kernel.lines().map { it.substringBefore(';').trim() }.let { lines ->
            lines.count { it == "move.l  a5,-(sp)" } shouldBe 1
            lines.count { it == "move.l  (sp)+,a5" } shouldBe 1
        }
        // its Prog8 caller passes both parameters in registers and has no locals, so it needs no frame
        asm.contains("; ---- Subroutine: p8b_adpcm.p8s_decode_block_stereo ----") shouldBe true
        val stereo = asm.substring(
            asm.indexOf("p8b_adpcm.p8s_decode_block_stereo:"),
            asm.indexOf("; End of subroutine: p8b_adpcm.p8s_decode_block_stereo")
        )
        stereo.lines().none { it.trim().startsWith("link  a5") } shouldBe true
    }

    test("containment check on arrays larger than 255 elements uses word-length counter") {
        // Regression test: the IR used a byte-length register for array contains syscalls,
        // which crashed for lengths > 255 and produced false negatives on VM/m68k targets.
        val src = """
main {
    bool @shared bfound
    bool @shared wfound

    sub start() {
        ubyte[300] @shared barr
        barr[260] = 42
        bfound = 42 in barr

        word[300] @shared warr
        warr[280] = 3000
        wfound = 3000 in warr
    }
}
"""
        val result = compileText(Qemu68kTarget(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
        val lines = asm.lines().map { it.substringBefore(';').trim() }
        // The m68k backend must load the length as a word and use dbra (word counter),
        // not a single-byte loop counter.
        lines.any { it.startsWith("move.w") && it.endsWith(",d1") } shouldBe true
        lines.count { it.startsWith("dbra  d1,.ac_loop_") } shouldBe 2
    }

    test("inline struct array initializers do not emit redundant instances on m68k") {
        // m68k counterpart of the 6502 duplicate-struct-instance bug: element instances of an
        // inline struct array are emitted as raw bytes in the array's data, so no standalone
        // copy of them may be emitted (only the named instance variable's copy remains).
        val src = """
main {
    struct Command {
        pointer name
        ubyte parms
        ubyte handler
    }

    sub start() {
        Command[] commands = [
            ["arc", 2, 1],
            ["back", 1, 2]
        ]
        ^^Command x = ["second", 2, 1]
        x.parms++
        ^^Command cmd = &commands[1]
        cmd.parms++
    }
}
"""
        val result = compileText(Qemu68kTarget(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
        val instanceSection = asm.lines().map { it.trim() }
            .dropWhile { !it.startsWith("; struct instances with initial values") }
            .takeWhile { !it.startsWith("section") }
        val instanceLabels = instanceSection.filter { it.startsWith("prog8_struct_instances.") && it.endsWith(":") }
        instanceLabels.size shouldBe 1
        instanceSection.count { it.startsWith("dc.l") } shouldBe 1
        instanceSection.any { "string_3" in it } shouldBe true
    }

    test("address of indexed struct field array through a struct pointer compiles") {
        // regression: &bm.Planes[idx] used to crash the IR codegen with a NullPointerException
        // (ExpressionGen.translate(PtAddressOf) assumed children[0] is a plain identifier, but
        // for a pointer-deref base the node holds [index, deref]).
        val src = """
main {
    struct Bitmap {
        pointer[8] Planes
    }
    ^^Bitmap bm
    ^^pointer saved
    sub start() {
        ubyte idx = 2
        saved = &bm.Planes[idx]
        saved = &bm.Planes[0]
    }
}
"""
        compileText(Amiga500Target(), optimize = false, src, outputDir, writeAssembly = true, assemble = false) shouldNotBe null
        compileText(Amiga500Target(), optimize = true, src, outputDir, writeAssembly = true, assemble = false) shouldNotBe null
    }

    test("register argument passing uses d0/d1 and a0/a1 with remaining arguments on the stack") {
        val src = $$"""
main {
    sub add2(ubyte a, ubyte b) -> ubyte { return a + b }
    sub mix4(ubyte a, ubyte b, ubyte c, ubyte d) -> ubyte { return a + b + c + d }
    sub ptrs(^^ubyte p, ^^ubyte q, ^^ubyte r) -> ubyte { return p[0] + q[0] + r[0] }
    sub start() {
        ubyte x = add2(1, 2)
        ubyte y = mix4(1, 2, 3, 4)
        ^^ubyte p = $c000
        ^^ubyte q = $c001
        ^^ubyte r = $c002
        ubyte z = ptrs(p, q, r)
        if x + y + z == 0
            x = 1
    }
}
"""
        val result = compileText(Amiga500Target(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()

        val add2 = subAsm(asm, "p8b_main.p8s_add2")
        add2.none { it.startsWith("link ") || it.startsWith("unlk") } shouldBe true
        add2.any { it.startsWith("move") && Regex("""\bd0,""").containsMatchIn(it) } shouldBe true
        add2.any { it.startsWith("move") && Regex("""\bd1,""").containsMatchIn(it) } shouldBe true

        val mix4 = subAsm(asm, "p8b_main.p8s_mix4")
        mix4.any { it == "link  a5,#0" } shouldBe true
        mix4.any { it.contains("10(a5)") } shouldBe true
        mix4.any { it.contains("8(a5)") } shouldBe true
        mix4.any { it.startsWith("move") && Regex("""\bd0,""").containsMatchIn(it) } shouldBe true
        mix4.any { it.startsWith("move") && Regex("""\bd1,""").containsMatchIn(it) } shouldBe true

        val ptrs = subAsm(asm, "p8b_main.p8s_ptrs")
        ptrs.any { it.startsWith("move") && Regex("""\ba0,""").containsMatchIn(it) } shouldBe true
        ptrs.any { it.startsWith("move") && Regex("""\ba1,""").containsMatchIn(it) } shouldBe true
        ptrs.any { it.contains("8(a5)") } shouldBe true
        ptrs.none { it.contains("10(a5)") || it.contains("12(a5)") } shouldBe true

        val start = subAsm(asm, "p8b_main.p8s_start")
        start.count { it.contains(",-(sp)") && !it.startsWith("movem") } shouldBe 3   // c/d of mix4 and r of ptrs
        start.count { it == "addq.l  #4,sp" } shouldBe 2
        start.any { it == "moveq  #1,d0" } shouldBe true
        start.any { it == "moveq  #2,d1" } shouldBe true
        start.any { it.startsWith("movea.l") && it.endsWith(",a0") } shouldBe true
        start.any { it.startsWith("movea.l") && it.endsWith(",a1") } shouldBe true
    }

    test("register argument passing uses fp0/fp1 with remaining float arguments on the stack") {
        val src = """
%option enable_floats
main {
    sub floats(float a, float b, float c) -> float {
        return a + b + c
    }
    sub start() {
        float a = 1.5
        float b = 2.5
        float c = 3.0
        float r = floats(a, b, c)
        if r < 0.0
            r = 0.0
    }
}
"""
        val result = compileText(Amiga500Target(), optimize = false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()

        val floats = subAsm(asm, "p8b_main.p8s_floats")
        floats.any { Regex("""fmove(?:\.s)?\s+fp0,""").containsMatchIn(it) } shouldBe true
        floats.any { Regex("""fmove(?:\.s)?\s+fp1,""").containsMatchIn(it) } shouldBe true
        floats.any { it.contains("8(a5)") } shouldBe true
        floats.none { it.contains("10(a5)") || it.contains("12(a5)") } shouldBe true

        val start = subAsm(asm, "p8b_main.p8s_start")
        start.any { it.startsWith("fmove") && it.endsWith(",fp0") } shouldBe true
        start.any { it.startsWith("fmove") && it.endsWith(",fp1") } shouldBe true
        start.count { it.startsWith("fmove.s") && it.contains(",-(sp)") } shouldBe 1
        start.any { it == "addq.l  #4,sp" } shouldBe true
    }

    test("initialized module pointer variables get 4 aligned bytes in m68k data section") {
        // Regression test: typed pointers used to fall into the 1-byte 'dc.b 0' fallback in
        // emitInitializedVariable, corrupting adjacent variables via 32-bit move.l accesses.
        val src = $$"""
main {
    ^^ubyte cursor = $e47c
    ^^uword wptr = $1234
    ^^ubyte @zp zptr = 0
    str name = "        "
    ubyte after = 7
    ^^ubyte bssptr
    pointer generic = $4321

    sub start() {
        cursor = $e47c
        wptr = 1
        zptr = 2
        after = name[0]
        name[0] = 0
        bssptr = cursor
        generic = 99
        if after == 0
            sys.exit(1)
        sys.exit(0)
    }
}
"""
        for(target in listOf(Amiga500Target(), Qemu68kTarget())) {
            val result = compileText(target, optimize = false, src, outputDir, writeAssembly = true, assemble = false)
            result shouldNotBe null
            val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
            val lines = asm.lines().map { it.substringBefore(';').trim() }

            val expectedData = mapOf(
                "p8b_main.p8v_cursor:" to "dc.l  58492",
                "p8b_main.p8v_wptr:" to "dc.l  4660",
                "p8b_main.p8v_zptr:" to "dc.l  0",
                "p8b_main.p8v_generic:" to "dc.l  17185"
            )
            for((label, dc) in expectedData) {
                val idx = lines.indexOf(label)
                (idx >= 1) shouldBe true
                lines[idx - 1] shouldBe "cnop  0,4"
                lines[idx + 1] shouldBe dc
            }

            val bssIdx = lines.indexOf("p8b_main.p8v_bssptr:")
            (bssIdx >= 0) shouldBe true
            lines[bssIdx + 1] shouldBe "ds.b  4"

            val nameIdx = lines.indexOf("p8b_main.p8v_name:")
            (nameIdx >= 0) shouldBe true
            lines[nameIdx + 1].startsWith("dc.b  32,") shouldBe true
        }
    }

    test("status flag save/restore is a clean compile error on the 68000 instead of a crash") {
        val src = """
main {
  extsub 5000 = carryflag() -> bool @Pc, bool @Pn, bool @Pv, bool @Pz
  sub start() {
    bool @shared a, b, c, d
    a, b, c, d = carryflag()
  }
}
"""
        val errors = ErrorReporterForTests()
        compileText(Amiga500Target(), true, src, outputDir, errors = errors, assemble = false) shouldBe null
        errors.errors.any { it.contains("68000 cpu cannot save/restore the status bits") } shouldBe true

        for (target in listOf(Amiga1200Target(), Qemu68kTarget())) {
            compileText(target, true, src, outputDir, assemble = false) shouldNotBe null
        }
    }

    test("amiga500 subroutine calling an unknown extsub does not save FPU registers") {
        // The conservative callee-save for an unknown extsub must not include fp2-fp7 when the
        // program has no float code: that would emit 68881 instructions a plain 68000 can't run.
        val src = """
main {
  extsub 5000 = carryflag() -> bool @Pc
  sub start() {
    bool @shared b
    b = carryflag() == false
    if carryflag() == false {
      b = true
    }
  }
}
"""
        val result = compileText(Amiga500Target(), true, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
        asm shouldNotContain "fmovem"
        asm shouldNotContain "fmove"
    }

    test("amiga500 program with float code is assembled with the FPU enabled") {
        val src = """
main {
  struct S { bool b  float f }
  sub start() {
    S @shared inst
    inst.b = true
    inst.f = 1.5
  }
}
"""
        val result = compileText(Amiga500Target(), true, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
        asm shouldContain "-m68881"
        asm shouldContain "fmove"
    }
})
