package prog8tests.ast

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import prog8.code.target.*
import prog8tests.helpers.ErrorReporterForTests
import prog8tests.helpers.compileText


class TestAstChecks: FunSpec({

    val outputDir = tempdir().toPath()

    test("conditional expression w/float works") {
        val text = """
            %import floats
            main {
                sub start() {
                    uword xx
                    if xx+99.99 == xx+1.234 {
                        xx++
                    }
                }
            }
        """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), true, text, outputDir, writeAssembly = true, errors=errors) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.infos.size shouldBe 2
        errors.infos[0] shouldContain "converted to float"
        errors.infos[1] shouldContain "converted to float"
    }

    test("can't assign label or subroutine without using address-of") {
        val text = """
            main {
                sub start() {
            
            label:
                    uword @shared addr
                    addr = label
                    addr = thing
                    addr = &label
                    addr = &thing
                }
            
                sub thing() {
                }
            }
            """
        val errors = ErrorReporterForTests()
        compileText(C64Target(), true, text, outputDir, writeAssembly = true, errors=errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.warnings.size shouldBe 0
        errors.errors[0] shouldContain ":7:28: invalid assignment value"
        errors.errors[1] shouldContain ":8:28: invalid assignment value"
    }

    test("can't do str or array expression without using address-of") {
        val text = """
            main {
                sub start() {
                    ubyte[] array = [1,2,3,4]
                    str s1 = "test"
                    ubyte ff = 1
                    print(s1+ff)
                    print(array+ff)
                    print_uwhex(s1+ff, true)
                    print_uwhex(array+ff, true)
                }
                
                sub print(str s) { cx16.r0++ }
                sub print_uwhex(uword w, bool prefix) { cx16.r0++ }
            }
            """
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, writeAssembly = false, errors=errors) shouldBe null
        errors.errors.filter { it.contains("missing &") }.size shouldBe 4
    }

    test("str or array expression with address-of") {
        val text = """
            main {
                sub start() {
                    ubyte[] array = [1,2,3,4]
                    str s1 = "test"
                    bool bb1, bb2
                    ubyte ff = 1
                    print(&s1+ff)
                    print(&array+ff)
                    print_uwhex(&s1+ff, true)
                    print_uwhex(&array+ff, true)
                    ; also good:
                    bb1 = (s1 == "derp")
                    bb2 = (s1 != "derp")
                }

                sub print(str s) { cx16.r0++ }
                sub print_uwhex(uword w, bool prefix) { cx16.r0++ }
            }
            """
        compileText(C64Target(), false, text, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("const is not allowed on arrays") {
        val text = """
            main {
                sub start() {
                    const ubyte[5] a = [1,2,3,4,5]
                    a[2]=42
                }
            }
        """
        compileText(C64Target(), true, text, outputDir, writeAssembly = false) shouldBe null
    }

    test("array indexing is not allowed on a memory mapped variable") {
        val text = """
            main {
                sub start() {
                    &ubyte a = 10000
                    cx16.r0L = a[4]
                    a[4] = cx16.r1L
                }
            }
        """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), true, text, outputDir, writeAssembly = true, errors=errors)
        errors.errors.size shouldBe 2
        errors.warnings.size shouldBe 0
        errors.errors[0] shouldContain "indexing requires"
        errors.errors[1] shouldContain "indexing requires"
    }

    test("unicode in identifier names is working") {
        val text = """
%import floats

main {
    ubyte приблизительно = 99
    ubyte นี่คือตัวอักษรภาษาไท = 42
    
    sub start() {
        str knäckebröd = "crunchy"  ; with composed form
        prt(knäckebröd)             ; with decomposed form
        printf(2*floats.π)
    }

    sub prt(str message) {
        приблизительно++
    }

    sub printf(float fl) {
        นี่คือตัวอักษรภาษาไท++
    }
}"""
        compileText(C64Target(), false, text, outputDir, writeAssembly = true)  shouldNotBe null
        compileText(Cx16Target(), false, text, outputDir, writeAssembly = true)  shouldNotBe null
        compileText(VMTarget(), false, text, outputDir, writeAssembly = true)  shouldNotBe null
    }

    test("memory-mapped single pointer is allowed") {
        val text = """
            main {
                &^^ubyte p1 = 4000
                sub start() {
                    p1^^ = 10
                }
            }
        """
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), true, text, outputDir, writeAssembly = false, errors=errors) shouldNotBe null
    }

    test("memory-mapped pointer arrays are disallowed") {
        val text = """
            main {
                &^^ubyte[2] arr = $1000
                sub start() {
                    arr[0]^^ = 10
                }
            }
        """
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), true, text, outputDir, writeAssembly = false, errors=errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "pointer arrays cannot be memory-mapped"
    }

    test("return with a statement instead of a value is a syntax error") {
        val src="""
main {

    sub invalid() {
        return cx16.r0++
    }

    sub start() {
        invalid()
    }
}"""
        val errors=ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors=errors)  shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "statement"
    }

    test("redefined variable name in single declaration is reported") {
        val src="""
main {
    sub start() {
        const ubyte count=11
        cx16.r0++
        ubyte count = 88        ; redefinition
        cx16.r0 = count
    }
}"""
        val errors=ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors=errors)  shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "name conflict"

        errors.clear()
        compileText(C64Target(), true, src, outputDir, writeAssembly = false, errors=errors)  shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "name conflict"
    }

    test("redefined variable name in multi declaration is reported") {
        val src="""
main {
    sub start() {
        ubyte i
        i++
        ubyte i, j              ; redefinition
        i++
        j++
    }
}
"""
        val errors=ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors=errors)  shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "name conflict"

        errors.clear()
        compileText(C64Target(), true, src, outputDir, writeAssembly = false, errors=errors)  shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "name conflict"
    }

    test("various range datatype checks allow differences in type") {
        val src="""
main {
    sub func() -> ubyte {
        cx16.r0++
        return cx16.r0L
    }

    sub start() {
        bool[256] @shared cells
        word starw
        byte bb
        uword uw
        ubyte ub

        starw = (240-64 as word) + func()

        for starw in 50 downto 10  {
            cx16.r0++
        }
        for starw in cx16.r0L downto 10  {
            cx16.r0++
        }

        for ub in 0 to len(cells)-1 {
            cx16.r0++
        }
        for ub in cx16.r0L to len(cells)-1 {
            cx16.r0++
        }
        for bb in 50 downto 10  {
            cx16.r0++
        }
        for bb in cx16.r0sL downto 10  {
            cx16.r0++
        }

        for starw in 500 downto 10  {
            cx16.r0++
        }
        for uw in 50 downto 10 {
            cx16.r0++
        }
        for uw in 500 downto 10 {
            cx16.r0++
        }
    }
}"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(C64Target(), true, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("typed for loop with untyped existing variable is ok") {
        val src = """
main {
    sub start() {
        ubyte w
        for w in "derp" {
        }
    }
}
"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("typed for loop allows widening iterable elements") {
        val src = """
main {
    sub start() {
        ubyte[] values = [1, 2, 3]
        for word w in values {
        }
        for long l in values {
        }
    }
}
"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("reg params cannot be statusflag") {
        val src="""
main {
    sub start() {
        faulty(false)
    }

    sub faulty(bool flag @Pc) {
        cx16.r0++
    }
}"""

        // the syntax error is actually thrown by the parser, so we cannot catch it, but we know that there may not be a compilation result
        compileText(C64Target(), false, src, outputDir, writeAssembly = false) shouldBe null
    }

    test("reg params cannot be cpu register") {
        val src="""
main {
    sub start() {
        faulty(42)
    }

    sub faulty(byte arg @Y) {
        arg++
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "can only use R0-R15"
    }

    test("reg params must be all different") {
        val src="""
main {
    sub start() {
        faulty3(9999,55)
    }

    sub faulty3(uword arg @R1, ubyte arg2 @R1) {
        arg += arg2
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "register is used multiple times"
    }

    test("reg params R0-R15 are ok") {
        val src="""
main {
    sub start() {
        foo(42)
        bar(9999,55)
        bar2(9999999)
    }

    sub foo(ubyte arg @R2) {
        arg++
    }

    sub bar(uword arg @R0, ubyte arg2 @R1) {
        arg += arg2
    }
    
    sub bar2(long arg @R14R15) {
        arg++
    }
}"""

        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, src, outputDir, writeAssembly = true, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.size shouldBe 3
        errors.warnings[0] shouldContain "footgun"
        errors.warnings[1] shouldContain "footgun"
        errors.warnings[2] shouldContain "footgun"

        errors.clear()
        compileText(VMTarget(), false, src, outputDir, writeAssembly = true, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.size shouldBe 3
        errors.warnings[0] shouldContain "footgun"
        errors.warnings[1] shouldContain "footgun"
        errors.warnings[2] shouldContain "footgun"
    }

    test("m68k misaligned struct fields get a footgun warning") {
        val src = """
main {
    struct S {
        ubyte a
        uword b
        ubyte c
        long d
        ubyte[2] e
        uword[2] f
        ubyte g
        word h
    }
    sub start() { }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(Amiga500Target(), false, src, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.size shouldBe 2
        errors.warnings[0] shouldContain "footgun"
        errors.warnings[0] shouldContain "'b'"
        errors.warnings[0] shouldContain "odd offset 1"
        errors.warnings[1] shouldContain "'h'"
        errors.warnings[1] shouldContain "odd offset 15"

        errors.clear()
        compileText(Qemu68kTarget(), false, src, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.warnings.size shouldBe 2

        errors.clear()
        compileText(C64Target(), false, src, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.warnings.size shouldBe 0

        errors.clear()
        compileText(Amiga500Target(), false, src, outputDir, errors = errors, writeAssembly = false, ignoreFootguns = true) shouldNotBe null
        errors.warnings.size shouldBe 0
    }

    test("m68k odd-sized struct arrays get a footgun warning") {
        val src = """
main {
    struct Item { uword a  ubyte b }
    struct Bytes { ubyte[3] b }
    Item[4] items
    Item[1] single
    Bytes[4] bytes
    sub start() { }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(Amiga500Target(), false, src, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.size shouldBe 1
        errors.warnings[0] shouldContain "footgun"
        errors.warnings[0] shouldContain "'items'"
        errors.warnings[0] shouldContain "'Item'"
    }

    test("slow direct memory stores are warned, fast forms are not") {
        val src = $$"""
            %zeropage basicsafe
            main {
                sub start() {
                    uword @shared word_offset = 7
                    ubyte @shared byte_offset = 7
                    uword @requirezp zp_cursor = $2000
                    uword @shared @nozp non_zp_cursor = $2100

                    @(1024 + word_offset) = 42
                    @(1024 + byte_offset) = 43
                    @(zp_cursor) = 48
                    @(zp_cursor + 4) = 44
                    @(zp_cursor + byte_offset) = 45
                    @(non_zp_cursor + byte_offset) = 46
                    @(zp_cursor + word_offset) = 47
                    @(byte_offset + word_offset) = 48
                    @(byte_offset + non_zp_cursor) = 49
                    @(non_zp_cursor + word_offset) = 50
                }
            }
        """.trimIndent()

        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.infos.count { "slow store" in it } shouldBe 2
    }

    test("slow store with a constant on the right is warned") {
        val src = $$"""
            %zeropage basicsafe
            main {
                sub start() {
                    uword @shared @nozp word_offset = 7
                    ubyte @shared byte_offset = 3
                    uword @requirezp zp_cursor = $2000
                    @(word_offset + 4) = 1
                    @(byte_offset + 1024) = 2
                    @(1024 + 5) = 3
                    @(zp_cursor + 4) = 4
                }
            }
        """.trimIndent()

        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.infos.count { "slow store" in it } shouldBe 1
    }

    test("reg params R0-R15 cannot be used for invalid types") {
        val src="""
main {
    sub func(str value @R1) {
        return
    }

    sub start() {
        func(true)
    }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.warnings.size shouldBe 0
        errors.errors[0] shouldContain "requires integer or boolean type"
    }

    test("missing address of in expression operand") {
        val src="""
main {
    sub start() {
        str name = "foo"
        cx16.r0 =  name+2
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.warnings.size shouldBe 0
        errors.errors[0] shouldContain "missing &"
    }

    test("can't use uword[] as a parameter type give clear error") {
        val src="""
main {
    sub start() {
        uword[] @nosplit array = [1111,2222]
        funcw1(array)
        funcw1([1111,2222])
        funcw2(array)
        funcw2([1111,2222])
        funcb([11,22])
    }

    sub funcw1(uword[] ptr) {
        ; error
    }

    sub funcw2(uword ptr) {
        ; ok
    }

    sub funcb(ubyte[] ptr) {
        ; ok
    }
}
"""
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 3
        errors.warnings.size shouldBe 0
        errors.errors[0] shouldContain  ":5:16: argument 1 type mismatch"
        errors.errors[1] shouldContain  ":6:16: argument 1 type mismatch"
        errors.errors[2] shouldContain  ":12:16: this pass-by-reference type can't be used as a parameter type"
    }

    test("proper type checking for multi-value assigns") {
        val src="""
main {
    sub start() {
        bool bb
        ubyte ub
        uword uw
        uw, void = thing2()
        uw, bb = thing2()
        uw, ub = thing2()
    }

    asmsub thing2() -> ubyte @A, bool @Pc {
        %asm {{
            rts
        }}
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain  "bool doesn't match target type ubyte"
    }

    test("multi assigns with too few result values from the function") {
        val src="""
main {
    sub start() {
        ubyte @shared x,y,z
        x,y,z = sys.progend()
        ubyte @shared k,l,m = sys.progend()
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), optimize=true, src, outputDir, writeAssembly=false, errors = errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "too few values: expected 3 got 1"
        errors.errors[1] shouldContain "too few values: expected 3 got 1"
    }

    test("correct errors for wrong string initialization value") {
        val src="""
main {

    sub start() {
        str minString1 = 1234
        str minString2 = func()
    }

    sub func() -> str {
        return "zz"
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), optimize=false, src, outputDir, writeAssembly=false, errors = errors) shouldBe null
        errors.errors.size shouldBe 3
        errors.errors[0] shouldContain "value type uword doesn't match target type str"
        errors.errors[1] shouldContain "string var must be initialized with a string literal"
        errors.errors[2] shouldContain "string var must be initialized with a string literal"
    }

    test("cannot assign strings by-value") {
        val src="""
main {

    sub start() {
        str n1 = "irmen"
        str n2 = "de jong 12345"

        n1 = n2
        n1 = "zsdfzsdf"
        n1 = 0
        n2 = 9999

        void foo(n1)
    }

    sub foo(str arg) -> str {
        arg = "bar"
        arg = 0
        arg = 9999
        return arg
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), optimize=false, src, outputDir, writeAssembly=false, errors = errors) shouldBe null
        errors.errors.size shouldBe 4
        errors.errors[0] shouldContain ":8:9: cannot assign to string"
        errors.errors[1] shouldContain ":9:9: cannot assign to string"
        errors.errors[2] shouldContain ":10:9: cannot assign to string"
        errors.errors[3] shouldContain ":11:9: cannot assign to string"
    }

    test("if expression with and without then keyword") {
        val src="""
main {
    sub start() {
        cx16.r0L = if cx16.r1L==42 then 1 else 0
        cx16.r1L = if cx16.r2L==42  1 else 0
        cx16.r0L = if_cs then 1 else 0
        cx16.r1L = if_cs   1 else 0
    }
}"""
        compileText(Cx16Target(), optimize=false, src, outputDir, writeAssembly=false).shouldNotBeNull()
    }

    test("float consts without float option enable is ok") {
        val src="""
main {
    const float zz = 3.33
    sub start() {
        uword @shared tmp = (zz+zz) as uword
        cx16.r0++
    }
}"""
        compileText(C64Target(), optimize=false, src, outputDir) shouldNotBe null
    }

    test("empty enum declaration should give error") {
        val src="""
            main {
                enum Color {
                }
                sub start() { }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false)
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "enumeration must contain at least one member"
    }

    test("empty struct declaration should give error") {
        val src="""
            main {
                struct Node {
                }
                sub start() { }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false)
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "struct must contain at least one field"
    }

    test("empty union declaration should give error") {
        val src = """
%zeropage basicsafe
%option no_sysinit
main {
    union U {
    }
    sub start() { }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, errors, false)
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "union must have at least one field"
    }

    test("union initializer with values is rejected") {
        val src = """
%zeropage basicsafe
%option no_sysinit
main {
    union U { ubyte b }
    sub start() {
        ^^U u = [1]
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, errors, false)
        errors.errors.any { it.contains("union cannot be statically initialized with values") } shouldBe true
    }

    test("union named-field initialization is rejected") {
        val src = """
%zeropage basicsafe
%option no_sysinit
main {
    union U { ubyte b }
    sub start() {
        ^^U u = ^^U:[b=1]
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, errors, false)
        errors.errors.any { it.contains("named-field initialization is not supported for unions") } shouldBe true
    }

    test("unknown field on union gives normal error") {
        val src = """
%zeropage basicsafe
%option no_sysinit
main {
    union U { ubyte b }
    sub start() {
        ^^U u = []
        u.x = 1
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, errors, false)
        errors.errors.any { it.contains("unknown field 'x'") } shouldBe true
    }

    test("comma in array index should give friendly error") {
        val src = """
            main {
                sub start() {
                    ubyte[5,20] matrix
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors) shouldBe null
        errors.printedErrors.any { it.contains("[rows][cols]") } shouldBe true
    }

    test("struct initializer with array literals") {
        val src = """
            main {
                struct Node {
                    ubyte a
                    bool flag
                    str name
                }
                
                sub start() {
                    Node n = ^^Node:[1, [1], [42,43,44]]
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false)
        errors.errors.size shouldNotBe 0
        errors.errors.any { it.contains("Array literal passed to scalar field 'flag'") } shouldBe true
        errors.errors.any { it.contains("invalid number of arguments; make sure str fields are initialized with a string literal and nothing else") } shouldBe true
    }

    test("struct initializer with array literals for str field") {
        val src = """
            main {
                struct Node {
                    str name
                }
                
                sub start() {
                    Node n = ^^Node:[ [1,2,3] ]
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false)
        
        val expectedMessage = "invalid number of arguments; make sure str fields are initialized with a string literal"
        val found = errors.errors.any { it.contains(expectedMessage) }
        
        found shouldBe true
    }

    test("struct field with empty array size should give error") {
        val src = """
            main {
                struct Node {
                    ubyte[] data
                }
                sub start() { }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors) shouldBe null
        errors.printedErrors.any { it.contains("array field must have a specified size") } shouldBe true
    }

    test("struct field with 2D array should give error") {
        val src = """
            main {
                struct Node {
                    ubyte[4][2] data
                }
                sub start() { }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors) shouldBe null
        errors.printedErrors.any { it.contains("2D arrays are not allowed as struct fields") } shouldBe true
    }

    test("struct field array assignment with nested struct reports error instead of crashing") {
        val src = """
            main {
                struct Inner {
                    ubyte[4] arr
                }
                struct Outer {
                    Inner s
                }
                Outer @shared outer
                sub start() {
                    outer.s.arr = [[1, 2, 3, 4]]
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, src, outputDir, errors = errors, writeAssembly = false) shouldBe null
        errors.errors.any { it.contains("no support for nested structs at 's'") } shouldBe true
    }

    test("struct field array assignment reports normal array assignment error") {
        val src = """
            main {
                struct S {
                    ubyte[4] arr
                }
                S @shared s
                sub start() {
                    s.arr = [[1, 2, 3, 4]]
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, src, outputDir, errors = errors, writeAssembly = false) shouldBe null
        errors.errors.any { it.contains("cannot assign arrays directly") } shouldBe true
    }

    test("struct field array size can be const expression") {
        val src = """
            main {
                const ubyte SIZE = 5
                struct Node {
                    ubyte[SIZE] data
                    uword top
                }
                sub start() {
                    ^^Node n = [ [1,2,3,4,5], 9999 ]
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false)
        errors.errors shouldBe emptyList()
    }

    test("struct field array size can be folded constant expression") {
        val src = """
            main {
                const ubyte BASE = 3
                struct Node {
                    ubyte[BASE*2] data
                }
                sub start() {
                    ^^Node n = [ [1,2,3,4,5,6] ]
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false)
        errors.errors shouldBe emptyList()
    }

    test("struct field array size rejects non-constant expression") {
        val src = """
            main {
                uword dyn
                struct Node {
                    uword[dyn] data
                }
                sub start() {
                    dyn = 5
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors) shouldBe null
        errors.errors.any { it.contains("array length must be known at compile-time") } shouldBe true
    }

    test("struct field array size rejects zero size") {
        val src = """
            main {
                const ubyte SIZE = 0
                struct Node {
                    ubyte[SIZE] data
                }
                sub start() { }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors) shouldBe null
        errors.errors.any { it.contains("array length must be positive") } shouldBe true
    }

    test("variable declaration followed by statement on same line should give error") {
        val src = """
            main {
                sub start() {
                    ubyte length foo(42)
                }
                sub foo(ubyte x) {
                    x++
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "must be on its own line"
    }

    test("variable declaration followed by statement on next line is fine") {
        val src = """
            main {
                sub start() {
                    ubyte length
                    length = 42
                    foo(length)
                }
                sub foo(ubyte x) {
                    x++
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("two statements on same line is fine if first one is not a variable declaration") {
        val src = """
            main {
                sub start() {
                    foo(1) foo(2)
                }
                sub foo(ubyte x) {
                    cx16.r0 = x
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("if-else chain on the same value is reported as better written as when") {
        val src = """
            main {
                ubyte sel
                sub start() {
                    if sel==1 {
                        cx16.r0++
                    } else if sel==2 {
                        cx16.r0++
                    } else if sel==3 {
                        cx16.r0++
                    } else {
                        cx16.r0++
                    }
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, src, outputDir, errors, false) shouldNotBe null
        errors.errors.size shouldBe 0
        // a long chain must be reported exactly once, not once per nested else-if
        errors.infos.size shouldBe 1
        errors.infos[0] shouldContain "better written as a when statement"
    }

    test("if-else chain variants that should not be reported as when") {
        val src = """
            main {
                ubyte sel
                uword w
                sub onlytwo() {
                    if sel==1 {
                        cx16.r0++
                    } else if sel==2 {
                        cx16.r0++
                    }
                }
                sub differentvalues() {
                    if sel==1 {
                        cx16.r0++
                    } else if w==2 {
                        cx16.r0++
                    } else if sel==3 {
                        cx16.r0++
                    }
                }
                sub duplicatevalue() {
                    if sel==1 {
                        cx16.r0++
                    } else if sel==2 {
                        cx16.r0++
                    } else if sel==2 {
                        cx16.r0++
                    }
                }
                sub sideeffecting() {
                    if cx16.r0==1 {
                        cx16.r0++
                    } else if cx16.r1==2 {
                        cx16.r0++
                    } else if cx16.r2==3 {
                        cx16.r0++
                    }
                }
                sub start() { }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, src, outputDir, errors, false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.infos.none { "when statement" in it } shouldBe true
    }

    test("boolean expressions mixing not with or/and compile") {
        // the 'not' simplification and the De Morgan rewrite of the same subtree used to both queue an
        // ast modification, which corrupted the parent links of the nodes they shared (compiler crash)
        val conditions = listOf(
            "a == b or not (a >= b)",
            "not (a >= b) or not (c >= b)",
            "not (a >= b) or c == b",
            "not (a == 0) and b == 0",
            "a == b and not (a >= b)",
            "(a == b) == 0 or not (c >= d)"
        )
        conditions.forEach { condition ->
            val src = """
                main {
                    sub start() {
                        uword a,b,c,d
                        if $condition {
                            a++
                        }
                    }
                }
            """.trimIndent()
            val errors = ErrorReporterForTests()
            compileText(Cx16Target(), true, src, outputDir, errors, false) shouldNotBe null
            withClue(condition) {
                errors.errors.size shouldBe 0
            }
        }
    }

    test("m68k asmsub cannot declare clobbers") {
        val text = """
            main {
                asmsub foo() clobbers(D2) {
                    %asm {{ rts }}
                }
                sub start() {
                    foo()
                }
            }
            """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(Qemu68kTarget(), false, text, outputDir, errors = errors, writeAssembly = false) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "cannot declare clobbers"
    }

    test("m68k asmsub without clobbers is accepted") {
        val text = """
            main {
                asmsub foo() {
                    %asm {{ rts }}
                }
                sub start() {
                    foo()
                }
            }
            """
        val errors = ErrorReporterForTests()
        compileText(Qemu68kTarget(), false, text, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("qemu68k jsr through A6 is not treated as an AmigaOS library call") {
        val text = """
            main {
                sub start() {
                    foo()
                }
                asmsub foo() {
                    %asm {{
                        jsr -942(a6)
                        rts
                    }}
                }
            }
            """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(Qemu68kTarget(), false, text, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.none { "changes D6" in it } shouldBe true

        val amigaErrors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(Amiga500Target(), false, text, outputDir, errors = amigaErrors, writeAssembly = false) shouldNotBe null
        amigaErrors.warnings.any { "changes D6" in it } shouldBe true
    }

    test("6502 asmsub may still declare clobbers") {
        val text = """
            main {
                asmsub foo() clobbers(A,X) {
                    %asm {{ rts }}
                }
                sub start() {
                    foo()
                }
            }
            """
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("%align after a directive at block scope is safe") {
        val text = """
            main {
                %option force_output
                %align 4
            blob:
                uword[4] data
                sub start() {
                }
            }
            """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.none { "dangerous location for %align" in it } shouldBe true
    }

    test("%align after a label at block scope is safe") {
        val text = """
            main {
            first:
                %align 4
            second:
                uword[4] data
                sub start() {
                }
            }
            """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.none { "dangerous location for %align" in it } shouldBe true
    }

    test("%align after a regular code statement still warns") {
        val text = """
            main {
                sub start() {
                    ubyte xx
                    xx = 1
                    %align 4
                    xx = 2
                }
            }
            """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.any { "dangerous location for %align" in it } shouldBe true
    }

    test("%align at start of a subroutine or after a return is safe") {
        val text = """
            main {
                sub start() {
                    %align 4
                    return
                    %align 4
                }
            }
            """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.none { "dangerous location for %align" in it } shouldBe true
    }

    test("zp tags on m68k target are only redundant infos") {
        val text = """
            main {
                sub start() {
                    ubyte @zp a = 1
                    ubyte @requirezp b = 2
                    ubyte @nozp c = 3
                    a++; b++; c++
                }
            }"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        val result = compileText(Amiga500Target(), false, text, outputDir, writeAssembly = false, errors = errors)
        result shouldNotBe null
        errors.errors.size shouldBe 0
        errors.infos.count { "redundant on the m68k target" in it } shouldBe 3
    }

    test("requirezp on m68k target only warns, compilation succeeds") {
        val text = """
            main {
                sub start() {
                    ubyte @requirezp b = 2
                    b++
                }
            }"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        val result = compileText(Amiga500Target(), false, text, outputDir, writeAssembly = false, errors = errors)
        result shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.single() shouldContain "requirezp is redundant on the amiga500 target, it has no zeropage"
    }

    test("romable option is rejected on m68k targets") {
        val text = """
            %option romable
            %varsaddress $10000
            main {
                sub start() {
                    ubyte @shared v
                    v++
                }
            }"""
        for (target in listOf(Amiga500Target(), Amiga1200Target(), Qemu68kTarget())) {
            val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
            compileText(target, false, text, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.single() shouldContain "romable option is not supported on the m68k targets"
        }
    }

    test("requirezp with disabled zeropage on a 6502 target is still an error") {
        val text = """
            %zeropage dontuse
            main {
                sub start() {
                    ubyte @requirezp b = 2
                    b++
                }
            }"""
        val errors = ErrorReporterForTests()
        val result = compileText(Cx16Target(), false, text, outputDir, writeAssembly = false, errors = errors)
        result shouldBe null
        errors.errors.single() shouldContain "zeropage usage has been disabled by options"
    }

    test("repeat constant count validation is long safe and rejects negative counts") {
        val negativeSrc = """
            main {
                sub start() {
                    ubyte @shared x
                    repeat -1 { x++ }
                }
            }"""
        for (target in listOf(C64Target(), Cx16Target(), VMTarget(), Amiga500Target(), Amiga1200Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, negativeSrc, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.single() shouldContain "repeat count cannot be negative"
        }

        val wrappedLongSrc = """
            main {
                sub start() {
                    ubyte @shared x
                    repeat 3000000000 { x++ }
                }
            }"""
        for (target in listOf(C64Target(), VMTarget(), Amiga1200Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, wrappedLongSrc, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.single() shouldContain "repeat count cannot be negative"
        }

        val largeSrc = """
            main {
                sub start() {
                    ubyte @shared x
                    repeat 70000 { x++ }
                }
            }"""
        for (target in listOf(C64Target(), Cx16Target(), VMTarget())) {
            compileText(target, false, largeSrc, outputDir, writeAssembly = true) shouldNotBe null
        }
        for (target in listOf(Amiga500Target(), Amiga1200Target())) {
            compileText(target, false, largeSrc, outputDir, writeAssembly = true, assemble = false) shouldNotBe null
        }
    }

    test("swap operands must have equal non-string types") {
        val text = """
            main {
                sub start() {
                    str s1 = "a"
                    str s2 = "b"
                    ubyte a
                    uword w
                    swap(s1, s2)
                    swap(a, w)
                    swap(a, s1)
                }
            }"""
        for (target in listOf(C64Target(), Amiga1200Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, text, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.size shouldBe 3
            errors.errors[0] shouldContain "cannot swap string values"
            errors.errors[1] shouldContain "swap operands must have the same type"
            errors.errors[2] shouldContain "cannot swap string values"
        }
    }
    test("for loop variable cannot be a struct field") {
        val text = """
            main {
                struct S { ubyte x }
                S @shared s
                sub start() {
                    for s.x in 0 to 3 {
                    }
                }
            }"""
        for (target in listOf(C64Target(), Amiga1200Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, text, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.single() shouldContain "for loop variable must be a variable, not a struct field"
        }
    }

    test("multi-value return register budgets are validated per target") {
        val nineLongs = """
            main {
                sub many() -> long, long, long, long, long, long, long, long, long {
                    return 0, 0, 0, 0, 0, 0, 0, 0, 0
                }
                sub start() {
                    long @shared l1, l2, l3, l4, l5, l6, l7, l8, l9
                    l1, l2, l3, l4, l5, l6, l7, l8, l9 = many()
                }
            }"""
        for (target in listOf(C64Target(), Cx16Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, nineLongs, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.any { it.contains("too many return values for the 6502 target") } shouldBe true
        }
        for (target in listOf(VMTarget(), Amiga500Target(), Amiga1200Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, nineLongs, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.any { it.contains("cannot have more than 8 non-float return values") } shouldBe true
        }

        val mixedTooMany = """
            main {
                sub many() -> long, long, long, long, long, long, long, long, ubyte, ubyte {
                    return 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
                }
                sub start() {
                    long @shared l1, l2, l3, l4, l5, l6, l7, l8
                    ubyte @shared b1, b2
                    l1, l2, l3, l4, l5, l6, l7, l8, b1, b2 = many()
                }
            }"""
        for (target in listOf(C64Target(), Cx16Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, mixedTooMany, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.any { it.contains("too many return values for the 6502 target") } shouldBe true
        }

        val nineBytes = """
            main {
                sub many() -> ubyte, ubyte, ubyte, ubyte, ubyte, ubyte, ubyte, ubyte, ubyte {
                    return 1, 2, 3, 4, 5, 6, 7, 8, 9
                }
                sub start() {
                    ubyte @shared b1, b2, b3, b4, b5, b6, b7, b8, b9
                    b1, b2, b3, b4, b5, b6, b7, b8, b9 = many()
                }
            }"""
        for (target in listOf(C64Target(), Cx16Target())) {
            compileText(target, false, nineBytes, outputDir, writeAssembly = false) shouldNotBe null
        }
        for (target in listOf(VMTarget(), Amiga500Target(), Amiga1200Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, nineBytes, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.any { it.contains("cannot have more than 8 non-float return values") } shouldBe true
        }
    }

    test("deref of a struct pointer field inside a not-condition when a local shadows the field name") {
        // The (a).(b^^) -> (a.b)^^ merge in CodeDesugarer must run before the raw-address memread
        // rewrite, otherwise an invalid '.' expression survives into AstChecker.
        val text = """
            main {
              struct S { bool flag  ^^ubyte p }
              S @shared s
              sub start() {
                bool @shared b
                ubyte @shared arr
                ^^ubyte @shared p
                if not s.p^^ { b = true } else { b = false }
              }
            }
        """
        for (target in listOf(VMTarget(), C64Target(), Amiga500Target())) {
            compileText(target, false, text, outputDir, writeAssembly = false) shouldNotBe null
        }
    }
})