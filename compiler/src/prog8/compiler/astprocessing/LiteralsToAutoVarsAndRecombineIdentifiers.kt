package prog8.compiler.astprocessing

import prog8.ast.*
import prog8.ast.expressions.*
import prog8.ast.statements.*
import prog8.ast.walk.*
import prog8.code.ast.PtContainmentCheck
import prog8.code.core.BaseDataType
import prog8.code.core.IErrorReporter


internal class LiteralsToAutoVarsAndRecombineIdentifiers(private val program: Program, private val errors: IErrorReporter) : AstWalker() {

    override fun after(string: StringLiteral, parent: Node): Iterable<AstModification> {
        if(string.parent !is VarDecl && string.parent !is WhenChoice) {
            val binExpr = string.parent as? BinaryExpression
            if(binExpr!=null &&(binExpr.operator=="+" || binExpr.operator=="*"))
                return noModifications // allow string concatenation or repeats later, based on just string literals

            // replace the literal string by an identifier reference to the interned string
            val parentFunc = (string.parent as? IFunctionCall)?.target
            if(parentFunc!=null) {
                val parentCall = string.parent as? IFunctionCall
                if(parentCall!=null && (parentCall.isMemoryCall || parentCall.isMemoryRefCall)) {
                    // memory() builtin function just uses the string as a label name
                    return noModifications
                }
            }

            // String literal used to initialize a sized ubyte/byte array field in a struct initializer:
            // convert to an ArrayLiteral of byte values using C-style semantics
            // (encoded string bytes padded with zero bytes up to arraySize; an implicit 0
            // terminator is included only when the string is shorter than the array).
            // The struct initializer may be a StaticStructInitializer directly (typed form:
            // ^^Struct : [...] ) or an ArrayLiteral that is the value of a VarDecl of a struct
            // pointer (inferred form: ^^Struct x = [...]).
            val structFieldInfo = findStructFieldForStringLiteral(string)
            if(structFieldInfo != null) {
                val [_, field] = structFieldInfo
                val baseDt = when {
                    field.type.isUnsignedByteArray -> BaseDataType.UBYTE
                    field.type.isSignedByteArray -> BaseDataType.BYTE
                    else -> null
                }
                if(baseDt != null) {
                    val arraySize = field.arraySize?.indexExpr?.constValue(program)?.number?.toInt() ?: return noModifications
                    val encoded = program.target.encodeString(string.value, string.encoding)
                    if(encoded.size > arraySize) {
                        errors.err("string literal (${encoded.size} bytes) does not fit in ${baseDt.name.lowercase()} array field '${field.name}' of size $arraySize", string.position)
                        return noModifications
                    }
                    // Pad with zero bytes to fill the rest of the array. The trailing zeros act as
                    // an implicit 0 terminator when the string was shorter than the array.
                    val padded = encoded + List(arraySize - encoded.size) { 0u.toUByte() }
                    val arrayLit = stringToByteArrayLiteral(string, padded, baseDt)
                    if(arrayLit == null) {
                        errors.err("string literal contains bytes > 127 which do not fit in the signed byte array field '${field.name}'", string.position)
                        return noModifications
                    }
                    return listOf(AstReplaceNode(string, arrayLit, parent))
                }
            }

            val isInStruct = findParentNode<StaticStructInitializer>(string) != null
            val scopedName = program.internString(string, deduplicate = !isInStruct)
            val identifier = IdentifierReference(scopedName, string.position)
            return listOf(AstReplaceNode(string, identifier, parent))
        }
        return noModifications
    }

    // Returns (StructDecl, target StructField) if this string literal occupies the position of
    // a struct initializer argument, else null. Caller still has to verify the field is a
    // ubyte/byte array.
    private fun findStructFieldForStringLiteral(string: StringLiteral): Pair<StructDecl, StructField>? {
        // Typed form: ^^Struct : ["abc", ...]
        val structInit = findParentNode<StaticStructInitializer>(string)
        if(structInit != null) {
            val struct = structInit.structname.targetStructDecl() ?: return null
            val idx = structInit.args.indexOf(string)
            return struct.fields.getOrNull(idx)?.let { struct to it }
        }
        // Inferred form: ^^Struct x = [..., "abc", ...]  (the outer ArrayLiteral becomes a StaticStructInitializer)
        val outerArray = string.parent as? ArrayLiteral ?: return null
        val vardecl = outerArray.parent as? VarDecl ?: return null
        val dt = vardecl.datatype
        val struct = when {
            dt.isPointerArray -> dt.elementType().subType as? StructDecl
            dt.isPointer -> dt.subType as? StructDecl
            else -> null
        } ?: return null
        val idx = outerArray.value.indexOf(string)
        return struct.fields.getOrNull(idx)?.let { struct to it }
    }

