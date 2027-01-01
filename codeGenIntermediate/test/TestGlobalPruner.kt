package prog8.codegen.intermediate

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import prog8.code.core.CompilationOptions
import prog8.code.core.OutputType
import prog8.code.core.Position
import prog8.code.core.ZeropageType
import prog8.code.target.VMTarget
import prog8.intermediate.*
import prog8tests.helpers.ErrorReporterForTests

class TestGlobalPruner : FunSpec({
    val target = VMTarget()

    fun makeProgram(blocks: List<IRBlock>, globalInitsInstructions: List<IRInstruction> = emptyList()): IRProgram {
        val options = CompilationOptions.builder(target)
            .output(OutputType.RAW)
            .zeropage(ZeropageType.DONTUSE)
            .noSysInit(true)
            .compilerVersion("99.99")
            .stripUnused(true)
            .build()
        val prog = IRProgram("test-prune", IRSymbolTable(), options, target)
        blocks.forEach { prog.addBlock(it) }
        globalInitsInstructions.forEach { prog.globalInits += it }
        prog.linkChunks()
        prog.validate()
        return prog
    }

    fun makeStartSub(): IRSubroutine {
        val sub = IRSubroutine("p8b_main.p8s_start", emptyList(), emptyList(), Position.DUMMY)
        val chunk = IRCodeChunk("p8b_main.p8s_start", null)
        chunk += IRInstructions.returnVoid()
        sub += chunk
        return sub
    }

    fun makeSub(label: String): IRSubroutine {
        val sub = IRSubroutine(label, emptyList(), emptyList(), Position.DUMMY)
        val chunk = IRCodeChunk(label, null)
        chunk += IRInstructions.returnVoid()
        sub += chunk
        return sub
    }

    test("the chunk that globalInits falls through into is kept even when unreferenced") {
        val mainBlock = IRBlock("p8b_main", false, IRBlock.Options(), Position.DUMMY)
        mainBlock += makeSub("p8b_main.p8s_first")
        mainBlock += makeStartSub()
        val initLoad = IRInstructions.loadMemory(Opcode.LOADM, IRDataType.BYTE, 1, IRMemory.direct(0x1234u))
        val prog = makeProgram(listOf(mainBlock), listOf(initLoad))

        IRGlobalPruner(prog, ErrorReporterForTests()).optimize()

        prog.allSubs().map { it.label }.toSet() shouldContain "p8b_main.p8s_first"
    }

    test("assembler symbol aliases keep referenced routines") {
        val mainBlock = IRBlock("p8b_main", false, IRBlock.Options(), Position.DUMMY)
        val start = IRSubroutine("p8b_main.p8s_start", emptyList(), emptyList(), Position.DUMMY)
        start += IRInlineAsmChunk("p8b_main.p8s_start", "bsr TARGET_ALIAS", false, null)
        mainBlock += start
        val libBlock = IRBlock("lib", true, IRBlock.Options(), Position.DUMMY)
        libBlock += makeSub("lib.target")
        libBlock += makeSub("lib.unused")
        val prog = makeProgram(listOf(mainBlock, libBlock))
        prog.addAsmSymbols(mapOf("TARGET_ALIAS" to "lib.target"))

        IRGlobalPruner(prog, ErrorReporterForTests()).optimize()

        val subs = prog.allSubs().map { it.label }.toSet()
        subs shouldContain "lib.target"
        subs shouldNotContain "lib.unused"
    }

    test("jump table chunks and their targets are roots") {        val mainBlock = IRBlock("p8b_main", false, IRBlock.Options(), Position.DUMMY)
        mainBlock += makeStartSub()
        val libBlock = IRBlock("lib", true, IRBlock.Options(), Position.DUMMY)
        libBlock += makeSub("lib.target")
        libBlock += makeSub("lib.unused")
        val table = IRCodeChunk(null, null, isJumpTable = true)
        table += IRInstructions.jump(codeLabel("lib.target"))
        libBlock += table
        val prog = makeProgram(listOf(mainBlock, libBlock))

        IRGlobalPruner(prog, ErrorReporterForTests()).optimize()

        val subs = prog.allSubs().map { it.label }.toSet()
        subs shouldContain "lib.target"
        subs shouldNotContain "lib.unused"
        libBlock.children.any { it is IRCodeChunk && it.isJumpTable } shouldBe true
    }

    test("dangling reference after pruning is reported as an internal error") {
        val mainBlock = IRBlock("p8b_main", false, IRBlock.Options(), Position.DUMMY)
        val start = IRSubroutine("p8b_main.p8s_start", emptyList(), emptyList(), Position.DUMMY)
        val chunk = IRCodeChunk("p8b_main.p8s_start", null)
        chunk += IRInstructions.loadMemory(Opcode.LOADM, IRDataType.BYTE, 1, IRMemory.direct("missing.symbol"))
        chunk += IRInstructions.returnVoid()
        start += chunk
        mainBlock += start
        val prog = makeProgram(listOf(mainBlock))
        val errors = ErrorReporterForTests(throwExceptionAtReportIfErrors = false, keepMessagesAfterReporting = true)

        IRGlobalPruner(prog, errors).optimize()

        errors.errors.any { it.contains("dangling reference") && it.contains("missing.symbol") } shouldBe true
    }
})
