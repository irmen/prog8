package prog8tests.compiler

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.concurrency.TestExecutionMode
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import prog8.code.core.ICompilationTarget
import prog8.code.core.OutputFiles
import prog8.code.target.*
import prog8.compiler.CompilationResult
import prog8.compiler.CompilerArguments
import prog8.compiler.compileProgram
import prog8tests.helpers.assumeDirectory
import prog8tests.helpers.cartesianProduct
import prog8tests.helpers.workingDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists


/**
 * ATTENTION: this is just kludge!
 * They are not really unit tests, but rather tests of the whole process,
 * from source file loading all the way through to running 64tass.
 *
 * IMPORTANT: The file size checks (cx16SizeOptimized, cx16SizeUnoptimized, etc.) are FRAGILE.
 * These tests should be SKIPPED during regular test runs.
 * Only run these tests explicitly when you have INTENTIONALLY changed the code generator
 * and need to update the expected file sizes ON USER REQUEST.
 * To skip these tests during normal development, do NOT run tests with "TestCompilerOnExamples" in the name.
 * To explicitly run these tests to update expected values:
 *   gradle :compiler:test --tests "prog8tests.compiler.TestCompilerOnExamplesCx16"
 */

/**
 * Data class to hold example name and expected output file sizes per target and optimization setting.
 * A size value of 0 means skip the size check for that configuration.
 */
private data class ExampleSizes(
    val name: String,
    val c64SizeOptimized: Int = 0,
    val c64SizeUnoptimized: Int = 0,
    val cx16SizeOptimized: Int = 0,
    val cx16SizeUnoptimized: Int = 0,
    val pet32SizeOptimized: Int = 0,
    val pet32SizeUnoptimized: Int = 0,
    val virtualInstrCountOptimized: Int = 0,
    val virtualInstrCountUnoptimized: Int = 0,
    val virtualRegCountOptimized: Int = 0,
    val virtualRegCountUnoptimized: Int = 0
)

private val examplesDir = assumeDirectory(workingDir, "../examples")

private fun compileTheThing(filepath: Path, optimize: Boolean, target: ICompilationTarget, outputDir: Path): CompilationResult? {
    val args = CompilerArguments(
        filepath,
        optimize,
        writeAssembly = true,
        warnSymbolShadowing = false,
        warnImplicitTypeCasts= false,
        quietAll = true,
        quietAssembler = true,
        showTimings = false,
        asmListfile = false,
        includeSourcelines = true,
        newCodegen = false,
        dumpVariables = false,
        dumpSymbols = false,
        varsHighBank = null,
        varsGolden = false,
        varsAddress = null,
        compilationTarget = target.name,
        breakpointCpuInstruction = null,
        printAst1 = false,
        printAst2 = false,
        ignoreFootguns = false,
        profilingInstrumentation = false,
        symbolDefs = emptyMap(),
        outputDir = outputDir
    )
    return compileProgram(args)
}

private fun prepareTestFiles(source: String, optimize: Boolean, target: ICompilationTarget): Pair<String, Path> {
    val searchIn = mutableListOf(examplesDir)
    when (target) {
        is C64Target -> searchIn.add(0, assumeDirectory(examplesDir, "c64"))
        is Cx16Target -> searchIn.add(0, assumeDirectory(examplesDir, "cx16"))
        is VMTarget -> searchIn.add(0, assumeDirectory(examplesDir, "virtual"))
        is C128Target -> searchIn.add(0, assumeDirectory(examplesDir, "c128"))
        is PETTarget -> searchIn.add(0, assumeDirectory(examplesDir, "pet"))
    }
    val filepath = searchIn.asSequence()
        .map { it.resolve("$source.p8") }
        .map { it.normalize() }
        .map { workingDir.relativize(it) }
        .first { it.exists() }
    val displayName = "${examplesDir.relativize(filepath)}: ${target.name}, optimize=$optimize"
    return Pair(displayName, filepath)
}

/**
 * Verifies the size of the compiled output file (.prg or .p8ir) against an expected value.
 * This helps detect any size changes in the compiler output - both increases (code bloat)
 * and decreases (possible broken optimization or missing code).
 * A small tolerance of ±5 bytes is allowed for minor non-deterministic variations.
 */
