package prog8tests.codegeneration

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import prog8.code.target.C64Target
import prog8.code.target.Cx16Target
import prog8tests.helpers.*
import java.nio.file.Files
import kotlin.io.path.readText


class TestNewCodegenBugs : FunSpec({
    val outputDir = Files.createTempDirectory("prog8test")

    test("float memory += / -= constant (ADDIM/SUBIM) compiles and emits correct sequences") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            %import floats
            main {
                &ubyte result = $0340
                sub start() {
                    float @shared f = 1.0
                    f += 0.5
                    f -= 0.25
                    f += 10.0
                    f -= 0.25
                    if f == 11.0 {
                        result = 1
                    } else {
                        result = 2
                    }
                }
            }
        """.trimIndent()
        // with optimize=false the whole floats library (incl. atan2's `atn += pi`)
        // is kept alive, which is what originally triggered the ADDIM crash
        val compileResult = compileText(C64Target(), false, src, outputDir, newCodegen = true, writeAssembly = true)!!
        val asm = compileResult.compilationOptions.outputDir.resolve(compileResult.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }
        // each ADDIM emits MOVFM + FADD + MOVMF, each SUBIM emits push/pop + FSUBT + MOVMF
        fun sequenceAfter(marker: String, window: Int, instruction: String): Boolean =
            lines.withIndex().any { [i, line] ->
                line.contains(marker) && lines.drop(i + 1).take(window).any { it == instruction }
            }
        sequenceAfter("; addim.f", 10, "jsr  floats.FADD") shouldBe true
        sequenceAfter("; subim.f", 14, "jsr  floats.FSUBT") shouldBe true
    }

    test("BSS struct instance and union instance assemble and work correctly") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            main {
                struct S {
                    uword w
                }
                union U {
                    uword a
                    uword b
                }
                sub start() {
                    ^^S s = ^^S : []
                    ^^U u = ^^U : []
                    s^^.w = $1234
                    u^^.b = $beef
                    &ubyte result = $0340
                    if s^^.w == $1234 and u^^.b == $beef {
                        result = 1
                    } else {
                        result = 2
                    }
                }
            }
        """.trimIndent()
        val compileResult = compileText(C64Target(), false, src, outputDir, newCodegen = true, writeAssembly = true)!!
        // every generated code reference must use the emitted prog8_struct_instances_bss block
        val asm = compileResult.compilationOptions.outputDir.resolve(compileResult.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }
        lines.any { it == "prog8_struct_instances_bss  .block" } shouldBe true
        lines.none { !it.startsWith(";") && it.contains("prog8_struct_instances.main_") } shouldBe true
        val machine = compileResult.simulate()
        machine.assertMemory(0x340, 1)
    }

    test("initialized struct instance keeps float and long fields intact") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            %import floats
            main {
                struct P {
                    float x
                    ubyte y
                }
                struct L {
                    long n
                    ubyte b
                }
                sub start() {
                    ^^P p = ^^P : [1.5, 42]
                    ^^L l = ^^L : [123456, 7]
                    &ubyte result = $0340
                    if p^^.y == 42 and p^^.x == 1.5 and l^^.n == 123456 and l^^.b == 7 {
                        result = 1
                    } else {
                        result = 2
                    }
                }
            }
        """.trimIndent()
        val compileResult = compileText(C64Target(), false, src, outputDir, newCodegen = true, writeAssembly = true)!!
        val asm = compileResult.compilationOptions.outputDir.resolve(compileResult.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }
        lines.any { it.contains(".byte") && it.contains("[$81, $40, $00, $00, $00]") } shouldBe true
        lines.any { it.contains(".dint") && it.contains("123456") } shouldBe true
    }

    test("multiple status flag returns in one call don't clobber each other") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            main {
                inline asmsub flaga(ubyte arg @A) -> bool @Pc, bool @Pz, bool @Pn {
                    %asm {{
                        cmp #0
                    }}
                }
                inline asmsub flagb(ubyte arg @A) -> bool @Pc, bool @Pz, bool @Pn {
                    %asm {{
                        cmp #1
                    }}
                }

                &ubyte r1 = $0340
                &ubyte r2 = $0341
                &ubyte r3 = $0342
                &ubyte r4 = $0343

                sub start() {
                    bool c
                    bool z
                    bool n

                    c, z, n = flaga(0)      ; C=1 Z=1 N=0
                    r1 = 0
                    if c r1 += 1
                    if z r1 += 2
                    if n r1 += 4

                    c, z, n = flaga($80)    ; C=1 Z=0 N=1
                    r2 = 0
                    if c r2 += 1
                    if z r2 += 2
                    if n r2 += 4

                    c, z, n = flagb(0)      ; C=0 Z=0 N=1
                    r3 = 0
                    if c r3 += 1
                    if z r3 += 2
                    if n r3 += 4

                    c, z, n = flagb(1)      ; C=1 Z=1 N=0
                    r4 = 0
                    if c r4 += 1
                    if z r4 += 2
                    if n r4 += 4
                }
            }
        """.trimIndent()
        // the status extraction of one flag must not affect the other flags
        val expected = listOf(3, 5, 4, 3)
        for (optimize in listOf(false, true)) {
            val newResult = compileText(C64Target(), optimize, src, outputDir, newCodegen = true, writeAssembly = true)!!
            val newMachine = newResult.simulate()
            newMachine.assertMemory(0x340, expected[0])
            newMachine.assertMemory(0x341, expected[1])
            newMachine.assertMemory(0x342, expected[2])
            newMachine.assertMemory(0x343, expected[3])

            // the legacy codegen is the reference implementation and must produce the same values
            val legacyResult = compileText(C64Target(), optimize, src, outputDir, newCodegen = false, writeAssembly = false)!!
            val legacyMachine = legacyResult.simulate()
            legacyMachine.assertMemory(0x340, expected[0])
            legacyMachine.assertMemory(0x341, expected[1])
            legacyMachine.assertMemory(0x342, expected[2])
            legacyMachine.assertMemory(0x343, expected[3])
        }
    }

    test("status flag return does not clobber an A register return value") {
        // Regression test: in a multi-assign returning both a status flag and a byte in A,
        // the flag extraction (which uses A as scratch) used to destroy the byte return.
        // The single flag is now extracted first, before anything can clobber the
        // status bits, so no PUSHST/POPST (php/plp on 6502) is needed.
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000
            main {
                inline asmsub f(ubyte arg @A) -> bool @Pc, ubyte @A {
                    %asm {{
                        lda #42
                        cmp #42
                    }}
                }

                sub start() {
                    bool c
                    ubyte v
                    c, v = f(42)
                    main.v = v
                    main.c = c as ubyte
                }
                ubyte @shared v
                ubyte @shared c
            }
        """.trimIndent()
        // asm-text only, so this test does not require an external assembler
        val compileResult = compileText(C64Target(), false, src, outputDir, newCodegen = true, writeAssembly = true, assemble = false)!!
        val asm = compileResult.compilationOptions.outputDir.resolve(compileResult.compilerAst.name + ".asm").readText()
        // scope to the start subroutine region
        val start = asm.indexOf("; ---- Subroutine: p8b_main.p8s_start")
        val end = asm.indexOf("; ---- Subroutine:", start + 1).let { if (it < 0) asm.length else it }
        val lines = asm.substring(start, end).lines().map { it.trim() }
        // the flag extraction (lda #0) must happen before the register read (loadhr),
        // and no php/plp pair is needed anymore
        val loadhrIdx = lines.indexOfFirst { it.startsWith("; loadhr.b") }
        val flagLdaIdx = lines.indexOfFirst { it == "lda  #0" }
        loadhrIdx shouldBeGreaterThan -1
        flagLdaIdx shouldBeGreaterThan -1
        (flagLdaIdx < loadhrIdx) shouldBe true
        lines.count { it == "php" } shouldBe 0
        lines.count { it == "plp" } shouldBe 0
    }

    test("legacy 6502 word @AX/@AY return saves A across status flag extraction") {
        val src = $$"""
            %option no_sysinit
            main {
                asmsub fAX(ubyte a @A) -> bool @Pc, uword @AX {
                    %asm {{
                        lda #42
                        ldx #1
                        cmp #42
                        rts
                    }}
                }
                asmsub fAY(ubyte a @A) -> bool @Pc, uword @AY {
                    %asm {{
                        lda #42
                        ldy #1
                        cmp #42
                        rts
                    }}
                }
                sub start() {
                    bool c
                    uword w
                    c, w = fAX(1)
                    main.w = w
                    c, w = fAY(1)
                    main.w = w
                }
                uword @shared w
            }
        """.trimIndent()
        // asm-text only, so this test does not require an external assembler
        val compileResult = compileText(C64Target(), false, src, outputDir, newCodegen = false, writeAssembly = true, assemble = false)!!
        val asm = compileResult.compilationOptions.outputDir.resolve(compileResult.compilerAst.name + ".asm").readText()
        // scope to the start subroutine region (legacy asm delimits top-level subroutines with a "<name>\t.proc" label at column 0)
        val rawLines = asm.lines()
        val from = rawLines.indexOfFirst { it.startsWith("p8s_start\t.proc") }
        val to = rawLines.drop(from + 1).indexOfFirst { it.endsWith(".proc") && !it.startsWith(" ") && !it.startsWith("\t") }
            .let { if (it < 0) rawLines.size else from + 1 + it }
        val lines = rawLines.subList(from, to).map { it.trim() }
        // the flag extraction clobbers A, which holds the low byte of the word result,
        // so A must be saved with pha and restored with pla before the pair is stored
        lines.count { it == "pha" } shouldBe 2
        lines.count { it == "pla" } shouldBe 2
        val phaIdx = lines.indexOfFirst { it == "pha" }
        val flagIdx = lines.indexOfFirst { it == "lda  #0" }
        val plaIdx = lines.indexOfFirst { it == "pla" }
        // the first store of the word variable's low byte
        val staIdx = lines.indexOfFirst { it.startsWith("sta  ") && it.endsWith("p8v_w") }
        phaIdx shouldBeGreaterThan -1
        flagIdx shouldBeGreaterThan -1
        plaIdx shouldBeGreaterThan -1
        staIdx shouldBeGreaterThan -1
        (phaIdx < flagIdx) shouldBe true
        (flagIdx < plaIdx) shouldBe true
        (plaIdx < staIdx) shouldBe true
    }

    test("asmsub address in struct instance initializer is kept") {
        // regression: static initializer data was not a reachability root for asmsubs,
        // so the address-taken asmsub was removed and the next removal pass crashed
        // on the dangling initializer reference
        val src = $$"""
            main {
                struct Bridge { uword init  uword clear }
                Bridge bridge = [&stk.push8, &foo]
                uword @shared result
                sub foo() { }
                sub start() {
                    result = bridge.init
                }
            }
            stk {
                asmsub push8(ubyte value @A) clobbers(A) { %asm {{ rts }} }
            }
        """.trimIndent()
        val result = compileText(C64Target(), false, src, outputDir, newCodegen = true, writeAssembly = true)!!
        val asm = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }
        lines.any { it == "p8b_stk.p8s_push8  .proc" } shouldBe true
        lines.any { it == ".word  p8b_stk.p8s_push8" } shouldBe true
        lines.any { it == ".word  p8b_main.p8s_foo" } shouldBe true
    }

    test("sub and asmsub addresses in array initializer are kept") {
        val src = $$"""
            main {
                uword[2] table = [&stk.push8, &foo]
                uword @shared result
                sub foo() { }
                sub start() {
                    result = table[0]
                }
            }
            stk {
                asmsub push8(ubyte value @A) clobbers(A) { %asm {{ rts }} }
            }
        """.trimIndent()
        val result = compileText(C64Target(), false, src, outputDir, newCodegen = true, writeAssembly = true)!!
        val asm = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }
        lines.any { it == "p8b_stk.p8s_push8  .proc" } shouldBe true
        lines.count { it.contains("p8b_stk.p8s_push8") } shouldBeGreaterThan 1
        lines.count { it.contains("p8b_main.p8s_foo") } shouldBeGreaterThan 1
    }

    test("nested subroutines at depth 3 and 4 keep their real scope") {
        // regression: emitSubroutine emitted every descendant flat inside the outermost parent,
        // so grandchildren at depth >=3 were one scope level too high for 64tass
        val src = $$"""
            %zeropage basicsafe
            %option no_sysinit
            %launcher none
            main {
                &ubyte result = $0340
                sub start() {
                    result = 0
                    outer()
                    result += 2
                }
                sub outer() {
                    middle()
                    return
                    sub middle() {
                        inner()
                        return
                        sub inner() {
                            deepest()
                            asmhelper()
                            return
                            sub deepest() {
                                result += 40
                            }
                            asmsub asmhelper() clobbers(A) {
                                %asm {{
                                    nop
                                    rts
                                }}
                            }
                        }
                    }
                }
            }
        """.trimIndent()
        for (newCodegen in listOf(false, true)) {
            val result = compileText(Cx16Target(), false, src, outputDir,
                newCodegen = newCodegen, writeAssembly = true)!!
            val lines = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
                .lines().map { it.trim().replace(Regex("\\s+"), " ") }
            val middleIdx = lines.indexOfFirst { it == "p8s_middle .proc" }
            val innerIdx = lines.indexOfFirst { it == "p8s_inner .proc" }
            val deepestIdx = lines.indexOfFirst { it == "p8s_deepest .proc" }
            val asmhelperIdx = lines.indexOfFirst { it == "p8s_asmhelper .proc" }
            (middleIdx < innerIdx && innerIdx < deepestIdx && innerIdx < asmhelperIdx) shouldBe true
            result.simulate().assertMemory(0x340, 42)
        }
    }

    test("jump table has fixed 3-byte jmp stubs at +3+3n") {
        // regression: the SSA chunk splitter split the table at each jmp and the
        // peephole then deleted entries 2..N, so the table had a single stub;
        // on 65C02 emitUnconditionalBranch used to emit 2-byte bra instead
        val src = $$"""
            %output library
            %address $A000
            main {
                %jmptable (foo, bar, baz, qux, far)
                sub start() { filler() }
                sub foo() { }
                sub bar() { }
                sub baz() { }
                sub qux() { }
                sub filler() {
                    %asm {{
                        .fill 200, $ea
                    }}
                }
                sub far() { }
            }
        """.trimIndent()
        for (target in listOf(C64Target(), Cx16Target())) {
            val result = compileText(target, false, src, outputDir, newCodegen = true, writeAssembly = true)!!
            val binary = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".bin").toFile().readBytes()
            binary.size shouldBeGreaterThan 20
            // c64 library output carries the 2-byte load address prefix, cx16 library output does not
            val bin = if (binary[0] == 0x00.toByte() && binary[1] == 0xa0.toByte())
                binary.drop(2)
            else
                binary.asList()
            // jmp start at +0, then one 3-byte jmp stub per entry (including a far target)
            (0..15 step 3).forEach { offset -> bin[offset].toInt() and 0xff shouldBe 0x4c }
            val targets = (0..15 step 3).map { offset ->
                ((bin[offset + 1].toInt() and 0xff) shl 8) or (bin[offset + 2].toInt() and 0xff)
            }
            targets.distinct().size shouldBe 6
            // and the targets are kept in the output even though nothing else calls them
            val asm = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
            val lines = asm.lines().map { it.trim() }
            listOf("foo", "bar", "baz", "qux", "far").forEach { name ->
                lines.any { it == "p8b_main.p8s_$name  .proc" } shouldBe true
            }
        }
    }

    test("c64 library example builds with jump table ABI") {
        val libraryDir = assumeDirectory(workingDir, "../examples/c64/library")
        val result = compileFile(C64Target(), false, libraryDir, "thelibrary.p8", outputDir,
            writeAssembly = true, newCodegen = true)!!
        val bin = result.compilationOptions.outputDir.resolve("thelibrary.bin").toFile().readBytes()
        bin[2].toInt() and 0xff shouldBe 0x4c    // jmp start at the load address
        bin[5].toInt() and 0xff shouldBe 0x4c    // first jump table entry at +3
    }

    test("newcodegen BSS places @dirty in cleared BSS and groups unaligned vars before aligned ones") {
        val src = $$"""
            %option no_sysinit
            %launcher none

            main {
                ubyte[16] @align64 aligned_buf
                ubyte[10] @alignword word_buf
                ubyte[5] plain_buf
                long[4] @nozp @shared larr
                long[4] @nozp @shared marr

                &uword out_dloc = $0350
                &uword out_larr_addr = $0352
                &uword out_marr_addr = $0354
                &uword out_adloc_addr = $0356
                &ubyte out_done = $0358

                sub start() {
                    uword @dirty @nozp @shared adloc
                    out_dloc = adloc
                    out_adloc_addr = &adloc
                    larr[3] = $12345678
                    marr[3] = $23456789
                    plain_buf[0] = 1
                    aligned_buf[0] = plain_buf[0]
                    word_buf[0] = aligned_buf[0]
                    out_larr_addr = &larr
                    out_marr_addr = &marr
                    out_done = word_buf[0]
                }
            }
        """.trimIndent()

        for (optimize in listOf(false, true)) {
            val result = compileText(C64Target(), optimize, src, outputDir, newCodegen = true, writeAssembly = true, assemble = false)!!
            val asm = result.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").toFile().readText()
            val lines = asm.lines().map { it.substringBefore(';').trim() }

            val blocks = mutableListOf<Pair<String, MutableList<String>>>()
            var current: MutableList<String>? = null
            for (line in lines) {
                when {
                    line.startsWith(".section ") -> {
                        val body = mutableListOf<String>()
                        blocks.add(line.removePrefix(".section ").trim() to body)
                        current = body
                    }
                    line.startsWith(".send ") -> current = null
                    current != null -> current.add(line)
                }
            }

            val noClearLines = blocks.filter { it.first == "BSS_NOCLEAR" }.flatMap { it.second }
            noClearLines.any { it.contains("p8v_adloc") } shouldBe false
            noClearLines.any { it.startsWith("p8_regfile:") } shouldBe true

            val body = blocks.first { it.first == "BSS" && it.second.any { l -> l.contains("p8b_main.p8v_larr") } }.second
            val adlocIdx = body.indexOfFirst { it.startsWith("p8b_main.p8s_start.p8v_adloc ") }
            val larrIdx = body.indexOfFirst { it.startsWith("p8b_main.p8v_larr ") }
            val marrIdx = body.indexOfFirst { it.startsWith("p8b_main.p8v_marr ") }
            val plainIdx = body.indexOfFirst { it.startsWith("p8b_main.p8v_plain_buf ") }
            val wordIdx = body.indexOfFirst { it.startsWith("p8b_main.p8v_word_buf ") }
            val alignedIdx = body.indexOfFirst { it.startsWith("p8b_main.p8v_aligned_buf ") }

            (listOf(adlocIdx, larrIdx, marrIdx, plainIdx, wordIdx, alignedIdx).all { it >= 0 }) shouldBe true
            body[adlocIdx] shouldBe "p8b_main.p8s_start.p8v_adloc  .word  ?"
            body[larrIdx] shouldBe "p8b_main.p8v_larr  .fill  16"
            body[marrIdx] shouldBe "p8b_main.p8v_marr  .fill  16"
            marrIdx shouldBe larrIdx + 1

            // Unaligned variables (declared after the aligned arrays in source) come first;
            // aligned variables follow sorted ascending by alignment.
            (plainIdx < wordIdx && plainIdx < alignedIdx && wordIdx < alignedIdx) shouldBe true
            body[wordIdx - 1] shouldBe ".align  2"
            body[alignedIdx - 1] shouldBe ".align  ${'$'}40"
        }
    }

    test("block-level scalar initializers are full-width runtime stores, never 3-byte .long") {
        // On 6502 the numeric initializer of a block-level variable is re-applied at every program
        // start (variables.rst, technical.rst), so it is code in run_global_inits, not inline data;
        // the split must still cover every byte of the variable.
        val src = $$"""
            %option no_sysinit
            main {
                long @shared @nozp l = $12345678
                byte @shared @nozp sb = -5
                word @shared @nozp sw = -1234
                ubyte @shared @nozp ub = 200
                uword @shared @nozp uw = 60000
                sub start() {
                    ub = (sb as ubyte) + (sw as ubyte) + (l as ubyte) + (uw as ubyte)
                }
            }
        """.trimIndent()
        val compileResult = compileText(C64Target(), false, src, outputDir, newCodegen = true, writeAssembly = true)!!
        val asm = compileResult.compilationOptions.outputDir.resolve(compileResult.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }

        val begin = lines.indexOfFirst { it == "run_global_inits:" }
        begin shouldBeGreaterThan -1
        val init = lines.drop(begin + 1).takeWhile { it != "rts" }
        // -5 -> $fb, -1234 -> $fb2e, 60000 -> $ea60, $12345678 -> bytes 78 56 34 12
        listOf("lda  #251", "lda  #<64302", "lda  #>64302", "lda  #200", "lda  #<60000", "lda  #>60000",
               "lda  #<22136", "lda  #>22136", "lda  #52", "lda  #18").forEach { init shouldContain it }
        init.count { it.startsWith("sta") } shouldBe 10
        // the variables themselves are reserved at full width in bss
        lines.any { it.startsWith("p8b_main.p8v_l") && it.contains(".dint  ?") } shouldBe true
        lines.any { it.startsWith("p8b_main.p8v_uw") && it.contains(".word  ?") } shouldBe true
        // .long is only 3 bytes in 64tass and must never be used for these
        lines.none { it.split(Regex("\\s+")).contains(".long") } shouldBe true
    }

    test("an asmsub declared before the subroutines does not block the global initializer chain") {
        // linkChunks used to reject a block whose first child is an asmsub, which aborted the whole
        // compilation as soon as global initializers existed
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000
            main {
                inline asmsub plus1(ubyte arg @A) -> ubyte @A {
                    %asm {{
                        clc
                        adc #1
                    }}
                }
                ubyte @shared constant = 5
                uword @shared src1 = $1234
                uword @shared derived = &src1
                &ubyte outp = $3000
                sub start() {
                    outp = plus1(constant)
                }
            }
        """.trimIndent()
        val compileResult = compileText(C64Target(), true, src, outputDir, newCodegen = true, writeAssembly = true, assemble = false)
        compileResult shouldNotBe null
        val asm = compileResult!!.compilationOptions.outputDir.resolve(compileResult.compilerAst.name + ".asm").readText()
        val init = asm.lines().map { it.trim() }
        val begin = init.indexOfFirst { it == "run_global_inits:" }
        begin shouldBeGreaterThan -1
        init.drop(begin + 1).take(12).any { it.contains("p8b_main.p8v_constant") } shouldBe true
        init.drop(begin + 1).take(20).any { it.contains("p8b_main.p8v_derived") } shouldBe true
    }

    test("standalone struct with negative signed fields emits signed directives") {
        val src = $$"""
            %option no_sysinit
            main {
                struct S {
                    byte b
                    word w
                    long l
                }
                &ubyte result = $0340
                sub start() {
                    ^^S s = ^^S : [-5, -1234, -100000]
                    if s^^.b == -5 and s^^.w == -1234 and s^^.l == -100000
                        result = 1
                    else
                        result = 2
                }
            }
        """.trimIndent()
        val compileResult = compileText(C64Target(), false, src, outputDir, newCodegen = true, writeAssembly = true)!!
        val asm = compileResult.compilationOptions.outputDir.resolve(compileResult.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }

        fun emitsDirective(directive: String, value: String): Boolean =
            lines.any { line ->
                val parts = line.split(Regex("\\s+"))
                parts.size >= 2 && parts[0] == directive && parts[1] == value
            }

        emitsDirective(".char", "-5") shouldBe true
        emitsDirective(".sint", "-1234") shouldBe true
        emitsDirective(".dint", "-100000") shouldBe true
    }

    test("romable string/array initializers are emitted as inline data not dropped in bss") {
        val src = $$"""
            %option no_sysinit
            %option romable
            %launcher none
            %address $1000
            main {
                str @shared s = "abc"
                ubyte[3] @shared a = [1,2,3]
                byte[2] @shared sb = [-5, -6]
                word[2] @shared @nosplit sw = [-1234, -5678]
                long[2] @shared sl = [-100000, -200000]
                uword @shared w = 1234
                byte @shared b = -5
                word @shared w2 = -1234
                &ubyte result = $0340
                sub start() {
                    if a[1] == 2 and w == 1234 and s[0] != 0
                            and sb[0] == -5 and sb[1] == -6
                            and sw[0] == -1234 and sw[1] == -5678
                            and sl[0] == -100000 and sl[1] == -200000
                            and b == -5 and w2 == -1234
                        result = 1
                    else
                        result = 2
                }
            }
        """.trimIndent()

        // classic 6502 was always correct for romable; use it as the parity reference
        val classic = compileText(Cx16Target(), false, src, outputDir, newCodegen = false, writeAssembly = true, varsAddress = 0x8000u)!!
        val classicLines = classic.compilationOptions.outputDir
            .resolve(classic.compilerAst.name + ".asm").readText()
            .lines().map { it.trim() }
        classicLines.any { it.startsWith("p8v_a") && it.contains(".byte") } shouldBe true
        classicLines.any { it.startsWith("p8v_sb") && it.contains(".char") } shouldBe true
        classicLines.any { it.startsWith("p8v_sw") && it.contains(".sint") } shouldBe true
        classicLines.any { it.startsWith("p8v_sl") && it.contains(".dint") } shouldBe true

        // -newcodegen used to mark every romable variable inBss, zeroing out the string/array bytes
        val result = compileText(Cx16Target(), false, src, outputDir, newCodegen = true, writeAssembly = true, varsAddress = 0x8000u)!!
        val asm = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }

        // the byte array must be emitted as initialized .byte data, and never as a zeroed .fill
        lines.any { it.startsWith("p8b_main.p8v_a") && it.contains(".byte") } shouldBe true
        lines.none { it.startsWith("p8b_main.p8v_a") && it.contains(".fill") } shouldBe true
        // signed arrays must keep their values too (.char for signed bytes,
        // .sint for @nosplit word arrays, .dint for longs)
        lines.any { it.startsWith("p8b_main.p8v_sb") && it.contains(".char") } shouldBe true
        lines.any { it.startsWith("p8b_main.p8v_sw") && it.contains(".sint") } shouldBe true
        lines.any { it.startsWith("p8b_main.p8v_sl") && it.contains(".dint") } shouldBe true
        for (arr in listOf("p8v_sb", "p8v_sw", "p8v_sl")) {
            lines.none { it.startsWith("p8b_main.$arr") && it.contains(".fill") } shouldBe true
        }
        // the string label must be followed by .byte data (not a .fill in bss)
        val sIdx = lines.indexOfFirst { it.startsWith("p8b_main.p8v_s ") || it.startsWith("p8b_main.p8v_s\t") }
        (sIdx >= 0 && lines[sIdx + 1].startsWith(".byte")) shouldBe true
        lines.none { it.startsWith("p8b_main.p8v_s") && it.contains(".fill") } shouldBe true

        // runtime: the initializers must actually be readable
        val machine = result.simulate()
        machine.assertMemory(0x340, 1)
        val classicMachine = classic.simulate()
        classicMachine.assertMemory(0x340, 1)
    }

    test("romable zeropage array initializer gets runtime copy from inline shadow data") {
        val src = $$"""
            %option no_sysinit
            %option romable
            %launcher none
            %address $1000
            %zeropage basicsafe
            main {
                ubyte[2] @requirezp za = [7, 8]
                &ubyte result = $0340
                sub start() {
                    if za[0] == 7 and za[1] == 8
                        result = 1
                    else
                        result = 2
                }
            }
        """.trimIndent()

        val result = compileText(Cx16Target(), false, src, outputDir, newCodegen = true, writeAssembly = true, varsAddress = 0x8000u)!!
        val asm = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }
        // the initializer bytes must live in an inline shadow variable, the zp array itself is filled at runtime
        lines.any { it.startsWith("p8b_main.p8v_za_init_value") && it.contains(".byte") } shouldBe true

        val machine = result.simulate()
        machine.assertMemory(0x340, 1)
    }

    test("newcodegen inline initialized data groups explicitly aligned vars last, ascending") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            main {
                str @align64 @shared a1 = "alpha"
                ubyte[4] @shared u = [1,2,3,4]
                str @alignpage @shared a2 = "beta"
                ubyte[8] @shared v = [1,2,3,4,5,6,7,8]
                str @alignword @shared a3 = "gamma"
                ubyte[3] @shared t = [9,8,7]
                sub start() { }
            }
        """.trimIndent()
        val result = compileText(C64Target(), false, src, outputDir, newCodegen = true, writeAssembly = true, assemble = false)!!
        val asm = result.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").readText()
        val lines = asm.lines().map { it.substringBefore(';').trim() }
        fun idx(label: String) = lines.indexOfFirst { it.startsWith("p8b_main.p8v_$label") }

        // unaligned initialized vars stay in declaration order and pack without any align directives
        (idx("u") < idx("v") && idx("v") < idx("t")) shouldBe true
        // aligned vars move to the end in ascending alignment order, each with its single .align
        (idx("t") < idx("a3") && idx("a3") < idx("a1") && idx("a1") < idx("a2")) shouldBe true
        lines[idx("a3") - 1] shouldBe ".align  2"
        lines[idx("a1") - 1] shouldBe $$".align  $40"
        lines[idx("a2") - 1] shouldBe $$".align  $0100"
    }
})
