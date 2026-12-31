package prog8tests.codegeneration

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import prog8.code.core.ICompilationTarget
import prog8.code.target.Amiga500Target
import prog8.code.target.Qemu68kTarget
import prog8tests.helpers.ErrorReporterForTests
import prog8tests.helpers.compileText
import kotlin.io.path.readText

/**
 * Regression tests for the m68k initialized-data bugs (BUG-M1..BUG-M4 in varbugs.md).
 * The assembly is only inspected as text, so vasm does not have to be installed.
 */
class TestM68kInitializedData : FunSpec({
    val outputDir = tempdir().toPath()
    val m68kTargets = listOf<ICompilationTarget>(Amiga500Target(), Qemu68kTarget())

    fun asmLines(src: String, target: ICompilationTarget): List<String> {
        val result = compileText(target, false, src, outputDir, writeAssembly = true, assemble = false)
        result shouldNotBe null
        val asm = result!!.compilationOptions.outputDir.resolve("${result.compilerAst.name}.asm").readText()
        return asm.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun List<String>.indexOfLine(prefix: String): Int = indexOfFirst { it.startsWith(prefix) }

    fun List<String>.indexOfLastSection(prefix: String): Int =
        indices.lastOrNull { this[it].startsWith(prefix) } ?: -1

    test("initialized data is emitted in the .data section instead of the code section") {
        val src = """
            main {
                ubyte @shared counter = 42
                str @shared greeting = "hello"
                ubyte[4] @shared table = [1,2,3,4]
                sub start() {
                    counter += 1
                }
            }"""
        for (target in m68kTargets) {
            val lines = asmLines(src, target)
            val dataSection = lines.indexOfLine("section  .data,data")
            val firstVariable = lines.indexOfLine("p8b_main.p8v_counter:")
            val backToCode = lines.indexOfLastSection("section  .text,code  ; back to code section")
            (dataSection >= 0) shouldBe true
            (firstVariable >= 0) shouldBe true
            (backToCode >= 0) shouldBe true
            (dataSection < firstVariable) shouldBe true
            (firstVariable < backToCode) shouldBe true
        }
    }

    test("chip ram initialized data is followed by the normal data section") {
        val src = """
            chip {
                %option amiga_chipram
                ubyte[4] @shared chipinit = [1,2,3,4]
                ubyte @shared chipplain
                sub dochip() { chipinit[0] = 9 }
            }
            main {
                ubyte @shared normal = 7
                sub start() {
                    chip.dochip()
                    normal += 1
                }
            }"""
        val lines = asmLines(src, Amiga500Target())
        val chipSection = lines.indexOfLine("section  data_c,data,chip")
        val chipData = lines.indexOfLine("p8b_chip.p8v_chipinit:")
        val normalSection = lines.indexOfLine("section  .data,data")
        val normalData = lines.indexOfLine("p8b_main.p8v_normal:")
        (0 <= chipSection && chipSection < chipData) shouldBe true
        (chipData < normalSection && normalSection < normalData) shouldBe true
    }

    test("initialized data is packed by descending alignment then size") {
        val src = """
            %option enable_floats
            main {
                ubyte @shared filler = 1
                str @shared label5 = "abcde"
                long[4] @shared larr = [1,2,3,4]
                long @shared lbig = 100000
                uword[3] @shared warr = [1,2,3]
                long[4] @shared bssArr
                float @shared fv = 1.5
                sub start() {
                    filler += 1
                    lbig += larr[0]
                    fv += 1.0
                    warr[0] += lbig as uword
                }
            }"""
        for (target in m68kTargets) {
            val lines = asmLines(src, target)
            val dataStart = lines.indexOfLine("section  .data,data")
            val dataEnd = lines.indexOfFirst { it.startsWith("section  .text,code  ; back to code") }
            (dataStart >= 0 && dataEnd > dataStart) shouldBe true
            val data = lines.subList(dataStart, dataEnd)

            fun labelIndex(label: String): Int =
                data.indexOfFirst { it == "p8b_main.p8v_$label:" }
            fun directiveBefore(label: String): String = data[labelIndex(label) - 1]

            // 4-aligned items sort before 2-aligned, and 2-aligned before the byte scalar last;
            // within a class, largest first (larr 16 bytes precedes the 4-byte scalars)
            (labelIndex("larr") < labelIndex("lbig")) shouldBe true
            (labelIndex("lbig") < labelIndex("fv")) shouldBe true
            (labelIndex("fv") < labelIndex("label5")) shouldBe true
            (labelIndex("label5") < labelIndex("warr")) shouldBe true
            (labelIndex("warr") < labelIndex("filler")) shouldBe true

            directiveBefore("larr") shouldBe "cnop  0,4"
            directiveBefore("label5") shouldBe "cnop  0,2"
            // the byte scalar needs no align directive: it packs against the preceding data
            directiveBefore("filler").startsWith("dc.") shouldBe true

            // arrays of 4-byte elements need a 4-aligned base even in BSS
            val bssArrIdx = lines.indexOfFirst { it == "p8b_main.p8v_bssArr:" }
            (bssArrIdx >= 0) shouldBe true
            lines[bssArrIdx - 1] shouldBe "cnop  0,4"
        }
    }

    test("initialized float arrays emit ieee single floats instead of truncated integers") {
        val src = """
            %option enable_floats
            main {
                float[2] @shared aflt = [1.5, 2.5]
                float @shared sflt = 1.5
                sub start() {
                    sflt += 1.0
                }
            }"""
        for (target in m68kTargets) {
            val lines = asmLines(src, target)
            val floatData = lines.filter { it.startsWith("dc.s") }
            floatData.any { it.contains("1.5") } shouldBe true
            floatData.any { it.contains("2.5") } shouldBe true
            // the array elements must not fall into the integer array path
            lines.none { Regex("^dc\\.l\\s+1\\s*,\\s*2\\s*$").matches(it) } shouldBe true
        }
    }

    test("struct arrays with a float field compile and emit ieee single floats") {
        val src = """
            %option enable_floats
            main {
                struct Mix {
                    ubyte a
                    uword b
                    long c
                    float f
                }
                Mix[2] @shared amix = [[1, 2, 3, 4.0], [5, 6, 7, 8.0]]
                sub start() {
                    amix[0].f = 1.0
                }
            }"""
        for (target in m68kTargets) {
            val lines = asmLines(src, target)
            val floatData = lines.filter { it.startsWith("dc.s") }
            floatData.size shouldBe 2
            floatData[0] shouldContain "4"
            floatData[1] shouldContain "8"
        }
    }

    test("arrays of addresses must be declared with pointer element type") {
        val addressArray = """
            main {
                uword @shared w = 1234
                uword target = 99
                uword[2] @shared auwptr = [&target, &w]
                sub start() {
                    w += auwptr[0]
                }
            }"""
        for (target in m68kTargets) {
            val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
            compileText(target, false, addressArray, outputDir, writeAssembly = true, assemble = false, errors = errors) shouldBe null
            errors.errors.single() shouldContain "but is initialized with addresses"
        }
    }

    test("float arrays and float struct fields cannot be initialized with addresses") {
        val floatArray = """
            %option enable_floats
            main {
                uword @shared w = 1234
                float[2] @shared fa = [&w, 1.0]
                sub start() { fa[0] = 1.0 }
            }"""
        val floatField = """
            %option enable_floats
            main {
                uword @shared w = 1234
                struct Mix {
                    ubyte a
                    float f
                }
                Mix @shared ms = [1, &w]
                sub start() { ms.f = 1.0 }
            }"""
        for (target in m68kTargets) {
            for (src in listOf(floatArray, floatField)) {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(target, false, src, outputDir, writeAssembly = true, assemble = false, errors = errors) shouldBe null
                errors.errors.single() shouldContain "constant numeric value"
            }
        }
    }

    test("pointer arrays use four byte elements, numeric word arrays stay two bytes") {
        val src = """
            main {
                uword @shared w = 1234
                uword target = 99
                uword[3] @shared nums = [1,2,3]
                pointer[2] @shared pptr = [&target, &w]
                str[2] @shared sa = ["one", "two"]
                sub start() {
                    w += nums[1] + (pptr[1] as uword)
                }
            }"""
        for (target in m68kTargets) {
            val lines = asmLines(src, target)

            fun dataDirectiveOf(label: String): String {
                val at = lines.indexOfFirst { it.endsWith("$label:") }
                (at >= 0) shouldBe true
                return lines[at + 1]
            }

            dataDirectiveOf("p8b_main.p8v_nums").startsWith("dc.w") shouldBe true
            dataDirectiveOf("p8b_main.p8v_pptr").startsWith("dc.l") shouldBe true
            dataDirectiveOf("p8b_main.p8v_sa").startsWith("dc.l") shouldBe true
        }
    }
})