private fun verifyOutputFileSize(result: CompilationResult, expectedSize: Int) {
    val outputFile = OutputFiles.of(result.compilationOptions, result.compilerAst.name).programFile
    val actualSize = Files.size(outputFile).toInt()
    val tolerance = 5  // Allow ±5 bytes for minor non-deterministic variations
    if (actualSize < expectedSize - tolerance || actualSize > expectedSize + tolerance) {
        actualSize shouldBe expectedSize
    }
}

/**
 * Verifies the IR instruction count of the compiled .p8ir file against an expected value.
 * This is a stable metric that doesn't change based on source position comments.
 * Note: with unused-code pruning on by default, the optimized counts include pruned
 * library code; the unoptimized (-noopt) counts do not (pruning is skipped there too).
 * A small tolerance of ±5 instructions is allowed for minor non-deterministic variations.
 */
private fun verifyIrInstructionCount(result: CompilationResult, expectedCount: Int) {
    val actualCount = result.irInstructionCount
    val tolerance = 5  // Allow ±5 instructions for minor non-deterministic variations
    if (actualCount < expectedCount - tolerance || actualCount > expectedCount + tolerance) {
        actualCount shouldBe expectedCount
    }
}

private fun verifyIrRegisterCount(result: CompilationResult, expectedCount: Int) {
    val actualCount = result.irRegisterCount
    val tolerance = 5  // Allow ±5 registers for minor non-deterministic variations
    if (actualCount < expectedCount - tolerance || actualCount > expectedCount + tolerance) {
        actualCount shouldBe expectedCount
    }
}


class TestCompilerOnExamplesC64: FunSpec({

    this.blockingTest = true
    this.testExecutionMode = TestExecutionMode.LimitedConcurrency(kotlin.math.max(1, Runtime.getRuntime().availableProcessors()/2))

    val onlyC64 = cartesianProduct(
        listOf(
            ExampleSizes("balloonflight", c64SizeOptimized=1777, c64SizeUnoptimized=1836),
            ExampleSizes("banking", c64SizeOptimized=677, c64SizeUnoptimized=685),
            ExampleSizes("bdmusic-irq", c64SizeOptimized=1001, c64SizeUnoptimized=1008),
            ExampleSizes("bdmusic", c64SizeOptimized=938, c64SizeUnoptimized=1000),
            ExampleSizes("vera64-bdmusic", c64SizeOptimized=2375, c64SizeUnoptimized=2477),
            ExampleSizes("charset", c64SizeOptimized=835, c64SizeUnoptimized=849),
            ExampleSizes("cube3d-sprites", c64SizeOptimized=2868, c64SizeUnoptimized=2861),
            ExampleSizes("fileselector", c64SizeOptimized=3500, c64SizeUnoptimized=3788),
            ExampleSizes("library/main", c64SizeOptimized=319, c64SizeUnoptimized=322),
            ExampleSizes("multiplexer", c64SizeOptimized=1980, c64SizeUnoptimized=2081),
            ExampleSizes("petswirl", c64SizeOptimized=1103, c64SizeUnoptimized=1188),
            ExampleSizes("plasma", c64SizeOptimized=1532, c64SizeUnoptimized=1582),
            ExampleSizes("rasterbars", c64SizeOptimized=776, c64SizeUnoptimized=831),
            ExampleSizes("simplemultiplexer", c64SizeOptimized=924, c64SizeUnoptimized=986),
            ExampleSizes("sprites", c64SizeOptimized=959, c64SizeUnoptimized=1065),
            ExampleSizes("starfield", c64SizeOptimized=725, c64SizeUnoptimized=746),
            ExampleSizes("vera64-balloonflight", c64SizeOptimized=4647, c64SizeUnoptimized=4754),
            ExampleSizes("vera64-bobs", c64SizeOptimized=2707, c64SizeUnoptimized=2978),
            ExampleSizes("vera64-kefrenbars", c64SizeOptimized=2598, c64SizeUnoptimized=2747),
            ExampleSizes("turtle-gfx", c64SizeOptimized=2701, c64SizeUnoptimized=2779),
            ExampleSizes("wizzine", c64SizeOptimized=1055, c64SizeUnoptimized=1156),
            // boingball, cube3d, tehtriz are in BothC64andCx16
        ),
        listOf(false, true)
    )

    val target = C64Target()
    onlyC64.forEach { [params, optimize] ->
        val prep = prepareTestFiles(params.name, optimize, target)
        test(prep.first) {
            val testOutputDir = tempdir().toPath()
            val filepath = prep.second
            val expectedSize = if (optimize) params.c64SizeOptimized else params.c64SizeUnoptimized
            val result = compileTheThing(filepath, optimize, target, testOutputDir)
            result shouldNotBe null
            if (expectedSize > 0) {
                verifyOutputFileSize(result!!, expectedSize)
            }
        }
    }
})

