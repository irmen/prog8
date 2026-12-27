package prog8.compiler.astprocessing

import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import com.github.michaelbull.result.mapError
import prog8.ast.FatalAstException
import prog8.ast.Program
import prog8.ast.expressions.*
import prog8.ast.statements.*
import prog8.ast.walk.IAstVisitor
import prog8.code.StMemorySlab
import prog8.code.ast.*
import prog8.code.core.*
import prog8.code.sanitize
import prog8.code.source.ImportFileSystem
import prog8.code.source.SourceCode
import prog8.compiler.builtinFunctionReturnTypes
import java.io.File
import kotlin.io.path.Path
import kotlin.io.path.isRegularFile
import kotlin.math.log2


/**
 *  Convert 'old' compiler-AST into the 'new' simplified AST with baked types.
 */
class SimplifiedAstMaker(private val program: Program, private val errors: IErrorReporter, private val compilationOptions: CompilationOptions) {
    private val slabDefs = mutableMapOf<String, StMemorySlab>()
    private val addrType = compilationOptions.compTarget.pointerType
    fun transform(): PtProgram {
        // Pre-collect all memory slab reservations from the entire program
        val collector = object : IAstVisitor {
            override fun visit(reservation: MemorySlabReservation) {
                if (reservation.slabName !in slabDefs) {
                    slabDefs[reservation.slabName] = StMemorySlab("memory_${reservation.slabName}", reservation.size, reservation.align, null)
                }
            }
        }
        program.modules.forEach { collector.visit(it) }

        val ptProgram = PtProgram(
            program.name,
            program.target
        )

        // note: modules are not represented any longer in this Ast. All blocks have been moved into the top scope.

        // (re)sort the blocks: "main" first, then startup machinery, then all blocks without addresses, then all blocks with addresses (sorted by ascending address)
        val sortedBlocks = program.allBlocks.sortedBy {
            if(it.name=="main") UInt.MIN_VALUE
            else if(it.name=="p8_sys_startup") UInt.MIN_VALUE+1u
            else if(it.address==null) UInt.MIN_VALUE+2u
            else it.address
        }
        for (block in sortedBlocks)
            ptProgram.add(transform(block))

        return ptProgram
    }

    private fun transformStatement(statement: Statement): PtNode {
        return when (statement) {
            is AnonymousScope -> throw FatalAstException("AnonymousScopes should have been flattened")
            is Defer -> transform(statement)
            is ChainedAssignment -> throw FatalAstException("ChainedAssignment should have been flattened")
            is Assignment -> transform(statement)
            is Block -> transform(statement)
            is Alias -> throw FatalAstException("alias should have been removed")
            is Break -> throw FatalAstException("break should have been replaced by Goto")
            is Continue -> throw FatalAstException("continue should have been replaced by Goto")
            is BuiltinFunctionPlaceholder -> throw FatalAstException("BuiltinFunctionPlaceholder should not occur in Ast here")
            is ConditionalBranch -> transform(statement)
            is Directive -> transform(statement)
            is ForLoop -> transform(statement)
            is FunctionCallStatement -> transform(statement)
            is IfElse -> transform(statement)
            is InlineAssembly -> transform(statement)
            is Jump -> transform(statement)
            is Label -> transform(statement)
            is RepeatLoop -> transform(statement)
            is UnrollLoop -> transform(statement)
            is Return -> transform(statement)
            is Subroutine -> {
                if(statement.isAsmSubroutine)
                    transformAsmSub(statement)
                else
                    transformSub(statement)
            }
            is UntilLoop -> throw FatalAstException("until loops must have been converted to jumps")
            is VarDecl -> transform(statement)
            is StructDecl -> transform(statement)
            is When -> transform(statement)
            is Swap -> transform(statement)
            is WhileLoop -> throw FatalAstException("while loops must have been converted to jumps")
            is OnGoto -> throw FatalAstException("ongoto must have been converted to array and separate call/goto")
            is MemorySlabReservation -> transform(statement)
            is StructFieldRef -> throw FatalAstException("should not occur as part of the actual AST")
            is Enumeration -> throw FatalAstException("should have been converted to recular const vardecls")
        }
    }

    private fun transformExpression(expr: Expression): PtExpression {
        return when(expr) {
            is AddressOf -> transform(expr)
            is ArrayIndexedExpression -> transform(expr)
            is ArrayLiteral -> transform(expr)
            is BinaryExpression -> transform(expr)
            is CharLiteral -> throw FatalAstException("char literals should have been converted into bytes")
            is ContainmentCheck -> transform(expr)
            is DirectMemoryRead -> transform(expr)
            is FunctionCallExpression -> transform(expr)
            is IdentifierReference -> transform(expr)
            is NumericLiteral -> transform(expr)
            is PrefixExpression -> transform(expr)
            is RangeExpression -> transform(expr)
            is StringLiteral -> transform(expr)
            is TypecastExpression -> transform(expr)
            is IfExpression -> transform(expr)
            is BranchConditionExpression -> transform(expr)
            is PtrDereference -> transform(expr)
            is StaticStructInitializer -> transform(expr)
            is MemorySlabRef -> transform(expr)
            is ArrayIndexedPtrDereference -> throw FatalAstException("this should have been converted to some other ast nodes")
            is ExpressionTuple -> throw FatalAstException("this should have been converted to some other ast nodes")
        }
    }

    private fun transform(swap: Swap): PtSwap {
        val ptswap = PtSwap(swap.position)
        ptswap.add(transform(swap.t1))
        ptswap.add(transform(swap.t2))
        return ptswap
    }

    private fun transform(deref: PtrDereference): PtPointerDeref {
        val type = deref.inferType(program).getOrElse {
            throw FatalAstException("unknown dt ${deref.position}")
        }

        val targetVar = deref.definingScope.lookup(deref.chain) as? VarDecl
        if(targetVar!=null) {
            val startpointer = PtIdentifier(targetVar.scopedName.joinToString("."), targetVar.datatype, deref.position)
            val result = PtPointerDeref(type, emptyList(), deref.derefLast, deref.position)
            result.add(startpointer)
            return result
        } else {
            for(skip in 1..deref.chain.size) {
                val targetVar = deref.definingScope.lookup(deref.chain.take(skip)) as? VarDecl
                if(targetVar!=null) {
                    val startpointer = PtIdentifier(targetVar.scopedName.joinToString("."), targetVar.datatype, deref.position)
                    val chain = deref.chain.takeLast(deref.chain.size-skip)
                    val result = PtPointerDeref(type, chain, deref.derefLast, deref.position)
                    result.add(startpointer)
                    return result
                }
            }
        }
        throw FatalAstException("cannot find startpointer from ${deref.chain}  ${deref.position}")
    }

    private fun transform(ifExpr: IfExpression): PtIfExpression {
        val type = ifExpr.inferType(program).getOrElse { throw FatalAstException("unknown dt") }
        val ifexpr = PtIfExpression(type, ifExpr.position)
        ifexpr.add(transformExpression(ifExpr.condition))
        ifexpr.add(transformExpression(ifExpr.truevalue))
        ifexpr.add(transformExpression(ifExpr.falsevalue))
        return ifexpr
    }

    private fun transform(branchExpr: BranchConditionExpression): PtBranchCondExpression {
        val type = branchExpr.inferType(program).getOrElse { throw FatalAstException("unknown dt") }
        val bexpr = PtBranchCondExpression(branchExpr.condition, type, branchExpr.position)
        bexpr.add(transformExpression(branchExpr.truevalue))
        bexpr.add(transformExpression(branchExpr.falsevalue))
        return bexpr
    }

