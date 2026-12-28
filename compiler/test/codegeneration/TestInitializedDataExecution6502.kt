package prog8tests.codegeneration

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import prog8.code.core.ICompilationTarget
import prog8.code.target.C64Target
import prog8.code.target.Cx16Target
import prog8tests.helpers.compileText
import prog8tests.helpers.simulate
import razorvine.ksim65.testing.TestMachine


/**
 * Reads initialized static (non-zeropage) variables back from ram after running the compiled code in
 * ksim65, on both 6502 backends, so a data layout that disagrees with the compiler's size model shows
 * up as a wrong byte rather than only as unexpected assembly text.  Complements the assembly-level
 * checks in TestVariables, TestNewCodegenBugs and TestM68kInitializedData.
 */
class TestInitializedDataExecution6502 : FunSpec({
    val outputDir = tempdir().toPath()

    class Variant(val label: String, val target: ICompilationTarget, val newCodegen: Boolean)
    val variants = listOf(C64Target(), Cx16Target()).flatMap { target ->
        listOf(false, true).map { new ->
            Variant("${target.name} ${if (new) "newcodegen" else "classic"}", target, new)
        }
    }

    fun TestMachine.bytesAt(address: Int, count: Int): List<Int> =
        (0 until count).map { ram[it + address].toInt() and 0xff }

    fun run(source: String, optimize: Boolean = true, check: TestMachine.(Variant) -> Unit) {
        for (variant in variants) {
            val result = compileText(variant.target, optimize, source, outputDir, newCodegen = variant.newCodegen)!!
            val machine = result.simulate(maxCycles = 200_000)
            withClue("variant ${variant.label}: ") { machine.check(variant) }
        }
    }

    test("initialized non-zeropage scalars keep their values, including adjacent longs") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000

            main {
                &ubyte poweroff = $f203
                &long outFirst = $3000
                &ubyte outB1 = $3004
                &uword outW1 = $3005
                &word outW2 = $3007
                &byte outB2 = $3009
                &long outSecond = $300a
                &bool outFlag = $300e
                &pointer outPtr = $300f
                &uword outDerived = $3011
                &bool outAddrLong = $3013
                &bool outAddrWord = $3014
                &bool outAddrBool = $3015

                long @nozp @shared first = $12345678
                ubyte @nozp @shared b1 = $9a
                uword @nozp @shared w1 = $bcbd
                word @nozp @shared w2 = -1234
                byte @nozp @shared b2 = -42
                long @nozp @shared second = -$01020304
                bool @nozp @shared flag = true
                pointer @nozp @shared ptr = $2000
                uword @nozp @shared derived = w1

                sub start() {
                    outFirst = first
                    outB1 = b1
                    outW1 = w1
                    outW2 = w2
                    outB2 = b2
                    outSecond = second
                    outFlag = flag
                    outPtr = ptr
                    outDerived = derived
                    outAddrLong = peekl(&second) == -$01020304
                    outAddrWord = peekw(&w1) == $bcbd
                    outAddrBool = peek(&flag) == 1
                    poweroff = 1
                }
            }
        """.trimIndent()

        run(src) {
            bytesAt(0x3000, 4) shouldBe listOf(0x78, 0x56, 0x34, 0x12)
            bytesAt(0x3004, 1) shouldBe listOf(0x9a)
            bytesAt(0x3005, 2) shouldBe listOf(0xbd, 0xbc)
            bytesAt(0x3007, 2) shouldBe listOf(0x2e, 0xfb)
            bytesAt(0x3009, 1) shouldBe listOf(0xd6)
            bytesAt(0x300a, 4) shouldBe listOf(0xfc, 0xfc, 0xfd, 0xfe)
            bytesAt(0x300e, 4) shouldBe listOf(0x01, 0x00, 0x20, 0xbd)
            bytesAt(0x3012, 1) shouldBe listOf(0xbc)
            bytesAt(0x3013, 3) shouldBe listOf(0x01, 0x01, 0x01)
        }
    }

    test("initialized arrays keep the element width the compiler assumes") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000

            main {
                &ubyte poweroff = $f203
                &ubyte outBytes2 = $3000
                &uword outWords1 = $3001
                &uword outNwords1 = $3003
                &long outLongs3 = $3005
                &byte outNegb1 = $3009
                &ubyte outBytesIdx = $300a
                &long outLongsIdx = $300b
                &uword outWordsIdx = $300f
                &long outPeekBytes = $3011
                &bool outAddrElem = $3015
                &bool outAddrNosplit = $3016

                ubyte[5] @shared bytes = [10, 20, 30, 40, 50]
                uword[4] @shared words = [$1122, $3344, $5566, $7788]
                uword[3] @nosplit @shared nwords = [$aabb, $ccdd, $eeff]
                long[4] @shared longs = [$11223344, -$77665544, 0, $55667788]
                byte[3] @shared negb = [-1, -42, 127]
                ubyte @nozp @shared idx = 1
                ubyte @nozp @shared idx3 = 3

                sub start() {
                    outBytes2 = bytes[2]
                    outWords1 = words[1]
                    outNwords1 = nwords[1]
                    outLongs3 = longs[idx3]
                    outNegb1 = negb[1]
                    outBytesIdx = bytes[idx]
                    outLongsIdx = longs[idx]
                    outWordsIdx = words[idx]
                    outPeekBytes = peekl(&bytes)
                    outAddrElem = peek(&bytes[idx3]) == 40
                    outAddrNosplit = peekw(&nwords[1]) == $ccdd
                    poweroff = 1
                }
            }
        """.trimIndent()

        run(src) {
            bytesAt(0x3000, 1) shouldBe listOf(0x1e)
            bytesAt(0x3001, 2) shouldBe listOf(0x44, 0x33)
            bytesAt(0x3003, 2) shouldBe listOf(0xdd, 0xcc)
            bytesAt(0x3005, 4) shouldBe listOf(0x88, 0x77, 0x66, 0x55)
            bytesAt(0x3009, 1) shouldBe listOf(0xd6)
            bytesAt(0x300a, 1) shouldBe listOf(0x14)
            bytesAt(0x300b, 4) shouldBe listOf(0xbc, 0xaa, 0x99, 0x88)
            bytesAt(0x300f, 2) shouldBe listOf(0x44, 0x33)
            bytesAt(0x3011, 4) shouldBe listOf(0x0a, 0x14, 0x1e, 0x28)
            bytesAt(0x3015, 2) shouldBe listOf(0x01, 0x01)
        }
    }

    test("initialized strings and str address tables are readable at runtime") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000
            %encoding iso

            main {
                &ubyte poweroff = $f203
                &ubyte outText1 = $3000
                &ubyte outText4 = $3001
                &ubyte outAligned0 = $3002
                &ubyte outNames0 = $3003
                &ubyte outNames1 = $3004
                &bool outLen = $3005

                str @shared text = "hello"
                str @align64 @shared aligned = "xy"
                str[2] @shared names = ["ab", "cde"]

                sub start() {
                    outText1 = text[1]
                    outText4 = text[4]
                    outAligned0 = aligned[0]
                    outNames0 = peek(names[0] as uword)
                    outNames1 = peek(names[1] as uword)
                    outLen = len(text) == 5
                    poweroff = 1
                }
            }
        """.trimIndent()

        run(src) {
            bytesAt(0x3000, 5) shouldBe listOf(0x65, 0x6f, 0x78, 0x61, 0x63)
            bytesAt(0x3005, 1) shouldBe listOf(0x01)
        }
    }

    test("initialized struct instances and struct arrays read back field by field") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000

            main {
                &ubyte poweroff = $f203
                &ubyte outA = $3000
                &long outB = $3001
                &uword outC = $3005
                &ubyte outArr0A = $3007
                &long outArr1B = $3008
                &uword outArr0C = $300c
                &ubyte outIdxA = $300e
                &bool outPeekField = $300f
                &bool outPeekIndexed = $3010

                struct Rec {
                    ubyte a
                    long b
                    uword c
                }

                Rec @shared rec1 = [7, $11223344, $5566]
                Rec[2] @shared recarr = [[1, $0a0b0c0d, 2], [3, $0e0f1011, 4]]
                ubyte @nozp @shared sidx = 1

                sub start() {
                    outA = rec1.a
                    outB = rec1.b
                    outC = rec1.c
                    outArr0A = recarr[0].a
                    outArr1B = recarr[1].b
                    outArr0C = recarr[0].c
                    outIdxA = recarr[sidx].a
                    outPeekField = peekl(&rec1.b) == $11223344
                    outPeekIndexed = peekl(&recarr[sidx] + offsetof(Rec.b)) == $0e0f1011
                    poweroff = 1
                }
            }
        """.trimIndent()

        run(src) {
            bytesAt(0x3000, 1) shouldBe listOf(0x07)
            bytesAt(0x3001, 4) shouldBe listOf(0x44, 0x33, 0x22, 0x11)
            bytesAt(0x3005, 2) shouldBe listOf(0x66, 0x55)
            bytesAt(0x3007, 1) shouldBe listOf(0x01)
            bytesAt(0x3008, 4) shouldBe listOf(0x11, 0x10, 0x0f, 0x0e)
            bytesAt(0x300c, 2) shouldBe listOf(0x02, 0x00)
            bytesAt(0x300e, 3) shouldBe listOf(0x03, 0x01, 0x01)
        }
    }

    test("the same values arrive through the unoptimized runtime-init path") {
        // with optimizations off, constant scalar initializers stay runtime stores (prog8_init_vars /
        // run_global_inits) while arrays, strings and struct data remain inline
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000

            main {
                &ubyte poweroff = $f203
                &long outScalar = $3000
                &long outArray = $3004
                &bool outAddr = $3008

                long @nozp @shared scalar = $12345678
                long[2] @shared pair = [0, $55667788]
                uword @nozp @shared data1 = $1234
                struct Holder { long target  ubyte tail }
                Holder[1] @shared held = [[&data1, 7]]

                sub start() {
                    outScalar = scalar
                    outArray = pair[1]
                    outAddr = peekw(held[0].target as uword) == $1234 and held[0].tail == 7
                    poweroff = 1
                }
            }
        """.trimIndent()

        run(src, optimize = false) {
            bytesAt(0x3000, 4) shouldBe listOf(0x78, 0x56, 0x34, 0x12)
            bytesAt(0x3004, 4) shouldBe listOf(0x88, 0x77, 0x66, 0x55)
            bytesAt(0x3008, 1) shouldBe listOf(0x01)
        }
    }

    test("address initializers in arrays and struct fields reach the referenced data") {
        // pins the address-of symbol prefixing inside struct initializers (both 6502 backends) and the
        // 4-byte width of a long struct field holding an address (.dword sym); a wrong width shifts the
        // fields that follow it in the same element
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000

            main {
                &ubyte poweroff = $f203
                &bool outAddrWordArray = $3000
                &bool outAddrByteArray = $3001
                &bool outAddrLongField = $3002
                &bool outAddrWordField = $3003
                &ubyte outAfterLongField = $3004
                &bool outAddrPtrTable = $3005

                uword @nozp @shared data1 = $1234
                uword @nozp @shared data2 = $5678
                ubyte[3] @shared blob = [97, 98, 99]
                uword[2] @shared wordaddrs = [&data1, &data2]
                pointer[2] @shared ptraddrs = [&blob, &data2]

                struct Slot {
                    ubyte tag
                    long target
                    uword other
                }
                Slot[2] @shared slots = [[1, &data1, $2000], [2, &data2, $3000]]

                sub start() {
                    outAddrWordArray = peekw(wordaddrs[0]) == $1234 and peekw(wordaddrs[1]) == $5678
                    outAddrByteArray = peek(ptraddrs[0]) == 97
                    outAddrLongField = peekw(slots[1].target as uword) == $5678
                    outAddrWordField = peekw(&slots[0] + offsetof(Slot.other)) == $2000
                    outAfterLongField = slots[1].other as ubyte
                    outAddrPtrTable = ptraddrs[1] == &data2
                    poweroff = 1
                }
            }
        """.trimIndent()

        run(src) {
            bytesAt(0x3000, 4) shouldBe listOf(0x01, 0x01, 0x01, 0x01)
            bytesAt(0x3004, 2) shouldBe listOf(0x00, 0x01)
        }
    }

    test("re-entering start re-applies numeric initializers the same way on both backends") {
        // the classic and -newcodegen backend must agree when a .prg runs again without being
        // reloaded: numeric initializers are re-applied, array contents are image data and persist
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000

            main {
                &ubyte poweroff = $f203
                &long outC = $3000
                &ubyte outZ = $3004
                &uword outDst = $3005
                &ubyte outDepth = $3007
                &ubyte outArray0 = $3009

                long @nozp @shared c = 5
                ubyte @zp @shared z = 5
                uword @nozp @shared src = $1234
                uword @nozp @shared dst = src
                ubyte[2] @shared data = [7, 0]

                sub start() {
                    c += 1
                    z += 1
                    dst += 1
                    data[0] += 1
                    if data[1] < 2 {
                        data[1] += 1
                        start()
                    }
                    outC = c
                    outZ = z
                    outDst = dst
                    outDepth = data[1]
                    outArray0 = data[0]
                    poweroff = 1
                }
            }
        """.trimIndent()

        // three entries in total: initializers are applied per entry, the array element is not
        run(src) {
            bytesAt(0x3000, 4) shouldBe listOf(0x06, 0x00, 0x00, 0x00)
            bytesAt(0x3004, 1) shouldBe listOf(0x06)
            bytesAt(0x3005, 2) shouldBe listOf(0x35, 0x12)
            bytesAt(0x3007, 1) shouldBe listOf(0x02)
            bytesAt(0x3009, 1) shouldBe listOf(0x0a)
        }
    }

    test("subroutine-local initialized statics are present when the sub runs") {
        val src = $$"""
            %option no_sysinit
            %launcher none
            %address $1000

            main {
                &ubyte poweroff = $f203
                &long outLocal = $3000
                &uword outLocalW = $3004
                &ubyte outLocalArr = $3006
                &bool outTwice = $3007

                sub helper() {
                    long @shared local = $0badc0de
                    uword @shared localW = $5678
                    ubyte[3] @shared localArr = [9, 8, 7]
                    outLocal = local
                    outLocalW = localW
                    outLocalArr = localArr[2]
                }

                sub start() {
                    helper()
                    helper()
                    outTwice = outLocal == $0badc0de
                    poweroff = 1
                }
            }
        """.trimIndent()

        run(src) {
            bytesAt(0x3000, 4) shouldBe listOf(0xde, 0xc0, 0xad, 0x0b)
            bytesAt(0x3004, 2) shouldBe listOf(0x78, 0x56)
            bytesAt(0x3006, 3) shouldBe listOf(0x07, 0x01, 0x00)
        }
    }
})
