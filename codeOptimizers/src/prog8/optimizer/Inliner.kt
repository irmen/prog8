package prog8.optimizer

import prog8.ast.*
import prog8.ast.expressions.*
import prog8.ast.statements.*
import prog8.ast.walk.*
import prog8.code.core.CompilationOptions
import prog8.code.core.IErrorReporter
import prog8.code.core.InternalCompilerException


private  fun isEmptyReturn(stmt: Statement): Boolean = stmt is Return && stmt.values.isEmpty()

private class CannotInlineException : Exception()

/**
 * The Inliner performs subroutine inlining on the AST.
 *
 * It supports both manual inlining (subroutines marked with the 'inline' keyword)
 * and automatic inlining for very simple subroutines.
 *
 * Current restrictions and considerations:
 * - Automatic inlining is currently restricted to subroutines with ZERO parameters.
 * - Inlining subroutines with parameters is complicated because it requires careful
 *   parameter substitution to avoid side effects and name collisions.
 * - Handling parameterized inlining can easily lead to infinite loops or recursion
 *   in the optimizer if not done VERY CAREFULLY (e.g. self-referential subroutines).
 * - Subroutines must have a single functional statement in their body to be auto-inlined.
 * - Multi-parameter inlining additionally requires simple (side-effect free) arguments.
 *   On m68k targets the single-statement body may be a single-return-value expression
 *   or, for void subroutines, a single call statement (forwarding wrapper).
 *   Other targets still require the single-return-value expression case.
 * - Multi-return value subroutines are not yet supported for auto-inlining.
 */
class Inliner(private val program: Program, private val options: CompilationOptions, private val errors: IErrorReporter): AstWalker() {

    private val suggestInlineReported = mutableSetOf<Subroutine>()

    /**
     * Call arguments that can be textually substituted for a by-value parameter:
     * everything historically accepted (isSimple), plus any expression free of
     * side effects and I/O reads (e.g. `cx-1`). Substituting a pure expression
     * cannot change semantics; only truly effectful arguments (calls, hardware
     * reads) still block inlining.
     */
    private fun isInlineableArgument(arg: Expression): Boolean {
        if (arg.isSimple)
            return true
        val target = options.compTarget
        return !arg.hasSideEffects(target) && !arg.isIORead(target)
    }

