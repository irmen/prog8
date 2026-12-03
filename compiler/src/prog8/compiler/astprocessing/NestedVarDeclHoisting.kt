package prog8.compiler.astprocessing

import prog8.ast.*
import prog8.ast.expressions.*
import prog8.ast.statements.*
import prog8.ast.walk.*


// An AnonymousScope is not a declaration scope: vardecls inside it belong to the enclosing
// subroutine or block. This pass moves them there and leaves an initialization assignment
// in place. AstPreprocessor runs it once for source-written nested declarations; the AST
// rewriter passes (desugarer, optimizers) run later and may introduce new auto-vardecls
// into nested scopes, so VariousCleanups re-applies the same hoisting before enforcing
// the "no vardecls in nested scopes" invariant.
internal object NestedVarDeclHoisting {

    fun modifications(scope: AnonymousScope, parent: Node, program: Program): List<AstModification> {
        val vars = scope.statements.filterIsInstance<VarDecl>()
        val parentscope = scope.definingScope
        if(vars.isEmpty() || parentscope === parent) {
            return emptyList()
        }

        val movements = mutableListOf<AstModification>()
        val replacements = mutableListOf<AstModification>()
        var lastMoved: VarDecl? = null

        fun insertAtDeclScope(declToInsert: VarDecl) {
            // chain the insertions so the relative order of the moved declarations is preserved
            val prev = lastMoved
            movements.add(if(prev == null) AstInsert.first(parentscope, declToInsert)
                          else AstInsert.after(prev, declToInsert, parentscope))
            lastMoved = declToInsert
        }

        for(decl in vars) {
            if(decl.type != VarDeclType.VAR) {
                insertAtDeclScope(decl)
                replacements.add(AstRemove(decl, scope))
            } else {
                val declToInsert: VarDecl
                if(decl.names.size>1) {
                    // we need to handle multi-decl here too, the desugarer maybe has not processed it here yet...
                    if(decl.value!=null) {
                        // only use a multi-value assignment if the initializer is a function call with multiple
                        // return values, so that the call is only performed once. Otherwise (e.g. a constant
                        // initializer) we have to fall back to individual assignments.
                        val fcall = decl.value as? IFunctionCall
                        val fcallTarget = fcall?.target?.targetSubroutine()
                        val isBuiltinMultiReturn = fcall?.target?.let { target ->
                            val name = target.nameInSource.singleOrNull()
                            name != null && name in program.builtinFunctions.names &&
                                    program.builtinFunctions.returnTypes(name).size > 1
                        } ?: false
                        if(fcallTarget!=null || isBuiltinMultiReturn) {
                            val variables = decl.names.map { name ->
                                AssignTarget(
                                    IdentifierReference(listOf(name), decl.position),
                                    null,
                                    null,
                                    null,
                                    false,
                                    position = decl.position
                                )
                            }
                            val assign = Assignment(
                                AssignTarget(null, null, null, variables, false, position = decl.position),
                                decl.value!!,
                                AssignmentOrigin.VARINIT,
                                decl.position
                            )
                            replacements.add(AstInsert.after(decl, assign, scope))
                        } else {
                            decl.names.forEach { name ->
                                val target = AssignTarget(
                                    IdentifierReference(listOf(name), decl.position),
                                    null,
                                    null,
                                    null,
                                    false,
                                    position = decl.position
                                )
                                val assign = Assignment(target, decl.value!!.copy(), AssignmentOrigin.VARINIT, decl.position)
                                replacements.add(AstInsert.after(decl, assign, scope))
                            }
                        }
                        replacements.add(AstRemove(decl, scope))
                        decl.value = null
                        decl.allowInitializeWithZero = false
                        declToInsert = decl
                    } else {
                        // just move it to the defining scope
                        replacements.add(AstRemove(decl, scope))
                        declToInsert = decl
                    }
                } else {
                    // handle declaration of a single variable
                    if(decl.value!=null && !decl.datatype.isIterable) {
                        val target = AssignTarget(
                            IdentifierReference(listOf(decl.name), decl.position),
                            null,
                            null,
                            null,
                            false,
                            position = decl.position
                        )
                        val assign = Assignment(target, decl.value!!, AssignmentOrigin.VARINIT, decl.position)
                        replacements.add(AstReplaceNode(decl, assign, scope))
                        decl.value = null
                        decl.allowInitializeWithZero = false
                        declToInsert = decl.copy()
                    } else {
                        replacements.add(AstRemove(decl, scope))
                        declToInsert = decl
                    }
                }
                insertAtDeclScope(declToInsert)
            }
        }
        return movements + replacements
    }
}
