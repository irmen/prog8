package prog8tests.vm

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import prog8.code.target.Amiga500Target
import prog8.code.target.Cx16Target
import prog8.code.target.VMTarget
import prog8.compiler.CompilationResult
import prog8.intermediate.IRFileReader
import prog8.vm.VmRunner
import prog8tests.helpers.compileText
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.io.path.readText

class TestStripUnused : FunSpec({
    val outputDir = tempdir().toPath()

    fun readIR(result: CompilationResult): String =
        result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir").readText()

    fun runCaptured(irSource: String): String {
        val out = ByteArrayOutputStream()
        val originalOut = System.out
        System.setOut(PrintStream(out))
        try {
            VmRunner().runProgram(irSource, true)
        } finally {
            System.setOut(originalOut)
        }
        return out.toString().replace("\r\n", "\n")
    }

    test("virtual: prunes unused library subs, keeps used ones, and VM behavior is identical") {
        val src = $$"""
%import textio
%import strings

main {
    sub start() {
        str a = "abc"
        str b = "abc"
        if strings.compare(a, b) == 0
            txt.print("equal\n")
        else
            txt.print("different\n")
    }
}
"""
        val off = compileText(VMTarget(), true, src, outputDir, writeAssembly = true, stripUnused = false)!!
        val irOff = readIR(off)
        val on = compileText(VMTarget(), true, src, outputDir, writeAssembly = true, stripUnused = true)!!
        val irOn = readIR(on)

        val progOff = IRFileReader().read(irOff)
        val progOn = IRFileReader().read(irOn)
        val subsOff = progOff.allSubs().map { it.label }.toSet()
        val subsOn = progOn.allSubs().map { it.label }.toSet()

        subsOff shouldContain "strings.copy"
        subsOff shouldContain "txt.width"
        subsOn shouldContain "strings.compare"
        subsOn shouldContain "txt.print"
        subsOn shouldNotContain "strings.copy"
        subsOn shouldNotContain "strings.ncopy"
        subsOn shouldNotContain "txt.width"
        subsOn shouldNotContain "txt.clear_screen"
        subsOn shouldNotContain "conv.str_l"
        subsOn shouldNotContain "sys.wait"

        // v1 is code-only: symbol table and variables must be unchanged
        progOn.st.allNames() shouldBe progOff.st.allNames()

        val outOff = runCaptured(irOff)
        val outOn = runCaptured(irOn)
        outOn shouldBe outOff
        outOn.contains("equal") shouldBe true
    }

    test("virtual: pointer array and struct initializer keep referenced subroutines") {
        val src = """
main {
    sub target1() -> uword { return 11 }
    sub target2() -> uword { return 22 }
    sub target3() -> uword { return 33 }
    sub unreachable() { }

    pointer[] @shared ptrs = [&target1, &target2]
    struct Holder { pointer cb }
    ^^Holder @shared holder = ^^Holder: [&target3]

    sub start() {
        cx16.r0++
    }
}
"""
        val result = compileText(VMTarget(), true, src, outputDir, writeAssembly = true, stripUnused = true)!!
        val ir = readIR(result)
        val prog = IRFileReader().read(ir)
        val subs = prog.allSubs().map { it.label }.toSet()
        subs shouldContain "main.target1"
        subs shouldContain "main.target2"
        subs shouldContain "main.target3"
        subs shouldNotContain "main.unreachable"
        VmRunner().runProgram(ir, true)
    }

    test("virtual: force_output block children are kept wholesale") {
        val src = """
main {
    sub start() {
        cx16.r0++
    }
}
forced {
    %option force_output
    sub keepme() {
        cx16.r0++
    }
}
"""
        val result = compileText(VMTarget(), true, src, outputDir, writeAssembly = true, stripUnused = true)!!
        val prog = IRFileReader().read(readIR(result))
        val subs = prog.allSubs().map { it.label }.toSet()
        subs shouldContain "forced.keepme"
    }

    test("virtual: reference to a split word array half survives validation") {
        // the symbol table only knows the base name of a @split word array; the _lsb/_msb
        // halves are synthesized by the IR writer and referenced directly by instructions
        val src = """
main {
    uword[8] @shared warr = [1, 2, 300, 0, 0, 0, 0, 0]

    sub start() {
        cx16.r0 = 0
        if 300 in warr
            cx16.r0 = 1
    }
}
"""
        val result = compileText(VMTarget(), true, src, outputDir, writeAssembly = true, stripUnused = true)!!
        val prog = IRFileReader().read(readIR(result))
        prog.st.allNames() shouldContain "main.warr"
        VmRunner().runProgram(readIR(result), true)
    }

    test("virtual: inline IR references keep library subroutines") {
        val src = """
%import textio

main {
    sub start() {
        %ir {{
            call txt.width():r1.b
            return
        }}
    }
}
"""
        val result = compileText(VMTarget(), true, src, outputDir, writeAssembly = true, stripUnused = true)!!
        val ir = readIR(result)
        val prog = IRFileReader().read(ir)
        val subs = prog.allSubs().map { it.label }.toSet()
        subs shouldContain "txt.width"
        subs shouldNotContain "txt.height"
    }

    test("amiga500: backend hidden roots survive pruning") {
        // the m68k backend emits bsr/jsr to these routines in generated assembly
        // with no corresponding IR-level reference; the pruner must never remove them
        val src = $$"""
%import textio

main {
    sub start() {
        ubyte @shared b = 200
        uword @shared w = 40000
        long @shared l = 123456
        txt.print_ub(sqrt(b))
        txt.nl()
        txt.print_uw(sqrt(w))
        txt.nl()
        txt.print_l(sqrt(l))
        txt.nl()
        txt.print_l(l / 7)
        txt.nl()
        str a = "hello"
        str c = "world"
        if a < c
            txt.print("less\n")
        sys.exit(0)
    }
}
"""
        val result = compileText(Amiga500Target(), true, src, outputDir, writeAssembly = true, assemble = false, stripUnused = true)!!
        val asm = resultAsm(result)
        for(root in listOf("math._sqrt_ub", "math._sqrt_uw", "math._sqrt_l", "p8_sdivmod32", "prog8_lib.strcmp", "p8_sys_startup.init_system"))
            asm.contains("$root:") shouldBe true
    }

    test("new6502: stripunused has no effect and is silently skipped") {
        val src = """
main {
    sub start() {
        cx16.r0++
    }
}
"""
        val off = compileText(Cx16Target(), true, src, outputDir, writeAssembly = true, newCodegen = true, stripUnused = false)!!
        val asmOff = resultAsm(off)

        val on = compileText(Cx16Target(), true, src, outputDir, writeAssembly = true, newCodegen = true, stripUnused = true)!!
        val asmOn = resultAsm(on)

        asmOn shouldBe asmOff
    }

    test("virtual: pruning is enabled by default") {
        val src = """
%import textio

main {
    sub unused() {
        txt.print("never\n")
    }
    sub start() {
        txt.print("hi\n")
    }
}
"""
        val result = compileText(VMTarget(), true, src, outputDir, writeAssembly = true)!!
        val prog = IRFileReader().read(readIR(result))
        val subs = prog.allSubs().map { it.label }.toSet()
        subs shouldNotContain "main.unused"
        subs shouldContain "txt.print"
    }

    test("virtual: -noopt also disables pruning") {
        // note: an unused *user* subroutine cannot show this, because the AST-level
        // unused-code remover runs even with -noopt; unused library subs only get
        // removed by the IR pruner, so their survival proves pruning was skipped
        val src = """
%import textio

main {
    sub start() {
        txt.print("hi\n")
    }
}
"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = true)!!
        val prog = IRFileReader().read(readIR(result))
        prog.allSubs().map { it.label }.toSet() shouldContain "strings.copy"
    }
})

private fun resultAsm(result: CompilationResult): String =
    result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