    inner class DetermineInlineSubs(val program: Program): IAstVisitor {
        private val modifications = mutableListOf<AstModification>()
        private val visitedSubroutines = mutableSetOf<Subroutine>()

        init {
            visit(program)
            modifications.forEach { it.perform() }
            modifications.clear()
        }

        private fun isRecursive(sub: Subroutine): Boolean {
            var recursive = false
            val visitor = object : IAstVisitor {
                override fun visit(functionCallExpr: FunctionCallExpression) {
                    if (!recursive && functionCallExpr.target.targetSubroutine() == sub) recursive = true
                    if (!recursive) super.visit(functionCallExpr)
                }
                override fun visit(functionCallStatement: FunctionCallStatement) {
                    if (!recursive && functionCallStatement.target.targetSubroutine() == sub) recursive = true
                    if (!recursive) super.visit(functionCallStatement)
                }
            }
            sub.statements.forEach { if (!recursive) it.accept(visitor) }
            return recursive
        }

        override fun visit(subroutine: Subroutine) {
            if (!visitedSubroutines.add(subroutine)) return

            fun isBodyInlineable(stmt: Return): Boolean {
                return stmt.values.isEmpty() || stmt.values.all { value ->
                    if (isSimpleReturnExpression(value)) {
                        val walker = object : AstWalker() {
                            override fun after(identifier: IdentifierReference, parent: Node): Iterable<AstModification> {
                                makeFullyScoped(identifier)
                                return noModifications
                            }
                        }
                        value.accept(walker, stmt)
                        true
                    } else if (value is FunctionCallExpression) {
                        if (value.args.size <= 1 && value.args.all {
                                it is NumericLiteral || it is IdentifierReference
                            }) {
                            makeFullyScoped(value)
                            true
                        } else {
                            false
                        }
                    } else {
                        false
                    }
                }
            }

            fun isBodyInlineable(stmt: Assignment): Boolean {
                // Never auto-inline a sub that assigns directly to one of its parameters.
                // Substituting the call argument into the assignment target would either
                // crash (literal argument has no identifier to assign to) or change semantics
                // (assigning to the caller's variable instead of the local parameter copy).
                val targetName = stmt.target.identifier?.nameInSource?.lastOrNull()
                return !(targetName != null && subroutine.parameters.any { it.name == targetName }) && if (stmt.value.isSimple) {
                    val targetInline =
                        if (stmt.target.identifier != null) {
                            makeFullyScoped(stmt.target.identifier!!)
                            true
                        } else if (stmt.target.memoryAddress?.addressExpression is NumericLiteral || stmt.target.memoryAddress?.addressExpression is IdentifierReference) {
                            if (stmt.target.memoryAddress?.addressExpression is IdentifierReference)
                                makeFullyScoped(stmt.target.memoryAddress?.addressExpression as IdentifierReference)
                            true
                        } else
                            false
                    val valueInline =
                        if (stmt.value is IdentifierReference) {
                            makeFullyScoped(stmt.value as IdentifierReference)
                            true
                        } else if ((stmt.value as? DirectMemoryRead)?.addressExpression is NumericLiteral || (stmt.value as? DirectMemoryRead)?.addressExpression is IdentifierReference) {
                            if ((stmt.value as? DirectMemoryRead)?.addressExpression is IdentifierReference)
                                makeFullyScoped((stmt.value as? DirectMemoryRead)?.addressExpression as IdentifierReference)
                            true
                        } else
                            false
                    targetInline || valueInline
                } else if (stmt.target.identifier != null && stmt.isAugmentable) {
                    val binExpr = stmt.value as BinaryExpression
                    if (binExpr.operator in "+-" && binExpr.right.constValue(program)?.number == 1.0) {
                        makeFullyScoped(stmt.target.identifier!!)
                        makeFullyScoped(binExpr.left as IdentifierReference)
                        true
                    } else
                        false
                } else
                    false
            }

            fun isBodyInlineable(stmt: FunctionCallStatement): Boolean {
                // Allow inlining if arguments are simple (function calls will be inlined too)
                val inline =
                    stmt.args.size <= 1 && stmt.args.all { it is NumericLiteral || it is IdentifierReference }
                if (inline)
                    makeFullyScoped(stmt)
                return inline
            }

            fun isBodyInlineable(stmt: Jump): Boolean {
                return if(stmt.target is IdentifierReference) {
                    makeFullyScoped(stmt.target as IdentifierReference)
                    true
                }
                else
                    stmt.target is NumericLiteral
            }

            if (!subroutine.isAsmSubroutine && subroutine.parameters.size <= 1 && subroutine.parameters.all { it.registerOrPair == null }) {
                val containsSubsOrVariables = subroutine.statements.any { it is Subroutine || (it is VarDecl && it.origin != VarDeclOrigin.SUBROUTINEPARAM) }
                if (!containsSubsOrVariables) {
                    val functionalStatements = subroutine.statements.filter { it !is VarDecl || it.origin != VarDeclOrigin.SUBROUTINEPARAM }
                    val hasOnlyBodyStatements = functionalStatements.size == 1 ||
                        (functionalStatements.size == 2 && functionalStatements.lastOrNull()?.let(::isEmptyReturn) == true)

                    if (hasOnlyBodyStatements) {
                        if (subroutine !== program.entrypoint) {
                            val isAutoInlineable =
                                when (val bodyStmt = functionalStatements.firstOrNull()) {
                                    is Return -> isBodyInlineable(bodyStmt)
                                    is Assignment -> isBodyInlineable(bodyStmt)
                                    is FunctionCallStatement -> isBodyInlineable(bodyStmt)
                                    is Jump -> isBodyInlineable(bodyStmt)
                                    else -> false
                                }
                            if (isAutoInlineable && !isRecursive(subroutine))
                                subroutine.inline = true
                        }
                    }

                    if (subroutine.inline && functionalStatements.size > 1) {
                        // Remove trailing return if it's empty and there's another body statement
                        if (functionalStatements.lastOrNull()?.let(::isEmptyReturn) == true) {
                            subroutine.statements.remove(functionalStatements.last())
                        }
                    }
                }
            }
            super.visit(subroutine)
        }

        private fun makeFullyScoped(identifier: IdentifierReference) {
            if (identifier.nameInSource.singleOrNull() in program.builtinFunctions.names) return
            identifier.targetStatement()?.let { target ->
                if (target is VarDecl && target.origin == VarDeclOrigin.SUBROUTINEPARAM) return@let
                val scoped = (target as INamedStatement).scopedName
                val scopedIdent = IdentifierReference(scoped, identifier.position)
                modifications += AstReplaceNode(identifier, scopedIdent, identifier.parent)
            }
        }

        private fun makeFullyScoped(call: FunctionCallStatement) {
            makeFullyScoped(call.target)
            call.target.targetSubroutine()?.let { sub ->
                val scopedName = IdentifierReference(sub.scopedName, call.target.position)
                val scopedArgs = makeScopedArgs(call.args)
                if(scopedArgs.any()) {
                    val scopedCall = FunctionCallStatement(scopedName, scopedArgs.toMutableList(), call.void, call.position)
                    modifications += AstReplaceNode(call, scopedCall, call.parent)
                }
            }
        }

        private fun makeFullyScoped(call: FunctionCallExpression) {
            makeFullyScoped(call.target)
            call.target.targetSubroutine()?.let { sub ->
                val scopedName = IdentifierReference(sub.scopedName, call.target.position)
                val scopedArgs = makeScopedArgs(call.args)
                if(scopedArgs.any()) {
                    val scopedCall = FunctionCallExpression(scopedName, scopedArgs.toMutableList(), call.position)
                    modifications += AstReplaceNode(call, scopedCall, call.parent)
                }
            }
        }

        private fun makeScopedArgs(args: List<Expression>): List<Expression> {
            return args.map {
                when (it) {
                    is NumericLiteral -> it.copy()
                    is IdentifierReference -> {
                        val target = it.targetStatement() ?: return emptyList()
                        val scoped = (target as INamedStatement).scopedName
                        IdentifierReference(scoped, it.position)
                    }
                    else -> throw InternalCompilerException("expected only number or identifier arg, otherwise too complex")
                }
            }
        }
    }