class TestCompilerOnExamplesCx16: FunSpec({

    this.blockingTest = true
    this.testExecutionMode = TestExecutionMode.LimitedConcurrency(kotlin.math.max(1, Runtime.getRuntime().availableProcessors()/2))

    val onlyCx16 = cartesianProduct(
        listOf(
            ExampleSizes("vtui/testvtui", cx16SizeOptimized=3041, cx16SizeUnoptimized=3041),
            ExampleSizes("pcmaudio/play-adpcm", cx16SizeOptimized=37866, cx16SizeUnoptimized=37989),
            ExampleSizes("pcmaudio/stream-wav", cx16SizeOptimized=7868, cx16SizeUnoptimized=7975),
            ExampleSizes("pcmaudio/stream-simple-aflow", cx16SizeOptimized=1840, cx16SizeUnoptimized=1880),
            ExampleSizes("pcmaudio/stream-simple-poll", cx16SizeOptimized=1554, cx16SizeUnoptimized=1589),
            ExampleSizes("pcmaudio/vumeter", cx16SizeOptimized=3860, cx16SizeUnoptimized=3917),
            ExampleSizes("sprites/dragon", cx16SizeOptimized=1769, cx16SizeUnoptimized=1801),
            ExampleSizes("sprites/dragons", cx16SizeOptimized=1503, cx16SizeUnoptimized=1526),
            ExampleSizes("zsmkit_v1/demo1", cx16SizeOptimized=7457, cx16SizeUnoptimized=7470),
            ExampleSizes("zsmkit_v1/demo2", cx16SizeOptimized=708, cx16SizeUnoptimized=715),
            // zsmkit_v1/zsmkit_high and zsmkit_v1/zsmkit_low don't compile (empty source files)
            ExampleSizes("zsmkit_v2/demo", cx16SizeOptimized=790, cx16SizeUnoptimized=823),
            // zsmkit_v2/zsmkit doesn't compile (empty source file)
            ExampleSizes("banking/program", cx16SizeOptimized=665, cx16SizeUnoptimized=677),
            ExampleSizes("dynamicbanking/program", cx16SizeOptimized=1213, cx16SizeUnoptimized=1251),
            ExampleSizes("fileselector/standalone", cx16SizeOptimized=4077, cx16SizeUnoptimized=4159),
            ExampleSizes("fileselector/main", cx16SizeOptimized=480, cx16SizeUnoptimized=485),
            // fileselector/fselector and fileselector/namesorting don't compile (empty source files)
            ExampleSizes("pointers/fountain-cx16", cx16SizeOptimized=1269, cx16SizeUnoptimized=1326),
            ExampleSizes("amiga", cx16SizeOptimized=7591, cx16SizeUnoptimized=7620),
            ExampleSizes("audioroutines", cx16SizeOptimized=948, cx16SizeUnoptimized=949),
            ExampleSizes("automatons", cx16SizeOptimized=1037, cx16SizeUnoptimized=1047),
            ExampleSizes("balloonflight", cx16SizeOptimized=4148, cx16SizeUnoptimized=4197),
            ExampleSizes("bdmusic", cx16SizeOptimized=2337, cx16SizeUnoptimized=2425),
            ExampleSizes("bobs", cx16SizeOptimized=2987, cx16SizeUnoptimized=3200),
            ExampleSizes("bubbleuniverse", cx16SizeOptimized=1367, cx16SizeUnoptimized=1418),
            ExampleSizes("bullethell", cx16SizeOptimized=3143, cx16SizeUnoptimized=3197),
            ExampleSizes("charfade", cx16SizeOptimized=1095, cx16SizeUnoptimized=1106),
            ExampleSizes("charsets", cx16SizeOptimized=1122, cx16SizeUnoptimized=1134),
            ExampleSizes("circles", cx16SizeOptimized=2667, cx16SizeUnoptimized=2696),
            ExampleSizes("cobramk3-cpu", cx16SizeOptimized=7801, cx16SizeUnoptimized=7886),
            ExampleSizes("cobramk3-verafx", cx16SizeOptimized=5170, cx16SizeUnoptimized=5234),
            ExampleSizes("colorbars", cx16SizeOptimized=1606, cx16SizeUnoptimized=1625),
            ExampleSizes("cxlogo", cx16SizeOptimized=599, cx16SizeUnoptimized=600),
            ExampleSizes("diskspeed", cx16SizeOptimized=6103, cx16SizeUnoptimized=6153),
            ExampleSizes("fileseek", cx16SizeOptimized=2462, cx16SizeUnoptimized=2514),
            ExampleSizes("interpolation", cx16SizeOptimized=3594, cx16SizeUnoptimized=3619),
            ExampleSizes("kefrenbars", cx16SizeOptimized=2273, cx16SizeUnoptimized=2355),
            ExampleSizes("keyboardhandler", cx16SizeOptimized=435, cx16SizeUnoptimized=450),
            ExampleSizes("landscape", cx16SizeOptimized=1747, cx16SizeUnoptimized=1794),
            ExampleSizes("life", cx16SizeOptimized=1318, cx16SizeUnoptimized=1384),
            ExampleSizes("mandelbrot", cx16SizeOptimized=1107, cx16SizeUnoptimized=1117),
            ExampleSizes("multi-irq-new", cx16SizeOptimized=1078, cx16SizeUnoptimized=1080),
            ExampleSizes("multi-irq-old", cx16SizeOptimized=967, cx16SizeUnoptimized=971),
            ExampleSizes("petswirl", cx16SizeOptimized=1123, cx16SizeUnoptimized=1201),
            ExampleSizes("plasma", cx16SizeOptimized=1579, cx16SizeUnoptimized=1641),
            ExampleSizes("rasterbars", cx16SizeOptimized=1200, cx16SizeUnoptimized=1215),
            ExampleSizes("serialdownload", cx16SizeOptimized=2874, cx16SizeUnoptimized=2932),
            ExampleSizes("showbmx", cx16SizeOptimized=2732, cx16SizeUnoptimized=2880),
            ExampleSizes("snow", cx16SizeOptimized=3091, cx16SizeUnoptimized=3168),
            ExampleSizes("sortingbench", cx16SizeOptimized=2928, cx16SizeUnoptimized=3037),
            ExampleSizes("spotlight", cx16SizeOptimized=903, cx16SizeUnoptimized=933),
            ExampleSizes("starszoom", cx16SizeOptimized=2482, cx16SizeUnoptimized=2573),
            ExampleSizes("test-gfx-hires", cx16SizeOptimized=4992, cx16SizeUnoptimized=5071),
            ExampleSizes("test-gfx-lores", cx16SizeOptimized=6001, cx16SizeUnoptimized=6138),
            ExampleSizes("testmonogfx", cx16SizeOptimized=10257, cx16SizeUnoptimized=10526),
            ExampleSizes("textspotlight", cx16SizeOptimized=3431, cx16SizeUnoptimized=3509),
        ),
        listOf(false, true)
    )

    val target = Cx16Target()
    onlyCx16.forEach { [params, optimize] ->
        val prep = prepareTestFiles(params.name, optimize, target)
        test(prep.first) {
            val testOutputDir = tempdir().toPath()
            val filepath = prep.second
            val expectedSize = if (optimize) params.cx16SizeOptimized else params.cx16SizeUnoptimized
            val result = compileTheThing(filepath, optimize, target, testOutputDir)
            result shouldNotBe null
            if (expectedSize > 0) {
                verifyOutputFileSize(result!!, expectedSize)
            }
        }
    }
})