    private fun stringToByteArrayLiteral(string: StringLiteral, bytes: List<UByte>, baseDt: BaseDataType): ArrayLiteral? {
        if(baseDt == BaseDataType.BYTE && bytes.any { it.toInt() > 127 })
            return null
        val elements: Array<Expression> = bytes.map {
            NumericLiteral(baseDt, if(baseDt == BaseDataType.BYTE) it.toByte().toDouble() else it.toDouble(), string.position)
        }.toTypedArray()
        return ArrayLiteral(InferredTypes.InferredType.unknown(), elements, string.position)
    }



    override fun after(array: ArrayLiteral, parent: Node): Iterable<AstModification> {
        if (findParentNode<StaticStructInitializer>(array) != null) return noModifications
        if (findParentNode<ArrayLiteral>(array) != null) return noModifications

        val vardecl = array.parent as? VarDecl
        if(vardecl!=null) {
            // adjust the datatype of the array (to an educated guess from the vardecl type)
            val arrayDt = array.type
            if(!(arrayDt istype vardecl.datatype)) {
                val cast = array.cast(vardecl.datatype, program.target)
                if(cast!=null && cast !== array)
                    return listOf(AstReplaceNode(vardecl.value!!, cast, vardecl))
            }
        } else {
            val arrayDt = array.guessDatatype(program)
            if(arrayDt.isUnknown)
                return noModifications
            val elementDt = arrayDt.getOrUndef().elementType()
            val maxSize = when {
                elementDt.isByteOrBool -> PtContainmentCheck.MAX_SIZE_FOR_INLINE_CHECKS_BYTE
                elementDt.isWord -> PtContainmentCheck.MAX_SIZE_FOR_INLINE_CHECKS_WORD
                else -> 0
            }
            if(parent is ContainmentCheck && array.value.size <= maxSize) {
                // keep the array in the containmentcheck inline
                return noModifications
            }
            if(arrayDt.isKnown) {
                if((array.parent as? BinaryExpression)?.operator!="*") {
                    val parentAssign = parent as? Assignment
                    val targetDt = parentAssign?.target?.inferType(program) ?: arrayDt
                    // turn the array literal it into an identifier reference
                    val litval2 = array.cast(targetDt.getOrUndef(), program.target)
                    if (litval2 != null) {
                        val vardecl2 = VarDecl.createAuto(litval2, program.target)
                        val identifier = IdentifierReference(listOf(vardecl2.name), vardecl2.position)
                        return listOf(
                            AstReplaceNode(array, identifier, parent),
                            AstInsert.first(array.definingScope, vardecl2)
                        )
                    }
                }
            }
        }

        return noModifications
    }

    override fun after(decl: VarDecl, parent: Node): Iterable<AstModification> {
        if(decl.names.size>1) {

            val fcall = decl.value as? IFunctionCall
            val fcallTarget = fcall?.target?.targetSubroutine()
            val isBuiltinMultiReturn = fcall?.target?.let { target ->
                val name = target.nameInSource.singleOrNull()
                name != null && name in program.builtinFunctions.names && program.builtinFunctions.returnTypes(name).size > 1
            } ?: false
            if(fcallTarget!=null || isBuiltinMultiReturn) {
                // ubyte a,b,c = multi() --> ubyte a,b,c / a,b,c = multi()
                // also handles builtin functions that return multiple values (like divmod)
                val modifications = mutableListOf<AstModification>()
                val variables = decl.names.map {
                    AssignTarget(
                        IdentifierReference(listOf(it), decl.position),
                        null,
                        null,
                        null,
                        false,
                        position = decl.position
                    )
                }
                val multiassignFuncCall = Assignment(AssignTarget(
                    null,
                    null,
                    null,
                    variables,
                    false,
                    position = decl.position
                ), decl.value!!, AssignmentOrigin.VARINIT, decl.position)
                decl.value = null
                modifications += AstInsert.after(decl, multiassignFuncCall, parent as IStatementContainer)
                return modifications
            }

            // note: the desugaring of a multi-variable vardecl has to be done here
            // and not in CodeDesugarer, that one is too late (identifiers can't be found otherwise)
            if(!decl.datatype.isNumericOrBool && !decl.datatype.isPointer && !decl.datatype.isStructInstance)
                errors.err("cannot multi declare variables of this type", decl.position)
            if(decl.alignment != 0u) {
                errors.err("only single variable declarations can have alignment", decl.position)
                return noModifications
            }

            if(errors.noErrors()) {
                // desugar into individual vardecl per name.
                return decl.desugarMultiDecl().map {
                    AstInsert.before(decl, it, parent as IStatementContainer)
                } + AstRemove(decl, parent as IStatementContainer)
            }
        }
        return noModifications
    }

