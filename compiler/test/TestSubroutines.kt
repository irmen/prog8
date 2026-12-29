package prog8tests.compiler

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.instanceOf
import prog8.ast.expressions.IdentifierReference
import prog8.ast.statements.*
import prog8.code.ast.PtBlock
import prog8.code.ast.PtFunctionCall
import prog8.code.ast.PtReturn
import prog8.code.ast.PtSub
import prog8.code.core.BaseDataType
import prog8.code.core.DataType
import prog8.code.target.Amiga500Target
import prog8.code.target.C64Target
import prog8.code.target.VMTarget
import prog8.compiler.astprocessing.hasRtsInAsm
import prog8tests.helpers.ErrorReporterForTests
import prog8tests.helpers.compileText


class TestSubroutines: FunSpec({

    val outputDir = tempdir().toPath()

    test("string arg for byte param proper errormessage") {
        val text="""
            main {
                sub func(ubyte bb) {
                    bb++
                }

                sub start() {
                    func("abc")
                }
            }"""
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, writeAssembly = true, errors=errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "type mismatch, was: str expected: ubyte"
    }

    test("stringParameter") {
        val text = """
main {
    sub start() {
        str text = "test"
        
        asmfunc("text")
        asmfunc(text)
        asmfunc($2000)
        func("text")
        func(text)
        func($2000)
    }
    
    asmsub asmfunc(str thing @AY) {
        %asm {{
            rts
        }}
    }

    sub func(str thing) {
        uword @shared t2 = thing as uword
        asmfunc(thing)
    }
}"""
        val result = compileText(C64Target(), false, text, outputDir, writeAssembly = false)!!
        val mainBlock = result.compilerAst.entrypoint.definingBlock
        val asmfunc = mainBlock.statements.filterIsInstance<Subroutine>().single { it.name=="asmfunc"}
        val func = mainBlock.statements.filterIsInstance<Subroutine>().single { it.name=="func"}
        asmfunc.isAsmSubroutine shouldBe true
        asmfunc.statements.size shouldBe 1
        func.isAsmSubroutine shouldBe false
        withClue("str param for subroutines should be changed into ^^ubyte") {
            asmfunc.parameters.single().type shouldBe DataType.pointer(BaseDataType.UBYTE)
            func.parameters.single().type shouldBe DataType.pointer(BaseDataType.UBYTE)
            func.statements.size shouldBe 5
            val paramvar = func.statements[0] as VarDecl
            paramvar.name shouldBe "thing"
            paramvar.origin shouldBe VarDeclOrigin.SUBROUTINEPARAM
            paramvar.datatype shouldBe DataType.pointer(BaseDataType.UBYTE)
        }
        val assign = func.statements[2] as Assignment
        assign.target.identifier!!.nameInSource shouldBe listOf("t2")
        withClue("str param in function body should have been transformed into just uword assignment") {
            assign.value shouldBe instanceOf<IdentifierReference>()
        }
        val call = func.statements[3] as FunctionCallStatement
        call.target.nameInSource.single() shouldBe "asmfunc"
        withClue("str param in function body should not be transformed by normal compiler steps") {
            call.args.single() shouldBe instanceOf<IdentifierReference>()
        }
        (call.args.single() as IdentifierReference).nameInSource.single() shouldBe "thing"
    }

    test("stringParameterAsmGen") {
        val text = """
            main {
                sub start() {
                    str text = "test"
                    
                    asmfunc("text")
                    asmfunc(text)
                    asmfunc($2000)
                    func("text")
                    func(text)
                    func($2000)
                    emptysub()
                }
                
                asmsub asmfunc(str thing @AY) {
                    %asm {{
                        rts
                    }}
                }

                sub func(str thing) {
                    uword @shared t2 = thing as uword
                    asmfunc(thing)
                }
                
                sub emptysub() {
                }
            }
        """
        val result = compileText(C64Target(), false, text, outputDir, writeAssembly = true)!!
        val mainBlock = result.compilerAst.entrypoint.definingBlock
        val asmfunc = mainBlock.statements.filterIsInstance<Subroutine>().single { it.name=="asmfunc"}
        val func = mainBlock.statements.filterIsInstance<Subroutine>().single { it.name=="func"}
        val emptysub = mainBlock.statements.filterIsInstance<Subroutine>().single { it.name=="emptysub"}
        asmfunc.isAsmSubroutine shouldBe true
        asmfunc.statements.single() shouldBe instanceOf<InlineAssembly>()
        (asmfunc.statements.single() as InlineAssembly).assembly.trim() shouldBe "rts"
        asmfunc.hasRtsInAsm(false) shouldBe true
        func.isAsmSubroutine shouldBe false
        withClue("str param should have been changed to ^^ubyte") {
            asmfunc.parameters.single().type shouldBe DataType.pointer(BaseDataType.UBYTE)
            func.parameters.single().type shouldBe DataType.pointer(BaseDataType.UBYTE)
        }

        func.statements.size shouldBe 5
        func.statements[4] shouldBe instanceOf<Return>()
        val paramvar = func.statements[0] as VarDecl
        paramvar.name shouldBe "thing"
        withClue("pre-asmgen should have changed str to ^^ubyte type") {
            paramvar.datatype shouldBe DataType.pointer(BaseDataType.UBYTE)
        }
        val assign = func.statements[2] as Assignment
        assign.target.identifier!!.nameInSource shouldBe listOf("t2")
        withClue("str param in function body should be treated as plain uword before asmgen") {
            assign.value shouldBe instanceOf<IdentifierReference>()
        }
        (assign.value as IdentifierReference).nameInSource.single() shouldBe "thing"
        val call = func.statements[3] as FunctionCallStatement
        call.target.nameInSource.single() shouldBe "asmfunc"
        withClue("str param in function body should be treated as plain uword and not been transformed") {
            call.args.single() shouldBe instanceOf<IdentifierReference>()
        }
        (call.args.single() as IdentifierReference).nameInSource.single() shouldBe "thing"

        emptysub.statements.size shouldBe 1
        emptysub.statements.single() shouldBe instanceOf<Return>()
    }

    test("ubyte[] array parameters") {
        val text = """
            main {
                sub start() {
                    ubyte[] array = [1,2,3]
                    
                    asmfunc(array)
                    asmfunc($2000)
                    asmfunc("zzzz")
                    func(array)
                    func($2000)
                    func("zzzz")
                }
                
                asmsub asmfunc(ubyte[] thing @AY) {
                    %asm {{
                        rts
                    }}
                }

                sub func(ubyte[] thing) {
                }
            }
        """

        val result = compileText(C64Target(), false, text, outputDir, writeAssembly = false)!!
        val mainBlock = result.compilerAst.entrypoint.definingBlock
        val asmfunc = mainBlock.statements.filterIsInstance<Subroutine>().single { it.name=="asmfunc"}
        val func = mainBlock.statements.filterIsInstance<Subroutine>().single { it.name=="func"}
        withClue("ubyte array param should have been replaced by ^^ubyte pointer") {
            asmfunc.parameters.single().type shouldBe DataType.pointer(BaseDataType.UBYTE)
            func.parameters.single().type shouldBe DataType.pointer(BaseDataType.UBYTE)
        }
    }

    test("not ubyte[] array parameters not allowed") {
        val text = """
            main {
                sub start() {
                }
                
                asmsub func1(uword[] thing @AY) {
                }
              
                sub func(byte[] thing) {
                }
            }
        """

        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, writeAssembly = false, errors=errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "pass-by-reference type can't be used"
        errors.errors[1] shouldContain "pass-by-reference type can't be used"
    }

    test("invalid number of args check on normal subroutine") {
        val text="""
            main {
              sub thing(ubyte a1, ubyte a2) {
              }
            
              sub start() {
                  thing(1)
                  thing(1,2)
                  thing(1,2,3)
              }
            }
        """

        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, writeAssembly = false, errors=errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "7:25: invalid number of arguments"
        errors.errors[1] shouldContain "9:25: invalid number of arguments"
    }

    test("invalid number of args check on normal subroutine (in expression)") {
        val text="""
            main {
              sub thing(ubyte a1, ubyte a2) -> ubyte {
                return 42
              }
            
              sub wrapper(ubyte value) {
                value++
              }

              sub start() {
                  wrapper(thing(1))
                  wrapper(thing(1,2))
                  wrapper(thing(1,2,3))
              }
            }
        """

        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, writeAssembly = false, errors=errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "12:33: invalid number of arguments"
        errors.errors[1] shouldContain "14:33: invalid number of arguments"
    }


    test("invalid number of args check on asm subroutine") {
        val text="""
            main {
              asmsub thing(ubyte a1 @A, ubyte a2 @Y) {
              }
            
              sub start() {
                  thing(1)
                  thing(1,2)
                  thing(1,2,3)
              }
            }
        """

        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, writeAssembly = false, errors=errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "7:25: invalid number of arguments"
        errors.errors[1] shouldContain "9:25: invalid number of arguments"
    }

    test("invalid number of args check on asm subroutine (in expression)") {
        val text="""
            main {
              asmsub thing(ubyte a1 @A, ubyte a2 @Y) -> ubyte @A {
                %asm {{
                  rts
                }}
              }
            
              sub wrapper(ubyte value) {
                value++
              }

              sub start() {
                  wrapper(thing(1))
                  wrapper(thing(1,2))
                  wrapper(thing(1,2,3))
              }
            }
        """

        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, writeAssembly = false, errors=errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "14:33: invalid number of arguments"
        errors.errors[1] shouldContain "16:33: invalid number of arguments"
    }


    test("invalid number of args check on call to label and builtin func") {
        val text="""
            main {
        label:            
              sub start() {
                  label()
                  label(1)
                  void cmp(22,44)
                  void cmp(11)
              }
            }
        """

        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, writeAssembly = false, errors=errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "cannot use arguments"
        errors.errors[1] shouldContain "invalid number of arguments"
    }

    test("fallthrough prevented") {
        val text = """
            main {
                sub start() {
                    func(1, 2, 3)

                    sub func(ubyte a, ubyte b, ubyte c) {
                        a++
                    }
                }
            }
        """
        val result = compileText(C64Target(), false, text, outputDir, writeAssembly = true)!!
        val startSub = result.codegenAst!!.children
            .filterIsInstance<PtBlock>()
            .flatMap { it.children.filterIsInstance<PtSub>() }
            .single { it.name == "p8s_start" }
        val subStmts = startSub.children.drop(1)  // skip signature

        subStmts.last() shouldBe instanceOf<PtSub>()  // nested func is last
        subStmts.dropLast(1).last() shouldBe instanceOf<PtReturn>()  // this prevents the fallthrough
        subStmts.dropLast(2).last() shouldBe instanceOf<PtFunctionCall>()
    }

    test("fallthrough guard is only emitted for 6502 targets") {
        val text = """
            main {
                ubyte x
                sub start() {
                    x = outer()
                }
                sub outer() -> ubyte {
                    if x == 0 {
                        foo()
                        return 1
                    } else {
                        foo()
                        return 2
                    }
                    sub foo() {
                        x = x + 1
                    }
                }
            }"""
        val c64Dir = tempdir().toPath()
        compileText(C64Target(), false, text, c64Dir, writeAssembly = true, assemble = false).shouldNotBeNull()
        val c64Asm = c64Dir.toFile().listFiles { it.name.endsWith(".asm") }!!.single().readText()
        c64Asm shouldContain "fallthrough guard"

        val amigaDir = tempdir().toPath()
        compileText(Amiga500Target(), false, text, amigaDir, writeAssembly = true, assemble = false).shouldNotBeNull()
        val amigaAsm = amigaDir.toFile().listFiles { it.name.endsWith(".asm") }!!.single().readText()
        amigaAsm shouldNotContain "fallthrough guard"
    }

    test("multi-value returns from regular (non-asmsub) subroutines") {
        val src= """
main {
    sub start() {
        uword a
        ubyte b
        bool c
        a, b, c = multi()
        a, void, c = multi()
        void, b, c = multi()
        void multi()
    }

    sub multi() -> uword, ubyte, bool {
        return 12345, 66, true
    }
}"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = true).shouldNotBeNull()
        compileText(VMTarget(), false, src, outputDir, writeAssembly = true).shouldNotBeNull()
    }

    test("multi-value return values survive calls and the callee epilogue on m68k") {
        val src = """
main {
    sub start() {
        bool passed
        word x1, y1, x2, y2
        passed, x1, y1, x2, y2 = endpoints(5, 6, 10, 20)
        if passed and x1 == 5 and y1 == 6 and x2 == 10 and y2 == 20
            sys.exit(0)
        else
            sys.exit(1)
    }

    sub endpoints(word x1, word y1, word x2, word y2) -> bool, word, word, word, word {
        return true, x1, y1, x2, y2
    }
}"""
        val asmDir = tempdir().toPath()
        compileText(Amiga500Target(), false, src, asmDir, writeAssembly = true, assemble = false).shouldNotBeNull()
        val lines = asmDir.toFile().listFiles { it.name.endsWith(".asm") }!!.single()
            .readText().lines().map { it.trim() }

        val callIndex = lines.indexOfFirst { Regex("""bsr\s+p8b_main\.p8s_endpoints\b""").containsMatchIn(it) }
        (callIndex >= 0) shouldBe true
        // the caller captures the five return registers in one contiguous move block
        var index = callIndex + 1
        while (index < lines.size && !lines[index].startsWith("move")) index++
        val returnedRegisters = buildSet {
            while (index < lines.size && lines[index].startsWith("move")) {
                Regex("""move\.[bw]\s+(d[0-4]),""").find(lines[index])?.groupValues?.get(1)?.let { add(it) }
                index++
            }
        }
        returnedRegisters shouldBe setOf("d0", "d1", "d2", "d3", "d4")

        val calleeStart = lines.indexOf("p8b_main.p8s_endpoints:")
        val calleeEnd = lines.indexOfFirst { it == "; End of subroutine: p8b_main.p8s_endpoints" }
        (calleeStart >= 0 && calleeEnd > calleeStart) shouldBe true
        // no callee epilogue restore may touch the return registers (d0-d4)
        fun movemRegisters(line: String): Set<String> {
            val match = Regex("""movem\.l\s+\(sp\)\+,(\S+)""").find(line) ?: return emptySet()
            return match.groupValues[1].split("/").flatMap { token ->
                val range = Regex("""([da][0-7])-([da][0-7])""").find(token)
                if (range == null)
                    listOf(token)
                else {
                    val (start, end) = range.destructured
                    (start[1].digitToInt()..end[1].digitToInt()).map { "${start[0]}$it" }
                }
            }.toSet()
        }
        val restored = lines.subList(calleeStart, calleeEnd).flatMap { movemRegisters(it) }.toSet()
        (restored intersect setOf("d0", "d1", "d2", "d3", "d4")) shouldBe emptySet()
    }

    test("multi-value returns from builtin function") {
        val src= """
main {
    sub start() {
        uword @shared w1 = 5555
        uword @shared w2 = 44

        uword division, remainder = mydivmod(w1, w2)
        division += remainder
        division, remainder = mydivmod(w1, w2)

        uword division2, remainder2 = divmod(w1, w2)
        division2 += remainder2
        division2, remainder2 = divmod(w1, w2)
    }

    sub mydivmod(uword a, uword b) -> uword, uword {
        a, b = divmod(a, b)
        return a,b
    }
}"""
        compileText(C64Target(), false, src, outputDir).shouldNotBeNull()
    }

    test("str return values cannot be assigned to uword on 32-bit targets") {
        val src = """
main {
    sub start() {
        uword err1, err2
        uword val
        err1, val, err2 = eval("42")
        if err1 == 0 {
            val += 1
        }
    }

    sub eval(str expr) -> str, uword, str {
        if expr == 0 {
            return "empty", 0, "empty2"
        }
        return 0, 42, 0
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, writeAssembly = true, errors = errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors.all { it.contains("use an explicit typecast") } shouldBe true
        compileText(C64Target(), false, src, outputDir, writeAssembly = true).shouldNotBeNull()
    }

    test("multi-value return with identical numeric literals") {
        // Regression test: return 0, 0, 0 was incorrectly flagged as type mismatch
        // because NumericLiteral.equals() only compares the number value, causing
        // replaceChildNode to always find the first occurrence when using indexOf().
        val src = """
main {
    sub start() {
        word w1, w2, w3
        w1, w2, w3 = multizero()
        w1, w2, w3 = multi_nonzero()
    }

    sub multizero() -> word, word, word {
        cx16.r0++
        return 0, 0, 0
    }

    sub multi_nonzero() -> word, word, word {
        cx16.r0++
        return 42, 43, 44
    }
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false).shouldNotBeNull()
    }
    test("on..goto to a subroutine with parameters is an error") {
        val text = """
            main {
                ubyte @shared index = 1
                sub start() {
                    on index goto (task1, task2)
                }
                sub task1() {
                }
                sub task2(ubyte param) {
                }
            }"""
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, errors=errors, writeAssembly = false) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "can't dispatch to a subroutine that takes parameters: task2"
    }

    test("on..call to a subroutine with parameters is an error") {
        val text = """
            main {
                ubyte @shared index = 1
                sub start() {
                    on index call (task1, task2)
                }
                sub task1() {
                }
                sub task2(uword param) {
                }
            }"""
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, errors=errors, writeAssembly = false) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "can't dispatch to a subroutine that takes parameters: task2"
    }

    test("jmptable entry with parameters is allowed (caller sets up arguments)") {
        val text = """
            main {
                %jmptable (task1, task2)
                sub start() {
                }
                sub task1() {
                }
                sub task2(ubyte param) {
                }
            }"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, text, outputDir, errors=errors, writeAssembly = false).shouldNotBeNull()
        errors.errors.size shouldBe 0
        errors.warnings.size shouldBe 1
        errors.warnings[0] shouldContain "takes parameters"
    }

    test("dispatch to subroutines without parameters is allowed") {
        val text = """
            main {
                ubyte @shared index = 1
                sub start() {
                    on index goto (task1, task2)
                    on index call (task3, task4)
                }
                sub task1() -> bool {
                    return true
                }
                sub task2() {
                }
                sub task3() {
                }
                sub task4() {
                }
            }"""
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, errors=errors, writeAssembly = false).shouldNotBeNull()
        errors.errors shouldBe emptyList()
    }
})