    private fun transform(srcDefer: Defer): PtDefer {
        val defer = PtDefer(srcDefer.position)
        srcDefer.scope.statements.forEach {
            defer.add(transformStatement(it))
        }
        return defer
    }

    private fun transform(srcAssign: Assignment): PtNode {
        // Handle augmented assignments with DirectMemoryWrite targets (from indexed pointer dereferences).
        // CodeDesugarer sets the isAugmentedMemoryAssign marker when converting an augmented assignment
        // on an indexed pointer like sprptr[2]^^.y++ to DirectMemoryWrite form.
        if(srcAssign.target.memoryAddress!=null && srcAssign.isAugmentable && srcAssign.isAugmentedMemoryAssign) {
            val address = srcAssign.target.memoryAddress!!.addressExpression
            val srcExpr = srcAssign.value

            // The structure is: DirectMemoryRead(addr) op value  or  value op DirectMemoryRead(addr)
            val [operator: String, augmentedValue: Expression?] = when(srcExpr) {
                is BinaryExpression -> {
                    val leftIsMemRead = srcExpr.left is DirectMemoryRead
                    val rightIsMemRead = srcExpr.right is DirectMemoryRead
                    if(leftIsMemRead || rightIsMemRead) {
                        val oper = if(srcExpr.operator in ComparisonOperators) srcExpr.operator else srcExpr.operator+'='
                        val value = if(leftIsMemRead) srcExpr.right else srcExpr.left
                        Pair(oper, value)
                    } else {
                        Pair("", null)
                    }
                }
                is PrefixExpression -> {
                    // ~@(addr) or -@(addr) etc.
                    Pair(srcExpr.operator, srcExpr.expression)
                }
                else -> Pair("", null)
            }
            if(augmentedValue!=null) {
                val assign = PtAugmentedAssign(operator, srcAssign.position)
                val memByte = PtMemoryByte(srcAssign.position)
                memByte.add(transformExpression(address))
                val target = PtAssignTarget(false, srcAssign.position)
                target.add(memByte)
                assign.add(target)
                assign.add(transformExpression(augmentedValue))
                return assign
            }
        }

        if(srcAssign.isAugmentable) {
            require(srcAssign.target.multi==null)
            val srcExpr = srcAssign.value
            val [operator: String, augmentedValue: Expression?] = when(srcExpr) {
                is BinaryExpression -> {
                    if(srcExpr.left isSameAs srcAssign.target) {
                        val oper = if(srcExpr.operator in ComparisonOperators) srcExpr.operator else srcExpr.operator+'='
                        Pair(oper, srcExpr.right)
                    } else if(srcExpr.right isSameAs srcAssign.target) {
                        val oper = if(srcExpr.operator in ComparisonOperators) srcExpr.operator else srcExpr.operator+'='
                        Pair(oper, srcExpr.left)
                    } else {
                        // either left or right is same as target, other combinations are not supported here
                        Pair("", null)
                    }
                }
                is PrefixExpression -> {
                    require(srcExpr.expression isSameAs srcAssign.target)
                    Pair(srcExpr.operator, srcExpr.expression)
                }
                is TypecastExpression -> {
                    // At this time, there are no special optimized instructions to do an in-place type conversion.
                    // so we simply revert to a regular type converting assignment.
                    // Also, an in-place type cast is very uncommon so probably not worth optimizing anyway.
                    Pair("", null)
                    // the following is what *could* be used here if such instructions *were* available:
//                    if(srcExpr.expression isSameAs srcAssign.target)
//                        Pair("cast", srcExpr.expression)
//                    else {
//                        val subTypeCast = srcExpr.expression as? TypecastExpression
//                        val targetDt = srcAssign.target.inferType(program).getOrElse { DataType.UNDEFINED }
//                        if (subTypeCast!=null && srcExpr.type==targetDt && subTypeCast.expression isSameAs srcAssign.target) {
//                            Pair("cast", subTypeCast)
//                        } else
//                            Pair("", null)
//                    }
                }
                else -> Pair("", null)
            }
            if(augmentedValue!=null) {

                if(srcAssign.target.inferType(program).isPointer) {
                    val expr = srcExpr as BinaryExpression
                    if(expr.operator=="+" || expr.operator=="-") {
                        // pointer arithmetic: add or subract the size of the struct times the argument
                        val leftDt = expr.left.inferType(program).getOrUndef()
                        require(leftDt.isPointer && !expr.right.inferType(program).isPointer)
                        val structSize = leftDt.size(program.target)
                        val constValue = augmentedValue.constValue(program)
                        if(constValue!=null) {
                            val total = constValue.number*structSize
                            if (total == 0.0)
                                return PtNop(srcAssign.position)
                            else {
                                val assign = PtAugmentedAssign(operator, srcAssign.position)
                                assign.add(transform(srcAssign.target))
                                assign.add(PtNumber(BaseDataType.UWORD, total, srcAssign.position))
                                return assign
                            }
                        } else {
                            if(structSize>1) {
                                val offset: PtBinaryExpression
                                if(structSize in powersOfTwoInt) {
                                    // use shift instead of multiply for powers of two
                                    offset = PtBinaryExpression("<<", DataType.UWORD, srcAssign.position)
                                    offset.add(transformExpression(augmentedValue))
                                    offset.add(PtNumber(BaseDataType.UBYTE, log2(structSize.toDouble()), srcAssign.position))
                                } else {
                                    offset = PtBinaryExpression("*", DataType.UWORD, srcAssign.position)
                                    offset.add(transformExpression(augmentedValue))
                                    offset.add(PtNumber(BaseDataType.UWORD, structSize.toDouble(), srcAssign.position))
                                }
                                val assign = PtAugmentedAssign(operator, srcAssign.position)
                                assign.add(transform(srcAssign.target))
                                assign.add(offset)
                                return assign
                            } else {
                                // size = 1, no multiplication needed
                                val assign = PtAugmentedAssign(operator, srcAssign.position)
                                assign.add(transform(srcAssign.target))
                                assign.add(transformExpression(augmentedValue))
                                return assign
                            }
                        }
                    } else
                        throw FatalAstException("unexpected augmented assignment operator on pointer ${expr.operator}")
                }

                val assign = PtAugmentedAssign(operator, srcAssign.position)
                assign.add(transform(srcAssign.target))
                assign.add(transformExpression(augmentedValue))
                return assign
            }
        }

        if(srcAssign.origin == AssignmentOrigin.VARINIT && srcAssign.parent is Block && srcAssign.value.constValue(program)?.number==0.0) {
            val zeropages = srcAssign.target.targetIdentifiers().mapNotNull { it.targetVarDecl()?.zeropage }
            if(zeropages.any {it==ZeropageWish.NOT_IN_ZEROPAGE})
                throw FatalAstException("should not have a redundant block-level variable=0 assignment for a non-ZP variable; it will be zeroed as part of BSS clear")
        }

        val assign = PtAssignment(srcAssign.position, srcAssign.origin==AssignmentOrigin.VARINIT)
        val multi = srcAssign.target.multi
        if(multi==null) {
            assign.add(transform(srcAssign.target))
        } else {
            multi.forEach { target -> assign.add(transform(target)) }
        }
        assign.add(transformExpression(srcAssign.value))
        return assign
    }

