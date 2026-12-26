package prog8tests.compiler

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.instanceOf
import prog8.ast.expressions.*
import prog8.ast.statements.*
import prog8.code.ast.*
import prog8.code.core.BaseDataType
import prog8.code.core.DataType
import prog8.code.core.IMemSizer
import prog8.code.core.ISubType
import prog8.code.target.*
import prog8.vm.VmRunner
import prog8tests.helpers.DummyMemsizer
import prog8tests.helpers.ErrorReporterForTests
import prog8tests.helpers.compileText
import prog8tests.helpers.simulate
import kotlin.io.path.readText


class TestPointers: FunSpec( {

    val outputDir = tempdir().toPath()

    test("basic pointers") {
        val src="""
%import floats

main {
    ^^bool g_bp
    ^^word g_bw
    ^^float g_floats

    sub start() {
        ^^bool l_bp
        ^^word l_bw
        ^^float l_floats

        assign_pointers()
        assign_values()
        assign_inplace()
        assign_deref()
        assign_uwords()
        assign_same_ptrs()
        assign_different_ptrs()

        sub assign_pointers() {
            pointer @shared p0 = l_bp
            pointer @shared p1 = l_bw
            pointer @shared p2 = l_floats
            pointer @shared p3 = g_bp
            pointer @shared p4 = g_bw
            pointer @shared p5 = g_floats
            pointer @shared p6 = other.g_bp
            pointer @shared p7 = other.g_bw
            pointer @shared p8 = other.g_floats
            pointer @shared p9 = other.func.l_bp
            pointer @shared p10 = other.func.l_bw
            pointer @shared p11 = other.func.l_floats
        }

        sub assign_deref() {
            float f
            bool b
            word w
            b = l_bp^^
            w = l_bw^^
            f = l_floats^^
            b = g_bp^^
            w = g_bw^^
            f = g_floats^^
            b = other.g_bp^^
            w = other.g_bw^^
            f = other.g_floats^^
            b = other.func.l_bp^^
            w = other.func.l_bw^^
            f = other.func.l_floats^^
        }

        sub assign_values() {
            l_bp^^ = true
            l_bw^^ = -1234
            l_floats^^ = 5.678
            g_bp^^ = true
            g_bw^^ = -1234
            g_floats^^ = 5.678
            other.g_bp^^ = true
            other.g_bw^^ = -1234
            other.g_floats^^ = 5.678
            other.func.l_bp^^ = true
            other.func.l_bw^^ = -1234
            other.func.l_floats^^ = 5.678
        }

        sub assign_same_ptrs() {
            l_bp = g_bp
            l_bw = g_bw
            l_floats = g_floats
            g_bp = other.g_bp
            g_bw = other.g_bw
            g_floats = other.g_floats
            other.g_bp = other.func.l_bp
            other.g_bw = other.func.l_bw
            other.g_floats = other.func.l_floats
        }

        sub assign_different_ptrs() {
            l_bp = g_floats as ^^bool
            l_bw = g_floats as ^^word
            l_floats = g_bp as ^^float
            other.g_bp = l_floats as ^^bool
            other.g_bw = l_floats as ^^word
            other.g_floats = l_bp as ^^float
        }

        sub assign_inplace() {
            bool b
            l_bp^^ = l_bp^^ xor b
            l_bw^^ += -1234
            l_floats^^ += 5.678
            g_bp^^ = g_bp^^ xor b
            g_bw^^ += -1234
            g_floats^^ += 5.678
            other.g_bp^^ = other.g_bp^^ xor b
            other.g_bw^^ += -1234
            other.g_floats^^ += 5.678
            other.func.l_bp^^ = other.func.l_bp^^ xor b
            other.func.l_bw^^ += -1234
            other.func.l_floats^^ += 5.678

            l_bw^^ /= 3
            l_floats^^ /= 3.0
            g_bw^^ /= 3
            g_floats^^ /= 3.0
            other.g_bw^^ /= 3
            other.g_floats^^ /= 3.0
            other.func.l_bw^^ /= 3
            other.func.l_floats^^ /= 3.0
        }

        sub assign_uwords() {
            l_bp = $9000
            l_bw = $9000
            l_floats = $9000
            g_bp = $9000
            g_bw = $9000
            g_floats = $9000
            other.g_bp = $9000
            other.g_bw = $9000
            other.g_floats = $9000
            other.func.l_bp = $9000
            other.func.l_bw = $9000
            other.func.l_floats = $9000
        }
    }
}

other {
    ^^bool g_bp
    ^^word g_bw
    ^^float g_floats

    sub func() {
        ^^bool l_bp
        ^^word l_bw
        ^^float l_floats
    }
}
"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("struct pointers") {
        val src="""
%import floats

main {
    struct Node {
        bool bb
        float f
        word w
        ^^Node next
    }

    sub start() {
        ^^Node n1 = ^^Node : [false, 1.1, 1111, 0]
        ^^Node n2 = ^^Node : [false, 2.2, 2222, 0]
        ^^Node n3 = ^^Node : [true, 3.3, 3333, 0]

        n1.next = n2
        n2.next = n3
        n3.next = 0

        bool bb = n1.bb
        float f = n1.f
        pointer next = n1.next
        word w = n1.w

        bb = n2.bb
        f = n2.f
        next = n2.next
        w = n2.w

        n1.next.next.bb = false
        n1.next.next.f = 42.999
        n1.next.next.w = 5555
        n1.next.next.w++

        bb = n1.next.next.bb
        f = n1.next.next.f
    }
}
"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("union sizeof is max field size and offsetof is zero for every field") {
        val src = """
%zeropage basicsafe
%option no_sysinit
main {
    union U {
        ubyte b
        uword w
    }

    sub start() {
        const ubyte sz = sizeof(U)
        const ubyte off_b = offsetof(U.b)
        const ubyte off_w = offsetof(U.w)
    }
}"""
        val result = compileText(Cx16Target(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        val consts = st.filterIsInstance<VarDecl>().filter { it.type == VarDeclType.CONST }
        consts.size shouldBe 3
        (consts[0].value as NumericLiteral).number shouldBe 2.0
        (consts[1].value as NumericLiteral).number shouldBe 0.0
        (consts[2].value as NumericLiteral).number shouldBe 0.0
    }

    test("struct field offsets above 255 are supported") {
        // Regression test: on targets that allow structs larger than 256 bytes
        // (m68k: ARRAY_SIZE_LIMIT 32768, VM: 65535) a field offset can exceed 255.
        // This used to crash with 'Failed requirement' in StStruct.getField.
        val src = $$"""
%zeropage basicsafe
main {
    struct Big {
        ubyte[300] pad
        uword val
    }

    sub start() {
        const uword fieldoff = offsetof(Big.val)
        ^^Big b = memory("big", 302, 0)
        b.pad[0] = 1
        b.val = $1234

        if fieldoff != 300 { sys.exit(7) }
        if b.val != $1234 { sys.exit(8) }

        ; success marker (exit status is not observable through VmRunner)
        pokew($4400, $c0ba)
        sys.exit(0)
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir)!!
        val virtfile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        VmRunner().runAndTestProgram(virtfile.readText(), true) { vm ->
            vm.memory.getUW(0x4400u).toInt() shouldBe 0xc0ba      // all in-program checks passed
        }
    }

    test("float fields in struct and union type definitions get correct 5 byte size in assembly") {
        val src = """
%zeropage basicsafe
%option no_sysinit
main {
    struct P {
        float x
        ubyte y
    }
    union U {
        float f
        uword w
    }

    sub start() {
        ^^P p = ^^P : [1.5, 42]
        p^^.y = 2
    }
}"""
        listOf(false, true).forEach { newCodegen ->
            withClue("newCodegen=$newCodegen") {
                val result = compileText(C64Target(), false, src, outputDir, newCodegen = newCodegen)!!
                val asm = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
                val lines = asm.lines().map { it.trim().replace(Regex("\\s+"), " ") }
                lines.any { it == "p8v_x .fill 5, \\f0" } shouldBe true
                lines.any { it == "p8v_y .byte \\f1" } shouldBe true
                lines.any { it == "p8v_f .fill 5, ?" } shouldBe true
                if(!newCodegen) {
                    // only the legacy backend initializes instances via .dstruct
                    lines.any { it.contains(".dstruct") && it.contains("[$81, $40, $00, $00, $00],42") } shouldBe true
                }
            }
        }
    }

    test("pointer walking using simple dot notation should be equivalent to explicit dereference chain") {
        val src="""
main {
    struct State {
        uword c
        ^^uword ptr
        ^^State next
    }

    sub start() {
        ^^State matchstate
        pointer @shared p0 = matchstate^^.ptr
        pointer @shared p1 = matchstate^^.next^^.next^^.ptr
        pointer @shared p2 = matchstate.ptr
        pointer @shared p3 = matchstate.next.next.ptr
        cx16.r4 = matchstate.ptr^^
        cx16.r5 = matchstate.next.next.ptr^^

        matchstate^^.ptr = 2222
        matchstate^^.next^^.next^^.ptr = 2222
        matchstate.ptr = 2222
        matchstate.next.next.ptr = 2222
    }
}"""

        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 17
        val a0v = (st[3] as Assignment).value as PtrDereference
        a0v.chain shouldBe listOf("matchstate", "ptr")
        a0v.derefLast shouldBe false

        val a1v = (st[5] as Assignment).value as PtrDereference
        a1v.chain shouldBe listOf("matchstate", "next", "next", "ptr")
        a1v.derefLast shouldBe false

        val a2v = (st[7] as Assignment).value as PtrDereference
        a2v.chain shouldBe listOf("matchstate", "ptr")
        a2v.derefLast shouldBe false

        val a3v = (st[9] as Assignment).value as PtrDereference
        a3v.chain shouldBe listOf("matchstate", "next", "next", "ptr")
        a3v.derefLast shouldBe false

        val a4v = (st[10] as Assignment).value as FunctionCallExpression
        a4v.target.nameInSource shouldBe listOf("peekw")
        val a4vp = ((a4v.args[0] as? PtrDereference)
            ?: (a4v.args[0] as TypecastExpression).expression as PtrDereference)
        a4vp.chain shouldBe listOf("matchstate", "ptr")
        a4vp.derefLast shouldBe false

        val a5v = (st[11] as Assignment).value as FunctionCallExpression
        a5v.target.nameInSource shouldBe listOf("peekw")
        val a5vp = ((a5v.args[0] as? PtrDereference)
            ?: (a5v.args[0] as TypecastExpression).expression as PtrDereference)
        a5vp.chain shouldBe listOf("matchstate", "next", "next", "ptr")
        a5vp.derefLast shouldBe false

        val t0 = (st[12] as Assignment).target.pointerDereference!!
        t0.derefLast shouldBe false
        t0.chain shouldBe listOf("matchstate", "ptr")

        val t1 = (st[13] as Assignment).target.pointerDereference!!
        t1.derefLast shouldBe false
        t1.chain shouldBe listOf("matchstate", "next", "next", "ptr")

        val t2 = (st[14] as Assignment).target.pointerDereference!!
        t2.derefLast shouldBe false
        t2.chain shouldBe listOf("matchstate", "ptr")

        val t3 = (st[15] as Assignment).target.pointerDereference!!
        t3.derefLast shouldBe false
        t3.chain shouldBe listOf("matchstate", "next", "next", "ptr")
    }

    test("word size pointer indexing on pointers") {
        val src="""
%import floats

main {

    struct List {
        ^^uword s
        ubyte n
        ^^List next
    }

    sub start() {
        ubyte[10] array
        long @shared wordptr
        ^^bool @shared boolptr
        ^^float @shared floatptr
        ^^byte @shared byteptr
        ^^ubyte @shared ubyteptr
        ^^List @shared listptr
        ^^List @shared listptr2

        bool @shared zz
        float @shared fl
        byte @shared bb

        zz = boolptr[999]
        fl = floatptr[999]
        bb = byteptr[999]
        cx16.r0L = ubyteptr[999]
        cx16.r1L = wordptr[999]
        cx16.r2L = array[9]
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 25

        val a_zz = (st[18] as Assignment).value
        a_zz shouldBe instanceOf<FunctionCallExpression>()
        val a_fl = (st[19] as Assignment).value
        a_fl shouldBe instanceOf<FunctionCallExpression>()
        val a_bb = (st[20] as Assignment).value
        a_bb shouldBe instanceOf<DirectMemoryRead>()
        val a_r0 = (st[21] as Assignment).value
        a_r0 shouldBe instanceOf<DirectMemoryRead>()
        val a_r1 = (st[22] as Assignment).value
        a_r1 shouldBe instanceOf<DirectMemoryRead>()
        val a_r2 = (st[23] as Assignment).value
        a_r2 shouldBe instanceOf<ArrayIndexedExpression>()
    }

    test("block scoping still parsed correctly") {
        val src="""
main {
    sub start() {
        readbyte(&thing.name)       
        readbyte(&thing.name[1])    
        readbyte(&thing.array[1])   
    }

    sub readbyte(pointer ptr) {
        ptr=0
    }
}

thing {
    str name = "error"
    ubyte[10] array
}"""
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        val result = compileText(VMTarget(), false, src, outputDir)!!
        val virtfile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        VmRunner().runProgram(virtfile.readText(), true)
    }

    test("passing struct instances to subroutines and returning a struct instance is not allowed") {
        val src="""
main {
    sub start() {
    }
    
    struct Node {
        bool flag
    }
    
    sub faulty(Node arg) -> Node {
        return cx16.r0
    }
}
"""

        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors=errors)
        val err = errors.errors
        err.size shouldBe 3
        err[0] shouldContain "uword doesn't match"
        err[1] shouldContain "structs can only be passed via a pointer"
        err[2] shouldContain "structs can only be returned via a pointer"
    }

    test("pointers in subroutine return values") {
        val src="""
main {
    sub start() {
        ^^thing.Node @shared ptr = thing.new()
    }
}

thing {
    struct Node {
        bool flag
        ^^Node next
    }

    sub new() -> ^^Node {
        cx16.r0++
        ^^Node ptr = 2000
        return ptr
    }
}"""

        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("pointers in subroutine parameters") {
        val src="""
main {
    struct MNode {
        bool flag
        ^^MNode next
    }

    sub func(^^MNode ptr) -> ^^MNode {
        cx16.r0++
        return ptr.next
    }

    sub start() {
        ^^MNode mn1 = ^^MNode : []
        mn1 = func(mn1)

        ^^thing.Node n1 = ^^thing.Node : []
        n1 = thing.func(n1)
    }
}

thing {
    struct Node {
        bool flag
        ^^Node next
    }

    sub func(^^Node ptr) -> ^^Node {
        cx16.r0++
        return ptr.next
    }

}"""

        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("indexing a pointer-to-pointer struct field reads via peekp") {
        val src="""
main {
    struct Selector {
        ubyte index
        ^^pointer choices
    }

    sub start() {
        ^^Selector item = []
        item.index = 1
        pointer p = item.choices[item.index]
        pointer q = item.choices[0]
        if p==q {
            cx16.r0++
        }
    }
}"""

        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val start = result.compilerAst.allBlocks.first { it.name=="main" }
            .statements.filterIsInstance<Subroutine>().first { it.name=="start" }
        // NB: CodeDesugarer rewrites peekp into peekl/peekw depending on the target's pointer size
        fun peekCalls(sub: Subroutine, name: String): List<FunctionCallExpression> =
            sub.statements.filterIsInstance<Assignment>()
                .mapNotNull { it.value as? FunctionCallExpression }
                .filter { it.target.nameInSource == listOf(name) }
        peekCalls(start, "peekl").size shouldBe 2

        val resultCx16 = compileText(Cx16Target(), false, src, outputDir, writeAssembly = false)!!
        val startCx16 = resultCx16.compilerAst.allBlocks.first { it.name=="main" }
            .statements.filterIsInstance<Subroutine>().first { it.name=="start" }
        peekCalls(startCx16, "peekw").size shouldBe 2

        compileText(C64Target(), false, src, outputDir) shouldNotBe null
    }

    test("writing through pointer-to-pointer struct fields") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            main {
                struct Selector {
                    ubyte index
                    ^^pointer choices
                }
                pointer[2] @shared @nosplit paddrs
                uword @shared v0 = $aaaa
                uword @shared v1 = $bbbb
                &ubyte probe = $02
                sub start() {
                    ^^Selector pp = []
                    ^^Selector item = []
                    pp^^.choices = &paddrs
                    item.choices = &paddrs
                    pp^^.choices[0] = &v0
                    item.choices[1] = &v1
                    if paddrs[0]==&v0 and paddrs[1]==&v1
                        probe = 1
                }
            }""".trimIndent()
        val result = compileText(Cx16Target(), true, src, outputDir)!!
        val machine = result.simulate()
        machine.assertMemory(0x02, 0x01)
    }

    test("string comparisons still calling string compare routine")  {
        val src="""
main {
    str s1 = "hello"
    ^^ubyte @shared ubyteptr

    sub start() {
        cx16.r0bL = s1=="wob"
        cx16.r1bL = "wob"=="s1"
        cx16.r2bL = "wob"==cx16.r0
        cx16.r3bL = cx16.r0=="wob"
        cx16.r4bL = "wob"==ubyteptr
        cx16.r5bL = ubyteptr=="wob"
        void compare1("wob")
        void compare2("wob")
    }

    sub compare1(str s2) -> bool {
        return s1==s2
    }

    sub compare2(str s2) -> bool {
        return s2==s1
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val main = result.compilerAst.allBlocks.first {it.name=="main"}
        val st = main.statements.filterIsInstance<Subroutine>().first {it.name=="start"}.statements

        fun assertIsStringCompare(expr: BinaryExpression) {
            expr.operator shouldBe "=="
            (expr.right as NumericLiteral).number shouldBe 0.0
            (expr.left as FunctionCallExpression).target.nameInSource shouldBe listOf("prog8_lib_stringcompare")
        }

        st.size shouldBe 9
        val av1 = (st[0] as Assignment).value as BinaryExpression
        val av2 = (st[1] as Assignment).value as BinaryExpression
        val av3 = (st[2] as Assignment).value as BinaryExpression
        val av4 = (st[3] as Assignment).value as BinaryExpression
        val av5 = (st[4] as Assignment).value as BinaryExpression
        val av6 = (st[5] as Assignment).value as BinaryExpression
        assertIsStringCompare(av1)
        assertIsStringCompare(av2)
        assertIsStringCompare(av3)
        assertIsStringCompare(av4)
        assertIsStringCompare(av5)
        assertIsStringCompare(av6)

        val compare1 = main.statements.filterIsInstance<Subroutine>().first {it.name=="compare1"}
        val r1v = (compare1.statements.last() as Return).values.single() as BinaryExpression
        assertIsStringCompare(r1v)

        val compare2 = main.statements.filterIsInstance<Subroutine>().first {it.name=="compare2"}
        val r2v = (compare2.statements.last() as Return).values.single() as BinaryExpression
        assertIsStringCompare(r2v)
    }

    test("on 32 bits platforms, comparing a string against a long (untyped pointer) is a string compare") {
        val src="""
main {
    sub start() {
        str name = "name"
        long nameptr = &name
        bool result
        result = nameptr=="foo"
        result = nameptr!="foo"
        result = nameptr<"foo"
        result = nameptr>"foo"
    }
}"""
        val result = compileText(Qemu68kTarget(), false, src, outputDir, writeAssembly = false)!!
        val main = result.compilerAst.allBlocks.first {it.name=="main"}
        val start = main.statements.filterIsInstance<Subroutine>().first {it.name=="start"}
        val assignments = start.statements.filterIsInstance<Assignment>().filter { it.value is BinaryExpression }
        assignments.size shouldBe 4
        for(assignment in assignments) {
            val expr = assignment.value as BinaryExpression
            (expr.left as FunctionCallExpression).target.nameInSource shouldBe listOf("prog8_lib_stringcompare")
        }
    }

    test("str or ubyte array params or return type replaced by pointer to ubyte") {
        val src="""
main {
    sub start() {
        test1("zzz")
        test2("zzz")
    }

    pointer @shared r0
    
    sub test1(str arg) -> str {
        r0++
        return r0
    }

    sub test2(ubyte[] arg) {
        r0++
    }
}"""

        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val main = result.compilerAst.allBlocks.first {it.name=="main"}
        val test1 = main.statements[2] as Subroutine
        val test2 = main.statements[3] as Subroutine
        test1.name shouldBe "test1"
        test1.parameters.single().type shouldBe DataType.pointer(DataType.UBYTE)
        test1.returntypes.single() shouldBe DataType.pointer(DataType.UBYTE)
        test2.name shouldBe "test2"
        test2.parameters.single().type shouldBe DataType.pointer(DataType.UBYTE)
    }

    test("creating instances") {
        val src="""
main {
    struct MyNode {
        bool flag
        ^^MyNode next
    }

    sub start() {
        ^^MyNode @shared m1 = ^^MyNode : []
        ^^MyNode @shared m2 = ^^MyNode : [true, 0]

        ^^thing.Node @shared n1 = ^^thing.Node : []
        ^^thing.Node @shared n2 = ^^thing.Node : [true, 0]
    }
}

thing {
    struct Node {
        bool flag
        ^^Node next
    }
}"""

        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(VMTarget(), true, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), true, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), true, src, outputDir) shouldNotBe null
    }

    test("creating instances for unused vars should all be removed") {
        val src="""
main {
    struct MyNode {
        bool flag
        ^^MyNode next
    }

    sub start() {
        ^^MyNode m1 = ^^MyNode : []
        ^^MyNode m2 = ^^MyNode : [true, 0]

        ^^thing.Node n1 = ^^thing.Node : []
        ^^thing.Node n2 = ^^thing.Node : [true, 0]
    }
}

thing {
    struct Node {
        bool flag
        ^^Node next
    }
}"""

        val result = compileText(VMTarget(), true, src, outputDir)!!
        withClue("all variables should have been optimized away") {
            val start = result.codegenAst!!.entrypoint()!!
            start.children.size shouldBe 2
            start.children[0] shouldBe instanceOf<PtSubSignature>()
            start.children[1] shouldBe instanceOf<PtReturn>()
        }
        compileText(C64Target(), true, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), true, src, outputDir) shouldNotBe null
    }

    test("creating instances should have correct number of args") {
        val src="""
main {
    struct Node {
        bool flag
        ubyte value
        ^^Node next
    }

    sub start() {
        ^^Node ptr = ^^Node : [true]      ; error
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors=errors)
        val err = errors.errors
        err.size shouldBe 1
        err[0] shouldContain("expected 3 or 0 but got 1, missing: value, next")
    }

    test("pointer uword compatibility") {
        val src="""
main {
    struct MyNode {
        bool flag
        ^^MyNode next
    }

    sub start() {
        cx16.r0 = ^^MyNode : []

        ^^MyNode @shared ptr1 = cx16.r0

        ptr1 = 2000
        ptr1 = 20
        ptr1 = 20.2222
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, errors=errors)
        val err = errors.errors
        err.size shouldBe 1
        err[0] shouldContain("15:16: incompatible value type, can only assign uword")
    }

    test("pointer-like values cannot be implicitly truncated to uword on 32-bit targets") {
        val src = """
            main {
                sub start() {
                    ubyte @shared value = 42
                    ^^ubyte @shared ptr = &&value
                    uword @shared pointerAddress
                    pointerAddress = ptr
                    str @shared text = "hello"
                    uword @shared stringAddress = text
                    uword @shared explicitlyNarrowed
                    explicitlyNarrowed = ptr as uword
                }
            }"""

        val errors = ErrorReporterForTests()
        compileText(Qemu68kTarget(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors.all { it.contains("use an explicit typecast") } shouldBe true

        compileText(C64Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("pointer-uword comparisons require explicit typecast on 32-bit targets") {
        val src = """
            main {
                sub start() {
                    ubyte @shared value = 42
                    ^^ubyte @shared ptr = &&value
                    uword @shared ptrAddr
                    long @shared ptrLong
                    bool @shared b
                    b = ptr == ptrAddr
                    b = ptrAddr == ptr
                    b = ptr != ptrAddr
                    b = ptr < ptrAddr
                    b = ptr == ptrLong
                    b = ptr == (ptrAddr as long)
                    b = (ptr as uword) == ptrAddr
                    b = ptr == 2000
                }
            }"""

        for(target in listOf(Qemu68kTarget(), VMTarget())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.size shouldBe 4
            errors.errors.all { it.contains("cannot compare") && it.contains("use an explicit typecast") } shouldBe true
        }

        val src16 = """
            main {
                sub start() {
                    ubyte @shared value = 42
                    ^^ubyte @shared ptr = &&value
                    uword @shared ptrAddr
                    bool @shared b
                    b = ptr == ptrAddr
                    b = ptrAddr == ptr
                    b = ptr != ptrAddr
                    b = ptr < ptrAddr
                }
            }"""
        compileText(C64Target(), false, src16, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("pointer long compatibility") {
        val src="""
main {
    struct MyNode {
        bool flag
        ^^MyNode next
    }

    sub start() {
        long r0 = ^^MyNode : []

        ^^MyNode @shared ptr1 = r0

        ptr1 = 2000000
        ptr1 = 20
        ptr1 = 20.2222
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors=errors)
        val err = errors.errors
        err.size shouldBe 1
        err[0] shouldContain("15:16: incompatible value type")
    }    

    test("pointer uword assignments with cast") {
        val src="""
main {
    struct Node1 {
        ubyte type
        word ww
    }
    struct Node2 {
        ubyte type
        ^^ubyte text
    }

    sub start() {
        ^^Node1 @shared next
        ^^Node2 @shared this
        ^^ubyte @shared ubptr

        ubptr = next as ^^ubyte
        ubptr = 12345
        ubptr = cx16.r0
        ubptr = next as uword

        this.text = next as ^^ubyte
        this.text = 12345
        this.text = cx16.r0
        this.text = next as uword
    }
}"""
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
    }

    test("const ubyte pointer works correctly") {
        val src="""
main {
    sub start() {
        const ^^ubyte cbyteptr = 53248

        pointer @shared p1 = cbyteptr
    }
}"""
        val errors = ErrorReporterForTests()
        val result = compileText(VMTarget(), false, src, outputDir, errors=errors, writeAssembly = true)
        result shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("unknown field") {
        val src="""
main {
    sub start() {
        struct Node {
            ubyte weight
        }
        ^^Node nodes
        nodes^^.zzz1 = 99
        cx16.r0L = nodes^^.zzz2
        cx16.r0L = nodes[2].zzz3
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors=errors, writeAssembly = false) shouldBe null
        val err = errors.errors
        err.size shouldBe 5
        err[0] shouldContain("no such field 'zzz1'")
        err[1] shouldContain("invalid assignment")
        err[2] shouldContain("no such field 'zzz2'")
        err[3] shouldContain("invalid assignment")
        err[4] shouldContain("no such field 'zzz3'")
    }


    class Struct(override val scopedNameString: String) : ISubType {
        override fun memsize(sizer: IMemSizer): Int {
            throw NotImplementedError("no memsize for this struct type in unit test")
        }

        override fun sameas(other: ISubType): Boolean {
            return other is Struct && other.scopedNameString == scopedNameString
        }

        override fun getFieldType(name: String): DataType? = null
    }

    test("internal type for address-of") {
        val memsizer = DummyMemsizer
        DataType.BYTE.typeForUntypedAddressOf(false, memsizer) shouldBe DataType.pointer(BaseDataType.BYTE)
        DataType.WORD.typeForUntypedAddressOf(false, memsizer) shouldBe DataType.pointer(BaseDataType.WORD)
        DataType.FLOAT.typeForUntypedAddressOf(false, memsizer) shouldBe DataType.pointer(BaseDataType.FLOAT)
        DataType.UNDEFINED.typeForUntypedAddressOf(false, memsizer) shouldBe DataType.UWORD
        DataType.UNDEFINED.typeForUntypedAddressOf(true, memsizer) shouldBe DataType.pointer(BaseDataType.UBYTE)
        DataType.STR.typeForUntypedAddressOf(false, memsizer) shouldBe DataType.pointer(BaseDataType.UBYTE)
        DataType.arrayFor(BaseDataType.FLOAT, memsizer).typeForUntypedAddressOf(false, memsizer) shouldBe DataType.pointer(BaseDataType.FLOAT)
        DataType.arrayFor(BaseDataType.FLOAT, memsizer).typeForUntypedAddressOf(true, memsizer) shouldBe DataType.pointer(BaseDataType.UBYTE)
        DataType.arrayFor(BaseDataType.UWORD, memsizer).typeForUntypedAddressOf(false, memsizer) shouldBe DataType.pointer(BaseDataType.UWORD)
        DataType.splitWordArrayFor(BaseDataType.UWORD).typeForUntypedAddressOf(false, memsizer) shouldBe DataType.pointer(BaseDataType.UBYTE)
        DataType.arrayFor(BaseDataType.UWORD, memsizer).typeForUntypedAddressOf(true, memsizer) shouldBe DataType.pointer(BaseDataType.UBYTE)
        DataType.splitWordArrayFor(BaseDataType.UWORD).typeForUntypedAddressOf(true, memsizer) shouldBe DataType.pointer(BaseDataType.UBYTE)

        DataType.pointer(Struct("struct")).typeForUntypedAddressOf(false, memsizer) shouldBe DataType.UWORD
        DataType.pointerFromAntlr(listOf("struct")).typeForUntypedAddressOf(false, memsizer) shouldBe DataType.UWORD

        DataType.pointer(BaseDataType.BOOL).typeForUntypedAddressOf(false, memsizer) shouldBe DataType.UWORD
    }

    test("untyped and typed address-of operators") {
        val src="""
%import floats

main {
    sub start() {
        float f
        pointer @shared r0 = &f+1
        pointer @shared r1 = &&f+1
    }
}"""

        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        val result = compileText(VMTarget(), false, src, outputDir)!!
        val st = result.codegenAst!!.entrypoint()!!.children
        st.size shouldBe 8
        val r0v = (st[4] as PtAssignment).value
        val r1v = (st[5] as PtAssignment).value
        if(r0v is PtBinaryExpression) {
            r0v.left shouldBe instanceOf<PtAddressOf>()
            r0v.right shouldBe instanceOf<PtNumber>()
            (r0v.right as PtNumber).number shouldBe 1.0
        } else {
            r0v shouldBe instanceOf<PtNumber>()
        }
        if(r1v is PtBinaryExpression) {
            r1v.left shouldBe instanceOf<PtAddressOf>()
            r1v.right shouldBe instanceOf<PtNumber>()
        } else {
            r1v shouldBe instanceOf<PtNumber>()
        }
    }

    test("untyped and typed address-of subroutines") {
        val src="""
main {
    sub start() {
        long @shared a = &start
        long @shared b = &&start
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors=errors, writeAssembly = false) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain("no support for typed pointers to subroutines")
    }

    test("address-of struct fields") {
        val src="""
%import floats

main {
    struct List {
        uword s
        ubyte n
        float f
        bool b
        ^^List next
    }
    sub start() {
        ^^List @shared l0 = 3000
        ^^List @shared l1 = 2000
        l1.next = l0

        pointer @shared r0 = &l1.s
        pointer @shared r1 = &l1.n
        pointer @shared r2 = &l1.f
        pointer @shared r3 = &l1.b
        pointer @shared r4 = &l1.next
        pointer @shared r5 = &l1.next.s
        pointer @shared r6 = &l1.next.n
        pointer @shared r7 = &l1.next.f
        pointer @shared r8 = &l1.next.b
        pointer @shared r9 = &l1.next.next
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("address-of pointer arithmetic on alias") {
        val src="""
main {
    sub start() {
        ubyte @shared index = 3
        ubyte[10] array
        alias curframe = array

        pointer @shared r0 = &curframe
        pointer @shared r1 = &curframe[3]
        pointer @shared r2 = &curframe + 3
        pointer @shared r3 = &curframe[index]
        pointer @shared r4 = &curframe + index
    }
}"""
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        val result = compileText(VMTarget(), false, src, outputDir)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 14
        (st[4] as Assignment).value shouldBe instanceOf<AddressOf>()
        val a1v = (st[6] as Assignment).value as AddressOf
        a1v.identifier?.nameInSource shouldBe listOf("main", "start", "array")
        a1v.arrayIndex?.indexExpr?.constValue(result.compilerAst)?.number shouldBe 3.0

        val a2v = (st[8] as Assignment).value as BinaryExpression
        a2v.left shouldBe instanceOf<AddressOf>()
        a2v.operator shouldBe "+"
        (a2v.right as NumericLiteral).number shouldBe 3.0

        val a3v = (st[10] as Assignment).value as AddressOf
        a3v.identifier?.nameInSource shouldBe listOf("main", "start", "array")
        (a3v.arrayIndex?.indexExpr as IdentifierReference).nameInSource shouldBe listOf("index")

        val a4v = (st[12] as Assignment).value as BinaryExpression
        a4v.left shouldBe instanceOf<AddressOf>()
        a4v.operator shouldBe "+"
        (a4v.right as TypecastExpression).expression shouldBe instanceOf<IdentifierReference>()
    }

    test("pointer arithmetic (word size ptr)") {
        val src="""
main {
    sub start() {
        ^^uword @shared ptr

        add1()
        add2()
        sub1()
        sub2()

        sub add1() {
            ptr += 5
            cx16.r0 = ptr + 5
            cx16.r1 = peekw(ptr + 5)
        }

        sub add2() {
            ptr += cx16.r0L
            cx16.r0 = ptr + cx16.r0L
            cx16.r1 = peekw(ptr + cx16.r0L)
        }

        sub sub1() {
            ptr -= 5
            cx16.r0 = ptr - 5
            cx16.r1 = peekw(ptr - 5)
        }

        sub sub2() {
            ptr -= cx16.r0L
            cx16.r0 = ptr - cx16.r0L
            cx16.r1 = peekw(ptr - cx16.r0L)
        }
    }
}"""

        val result = compileText(Cx16Target(), true, src, outputDir)!!
        val st = result.codegenAst!!.allBlocks().first { it.name=="p8b_main" }.children
        st.size shouldBe 1
        val start = (st[0] as PtSub)
        val add1 = (start.children[8] as PtSub).children
        val add2 = (start.children[9] as PtSub).children
        val sub1 = (start.children[10] as PtSub).children
        val sub2 = (start.children[11] as PtSub).children
        add1.size shouldBe 5
        add2.size shouldBe 5
        sub1.size shouldBe 5
        sub2.size shouldBe 5

        ((add1[1] as PtAugmentedAssign).value as PtNumber).number shouldBe 10.0
        (((add1[2] as PtAssignment).value as PtBinaryExpression).right as PtNumber).number shouldBe 10.0
        val add1peek = (add1[3] as PtAssignment).value as PtFunctionCall
        add1peek.builtin shouldBe true
        ((add1peek.args[0] as PtBinaryExpression).right as PtNumber).number shouldBe 10.0

        val add2expr1 = (add2[1] as PtAssignment).value as PtBinaryExpression
        add2expr1.operator shouldBe "+"
        val add2expr2 = ((add2[2] as PtAssignment).value as PtBinaryExpression).left as PtBinaryExpression
        add2expr2.operator shouldBe "+"
        val add2expr3 = (((add2[3] as PtAssignment).value as PtFunctionCall).args[0] as PtBinaryExpression).left as PtBinaryExpression
        add2expr3.operator shouldBe "+"

        ((sub1[1] as PtAugmentedAssign).value as PtNumber).number shouldBe 10.0
        (((sub1[2] as PtAssignment).value as PtBinaryExpression).right as PtNumber).number shouldBe 10.0
        val sub1peek = (sub1[3] as PtAssignment).value as PtFunctionCall
        sub1peek.builtin shouldBe true
        ((sub1peek.args[0] as PtBinaryExpression).right as PtNumber).number shouldBe 10.0

        val sub2expr2 = ((sub2[2] as PtAssignment).value as PtBinaryExpression)
        sub2expr2.operator shouldBe "-"
        val sub2expr3 = ((sub2[3] as PtAssignment).value as PtFunctionCall)
        sub2expr3.builtin shouldBe true
    }

    test("pointer arithmetic (long size ptr)") {
        val src="""
main {
    sub start() {
        ^^uword @shared ptr

        add1()
        add2()
        sub1()
        sub2()

        sub add1() {
            ptr += 5
            long r0 = ptr + 5
            cx16.r0 = peekw(ptr + 5)
        }

        sub add2() {
            ptr += cx16.r0L
            long r0 = ptr + cx16.r0L
            cx16.r0 = peekw(ptr + cx16.r0L)
        }

        sub sub1() {
            ptr -= 5
            long r0 = ptr - 5
            cx16.r0 = peekw(ptr - 5)
        }

        sub sub2() {
            ptr -= cx16.r0L
            long r0 = ptr - cx16.r0L
            cx16.r0 = peekw(ptr - cx16.r0L)
        }
    }
}"""

        val result = compileText(VMTarget(), true, src, outputDir)!!
        val st = result.codegenAst!!.allBlocks().first { it.name=="main" }.children
        st.size shouldBe 5
        val add1 = (st[1] as PtSub).children
        val add2 = (st[2] as PtSub).children
        val sub1 = (st[3] as PtSub).children
        val sub2 = (st[4] as PtSub).children
        add1.size shouldBe 6
        add2.size shouldBe 6
        sub1.size shouldBe 6
        sub2.size shouldBe 6

        ((add1[2] as PtAugmentedAssign).value as PtNumber).number shouldBe 10.0
        val add1assign = (add1[3] as PtAssignment).value
        val add1bin = (add1assign as? PtBinaryExpression)
            ?: ((add1assign as PtTypeCast).value as PtBinaryExpression)
        add1bin.right shouldBe instanceOf<PtNumber>()
        (add1bin.right as PtNumber).number shouldBe 10.0
        val add1peek = (add1[4] as PtAssignment).value as PtFunctionCall
        add1peek.builtin shouldBe true
        val add1peekArg = (add1peek.args[0] as? PtBinaryExpression)
            ?: ((add1peek.args[0] as PtTypeCast).value as PtBinaryExpression)
        (add1peekArg.right as PtNumber).number shouldBe 10.0

        val add2expr1 = (add2[2] as PtAugmentedAssign).value as PtBinaryExpression
        add2expr1.operator shouldBe "<<"
        (add2expr1.right as PtNumber).number shouldBe 1.0
        val add2val3 = (add2[3] as PtAssignment).value
        val add2expr2bin = (add2val3 as? PtBinaryExpression)
            ?: ((add2val3 as PtTypeCast).value as PtBinaryExpression)
        val add2expr2 = add2expr2bin.left as PtBinaryExpression
        add2expr2.operator shouldBe "<<"
        (add2expr2.right as PtNumber).number shouldBe 1.0
        val add2expr3arg = ((add2[4] as PtAssignment).value as PtFunctionCall).args[0]
        val add2expr3bin = (add2expr3arg as? PtBinaryExpression)
            ?: ((add2expr3arg as PtTypeCast).value as PtBinaryExpression)
        val add2expr3 = add2expr3bin.left as PtBinaryExpression
        add2expr3.operator shouldBe "<<"
        (add2expr3.right as PtNumber).number shouldBe 1.0

        ((sub1[2] as PtAugmentedAssign).value as PtNumber).number shouldBe 10.0
        val sub1assign = (sub1[3] as PtAssignment).value
        val sub1bin = (sub1assign as? PtBinaryExpression)
            ?: ((sub1assign as PtTypeCast).value as PtBinaryExpression)
        sub1bin.right shouldBe instanceOf<PtNumber>()
        (sub1bin.right as PtNumber).number shouldBe 10.0
        val sub1peek = (sub1[4] as PtAssignment).value as PtFunctionCall
        sub1peek.builtin shouldBe true
        val sub1peekArg = (sub1peek.args[0] as? PtBinaryExpression)
            ?: ((sub1peek.args[0] as PtTypeCast).value as PtBinaryExpression)
        (sub1peekArg.right as PtNumber).number shouldBe 10.0

        val sub2expr1 = (sub2[2] as PtAugmentedAssign).value as PtBinaryExpression
        sub2expr1.operator shouldBe "<<"
        (sub2expr1.right as PtNumber).number shouldBe 1.0
        val sub2val3 = (sub2[3] as PtAssignment).value
        val sub2expr2bin = (sub2val3 as? PtBinaryExpression)
            ?: ((sub2val3 as PtTypeCast).value as PtBinaryExpression)
        val sub2expr2 = sub2expr2bin.right as PtBinaryExpression
        sub2expr2.operator shouldBe "<<"
        (sub2expr2.right as PtNumber).number shouldBe 1.0
        val sub2arg4 = ((sub2[4] as PtAssignment).value as PtFunctionCall).args[0]
        val sub2expr3bin = (sub2arg4 as? PtBinaryExpression)
            ?: ((sub2arg4 as PtTypeCast).value as PtBinaryExpression)
        val sub2expr3 = sub2expr3bin.right as PtBinaryExpression
        sub2expr3.operator shouldBe "<<"
        (sub2expr3.right as PtNumber).number shouldBe 1.0
    }

    test("odd pointer arithmetic") {
        val src="""
main{

    sub start() {
        ^^ubyte @shared ptr = 2000
        cx16.r0L = (cx16.r1 - ptr) as ubyte
        cx16.r1L = (cx16.r1 - (ptr as uword)) as ubyte
        void findstr1("asdf")
        void findstr2("asdf")
    }

    sub findstr1(str haystack) -> ubyte {
        return (cx16.r3-haystack) as ubyte
    }
    sub findstr2(str haystack) -> ubyte {
        return (cx16.r3-(haystack as uword)) as ubyte
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors=errors, writeAssembly = false) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain("6:31: unclear pointer arithmetic in expression")
        errors.errors[1] shouldContain("13:25: unclear pointer arithmetic in expression")
    }

    test("uword struct field array indexing") {
        val src="""
main {
    sub start() {
        struct List {
            uword s
            uword n
        }
        ^^List  l = ^^List : []
        l.s[2] = 42
        l.s[300] = 42
        l.n[2] = 99
        l.n[300] = 99
        l.s[cx16.r0L] = 42
        l.n[cx16.r0L] = 99
        l.s[cx16.r0L+2] = 42
        l.n[cx16.r0L+2] = 99
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("array indexing on non pointer fields give correct error messages") {
        val src="""
main {
    struct List {
        bool s
        ubyte n
        uword ptr
    }
    sub start() {
        ^^List @shared l1 = ^^List : []
        bool ss = l1.s[1]
        ubyte ub = l1.n[1]
        uword uw = l1.ptr[1]        
        l1.s[1] = 4444
        l1.n[1] = true
        l1.ptr[1] = 4444
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors=errors) shouldBe null
        errors.errors.size shouldBe 8
        errors.errors[0] shouldContain "invalid assignment value"
        errors.errors[1] shouldContain "cannot array index"
        errors.errors[2] shouldContain "invalid assignment value"
        errors.errors[3] shouldContain "cannot array index"
        errors.errors[4] shouldContain "cannot array index"
        errors.errors[5] shouldContain "cannot array index"
        errors.errors[6] shouldContain "out of range"
        errors.errors[7] shouldContain "cannot assign word to byte"
    }

    test("dereferences of ptr variables mark those as used in the callgraph") {
        val src="""
main {
    struct List {
        ^^uword s
        ubyte n
        ^^List next
    }
    sub start() {
        ^^List l1 = ^^List : []  
        ^^List l2 = ^^List : []  
        l1.s[2] = 1
        l2.n=10
        
        ^^List l3 = ^^List : []
        cx16.r0L = l3.next.n        
    }
}"""

        val result = compileText(VMTarget(), true, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 10
        (st[0] as VarDecl).name shouldBe "l1"
        (st[2] as VarDecl).name shouldBe "l2"
        st[4] shouldBe instanceOf<Assignment>()
        st[5] shouldBe instanceOf<Assignment>()
        (st[6] as VarDecl).name shouldBe "l3"
        st[8] shouldBe instanceOf<Assignment>()
    }

    test("indexing pointers to structs") {
        val src="""
%import floats

main{
    struct Country {
        str name
        float population        ; millions
        uword area              ; 1000 km^2
        ubyte code
    }

    ^^Country[10] countries        ; won't be fully filled
    ubyte num_countries

    sub start() {

        thing(countries[0] as uword)
        thing(countries[1] as uword)

        ^^Country @shared fp = 9999
        countries[0] = fp
        countries[1] = fp

        thing(countries[0] as uword)
        thing(countries[1] as uword)

        countries[0] = ^^Country : ["Indonesia", 285.72, 1904, 44]
        countries[1] = ^^Country : ["Congo", 112.83, 2344, 55]

        thing(countries[0] as uword)
        thing(countries[1] as uword)

        float fl
        thing(countries[0].name as uword)
        thing(countries[0].area)
        thingb(countries[0].code)
        fl = countries[0].population
        thing(countries[1].name as uword)
        thing(countries[1].area)
        thingb(countries[1].code)
        fl = countries[1].population
    }
    
    sub thing(uword a) {
        a++
    }

    sub thingb(ubyte a) {
        a++
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
    }

    test("global and local pointer vars") {
        val src="""
main {
    ^^uword g_wptr

    sub start() {
        ^^uword l_wptr

        pointer @shared p0 = g_wptr
        cx16.r1 = g_wptr^^
        pointer @shared p2 = l_wptr
        cx16.r1 = l_wptr^^
    }
}"""
        compileText(VMTarget(), true, src, outputDir) shouldNotBe null
        compileText(C64Target(), true, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), true, src, outputDir) shouldNotBe null
    }

    test("global struct var deref type") {
        val src="""
main {
    struct State {
        uword c
        ^^uword ptr
    }

    ^^State matchstate

    sub start() {
        pointer @shared p0 = matchstate.ptr
        cx16.r1 = matchstate.ptr^^
        cx16.r2 = matchstate^^.ptr^^        ; equivalent to previous
        cx16.r3 = matchstate.c
    }
}"""

        compileText(VMTarget(), true, src, outputDir) shouldNotBe null
        compileText(C64Target(), true, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), true, src, outputDir) shouldNotBe null
    }

    test("local struct var deref type") {
        val src="""
main {
    struct State {
        uword c
        ^^uword ptr
    }

    sub start() {
        ^^State matchstate
        pointer @shared p0 = matchstate.ptr
        cx16.r1 = matchstate.ptr^^
        cx16.r2 = matchstate^^.ptr^^        ; equivalent to previous
        cx16.r3 = matchstate.c
    }
}"""

        compileText(VMTarget(), true, src, outputDir) shouldNotBe null
        compileText(C64Target(), true, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), true, src, outputDir) shouldNotBe null
    }

    test("assigning pointer dereferences via memcopy") {
        val src="""
%import floats

main {
    sub start() {
        struct List {
            bool b
            word w
            float f
            ^^List next
        }

        struct Foo {
            byte bb
        }

        ^^List @shared l1 = 2000
        ^^List @shared l2 = 3000
        ^^Foo @shared f1 = 4000

        l1^^ = l2^^     ; memcpy1
        l1[3] = l2^^    ; memcpy2
        l1[3]^^ = l2^^    ; memcpy3
        l1[cx16.r0] = l2^^    ; memcpy4
        l1[cx16.r0]^^ = l2^^    ; memcpy5
             
       l2^^ = l1[2]     ;memcpy6
       l2^^ = l1[2]^^   ;memcpy7
       l2^^ = l1[cx16.r0L]      ;memcpy8
       l2^^ = l1[cx16.r0L]^^   ;memcpy9

        ; TODO add more supported syntax here when they're implemented in the future
    }
}"""

        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        val result = compileText(VMTarget(), false, src, outputDir)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 18
        val memcpy1 = st[8] as FunctionCallStatement
        val memcpy2 = st[9] as FunctionCallStatement
        val memcpy3 = st[10] as FunctionCallStatement
        val memcpy4 = st[11] as FunctionCallStatement
        val memcpy5 = st[12] as FunctionCallStatement
        val memcpy6 = st[13] as FunctionCallStatement
        val memcpy7 = st[14] as FunctionCallStatement
        val memcpy8 = st[15] as FunctionCallStatement
        val memcpy9 = st[16] as FunctionCallStatement

        memcpy1.target.nameInSource shouldBe listOf("sys", "memcopy")
        (memcpy1.args[0] as IdentifierReference).nameInSource shouldBe listOf("l2")
        (memcpy1.args[1] as IdentifierReference).nameInSource shouldBe listOf("l1")
        (memcpy1.args[2] as NumericLiteral).number shouldBe 15.0  // sizeof(List)

        memcpy2.target.nameInSource shouldBe listOf("sys", "memcopy")
        (memcpy2.args[0] as IdentifierReference).nameInSource shouldBe listOf("l2")
        val memcpy2value = memcpy2.args[1] as BinaryExpression
        memcpy2value.operator shouldBe "+"
        (memcpy2value.left as IdentifierReference).nameInSource shouldBe listOf("l1")
        (memcpy2value.right as NumericLiteral).number shouldBe 3.0    // just rely on pointer arithmetic later
        (memcpy2.args[2] as NumericLiteral).number shouldBe 15.0  // sizeof(List)

        (memcpy3.target isSameAs memcpy2.target) shouldBe true
        memcpy3.args.zip(memcpy2.args).all { it.first isSameAs it.second} shouldBe true

        (memcpy5.target isSameAs memcpy4.target) shouldBe true
        memcpy5.args.zip(memcpy4.args).all { it.first isSameAs it.second} shouldBe true

        (memcpy7.target isSameAs memcpy6.target) shouldBe true
        memcpy7.args.zip(memcpy6.args).all { it.first isSameAs it.second} shouldBe true

        (memcpy9.target isSameAs memcpy8.target) shouldBe true
        memcpy9.args.zip(memcpy8.args).all { it.first isSameAs it.second} shouldBe true
    }

    test("assigning pointer dereferences should be same type") {
        val src="""
%import floats

main {
    sub start() {
        struct List {
            bool b
            word w
            float f
            ^^List next
        }

        struct Foo {
            byte bb
        }

        ^^List l1 = 2000
        ^^List l2 = 3000
        ^^Foo f1 = 4000
        ^^bool bptr = 5000

        l1^^ = f1^^
        l1^^ = bptr^^
        l1^^ = 4242
    }
}"""

        val errors=ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors=errors)
        errors.errors.size shouldBe 4
        errors.errors[0] shouldContain "struct instance by value"
        errors.errors[1] shouldContain "doesn't match"
        errors.errors[2] shouldContain "assigning this value to struct instance not supported"
        errors.errors[3] shouldContain "assigning this value to struct instance not supported"
    }

    test("assigning struct instances") {
        val src="""
main {
    sub start() {
        struct List {
            bool b
            uword value
            float fv
        }   ; sizeof = 11

        ^^List lp1 = 10000
        ^^List lp2 = 20000

        lp2^^ = lp1^^           ; memcopy(lp1, lp2, 11)
        lp2[2] = lp1^^          ; memcopy(lp1, lp2 + 22, 11)
        lp2[2]^^ = lp1^^        ; memcopy(lp1, lp2 + 22, 11)  (same as above)
        lp2^^ = lp1[2]         ; memcopy(lp1 + 22, lp2, 11)
        lp2^^ = lp1[2]^^       ; memcopy(lp1 + 22, lp2, 11)  (same as above)
        ;;; lp2[3] = lp1[2]        ; memcopy(lp1 + 22, lp2 + 33, 11)  TODO fix astchecker to allow this case
    }
}"""
        val errors = ErrorReporterForTests()
        val result = compileText(VMTarget(), false, src, outputDir, errors=errors)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 11
        val memcopy1 = st[5] as FunctionCallStatement
        val memcopy2 = st[6] as FunctionCallStatement
        val memcopy3 = st[7] as FunctionCallStatement
        val memcopy4 = st[8] as FunctionCallStatement
        val memcopy5 = st[9] as FunctionCallStatement
        memcopy1.target.nameInSource shouldBe listOf("sys", "memcopy")
        memcopy2.target.nameInSource shouldBe listOf("sys", "memcopy")
        memcopy3.target.nameInSource shouldBe listOf("sys", "memcopy")
        memcopy4.target.nameInSource shouldBe listOf("sys", "memcopy")
        memcopy5.target.nameInSource shouldBe listOf("sys", "memcopy")
    }

    test("a.b.c[i]^^.value as expression where pointer is struct") {
        val src="""
main {
    sub start() {
        cx16.r0 = other.foo.listarray[2].value
        cx16.r1 = other.foo.listarray[3]^^.value
        other.foo()
    }
}

other {
    sub foo() {
        struct List {
            bool b
            uword value
        }

        ^^List[10] listarray
        cx16.r0 = listarray[2].value
        cx16.r1 = listarray[3]^^.value
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("a.b.c[i]^^ as expression where pointer is primitive type") {
        val src="""
%import floats

main {
    sub start() {
        float @shared f2 = other.foo.fptrarray[3]^^
        cx16.r1s = other.foo.wptrarray[3]^^
        cx16.r2L = other.foo.ptrarray[3]^^
        cx16.r3bL = other.foo.bptrarray[3]^^
        other.foo()
    }
}

other {
    sub foo() {
        ^^word[10] wptrarray
        ^^float[10] fptrarray
        ^^ubyte[10] ptrarray
        ^^bool[10] bptrarray
        float @shared f1 = fptrarray[3]^^
        cx16.r1s = wptrarray[3]^^
        cx16.r2L = ptrarray[3]^^
        cx16.r3bL = bptrarray[3]^^
    }
}
"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("support for assigning to indexed pointers") {
        val src="""
main {

    sub start() {
        sprptr[2]^^.y = 99
        pokew(sprptr as uword + (sizeof(Sprite) as uword)*2 + offsetof(Sprite.y), 99)
        sprptr[cx16.r0L]^^.y = 99
        pokew(sprptr as uword + (sizeof(Sprite) as uword)*cx16.r0L + offsetof(Sprite.y), 99)

        sprites[2]^^.y = 99
        pokew(sprites[2] as uword + offsetof(Sprite.y), 99)
        sprites[cx16.r0L]^^.y = 99
        pokew(sprites[cx16.r0L] as uword + offsetof(Sprite.y), 99)
    }

    struct Sprite {
        ubyte x
        uword y
    }

    ^^Sprite[4] @shared sprites
    ^^Sprite @shared sprptr
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
    }

    test("array indexed assignment without explicit dereference after struct pointer") {
        val src="""
main {

    sub start() {
        struct Node {
            ^^uword s
        }

        ^^Node l1

        l1.s[0] = 4242
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("array indexed assignment with explicit dereference before index writes correct memory on VM") {
        val src=$$"""
%zeropage basicsafe
main {
    struct Node {
        ^^uword s
    }

    sub start() {
        uword[4] backing
        ^^Node l1 = memory("node", 8, 0)
        l1.s = &backing
        l1^^.s[0] = 4242
        l1^^.s[1] = 1111
        uword a = l1^^.s[0]
        uword b = l1^^.s[1]

        ; verify the writes landed, independent of struct layout details
        if a != 4242 { sys.exit(7) }
        if b != 1111 { sys.exit(8) }
        if backing[0] != 4242 { sys.exit(9) }
        if backing[1] != 1111 { sys.exit(10) }

        ; success marker (exit status is not observable through VmRunner)
        pokew($4400, $c0ba)
        sys.exit(0)
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir)!!
        val virtfile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        VmRunner().runAndTestProgram(virtfile.readText(), true) { vm ->
            vm.memory.getUW(0x4400u).toInt() shouldBe 0xc0ba      // all in-program checks passed
        }
    }

    test("explicit dereference with indexed base pointer and array fields writes correct memory on VM") {
        val src=$$"""
%zeropage basicsafe
main {
    struct Node {
        ^^uword s
        uword[4] vals
    }

    sub start() {
        uword[4] backing
        ^^Node l1 = memory("node", 16, 0)
        ^^Node arena = memory("arena", 32, 0)
        ; set the s fields via raw poke (avoids implicit indexed-base writes)
        pokel(l1, &backing)
        pokel(arena, &backing)
        pokel(arena + 1, &backing)

        ; array-typed field through explicit deref
        l1^^.vals[0] = 100
        l1^^.vals[3] = 400
        ; indexed base pointer
        arena[1]^^.s[2] = 5555
        ; plain explicit form plus augassign plus reads
        l1^^.s[0] = 10
        l1^^.s[0] += 5
        uword a = l1^^.s[0]
        uword b = l1^^.vals[3]
        uword c = arena[1]^^.s[2]

        ; verify the writes landed, independent of struct layout details
        if a != 15 { sys.exit(7) }
        if b != 400 { sys.exit(8) }
        if c != 5555 { sys.exit(9) }
        if backing[0] != 15 { sys.exit(10) }
        if backing[2] != 5555 { sys.exit(11) }

        ; success marker (exit status is not observable through VmRunner)
        pokew($4400, $c0ba)
        sys.exit(0)
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir)!!
        val virtfile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        VmRunner().runAndTestProgram(virtfile.readText(), true) { vm ->
            vm.memory.getUW(0x4400u).toInt() shouldBe 0xc0ba      // all in-program checks passed
        }
    }

    test("explicit dereference through pointer array with indexed field writes correct memory on VM") {
        val src=$$"""
%zeropage basicsafe
main {
    struct Node {
        ^^uword s
    }

    sub start() {
        uword[4] backing
        ^^Node n0 = memory("n0", 8, 0)
        n0.s = &backing
        ^^Node[4] parr
        parr[0] = n0
        parr[0]^^.s[1] = 7777
        uword v = parr[0]^^.s[1]

        ; verify the writes landed, independent of struct layout details
        if v != 7777 { sys.exit(7) }
        if backing[1] != 7777 { sys.exit(8) }

        ; success marker (exit status is not observable through VmRunner)
        pokew($4400, $c0ba)
        sys.exit(0)
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir)!!
        val virtfile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        VmRunner().runAndTestProgram(virtfile.readText(), true) { vm ->
            vm.memory.getUW(0x4400u).toInt() shouldBe 0xc0ba      // all in-program checks passed
        }
    }

    test("parenthesized indexed dereference base works as expression and assignment target on VM") {
        val src=$$"""
%zeropage basicsafe
main {
    struct Node {
        ^^uword q
        uword[4] vals
        uword x
    }

    sub start() {
        uword[4] backing
        uword[4] backing2
        ^^Node arena = memory("arena", 64, 0)
        arena.q = &backing
        arena[1].q = &backing2
        arena[1]^^.vals[1] = 999
        arena[1]^^.q[2] = 333

        uword a = (arena[1]^^).vals[1]
        (arena[1]^^).x = 5
        (arena[1]^^).x += 7
        uword b = (arena[1]^^).x
        uword c = (arena[1]^^).q[2]
        ^^uword qp = (arena[1]^^).q^^
        uword d = qp[2]

        ; verify the writes landed, independent of struct layout details
        if a != 999 { sys.exit(7) }
        if b != 12 { sys.exit(8) }
        if c != 333 { sys.exit(9) }
        if d != 333 { sys.exit(10) }

        ; success marker (exit status is not observable through VmRunner)
        pokew($4400, $c0ba)
        sys.exit(0)
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir)!!
        val virtfile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        VmRunner().runAndTestProgram(virtfile.readText(), true) { vm ->
            vm.memory.getUW(0x4400u).toInt() shouldBe 0xc0ba      // all in-program checks passed
        }
    }

    test("implicit indexed-base field write stores to correct address on VM") {
        val src=$$"""
%zeropage basicsafe
main {
    struct Node {
        ^^uword s
        uword[4] vals
    }

    sub start() {
        uword[4] backing
        uword[4] backing2
        ^^Node arena = memory("arena", 32, 0)
        arena.s = &backing
        arena[1].s = &backing2
        arena[1]^^.s[0] = 5555
        arena[1]^^.vals[1] = 777
        uword a = arena[1]^^.s[0]
        uword b = arena[1]^^.vals[1]

        ; verify the writes landed, independent of struct layout details
        if a != 5555 { sys.exit(7) }
        if b != 777 { sys.exit(8) }
        if backing2[0] != 5555 { sys.exit(9) }

        ; success marker (exit status is not observable through VmRunner)
        pokew($4400, $c0ba)
        sys.exit(0)
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir)!!
        val virtfile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        VmRunner().runAndTestProgram(virtfile.readText(), true) { vm ->
            vm.memory.getUW(0x4400u).toInt() shouldBe 0xc0ba      // all in-program checks passed
        }
    }

    test("explicit dereference read works in arbitrary expressions on VM") {
        val src=$$"""
main {
    struct Node {
        ^^uword s
        uword[4] vals
    }

    sub start() {
        uword[4] backing
        ^^Node n0 = memory("n0", 8, 0)
        n0.s = &backing
        n0^^.s[0] = 1111
        n0^^.s[1] = 2222
        n0^^.vals[2] = 3333

        ; reads inside if conditions, arithmetic, and as function arguments
        if n0^^.s[0] != 1111 { sys.exit(1) }
        uword sum = n0^^.s[0] + n0^^.s[1]
        if sum != 3333 { sys.exit(2) }
        if n0^^.s[1] - 2000 != 222 { sys.exit(3) }
        if n0^^.vals[2] != 3333 { sys.exit(4) }
        cx16.r0 = n0^^.s[0]

        ; success marker
        pokew($4400, $c0ba)
        sys.exit(0)
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir)!!
        val virtfile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        VmRunner().runAndTestProgram(virtfile.readText(), true) { vm ->
            vm.memory.getUW(0x4400u).toInt() shouldBe 0xc0ba      // all in-program checks passed
        }
    }

    test("explicit dereference read works in arbitrary expressions on cx16") {
        val src=$$"""
%option no_sysinit
%launcher none
%address $1000
main {
    &ubyte poweroff = $f203
    &ubyte marker = $02

    struct Node {
        ^^uword s
    }

    sub start() {
        uword[4] backing
        ^^Node n0 = memory("n0", 8, 0)
        n0.s = &backing
        n0^^.s[0] = 1111
        n0^^.s[1] = 2222

        marker = 1
        if n0^^.s[0] == 1111 {
            marker = 2
            if n0^^.s[0] + n0^^.s[1] == 3333 {
                marker = 3
                if n0^^.s[1] - 2000 == 222 {
                    marker = $c0
                }
            }
        }

        poweroff = 1
    }
}"""
        val result = compileText(Cx16Target(), false, src, outputDir)!!
        val machine = result.simulate()
        machine.assertMemory(0x02, 0xc0)
    }

    test("indexing a scalar struct field through explicit dereference gives error") {
        val src="""
main {
    struct Node {
        ^^uword s
        uword count
    }
    sub start() {
        ^^Node l1
        l1^^.count[0] = 1
        l1^^.nosuch[0] = 2
    }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, src, outputDir, errors = errors, writeAssembly = false) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "9:9: cannot index field 'count' of struct 'Node', it is not a pointer or array"
        errors.errors[1] shouldContain "10:9: no such field 'nosuch' in struct 'Node'"
    }

    test("a.b.c[i].value = X where pointer is struct compiles") {
        val src="""
main {
    sub start() {
        other.foo.listarray[2].value = cx16.r0
        other.foo()
    }
}

other {
    sub foo() {
        struct List {
            bool b
            uword value
        }

        ^^List[10] listarray
        listarray[2].value = cx16.r0
    }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, src, outputDir, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("mix of pointer dereference patterns in same program") {
        val src = """
main {
    sub start() {
        struct Node { ubyte value }
        ^^Node[10] nodes
        ; Array-indexed pointer dereference with explicit ^^
        nodes[0]^^.value = 100
        nodes[1]^^.value = 200
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("a.b.c[i]^^ as assignment target where pointer is primitive type") {
        val src="""
%import floats

main {
    sub start() {
        float @shared f2
        other.foo.fptrarray[3]^^ = f2
        other.foo.wptrarray[3]^^ = cx16.r1s
        other.foo.ptrarray[3]^^ = cx16.r2L
        other.foo.bptrarray[3]^^ = cx16.r3bL
        other.foo()
    }
}

other {
    sub foo() {
        ^^word[10] wptrarray
        ^^float[10] fptrarray
        ^^ubyte[10] ptrarray
        ^^bool[10] bptrarray
        float @shared f1
        fptrarray[3]^^ = f1
        wptrarray[3]^^ = cx16.r1s
        ptrarray[3]^^ = cx16.r2L
        bptrarray[3]^^ = cx16.r3bL
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("passing arrays to subroutines via typed pointer parameters") {
        val src="""
%import floats

main {
    struct Node {
        bool bb
        float f
        word w
        ^^Node next
    }

    sub start() {
        ^^Node[5] node_array
        node_array [0] = node_array[1] = node_array[2] = node_array[3] = node_array[4] = 7777
        bool[5] bool_array = [true, true, true, false, false]
        word[5] @nosplit word_array = [-1111,-2222,3333,4444,5555]          ; has to be nosplit
        float[5] float_array = [111.111,222.222,333.333,444.444,555.555]

        modifyb(bool_array, 2)
        modifyw(word_array, 2)
        modifyf(float_array, 2)
    }

    sub modifyb(^^bool array, ubyte index) {
        array[index] = false
    }

    sub modifyw(^^word array, ubyte index) {
        array[index] = 9999
    }

    sub modifyf(^^float array, ubyte index) {
        array[index] = 9999.999
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("array of pointers as subroutine param are all passed as ^^ubyte because of split word arrays") {
        val src="""
%import floats

main {

    sub start() {
        ^^ubyte[4] array1
        ^^byte[4] array2
        ^^bool[4] array3
        ^^word[4] array4
        ^^uword[4] array5
        ^^float[4] array6
        ^^long[4] array7

        ok(array1)
        ok(array2)
        ok(array3)
        ok(array4)
        ok(array5)
        ok(array6)
        ok(array7)
    }

    sub ok(^^ubyte ptr) {
        pointer @shared p0 = ptr
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("str replaced by ^^ubyte in subroutine args and return type") {
        val src="""
main {

    sub start() {
        void test("hello")
    }

    sub test(str argument) -> str {
        argument++
        return "bye"
    }
}"""
        val vmprg = compileText(VMTarget(), false, src, outputDir)!!
        val vmtest = vmprg.codegenAst!!.allBlocks().first { it.name == "main" }.children[1] as PtSub
        vmtest.signature.returns.single() shouldBe DataType.pointer(BaseDataType.UBYTE)
        (vmtest.signature.children.single() as PtSubroutineParameter).type shouldBe DataType.pointer(BaseDataType.UBYTE)
        val vminc = vmtest.children[2] as PtAugmentedAssign
        vminc.operator shouldBe "+="
        vminc.target.identifier!!.name shouldBe "main.test.argument"
        vminc.target.identifier!!.type shouldBe DataType.pointer(BaseDataType.UBYTE)
        (vminc.value as PtNumber).number shouldBe 1.0

        val c64prg = compileText(C64Target(), false, src, outputDir)!!
        val c64test = c64prg.codegenAst!!.allBlocks().first { it.name == "p8b_main" }.children[1] as PtSub
        c64test.signature.returns.single() shouldBe DataType.pointer(BaseDataType.UBYTE)
        (c64test.signature.children.single() as PtSubroutineParameter).type shouldBe DataType.pointer(BaseDataType.UBYTE)
        val c64inc = c64test.children[2] as PtAugmentedAssign
        c64inc.operator shouldBe "+="
        c64inc.target.identifier!!.name shouldBe "p8b_main.p8s_test.p8v_argument"
        c64inc.target.identifier!!.type shouldBe DataType.pointer(BaseDataType.UBYTE)
        (c64inc.value as PtNumber).number shouldBe 1.0
    }

    test("hoist variable decl and initializer correctly in case of pointer type variable as well") {
        val src="""
main {

    sub start() {
        stuff()
        if true {
            stuff()
            ^^bool @shared successor = find_successor()     ; testcase here
        }
        stuff()

        sub find_successor() -> uword {
            stuff()
            cx16.r0++
            return 0
        }
    }
    
    sub stuff() {
    }
}"""
        val result = compileText(C64Target(), false, src, outputDir, writeAssembly=true)!!
        val startSub = result.codegenAst!!.children
            .filterIsInstance<PtBlock>()
            .flatMap { it.children.filterIsInstance<PtSub>() }
            .single { it.name.endsWith("start") }
        val st = startSub.children.drop(1)  // skip signature
        st.size shouldBe 6
        st[0] shouldBe instanceOf<PtVariable>()
        (st[1] as PtFunctionCall).name shouldContain "stuff"
        st[2] shouldBe instanceOf<PtIfElse>()
        (st[3] as PtFunctionCall).name shouldContain "stuff"
        st[4] shouldBe instanceOf<PtReturn>()
        st[5] shouldBe instanceOf<PtSub>()
    }

    test("initialize struct with string fields") {
        val src="""
main {
    struct Node {
        str question
        str animal
    }

    sub start() {
        ^^Node n = ^^Node : ["question string", "animal name string"]
        ^^ubyte @shared q = n.question
        ^^ubyte @shared a = n.animal
    }
}"""

        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("struct initializers in array") {
        val src="""
%option enable_floats
main {
    struct Node {
        ubyte id
        str name
        uword array
        bool flag
        float speed
    }

    sub start() {
        ^^Node[] @shared nodes = [
            ^^Node:[1,"one", 1000, true, 1.111 ],
            ^^Node:[2,"two", 2000, false, 2.222 ],
            ^^Node:[3,"three", 3000, true, 3.333 ],
            ^^Node:[],
            ^^Node:[],
            ^^Node:[],
        ]
    }
}"""
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
    }

    test("inline struct array initializers do not emit redundant instances") {
        val src="""
main {
    struct Command {
        pointer name
        ubyte parms
        ubyte handler
    }

    sub start() {
        Command[] commands = [
            ["arc", 2, 1],
            ["back", 1, 2]
        ]
        ^^Command x = ["second", 2, 1]
        x.parms++
        ^^Command cmd = &commands[1]
        cmd.parms++
    }
}"""
        val result = compileText(Cx16Target(), false, src, outputDir)!!
        val asm = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm").readText()
        val lines = asm.lines().map { it.trim() }
        val instances = lines.dropWhile { !it.startsWith("prog8_struct_instances ") }
            .drop(1)
            .takeWhile { it != ".endblock" }
            .filter { ".dstruct" in it }

        instances.size shouldBe 1
        instances.single() shouldContain "string_3,2,1"
    }

    test("type error for invalid field initializer") {
        val src="""
main {
    struct Enemy {
        ubyte xpos, ypos
        uword health
        bool elite
    }

    sub start() {
        ^^Enemy @shared e1 = ^^Enemy: []
        ^^Enemy @shared e2 = ^^Enemy: [1,2,3,true]
        ^^Enemy @shared e3 = ^^Enemy: [1,2,3,4]      
        ^^Enemy @shared e4 = ^^Enemy: [1,2,3,4.444]  
        
        e3.elite = 99
        e4.elite = 3.444
    }
}"""

        val errors=ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors=errors) shouldBe null
        errors.errors.size shouldBe 4
        errors.errors[0] shouldContain "value #4 has incompatible type"
        errors.errors[1] shouldContain "value #4 has incompatible type"
        errors.errors[2] shouldContain "doesn't match target type"
        errors.errors[3] shouldContain "doesn't match target type"
    }

    test("long and short form struct initializers") {
        val src="""
%option enable_floats

main {
    struct Node {
        ubyte id
        str name
        uword array
        bool flag
        float perc
    }

    sub start() {
        ^^Node[] @shared nodeswithtype = [
            ^^Node: [1,"one", 1000, true, 1.111],
            ^^Node: [],
        ]

        ^^Node[] @shared nodeswithout = [
            [2,"two", 2000, false, 2.222],
            [],
        ]

        ^^Node @shared nptrwithtype = ^^Node : [1, "one", 1000, false, 3.333]
        ^^Node @shared nptrwithouttype = [1, "one", 1000, false, 3.333]
    }
}"""
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
    }

    test("type error for wrong type in pointer array and assignment") {
        val src="""
main {
    struct Node {
        ubyte id
    }
    struct Foobar {
        bool thing
    }

    sub start() {
        ^^Node[] onlynodes = [
            ^^Node: [],
            ^^Foobar: []
        ]
        
        uword multipleok = [
            ^^Node: [],
            ^^Foobar: []
        ]        
        
        ^^Node node = ^^Foobar: []
    }
}"""
        val errors=ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, errors=errors) shouldBe null
        errors.errors.size shouldBe 6
        errors.errors[0] shouldContain "11:30: initialization value for pointer array"
        errors.errors[1] shouldContain "11:30: undefined array type"        // a bit redundant but can't be helped
        errors.errors[2] shouldContain "13:13: struct initializer element has invalid type"
        errors.errors[3] shouldContain "16:28: invalid assignment value"
        errors.errors[4] shouldContain "16:28: undefined array type"
        errors.errors[5] shouldContain "21:23: cannot assign different pointer type"
    }

    test("local and global struct pointer qualified name lookups") {
        val src="""
main {
    struct Node {
        str question
        str animal
        ^^Node negative
        ^^Node positive
    }

    ^^Node @shared first

    sub start() {
        pointer @shared p1 = first
        pointer @shared p2 = first.negative
        pointer @shared p3 = first^^.negative
        pointer @shared p4 = first.negative.animal
        pointer @shared p5 = first^^.negative^^.animal

        pointer @shared p6 = db.first
        pointer @shared p7 = db.first.negative

        pointer @shared p8 = db.first^^.negative
        pointer @shared p9 = db.first.negative.animal
        pointer @shared p10 = db.first^^.negative^^.animal

        db.first.negative.animal = 0
        db.first.negative = 0
        db.first = 0

        func(db.first as uword)
        func(db.first.negative as uword)
        func(db.first.negative.animal as uword)
    }

    sub func(uword arg) {
        cx16.r0 = arg
    }
}

db {
    struct Node {
        str question
        str animal
        ^^Node negative
        ^^Node positive
    }

    ^^Node @shared first
}"""

        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("str can be used without explicit cast where ^^ubyte is expected") {
        val src="""
main {
    sub start() {
        str name = "pjotr"
        ^^ubyte @shared ptr = name
        ptr = "hello"
        func(name)
        func("bye")
    }

    sub func(^^ubyte arg) {
        cx16.r0++
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 7
        (st[2] as Assignment).value shouldBe instanceOf<AddressOf>()
        (st[3] as Assignment).value shouldBe instanceOf<AddressOf>()
        (st[4] as FunctionCallStatement).args.single() shouldBe instanceOf<AddressOf>()
        (st[5] as FunctionCallStatement).args.single() shouldBe instanceOf<AddressOf>()
    }

    test("initializing arrays of pointers") {
        val src="""
%import floats

main {

    sub start() {
        ^^ubyte[4] array1 = [1000, 1100, 1200, 1300]
        ^^byte[4] array2 = [1000, 1100, 1200, 1300]
        ^^bool[4] array3 = [1000, 1100, 1200, 1300]
        ^^word[4] array4 = [1000, 1100, 1200, 1300]
        ^^uword[4] array5 = [1000, 1100, 1200, 1300]
        ^^float[4] array6 = [1000, 1100, 1200, 1300]
        ^^long[4] array7 = [1000, 1100, 1200, 1300]

        pointer @shared r0 = array1[2]
        pointer @shared r1 = array2[2]
        pointer @shared r2 = array3[2]
        pointer @shared r3 = array4[2]
        pointer @shared r4 = array5[2]
        pointer @shared r5 = array6[2]
        pointer @shared r6 = array7[2]
    }
}"""

        compileText(VMTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Amiga500Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(C64Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("array indexing a pointer and a pointer array both work") {
        val src="""
main {
    struct Node {
        ubyte weight
    }

    sub start() {
        ^^Node nodes
        ^^Node[5] nodesarray

        cx16.r0L = nodesarray[2].weight
        cx16.r0L = nodes[2].weight
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("array indexing on a pointer with a word size index works") {
        val src="""
%import floats

main {
   sub start() {
        ^^ubyte @shared ptr1 = $4000
        ^^uword @shared ptr2 = $4000
        ^^float @shared ptr3 = $4000
        ^^bool @shared ptr4 = $4000
        pointer @shared untyped = $4000
        float @shared fl
        bool @shared bb, bb2

        untyped[$1000] = 0
        ptr1[$1000] = 0
        ptr2[$1000] = 0
        ptr3[$1000] = 0
        ptr4[$1000] = false
        untyped[$1000] = 99
        ptr1[$1000] = 99
        ptr2[$1000] = 99
        ptr3[$1000] = 99
        ptr4[$1000] = true
        untyped[$1000] = cx16.r0L
        ptr1[$1000] = cx16.r0L
        ptr2[$1000] = cx16.r0L
        ptr3[$1000] = fl
        ptr4[$1000] = bb
        untyped[$1000] = cx16.r0L+1
        ptr1[$1000] = cx16.r0L+1
        ptr2[$1000] = cx16.r0L+1
        ptr3[$1000] = fl+1.1
        ptr4[$1000] = bb xor bb2

        untyped[$1000 + cx16.r0] = 0
        ptr1[$1000 + cx16.r0] = 0
        ptr2[$1000 + cx16.r0] = 0
        ptr3[$1000 + cx16.r0] = 0
        ptr4[$1000 + cx16.r0] = false
        untyped[$1000 + cx16.r0] = 99
        ptr1[$1000 + cx16.r0] = 99
        ptr2[$1000 + cx16.r0] = 99
        ptr3[$1000 + cx16.r0] = 99
        ptr4[$1000 + cx16.r0] = true
        untyped[$1000 + cx16.r0] = cx16.r0L
        ptr1[$1000 + cx16.r0] = cx16.r0L
        ptr2[$1000 + cx16.r0] = cx16.r0L
        ptr3[$1000 + cx16.r0] = fl
        ptr4[$1000 + cx16.r0] = bb
        untyped[$1000 + cx16.r0] = cx16.r0L+1
        ptr1[$1000 + cx16.r0] = cx16.r0L+1
        ptr2[$1000 + cx16.r0] = cx16.r0L+1
        ptr3[$1000 + cx16.r0] = fl+1.1
        ptr4[$1000 + cx16.r0] = bb xor bb2

        cx16.r0L = untyped[$1000]
        cx16.r1L = ptr1[$1000]
        pointer @shared r2 = ptr2[$1000]
        fl = ptr3[$1000]
        bb = ptr4[$1000]
        cx16.r0L = untyped[cx16.r0]
        cx16.r1L = ptr1[cx16.r0]
        r2 = ptr2[cx16.r0]
        fl = ptr3[cx16.r0]
        bb = ptr4[cx16.r0]
        cx16.r0L = untyped[cx16.r0+1]
        cx16.r1L = ptr1[cx16.r0+1]
        r2 = ptr2[cx16.r0+1]
        fl = ptr3[cx16.r0+1]
        bb = ptr4[cx16.r0+1]
    }
}"""

        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
    }

    test("correct type of address of split and nosplit arrays") {
        val src="""
main {
    sub start() {
        uword[10] @shared splitarray
        uword[10] @nosplit @shared nosplitarray

        ^^uword ptr1 = &&splitarray
        ^^ubyte ptr2 = &&splitarray
        ^^uword ptr3 = &&nosplitarray
        ^^ubyte ptr4 = &&nosplitarray
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, errors = errors, writeAssembly = false) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "7:24: cannot assign different pointer type, expected ^^uword or uword but got ^^ubyte"
        errors.errors[1] shouldContain "10:24: cannot assign different pointer type, expected ^^ubyte or uword but got ^^uword"
    }

    test("passing nosplit array of structpointers to a subroutine in various forms gives type mismatch errors") {
        val src="""
main {
    struct Node {
        ubyte weight
    }

    sub start() {
        ^^Node[10] @nosplit nodearray       ; converted to a regular uword array (see VariousCleanups)
        func(nodearray[0])                  ; ok: uword element accepted as ^^Node param
        func(&&nodearray)                   ; error: ^^uword is not ^^Node
        func(&nodearray)                    ; ok: uword address accepted as ^^Node param
        func(nodearray)                     ; error: ^^uword is not ^^Node
    }

    sub func(^^Node n) {
        cx16.r0++
    }
}"""

        val errors=ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, src, outputDir, errors=errors, writeAssembly = false) shouldBe null
        errors.errors.size shouldBe 2
        errors.warnings.size shouldBe 0
        errors.infos.size shouldBe 0
        errors.errors[0] shouldContain "10:14: argument 1 type mismatch, was: ^^uword expected: ^^main.Node"
        errors.errors[1] shouldContain "12:14: argument 1 type mismatch, was: ^^uword expected: ^^main.Node"
    }

    test("passing split array of structpointers to a subroutine in various forms should be param type ptr to ubyte (the lsb part of the split array)") {
        val src="""
main {
    struct Node {
        ubyte weight
    }

    sub start() {
        ^^Node[10] nodearray
        func(&&nodearray)
        func(&nodearray)
        func(nodearray)
    }

    sub func(^^ubyte n) {
        cx16.r0++
    }
}"""
        val errors=ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, src, outputDir, errors=errors) shouldNotBe null
        val result = compileText(Cx16Target(), false, src, outputDir, errors=errors)
        errors.errors.size shouldBe 0
        errors.warnings.size shouldBe 0
        errors.infos.size shouldBe 0
        val st = result!!.codegenAst!!.entrypoint()!!.children
        st.size shouldBe 6
        val f1a = (st[2] as PtFunctionCall).args[0]
        val f2a = (st[3] as PtFunctionCall).args[0]
        val f3a = (st[4] as PtFunctionCall).args[0]
        f1a.type shouldBe DataType.pointer(BaseDataType.UBYTE)
        f2a.type shouldBe DataType.UWORD
        f3a.type shouldBe DataType.pointer(BaseDataType.UBYTE)
    }

    test("pointer cannot be used in conditional expression in shorthand form") {
        val src="""
main {
    sub start() {
        ^^word ptr

        if ptr cx16.r0++
        if not ptr cx16.r1++

        while ptr cx16.r0++
        while not ptr cx16.r1++

        do cx16.r0++ until ptr
        do cx16.r1++ until not ptr

        cx16.r0 = if ptr 1 else 0
        cx16.r1 = if not ptr 1 else 0
    }
}"""

        val errors=ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors=errors) shouldBe null
        errors.errors.size shouldBe 8
        errors.errors[0] shouldContain "condition should be a boolean"
        errors.errors[1] shouldContain "pointers don't support prefix operators"
        errors.errors[2] shouldContain "condition should be a boolean"
        errors.errors[3] shouldContain "pointers don't support prefix operators"
        errors.errors[4] shouldContain "condition should be a boolean"
        errors.errors[5] shouldContain "pointers don't support prefix operators"
        errors.errors[6] shouldContain "condition should be a boolean"
        errors.errors[7] shouldContain "pointers don't support prefix operators"
    }

    test("pointers in if expressions") {
        val src="""
main {
    sub start() {
        ^^word ptr

        if ptr!=0
            cx16.r0++
        if ptr==0
            cx16.r0++

        pointer p1 = if ptr!=0 0 else ptr
        pointer p2 = if ptr==0 0 else ptr
        pointer p3 = if ptr!=0 ptr else 0
        pointer p4 = if ptr==0 ptr else 0
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("boolean field in if statement condition") {
        val src = """
main {
    struct Enemy {
        ubyte xpos, ypos
        uword health
        bool elite
    }
     
    sub start() {
        ^^Enemy e1
        if e1.elite
            e1.health += 100
    }
}"""

        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("^^str is not valid") {
        val src="""
main {
    sub start() {
        str name = "test"
        ^^str ptr = &name
        ^^str[4] array
        ptr = foo(&name)
    }

    sub foo(^^str arg) -> ^^str {
        return arg+2
    }
}"""
        val errors=ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors=errors, writeAssembly = false) shouldBe null
        errors.errors.size shouldBe 4
        errors.errors[0] shouldContain "^^str is not a valid pointer type"
        errors.errors[1] shouldContain "^^str is not a valid pointer type"
        errors.errors[2] shouldContain "^^str is not a valid pointer type"
        errors.errors[3] shouldContain "^^str is not a valid return type"
    }

    test("various miscellaneous pointer syntax tests") {
        val src="""
main {
    struct Node {
        ubyte weight
    }
    ^^Node @shared n1, n2
    ^^bool @shared bptr1, bptr2

    sub start() {
        ^^Node nodes
        n1^^=n2^^               ; ok
        bptr1^^=bptr2^^         ; ok
        n1^^=nodes[2]           ; ok
        n2 = nodes[2]^^         ; cannot assign instance to pointer like this yet
  }
}"""
        val errors=ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, src, outputDir, errors=errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "struct instance by value"
        errors.errors[1] shouldContain "no support for getting the target value of pointer array indexing"
    }

    test("pointer variable usage detection in other block 1") {
        val src="""
main {
    sub start() {
        other.bptr^^ = true
        cx16.r0bL = other.bptr^^
    }
}

other {
    ^^bool bptr
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(VMTarget(), true, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("pointer variable usage detection in other block 2") {
        val src="""
main {
    sub start() {
        other.func.variable^^ += 3
    }
}

other {
    sub func() {
        ^^ubyte variable
    }
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(VMTarget(), true, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("float ptr inplace operations") {
        val src="""
%import floats

main {
    ^^float g_floats

    sub start() {
        ^^float l_floats

        f_add()
        f_sub()
        f_mul()
        f_div()

        sub f_add() {
            l_floats^^ += 3.0
            g_floats^^ += 3.0
            other.g_floats^^ += 3.0
            other.func.l_floats^^ += 3.0
        }

        sub f_sub() {
            l_floats^^ -= 3.0
            g_floats^^ -= 3.0
            other.g_floats^^ -= 3.0
            other.func.l_floats^^ -= 3.0
        }

        sub f_mul() {
            l_floats^^ *= 3.0
            g_floats^^ *= 3.0
            other.g_floats^^ *= 3.0
            other.func.l_floats^^ *= 3.0
        }
        
        sub f_div() {
            l_floats^^ /= 3.0
            g_floats^^ /= 3.0
            other.g_floats^^ /= 3.0
            other.func.l_floats^^ /= 3.0
        }
    }
}

other {
    %option force_output

    ^^float g_floats

    sub func() {
        ^^float l_floats
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("pointer comparisons against a value") {
        val src="""
%option enable_floats
%zeropage basicsafe

main {
    struct Node {
        bool flag
    }

    ^^ubyte @shared ptr1
    ^^bool @shared ptr2
    ^^uword @shared ptr3
    ^^float @shared ptr4
    ^^Node @shared ptr5

    sub start() {
        bool bb1,bb2
        long @shared val1 = 5000
        long @shared val2 = cx16.r0
        long @shared val3 = cx16.r0+10

        bb1 = ptr1 == val1 
        bb2 = ptr1 != val1 
        bb1 = ptr2 == val1
        bb2 = ptr2 != val1
        bb1 = ptr3 == val1
        bb2 = ptr3 != val1
        bb1 = ptr4 == val1
        bb2 = ptr4 != val1
        bb1 = ptr5 == val1
        bb2 = ptr5 != val1

        bb1 = ptr1 < val1
        bb2 = ptr1 > val1
        bb1 = ptr2 < val1
        bb2 = ptr2 > val1
        bb1 = ptr3 < val1
        bb2 = ptr3 > val1
        bb1 = ptr4 < val1
        bb2 = ptr4 > val1
        bb1 = ptr5 < val1
        bb2 = ptr5 > val1

        bb1 = ptr1 == val2
        bb2 = ptr1 != val2
        bb1 = ptr2 == val2
        bb2 = ptr2 != val2
        bb1 = ptr3 == val2
        bb2 = ptr3 != val2
        bb1 = ptr4 == val2
        bb2 = ptr4 != val2
        bb1 = ptr5 == val2
        bb2 = ptr5 != val2

        bb1 = ptr1 < val2
        bb2 = ptr1 > val2
        bb1 = ptr2 < val2
        bb2 = ptr2 > val2
        bb1 = ptr3 < val2
        bb2 = ptr3 > val2
        bb1 = ptr4 < val2
        bb2 = ptr4 > val2
        bb1 = ptr5 < val2
        bb2 = ptr5 > val2

        bb1 = ptr1 == val3
        bb2 = ptr1 != val3
        bb1 = ptr2 == val3
        bb2 = ptr2 != val3
        bb1 = ptr3 == val3
        bb2 = ptr3 != val3
        bb1 = ptr4 == val3
        bb2 = ptr4 != val3
        bb1 = ptr5 == val3
        bb2 = ptr5 != val3

        bb1 = ptr1 < val3
        bb2 = ptr1 > val3
        bb1 = ptr2 < val3
        bb2 = ptr2 > val3
        bb1 = ptr3 < val3
        bb2 = ptr3 > val3
        bb1 = ptr4 < val3
        bb2 = ptr4 > val3
        bb1 = ptr5 < val3
        bb2 = ptr5 > val3
        
        if ptr1 == val1  cx16.r0++
        if ptr1 != val1  cx16.r0++
        if ptr3 == val1  cx16.r0++
        if ptr3 != val1  cx16.r0++
        if ptr1 > val1  cx16.r0++
        if ptr3 > val1  cx16.r0++

        if ptr1 == val2  cx16.r0++
        if ptr1 != val2  cx16.r0++
        if ptr3 == val2  cx16.r0++
        if ptr3 != val2  cx16.r0++
        if ptr1 > val2  cx16.r0++
        if ptr3 > val2  cx16.r0++

        if ptr1 == val3  cx16.r0++
        if ptr1 != val3  cx16.r0++
        if ptr3 == val3  cx16.r0++
        if ptr3 != val3  cx16.r0++
        if ptr1 > val3  cx16.r0++
        if ptr3 > val3  cx16.r0++        
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
    }

    test("struct and pointer aliasing") {
        val src="""
main {
    sub start() {
        alias1()
        alias2()
        alias3()
        alias4()
        alias5()
    }

    sub alias1() {
        alias TheNode = structdefs.Node
        ^^TheNode @shared node = 20000
        node.value = 100
    }

    sub alias2() {
        ^^structdefs.Node node = 20000
        alias thing = node
        thing.value=200
    }

    sub alias3() {
        alias TheNode = structdefs.Node
        ^^TheNode @shared node = 20000
        node++
    }

    sub alias4() {
        alias currentElement = structdefs.element
        currentElement = 20000

        ; all 3 should be the same:
        structdefs.element.value = 42
        currentElement.value = 42
        currentElement^^.value = 42

        ; all 3 should be the same:
        structdefs.element.value2 = 4242
        currentElement.value2 = 4242
        currentElement^^.value2 = 4242

        cx16.r0 = currentElement^^.value2
        cx16.r1 = currentElement.value2
    }
    
    sub alias5() {
        alias nid = structdefs.element.value
        nid++
    }
}

structdefs {
    struct Node {
        ubyte value
        uword value2
    }

    ^^Node @shared element
}
"""

        val result = compileText(VMTarget(), false, src, outputDir)!!
        val st = result.compilerAst.allBlocks.single{it.name == "main"}
        val alias4 = (st.statements[4] as Subroutine).statements
        alias4.size shouldBe 10
        val a1t = (alias4[1] as Assignment).target
        val a2t = (alias4[2] as Assignment).target
        val a3t = (alias4[3] as Assignment).target
        val a4t = (alias4[4] as Assignment).target
        val a5t = (alias4[5] as Assignment).target
        val a6t = (alias4[6] as Assignment).target
        a1t.pointerDereference!!.chain shouldBe listOf("structdefs", "element", "value")
        a2t.pointerDereference!!.chain shouldBe listOf("structdefs", "element", "value")
        a3t.pointerDereference!!.chain shouldBe listOf("structdefs", "element", "value")
        a4t.pointerDereference!!.chain shouldBe listOf("structdefs", "element", "value2")
        a5t.pointerDereference!!.chain shouldBe listOf("structdefs", "element", "value2")
        a6t.pointerDereference!!.chain shouldBe listOf("structdefs", "element", "value2")
    }

    test("pointer dereference aliasing") {
        val src="""
main {
    sub start() {
        player.test()
    }
}


cx16 {
      %option merge
      const ^^byte pword4 = &cx16.r4
}

player {
      alias sxPtr = cx16.pword4
      const ^^byte zxPtr      = &cx16.r6

  sub test() {
    sxPtr^^ = -99           ; aliased assignment 
    if (zxPtr^^ - sxPtr^^) in -13 to 13 {       ; aliased expression
        cx16.r0++
    }
  }
}"""

        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.allBlocks.single{it.name == "player"}.statements
        st.size shouldBe 2
        val test = (st[1] as Subroutine).statements
        test.size shouldBe 3
        val assignTgt = (test[0] as Assignment).target
        val targetDeref = assignTgt.pointerDereference!!
        targetDeref.chain shouldBe listOf("cx16", "pword4")

        val ifCond = (test[1] as IfElse).condition as ContainmentCheck
        val cond = ifCond.element as BinaryExpression
        val left = cond.left as TypecastExpression
        val right = cond.right as TypecastExpression
        left.type shouldBe DataType.BYTE
        right.type shouldBe DataType.BYTE
        val leftpeek = left.expression as DirectMemoryRead
        val rightpeek = right.expression as DirectMemoryRead
        (leftpeek.addressExpression as IdentifierReference).nameInSource shouldBe listOf("zxPtr")
        (rightpeek.addressExpression as IdentifierReference).nameInSource shouldBe listOf("cx16","pword4")
    }

    test("assigning field with same name should not confuse compiler") {
        val src="""
main {

    sub start() {
        ubyte @shared ok = sprites[2].y    ; this one is fine...
        ubyte @shared y = sprites[2].y     ; this used to crash
    }

    struct Sprite {
        uword x
        ubyte y
    }

    ^^Sprite[4] @shared sprites
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("0-indexed optimizations") {
        val src="""
main {
    struct Sprite {
        uword x
        ubyte y
    }

    ^^Sprite[4] @shared sprites
    ^^Sprite @shared sprptr

    sub start() {
        sprptr.y = 99
        sprptr[0]^^.y = 99
        ;; sprites[0]^^.y = 99     ; no change here.    TODO: this syntax doesn't compile yet...
        pointer @shared r0 = &sprptr[0]

        cx16.r2L = sprptr.y
        cx16.r0L = sprptr[0].y
        cx16.r1L = sprites[0].y     ; no change here, need first array element
        pointer @shared r1 = sprites[0]        ; no change here, need first array element
        pointer @shared r2 = sprites[0]        ; no change here, need first array element
    }
}"""
        val result = compileText(VMTarget(), true, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 11
        val a1 = st[0] as Assignment
        val a2 = st[2] as Assignment
        val a3 = st[3] as Assignment
        val a4 = st[4] as Assignment
        val a5 = st[5] as Assignment

        a1.target.arrayIndexedDereference shouldBe null
        a1.target.pointerDereference!!.chain shouldBe listOf("sprptr", "y")
        a2.target.arrayIndexedDereference shouldBe null  // &sprptr[0] - AddressOf, not PtrDeref
        a2.value shouldBe instanceOf<AddressOf>()

        (a3.value as? PtrDereference)?.chain shouldBe listOf("sprptr", "y")
        (a4.value as? PtrDereference)?.chain shouldBe listOf("sprptr", "y")
        val be5 = a5.value as BinaryExpression      // this one is an actual array and we need the first element so no change here
        be5.operator shouldBe "."
        be5.left shouldBe instanceOf<ArrayIndexedExpression>()
        be5.right shouldBe instanceOf<IdentifierReference>()
    }

    test("long pointer assignments") {
        val src="""
main {
    sub start() {
        long lvar       = 999999
        ^^long lptr     = 5000
        pokel(5000, 11223344)

        lptr^^ = 0
        lptr^^ = lvar
        lptr^^ = 82348234+lvar
        lvar = lptr^^+1111111
    }
}"""
        compileText(VMTarget(), true, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(C64Target(), true, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(VMTarget(), false, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(C64Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("struct instances expression give proper error for now") {
        val src="""
main {
    struct Struct {
        ubyte field
    }
    sub start() {
        void function()
    }

    sub function() -> uword {
        ^^Struct temp
        return temp^^ as uword
    }
}"""

        val errors=ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, src, outputDir, errors=errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "struct instances"
    }

    test("avoiding invalid pointer arithmetic in joining expressions") {
        val src="""
main {
    sub start() {
        ^^Mblock mb = 4000

        long @shared temp
        temp = mb
        temp += 64

        long @shared intermediary
        intermediary = mb
        temp = intermediary
        temp += 64
    }

    struct Mblock {
        uword size
        bool free
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)
        val st = result!!.compilerAst.entrypoint.statements
        st.size shouldBe 10
        val a1 = st[3] as Assignment
        a1.target.identifier!!.nameInSource shouldBe listOf("temp")
        a1.value shouldBe instanceOf<IdentifierReference>()
        val a2 = st[7] as Assignment
        a2.target.identifier!!.nameInSource shouldBe listOf("temp")
        a2.value shouldBe instanceOf<IdentifierReference>()
    }

    test("indexed pointer derefs") {
        val src="""
%import floats

main {

    struct Task {
        bool dummy1
        ^^ubyte line
        ^^uword wptr
        ^^long lptr
        ^^float fptr
    }

    sub start() {
        ubyte b1,b2
        uword w1,w2
        long l1,l2
        float f1,f2

        ^^uword g_wptr
        cx16.r1 = g_wptr^^


        ^^Task tptr = 5000
        tptr.line = "hello"
        tptr.wptr = 6000
        tptr.lptr = 7000
        tptr.fptr = 8000

        pokew(6000, 12345)
        pokew(6002, 54321)
        pokel(7000, 9988766)
        pokel(7004, 22334455)
        pokef(8000, 111.222)
        pokef(8000+sizeof(float), 333.444)

        b1 = tptr.line[0]
        b2 = tptr.line^^
        b1 = @(tptr.line)

        w1 = tptr.wptr[0]
        w2 = tptr.wptr^^
        w1 = peekw(tptr.wptr)

        l1 = tptr.lptr[0]
        l2 = tptr.lptr^^
        l1 = peekl(tptr.lptr)

        f1 = tptr.fptr[0]
        f2 = tptr.fptr^^
        f1 = peekf(tptr.fptr)

        w1 = tptr.wptr[1]
        w2 = peekw(tptr.wptr+1)

        l1 = tptr.lptr[1]
        l2 = peekl(tptr.lptr+1)

        f1 = tptr.fptr[1]
        f2 = peekf(tptr.fptr+1)

        b1 = tptr.line[0]
        b2 = tptr.line[1]
        b1 = tptr.line[2]
        b2 = tptr.line[3]
        b1 = tptr.line[4]

        cx16.r0 = 0
        for cx16.r0 in 0 to 4 {
            b1 = tptr.line[cx16.r0]
        }

        cx16.r0 = 1
        w1 = tptr.wptr[cx16.r0]
        w2 = peekw(tptr.wptr+cx16.r0)

        l1 = tptr.lptr[cx16.r0]
        l2 = peekl(tptr.lptr+cx16.r0)

        f1 = tptr.fptr[cx16.r0]
        f2 = peekf(tptr.fptr+cx16.r0)

        w1 = tptr.wptr[cx16.r0L]
        w2 = peekw(tptr.wptr+cx16.r0L)

        l1 = tptr.lptr[cx16.r0L]
        l2 = peekl(tptr.lptr+cx16.r0L)

        f1 = tptr.fptr[cx16.r0L]
        f2 = peekf(tptr.fptr+cx16.r0L)
    }
}"""

        compileText(VMTarget(), true, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(Cx16Target(), true, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("memory() in const pointer and uword should not crash IRFileWriter") {
        val code = """
            %zeropage basicsafe
            main {
                const pointer mp = memory("works", 100, 0)
                ^^long longs = memory("chunkoflongs", 2000, 0)
                sub start() {
                    pointer @shared xx = mp
                    pointer @shared yy = longs
                }
            }
        """.trimIndent()

        val errors = ErrorReporterForTests()
        val result = compileText(VMTarget(), true, code, outputDir, errors)
        withClue(errors.errors.joinToString("\n")) {
            result shouldNotBe null
        }
    }

    test("return 0 as pointer type without optimization") {
        // Regression test: 'return 0' in a function returning ^^ubyte should NOT
        // cause a TypecastExpression wrapping a NumericLiteral to reach the SimplifiedAstMaker.
        // Without optimization, the optimizer doesn't fold such typecasts away,
        // so the TypecastExpression survives to the simplified AST where it triggers an assertion.
        val src = """
            %option no_sysinit
            main {
                sub start() {
                    ^^ubyte ptr = getptr()
                }
                sub getptr() -> ^^ubyte {
                    return 0
                }
            }"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)
        result shouldNotBe null
        val result2 = compileText(Qemu68kTarget(), false, src, outputDir, writeAssembly = false)
        result2 shouldNotBe null
    }

    test("bare pointer type keyword is converted to uword or long") {
        val src = """
            %zeropage basicsafe
            main {
                sub start() {
                    pointer @shared ptrvar = 42
                    ubyte @shared s1 = sizeof(ptrvar)
                    ubyte @shared s2 = sizeof(pointer)
                }
            }"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val stmts = result.compilerAst.entrypoint.statements

        val ptrDecl = stmts.filterIsInstance<VarDecl>().find { it.name == "ptrvar" }!!
        ptrDecl.datatype.shouldBe(DataType.LONG)

        val s1Assign = stmts.filterIsInstance<Assignment>().find {
            val iref = it.target.toExpression() as? IdentifierReference
            iref?.nameInSource?.last() == "s1"
        }!!
        (s1Assign.value as NumericLiteral).number shouldBe 4.0

        val s2Assign = stmts.filterIsInstance<Assignment>().find {
            val iref = it.target.toExpression() as? IdentifierReference
            iref?.nameInSource?.last() == "s2"
        }!!
        (s2Assign.value as NumericLiteral).number shouldBe 4.0

        val result68k = compileText(Qemu68kTarget(), false, src, outputDir, writeAssembly = false)!!
        val stmts68k = result68k.compilerAst.entrypoint.statements

        val ptrDecl68k = stmts68k.filterIsInstance<VarDecl>().find { it.name == "ptrvar" }!!
        ptrDecl68k.datatype.shouldBe(DataType.LONG)

        val s1Assign68k = stmts68k.filterIsInstance<Assignment>().find {
            val iref = it.target.toExpression() as? IdentifierReference
            iref?.nameInSource?.last() == "s1"
        }!!
        (s1Assign68k.value as NumericLiteral).number shouldBe 4.0

        val s2Assign68k = stmts68k.filterIsInstance<Assignment>().find {
            val iref = it.target.toExpression() as? IdentifierReference
            iref?.nameInSource?.last() == "s2"
        }!!
        (s2Assign68k.value as NumericLiteral).number shouldBe 4.0

        val result6502 = compileText(Cx16Target(), false, src, outputDir, writeAssembly = false)!!
        val stmts6502 = result6502.compilerAst.entrypoint.statements

        val ptrDecl6502 = stmts6502.filterIsInstance<VarDecl>().find { it.name == "ptrvar" }!!
        ptrDecl6502.datatype.shouldBe(DataType.UWORD)

        val s1Assign6502 = stmts6502.filterIsInstance<Assignment>().find {
            val iref = it.target.toExpression() as? IdentifierReference
            iref?.nameInSource?.last() == "s1"
        }!!
        (s1Assign6502.value as NumericLiteral).number shouldBe 2.0

        val s2Assign6502 = stmts6502.filterIsInstance<Assignment>().find {
            val iref = it.target.toExpression() as? IdentifierReference
            iref?.nameInSource?.last() == "s2"
        }!!
        (s2Assign6502.value as NumericLiteral).number shouldBe 2.0        
    }

    test("uword and long variables can be indexed as pointer holders") {
        // On targets with POINTER_MEM_SIZE>2 (e.g. m68k), only a long variable can hold a pointer value,
        // so long[i] and pointer[i] compile but uword[i] does not. On 16-bit pointer targets it's the
        // other way around: uword[i] compiles, long[i] does not.
        val src32 = """
            main {
                sub start() {
                    long @shared ptr2
                    pointer @shared ptr3
                    ubyte @shared idx
                    ptr2[10] = 42
                    ptr2[idx] = idx
                    ptr3[10] = 42
                    ubyte @shared a = ptr2[10]
                    ubyte @shared b = ptr2[idx]
                    ubyte @shared c = ptr3[10]
                }
            }"""
        compileText(Qemu68kTarget(), false, src32, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Qemu68kTarget(), true, src32, outputDir, writeAssembly = false) shouldNotBe null

        // uword indexing is rejected on 32-bit targets
        val srcUwordOn32 = """
            main {
                sub start() {
                    uword @shared ptr1
                    ubyte @shared dummy = ptr1[10]
                }
            }"""
        val errorsUword32 = ErrorReporterForTests()
        compileText(Qemu68kTarget(), false, srcUwordOn32, outputDir, writeAssembly = false, errors = errorsUword32) shouldBe null
        errorsUword32.errors.any { it.contains("indexing requires an iterable, address long, or pointer variable") } shouldBe true

        // uword indexing works on 16-bit targets
        val src16 = """
            main {
                sub start() {
                    uword @shared ptr1
                    ubyte @shared idx
                    ptr1[10] = 42
                    ptr1[idx] = idx
                    ubyte @shared a = ptr1[10]
                    ubyte @shared b = ptr1[idx]
                }
            }"""
        compileText(C64Target(), false, src16, outputDir, writeAssembly = false) shouldNotBe null

        // long indexing is rejected on 16-bit targets
        val srcLongOn16 = """
            main {
                sub start() {
                    long @shared ptr2
                    ubyte @shared dummy = ptr2[10]
                }
            }"""
        val errorsLong16 = ErrorReporterForTests()
        compileText(C64Target(), false, srcLongOn16, outputDir, writeAssembly = false, errors = errorsLong16) shouldBe null
        errorsLong16.errors.any { it.contains("indexing requires an iterable, address uword, or pointer variable") } shouldBe true
    }

    test("unary operations through pointer dereferences") {
        val src = """
%import floats
main {
    sub start() {
        byte b = 42
        word w = -1234
        long l = 123456
        float f = 1.5
        ^^byte bp = &&b
        ^^word wp = &&w
        ^^long lp = &&l
        ^^float fp = &&f

        bp^^ = ~bp^^
        wp^^ = ~wp^^
        -bp^^
        -wp^^
        -lp^^
        -fp^^
    }
} """
        val c64Errors = ErrorReporterForTests(throwExceptionAtReportIfErrors = false, keepMessagesAfterReporting = true)
        val cx16Errors = ErrorReporterForTests(throwExceptionAtReportIfErrors = false, keepMessagesAfterReporting = true)
        withClue(c64Errors.errors.joinToString("\n")) {
            compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = c64Errors) shouldNotBe null
        }
        withClue(cx16Errors.errors.joinToString("\n")) {
            compileText(Cx16Target(), false, src, outputDir, writeAssembly = false, errors = cx16Errors) shouldNotBe null
        }
    }

    test("string literal can be assigned to long and pointer variables on 32-bit targets") {
        // On targets with POINTER_MEM_SIZE>2 (e.g. m68k), a string literal is assignable to a
        // long or pointer variable (it holds the string's address), just like it is assignable
        // to uword on 16-bit pointer targets.
        val src = """
            %zeropage basicsafe
            main {
                sub start() {
                    long @shared z1 = "sadfasdf1"
                    pointer @shared z2 = "sadfasdf2"
                }
            }"""
        compileText(Qemu68kTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Qemu68kTarget(), true, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Amiga500Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Amiga500Target(), true, src, outputDir, writeAssembly = false) shouldNotBe null

        // a string can also be returned from a long (pointer) returning subroutine on 32-bit targets
        val srcReturn = """
            %zeropage basicsafe
            main {
                sub start() {
                    long @shared v = retfunc()
                }
                sub retfunc() -> long {
                    return "abc"
                }
            }"""
        compileText(Qemu68kTarget(), false, srcReturn, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Qemu68kTarget(), true, srcReturn, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Amiga500Target(), false, srcReturn, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Amiga500Target(), true, srcReturn, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("subroutine ending in a when statement with pointer return type compiles on 32-bit pointer targets") {
        // a trailing when triggers insertion of a synthesized default return; for a pointer return type
        // the zero must be a literal of the pointer's own width, because an implicit non-long -> pointer
        // cast is rejected by AstChecker on targets with POINTER_MEM_SIZE>2
        // (see addDefaultReturnAfterFinalWhen)
        val src = """
            %zeropage basicsafe
            main {
                struct Node {
                    uword value
                    ^^Node next
                }
                ^^Node @shared n0 = []
                ^^Node @shared n1 = []

                sub pick(ubyte which) -> ^^Node {
                    when which {
                        0 -> return n0
                        else -> return n1
                    }
                }

                sub start() {
                    void pick(1)
                }
            }"""
        compileText(Amiga500Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Amiga500Target(), true, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Qemu68kTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null

        // the synthesized return carries a zero of the pointer's own numeric width (long on 4-byte pointers)
        val result = compileText(Amiga500Target(), false, src, outputDir, writeAssembly = true, assemble = false)!!
        val pickSub = result.codegenAst!!.children
            .filterIsInstance<PtBlock>()
            .flatMap { it.children.filterIsInstance<PtSub>() }
            .single { it.name.endsWith("pick") }
        val insertedReturn = pickSub.children.last() as PtReturn
        val zero = insertedReturn.children.single() as PtNumber
        zero.type shouldBe DataType.forDt(BaseDataType.LONG)
        zero.number shouldBe 0.0
    }

    test("parenthesized pointer field access desugars same as unparenthesized") {
        val src="""
main {
    struct Thing {
        uword port
        ^^Thing next
        bool flag
    }

    sub start() {
        ^^Thing @shared t
        bool @shared d1 = t.next.flag
        bool @shared d2 = (t.next).flag
        ubyte @shared d3 = t.next.flag as ubyte
        ubyte @shared d4 = (t.next).flag as ubyte
        bool @shared d5 = t.next.next.flag
        bool @shared d6 = (t.next).next.flag
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val assigns = result.compilerAst.entrypoint.statements.filterIsInstance<Assignment>()
            .associateBy { it.target.identifier!!.nameInSource.last() }

        val d1 = assigns.getValue("d1").value as PtrDereference
        d1.chain shouldBe listOf("t", "next", "flag")
        (assigns.getValue("d2").value as PtrDereference).chain shouldBe d1.chain
        ((assigns.getValue("d3").value as TypecastExpression).expression as PtrDereference).chain shouldBe d1.chain
        ((assigns.getValue("d4").value as TypecastExpression).expression as PtrDereference).chain shouldBe d1.chain
        val d5 = assigns.getValue("d5").value as PtrDereference
        d5.chain shouldBe listOf("t", "next", "next", "flag")
        (assigns.getValue("d6").value as PtrDereference).chain shouldBe d5.chain

        compileText(VMTarget(), true, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("field access on casted struct pointer expression") {
        val src="""
main {
    struct Thing {
        uword port
        ^^Thing next
        bool flag
    }

    sub start() {
        ^^Thing @shared t
        bool @shared d1 = (t.port as ^^Thing).flag
        ubyte @shared d2 = (t.port as ^^Thing).flag as ubyte
        ^^Thing @shared d3 = (t.port as ^^Thing).next
        bool @shared d4 = (t.port as ^^Thing).next.flag
        bool @shared d5 = ((t.port as ^^Thing).next).flag
    }
}"""
        val errors = ErrorReporterForTests()
        val result = compileText(VMTarget(), false, src, outputDir, errors, writeAssembly = false)
        withClue(errors.errors.joinToString("\n")) {
            result shouldNotBe null
        }
        val assigns = result!!.compilerAst.entrypoint.statements.filterIsInstance<Assignment>()
            .associateBy { it.target.identifier!!.nameInSource.last() }

        // (t.port as ^^Thing).field  -->  peekXXX((t.port as ^^Thing as uword) + offsetof(field))
        val d1 = assigns.getValue("d1").value as FunctionCallExpression
        d1.target.nameInSource shouldBe listOf("peekbool")
        val d1addr = d1.args.single() as BinaryExpression
        d1addr.operator shouldBe "+"
        (d1addr.right as NumericLiteral).number shouldBe 6.0   // offsetof(Thing.flag) on VM (32-bit pointers: port 0, next 2..5, flag 6)

        val d2 = assigns.getValue("d2").value as TypecastExpression
        d2.type shouldBe DataType.UBYTE
        (d2.expression as FunctionCallExpression).target.nameInSource shouldBe listOf("peekbool")

        // pointer-typed field read: peekl (+ cast) on VM (32-bit pointers)
        val d3 = assigns.getValue("d3").value as TypecastExpression
        d3.type.isPointer shouldBe true
        val d3peek = d3.expression as FunctionCallExpression
        d3peek.target.nameInSource shouldBe listOf("peekl")
        ((d3peek.args.single() as BinaryExpression).right as NumericLiteral).number shouldBe 2.0   // offsetof(Thing.next)

        // chained: inner pointer-typed field is read via peekl first, then .flag via peekbool
        val d4 = assigns.getValue("d4").value as FunctionCallExpression
        d4.target.nameInSource shouldBe listOf("peekbool")
        val d4addr = d4.args.single() as BinaryExpression
        (d4addr.right as NumericLiteral).number shouldBe 6.0
        val d4innerPeek = d4addr.left as FunctionCallExpression
        d4innerPeek.target.nameInSource shouldBe listOf("peekl")

        // explicit parenthesized chain desugars the same
        (assigns.getValue("d5").value as FunctionCallExpression).target.nameInSource shouldBe listOf("peekbool")

        compileText(VMTarget(), true, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
    }

    test("function call returning pointer - field access chaining as assignment target") {
        val src="""
main {
    struct Thing {
        uword port
        ^^Thing next
        bool flag
    }

    sub getThing() -> ^^Thing {
        return 0
    }

    sub start() {
        getThing().flag = true
        getThing().next.flag = true
        getThing().next.next.flag = false
        getThing().port = 1234
        getThing().next.port = 5678
    }
}"""
        // compiles for both VM and 6502 without needing assembly generation
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
    }

    test("dereference-after-cast writes to every numeric field datatype compiles") {
        val src="""
%import floats

main {
    struct SBool { bool f }
    struct SByte { byte f }
    struct SUByte { ubyte f }
    struct SWord { word f }
    struct SUWord { uword f }
    struct SLong { long f }
    struct SFloat { float f }

    sub start() {
        uword[8] ptrs
        ptrs[0] = $4510
        ptrs[1] = $4518
        ptrs[2] = $4520
        ptrs[3] = $4528
        ptrs[4] = $4530
        ptrs[5] = $4540
        ptrs[6] = $4550

        (ptrs[0] as ^^SBool).f = true
        (ptrs[1] as ^^SByte).f = -42
        (ptrs[2] as ^^SUByte).f = 200
        (ptrs[3] as ^^SWord).f = -1000
        (ptrs[4] as ^^SUWord).f = 50000
        (ptrs[5] as ^^SLong).f = 100000
        (ptrs[6] as ^^SFloat).f = 3.14

        ; augmented variants exercise the read-modify-write path per datatype
        (ptrs[0] as ^^SBool).f = false
        (ptrs[1] as ^^SByte).f += 10
        (ptrs[3] as ^^SWord).f -= 500
        (ptrs[4] as ^^SUWord).f |= $000f
        (ptrs[2] as ^^SUByte).f++
        (ptrs[2] as ^^SUByte).f--
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
    }

    test("postincrement and postdecrement through dereferenced expression compiles") {
        val src="""
main {
    struct Counter {
        uword n
        ubyte small
    }

    sub start() {
        uword[2] ptrs
        ptrs[0] = $4560
        ptrs[1] = $4568

        (ptrs[0] as ^^Counter).n++
        (ptrs[0] as ^^Counter).n--
        (ptrs[1] as ^^Counter).small++
        (ptrs[0] as ^^Counter).n += 3
        (ptrs[0] as ^^Counter).n -= 1
        (ptrs[1] as ^^Counter).small |= 2
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
    }

    test("parenthesized plain variable assignment target flattens to normal handling") {
        val src="""
main {
    struct Foo {
        ubyte bar
    }

    sub start() {
        ^^Foo fp = $4570
        (fp).bar = 55
        (fp).bar += 2
    }
}"""
        compileText(VMTarget(), false, src, outputDir) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir) shouldNotBe null
        compileText(C64Target(), false, src, outputDir) shouldNotBe null
    }

    test("function call returning pointer - field access chaining as value (RHS) works") {
        val src="""
main {
    struct Thing {
        uword port
        ^^Thing next
        bool flag
    }

    sub getThing() -> ^^Thing {
        return 0
    }

    sub start() {
        bool a = getThing().flag
        bool b = getThing().next.flag
        bool c = getThing().next.next.flag
        uword d = getThing().port
        uword e = getThing().next.port
        bool f = getThing().flag and getThing().next.flag
        uword g = getThing().port + getThing().next.port
        if getThing().flag {
            a = true
        }
    }
}"""
        // RHS value case already works for both VM and 6502 without needing assembly generation
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("dereference-after-cast assignment parses for all targets") {
        val src="""
main {
    struct Foo {
        ubyte bar
        uword big
    }

    sub start() {
        uword[4] ptrs
        ptrs[2] = $4300
        (ptrs[2] as ^^Foo).bar = 42
        (ptrs[2] as ^^Foo).big = 1234
        ($4300 as ^^Foo).bar = 1
    }
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(C64Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("functioncall deref chain as assignment target parses and compiles") {
        val src="""
main {
    struct Thing {
        uword port
        ^^Thing next
        bool flag
    }

    sub getThing() -> ^^Thing {
        return 0
    }

    sub start() {
        getThing().flag = true
        getThing().next.flag = false
        getThing().port = 1234
    }
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(C64Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("dereference-after-cast assignments write correct memory on VM") {
        val src=$$"""
%zeropage basicsafe
main {
    struct Inner {
        ubyte deep
    }
    struct Foo {
        ubyte bar
        ubyte baz
        ^^Inner inner
        uword big
    }

    sub start() {
        uword[4] ptrs
        ptrs[2] = $4300
        ptrs[3] = $4310

        ; plain write through dereference-after-cast
        (ptrs[2] as ^^Foo).bar = 42

        ; augmented write through dereference-after-cast
        (ptrs[2] as ^^Foo).baz = 0
        (ptrs[2] as ^^Foo).baz += 5

        ; chained through intermediate pointer field
        (ptrs[2] as ^^Foo).inner = ptrs[3]
        ((ptrs[2] as ^^Foo).inner).deep = 77

        ; word-sized field
        (ptrs[2] as ^^Foo).big = 1234

        ; verify the writes landed in raw memory, independent of struct layout details
        if peek($4300 + offsetof(Foo.bar)) != 42 { sys.exit(7) }
        if peek($4300 + offsetof(Foo.baz)) != 5 { sys.exit(8) }
        if peekw($4300 + offsetof(Foo.inner)) != $4310 { sys.exit(9) }
        if peek($4310 + offsetof(Inner.deep)) != 77 { sys.exit(10) }
        if peekw($4300 + offsetof(Foo.big)) != 1234 { sys.exit(11) }

        ; success marker (exit status is not observable through VmRunner)
        pokew($4400, $c0ba)
        sys.exit(0)
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir)!!
        val virtfile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        VmRunner().runAndTestProgram(virtfile.readText(), true) { vm ->
            vm.memory.getUB(0x4300u).toInt() shouldBe 42          // bar
            vm.memory.getUB(0x4301u).toInt() shouldBe 5           // baz was 0, += 5
            vm.memory.getUW(0x4302u).toInt() shouldBe 0x4310      // inner pointer field
            vm.memory.getUB(0x4310u).toInt() shouldBe 77          // chained deep write
            vm.memory.getUW(0x4400u).toInt() shouldBe 0xc0ba      // all in-program raw-memory checks passed
        }
    }

    test("functioncall deref chain assignment writes correct memory on VM") {
        val src=$$"""
%zeropage basicsafe
main {
    struct Thing {
        uword port
        bool flag
    }

    pointer theptr

    sub getThing() -> ^^Thing {
        return theptr as ^^Thing
    }

    sub start() {
        theptr = $4400
        getThing().port = 5678
        getThing().flag = true
        sys.exit(0)
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir)!!
        val virtfile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        VmRunner().runAndTestProgram(virtfile.readText(), true) { vm ->
            vm.memory.getUW(0x4400u).toInt() shouldBe 5678
            vm.memory.getUB(0x4402u).toInt() shouldBe 1
        }
    }

    test("dereferenced expression assignment evaluates base exactly once") {
        val src=$$"""
%zeropage basicsafe
main {
    struct Box { ubyte value }

    pointer boxptr
    ubyte callCount

    sub getBox() -> ^^Box {
        callCount++
        return boxptr as ^^Box
    }

    sub start() {
        boxptr = $4600
        callCount = 0
        (getBox() as ^^Box).value = 10
        (getBox() as ^^Box).value = 15
        if callCount != 2 {
            sys.exit(7)
        }
        if peek($4600 + offsetof(Box.value)) != 15 {
            sys.exit(8)
        }
        ; marker: callCount exactly 2 (one per plain assignment) and value 15
        pokew($4700, callCount)
        poke($4702, peek($4600 + offsetof(Box.value)))
        sys.exit(0)
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir)!!
        val virtfile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        VmRunner().runAndTestProgram(virtfile.readText(), true) { vm ->
            vm.memory.getUW(0x4700u).toInt() shouldBe 2
            vm.memory.getUB(0x4702u).toInt() shouldBe 15
        }
    }

    test("assignment through dereferenced non-struct pointer gives error") {
        val src="""
main {
    sub start() {
        uword[4] ptrs
        ptrs[2] = $4300
        (ptrs[2]).bar = 42
    }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, src, outputDir, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "expected a pointer to a struct"
    }

    test("assignment through dereferenced expression with unknown field gives error") {
        val src="""
main {
    struct Foo {
        ubyte bar
    }

    sub start() {
        uword[4] ptrs
        ptrs[2] = $4300
        (ptrs[2] as ^^Foo).nosuchfield = 42
    }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, src, outputDir, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "no such field"
    }
    
    test("double pointer dereference in while loop (code gen fix)") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000
            %zeropage basicsafe
            main {
                uword[4] @shared @nosplit table

                sub count() -> ubyte {
                    ubyte num
                    ^^pointer temp = &table
                    while temp^^ != $0000 {
                        temp++
                        num++
                    }
                    return num
                }

                &ubyte probe = $02
                &ubyte poweroff = $f203

                sub start() {
                    table[0] = &probe
                    table[1] = &probe
                    table[2] = $0000
                    probe = count()
                    poweroff = 1
                }
            }""".trimIndent()
        val result = compileText(C64Target(), false, src, outputDir)!!
        val machine = result.simulate()
        machine.assertMemory(0x02, 0x02)
    }
    
    test("pointer-to-pointer struct field deref still double-derefs on 6502") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000
            %zeropage basicsafe
            main {
                struct S {
                    ^^pointer bar
                }

                &ubyte probe = $02
                &ubyte poweroff = $f203

                sub start() {
                    ^^S foo = memory("foo", 4, 0)
                    foo.bar = $2000
                    pokew($2000, $3000)
                    pointer result = foo.bar^^
                    probe = result as ubyte
                    poweroff = 1
                }
            }""".trimIndent()
        val result = compileText(C64Target(), false, src, outputDir)!!
        val machine = result.simulate()
        machine.assertMemory(0x02, 0x00)  // low byte of $3000
    }
    
    test("chain-1 derefLast write stores through followed pointer on 6502") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000
            %zeropage basicsafe
            main {
                struct S {
                    ^^pointer bar
                }

                &ubyte probe = $02
                &ubyte poweroff = $f203

                sub start() {
                    ^^S foo = memory("foo", 4, 0)
                    foo.bar = $2000
                    foo.bar^^ = $5678
                    probe = peekw($2000) as ubyte
                    poweroff = 1
                }
            }""".trimIndent()
        val result = compileText(C64Target(), false, src, outputDir)!!
        val machine = result.simulate()
        machine.assertMemory(0x02, 0x78)  // low byte of $5678
    }
    
    test("address of a fixed-address variable is stored as a full 32-bit pointer (IR)") {
        val src = $$"""
            main {
                &uword highreg = $dff1a0
                sub start() {
                    ^^uword p = &highreg
                    p[0] = 1
                }
            }""".trimIndent()
        val out = tempdir().toPath()
        compileText(VMTarget(), false, src, out, writeAssembly = true, assemble = true)!!
        val ir = out.toFile().listFiles()!!.single { it.name.endsWith(".p8ir") }.readText()
        ir.contains($$"#$dff1a0") shouldBe true
        ir.contains($$"#$f1a0") shouldBe false
    }
    
    test("address of a fixed-address variable is stored as a full 32-bit pointer (qemu68k)") {
        val src = $$"""
            main {
                &uword highreg = $dff1a0
                sub start() {
                    ^^uword p = &highreg
                    p[0] = 1
                }
            }""".trimIndent()
        val out = tempdir().toPath()
        compileText(Qemu68kTarget(), false, src, out, writeAssembly = true, assemble = false)!!
        val asm = out.toFile().listFiles()!!.single { it.name.endsWith(".asm") }.readText()
        val lines = asm.lines().map { it.trim() }
        lines.any { it.contains("#14676384") } shouldBe true
        lines.any { it.contains("#61856") } shouldBe false
    }
})