    override fun before(program: Program): Iterable<AstModification> {
        DetermineInlineSubs(program)
        return super.before(program)
    }

    override fun after(functionCallStatement: FunctionCallStatement, parent: Node): Iterable<AstModification>  {
        val sub = functionCallStatement.target.targetStatement(program.builtinFunctions) as? Subroutine
            ?: return noModifications

        if (!sub.inline) {
            maybeSuggestInlineKeyword(sub)
            return noModifications
        }
        
        val (canInline, _) = canInlineAtCallSiteWithReason(sub, functionCallStatement)
        if (!canInline) {
            // println(">>> INLINER: NOT inlining '${sub.name}' at ${functionCallStatement.position}: $reason")
            return noModifications
        }
        
        return possiblyInlineFunctioncallStmt(sub, functionCallStatement, parent)
    }

    private fun canInlineAtCallSiteWithReason(sub: Subroutine, fcall: IFunctionCall): Pair<Boolean, String> {
        if (!sub.inline)
            return false to "subroutine not marked as inlineable"

        if (sub.isAsmSubroutine && sub.parameters.isNotEmpty()) {
            return false to "asmsub with parameters cannot be inlined"
        }

        if (sub.parameters.any { it.registerOrPair != null }) {
            return false to "subroutines with register-mapped parameters cannot be inlined"
        }

        if (sub.parameters.size > 1) {
            // Multi-parameter inlining is only supported on m68k targets (stack-based
            // calling convention makes the call overhead worthwhile), and only for the
            // single-return-value expression case with a tiny body and simple args.
            if (!options.compTarget.cpu.is68k) {
                return false to "subroutines with more than 1 parameter cannot be inlined in this compiler version"
            }
            if (fcall.args.size != sub.parameters.size) {
                return false to "argument count does not match parameter count"
            }
            if (!fcall.args.all { isInlineableArgument(it) }) {
                return false to "argument is too complex to inline (might have side effects)"
            }
            // Refuse to inline a sub that assigns directly to any of its parameters.
            // Substituting the argument into the target would crash for a literal
            // argument, or wrongly modify the caller's variable for a variable argument
            // (parameters are passed by value, so the sub only modifies its local copy).
            val paramNames = sub.parameters.map { it.name }.toSet()
            val bodyStmt = sub.statements.firstOrNull { it !is VarDecl || it.origin != VarDeclOrigin.SUBROUTINEPARAM }
            if ((bodyStmt as? Assignment)?.target?.identifier?.nameInSource?.lastOrNull() in paramNames)
                return false to "cannot inline subroutine that assigns to its parameter"
            // v1 only supports the single-return-value expression case on this path,
            // plus void subroutines whose body is a single call statement
            // (typically a forwarding wrapper). Void and multi-value statement
            // call sites keep the previous restriction otherwise.
            val returnStmt = bodyStmt as? Return
            if (returnStmt != null) {
                if (returnStmt.values.size != 1) {
                    return false to "multi-parameter inlining requires a single return value"
                }
                if (!isFairlySimpleReturnExpression(returnStmt.values[0], paramNames)) {
                    return false to "multi-parameter inline body is too complex"
                }
            } else if (bodyStmt !is FunctionCallStatement) {
                return false to "multi-parameter inlining requires a single return statement or a single call statement"
            }
            // fall through to the 6502-independent checks below (none apply to m68k)
        } else if (sub.parameters.size == 1) {
            val arg = fcall.args.first()
            if (!isInlineableArgument(arg)) {
                return false to "argument is too complex to inline (might have side effects)"
            }
            // Refuse to inline a sub that assigns directly to its parameter.
            // Substituting the argument into the target would crash for a literal
            // argument, or wrongly modify the caller's variable for a variable argument
            // (parameters are passed by value, so the sub only modifies its local copy).
            val paramName = sub.parameters[0].name
            val bodyStmt = sub.statements.firstOrNull { it !is VarDecl || it.origin != VarDeclOrigin.SUBROUTINEPARAM }
            if ((bodyStmt as? Assignment)?.target?.identifier?.nameInSource?.lastOrNull() == paramName)
                return false to "cannot inline subroutine that assigns to its parameter"
        }
        
        if (options.compTarget.cpu.is6502) {
            // Get the first non-parameter statement (skip VarDecl with SUBROUTINEPARAM origin)
            val bodyStmt = sub.statements.firstOrNull { it !is VarDecl || it.origin != VarDeclOrigin.SUBROUTINEPARAM }
            if (bodyStmt is IFunctionCall) {
                val existing = (fcall as Node).definingScope.lookup(bodyStmt.target.nameInSource[0])
                if (existing is VarDecl || existing is StructFieldRef) {
                    return false to "call target conflicts with existing symbol"
                }
            }
        }
        return true to "OK"
    }

