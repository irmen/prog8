package prog8tests.codegeneration

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.instanceOf
import io.kotest.matchers.types.shouldBeInstanceOf
import prog8.code.StNodeType
import prog8.code.ast.*
import prog8.code.core.AssemblyError
import prog8.code.core.BaseDataType
import prog8.code.core.DataType
import prog8.code.target.*
import prog8tests.helpers.*
import kotlin.io.path.readText

class TestVariousCodeGen: FunSpec({

    val outputDir = tempdir().toPath()

    test("void subroutine returning the result of a void function call compiles on 6502") {
        // Regression test: "return voidfunc(args)" inside a void subroutine is valid Prog8.
        // The optimizer only rewrites this to "voidfunc(args); return" when it can inline the
        // caller, so in general it reaches the 6502 codegen as a Return whose value expression is a
        // void function call. The 6502 backend must call it for its side effects and then return.
        val text = """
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
        compileText(Cx16Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
        compileText(Cx16Target(), true, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("byte binary op with msb/lsb of a multiply right operand preserves the left operand") {
        // Regression test: msb()/lsb() of a complex argument are evaluated via A, clobbering the
        // left operand that the binary-op codegen had left in A. The direct-into-Y shortcut must
        // only apply when the msb/lsb argument is a plain identifier (which loads straight into Y).
        for (target in listOf(Cx16Target(), C64Target())) {
            val text = """
                %zeropage basicsafe
                %option no_sysinit
                %launcher none
                main {
                    &ubyte r_sub = $0300
                    &ubyte r_add = $0301
                    &ubyte r_mul = $0302
                    &ubyte r_div = $0303
                    &ubyte r_rem = $0304

                    sub start() {
                        ubyte @shared a = 200
                        ubyte @shared t = 250
                        ubyte @shared b = 3
                        ubyte @shared u = 130
                        ubyte @shared d = 3
                        r_sub = a - msb(t as uword * b)
                        r_add = a + msb(t as uword * b)
                        r_mul = a * lsb(u as uword * d)
                        r_div = a / lsb(u as uword * d)
                        r_rem = a % lsb(u as uword * d)
                    }
                }
            """.trimIndent()
            val result = compileText(target, false, text, outputDir, writeAssembly = true)!!
            val machine = result.simulate(maxCycles = 1_000_000)
            machine.assertMemory(0x0300, 198)   // 200 - msb(250*3)=200-2
            machine.assertMemory(0x0301, 202)   // 200 + 2
            machine.assertMemory(0x0302, 176)   // 200 * lsb(130*3)=200*134 & 255
            machine.assertMemory(0x0303, 1)     // 200 / 134
            machine.assertMemory(0x0304, 66)    // 200 % 134
        }
    }

    test("nested scoping") {
        val text="""
main {
    sub start() {
        testscope.duplicate()
        cx16.r0L = testscope.duplicate2()
    }
}

testscope {

    sub sub1() {
        ubyte @shared duplicate
        ubyte @shared duplicate2
    }

    sub duplicate() {
        ; do nothing
    }

    sub duplicate2() -> ubyte {
        return cx16.r0L
    }
}"""
        compileText(C64Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("word array indexing") {
        val text="""
main {
    sub start() {
        uword[3] seed
        cx16.r0 = seed[0] + seed[1] + seed[2]
    }
}"""
        compileText(C64Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("ast result from compileText") {
        val text="""
main {
    sub start() {
        uword[3] @nosplit seed
        cx16.r0 = seed[0] + seed[1] + seed[2]
    }
}"""
        val result = compileText(C64Target(), false, text, outputDir, writeAssembly = true)!!
        result.compilerAst.name shouldStartWith  "on_the_fly"
        val ast = result.codegenAst!!
        ast.name shouldBe result.compilerAst.name
        ast.children.size shouldBeGreaterThan 2
        val start = ast.entrypoint()!!
        start.name shouldBe "p8s_start"
        start.children.size shouldBeGreaterThan 2
        val seed = start.children[1] as PtVariable
        seed.name shouldBe "p8v_seed"
        seed.value shouldBe null
        seed.type shouldBe DataType.arrayFor(BaseDataType.UWORD, DummyMemsizer)
        val assign = start.children[2] as PtAssignment
        assign.target.identifier!!.name shouldBe "cx16.r0"
        assign.value shouldBe instanceOf<PtBinaryExpression>()

        val st = result.codegenSymboltable!!
        st.flat.size shouldBeGreaterThan 100
        st.flat["cbm.CHROUT"]?.type shouldBe StNodeType.EXTSUB
        st.lookup("cbm.CHROUT")?.type shouldBe StNodeType.EXTSUB
    }

    test("peek and poke argument types") {
        val text="""
main {
    sub start() {
        uword[3] arr
        ubyte @shared i = 42
        uword @shared ww = peekw(arr[i])
        ubyte @shared xx = peek(arr[i])
        xx = @(arr[i])
        
        @(arr[i]) = 42
        poke(arr[i], 42)
        pokew(arr[i], 4242)
    }
}"""
        compileText(C64Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("assigning memory byte into arrays works") {
        val text="""
main {
    sub start() {
        uword @shared factor1
        ubyte[3] bytearray
        uword[3] wordarray
        @(factor1) = bytearray[0]
        bytearray[0] = @(factor1)
        @(factor1) = lsb(wordarray[0])
        wordarray[0] = @(factor1)
        @(5000) = bytearray[0]
        @(5000) = lsb(wordarray[0])
        bytearray[0] = @(5000)
        wordarray[0] = @(5000)
    }
}"""
        compileText(C64Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("reading memory from unknown var gives proper error") {
        val text="""
main {
    sub start() {
        cx16.r0L = @(doesnotexist)
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, writeAssembly = true, errors = errors)
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "invalid address type"
        errors.errors[1] shouldContain "undefined symbol: doesnotexist"
    }

    test("shifting by word value is ok") {
        val text= $$"""
main {
    sub start() {
        ubyte @shared c = 1
        @(15000 + c<<$0003) = 42
        @(15000 + (c<<$0003)) = 42
        @(15000 + c*$0008) = 42       ; *8 becomes a shift after opt

        uword @shared qq = 15000 + c<<$0003
        qq = 15000 + (c<<$0003)
        qq = 16000 + c*$0008
    }
}"""
        compileText(C64Target(), true, text, outputDir, writeAssembly = true) shouldNotBe null
        compileText(VMTarget(), true, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("builtin func in float expression") {
        val src="""
%import floats
main {
    sub start() {
        float @shared fl =25.1
        fl = abs(fl)+0.5
        fl = sqrt(fl)+0.5
    }
}"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("string vars in inlined subroutines are ok") {
        val src="""
main {
    sub start() {
        void block2.curdir()
        void block2.other()
    }
}

block2 {
    str result="zzzz"
    sub curdir() -> str {
        return result
    }

    sub other() -> str {
        return "other"
    }
}"""

        compileText(C64Target(), true, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(VMTarget(), true, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("array with pointers") {
        val src = """
main {
    sub start() {
        str localstr = "hello"
        ubyte[] otherarray = [1,2,3]
        uword[] words = [1111,2222,"three",&localstr,&otherarray]
        uword @shared zz = &words
        bool @shared result = 2222 in words
        zz = words[2]
        zz++
        zz = words[3]
    }
}"""
        val othertarget = Cx16Target()
        compileText(othertarget, true, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("case sensitive symbols") {
        val src = """
main {
    sub start() {
        ubyte bytevar = 11      ; var at 0
        ubyte byteVAR = 22      ; var at 1
        ubyte ByteVar = 33      ; var at 2
        ubyte @shared total = bytevar+byteVAR+ByteVar   ; var at 3
        goto skipLABEL
SkipLabel:
        return
skipLABEL:
        bytevar = 42
    }
}"""
        val target = Cx16Target()
        compileText(target, true, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("addresses from labels/subroutines") {
        val src = """
main {
    sub start() {

mylabel:
        ubyte @shared variable
        uword @shared pointer1 = &main.start
        uword @shared pointer2 = &start
        uword @shared pointer3 = &main.start.mylabel
        uword @shared pointer4 = &mylabel
        uword[] @shared ptrs = [&variable, &start, &main.start, &mylabel, &main.start.mylabel]
    }
}

"""
        compileText(Cx16Target(), true, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("duplicate symbols okay other block and variable") {
        val src = """
main {
    ubyte derp
    sub start() {
        derp++
        foo.bar()
    }
}

foo {
    sub bar() {
        derp.print()
    }
}

derp {
    sub print() {
        cx16.r0++
        cx16.r1++
    }
}"""

        compileText(VMTarget(), false, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("ambiguous symbol name variable vs block") {
        val src = """
main {
    sub start() {
        uword module
        module++
        module.test++
    }
}

module {
    ubyte @shared test
}
"""
        val errors=ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "ambiguous symbol"
    }

    test("prefix expressions with typecasting") {
        val src="""
main
{
    sub start()
    {
        uword @shared uw = 54321
        ubyte @shared ub = 123
        word @shared sw = -12345
        byte @shared sb = -123

        func_uw(~ub as uword) 
        func_ub(~uw as ubyte) 
        func_uw(~sb as uword) 
        func_ub(~sw as ubyte) 
        func_w(-sb as word)   
        func_b(-sw as byte)   
    }
    
    sub func_uw(uword arg) {
    }
    sub func_w(word arg) {
    }
    sub func_ub(ubyte arg) {
    }
    sub func_b(byte arg) {
    }
}"""

        compileText(VMTarget(), false, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("inlining sub with 2 statements") {
        val src="""
main {
    sub start() {
        init()
    }

    sub init() {
        init_handler()
        return
    }

    sub init_handler() {
        cx16.r0++
    }
}"""
        compileText(VMTarget(), true, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Cx16Target(), true, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("syslib correctly available for raw outputs") {
        val text = $$"""
%output raw
%launcher none
%address $2000

main {
    sub start() {
        cx16.r0++
        sys.clear_carry()
    }
}
"""
        compileText(Cx16Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
        compileText(C64Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
        compileText(C128Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
        compileText(PETTarget(), false, text, outputDir, writeAssembly = true) shouldNotBe null
        compileText(VMTarget(), false, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("for loops with just 1 iteration") {
        val src="""
main {
    sub start() {
        for cx16.r0L in 100 downto 100 {
            cx16.r1++
        }
        for cx16.r0L in 100 to 100 {
            cx16.r1++
        }
        for cx16.r0 in 2222 downto 2222 {
            cx16.r1++
        }
        for cx16.r0 in 2222 to 2222 {
            cx16.r1++
        }

        for cx16.r0L in 100 downto 100 step -5 {
            cx16.r1++
        }
        for cx16.r0L in 100 to 100 step 5 {
            cx16.r1++
        }
        for cx16.r0 in 2222 downto 2222 step -5 {
            cx16.r1++
        }
        for cx16.r0 in 2222 to 2222 step 5 {
            cx16.r1++
        }
    }
}"""
        compileText(VMTarget(), true, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(VMTarget(), false, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(Cx16Target(), true, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("dynamic byte and word for loops use legacy-6502-safe code") {
        val src = """
            main {
                sub start() {
                    byte b
                    byte @shared bfrom = 1
                    byte @shared bto = 5
                    byte @shared bstep = 2
                    for b in bfrom to bto step bstep {
                        b++
                    }

                    uword w
                    uword @shared wfrom = 1
                    uword @shared wto = 5
                    uword @shared wstep = 2
                    for w in wfrom to wto step wstep {
                        w++
                    }
                }
            }
        """.trimIndent()

        listOf(C64Target(), C128Target(), PETTarget()).forEach { target ->
            val result = compileText(target, false, src, outputDir, writeAssembly = true)!!
            val asm = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
            asm.contains("for_modified") shouldBe false
            asm.lines().map { it.trim() }.none { it == "stz" || it.startsWith("stz ") } shouldBe true
            asm.lines().map { it.trim() }.none { it == "bra" || it.startsWith("bra ") } shouldBe true
        }
    }

    test("dynamic long for loop step is rejected by the legacy backend") {
        val src = """
            main {
                sub start() {
                    long i
                    for i in 0 to 10 step dynamicStep() {
                    }
                }

                sub dynamicStep() -> long {
                    return 1
                }
            }
        """.trimIndent()

        shouldThrow<AssemblyError> {
            compileText(C64Target(), false, src, outputDir, writeAssembly = true)
        }
    }

    test("multiple status flags return values from asmsub") {
        val src="""
main {
    extsub 5000 = carryAndNegativeAndByteAndWord() -> bool @Pc, bool @Pn, ubyte @X, uword @AY

    sub start() {
        ubyte @shared x
        uword @shared w
        bool @shared flag1
        bool @shared flag2

        flag1, flag2, x, w = carryAndNegativeAndByteAndWord()
        flag1, void, void, w = carryAndNegativeAndByteAndWord()
        void, void, void, void = carryAndNegativeAndByteAndWord()
        void carryAndNegativeAndByteAndWord()
    }    
}"""
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("extsub with float return in multi-assign") {
        val src="""
%import floats

main {
    extsub 5000 = get_float_and_byte() -> float @FAC1, ubyte @X

    sub start() {
        float @shared f
        ubyte @shared b

        f, b = get_float_and_byte()
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = true, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("extsub with mixed returns including float") {
        // Test with multiple return types including FP, status flags, and CPU registers
        val src="""
%import floats

main {
    extsub 5000 = get_multi() -> bool @Pc, float @FAC1, ubyte @X, uword @AY

    sub start() {
        bool @shared flag
        float @shared f
        ubyte @shared b
        uword @shared w

        flag, f, b, w = get_multi()
        void, f, void, void = get_multi()
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = true, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("regular sub with float return in multi-assign") {
        // Test that regular Prog8 subroutines with float returns work correctly
        // Float can be in any position now - the compiler ensures FAC1 is assigned last
        // to avoid being clobbered by other return value computations
        val src="""
%import floats

main {
    sub start() {
        bool flag
        ubyte b
        float f
        flag, b, f = multi_test(42.0)
    }

    sub multi_test(float input) -> bool, ubyte, float {
        return true, input as ubyte, 3.14
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = true, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("regular sub with float in middle of multi-return") {
        // Test float as the middle return value - this used to fail because
        // computing the ubyte return value clobbered FAC1
        val src="""
%import floats

main {
    sub start() {
        bool flag
        float f
        ubyte b
        flag, f, b = multi_test(42.0)
    }

    sub multi_test(float input) -> bool, float, ubyte {
        return true, 3.14, input as ubyte
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = true, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("regular sub with float first in multi-return") {
        // Test float as the first return value
        val src="""
%import floats

main {
    sub start() {
        float f
        bool flag
        ubyte b
        f, flag, b = multi_test(42.0)
    }

    sub multi_test(float input) -> float, bool, ubyte {
        return 3.14, true, input as ubyte
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = true, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("missing rts in asmsub") {
        val src="""
main {
    sub start() {
        test()
        test2()
    }

    asmsub test() {
        %asm {{
            nop
            nop
        }}
    }

    inline asmsub test2() {
        %asm {{
            nop
            nop
        }}
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = true, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "asmsub seems to never return"
    }

    test("rte counts as a return instruction in asmsub on m68k") {
        val src="""
main {
    sub start() {
        test()
    }

    asmsub test() {
        %asm {{
            movem.l d0-d7/a0-a6,-(sp)
            movem.l (sp)+,d0-d7/a0-a6
            rte
        }}
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(Amiga500Target(), false, src, outputDir, writeAssembly = true, assemble = false, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("missing rts in asmsub suppressed") {
        val src="""
main {
    sub start() {
        test()
    }

    asmsub test() {
        %asm {{
            nop
            nop
            ; !notreached!
        }}
    }
}"""

        compileText(C64Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("inline asmsub is inlined at call site, not called via jsr") {
        val src="""
%zeropage basicsafe
%option no_sysinit
main {
    sub start() {
        test2()
    }

    inline asmsub test2() {
        %asm {{
            lda #42
        }}
    }
}"""
        val result = compileText(C64Target(), false, src, outputDir, writeAssembly = true)!!
        val asm = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }
        // inline asmsub body should appear directly in the caller
        lines.any { it == "lda #42" } shouldBe true
        // should NOT have a separate subroutine definition for the inline asmsub
        lines.count { it.contains("p8s_test2") && it.contains(".proc") } shouldBe 0
        // should NOT have a jsr to the inline asmsub
        lines.count { it.startsWith("jsr") && it.contains("p8s_test2") } shouldBe 0
    }

    test("regular asmsub is called via jsr, not inlined") {
        val src="""
%zeropage basicsafe
%option no_sysinit
main {
    sub start() {
        test()
    }

    asmsub test() {
        %asm {{
            lda #99
            rts
        }}
    }
}"""
        val result = compileText(C64Target(), false, src, outputDir, writeAssembly = true)!!
        val asm = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }
        // regular asmsub should have its own .proc block
        lines.any { it.contains("p8s_test") && it.contains(".proc") } shouldBe true
        // should have a jsr to the asmsub
        lines.any { it.startsWith("jsr") && it.contains("p8s_test") } shouldBe true
    }

    test("inline asm pipe operator is preserved as bitwise OR") {
        val src="""
%zeropage basicsafe
%option no_sysinit
main {
    sub start() {
        %asm {{
            lda  #%00010000 | $1234>>16
        }}
    }
}"""
        val result = compileText(C64Target(), false, src, outputDir, writeAssembly = true)!!
        val asm = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }
        // the '|' must remain on the same line as the lda, not be split into a second line
        lines.any { it == "lda  #%00010000 | $1234>>16" } shouldBe true
        lines.any { it == "$1234>>16" } shouldBe false
    }

    test("subroutine with register-mapped parameter is not inlined") {
        val src= $$"""
%zeropage basicsafe
%option no_sysinit
main {
    sub start() {
        PlayVideo_STD(mkword($10, $20))
    }

    sub PlayVideo_STD(uword params @R0) {
        TrampolineCallSTD($a000)
    }

    asmsub TrampolineCallSTD(uword addr @AY) clobbers(A, Y) {
        %asm {{
            rts
        }}
    }
}"""
        val result = compileText(C64Target(), false, src, outputDir, writeAssembly = true)!!
        val asm = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }
        // the R0 argument setup must be preserved because the inlined body doesn't
        // explicitly reference the register-mapped parameter
        lines.any { it == "sta  cx16.r0" } shouldBe true
        lines.any { it == "sty  cx16.r0+1" } shouldBe true
        lines.any { it.startsWith("jsr") && it.contains("p8s_PlayVideo_STD") } shouldBe true
    }

    test("forwarding wrapper with register-mapped parameters is not inlined") {
        val src= $$"""
%zeropage basicsafe
%option no_sysinit
main {
    sub start() {
        word @shared xorg = 123
        word @shared yorg = 45
        setup_SpriteGrid(xorg, yorg)
    }

    sub setup_SpriteGrid(word X @R7, word Y @R9) {
        TrampCallSTD($a000)
    }

    asmsub TrampCallSTD(uword addr @AY) clobbers(A, Y) {
        %asm {{
            rts
        }}
    }
}"""
        val result = compileText(Cx16Target(), false, src, outputDir, writeAssembly = true)!!
        val asm = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }
        // register-bound argument setup must be preserved
        lines.any { it == "sta  cx16.r7s" } shouldBe true
        lines.any { it == "sty  cx16.r7s+1" } shouldBe true
        lines.any { it == "sta  cx16.r9s" } shouldBe true
        lines.any { it == "sty  cx16.r9s+1" } shouldBe true
        // wrapper must remain a real subroutine
        lines.any { it.startsWith("jsr") && it.contains("p8s_setup_SpriteGrid") } shouldBe true
    }

    test("if not without else is not swapped") {
        val src="""
main {
    sub start() {
        if not thing()
            cx16.r0++
    }

    sub thing() -> bool {
        cx16.r0++
        return false
    }
}"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = true)!!
        val st = result.codegenAst!!.entrypoint()!!.children
        st.size shouldBe 3
        val ifelse = st[1] as PtIfElse
        ifelse.hasElse() shouldBe false
        (ifelse.condition as PtPrefix).operator shouldBe "not"
    }

    test("if not with else is swapped") {
        val src="""
main {
    sub start() {
        if not thing()
            cx16.r0++
        else
            cx16.r1++
    }

    sub thing() -> bool {
        cx16.r0++
        return false
    }
}"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = true)!!
        val st = result.codegenAst!!.entrypoint()!!.children
        st.size shouldBe 3
        val ifelse = st[1] as PtIfElse
        ifelse.hasElse() shouldBe true
        ifelse.condition shouldBe instanceOf<PtFunctionCall>()
    }

    test("negated if condition with else introduced by optimizer or cleanup compiles") {
        val xorSrc = """
main {
    sub start() {
        bool @shared bx
        if (bx xor true) == false {
            bx = true
        } else {
            bx = false
        }
    }
}"""
        for (optimize in listOf(true, false)) {
            compileText(C64Target(), optimize, xorSrc, outputDir, writeAssembly = true) shouldNotBe null
            val result = compileText(VMTarget(), optimize, xorSrc, outputDir, writeAssembly = true)!!
            val st = result.codegenAst!!.entrypoint()!!.children
            val ifelse = st.find { it is PtIfElse } as PtIfElse
            ifelse.hasElse() shouldBe true
            (ifelse.condition is PtPrefix) shouldBe false
        }

        val eqFalseSrc = """
main {
    sub start() {
        bool @shared bx
        if bx == false {
            bx = true
        } else {
            bx = false
        }
    }
}"""
        for (optimize in listOf(true, false)) {
            compileText(C64Target(), optimize, eqFalseSrc, outputDir, writeAssembly = true) shouldNotBe null
        }
    }

    test("negated if-expression condition introduced by optimizer compiles") {
        val src = """
main {
    sub start() {
        bool @shared bx
        bool @shared by
        by = if (bx xor true) == false then true else false
    }
}"""
        for (optimize in listOf(true, false)) {
            compileText(C64Target(), optimize, src, outputDir, writeAssembly = true) shouldNotBe null
            compileText(VMTarget(), optimize, src, outputDir, writeAssembly = true) shouldNotBe null
        }
    }

    test("bit instruction is used for testing bits 6 and 7 of a byte") {
        val text = $$"""
main {
    sub start() {   
        if cx16.r0L & $80 != 0
            return
        if cx16.r1L & $80 == 0
            return
        if cx16.r2L & $40 != 0
            return
        if cx16.r3L & $40 == 0
            return
        cx16.r9L = if cx16.r4L & $80 != 0  11 else 22
        cx16.r10L = if cx16.r5L & $40 == 0  11 else 22
    } 
}"""
        val result = compileText(C64Target(), true, text, outputDir, writeAssembly = true)!!
        val assemblyFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm")
        val assembly = assemblyFile.readText()
        assembly.shouldContainInOrder(
            "bit  cx16.r0L",
            "bit  cx16.r1L",
            "bit  cx16.r2L",
            "bit  cx16.r3L",
            "bit  cx16.r4L",
            "bit  cx16.r5L"
        )

        val resultIR = compileText(VMTarget(), true, text, outputDir, writeAssembly = true)!!
        val irFile = resultIR.compilationOptions.outputDir.resolve(resultIR.compilerAst.name + ".p8ir")
        val ir = irFile.readText()
        ir.shouldContainInOrder(
            "bittst.b",     // bit 7 test (r0)
            "bittst.b",     // bit 7 test (r1)
            "bittst.b",     // bit 6 test (r2)
            "bittst.b",     // bit 6 test (r3)
            "bittst.b",     // bit 7 test (r4)
            "bittst.b"      // bit 6 test (r5)
        )
    } 

    test("strings in if expression") {
        val src="""
main {
    sub start() {
       str foo = "foo"
       str bar = "bar"
       bool @shared flag = true
       pointer @shared foobar = if flag foo else bar
    }
}"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(VMTarget(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("word bitshift with byte operand") {
        val src="""
main{
    sub start() {
        cx16.r0 >>= 4
        cx16.r1 <<= 4
    }
}"""

        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), true, src, outputDir) shouldNotBe null
        compileText(VMTarget(), true, src, outputDir) shouldNotBe null
    }

    test("symbol prefixing inconsistency with struct types and merged blocks") {
        // see https://github.com/irmen/prog8/issues/198
        val src="""
plane {
   struct Point {
       ubyte x
       ubyte y
   }
}

mytxt {
    %option no_symbol_prefixing

    sub print_ub(ubyte value) {
        cx16.r0L++
    }
}

mytxt {
    %option merge
    sub print_pt(^^plane.Point p) {
        mytxt.print_ub(p.x)
        mytxt.print_ub(p.y)
    }
}

main {
    sub start() {
        ^^plane.Point origin = ^^plane.Point:[0,0]
        mytxt.print_pt(origin)
    }
}"""

        compileText(C64Target(), false, src, outputDir) shouldNotBe null
    }

    test("long argument to asmsub") {
        val src="""
main {

    sub start() {
        long @shared lv = 1234567
        test(999999)
        test(lv)
        test(0)
    }
    
    asmsub test(long arg @R0R1) {
        %asm {{
            rts
        }}
    }
}"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = true)!!
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = true)!!
    }

    test("long argument and another to asmsub") {
        val src= $$"""
main {
    sub start() {
        extcommand_print_ulhex($12345678, true)
        extcommand_print_ulhex($abcdef99, false)
    }

    asmsub extcommand_print_ulhex(long value @R0R1, bool prefix @A) clobbers(A,X,Y) {
        %asm {{
            rts
        }}
    }

}"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = true)!!
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = true)!!
    }

    test("returning multivalue functioncall that can be short-circuited") {
        val src= """
main {

    sub start() {
        ubyte a,b = multi()
    }

    sub multi() -> ubyte, ubyte {
        cx16.r0++
        return multi2()
    }

    sub multi2() -> ubyte, ubyte {
        cx16.r0++
        return 42, 99
    }
}"""

        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
    }

    test("returning multivalue functioncall that cannot be short-circuited") {
        val src= """
main {

    sub start() {
        ubyte a,b = multi()
    }

    sub multi() -> ubyte, ubyte {
        cx16.r0++
        return multi2(99)
    }

    sub multi2(ubyte x) -> ubyte, ubyte {
        x++
        return 42, 99
    }
}"""

        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
    }

    test("efficient 6502 array indexing code for s[index+const]") {
        val source = """
            %zeropage basicsafe
            main {
                sub rstrip(str s) {
                    s[cx16.r0L+1] = 0
                }
                sub start() {
                    rstrip("hello")
                }
            }
        """.trimIndent()

        val result = compileText(Cx16Target(), true, source, outputDir)!!

        // 1. Check SimpleAst (codegenAst)
        // We expect operand order optimization to have swapped 's' and '(cx16.r0L + 1)'
        // so that the pointer 's' is on the right, because that is the least complex operand

        val additions = mutableListOf<PtBinaryExpression>()
        walkAst(result.codegenAst!!) { node, _ ->
            if (node is PtBinaryExpression && node.operator == "+" && !node.position.file.contains("library:")) {
                additions.add(node)
            }
            true
        }

        // In the SimpleAst for this program, we expect:
        // 1. cx16.r0L + 1
        // 2. (cx16.r0L + 1) + main.rstrip.s

        additions.size shouldBe 2

        val outerAddition = additions.find { it.type.isPointer || it.type.isUnsignedWord }!!

        withClue("Pointer 's' should be on the right due to operand order optimization") {
            val right = outerAddition.right
            right.shouldBeInstanceOf<PtIdentifier>()
            right.name shouldContain "p8v_s"
        }

        // 2. Check Assembly
        val asmFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm")
        val asm = asmFile.readText()

        withClue("Should use efficient sta (zp),y instruction") {
            asm.shouldContainInOrder("sta  (p8v_s),y")
        }
    }

    test("IfExpression string to pointer typecast") {
        val src = """
            %option no_sysinit
            %launcher none
            %address $1000
            
            main {
                sub start() {
                    str a = "hello"
                    str b = "world"
                    bool @shared flag = true
                    ^^ubyte p = if flag then a else b
                }
            }
        """.trimIndent()

        // This should not crash during compilation
        val compileResult = compileText(Cx16Target(), false, src, outputDir)
        compileResult shouldNotBe null

        // Also test with virtual target
        val compileResultVM = compileText(VMTarget(), false, src, outputDir)
        compileResultVM shouldNotBe null
    }

    test("BranchConditionExpression string to pointer typecast") {
        val src = """
            %option no_sysinit
            %launcher none
            %address $1000
            
            main {
                sub start() {
                    str a = "hello"
                    str b = "world"
                    ^^ubyte p = if_z then a else b
                }
            }
        """.trimIndent()

        // This should not crash during compilation
        val compileResult = compileText(Cx16Target(), false, src, outputDir)
        compileResult shouldNotBe null
    }

    test("pointer assignment to variable in 6502 backend") {
        val src = """
            %option no_sysinit
            %launcher none
            %address $1000
            
            main {
                ubyte value = 42
                ^^ubyte @shared ptr = 0
                
                sub start() {
                    ptr = &value
                }
            }
        """.trimIndent()

        // This should not crash during compilation
        val compileResult = compileText(Cx16Target(), false, src, outputDir)
        compileResult shouldNotBe null

        // Verify it actually works by simulating
        compileResult!!.simulate()
    }

    test("if_* branch with empty true body and non-empty else body compiles on classic 6502") {
        val conditions = listOf(
            "if_cs", "if_cc", "if_vs", "if_vc", "if_eq", "if_z",
            "if_ne", "if_nz", "if_pl", "if_pos", "if_mi", "if_neg"
        )
        for (condition in conditions) {
            val src = """
                main {
                    sub start() {
                        ubyte @shared x
                        $condition {
                        } else {
                            x = 1
                        }
                    }
                }"""
            for (target in listOf(C64Target(), Cx16Target())) {
                for (optimize in listOf(false, true)) {
                    withClue("$condition target=${target.name} optimize=$optimize") {
                        compileText(target, optimize, src, outputDir, writeAssembly = true) shouldNotBe null
                    }
                }
            }
        }
    }

    test("amiga1200 compiles fixed 6502-specific crash cases") {
        val conditionSrc = """
            main { sub start() {
                ubyte @shared x
                if_cs { } else { x = 1 }
                if_cc { } else { x = 2 }
                if_vs { } else { x = 3 }
                if_vc { } else { x = 4 }
                if_eq { } else { x = 5 }
                if_z  { } else { x = 6 }
                if_ne { } else { x = 7 }
                if_nz { } else { x = 8 }
                if_pl { } else { x = 9 }
                if_pos { } else { x = 10 }
                if_mi { } else { x = 11 }
                if_neg { } else { x = 12 }
            }}"""
        val repeatSrc = """
            main { sub start() {
                ubyte @shared x
                repeat 0 { x++ }
                repeat 1 { x++ }
                repeat 256 { x++ }
                repeat 257 { x++ }
                repeat 65536 { x++ }
                repeat 65537 { x++ }
                repeat 70000 { x++ }
            }}"""
        val swapSrc = """
            main {
                struct Point { ubyte x  uword y }
                Point @shared p
                sub start() {
                    ubyte @shared a, b
                    uword @shared w1, w2
                    ^^ubyte @shared bp
                    ^^uword @shared wp
                    a = 17
                    b = 99
                    bp = &b
                    swap(a, bp^^)
                    swap(bp^^, a)
                    w1 = 1000
                    w2 = 2000
                    wp = &w2
                    swap(w1, wp^^)
                    swap(wp^^, w1)
                    p.x = 5
                    p.y = 3000
                    swap(a, p.x)
                    swap(p.x, a)
                    swap(w1, p.y)
                    swap(p.y, w1)
                }
            }"""
        val pointerStructSrc = """
            main {
                struct Point { ubyte x  uword y }
                sub start() {
                    ^^Point @shared pts
                    ubyte[16] @shared buf
                    uword @shared v
                    pts = &buf as ^^Point
                    pts[0].x = 5
                    pts[1].x = 6
                    pts[1].y = 7
                    v = pts[1].y
                }
            }"""
        val multiplySrc = """
            main { sub start() {
                ubyte @shared x, y
                uword @shared wx, wy
                y = 5
                wy = 1000
                x = y * 0
                x = y * 1
                wx = wy * 0
                wx = wy * 1
            }}"""
        val longReturnSrc = """
            main {
                long @shared gin_l = 300
                ubyte @shared gin_b = 7
                ubyte @shared side
                long @shared out_l
                ubyte @shared out_b
                sub f() -> long, ubyte {
                    side = 1
                    return gin_l, gin_b
                }
                sub start() {
                    out_l, out_b = f()
                }
            }"""
        val eightReturnsSrc = """
            main {
                ubyte @shared side
                sub f(ubyte k) -> long, long, long, long, long, long, long, ubyte {
                    side = k
                    return 0, 1, 2, 3, 4, 5, 6, 7
                }
                sub start() {
                    long @shared l1, l2, l3, l4, l5, l6, l7
                    ubyte @shared b
                    l1, l2, l3, l4, l5, l6, l7, b = f(1)
                }
            }"""
        val sources = listOf(
            "if_* empty true branch" to conditionSrc,
            "repeat bounds" to repeatSrc,
            "mixed swap" to swapSrc,
            "pointer to struct array" to pointerStructSrc,
            "multiply by 0 or 1" to multiplySrc,
            "long first return" to longReturnSrc,
            "eight return values" to eightReturnsSrc,
        )
        for ([name, src] in sources) {
            for (optimize in listOf(false, true)) {
                withClue("$name optimize=$optimize") {
                    compileText(Amiga1200Target(), optimize, src, outputDir,
                        writeAssembly = true, assemble = false) shouldNotBe null
                }
            }
        }
    }

    test("pointer assignment to array element in 6502 backend") {
        val src = """
            %option no_sysinit
            %launcher none
            %address $1000
            
            main {
                ubyte value = 42
                ^^ubyte[2] ptrs
                
                sub start() {
                    ptrs[1] = &value
                }
            }
        """.trimIndent()

        val compileResult = compileText(Cx16Target(), false, src, outputDir)
        compileResult shouldNotBe null
    }

    test("swap of array elements with non-array operands and non-simple indices compiles on classic 6502") {
        val src = """
            %option no_sysinit
            %launcher none
            %address $1000
            %option enable_floats
            main {
                struct Point { ubyte x  uword y }
                Point @shared p
                ubyte[8] @shared barr
                uword[8] @shared warr
                long[8] @shared larr
                float[8] @shared farr
                pointer[2] @shared ptrs
                ubyte @shared b, i, j
                uword @shared w
                long @shared l
                float @shared f
                pointer @shared q
                sub start() {
                    i = 2
                    j = 3
                    swap(barr[0], b)
                    swap(barr[i], b)
                    swap(barr[i+1], barr[0])
                    swap(barr[i+1], b)
                    swap(warr[0], w)
                    swap(warr[i], w)
                    swap(warr[i+1], warr[0])
                    swap(larr[0], l)
                    swap(larr[i], l)
                    swap(larr[i+1], larr[0])
                    swap(farr[0], f)
                    swap(farr[i], f)
                    swap(farr[i+1], farr[0])
                    swap(ptrs[0], q)
                    swap(ptrs[0], ptrs[1])
                    swap(p.x, b)
                    swap(p.y, w)
                }
            }
        """.trimIndent()

        for (target in listOf(C64Target(), Cx16Target())) {
            for (optimize in listOf(false, true)) {
                withClue("target=$target optimize=$optimize") {
                    compileText(target, optimize, src, outputDir,
                        writeAssembly = true, assemble = false) shouldNotBe null
                }
            }
        }
    }
})
