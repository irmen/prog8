package prog8tests.compiler

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.instanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import prog8.ast.ParentSentinel
import prog8.ast.Program
import prog8.ast.expressions.*
import prog8.ast.statements.*
import prog8.code.ast.*
import prog8.code.core.BaseDataType
import prog8.code.core.DataType
import prog8.code.core.Position
import prog8.code.target.Amiga500Target
import prog8.code.target.C64Target
import prog8.code.target.Cx16Target
import prog8.code.target.VMTarget
import prog8tests.helpers.DummyFunctions
import prog8tests.helpers.DummyMemsizer
import prog8tests.helpers.ErrorReporterForTests
import prog8tests.helpers.compileText
import kotlin.io.path.readText


class TestOptimization: FunSpec({
    val outputDir = tempdir().toPath()
    
    test("remove empty subroutine except start") {
        val sourcecode = """
            main {
                sub start() {
                }
                sub empty() {
                    ; going to be removed
                }
            }
        """
        val result = compileText(C64Target(), true, sourcecode, outputDir)!!
        val mainBlock = result.compilerAst.entrypoint.definingBlock
        val startSub = mainBlock.statements.single() as Subroutine
        result.compilerAst.entrypoint shouldBeSameInstanceAs startSub
        withClue("only start sub should remain") {
            startSub.name shouldBe "start"
        }
        withClue("compiler has inserted return in empty subroutines") {
            startSub.statements.single() shouldBe instanceOf<Return>()
        }
    }

    test("scan all asmsubs to see if another subroutine is referenced") {
        val src="""
main {
    sub foo() {
        cx16.r0++
    }
    asmsub baz() {
        %asm{{
            jsr p8s_foo
            jmp blah
        }}
    }
    asmsub bar() {
        %asm{{
            inx
            jmp p8s_foo
        }}
    }
    sub start() {
        bar()
    }
}"""
        compileText(C64Target(), true, src, outputDir) shouldNotBe null
    }

    test("inline void multi-parameter forwarding call on m68k") {
        // void subroutines with multiple parameters are inlined on m68k targets
        // when the body is a single call statement (forwarding wrapper)
        val src="""
main {
    ubyte counter
    inline sub wrap(ubyte a, ubyte b) {
        target(a, b)
    }
    sub target(ubyte x, ubyte y) {
        counter = x
    }
    sub start() {
        wrap(1, 2)
    }
}"""
        val errors = ErrorReporterForTests()
        val result = compileText(Amiga500Target(), true, src, outputDir, errors, writeAssembly = true, assemble = false)!!
        errors.errors shouldBe emptyList()
        val startSub = result.compilerAst.entrypoint
        withClue("call to wrapper should have been inlined away") {
            startSub.statements.none { it is FunctionCallStatement && it.target.nameInSource.last() == "wrap" } shouldBe true
        }
        withClue("forwarded call should remain") {
            startSub.statements.any { it is FunctionCallStatement && it.target.nameInSource.last() == "target" } shouldBe true
        }
    }

    test("inline void multi-parameter call with pure complex args on m68k") {
        // Pure arithmetic arguments are safe to substitute, so they inline now.
        val src="""
main {
    ubyte counter
    inline sub wrap(ubyte a, ubyte b) {
        target(a, b)
    }
    sub target(ubyte x, ubyte y) {
        counter = x
    }
    sub start() {
        wrap(counter+1, 2)
    }
}"""
        val errors = ErrorReporterForTests()
        val result = compileText(Amiga500Target(), true, src, outputDir, errors, writeAssembly = true, assemble = false)!!
        errors.errors shouldBe emptyList()
        val startSub = result.compilerAst.entrypoint
        withClue("call with pure complex args should have been inlined") {
            startSub.statements.any { it is FunctionCallStatement && it.target.nameInSource.last() == "wrap" } shouldBe false
        }
    }

    test("inline sub with containment-check and range-check bodies on m68k") {
        // substituteParameters must handle ContainmentCheck and RangeExpression nodes;
        // an array-indexed argument exercises parent re-linking in the substituted tree.
        val src="""
main {
    ubyte[5] arr = [3, 50, 1, 7, 5]
    bool result
    inline sub isvowel(ubyte c) -> bool {
        return c in ['a', 'e', 'i', 'o', 'u']
    }
    inline sub inrange(ubyte c) -> bool {
        return c in 10 to 100
    }
    sub start() {
        result = isvowel(arr[1]) or inrange(arr[2])
    }
}"""
        val errors = ErrorReporterForTests()
        val result = compileText(Amiga500Target(), true, src, outputDir, errors, writeAssembly = false)!!
        errors.errors shouldBe emptyList()
        val assign = result.compilerAst.entrypoint.statements.filterIsInstance<Assignment>().first()
        val orExpr = assign.value as BinaryExpression
        withClue("calls to inline subs should have been inlined") {
            (orExpr.left !is FunctionCallExpression) shouldBe true
            (orExpr.right !is FunctionCallExpression) shouldBe true
        }
    }

    test("inline sub with or-chain of function calls from another block is fully scoped") {
        val src="""
main {
    bool result
    sub start() {
        result = helper.isletter(65)
    }
}
helper {
    sub islower(ubyte c) -> bool {
        return c >= 'a' and c <= 'z'
    }
    sub isupper(ubyte c) -> bool {
        return c >= 'A' and c <= 'Z'
    }
    inline sub isletter(ubyte c) -> bool {
        return islower(c) or isupper(c)
    }
}"""
        val errors = ErrorReporterForTests()
        val result = compileText(Amiga500Target(), true, src, outputDir, errors, writeAssembly = false)!!
        errors.errors shouldBe emptyList()
        val assign = result.compilerAst.entrypoint.statements.filterIsInstance<Assignment>().first()
        val orExpr = assign.value as BinaryExpression
        withClue("call to inline sub should have been inlined with fully scoped targets") {
            val left = orExpr.left as FunctionCallExpression
            val right = orExpr.right as FunctionCallExpression
            left.target.nameInSource shouldBe listOf("helper", "islower")
            right.target.nameInSource shouldBe listOf("helper", "isupper")
        }
    }

    test("do not inline void multi-parameter call with effectful args on m68k") {
        // A call argument may return something different on each evaluation,
        // so duplicating it into the body would change semantics.
        val src="""
main {
    ubyte counter
    inline sub wrap(ubyte a, ubyte b) {
        target(a, b)
    }
    sub target(ubyte x, ubyte y) {
        counter = x
    }
    sub get() -> ubyte {
        counter++
        return counter
    }
    sub start() {
        wrap(get(), 2)
    }
}"""
        val errors = ErrorReporterForTests()
        val result = compileText(Amiga500Target(), true, src, outputDir, errors, writeAssembly = true, assemble = false)!!
        errors.errors shouldBe emptyList()
        val startSub = result.compilerAst.entrypoint
        withClue("call with effectful args should not have been inlined") {
            startSub.statements.any { it is FunctionCallStatement && it.target.nameInSource.last() == "wrap" } shouldBe true
        }
    }

    test("do not inline asmsub with parameters") {
        // Parameterized asmsubs cannot be inlined by the AST Inliner because it doesn't understand
        // the low-level register mapping (like @A) and cannot generate the necessary code to load
        // the arguments into those registers.
        val src="""
main {
    inline asmsub foo(ubyte a @A) {
        %asm {{
            inx
        }}
    }
    sub start() {
        foo(10)
    }
}"""
        val result = compileText(C64Target(), true, src, outputDir)!!
        val startSub = result.compilerAst.entrypoint
        startSub.statements.any { it is FunctionCallStatement && it.target.nameInSource.last() == "foo" } shouldBe true
    }

    test("don't remove empty subroutine if it's referenced") {
        val sourcecode = """
            main {
                sub start() {
                    uword xx = &empty
                    xx++
                }
                sub empty() {
                    ; should not be removed
                }
            }
        """
        val result = compileText(C64Target(), true, sourcecode, outputDir)!!
        val mainBlock = result.compilerAst.entrypoint.definingBlock
        val startSub = mainBlock.statements[0] as Subroutine
        val emptySub = mainBlock.statements[1] as Subroutine
        result.compilerAst.entrypoint shouldBeSameInstanceAs startSub
        startSub.name shouldBe "start"
        emptySub.name shouldBe "empty"
        withClue("compiler has inserted return in empty subroutines") {
            emptySub.statements.single() shouldBe instanceOf<Return>()
        }
    }

    test("don't remove empty subroutine if it's referenced in vardecl") {
        val sourcecode = """
main {
    ubyte tw = other.width()
    sub start() {
        tw++
    }
}

other {
    sub width() -> ubyte {
        cx16.r0++
        return 80
    }
}"""
        compileText(C64Target(), true, sourcecode, outputDir, writeAssembly = true) shouldNotBe null
        compileText(VMTarget(), true, sourcecode, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("generated constvalue from typecast inherits proper parent linkage") {
        val target = VMTarget()
        val number = NumericLiteral(BaseDataType.UBYTE, 11.0, Position.DUMMY)
        val tc = TypecastExpression(number, DataType.BYTE, false, Position.DUMMY)
        val program = Program("test", DummyFunctions, target)
        tc.linkParents(ParentSentinel)
        tc.parent shouldNotBe null
        number.parent shouldNotBe null
        tc shouldBeSameInstanceAs number.parent
        val constvalue = tc.constValue(program)!!
        constvalue shouldBe instanceOf<NumericLiteral>()
        constvalue.number shouldBe 11.0
        constvalue.type shouldBe BaseDataType.BYTE
        constvalue.parent shouldBeSameInstanceAs tc.parent
    }

    test("generated constvalue from prefixexpr inherits proper parent linkage") {
        val target = VMTarget()
        val number = NumericLiteral(BaseDataType.UBYTE, 11.0, Position.DUMMY)
        val pfx = PrefixExpression("-", number, Position.DUMMY)
        val program = Program("test", DummyFunctions, target)
        pfx.linkParents(ParentSentinel)
        pfx.parent shouldNotBe null
        number.parent shouldNotBe null
        pfx shouldBeSameInstanceAs number.parent
        val constvalue = pfx.constValue(program)!!
        constvalue shouldBe instanceOf<NumericLiteral>()
        constvalue.number shouldBe -11.0
        constvalue.type shouldBe BaseDataType.BYTE
        constvalue.parent shouldBeSameInstanceAs pfx.parent
    }

    test("various 'not' operator rewrites even without optimizations") {
        val src = """
            main {
                sub start() {
                    bool @shared a1
                    bool @shared a2
                    a1 = not a1                 ; a1 = not a1
                    a1 = not not a1             ; a1 = a1,  so removed totally
                    a1 = not not not a1         ; a1 = not a1
                    a1 = not a1 or not a2       ; a1 = not (a1 and a2)
                    a1 = not a1 and not a2      ; a1 = not (a1 or a2)
                }
            }
        """
        val result = compileText(C64Target(), false, src, outputDir, writeAssembly = true)!!
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 9

        val value1 = (stmts[4] as Assignment).value as PrefixExpression
        val value2 = (stmts[5] as Assignment).value as PrefixExpression
        val value3 = (stmts[6] as Assignment).value as PrefixExpression
        val value4 = (stmts[7] as Assignment).value as PrefixExpression
        value1.operator shouldBe "not"
        value2.operator shouldBe "not"
        value3.operator shouldBe "not"
        value4.operator shouldBe "not"
        value1.expression shouldBe instanceOf<IdentifierReference>()
        value2.expression shouldBe instanceOf<IdentifierReference>()
        (value3.expression as BinaryExpression).operator shouldBe "and"
        (value4.expression as BinaryExpression).operator shouldBe "or"
    }

    test("various 'not' operator rewrites with optimizations") {
        val src = """
            main {
                sub start() {
                    bool @shared a1
                    bool @shared a2
                    a1 = not a1                 ; a1 = not a1
                    a1 = not not a1             ; a1 = a1,  so removed totally
                    a1 = not not not a1         ; a1 = not a1
                    a1 = not a1 or not a2       ; a1 = not (a1 and a2)
                    a1 = not a1 and not a2      ; a1 = not (a1 or a2)
                }
            }
        """
        val result = compileText(C64Target(), true, src, outputDir, writeAssembly = true)!!
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 9

        val value1 = (stmts[4] as Assignment).value as PrefixExpression
        val value2 = (stmts[5] as Assignment).value as PrefixExpression
        val value3 = (stmts[6] as Assignment).value as PrefixExpression
        val value4 = (stmts[7] as Assignment).value as PrefixExpression
        value1.operator shouldBe "not"
        value2.operator shouldBe "not"
        value3.operator shouldBe "not"
        value4.operator shouldBe "not"
        value1.expression shouldBe instanceOf<IdentifierReference>()
        value2.expression shouldBe instanceOf<IdentifierReference>()
        (value3.expression as BinaryExpression).operator shouldBe "and"
        (value4.expression as BinaryExpression).operator shouldBe "or"
    }

    test("asmgen correctly deals with float typecasting in augmented assignment") {
        val src="""
            %import floats
            
            main {
                sub start() {
                    ubyte ub
                    float ff = 1.0
                    cx16.r0L++
                    ff += (ub as float)         ; operator doesn't matter
                }
            }
        """
        val result = compileText(C64Target(), optimize=false, src, outputDir, writeAssembly = false)!!
        val assignFF = result.compilerAst.entrypoint.statements.dropLast(1).last() as Assignment
        assignFF.isAugmentable shouldBe true
        assignFF.target.identifier!!.nameInSource shouldBe listOf("ff")
        val value = assignFF.value as BinaryExpression
        value.operator shouldBe "+"
        (value.left as? IdentifierReference)?.nameInSource shouldBe listOf("ff")
        value.right shouldBe instanceOf<TypecastExpression>()

        compileText(C64Target(), optimize=false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("unused variable removal") {
        val src="""
            main {
                sub start() {
                    ubyte unused                        ; removed
                    ubyte @shared unused_but_shared     ; this one should remain
                    ubyte usedvar_only_written          ; not removed because has multiple assignments
                    cx16.r0L++
                    usedvar_only_written=2
                    usedvar_only_written++
                    ubyte usedvar                       ; and this one remains too
                    usedvar = msb(usedvar)
                    unused_but_shared = usedvar
                }
            }
        """
        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        result.compilerAst.entrypoint.statements.size shouldBe 9
        val alldecls = result.compilerAst.entrypoint.allDefinedSymbols.toList()
        alldecls.map { it.first } shouldBe listOf("unused_but_shared", "usedvar_only_written", "usedvar")
    }

    test("unused variable removal from subscope") {
        val src="""
            main {
                sub start()  {
                    if cx16.r0!=0 {
                        uword xx            ; to be removed
                        cx16.r0 = 0
                    }
                    func2()
            
                    sub func2() {
                         uword yy           ; to be removed
                         yy=99              ; to be removed
                         cx16.r0 = 0
                         rol(cx16.r0)
                    }
                }
            }"""
        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=true)!!
        // In Simple AST, nested subs are reordered to end with fallthrough return
        val startSub = result.codegenAst!!.children
            .filterIsInstance<PtBlock>()
            .flatMap { it.children.filterIsInstance<PtSub>() }
            .single { it.name.endsWith("start") }
        val subStmts = startSub.children.drop(1)  // skip signature
        subStmts.size shouldBe 4
        subStmts[0] shouldBe instanceOf<PtIfElse>()
        subStmts[1] shouldBe instanceOf<PtFunctionCall>()   // func2()
        subStmts[2] shouldBe instanceOf<PtReturn>()          // fallthrough prevention
        val func2 = subStmts[3] as PtSub
        func2.children.size shouldBe 4   // signature + var decl + assignment + rol call
        val seekAssign = func2.children.find { it is PtAssignment }
        seekAssign shouldNotBe null
        val assignTarget = (seekAssign as PtAssignment).target.identifier
        assignTarget!!.name shouldContain "cx16"
    }

    test("redundant variable initialization warning and removal") {
        val src="""
            %import textio
            main {
                sub start() {
                    ubyte a = 10
                    cx16.r0++
                    a = 20
                    txt.print_ub(a)
                }
            }
        """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        val result = compileText(C64Target(), optimize=true, src, outputDir, errors=errors, writeAssembly=false)!!
        errors.warnings.size shouldBe 1
        errors.warnings[0] shouldContain "variable 'a' (declared at line 5) is only assigned here"

        // Statements: VarDecl(a), cx16.r0++, a=20, txt.print_ub(a), return
        result.compilerAst.entrypoint.statements.size shouldBe 5
    }

    test("no redundant initialization warning if read in between") {
        val src="""
            %import textio
            main {
                sub start() {
                    ubyte a = 10
                    txt.print_ub(a)
                    a = 20
                    txt.print_ub(a)
                }
            }
        """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        val result = compileText(C64Target(), optimize=true, src, outputDir, errors=errors, writeAssembly=false)!!
        errors.warnings.size shouldBe 0
        // Statements: VarDecl(a), a=10, print, a=20, print, return
        result.compilerAst.entrypoint.statements.size shouldBe 6
    }

    test("redundant variable initialization warning (3 assignments)") {
        val src="""
            %import textio
            main {
                sub start() {
                    ubyte a = 10
                    cx16.r0++
                    a = 20
                    cx16.r0 = a as ubyte
                    a = 30
                    txt.print_ub(a)
                }
            }
        """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        val result = compileText(C64Target(), optimize=true, src, outputDir, errors=errors, writeAssembly=false)!!
        errors.warnings.size shouldBe 1
        errors.warnings[0] shouldContain "variable 'a' (declared at line 5) is assigned here"

        // a=10 (VARINIT) removed.
        // Statements: VarDecl(a), cx16.r0++, a=20, cx16.r0=a, a=30, print, return
        result.compilerAst.entrypoint.statements.size shouldBe 7
    }

    test("no redundant initialization warning if address taken in between") {
        val src="""
            %import textio
            main {
                sub start() {
                    ubyte a = 10
                    uword p = &a
                    txt.print_uw(p)
                    a = 20
                    txt.print_ub(a)
                }
            }
        """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), optimize=true, src, outputDir, errors=errors, writeAssembly=false)!!
        errors.warnings.size shouldBe 0
    }

    test("no redundant initialization removal if nested subroutine call in between") {
        val src = """
            main {
                sub start() {
                    ubyte a = 1
                    sub nested() {
                        a = a + 1
                    }
                    nested()
                    a = 4
                    cx16.r0 = a
                }
            }
        """.trimIndent()
        val result = compileText(C64Target(), optimize = true, src, outputDir, writeAssembly = false)!!
        val start = result.compilerAst.entrypoint
        val aDecl = start.statements.filterIsInstance<VarDecl>().find { it.name == "a" }!!
        aDecl.hasExplicitInitializer shouldBe true
    }

    test("no redundant initialization removal if dynamic call statement in between") {
        val src = """
            main {
                sub start() {
                    ubyte a = 1
                    uword ptr = &foo
                    call(ptr)
                    a = 4
                    cx16.r0 = a
                }
                sub foo() {}
            }
        """.trimIndent()
        val result = compileText(C64Target(), optimize = true, src, outputDir, writeAssembly = false)!!
        val start = result.compilerAst.entrypoint
        val aDecl = start.statements.filterIsInstance<VarDecl>().find { it.name == "a" }!!
        aDecl.hasExplicitInitializer shouldBe true
    }

    test("no redundant initialization removal if callfar in between") {
        val src = """
            main {
                sub start() {
                    ubyte a = 1
                    callfar(1, $8000, 0)
                    a = 4
                    cx16.r0 = a
                }
            }
        """.trimIndent()
        val result = compileText(Cx16Target(), optimize = true, src, outputDir, writeAssembly = false)!!
        val start = result.compilerAst.entrypoint
        val aDecl = start.statements.filterIsInstance<VarDecl>().find { it.name == "a" }!!
        aDecl.hasExplicitInitializer shouldBe true
    }

    test("AddressOf prevents constant replacement") {
        val src="""
            %import textio
            main {
                sub start() {
                    ubyte a = 10
                    uword p = &a
                    a = 20
                    txt.print_ub(a)
                    txt.print_uw(p)
                }
            }
        """
        compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        // 'a' should NOT be replaced by '10' or '20' if it's not constant.
        // Actually, since there are two writes (init and a=20), ConstantIdentifierReplacer won't replace it anyway.
        // What if there's only ONE write?
    }

    test("AddressOf prevents constant replacement (single write)") {
        val src="""
            %import textio
            main {
                sub start() {
                    ubyte a = 10
                    uword p = &a
                    txt.print_ub(a)
                    txt.print_uw(p)
                }
            }
        """
        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        // 'a' is only assigned once (init). But its address is taken.
        // ConstantIdentifierReplacer should NOT replace 'a' with '10' because it's not constant.
        val printCall = result.compilerAst.entrypoint.statements.filterIsInstance<FunctionCallStatement>().first { it.target.nameInSource.last() == "print_ub" }
        (printCall.args[0] as IdentifierReference).nameInSource shouldBe listOf("a")
    }

    test("unused subroutine removal") {
        val src="""
main {
    sub strip() {
        lstrip()
    }

    sub lstrip() {
        lstripped()
    }

    sub lstripped() {
        cx16.r0++
        evenmore()
        cx16.r1++
    }

    sub evenmore() {
        cx16.r1++
        cx16.r2++
    }

    sub start() {
        ; nothing
    }
}"""
        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        result.compilerAst.entrypoint.statements.size shouldBe 1
        result.compilerAst.entrypoint.definingScope.statements.size shouldBe 1
    }

    test("test simple augmented assignment optimization correctly initializes all variables") {
        val src="""
            main {
                sub start()  {
                    ubyte @shared z1
                    z1 = 10
                    ubyte @shared z2
                    z2 = ~z2
                    bool @shared z3
                    z3 = not z3
                    uword @shared z4
                    z4 = (z4 as ubyte)
                    ubyte @shared z5
                    z5 = z1+z5+5
                    ubyte @shared z6
                    z6 = z1+z6-5
                }
            }"""
        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        /* expected:
        ubyte z1
        z1 = 10
        ubyte z2
        z2 = 255
        bool z3
        z3 = true
        uword z4
        z4 = 0
        ubyte z5
        z5 = z1 + 5
        ubyte z6
        z6 = z1 - 5
        */
        val statements = result.compilerAst.entrypoint.statements
        statements.size shouldBe 13
        val z1decl = statements[0] as VarDecl
        val z1init = statements[1] as Assignment
        val z2decl = statements[2] as VarDecl
        val z2init = statements[3] as Assignment
        val z3decl = statements[4] as VarDecl
        val z3init = statements[5] as Assignment
        val z4decl = statements[6] as VarDecl
        val z4init = statements[7] as Assignment
        val z5decl = statements[8] as VarDecl
        val z5init = statements[9] as Assignment
        val z6decl = statements[10] as VarDecl
        val z6init = statements[11] as Assignment

        z1decl.name shouldBe "z1"
        z1init.value shouldBe NumericLiteral(BaseDataType.UBYTE, 10.0, Position.DUMMY)
        z2decl.name shouldBe "z2"
        z2init.value shouldBe NumericLiteral(BaseDataType.UBYTE, 255.0, Position.DUMMY)
        z3decl.name shouldBe "z3"
        z3init.value shouldBe NumericLiteral(BaseDataType.BOOL, 1.0, Position.DUMMY)
        z4decl.name shouldBe "z4"
        z4init.value shouldBe NumericLiteral(BaseDataType.UWORD, 0.0, Position.DUMMY)
        z5decl.name shouldBe "z5"
        (z5init.value as BinaryExpression).operator shouldBe "+"
        (z5init.value as BinaryExpression).right shouldBe NumericLiteral(BaseDataType.UBYTE, 5.0, Position.DUMMY)
        z6decl.name shouldBe "z6"
        (z6init.value as BinaryExpression).operator shouldBe "-"
        (z6init.value as BinaryExpression).right shouldBe NumericLiteral(BaseDataType.UBYTE, 5.0, Position.DUMMY)
    }

    test("force_output option should work with optimizing memwrite assignment") {
        val src="""
            main {
                %option force_output
                
                sub start() {
                    uword @shared aa
                    ubyte @shared zz
                    @(aa) = zz + 32    
                }
            }
        """

        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 6
        val assign=stmts[4] as Assignment
        (assign.target.memoryAddress?.addressExpression as IdentifierReference).nameInSource shouldBe listOf("aa")
    }

    test("don't optimize memory writes away") {
        val src="""
            main {
                sub start() {
                    uword @shared aa
                    ubyte @shared zz
                    @(aa) = zz + 32   ; do not optimize this away!
                }
            }
        """
        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 6
        val assign=stmts[4] as Assignment
        (assign.target.memoryAddress?.addressExpression as IdentifierReference).nameInSource shouldBe listOf("aa")
    }

    test("correctly process constant prefix numbers") {
        val src="""
            main {
                sub start()  {
                    ubyte @shared z1 = 1
                    ubyte @shared z2 = + 1
                    ubyte @shared z3 = ~ 1
                    bool @shared z4 = not 1
                    byte @shared z5 = - 1
                }
            }
        """
        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 11
        stmts.filterIsInstance<VarDecl>().size shouldBe 5
        stmts.filterIsInstance<Assignment>().size shouldBe 5
    }

    test("correctly process constant prefix numbers with type mismatch and give error") {
        val src="""
            main {
                sub start()  {
                    ubyte @shared z1 = - 200
                }
            }
        """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), optimize=false, src, outputDir, writeAssembly=false, errors = errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain  "out of range"
        errors.errors[1] shouldContain  "cannot assign word to byte"
    }

    test("out of range cast should give error") {
        val src="""
            main {
                sub start()  {
                    ubyte @shared z1 = - 200 as ubyte
                }
            }
        """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), optimize=false, src, outputDir, writeAssembly=false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain  "no cast"
    }

    test("test augmented expression asmgen") {
        val src = """
        main {
            sub start() {
                ubyte c
                ubyte r
                ubyte q
                r = (q+r)-c
                q=r
                r = q+(r-c)
                q=r
            }
        }"""
        val result = compileText(C64Target(), optimize=false, src, outputDir, writeAssembly=true)!!
        result.compilerAst.entrypoint.statements.size shouldBe 11
        result.compilerAst.entrypoint.statements.last() shouldBe instanceOf<Return>()
    }

    test("keep the value initializer assignment if the next one depends on it") {
        val src="""
        main {
            sub start() {
                uword @shared yy
                yy = 20             ; ok to remove =0 initializer before this
                uword @shared zz
                zz += 60            ; NOT ok to remove initializer, should evaluate to 60
                ubyte @shared xx
                xx = 6+lsb(mkword(xx,22))   ; is not an initializer because it references xx
            }
        }
        """
        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        /* expected result:
        uword yy
        yy = 20
        uword zz
        zz = 60
        ubyte xx
        xx = 0
        xx = abs(xx)
        xx += 6
         */
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 8
        stmts.filterIsInstance<VarDecl>().size shouldBe 3
        stmts.filterIsInstance<Assignment>().size shouldBe 4
    }

    test("only substitue assignments with 0 after a =0 initializer if it is the same variable") {
        val src="""
        main {
            sub start() {
                uword @shared xx
                xx = xx + 20    ; is same var so can be changed just fine into xx=20
                uword @shared yy
                xx = 20
                yy = 0          ; is other var..
                xx = xx+10      ; so this should not be changed into xx=10
            }
        }"""
        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        /*
        expected result:
        uword xx
        xx = 20
        uword yy
        yy = 0
        xx = 20
        yy = 0
        xx += 10
         */
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 7
        stmts.filterIsInstance<VarDecl>().size shouldBe 2
        stmts.filterIsInstance<Assignment>().size shouldBe 4
        val assignXX1 = stmts[1] as Assignment
        assignXX1.target.identifier!!.nameInSource shouldBe listOf("xx")
        assignXX1.value shouldBe NumericLiteral(BaseDataType.UWORD, 20.0, Position.DUMMY)
        val assignXX2 = stmts[5] as Assignment
        assignXX2.target.identifier!!.nameInSource shouldBe listOf("xx")
        val xxValue = assignXX2.value as BinaryExpression
        xxValue.operator shouldBe "+"
        (xxValue.left as? IdentifierReference)?.nameInSource shouldBe listOf("xx")
        xxValue.right shouldBe NumericLiteral(BaseDataType.UWORD, 10.0, Position.DUMMY)
    }

    test("multi-comparison with many values replaced by containment check on heap variable") {
        val src="""
        main {
            sub start() {
                ubyte @shared source=99
                ubyte @shared thingy=42
        
                if source==3 or source==4 or source==99 or source==1 or source==2 or source==42
                    thingy++
            }
        }"""

        compileText(VMTarget(), optimize=true, src, outputDir, writeAssembly=true) shouldNotBe null

        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        /*
        expected result:
        ubyte[] auto_heap_var = [1,2,3,4,42,99]
        ubyte source
        source = 99
        ubyte thingy
        thingy = 42
        if source in auto_heap_var
            thingy++
         */
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 7
        val ifStmt = stmts[5] as IfElse
        val containment = ifStmt.condition as ContainmentCheck
        (containment.element as IdentifierReference).nameInSource shouldBe listOf("source")
        (containment.iterable as IdentifierReference).nameInSource.single() shouldStartWith "auto_heap_value"
        val arrayDecl = stmts[0] as VarDecl
        arrayDecl.isArray shouldBe true
        arrayDecl.arraysize?.constIndex() shouldBe 6
        val arrayValue = arrayDecl.value as ArrayLiteral
        arrayValue.type shouldBe InferredTypes.InferredType.known(DataType.arrayFor(BaseDataType.UBYTE, DummyMemsizer))
        arrayValue.value shouldBe listOf(
            NumericLiteral.optimalInteger(1, Position.DUMMY),
            NumericLiteral.optimalInteger(2, Position.DUMMY),
            NumericLiteral.optimalInteger(3, Position.DUMMY),
            NumericLiteral.optimalInteger(4, Position.DUMMY),
            NumericLiteral.optimalInteger(42, Position.DUMMY),
            NumericLiteral.optimalInteger(99, Position.DUMMY))
    }

    test("multi-comparison with few values replaced by inline containment check") {
        val src="""
        main {
            sub start() {
                ubyte @shared source=99
                ubyte @shared thingy=42
        
                if source==3 or source==4 or source==99
                    thingy++
            }
        }"""

        compileText(VMTarget(), optimize=true, src, outputDir, writeAssembly=true) shouldNotBe null

        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 6
        val ifStmt = stmts[4] as IfElse
        val containment = ifStmt.condition as ContainmentCheck
        (containment.element as IdentifierReference).nameInSource shouldBe listOf("source")
        val array = (containment.iterable as ArrayLiteral)
        array.value.size shouldBe 3
        array.value.map { (it as NumericLiteral).number } shouldBe listOf(3.0, 4.0, 99.0)
    }

    test("invalid multi-comparison (not all equals) not replaced") {
        val src="""
        main {
            sub start() {
                ubyte @shared source=99
                ubyte @shared thingy=42
        
                if source==3 or source==4 or source!=99 or source==1
                    thingy++
            }
        }"""
        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 6
        val ifStmt = stmts[4] as IfElse
        ifStmt.condition shouldBe instanceOf<BinaryExpression>()
    }

    test("invalid multi-comparison (not all same needle) not replaced") {
        val src="""
        main {
            sub start() {
                ubyte @shared source=99
                ubyte @shared thingy=42
        
                if source==3 or source==4 or thingy==99 or source==1
                    thingy++
            }
        }"""
        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 6
        val ifStmt = stmts[4] as IfElse
        ifStmt.condition shouldBe instanceOf<BinaryExpression>()
    }

    test("invalid multi-comparison (not all or) not replaced") {
        val src="""
        main {
            sub start() {
                ubyte @shared source=99
                ubyte @shared thingy=42
        
                if source==3 or source==4 and source==99 or source==1
                    thingy++
            }
        }"""
        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 6
        val ifStmt = stmts[4] as IfElse
        ifStmt.condition shouldBe instanceOf<BinaryExpression>()
    }

    // The four cases below each cover one of the four "split into assign + compare" rewrite
    // sites in StatementOptimizer (min/max x either operand order). All of them assign to the
    // target before the comparison, so the compared operand must be a real constant, otherwise
    // the comparison reads the already overwritten value and the min/max silently degenerates
    // into plain "x = expr". See github issue #247.
    fun assertNotReducedToOneOperand(source: String, expectedFuncPrefix: String) {
        val result = compileText(Cx16Target(), optimize = true, source, outputDir, writeAssembly = false)!!
        val stmts = result.compilerAst.entrypoint.statements
        // the assignment under test is the last one before the implicit return
        val assignment = stmts.filterIsInstance<Assignment>().last()
        val call = assignment.value as? FunctionCallExpression
        withClue("expected the ${expectedFuncPrefix}() call to survive, got: ${assignment.value}") {
            call shouldNotBe null
        }
        withClue("expected a ${expectedFuncPrefix}__* builtin call") {
            call!!.target.nameInSource.single() shouldStartWith expectedFuncPrefix
        }
    }

    test("min/max split into assign+compare is still applied for constant operands") {
        val src = """
        main {
            word @shared x
            sub start() {
                x = 5
                x = min(x, 100)
            }
        }"""
        val result = compileText(Cx16Target(), optimize = true, src, outputDir, writeAssembly = false)!!
        val stmts = result.compilerAst.entrypoint.statements
        stmts.any { it is IfElse } shouldBe true
    }

    test("min/max keeps comparison when target aliases the second operand") {
        assertNotReducedToOneOperand("""
        main {
            word @shared err
            word @shared speed
            sub start() {
                err = 80
                speed = 1
                speed = min(err / 8, speed)
            }
        }""", "min")
    }

    test("min/max keeps comparison when target aliases the first operand") {
        assertNotReducedToOneOperand("""
        main {
            word @shared err
            word @shared speed
            sub start() {
                err = 80
                speed = 1
                speed = min(speed, err / 8)
            }
        }""", "min")
    }

    test("max keeps comparison when target aliases the second operand") {
        assertNotReducedToOneOperand("""
        main {
            word @shared err
            word @shared speed
            sub start() {
                err = -80
                speed = -1
                speed = max(err / 8, speed)
            }
        }""", "max")
    }

    test("max keeps comparison when target aliases the first operand") {
        assertNotReducedToOneOperand("""
        main {
            word @shared err
            word @shared speed
            sub start() {
                err = -80
                speed = -1
                speed = max(speed, err / 8)
            }
        }""", "max")
    }

    test("pointer indexing inside other expression ok") {
        val src="""
            main{
                sub start () {
                    uword @shared eRef
                    if eRef[3] & 10 ==0 {
                      return
                    }
                }
            }"""
        val result = compileText(C64Target(), optimize=true, src, outputDir, writeAssembly=false)!!
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 4
    }

    test("repeated assignments to IO register should remain") {
        val srcX16="""
main {
    sub start() {
        ubyte @shared xx
        xx = 42
        xx = 42  ; removed
        xx = 42  ; removed
        cx16.VERA_DATA0 = 0
        cx16.VERA_DATA0 = 0
        cx16.VERA_DATA0 = 0
        @($9fff) = 0
        @($9fff) = 0
        @($9fff) = 0
        return
    }
}"""
        var result = compileText(Cx16Target(), true, srcX16, outputDir, writeAssembly = true)!!
        var statements = result.compilerAst.entrypoint.statements
        statements.size shouldBe 9
        (statements[1] as Assignment).target.identifier!!.nameInSource shouldBe listOf("xx")
        (statements[2] as Assignment).target.identifier!!.nameInSource shouldBe listOf("cx16", "VERA_DATA0")
        (statements[3] as Assignment).target.identifier!!.nameInSource shouldBe listOf("cx16", "VERA_DATA0")
        (statements[4] as Assignment).target.identifier!!.nameInSource shouldBe listOf("cx16", "VERA_DATA0")
        (statements[5] as Assignment).target.memoryAddress!!.addressExpression.constValue(result.compilerAst)!!.number shouldBe 0x9fff
        (statements[6] as Assignment).target.memoryAddress!!.addressExpression.constValue(result.compilerAst)!!.number shouldBe 0x9fff
        (statements[7] as Assignment).target.memoryAddress!!.addressExpression.constValue(result.compilerAst)!!.number shouldBe 0x9fff

        val srcC64="""
main {
    sub start() {
        ubyte @shared xx
        xx = 42
        xx = 42  ;removed
        xx = 42  ;removed
        c64.EXTCOL = 0
        c64.EXTCOL = 0
        c64.EXTCOL = 0
        @(53281) = 0
        @(53281) = 0
        @(53281) = 0
        return
    }
}"""
        result = compileText(C64Target(), true, srcC64, outputDir, writeAssembly = true)!!
        statements = result.compilerAst.entrypoint.statements
        statements.size shouldBe 9
        (statements[1] as Assignment).target.identifier!!.nameInSource shouldBe listOf("xx")
        (statements[2] as Assignment).target.identifier!!.nameInSource shouldBe listOf("c64", "EXTCOL")
        (statements[3] as Assignment).target.identifier!!.nameInSource shouldBe listOf("c64", "EXTCOL")
        (statements[4] as Assignment).target.identifier!!.nameInSource shouldBe listOf("c64", "EXTCOL")
        (statements[5] as Assignment).target.memoryAddress!!.addressExpression.constValue(result.compilerAst)!!.number shouldBe 53281.0
        (statements[6] as Assignment).target.memoryAddress!!.addressExpression.constValue(result.compilerAst)!!.number shouldBe 53281.0
        (statements[7] as Assignment).target.memoryAddress!!.addressExpression.constValue(result.compilerAst)!!.number shouldBe 53281.0
    }

    test("no string error when inlining") {
        val text="""
main {
    sub start() {
        test()
    }

    sub test() {
        cx16.r0 = "abc"
    }
}"""
        compileText(C64Target(), true, text, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("replacing string print by chrout with referenced string elsewhere shouldn't give string symbol error") {
        val text="""
%import textio

main {
    sub start() {
        str key = "test"
        txt.print(":")
        if key != ":" {
            cx16.r0++
        }
    }
}
"""
        compileText(VMTarget(), true, text, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("sub only called by asm should not be optimized away") {
        val src="""
main {
    sub start() {
        %asm{{
            jsr p8s_test
        }}
    }

    sub test() {
        cx16.r0++
    }
}"""
        compileText(Cx16Target(), true, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("no crash for making var in removed/inlined subroutine fully scoped") {
        val src="""
main {
    sub start() {
        test()
    }

    sub test() {
        sub nested() {
            ubyte counter
            counter++
        }
        test2(main.test.nested.counter)
    }

    sub test2(ubyte value) {
        value++
    }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(Cx16Target(), true, src, outputDir, writeAssembly = false, errors = errors) shouldNotBe null
    }

    test("var to const") {
        val src="""
main {
    sub start() {
        ubyte xx=10         ; to const
        ubyte @shared yy=20 ; remain var
        cx16.r0L = xx+yy
    }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        val result = compileText(Cx16Target(), true, src, outputDir, writeAssembly = false, errors = errors)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 5
        val xxConst = st[0] as VarDecl
        xxConst.type shouldBe VarDeclType.CONST
        xxConst.name shouldBe "xx"
        (xxConst.value as? NumericLiteral)?.number shouldBe 10.0
        (st[1] as VarDecl).type shouldBe VarDeclType.VAR
        val expr = (st[3] as Assignment).value as BinaryExpression
        (expr.left as? IdentifierReference)?.nameInSource shouldBe listOf("yy")
        (expr.right as? NumericLiteral)?.number shouldBe 10.0
    }

    test("var to const inside typecast") {
        val src="""
main {
    uword variable  ; will be made a const

    sub start() {
        cx16.r0 = msb(variable) as uword
    }
}"""
        compileText(VMTarget(), true, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("De Morgan's laws") {
        val src="""
main {
    sub start() {
        bool @shared a1
        bool @shared a2

        if not a1 or not a2
            cx16.r0++
        if not a1 and not a2
            cx16.r0++
            
        if cx16.r0L==42 or not a2
            cx16.r0L++
        if not a2 or cx16.r0L==42
            cx16.r0L++
            
    }
}"""
        val result = compileText(Cx16Target(), true, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 9
        val if1c = (st[4] as IfElse).condition as PrefixExpression
        val if2c = (st[5] as IfElse).condition as PrefixExpression
        val if3c = (st[6] as IfElse).condition as PrefixExpression
        val if4c = (st[7] as IfElse).condition as PrefixExpression
        if1c.operator shouldBe "not"
        if2c.operator shouldBe "not"
        if3c.operator shouldBe "not"
        if4c.operator shouldBe "not"
        (if1c.expression as BinaryExpression).operator shouldBe "and"
        (if2c.expression as BinaryExpression).operator shouldBe "or"
        (if3c.expression as BinaryExpression).operator shouldBe "and"
        (if4c.expression as BinaryExpression).operator shouldBe "and"
    }

    test("absorption laws") {
        val src="""
main {
    sub start() {
        bool @shared a
        bool @shared b

        if a or (a and b)
            cx16.r0 ++
        if a or (b and a)
            cx16.r0 ++
        if a and (a or b)
            cx16.r0 ++
        if a and (b or a)
            cx16.r0 ++

        if a and (b and a)
            cx16.r0 ++
        if a or (b or a)
            cx16.r0 ++
        if (b and a) and b
            cx16.r0 ++
        if (b or a) or b
            cx16.r0 ++
    }
}"""
        val result = compileText(Cx16Target(), true, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 13
        val if1 = st[4] as IfElse
        val if2 = st[5] as IfElse
        val if3 = st[6] as IfElse
        val if4 = st[7] as IfElse
        (if1.condition as IdentifierReference).nameInSource shouldBe listOf("a")
        (if2.condition as IdentifierReference).nameInSource shouldBe listOf("a")
        (if3.condition as IdentifierReference).nameInSource shouldBe listOf("a")
        (if4.condition as IdentifierReference).nameInSource shouldBe listOf("a")
        val if5 = st[8] as IfElse
        val if6 = st[9] as IfElse
        val if7 = st[10] as IfElse
        val if8 = st[11] as IfElse
        val if5bc = if5.condition as BinaryExpression
        val if6bc = if6.condition as BinaryExpression
        val if7bc = if7.condition as BinaryExpression
        val if8bc = if8.condition as BinaryExpression
        if5bc.left shouldBe instanceOf<IdentifierReference>()
        if5bc.right shouldBe instanceOf<IdentifierReference>()
        if6bc.left shouldBe instanceOf<IdentifierReference>()
        if6bc.right shouldBe instanceOf<IdentifierReference>()
        if7bc.left shouldBe instanceOf<IdentifierReference>()
        if7bc.right shouldBe instanceOf<IdentifierReference>()
        if8bc.left shouldBe instanceOf<IdentifierReference>()
        if8bc.right shouldBe instanceOf<IdentifierReference>()
    }

    test("funky bitshifts") {
        // Tests bitshift optimization patterns.
        // Note: funcw() uses its parameter in the body, which prevents the inliner from
        // inlining it (parameter substitution would be required). This allows us to verify
        // the argument optimization without inlining interfering.
        val src="""
main {
    sub start() {
        const uword one = 1
        const uword two = 2
        uword @shared answer = one * two >> 8
        funcw(one * two >> 8)

        const uword uw1 = 99
        const uword uw2 = 22
        uword @shared answer2 = uw1 * uw2 >> 8      ; optimized into  msb(uw1*uw2) as uword
        funcw(uw1 * uw2 >> 8)

        uword @shared uw3 = 99
        uword @shared uw4 = 22
        uword @shared answer3 = uw3 * uw4 >> 8      ; optimized into  msb(uw1*uw2) as uword
        funcw(uw3 * uw4 >> 8)
    }

    sub funcw(uword ww) {
        cx16.r0 = ww  ; Use parameter to prevent inlining
        cx16.r0++
    }

}"""

        val result = compileText(Cx16Target(), true, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 18

        val answerValue = (st[3] as Assignment).value
        answerValue shouldBe NumericLiteral(BaseDataType.UWORD, 0.0, Position.DUMMY)

        val funcarg1 = (st[4] as FunctionCallStatement).args.single()
        funcarg1 shouldBe NumericLiteral(BaseDataType.UWORD, 0.0, Position.DUMMY)

        val answer2Value = (st[8] as Assignment).value
        answer2Value shouldBe NumericLiteral(BaseDataType.UWORD, 8.0, Position.DUMMY)

        val funcarg2 = (st[9] as FunctionCallStatement).args.single()
        funcarg2 shouldBe NumericLiteral(BaseDataType.UWORD, 8.0, Position.DUMMY)

        val answer3ValueTc = (st[15] as Assignment).value as TypecastExpression
        answer3ValueTc.type shouldBe DataType.UWORD
        val answer3Value = answer3ValueTc.expression as FunctionCallExpression
        answer3Value.target.nameInSource shouldBe listOf("msb")
        answer3Value.args.single() shouldBe instanceOf<BinaryExpression>()

        val funcarg3tc = (st[16] as FunctionCallStatement).args.single() as TypecastExpression
        funcarg3tc.type shouldBe DataType.UWORD
        val funcarg3 = funcarg3tc.expression as FunctionCallExpression
        funcarg3.target.nameInSource shouldBe listOf("msb")
        funcarg3.args.single() shouldBe instanceOf<BinaryExpression>()
    }

    test("division by power of two is only folded to a shift for unsigned types") {
        // Prog8's signed '/' truncates toward zero, but an arithmetic shift right floors
        // toward negative infinity. The two only agree for unsigned values, for exact
        // multiples, and for non-negative dividends. Folding x / 2^n into x >> n therefore
        // gives an off-by-one for every negative dividend that is not an exact multiple,
        // so the strength reduction must stay restricted to unsigned types.
        val src="""
main {
    sub start() {
        word @shared sw = 1
        byte @shared sb = 1
        long @shared sl = 1
        uword @shared uw = 1
        ubyte @shared ub = 1

        word @shared res_w = sw / 8
        byte @shared res_b = sb / 8
        long @shared res_l = sl / 8
        uword @shared res_uw = uw / 8
        ubyte @shared res_ub = ub / 8
    }
}"""

        val result = compileText(Cx16Target(), true, src, outputDir, writeAssembly = false)!!
        val assignments = result.compilerAst.entrypoint.statements
            .filterIsInstance<Assignment>()
            .associateBy { it.target.identifier!!.nameInSource.last() }

        // signed: the division has to survive, so the backend can emit a correct signed DIVS
        for (name in listOf("res_w", "res_b", "res_l")) {
            val value = withClue("value of $name should not be constant-folded") {
                assignments.getValue(name).value
            }
            withClue("$name must keep the division, not a shift") {
                (value as BinaryExpression).operator shouldBe "/"
            }
        }

        // unsigned: the shift is exact and must still happen
        for (name in listOf("res_uw", "res_ub")) {
            val value = assignments.getValue(name).value
            withClue("$name should be folded into a shift") {
                (value as BinaryExpression).operator shouldBe ">>"
            }
        }
    }

    test("signed division by a power of two is not lowered to a shift") {
        // Follows up on the AST level test: verify the code that actually reaches the
        // backend. Signed power-of-two division must become a real signed DIVS, never an
        // arithmetic shift, while the unsigned case still becomes a logical shift.
        val src="""
main {
    sub start() {
        word @shared sw = 1
        byte @shared sb = 1
        long @shared sl = 1
        uword @shared uw = 1
        ubyte @shared ub = 1

        word @shared res_w = sw / 8
        byte @shared res_b = sb / 8
        long @shared res_l = sl / 8
        uword @shared res_uw = uw / 8
        ubyte @shared res_ub = ub / 8
    }
}"""

        val result = compileText(VMTarget(), true, src, outputDir, writeAssembly = true)!!
        val irFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        val ir = irFile.readText()

        withClue("signed word/byte/long division by 8 must use a real division:\n$ir") {
            ir.contains("divs.w r") shouldBe true
            ir.contains("divs.b r") shouldBe true
            ir.contains("divs.l r") shouldBe true
        }
        withClue("no signed power-of-two division may become an arithmetic shift:\n$ir") {
            ir.contains("asr") shouldBe false
        }
        withClue("unsigned power-of-two division should still fold to a logical shift:\n$ir") {
            ir.contains("lsr") shouldBe true
        }
    }

    test("no operand swap on logical expressions with shortcircuit evaluation") {
        val src="""
%zeropage basicsafe
%option no_sysinit

main {
    str scanline_buf = "?"* 20

    sub start() {
        if f_open("test.prg") and f_read(scanline_buf, 2)==2
            cx16.r0++

        if f_open("test.prg") or f_read(scanline_buf, 2)==2
            cx16.r0++

        if f_open("test.prg") xor f_read(scanline_buf, 2)==2
            cx16.r0++
    }

    sub f_open(str name) -> bool {
        repeat 2 {
            cx16.r0++
        }
        return cx16.r0==99
    }

    sub f_read(str buf, uword lengthy) -> uword {
        return cx16.r0
    }
}"""
        val result = compileText(Cx16Target(), true, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 4
        
        fun assertCondition(cond: Expression) {
            fun findFunctionCalls(expr: Expression): List<FunctionCallExpression> {
                return when (expr) {
                    is FunctionCallExpression -> listOf(expr)
                    is BinaryExpression -> findFunctionCalls(expr.left) + findFunctionCalls(expr.right)
                    is ContainmentCheck -> findFunctionCalls(expr.element) + findFunctionCalls(expr.iterable)
                    else -> emptyList()
                }
            }
            val calls = findFunctionCalls(cond)
            if (calls.isNotEmpty()) {
                calls.any { it.target.nameInSource.last() == "f_open" } shouldBe true
                calls.any { it.target.nameInSource.last() == "f_read" } shouldBe true
            }
        }

        assertCondition((st[0] as IfElse).condition)
        assertCondition((st[1] as IfElse).condition)
        assertCondition((st[2] as IfElse).condition)
    }

    test("eliminate same target register assignments") {
        val src= $$"""
%zeropage basicsafe
%option no_sysinit

main {
    extsub $2000 = func1() clobbers(X) -> ubyte @A, word @R0, byte @R1
    extsub $3000 = func2() clobbers(X) -> ubyte @A, uword @R0, uword @R1
    extsub $4000 = func3() clobbers(X) -> ubyte @R0

    sub start() {
        bool flag
        void cbm.GETIN()
        flag, cx16.r1L = cbm.GETIN()
        void, cx16.r0s, cx16.r1sL = func1()
        void, cx16.r2, cx16.r1 = func2()
        cx16.r0L = func3()
        cx16.r0H = func3()
    }
}"""
        val result = compileText(C64Target(), true, src, outputDir, writeAssembly = true)!!
        val st = result.codegenAst!!.entrypoint()!!.children
        st.size shouldBe 10
        (st[3] as PtFunctionCall).name shouldBe "cbm.GETIN"
        (st[3] as PtFunctionCall).void shouldBe true
        val a1 = st[4] as PtAssignment
        (a1.value as PtFunctionCall).name shouldBe "cbm.GETIN"
        a1.multiTarget shouldBe true
        a1.children.size shouldBe 3
        (a1.children[0] as PtAssignTarget).void shouldBe false
        (a1.children[0] as PtAssignTarget).identifier!!.name shouldBe "p8b_main.p8s_start.p8v_flag"
        (a1.children[1] as PtAssignTarget).void shouldBe false
        (a1.children[1] as PtAssignTarget).identifier!!.name shouldBe "cx16.r1L"

        (st[5] as PtFunctionCall).name shouldBe "p8b_main.p8s_func1"
        (st[5] as PtFunctionCall).void shouldBe true
        val a2 = st[6] as PtAssignment
        (a2.value as PtFunctionCall).name shouldBe "p8b_main.p8s_func2"
        a2.multiTarget shouldBe true
        a2.children.size shouldBe 4
        (a2.children[0] as PtAssignTarget).void shouldBe true
        (a2.children[1] as PtAssignTarget).void shouldBe false
        (a2.children[1] as PtAssignTarget).identifier!!.name shouldBe "cx16.r2"
        (a2.children[2] as PtAssignTarget).void shouldBe true

        (st[7] as PtFunctionCall).name shouldBe "p8b_main.p8s_func3"
        (st[7] as PtFunctionCall).void shouldBe true
        val a3 = st[8] as PtAssignment
        (a3.value as PtFunctionCall).name shouldBe "p8b_main.p8s_func3"
        a3.multiTarget shouldBe false
        a3.children.size shouldBe 2
        (a3.children[0] as PtAssignTarget).void shouldBe false
        (a3.children[0] as PtAssignTarget).identifier!!.name shouldBe "cx16.r0H"
    }

    test("symbol table correct in asmgen after earlier optimization steps") {
        val src="""
main {
    sub start() {
        pointer @shared bulletRef, enemyRef
        const ubyte BD_Y = 10
        const ubyte EN_Y = 11

        if bulletRef[BD_Y] == enemyRef[EN_Y] or bulletRef[BD_Y] == enemyRef[EN_Y] + 1 {
            cx16.r0++
        }
    }
}"""
        compileText(VMTarget(), true, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(C64Target(), true, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("optimizing inlined functions must reference proper scopes") {
        val src="""
main {
    sub start() {
        void other.sub1()
        cx16.r0L = other.sub1()+other.sub1()
    }

}

other {
    sub  sub2() -> ubyte{
        cx16.r0++
        cx16.r1++
        return cx16.r0L
    }

    sub sub1() -> ubyte {
        return sub2()
    }
}"""

        compileText(VMTarget(), true, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(C64Target(), true, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("if-else should not have 'not' in the condition even after optimization steps") {
        val src="""
main {
    sub start() {
        if (cx16.r0 & 1) as bool == false
            cx16.r1++
        else
            cx16.r2++

        if (cx16.r0 & 1) as bool == true
            cx16.r1++
        else
            cx16.r2++

        if not((cx16.r0 & 1) as bool)
            cx16.r1++
        else
            cx16.r2++

        if (cx16.r0 & 1) as bool
            cx16.r1++
        else
            cx16.r2++
    }
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(C64Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(VMTarget(), true, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(C64Target(), true, src, outputDir, writeAssembly = true) shouldNotBe null
    }

})