    private fun canInlineAtCallSite(sub: Subroutine, fcall: IFunctionCall): Boolean {
        return canInlineAtCallSiteWithReason(sub, fcall).first
    }

    private fun fitsM68kMultiParamInline(sub: Subroutine): Boolean {
        if (!options.compTarget.cpu.is68k)
            return false
        if (sub.inline)
            return false
        if (sub.isAsmSubroutine && sub.parameters.isNotEmpty())
            return false
        if (sub.parameters.size <= 1)
            return false
        if (sub.parameters.any { it.registerOrPair != null })
            return false
        if (sub === program.entrypoint)
            return false
        if (sub.statements.any { it is Subroutine || (it is VarDecl && it.origin != VarDeclOrigin.SUBROUTINEPARAM) })
            return false
        val functionalCount = sub.statements.count { it !is VarDecl || it.origin != VarDeclOrigin.SUBROUTINEPARAM }
        if (functionalCount != 1 && functionalCount != 2)
            return false
        val bodyStmt = sub.statements.firstOrNull { it !is VarDecl || it.origin != VarDeclOrigin.SUBROUTINEPARAM }
        val returnStmt = bodyStmt as? Return ?: return false
        if (returnStmt.values.size != 1)
            return false
        if (functionalCount == 2 && sub.statements.lastOrNull()?.let(::isEmptyReturn) != true)
            return false
        val paramNames = sub.parameters.map { it.name }.toSet()
        return isFairlySimpleReturnExpression(returnStmt.values[0], paramNames)
    }

