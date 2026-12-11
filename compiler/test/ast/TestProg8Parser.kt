package prog8tests.ast

import com.github.michaelbull.result.getOrElse
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.or
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.instanceOf
import prog8.ast.IFunctionCall
import prog8.ast.Module
import prog8.ast.Node
import prog8.ast.Program
import prog8.ast.expressions.*
import prog8.ast.statements.*
import prog8.code.core.*
import prog8.code.source.ImportFileSystem
import prog8.code.source.SourceCode
import prog8.code.target.C64Target
import prog8.code.target.Cx16Target
import prog8.code.target.VMTarget
import prog8.code.target.encodings.PetsciiEncoding
import prog8.parser.MultipleParseErrors
import prog8.parser.Prog8Parser.parseModule
import prog8tests.helpers.*
import kotlin.io.path.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension


class TestProg8Parser: FunSpec( {

    val outputDir = tempdir().toPath()
    val c64Target = C64Target()

    context("Newline at end") {
        test("is not required - #40, fixed by #45") {
            val nl = "\n" // say, Unix-style (different flavours tested elsewhere)
            val src = SourceCode.Text("foo {$nl}")   // source ends with '}' (= NO newline, issue #40)

            // #40: Prog8ANTLRParser would report (throw) "missing <EOL> at '<EOF>'"
            val module = parseModule(src, c64Target)
            module.statements.size shouldBe 1
        }

        test("is still accepted - #40, fixed by #45") {
            val nl = "\n" // say, Unix-style (different flavours tested elsewhere)
            val srcText = "foo {$nl}$nl"  // source does end with a newline (issue #40)
            val module = parseModule(SourceCode.Text(srcText), c64Target)
            module.statements.size shouldBe 1
        }
    }

    context("Newline") {
        test("is required after each block except the last") {
            val nl = "\n" // say, Unix-style (different flavours tested elsewhere)

            // BAD: 2nd block `bar` does NOT start on new line; however, there's is a nl at the very end
            val srcBad = "foo {$nl} bar {$nl}$nl"

            // GOOD: 2nd block `bar` does start on a new line; however, a nl at the very end ain't needed
            val srcGood = "foo {$nl}${nl}bar {$nl}"

            shouldThrow<MultipleParseErrors> { parseModule(SourceCode.Text(srcBad), c64Target) }
            val module = parseModule(SourceCode.Text(srcGood), c64Target)
            module.statements.size shouldBe 2
        }

        test("is required between two Blocks or Directives - #47") {
            // block and block
            shouldThrow<MultipleParseErrors>{ parseModule(
                SourceCode.Text("""
                blockA {
                } blockB {
                }
            """), c64Target) }

            // block and directive
            shouldThrow<MultipleParseErrors>{ parseModule(
                SourceCode.Text("""
                blockB {
                } %import textio
            """), c64Target) }

            // The following two are bogus due to directive *args* expected to follow the directive name.
            // Leaving them in anyways.

            // dir and block
            shouldThrow<MultipleParseErrors>{ parseModule(
                SourceCode.Text("""
                %import textio blockB {
                }
            """), c64Target) }

            shouldThrow<MultipleParseErrors>{ parseModule(
                SourceCode.Text("""
                %import textio %import syslib
            """), c64Target) }
        }

        test("can be Win, Unix or mixed, even mixed") {
            val nlWin = "\r\n"
            val nlUnix = "\n"
            val nlMac = "\r"

            //parseModule(Paths.get("test", "fixtures", "mac_newlines.p8").absolute())

            // a good mix of all kinds of newlines:
            val srcText =
                "foo {" +
                nlMac +
                nlWin +
                "}" +
                nlMac +     // <-- do test a single \r (!) where an EOL is expected
                "bar {" +
                nlUnix +
                "}" +
                nlUnix + nlMac   // both should be "eaten up" by just one EOL token
                "combi {" +
                nlMac + nlWin + nlUnix   // all three should be "eaten up" by just one EOL token
                "}" +
                nlUnix      // end with newline (see testModuleSourceNeedNotEndWithNewline)

            val module = parseModule(SourceCode.Text(srcText), c64Target)
            module.statements.size shouldBe 2
        }
    }

    context("EOLsInterleavedWithComments") {

        test("are ok before first block - #47") {
            // issue: #47
            val srcText = """
                ; comment
                
                ; comment
                
                blockA {            
                }
            """
            val module = parseModule(SourceCode.Text(srcText), c64Target)
            module.statements.size shouldBe 1
        }

        test("are ok between blocks - #47") {
            // issue: #47
            val srcText = """
                blockA {
                }
                ; comment
                
                ; comment
                
                blockB {            
                }
            """
            val module = parseModule(SourceCode.Text(srcText), c64Target)
            module.statements.size shouldBe 2
        }

        test("are ok after last block - #47") {
            // issue: #47
            val srcText = """
                blockA {            
                }
                ; comment
                
                ; comment
                
            """
            val module = parseModule(SourceCode.Text(srcText), c64Target)
            module.statements.size shouldBe 1
        }
    }

    context("ImportDirectives") {
        test("should not be looked into by the parser") {
            val importedNoExt = assumeNotExists(fixturesDir, "i_do_not_exist")
            assumeNotExists(fixturesDir, "i_do_not_exist.p8")
            val text = "%import ${importedNoExt.name}"
            val module = parseModule(SourceCode.Text(text), c64Target)

            module.statements.size shouldBe 1
        }
    }

    context("EmptySourcecode") {
        test("from an empty string should result in empty Module") {
            val module = parseModule(SourceCode.Text(""), c64Target)
            module.statements.size shouldBe 0
        }

        test("from an empty file should result in empty Module") {
            val path = assumeReadableFile(fixturesDir, "ast_empty.p8")
            val module = parseModule(ImportFileSystem.getFile(path), c64Target)
            module.statements.size shouldBe 0
        }
    }

    context("NameOfModule") {
        test("parsed from a string") {
            val srcText = """
                main {
                }
            """.trimIndent()
            val module = parseModule(SourceCode.Text(srcText), c64Target)

            // Note: assertContains has *actual* as first param
            module.name shouldContain Regex("^string:[0-9a-f\\-]+$")
        }

        test("parsed from a file") {
            val path = assumeReadableFile(fixturesDir, "ast_simple_main.p8")
            val module = parseModule(ImportFileSystem.getFile(path), c64Target)
            module.name shouldBe path.nameWithoutExtension
        }
    }

    context("PositionOfAstNodesAndParseErrors") {

        /**
         * Print a visual representation of a source line with position markers.
         * Shows the line content with ^ markers at startCol and endCol positions.
         */
        fun printPositionVisual(sourceText: String, position: Position) {
            val lines = sourceText.lines()
            if (position.line <= 0 || position.line > lines.size) {
                println("  [Position line ${position.line} out of range]")
                return
            }

            val line = lines[position.line - 1]
            val startCol = position.startCol - 1  // Convert 1-based to 0-based
            val endCol = position.endCol - 1  // Convert 1-based to 0-based

            // Format: "  Line N: " + quoted line content
            // The markers need to align with the content inside the quotes
            val linePrefix = "  Line ${position.line}: \""
            println("$linePrefix$line\"")
            print(" ".repeat(linePrefix.length))  // Align markers with start of quoted content
            val markerStart = maxOf(0, startCol)
            // endCol is inclusive (last character position), so add 1 for the range length
            val markerEnd = maxOf(markerStart, minOf(endCol + 1, line.length))
            if (markerEnd > markerStart) {
                print(" ".repeat(markerStart))
                print("^".repeat(maxOf(1, markerEnd - markerStart)))
            } else {
                print(" ".repeat(markerStart))
                print("^")
            }
            println()
        }

        fun assertPosition(
            actual: Position,
            expFile: String? = null,
            expLine: Int? = null,
            expStartCol: Int? = null,
            expEndCol: Int? = null,
            sourceText: String? = null  // Optional: for visual debugging
        ) {
            require(!listOf(expLine, expStartCol, expEndCol).all { it == null })
            
            // Print visual representation if source is provided
            if (sourceText != null) {
                printPositionVisual(sourceText, actual)
            }
            
            if (expLine != null) actual.line shouldBe expLine
            if (expStartCol != null) actual.startCol shouldBe expStartCol
            if (expEndCol != null) actual.endCol shouldBe expEndCol
            if (expFile != null) actual.file shouldBe expFile
        }

        fun assertPosition(
            actual: Position,
            expFile: Regex? = null,
            expLine: Int? = null,
            expStartCol: Int? = null,
            expEndCol: Int? = null,
            sourceText: String? = null  // Optional: for visual debugging
        ) {
            require(!listOf(expLine, expStartCol, expEndCol).all { it == null })
            
            // Print visual representation if source is provided
            if (sourceText != null) {
                printPositionVisual(sourceText, actual)
            }
            
            if (expLine != null) actual.line shouldBe expLine
            if (expStartCol != null) actual.startCol shouldBe expStartCol
            if (expEndCol != null) actual.endCol shouldBe expEndCol
            if (expFile != null) actual.file shouldContain expFile
        }

        fun assertPositionOf(
            actual: Node,
            expFile: String? = null,
            expLine: Int? = null,
            expStartCol: Int? = null,
            expEndCol: Int? = null,
            sourceText: String? = null  // Optional: for visual debugging
        ) =
            assertPosition(actual.position, expFile, expLine, expStartCol, expEndCol, sourceText)

        fun assertPositionOf(
            actual: Node,
            expFile: Regex? = null,
            expLine: Int? = null,
            expStartCol: Int? = null,
            expEndCol: Int? = null,
            sourceText: String? = null  // Optional: for visual debugging
        ) =
            assertPosition(actual.position, expFile, expLine, expStartCol, expEndCol, sourceText)


        test("in ParseError from bad string source code") {
            val srcText = "bad * { }\n"

            val e = shouldThrow<MultipleParseErrors> { parseModule(SourceCode.Text(srcText), c64Target) }
            assertPosition(e.errors.first().position, Regex("^string:[0-9a-f\\-]+$"), 1, 5, 5, srcText)
        }

        test("in ParseError from bad file source code") {
            val path = assumeReadableFile(fixturesDir, "ast_file_with_syntax_error.p8")
            val srcText = ImportFileSystem.getFile(path).text

            val e = shouldThrow<MultipleParseErrors> { parseModule(ImportFileSystem.getFile(path), c64Target) }
            assertPosition(e.errors.first().position, SourceCode.relative(path).toString(), 2, 5, sourceText=srcText)
        }

        test("of Module parsed from a string") {
            val srcText = """
                main {
                }
            """
            val module = parseModule(SourceCode.Text(srcText), c64Target)
            assertPositionOf(module, Regex("^string:[0-9a-f\\-]+$"), 1, 1, sourceText=srcText)
        }

        test("of Module parsed from a file") {
            val path = assumeReadableFile(fixturesDir, "ast_simple_main.p8")
            val srcText = ImportFileSystem.getFile(path).text
            val module = parseModule(ImportFileSystem.getFile(path), c64Target)
            assertPositionOf(module, SourceCode.relative(path).toString(), 1, 1, sourceText=srcText)
        }

        test("of non-root Nodes parsed from file") {
            val path = assumeReadableFile(fixturesDir, "ast_simple_main.p8")
            val srcText = ImportFileSystem.getFile(path).text

            val module = parseModule(ImportFileSystem.getFile(path), c64Target)
            val mpf = module.position.file
            assertPositionOf(module, SourceCode.relative(path).toString(), 1, 1, sourceText=srcText)
            val mainBlock = module.statements.filterIsInstance<Block>()[0]
            // mainBlock spans lines 2-6: "main {" on line 2, closing "}" on line 6
            assertPositionOf(mainBlock, mpf, 2, 1, 1, sourceText=srcText)  // endCol is 1 (column of closing '}')
            val startSub = mainBlock.statements.filterIsInstance<Subroutine>()[0]
            // startSub spans lines 3-5: "sub start() {" on line 3, closing "}" on line 5
            assertPositionOf(startSub, mpf, 3, 5, 6, sourceText=srcText)  // endCol is 6 (ANTLR includes whitespace)
        }

        test("of non-root Nodes parsed from a string") {
            val srcText = """
                %zeropage basicsafe
                main {
                    sub start() {
                        ubyte foo = 42
                        ubyte bar
                        when foo {
                            23 -> bar = 'x'
                            42 -> bar = 'y'
                            else -> bar = 'z'
                        }
                    }
                }
            """.trimIndent()
            val module = parseModule(SourceCode.Text(srcText), c64Target)
            val mpf = module.position.file

            val targetDirective = module.statements.filterIsInstance<Directive>()[0]
            assertPositionOf(targetDirective, mpf, 1, 1, 9, sourceText=srcText)
            val mainBlock = module.statements.filterIsInstance<Block>()[0]
            // mainBlock spans lines 2-11: "main {" on line 2, closing "}" on line 11
            assertPositionOf(mainBlock, mpf, 2, 1, 1, sourceText=srcText)  // endCol is 1 (column of closing '}')
            val startSub = mainBlock.statements.filterIsInstance<Subroutine>()[0]
            // startSub spans lines 3-10: "sub start() {" on line 3, closing "}" on line 10
            assertPositionOf(startSub, mpf, 3, 5, 6, sourceText=srcText)  // endCol is 6 (ANTLR includes whitespace)
            val declFoo = startSub.statements.filterIsInstance<VarDecl>()[0]
            assertPositionOf(declFoo, mpf, 4, 9, 17, sourceText=srcText)  // includes trailing whitespace
            val rhsFoo = declFoo.value!!
            assertPositionOf(rhsFoo, mpf, 4, 21, 22, sourceText=srcText)
            val declBar = startSub.statements.filterIsInstance<VarDecl>()[1]
            assertPositionOf(declBar, mpf, 5, 9, 17, sourceText=srcText)  // includes trailing whitespace
            val whenStmt = startSub.statements.filterIsInstance<When>()[0]
            // whenStmt spans lines 6-9: "when foo {" on line 6, closing "}" on line 9
            assertPositionOf(whenStmt, mpf, 6, 9, 10, sourceText=srcText)  // endCol is 10 (ANTLR includes whitespace)
            assertPositionOf(whenStmt.choices[0], mpf, 7, 13, 27, sourceText=srcText)  // includes trailing whitespace
            assertPositionOf(whenStmt.choices[1], mpf, 8, 13, 27, sourceText=srcText)  // includes trailing whitespace
            assertPositionOf(whenStmt.choices[2], mpf, 9, 13, 29, sourceText=srcText)  // includes trailing whitespace
        }
    }

    context("PositionFile") {
        fun assertSomethingForAllNodes(module: Module, asserter: (Node) -> Unit) {
            asserter(module)
            module.statements.forEach(asserter)
            module.statements.filterIsInstance<Block>().forEach { b ->
                asserter(b)
                b.statements.forEach(asserter)
                b.statements.filterIsInstance<Subroutine>().forEach { s ->
                    asserter(s)
                    s.statements.forEach(asserter)
                }
            }
        }

        test("isn't absolute for filesystem paths") {
            val path = assumeReadableFile(fixturesDir, "ast_simple_main.p8")
            val module = parseModule(ImportFileSystem.getFile(path), c64Target)
            assertSomethingForAllNodes(module) {
                Path(it.position.file).isAbsolute shouldBe false
                Path(it.position.file).isRegularFile() shouldBe true
            }
        }

        test("is mangled string id for string sources")
        {
            val srcText="""
                %zeropage basicsafe
                main {
                    sub start() {
                        ubyte aa=99
                        aa++
                    }
                }
            """.trimIndent()
            val module = parseModule(SourceCode.Text(srcText), c64Target)
            assertSomethingForAllNodes(module) {
                SourceCode.isStringResource(it.position.file) shouldBe true
            }
        }

        test("is library prefixed path for resources")
        {
            val resource = ImportFileSystem.getResource("prog8lib/math.p8")
            val module = parseModule(resource, c64Target)
            assertSomethingForAllNodes(module) {
                SourceCode.isLibraryResource(it.position.file) shouldBe true
            }
        }
    }

    context("CharLiterals") {

        test("in argument position, no altEnc") {
            val src = SourceCode.Text("""
                 main {
                    sub start() {
                        chrout('\n')
                    }
                }
            """)
            val module = parseModule(src, c64Target)

            val startSub = module
                .statements.filterIsInstance<Block>()[0]
                .statements.filterIsInstance<Subroutine>()[0]
            val funCall = startSub.statements.filterIsInstance<IFunctionCall>().first()

            funCall.args[0] shouldBe(instanceOf<CharLiteral>())
            val char = funCall.args[0] as CharLiteral
            char.value shouldBe '\n'
        }

        test("on rhs of block-level var decl, default encoding") {
            val src = SourceCode.Text("""
                main {
                    ubyte c = 'x'
                }
            """)
            val module = parseModule(src, c64Target)
            val decl = module
                .statements.filterIsInstance<Block>()[0]
                .statements.filterIsInstance<VarDecl>()[0]

            val rhs = decl.value as CharLiteral
            rhs.encoding shouldBe Encoding.DEFAULT
            rhs.value shouldBe 'x'
        }

        test("on rhs of block-level const decl, with screencode enc") {
            val src = SourceCode.Text("""
                main {
                    const ubyte c = sc:'x'
                }
            """)
            val module = parseModule(src, c64Target)
            val decl = module
                .statements.filterIsInstance<Block>()[0]
                .statements.filterIsInstance<VarDecl>()[0]

            val rhs = decl.value as CharLiteral
            rhs.encoding shouldBe Encoding.SCREENCODES
            rhs.value shouldBe 'x'
        }

        test("on rhs of block-level const decl, with iso encoding") {
            val src = SourceCode.Text("""
                main {
                    const ubyte c = iso:'_'
                }
            """)
            val module = parseModule(src, c64Target)
            val decl = module
                .statements.filterIsInstance<Block>()[0]
                .statements.filterIsInstance<VarDecl>()[0]

            val rhs = decl.value as CharLiteral
            rhs.encoding shouldBe Encoding.ISO
            rhs.value shouldBe '_'
        }


        test("on rhs of subroutine-level var decl, default encoding") {
            val src = SourceCode.Text("""
                main {
                    sub start() {
                        ubyte c = 'x'
                    }
                }
            """)
            val module = parseModule(src, c64Target)
            val decl = module
                .statements.filterIsInstance<Block>()[0]
                .statements.filterIsInstance<Subroutine>()[0]
                .statements.filterIsInstance<VarDecl>()[0]

            val rhs = decl.value as CharLiteral
            rhs.value shouldBe 'x'
            rhs.encoding shouldBe Encoding.DEFAULT
        }

        test("on rhs of subroutine-level const decl, screencode encoded") {
            val src = SourceCode.Text("""
                main {
                    sub start() {
                        const ubyte c = sc:'x'
                    }
                }
            """)
            val module = parseModule(src, c64Target)
            val decl = module
                .statements.filterIsInstance<Block>()[0]
                .statements.filterIsInstance<Subroutine>()[0]
                .statements.filterIsInstance<VarDecl>()[0]

            val rhs = decl.value as CharLiteral
            rhs.encoding shouldBe Encoding.SCREENCODES
            rhs.value shouldBe 'x'
        }

        test("on rhs of subroutine-level const decl, iso encoding") {
            val src = SourceCode.Text("""
                main {
                    sub start() {
                        const ubyte c = iso:'_'
                    }
                }
            """)
            val module = parseModule(src, c64Target)
            val decl = module
                .statements.filterIsInstance<Block>()[0]
                .statements.filterIsInstance<Subroutine>()[0]
                .statements.filterIsInstance<VarDecl>()[0]

            val rhs = decl.value as CharLiteral
            rhs.encoding shouldBe Encoding.ISO
            rhs.value shouldBe '_'
        }
    }

    context("Strings") {

        test("default encoding") {
            val source = """
                main {
                    str name = "name"
                }"""
            val module = parseModule(SourceCode.Text(source), c64Target)
            val decl = module
                .statements.filterIsInstance<Block>()[0]
                .statements.filterIsInstance<VarDecl>()[0]
            val rhs = decl.value as StringLiteral
            rhs.encoding shouldBe Encoding.DEFAULT
            rhs.value shouldBe "name"
        }

        test("string encodings") {
            val source = """
                main {
                    str name1 = petscii:"Name"
                    str name2 = sc:"Name"
                    str name3 = iso:"Name"
                }"""
            val module = parseModule(SourceCode.Text(source), c64Target)
            val (decl1, decl2, decl3) = module
                .statements.filterIsInstance<Block>()[0]
                .statements.filterIsInstance<VarDecl>()
            val rhs1 = decl1.value as StringLiteral
            val rhs2 = decl2.value as StringLiteral
            val rhs3 = decl3.value as StringLiteral
            rhs1.encoding shouldBe Encoding.PETSCII
            rhs1.value shouldBe "Name"
            rhs2.encoding shouldBe Encoding.SCREENCODES
            rhs2.value shouldBe "Name"
            rhs3.encoding shouldBe Encoding.ISO
            rhs3.value shouldBe "Name"
        }
    }

    context("Ranges") {

        test("in for-loops") {
            val module = parseModule(
                SourceCode.Text("""
                main {
                    sub start() {
                        ubyte ub
                        for ub in "start" downto "end" {    ; #0
                        }
                        for ub in "something" {             ; #1
                        }
                        for ub in sc:'a' to 'f' {           ; #2
                        }
                        for ub in false to true {           ; #3
                        }
                        for ub in 9 to 1 {                  ; #4 - yes, *parser* should NOT check!
                        }
                    }
                }
            """), c64Target)
            val iterables = module
                .statements.filterIsInstance<Block>()[0]
                .statements.filterIsInstance<Subroutine>()[0]
                .statements.filterIsInstance<ForLoop>()
                .map { it.iterable }

            iterables.size shouldBe 5

            val it0 = iterables[0] as RangeExpression
            it0.from shouldBe instanceOf<StringLiteral>()
            it0.to shouldBe instanceOf<StringLiteral>()

            val it1 = iterables[1] as StringLiteral
            it1.value shouldBe "something"

            val it2 = iterables[2] as RangeExpression
            it2.from shouldBe instanceOf<CharLiteral>()
            it2.to shouldBe instanceOf<CharLiteral>()

            val it3 = iterables[3] as RangeExpression
            it3.from shouldBe instanceOf<NumericLiteral>()
            it3.to shouldBe instanceOf<NumericLiteral>()

            val it4 = iterables[4] as RangeExpression
            it4.from shouldBe instanceOf<NumericLiteral>()
            it4.to shouldBe instanceOf<NumericLiteral>()
        }

        test("typed for-loops parse the datatype") {
            val module = parseModule(
                SourceCode.Text("""
                main {
                    sub start() {
                        for long w in "derp" {
                        }
                        for word i in 1 to 10 {
                        }
                        for ubyte c in "abc" {
                        }
                    }
                }
            """), c64Target)
            val forLoops = module
                .statements.filterIsInstance<Block>()[0]
                .statements.filterIsInstance<Subroutine>()[0]
                .statements.filterIsInstance<ForLoop>()

            forLoops.size shouldBe 3

            forLoops[0].loopVarType shouldBe DataType.LONG
            forLoops[0].loopVar.nameInSource shouldBe listOf("w")

            forLoops[1].loopVarType shouldBe DataType.WORD
            forLoops[1].loopVar.nameInSource shouldBe listOf("i")

            forLoops[2].loopVarType shouldBe DataType.UBYTE
            forLoops[2].loopVar.nameInSource shouldBe listOf("c")
        }

        test("untyped for-loops have null loopVarType") {
            val module = parseModule(
                SourceCode.Text("""
                main {
                    sub start() {
                        ubyte ub
                        for ub in "something" {
                        }
                    }
                }
            """), c64Target)
            val forLoop = module
                .statements.filterIsInstance<Block>()[0]
                .statements.filterIsInstance<Subroutine>()[0]
                .statements.filterIsInstance<ForLoop>()[0]

            forLoop.loopVarType shouldBe null
        }
    }

    test("testCharLiteralConstValue") {
        val char1 = CharLiteral.create('A', Encoding.PETSCII, Position.DUMMY)
        val char2 = CharLiteral.create('z', Encoding.SCREENCODES, Position.DUMMY)
        val char3 = CharLiteral.create('_', Encoding.ISO, Position.DUMMY)
        val char4 = CharLiteral.create('_', Encoding.DEFAULT, Position.DUMMY)

        val target = VMTarget()
        val program = Program("test", DummyFunctions, target)
        char1.constValue(program)?.number?.toInt() shouldBe 193
        char2.constValue(program)?.number?.toInt() shouldBe 26
        char3.constValue(program)?.number?.toInt() shouldBe 95
        char4.constValue(program) shouldBe null
    }

    test("testLiteralValueComparisons") {
        val ten = NumericLiteral(BaseDataType.UWORD, 10.0, Position.DUMMY)
        val nine = NumericLiteral(BaseDataType.UBYTE, 9.0, Position.DUMMY)
        ten shouldBe ten
        nine shouldNotBe ten
        (ten != ten) shouldBe false
        (ten != nine) shouldBe true

        (ten > nine) shouldBe true
        (ten >= nine) shouldBe true
        (ten >= ten) shouldBe true
        (ten > ten) shouldBe false

        (ten < nine) shouldBe false
        (ten <= nine) shouldBe false
        (ten <= ten) shouldBe true
        (ten < ten) shouldBe false

        val abc = StringLiteral.create("abc", Encoding.PETSCII, Position.DUMMY)
        val abd = StringLiteral.create("abd", Encoding.PETSCII, Position.DUMMY)
        abc shouldBe abc
        (abc!=abd) shouldBe true
        (abc!=abc) shouldBe false
    }

    test("testAnonScopeStillContainsVarsDirectlyAfterParse") {
        val src = SourceCode.Text("""
            main {
                sub start() {
                    repeat {
                        ubyte xx = 99
                        rol(xx)
                    }
                }
            }
        """)
        val module = parseModule(src, c64Target)
        val mainBlock = module.statements.single() as Block
        val start = mainBlock.statements.single() as Subroutine
        val repeatbody = (start.statements.single() as RepeatLoop).body
        withClue("no vars moved to main block") {
            mainBlock.statements.any { it is VarDecl } shouldBe false
        }
        withClue("no vars moved to start sub") {
            start.statements.any { it is VarDecl } shouldBe false
        }
        withClue("\"var is still in repeat block (anonymousscope") {
            repeatbody.statements[0] shouldBe instanceOf<VarDecl>()
        }
        val initvalue = (repeatbody.statements[0] as VarDecl).value as? NumericLiteral
        initvalue?.number?.toInt() shouldBe 99
        repeatbody.statements[1] shouldBe instanceOf<FunctionCallStatement>()
        // the ast processing steps used in the compiler, will eventually move the var up to the containing scope (subroutine).
    }

    test("testLabelsWithAnonScopesParsesFine") {
        val src = SourceCode.Text("""
            main {
                sub start() {
                    goto mylabeloutside
        
                    if true {
                        if true {
                            goto labeloutside
                            goto iflabel
                        }
            iflabel:
                    }
        
                    repeat {
                        goto labelinside
            labelinside:
                    }
        
            labeloutside:
                }
            }
        """)
        val module = parseModule(src, c64Target)
        val mainBlock = module.statements.single() as Block
        val start = mainBlock.statements.single() as Subroutine
        val labels = start.statements.filterIsInstance<Label>()
        labels.size shouldBe 1
    }

    test("logical operator 'not' priority") {
        val src = SourceCode.Text("""
            main {
                sub start() {
                    ubyte xx
                    xx = not 4 and not 5
                    xx = not 4 or not 5
                    xx = not 4 xor not 5
                }
            }
        """)
        val module = parseModule(src, c64Target)
        val start = (module.statements.single() as Block).statements.single() as Subroutine
        val andAssignmentExpr = (start.statements[1] as Assignment).value
        val orAssignmentExpr = (start.statements[2] as Assignment).value
        val xorAssignmentExpr = (start.statements[3] as Assignment).value

        fun correctPrios(expr: Expression, operator: String) {
            withClue("not should have higher prio as the other logical operators") {
                expr shouldBe instanceOf<BinaryExpression>()
                val binExpr = expr as BinaryExpression
                binExpr.operator shouldBe operator
                (binExpr.left as PrefixExpression).operator shouldBe "not"
                (binExpr.right as PrefixExpression).operator shouldBe "not"
            }
        }

        correctPrios(andAssignmentExpr, "and")
        correctPrios(orAssignmentExpr, "or")
        correctPrios(xorAssignmentExpr, "xor")
    }

    test("inferred type correct for binaryexpression") {
        val src = SourceCode.Text("""
            main {
                ubyte bb
                uword ww
                bool bb2 = (3+bb) or (3333+ww)       ; expression combining ubyte and uword
            }
        """)
        val module = parseModule(src, c64Target)
        val target = VMTarget()
        val program = Program("test", DummyFunctions, target)
        program.addModule(module)
        val bb2 = (module.statements.single() as Block).statements[2] as VarDecl
        val expr = bb2.value as BinaryExpression
        println(expr)
        expr.operator shouldBe "or"
        expr.left.inferType(program).getOrElse { error("dt") } shouldBe DataType.UBYTE
        expr.right.inferType(program).getOrElse { error("dt") } shouldBe DataType.UWORD
        expr.inferType(program).getOrElse { error("dt") } shouldBe DataType.BOOL
    }

    test("inferred type for typecasted expressions with logical operators") {
        val src= SourceCode.Text("""
            main {
                ubyte bb
                uword ww
                uword qq = (not bb as uword)
                uword zz = not bb or not ww
                ubyte bb2 = not bb or not ww
                uword zz2 = (not bb as uword) or not ww
            }
        """)
        val module = parseModule(src, c64Target)
        val target = VMTarget()
        val program = Program("test", DummyFunctions, target)
        program.addModule(module)
        val stmts = (module.statements.single() as Block).statements
        stmts.size shouldBe 6
        val qq = (stmts[2] as VarDecl).value as TypecastExpression
        val zz = (stmts[3] as VarDecl).value as BinaryExpression
        val bb2 = (stmts[4] as VarDecl).value as BinaryExpression
        val zz2 = (stmts[5] as VarDecl).value as BinaryExpression
        qq.inferType(program).getOrElse { error("dt") } shouldBe DataType.UWORD
        zz.inferType(program).getOrElse { error("dt") } shouldBe DataType.BOOL
        bb2.inferType(program).getOrElse { error("dt") } shouldBe DataType.BOOL

        zz2.operator shouldBe "or"
        val left = zz2.left as TypecastExpression
        val right = zz2.right as PrefixExpression
        left.inferType(program).getOrElse { error("dt") } shouldBe DataType.UWORD
        right.inferType(program).getOrElse { error("dt") } shouldBe DataType.BOOL
        zz2.inferType(program).getOrElse { error("dt") } shouldBe DataType.BOOL
    }

    test("type cast from byte to ubyte as desired target type") {
        val src = SourceCode.Text("""
            main {
                ubyte r
                ubyte ub = (cos8(r)/2 + 100) as ubyte
            }""")
        val module = parseModule(src, c64Target)
        val target = VMTarget()
        val program = Program("test", DummyFunctions, target)
        program.addModule(module)
        val stmts = (module.statements.single() as Block).statements
        stmts.size shouldBe 2
        val ubexpr = (stmts[1] as VarDecl).value as TypecastExpression
        ubexpr.inferType(program).getOrElse { error("dt") } shouldBe DataType.UBYTE
    }

    test("assignment isAugmented correctness") {
        val src = SourceCode.Text("""
            main {
                sub start() {
                    ubyte r
                    ubyte q
                    r = q*3     ; #1 no
                    r = r*3     ; #2 yes
                    r = 3*r     ; #3 yes
                    r = 3*q     ; #4 no
                    r = 5+r     ; #5 yes
                    r = 5-r     ; #6 no
                    r = r-5     ; #7 yes
                    r = not r   ; #8 yes
                    r = not q   ; #9 no
                    r = (q+r)+5 ; #10 yes
                    r = q+(r+5) ; #11 yes
                    r = (q+r)-5 ; #12 yes
                    r = q+(r-5) ; #13 yes
                }
            }""")

        val module = parseModule(src, c64Target)
        val target = VMTarget()
        val program = Program("test", DummyFunctions, target)
        program.addModule(module)
        val stmts = program.entrypoint.statements
        val expectedResults = listOf(
            false, true, true,
            false, true, false,
            true, true, false,
            true, true, true,
            true
        )
        stmts.size shouldBe 15
        expectedResults.size shouldBe stmts.size-2
        for([idx, pp] in stmts.drop(2).zip(expectedResults).withIndex()) {
            val assign = pp.first as Assignment
            val expected = pp.second
            withClue("#${idx+1}: should${if(expected) "" else "n't"} be augmentable: $assign") {
                assign.isAugmentable shouldBe expected
                assign.value shouldBe (instanceOf<PrefixExpression>() or instanceOf<BinaryExpression>() or instanceOf<TypecastExpression>())
            }
        }
    }

    test("test string x and u escape sequences") {
        val text="""
            main {
                sub start() {
                    str @shared string = "\x00\xff\u0041"
                    ubyte @shared zero = '\x00'
                    ubyte @shared ff = '\xff'
                    ubyte @shared letter = '\u0041'
                }
            }
        """
        val result = compileText(C64Target(), false, text, outputDir, writeAssembly = false)!!
        val start = result.compilerAst.entrypoint
        val string = (start.statements[0] as VarDecl).value as StringLiteral
        withClue("x-escapes are hacked to range 0x8000-0x80ff") {
            string.value[0].code shouldBe 0x8000
            string.value[1].code shouldBe 0x80ff
        }
        string.value[2].code shouldBe 65
        val zero = start.statements[2] as Assignment
        zero.value shouldBe NumericLiteral(BaseDataType.UBYTE, 0.0, Position.DUMMY)
        val ff = start.statements[4] as Assignment
        ff.value shouldBe NumericLiteral(BaseDataType.UBYTE, 255.0, Position.DUMMY)
        val letter = start.statements[6] as Assignment
        val encodedletter = PetsciiEncoding.encodePetscii("A", true).getOrElse { error("petscii error") }.single()
        letter.value shouldBe NumericLiteral(BaseDataType.UBYTE, encodedletter.toDouble(), Position.DUMMY)
    }

    test("`in` containment checks") {
        val text="""
            main {
                sub start() {
                    str string = "hello"
                    ubyte[  ] array = [1,2,3,4]
                    
                    bool bb
                    ubyte cc
                    if cc in [' ', '@', 0] {
                        cx16.r0L++
                    }
                    
                    if cc in "email" {
                        cx16.r0L++
                    }
                    
                    bb = 99 in array
                    bb = '@' in string
                }
            }
        """
        val result = compileText(C64Target(), false, text, outputDir, writeAssembly = false)!!
        val start = result.compilerAst.entrypoint
        val containmentChecks = start.statements.takeLast(5)
        (containmentChecks[0] as IfElse).condition shouldBe instanceOf<ContainmentCheck>()
        (containmentChecks[1] as IfElse).condition shouldBe instanceOf<ContainmentCheck>()
        (containmentChecks[2] as Assignment).value shouldBe instanceOf<ContainmentCheck>()
        (containmentChecks[3] as Assignment).value shouldBe instanceOf<ContainmentCheck>()
    }

    test("invalid `in` containment checks") {
        val text="""
            main {
                sub start() {
                    bool @shared cc
                    ubyte [  ] array = [1,2,3]
                    cc = 99 in 12345
                    cc = 9999 in array
                }
            }
        """
        val errors = ErrorReporterForTests()
        compileText(C64Target(),  false, text, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "iterable must be"
        errors.errors[1] shouldContain "datatype doesn't match"
    }

    test("vardecl options any order okay") {
        val text="""
            main {
                %option force_output
                sub start() {
                    ubyte @zp @shared @requirezp var1
                    ubyte @shared @zp var2
                    ubyte @zp @shared var3
                    ubyte @shared var4
                    ubyte @requirezp @shared var5
                    ubyte @shared var6
                }
            }
        """
        val result = compileText(C64Target(),  false, text, outputDir, writeAssembly = false)!!
        val stmt = result.compilerAst.entrypoint.statements
        stmt.size shouldBe 13
        val var1 = stmt[0] as VarDecl
        var1.sharedWithAsm shouldBe true
        var1.zeropage shouldBe ZeropageWish.REQUIRE_ZEROPAGE
        val var2 = stmt[2] as VarDecl
        var2.sharedWithAsm shouldBe true
        var2.zeropage shouldBe ZeropageWish.PREFER_ZEROPAGE
        val var3 = stmt[4] as VarDecl
        var3.sharedWithAsm shouldBe true
        var3.zeropage shouldBe ZeropageWish.PREFER_ZEROPAGE
        val var4 = stmt[6] as VarDecl
        var4.sharedWithAsm shouldBe true
        var4.zeropage shouldBe ZeropageWish.DONTCARE
        val var5 = stmt[8] as VarDecl
        var5.sharedWithAsm shouldBe true
        var5.zeropage shouldBe ZeropageWish.REQUIRE_ZEROPAGE
        val var6 = stmt[10] as VarDecl
        var6.sharedWithAsm shouldBe true
        var6.zeropage shouldBe ZeropageWish.DONTCARE
    }

    test("line comment in array literal is ok") {
        val src="""
main {
    sub start() {
        byte[] foo = [ 1, 2, ; this comment is ok

; line comment also ok

               3,
                4]

        foo[1] ++
    }
}"""

        compileText(C64Target(),  false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("various alternative curly brace styles are ok") {
        // note: %asm and %ir can't be mixed in one program anymore: %asm is rejected
        // on the virtual target, %ir is rejected on CPU targets. So both brace styles
        // are tested once with %asm (on cx16) and once with %ir (on virtual).
        val asmSrc="""
main {
    ; curly braces without newline
    sub start () { foo() derp() other() }
    sub foo() { cx16.r0++ }
    asmsub derp() { %asm {{ nop rts }} }

    ; curly braces on next line
    sub other()
    {
        cx16.r0++
        asmother()
    }

    asmsub asmother()
    {
        %asm
        {{
            txa
            tay
            rts
        }}
    }
}"""

        compileText(Cx16Target(),  false, asmSrc, outputDir, writeAssembly = false) shouldNotBe null

        val irSrc="""
main {
    ; curly braces without newline
    sub start () { foo() derp() other() }
    sub foo() { cx16.r0++ }
    asmsub derp() { %ir {{ load.b r0.b,#1.b return }} }

    ; curly braces on next line
    sub other()
    {
        cx16.r0++
        asmir()
    }

    asmsub asmir()
    {
        %ir
        {{
            load.b r0.b,#1.b
            return
        }}
    }
}"""

        compileText(VMTarget(),  false, irSrc, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("underscores for numeric groupings") {
        val src= $$"""
%option enable_floats
main {
    sub start() {
        uword @shared w1 = 000_1234_5__
        uword @shared w2 = $ff_ee
        uword @shared w3 = %11_0000_111111__0000
        float @shared fl = 3_000_001.141_592_654
    }
}"""
        val result = compileText(VMTarget(),  false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 9
        val assigns = st.filterIsInstance<Assignment>()
        (assigns[0].value as NumericLiteral).number shouldBe 12345
        (assigns[1].value as NumericLiteral).number shouldBe 0xffee
        (assigns[2].value as NumericLiteral).number shouldBe 0b1100001111110000
        (assigns[3].value as NumericLiteral).number shouldBe 3000001.141592654
    }

    test("oneliner") {
        val src="""
            main { sub start() { cx16.r0++ cx16.r1++ } }
            other { asmsub thing() { %asm {{ inx  rts }} } }
        """
        val result = compileText(Cx16Target(),  false, src, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        st.size shouldBe 3
    }

    test("sizeof() builtin function argument validation") {
        // Valid sizeof arguments should compile successfully
        val validSrc = """
%option enable_floats

main {
    sub start() {
        bool @shared b
        float @shared f
        word @shared w
        const long ll = 9999999
        ubyte @shared ub1, ub2
        struct List {
            bool b
            word w
            float f
            ^^List next
        }

        ^^List @shared lptr
        ^^float @shared fptr

        ub1 = sys.SIZEOF_BOOL
        ub2 = sys.SIZEOF_WORD
        ub1 = sys.SIZEOF_LONG
        ub2 = sys.SIZEOF_FLOAT
        ub1 = sys.SIZEOF_POINTER
        ub2 = sys.SIZEOF_UBYTE
        ub1 = sizeof(b)
        ub2 = sizeof(w)
        ub1 = sizeof(ll)
        ub2 = sizeof(f)
        ub1 = sizeof(lptr)
        ub2 = sizeof(fptr)
        ub1 = sizeof(bool)
        ub2 = sizeof(word)
        ub1 = sizeof(long)
        ub2 = sizeof(float)
        ub1 = sizeof(List)
        ub2 = sizeof(main.start.List)
        ub1 = sizeof(&w)
        ub2 = sizeof(&b)
        ub1 = sizeof(&&w)
        ub2 = sizeof(&&lptr)
        ub1 = sizeof(^^float)
        ub2 = sizeof(^^word)
        ub1 = sizeof(^^List)
    }
}"""
        val result = compileText(VMTarget(), false, validSrc, outputDir, writeAssembly = false)!!
        val st = result.compilerAst.entrypoint.statements
        // Check that all sizeof calls compiled to numeric literals
        val assignments = st.filterIsInstance<Assignment>()
        assignments.all { it.value is NumericLiteral } shouldBe true
    }

    test("sizeof() rejects invalid argument types") {
        // Invalid sizeof arguments should fail to compile
        compileText(VMTarget(), false, "main { sub start() { uword x = sizeof(42) } }", outputDir, writeAssembly = false) shouldBe null
        compileText(VMTarget(), false, "main { sub start() { uword x = sizeof(3 + 4) } }", outputDir, writeAssembly = false) shouldBe null
        compileText(VMTarget(), false, """main { sub start() { uword x = sizeof("hello") } }""", outputDir, writeAssembly = false) shouldBe null
        compileText(VMTarget(), false, "main { sub start() { uword x = sizeof([1,2,3]) } }", outputDir, writeAssembly = false) shouldBe null
        compileText(VMTarget(), false, "main { sub foo()->byte{return 1} sub start() { uword x = sizeof(foo()) } }", outputDir, writeAssembly = false) shouldBe null
        compileText(VMTarget(), false, "main { sub start() { uword x = sizeof(if true then 1 else 2) } }", outputDir, writeAssembly = false) shouldBe null
        compileText(VMTarget(), false, "main { ^^byte p sub start() { uword x = sizeof(p^^) } }", outputDir, writeAssembly = false) shouldBe null
    }

    test("union declaration parses at block level") {
        val src = SourceCode.Text("""
            main {
                union U {
                    ubyte b
                }
            }
        """.trimIndent())
        val module = parseModule(src, c64Target)
        val mainBlock = module.statements.filterIsInstance<Block>().single()
        val unionDecl = mainBlock.statements.filterIsInstance<StructDecl>().single()
        unionDecl.name shouldBe "U"
        unionDecl.isUnion shouldBe true
        unionDecl.fields.size shouldBe 1
    }

    test("union declaration parses at statement level inside a subroutine") {
        val src = SourceCode.Text("""
            main {
                sub start() {
                    union U {
                        ubyte b
                    }
                }
            }
        """.trimIndent())
        val module = parseModule(src, c64Target)
        val mainBlock = module.statements.filterIsInstance<Block>().single()
        val sub = mainBlock.statements.filterIsInstance<Subroutine>().single()
        val unionDecl = sub.statements.filterIsInstance<StructDecl>().single()
        unionDecl.name shouldBe "U"
        unionDecl.isUnion shouldBe true
    }

    test("union declaration visibility public and private") {
        val srcPublic = SourceCode.Text("""
            main {
                public union U {
                    ubyte b
                }
            }
        """.trimIndent())
        val modulePublic = parseModule(srcPublic, c64Target)
        val mainBlockPublic = modulePublic.statements.filterIsInstance<Block>().single()
        val unionPublic = mainBlockPublic.statements.filterIsInstance<StructDecl>().single()
        unionPublic.visibility shouldBe Visibility.PUBLIC

        val srcPrivate = SourceCode.Text("""
            main {
                private union U {
                    ubyte b
                }
            }
        """.trimIndent())
        val modulePrivate = parseModule(srcPrivate, c64Target)
        val mainBlockPrivate = modulePrivate.statements.filterIsInstance<Block>().single()
        val unionPrivate = mainBlockPrivate.statements.filterIsInstance<StructDecl>().single()
        unionPrivate.visibility shouldBe Visibility.PRIVATE
    }

    test("malformed union declaration hits error recovery like malformed struct") {
        val src = SourceCode.Text("""
            main {
                sub start() {
                    union {
                    }
                }
            }
        """.trimIndent())
        val ex = shouldThrow<MultipleParseErrors> {
            parseModule(src, c64Target)
        }
        // identical to malformed `struct {`: the recovery error plus the same
        // pre-existing follow-on error for the leftover block
        ex.errors.size shouldBe 2
        ex.errors[0].message shouldContain "Expected union name after 'union'"
    }

    test("'pointer' as pointee type is not mistaken for a struct named pointer") {
        // 'pointer' is reserved and cannot name a struct, so '^^pointer' is unambiguous:
        // it must resolve to a pointer-to-untyped-pointer, not a pointer to a struct.
        val src = SourceCode.Text("""
            main {
                struct Selector {
                    ubyte index
                    ^^pointer choices
                }
            }
        """.trimIndent())
        val module = parseModule(src, c64Target)
        val selector = module.statements.filterIsInstance<Block>().single()
            .statements.filterIsInstance<StructDecl>().single()
        val choices = selector.fields.single { it.name == "choices" }
        choices.type.base shouldBe BaseDataType.POINTER
        choices.type.sub shouldBe BaseDataType.POINTER
        choices.type.subType shouldBe null
    }

    test("'^^pointer' also works for variable declarations and sizeof()") {
        val result = compileText(VMTarget(), false, """
            main {
                ubyte[10] @shared data
                ^^pointer p

                sub start() {
                    p = &data[0]
                    p = sizeof(pointer)
                    p = sizeof(^^pointer)
                }
            }
        """.trimIndent(), outputDir, writeAssembly = false)!!
        result.compilerAst.entrypoint.statements.filterIsInstance<Assignment>().size shouldBe 3
    }

})