class TestCompilerOnExamplesBothC64andCx16: FunSpec({

    this.blockingTest = true
    this.testExecutionMode = TestExecutionMode.LimitedConcurrency(kotlin.math.max(1, Runtime.getRuntime().availableProcessors()/2))

    val bothCx16AndC64 = cartesianProduct(
        listOf(
            ExampleSizes("balls", c64SizeOptimized=936, c64SizeUnoptimized=961, cx16SizeOptimized=912, cx16SizeUnoptimized=933),
            ExampleSizes("boingball", c64SizeOptimized=1493, c64SizeUnoptimized=1548, cx16SizeOptimized=1463, cx16SizeUnoptimized=1511),
            ExampleSizes("cube3d", c64SizeOptimized=2560, c64SizeUnoptimized=2583, cx16SizeOptimized=2499, cx16SizeUnoptimized=2521),
            ExampleSizes("cube3d-float", c64SizeOptimized=2386, c64SizeUnoptimized=2393, cx16SizeOptimized=2279, cx16SizeUnoptimized=2286),
            ExampleSizes("cube3d-gfx", c64SizeOptimized=3670, c64SizeUnoptimized=3700, cx16SizeOptimized=2340, cx16SizeUnoptimized=2370),
            ExampleSizes("dirlist", c64SizeOptimized=1504, c64SizeUnoptimized=1510, cx16SizeOptimized=1508, cx16SizeUnoptimized=1510),
            ExampleSizes("fibonacci", c64SizeOptimized=570, c64SizeUnoptimized=574, cx16SizeOptimized=624, cx16SizeUnoptimized=628),
            ExampleSizes("fractal-tree", c64SizeOptimized=2778, c64SizeUnoptimized=2786, cx16SizeOptimized=1166, cx16SizeUnoptimized=1173),
            ExampleSizes("maze", c64SizeOptimized=3018, c64SizeUnoptimized=3052, cx16SizeOptimized=2741, cx16SizeUnoptimized=2754),
            ExampleSizes("mandelbrot", c64SizeOptimized=1157, c64SizeUnoptimized=1160, cx16SizeOptimized=1107, cx16SizeUnoptimized=1117),
            ExampleSizes("mandelbrot-gfx", c64SizeOptimized=1473, c64SizeUnoptimized=1475, cx16SizeOptimized=941, cx16SizeUnoptimized=946),
            ExampleSizes("multitasking", c64SizeOptimized=1899, c64SizeUnoptimized=1938, cx16SizeOptimized=1808, cx16SizeUnoptimized=1842),
            ExampleSizes("numbergame", c64SizeOptimized=1030, c64SizeUnoptimized=1035, cx16SizeOptimized=1077, cx16SizeUnoptimized=1085),
            ExampleSizes("primes", c64SizeOptimized=520, c64SizeUnoptimized=530, cx16SizeOptimized=565, cx16SizeUnoptimized=575),
            ExampleSizes("queens", c64SizeOptimized=1026, c64SizeUnoptimized=1047, cx16SizeOptimized=1079, cx16SizeUnoptimized=1100),
            ExampleSizes("screencodes", c64SizeOptimized=639, c64SizeUnoptimized=644, cx16SizeOptimized=647, cx16SizeUnoptimized=656),
            ExampleSizes("swirl", c64SizeOptimized=1010, c64SizeUnoptimized=1027, cx16SizeOptimized=1039, cx16SizeUnoptimized=1056),
            ExampleSizes("swirl-float", c64SizeOptimized=664, c64SizeUnoptimized=665, cx16SizeOptimized=528, cx16SizeUnoptimized=529),
            ExampleSizes("tehtriz", c64SizeOptimized=4298, c64SizeUnoptimized=4454, cx16SizeOptimized=6158, cx16SizeUnoptimized=6387),
            ExampleSizes("textelite", c64SizeOptimized=11156, c64SizeUnoptimized=11353, cx16SizeOptimized=10694, cx16SizeUnoptimized=10812),
            ExampleSizes("pointers/animalgame", c64SizeOptimized=1965, c64SizeUnoptimized=1998, cx16SizeOptimized=1991, cx16SizeUnoptimized=2020),
            ExampleSizes("pointers/binarytree", c64SizeOptimized=2672, c64SizeUnoptimized=2735, cx16SizeOptimized=2175, cx16SizeUnoptimized=2192),
            ExampleSizes("pointers/hashtable", c64SizeOptimized=3296, c64SizeUnoptimized=3359, cx16SizeOptimized=2822, cx16SizeUnoptimized=2895),
            ExampleSizes("pointers/sortedlist", c64SizeOptimized=1393, c64SizeUnoptimized=1422, cx16SizeOptimized=1324, cx16SizeUnoptimized=1338),
            ExampleSizes("pointers/sorting", c64SizeOptimized=1653, c64SizeUnoptimized=1668, cx16SizeOptimized=1679, cx16SizeUnoptimized=1698),
        ),
        listOf(false, true),
        listOf(C64Target(), Cx16Target())
    )

    bothCx16AndC64.forEach { [exampleSizes, optimize, target] ->
        val prep = prepareTestFiles(exampleSizes.name, optimize, target)
        test(prep.first) {
            val testOutputDir = tempdir().toPath()
            val filepath = prep.second
            val expectedSize = when (target) {
                is C64Target -> if (optimize) exampleSizes.c64SizeOptimized else exampleSizes.c64SizeUnoptimized
                is Cx16Target -> if (optimize) exampleSizes.cx16SizeOptimized else exampleSizes.cx16SizeUnoptimized
                else -> 0
            }
            val result = compileTheThing(filepath, optimize, target, testOutputDir)
            result shouldNotBe null
            if (expectedSize > 0) {
                verifyOutputFileSize(result!!, expectedSize)
            }
        }
    }
})