    private fun maybeSuggestInlineKeyword(sub: Subroutine) {
        if (sub in suggestInlineReported)
            return
        if (!fitsM68kMultiParamInline(sub))
            return
        suggestInlineReported.add(sub)
        errors.info("subroutine '${sub.name}' would likely benefit from 'inline'", sub.position)
    }

    override fun before(functionCallExpr: FunctionCallExpression, parent: Node): Iterable<AstModification> {
        val sub = functionCallExpr.target.targetStatement(program.builtinFunctions) as? Subroutine ?: return noModifications
        if (!sub.inline) {
            maybeSuggestInlineKeyword(sub)
            return noModifications
        }
        
        val (canInline, _) = canInlineAtCallSiteWithReason(sub, functionCallExpr)
        if (!canInline) {
            // println(">>> INLINER: NOT inlining '${sub.name}' at ${functionCallExpr.position}: $reason")
            return noModifications
        }
        
        // Get the first non-parameter statement (skip VarDecl with SUBROUTINEPARAM origin)
        val bodyStmt = sub.statements.firstOrNull { it !is VarDecl || it.origin != VarDeclOrigin.SUBROUTINEPARAM }
        val hasOnlyBodyAndReturn = bodyStmt != null && (
            (sub.statements.count { it !is VarDecl || it.origin != VarDeclOrigin.SUBROUTINEPARAM } == 1) ||
            (sub.statements.count { it !is VarDecl || it.origin != VarDeclOrigin.SUBROUTINEPARAM } == 2 &&
             sub.statements.lastOrNull()?.let(::isEmptyReturn) == true)
        )
        if (!hasOnlyBodyAndReturn) {
            // println(">>> INLINER: NOT inlining '${sub.name}' at ${functionCallExpr.position}: body too complex")
            return noModifications
        }
        
        fun inlineFunctionBody(toInline: Return): Iterable<AstModification> {
            // call site is an expression, so we have to have a Return here in the inlined sub to provide the values
            return if (toInline.values.size == 1 && functionCallExpr !== toInline.values[0]) {
                val substitutedReturn = substituteParameters(sub, functionCallExpr, toInline.values[0]) as? Expression
                    ?: return noModifications
                sub.hasBeenInlined = true
                listOf(AstReplaceNode(functionCallExpr, substitutedReturn, parent))
            } else
                noModifications
        }
        
        return if(sub.isAsmSubroutine) {
            // cannot inline assembly directly in the Ast here as an Asm node is not an expression... it will be done later.
            noModifications
        } else {
            when (bodyStmt) {
                is Return -> inlineFunctionBody(bodyStmt)
                else -> noModifications
            }
        }
    }