    private fun transform(srcTarget: AssignTarget): PtAssignTarget {
        val target = PtAssignTarget(srcTarget.void, srcTarget.position)
        when {
            srcTarget.identifier!=null -> target.add(transform(srcTarget.identifier!!))
            srcTarget.arrayindexed!=null -> target.add(transform(srcTarget.arrayindexed!!))
            srcTarget.memoryAddress!=null -> target.add(transform(srcTarget.memoryAddress!!))
            srcTarget.pointerDereference!=null -> target.add(transform(srcTarget.pointerDereference!!))
            srcTarget.arrayIndexedDereference!=null -> throw FatalAstException("this should have been converted to some other ast nodes ${srcTarget.position}")
            !srcTarget.void -> throw FatalAstException("invalid AssignTarget")
        }
        return target
    }

    private fun transform(identifier: IdentifierReference): PtExpression {
        val [target, types] = identifier.targetNameAndTypes(program)
        val type = if(types.size==1) types[0] else DataType.UNDEFINED
        return PtIdentifier(target, type, identifier.position)
    }

    private fun transform(srcBlock: Block): PtBlock {
        var forceOutput = false
        var veraFxMuls = false
        var noSymbolPrefixing = false
        var ignoreUnused = false
        var amigaChipram = false
        val directives = srcBlock.statements.filterIsInstance<Directive>()
        for (directive in directives.filter { it.directive == "%option" }) {
            for (arg in directive.args) {
                when (arg.string) {
                    "no_symbol_prefixing" -> noSymbolPrefixing = true
                    "ignore_unused" -> ignoreUnused = true
                    "force_output" -> forceOutput = true
                    "merge" -> { /* ignore this one */ }
                    "private_symbols" -> { /* handled before simplification */ }
                    "verafxmuls" -> veraFxMuls = true
                    "amiga_chipram" -> amigaChipram = true
                    else -> throw FatalAstException("weird directive option: ${arg.string}")
                }
            }
        }


        val firstStmt = srcBlock.statements.firstOrNull()
        val firstIsLabel = firstStmt is Label
        val [vardecls, statements] = srcBlock.statements.partition { it is VarDecl || it is MemorySlabReservation }
        val src = srcBlock.definingModule.source
        val block = PtBlock(srcBlock.name, srcBlock.isInLibrary, src,
            PtBlock.Options(srcBlock.address, forceOutput, noSymbolPrefixing, veraFxMuls, ignoreUnused, amigaChipram),
            srcBlock.position)

        for(directive in directives.filter { it.directive == "%jmptable" }) {
            val table = PtJmpTable(directive.position)
            directive.args.forEach {
                val name = it.name       // invalid entries are already rejected by the AstChecker
                if(name!=null) {
                    val target = directive.definingScope.lookup(name.split('.')) as? Subroutine
                    if(target!=null)
                        table.add(PtIdentifier(target.scopedName.joinToString("."), DataType.UNDEFINED, it.position))
                }
            }
            block.add(table)
        }

        if (firstIsLabel) {
            // Keep the first label at the top, where the source put it
            block.add(transformStatement(firstStmt))
        }
        makeScopeVarsDecls(vardecls).forEach { block.add(it) }
        for (stmt in statements) {
            if (firstIsLabel && stmt === firstStmt) continue
            block.add(transformStatement(stmt))
        }
        recombineMemorySlabAssignments(block)
        return block
    }

    private fun makeScopeVarsDecls(vardecls: Iterable<Statement>): Iterable<PtNode> {
        val decls = mutableListOf<PtNode>()
        vardecls.forEach {
            decls.add(transformStatement(it))
        }
        return decls
    }

    private fun recombineMemorySlabAssignments(container: PtNode) {
        val children = container.children
        var i = 0
        while (i < children.size) {
            val varNode = children[i] as? PtVariable ?: run { i++; continue }
            if (varNode.value != null) { i++; continue }
            val assignNode = children.getOrNull(i + 1) as? PtAssignment ?: run { i++; continue }
            if (!assignNode.isVarInitializer) { i++; continue }
            val target = assignNode.children.getOrNull(0) as? PtAssignTarget
            val targetIdent = target?.children?.getOrNull(0) as? PtIdentifier
            if (targetIdent == null || targetIdent.name != varNode.name) { i++; continue }
            val value = assignNode.children.getOrNull(1) as? PtConstant
            if (value?.memorySlab == null) { i++; continue }
            val constant = PtConstant(varNode.name, varNode.type, null, value.memorySlab, varNode.position)
            container.removeChildAt(i)
            container.removeChildAt(i)
            container.add(i, constant)
        }
    }

    private fun transform(srcBranch: ConditionalBranch): PtConditionalBranch {
        val branch = PtConditionalBranch(srcBranch.condition, srcBranch.position)
        val trueScope = PtNodeGroup()
        val falseScope = PtNodeGroup()
        for (stmt in srcBranch.truepart.statements)
            trueScope.add(transformStatement(stmt))
        for (stmt in srcBranch.elsepart.statements)
            falseScope.add(transformStatement(stmt))
        branch.add(trueScope)
        branch.add(falseScope)
        return branch
    }

    private fun transform(directive: Directive): PtNode {
        return when(directive.directive) {
            "%breakpoint" -> PtBreakpoint(directive.position)
            "%align" -> {
                val align = directive.args[0].int!!
                if(align !in 2u..65536u)
                    errors.err("invalid alignment size", directive.position)
                PtAlign(align, directive.position)
            }
            "%asmbinary" -> {
                val filename = directive.args[0].string!!
                val offset: UInt? = if(directive.args.size>=2) directive.args[1].int!! else null
                val length: UInt? = if(directive.args.size>=3) directive.args[2].int!! else null
                val abspath = if(File(filename).isFile) {
                    Path(filename).sanitize()
                } else {
                    val sourcePath = Path(directive.definingModule.source.origin)
                    sourcePath.resolveSibling(filename).sanitize()
                }
                if(abspath.toFile().isFile)
                    PtIncludeBinary(abspath, offset, length, directive.position)
                else
                    throw FatalAstException("included file doesn't exist")
            }
            "%asminclude" -> {
                val result = loadAsmIncludeFile(directive.args[0].string!!, directive.definingModule.source)
                val assembly = result.getOrElse { throw it }
                PtInlineAssembly(assembly.trimEnd().trimStart('\r', '\n'), false, directive.position)
            }
            else -> {
                // other directives don't output any code (but could end up in option flags somewhere else)
                PtNop(directive.position)
            }
        }
    }

    private fun transform(srcFor: ForLoop): PtForLoop {
        val forloop = PtForLoop(srcFor.position)
        forloop.add(transform(srcFor.loopVar))
        forloop.add(transformExpression(srcFor.iterable))
        val statements = PtNodeGroup()
        for (stmt in srcFor.body.statements)
            statements.add(transformStatement(stmt))
        forloop.add(statements)
        return forloop
    }

    private fun transform(srcCall: FunctionCallStatement): PtNode {
        val singleName = srcCall.target.nameInSource.singleOrNull()
        if(singleName!=null && singleName in BuiltinFunctions) {
            // it is a builtin function. Create a special Ast node for that.
            val types = builtinFunctionReturnTypes(singleName).map { it.getOrUndef() }.toTypedArray()
            val noSideFx = BuiltinFunctions.getValue(singleName).pure
            val call = PtFunctionCall(singleName, true, noSideFx, types, srcCall.position)
            for (arg in srcCall.args)
                call.add(transformExpression(arg))
            return call
        }

        // regular function call, and because it's a statement, it's void
        val [target, _] = srcCall.target.targetNameAndTypes(program)
        val call = PtFunctionCall(target, false, false, emptyArray(), srcCall.position)
        for (arg in srcCall.args)
            call.add(transformExpression(arg))
        return call
    }