class TestCompilerOnExamplesVirtual: FunSpec({

    this.blockingTest = true
    this.testExecutionMode = TestExecutionMode.LimitedConcurrency(kotlin.math.max(1, Runtime.getRuntime().availableProcessors()/2))

    val onlyVirtual = cartesianProduct(
        listOf(
            ExampleSizes("bouncegfx", virtualInstrCountOptimized=143, virtualInstrCountUnoptimized=222, virtualRegCountOptimized=61, virtualRegCountUnoptimized=93),
            ExampleSizes("bsieve", virtualInstrCountOptimized=147, virtualInstrCountUnoptimized=276, virtualRegCountOptimized=60, virtualRegCountUnoptimized=78),
            ExampleSizes("fountain", virtualInstrCountOptimized=139, virtualInstrCountUnoptimized=207, virtualRegCountOptimized=80, virtualRegCountUnoptimized=93),
            ExampleSizes("pixelshader", virtualInstrCountOptimized=36, virtualInstrCountUnoptimized=85, virtualRegCountOptimized=17, virtualRegCountUnoptimized=16),
            ExampleSizes("sincos", virtualInstrCountOptimized=245, virtualInstrCountUnoptimized=338, virtualRegCountOptimized=107, virtualRegCountUnoptimized=149),
            ExampleSizes("pointers/fountain-virtual", virtualInstrCountOptimized=174, virtualInstrCountUnoptimized=234, virtualRegCountOptimized=91, virtualRegCountUnoptimized=103),
            ExampleSizes("pointers/sorting", virtualInstrCountOptimized=296, virtualInstrCountUnoptimized=473, virtualRegCountOptimized=129, virtualRegCountUnoptimized=150)
        ),
        listOf(false, true)
    )

    val target = VMTarget()
    onlyVirtual.forEach { [params, optimize] ->
        val prep = prepareTestFiles(params.name, optimize, target)
        test(prep.first) {
            val testOutputDir = tempdir().toPath()
            val filepath = prep.second
            val expectedInstrCount = if (optimize) params.virtualInstrCountOptimized else params.virtualInstrCountUnoptimized
            val expectedRegCount = if (optimize) params.virtualRegCountOptimized else params.virtualRegCountUnoptimized
            val result = compileTheThing(filepath, optimize, target, testOutputDir)
            result shouldNotBe null
            if (expectedInstrCount > 0) {
                verifyIrInstructionCount(result!!, expectedInstrCount)
                verifyIrRegisterCount(result, expectedRegCount)
            }
        }
    }
})

class TestCompilerOnExamplesPET32: FunSpec({

    this.blockingTest = true
    this.testExecutionMode = TestExecutionMode.LimitedConcurrency(kotlin.math.max(1, Runtime.getRuntime().availableProcessors()/2))

    val onlyPET32 = cartesianProduct(
        listOf(
            ExampleSizes("boingball", pet32SizeOptimized=1490, pet32SizeUnoptimized=1535),
            ExampleSizes("petswirl", pet32SizeOptimized=1064, pet32SizeUnoptimized=1149),
            ExampleSizes("music", pet32SizeOptimized=876, pet32SizeUnoptimized=908),
        ),
        listOf(false, true)
    )

    val target = PETTarget()
    onlyPET32.forEach { [params, optimize] ->
        val prep = prepareTestFiles(params.name, optimize, target)
        test(prep.first) {
            val testOutputDir = tempdir().toPath()
            val filepath = prep.second
            val expectedSize = if (optimize) params.pet32SizeOptimized else params.pet32SizeUnoptimized
            val result = compileTheThing(filepath, optimize, target, testOutputDir)
            result shouldNotBe null
            if (expectedSize > 0) {
                verifyOutputFileSize(result!!, expectedSize)
            }
        }
    }
})