    private fun possiblyInlineFunctioncallStmt(sub: Subroutine, origNode: Node, parent: Node): Iterable<AstModification> {

        fun possiblyShortCircuitFunctionCall(toInline: Return): Iterable<AstModification> {
            // Substitute parameters in the return values first
            val substitutedReturn = substituteParameters(sub, origNode as IFunctionCall, toInline) as? Return
                ?: return noModifications
            val functionCalls = substitutedReturn.values.filterIsInstance<FunctionCallExpression>()

            if (functionCalls.isEmpty()) {
                // No function calls in the return values - the void call has no side effects and can be removed.
                sub.hasBeenInlined = true
                return listOf(AstRemove(origNode as Statement, parent as IStatementContainer))
            }

            // There are function calls in the return values - convert each to a void statement.
            sub.hasBeenInlined = true

            val voidStatements: MutableList<Statement> = functionCalls.map { fcall ->
                FunctionCallStatement(
                    fcall.target.copy(),
                    fcall.args.map { it.copy() }.toMutableList(),
                    true,
                    fcall.position
                )
            }.toMutableList()

            // Wrap multiple statements in AnonymousScope and replace the original call node.
            val scope = AnonymousScope(voidStatements, origNode.position)
            return listOf(AstReplaceNode(origNode, scope, parent))
        }

        fun possiblyInlineFunctionBody(toInline: Statement): Iterable<AstModification> {
            val inlinedStatement = substituteParameters(sub, origNode as IFunctionCall, toInline) as? Statement
                ?: return noModifications

            return if (origNode !== toInline) {
                sub.hasBeenInlined = true
                listOf(AstReplaceNode(origNode, inlinedStatement, parent))
            } else
                noModifications
        }

        if(sub.inline) {
            // Get the first non-parameter statement (skip VarDecl with SUBROUTINEPARAM origin)
            val bodyStmt = sub.statements.firstOrNull { it !is VarDecl || it.origin != VarDeclOrigin.SUBROUTINEPARAM }
            val hasOnlyBodyAndReturn = bodyStmt != null && (
                (sub.statements.count { it !is VarDecl || it.origin != VarDeclOrigin.SUBROUTINEPARAM } == 1) ||
                (sub.statements.count { it !is VarDecl || it.origin != VarDeclOrigin.SUBROUTINEPARAM } == 2 &&
                 sub.statements.lastOrNull()?.let(::isEmptyReturn) == true)
            )
            if (!hasOnlyBodyAndReturn) {
                errors.err("inline subroutine '${sub.name}' must contain only one body statement, optionally followed by an empty return, otherwise it cannot be inlined", sub.position)
                sub.inline = false
                return noModifications
            }
            return if(sub.isAsmSubroutine) {
                sub.hasBeenInlined=true
                listOf(AstReplaceNode(origNode, bodyStmt.copy(), parent))
            } else {
                when (bodyStmt) {
                    is Return -> possiblyShortCircuitFunctionCall(bodyStmt)
                    else -> possiblyInlineFunctionBody(bodyStmt)
                }
            }
        }
        return noModifications
    }


    private fun isSimpleReturnExpression(expr: Expression): Boolean {
        return when (expr) {
            is NumericLiteral -> true
            is IdentifierReference -> true
            is PrefixExpression -> isSimpleReturnExpression(expr.expression)
            is BinaryExpression ->
                (expr.left is NumericLiteral || expr.left is IdentifierReference) &&
                        (expr.right is NumericLiteral || expr.right is IdentifierReference)
            else -> false
        }
    }

    /**
     * m68k-only predicate for multi-parameter inlining (v1: expression case only).
     * Allows any number of parameters but bounds the duplicated work instead:
     * single return expression, expression-tree depth <= MAX_DEPTH, total nodes
     * <= MAX_NODES, and total parameter occurrences <= MAX_PARAM_USES.
     * Numeric literals and constant identifiers count as free (cost 0).
     */
    private fun isFairlySimpleReturnExpression(expr: Expression, paramNames: Set<String>): Boolean {
        val maxDepth = 3
        val maxNodes = 12
        val maxParamUses = 6

        var nodes = 0
        var paramUses = 0
        var ok = true

        fun isFreeLeaf(ident: IdentifierReference): Boolean {
            // Constants count as free (usually already constant-folded to literals).
            if (ident.constValue(program) != null)
                return true
            val target = try {
                ident.targetStatement()
            } catch (_: Exception) {
                null
            }
            return target is VarDecl && target.type == VarDeclType.CONST
        }

        fun visit(e: Expression, depth: Int) {
            if (!ok)
                return
            if (depth > maxDepth) {
                ok = false
                return
            }
            when (e) {
                is NumericLiteral -> {
                    // free, costs no node budget
                }
                is IdentifierReference -> {
                    if (!isFreeLeaf(e)) {
                        nodes++
                        if (nodes > maxNodes) {
                            ok = false
                            return
                        }
                        if (e.nameInSource.lastOrNull() in paramNames) {
                            paramUses++
                            if (paramUses > maxParamUses)
                                ok = false
                        }
                    }
                }
                is PrefixExpression -> visit(e.expression, depth + 1)
                is BinaryExpression -> {
                    nodes++
                    if (nodes > maxNodes) {
                        ok = false
                        return
                    }
                    visit(e.left, depth + 1)
                    visit(e.right, depth + 1)
                }
                is TypecastExpression -> visit(e.expression, depth + 1)
                else -> ok = false
            }
        }

        visit(expr, 0)
        return ok
    }