    private fun transform(srcCall: FunctionCallExpression): PtExpression {
        val singleName = srcCall.target.nameInSource.singleOrNull()
        if(singleName!=null) {
            val builtinFunc = BuiltinFunctions[singleName]
            if (builtinFunc != null) {
                // it's a builtin function. Create special node type for this.
                val noSideFx = builtinFunc.pure
                val types = builtinFunctionReturnTypes(singleName).map { it.getOrUndef() }.toTypedArray()
                val call = PtFunctionCall(singleName, true, noSideFx, types, srcCall.position)
                for (arg in srcCall.args)
                    call.add(transformExpression(arg))
                return call
            }
        }

        val [target, returntypes] = srcCall.target.targetNameAndTypes(program)
        val call = PtFunctionCall(target, false, false, returntypes, srcCall.position)
        for (arg in srcCall.args)
            call.add(transformExpression(arg))
        return call
    }

    private fun transform(initializer: StaticStructInitializer): PtFunctionCall {
        val targetStruct = initializer.structname.targetStructDecl()!!
        val call = PtFunctionCall("prog8_lib_structalloc", true, true, arrayOf(DataType.pointer(targetStruct)), initializer.position)

        val flattenedArgs = initializer.args.flattenArgs()
        val expectedTotalElements = targetStruct.fields.sumOf { it.constSize() ?: 1 }
        if (flattenedArgs.isNotEmpty() && flattenedArgs.size != expectedTotalElements) {
            errors.err("invalid number of field values: expected $expectedTotalElements flattened elements for struct '${targetStruct.name}' but got ${flattenedArgs.size}", initializer.position)
        }
        
        for (arg in flattenedArgs)
            call.add(transformExpression(arg))
        return call
    }

    private fun transform(srcIf: IfElse): PtNode {

        fun codeForStatusflag(fcall: FunctionCallExpression, flag: Statusflag, equalToZero: Boolean): PtNodeGroup {
            // if the condition is a call to something that returns a boolean in a status register (C, Z, V, N),
            // a smarter branch is possible using a conditional branch node.
            val [branchTrue, branchFalse] = if(equalToZero) {
                when (flag) {
                    Statusflag.Pc -> BranchCondition.CC to BranchCondition.CS
                    Statusflag.Pz -> BranchCondition.NZ to BranchCondition.Z
                    Statusflag.Pv -> BranchCondition.VC to BranchCondition.VS
                    Statusflag.Pn -> BranchCondition.POS to BranchCondition.NEG
                }
            } else {
                when (flag) {
                    Statusflag.Pc -> BranchCondition.CS to BranchCondition.CC
                    Statusflag.Pz -> BranchCondition.Z to BranchCondition.NZ
                    Statusflag.Pv -> BranchCondition.VS to BranchCondition.VC
                    Statusflag.Pn -> BranchCondition.NEG to BranchCondition.POS
                }
            }
            val jump = srcIf.truepart.statements.firstOrNull() as? Jump
            if (jump!=null) {
                // only a jump, use a conditional branch to the jump target.
                val nodes = PtNodeGroup()
                nodes.add(transformExpression(fcall))
                val branch = PtConditionalBranch(branchTrue, srcIf.position)
                val ifScope = PtNodeGroup()
                ifScope.add(transform(jump))
                val elseScope = PtNodeGroup()
                if(srcIf.elsepart.isNotEmpty())
                    throw FatalAstException("if-else with only a goto should no longer have statements in the else part")
                branch.add(ifScope)
                branch.add(elseScope)
                nodes.add(branch)
                return nodes
            } else {
                // skip over the true part if the condition is false
                val nodes = PtNodeGroup()
                nodes.add(transformExpression(fcall))
                val branch = PtConditionalBranch(branchFalse, srcIf.position)
                val ifScope = PtNodeGroup()
                val elseLabel = program.makeLabel("celse")
                val endLabel = program.makeLabel("cend")
                val scopedElseLabel = (srcIf.definingScope.scopedName + elseLabel).joinToString(".")
                val scopedEndLabel = (srcIf.definingScope.scopedName + endLabel).joinToString(".")
                val elseLbl = PtIdentifier(scopedElseLabel, DataType.UNDEFINED, srcIf.position)
                val endLbl = PtIdentifier(scopedEndLabel, DataType.UNDEFINED, srcIf.position)
                ifScope.add(PtJump(srcIf.position).also { it.add(elseLbl) })
                val elseScope = PtNodeGroup()
                branch.add(ifScope)
                branch.add(elseScope)
                nodes.add(branch)
                for (stmt in srcIf.truepart.statements)
                    nodes.add(transformStatement(stmt))
                if(srcIf.elsepart.isNotEmpty())
                    nodes.add(PtJump(srcIf.position).also { it.add(endLbl) })
                nodes.add(PtLabel(elseLabel, srcIf.position))
                if(srcIf.elsepart.isNotEmpty()) {
                    for (stmt in srcIf.elsepart.statements)
                        nodes.add(transformStatement(stmt))
                }
                if(srcIf.elsepart.isNotEmpty())
                    nodes.add(PtLabel(endLabel, srcIf.position))
                return nodes
            }
        }

        // if something_returning_Pc()   ->  if_cc
        val binexpr = srcIf.condition as? BinaryExpression
        if(binexpr!=null && binexpr.right.constValue(program)?.number==0.0) {
            if(binexpr.operator=="==" || binexpr.operator=="!=") {
                val fcall = binexpr.left as? FunctionCallExpression
                if(fcall!=null) {
                    val returnRegs = fcall.target.targetSubroutine()?.asmReturnvaluesRegisters
                    if(returnRegs!=null && returnRegs.size==1 && returnRegs[0].statusflag!=null) {
                        return codeForStatusflag(fcall, returnRegs[0].statusflag!!, binexpr.operator == "==")
                    }
                }
            }
        } else {
            val fcall = srcIf.condition as? FunctionCallExpression
            if (fcall != null) {
                val returnRegs = fcall.target.targetSubroutine()?.asmReturnvaluesRegisters
                if(returnRegs!=null && returnRegs.size==1 && returnRegs[0].statusflag!=null) {
                    return codeForStatusflag(fcall, returnRegs[0].statusflag!!, false)
                }
            }

            val prefix = srcIf.condition as? PrefixExpression
            if(prefix!=null && prefix.operator=="not") {
                val prefixedFcall = prefix.expression as? FunctionCallExpression
                if (prefixedFcall != null) {
                    val returnRegs = prefixedFcall.target.targetSubroutine()?.asmReturnvaluesRegisters
                    if (returnRegs != null && returnRegs.size == 1 && returnRegs[0].statusflag != null) {
                        return codeForStatusflag(prefixedFcall, returnRegs[0].statusflag!!, true)
                    }
                }
            }
        }

        val ifelse = PtIfElse(srcIf.position)
        ifelse.add(transformExpression(srcIf.condition))
        val ifScope = PtNodeGroup()
        val elseScope = PtNodeGroup()
        for (stmt in srcIf.truepart.statements)
            ifScope.add(transformStatement(stmt))
        for (stmt in srcIf.elsepart.statements)
            elseScope.add(transformStatement(stmt))
        ifelse.add(ifScope)
        ifelse.add(elseScope)
        return ifelse
    }

    private fun transform(srcNode: InlineAssembly): PtInlineAssembly {
        val assembly = srcNode.assembly.trimEnd().trimStart('\r', '\n')
        return PtInlineAssembly(assembly, srcNode.isIR, srcNode.position)
    }

