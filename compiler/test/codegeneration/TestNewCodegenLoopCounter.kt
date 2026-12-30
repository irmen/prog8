package prog8tests.codegeneration

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldNotBe
import prog8.code.target.C64Target
import prog8tests.helpers.compileText
import prog8tests.helpers.simulate
import java.nio.file.Files

class TestNewCodegenLoopCounter: FunSpec({
    val outputDir = Files.createTempDirectory("prog8test_loopcounter")

    test("repeat loop with a conditional branch and indexed pointer store keeps its counter (new6502)") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            main {
                &ubyte hits = $0340
                &ubyte iters = $0341
                sub start() {
                    ubyte @shared ch = 1
                    uword @shared ptr = $2000
                    ubyte @shared x = 0
                    repeat 25 {
                        iters++
                        ptr[x] = ch
                        ptr += 40
                        ch++
                        if ch == 10 {
                            ch = 3
                            hits++
                        }
                    }
                }
            }
        """.trimIndent()
        val result = compileText(C64Target(), true, src, outputDir, newCodegen = true, writeAssembly = true)!!
        val machine = result.simulate()
        machine.assertMemory(0x0341, 25)
        machine.assertMemory(0x0340, 3)
    }

    test("repeat loop with constant count above 256 uses a 16-bit counter (new6502)") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            main {
                &uword total = $0340
                &uword nested = $0342
                sub start() {
                    total = 0
                    nested = 0
                    repeat 1000 {
                        total++
                    }
                    repeat 3 {
                        repeat 300 {
                            nested++
                        }
                    }
                }
            }
        """.trimIndent()
        val result = compileText(C64Target(), true, src, outputDir, newCodegen = true, writeAssembly = true)!!
        val machine = result.simulate(maxCycles = 1_000_000)
        machine.assertMemory(0x0340, 1000 and 0xff)
        machine.assertMemory(0x0341, 1000 shr 8)
        machine.assertMemory(0x0342, 900 and 0xff)
        machine.assertMemory(0x0343, 900 shr 8)
    }

    test("repeat 65536 compiles and assembles with new6502") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            main {
                ubyte @shared x
                sub start() {
                    repeat 65536 { x++ }
                }
            }
        """.trimIndent()
        compileText(C64Target(), false, src, outputDir, newCodegen = true, writeAssembly = true) shouldNotBe null
    }
})