    /**
     * Substitutes parameter references in a statement with argument values.
     */
    override fun after(assignment: Assignment, parent: Node): Iterable<AstModification> {
        // Handle multi-value assignments: split `a, b = func()` into separate assignments
        val multiTargets = assignment.target.multi ?: return noModifications
        val fcall = assignment.value as? FunctionCallExpression ?: return noModifications

        val sub = fcall.target.targetStatement(program.builtinFunctions) as? Subroutine
            ?: return noModifications

        // Only handle inlining if sub is marked as such and call site is okay
        if (!sub.inline) {
            maybeSuggestInlineKeyword(sub)
            return noModifications
        }
        if (!canInlineAtCallSite(sub, fcall))
            return noModifications

        val toInline = sub.statements.firstOrNull { it !is VarDecl || it.origin != VarDeclOrigin.SUBROUTINEPARAM } as? Return ?: return noModifications

        // Check return count matches target count
        if (toInline.values.size != multiTargets.size)
            return noModifications

        // Only allow simple return values to prevent code bloat on 6502
        if (options.compTarget.cpu.is6502 && !toInline.values.all { isSimpleReturnExpression(it) })
            return noModifications

        // Substitute parameters in all return values
        val substitutedReturn = substituteParameters(sub, fcall, toInline) as? Return
            ?: return noModifications

        // Create multiple single assignments, skipping void targets (they discard the value)
        val newAssignments = multiTargets.zip(substitutedReturn.values)
            .filter { (target, _) -> !target.void }
            .map { (target, value) ->
                Assignment(
                    target = AssignTarget(
                        identifier = target.identifier!!.copy(),
                        arrayindexed = null,
                        memoryAddress = null,
                        multi = null,
                        void = false,
                        position = target.position
                    ),
                    value = value.copy(),
                    origin = assignment.origin,
                    position = assignment.position
                )
            }

        // println(">>> INLINER: INLINED multi-return call to '${sub.name}' at ${assignment.position} (split into ${newAssignments.size} separate assignments)")
        sub.hasBeenInlined = true
        val scope = AnonymousScope(newAssignments.toMutableList(), assignment.position)
        return listOf(AstReplaceNode(assignment, scope, parent))
    }