    private fun transform(srcJump: Jump): PtJump {
        val target = transformExpression(srcJump.target)
        return PtJump(srcJump.position).also { it.add(target) }
    }

    private fun transform(label: Label): PtLabel =
        PtLabel(label.name, label.position)

    private fun transform(srcRepeat: RepeatLoop): PtRepeatLoop {
        if(srcRepeat.iterations==null)
            throw FatalAstException("repeat-forever loop should have been replaced with label+jump")
        val repeat = PtRepeatLoop(srcRepeat.position)
        repeat.add(transformExpression(srcRepeat.iterations!!))
        val scope = PtNodeGroup()
        for (statement in srcRepeat.body.statements) {
            scope.add(transformStatement(statement))
        }
        repeat.add(scope)
        return repeat
    }

    private fun transform(srcUnroll: UnrollLoop): PtNodeGroup {
        val result = PtNodeGroup()
        repeat(srcUnroll.iterations.constValue(program)!!.number.toInt()) {
            srcUnroll.body.statements.forEach {
                result.add(transformStatement(it))
            }
        }
        return result
    }

    private fun transform(srcNode: Return): PtReturn {
        val ret = PtReturn(srcNode.position)
        srcNode.values.forEach { ret.add(transformExpression(it)) }
        return ret
    }

    private fun transformAsmSub(srcSub: Subroutine): PtAsmSub {
        val params = srcSub.asmParameterRegisters.zip(srcSub.parameters.map { PtSubroutineParameter(it.name, it.type, it.registerOrPair, it.position) })
        val varbank = if(srcSub.asmAddress?.varbank==null) null else transform(srcSub.asmAddress!!.varbank!!) as PtIdentifier
        val asmAddr = if(srcSub.asmAddress==null) null else {
            val constAddr = srcSub.asmAddress!!.address.constValue(program)
                ?: throw FatalAstException("extsub address should be a constant")
            if(constAddr.number<0) {
                require(compilationOptions.compTarget.name.contains("amiga")) { "extsub address should be positive" }
            }
            PtAsmSub.Address(srcSub.asmAddress!!.constbank, varbank, constAddr.number.toInt().toUInt())
        }
        val sub = PtAsmSub(srcSub.name,
            asmAddr,
            srcSub.asmClobbers,
            srcSub.asmClobbersDeclared,
            params,
            srcSub.asmReturnvaluesRegisters.zip(srcSub.returntypes),
            srcSub.inline,
            srcSub.position)
        sub.parameters.forEach { it.second.parent=sub }
        if(varbank!=null)
            asmAddr?.varbank?.parent = sub

        if(srcSub.asmAddress==null) {
            // regular asmsub: keep %asm, %asmbinary and %asminclude children in source order.
            // consecutive %asm blocks of the same kind are still combined into one node.
            for (stmt in srcSub.statements) {
                val node: PtNode = when(stmt) {
                    is InlineAssembly -> transform(stmt)
                    is Directive -> {
                        require(stmt.directive=="%asmbinary" || stmt.directive=="%asminclude") { "unexpected directive ${stmt.directive} in asmsub at ${stmt.position}" }
                        transform(stmt)
                    }
                    else -> throw FatalAstException("asmsub can only contain inline assembly (%asm), binary blobs (%asmbinary) and assembly includes (%asminclude)")
                }
                val last = sub.children.lastOrNull()
                if(node is PtInlineAssembly && last is PtInlineAssembly && last.isIR==node.isIR) {
                    val merged = (last.assembly.trimEnd() + "\n" + node.assembly).trimEnd().trimStart('\r', '\n')
                    sub.setChild(sub.children.size-1, PtInlineAssembly(merged, node.isIR, last.position))
                } else {
                    sub.add(node)
                }
            }

            if(sub.children.isEmpty())
                sub.add(PtInlineAssembly("", true, srcSub.position))
        }

        return sub
    }

    private fun transformSub(srcSub: Subroutine): PtSub {
        val [vardecls, statements] = srcSub.statements.partition { it is VarDecl || it is MemorySlabReservation }
        // if a sub returns 'str', replace with uword/long.  Simplified AST and I.R. don't contain 'str' datatype anymore.
        val returnTypes = srcSub.returntypes.map {
            if(it.isString) addrType else it
        }
        // do not bother about the 'inline' hint of the source subroutine.
        val sub = PtSub(srcSub.name,srcSub.position)
        sub.noframe = srcSub.statements
            .filterIsInstance<Directive>()
            .filter { it.directive == "%option" }
            .flatMap { it.args }
            .any { it.string == "noframe" }
        val signature = PtSubSignature( returnTypes, srcSub.position)
        srcSub.parameters.forEach { signature.add(PtSubroutineParameter(it.name, it.type, it.registerOrPair, it.position)) }
        sub.add(signature)

        // move nested subroutines to the end and insert a return before them to prevent 6502 fall-through
        val [regular, nestedSubs] = statements.partition { it !is Subroutine }
        makeScopeVarsDecls(vardecls).forEach { sub.add(it) }
        for (stmt in regular)
            sub.add(transformStatement(stmt))
        if (nestedSubs.isNotEmpty() && !srcSub.isAsmSubroutine && compilationOptions.compTarget.cpu.is6502) {
            val lastRegular = sub.children.lastOrNull()
            if (lastRegular !is PtReturn && lastRegular !is PtJump)
                sub.add(PtInlineAssembly("  brk   ; fallthrough guard, should never be reached", false, srcSub.position))
        }
        for (subroutine in nestedSubs)
            sub.add(transformStatement(subroutine))

        recombineMemorySlabAssignments(sub)
        return sub
    }

    private fun transform(srcVar: VarDecl): PtNode {
        when(srcVar.type) {
            VarDeclType.VAR -> {
                val value = if(srcVar.value!=null) transformExpression(srcVar.value!!) else null
                if(srcVar.dirty && value!=null)
                    throw FatalAstException("dirty with initializer value $srcVar")
//                if(value==null && !srcVar.dirty)
//                    throw FatalAstException("no init value but not marked dirty $srcVar")
                return PtVariable(
                    srcVar.name,
                    srcVar.datatype,
                    srcVar.datatype.isSplitWordArray(compilationOptions.compTarget),
                    srcVar.zeropage,
                    srcVar.alignment,
                    srcVar.dirty,
                    value,
                    srcVar.arraysize?.constIndex()?.toUInt(),
                    srcVar.position,
                    srcVar.sharedWithAsm
                )
            }
            VarDeclType.CONST -> {
                val cv = srcVar.value?.constValue(program)
                if (cv != null) {
                    return PtConstant(srcVar.name, srcVar.datatype, cv.number, null, srcVar.position)
                }
                when (val constVal = srcVar.value) {
                    is NumericLiteral -> {
                        return PtConstant(srcVar.name, srcVar.datatype, constVal.number, null, srcVar.position)
                    }
                    is AddressOf -> {
                        val numericValue = constVal.constValue(program)?.number
                        if(numericValue!=null) {
                            return PtConstant(srcVar.name, srcVar.datatype, numericValue, null, srcVar.position)
                        }
                        throw FatalAstException("const pointer address could not be computed at ${srcVar.position}")
                    }
                    is MemorySlabRef -> {
                        val slab = slabDefs[constVal.slabName] ?: throw FatalAstException("referenced memory slab '${constVal.slabName}' not defined at ${constVal.position}")
                        return PtConstant(srcVar.name, addrType, null, slab, srcVar.position)
                    }
                    else ->
                        throw FatalAstException("const value must be a number, address-of, or memory reference, not $constVal at ${srcVar.position}")
                }
            }
            VarDeclType.MEMORY -> return PtMemMapped(srcVar.name, srcVar.datatype, (srcVar.value as NumericLiteral).number.toUInt(), srcVar.arraysize?.constIndex()?.toUInt(), srcVar.position)
        }
    }

