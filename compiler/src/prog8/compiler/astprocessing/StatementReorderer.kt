package prog8.compiler.astprocessing

import prog8.ast.*
import prog8.ast.expressions.*
import prog8.ast.statements.*
import prog8.ast.walk.*
import prog8.code.core.*

internal class StatementReorderer(
    val program: Program,
    val options: CompilationOptions,
    val errors: IErrorReporter
) : AstWalker() {
    // Reorders the statements in a way the compiler needs.
    // - 'main' block must be the very first.
    // - blocks without address come next, after those, blocks with addresses (sorted bye ascending address)
    // - in every block and module, most directives and vardecls are moved to the top. (not in subroutines!)
    // - the 'start' subroutine is moved to the top.
    // - (syntax desugaring) a vardecl with a non-const initializer value is split into a regular vardecl and an assignment statement.
    // - in-place assignments are reordered a bit so that they are mostly of the form A = A <operator> <rest>
    // - sorts the choices in when statement.
    // - insert AddressOf (&) expression where required (string params to a UWORD function param etc.).
    // - consolidates multiple consecutive additions , subtractions, multiplications.
    // - swap byte pointer deref -> swap directmemory

    private val directivesToMove = setOf("%output", "%launcher", "%zeropage", "%zpreserved", "%zpallowed", "%address", "%memtop", "%varsaddress", "%option", "%encoding")

    override fun after(module: Module, parent: Node): Iterable<AstModification> {
        directivesToTheTop(module.statements)
        return noModifications
    }

    private val declsProcessedWithInitAssignment = mutableSetOf<VarDecl>()

    override fun after(decl: VarDecl, parent: Node): Iterable<AstModification> {
        if (decl.type == VarDeclType.VAR) {
            if(decl.dirty && decl.value!=null)
                errors.err("dirty variable can't have initialization value", decl.position)

            if (decl.datatype.isNumericOrBool || decl.datatype.isPointer || decl.datatype.isStructInstance) {
                if(decl !in declsProcessedWithInitAssignment) {
                    declsProcessedWithInitAssignment.add(decl)
                    if (decl.datatype.isStructInstance) {
                        // struct instances are never zero-initialized as numeric vars are;
                        // only split a runtime (non-static) initializer into a separate (memcopy) assignment
                        val v = decl.value
                        val isStaticInit = v == null || v is ArrayLiteral || v is StringLiteral || v is IFunctionCall
                        val isRuntimeInit = v != null && (v is ArrayIndexedExpression || v is IdentifierReference || v is BinaryExpression)
                        if (!isStaticInit && isRuntimeInit) {
                            val pos = decl.value!!.position
                            val identifier = IdentifierReference(listOf(decl.name), pos)
                            val assign = Assignment(AssignTarget(identifier, null, null, null, false, position = pos),
                                decl.value!!, AssignmentOrigin.VARINIT, pos)
                            decl.value = null
                            return listOf(AstInsert.after(decl, assign, parent as IStatementContainer))
                        }
                        return noModifications
                    }
                    if (decl.value == null || decl.value?.constValue(program)?.number==0.0) {
                        decl.value = null
                        if (decl.origin==VarDeclOrigin.USERCODE && decl.allowInitializeWithZero) {
                            if(decl.dirty) {
                                // no initialization at all!
                                return noModifications
                            }
                            // A numeric vardecl without an initial value is initialized with zero,
                            // unless there's already an assignment below it, that initializes the value (or a for loop that uses it as loopvar).
                            // This allows you to restart the program and have the same starting values of the variables
                            // So basically consider 'ubyte xx' as a short form for 'ubyte xx; xx=0'
                            // (this explicit initialization assignment to 0 is not required for global variables in the block scope, these are zeroed as part of the BSS section clear)
                            if (!canSkipInitializationWith0(decl)) {
                                // Add assignment to initialize with zero
                                val identifier = IdentifierReference(listOf(decl.name), decl.position)
                                val assignzero = Assignment(AssignTarget(
                                    identifier,
                                    null,
                                    null,
                                    null,
                                    false,
                                    position = decl.position
                                ),
                                    decl.zeroElementValue(options.compTarget), AssignmentOrigin.VARINIT, decl.position)
                                return listOf(AstInsert.after(decl, assignzero, parent as IStatementContainer))
                            }
                        }
                    } else {
                        // Transform the vardecl with initvalue to a plain vardecl + assignment
                        // this allows for other optimizations to kick in.
                        // So basically consider 'ubyte xx=99' as a short form for 'ubyte xx; xx=99'
                        val pos = decl.value!!.position
                        val identifier = IdentifierReference(listOf(decl.name), pos)
                        val assign = Assignment(AssignTarget(identifier, null, null, null, false, position = pos),
                            decl.value!!, AssignmentOrigin.VARINIT, pos)
                        decl.value = null
                        return listOf(AstInsert.after(decl, assign, parent as IStatementContainer))
                    }
                }
            }
            else if(decl.isArray) {
                // only if the initializer expression is a reference to another array, split it into a separate assignment.
                // this is so that it later can be changed into a memcopy.
                // (that code only triggers on regular assignment, not on variable initializers)
                val ident = decl.value as? IdentifierReference
                if(ident!=null) {
                    val target = ident.targetVarDecl()
                    if(target!=null && target.isArray) {
                        val pos = decl.value!!.position
                        val identifier = IdentifierReference(listOf(decl.name), pos)
                        val assign = Assignment(AssignTarget(identifier, null, null, null, false, position = pos),
                            decl.value!!, AssignmentOrigin.VARINIT, pos)
                        decl.value = null
                        return listOf(AstInsert.after(decl, assign, parent as IStatementContainer))
                    }
                }
            }
        }

        return noModifications
    }

    private fun canSkipInitializationWith0(decl: VarDecl): Boolean {
        if(decl.parent is Block) {
            // if the variable is declared in a block and is NOT in ZEROPAGE, we can omit the init with 0 because
            // the variable will be initialized to zero when the BSS section is cleared as a whole.
            if (decl.zeropage == ZeropageWish.NOT_IN_ZEROPAGE)
                return true

            // block level zp var that is not in zeropage, doesn't have to be cleared (will be done as part of bss clear at startup)
            // note: subroutine level var HAS to be cleared because it needs to be zero at every subroutine call!
            if (decl.zeropage == ZeropageWish.DONTCARE && options.zeropage == ZeropageType.DONTUSE)
                return true
        }

        // if there is an assignment to the variable below it (regular assign, or For loop),
        // and there is nothing important in between, we can skip the initialization.
        val statements = (decl.parent as? IStatementContainer)?.statements ?: return false
        val following = statements.asSequence().dropWhile { it!==decl }.drop(1)
        for(stmt in following) {
            when(stmt) {
                is Assignment -> {
                    if (stmt.value.referencesIdentifier(listOf(decl.name)))
                        return false
                    val assignTargets = stmt.target.multi?.mapNotNull { it.identifier?.targetVarDecl() }
                    if (assignTargets != null) {
                        if (decl in assignTargets) {
                            stmt.origin = AssignmentOrigin.VARINIT
                            return true
                        }
                    } else {
                        val assignTgt = stmt.target.identifier?.targetVarDecl()
                        if (assignTgt == decl && !stmt.isAugmentable) {
                            stmt.origin = AssignmentOrigin.VARINIT
                            return true
                        }
                    }
                    if (stmt.target.referencesIdentifier(listOf(decl.name)))
                        return false
                }

                is ChainedAssignment -> {
                    var chained: ChainedAssignment? = stmt
                    while(chained!=null) {
                        val assignTgt = chained.target.identifier?.targetVarDecl()
                        if (assignTgt == decl)
                            return true
                        if(chained.nested is Assignment) {
                            if ((chained.nested as Assignment).target.identifier?.targetVarDecl() == decl) {
                                (chained.nested as Assignment).origin = AssignmentOrigin.VARINIT
                                return true
                            }
                        }
                        chained = chained.nested as? ChainedAssignment
                    }
                    if (stmt.referencesIdentifier(listOf(decl.name)))
                        return false
                }

                is ForLoop -> return stmt.loopVar.nameInSource == listOf(decl.name)

                is VarDecl -> {
                    if (stmt.referencesIdentifier(listOf(decl.name)))
                        return false
                }

                is IFunctionCall,
                is Jump,
                is Break,
                is BuiltinFunctionPlaceholder,
                is ConditionalBranch,
                is Continue,
                is Return,
                is Subroutine,
                is InlineAssembly,
                is Block,
                is AnonymousScope,
                is IfElse,
                is RepeatLoop,
                is UnrollLoop,
                is UntilLoop,
                is When,
                is WhileLoop -> return false
                else -> {}
            }
        }
        return false
    }

    private fun directivesToTheTop(statements: MutableList<Statement>) {
        val directives = statements.filterIsInstance<Directive>().filter {it.directive in directivesToMove}
        statements.removeAll(directives)
        statements.addAll(0, directives)
    }

    override fun before(block: Block, parent: Node): Iterable<AstModification> {
        directivesToTheTop(block.statements)
        return noModifications
    }

    override fun before(subroutine: Subroutine, parent: Node): Iterable<AstModification> {
        val modifications = mutableListOf<AstModification>()

        // change 'str' and 'ubyte[]' parameters or return types into ^^ubyte
        val stringParams = subroutine.parameters.filter { it.type.isString || it.type.isUnsignedByteArray }
        val replacementForStrDt = DataType.pointer(BaseDataType.UBYTE)
        val parameterChanges = stringParams.map {
            val uwordParam = SubroutineParameter(it.name, replacementForStrDt, it.zp, it.registerOrPair, it.position)
            AstReplaceNode(it, uwordParam, subroutine)
        }
        subroutine.returntypes.withIndex().forEach { [index, type] ->
            if(type.isString || type.isUnsignedByteArray)
                subroutine.returntypes[index] = replacementForStrDt
        }

        val varsChanges = mutableListOf<AstModification>()
        if(!subroutine.isAsmSubroutine) {
            val stringParamsByNames = stringParams.associateBy { it.name }
            varsChanges +=
                if(stringParamsByNames.isNotEmpty()) {
                    subroutine.statements
                        .asSequence()
                        .filterIsInstance<VarDecl>()
                        .filter { it.origin==VarDeclOrigin.SUBROUTINEPARAM && it.name in stringParamsByNames && it.datatype!=DataType.pointer(BaseDataType.UBYTE) }
                        .map {
                            val newvar = VarDecl.builder(DataType.pointer(BaseDataType.UBYTE), it.position)
                                .copyFrom(it)
                                .arraysize(null)
                                .matrixNumCols(null)
                                .build()
                            AstReplaceNode(it, newvar, subroutine)
                        }
                }
                else emptySequence()
        }

        return modifications + parameterChanges + varsChanges
    }

    override fun after(expr: BinaryExpression, parent: Node): Iterable<AstModification> {
        // simplething <commutative> X -> X <commutative> simplething
        // (this should be done by the ExpressionSimplifier when optimizing is enabled,
        //  but the current assembly code generator for IF statements now also depends on it, so we do it here regardless of optimization.)
        if(expr.operator in CommutativeOperators) {
            if(expr.left is IdentifierReference || expr.left is NumericLiteral || expr.left is DirectMemoryRead || (expr.left as? ArrayIndexedExpression)?.indexer?.constIndex()!=null) {
                if(expr.right !is IdentifierReference && expr.right !is NumericLiteral && expr.right !is DirectMemoryRead) {
                    if(expr.maySwapOperandOrder()) {
                        return listOf(AstSwapOperands(expr))
                    }
                }
            }
        }
        return noModifications
    }

    override fun after(whenStmt: When, parent: Node): Iterable<AstModification> {
        val lastChoiceValues = whenStmt.choices.lastOrNull()?.values
        if(lastChoiceValues?.isNotEmpty()==true) {
            val elseChoice = whenStmt.choices.indexOfFirst { it.values==null || it.values?.isEmpty()==true }
            if(elseChoice>=0)
                errors.err("else choice must be the last one", whenStmt.choices[elseChoice].position)
        }

        return noModifications
    }

    override fun before(assignment: Assignment, parent: Node): Iterable<AstModification> {
        val valueType = assignment.value.inferType(program)
        val targetType = assignment.target.inferType(program)

        if(targetType.isArray && valueType.isArray) {
            checkCopyArrayValue(assignment)
        }

        return noModifications
    }

    override fun after(assignment: Assignment, parent: Node): Iterable<AstModification> {
        val isIO = try {
            assignment.target.isIOAddress(options.compTarget)
        } catch (_: FatalAstException) {
            false
        }
        if(!isIO) {
            // consolidate subsequent adds / subs / muls into a single statement
            if (assignment.isAugmentable) {
                val operator = (assignment.value as? BinaryExpression)?.operator
                if(operator!=null && operator in "+-*") {
                    val allAssignments = gatherAllConsecutiveOptimiazableAddSubOrMuls(assignment, operator)
                    if(allAssignments.size>1) {
                        val total: Double = when(operator) {
                            "+", "-" -> allAssignments.sumOf { (it.value as BinaryExpression).right.constValue(program)!!.number }
                            "*" -> allAssignments.fold(1.0) { acc, element -> (element.value as BinaryExpression).right.constValue(program)!!.number * acc }
                            else -> throw IllegalStateException("unexpected operator $operator")
                        }
                        val type = assignment.value.inferType(program).getOrUndef()
                        val totalNumber = NumericLiteral(type.base, total, assignment.position)
                        (assignment.value as BinaryExpression).right = totalNumber
                        totalNumber.parent = assignment.value
                        return allAssignments.drop(1).map {
                            AstRemove(it, parent as IStatementContainer)
                        }
                    }
                }
            }
        }

        // rewrite in-place assignment expressions a bit so that the assignment target usually is the leftmost operand
        val binExpr = assignment.value as? BinaryExpression
        if(binExpr!=null) {
            if(binExpr.left isSameAs assignment.target) {
                // A = A <operator> 5, unchanged
                return noModifications
            }

            if(binExpr.operator in CommutativeOperators && binExpr.maySwapOperandOrder()) {
                if (binExpr.right isSameAs assignment.target) {
                    // A = v <commutative-operator> A  ==>  A = A <commutative-operator> v
                    return listOf(AstSwapOperands(binExpr))
                }
            }
        }
        return noModifications
    }

    private fun gatherAllConsecutiveOptimiazableAddSubOrMuls(assignment: Assignment, operator: String): List<Assignment> {
        val result = mutableListOf<Assignment>()
        val initialTarget = assignment.target
        var assign: Assignment? = assignment
        while(assign!=null) {
            if(assign.target.isSameAs(initialTarget, program)) {
                val expr = assign.value as? BinaryExpression
                if (expr?.operator==operator && expr.right.constValue(program)!=null) {
                    result.add(assign)
                    assign = assign.nextSibling() as? Assignment
                }
                else break
            }
            else break
        }
        return result
    }

    override fun after(whileLoop: WhileLoop, parent: Node): Iterable<AstModification> {
        if(whileLoop.body.isEmpty()) {
            // convert   while C {}   to   do {} until not C    (because codegen of the latter is more optimized)
            val invertedCondition = invertCondition(whileLoop.condition, program)
            val until = UntilLoop(whileLoop.body, invertedCondition, whileLoop.position)
            return listOf(AstReplaceNode(whileLoop, until, parent))
        }

        return noModifications
    }

    private fun checkCopyArrayValue(assign: Assignment) {
        val identifier = assign.target.identifier ?: return
        val targetVar = identifier.targetVarDecl() ?: return

        if(targetVar.arraysize==null) {
            errors.err("array has no defined size", assign.position)
            return
        }

        if(assign.value is ArrayLiteral) {
            return  // invalid assignment of literals will be reported elsewhere
        }
        if(assign.value !is IdentifierReference) {
            return  // invalid assignment value will be reported elsewhere
        }

        val sourceIdent = assign.value as IdentifierReference
        val sourceVar = sourceIdent.targetVarDecl() ?: return
        if(!sourceVar.isArray) {
            errors.err("value must be an array", sourceIdent.position)
        } else {
            if (sourceVar.arraysize!!.constIndex() != targetVar.arraysize!!.constIndex())
                errors.err("array size mismatch (expecting ${targetVar.arraysize!!.constIndex()}, got ${sourceVar.arraysize!!.constIndex()})", assign.value.position)
            val sourceEltDt = sourceVar.datatype.elementType()
            val targetEltDt = targetVar.datatype.elementType()
            if (!sourceEltDt.equalsSize(targetEltDt)) {
                errors.err("element size mismatch", assign.position)
            }
        }
    }

    override fun after(deref: ArrayIndexedPtrDereference, parent: Node): Iterable<AstModification> {
        if(parent is AssignTarget) {
            val zeroIndexer = deref.chain.firstOrNull { it.second?.constIndex()==0 }
            if(zeroIndexer!=null) {
                val target = deref.definingScope.lookup(listOf(zeroIndexer.first))
                if(target is VarDecl && target.datatype.isPointer) {
                    val position = deref.chain.indexOf(zeroIndexer)
                    val rest = deref.chain.drop(position + 1)
                    if (rest.size == 1 && rest[0].second == null) {
                        // pointer[0]^^.field = xxx  -->  pointer^^.field = xxx
                        val noindexer = zeroIndexer.first to null
                        val newchain = deref.chain.take(position) + noindexer + rest
                        val newDeref = PtrDereference(newchain.map { it.first }, false, deref.position)
                        return listOf(AstReplaceNode(deref, newDeref, parent))
                    }
                }
            }
        }
        return noModifications
    }

    override fun after(swap: Swap, parent: Node): Iterable<AstModification> {
        val mods = mutableListOf<AstModification>()
        val dt = swap.t1.inferType(program).getOrUndef()
        if(dt.isByteOrBool) {
            // replace  swap(ptr^^, ...)   by  swap(@(ptr), ...)    when ptr is byte/ubyte/bool
            // regular ptr^^ -> @(ptr) replacement only checks for unsigned byte type.
            val deref1 = swap.t1.pointerDereference
            val deref2 = swap.t2.pointerDereference
            if(deref1!=null) {
                val identifier = IdentifierReference(deref1.chain, deref1.position)
                val memwrite = DirectMemoryWrite(identifier, deref1.position)
                mods.add(AstReplaceNode(deref1, memwrite, swap.t1))
            }
            if(deref2!=null) {
                val identifier = IdentifierReference(deref2.chain, deref2.position)
                val memwrite = DirectMemoryWrite(identifier, deref2.position)
                mods.add(AstReplaceNode(deref2, memwrite, swap.t2))
            }
        }
        return mods
    }

    override fun after(returnStmt: Return, parent: Node): Iterable<AstModification> {
        val funcValue = returnStmt.values.singleOrNull() as? IFunctionCall
        if(funcValue!=null) {
            val targetSub = funcValue.target.targetSubroutine()
            if(targetSub!=null && !targetSub.isAsmSubroutine) {
                if(targetSub.parameters.isEmpty()) {
                    val currentSub = returnStmt.definingSubroutine
                    if (currentSub == null || !currentSub.hasDeferStatement()) {
                        // replace  return func()  -->  goto func
                        // but only if current sub has no defers that must be executed!
                        val goto = Jump(funcValue.target, returnStmt.position)
                        return listOf(AstReplaceNode(returnStmt, goto, parent))
                    }
                }
            }
        }
        return noModifications
    }
}