    private fun substituteParameters(sub: Subroutine, fcall: IFunctionCall, node: Node): Node? {
        if (fcall.args.size != sub.parameters.size)
            return null
        val paramVarDecls = sub.parameters.map { param ->
            sub.statements.filterIsInstance<VarDecl>().find { it.origin == VarDeclOrigin.SUBROUTINEPARAM && it.name == param.name }
                ?: throw FatalAstException("parameter ${param.name} not found in subroutine ${sub.name}")
        }
        val paramMap: Map<VarDecl, Expression> = paramVarDecls.zip(fcall.args).associate { it.first to it.second }

        fun substitute(n: Node): Node {
            if (n is IdentifierReference) {
                val target = n.targetStatement(program.builtinFunctions)
                if (target is VarDecl) {
                    val arg = paramMap[target]
                    if (arg != null) return arg.copy()
                }
            }

            return when (n) {
                is BinaryExpression -> BinaryExpression(substitute(n.left) as Expression, n.operator, substitute(n.right) as Expression, n.position)
                is ContainmentCheck -> ContainmentCheck(substitute(n.element) as Expression, substitute(n.iterable) as Expression, n.position)
                is RangeExpression -> RangeExpression(substitute(n.from) as Expression, substitute(n.to) as Expression, substitute(n.step) as Expression, n.position)
                is PrefixExpression -> PrefixExpression(n.operator, substitute(n.expression) as Expression, n.position)
                is DirectMemoryRead -> DirectMemoryRead(substitute(n.addressExpression) as Expression, n.position)
                is PtrDereference -> {
                    // chain[0] is the base variable; when it names a parameter, splice the
                    // argument's identifier path in front of the field segments (the same
                    // pattern as alias un-rewriting in LiteralsToAutoVarsAndRecombineIdentifiers).
                    val baseTarget = n.firstTarget()
                    if (baseTarget is VarDecl && baseTarget in paramMap) {
                        val arg = paramMap[baseTarget]!!
                        if (arg is IdentifierReference)
                            PtrDereference(arg.nameInSource + n.chain.drop(1), n.derefLast, n.position)
                        else throw CannotInlineException()
                    } else n.copy()
                }
                is ArrayIndexedPtrDereference -> {
                    val headName = n.chain.firstOrNull()?.first
                    val baseTarget = headName?.let { n.definingScope.lookup(it) }
                    val tail = n.chain.drop(1).map { elem ->
                        elem.first to elem.second?.let { ArrayIndex(substitute(it.indexExpr) as Expression, it.position) }
                    }
                    if (baseTarget is VarDecl && baseTarget in paramMap) {
                        val arg = paramMap[baseTarget]!!
                        if (arg is IdentifierReference && n.chain.first().second == null)
                            ArrayIndexedPtrDereference(arg.nameInSource.map { it to (null as ArrayIndex?) } + tail, n.derefLast, n.position)
                        else throw CannotInlineException()
                    } else {
                        val head = n.chain.firstOrNull()
                            ?.let { elem -> elem.first to elem.second?.let { ArrayIndex(substitute(it.indexExpr) as Expression, it.position) } }
                        ArrayIndexedPtrDereference(listOfNotNull(head) + tail, n.derefLast, n.position)
                    }
                }
                is ArrayIndexedExpression -> ArrayIndexedExpression(
                    n.plainarrayvar?.let {
                        val subId = substitute(it)
                        if (subId !is IdentifierReference) throw CannotInlineException()
                        subId
                    },
                    n.nestedArray?.let { substitute(it) as ArrayIndexedExpression },
                    n.pointerderef?.let { substitute(it) as PtrDereference },
                    substitute(n.indexer) as ArrayIndex,
                    n.position
                )
                is ArrayIndex -> ArrayIndex(substitute(n.indexExpr) as Expression, n.position)
                is Return -> Return(n.values.map { substitute(it) as Expression }.toTypedArray(), n.position)
                is Assignment -> {
                    val newTarget = n.target.copy()
                    newTarget.identifier = n.target.identifier?.let {
                        val subId = substitute(it)
                        if (subId !is IdentifierReference) throw CannotInlineException()
                        subId
                    }
                    newTarget.memoryAddress = n.target.memoryAddress?.let { DirectMemoryWrite(substitute(it.addressExpression) as Expression, it.position) }
                    newTarget.arrayindexed = n.target.arrayindexed?.let { substitute(it) as ArrayIndexedExpression }
                    newTarget.pointerDereference = n.target.pointerDereference?.let { substitute(it) as PtrDereference }
                    newTarget.arrayIndexedDereference = n.target.arrayIndexedDereference?.let {
                        ArrayIndexedPtrDereference(
                            it.chain.map { (name, index) -> name to index?.let { substitute(it) as ArrayIndex } },
                            it.derefLast,
                            it.position
                        )
                    }

                    Assignment(
                        newTarget,
                        substitute(n.value) as Expression,
                        n.origin,
                        n.position
                    )
                }
                is FunctionCallExpression -> FunctionCallExpression(
                    substitute(n.target).let {
                        if (it !is IdentifierReference) throw CannotInlineException()
                        it
                    },
                    n.args.map { substitute(it) as Expression }.toMutableList(),
                    n.position
                )
                is FunctionCallStatement -> FunctionCallStatement(
                    substitute(n.target).let {
                        if (it !is IdentifierReference) throw CannotInlineException()
                        it
                    },
                    n.args.map { substitute(it) as Expression }.toMutableList(),
                    n.void,
                    n.position
                )
                is AnonymousScope -> AnonymousScope(
                    n.statements.map { substitute(it) as Statement }.toMutableList(),
                    n.position
                )
                is Jump -> Jump(substitute(n.target) as Expression, n.position)
                is TypecastExpression -> TypecastExpression(substitute(n.expression) as Expression, n.type, n.implicit, n.position)
                is AddressOf -> AddressOf(
                    n.identifier?.let {
                        val subId = substitute(it)
                        if (subId !is IdentifierReference) throw CannotInlineException()
                        subId
                    },
                    n.arrayIndex?.let { substitute(it) as ArrayIndex },
                    n.dereference?.let { substitute(it) as PtrDereference },
                    n.msb,
                    n.typed,
                    n.position
                )
                else -> n.copy()
            }
        }

        return try {
            substitute(node)
        } catch (_: CannotInlineException) {
            null
        }
    }
}