    private fun transform(struct: StructDecl): PtStructDecl {
        return PtStructDecl(struct.name, struct.fields.map {
            val size = it.constSize()
            if(it.isArray && size==null)
                errors.err("array length must be known at compile-time", it.arraySize?.position ?: struct.position)
            PtStructField(it.type, it.name, size)
        }, struct.position, struct.isUnion)
    }

    private fun transform(srcWhen: When): PtWhen {
        val w = PtWhen(srcWhen.position)
        w.add(transformExpression(srcWhen.condition))
        val choices = PtNodeGroup()
        for (choice in srcWhen.choices)
            choices.add(transform(choice))
        w.add(choices)
        return w
    }

    private fun transform(srcChoice: WhenChoice): PtWhenChoice {
        val choice = PtWhenChoice(srcChoice.values==null, srcChoice.position)
        val values = PtNodeGroup()
        val statements = PtNodeGroup()
        if(!choice.isElse) {
            for (value in srcChoice.values!!)
                values.add(transformExpression(value))
        }
        for (stmt in srcChoice.statements.statements)
            statements.add(transformStatement(stmt))
        choice.add(values)
        choice.add(statements)
        return choice
    }

    private fun transform(src: AddressOf): PtExpression {
        var inferredType = src.inferType(program).getOrUndef()
        if(inferredType.base == BaseDataType.UWORD)
            inferredType = addrType
        if (src.dereference != null && src.arrayIndex != null) {
            // &ptr^^.field[index] cannot be represented as a single address-of node
            // (PtAddressOf has no place for a deref base plus an index), so rewrite it
            // into the equivalent &ptr^^.field + index*elementSize, which every
            // code generator already handles as plain pointer arithmetic.
            val derefType = src.dereference!!.inferType(program).getOrUndef()
            val baseType = derefType.typeForUntypedAddressOf(src.msb, program.target)
            val base = PtAddressOf(baseType, src.typed, src.position, src.msb)
            base.add(transformExpression(src.dereference!!))
            val index: PtExpression = transformExpression(src.arrayIndex!!.indexExpr)
            val split = derefType.base == BaseDataType.ARRAY_SPLITW ||
                (derefType.isPointerArray && program.target.memorySize(BaseDataType.POINTER) <= 2)
            val eltSize = if (src.msb || split) 1 else (derefType.subType?.memsize(program.target) ?: 1)
            val scaledIndex = if (eltSize == 1) index
                else PtBinaryExpression("*", DataType.UWORD, src.position).also {
                    it.add(PtTypeCast(DataType.UWORD, false, src.position).also { cast -> cast.add(index) })
                    it.add(PtNumber(BaseDataType.UWORD, eltSize.toDouble(), src.position))
                }
            val sum = PtBinaryExpression("+", baseType, src.position)
            sum.add(base)
            sum.add(scaledIndex)
            return sum
        }
        val addr = PtAddressOf(inferredType, src.typed, src.position, src.msb)
        if(src.identifier!=null)
            addr.add(transform(src.identifier!!))
        if (src.arrayIndex != null)
            addr.add(transformExpression(src.arrayIndex!!.indexExpr))
        if (src.dereference!=null)
            addr.add(transformExpression(src.dereference!!))
        return addr
    }

    private fun transform(srcArr: ArrayIndexedExpression): PtArrayIndexer {
        if(srcArr.plainarrayvar!=null) {
            val dt = srcArr.plainarrayvar!!.inferType(program)
            if (!dt.isArray && !dt.isString && !dt.isPointer)
                throw FatalAstException("array indexing can only be used on array, string or pointer variables ${srcArr.position}")
            val eltType = srcArr.inferType(program).getOrElse { throw FatalAstException("unknown dt") }
            val arrayvar = transform(srcArr.plainarrayvar!!)
            val array = PtArrayIndexer(eltType, arrayvar.type.isSplitWordArray(compilationOptions.compTarget), srcArr.position)
            array.add(arrayvar)
            array.add(transformExpression(srcArr.indexer.indexExpr))
            return array
        }
        if(srcArr.pointerderef!=null) {
            val dt = srcArr.pointerderef!!.inferType(program)
            if(dt.isUnsignedWord || (compilationOptions.compTarget.POINTER_MEM_SIZE > 2u && dt.isLong)) {
                val arrayVar = transform(srcArr.pointerderef!!)
                val array = PtArrayIndexer(DataType.UBYTE, arrayVar.type.isSplitWordArray(compilationOptions.compTarget), srcArr.position)
                array.add(arrayVar)
                array.add(transformExpression(srcArr.indexer.indexExpr))
                return array
            } else if(dt.isPointer) {
                val eltType = dt.getOrUndef().dereference()
                val arrayVar = transform(srcArr.pointerderef!!)
                val array = PtArrayIndexer(eltType, arrayVar.type.isSplitWordArray(compilationOptions.compTarget), srcArr.position)
                array.add(arrayVar)
                array.add(transformExpression(srcArr.indexer.indexExpr))
                return array
            } else if(dt.isArray) {
                val eltType = dt.getOrUndef().elementType()
                val arrayVar = transform(srcArr.pointerderef!!)
                val array = PtArrayIndexer(eltType, arrayVar.type.isSplitWordArray(compilationOptions.compTarget), srcArr.position)
                array.add(arrayVar)
                array.add(transformExpression(srcArr.indexer.indexExpr))
                return array
            } else
                TODO("transform pointer index $dt  ${srcArr.position}")
        }
        throw FatalAstException("expected plain array variable or pointer dereference")
    }

    private fun transform(srcArr: ArrayLiteral): PtArray {
        val arr = PtArray(srcArr.inferType(program).getOrElse { throw FatalAstException("array must know its type") }, srcArr.position)
        for (elt in srcArr.value) {
            val child = transformExpression(elt)
            require(child is PtAddressOf || child is PtBool || child is PtNumber ||
                    child is PtConstant ||
                    (child is PtFunctionCall && child.builtin && child.name=="prog8_lib_structalloc")) {"array element invalid type $child" }
            arr.add(child)
        }
        return arr
    }

    private fun transform(reservation: MemorySlabReservation): PtNode {
        val slab = StMemorySlab("memory_${reservation.slabName}", reservation.size, reservation.align, null)
        slabDefs[reservation.slabName] = slab
        return PtMemorySlabReservation(reservation.slabName, reservation.size, reservation.align, reservation.position)
    }

    private fun transform(ref: MemorySlabRef): PtConstant {
        val slab = slabDefs[ref.slabName] ?: throw FatalAstException("referenced memory slab '${ref.slabName}' not defined at ${ref.position}")
        return PtConstant(ref.slabName, addrType, null, slab, ref.position)
    }

