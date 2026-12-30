package prog8.compiler.astprocessing

import prog8.ast.*
import prog8.ast.expressions.*
import prog8.ast.statements.*
import prog8.ast.walk.IAstVisitor
import prog8.code.core.*
import prog8.code.target.*
import prog8.compiler.builtinFunctionReturnTypes
import prog8.intermediate.IRParseException
import prog8.intermediate.parseIRCodeLine
import java.io.CharConversionException
import java.io.File
import kotlin.io.path.Path
import kotlin.math.floor

/**
 * Semantic analysis and error reporting.
 */
internal class AstChecker(private val program: Program,
                          private val errors: IErrorReporter,
                          private val options: CompilationOptions
) : IAstVisitor {

    private fun arrayByteLimit(decl: VarDecl): Int =
        if(decl.type==VarDeclType.MEMORY && options.compTarget.cpu.is6502 && decl.datatype.sub?.isNumericOrBool==true) 65535
        else options.compTarget.ARRAY_SIZE_LIMIT.toInt()

    override fun visit(program: Program) {
        require(program === this.program)
        // there must be a single 'main' block with a 'start' subroutine for the program entry point.
        val mainBlocks = program.modules.flatMap { it.statements }.filter { b -> b is Block && b.name=="main" }.map { it as Block }
        if(mainBlocks.size>1)
            errors.err("more than one 'main' block", mainBlocks[0].position)
        if(mainBlocks.isEmpty())
            errors.err("there is no 'main' block", program.modules.firstOrNull()?.position ?: Position.DUMMY)

        for(mainBlock in mainBlocks) {
            val startSub = mainBlock.subScope("start") as? Subroutine
            if (startSub == null) {
                errors.err("missing program entrypoint ('start' subroutine in 'main' block)", mainBlock.position)
            } else {
                if (startSub.parameters.isNotEmpty() || startSub.returntypes.isNotEmpty())
                    errors.err("program entrypoint subroutine can't have parameters and/or return values", startSub.position)
                if (startSub.visibility == Visibility.PRIVATE)
                    errors.err("program entrypoint subroutine 'start' cannot be private", startSub.position)
            }
        }

        if(options.floats) {
            if (options.zeropage !in arrayOf(ZeropageType.FLOATSAFE, ZeropageType.BASICSAFE, ZeropageType.DONTUSE ))
                errors.err("when floats are enabled, zero page type should be 'floatsafe' or 'basicsafe' or 'dontuse'", program.toplevelModule.position)
        }

        super.visit(program)
    }

    override fun visit(module: Module) {
        super.visit(module)
        if(module.name.startsWith('_'))
            errors.err("identifiers cannot start with an underscore", module.position)
        if("::" in module.name)
            errors.err("only enum members can be accessed with '::' syntax", module.position)
        val directives = module.statements.filterIsInstance<Directive>().groupBy { it.directive }
        directives.filter { it.value.size > 1 }.forEach{ entry ->
            when(entry.key) {
                "%output", "%launcher", "%zeropage", "%address", "%memtop", "%varsaddress", "%encoding" ->
                    entry.value.forEach { errors.err("directive can just occur once", it.position) }
            }
        }
    }

    override fun visit(identifier: IdentifierReference) {

        val parentExpr = identifier.parent as? BinaryExpression
        if(parentExpr?.operator==".") {
            return  // identifiers will be checked over at the BinaryExpression itself
        }

        if(identifier.nameInSource.any { it.startsWith('_') })
            errors.err("identifiers cannot start with an underscore", identifier.position)

        if(identifier.nameInSource.any { it=="void" }) {
            // 'void' as "identifier" is only allowed as part of a multi-assignment expression
            if (!(identifier.nameInSource == listOf("void") && (identifier.parent as? AssignTarget)?.multi?.isNotEmpty() == true
                || identifier.parent is AssignTarget && (identifier.parent.parent as? AssignTarget)?.multi?.isNotEmpty() == true)
            ) {
                errors.err("identifiers cannot contain the 'void' keyword", identifier.position)
            }
        }

        val stmt = identifier.targetStatement(program.builtinFunctions)
        if(identifier.nameInSource.any { "::" in it }) {
            val vartype = (stmt as? VarDecl)?.type
            if(vartype!=VarDeclType.CONST) {
                errors.err("only enum members can be accessed with '::' syntax", identifier.position)
            }
        }
        if(stmt==null) {
            if(identifier.parent is ArrayIndexedExpression) {
                // might be a pointer dereference chain
                val ppExpr = identifier.parent.parent as? BinaryExpression
                if(ppExpr?.operator==".")
                    return  // identifiers will be checked over at the BinaryExpression itself
            }
            errors.undefined(identifier.nameInSource, identifier.firstTarget(program.builtinFunctions)==null, identifier.position)
        }
        else {
            val target = stmt as? VarDecl
            if (target != null && target.origin == VarDeclOrigin.SUBROUTINEPARAM) {
                if (target.definingSubroutine!!.isAsmSubroutine) {
                    if (target.definingSubroutine!!.parameters.any { it.name == identifier.nameInSource.last() })
                        errors.err("cannot refer to parameter of asmsub by name", identifier.position)
                }
            }
        }

        if(identifier.nameInSource.size>1) {
            val lookupModule = identifier.definingScope.lookup(identifier.nameInSource[0])
            if(lookupModule is VarDecl && !lookupModule.datatype.isPointer && !lookupModule.datatype.isStructInstance) {
                errors.err("ambiguous symbol name, block name expected but found variable", identifier.position)
            }
        }
    }

    private fun checkPrivateTypeAccess(type: DataType, position: Position, currentBlock: Block) {
        val struct = type.subType
        if(struct is StructDecl) {
            val structBlock = struct.definingBlock
            val hasPrivateSymbolsOption = "private_symbols" in structBlock.options()
                    || (structBlock.parent is Module && "private_symbols" in (structBlock.parent as Module).options())

            if(hasPrivateSymbolsOption) {
                if(struct.visibility != Visibility.PUBLIC && currentBlock !== structBlock)
                    errors.err("cannot access struct '${struct.scopedName.joinToString(".")}' from outside its block (not public)", position)
            } else {
                if(struct.visibility == Visibility.PRIVATE && currentBlock !== structBlock)
                    errors.err("cannot access private struct '${struct.scopedName.joinToString(".")}' from outside its block", position)
            }
        }
    }

    override fun visit(unrollLoop: UnrollLoop) {
        val iterations = unrollLoop.iterations.constValue(program)?.number?.toInt()
        if(iterations==null) {
            errors.err("unroll needs constant number of iterations", unrollLoop.position)
        } else {
            if (iterations !in 0..65535)
                errors.err("invalid number of unrolls", unrollLoop.position)
            unrollLoop.body.statements.forEach {
                if (it !is InlineAssembly && it !is Assignment && it !is FunctionCallStatement)
                    errors.err("invalid statement in unroll loop", it.position)
            }
            if (iterations * unrollLoop.body.statements.size > 256) {
                if(!options.compTarget.cpu.is68k)
                    errors.warn("large number of unrolls, potential code size issue", unrollLoop.position)
            }
        }
        super.visit(unrollLoop)
    }

    private fun countReturnValues(expr: Expression): Int {
        // Count how many return values an expression contributes
        // A function call that returns multiple values contributes multiple
        return if (expr is FunctionCallExpression) {
            when (val target = expr.target.targetStatement(program.builtinFunctions)) {
                is Subroutine -> target.returntypes.size
                is BuiltinFunctionPlaceholder -> {
                    val types = program.builtinFunctions.returnTypes(expr.target.nameInSource[0])
                    types.size
                }
                else -> 1
            }
        }
        else 1
    }

    override fun visit(returnStmt: Return) {
        val expectedReturnValues = returnStmt.definingSubroutine?.returntypes ?: emptyList()
        val actualReturnCount = returnStmt.values.sumOf { countReturnValues(it) }
        if(actualReturnCount<expectedReturnValues.size) {
            errors.err("too few return values for the subroutine: expected ${expectedReturnValues.size} got $actualReturnCount", returnStmt.position)
        }
        else if(actualReturnCount>expectedReturnValues.size) {
            errors.err("too many return values for the subroutine: expected ${expectedReturnValues.size} got $actualReturnCount", returnStmt.position)
        }
        for([expectedDt, actual] in expectedReturnValues.zip(returnStmt.values)) {
            val valueDt = actual.inferType(program)
            if(valueDt.isKnown) {
                val valueDataType = valueDt.getOrUndef()
                if (expectedDt != valueDataType) {
                    if(expectedDt.isUnsignedWord && (valueDataType.isIterable || valueDataType.isPointer)) {
                        // you can return a string or array or pointer when an uword (pointer) is returned
                    } else if(valueDt issimpletype BaseDataType.UWORD && expectedDt.isString) {
                        // you can return an uword pointer when the return type is a string
                    } else if(expectedDt.isLong && options.compTarget.POINTER_MEM_SIZE>2u && (valueDataType.isIterable || valueDataType.isPointer)) {
                        // you can return a string or array or pointer when a long (pointer) is returned on 32-bit targets
                    } else if((valueDataType.isUnsignedWord || valueDataType.isByte || valueDataType.isLong) && expectedDt.isPointer) {
                        // you can return an uword/ubyte/byte/long value when a pointer is required
                        if(options.compTarget.POINTER_MEM_SIZE>2u && !valueDataType.isLong)
                            errors.err("incompatible return value type $valueDt for $expectedDt (use explicit typecast?)", actual.position)
                    } else {
                        errors.err("return value type $valueDt doesn't match subroutine return type $expectedDt", actual.position)
                    }
                }
            }
        }

        val statements = (returnStmt.parent as IStatementContainer).statements
        val myIndex = statements.indexOf(returnStmt)
        if(myIndex>=0 && myIndex<statements.size-1) {
            val stmtAfterReturn = statements[myIndex+1]
            if(stmtAfterReturn.position.line==returnStmt.position.line) {
                // this error is not generated by the parser, unfortunately.
                // it parses "return somestatement"  as:  "return"  "somestatement"  (and this then only results in a warning about unreachable code).
                errors.err("a statement is not a return value", stmtAfterReturn.position)
            }
        }

        super.visit(returnStmt)
    }

    override fun visit(ifElse: IfElse) {
        checkCondition(ifElse.condition)

        val constvalue = ifElse.condition.constValue(program)
        if(constvalue!=null) {
            errors.warn("condition is always ${constvalue.asBooleanValue}", ifElse.condition.position)
        }

        checkIfElseChainAsWhen(ifElse)
        super.visit(ifElse)
    }

    private fun checkIfElseChainAsWhen(ifElse: IfElse) {
        // only consider the outermost link of a chain, otherwise a single long chain reports repeatedly
        val scope = ifElse.parent
        if(scope is AnonymousScope && scope.parent is IfElse && (scope.parent as IfElse).elsepart===scope)
            return

        // walk down the `else if` chain, gathering the constants that are compared against one and the same value
        val testedValues = mutableSetOf<Double>()
        var tested: Expression? = null
        var node: IfElse? = ifElse
        var choices = 0
        while(node!=null) {
            val binExpr = node.condition as? BinaryExpression ?: return
            val rightConst = binExpr.right as? NumericLiteral ?: return
            if(binExpr.operator!="==")
                return
            // a side-effecting expression is re-evaluated by every link in the chain, but only once by a when
            if(binExpr.left.hasSideEffects(options.compTarget))
                return
            if(tested==null)
                tested = binExpr.left
            else if(!(binExpr.left isSameAs tested))
                return
            // a repeated constant isn't expressible as a when choice (it would be a compile error)
            if(!testedValues.add(rightConst.number))
                return
            choices++
            node = node.elsepart.statements.singleOrNull() as? IfElse
        }

        if(choices>=3)
            errors.info("chain of if-else on the same value is better written as a when statement", ifElse.position)
    }

    override fun visit(forLoop: ForLoop) {

        if (forLoop.linkedVia != null) {
            val loopVarDecl = forLoop.loopVar.targetVarDecl()
            if (loopVarDecl == null || !loopVarDecl.datatype.isPointer) {
                errors.err("linked-list for loop requires a pointer loop variable", forLoop.position)
            } else {
                checkLinkedForLoop(forLoop, loopVarDecl.datatype, program, errors)
            }
            super.visit(forLoop)
            return
        }

        if (forLoop.linkedUntil != null) {
            errors.err("'until' can only be used in linked-list for loops", forLoop.position)
        }

        fun checkUnsignedLoopDownto0(range: RangeExpression?) {
            if(range==null)
                return
            val stepConst = range.step.constValue(program)?.number ?: return
            if(stepConst < -1.0) {
                val limit = range.to.constValue(program)?.number
                if(limit==0.0 && range.from.constValue(program)==null)
                    errors.err("for unsigned loop variable it's not possible to count down with step != -1 from a non-const value to exactly zero due to value wrapping", forLoop.position)
            }
        }

        // step validation for non-range iterables
        if(forLoop.step != null) {
            if(forLoop.iterable is RangeExpression) {
                errors.err("step on for-loop cannot be combined with range step - use 'to/downto ... step ...' inside the range", forLoop.position)
            } else {
                val stepVal = forLoop.step!!.constValue(program)?.number
                if(stepVal==null) {
                    errors.err("step for non-range iterable must be a constant 1 or -1", forLoop.position)
                } else if(stepVal != 1.0 && stepVal != -1.0) {
                    errors.err("step for non-range iterable must be 1 or -1 (arrays and strings have no stride)", forLoop.position)
                }
            }
        }

        val iterableDt = forLoop.iterable.inferType(program).getOrUndef()
        val isTypedForLoop = forLoop.loopVarType != null

        if(forLoop.iterable is IFunctionCall) {
            errors.err("can not loop over function call return value", forLoop.position)
        } else if(!(iterableDt.isIterable || iterableDt.isPointerToByte) && forLoop.iterable !is RangeExpression) {
            if (iterableDt.isPointer && iterableDt.subType != null)
                errors.err("pointer-linked for loop requires an explicit 'via .field'", forLoop.position)
            else
                errors.err("can only loop over an iterable type", forLoop.position)
        } else {
            val loopvar = forLoop.loopVar.targetVarDecl()
            if(loopvar==null || loopvar.type== VarDeclType.CONST) {
                errors.err("for loop requires a variable to loop with", forLoop.position)
            } else {
                when (loopvar.datatype.base) {
                    BaseDataType.UBYTE -> {
                        if (!iterableDt.isUnsignedByte && !iterableDt.isUnsignedByteArray && !iterableDt.isString && !iterableDt.isPointerToByte)
                            errors.err("ubyte loop variable can only loop over unsigned bytes or strings", forLoop.position)
                        checkUnsignedLoopDownto0(forLoop.iterable as? RangeExpression)
                    }

                    BaseDataType.BOOL -> {
                        if (!iterableDt.isBoolArray)
                            errors.err("bool loop variable can only loop over boolean array", forLoop.position)
                    }

                    BaseDataType.UWORD -> {
                        if (!iterableDt.isUnsignedByte && !iterableDt.isUnsignedWord && !iterableDt.isString &&
                            !iterableDt.isUnsignedByteArray && !iterableDt.isUnsignedWordArray &&
                            !iterableDt.isSplitWordArray(options.compTarget)
                        )
                            errors.err("uword loop variable can only loop over unsigned bytes, words or strings", forLoop.position)

                        checkUnsignedLoopDownto0(forLoop.iterable as? RangeExpression)
                    }

                    BaseDataType.BYTE -> {
                        if (!iterableDt.isSignedByte && !iterableDt.isSignedByteArray)
                            errors.err("byte loop variable can only loop over bytes", forLoop.position)
                    }

                    BaseDataType.WORD -> {
                        if (!iterableDt.isSignedByte && !iterableDt.isSignedWord &&
                            !iterableDt.isSignedByteArray && !iterableDt.isUnsignedByteArray &&
                            !iterableDt.isSignedWordArray && !iterableDt.isUnsignedWordArray &&
                            !(isTypedForLoop && iterableDt.isString)
                        )
                            errors.err("word loop variable can only loop over bytes or words", forLoop.position)
                    }

                    BaseDataType.LONG -> {
                        if(!options.compTarget.cpu.is68k)
                            errors.warn("for loop using a long counter could be very slow", forLoop.position)
                    }

                    BaseDataType.FLOAT -> {
                        // Looping over float variables is very inefficient because the loopvar is going to
                        // get copied over with new values all the time. We don't support this for now.
                        // Loop with an integer index variable if you really need to... or write different code.
                        errors.err("for loop only supports integers", forLoop.position)
                    }

                    BaseDataType.POINTER -> {
                        if (!iterableDt.isUnsignedWord) {
                            if (iterableDt.isPointerArray || iterableDt.isUnsignedWordArray || iterableDt.isLongArray) {
                                val elementDt = iterableDt.elementType()
                                if(loopvar.datatype != elementDt) {
                                    if(!elementDt.isUnsignedWord)
                                        errors.err("loopvar type differs from the pointer types in the collection", forLoop.position)
                                }

                            } else
                                errors.err("pointer loop variable can only loop over pointers or unsigned words", forLoop.position)
                        }

                        checkUnsignedLoopDownto0(forLoop.iterable as? RangeExpression)
                    }

                    else -> errors.err("loop variable must be numeric or pointer type", forLoop.position)
                }

                if(errors.noErrors()) {
                    // check loop range values
                    val range = forLoop.iterable as? RangeExpression
                    if(range!=null) {
                        val from = range.from as? NumericLiteral
                        val to = range.to as? NumericLiteral
                        if(from != null)
                            checkValueTypeAndRange(loopvar.datatype, from)
                        else if(range.from.inferType(program).isNotAssignableTo(loopvar.datatype))
                            errors.err("range start value is incompatible with loop variable type", range.position)
                        if(to != null)
                            checkValueTypeAndRange(loopvar.datatype, to)
                        else if(!(range.to.inferType(program) istype loopvar.datatype))
                            errors.err("range end value is incompatible with loop variable type", range.position)
                    }
                }
            }
        }

        super.visit(forLoop)
    }


    override fun visit(jump: Jump) {
        val ident = jump.target as? IdentifierReference
        if(ident!=null) {
            val targetStatement = ident.checkFunctionOrLabelExists(program, jump, errors)
            if(targetStatement!=null) {
                if(targetStatement is BuiltinFunctionPlaceholder)
                    errors.err("can't jump to a builtin function", jump.position)
            }
            if(targetStatement is Subroutine && targetStatement.parameters.any()) {
                errors.err("can't jump to a subroutine that takes parameters", jump.position)
            }
        } else {
            val addr = jump.target.constValue(program)?.number
            val maxAddr = if(options.compTarget.POINTER_MEM_SIZE > 2u) 4294967295.0 else 65535.0
            if (addr != null && addr !in 0.0..maxAddr)
                errors.err("goto address must fit in a pointer", jump.position)

            val addressDt = jump.target.inferType(program).getOrUndef()
            val validAddrType = addressDt.isUnsignedByte || addressDt.isUnsignedWord ||
                    (options.compTarget.POINTER_MEM_SIZE > 2u && addressDt.isLong)
            if(!validAddrType)
                errors.err("goto address must fit in a pointer", jump.position)
        }
        super.visit(jump)
    }

    override fun visit(alias: Alias) {
        throw FatalAstException("all Alias nodes should have been removed from the AST ${alias.position}")
    }

    override fun visit(block: Block) {
        if(block.name.startsWith('_'))
            errors.err("identifiers cannot start with an underscore", block.position)
        if("::" in block.name)
            errors.err("only enum members can be accessed with '::' syntax", block.position)

        val addr = block.address
        if (addr!=null) {
            val maxAddr = if(options.compTarget.POINTER_MEM_SIZE > 2u) 0xffffffffu else 65535u
            if (addr > maxAddr)
                errors.err($$"block address must be valid integer 0..$ffff", block.position)
        }

        for (statement in block.statements) {
            val ok = when (statement) {
                is Alias,
                is Block,
                is Directive,
                is Label,
                is VarDecl,
                is MemorySlabReservation,
                is Subroutine,
                is StructDecl,
                is InlineAssembly,
                is IStatementContainer -> true
                is Assignment -> {
                    var prev = statement.previousSibling()
                    while (prev is MemorySlabReservation) prev = prev.previousSibling()
                    val target = statement.target.identifier?.targetStatement()
                    target === prev      // an initializer assignment is okay
                }
                else -> false
            }
            if (!ok) {
                errors.err("non-declarative statement occurs in block scope, where it will never be executed. Move it to a subroutine instead.", statement.position)
                break
            }
        }

        super.visit(block)
    }

    override fun visit(label: Label) {
        if(label.name.startsWith('_'))
            errors.err("identifiers cannot start with an underscore", label.position)
        if("::" in label.name)
            errors.err("only enum members can be accessed with '::' syntax", label.position)

        // scope check
        if(label.parent !is Block && label.parent !is Subroutine && label.parent !is AnonymousScope) {
            errors.err("Labels can only be defined in the scope of a block, a loop body, or within another subroutine", label.position)
        }
        super.visit(label)
    }

    private fun hasReturnOrExternalJumpOrRts(scope: IStatementContainer): Boolean {
        class Searcher: IAstVisitor
        {
            var count=0

            override fun visit(returnStmt: Return) {
                count++
            }
            override fun visit(jump: Jump) {
                val jumpTarget = (jump.target as? IdentifierReference)?.targetStatement()
                if(jumpTarget!=null) {
                    val sub = jump.definingSubroutine
                    val targetSub = jumpTarget as? Subroutine ?: jumpTarget.definingSubroutine
                    if(sub !== targetSub)
                        count++
                }
                else count++
            }

            override fun visit(inlineAssembly: InlineAssembly) {
                if(inlineAssembly.hasReturnOrRts())
                    count++
            }
            override fun visit(directive: Directive) {
                // an included assembly file may contain the return; scan it the same way
                if(directive.directive=="%asminclude") {
                    loadAsmIncludeText(directive)?.let {
                        if(InlineAssembly(it, false, directive.position).hasReturnOrRts())
                            count++
                    }
                }
            }
        }

        val s=Searcher()
        for(stmt in scope.statements) {
            stmt.accept(s)
            if(s.count>0)
                return true
        }
        return s.count > 0
    }

    override fun visit(subroutine: Subroutine) {
        fun err(msg: String) = errors.err(msg, subroutine.position)

        if(subroutine.name.startsWith('_'))
            errors.err("identifiers cannot start with an underscore", subroutine.position)
        if("::" in subroutine.name)
            errors.err("only enum members can be accessed with '::' syntax", subroutine.position)

        if(subroutine.name in BuiltinFunctions)
            err("cannot redefine a built-in function")

        if(subroutine.parameters.size>6 && !subroutine.isAsmSubroutine && !subroutine.definingBlock.isInLibrary)
            errors.info("subroutine has a large number of parameters, this is slow if called often", subroutine.position)

        val uniqueNames = subroutine.parameters.mapTo(mutableSetOf()) { it.name }
        if(uniqueNames.size!=subroutine.parameters.size)
            err("parameter names must be unique")

        val bank = subroutine.asmAddress?.constbank
        if (bank!=null) {
            if (bank > 255u) err("bank must be 0 to 255")
            if (subroutine.asmAddress?.varbank!=null) throw FatalAstException("need either constant or variable bank")
        }
        val varbank = subroutine.asmAddress?.varbank
        if(varbank!=null) {
            val targetSub = varbank.targetSubroutine()
            if (targetSub != null) {
                if (targetSub.parameters.size != 1 || !targetSub.parameters[0].type.isUnsignedByte)
                    err("bank subroutine must have exactly one ubyte parameter (call id)")
                if (targetSub.returntypes.singleOrNull()?.isUnsignedByte != true)
                    err("bank subroutine must return a single ubyte")
                if (targetSub.asmAddress?.constbank != null || targetSub.asmAddress?.varbank != null)
                    err("bank subroutine cannot itself be a banked routine")
            } else if (varbank.targetVarDecl()?.datatype?.isUnsignedByte != true) {
                err("@bank must be a ubyte variable or a subroutine(ubyte callid) returning ubyte")
            }
        }
        if(subroutine.inline && subroutine.asmAddress!=null)
            throw FatalAstException("extsub can never be inline")

        val address = subroutine.asmAddress?.address
        if(address != null && address !is NumericLiteral)
            err("address must be a constant")

        val currentBlock = subroutine.definingBlock
        subroutine.parameters.forEach { param ->
            if(param.type.isPointer || param.type.isStructInstance)
                checkPrivateTypeAccess(param.type, subroutine.position, currentBlock)
        }
        subroutine.returntypes.forEach { rt ->
            if(rt.isPointer || rt.isStructInstance)
                checkPrivateTypeAccess(rt, subroutine.position, currentBlock)
        }

        super.visit(subroutine)

        // subroutine must contain at least one 'return' or 'goto'
        // (or if it has an asm block, that must contain a 'rts' or 'jmp' or 'bra')
        var haveReturnError = false
        if(!hasReturnOrExternalJumpOrRts(subroutine)) {
            if (subroutine.returntypes.isNotEmpty()) {
                // for asm subroutines with an address, no statement check is possible.
                // the same goes for a subroutine whose body is a binary blob (%asmbinary):
                // opaque machine code is trusted to return properly.
                val hasBlob = subroutine.statements.any { it is Directive && it.directive=="%asmbinary" }
                if (subroutine.asmAddress == null && !subroutine.inline && !hasBlob) {
                    err("non-inline subroutine has result value(s) and thus must have at least one 'return' or external 'goto' in it (or the assembler equivalent in case of %asm)")
                    haveReturnError = true
                }
            }
        }

        val lastStatement = subroutine.statements.reversed().dropWhile { it is Subroutine || it is VarDecl || it is Directive || (it is Assignment && it.origin== AssignmentOrigin.VARINIT) }.firstOrNull()
        if(!haveReturnError && !subroutine.isAsmSubroutine && !subroutine.inline && subroutine.returntypes.isNotEmpty() && lastStatement !is Return) {
            if(lastStatement==null)
                err("subroutine '${subroutine.name}' has result value(s) but doesn't end with a return statement")
            else {
                val returnError = when (lastStatement) {
                    is Jump, is OnGoto -> false
                    is IStatementContainer -> !hasReturnOrExternalJumpOrRts(lastStatement as IStatementContainer)
                    is InlineAssembly -> !lastStatement.hasReturnOrRts()
                    is ForLoop -> hasReturnOrExternalJumpOrRts(lastStatement.body)
                    is IfElse -> !hasReturnOrExternalJumpOrRts(lastStatement.truepart) && !hasReturnOrExternalJumpOrRts(lastStatement.elsepart)
                    is ConditionalBranch -> !hasReturnOrExternalJumpOrRts(lastStatement.truepart) && !hasReturnOrExternalJumpOrRts(lastStatement.elsepart)
                    is RepeatLoop -> {
                        lastStatement.iterations!=null || !hasReturnOrExternalJumpOrRts(lastStatement.body)
                    }
                    is UntilLoop -> !hasReturnOrExternalJumpOrRts(lastStatement.body)
                    is WhileLoop -> !hasReturnOrExternalJumpOrRts(lastStatement.body)
                    is When -> lastStatement.choices.all { !hasReturnOrExternalJumpOrRts(it.statements) }
                    else -> true
                }

                if(returnError) {
                    val pos = if(lastStatement is Subroutine) subroutine.position else lastStatement.position
                    errors.err("subroutine '${subroutine.name}' has result value(s) but doesn't end with a return statement", pos)
                }
            }
        }

        if(subroutine.parent !is Block && subroutine.parent !is Subroutine)
            err("subroutines can only be defined in the scope of a block or within another subroutine")

        val asmBody = subroutine.statements.filter { it !is Directive }
        if(options.compTarget.cpu.is68k && !subroutine.definingBlock.isInLibrary && asmBody.isNotEmpty() && asmBody.all { it is InlineAssembly }) {
            val body = asmBody.joinToString("\n") { (it as InlineAssembly).assembly }
            val returns = subroutine.asmReturnvaluesRegisters.mapNotNull { it.registerOrPair?.name?.lowercase() }.toSet()
            val isAmiga = options.compTarget.name == Amiga500Target.NAME || options.compTarget.name == Amiga1200Target.NAME
            val unsaved = M68kSaveRules.unsavedWrites(body, returns, isAmiga)
            if(unsaved.isNotEmpty())
                errors.warn("'${subroutine.name}' changes ${unsaved.map { it.uppercase() }.sorted().joinToString(", ")} without saving it: " +
                    "m68k subroutines must save and restore every D2-D7, A2-A5${if (isAmiga) "" else ", A6"} and FP2-FP7 register they change${if (isAmiga) " (an OS call through A6 also changes D6)" else ""}",
                    subroutine.position)
        }

        if(subroutine.isAsmSubroutine) {
            if(subroutine.asmParameterRegisters.size != subroutine.parameters.size)
                err("number of asm parameter registers is not the isSameAs as number of parameters")
            if(subroutine.asmReturnvaluesRegisters.size != subroutine.returntypes.size)
                err("number of return registers is not the isSameAs as number of return values")
            for(param in subroutine.parameters.zip(subroutine.asmParameterRegisters)) {
                if(param.second.registerOrPair in arrayOf(RegisterOrPair.A, RegisterOrPair.X, RegisterOrPair.Y)) {
                    if (!param.first.type.isByteOrBool)
                        errors.err("parameter '${param.first.name}' should be (u)byte or bool", param.first.position)
                }
                else if(param.second.registerOrPair in arrayOf(RegisterOrPair.AX, RegisterOrPair.AY, RegisterOrPair.XY)) {
                    if (!param.first.type.isWord && !param.first.type.isString && !param.first.type.isArray && !param.first.type.isPointer) {
                        err("parameter '${param.first.name}' should be (u)word, str or a pointer")
                    }
                }
                else if(param.second.statusflag!=null) {
                    if (!param.first.type.isBool)
                        errors.err("parameter '${param.first.name}' should be of type bool", param.first.position)
                }
            }
            subroutine.returntypes.zip(subroutine.asmReturnvaluesRegisters).forEachIndexed { index, pair ->
                if(pair.second.registerOrPair in arrayOf(RegisterOrPair.A, RegisterOrPair.X, RegisterOrPair.Y)) {
                    if (!pair.first.isByteOrBool)
                        err("return type #${index + 1} should be (u)byte")
                }
                else if(pair.second.registerOrPair in arrayOf(RegisterOrPair.AX, RegisterOrPair.AY, RegisterOrPair.XY)) {
                    if (!pair.first.isWord && !pair.first.isString && !pair.first.isArray && pair.first!=DataType.pointer(BaseDataType.UBYTE))
                        err("return type #${index + 1} should be (u)word/address or ^^ubyte")
                }
                else if(pair.second.statusflag!=null) {
                    if (!pair.first.isBool)
                        err("return type #${index + 1} should be bool")
                }
            }

            val regsUsed = mutableListOf<RegisterOrPair>()
            val statusflagUsed = mutableListOf<Statusflag>()
            fun countRegisters(from: Iterable<RegisterOrStatusflag>) {
                regsUsed.clear()
                statusflagUsed.clear()
                for(p in from) {
                    when(p.registerOrPair) {
                        null -> {
                            if (p.statusflag != null)
                                statusflagUsed += p.statusflag!!
                        }
                        RegisterOrPair.AX -> {
                            regsUsed += RegisterOrPair.A
                            regsUsed += RegisterOrPair.X
                        }
                        RegisterOrPair.AY -> {
                            regsUsed += RegisterOrPair.A
                            regsUsed += RegisterOrPair.Y
                        }
                        RegisterOrPair.XY -> {
                            regsUsed += RegisterOrPair.X
                            regsUsed += RegisterOrPair.Y
                        }
                        else -> regsUsed += p.registerOrPair!!
                    }
                }
            }
            countRegisters(subroutine.asmParameterRegisters)
            if(regsUsed.size != regsUsed.toSet().size)
                err("a register is used multiple times in the parameters")
            if(statusflagUsed.size != statusflagUsed.toSet().size)
                err("a status flag is used multiple times in the parameters")

            countRegisters(subroutine.asmReturnvaluesRegisters)
            if(regsUsed.size != regsUsed.toSet().size)
                err("a register is used multiple times in the return values")
            if(statusflagUsed.size != statusflagUsed.toSet().size)
                err("a status flag is used multiple times in the return values")

            for(reg in subroutine.asmClobbers) {
                if(regsUsed.contains(RegisterOrPair.fromCpuRegister(reg)))
                    err("a return register is also in the clobber list")
            }

            if(options.compTarget.cpu.is68k && subroutine.asmAddress == null && subroutine.asmClobbers.isNotEmpty()) {
                err("an asmsub on m68k cannot declare clobbers(...): the subroutine itself must save/restore the " +
                    "registers it changes (D2-D6/A2-A4/FP2-FP7, and D7 or A5 when it uses them)")
            }

            if(subroutine.statements.any{it !is InlineAssembly && !(it is Directive && (it.directive=="%asmbinary" || it.directive=="%asminclude"))})
                err("asmsub can only contain inline assembly (%asm), binary blobs (%asmbinary) and assembly includes (%asminclude)")

            val statusFlagsNoCarry = subroutine.asmParameterRegisters.mapNotNull { it.statusflag }.toSet() - Statusflag.Pc
            if(statusFlagsNoCarry.isNotEmpty())
                err("can only use Carry as status flag parameter")
        } else {
            // normal subroutines only can have R0-R15 as param registers
            val paramsWithRegs = subroutine.parameters.filter { it.registerOrPair!=null }
            val regsUsed = paramsWithRegs.map { it.registerOrPair!! }
            if(regsUsed.size != regsUsed.toSet().size) {
                err("a register is used multiple times in the parameters")
            }
        }

        // Non-string and non-ubytearray Pass-by-reference datatypes can not occur as parameters to a subroutine directly
        // Instead, their reference (address) should be passed (as an UWORD).
        for(p in subroutine.parameters) {
            if (!subroutine.isAsmSubroutine && p.registerOrPair!=null) {
                if (p.registerOrPair !in Cx16VirtualRegisters && p.registerOrPair !in CombinedLongRegisters)
                    errors.err("can only use R0-R15 as register param for normal subroutines", p.position)
                else {
                    if(!options.ignoreFootguns)
                        errors.warn("\uD83D\uDCA3 footgun: reusing R0-R15 as parameters risks overwriting due to clobbering or no callstack", subroutine.position)
                    if(!p.type.isInteger && !p.type.isBool && !p.type.isPointer) {
                        errors.err("can only use register param when type is boolean, integer or pointer", p.position)
                    }
                }
            }

            if(p.name.startsWith('_'))
                errors.err("identifiers cannot start with an underscore", p.position)
            if("::" in p.name)
                errors.err("only enum members can be accessed with '::' syntax", p.position)

            if(p.type.isPassByRef && !p.type.isString && !p.type.isUnsignedByteArray) {
                errors.err("this pass-by-reference type can't be used as a parameter type.", p.position)
            }

            if (p.type.isPointer) {
                if(p.type.sub==BaseDataType.STR)
                    errors.err("^^str is not a valid pointer type, use ^^ubyte?", p.position)
                if (p.type.subType == null && p.type.subTypeFromAntlr!=null)
                    errors.err("cannot find struct type ${p.type.subTypeFromAntlr?.joinToString(".")}", p.position)
            }

            if(p.type.isStructInstance)
                errors.err("structs can only be passed via a pointer", p.position)
        }

        for([index, r] in subroutine.returntypes.withIndex()) {
            if(r.isPointer && r.subType==null && r.subTypeFromAntlr!=null)
                err("return type #${index+1}: cannot find struct type ${r.subTypeFromAntlr?.joinToString(".")}")

            if(r.isStructInstance)
                err("structs can only be returned via a pointer")

            if(r.isPointer && r.sub==BaseDataType.STR)
                err("^^str is not a valid return type, use ^^ubyte?")
        }

        if(!subroutine.isAsmSubroutine)
            checkReturnValueRegisterBudget(subroutine)
    }

    private fun checkReturnValueRegisterBudget(subroutine: Subroutine) {
        val types = subroutine.returntypes
        if(types.isEmpty()) return
        if(types.size > 16) {
            errors.err("cannot have more than 16 return values", subroutine.position)
            return
        }
        if(options.compTarget.cpu.is6502) {
            if(types.size > 1 && types.count { it.isFloat } > 1)
                errors.err("can only have a single float value in a multi-value result on 6502 targets", subroutine.position)
            if(types.size > 1) {
                var available = 16
                if(types.first().isLong)
                    available -= 2
                for([index, type] in types.drop(1).withIndex()) {
                    if(type.isFloat) continue
                    val cost = if(type.isLong) 2 else 1
                    if(cost > available) {
                        errors.err("too many return values for the 6502 target: return value #${index+2} of type $type does not fit in the available return registers", subroutine.position)
                        break
                    }
                    available -= cost
                }
            }
        } else {
            val dataCount = types.count { !it.isFloat && (it.isNumericOrBool || it.isPointer) }
            val floatCount = types.count { it.isFloat }
            if(dataCount > 8)
                errors.err("cannot have more than 8 non-float return values on this target (got $dataCount)", subroutine.position)
            if(floatCount > 8)
                errors.err("cannot have more than 8 float return values on this target (got $floatCount)", subroutine.position)
        }
    }

    override fun visit(untilLoop: UntilLoop) {
        checkCondition(untilLoop.condition)
        super.visit(untilLoop)
    }

    override fun visit(whileLoop: WhileLoop) {
        checkCondition(whileLoop.condition)
        super.visit(whileLoop)
    }

    override fun visit(repeatLoop: RepeatLoop) {
        val iterations = repeatLoop.iterations?.constValue(program)
        if (iterations != null) {
            require(floor(iterations.number)==iterations.number)
            if (iterations.number < 0.0)
                errors.err("repeat count cannot be negative", iterations.position)
            else if (iterations.number > 65536.0 && !options.compTarget.cpu.is68k)
                errors.warn("repeat using a long counter could be very slow", iterations.position)
        }
        
        if(repeatLoop.iterations?.inferType(program)?.isLong==true) {
            if(!options.compTarget.cpu.is68k)
                errors.warn("repeat using a long counter could be very slow", repeatLoop.iterations!!.position)
        }

        val ident = repeatLoop.iterations as? IdentifierReference
        if(ident!=null) {
            val target = ident.targetStatement()
            if(target !is VarDecl && target !is StructFieldRef)
                errors.err("invalid assignment value", ident.position)
        }
        super.visit(repeatLoop)
    }

    override fun visit(assignment: Assignment) {
        if(assignment.target.inferType(program).isString) {
            if(assignment.isAugmentable)
                errors.err("cannot assign to string by value (use strings.(n)copy or strings.(n)append)", assignment.position)
            else
                errors.err("cannot assign to string by value (use strings.(n)copy)", assignment.position)
            return
        }

        if(assignment.target.multi==null) {
            val targetDt = assignment.target.inferType(program)
            val valueDt = assignment.value.inferType(program)
            if(valueDt.isKnown && !(valueDt isAssignableTo targetDt) && !targetDt.isIterable) {
                if(!(valueDt issimpletype  BaseDataType.STR && targetDt issimpletype BaseDataType.UWORD)) {
                    if(targetDt.isUnknown) {
                        if(assignment.target.identifier?.targetStatement(program.builtinFunctions)!=null)
                            errors.err("target datatype is unknown", assignment.target.position)
                        // otherwise, another error about missing symbol is already reported.
                    }
                }
            }

            if(assignment.value is TypecastExpression) {
                if(assignment.isAugmentable && targetDt issimpletype BaseDataType.FLOAT)
                    errors.err("typecasting a float value in-place makes no sense", assignment.value.position)
            }

            val numvalue = assignment.value.constValue(program)
            if(numvalue!=null && targetDt.isKnown)
                checkValueTypeAndRange(targetDt.getOrUndef(), numvalue)
        }

        if(assignment.target.void && assignment.target.multi?.isNotEmpty()!=true) {
            if(assignment.value is IFunctionCall)
                errors.err("cannot assign to 'void', perhaps a void function call was intended", assignment.position)
            else
                errors.err("cannot assign to 'void'", assignment.position)
            return
        }

        val fcall = assignment.value as? IFunctionCall
        val fcallTarget = fcall?.target?.targetStatement(program.builtinFunctions)
        if(assignment.target.multi!=null) {
            checkMultiAssignment(assignment, fcall, fcallTarget)
        } else if(fcallTarget is Subroutine) {
            if(fcallTarget.returntypes.size!=1)
                return numberOfReturnValuesError(1, fcallTarget.returntypes, fcall.position)
        } else if(fcallTarget is BuiltinFunctionPlaceholder) {
            if(fcallTarget.returntypes.size!=1)
                return numberOfReturnValuesError(1, fcallTarget.returntypes, fcall.position)
        }

        if(fcall?.target?.targetStructDecl()!=null)
            // Struct(...) initializer
            return super.visit(assignment)

        // unfortunately the AST regarding pointer dereferencing is a bit of a mess, and we cannot do precise type checking on elements inside such expressions yet.
        val valueDt = assignment.value.inferType(program)
        if(valueDt.isUnknown) {
            val binexpr = assignment.value as? BinaryExpression
            if(assignment.target.multi==null) {
                if (binexpr != null && binexpr.operator != ".")
                    errors.err("invalid assignment value", assignment.value.position)
                else
                    errors.err("invalid assignment value", assignment.value.position)
            }
        } else if(valueDt.isStructInstance) {
            errors.err("no support yet for assigning a struct instance by value", assignment.value.position)
        }

        super.visit(assignment)
    }

    private fun numberOfReturnValuesError(numAssigns: Int, providedTypes: List<DataType>, position: Position) {
        if(numAssigns<providedTypes.size) {
            val missing = providedTypes.drop(numAssigns).joinToString(", ")
            errors.err("call returns too many values: expected $numAssigns got ${providedTypes.size}, missing assignments for: $missing", position)
        }
        else
            errors.err("call returns too few values: expected $numAssigns got ${providedTypes.size}", position)
    }

    private fun checkMultiAssignment(assignment: Assignment, fcall: IFunctionCall?, fcallTarget: Statement?) {
        // multi-assign: check the number of assign targets vs. the number of return values of the subroutine
        // also check the types of the variables vs the types of each return value
        when {
            fcall == null || fcallTarget==null -> {
                errors.err("expected a function call with multiple return values, or a chained assignment (a=b=c=value)", assignment.value.position)
            }
            fcallTarget is Subroutine -> {
                // function calls regular subroutine
                val targets = assignment.target.multi!!
                if (fcallTarget.returntypes.size != targets.size) {
                    return numberOfReturnValuesError(targets.size, fcallTarget.returntypes, fcall.position)
                }
                fcallTarget.returntypes.zip(targets).withIndex().forEach { [_, p] ->
                    val [returnType, target] = p
                    val targetDt = target.inferType(program).getOrUndef()
                    if (!target.void)
                        checkAssignmentCompatible(targetDt, returnType, fcall as Expression, target.position)
                }
            }
            fcallTarget is BuiltinFunctionPlaceholder -> {
                // function calls builtin function
                val targets = assignment.target.multi!!
                if (fcallTarget.returntypes.size != targets.size) {
                    return numberOfReturnValuesError(targets.size, fcallTarget.returntypes, fcall.position)
                }
                fcallTarget.returntypes.zip(targets).withIndex().forEach { [_, p] ->
                    val [returnType, target] = p
                    val targetDt = target.inferType(program).getOrUndef()
                    if (!target.void)
                        checkAssignmentCompatible(targetDt, returnType, fcall as Expression, target.position)
                }
            }
        }
    }


    override fun visit(assignTarget: AssignTarget) {
        super.visit(assignTarget)

        val memAddr = assignTarget.memoryAddress?.addressExpression?.constValue(program)?.number?.toLong()
        if (memAddr != null) {
            val maxAddr = if(options.compTarget.POINTER_MEM_SIZE > 2u) 0xFFFFFFFFL else 0xFFFFL
            if (memAddr !in 0..maxAddr)
                errors.err("address out of range", assignTarget.position)
        }

        if(assignTarget.parent is AssignTarget)
            return      // sub-target of a multi-assign is tested elsewhere

        val assignment = assignTarget.parent as Statement

        for(targetIdentifier in assignTarget.targetIdentifiers()) {
            val targetName = targetIdentifier.nameInSource
            when (val targetSymbol = assignment.definingScope.lookup(targetName)) {
                null -> {
                    errors.undefined(targetIdentifier.nameInSource, targetIdentifier.firstTarget(program.builtinFunctions)==null, targetIdentifier.position)
                    return
                }
                is StructFieldRef -> {
                    // all is well
                }
                !is VarDecl -> {
                    errors.err("assignment LHS must be register or variable", assignment.position)
                    return
                }
                else -> {
                    if (targetSymbol.type == VarDeclType.CONST) {
                        errors.err("cannot assign new value to a constant", assignment.position)
                        return
                    }
                }
            }
        }

        if (assignment is Assignment) {
            val targetDatatype = assignTarget.inferType(program)
            if (targetDatatype.isKnown) {
                val sourceDatatype = assignment.value.inferType(program)
                if (!sourceDatatype.isUnknown) {
                    checkAssignmentCompatible(targetDatatype.getOrUndef(),sourceDatatype.getOrUndef(), assignment.value, assignment.value.position)
                }
            }
        }


        fun checkRomTarget(target: AssignTarget) {
            val idx=target.arrayindexed
            if(idx!=null) {
                // cannot check pointer deref for rom target, assume no there.
                if(idx.plainarrayvar!=null) {
                    val decl = idx.plainarrayvar!!.targetVarDecl()!!
                    val declvalueNumber = (decl.value as? NumericLiteral)?.number
                    if(decl.type==VarDeclType.MEMORY && (declvalueNumber==null || declvalueNumber>255) ) {
                        errors.err("cannot write to this memory mapped string or array (possibly located in ROM because option romable is enabled)", assignTarget.position)
                    }
                    if(decl.type==VarDeclType.VAR && decl.value!=null) {
                        // arrays with initializer value is not placed in BSS so is no longer mutable
                        errors.err("cannot write to a string or an array with initalization values (located in ROM because option romable is enabled)", assignTarget.position)
                    }
                }
            }
        }

        if(options.romable) {
            if (assignTarget.multi != null)
                assignTarget.multi?.forEach { checkRomTarget(it) }
            else
                checkRomTarget(assignTarget)
        }
    }

    override fun visit(swap: Swap) {
        super.visit(swap)
        val left = swap.t1.inferType(program)
        val right = swap.t2.inferType(program)
        if(!left.isKnown || !right.isKnown)
            return
        val leftDt = left.getOrUndef()
        val rightDt = right.getOrUndef()
        if(leftDt.isString || rightDt.isString)
            errors.err("cannot swap string values", swap.position)
        else if(leftDt != rightDt)
            errors.err("swap operands must have the same type, got $leftDt and $rightDt", swap.position)
        else if(!(leftDt.isNumericOrBool || leftDt.isPointer || leftDt.isStructInstance))
            errors.err("cannot swap values of type $leftDt", swap.position)
    }

    override fun visit(addressOf: AddressOf) {
        val variable=addressOf.identifier?.targetVarDecl()
        if (variable!=null) {
            if (variable.type == VarDeclType.CONST && addressOf.arrayIndex == null)
                errors.err("invalid address-of operand type", addressOf.position)
        }

        if(addressOf.msb) {
            if(variable!=null && !variable.datatype.isSplitWordArray(options.compTarget))
                errors.err("$> can only be used on split word arrays", addressOf.position)
        }

        if(addressOf.typed) {
            if(addressOf.identifier?.targetSubroutine()!=null) {
                errors.err("no support for typed pointers to subroutines, you can take an untyped pointer instead to use with goto / call() etc.", addressOf.position)
            }
        }

        super.visit(addressOf)
    }

    override fun visit(ifExpr: IfExpression) {
        checkCondition(ifExpr.condition)
        val trueDt = ifExpr.truevalue.inferType(program)
        val falseDt = ifExpr.falsevalue.inferType(program)
        if(trueDt.isUnknown || falseDt.isUnknown) {
            errors.err("invalid value type(s)", ifExpr.position)
        } else if(trueDt!=falseDt) {
            // if (!(trueDt.isUnsignedWord && falseDt.isPointer || trueDt.isPointer && falseDt.isUnsignedWord))
                errors.err("both values in the if expression should be the same type", ifExpr.truevalue.position)
        }
        super.visit(ifExpr)
    }

    private fun checkCondition(condition: Expression) {
        val inferred = condition.inferType(program)
        if(inferred.isUnknown)
            return      // type cannot be determined (yet), e.g. referencing an undefined symbol;
                        // the proper error is reported by the identifier check
        if(!inferred.isBool)
            errors.err("condition should be a boolean", condition.position)
        val cast = condition as? TypecastExpression
        if(cast!=null && cast.type.isBool) {
            if(cast.expression.inferType(program).isPointer) {
                errors.err("condition should be a boolean", condition.position)
            }
        }
    }

    override fun visit(decl: VarDecl) {

        if(decl.names.size>1)
            throw InternalCompilerException("vardecls with multiple names should have been converted into individual vardecls")

        if(decl.datatype.isPointer || decl.datatype.isStructInstance)
            checkPrivateTypeAccess(decl.datatype, decl.position, decl.definingBlock)

        if(decl.type!=VarDeclType.CONST && "::" in decl.name)
            errors.err("only enum members can be accessed with '::' syntax", decl.position)

        if(decl.type==VarDeclType.MEMORY) {
            if (decl.datatype.isString)
                errors.err("strings cannot be memory-mapped", decl.position)

            if (decl.datatype.isPointerArray)
                errors.err("pointer arrays cannot be memory-mapped (codegen limitation)", decl.position)
            else if (decl.datatype.isPointer && decl.origin == VarDeclOrigin.SUBROUTINEPARAM)
                errors.err("pointer parameters cannot be register-mapped", decl.position)
        }

        fun err(msg: String) = errors.err(msg, decl.position)
        fun valueerr(msg: String) = errors.err(msg, decl.value?.position ?: decl.position)

        fun incompatibleTypeError(valueDt: InferredTypes.InferredType, variableDt: DataType): String {
            val value = valueDt.getOrUndef()
            val splitNote = when {
                value.isSplitWordArray(options.compTarget) && variableDt.isSplitWordArray(options.compTarget) ->
                    " (both the value and the variable are split word arrays)"
                value.isSplitWordArray(options.compTarget) ->
                    " (the value is a split word array)"
                variableDt.isSplitWordArray(options.compTarget) ->
                    " (the variable is a split word array)"
                else -> ""
            }
            return "initialization value has incompatible type ($valueDt) for the variable ($variableDt)$splitNote"
        }

        // the initializer value can't refer to the variable itself (recursive definition)
        if(decl.value?.referencesIdentifier(listOf(decl.name)) == true || decl.arraysize?.indexExpr?.referencesIdentifier(listOf(decl.name)) == true || decl.matrixNumCols?.referencesIdentifier(listOf(decl.name)) == true)
            err("recursive var declaration")

        // CONST can only occur on simple types (byte, word, float) and pointers
        if(decl.type==VarDeclType.CONST) {
            if(decl.datatype.isString)
                err("strings cannot be made const they are always potentially mutable")
            else if (!decl.datatype.isNumericOrBool && !decl.datatype.isPointer)
                err("const can only be used on numbers, booleans and pointers")
        }

        // FLOATS enabled?
        if(!options.floats && decl.type != VarDeclType.CONST && decl.type != VarDeclType.MEMORY && (decl.datatype.isFloat || decl.datatype.isFloatArray)) {
            err("floating point used, but that is not enabled via options")
        }
        else if(options.compTarget.name == C128Target.NAME && decl.type != VarDeclType.CONST && (decl.datatype.isFloat || decl.datatype.isFloatArray)) {
            err("c128 target does not support floating point numbers yet")
        }

        // ARRAY without size specifier MUST have an iterable initializer value
        if (decl.isArray) {
            if (decl.arraysize == null) {
                if(decl.type== VarDeclType.MEMORY) {
                    err("memory mapped array must have a size specification")
                    return
                }
                if(decl.value==null || decl.value is NumericLiteral) {
                    err("array variable is missing a size specification")
                    return
                }
                if(decl.value is RangeExpression)
                    throw InternalCompilerException("range expressions in vardecls should have been converted into array values during constFolding  $decl")
            }

            if(decl.datatype.isPointerArray && decl.datatype.pointeeSub==BaseDataType.STR)
                err("^^str is not a valid pointer type, use ^^ubyte?")
        }

        when(decl.type) {
            VarDeclType.VAR, VarDeclType.CONST -> {
                when(decl.value) {
                    null -> {
                        // a vardecl without an initial value, don't bother with it
                    }
                    is RangeExpression -> throw InternalCompilerException("range expression should have been converted to a true array value")
                    is StringLiteral -> {
                        checkValueTypeAndRangeString(decl.datatype, decl.value as StringLiteral)
                    }
                    is ArrayLiteral -> {
                        val arraySpec = decl.arraysize ?: ArrayIndex.forArray(decl.value as ArrayLiteral)
                        checkValueTypeAndRangeArray(decl.datatype, arraySpec, decl.value as ArrayLiteral)
                    }
                    is NumericLiteral -> {
                        checkValueTypeAndRange(decl.datatype, decl.value as NumericLiteral)
                    }
                    is TypecastExpression -> {
                        val cv = (decl.value as TypecastExpression).constValue(program)
                        if (cv != null) {
                            checkValueTypeAndRange(decl.datatype, cv)
                        } else {
                            if (decl.type == VarDeclType.CONST) {
                                valueerr("const declaration needs a compile-time constant initializer value")
                                super.visit(decl)
                                return
                            }
                            if (decl.datatype.isFloat || decl.datatype.isFloatArray) {
                                var expr: Expression = decl.value!!
                                while (expr is TypecastExpression) expr = expr.expression
                                if (expr is AddressOf || expr is MemorySlabRef)
                                    valueerr("a float variable cannot be initialized with an address")
                            }
                        }
                    }
                    is MemorySlabRef -> {
                        // memory() as an initializer is okay, it will end up being a constant address in the end
                    }
                    is AddressOf -> {
                        if (decl.datatype.isFloat || decl.datatype.isFloatArray) {
                            valueerr("a float variable cannot be initialized with an address")
                        }
                    }
                    is IFunctionCall -> {
                        if (decl.type == VarDeclType.CONST) {
                            valueerr("const declaration needs a compile-time constant initializer value")
                            super.visit(decl)
                            return
                        }
                    }
                    else -> {
                        if(decl.type==VarDeclType.CONST) {
                            valueerr("const declaration needs a compile-time constant initializer value")
                            super.visit(decl)
                            return
                        }
                    }
                }
            }
            VarDeclType.MEMORY -> {
                val arraysize = decl.arraysize
                if(arraysize!=null) {
                    val arraySize = arraysize.constIndex() ?: 1
                    val dt = decl.datatype
                    val byteLimit = arrayByteLimit(decl)
                    val wordLimit = byteLimit / 2
                    val longLimit = byteLimit / 4
                    val floatLimit = byteLimit / options.compTarget.FLOAT_MEM_SIZE.toInt()
                    when {
                        dt.isString || dt.isByteArray || dt.isBoolArray ->
                            if(arraySize > byteLimit)
                                err("byte array length must be 1-$byteLimit")
                        dt.isSplitWordArray(options.compTarget) ->
                            if(arraySize > byteLimit)
                                err("split word array length must be 1-$byteLimit")
                        dt.isWordArray ->
                            if(arraySize > wordLimit)
                                err("regular word array length must be 1-$wordLimit, use split array to get to $byteLimit")
                        dt.isLongArray ->
                            if(arraySize > longLimit)
                                err("long array length must be 1-$longLimit")
                        dt.isFloatArray ->
                            if(arraySize > floatLimit)
                                err("float array length must be 1-$floatLimit")
                        dt.sub==BaseDataType.STRUCT_INSTANCE -> {
                            val structSize = (dt.subType as? StructDecl)?.memsize(options.compTarget) ?: 0
                            if(structSize>0) {
                                val totalBytes = arraySize * structSize
                                if(totalBytes > byteLimit || structSize > byteLimit)
                                    err("array size $structSize exceeds target limit $byteLimit bytes")
                            }
                        }
                        else -> {}
                    }
                }
                val numvalue = decl.value?.constValue(program)
                if(numvalue!=null) {
                    val maxAddr = if(options.compTarget.POINTER_MEM_SIZE > 2u) 0xFFFFFFFFu else 0xFFFFu
                    if (!numvalue.type.isInteger || numvalue.number.toLong() < 0L || numvalue.number.toLong() > maxAddr.toLong()) {
                        valueerr($$"memory address must be valid integer 0..$$${maxAddr.toString(16)}")
                    }
                } else {
                    valueerr("value of memory mapped variable can only be a constant number, maybe use an address pointer type instead?")
                }
            }
        }

        val declValue = decl.value
        if(declValue!=null && decl.type==VarDeclType.VAR) {
            val iDt = declValue.inferType(program)
            if (!(iDt istype decl.datatype)) {
                if(decl.datatype.isPointerArray) {
                    if(!iDt.getOrUndef().isWordArray)
                        valueerr("initialization value for pointer array must be a word array")
                }
                else if(decl.datatype.isLongArray && decl.datatype.subType!=null) {
                    // long[] with struct subtype (from parser creating ARRAY(LONG) for 32-bit targets)
                    // accept pointer array values as initializer
                    if(!iDt.getOrUndef().isPointerArray && !iDt.getOrUndef().isWordArray)
                        valueerr(incompatibleTypeError(iDt, decl.datatype))
                }
                else if(decl.isArray) {
                    val eltDt = decl.datatype.elementType()
                    if(!(iDt istype eltDt) && iDt.isKnown)
                        valueerr(incompatibleTypeError(iDt, decl.datatype))
                } else if(!decl.datatype.isString) {
                    if(!(iDt.isBool && decl.datatype.isUnsignedByte || iDt issimpletype BaseDataType.UBYTE && decl.datatype.isBool)) {
                        // pointer variables can be initialized with a compatible pointer or with a uword
                        if(decl.datatype.isPointer) {
                            if(options.compTarget.POINTER_MEM_SIZE>2u && iDt.getOrUndef().isWord)
                                valueerr("incompatible value type for pointer: $iDt (use explicit typecast?)")
                            else if (!iDt.isAssignableTo(decl.datatype))
                                valueerr(incompatibleTypeError(iDt, decl.datatype))
                        }
                        else if(decl.datatype.isUnsignedWord && options.compTarget.POINTER_MEM_SIZE>2u && (iDt.getOrUndef().isPassByRef || iDt.getOrUndef().isPointer))
                            valueerr("cannot assign ${iDt.getOrUndef()} to uword on a 32-bit-pointer target; use an explicit typecast")
                        else
                            valueerr(incompatibleTypeError(iDt, decl.datatype))
                    }
                }
            }
        }

        if(decl.datatype.isPointer && decl.datatype.sub==BaseDataType.STR)
            err("^^str is not a valid pointer type, use ^^ubyte?")

        if(decl.datatype.isString) {
            if(decl.value==null) {
                // complain about uninitialized str, but only if it's a regular variable
                val parameter = (decl.parent as? Subroutine)?.parameters?.singleOrNull{ it.name==decl.name }
                if(parameter==null)
                    err("string var must be initialized with a string literal")
            }

            if(decl.value !is StringLiteral && decl.type!=VarDeclType.MEMORY)
                valueerr("string var must be initialized with a string literal")

            return
        }

        // array length limits and constant lenghts
        if(decl.isArray) {

            if(decl.type!=VarDeclType.MEMORY) {
                // memory-mapped arrays are initialized with their address, but any other array needs a range or array literal value.

                if (decl.value!=null && decl.value !is ArrayLiteral && decl.value !is RangeExpression) {
                    var suggestion: String? = null
                    val arraysize = decl.arraysize?.constIndex()
                    val numericvalue = decl.value?.constValue(program)
                    if (numericvalue != null && arraysize != null) {
                        when {
                            numericvalue.type.isInteger -> suggestion = "[${numericvalue.number.toInt()}] * $arraysize"
                            numericvalue.type == BaseDataType.FLOAT -> suggestion = "[${numericvalue.number}] * $arraysize"
                            numericvalue.type == BaseDataType.BOOL -> suggestion = "[${numericvalue.asBooleanValue}] * $arraysize"
                            else -> {}
                        }
                    }

                    if (suggestion != null)
                        valueerr("array initialization value must be a range value or an array literal (suggestion: use '$suggestion' here)")
                    else
                        valueerr("array initialization value must be a range value or an array literal")
                }
            }

            if(decl.is2DArray && decl.matrixNumCols?.constValue(program)==null)
                err("2D array dimensions must be constant expressions")
            val length = decl.arraysize?.constIndex()
            if(length==null)
                err("array length must be known at compile-time")
            else {
                if(decl.is2DArray) {
                    val numCols = decl.matrixNumCols?.constValue(program)?.number?.toInt()
                    if(numCols==null) {
                        // already reported above
                    } else if(numCols<=0)
                        err("2D array dimensions must be positive")
                    else {
                        val numRows = length / numCols
                        if(numRows<=0 || length % numCols != 0)
                            err("2D array dimensions must be positive")
                    }
                }
                val byteLimit = arrayByteLimit(decl)
                val wordLimit = byteLimit / 2
                val longLimit = byteLimit / 4
                val floatLimit = byteLimit / options.compTarget.FLOAT_MEM_SIZE.toInt()
                when  {
                    decl.datatype.isString || decl.datatype.isByteArray || decl.datatype.isBoolArray -> {
                        if (length == 0 || length > byteLimit)
                            err("string and byte array length must be 1-$byteLimit")
                    }
                    decl.datatype.isSplitWordArray(options.compTarget) -> {
                        if (length == 0 || length > byteLimit)
                            err("split word array length must be 1-$byteLimit")
                    }
                    decl.datatype.isWordArray -> {
                        if (length == 0 || length > wordLimit)
                            err("regular word array length must be 1-$wordLimit, use split array to get to $byteLimit")
                    }
                    decl.datatype.isLongArray -> {
                        if (length == 0 || length > longLimit)
                            err("long array length must be 1-$longLimit")
                    }
                    decl.datatype.isFloatArray -> {
                        if (length == 0 || length > floatLimit)
                            err("float array length must be 1-$floatLimit")
                    }
                    decl.datatype.sub==BaseDataType.STRUCT_INSTANCE -> {
                        val structSize = (decl.datatype.subType as? StructDecl)?.memsize(options.compTarget) ?: 0
                        if(structSize>0) {
                            val totalBytes = length * structSize
                            if(totalBytes==0 || totalBytes > byteLimit)
                                err("array size $totalBytes exceeds target limit $byteLimit bytes")
                        }
                    }
                    else -> {
                    }
                }
            }

            if(decl.datatype.isSplitWordArray(options.compTarget) && decl.type==VarDeclType.MEMORY)
                err("memory mapped word arrays cannot be split, should have @nosplit")
        }

        if(decl.datatype.isSplitWordArray(options.compTarget)) {
            if (!decl.datatype.isWordArray && !decl.datatype.isPointerArray) {
                errors.err("split can only be used on word and pointer arrays", decl.position)
            }
        }

        if(decl.alignment>0u) {
            if(decl.alignment !in arrayOf(2u,64u,256u))
                err("variable alignment can only be one of 2 (word), 64 or 256 (page)")
            if(!decl.isArray && !decl.datatype.isString)
                err("only string and array variables can have an alignment option")
            else if(decl.type==VarDeclType.MEMORY)
                err("only normal variables can have an alignment option")
            else if (decl.zeropage == ZeropageWish.REQUIRE_ZEROPAGE || decl.zeropage == ZeropageWish.PREFER_ZEROPAGE) {
                err("zeropage variables can't have alignment")
            } else if(decl.alignment>64u) {
                errors.info("large alignment might waste a lot of memory (check Gaps in assembler output)", decl.position)
            }
        }

        if (decl.dirty) {
            if(decl.datatype.isString)
                errors.err("string variables cannot be @dirty", decl.position)
            else {
                if(decl.value==null) {
                    if(!options.ignoreFootguns)
                        errors.warn("\uD83D\uDCA3 footgun: dirty variable, initial value will be undefined", decl.position)
                }
                else
                    errors.err("dirty variable can't have initialization value", decl.position)
            }
        }

        if (decl.isArray && options.compTarget.cpu.is68k && !options.ignoreFootguns
            && (decl.origin == VarDeclOrigin.USERCODE || decl.origin == VarDeclOrigin.SUBROUTINEPARAM)) {
            val struct = decl.datatype.subType as? StructDecl
            if (decl.datatype.sub == BaseDataType.STRUCT_INSTANCE && struct != null && !struct.isUnion) {
                val elementSize = struct.memsize(options.compTarget)
                val elementCount = decl.arraysize?.constIndex() ?: (decl.value as? ArrayLiteral)?.value?.size ?: 0
                if (elementSize % 2 != 0 && elementCount > 1 && structHasMultiByteFields(struct)) {
                    errors.warn("\uD83D\uDCA3 footgun: array '${decl.name}' uses odd-sized struct '${struct.name}' ($elementSize bytes) " +
                        "with multi-byte fields as element type; every other element is misaligned on m68k", decl.position)
                }
            }
        }

        super.visit(decl)
    }

    override fun visit(directive: Directive) {
        fun err(msg: String) {
            errors.err(msg, directive.position)
        }
        when(directive.directive) {
            "%align" -> {
                if(directive.parent !is INameScope || directive.parent is Module)
                    err("this directive can't be used here")
                if(directive.args.size!=1 || directive.args[0].int == null)
                    err("missing correct alignment size")
                if(directive.args[0].int!! >= 64u)
                    errors.info("large alignment might waste a lot of memory (check Gaps in assembler output)", directive.position)
                val prev = directive.previousSibling()
                if (prev != null && prev.emitsFallThroughCode())
                    errors.warn("dangerous location for %align, after a regular statement it will likely corrupt the program", directive.position)
            }
            "%output" -> {
                if(directive.parent !is Module)
                    err("this directive may only occur at module level")
                if(directive.args.size!=1 || directive.args[0].string !in OutputType.entries.map {it.name.lowercase()})
                    err("invalid output directive type")
            }
            "%launcher" -> {
                if(directive.parent !is Module)
                    err("this directive may only occur at module level")
                if(directive.args.size!=1 || directive.args[0].string !in CbmPrgLauncherType.entries.map{it.name.lowercase()})
                    err("invalid launcher directive type")
            }
            "%zeropage" -> {
                if(directive.parent !is Module)
                    err("this directive may only occur at module level")
                if(directive.args.size!=1 ||
                        directive.args[0].string != "basicsafe" &&
                        directive.args[0].string != "floatsafe" &&
                        directive.args[0].string != "kernalsafe" &&
                        directive.args[0].string != "dontuse" &&
                        directive.args[0].string != "full")
                    err("invalid zp type, expected basicsafe, floatsafe, kernalsafe, dontuse, or full")
            }
            "%zpreserved", "%zpallowed" -> {
                if(directive.parent !is Module)
                    err("this directive may only occur at module level")
                if(directive.args.size!=2 || directive.args[0].int==null || directive.args[1].int==null)
                    err("requires two addresses (start, end)")
                if(directive.args[0].int!! > 255u || directive.args[1].int!! > 255u)
                    err("start and end addresss must be in Zeropage so 0..255")
            }
            "%address" -> {
                if(directive.parent !is Module)
                    err("this directive may only occur at module level")
                if(directive.args.size!=1 || directive.args[0].int == null)
                    err("invalid address directive, expected numeric address argument")
            }
            "%varsaddress" -> {
                if(directive.parent !is Module)
                    err("this directive may only occur at module level")
                if(directive.args.size!=1 || directive.args[0].int == null)
                    err("invalid address directive, expected numeric address argument")
            }
            "%bssaddress", "%slabsaddress" -> {
                err("directive ${directive.directive} has been removed, use %varsaddress instead")
            }
            "%memtop" -> {
                if(directive.parent !is Module)
                    err("this directive may only occur at module level")
                if(directive.args.size!=1 || directive.args[0].int == null)
                    err("invalid memtop directive, expected numeric address argument")
            }
            "%import" -> {
                if(directive.parent !is Module)
                    err("this directive may only occur at module level")
                if(directive.args.size!=1 || directive.args[0].string==null)
                    err("invalid import directive, expected module name argument")
                if(directive.args[0].string == (directive.parent as? Module)?.name)
                    err("invalid import directive, cannot import itself")
            }
            "%assert" -> {
                if(directive.args.isEmpty() || directive.args.size>2)
                    err("invalid assert directive, expected a constant expression and an optional message string")
                else {
                    // note: plain integer/identifier args are parsed as int/string directive args instead of expressions
                    val value = when {
                        directive.args[0].expr!=null -> directive.args[0].expr!!.constValue(program)
                        directive.args[0].int!=null -> NumericLiteral.optimalInteger(directive.args[0].int!!.toInt(), directive.args[0].position)
                        directive.args[0].string!=null -> {
                            val ref = IdentifierReference(listOf(directive.args[0].string!!), directive.args[0].position)
                            ref.linkParents(directive)
                            ref.constValue(program)
                        }
                        else -> null
                    }
                    if(value==null)
                        errors.err("assert expression is not a compile-time constant", directive.args[0].position)
                    else if(value.number==0.0) {
                        val msg = directive.args.getOrNull(1)?.string
                        if(msg!=null)
                            errors.err("assertion failed: $msg", directive.position)
                        else
                            errors.err("assertion failed", directive.position)
                    }
                    if(directive.args.size==2 && directive.args[1].string==null)
                        err("invalid assert directive, second argument should be a message string")
                }
            }
            "%breakpoint" -> {
                if(directive.parent !is INameScope && directive.parent !is AnonymousScope || directive.parent is Module)
                    err("this directive can't be used here")
                if(directive.args.isNotEmpty())
                    err("invalid breakpoint directive, expected no arguments")
            }
            "%asminclude" -> {
                if(directive.parent !is INameScope || directive.parent is Module)
                    err("this directive can't be used here")
                if(directive.args.size!=1 || directive.args[0].string==null)
                    err("invalid asminclude directive, expected argument: \"filename\"")
                checkFileExists(directive, directive.args[0].string!!)
            }
            "%asmbinary" -> {
                if(directive.parent !is INameScope || directive.parent is Module)
                    err("this directive can't be used here")
                val errormsg = "invalid asmbinary directive, expected arguments: \"filename\" [, offset [, length ] ]"
                if(directive.args.isEmpty()) err(errormsg)
                else if(directive.args[0].string==null) err(errormsg)
                else if(directive.args.size>=2 && directive.args[1].int==null) err(errormsg)
                else if(directive.args.size==3 && directive.args[2].int==null) err(errormsg)
                else if(directive.args.size>3) err(errormsg)
                else checkFileExists(directive, directive.args[0].string!!)
            }
            "%option" -> {
                if(directive.parent !is Block && directive.parent !is Module && directive.parent !is Subroutine)
                    err("this directive may only occur in a block, a subroutine, or at module level")
                if(directive.args.isEmpty())
                    err("missing option directive argument(s)")
                else if(directive.args.map{it.string in setOf("enable_floats", "force_output", "no_sysinit", "merge", "verafxmuls", "no_symbol_prefixing", "ignore_unused", "romable", "amiga_chipram", "private_symbols", "noframe")}.any { !it })
                    err("invalid option directive argument(s)")
                if(directive.parent is Block) {
                    if(directive.args.any {it.string !in setOf("force_output", "merge", "verafxmuls", "no_symbol_prefixing", "ignore_unused", "amiga_chipram", "private_symbols")})
                        err("using an option that is not valid for blocks")
                }
                if(directive.parent is Subroutine) {
                    if(directive.args.any {it.string != "noframe"})
                        err("using an option that is not valid for subroutines")
                }
                if(directive.parent is Module) {
                    if(directive.args.any {it.string !in setOf("enable_floats", "no_sysinit", "no_symbol_prefixing", "ignore_unused", "romable", "private_symbols")})
                        err("using an option that is not valid for modules")
                }
                if(directive.args.any { it.string=="verafxmuls" } && options.compTarget.name !in setOf(Cx16Target.NAME, C64Target.NAME))
                    err("verafx option is only valid on cx16 or c64 targets")
                if(directive.args.any { it.string=="amiga_chipram" } && options.compTarget.name != Amiga500Target.NAME && options.compTarget.name != Amiga1200Target.NAME)
                    err("amiga_chipram option is only valid on amiga targets")
            }
            "%encoding" -> {
                if(directive.parent !is Module)
                    err("this directive may only occur at module level")
                val allowedEncodings = Encoding.entries.map {it.prefix}
                if(directive.args.size!=1 || directive.args[0].string !in allowedEncodings)
                    err("invalid encoding directive, expected one of $allowedEncodings")
            }
            "%jmptable" -> {
                if(options.compTarget.cpu.is68k)
                    err("%jmptable is not supported on M68K targets (library loading is 6502-only)")
                if(directive.parent !is Block)
                    err("this directive may only occur in a block")
                for(arg in directive.args) {
                    val name = arg.name
                    if(name==null) {
                        errors.err("jmptable entry must be a subroutine name", arg.position)
                        continue
                    }
                    val target = directive.definingScope.lookup(name.split('.'))
                    if(target==null)
                        errors.undefined(listOf(name), position = arg.position)
                    else if (target !is Subroutine)
                        errors.err("jmptable entry can only be a subroutine: $name", arg.position)
                    else if (target.parameters.isNotEmpty())
                        errors.warn("jmptable entry is a subroutine that takes parameters (caller must set up arguments): ${target.name}", arg.position)

                }
            }
            else -> throw SyntaxError("invalid directive ${directive.directive}", directive.position)
        }
        super.visit(directive)
    }

    // %align padding only corrupts the output if it lands between executable
    // statements that fall through; declarations, directives, labels and
    // terminating control flow (return/break/continue/goto) are all safe.
    private fun Statement.emitsFallThroughCode(): Boolean = when (this) {
        is Assignment, is ChainedAssignment, is Swap,
        is FunctionCallStatement, is InlineAssembly,
        is IfElse, is ConditionalBranch, is ForLoop, is WhileLoop,
        is RepeatLoop, is UntilLoop, is UnrollLoop, is When, is OnGoto,
        is AnonymousScope, is Defer -> true
        else -> false
    }

    private fun checkFileExists(directive: Directive, filename: String) {
        if (File(filename).isFile)
            return

        val definingModule = directive.definingModule
        if (definingModule.isLibrary || !definingModule.source.isFromFilesystem)
            return

        val s = definingModule.source.origin
        val sourceFileCandidate = Path(s).resolveSibling(filename).toFile()
        if (sourceFileCandidate.isFile)
            return
        else
            errors.err("included file not found: $filename", directive.position)
    }

    override fun visit(array: ArrayLiteral) {
        if(array.type.isKnown) {
            if (!options.floats && (array.type issimpletype BaseDataType.FLOAT || array.type.isFloatArray)) {
                errors.err("floating point used, but that is not enabled via options", array.position)
            }
            val arrayspec = ArrayIndex.forArray(array)
            checkValueTypeAndRangeArray(array.type.getOrUndef(), arrayspec, array)
        } else {
            errors.err("undefined array type (multiple or incompatible element types?)", array.position)
        }

        if(array.parent is VarDecl) {
            if (!array.value.all { 
                it is NumericLiteral || it is AddressOf || it is StaticStructInitializer || it is MemorySlabRef
            }) {
                errors.err("initialization value contains non-constant elements", array.value[0].position)
            }

            val parentDt = (array.parent as VarDecl).datatype
            if(parentDt.isArray) {
                val elementDt = parentDt.elementType()
                if(elementDt.isPointer) {
                    // all elements in the initializer array should be of the same element type
                    array.value.forEach {
                        val valueDt = it.inferType(program).getOrUndef()
                        val isAcceptedPtrType = valueDt.isUnsignedWord || (options.compTarget.POINTER_MEM_SIZE > 2u && valueDt.isLong)
                        if(!isAcceptedPtrType && valueDt != elementDt) {
                            val expectedExtra = if(options.compTarget.POINTER_MEM_SIZE > 2u) "long" else "uword"
                            errors.err("struct initializer element has invalid type, expected $elementDt or $expectedExtra but got $valueDt", it.position)
                        }
                    }
                }
            }
        } else if(array.parent is ForLoop) {
            if (!array.value.all { it.constValue(program) != null })
                errors.err("array literal for iteration must contain constants. Try using a separate array variable instead?", array.position)
        }

        super.visit(array)
    }

    override fun visit(char: CharLiteral) {
        try {  // just *try* if it can be encoded, don't actually do it
            options.compTarget.encodeString(char.value.toString(), char.encoding)
        } catch (cx: CharConversionException) {
            errors.err(cx.message ?: "can't encode character", char.position)
        }

        super.visit(char)
    }

    override fun visit(string: StringLiteral) {
        checkValueTypeAndRangeString(DataType.STR, string)

        try {  // just *try* if it can be encoded, don't actually do it
            val bytes = options.compTarget.encodeString(string.value, string.encoding)
            if(0u in bytes)
                errors.info("a character in the string encodes as 0-byte, which will terminate the string prematurely", string.position)
        } catch (cx: CharConversionException) {
            errors.err(cx.message ?: "can't encode string", string.position)
        }

        super.visit(string)
    }

    override fun visit(expr: PrefixExpression) {

        if(expr.expression is IFunctionCall) {
            val targetStatement = (expr.expression as IFunctionCall).target.targetSubroutine()
            if(targetStatement?.returntypes?.isEmpty()==true) {
                errors.err("subroutine doesn't return a value", expr.expression.position)
            }
        }

        val dt = expr.expression.inferType(program).getOrUndef()
        if(!dt.isUndefined) {

            if(dt.isPointerArray || dt.isPointer) {
                errors.err("pointers don't support prefix operators", expr.position)
                return
            }

            when (expr.operator) {
                "-" -> {
                    if (!(dt.isSigned && dt.isNumeric)) {
                        errors.err("can only take negative of a signed number type", expr.position)
                    }
                }
                "~" -> {
                    if(!dt.isInteger)
                        errors.err("can only use bitwise invert on integer types", expr.position)
                    else if(dt.isBool)
                        errors.err("bitwise invert is for integer types, use 'not' on booleans", expr.position)
                }
                "not" -> {
                    if(!dt.isBool) {
                        errors.err("logical not is for booleans", expr.position)
                    }
                }
            }
        }
        super.visit(expr)
    }

    override fun visit(defer: Defer) {
        class Searcher: IAstVisitor
        {
            var count=0

            override fun visit(returnStmt: Return) {
                count++
            }
            override fun visit(jump: Jump) {
                val jumpTarget = (jump.target as? IdentifierReference)?.targetStatement()
                if(jumpTarget!=null) {
                    val sub = jump.definingSubroutine
                    val targetSub = jumpTarget as? Subroutine ?: jumpTarget.definingSubroutine
                    if(sub !== targetSub)
                        count++
                }
                else count++
            }

            override fun visit(inlineAssembly: InlineAssembly) {
                if(inlineAssembly.hasReturnOrRts())
                    count++
            }
            override fun visit(directive: Directive) {
                // an included assembly file may contain a return; scan it the same way
                if(directive.directive=="%asminclude") {
                    loadAsmIncludeText(directive)?.let {
                        if(InlineAssembly(it, false, directive.position).hasReturnOrRts())
                            count++
                    }
                }
            }
        }
        val s = Searcher()
        defer.scope.accept(s)
        if(s.count>0)
            errors.err("defer cannot contain jumps or returns", defer.position)
    }

    override fun visit(expr: BinaryExpression) {
        super.visit(expr)

        if(expr.operator==".") {

            // detect invalid syntax 0..20   (instead of 0 to 20)  to avoid crashing later
            if(expr.left is NumericLiteral && expr.right is NumericLiteral) {
                errors.err("invalid range syntax. Use 'x to y' instead of 'x..y'", expr.position)
                return
            }

            val leftIdentfier = expr.left as? IdentifierReference
            val leftIndexer = expr.left as? ArrayIndexedExpression
            val rightIdentifier = expr.right as? IdentifierReference
            val rightIndexer = expr.right as? ArrayIndexedExpression
            if(rightIdentifier!=null) {
                val struct: ISubType? =
                    if (leftIdentfier != null) {
                        // PTR.FIELD
                        leftIdentfier.targetVarDecl()?.datatype?.subType
                    } else if(leftIndexer!=null) {
                        // ARRAY[x].NAME --> maybe it's a pointer dereference
                        val indexerType = leftIndexer.inferType(program).getOrUndef()
                        if(indexerType.isPointer)
                            indexerType.subType
                        else
                            null
                    }
                    else null
                if (struct != null) {
                    val fieldDt = if(rightIdentifier.nameInSource.size==1)
                            struct.getFieldType(rightIdentifier.nameInSource.single())
                        else
                            rightIdentifier.traverseDerefChainForDt(struct)
                    if (fieldDt == null)
                        errors.err("no such field '${rightIdentifier.nameInSource.single()}' in struct '${struct.scopedNameString}'", rightIdentifier.position)
                } else {
                    val leftDt = expr.left.inferType(program)
                    if(leftDt.isPointer) {
                        val struct = leftDt.getOrUndef().subType
                        if(struct!=null) {
                            if (rightIdentifier.nameInSource.size == 1) {
                                val fieldDt = struct.getFieldType(rightIdentifier.nameInSource.single())
                                if (fieldDt == null)
                                    errors.err(
                                        "no such field '${rightIdentifier.nameInSource.single()}' in struct '${struct.scopedNameString}'",
                                        rightIdentifier.position
                                    )
                            }
                        }
                    } else if(leftDt.isStructInstance) {
                        val struct = leftDt.getOrUndef().subType!!
                        if (rightIdentifier.nameInSource.size == 1) {
                            val fieldDt = struct.getFieldType(rightIdentifier.nameInSource.single())
                            if (fieldDt == null)
                                errors.err(
                                    "no such field '${rightIdentifier.nameInSource.single()}' in struct '${struct.scopedNameString}'",
                                    rightIdentifier.position
                                )
                        }
                    } else
                        errors.err("cannot find struct type '${rightIdentifier.nameInSource.joinToString(".")}'", expr.left.position)
                }
            } else if(rightIndexer!=null) {
                val leftDt = expr.left.inferType(program)
                if(leftDt.isStructInstance) {
                    TODO("pointer[x].field[y] ??  ${expr.left.position}")
                } else if(leftDt.isPointer) {
                    val struct = leftDt.getOrUndef().subType as? StructDecl
                    if(struct!=null) {
                        val fieldName = rightIndexer.plainarrayvar?.nameInSource?.singleOrNull()
                        if(fieldName!=null) {
                            val fieldDt = struct.getFieldType(fieldName)
                            if(fieldDt==null)
                                errors.err("no such field '$fieldName' in struct '${struct.scopedNameString}'", rightIndexer.position)
                            else if(!fieldDt.isArray)
                                errors.err("field '$fieldName' is not an array field, cannot index it", rightIndexer.position)
                        }
                    } else {
                        errors.err("cannot find struct type $leftDt", expr.left.position)
                    }
                } else {
                    errors.err("at the moment it is not possible to chain array syntax on pointers like  ...p1[x].p2[y]... use separate expressions for the time being", expr.right.position)
                }
            } else
                throw FatalAstException("expected identifier or arrayindexer after dereference operator at ${expr.position})")
            return
        }

        val leftIDt = expr.left.inferType(program)
        val rightIDt = expr.right.inferType(program)
        if(!leftIDt.isKnown || !rightIDt.isKnown) {
            // check if maybe one of the operands is a label, this would need a '&'
            if (!leftIDt.isKnown && expr.left !is FunctionCallExpression)
                errors.err("invalid operand, maybe forgot '&' (address-of)", expr.left.position)
            if (!rightIDt.isKnown && expr.right !is FunctionCallExpression)
                errors.err("invalid operand, maybe forgot '&' (address-of)", expr.right.position)

            return     // hopefully this error will be detected elsewhere
        }

        val leftDt = leftIDt.getOrUndef()
        val rightDt = rightIDt.getOrUndef()

//        if (expr.operator == "*")
//            warnAboutNarrowMultiplication(expr)

        // gate off nonsensical pointer arithmetic
        if (expr.operator !in arrayOf("+", "-") + ComparisonOperators) {
            if (leftDt.isPointer || leftDt.isPointerArray || rightDt.isPointer || rightDt.isPointerArray) {
                errors.err("pointer arithmetic only supported for + and - operators, maybe cast to uword?", expr.right.position)
            }
        }

        if(expr.operator=="+" || expr.operator=="-") {
            if(leftDt.isString || leftDt.isArray) {
                errors.err("missing & (address-of) on the operand", expr.left.position)
                return
            }
            if(rightDt.isString || rightDt.isArray) {
                errors.err("missing & (address-of) on the operand", expr.right.position)
                return
            }
        }

        // typed pointer + typed pointer makes no sense
        if(expr.operator=="+" && leftDt.isPointer && rightDt.isPointer) {
            errors.err("cannot add two pointers; perhaps cast one of them to the numeric address type first", expr.position)
        }
        // typed pointer - typed pointer only if same type
        if(expr.operator=="-" && leftDt.isPointer && rightDt.isPointer && leftDt!=rightDt) {
            errors.err("cannot subtract pointers of different types: $leftDt vs $rightDt", expr.position)
        }

        when(expr.operator){
            "/", "%" -> {
                val constvalRight = expr.right.constValue(program)
                val divisor = constvalRight?.number
                if(divisor==0.0)
                    errors.err("division by zero", expr.right.position)
            }
            "in" -> throw FatalAstException("in expression should have been replaced by containmentcheck")
            "<<", ">>" -> {
                if(rightDt.isWord) {
                    val shift = expr.right.constValue(program)?.number?.toInt()
                    if(shift==null || shift > 255) {
                        errors.err("bit shift value can not be larger than a byte", expr.position)
                    }
                }
            }
            "-" -> {
                if(leftDt.isNumeric && rightDt.isPointer)
                    errors.err("unclear pointer arithmetic in expression, perhaps you meant to just subtract addresses? Cast pointer to uword in that case.", expr.right.position)
            }
        }

        if(!leftDt.isNumeric && !leftDt.isString && !leftDt.isBool && !leftDt.isPointer)
            errors.err("invalid left operand type", expr.left.position)
        if(!rightDt.isNumeric && !rightDt.isString && !rightDt.isBool && !rightDt.isPointer)
            errors.err("invalid right operand type", expr.right.position)
        if(leftDt!=rightDt) {
            val pointerVsUwordComparison = expr.operator in ComparisonOperators && options.compTarget.POINTER_MEM_SIZE > 2u
            if(leftDt.isPointer) {
                if(!rightDt.isUnsignedWord && !rightDt.isLong && !rightDt.isPointer) {
                    errors.err("pointer arithmetic requires unsigned word or long operand", expr.right.position)
                } else if(pointerVsUwordComparison && rightDt.isUnsignedWord) {
                    errors.err("cannot compare $leftDt with uword on a 32-bit-pointer target; use an explicit typecast", expr.position)
                }
            }
            else if(rightDt.isPointer) {
                if(!leftDt.isUnsignedWord && !leftDt.isLong && !leftDt.isPointer) {
                    errors.err("pointer arithmetic requires unsigned word or long operand", expr.left.position)
                } else if(pointerVsUwordComparison && leftDt.isUnsignedWord) {
                    errors.err("cannot compare uword with $rightDt on a 32-bit-pointer target; use an explicit typecast", expr.position)
                }
            }
            else if(leftDt.isString && rightDt.isInteger && expr.operator=="*") {
                // exception allowed: str * constvalue
                if(expr.right.constValue(program)==null)
                    errors.err("can only use string repeat with a constant number value", expr.left.position)
            } else if(leftDt.isBool && rightDt.isByte || leftDt.isByte && rightDt.isBool) {
                // expression with one side BOOL other side (U)BYTE is allowed; bool==byte
            } else if((expr.operator == "<<" || expr.operator == ">>")
                && (leftDt.isByte && rightDt.isByte ||
                        leftDt.isWord && rightDt.isByte ||
                        leftDt.isWord && rightDt.isWord ||
                        leftDt.isLong && rightDt.isByte ||
                        leftDt.isLong && rightDt.isWord)) {
                // exception allowed: shifting a word by a byte, long by a word or byte
            } else if((expr.operator in BitwiseOperators) && (leftDt.isInteger && rightDt.isInteger)) {
                // exception allowed: bitwise operations with any integers
            } else if(options.compTarget.POINTER_MEM_SIZE==2u && (leftDt.isUnsignedWord && rightDt.isString) || (leftDt.isString && rightDt.isUnsignedWord)) {
                // exception allowed on 16 bits pointers: comparing uword (pointer) with string
            } else if(options.compTarget.POINTER_MEM_SIZE>2u && ((leftDt.isPointer || leftDt.isLong) && rightDt.isString) || ((rightDt.isPointer || rightDt.isLong) && leftDt.isString)) {
                // exception allowed on 32 bits pointers: comparing pointer (or long, which is the pointer type on 32 bits) with string
            } else if(options.compTarget.POINTER_MEM_SIZE>2u && ((leftDt.isLong && rightDt.isPointer) || (leftDt.isPointer && rightDt.isLong))) {
                // exception allowed on 32 bits pointers: comparing long (untyped pointer) with pointer
            } else {
                errors.err("left and right operands aren't the same type: $leftDt vs $rightDt", expr.position)
            }
        }

        if(expr.operator !in ComparisonOperators) {
            if (leftDt.isString && rightDt.isString || leftDt.isArray && rightDt.isArray) {
                // str+str  and  str*number have already been const evaluated before we get here.
                errors.err("no computational or logical expressions with strings or arrays are possible", expr.position)
            }
        }

        if(leftDt.isBool || rightDt.isBool ||
            (expr.left as? TypecastExpression)?.expression?.inferType(program)?.isBool==true ||
            (expr.right as? TypecastExpression)?.expression?.inferType(program)?.isBool==true) {
            if(expr.operator in setOf("<", "<=", ">", ">=")) {
                errors.err("can't use boolean operand with this comparison operator", expr.position)
            }
// for now, don't enforce bool type with only logical operators...
//            if(expr.operator in InvalidOperatorsForBoolean && (leftDt.isBool || (expr.left as? TypecastExpression)?.expression?.inferType(program)?.istype(DataType.BOOL)==true)) {
//                errors.err("can't use boolean operand with this operator ${expr.operator}", expr.left.position)
//            }
            if(expr.operator == "==" || expr.operator == "!=") {
                val leftNum = expr.left.constValue(program)?.number ?: 0.0
                val rightNum = expr.right.constValue(program)?.number ?: 0.0
                if(leftNum>1.0 || rightNum>1.0 || leftNum<0.0 || rightNum<0.0) {
                    errors.warn("expression is always false", expr.position)
                }
            }
            if((expr.operator == "/" || expr.operator == "%") && ( rightDt.isBool || (expr.right as? TypecastExpression)?.expression?.inferType(program)?.isBool==true)) {
                errors.err("can't use boolean operand with this operator ${expr.operator}", expr.right.position)
            }
        }


        if(expr.operator in LogicalOperators) {
            if (!leftDt.isBool || !rightDt.isBool) {
                errors.err("logical operator requires boolean operands", expr.right.position)
            }
        }
        else {
            if (leftDt.isBool || rightDt.isBool) {
                if(expr.operator!="==" && expr.operator!="!=") {
                    val msg = when(expr.operator) {
                        "^" -> "operator requires numeric operands, did you mean logical 'xor'?"
                        "&" -> "operator requires numeric operands, did you mean logical 'and'?"
                        "|" -> "operator requires numeric operands, did you mean logical 'or'?"
                        else -> "operator requires numeric operands"
                    }
                    errors.err(msg, expr.right.position)
                }
            }
        }
    }

    override fun visit(typecast: TypecastExpression) {
        if(typecast.type.isPassByRef)
            errors.err("cannot type cast to string or array type", typecast.position)

        if(!typecast.expression.inferType(program).isKnown)
            errors.err("this expression doesn't return a value", typecast.expression.position)

        if(typecast.type.isPointer || typecast.type.isStructInstance) {
            val currentBlock = findParentNode<Block>(typecast)
            if(currentBlock!=null)
                checkPrivateTypeAccess(typecast.type, typecast.position, currentBlock)
        }

        val cv = typecast.expression.constValue(program)
        if(cv != null) {
            if(typecast.type.isBasic) {
                val castResult = cv.cast(typecast.type.base, typecast.implicit, options.compTarget)
                if (castResult.isValid)
                    throw FatalAstException("cast should have been performed in const eval already")
                errors.err(castResult.whyFailed!!, typecast.expression.position)
            } else if (typecast.type.isPointer) {
                val irtype = typecast.expression.inferType(program)
                if(!(irtype.isUnsignedWord || irtype.isLong))
                    errors.err("can only cast uword or long to pointer", typecast.position)
            } else
                errors.err("invalid type cast", typecast.position)
        }

        if(typecast.implicit && typecast.type.isLong && typecast.expression.inferType(program).isPointer) {
            if(options.compTarget.POINTER_MEM_SIZE<=2u)
                errors.err("cannot use a pointer as a long, a pointer is an unsigned word", typecast.position)
        }

        if(typecast.implicit && typecast.type.isPointer && !typecast.expression.inferType(program).isLong && !typecast.expression.inferType(program).getOrUndef().isPassByRef && options.compTarget.POINTER_MEM_SIZE>2u)
            errors.err("explicit typecast is needed to convert a non-long value to a pointer", typecast.position)

        super.visit(typecast)
    }

    private data class IntegerRange(val min: Long, val max: Long)

/*
    private fun warnAboutNarrowMultiplication(expr: BinaryExpression) {
        val resultDt = expr.inferType(program).getOrUndef()
        val resultWidth = integerWidth(resultDt) ?: return

        var current: Node = expr.parent
        while (current is BinaryExpression || current is PrefixExpression)
            current = current.parent
        val widening = current as? TypecastExpression ?: return
        if (!widening.implicit)
            return
        val targetDt = widening.type
        val targetWidth = integerWidth(targetDt) ?: return
        if (targetWidth <= resultWidth)
            return

        val resultRange = integerRange(resultDt) ?: return
        val leftRange = expressionRange(expr.left) ?: return
        val rightRange = expressionRange(expr.right) ?: return
        val products = longArrayOf(
            leftRange.min * rightRange.min,
            leftRange.min * rightRange.max,
            leftRange.max * rightRange.min,
            leftRange.max * rightRange.max
        )
        val minProduct = products.minOrNull() ?: return
        val maxProduct = products.maxOrNull() ?: return
        if (minProduct >= resultRange.min && maxProduct <= resultRange.max)
            return

        errors.info(
            "multiplication is evaluated as $resultDt before widening to $targetDt; the intermediate result may overflow (cast an operand to $targetDt before multiplying to avoid this)",
            expr.position
        )
    }*/
    private fun expressionRange(expression: Expression): IntegerRange? {
        val dt = expression.inferType(program).getOrUndef()
        val constant = expression.constValue(program)?.number
        if (constant != null && constant.isFinite() && constant == constant.toLong().toDouble()) {
            val value = constant.toLong()
            return IntegerRange(value, value)
        }
        return integerRange(dt)
    }

    private fun integerWidth(dt: DataType): Int? = when {
        dt.isByte -> 1
        dt.isWord -> 2
        dt.isLong -> 4
        else -> null
    }

    private fun integerRange(dt: DataType): IntegerRange? = when {
        dt.isUnsignedByte -> IntegerRange(0, 255)
        dt.isSignedByte -> IntegerRange(-128, 127)
        dt.isUnsignedWord -> IntegerRange(0, 65535)
        dt.isSignedWord -> IntegerRange(-32768, 32767)
        dt.isLong -> IntegerRange(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
        else -> null
    }

    override fun visit(range: RangeExpression) {
        fun err(msg: String) {
            errors.err(msg, range.position)
        }
        super.visit(range)
        val from = range.from.constValue(program)
        val to = range.to.constValue(program)
        val stepLv = range.step.constValue(program)
        val isForIterable = range.parent is ForLoop && (range.parent as ForLoop).iterable === range
        if(stepLv==null) {
            if(!isForIterable) {
                err("range step must be a constant integer")
                return
            }
            if(!range.step.inferType(program).isInteger) {
                err("range step must be an integer != 0")
                return
            }
        } else if(!stepLv.type.isInteger || stepLv.number.toInt() == 0) {
            err("range step must be an integer != 0")
            return
        }
        if(from!=null && to!=null && stepLv!=null) {
            val step = stepLv.number.toInt()
            when {
                from.type.isInteger && to.type.isInteger -> {
                    val fromValue = from.number.toInt()
                    val toValue = to.number.toInt()
                    if(fromValue== toValue)
                        errors.warn("range is just a single value, don't use a loop here", range.position)
                    else if(fromValue < toValue && step<=0)
                        err("ascending range requires step > 0")
                    else if(fromValue > toValue && step>=0)
                        err("descending range requires step < 0")
                }
                else -> err("range expression must be over integers or over characters")
            }
        }
    }

    override fun visit(functionCallExpr: FunctionCallExpression) {
        // this function call is (part of) an expression, which should be in a statement somewhere.
        val stmtOfExpression = findParentNode<Statement>(functionCallExpr)
                ?: throw FatalAstException("cannot determine statement scope of function call expression at ${functionCallExpr.position}")

        val targetStatement = functionCallExpr.target.checkFunctionOrLabelExists(program, stmtOfExpression, errors)
        if(targetStatement!=null)
            checkFunctionCall(targetStatement, functionCallExpr.args, functionCallExpr.position)

        val builtinFunctionName = functionCallExpr.target.nameInSource.singleOrNull()

        // warn about sgn(unsigned) this is likely a mistake
        if(builtinFunctionName=="sgn") {
            val sgnArgType = functionCallExpr.args.first().inferType(program)
            if(sgnArgType issimpletype BaseDataType.UBYTE  || sgnArgType issimpletype BaseDataType.UWORD)
                errors.warn("sgn() of unsigned type is always 0 or 1, this is perhaps not what was intended", functionCallExpr.args.first().position)
        }

        val error = VerifyFunctionArgTypes.checkTypes(functionCallExpr, program)
        if(error!=null)
            errors.err(error.first, error.second)

        // functions that don't return a value, can't be used in an expression or assignment
        if(targetStatement is Subroutine) {
            if(targetStatement.returntypes.isEmpty()) {
                if(functionCallExpr.parent is Expression || functionCallExpr.parent is Assignment)
                    errors.err("subroutine doesn't return a value", functionCallExpr.position)
            }
        }
        else if(targetStatement is BuiltinFunctionPlaceholder) {
            if(builtinFunctionReturnTypes(targetStatement.name).isEmpty()) {
                if(functionCallExpr.parent is Expression || functionCallExpr.parent is Assignment)
                    errors.err("function doesn't return a value", functionCallExpr.position)
            }
        }
        else if(targetStatement is StructDecl) {
            if(functionCallExpr.parent is IStatementContainer)
                errors.err("static struct instance allocation can only occur as an initializer for a pointer variable", functionCallExpr.position)
        }

        if(builtinFunctionName in listOf("peek", "peekw")) {
            val pointervar = functionCallExpr.args[0] as? IdentifierReference
            if(pointervar!=null)
                checkPointer(pointervar)
            val binexpr = functionCallExpr.args[0] as? BinaryExpression
            if(binexpr?.left is IdentifierReference && binexpr.right is NumericLiteral)
                checkPointer(binexpr.left as IdentifierReference)
        }

        if(builtinFunctionName=="memory" || builtinFunctionName=="memory__ref") {
            errors.err("memory() function call should have been desugared into dedicated AST nodes", functionCallExpr.position)
        }

        super.visit(functionCallExpr)
    }

    override fun visit(functionCallStatement: FunctionCallStatement) {
        if(functionCallStatement.isMemoryCall || functionCallStatement.isMemoryRefCall) {
            errors.err("memory() function call should have been desugared into dedicated AST nodes", functionCallStatement.position)
        }

        if(functionCallStatement.target.nameInSource.size==1) {
            val functionName = functionCallStatement.target.nameInSource[0]
            if (functionName in program.builtinFunctions.purefunctionNames) {
                if("ignore_unused" !in functionCallStatement.parent.definingBlock.options()) {
                    errors.warn("statement has no effect (function return value is discarded)", functionCallStatement.position)
                    return
                }
            }
        }

        // most function calls, even to builtin functions, are still regular FunctionCall nodes here.
        // they get converted to the more specialized node type in BeforeAsmTypecastCleaner
        val targetStatement = functionCallStatement.target.checkFunctionOrLabelExists(program, functionCallStatement, errors)
        if(targetStatement!=null) {
            checkFunctionCall(targetStatement, functionCallStatement.args, functionCallStatement.position)
            checkUnusedReturnValues(functionCallStatement, targetStatement, errors)

            if(targetStatement is StructDecl) {
                errors.err("static struct instance allocation can only occur as an initializer for a pointer variable", functionCallStatement.position)
            }

            if(functionCallStatement.void) {
                when(targetStatement) {
                    is BuiltinFunctionPlaceholder -> {
                        if(builtinFunctionReturnTypes(targetStatement.name).isEmpty())
                            errors.info("redundant void", functionCallStatement.position)
                    }
                    is Label -> {
                        errors.info("redundant void", functionCallStatement.position)
                    }
                    is Subroutine -> {
                        if(targetStatement.returntypes.isEmpty())
                            errors.info("redundant void", functionCallStatement.position)
                    }
                    else -> {}
                }
            }
        }

        val funcName = functionCallStatement.target.nameInSource

        if(funcName.size==1) {
            // check some builtin function calls
            if(funcName[0] == "sort") {
                // sort is not supported on float arrays
                val idref = functionCallStatement.args.singleOrNull() as? IdentifierReference
                if(idref!=null && idref.inferType(program).isFloatArray) {
                    errors.err("sorting a floating point array is not supported", functionCallStatement.args.first().position)
                }
            }

            if(funcName[0] in InplaceModifyingBuiltinFunctions) {
                // in-place modification, can be done on specific types of arguments only (variables, array elements)
                if(funcName[0]=="setlsb" || funcName[0]=="setmsb") {
                    val firstArg = functionCallStatement.args[0]
                    if(firstArg !is IdentifierReference && firstArg !is ArrayIndexedExpression)
                        errors.err("this function can only act on an identifier or array element", firstArg.position)
                } else if(funcName[0]=="divmod" || funcName[0].startsWith("divmod__")) {
                    val thirdArg = functionCallStatement.args[2]
                    val fourthArg = functionCallStatement.args[3]
                    if(thirdArg !is IdentifierReference && thirdArg !is ArrayIndexedExpression)
                        errors.err("this function can only act on an identifier or array element", thirdArg.position)
                    if(fourthArg !is IdentifierReference && fourthArg !is ArrayIndexedExpression)
                        errors.err("this function can only act on an identifier or array element", fourthArg.position)
                } else {
                    if(functionCallStatement.args.any { it !is IdentifierReference && it !is ArrayIndexedExpression && it !is DirectMemoryRead && it !is PtrDereference })
                        errors.err("invalid argument to a in-place modifying function", functionCallStatement.args.first().position)
                }
            }

        }

        val error = VerifyFunctionArgTypes.checkTypes(functionCallStatement, program)
        if(error!=null)
            errors.err(error.first, error.second)

        if(functionCallStatement.target.nameInSource.singleOrNull() in listOf("poke", "pokew")) {
            val pointervar = functionCallStatement.args[0] as? IdentifierReference
            if(pointervar!=null)
                checkPointer(pointervar)
            val binexpr = functionCallStatement.args[0] as? BinaryExpression
            if(binexpr?.left is IdentifierReference && binexpr.right is NumericLiteral)
                checkPointer(binexpr.left as IdentifierReference)
        }

        super.visit(functionCallStatement)
    }

    private fun checkFunctionCall(target: Statement, args: List<Expression>, position: Position) {
        if(target is BuiltinFunctionPlaceholder) {
            if(target.name=="call") {
                if(args[0] is AddressOf)
                    errors.err("can't call this indirectly, just use normal function call syntax", args[0].position)
                else if(args[0] is IdentifierReference) {
                    val callTarget = (args[0] as IdentifierReference).targetStatement(program.builtinFunctions)
                    if(callTarget !is VarDecl)
                        errors.err("can't call this indirectly, just use normal function call syntax", args[0].position)
                }
            }
            if(!options.floats) {
                if (target.name == "peekf" || target.name == "pokef")
                    errors.err("floating point used, but that is not enabled via options", position)
            }

            if(target.name=="callfar" || target.name=="callfar2") {
                if(!options.compTarget.supportsBankedCalls) {
                    errors.err("banked subroutine call is not supported on the selected compilation target", position)
                } else if(options.romable && options.compTarget.cpu.is6502 &&
                    (args[0].constValue(program)==null || args[1].constValue(program)==null)) {
                    // the 6502 codegen patches the jsrfar bank/address operands with self-modifying
                    // code unless both are compile-time constants, which is incompatible with romable mode
                    errors.err("${target.name} with a non-constant bank or address has no ROMable code generation", position)
                }
            }
        }

        if (target is Label) {
            errors.warn("\uD83D\uDCA3 footgun: calling label as subroutine (JSR) is tricky", position)
            if (args.isNotEmpty())
                errors.err("cannot use arguments when calling a label", position)
        }

        if(target is Subroutine) {
            val bank = target.asmAddress?.constbank
            val varbank = target.asmAddress?.varbank
            if ((bank != null || varbank != null) && !options.compTarget.supportsBankedCalls) {
                errors.err("banked subroutine call is not supported on the selected compilation target", position)
            }
            if (varbank != null && options.romable) {
                errors.err("variable bank extsub has no romable code-generation for the required jsrfar call, stick to constant bank, or create a system-ram trampoline", position)
            }

            if(target.isAsmSubroutine) {
                for (arg in args.zip(target.parameters)) {
                    val argIDt = arg.first.inferType(program)
                    if (!argIDt.isKnown)
                        return
                }

                // check that cx16 virtual registers aren't used as arguments in a conflicting way
                val params = target.asmParameterRegisters.withIndex().toList()
                for(arg in args.withIndex()) {
                    var ident: IdentifierReference? = null
                    if(arg.value is IdentifierReference)
                        ident = arg.value as IdentifierReference
                    else if(arg.value is FunctionCallExpression) {
                        val fcall = arg.value as FunctionCallExpression
                        val name = fcall.target.nameInSource
                        if(name==listOf("lsb") || name==listOf("msb") || name==listOf("msw") || name==listOf("lsw"))
                            ident = fcall.args[0] as? IdentifierReference
                    }
                    if(ident!=null && ident.nameInSource[0] == "cx16" && ident.nameInSource[1].startsWith("r")) {
                        var regname = ident.nameInSource[1].uppercase()
                        if(regname.last().lowercaseChar() in arrayOf('l', 'h', 's')) {
                            regname = regname.dropLast(1)
                            if(regname.last().lowercaseChar() in arrayOf('l', 'h', 's')) {
                                regname = regname.dropLast(1)
                            }
                        }
                        val reg = RegisterOrPair.valueOf(regname)
                        val same = params.filter { it.value.registerOrPair==reg }
                        for(s in same) {
                            if(s.index!=arg.index) {
                                errors.err("conflicting register $reg used as argument but is also a target register for another parameter", ident.position)
                            }
                        }
                    }
                }
            }

            if(target.isAsmSubroutine) {
                if(target.returntypes.size>1) {
                    // Multiple float return values are not supported on 6502 targets because the ROM
                    // float routines use FAC1/FAC2 as operand registers which would clobber earlier return values.
                    // The virtual and m68k targets use the m68k-style hardware-register calling convention
                    // (FP0-FP7), so they have no such limitation.
                    if(options.compTarget.cpu.is6502) {
                        if(target.returntypes.count { it.isFloat }>1) {
                            errors.err("can only have a single float value in a multi-value result on 6502 targets", target.position)
                        }
                    }
                }
                if(target.returntypes.size>16) {
                    errors.err("cannot have more than 16 return values", target.position)
                }
            }
            if(!target.isAsmSubroutine && target.returntypes.size>3 && !target.definingModule.isLibrary) {
                errors.info("a large number of return values incurs a substantial value copying overhead", target.position)
            }
        }

        args.forEach{
            if(it.inferType(program).isStructInstance)
                errors.err("structs can only be passed via a pointer", it.position)
        }
    }

    private fun checkPointer(pointervar: IdentifierReference) {
        val vardecl = pointervar.targetVarDecl()
        if(vardecl?.zeropage == ZeropageWish.NOT_IN_ZEROPAGE)
            errors.info("pointer variable should preferably be in zeropage but is marked nozp", vardecl.position)
    }

    override fun visit(arrayIndexedExpression: ArrayIndexedExpression) {
        // Check for invalid chained indexing (more than 2 levels or on non-2D arrays)
        if(arrayIndexedExpression.nestedArray != null) {
            // This is a chained index like matrix[i][j]
            val nested = arrayIndexedExpression.nestedArray!!
            
            // Check for more than 2 levels of chaining
            if(nested.nestedArray != null) {
                errors.err("3D or higher array indexing is not supported", arrayIndexedExpression.position)
            }
            
            // Check that the base variable is a 2D array
            val targetVarDecl = nested.plainarrayvar?.targetStatement(program.builtinFunctions) as? VarDecl
            if(targetVarDecl != null && !targetVarDecl.is2DArray) {
                errors.err("chained indexing requires the variable to be declared as a 2D array", arrayIndexedExpression.position)
            }
        }
        
        val target = arrayIndexedExpression.plainarrayvar?.targetStatement(program.builtinFunctions)
        if(target is VarDecl) {
            // uword (16-bit) or long (32-bit) variables can hold a pointer value and can be indexed as such
            val isUwordPointerHolder = options.compTarget.POINTER_MEM_SIZE <= 2u && target.datatype.isUnsignedWord
            val isLongPointerHolder = options.compTarget.POINTER_MEM_SIZE > 2u && target.datatype.isLong
            if (!target.datatype.isIterable && !target.datatype.isPointer && !isUwordPointerHolder && !isLongPointerHolder) {
                val addressType = if(options.compTarget.POINTER_MEM_SIZE > 2u) "long" else "uword"
                errors.err(
                    "indexing requires an iterable, address $addressType, or pointer variable",
                    arrayIndexedExpression.position
                )
            }
            val indexVariable = arrayIndexedExpression.indexer.indexExpr as? IdentifierReference
            if (indexVariable != null) {
                if (indexVariable.targetVarDecl()?.datatype?.isSigned == true) {
                    errors.err(
                        "variable array indexing can't be performed with signed variables",
                        indexVariable.position
                    )
                    return
                }
            }
            val arraysize = target.arraysize?.constIndex()
            val index = arrayIndexedExpression.indexer.constIndex()
            if (arraysize != null) {
                if (index != null && index !in 0..<arraysize)
                    errors.err("index out of bounds", arrayIndexedExpression.indexer.position)
            } else if (target.datatype.isString) {
                if (target.value is StringLiteral) {
                    // check string lengths for non-memory mapped strings
                    val stringLen = (target.value as StringLiteral).value.length + 1    // include the 0-byte terminator
                    if (index != null && index !in 0..<stringLen)
                        errors.err("index out of bounds", arrayIndexedExpression.indexer.position)
                }
            } else if (index != null && index < 0) {
                errors.err("index out of bounds", arrayIndexedExpression.indexer.position)
            }
        } else if(target!=null) {
            if(target is Subroutine || target is Label )
                errors.err("cannot array index a subroutine or label directly, use an intermediate uword pointer = &symbol instead", arrayIndexedExpression.position)
            else
                errors.err("indexed symbol is not a suitable variable", arrayIndexedExpression.position)
        }

        if(arrayIndexedExpression.pointerderef!=null) {
            val dt = arrayIndexedExpression.pointerderef!!.inferType(program)
            val isLongPtrHolder = options.compTarget.POINTER_MEM_SIZE > 2u && dt.isLong
            if(!dt.isPointer && !dt.isUnsignedWord && !dt.isIterable && !isLongPtrHolder) {
                errors.err("cannot array index on this field type", arrayIndexedExpression.indexer.position)
            }
            // check index out of bounds for struct field arrays via pointer
            val constIdx = arrayIndexedExpression.indexer.constIndex()
            if(constIdx!=null) {
                val deref = arrayIndexedExpression.pointerderef!!
                val arraysize: Int? = when(val target = deref.definingScope.lookup(deref.chain)) {
                    is StructFieldRef -> target.field.constSize()
                    is VarDecl -> target.arraysize?.constIndex()
                    else -> null
                }
                if(arraysize!=null) {
                    if(constIdx !in 0..<arraysize)
                        errors.err("index out of bounds", arrayIndexedExpression.indexer.position)
                } else if(constIdx < 0) {
                    errors.err("index out of bounds", arrayIndexedExpression.indexer.position)
                }
            }
//            else if(target is StructFieldRef) {
//                if(!target.type.isPointer && !target.type.isUnsignedWord)
//                    errors.err("cannot array index on this field type", arrayIndexedExpression.indexer.position)
//            } else {
//                val parentExpr = arrayIndexedExpression.parent
//                if(parentExpr is BinaryExpression) {
//                    if (parentExpr.operator != ".")
//                        errors.err("indexing requires a variable to act upon", arrayIndexedExpression.position)
//                } else if(parentExpr is PtrIndexedDereference) {
//                    // all is fine
//                } else {
//                    errors.err("indexing requires a variable to act upon", arrayIndexedExpression.position)
//                }
//            }
        }

        // Check the index expression type against the target's addressing capabilities.
        // (The earlier block above already validates the array variable and rejects signed
        //  index *variables*; here we validate the index *expression* value width.)
        // On the 6502 family the index register is 8-bit, so the index must be a byte.
        // On the 68000 family array indexing uses a signed 16-bit displacement (d16, An),
        // so an unsigned word (or byte) index is the maximum that can be encoded.
        val dtxNum = arrayIndexedExpression.indexer.indexExpr.inferType(program)
        if(dtxNum.isKnown) {
            val arrayVarDt = arrayIndexedExpression.plainarrayvar?.inferType(program)
            if (arrayVarDt!=null && !arrayVarDt.isPointer) {
                if (options.compTarget.cpu.is6502) {
                    if (!(dtxNum issimpletype BaseDataType.UBYTE) && !(dtxNum issimpletype BaseDataType.BYTE)) {
                        val isMemoryRegion = (target as? VarDecl)?.let { it.type == VarDeclType.MEMORY } == true
                        if (!isMemoryRegion)
                            errors.err("array indexing is limited to byte size 0..255", arrayIndexedExpression.position)
                    }
                } else if (!(dtxNum.isUnsignedWord || dtxNum.isBytes || dtxNum.isWords)) {
                    errors.err("array indexing on the 68000 requires an unsigned word index", arrayIndexedExpression.position)
                }
            }
        }

        super.visit(arrayIndexedExpression)
    }

    override fun visit(whenStmt: When) {
        val conditionDt = whenStmt.condition.inferType(program)
        if(conditionDt.isBool)
            errors.err("condition is boolean, use if statement instead", whenStmt.position)
        else if(!conditionDt.isInteger)
            errors.err("when condition must be an integer value", whenStmt.position)
        val tally = mutableSetOf<Int>()
        for([choices, choiceNode] in whenStmt.choiceValues(program)) {
            if(choices!=null) {
                for (c in choices) {
                    if(c in tally)
                        errors.err("choice value already occurs elsewhere", choiceNode.position)
                    else
                        tally.add(c)
                }
            }
        }

        if(whenStmt.choices.isEmpty())
            errors.err("empty when statement", whenStmt.position)

        if(whenStmt.condition.constValue(program)!=null)
            errors.warn("when-value is a constant and will always result in the same choice", whenStmt.condition.position)

        super.visit(whenStmt)
    }

    override fun visit(whenChoice: WhenChoice) {
        val whenStmt = whenChoice.parent as When
        if(whenChoice.values!=null) {
            val conditionType = whenStmt.condition.inferType(program)
            val constvalues = whenChoice.values!!.map { it.constValue(program) to it.position }
            for([constvalue, pos] in constvalues) {
                when {
                    constvalue == null -> errors.err("choice values must be constant numbers", pos)
                    !constvalue.type.isIntegerOrBool -> errors.err("choice value must be a byte or word", pos)
                    !(conditionType issimpletype constvalue.type) -> {
                        if(conditionType.isKnown) {
                            if(conditionType.isBool) {
                                if(constvalue.number!=0.0 && constvalue.number!=1.0)
                                    errors.err("choice value datatype differs from condition value", pos)
                            } else {
                                errors.err("choice value datatype differs from condition value", pos)
                            }
                        }
                    }
                }
            }
        } else {
            if(whenChoice !== whenStmt.choices.last())
                errors.err("else choice must be the last one", whenChoice.position)
        }
        super.visit(whenChoice)
    }

    override fun visit(containment: ContainmentCheck) {
        val elementDt = containment.element.inferType(program)
        val iterableDt = containment.iterable.inferType(program)

        if (iterableDt.isIterable) {
            if (containment.iterable !is RangeExpression) {
                val iterableEltDt = iterableDt.getOrUndef().elementType()
                val invalidDt = if (elementDt.isBytes) {
                    !iterableEltDt.isByte
                } else if (elementDt.isWords) {
                    !iterableEltDt.isWord
                } else if (elementDt.isLong) {
                    !iterableEltDt.isLong
                } else {
                    false
                }
                if (invalidDt)
                    errors.err("element datatype doesn't match iterable datatype", containment.position)
            }
        } else {
            errors.err("iterable must be an array, a string, or a range expression", containment.iterable.position)
        }

        super.visit(containment)
    }

    override fun visit(memread: DirectMemoryRead) {
        if(!allowedMemoryAccessAddressExpression(memread.addressExpression, program))
            errors.err("invalid address type for memory access", memread.position)

        val pointervar = memread.addressExpression as? IdentifierReference
        if(pointervar!=null)
            checkPointer(pointervar)
        val binexpr = memread.addressExpression as? BinaryExpression
        if(binexpr?.left is IdentifierReference && binexpr.right is NumericLiteral)
            checkPointer(binexpr.left as IdentifierReference)

        super.visit(memread)
    }

    override fun visit(numLiteral: NumericLiteral) {
        super.visit(numLiteral)
        if(numLiteral.type== BaseDataType.LONG)  // other smaller types have already been validated
            checkValueTypeAndRange(DataType.forDt(numLiteral.type), numLiteral)
    }

    private fun allowedMemoryAccessAddressExpression(addressExpression: Expression, program: Program): Boolean {
        val dt = addressExpression.inferType(program)
        if(dt.isLong && program.target.POINTER_MEM_SIZE>2u)
            return true
        if(dt.isUnsignedWord || (dt.isPointer && dt.getOrUndef().sub?.isByteOrBool==true))
            return true
        val tc = addressExpression as? TypecastExpression
        if(tc!=null && tc.implicit) {
            val dt = tc.expression.inferType(program)
            if(dt.isUnsignedWord || (dt.isPointer && dt.getOrUndef().sub?.isByteOrBool==true))
                return true
        }
        return false
    }

    private fun warnSlowMemoryStore(memwrite: DirectMemoryWrite) {
        if(options.ignoreFootguns || !options.compTarget.cpu.is6502 || memwrite.definingModule.isLibrary)
            return
        val address = memwrite.addressExpression as? BinaryExpression ?: return
        if(address.operator!="+")
            return

        val left = address.left
        val right = address.right
        val rightValue = right.constValue(program)
        if(rightValue!=null) {
            if(left.constValue(program)!=null)
                return
            val base = rightValue.number.toLong()
            // A zero-page cursor plus a byte offset, and the reversed P4 form, are cheap.
            val leftPointer = left as? IdentifierReference
            if(leftPointer!=null && isDefinitelyInZeropage(leftPointer) && base in 0L..0xffL)
                return
            if(base in 0x100L..0xffffL) {
                val byteIndex = when(left) {
                    is IdentifierReference -> left.takeIf { it.inferType(program).getOrUndef().isUnsignedByte }
                    is TypecastExpression -> (left.expression as? IdentifierReference)?.takeIf {
                        it.inferType(program).getOrUndef().isUnsignedByte
                    }
                    else -> null
                }
                if(byteIndex!=null)
                    return
            }
        }

        val leftType = left.inferType(program).getOrUndef()
        val rightType = right.inferType(program).getOrUndef()
        val leftIsByteIndex = leftType.isUnsignedByte ||
                (left is TypecastExpression && left.expression.inferType(program).getOrUndef().isUnsignedByte)
        val rightIsByteIndex = rightType.isUnsignedByte ||
                (right is TypecastExpression && right.expression.inferType(program).getOrUndef().isUnsignedByte)
        val leftIsByteConstant = left.constValue(program)?.number?.toLong()?.let { it in 0L..0xffL } == true
        val rightIsByteConstant = rightValue?.number?.toLong()?.let { it in 0L..0xffL } == true

        val baseExpr = when {
            (leftType.isUnsignedWord || leftType.isPointer) && (rightIsByteIndex || rightIsByteConstant) -> left
            (rightType.isUnsignedWord || rightType.isPointer) && (leftIsByteIndex || leftIsByteConstant) -> right
            else -> return
        }
        val baseIdentifier = baseExpr as? IdentifierReference
        if(baseIdentifier!=null) {
            if(isDefinitelyInZeropage(baseIdentifier))
                return
            // An undecided or preferred zeropage wish may still be allocated there; don't claim it is slow.
            if(!isDefinitelyNotInZeropage(baseIdentifier))
                return
        } else if(baseExpr is NumericLiteral) {
            return
        }

        errors.info("slow store; use a zero-page base with a ubyte index if possible", memwrite.position)
    }

    private fun isDefinitelyInZeropage(identifier: IdentifierReference): Boolean {
        val decl = identifier.targetVarDecl() ?: return false
        if(decl.zeropage == ZeropageWish.REQUIRE_ZEROPAGE)
            return true
        if(decl.type == VarDeclType.MEMORY) {
            val address = decl.value?.constValue(program)?.number?.toLong()
            return address!=null && address in 0L..0xffL
        }
        return false
    }

    private fun isDefinitelyNotInZeropage(identifier: IdentifierReference): Boolean {
        val decl = identifier.targetVarDecl() ?: return false
        if(decl.zeropage == ZeropageWish.NOT_IN_ZEROPAGE)
            return true
        if(decl.type == VarDeclType.MEMORY) {
            val address = decl.value?.constValue(program)?.number?.toLong()
            return address!=null && address !in 0L..0xffL
        }
        return false
    }

    override fun visit(memwrite: DirectMemoryWrite) {
        if(!allowedMemoryAccessAddressExpression(memwrite.addressExpression, program))
            errors.err("invalid address type for memory access", memwrite.position)
        else
            warnSlowMemoryStore(memwrite)

        val pointervar = memwrite.addressExpression as? IdentifierReference
        if(pointervar!=null)
            checkPointer(pointervar)
        val binexpr = memwrite.addressExpression as? BinaryExpression
        if(binexpr?.left is IdentifierReference && binexpr.right is NumericLiteral)
            checkPointer(binexpr.left as IdentifierReference)

        super.visit(memwrite)
    }

    override fun visit(inlineAssembly: InlineAssembly) {
        if(inlineAssembly.isIR) {
            if(options.compTarget.name != VMTarget.NAME)
                errors.err("%asm containing IR code cannot be translated to 6502 assembly", inlineAssembly.position)
            else
                checkInlineIrCode(inlineAssembly)
        } else if(options.compTarget.name == VMTarget.NAME && !inlineAssembly.definingBlock.isInLibrary) {
            errors.err("%asm blocks with native assembly code cannot be executed by the virtual machine, use %ir {{ ... }} instead", inlineAssembly.position)
        }
    }

    // The IR text of a %ir block is only parsed during code generation, where an IRParseException
    // would escape as an internal error, so validate it here with the block's source position.
    private fun checkInlineIrCode(inlineAssembly: InlineAssembly) {
        inlineAssembly.assembly.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            try {
                parseIRCodeLine(line.trim())
            } catch (ex: IRParseException) {
                errors.err("invalid IR code in %ir block: ${ex.message}", inlineAssembly.position)
            }
        }
    }

    private fun structFieldElementSize(field: StructField): Int {
        val numElements = if (field.isArray) 1 else null
        return program.target.memorySize(field.type, numElements)
    }

    private fun structFieldTotalSize(field: StructField): Int {
        val numElements = if (field.isArray) field.constSize() ?: 1 else null
        return program.target.memorySize(field.type, numElements)
    }

    private fun structHasMultiByteFields(struct: StructDecl): Boolean =
        struct.fields.any { structFieldElementSize(it) > 1 }

    override fun visit(struct: StructDecl) {
        val uniqueFields = struct.fields.mapTo(mutableSetOf()) { it.name }
        if(uniqueFields.size!=struct.fields.size)
            errors.err("duplicate field names in struct", struct.position)
        val memsize = struct.memsize(program.target)
        val maxStructSize = options.compTarget.ARRAY_SIZE_LIMIT.toInt()
        if(memsize>maxStructSize)
            errors.err("struct contains too many fields, max struct size is $maxStructSize bytes (actual: $memsize)", struct.position)

        if(uniqueFields.isEmpty()) {
            if(struct.isUnion)
                errors.err("union must have at least one field", struct.position)
            else
                errors.err("struct must contain at least one field", struct.position)
        }

        fun validFieldType(field: StructField): Boolean {
            val dt=field.type
            if(dt.isArray && dt.subType!=null) {
                errors.err("arrays of typed pointers are currently not supported, use untyped pointer for now at field '${field.name}'", struct.position)
                return false
            }
            if(dt.isArray && dt.sub==BaseDataType.STRUCT_INSTANCE) {
                errors.err("arrays of struct instances are currently not supported as struct fields at '${field.name}'", struct.position)
                return false
            }
            return dt.isBasic
                || dt.base.isNumericOrBool
                || dt.isPointer
                || dt.isArray
        }

        struct.fields.forEach { field ->
            if(!validFieldType(field)) {
                if(field.type.isStructInstance)
                    errors.err("no support for nested structs at '${field.name}'", struct.position)
                else
                    errors.err("invalid struct field type at '${field.name}'", struct.position)
            }
            if(field.isArray) {
                val size = field.constSize()
                if(size==null)
                    errors.err("array length must be known at compile-time", field.arraySize?.position ?: struct.position)
                else if(size<=0)
                    errors.err("array length must be positive", field.arraySize?.position ?: struct.position)
            }
        }

        if (!struct.isUnion && options.compTarget.cpu.is68k && !options.ignoreFootguns) {
            var offset = 0
            for (field in struct.fields) {
                if (offset % 2 != 0 && structFieldElementSize(field) > 1) {
                    errors.warn("\uD83D\uDCA3 footgun: struct '${struct.name}' has multi-byte field '${field.name}' at odd offset $offset; " +
                        "m68k structs are packed so it is misaligned (reorder fields or insert a ubyte filler)", struct.position)
                }
                offset += structFieldTotalSize(field)
            }
        }
    }

    override fun visit(deref: PtrDereference) {
        if((deref.parent as? BinaryExpression)?.operator==".") {
            throw FatalAstException("binexpr with '.' operator should have been converted into PtrDereference or something else ${deref.position}")
        }
        if(deref.chain.size>1) {
            val field = deref.chain.last()
            val structname = deref.chain.dropLast(1)
            val variable = deref.definingScope.lookup(structname) as? VarDecl
            if (variable != null) {
                if(variable.datatype.isStructInstance || variable.datatype.isPointer) {
                    val struct = variable.datatype.subType!! as StructDecl
                    if(struct.getFieldType(field)==null) {
                        errors.err("no such field '$field' in struct '${struct.name}'", deref.position)
                        return
                    }
                }
            }
        }
        if (deref.inferType(program).isUnknown) {
            val firstName = deref.chain.firstOrNull()
            val symbol = if(firstName != null) deref.definingScope.lookup(firstName) else null
            if(symbol==null)
                errors.undefined(deref.chain, position=deref.position)
            else
                errors.err("unable to determine type of dereferenced pointer expression, make sure it dereferences an actual pointer type", deref.position)
        }

        super.visit(deref)
    }

    private fun checkValueTypeAndRangeString(targetDt: DataType, value: StringLiteral) : Boolean {
        return targetDt.isString && when {
            value.value.length > 255 -> {
                errors.err("string length must be 0-255", value.position)
                false
            }

            value.value.isEmpty() -> {
                val decl = value.parent as? VarDecl
                if(decl!=null && (decl.zeropage==ZeropageWish.REQUIRE_ZEROPAGE || decl.zeropage==ZeropageWish.PREFER_ZEROPAGE)) {
                    errors.err("string in Zeropage must be non-empty", value.position)
                    false
                } else true
            }

            else -> true
        }
    }

    private fun checkValueTypeAndRangeArray(targetDt: DataType, arrayspec: ArrayIndex, value: ArrayLiteral) : Boolean {
        fun err(msg: String) : Boolean {
            errors.err(msg, value.position)
            return false
        }

        if(value.type.isUnknown)
            return false

        val byteLimit = options.compTarget.ARRAY_SIZE_LIMIT.toInt()
        when {
            targetDt.isString -> return err("string value expected")
            targetDt.isBoolArray -> {
                // value may be either a single byte, or a byte arraysize (of all constant values)\
                if(value.type istype targetDt) {
                    if(!checkArrayValues(value, targetDt))
                        return false
                    val arraySpecSize = arrayspec.constIndex()
                    val arraySize = value.value.size
                    if(arraySpecSize!=null && arraySpecSize>0) {
                        if(arraySpecSize>byteLimit)
                            return err("boolean array length must be 1-$byteLimit")
                        val expectedSize = arrayspec.constIndex() ?: return err("array size specifier must be constant integer value")
                        return arraySize == expectedSize || err("array size mismatch (expecting $expectedSize, got $arraySize)")
                    }
                    return err("invalid boolean array size, must be 1-$byteLimit")
                }
                return err("invalid boolean array initialization value ${value.type}, expected $targetDt")
            }
            targetDt.isByteArray -> {
                // value may be either a single byte, or a byte arraysize (of all constant values), or a range
                if(value.type istype targetDt) {
                    if(!checkArrayValues(value, targetDt))
                        return false
                    val arraySpecSize = arrayspec.constIndex()
                    val arraySize = value.value.size
                    if(arraySpecSize!=null && arraySpecSize>0) {
                        if(arraySpecSize>byteLimit)
                            return err("byte array length must be 1-$byteLimit")
                        val expectedSize = arrayspec.constIndex() ?: return err("array size specifier must be constant integer value")
                        return arraySize == expectedSize || err("array size mismatch (expecting $expectedSize, got $arraySize)")
                    }
                    return err("invalid byte array size, must be 1-$byteLimit")
                }
                return err("invalid byte array initialization value ${value.type}, expected $targetDt")
            }
            targetDt.isWordArray -> {
                // value may be either a single word, or a word arraysize, or a range
                if(value.type istype targetDt) {
                    if(!checkArrayValues(value, targetDt))
                        return false
                    val arraySpecSize = arrayspec.constIndex()
                    val arraySize = value.value.size
                    val maxLength = if(targetDt.isSplitWordArray(options.compTarget)) byteLimit else byteLimit / 2
                    if(arraySpecSize!=null && arraySpecSize>0) {
                        if(arraySpecSize>maxLength)
                            return err("array length must be 1-$maxLength")
                        val expectedSize = arrayspec.constIndex() ?: return err("array size specifier must be constant integer value")
                        return arraySize == expectedSize || err("array size mismatch (expecting $expectedSize, got $arraySize)")
                    }
                    return err("invalid array size, must be 1-$maxLength")
                }
                return err("invalid word array initialization value ${value.type}, expected $targetDt")
            }
            targetDt.isPointerArray -> {
                val arraySpecSize = arrayspec.constIndex()
                val arraySize = value.value.size
                val maxLength = if(targetDt.isSplitWordArray(options.compTarget)) byteLimit else byteLimit / 2
                if(arraySpecSize!=null && arraySpecSize>0) {
                    if(arraySpecSize>maxLength)
                        return err("array length must be 1-$maxLength")
                    val expectedSize = arrayspec.constIndex() ?: return err("array size specifier must be constant integer value")
                    return arraySize == expectedSize || err("array size mismatch (expecting $expectedSize, got $arraySize)")
                }
                return err("invalid array size, must be 1-$maxLength")
            }
            targetDt.isFloatArray -> {
                // value may be either a single float, or a float arraysize
                if(value.type istype targetDt) {
                    if(!checkArrayValues(value, targetDt))
                        return false
                    val arraySize = value.value.size
                    val arraySpecSize = arrayspec.constIndex()
                    val maxLength = byteLimit / options.compTarget.FLOAT_MEM_SIZE.toInt()
                    if(arraySpecSize!=null && arraySpecSize>0) {
                        if(arraySpecSize>maxLength)
                            return err("float array length must be 1-$maxLength")
                        val expectedSize = arrayspec.constIndex() ?: return err("array size specifier must be constant integer value")
                        if (arraySize != expectedSize)
                            return err("array size mismatch (expecting $expectedSize, got $arraySize)")
                    } else
                        return err("invalid float array size, must be 1-$maxLength")

                    // check if the floating point values are all within range
                    val constDoubles = value.value.map { it.constValue(program)?.number }
                    if (constDoubles.any { it == null })
                        return err("float array initializers must contain only constant numeric values")
                    return !constDoubles.filterNotNull().toDoubleArray()
                        .any { it < options.compTarget.FLOAT_MAX_NEGATIVE || it > options.compTarget.FLOAT_MAX_POSITIVE }
                        || err("floating point value overflow")
                }
                return err("invalid float array initialization value ${value.type}, expected $targetDt")
            }
            else -> return false
        }
    }

    private fun checkValueTypeAndRange(targetDt: DataType, value: NumericLiteral) : Boolean {
        fun err(msg: String) : Boolean {
            errors.err(msg, value.position)
            return false
        }

        when {
            targetDt.isBool -> {
                if (value.type!=BaseDataType.BOOL) {
                    err("value type ${value.type.toString().lowercase()} doesn't match target type $targetDt")
                }
            }
            targetDt.isUnsignedByte -> {
                if(value.type==BaseDataType.FLOAT)
                    err("unsigned byte value expected instead of float; possible loss of precision")
                val number=value.number
                if (number !in 0.0..255.0)
                    return err("value '$number' out of range for unsigned byte")
            }
            targetDt.isSignedByte -> {
                if(value.type==BaseDataType.FLOAT)
                    err("byte value expected instead of float; possible loss of precision")
                val number=value.number
                if (number < -128 || number > 127)
                    return err("value '$number' out of range for byte")
            }
            targetDt.isUnsignedWord -> {
                if(value.type==BaseDataType.FLOAT)
                    err("unsigned word value expected instead of float; possible loss of precision")
                val number=value.number
                if (number !in 0.0..65535.0)
                    return err("value '$number' out of range for unsigned word")
            }
            targetDt.isSignedWord -> {
                if(value.type==BaseDataType.FLOAT)
                    err("word value expected instead of float; possible loss of precision")
                val number=value.number
                if (number < -32768 || number > 32767)
                    return err("value '$number' out of range for word")
            }
            targetDt.isFloat -> {
                val number=value.number
                if (number > options.compTarget.FLOAT_MAX_POSITIVE || number < options.compTarget.FLOAT_MAX_NEGATIVE)
                    return err("value '$number' out of range")
            }
            targetDt.isLong -> {
                if(value.type==BaseDataType.FLOAT)
                    err("integer value expected instead of float; possible loss of precision")
                val number=value.number
                if (number < -2147483648.0 || number > 2147483647.0)
                    return err("value '$number' out of range for long")
            }
            targetDt.isArray -> {
                return checkValueTypeAndRange(targetDt.elementType(), value)
            }
            targetDt.isPointer -> {
                return (value.type==BaseDataType.UWORD && options.compTarget.POINTER_MEM_SIZE==2u)
                    || (value.type==BaseDataType.LONG && options.compTarget.POINTER_MEM_SIZE==4u)
            }
            targetDt.isStructInstance -> {
                return err("assigning this value to struct instance not supported")
            }
            else -> return err("value type ${value.type.toString().lowercase()} doesn't match target type $targetDt")
        }
        return true
    }

    private fun checkArrayValues(value: ArrayLiteral, targetDt: DataType): Boolean {
        val array = value.value.map {
            when (it) {
                is NumericLiteral -> it.number.toInt()
                is AddressOf -> {
                    if(it.identifier!=null)
                        it.identifier!!.nameInSource.hashCode() and 0xffff
                    else if(it.dereference!=null)
                        it.dereference!!.chain.hashCode() and 0xffff
                    else 9999999
                }
                is IdentifierReference -> it.nameInSource.hashCode() and 0xffff
                is TypecastExpression if it.type.isBasic -> {
                    val constVal = it.expression.constValue(program)
                    val cast = constVal?.cast(it.type.base, true, options.compTarget)
                    if(cast==null || !cast.isValid)
                        -9999999
                    else
                        cast.valueOrZero().number.toInt()
                }
                is StaticStructInitializer -> it.structname.hashCode() and 0xffff
                is MemorySlabRef -> it.slabName.hashCode() and 0xffff
                else -> -9999999
            }
        }
        val correct: Boolean
        when {
            targetDt.isUnsignedByteArray -> {
                correct = array.all { it >= 0 && it <= 255 }
            }
            targetDt.isSignedByteArray -> {
                correct = array.all { it >= -128 && it <= 127 }
            }
            targetDt.isUnsignedWordArray || targetDt.isSplitUnsignedWordArray -> {
                correct = array.all { it >= 0 && it <= 65535 }
            }
            targetDt.isSignedWordArray || targetDt.isSplitSignedWordArray -> {
                correct = array.all { it >= -32768 && it <= 32767 }
            }
            targetDt.isBoolArray -> {
                correct = array.all { it==0 || it==1 }
            }
            targetDt.isFloatArray -> correct = true
            else -> throw FatalAstException("invalid type $targetDt")
        }
        if (!correct) {
            if (value.parent is VarDecl && !value.value.all { 
                it is NumericLiteral || it is AddressOf || it is StaticStructInitializer || it is MemorySlabRef
            })
                errors.err("initialization value contains non-constant elements", value.value[0].position)
            else
                errors.err("array element out of range for type $targetDt", value.position)
        }
        return correct
    }

    private fun checkAssignmentCompatible(targetDatatype: DataType,
                                          sourceDatatype: DataType,
                                          sourceValue: Expression,
                                          position: Position) : Boolean {

        if (targetDatatype.isArray) {
            if(sourceDatatype.isArray)
                errors.err("cannot assign arrays directly. Maybe use sys.memcopy instead.", position)
            else
                errors.err("cannot assign value to array. Maybe use sys.memset/memsetw instead.", position)
            return false
        }
        if (sourceDatatype.isArray) {
            if(targetDatatype.isUnsignedWord)
                errors.err("invalid assignment value", position)
            else
                errors.err("cannot assign array", position)         // also includes range expressions
            return false
        }
        if(sourceDatatype.isUndefined) {
            errors.err("assignment right hand side doesn't result in a value", position)
            return false
        }

        val result =  when {
            targetDatatype.isBool -> sourceDatatype.isBool
            targetDatatype.isSignedByte -> sourceDatatype.isSignedByte
            targetDatatype.isUnsignedByte -> sourceDatatype.isUnsignedByte
            targetDatatype.isSignedWord -> sourceDatatype.isSignedWord || sourceDatatype.isByte
            targetDatatype.isUnsignedWord -> sourceDatatype.isUnsignedWord || sourceDatatype.isUnsignedByte
            targetDatatype.isLong -> sourceDatatype.isLong || sourceDatatype.isPointer || sourceDatatype.isWord || sourceDatatype.isByte
            targetDatatype.isFloat -> sourceDatatype.isNumeric
            targetDatatype.isString -> sourceDatatype.isString
            targetDatatype.isStructInstance -> sourceDatatype.isStructInstance && sourceDatatype==targetDatatype
            else -> false
        }

        if(result)
            return true

        val sourceIsBitwiseOperatorExpression = (sourceValue as? BinaryExpression)?.operator in BitwiseOperators
        if(sourceDatatype.isWord && targetDatatype.isByte)
            errors.err("cannot assign word to byte, maybe use msb() or lsb()", position)
        else if(sourceDatatype.isFloat && targetDatatype.isInteger)
            errors.err("cannot assign float to ${targetDatatype}; possible loss of precision. Suggestion: round the value or revert to integer arithmetic", position)
        else if(targetDatatype.isUnsignedWord && options.compTarget.POINTER_MEM_SIZE == 2u && (sourceDatatype.isPassByRef || sourceDatatype.isPointer)) {
            // this is allowed: a pass-by-reference or pointer datatype into an uword (untyped pointer value).
        }
        else if(targetDatatype.isUnsignedWord && options.compTarget.POINTER_MEM_SIZE > 2u && (sourceDatatype.isPassByRef || sourceDatatype.isPointer))
            errors.err("cannot assign $sourceDatatype to uword on a 32-bit-pointer target; use an explicit typecast", position)
        else if(targetDatatype.isLong && options.compTarget.POINTER_MEM_SIZE > 2u && (sourceDatatype.isPassByRef || sourceDatatype.isPointer)) {
            // this is allowed: a pass-by-reference or pointer datatype into a long (untyped pointer value) on 32-bit targets.
        }
        else if(sourceIsBitwiseOperatorExpression && targetDatatype.equalsSize(sourceDatatype, options.compTarget)) {
            // this is allowed: bitwise operation between different types as long as they're the same size.
        }
        else if (targetDatatype.isPointer) {
            if(sourceDatatype.isPointer) {
                if(!(sourceDatatype isAssignableTo targetDatatype))
                    errors.err("cannot assign different pointer type, expected $targetDatatype or uword but got $sourceDatatype", position)
            } else if(sourceDatatype.isString && targetDatatype.sub?.isByte==true) {
                // assigning a string to a byte pointer is allowed.
            } else if(options.compTarget.POINTER_MEM_SIZE>2u) {
                // On 32-bit targets, only long or identical pointer types can be assigned to pointers
                if(!sourceDatatype.isLong && !sourceDatatype.isStructInstance)
                    errors.err("incompatible value type, can only assign long or identical pointer type (use explicit typecast?)", position)
            } else if(!sourceDatatype.isUnsignedWord && !sourceDatatype.isLong && !sourceDatatype.isStructInstance)
                if(!(sourceDatatype isAssignableTo targetDatatype))
                    errors.err("incompatible value type, can only assign uword, long, or correct pointer type", position)
        }
        else if(targetDatatype.isString && sourceDatatype.isUnsignedWord)
            errors.err("can't assign uword to str. If the source is a string pointer and you actually want to overwrite the target string, use an explicit strings.copy(src,tgt) instead.", position)
        else if(targetDatatype.isString && sourceDatatype == DataType.pointer(BaseDataType.UBYTE)) {
            // this is allowed: assigning ^^ubyte to a str (will use stringcopy)
        }
        else if(targetDatatype.isStructInstance) {
            if(sourceDatatype.isStructInstance && sourceDatatype != targetDatatype)
                errors.err("value type $sourceDatatype doesn't match target type $targetDatatype", position)
            else
                errors.err("assigning this value to struct instance not supported", position)
        }
        else
            errors.err("value type $sourceDatatype doesn't match target type $targetDatatype", position)

        return false
    }

    override fun visit(onGoto: OnGoto) {
        if(!onGoto.index.inferType(program).getOrUndef().isUnsignedByte) {
            errors.err("on..goto index must be an unsigned byte", onGoto.index.position)
        }
    }

    override fun visit(deref: ArrayIndexedPtrDereference) {
        if(deref.parent !is AssignTarget)
            errors.err("no support for getting the target value of pointer array indexing like this yet. Split the expression by using an intermediate variable.", deref.position) // fallback for unsupported ArrayIndexedPtrDereference patterns not rewritten by CodeDesugarer

        super.visit(deref)
    }

    override fun visit(initializer: StaticStructInitializer) {
        // Check for incorrect pointer prefix on struct instance array initializers
        if(initializer.isPointer) {
            val parent = initializer.parent
            if(parent is ArrayLiteral) {
                val varDecl = parent.parent as? VarDecl
                if(varDecl!=null && varDecl.datatype.sub==BaseDataType.STRUCT_INSTANCE) {
                    errors.err("struct instance array must be initialized with struct values, not pointer initializers: use 'Type : [...]' without '^^' or inferred '[...]' instead of '^^Type : [...]'", initializer.position)
                }
            }
        }
        val args = initializer.args
        if(args.isNotEmpty()) {
            args.forEach {
                if(it is IdentifierReference) {
                    val target = it.targetVarDecl()
                    if(target!=null && target.datatype.isPointer) {
                        errors.err("a pointer variable cannot be used in a static initialization value because its value is only known at runtime (use 0 here, and assign it later manually)", it.position)
                    }
                }
            }
            fun isConstant(expr: Expression): Boolean = when(expr) {
                is NumericLiteral, is AddressOf, is MemorySlabRef, is StringLiteral -> true
                is TypecastExpression -> isConstant(expr.expression)
                is ArrayLiteral -> expr.value.all { isConstant(it) }
                is StaticStructInitializer -> expr.args.all { isConstant(it) }
                is PrefixExpression -> expr.operator == "-" && isConstant(expr.expression)
                else -> false
            }
            if (!args.all { isConstant(it) })
                errors.err("initialization value contains non-constant elements", args[0].position)
            val struct = initializer.structname.targetStructDecl()
            if(struct!=null) {
                val expectedFieldCount = struct.fields.size
                val expectedFlattenedElements = struct.fields.sumOf { it.constSize() ?: 1 }
                val flattenedArgs = args.flattenArgs()
                
                if (args.size != expectedFieldCount) {
                    invalidNumberOfArgsError(errors, initializer.position, args.size, struct.fields.map { it.name }, true)
                } else if (flattenedArgs.size != expectedFlattenedElements) {
                    invalidNumberOfArgsError(errors, initializer.position, flattenedArgs.size, List(expectedFlattenedElements) { "field_value" }, true)
                } else {
                    struct.fields.zip(args).forEachIndexed { index, [field, arg] ->
                        val expectedDt = field.type
                        val argDt = arg.inferType(program)
                        if (argDt isNotAssignableTo expectedDt) {
                            errors.err("value #${index + 1} has incompatible type $argDt for field '${field.name}' (expected $expectedDt)", arg.position)
                        }
                        if (expectedDt.isFloat && arg.constValue(program) == null) {
                            errors.err("value #${index + 1} for float field '${field.name}' must be a constant numeric value, not an address", arg.position)
                        }
                    }
                }
            }
        }

        super.visit(initializer)
    }

}

internal fun checkUnusedReturnValues(call: FunctionCallStatement, target: Statement, errors: IErrorReporter) {
    if (!call.void) {
        // check for unused return values
        if (target is Subroutine && target.returntypes.isNotEmpty()) {
            if (target.returntypes.size == 1)
                errors.info("result value of subroutine call is discarded (use void?)", call.position)
            else
                errors.info("result values of subroutine call are discarded (use void?)", call.position)
        } else if (target is BuiltinFunctionPlaceholder) {
            val rt = builtinFunctionReturnTypes(target.name)
            if (rt.isNotEmpty())
                errors.info("result value of a function call is discarded (use void?)", call.position)
        }
    }
}
