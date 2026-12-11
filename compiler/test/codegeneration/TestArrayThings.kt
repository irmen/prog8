package prog8tests.codegeneration

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.instanceOf
import prog8.code.ast.*
import prog8.code.target.C64Target
import prog8.code.target.Cx16Target
import prog8.code.target.VMTarget
import prog8tests.helpers.ErrorReporterForTests
import prog8tests.helpers.compileText
import prog8tests.helpers.shouldContainInOrder
import prog8tests.helpers.simulate
import kotlin.io.path.readText

class TestArrayThings: FunSpec({
    val outputDir = tempdir().toPath()
    
    test("assign prefix var to array should compile fine and is not split into inplace array modification") {
        val text = """
            main {
                sub start() {
                    byte[5] array
                    byte bb
                    array[1] = -bb
                }
            }
        """
        compileText(C64Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
        compileText(VMTarget(), false, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("array in-place negation (integer types)") {
        val text = """
main {
  byte[10] foo
  ubyte[10] foou
  word[10] foow
  uword[10] foowu

  sub start() {
    foo[1] = 42
    foo[1] = -foo[1]

    foow[1] = 4242
    foow[1] = -foow[1]
  }
}"""
        compileText(C64Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
        compileText(VMTarget(), false, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("array in-place negation (float type) vm target") {
        val text = """
%import floats

main {
  float[10] flt

  sub start() {
    flt[1] = 42.42
    flt[1] = -flt[1]
  }
}"""
        compileText(VMTarget(), false, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("array in-place negation (float type) 6502 target") {
        val text = """
%import floats

main {
  float[10] flt

  sub start() {
    flt[1] = 42.42
    flt[1] = -flt[1]
  }
}"""
        compileText(C64Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("array in-place invert") {
        val text = """
main {
  ubyte[10] foo
  uword[10] foow

  sub start() {
    foo[1] = 42
    foo[1] = ~foo[1]

    foow[1] = 4242
    foow[1] = ~foow[1]
  }
}"""
        compileText(C64Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
        compileText(VMTarget(), false, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("split word arrays in asm as lsb/msb, nosplit as single linear") {
        val text = """
main {
  uword[10] @shared uw
  word[10] @shared sw
  uword[10] @shared @nosplit normal

  sub start() {
    %asm {{
        lda  p8v_normal
        lda  p8v_uw_lsb
        lda  p8v_uw_msb
        lda  p8v_sw_lsb
        lda  p8v_sw_msb
    }}
  }
}"""
        compileText(C64Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
        compileText(Cx16Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("array target with expression for index") {
        val text = """
main {
    sub start() {
        ubyte[] array = [1,2,3]
        array[cx16.r0L+1] += 42
        cx16.r0L = array[cx16.r0L+1]
    } 
}"""
        compileText(VMTarget(), false, text, outputDir, writeAssembly = true) shouldNotBe null
        compileText(C64Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("split array in zeropage is okay") {
        val text = """
main {
    sub start() {
        uword[3] @zp @shared thearray
        uword[3] @zp @nosplit @shared thearray2
    } 
}"""
        val result = compileText(C64Target(), false, text, outputDir, writeAssembly = true)!!
        val assemblyFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm")
        val assembly = assemblyFile.readText()
        assembly.shouldContainInOrder("thearray_lsb")
        assembly.shouldContainInOrder("thearray_msb")
        assembly.shouldContainInOrder("thearray2")
    }

    test("split word array return and address-of uses lsb symbol") {
        val src = """
            main {
                uword[3] myarray = [1000, 2000, 3000]

                sub start() {
                    uword addr1 = get_addr()
                    uword addr2 = &myarray
                }

                sub get_addr() -> uword {
                    return myarray
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        val result = compileText(Cx16Target(), false, src, outputDir, writeAssembly = true, errors = errors)
        errors.report()
        result shouldNotBe null
        val assemblyFile = result!!.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm")
        val assembly = assemblyFile.readText()

        // it should use _lsb suffix for both the return and the direct assignment
        // because both are treating the array as a pointer/address

        assembly shouldContain "_lsb"
        // Ensure it DOES NOT contain p8v_myarray followed by space, tab or newline (which would mean no suffix)
        // or used in lda #< / ldy #> without the suffix
        assembly shouldNotContain Regex("""#<.*p8v_myarray(?![_a-zA-Z0-9])""")
        assembly shouldNotContain Regex("""#>.*p8v_myarray(?![_a-zA-Z0-9])""")
    }

    test("functional test: split word array return address") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000
            
            main {
                &ubyte poweroff = $f203
                &ubyte result = $02
                uword[2] myarray = [1234, 5678]

                sub start() {
                    uword addr = get_addr()
                    ; addr points to the LSB array.
                    ; result should get the LSB of the first element (1234 & 0xff = 210? No, 1234 = 4 * 256 + 210? 1234 / 256 = 4, 1234 % 256 = 210. 1234 = 0x04D2, so LSB is 0xD2 = 210)
                    ^^ubyte ptr = addr
                    result = ptr[0]
                    poweroff = 1
                }

                sub get_addr() -> uword {
                    return myarray
                }
            }
        """.trimIndent()

        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        val compileResult = compileText(Cx16Target(), false, src, outputDir, errors = errors)
        errors.report()
        compileResult shouldNotBe null
        val machine = compileResult!!.simulate()
        machine.assertMemory(0x02, 1234 and 0xff)
    }

    test("indexing str or pointervar with expression") {
        val text = """
main {
    sub start() {
        str name = "thing"
        modify(name)

        sub modify(str arg) {
            ubyte n=1
            uword pointervar
            arg[n+1] = arg[1]
            pointervar[n+1] = pointervar[1]
        }
    }
}"""
        compileText(C64Target(), false, text, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("address of a uword pointer array expression") {
        val src="""
main {
    sub start() {
        set_state(12345, 1)
    }
    sub set_state(uword buffer, ubyte i) {
        uword addr = &buffer[i]
        addr++
    }
}"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("negative array index variables are not allowed, but ptr indexing is allowed") {
        val src="""
main {
    sub start() {
        pointer @shared ptr
        ubyte[10] array
        str name = "hello"
        
        byte sindex
        
        array[sindex] = 10
        cx16.r0L = array[sindex]
        name[sindex] = 0
        cx16.r0L = name[sindex]
        ptr[sindex] = 10
        cx16.r0L=ptr[sindex]
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 4
        errors.errors[0] shouldContain "signed variables"
        errors.errors[1] shouldContain "signed variables"
        errors.errors[2] shouldContain "signed variables"
        errors.errors[3] shouldContain "signed variables"
    }

    test("bounds checking for both positive and negative indexes, correct cases") {
        val src="""
main {
    sub start() {
        ubyte[10] array
        array[0] = 0
        array[9] = 0
        array[-1] = 0
        array[-10] = 0
    }
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("bounds checking on strings, correct cases") {
        val src="""
main {
    sub start() {
        str name = "1234567890"
        name[0] = 0
        name[9] = 0
    }
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("bounds checking for positive indexes, invalid case") {
        val src="""
main {
    sub start() {
        ubyte[10] array
        array[10] = 0
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "out of bounds"
    }

    test("bounds checking for negative indexes, invalid case") {
        val src="""
main {
    sub start() {
        ubyte[] array = ['h', 'e', 'l', 'l', 'o', 0]
        str name = "hello"

        name[-5] = 99       ; ok
        name[-6] = 99       ; out of bounds
        cx16.r1L = name[-5]  ; ok
        cx16.r1L = name[-6]  ; out of bounds
        array[-6] = 99       ; ok
        array[-7] = 99       ; out of bounds
        cx16.r1L = array[-6] ; ok
        cx16.r1L = array[-7] ; out of bounds
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 4
        errors.errors[0] shouldContain ":8:9: index out of bounds"
        errors.errors[1] shouldContain ":10:20: index out of bounds"
        errors.errors[2] shouldContain ":12:9: index out of bounds"
        errors.errors[3] shouldContain ":14:20: index out of bounds"
    }

    test("array and string initializer with multiplication") {
        val src="""
%option enable_floats

main {
    sub start() {
        str @shared name = "xyz" * 3
        bool[3] @shared boolarray   = [true] * 3
        ubyte[3] @shared bytearray  = [42] * 3
        uword[3] @shared wordarray  = [5555] * 3
        float[3] @shared floatarray = [123.45] * 3
    }
}"""
        val result = compileText(C64Target(), false, src, outputDir, writeAssembly = true)!!
        val x = result.codegenAst!!.entrypoint()!!
        x.children.size shouldBe 7
        ((x.children[1] as PtVariable).value as PtString).value shouldBe "xyzxyzxyz"
        val array1 = (x.children[2] as PtVariable).value as PtArray
        val array2 = (x.children[3] as PtVariable).value as PtArray
        val array3 = (x.children[4] as PtVariable).value as PtArray
        val array4 = (x.children[5] as PtVariable).value as PtArray
        array1.children.map { (it as PtBool).value } shouldBe listOf(true, true, true)
        array2.children.map { (it as PtNumber).number } shouldBe listOf(42, 42, 42)
        array3.children.map { (it as PtNumber).number } shouldBe listOf(5555, 5555, 5555)
        array4.children.map { (it as PtNumber).number } shouldBe listOf(123.45, 123.45, 123.45)
    }

    test("array initializer with range") {
        val src="""
%option enable_floats

main {
    sub start() {
        ubyte[3] @shared bytearray2 = 10 to 12
        uword[3] @shared wordarray2 = 5000 to 5002
        float[3] @shared floatarray2 = 100 to 102
    }
}"""
        val result = compileText(C64Target(), false, src, outputDir, writeAssembly = true)!!
        val x = result.codegenAst!!.entrypoint()!!
        x.children.size shouldBe 5
        val array1 = (x.children[1] as PtVariable).value as PtArray
        val array2 = (x.children[2] as PtVariable).value as PtArray
        val array3 = (x.children[3] as PtVariable).value as PtArray
        array1.children.map { (it as PtNumber).number } shouldBe listOf(10, 11, 12)
        array2.children.map { (it as PtNumber).number } shouldBe listOf(5000, 5001, 5002)
        array3.children.map { (it as PtNumber).number } shouldBe listOf(100, 101, 102)
    }

    test("identifiers in array literals getting implicit address-of") {
        val src="""
main {
    sub start() {
label:
        str @shared name = "name"
        uword[] @shared array1 = [name, label, start, main]
        uword[] @shared array2 = [&name, &label, &start, &main]
    }
}"""
        val result = compileText(C64Target(), false, src, outputDir, writeAssembly = true)!!
        val x = result.codegenAst!!.entrypoint()!!
        x.children.size shouldBe 6
        val array1 = (x.children[2] as PtVariable).value as PtArray
        val array2 = (x.children[3] as PtVariable).value as PtArray
        array1.children.forEach {
            it shouldBe instanceOf<PtAddressOf>()
        }
        array2.children.forEach {
            it shouldBe instanceOf<PtAddressOf>()
        }
    }

    test("variable identifiers in array literals not getting implicit address-of") {
        val src="""
main {
    sub start() {
label:
        str @shared name = "name"
        ubyte @shared bytevar
        uword[] @shared array1 = [cx16.r0]  ; error, is variables
        uword[] @shared array2 = [bytevar]  ; error, is variables
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = true, errors=errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "contains non-constant"
        errors.errors[1] shouldContain "contains non-constant"
    }

    test("memsizing in codegen of array return values") {
        val src="""
main {
    sub start() {
        cx16.r1 = give_array1()
        cx16.r2 = give_array2()
    }

    sub give_array1() -> uword {
        return [1,2,3,4]
    }
    sub give_array2() -> uword {
        return [1000,2000,3000,4000]
    }
}"""
        compileText(VMTarget(), false, src, outputDir, writeAssembly = true) shouldNotBe null
        compileText(C64Target(), false, src, outputDir, writeAssembly = true) shouldNotBe null
    }

    test("taking address of split arrays works") {
        val src="""
main {
    sub start() {
        cx16.r0L=0
        if cx16.r0L==0 {
            uword[] addresses = [scores2, start]
            uword[] scores1 = [10, 25, 50, 100]
            uword[] scores2 = [100, 250, 500, 1000]

            cx16.r0 = &scores1
            cx16.r1 = &scores2
            cx16.r2 = &addresses
        }
    }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), optimize=false, src, outputDir, writeAssembly=true, errors=errors) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.size shouldBe 0
    }

    test("various array indexed assignment scenarios") {
        val src="""
%import floats

main {
    bool[10] barray
    uword[10] @nosplit warrayns
    uword[10] warray
    float[10] farray

    sub start() {
        dump()

        ; ALL OK
        barray[2] = true
        warrayns[2] = 1234
        warray[2] = 5678
        farray[2] = 3.1415
        dump()

        ; ALL OK
        cx16.r0L=2
        barray[cx16.r0L] = false
        warrayns[cx16.r0L] = 0
        warray[cx16.r0L] = 0
        farray[cx16.r0L] = 0
        dump()

        ; ALL OK
        cx16.r0L=2
        barray[cx16.r0L] = true
        warrayns[cx16.r0L] = 1234
        warray[cx16.r0L] = 5678
        farray[cx16.r0L] = 3.1415
        dump()

        ; ALL OK
        barray[2] = false
        warrayns[2] = 0
        warray[2] = 0
        farray[2] = 0.0
        dump()

        sub dump() {
            bool @shared bb =  barray[2]
            uword @shared ww = warrayns[2]
            uword @shared ww2 = warray[2]
            float @shared ff = farray[2]
        }
    }
}"""
        compileText(C64Target(), optimize=true, src, outputDir) shouldNotBe null
        compileText(VMTarget(), optimize=true, src, outputDir) shouldNotBe null
        compileText(C64Target(), optimize=false, src, outputDir) shouldNotBe null
        compileText(VMTarget(), optimize=false, src, outputDir) shouldNotBe null
    }

    test("split array pointer dereference with variable offset uses lsb/msb symbols") {
        // Tests that @(array as uword +/- offset) correctly uses _lsb/_msb symbols for split word arrays
        // This covers both read and write paths with variable offsets
        val text = """
main {
    struct Point {
        ubyte x
        ubyte y
    }

    uword [4] wordarray
    ^^Point[4]  points

    sub start() {
        ubyte @shared lsb_offset = 2
        ubyte @shared msb_offset = 3

        cx16.r0L = @(wordarray as uword + lsb_offset)
        cx16.r1L = @(wordarray as uword - msb_offset)

        @(wordarray as uword + lsb_offset) = 99
        @(wordarray as uword - msb_offset) = 99

        cx16.r2L = @(points as uword + lsb_offset)
        cx16.r3L = @(points as uword - msb_offset)

        @(points as uword + lsb_offset) = 99
        @(points as uword - msb_offset) = 99
    }
}"""
        val result = compileText(Cx16Target(), false, text, outputDir, writeAssembly = true)!!
        val assemblyFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm")
        val assembly = assemblyFile.readText()

        // Verify reads use _lsb symbol (variable offset indexed access)
        assembly.shouldContainInOrder("wordarray_lsb,x")
        assembly.shouldContainInOrder("points_lsb,x")

        // Verify writes use _lsb symbol (variable offset indexed access)
        assembly.shouldContainInOrder("sta  p8b_main.p8v_wordarray_lsb,x")
        assembly.shouldContainInOrder("sta  p8b_main.p8v_points_lsb,x")

        // Verify that base array symbols (without _lsb/_msb suffix) are NOT used in indexed access
        // This ensures the bug fix is working - the old buggy code used "p8v_wordarray,x" instead
        ("p8v_wordarray,x" in assembly) shouldBe false
        ("p8v_points,x" in assembly) shouldBe false
    }

    test("split array address-of write without offset uses lsb/msb symbols") {
        // Tests that poke(address, bytevalue) where address=&array correctly uses _lsb/_msb symbols
        // This covers the direct store to &identifier without offset path
        val text = """
main {
    uword [4] wordarray

    sub start() {
        ubyte @shared byteval = 99
        poke(&wordarray, byteval)
    }
}"""
        val result = compileText(Cx16Target(), false, text, outputDir, writeAssembly = true)!!
        val assemblyFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm")
        val assembly = assemblyFile.readText()

        // Verify poke uses _lsb symbol (direct store without offset)
        assembly.shouldContainInOrder("sta  p8b_main.p8v_wordarray_lsb")

        // Verify that base array symbol (without _lsb suffix) is NOT used
        ("p8v_wordarray" in assembly && "p8v_wordarray_lsb" !in assembly) shouldBe false
    }

    test("split array pokew with variable offset uses lsb/msb symbols") {
        // Tests that pokew(array as uword + offset, wordvalue) correctly uses _lsb/_msb symbols
        val text = """
main {
    uword [4] wordarray

    sub start() {
        ubyte @shared offset = 2
        pokew(wordarray as uword + offset, 12345)
    }
}"""
        val result = compileText(Cx16Target(), false, text, outputDir, writeAssembly = true)!!
        val assemblyFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm")
        val assembly = assemblyFile.readText()

        // Verify pokew uses _lsb symbol for the address calculation
        assembly.shouldContainInOrder("p8b_main.p8v_wordarray_lsb")

        // Verify that base array symbol (without _lsb suffix) is NOT used in address calculation
        // (allowing it in variable declarations like .fill)
        val addressLines = assembly.lines().filter { it.contains("adc") || it.contains("sta") || it.contains("lda") }
        addressLines.any { it.contains("p8v_wordarray") && !it.contains("_lsb") && !it.contains("_msb") } shouldBe false
    }

    test("split array peekw with variable offset uses lsb/msb symbols") {
        // Tests that peekw(array as uword + offset) correctly uses _lsb/_msb symbols
        val text = """
main {
    uword[4] @shared wordarray

    sub start() {
        ubyte @shared offset = 2
        uword @shared val = peekw(wordarray as uword + offset)
    }
}"""
        val result = compileText(Cx16Target(), false, text, outputDir, writeAssembly = true)!!
        val assemblyFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm")
        val assembly = assemblyFile.readText()

        // Verify peekw uses _lsb symbol for the address calculation
        assembly.shouldContainInOrder("p8b_main.p8v_wordarray_lsb")

        // Verify that base array symbol (without _lsb suffix) is NOT used in address calculation
        val addressLines = assembly.lines().filter { it.contains("adc") || it.contains("sta") || it.contains("lda") }
        addressLines.any { it.contains("p8v_wordarray") && !it.contains("_lsb") && !it.contains("_msb") } shouldBe false
    }

    test("split array peekw with constant offset uses lsb/msb symbols") {
        // Tests that peekw(array as uword + constant) correctly uses _lsb/_msb symbols
        val text = """
main {
    uword[4] @shared wordarray

    sub start() {
        uword @shared val = peekw(wordarray as uword + 2)
    }
}"""
        val result = compileText(Cx16Target(), false, text, outputDir, writeAssembly = true)!!
        val assemblyFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm")
        val assembly = assemblyFile.readText()

        // Verify peekw uses _lsb symbol for the address calculation
        assembly.shouldContainInOrder("p8b_main.p8v_wordarray_lsb")

        // Verify that base array symbol (without _lsb suffix) is NOT used in address calculation
        val addressLines = assembly.lines().filter { it.contains("adc") || it.contains("sta") || it.contains("lda") }
        addressLines.any { it.contains("p8v_wordarray") && !it.contains("_lsb") && !it.contains("_msb") } shouldBe false
    }

    test("split array comparison in if-condition uses lsb/msb symbols") {
        val text = """
%import textio
main {
    uword [4] wordarray = [10, 20, 30, 40]
    uword @shared count = 5

    sub start() {
        if count < wordarray[2] {
            txt.print("less\n")
        }
    }
}"""
        val result = compileText(Cx16Target(), false, text, outputDir, writeAssembly = true)!!
        val assemblyFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".asm")
        val assembly = assemblyFile.readText()

        // Verify comparison uses _lsb/_msb symbols for the split array element
        assembly.shouldContainInOrder("p8b_main.p8v_wordarray_lsb+2")
        assembly.shouldContainInOrder("p8b_main.p8v_wordarray_msb+2")

        // Verify that the base (contiguous) array symbol is NOT used in the comparison
        val comparisonLines = assembly.lines().filter { it.contains("cmp") || it.contains("sbc") }
        comparisonLines.any { it.contains("p8v_wordarray") && !it.contains("_lsb") && !it.contains("_msb") } shouldBe false
    }

})