    private fun transform(srcExpr: BinaryExpression): PtExpression {
        val type = srcExpr.inferType(program).getOrElse {
            throw FatalAstException("unknown dt $srcExpr")
        }
        if(srcExpr.operator==".") {
            when (srcExpr.right) {
                is IdentifierReference -> {
                    val arrayIndexer = srcExpr.left as? ArrayIndexedExpression
                    val valueName = srcExpr.right as? IdentifierReference
                    if (arrayIndexer == null) {
                        TODO("unexpected deref expression ${srcExpr.position}")
                    } else if(valueName?.nameInSource?.size!=1) {
                        TODO("unexpected deref expression ${srcExpr.position}")
                    } else {
                        // the expression is: a.b.c[i] . value
                        val result = PtBinaryExpression(".", type, srcExpr.position)
                        result.add(transformExpression(arrayIndexer))
                        result.add(PtIdentifier(valueName.nameInSource[0], type, srcExpr.position))
                        return result
                    }
                }

                is ArrayIndexedExpression -> {
                    errors.err("at the moment it is not possible to chain array syntax on pointers like  ...p1[x].p2[y]... use separate expressions for the time being", srcExpr.right.position)  // TODO add support for chained array syntax on pointers (rewrite ast?)
                    return PtIdentifier("<dummy>", DataType.UNDEFINED, Position.DUMMY)
                }

                else -> throw FatalAstException("unknown deref at ${srcExpr.position}")
            }
        } else {
            val leftIsPtr = srcExpr.left.inferType(program).isPointer
            val rightIsPtr = srcExpr.right.inferType(program).isPointer
            if(leftIsPtr || rightIsPtr) {
                if (srcExpr.operator == "+" || srcExpr.operator == "-") return transformWithPointerArithmetic(srcExpr)
                else if (srcExpr.operator in ComparisonOperators) return transformWithPointerComparison(srcExpr)
            } else if(srcExpr.left.inferType(program).isPointer) {
                return when (srcExpr.operator) {
                    "-" -> transformWithPointerArithmetic(srcExpr)      // '+' is handled above
                    in ComparisonOperators -> transformWithPointerComparison(srcExpr)
                    else -> throw FatalAstException("unsupported operator on pointer: ${srcExpr.operator} at ${srcExpr.position}")
                }
            }
            val expr = PtBinaryExpression(srcExpr.operator, type, srcExpr.position)
            expr.add(transformExpression(srcExpr.left))
            expr.add(transformExpression(srcExpr.right))
            return expr
        }
    }

    private fun transformWithPointerComparison(expr: BinaryExpression): PtBinaryExpression {
        val leftDt = expr.left.inferType(program)
        val rightDt = expr.right.inferType(program)
        require(leftDt.isPointer || leftDt.isWords)
        require(rightDt.isPointer || rightDt.isWords)
        val comparison = PtBinaryExpression(expr.operator, DataType.BOOL, expr.position)
        comparison.add(transformExpression(expr.left))
        comparison.add(transformExpression(expr.right))
        return comparison
    }

    private fun transformWithPointerArithmetic(expr: BinaryExpression): PtExpression {
        
        val operator = expr.operator
        require(operator=="+" || operator=="-")
        // below where '+' is used, you can substitute '-'.
        // pointer arithmetic:  ptr + value
        val leftDt = expr.left.inferType(program).getOrUndef()
        val rightDt = expr.right.inferType(program).getOrUndef()
        val offsType = addrType.base   // use the target-appropriate offset type (UWORD on 6502, LONG on m68k)

        if(leftDt.isPointer && !rightDt.isPointer) {
            val structSize = leftDt.size(program.target)
            val constValue = expr.right.constValue(program)
            if(constValue!=null) {
                // ptr + constvalue * structsize
                val total = constValue.number*structSize
                if (total == 0.0)
                    return transformExpression(expr.left)
                else {
                    val plusorminus = PtBinaryExpression(operator, leftDt, expr.position)
                    plusorminus.add(transformExpression(expr.left))
                    plusorminus.add(PtNumber(offsType, total, expr.position))
                    return plusorminus
                }
            } else {
                if(structSize==1) {
                    // ptr +/- right, just keep it as it is
                    val plus = PtBinaryExpression(operator, leftDt, expr.position)
                    plus.add(transformExpression(expr.left))
                    plus.add(transformExpression(expr.right))
                    return plus
                } else {
                    // ptr +/- right * structSize
                    val offset: PtExpression
                    if(structSize in powersOfTwoInt) {
                        // don't multiply simply shift
                        offset = PtBinaryExpression("<<", addrType, expr.position)
                        offset.add(transformExpression(expr.right))
                        offset.add(PtNumber(BaseDataType.UBYTE, log2(structSize.toDouble()), expr.position))
                    }
                    else {
                        offset = PtBinaryExpression("*", addrType, expr.position)
                        offset.add(transformExpression(expr.right))
                        offset.add(PtNumber(offsType, structSize.toDouble(), expr.position))
                    }
                    val plusorminus = PtBinaryExpression(operator, leftDt, expr.position)
                    plusorminus.add(transformExpression(expr.left))
                    plusorminus.add(offset)
                    return plusorminus
                }
            }
        } else if(!leftDt.isPointer && rightDt.isPointer) {
            val structSize = rightDt.size(program.target)
            val constValue = expr.left.constValue(program)
            if(constValue!=null) {
                // ptr + constvalue * structsize
                val total = constValue.number*structSize
                if (total == 0.0)
                    return transformExpression(expr.right)
                else {
                    val plusorminus = PtBinaryExpression(operator, rightDt, expr.position)
                    plusorminus.add(transformExpression(expr.right))
                    plusorminus.add(PtNumber(offsType, total, expr.position))
                    return plusorminus
                }
            } else {
                if(structSize==1) {
                    // ptr +/- left, just keep it as it is
                    val plus = PtBinaryExpression(operator, rightDt, expr.position)
                    plus.add(transformExpression(expr.left))
                    plus.add(transformExpression(expr.right))
                    return plus
                } else {
                    // ptr +/- left  * structSize
                    val offset: PtExpression
                    if(structSize in powersOfTwoInt) {
                        // don't multiply simply shift
                        offset = PtBinaryExpression("<<", addrType, expr.position)
                        offset.add(transformExpression(expr.left))
                        offset.add(PtNumber(BaseDataType.UBYTE, log2(structSize.toDouble()), expr.position))
                    }
                    else {
                        offset = PtBinaryExpression("*", addrType, expr.position)
                        offset.add(transformExpression(expr.left))
                        offset.add(PtNumber(offsType, structSize.toDouble(), expr.position))
                    }
                    val plusorminus = PtBinaryExpression(operator, rightDt, expr.position)
                    plusorminus.add(offset)
                    plusorminus.add(transformExpression(expr.right))
                    return plusorminus
                }
            }
        } else if(leftDt.isPointer && rightDt.isPointer) {
            // ptrA - ptrB : the number of elements of the pointed-to type between the two pointers (C-style)
            if(operator != "-") {
                errors.err("unsupported pointer arithmetic at ${expr.position}", expr.position)
                return PtNumber(offsType, 0.0, expr.position)
            }
            val structSize = leftDt.size(program.target)
            val difference = PtBinaryExpression("-", addrType, expr.position)
            val addrLeft = PtTypeCast(addrType, true, expr.left.position)
            addrLeft.add(transformExpression(expr.left))
            val addrRight = PtTypeCast(addrType, true, expr.right.position)
            addrRight.add(transformExpression(expr.right))
            difference.add(addrLeft)
            difference.add(addrRight)
            return if(structSize == 1)
                difference
            else {
                // Scale the byte difference down in a *signed* type so a negative distance
                // uses arithmetic shift / signed division; cast back to the address type afterwards.
                // NB: the 6502 backend only supports pointer casts to the (unsigned) address type,
                // so first cast to the address type and then reinterpret as signed.
                val signedDiffType = if(addrType.base == BaseDataType.UWORD) DataType.WORD else addrType
                fun signedAddrOf(expr: Expression, position: Position): PtExpression {
                    val transformed = transformExpression(expr)
                    val toAddr = PtTypeCast(addrType, true, position)
                    toAddr.add(transformed)
                    if(signedDiffType == addrType)
                        return toAddr
                    val toSigned = PtTypeCast(signedDiffType, true, position)
                    toSigned.add(toAddr)
                    return toSigned
                }
                val signedDifference = PtBinaryExpression("-", signedDiffType, expr.position)
                signedDifference.add(signedAddrOf(expr.left, expr.left.position))
                signedDifference.add(signedAddrOf(expr.right, expr.right.position))
                val scaled: PtExpression = if(structSize in powersOfTwoInt) {
                    val shift = PtBinaryExpression(">>", signedDiffType, expr.position)
                    shift.add(signedDifference)
                    shift.add(PtNumber(BaseDataType.UBYTE, log2(structSize.toDouble()), expr.position))
                    shift
                } else {
                    val divide = PtBinaryExpression("/", signedDiffType, expr.position)
                    divide.add(signedDifference)
                    divide.add(PtNumber(signedDiffType.base, structSize.toDouble(), expr.position))
                    divide
                }
                if(signedDiffType != addrType) {
                    val cast = PtTypeCast(addrType, true, expr.position)
                    cast.add(scaled)
                    cast
                } else scaled
            }
        } else {
            errors.err("unsupported pointer arithmetic at ${expr.position}", expr.position)
            return PtNumber(offsType, 0.0, expr.position)
        }
    }

