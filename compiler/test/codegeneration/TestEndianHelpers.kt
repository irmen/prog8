package prog8tests.codegeneration

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import prog8.code.target.Amiga500Target
import prog8.code.target.Cx16Target
import prog8.code.target.Qemu68kTarget
import prog8.code.target.VMTarget
import prog8.vm.VmRunner
import prog8tests.helpers.compileText
import prog8tests.helpers.simulate
import kotlin.io.path.readText

class TestEndianHelpers : FunSpec({

    val outputDir = tempdir().toPath()

    // expected result bytes for the helper checks, in the order the test program stores them
    val expectedResults = listOf(
        0x01, 0x23,                       // read_le_uword of 01 23
        0x23, 0x01,                       // read_be_uword of 01 23
        0x01, 0x23, 0x45, 0x67,            // read_le_long of 01 23 45 67
        0x67, 0x45, 0x23, 0x01,            // read_be_long of 01 23 45 67
        0x12, 0x34,                       // bswap16($1234)
        0x12, 0x34, 0x56, 0x78,            // bswap32($12345678)
        0x23, 0x01, 0x67, 0x45, 0xab, 0x89, 0xef, 0xcd,  // bswap16_array of the 8 data bytes
        0x45, 0x67, 0x01, 0x23, 0xcd, 0xef, 0x89, 0xab   // bswap32_array of the 8 data bytes
    )

    // A program that runs every endian helper and stores the results at the given base address.
    // The result area layout: w1, w2, l1, l2, bs16, bs32, arr1[8], arr2[8].
    fun checkProgram(base: Int, forSimulator: Boolean): String {
        fun a(offset: Int) = (base + offset).toString()
        return $$"""
            $${if (forSimulator) "%option no_sysinit\n%launcher none\n%address \$1000" else ""}

            main {
                $${if (forSimulator) "&ubyte poweroff = \$f203" else ""}
                &uword res_w1 = $${a(0)}
                &uword res_w2 = $${a(2)}
                &long  res_l1 = $${a(4)}
                &long  res_l2 = $${a(8)}
                &uword res_bs16 = $${a(12)}
                &long  res_bs32 = $${a(14)}
                &ubyte[8] res_arr1 = $${a(18)}
                &ubyte[8] res_arr2 = $${a(26)}

                sub start() {
                    ubyte[8] data = [$01, $23, $45, $67, $89, $ab, $cd, $ef]
                    ubyte i

                    res_w1 = sys.read_le_uword(&data)
                    res_w2 = sys.read_be_uword(&data)
                    res_l1 = sys.read_le_long(&data)
                    res_l2 = sys.read_be_long(&data)
                    res_bs16 = sys.bswap16($1234)
                    res_bs32 = sys.bswap32($12345678)

                    sys.bswap16_array(&data, 4)
                    for i in 0 to len(data)-1 {
                        res_arr1[i] = data[i]
                    }
                    sys.bswap32_array(&data, 2)
                    for i in 0 to len(data)-1 {
                        res_arr2[i] = data[i]
                    }
                    $${if (forSimulator) "poweroff = 1" else ""}
                }
            }
        """.trimIndent()
    }

    test("6502 classic codegen") {
        val src = checkProgram(0x0800, forSimulator = true)
        val result = compileText(Cx16Target(), true, src, outputDir)
        val machine = result!!.simulate()
        expectedResults.forEachIndexed { i, b -> machine.assertMemory(0x0800 + i, b) }
    }

    test("6502 new codegen") {
        val src = checkProgram(0x0800, forSimulator = true)
        val result = compileText(Cx16Target(), true, src, outputDir, newCodegen = true)
        val machine = result!!.simulate()
        expectedResults.forEachIndexed { i, b -> machine.assertMemory(0x0800 + i, b) }
    }

    test("virtual machine") {
        val src = checkProgram(0x8000, forSimulator = false)
        val result = compileText(VMTarget(), true, src, outputDir)
        result shouldNotBe null
        val irFile = result!!.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        VmRunner().runAndTestProgram(irFile.readText(), quiet = true) { vm ->
            expectedResults.forEachIndexed { i, b ->
                vm.memory.getUB((0x8000 + i).toUInt()).toInt() shouldBe b
            }
        }
    }

    test("pointer walking loop advances the pointer by exactly 2 (new codegen)") {
        // `pokew(p, x); p += 2` exercises the fusePointerPostInc fusion in the new 6502
        // codegen, which used to leave one of the two incm instructions behind and advanced
        // the pointer by 3 instead of 2. The bswap*_array helpers use this exact pattern.
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000

            main {
                &ubyte poweroff = $f203
                &uword[3] @nosplit res = $02

                sub start() {
                    uword[3] @nosplit buf
                    pointer p = &buf
                    pokew(p, $1234)
                    p += 2
                    pokew(p, $5678)
                    p += 2
                    pokew(p, $9abc)
                    ubyte i
                    for i in 0 to len(buf)-1 {
                        res[i] = buf[i]
                    }
                    poweroff = 1
                }
            }
        """.trimIndent()

        val result = compileText(Cx16Target(), true, src, outputDir, newCodegen = true)
        val machine = result!!.simulate()
        // stored little-endian: word 0 = 34 12, word 1 = 78 56, word 2 = bc 9a
        listOf(0x34, 0x12, 0x78, 0x56, 0xbc, 0x9a).forEachIndexed { i, b ->
            machine.assertMemory(0x02 + i, b)
        }
    }

    test("m68k endian helpers are inline assembly in the generated code") {
        val src = $$"""
            main {
                ubyte[8] data = [$01, $23, $45, $67, $89, $ab, $cd, $ef]
                uword w
                long l
                sub start() {
                    w = sys.read_le_uword(&data)
                    w = sys.read_be_uword(&data)
                    l = sys.read_le_long(&data)
                    l = sys.read_be_long(&data)
                    w = sys.bswap16(w)
                    l = sys.bswap32(l)
                    sys.bswap16_array(&data, 4)
                    sys.bswap32_array(&data, 2)
                }
            }
        """.trimIndent()

        for (target in listOf(Amiga500Target(), Qemu68kTarget())) {
            val result = compileText(target, true, src, outputDir, writeAssembly = true, assemble = false)
            result shouldNotBe null
            val asm = result!!.asmText()
            val statements = asm.lineSequence().map { it.trim() }.toSet()
            // the scalar helpers are inline asmsub, so they expand instead of being called
            for (helper in listOf("sys.bswap16", "sys.bswap32", "sys.read_le_uword", "sys.read_be_long")) {
                statements.any { it == "jsr  $helper" || it == "bsr  $helper" } shouldBe false
            }
            // the bulk helpers are ordinary subroutines
            asm shouldContain "sys.bswap16_array:"
            asm shouldContain "sys.bswap32_array:"
        }
    }

    test("m68k endian helper subroutines leave the frame pointer and library base alone") {
        val src = $$"""
            main {
                ubyte[8] data = [$01, $23, $45, $67, $89, $ab, $cd, $ef]
                sub start() {
                    sys.bswap16_array(&data, 4)
                    sys.bswap32_array(&data, 2)
                }
            }
        """.trimIndent()

        val result = compileText(Amiga500Target(), true, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.asmText()
        for (label in listOf("sys.bswap16_array:", "sys.bswap32_array:")) {
            val body = asm.substringAfter(label).substringBefore("rts")
            body shouldNotContain "a5"
            body shouldNotContain "a6"
            body shouldContain "dbra"
        }
    }
})

private fun prog8.compiler.CompilationResult.asmText(): String =
    compilationOptions.outputDir.resolve(compilerAst.name + ".asm").readText()
