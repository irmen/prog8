package prog8tests.ast

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.instanceOf
import prog8.ast.expressions.*
import prog8.ast.statements.Assignment
import prog8.ast.statements.Return
import prog8.ast.statements.VarDecl
import prog8.ast.statements.VarDeclType
import prog8.code.core.BaseDataType
import prog8.code.core.Position
import prog8.code.target.C64Target
import prog8.code.target.Cx16Target
import prog8.code.target.VMTarget
import prog8tests.helpers.ErrorReporterForTests
import prog8tests.helpers.compileText

class TestConst: FunSpec({

    val outputDir = tempdir().toPath()

    test("const folding multiple scenarios +/-") {
        val source = """
            main {
                const ubyte boardHeightC = 20
                const ubyte boardOffsetC = 3

                sub start() {
                    uword @shared load_location = 12345
                    word @shared llw = 12345
                    cx16.r0 = load_location + 8000 + 1000 + 1000
                    cx16.r2 = 8000 + 1000 + 1000 + load_location
                    cx16.r4 = load_location + boardOffsetC + boardHeightC - 1
                    cx16.r5s = llw - 900 - 999
                    cx16.r7s = llw - 900 + 999
                }
            }"""
        val result = compileText(C64Target(), true, source, outputDir, writeAssembly = false)!!
        // expected:
//        uword load_location
//        load_location = 12345
//        word llw
//        llw = 12345
//        cx16.r0 = load_location + 10000
//        cx16.r2 = load_location + 10000
//        cx16.r4 = load_location + 22
//        cx16.r5s = llw - 1899
//        cx16.r7s = llw + 99
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 10

        val addR0value = (stmts[4] as Assignment).value
        val binexpr0 = addR0value as BinaryExpression
        binexpr0.operator shouldBe "+"
        binexpr0.right shouldBe NumericLiteral(BaseDataType.UWORD, 10000.0, Position.DUMMY)
        val addR2value = (stmts[5] as Assignment).value
        val binexpr2 = addR2value as BinaryExpression
        binexpr2.operator shouldBe "+"
        binexpr2.right shouldBe NumericLiteral(BaseDataType.UWORD, 10000.0, Position.DUMMY)
        val addR4value = (stmts[6] as Assignment).value
        val binexpr4 = addR4value as BinaryExpression
        binexpr4.operator shouldBe "+"
        binexpr4.right shouldBe NumericLiteral(BaseDataType.UWORD, 22.0, Position.DUMMY)
        val subR5value = (stmts[7] as Assignment).value
        val binexpr5 = subR5value as BinaryExpression
        binexpr5.operator shouldBe "-"
        binexpr5.right shouldBe NumericLiteral(BaseDataType.WORD, 1899.0, Position.DUMMY)
        val subR7value = (stmts[8] as Assignment).value
        val binexpr7 = subR7value as BinaryExpression
        binexpr7.operator shouldBe "+"
        binexpr7.right shouldBe NumericLiteral(BaseDataType.WORD, 99.0, Position.DUMMY)
    }

    test("const folding multiple scenarios * and / (floats)") {
        val source = """
            %option enable_floats
            main {
                sub start() {
                    float @shared llw = 300.0
                    float @shared result
                    result = 9 * 2 * 10 * llw
                    result++
                    result = llw * 9 * 2 * 10
                    result++
                    result = llw / 30 / 3
                    result++
                    result = llw / 2 * 10
                    result++
                    result = llw * 90 / 5
                }
            }"""
        val result = compileText(C64Target(), true, source, outputDir, writeAssembly = false)!!
        // expected:
//        float llw
//        llw = 300.0
//        float result
//        result = llw * 180.0
//        result++
//        result = llw * 180.0
//        result++
//        result = llw / 90.0
//        result++
//        result = llw * 5.0
//        result++
//        result = llw * 18.0
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 13

        val mulR0Value = (stmts[3] as Assignment).value
        val binexpr0 = mulR0Value as BinaryExpression
        binexpr0.operator shouldBe "*"
        binexpr0.right shouldBe NumericLiteral(BaseDataType.FLOAT, 180.0, Position.DUMMY)
        val mulR1Value = (stmts[5] as Assignment).value
        val binexpr1 = mulR1Value as BinaryExpression
        binexpr1.operator shouldBe "*"
        binexpr1.right shouldBe NumericLiteral(BaseDataType.FLOAT, 180.0, Position.DUMMY)
        val divR2Value = (stmts[7] as Assignment).value
        val binexpr2 = divR2Value as BinaryExpression
        binexpr2.operator shouldBe "/"
        binexpr2.right shouldBe NumericLiteral(BaseDataType.FLOAT, 90.0, Position.DUMMY)
        val mulR3Value = (stmts[9] as Assignment).value
        val binexpr3 = mulR3Value as BinaryExpression
        binexpr3.operator shouldBe "*"
        binexpr3.right shouldBe NumericLiteral(BaseDataType.FLOAT, 5.0, Position.DUMMY)
        binexpr3.left shouldBe instanceOf<IdentifierReference>()
        val mulR4Value = (stmts[11] as Assignment).value
        val binexpr4 = mulR4Value as BinaryExpression
        binexpr4.operator shouldBe "*"
        binexpr4.right shouldBe NumericLiteral(BaseDataType.FLOAT, 18.0, Position.DUMMY)
        binexpr4.left shouldBe instanceOf<IdentifierReference>()
    }

    test("const folding multiple scenarios * and / (integers)") {
        val source = """
            main {
                sub start() {
                    word @shared llw = 300
                    cx16.r0s = 9 * 2 * 10 * llw
                    cx16.r1s = llw * 9 * 2 * 10
                    cx16.r2s = llw / 30 / 3
                    cx16.r3s = llw / 2 * 10
                    cx16.r4s = llw * 90 / 5     ; not optimized because of loss of integer division precision
                }
            }"""
        val result = compileText(C64Target(), true, source, outputDir, writeAssembly = false)!!
        // expected:
//        word llw
//        llw = 300
//        cx16.r0s = llw * 180
//        cx16.r1s = llw * 180
//        cx16.r2s = llw / 90
//        cx16.r3s = llw /2 *10
//        cx16.r4s = llw *90 /5
        val stmts = result.compilerAst.entrypoint.statements
        stmts.size shouldBe 8

        val mulR0Value = (stmts[2] as Assignment).value
        val binexpr0 = mulR0Value as BinaryExpression
        binexpr0.operator shouldBe "*"
        binexpr0.right shouldBe NumericLiteral(BaseDataType.WORD, 180.0, Position.DUMMY)
        val mulR1Value = (stmts[3] as Assignment).value
        val binexpr1 = mulR1Value as BinaryExpression
        binexpr1.operator shouldBe "*"
        binexpr1.right shouldBe NumericLiteral(BaseDataType.WORD, 180.0, Position.DUMMY)
        val divR2Value = (stmts[4] as Assignment).value
        val binexpr2 = divR2Value as BinaryExpression
        binexpr2.operator shouldBe "/"
        binexpr2.right shouldBe NumericLiteral(BaseDataType.WORD, 90.0, Position.DUMMY)
        val mulR3Value = (stmts[5] as Assignment).value
        val binexpr3 = mulR3Value as BinaryExpression
        binexpr3.operator shouldBe "*"
        binexpr3.right shouldBe NumericLiteral(BaseDataType.WORD, 10.0, Position.DUMMY)
        binexpr3.left shouldBe instanceOf<BinaryExpression>()
        val mulR4Value = (stmts[6] as Assignment).value
        val binexpr4 = mulR4Value as BinaryExpression
        binexpr4.operator shouldBe "/"
        binexpr4.right shouldBe NumericLiteral(BaseDataType.WORD, 5.0, Position.DUMMY)
        binexpr4.left shouldBe instanceOf<BinaryExpression>()
    }

    test("const folding and silently typecasted for initializervalues") {
        val sourcecode = """
            main {
                sub start() {
                    const ubyte TEST = 10
                    byte @shared x1 = TEST as byte + 1
                    byte @shared x2 = 1 + TEST as byte
                    ubyte @shared y1 = TEST + 1 as byte
                    ubyte @shared y2 = 1 as byte + TEST
                }
            }
        """
        val result = compileText(C64Target(), false, sourcecode, outputDir)!!
        val mainsub = result.compilerAst.entrypoint
        mainsub.statements.size shouldBe 10
        val declTest = mainsub.statements[0] as VarDecl
        val declX1 = mainsub.statements[1] as VarDecl
        val initX1 = mainsub.statements[2] as Assignment
        val declX2 = mainsub.statements[3] as VarDecl
        val initX2 = mainsub.statements[4] as Assignment
        val declY1 = mainsub.statements[5] as VarDecl
        val initY1 = mainsub.statements[6] as Assignment
        val declY2 = mainsub.statements[7] as VarDecl
        val initY2 = mainsub.statements[8] as Assignment
        mainsub.statements[9] shouldBe instanceOf<Return>()
        (declTest.value as NumericLiteral).number shouldBe 10.0
        declX1.value shouldBe null
        declX2.value shouldBe null
        declY1.value shouldBe null
        declY2.value shouldBe null
        (initX1.value as NumericLiteral).type shouldBe BaseDataType.BYTE
        (initX1.value as NumericLiteral).number shouldBe 11.0
        (initX2.value as NumericLiteral).type shouldBe BaseDataType.BYTE
        (initX2.value as NumericLiteral).number shouldBe 11.0
        (initY1.value as NumericLiteral).type shouldBe BaseDataType.UBYTE
        (initY1.value as NumericLiteral).number shouldBe 11.0
        (initY2.value as NumericLiteral).type shouldBe BaseDataType.UBYTE
        (initY2.value as NumericLiteral).number shouldBe 11.0
    }

    test("const pointer variable indexing works") {
        val src = """
main {
    sub start() {
        const uword ptr=$1000
        cx16.r0L = ptr[2]
        ptr[2] = cx16.r0L
    }
}
"""
        compileText(C64Target(), optimize = false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("advanced const folding of known library functions") {
        val src = """
%import floats
%import math
%import strings

main {
    sub start() {
        float fl = 1.2  ; no other assignments
        bool @shared result1 = strings.isdigit(math.diff(119, floats.floor(floats.deg(fl)) as ubyte))
        bool @shared result2 = strings.isdigit(119)
    }
}"""
        val result = compileText(Cx16Target(), true, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 6
        (st[0] as VarDecl).type shouldBe VarDeclType.CONST
        val assignv1 = (st[2] as Assignment).value
        val assignv2 = (st[4] as Assignment).value
        (assignv1 as NumericLiteral).number shouldBe 1.0
        (assignv2 as NumericLiteral).number shouldBe 0.0
    }

    test("const address-of memory mapped arrays") {
        val src = """
main {
    sub start() {
        &uword[30] @nosplit wb = $2000
        &uword[100] @nosplit array1 = $9e00
        &uword[30] @nosplit array2 = &array1[len(wb)]

        cx16.r0 = &array1           ; $9e00
        cx16.r1 = &array1[len(wb)]  ; $9e3c
        cx16.r2 = &array2           ; $9e3c
    }
}"""
        val result = compileText(Cx16Target(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 7
        ((st[0] as VarDecl).value as NumericLiteral).number shouldBe 0x2000
        ((st[1] as VarDecl).value as NumericLiteral).number shouldBe 0x9e00
        ((st[2] as VarDecl).value as NumericLiteral).number shouldBe 0x9e00 + 2 * 30
        ((st[3] as Assignment).value as NumericLiteral).number shouldBe 0x9e00
        ((st[4] as Assignment).value as NumericLiteral).number shouldBe 0x9e00 + 2 * 30
        ((st[5] as Assignment).value as NumericLiteral).number shouldBe 0x9e00 + 2 * 30
    }

    test("address of a memory mapped variable") {
        val src = """
main {
    sub start() {
        &ubyte mappedvar = 1000
        cx16.r0 = &mappedvar
        &ubyte[8] array = &mappedvar
        cx16.r0 = &array
        
        const uword HIGH_MEMORY_START = 40960
        &uword[20] @shared @nosplit wa = HIGH_MEMORY_START
    }
}"""
        val result = compileText(Cx16Target(), optimize = false, src, outputDir, writeAssembly = true)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 7
        val arrayDeclV = (st[2] as VarDecl).value
        (arrayDeclV as NumericLiteral).number shouldBe 1000.0
        val waDeclV = (st[5] as VarDecl).value
        (waDeclV as NumericLiteral).number shouldBe 40960.0
    }

    test("address of a const integer pointer array expression") {
        val src = """
main {
    sub start() {
        const uword buffer = 2000
        const long bufferl = 999999
        uword @shared addr = &buffer[2]
        long @shared addr2 = &bufferl[2]
        const uword width = 100
        uword @shared addr3 = &buffer[width]
        long @shared addr4 = &bufferl[width]
    }
}"""
        val result = compileText(Cx16Target(), true, src, outputDir, writeAssembly = true)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 12
        val assignAddr = (st[3] as Assignment).value as NumericLiteral
        assignAddr.number shouldBe 2002.0
        assignAddr.type shouldBe BaseDataType.UWORD
        val assignAddr2 = (st[5] as Assignment).value as NumericLiteral
        assignAddr2.number shouldBe 1000001.0
        assignAddr2.type shouldBe BaseDataType.LONG
        val assignAddr3 = (st[8] as Assignment).value as NumericLiteral
        assignAddr3.number shouldBe 2100
        assignAddr3.type shouldBe BaseDataType.UWORD
        val assignAddr4 = (st[10] as Assignment).value as NumericLiteral
        assignAddr4.number shouldBe 1000099.0
        assignAddr4.type shouldBe BaseDataType.LONG
    }

    test("out of range const byte and word give correct error (negative values)") {
        val src = """
main {
    sub start() {
        const byte MIN_BYTE = -129
        const word MIN_WORD = -32769
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(C64Target(), true, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "out of range"
        errors.errors[1] shouldContain "out of range"
    }

    test("out of range const byte and word give correct error (positive values)") {
        val src = """
main {
    sub start() {
        const byte MAX_BYTE = 128
        const word MAX_WORD = 32768
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(C64Target(), true, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "out of range"
        errors.errors[1] shouldContain "out of range"
    }

    test("out of range var byte and word give correct error") {
        val src = """
main {
    sub start() {
        byte @shared v_MIN_BYTE = -129
        word @shared v_MIN_WORD = -32769
        byte @shared v_MAX_BYTE = 128
        word @shared v_MAX_WORD = 32768
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(C64Target(), true, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 8
        errors.errors[0] shouldContain "out of range"
        errors.errors[2] shouldContain "out of range"
        errors.errors[4] shouldContain "out of range"
        errors.errors[6] shouldContain "out of range"
    }

    test("out of range const byte and word no errors with explicit cast if possible") {
        val src = """
main {
    sub start() {
        const byte MIN_BYTE = -129 as byte      ; still error
        const word MIN_WORD = -32769 as word    ; still error
        const byte MAX_BYTE = 128 as byte
        const word MAX_WORD = 32768 as word
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(C64Target(), true, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 4
        errors.errors[0] shouldContain (":4:31: const declaration needs a compile-time constant")
        errors.errors[1] shouldContain (":4:32: no cast available")
        errors.errors[2] shouldContain (":5:31: const declaration needs a compile-time constant")
        errors.errors[3] shouldContain (":5:32: no cast available")
    }

    test("out of range var byte and word no errors with explicit cast if possible") {
        val src = """
main {
    sub start() {
        byte @shared v_min_byte2 = -129 as byte     ; still error
        word @shared v_min_word2 = -32769 as word   ; still error
        byte @shared v_min_byte3 = 255 as byte
        word @shared v_min_word3 = 50000 as word
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(C64Target(), true, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain (":4:37: no cast available")
        errors.errors[1] shouldContain (":5:37: no cast available")
    }

    test("const bool with wrong value type gives error") {
        val src = """
main {
    sub start() {
        const bool TRUTH = 42
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(C64Target(), true, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain ("doesn't match target type bool")
    }

    test("const evaluation of signed bitwise operations") {
        val src = """
main {
    sub start() {
        byte @shared a = -1
        byte @shared b = -15
        ubyte @shared ub = 2
        const byte ca = -1
        const byte cb = -15
        const ubyte cub = 2

        print_ub( a & b )
        print_ub( a | b )
        print_ub( a ^ b )
        print_b( a << ub )
        print_b( a >> ub )
        print_ub( ca & cb )
        print_ub( ca | cb )
        print_ub( ca ^ cb )
        print_b( ca << cub )
        print_b( ca >> cub )

        word @shared aw = -1
        word @shared bw = -15
        uword @shared uw = 2
        const word caw = -1
        const word cbw = -15
        const uword cuw = 2

        print_uw( aw & bw )
        print_uw( aw | bw )
        print_uw( aw ^ bw )
        print_uw( caw & cbw )
        print_uw( caw | cbw )
        print_uw( caw ^ cbw )
        print_w( cbw << cuw )
        print_w( cbw >> cuw )
    }
    
    sub print_ub(ubyte v) {}
    sub print_b(byte v) {}
    sub print_uw(uword v) {}
    sub print_w(word v) {}
    
}"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null

    }

    test("const long with small values") {
        val src = """
main {
    sub start() {
        const long notkaputt = 42
        cx16.r0L = notkaputt
    }
}"""
        compileText(Cx16Target(), true, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("const string to pointer type compiles") {
        val src = """
main {
    sub start() {
        const ^^ubyte name = "irmen"
        thing(name)
    }
    
    sub thing(str x) {
        cx16.r0L++
    }
}"""
        compileText(VMTarget(), true, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("const long with large unsigned long values should be converted to signed longs") {
        val src = $$"""
main {
    sub start() {
        long @shared l1 = $e1fa84c6
        long @shared l2 = -1
        long @shared l3 = $ffffffff
        long @shared l4 = $7fffffff

        l1 ^= -1
        l2 ^= $ffffffff
        l3 ^= $7fffffff
    }
}"""
        compileText(Cx16Target(), true, src, outputDir, writeAssembly = false) shouldNotBe null
        val result = compileText(VMTarget(), true, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 12
        val a = st.filterIsInstance<Assignment>()
        (a[0].value as NumericLiteral).number shouldBe -503675706.0
        (a[1].value as NumericLiteral).number shouldBe -1.0
        (a[2].value as NumericLiteral).number shouldBe -1.0
        (a[3].value as NumericLiteral).number shouldBe 0x7fffffffL.toDouble()
        ((a[4].value as BinaryExpression).right as NumericLiteral).number shouldBe -1.0
        ((a[5].value as BinaryExpression).right as NumericLiteral).number shouldBe -1.0
        ((a[6].value as BinaryExpression).right as NumericLiteral).number shouldBe 0x7fffffffL.toDouble()
    }

    test("test const sizeof type casting") {
        val src = """
main {
  const uword LineSize   = sizeof(uword)
  const uword BufferSize = LineSize         ; or 400*LineSize

  sub start () {
  }
}"""
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }


    test("const struct sizes and offsets, also available in assembly code") {
        val src = """
main {

    struct Node {
        ubyte type
        uword value
        bool flag
    }

    sub start() {
       const ubyte size = sizeof(Node)
       const ubyte offset1 = offsetof(Node.type)
       const ubyte offset2 = offsetof(Node.value)
       const ubyte offset3 = offsetof(Node.flag)

        %asm {{
            lda  p8c_size
            lda  p8c_offset1
            lda  p8c_offset2
            lda  p8c_offset3
            lda  #size(p8t_Node)
            lda  #p8t_Node.p8v_type
            lda  #p8t_Node.p8v_value
            lda  #p8t_Node.p8v_flag
        }}
    }
}"""
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("const union sizes and offsets") {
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

    test("enum") {
        val src = """
main {

    enum Priority {
        LOW = 1,
        NORMAL,
        HIGH,
        EXTREME=255
    }

    sub start() {
    }
}"""

        val result = compileText(Cx16Target(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.allBlocks.first { it.name=="main" }.statements
        st.size shouldBe 5
        val c1 = st[0] as VarDecl
        val c2 = st[1] as VarDecl
        val c3 = st[2] as VarDecl
        val c4 = st[3] as VarDecl
        c1.name shouldBe "Priority::LOW"
        c2.name shouldBe "Priority::NORMAL"
        c3.name shouldBe "Priority::HIGH"
        c4.name shouldBe "Priority::EXTREME"
        c1.type shouldBe VarDeclType.CONST
        c2.type shouldBe VarDeclType.CONST
        c3.type shouldBe VarDeclType.CONST
        c4.type shouldBe VarDeclType.CONST
        (c1.value as NumericLiteral).number shouldBe 1.0
        (c2.value as NumericLiteral).number shouldBe 2.0
        (c3.value as NumericLiteral).number shouldBe 3.0
        (c4.value as NumericLiteral).number shouldBe 255.0
    }

    test("enum with invalid numbering") {
        val src = """
main {

    enum Priority {
        LOW = 1,
        NORMAL,
        HIGH,
        EXTREME=1
    }

    sub start() {
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain ("invalid enum sequence member value EXTREME")
    }

    test("double colon in name only allowed in desugared enum members") {
        val src = """
main {

    enum Priority::zzzz {
        LOW,
        NORMAL,
        HIGH,
        EXTREME
    }

    sub start() {
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain ("only enum members")
    }


    test("alias to enum member works") {
        val src = """
main {
    enum Priority { LOW, NORMAL, HIGH, EXTREME }

    alias myNormal = Priority::NORMAL
    alias chainedNormal = myNormal

    sub start() {
        ubyte @shared value1 = Priority::NORMAL
        ubyte @shared value2 = myNormal
        ubyte @shared value3 = chainedNormal
    }
}"""
        val result = compileText(Cx16Target(), false, src, outputDir, writeAssembly = false)!!
        val start = result.compilerAst.allBlocks.first { it.name == "main" }.statements.filterIsInstance<prog8.ast.statements.Subroutine>().first { it.name == "start" }
        val assignments = start.statements.filterIsInstance<Assignment>()
        val value1 = (assignments[0].value as? NumericLiteral)?.number
        val value2 = (assignments[1].value as? NumericLiteral)?.number
        val value3 = (assignments[2].value as? NumericLiteral)?.number
        value1 shouldBe 1.0
        value2 shouldBe 1.0
        value3 shouldBe 1.0
    }

    test("alias to whole enum works") {
        val src = """
main {
    enum Priority { LOW, NORMAL, HIGH, EXTREME }
    alias myEnum = Priority

    sub start() {
        ubyte @shared value1 = myEnum::NORMAL
        ubyte @shared value2 = myEnum::EXTREME
    }
}"""
        val result = compileText(Cx16Target(), false, src, outputDir, writeAssembly = false)!!
        val start = result.compilerAst.allBlocks.first { it.name == "main" }.statements.filterIsInstance<prog8.ast.statements.Subroutine>().first { it.name == "start" }
        val assignments = start.statements.filterIsInstance<Assignment>()
        (assignments[0].value as? NumericLiteral)?.number shouldBe 1.0
        (assignments[1].value as? NumericLiteral)?.number shouldBe 3.0
    }

    test("alias to whole enum with mixed explicit values works") {
        val src = """
main {
    enum Mixed { A=5, B, C=10, D }
    alias m = Mixed

    sub start() {
        ubyte @shared value1 = m::B
        ubyte @shared value2 = m::D
    }
}"""
        val result = compileText(Cx16Target(), false, src, outputDir, writeAssembly = false)!!
        val start = result.compilerAst.allBlocks.first { it.name == "main" }.statements.filterIsInstance<prog8.ast.statements.Subroutine>().first { it.name == "start" }
        val assignments = start.statements.filterIsInstance<Assignment>()
        (assignments[0].value as? NumericLiteral)?.number shouldBe 6.0
        (assignments[1].value as? NumericLiteral)?.number shouldBe 11.0
    }

    test("chained alias to whole enum works") {
        val src = """
main {
    enum Priority { LOW, NORMAL, HIGH, EXTREME }
    alias a = b
    alias b = Priority

    sub start() {
        ubyte @shared value = a::HIGH
    }
}"""
        val result = compileText(Cx16Target(), false, src, outputDir, writeAssembly = false)!!
        val start = result.compilerAst.allBlocks.first { it.name == "main" }.statements.filterIsInstance<prog8.ast.statements.Subroutine>().first { it.name == "start" }
        val assignments = start.statements.filterIsInstance<Assignment>()
        (assignments[0].value as? NumericLiteral)?.number shouldBe 2.0
    }

    test("alias to whole enum in another block works") {
        val src = """
main {
    alias x = other.Priority

    sub start() {
        ubyte @shared value = x::LOW
    }
}
other {
    enum Priority { LOW=7, HIGH }
}"""
        val result = compileText(Cx16Target(), false, src, outputDir, writeAssembly = false)!!
        val start = result.compilerAst.allBlocks.first { it.name == "main" }.statements.filterIsInstance<prog8.ast.statements.Subroutine>().first { it.name == "start" }
        val assignments = start.statements.filterIsInstance<Assignment>()
        (assignments[0].value as? NumericLiteral)?.number shouldBe 7.0
    }

    test("bare whole-enum alias without member is undefined") {
        val src = """
main {
    enum Priority { LOW, NORMAL, HIGH, EXTREME }
    alias myEnum = Priority

    sub start() {
        ubyte @shared value = myEnum
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors.any { it.contains("undefined symbol") } shouldBe true
    }

    test("alias to nonexistent enum member gives undefined error") {
        val src = """
main {
    enum Priority { LOW, NORMAL, HIGH, EXTREME }
    alias myBad = Priority::NONEXISTENT

    sub start() {
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "undefined symbol: Priority::NONEXISTENT"
    }

    test("double colon in name only allowed in desugared enum members 2") {
        val src = """
main {

    enum Priority {
        LOW,
        NORMAL,
        HIGH,
        EXT::REME
    }

    sub start() {
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain ("invalid enum member name")
    }

    test("const memory() - in array initializer") {
        val src = """
main {
    sub start() {
        const uword mem1 = memory("mem1", 10, 0)
        const uword mem2 = memory("mem2", 10, 0)
        uword[2] arr = [mem1, mem2]
        @(arr[0]) = 111
        @(arr[1]) = 222
    }
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(C64Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("const memory() - mixed with regular constants in array") {
        val src = """
main {
    sub start() {
        const uword mem1 = memory("mem1", 10, 0)
        const uword const1 = 1000
        pointer[3] arr = [mem1, const1, memory("mem2", 20, 0)]
    }
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(C64Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("const memory() - direct memory() calls in array") {
        val src = """
main {
    sub start() {
        pointer[3] arr = [memory("m1", 10, 0), memory("m2", 20, 0), memory("m3", 30, 0)]
    }
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(C64Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("const memory() - mixed with regular values in struct initializer") {
        val src = """
main {
    struct Mixed {
        pointer ptr
        uword value
    }
    
    sub start() {
        const pointer m = memory("struct_mem", 100, 0)
        const uword v = 5000
        ^^Mixed m1 = [m, v]
        ^^Mixed m2 = [memory("mem2", 50, 0), 1234]
    }
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(C64Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("const pointer arithmetic folding (byte type)") {
        val source = """
            main {
                const ^^ubyte bptr = $2000
                sub start() {
                    uword ptr2 = bptr + $10
                    cx16.r2 = ptr2
                }
            }
        """.trimIndent()
        val result = compileText(Cx16Target(), true, source, outputDir, writeAssembly = false)!!
        val startSub = result.compilerAst.entrypoint
        val vardecl = startSub.statements.filterIsInstance<VarDecl>().find { it.name == "ptr2" }!!
        val value = vardecl.value
        value shouldNotBe null
        value shouldBe instanceOf<NumericLiteral>()
        (value as NumericLiteral).number.toInt() shouldBe 0x2010 
    }

    test("const pointer indexing folding (byte type)") {
        val source = """
            main {
                const ^^ubyte byteptr = $2000
                sub start() {
                    cx16.r1L = byteptr[$1000]
                }
            }
        """.trimIndent()
        val result = compileText(Cx16Target(), true, source, outputDir, writeAssembly = false)!!
        val startSub = result.compilerAst.entrypoint
        val assignments = startSub.statements.filterIsInstance<Assignment>()

        // cx16.r1L = byteptr[$1000] -> should be peek($3000)
        val assign2 = assignments.find { (it.target.toExpression() as? IdentifierReference)?.nameInSource == listOf("cx16", "r1L") }!!
        var value2 = assign2.value
        if (value2 is TypecastExpression) value2 = value2.expression
        if (value2 is FunctionCallExpression) {
            value2.target.nameInSource shouldBe listOf("peek")
            (value2.args[0] as NumericLiteral).number.toInt() shouldBe 0x3000
        } else {
            ((value2 as DirectMemoryRead).addressExpression as NumericLiteral).number.toInt() shouldBe 0x3000
        }
    }

    test("const pointer address-of folding (byte type)") {
        val source = """
            main {
                const ^^ubyte bptr = $2000
                sub start() {
                    uword addr = &bptr[$1000]
                    cx16.r2 = addr
                }
            }
        """.trimIndent()
        val result = compileText(Cx16Target(), true, source, outputDir, writeAssembly = false)!!
        val startSub = result.compilerAst.entrypoint
        val vardecl = startSub.statements.filterIsInstance<VarDecl>().find { it.name == "addr" }!!
        val value = vardecl.value
        value shouldNotBe null
        value shouldBe instanceOf<NumericLiteral>()
        (value as NumericLiteral).number.toInt() shouldBe 0x3000
    }

    test("long const bitwise and keeps long type") {
        // Same as bitwise or test, but for AND
        val src = $$"""
main {
    sub start() {
        const long L1 = $ff0000
        const long L2 = $00ff00
        long @shared result = L1 & L2
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false, errors = ErrorReporterForTests())!!
        val st = result.compilerAst.entrypoint.statements
        val initAssign = st.filterIsInstance<Assignment>().find {
            val target = it.target.toExpression() as? IdentifierReference
            target?.nameInSource?.lastOrNull() == "result"
        }
        initAssign shouldNotBe null
        val initValue = initAssign!!.value as NumericLiteral
        initValue.type shouldBe BaseDataType.LONG
        initValue.number.toInt() shouldBe 0
    }

    test("long const bitwise xor keeps long type") {
        // Verify that XOR with overlapping bits between two LONG values stays LONG
        val src = $$"""
main {
    sub start() {
        const long L1 = $00ff0000
        const long L2 = $0000ff00
        long @shared result = L1 ^ L2
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false, errors = ErrorReporterForTests())!!
        val st = result.compilerAst.entrypoint.statements
        val initAssign = st.filterIsInstance<Assignment>().find {
            val target = it.target.toExpression() as? IdentifierReference
            target?.nameInSource?.lastOrNull() == "result"
        }
        initAssign shouldNotBe null
        val initValue = initAssign!!.value as NumericLiteral
        initValue.type shouldBe BaseDataType.LONG
        initValue.number.toInt() shouldBe 0x00ffff00
    }

    test("long const bitwise or keeps long type") {
        // Verify that LONG constants keep their type when OR'd,
        // even if the result fits in a smaller type.
        // Regression test: VariousCleanups was narrowing long consts to uword,
        // and ConstExprEvaluator.bitwiseOr was using optimalNumeric which also narrowed.
        val src = $$"""
main {
    sub start() {
        const long L1 = $0200
        const long L2 = $0004
        const long L3 = $00200000
        long @shared result = L1 | L2 | L3
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false, errors = ErrorReporterForTests())!!
        val st = result.compilerAst.entrypoint.statements
        val initAssign = st.filterIsInstance<Assignment>().find {
            val target = it.target.toExpression() as? IdentifierReference
            target?.nameInSource?.lastOrNull() == "result"
        }
        initAssign shouldNotBe null
        val initValue = initAssign!!.value as NumericLiteral
        initValue.type shouldBe BaseDataType.LONG
        initValue.number.toInt() shouldBe 0x00200204
    }

    test("untyped const integer defaults to long") {
        val src = """
main {
    const A = 42
    sub start() {}
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.allBlocks.first { it.name=="main" }.statements
        val decl = st[0] as VarDecl
        decl.datatype.base shouldBe BaseDataType.LONG
        (decl.value as NumericLiteral).number shouldBe 42.0
    }

    test("untyped const float infers float type") {
        val src = """
main {
    const PI = 3.14
    sub start() {}
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.allBlocks.first { it.name=="main" }.statements
        val decl = st[0] as VarDecl
        decl.datatype.base shouldBe BaseDataType.FLOAT
        (decl.value as NumericLiteral).number shouldBe 3.14
    }

    test("untyped const bool infers bool type") {
        val src = """
main {
    const FLAG = true
    sub start() {}
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.allBlocks.first { it.name=="main" }.statements
        val decl = st[0] as VarDecl
        decl.datatype.base shouldBe BaseDataType.BOOL
        (decl.value as NumericLiteral).number shouldBe 1.0
    }

    test("untyped const memory() infers pointer type") {
        val src = """
main {
    const M = memory("screen", 1000, 0)
    sub start() {}
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("untyped const integer chain defaults to long") {
        val src = """
main {
    const A = 42
    const B = A + 1
    sub start() {}
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.allBlocks.first { it.name=="main" }.statements
        val declA = st[0] as VarDecl
        val declB = st[1] as VarDecl
        declA.datatype.base shouldBe BaseDataType.LONG
        declB.datatype.base shouldBe BaseDataType.LONG
    }

    test("untyped long const narrows to uword without loss") {
        val src = """
main {
    const SIZE = 8191
    sub start() {
        uword @shared value = SIZE
    }
}
"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("untyped const char literal defaults to long") {
        val src = """
main {
    const CH = 'a'
    sub start() {}
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.allBlocks.first { it.name=="main" }.statements
        val decl = st[0] as VarDecl
        decl.datatype.base shouldBe BaseDataType.LONG
        (decl.value as NumericLiteral).number shouldBe 97.0
    }

    test("untyped const large integer defaults to long") {
        val src = """
main {
    const LARGE = 1000000000
    sub start() {}
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.allBlocks.first { it.name=="main" }.statements
        val decl = st[0] as VarDecl
        decl.datatype.base shouldBe BaseDataType.LONG
        (decl.value as NumericLiteral).number shouldBe 1000000000.0
    }

    test("untyped const negative integer defaults to long") {
        val src = """
main {
    const NEG = -5
    sub start() {}
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.allBlocks.first { it.name=="main" }.statements
        val decl = st[0] as VarDecl
        decl.datatype.base shouldBe BaseDataType.LONG
        (decl.value as NumericLiteral).number shouldBe -5.0
    }

    test("mixed type bitwise operations promote to widest type") {
        // Regression test: ubyte | long was truncated to ubyte instead of promoting to long.
        // This caused MEMF_CHIP (ubyte) | MEMF_CLEAR (long) to lose the MEMF_CLEAR flag.
        val src = $$"""
main {
    sub start() {
        const ubyte SMALL = $02
        const long BIG = $00010000
        long @shared result_or = SMALL | BIG
        long @shared result_and = (SMALL | BIG) & $00010002
        long @shared result_xor = SMALL ^ BIG
    }
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false, errors = ErrorReporterForTests())!!
        val st = result.compilerAst.entrypoint.statements

        val orAssign = st.filterIsInstance<Assignment>().find {
            (it.target.toExpression() as? IdentifierReference)?.nameInSource?.lastOrNull() == "result_or"
        }
        orAssign shouldNotBe null
        val orValue = orAssign!!.value as NumericLiteral
        orValue.type shouldBe BaseDataType.LONG
        orValue.number.toInt() shouldBe 0x00010002

        val andAssign = st.filterIsInstance<Assignment>().find {
            (it.target.toExpression() as? IdentifierReference)?.nameInSource?.lastOrNull() == "result_and"
        }
        andAssign shouldNotBe null
        val andValue = andAssign!!.value as NumericLiteral
        andValue.type shouldBe BaseDataType.LONG
        andValue.number.toInt() shouldBe 0x00010002

        val xorAssign = st.filterIsInstance<Assignment>().find {
            (it.target.toExpression() as? IdentifierReference)?.nameInSource?.lastOrNull() == "result_xor"
        }
        xorAssign shouldNotBe null
        val xorValue = xorAssign!!.value as NumericLiteral
        xorValue.type shouldBe BaseDataType.LONG
        xorValue.number.toInt() shouldBe 0x00010002
    }
    
    test("explicit typed const still works unchanged") {
        val src = """
main {
    const ubyte X = 5
    const float PI = 3.14
    const bool FLAG = true
    sub start() {}
}"""
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.allBlocks.first { it.name=="main" }.statements
        (st[0] as VarDecl).datatype.base shouldBe BaseDataType.UBYTE
        (st[1] as VarDecl).datatype.base shouldBe BaseDataType.FLOAT
        (st[2] as VarDecl).datatype.base shouldBe BaseDataType.BOOL
    }

    test("const initialized by inline sub call with constant arguments") {
        val src = """
main {
    inline sub BIT(ubyte shift) -> uword {
        return 1 << shift
    }
    inline sub BIT2(ubyte shift) -> uword {
        return BIT(shift) + 1
    }
    const uword foo = BIT(3)
    const uword bar = BIT2(3)
    sub start() { }
}"""
        val result = compileText(Cx16Target(), true, src, outputDir, writeAssembly = false)!!
        val decls = result.compilerAst.allBlocks.first { it.name == "main" }.statements.filterIsInstance<VarDecl>()
        decls.first { it.name == "foo" }.let {
            it.type shouldBe VarDeclType.CONST
            (it.value as NumericLiteral).number shouldBe 8.0
        }
        decls.first { it.name == "bar" }.let {
            it.type shouldBe VarDeclType.CONST
            (it.value as NumericLiteral).number shouldBe 9.0
        }
    }

    test("const initialized by inline sub call with non-constant argument fails") {
        val src = """
main {
    inline sub BIT(ubyte shift) -> uword {
        return 1 << shift
    }
    ubyte @shared shiftvar = 3
    const uword bad = BIT(shiftvar)
    sub start() { }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), true, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "const declaration needs a compile-time constant initializer value"
    }
})
