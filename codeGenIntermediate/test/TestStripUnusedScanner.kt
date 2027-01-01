package prog8.codegen.intermediate

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe

class TestStripUnusedScanner : FunSpec({
    test("strips comments and quoted strings while keeping newlines") {
        val text = "move.l #1,d0 ; comment here\n\"a ; b\" jsr foo\nbar"
        val stripped = StripUnusedScanner.stripCommentsAndStrings(text)
        stripped.lines().size shouldBe 3
        stripped.contains("move.l #1,d0") shouldBe true
        stripped.contains("comment") shouldBe false
        stripped.contains("jsr foo") shouldBe true
        stripped.contains("bar") shouldBe true
        val tokens = StripUnusedScanner.referencedTokens(text)
        tokens shouldNotContain "comment"
        tokens shouldNotContain "a"
        tokens shouldNotContain "b"
        tokens shouldContain "jsr"
        tokens shouldContain "foo"
    }

    test("finds labels, equates, equ and ds definitions but skips locals") {
        val asm = """
            ; comment: notadef:
            math._sqrt_ub.value:    ds.b 1
            intuition.OpenWindow = -204
            proc_MsgPort=92
            foo equ 3
            bar ds.w 2
            label: move.l d0,d1
            .local:
            1${'$'}:
            str dc.b "notadef2:"
        """.trimIndent()
        val defs = StripUnusedScanner.definedSymbols(asm)
        defs shouldContainAll listOf("math._sqrt_ub.value", "intuition.OpenWindow", "proc_MsgPort", "foo", "bar", "label")
        defs shouldNotContain ".local"
        defs shouldNotContain "1${'$'}"
        defs shouldNotContain "comment"
        defs shouldNotContain "notadef"
        defs shouldNotContain "notadef2"
    }

    test("tokenizes labels and symbol references but ignores locals and numeric-suffix locals") {
        val asm = """
            ; comment_symbol
            math._sqrt_ub:
                jsr   prog8_lib.strcmp
                move.l #math._sqrt_ub.value,d0
                bra.s .done_ub
                bne   1${'$'}
                dc.b  "quoted_symbol ; still_quoted"
            .done_ub:
            1${'$'}:
                foo${'$'}bar:
        """.trimIndent()
        val tokens = StripUnusedScanner.referencedTokens(asm)
        tokens shouldContainAll listOf("math._sqrt_ub", "prog8_lib.strcmp", "move.l", "jsr")
        tokens shouldContain "math._sqrt_ub.value"
        tokens shouldNotContain "comment_symbol"
        tokens shouldNotContain "done_ub"
        tokens shouldNotContain "still_quoted"
        tokens shouldNotContain "quoted_symbol"
        tokens shouldNotContain "foo"
        tokens shouldNotContain "bar"
    }

    test("recognizes vasm identifiers that start with underscore or question mark") {
        val asm = """
            _helper${'$'}impl:
                bsr ?dispatch
            ?dispatch:
                bsr _helper${'$'}impl
        """.trimIndent()

        StripUnusedScanner.definedSymbols(asm) shouldContainAll listOf("_helper${'$'}impl", "?dispatch")
        StripUnusedScanner.referencedTokens(asm) shouldContainAll listOf("_helper${'$'}impl", "?dispatch")
    }
})