    private fun transform(srcCheck: ContainmentCheck): PtExpression {

        fun desugar(range: RangeExpression): PtExpression {
            require(range.from.inferType(program)==range.to.inferType(program))
            val expr = PtBinaryExpression("and", DataType.BOOL, srcCheck.position)
            val x1 = transformExpression(srcCheck.element)
            val x2 = transformExpression(srcCheck.element)
            val eltDt = srcCheck.element.inferType(program)
            if(eltDt.isInteger) {
                val low = PtBinaryExpression("<=", DataType.BOOL, srcCheck.position)
                low.add(transformExpression(range.from))
                low.add(x1)
                expr.add(low)
                val high = PtBinaryExpression("<=", DataType.BOOL, srcCheck.position)
                high.add(x2)
                high.add(transformExpression(range.to))
                expr.add(high)
            } else {
                val low = PtBinaryExpression("<=", DataType.BOOL, srcCheck.position)
                val lowFloat = PtTypeCast(DataType.FLOAT, true, range.from.position)
                lowFloat.add(transformExpression(range.from))
                low.add(lowFloat)
                low.add(x1)
                expr.add(low)
                val high = PtBinaryExpression("<=", DataType.BOOL, srcCheck.position)
                high.add(x2)
                val highFLoat = PtTypeCast(DataType.FLOAT, true, range.to.position)
                highFLoat.add(transformExpression(range.to))
                high.add(highFLoat)
                expr.add(high)
            }
            return expr
        }

        when(srcCheck.iterable) {
            is IdentifierReference, is ArrayLiteral -> {
                val check = PtContainmentCheck(srcCheck.position)
                check.add(transformExpression(srcCheck.element))
                check.add(transformExpression(srcCheck.iterable))
                return check
            }
            is RangeExpression -> {
                val range = srcCheck.iterable as RangeExpression
                val constRange = range.toConstantIntegerRange()
                val constElt = srcCheck.element.constValue(program)?.number
                val step = range.step.constValue(program)?.number
                if(constElt!=null && constRange!=null) {
                    return PtBool(constRange.first<=constElt && constElt<=constRange.last, srcCheck.position)
                }
                else if(step==1.0) {
                    // x in low to high --> low <=x and x <= high
                    return desugar(range)
                } else if(step==-1.0) {
                    // x in high downto low -> low <=x and x <= high
                    val tmp = range.to
                    range.to = range.from
                    range.from = tmp
                    return desugar(range)
                } else {
                    errors.err("cannot use step size different than 1 or -1 in a non constant range containment check", srcCheck.position)
                    return PtBool(false, srcCheck.position)
                }
            }
            else -> throw FatalAstException("iterable in containmentcheck must always be an identifier (referencing string or array) or a range expression $srcCheck")
        }
    }

    private fun transform(memory: DirectMemoryWrite): PtMemoryByte {
        val mem = PtMemoryByte(memory.position)
        mem.add(transformExpression(memory.addressExpression))
        return mem
    }

    private fun transform(memory: DirectMemoryRead): PtMemoryByte {
        val mem = PtMemoryByte(memory.position)
        mem.add(transformExpression(memory.addressExpression))
        return mem
    }

    private fun transform(number: NumericLiteral): PtExpression {
        return if(number.type==BaseDataType.BOOL)
            PtBool(number.asBooleanValue, number.position)
        else
            PtNumber(number.type, number.number, number.position)
    }

    private fun transform(srcPrefix: PrefixExpression): PtPrefix {
        val type = srcPrefix.inferType(program).getOrElse { throw FatalAstException("unknown dt") }
        val prefix = PtPrefix(srcPrefix.operator, type, srcPrefix.position)
        prefix.add(transformExpression(srcPrefix.expression))
        return prefix
    }

    private fun transform(srcRange: RangeExpression): PtRange {
        require(srcRange.from.inferType(program)==srcRange.to.inferType(program))
        var type = srcRange.inferType(program).getOrElse { throw FatalAstException("unknown dt") }
        if(type.isSplitWordArray(compilationOptions.compTarget)) {
            // ranges are never a split word array!
            when(type.sub) {
                BaseDataType.WORD -> type = DataType.arrayFor(BaseDataType.WORD, program.target)
                BaseDataType.UWORD -> type = DataType.arrayFor(BaseDataType.UWORD, program.target)
                else -> { }
            }
        }
        val range=PtRange(type, srcRange.position)
        range.add(transformExpression(srcRange.from))
        range.add(transformExpression(srcRange.to))
        range.add(transformExpression(srcRange.step))
        return range
    }

    private fun transform(srcString: StringLiteral): PtString =
        PtString(srcString.value, srcString.encoding, srcString.position)

    private fun transform(srcCast: TypecastExpression): PtTypeCast {
        val inner = transformExpression(srcCast.expression)
        require(inner !is PtNumber) {
            "numeric literal typecast should have been resolved at the compiler Ast level, not at simplified Ast: $srcCast"
        }
        val cast = PtTypeCast(srcCast.type, srcCast.implicit, srcCast.position)
        cast.add(inner)
        require(cast.type!=cast.value.type) {
            "bogus typecast shouldn't occur at ${srcCast.position}" }
        return cast
    }

    private fun loadAsmIncludeFile(filename: String, source: SourceCode): Result<String, NoSuchFileException> {
        return if (SourceCode.isLibraryResource(filename)) {
            com.github.michaelbull.result.runCatching {
                val physFilename = SourceCode.withoutPrefix(filename)
                ImportFileSystem.getResource("/prog8lib/$physFilename").text
            }.mapError { NoSuchFileException(File(filename)) }
        } else {
            val sib = Path(source.origin).resolveSibling(filename)
            if (sib.isRegularFile())
                Ok(ImportFileSystem.getFile(sib, source.isFromLibrary).text)
            else
                Ok(ImportFileSystem.getFile(Path(filename), source.isFromLibrary).text)
        }
    }

}