    override fun after(identifier: IdentifierReference, parent: Node): Iterable<AstModification> {
        val target = identifier.targetStatement(program.builtinFunctions)

        if(target is StructFieldRef) {
            if(parent is ForLoop && parent.loopVar === identifier) {
                errors.err("for loop variable must be a variable, not a struct field", identifier.position)
                return noModifications
            }
            // replace a.b.c.d   by  a^^.b^^.c^^.d
            // but only if we're not part of an alias or a binary expression with '.' operator (those are handled elsewhere)
            if(parent !is Alias && (parent !is BinaryExpression || parent.operator != ".")) {
                val chain = identifier.nameInSource
                val deref = PtrDereference(chain, false, identifier.position)
                return listOf(AstReplaceNode(identifier, deref, parent))
            }
        }

        if(identifier.nameInSource.size>1) {
            // First component might be an alias
            val tgt2 = identifier.definingScope.lookup(identifier.nameInSource[0]) as? Alias
            if(tgt2!=null && parent !is Alias) {
                val aliasBlock = findParentNode<Block>(tgt2)
                if(aliasBlock!=null) {
                    val hasPrivateSymbolsOption = "private_symbols" in aliasBlock.options()
                            || (aliasBlock.parent is Module && "private_symbols" in (aliasBlock.parent as Module).options())
                    if(hasPrivateSymbolsOption) {
                        if(tgt2.visibility != Visibility.PUBLIC) {
                            val referencingBlock = findParentNode<Block>(identifier)
                            if(referencingBlock!=null && referencingBlock!==aliasBlock) {
                                errors.err("cannot access alias '${tgt2.alias}' from outside its block (not public)", identifier.position)
                                return noModifications
                            }
                        }
                    } else {
                        if(tgt2.visibility == Visibility.PRIVATE) {
                            val referencingBlock = findParentNode<Block>(identifier)
                            if(referencingBlock!=null && referencingBlock!==aliasBlock) {
                                errors.err("cannot access private alias '${tgt2.alias}' from outside its block", identifier.position)
                                return noModifications
                            }
                        }
                    }
                }
                val aliasTarget = resolveAliasTarget(tgt2)
                if(aliasTarget != null) {
                    val actual = when(aliasTarget) {
                        is INamedStatement -> IdentifierReference(aliasTarget.scopedName + identifier.nameInSource.drop(1), identifier.position)
                        else -> IdentifierReference(tgt2.target.nameInSource + identifier.nameInSource.drop(1), identifier.position)
                    }
                    return listOf(AstReplaceNode(identifier, actual, parent))
                }
            }
        }

        if(target is Alias && parent !is Alias) {
            val aliasBlock = findParentNode<Block>(target)
            if(aliasBlock!=null) {
                val hasPrivateSymbolsOption = "private_symbols" in aliasBlock.options()
                        || (aliasBlock.parent is Module && "private_symbols" in (aliasBlock.parent as Module).options())
                if(hasPrivateSymbolsOption) {
                    if(target.visibility != Visibility.PUBLIC) {
                        val referencingBlock = findParentNode<Block>(identifier)
                        if(referencingBlock!=null && referencingBlock!==aliasBlock) {
                            errors.err("cannot access alias '${target.alias}' from outside its block (not public)", identifier.position)
                            return noModifications
                        }
                    }
                } else {
                    if(target.visibility == Visibility.PRIVATE) {
                        val referencingBlock = findParentNode<Block>(identifier)
                        if(referencingBlock!=null && referencingBlock!==aliasBlock) {
                            errors.err("cannot access private alias '${target.alias}' from outside its block", identifier.position)
                            return noModifications
                        }
                    }
                }
            }
            val targetStatement = resolveAliasTarget(target) ?: return noModifications  // alias loop or unresolved
            val replacement: IdentifierReference =
                when (targetStatement) {
                    is StructFieldRef -> {
                        target.target.copy(position = identifier.position)
                    }
                    is VarDecl -> {
                        val scoped = if (targetStatement.names.isNotEmpty()) {
                            (targetStatement.parent as INamedStatement).scopedName + target.target.nameInSource.last()
                        } else {
                            (targetStatement as INamedStatement).scopedName
                        }
                        require(scoped.last() != "<multiple>")
                        IdentifierReference(scoped, identifier.position)
                    }
                    is BuiltinFunctionPlaceholder -> {
                        IdentifierReference(listOf(targetStatement.name), identifier.position)
                    }
                    else -> {
                        val scoped = (targetStatement as INamedStatement).scopedName
                        require(scoped.last() != "<multiple>")
                        IdentifierReference(scoped, identifier.position)
                    }
                }

            return listOf(AstReplaceNode(identifier, replacement, parent))
        }
        return noModifications
    }

    override fun after(expr: BinaryExpression, parent: Node): Iterable<AstModification> {
        if(expr.operator==".") {
            val leftIdent = expr.left as? IdentifierReference
            val rightIndex = expr.right as? ArrayIndexedExpression
            if (leftIdent != null && rightIndex != null) {
                // maybe recombine   IDENTIFIER . ARRAY[IDX]  -->  COMBINEDIDENTIFIER[IDX]
                val leftTarget = leftIdent.targetStatement(program.builtinFunctions)
                if(leftTarget==null || leftTarget !is StructDecl) {
                    if(rightIndex.plainarrayvar!=null) {
                        val combinedName = leftIdent.nameInSource + rightIndex.plainarrayvar!!.nameInSource
                        val combined = IdentifierReference(combinedName, leftIdent.position)
                        val indexer = ArrayIndexedExpression(combined, null, null, rightIndex.indexer, leftIdent.position)
                        return listOf(AstReplaceNode(expr, indexer, parent))
                    } else {
                        throw FatalAstException("didn't expect pointer[idx] in this phase already")
                    }
                }
            }
        }
        return noModifications
    }

    override fun after(deref: PtrDereference, parent: Node): Iterable<AstModification> {
        if(deref.chain.isEmpty()) return emptyList()
        val tgt2 = deref.definingScope.lookup(deref.chain[0]) as? Alias
        if(tgt2!=null && parent !is Alias) {
            val aliasBlock = findParentNode<Block>(tgt2)
            if(aliasBlock!=null) {
                val hasPrivateSymbolsOption = "private_symbols" in aliasBlock.options()
                        || (aliasBlock.parent is Module && "private_symbols" in (aliasBlock.parent as Module).options())
                if(hasPrivateSymbolsOption) {
                    if(tgt2.visibility != Visibility.PUBLIC) {
                        val referencingBlock = findParentNode<Block>(deref)
                        if(referencingBlock!=null && referencingBlock!==aliasBlock) {
                            errors.err("cannot access alias '${tgt2.alias}' from outside its block (not public)", deref.position)
                            return noModifications
                        }
                    }
                } else {
                    if(tgt2.visibility == Visibility.PRIVATE) {
                        val referencingBlock = findParentNode<Block>(deref)
                        if(referencingBlock!=null && referencingBlock!==aliasBlock) {
                            errors.err("cannot access private alias '${tgt2.alias}' from outside its block", deref.position)
                            return noModifications
                        }
                    }
                }
            }
            val aliasTarget = resolveAliasTarget(tgt2)
            if(aliasTarget != null) {
                val unaliased = when(aliasTarget) {
                    is INamedStatement -> PtrDereference(aliasTarget.scopedName + deref.chain.drop(1), deref.derefLast, deref.position)
                    else -> PtrDereference(tgt2.target.nameInSource + deref.chain.drop(1), deref.derefLast, deref.position)
                }
                return listOf(AstReplaceNode(deref, unaliased, parent))
            }
        }
        return noModifications
    }

    /** Follows alias chains, returns null on loop or unresolved. */
    private fun resolveAliasTarget(alias: Alias): Statement? {
        var currentAlias = alias
        val visited = mutableSetOf<String>()
        var hops = 0
        val maxHops = 100

        while (hops < maxHops) {
            val aliasKey = currentAlias.alias + "->" + currentAlias.target.nameInSource.joinToString(".")
            if (aliasKey in visited) {
                return null  // alias loop detected
            }
            visited.add(aliasKey)

            val target = currentAlias.target.targetStatement(program.builtinFunctions) ?: return null
            if (target !is Alias) {
                return target  // resolved to non-alias
            }
            currentAlias = target
            hops++
        }
        return null  // likely loop
    }
}
