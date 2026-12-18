package prog8.compiler.astprocessing

import prog8.ast.FatalAstException
import prog8.ast.IFunctionCall
import prog8.ast.Node
import prog8.ast.Program
import prog8.ast.expressions.*
import prog8.ast.statements.*
import prog8.ast.walk.AstModification
import prog8.ast.walk.AstReplaceNode
import prog8.ast.walk.AstWalker
import prog8.code.core.*
import kotlin.math.sign


class TypecastsAdder(val program: Program, val options: CompilationOptions, val errors: IErrorReporter) : AstWalker() {
    /*
     * Make sure any value assignments get the proper type casts if needed to cast them into the target variable's type.
     * (this includes function call arguments and struct initializer arguments)
     */

    override fun after(decl: VarDecl, parent: Node): Iterable<AstModification> {
        val declValue = decl.value
        if(decl.type== VarDeclType.VAR && declValue!=null) {

            if(declValue is ArrayLiteral && declValue.type.isUnknown) {
                var guessed = declValue.inferType(program)
                if(guessed.isKnown) {
                    if(decl.datatype.isWordArray && guessed.getOrUndef().isWordArray) {
                        // just follow the type of the vardecl
                        guessed = InferredTypes.knownFor(decl.datatype)
                    }
                    val typedArray = ArrayLiteral(guessed, declValue.value, declValue.position)
                    return listOf(AstReplaceNode(declValue, typedArray, decl))
                }
            }


            val valueDt = declValue.inferType(program)
            if(!(valueDt istype decl.datatype)) {

                if(valueDt.isInteger && decl.isArray) {
                    if(decl.datatype.isBoolArray) {
                        val integer = declValue.constValue(program)?.number
                        if(integer!=null) {
                            val num = NumericLiteral(BaseDataType.BOOL, if(integer==0.0) 0.0 else 1.0, declValue.position)
                            num.parent = decl
                            decl.value = num
                        }
                    } else {
                        return noModifications
                    }
                }
                if(valueDt.isArray && decl.isArray) {
                    // if the only difference in their array types is split vs non-split word arrays,
                    // we accept that (a cleanup of this is done elsewhere)
                    if(valueDt.getOrUndef().isWordArray && decl.datatype.isWordArray) {
                        val valueIsSplit = valueDt.getOrUndef().isSplitWordArray(options.compTarget)
                        val declIsSplit = decl.datatype.isSplitWordArray(options.compTarget)
                        if (valueIsSplit != declIsSplit) {
                            return noModifications
                        }
                    }
                }

                // don't add a typecast if the initializer value is inherently not assignable
                if(valueDt isNotAssignableTo decl.datatype)
                    return noModifications

                // uwords are allowed to be assigned to pointers as initialization value without a cast
                if(decl.datatype.isPointer && valueDt.isUnsignedWord) {
                    if(options.compTarget.POINTER_MEM_SIZE > 2u) {
                        // On 32-bit targets, widen the word value to long for the pointer assignment
                        if(declValue is NumericLiteral) {
                            val widened = NumericLiteral(BaseDataType.LONG, declValue.number, declValue.position)
                            widened.parent = decl
                            decl.value = widened
                        }
                    }
                    return noModifications
                }

                val modifications = mutableListOf<AstModification>()
                addTypecastOrCastedValueModification(modifications, declValue, decl.datatype, decl)
                return modifications
            }
        }
        return noModifications
    }

    override fun after(expr: BinaryExpression, parent: Node): Iterable<AstModification> {
        if(expr.operator==".")
            return noModifications

        val leftDt = expr.left.inferType(program)
        val rightDt = expr.right.inferType(program)
        val leftCv = expr.left.constValue(program)
        val rightCv = expr.right.constValue(program)

        if(leftDt.isKnown && rightDt.isKnown) {

            if(expr.operator=="<<" && leftDt.isBytes) {
                // uword/ulong ww = 1 << shift    -->  make the '1' a word (or long) constant
                val leftConst = expr.left.constValue(program)
                if(leftConst!=null) {
                    val leftConstAsWord =
                        if(leftDt issimpletype BaseDataType.UBYTE)
                            NumericLiteral(BaseDataType.UWORD, leftConst.number, leftConst.position)
                        else
                            NumericLiteral(BaseDataType.WORD, leftConst.number, leftConst.position)
                    val leftConstAsLong = NumericLiteral(BaseDataType.LONG, leftConst.number, leftConst.position)
                    val modifications = mutableListOf<AstModification>()
                    if (parent is Assignment) {
                        if (parent.target.inferType(program).isWords) {
                            modifications += AstReplaceNode(expr.left, leftConstAsWord, expr)
                        }
                        else if (parent.target.inferType(program).isLong) {
                            modifications += AstReplaceNode(expr.left, leftConstAsLong, expr)
                        }
                    } else if (parent is TypecastExpression && parent.type.isUnsignedWord && parent.parent is Assignment) {
                        val assign = parent.parent as Assignment
                        if (assign.target.inferType(program).isWords) {
                            modifications += AstReplaceNode(expr.left, leftConstAsWord, expr)
                        }
                        else if (assign.target.inferType(program).isLong) {
                            modifications += AstReplaceNode(expr.left, leftConstAsLong, expr)
                        }
                    }
                    if(modifications.isNotEmpty())
                        return modifications
                }
            }

            if(leftDt!=rightDt) {
                // convert a negative operand for bitwise operator to the 2's complement positive number instead
                if(expr.operator in BitwiseOperators && leftDt.isInteger && rightDt.isInteger) {
                    if(leftCv!=null && leftCv.number<0) {
                        val value = if(rightDt.isBytes) 256+leftCv.number else 65536+leftCv.number
                        return listOf(AstReplaceNode(
                            expr.left,
                            NumericLiteral(rightDt.getOrUndef().base, value, expr.left.position),
                            expr))
                    }
                    if(rightCv!=null && rightCv.number<0) {
                        val value = if(leftDt.isBytes) 256+rightCv.number else if(leftDt.isWords) 65536+rightCv.number else (0x100000000L+rightCv.number).toLong().toInt().toDouble()
                        return listOf(AstReplaceNode(
                            expr.right,
                            NumericLiteral(leftDt.getOrUndef().base, value, expr.right.position),
                            expr))
                    }

                    if(leftDt issimpletype BaseDataType.BYTE && (rightDt issimpletype BaseDataType.UBYTE || rightDt issimpletype BaseDataType.UWORD)) {
                        // cast left to unsigned
                        val cast = TypecastExpression(expr.left, rightDt.getOrUndef(), true, expr.left.position)
                        return listOf(AstReplaceNode(expr.left, cast, expr))
                    }
                    if(leftDt issimpletype BaseDataType.WORD && (rightDt issimpletype BaseDataType.UBYTE || rightDt issimpletype BaseDataType.UWORD)) {
                        // cast left to unsigned word. Cast right to unsigned word if it is ubyte
                        val mods = mutableListOf<AstModification>()
                        val cast = TypecastExpression(expr.left, DataType.UWORD, true, expr.left.position)
                        mods += AstReplaceNode(expr.left, cast, expr)
                        if(rightDt issimpletype BaseDataType.UBYTE) {
                            mods += AstReplaceNode(expr.right,
                                TypecastExpression(expr.right, DataType.UWORD, true, expr.right.position),
                                expr)
                        }
                        return mods
                    }
                    if(rightDt issimpletype BaseDataType.BYTE && (leftDt issimpletype BaseDataType.UBYTE || leftDt issimpletype BaseDataType.UWORD)) {
                        // cast right to unsigned
                        val cast = TypecastExpression(expr.right, leftDt.getOrUndef(), true, expr.right.position)
                        return listOf(AstReplaceNode(expr.right, cast, expr))
                    }
                    if(rightDt issimpletype BaseDataType.WORD && (leftDt issimpletype BaseDataType.UBYTE || leftDt issimpletype BaseDataType.UWORD)) {
                        // cast right to unsigned word. Cast left to unsigned word if it is ubyte
                        val mods = mutableListOf<AstModification>()
                        val cast = TypecastExpression(expr.right, DataType.UWORD, true, expr.right.position)
                        mods += AstReplaceNode(expr.right, cast, expr)
                        if(leftDt issimpletype BaseDataType.UBYTE) {
                            mods += AstReplaceNode(expr.left,
                                TypecastExpression(expr.left, DataType.UWORD, true, expr.left.position),
                                expr)
                        }
                        return mods
                    }
                }


                if((expr.operator!="<<" && expr.operator!=">>") || !leftDt.isInteger || !rightDt.isBytes) {
                    // determine common datatype and add typecast as required to make left and right equal types
                    // don't do this for pointer - pointer, that has its own semantics
                    if(leftDt.isPointer && rightDt.isPointer)
                        return noModifications
                    val [commonDt, toFix] = BinaryExpression.commonDatatype(leftDt.getOrUndef(), rightDt.getOrUndef(), expr.left, expr.right)
                    if(toFix!=null) {
                        if(commonDt.isBool) {
                            // don't automatically cast to bool
                            errors.err("left and right operands aren't the same type: $leftDt vs $rightDt", expr.position)
                        } else {
                            val modifications = mutableListOf<AstModification>()
                            when {
                                toFix===expr.left -> addTypecastOrCastedValueModification(modifications, expr.left, commonDt, expr)
                                toFix===expr.right -> addTypecastOrCastedValueModification(modifications, expr.right, commonDt, expr)
                                else -> throw FatalAstException("confused binary expression side")
                            }
                            return modifications
                        }
                    }
                }

                // comparison of a pointer with a number treats the pointer as its numeric type
                // (uword on 6502, long on m68k); the other operand gets cast to match.
                 if(expr.operator in ComparisonOperators) {
                    val pointerNumericType = options.compTarget.pointerType
                    val pointerNumericBasetype = options.compTarget.pointerBaseType
                    // on 32-bit pointer targets, comparing a pointer with a uword value requires an explicit
                    // typecast; leave the operands alone so the checker reports it instead of widening both
                    if(options.compTarget.POINTER_MEM_SIZE > 2u) {
                        val leftIsWordValue = leftDt.isUnsignedWord && expr.left !is NumericLiteral
                        val rightIsWordValue = rightDt.isUnsignedWord && expr.right !is NumericLiteral
                        if(leftDt.isPointer && rightIsWordValue || rightDt.isPointer && leftIsWordValue)
                            return noModifications
                    }
                    val modifications = mutableListOf<AstModification>()
                    if(leftDt.isNumeric && rightDt.isPointer) {
                        val cast = TypecastExpression(expr.right, pointerNumericType, true, expr.right.position)
                        modifications += AstReplaceNode(expr.right, cast, expr)
                        if(leftDt.getOrUndef().base != pointerNumericBasetype && leftDt isAssignableTo InferredTypes.knownFor(pointerNumericBasetype)) {
                            val cast2 = TypecastExpression(expr.left, pointerNumericType, true, expr.left.position)
                            modifications += AstReplaceNode(expr.left, cast2, expr)
                        }
                    }
                    else if(leftDt.isPointer && rightDt.isNumeric) {
                        val cast = TypecastExpression(expr.left, pointerNumericType, true, expr.left.position)
                        modifications += AstReplaceNode(expr.left, cast, expr)
                        if(rightDt.getOrUndef().base != pointerNumericBasetype && rightDt isAssignableTo InferredTypes.knownFor(pointerNumericBasetype)) {
                            val cast2 = TypecastExpression(expr.right, pointerNumericType, true, expr.right.position)
                            modifications += AstReplaceNode(expr.right, cast2, expr)
                        }
                    }
                    return modifications
                }


                // pointer arithmetic
                 val indexDt = options.compTarget.pointerType
                if(leftDt.isPointer) {
                    val rightDt = expr.right.inferType(program).getOrUndef()
                    if(!rightDt.isPointer && rightDt.base != indexDt.base) {
                        val cast = TypecastExpression(expr.right, indexDt, true, expr.right.position)
                        return listOf(AstReplaceNode(expr.right, cast, expr))
                    }
                } else if(rightDt.isPointer) {
                    val leftDtType = expr.left.inferType(program).getOrUndef()
                    if(!leftDtType.isPointer && leftDtType.base != indexDt.base) {
                        val cast = TypecastExpression(expr.left, indexDt, true, expr.left.position)
                        return listOf(AstReplaceNode(expr.left, cast, expr))
                    }
                }
            }

            // check if shifts have a positive integer shift type
            if(expr.operator=="<<" || expr.operator==">>") {
                if(rightDt.isInteger) {
                    val rconst = expr.right.constValue(program)
                    if(rconst!=null && rconst.number<0)
                        errors.err("can only shift by a positive amount", expr.right.position)
                } else
                    errors.err("right operand of bit shift must be an integer", expr.right.position)
            }
        }

        return noModifications
    }

    override fun after(assignment: Assignment, parent: Node): Iterable<AstModification> {
        // see if a typecast is needed to convert the value's type into the proper target type
        val valueItype = assignment.value.inferType(program)
        val targetItype = assignment.target.inferType(program)
        if(targetItype.isKnown && valueItype.isKnown) {
            val targettype = targetItype.getOrUndef()
            val valuetype = valueItype.getOrUndef()
            if (valuetype != targettype) {
                if (valuetype isAssignableTo targettype) {
                    if(valuetype.isIterable && targettype == options.compTarget.pointerType)
                        // special case, don't typecast STR/arrays to pointer type, we support those assignments "directly"
                        return noModifications
                    val modifications = mutableListOf<AstModification>()
                    addTypecastOrCastedValueModification(modifications, assignment.value, targettype, assignment)
                    return modifications
                } else if(valuetype.isStructInstance) {
                    // type error is produced later in AstChecker
                    //errors.err("can't assign $valuetype to $targettype", assignment.position)
                } else {
                    fun castLiteral(cvalue2: NumericLiteral): List<AstReplaceNode> {
                        val cast = cvalue2.cast(targettype.base, true, options.compTarget)
                        return if(cast.isValid)
                            listOf(AstReplaceNode(assignment.value, cast.valueOrZero(), assignment))
                        else
                            emptyList()
                    }
                    val cvalue = assignment.value.constValue(program)
                    if(cvalue!=null) {
                        val castResult = castLiteral(cvalue)
                        if(castResult.isNotEmpty())
                            return castResult

                        // exception for @(...) = -byte  (direct memory write) it's just convenient to be able to write negative numbers too (like pokew also allows)
                        if(assignment.target.memoryAddress!=null) {
                            if(valuetype.isByteOrBool && targettype.isUnsignedByte) {
                                require(cvalue.number.toInt() in -128..127) { "signed byte out of range at ${cvalue.position}" }
                                val asUByte = NumericLiteral(BaseDataType.UBYTE, cvalue.number.toInt().toUByte().toDouble(), assignment.value.position)
                                return listOf(AstReplaceNode(assignment.value, asUByte, assignment))
                            }
                        }
                    }
                }
            }
        }
        return noModifications
    }

    override fun after(functionCallStatement: FunctionCallStatement, parent: Node): Iterable<AstModification> {
        return afterFunctionCallArgs(functionCallStatement)
    }

    override fun after(functionCallExpr: FunctionCallExpression, parent: Node): Iterable<AstModification> {
        return afterFunctionCallArgs(functionCallExpr)
    }

    private fun afterFunctionCallArgs(call: IFunctionCall): Iterable<AstModification> {
        // see if a typecast is needed to convert the arguments into the required parameter type
        val paramsPossibleDatatypes: List<List<DataType>>
        when(val sub = call.target.targetStatement(program.builtinFunctions)) {
            is BuiltinFunctionPlaceholder -> {
                paramsPossibleDatatypes = BuiltinFunctions.getValue(sub.name).parameters.map {
                    it.possibleDatatypes.map { dt ->
                        if(dt.isArray)
                            DataType.arrayFor(BaseDataType.BOOL, options.compTarget)     // the builtin function signature doesn't tell us the element type....
                        else if(dt.isPointer)
                            DataType.pointer(BaseDataType.UBYTE)
                        else
                            DataType.forDt(dt)
                    }
                }
            }
            is Subroutine -> {
                paramsPossibleDatatypes = sub.parameters.map { listOf(it.type) }
            }
            is StructDecl -> {
                errors.err("invalid struct initializer syntax, use ^^Struct : [...]", call.target.position)
                return emptyList()
            }
            else -> paramsPossibleDatatypes = emptyList()
        }
        if(paramsPossibleDatatypes.size != call.args.size)
            return emptyList()  // proper error message for arg count mismatch will be given elsewhere
        return fixupArgumentList(paramsPossibleDatatypes, call.args, call as Node)
    }

    override fun after(typecast: TypecastExpression, parent: Node): Iterable<AstModification> {
        // warn about any implicit type casts to Float, because that may not be intended
        if(typecast.implicit && typecast.type.isFloat) {
            if(options.floats)
                errors.info("integer implicitly converted to float. Suggestion: use float literals, add an explicit cast, or revert to integer arithmetic", typecast.position)
            else
                errors.err("integer implicitly converted to float but floating point is not enabled via options", typecast.position)
        }

        return noModifications
    }

    override fun after(memread: DirectMemoryRead, parent: Node): Iterable<AstModification> {
        // make sure the memory address is an uword or long or a pointer (to whatever type), otherwise cast
        val dt = memread.addressExpression.inferType(program).getOr(options.compTarget.pointerType)
        if(dt.isLong) {
            val constAddr = memread.addressExpression.constValue(program)?.number
            if(constAddr==null || constAddr > (if(options.compTarget.POINTER_MEM_SIZE > 2u) 4294967295.0 else 65535.0))
                return noModifications
        }
        if(dt.isUndefined || dt.isUnsignedWord || dt.isPointer)
            return noModifications

        val modifications = mutableListOf<AstModification>()
        val castedValue = (memread.addressExpression as? NumericLiteral)?.cast(options.compTarget.pointerBaseType, true, options.compTarget)?.valueOrZero()
        if(castedValue!=null)
            modifications += AstReplaceNode(memread.addressExpression, castedValue, memread)
        else
            addTypecastOrCastedValueModification(modifications, memread.addressExpression, options.compTarget.pointerType, memread)
        return modifications
    }

    override fun after(memwrite: DirectMemoryWrite, parent: Node): Iterable<AstModification> {
        // make sure the memory address is an uword or long or a pointer (to whatever type), otherwise cast
        val dt = memwrite.addressExpression.inferType(program).getOr(options.compTarget.pointerType)
        if(dt.isLong) {
            val constAddr = memwrite.addressExpression.constValue(program)?.number
            if(constAddr==null || constAddr > (if(options.compTarget.POINTER_MEM_SIZE > 2u) 4294967295.0 else 65535.0))
                return noModifications
        }
        if(dt.isUndefined || dt.isUnsignedWord || dt.isPointer)
            return noModifications

        val modifications = mutableListOf<AstModification>()
        val castedValue = (memwrite.addressExpression as? NumericLiteral)?.cast(options.compTarget.pointerBaseType, true, options.compTarget)?.valueOrZero()
        if(castedValue!=null)
            modifications += AstReplaceNode(memwrite.addressExpression, castedValue, memwrite)
        else
            addTypecastOrCastedValueModification(modifications, memwrite.addressExpression, options.compTarget.pointerType, memwrite)
        return modifications
    }

    override fun after(returnStmt: Return, parent: Node): Iterable<AstModification> {
        // add a typecast to the return type if it doesn't match the subroutine's signature
        // but only if no data loss occurs
        if (returnStmt.values.isEmpty())
            return noModifications
        val subroutine = returnStmt.definingSubroutine!!
        if (subroutine.returntypes.size != returnStmt.values.size)
            return noModifications

        val modifications = mutableListOf<AstModification>()
        for([index, pair] in returnStmt.values.zip(subroutine.returntypes).withIndex()) {
            val [returnValue, subReturnType] = pair
            val returnDt = returnValue.inferType(program)
            if(!(returnDt istype subReturnType) && returnValue is NumericLiteral) {
                // see if we might change the returnvalue into the expected type
                val castedValue = returnValue.castTypeKeepValue(subReturnType.base, options.compTarget)
                if(castedValue.isValid) {
                    modifications += listOf(AstReplaceNode(returnValue, castedValue.valueOrZero(), returnStmt))
                    continue
                }
                // If the numeric literal is already the pointer's equivalent numeric type, no cast needed
                 if(subReturnType.isPointer) {
                    val ptrNumericType = options.compTarget.pointerBaseType
                    if(returnValue.type == ptrNumericType)
                        continue
                }
            }
            if (returnDt istype subReturnType or returnDt.isNotAssignableTo(subReturnType))
                continue
            if (returnValue is NumericLiteral) {
                if((returnValue.type == BaseDataType.UWORD || returnValue.type == BaseDataType.UBYTE) && subReturnType.isPointer) {
                    // cast unsigned integer to the number type
                    val cast = TypecastExpression(returnValue, subReturnType, true, returnValue.position)
                    modifications += AstReplaceNode(returnValue, cast, returnStmt)
                } else {
                    val cast = returnValue.cast(subReturnType.base, true, options.compTarget)
                    if (cast.isValid) {
                        returnStmt.values[index] = cast.valueOrZero()
                    }
                }
            } else {
                addTypecastOrCastedValueModification(modifications, returnValue, subReturnType, returnStmt)
                continue
            }
        }
        return modifications
    }

    override fun after(whenChoice: WhenChoice, parent: Node): Iterable<AstModification> {
        val conditionDt = (whenChoice.parent as When).condition.inferType(program)
        if(conditionDt.isKnown) {
            val values = whenChoice.values
            values?.toTypedArray()?.withIndex()?.forEach { (index, value) ->
                val valueDt = value.inferType(program)
                if(valueDt.isKnown && valueDt!=conditionDt) {
                    val castedValue = value.typecastTo(conditionDt.getOrUndef().base, valueDt.getOrUndef(), true)
                    if(castedValue.first) {
                        castedValue.second.linkParents(whenChoice)
                        values[index] = castedValue.second
                    }
                }
            }
        }
        return noModifications
    }

    override fun after(range: RangeExpression, parent: Node): Iterable<AstModification> {
        val fromDt = range.from.inferType(program).getOrUndef()
        val toDt = range.to.inferType(program).getOrUndef()
        val fromConst = range.from.constValue(program)
        val toConst = range.to.constValue(program)
        val varDt = when (parent) {
            is ContainmentCheck -> parent.element.inferType(program)
            is ForLoop -> parent.loopVarDt(program)
            else -> InferredTypes.unknown()
        }
        return adjustRangeDts(range, fromConst, fromDt, toConst, toDt, varDt.getOrUndef(), parent)
    }

    override fun after(array: ArrayLiteral, parent: Node): Iterable<AstModification> {
        // Arrays can contain booleans, numbers, or address-ofs.
        // if there is an identifier here (that is of a pass-by-reference type), take its address explicitly.

        for([index, elt] in array.value.withIndex()) {
            if (elt is IdentifierReference) {
                val eltType = elt.inferType(program)
                val tgt = elt.targetStatement()
                if(eltType.isIterable || tgt is Subroutine || tgt is Label || tgt is Block)  {
                    val addressof = AddressOf(elt, null, null, false, false, elt.position)
                    addressof.linkParents(array)
                    array.value[index] = addressof
                }
            }
        }

        return noModifications
    }

    override fun after(ifExpr: IfExpression, parent: Node): Iterable<AstModification> {
        val ct = ifExpr.condition.inferType(program)
        if(!ct.isBool && (ct.isNumeric || ct.isPointer)) {
            val cast = TypecastExpression(ifExpr.condition, DataType.BOOL, true, ifExpr.condition.position)
            return listOf(AstReplaceNode(ifExpr.condition, cast, ifExpr))
        }

        val trueDt = ifExpr.truevalue.inferType(program)
        val falseDt = ifExpr.falsevalue.inferType(program)
        if (trueDt != falseDt) {

            val modifications = mutableListOf<AstModification>()

            // ubyte or uword combined with a pointer type -> cast BOTH to the pointer's numeric type
            if((trueDt.isPointer && falseDt.isInteger) || (falseDt.isPointer && trueDt.isInteger)) {
                val leftCast = TypecastExpression(ifExpr.truevalue, options.compTarget.pointerType, true, ifExpr.truevalue.position)
                val rightCast = TypecastExpression(ifExpr.falsevalue, options.compTarget.pointerType, true, ifExpr.falsevalue.position)
                return listOf(
                    AstReplaceNode(ifExpr.truevalue, leftCast, ifExpr),
                    AstReplaceNode(ifExpr.falsevalue, rightCast, ifExpr)
                )
            }

            val [commonDt, toFix] = BinaryExpression.commonDatatype(
                trueDt.getOrUndef(),
                falseDt.getOrUndef(),
                ifExpr.truevalue,
                ifExpr.falsevalue
            )
            if (toFix != null) {
                addTypecastOrCastedValueModification(modifications, toFix, commonDt, ifExpr)
                return modifications
            }
        }

        return noModifications
    }

    override fun after(whileLoop: WhileLoop, parent: Node): Iterable<AstModification> {
        val ct = whileLoop.condition.inferType(program)
        if(!ct.isBool && (ct.isNumeric || ct.isPointer)) {
            val cast = TypecastExpression(whileLoop.condition, DataType.BOOL, true, whileLoop.condition.position)
            return listOf(AstReplaceNode(whileLoop.condition, cast, whileLoop))
        }
        return noModifications
    }

    override fun after(ifElse: IfElse, parent: Node): Iterable<AstModification> {
        val ct = ifElse.condition.inferType(program)
        if(!ct.isBool && (ct.isNumeric || ct.isPointer)) {
            val cast = TypecastExpression(ifElse.condition, DataType.BOOL, true, ifElse.condition.position)
            return listOf(AstReplaceNode(ifElse.condition, cast, ifElse))
        }
        return noModifications
    }

    override fun after(untilLoop: UntilLoop, parent: Node): Iterable<AstModification> {
        val ct = untilLoop.condition.inferType(program)
        if(!ct.isBool && (ct.isNumeric || ct.isPointer)) {
            val cast = TypecastExpression(untilLoop.condition, DataType.BOOL, true, untilLoop.condition.position)
            return listOf(AstReplaceNode(untilLoop.condition, cast, untilLoop))
        }
        return noModifications
    }

    private fun adjustRangeDts(
        range: RangeExpression,
        fromConst: NumericLiteral?,
        fromDt: DataType,
        toConst: NumericLiteral?,
        toDt: DataType,
        varDt: DataType,
        parent: Node
    ): List<AstModification> {
        val normalizedStep = normalizeRangeStep(range, parent, varDt)

        if(!varDt.isUndefined && fromDt==varDt && toDt==varDt) {
            return if (normalizedStep === range.step)
                noModifications
            else
                listOf(AstReplaceNode(range.step, normalizedStep, range))
        }

        if(fromConst!=null) {
            val smaller = NumericLiteral.optimalInteger(fromConst.number.toInt(), fromConst.position)
            if(fromDt.base.largerSizeThan(smaller.type)) {
                val toType = range.to.inferType(program)
                if(!(toType issimpletype smaller.type)) {
                    if(toConst!=null) {
                        // can we make the to value into the same smaller type?
                        val smallerTo = NumericLiteral.optimalInteger(toConst.number.toInt(), toConst.position)
                        if(smaller.type==smallerTo.type) {
                            val newRange = RangeExpression(smaller, smallerTo, normalizedStep, range.position)
                            return listOf(AstReplaceNode(range, newRange, parent))
                        }
                    }
                } else {
                    val newRange = RangeExpression(smaller, range.to, normalizedStep, range.position)
                    return listOf(AstReplaceNode(range, newRange, parent))
                }
            }
        }
        if(toConst!=null) {
            val smaller = NumericLiteral.optimalInteger(toConst.number.toInt(), toConst.position)
            if(toDt.base.largerSizeThan(smaller.type)) {
                val fromType = range.from.inferType(program)
                if(!(fromType issimpletype  smaller.type)) {
                    if(fromConst!=null) {
                        // can we make the from value into the same smaller type?
                        val smallerFrom = NumericLiteral.optimalInteger(fromConst.number.toInt(), fromConst.position)
                        if(smaller.type==smallerFrom.type) {
                            val newRange = RangeExpression(smallerFrom, smaller, normalizedStep, range.position)
                            return listOf(AstReplaceNode(range, newRange, parent))
                        }
                    }
                } else {
                    val newRange = RangeExpression(range.from, smaller, normalizedStep, range.position)
                    return listOf(AstReplaceNode(range, newRange, parent))
                }
            }
        }

        val modifications = mutableListOf<AstModification>()
        if (normalizedStep !== range.step)
            modifications += AstReplaceNode(range.step, normalizedStep, range)

        if(!varDt.isUndefined) {
            // adjust from value
            if (fromDt!=varDt) {
                if (!fromDt.isUndefined && !fromDt.isAssignableTo(varDt)) {
                    if(fromConst!=null) {
                        val cast = fromConst.cast(varDt.base, true, options.compTarget)
                        if(cast.isValid)
                            modifications += AstReplaceNode(range.from, cast.valueOrZero(), range)
                        else
                            errors.err("incompatible range value type", range.from.position)
                    } else {
                        errors.err("incompatible range value type", range.from.position)
                    }
                } else if(fromConst!=null) {
                    modifications += AstReplaceNode(range.from, NumericLiteral(varDt.base, fromConst.number, fromConst.position), range)
                }
            }

            // adjust to value
            if (toDt!=varDt) {
                if (!toDt.isUndefined && !toDt.isAssignableTo(varDt)) {
                    if(toConst!=null) {
                        val cast = toConst.cast(varDt.base, true, options.compTarget)
                        if(cast.isValid)
                            modifications += AstReplaceNode(range.to, cast.valueOrZero(), range)
                        else
                            errors.err("incompatible range value type", range.to.position)
                    } else {
                        errors.err("incompatible range value type", range.to.position)
                    }
                } else if(toConst!=null) {
                    modifications += AstReplaceNode(range.to, NumericLiteral(varDt.base, toConst.number, toConst.position), range)
                }
            }
            if(modifications.isNotEmpty())
                return modifications
        }

        val [commonDt, toChange] = BinaryExpression.commonDatatype(fromDt, toDt, range.from, range.to)
        if(toChange!=null)
            addTypecastOrCastedValueModification(modifications, toChange, commonDt, range)

        return modifications
    }

    private fun normalizeRangeStep(range: RangeExpression, parent: Node, varDt: DataType): Expression {
        if (parent !is ForLoop || range.step.constValue(program) != null)
            return range.step

        val stepDt = range.step.inferType(program).getOrUndef()
        if (!stepDt.isInteger) {
            errors.err("range step must be an integer", range.step.position)
            return range.step
        }
        if (varDt.isUndefined || (!varDt.isInteger && !varDt.isPointer))
            return range.step

        val stepWidth = integerWidth(stepDt)
        val loopvarWidth = integerWidth(varDt)
        if (stepWidth == null || loopvarWidth == null)
            return range.step
        if (stepWidth > loopvarWidth) {
            errors.err("incompatible range step type", range.step.position)
            return range.step
        }

        val normalizedBase = when {
            loopvarWidth == 1 -> if (stepDt.isSigned) BaseDataType.BYTE else BaseDataType.UBYTE
            loopvarWidth == 2 -> if (stepDt.isSigned) BaseDataType.WORD else BaseDataType.UWORD
            stepDt.isSigned -> BaseDataType.LONG
            else -> BaseDataType.UWORD
        }
        if (stepDt.base == normalizedBase)
            return range.step

        return TypecastExpression(range.step, DataType.forDt(normalizedBase), true, range.step.position)
    }

    private fun integerWidth(dt: DataType): Int? = when {
        dt.isByte -> 1
        dt.isWord -> 2
        dt.isLong -> 4
        dt.isPointer -> options.compTarget.POINTER_MEM_SIZE.toInt()
        else -> null
    }

    override fun after(arrayIndexedExpression: ArrayIndexedExpression, parent: Node): Iterable<AstModification> {
        val constIdx = arrayIndexedExpression.indexer.constIndex()
        if(constIdx!=null) {
            val smaller = NumericLiteral.optimalInteger(constIdx, arrayIndexedExpression.indexer.position)
            val idxDt = arrayIndexedExpression.indexer.indexExpr.inferType(program).getOrUndef()
            if(idxDt.base.largerSizeThan(smaller.type)) {
                val newIdx = ArrayIndex(smaller, smaller.position)
                val newIndexer = ArrayIndexedExpression(arrayIndexedExpression.plainarrayvar, arrayIndexedExpression.nestedArray, arrayIndexedExpression.pointerderef, newIdx, arrayIndexedExpression.position)
                return listOf(AstReplaceNode(arrayIndexedExpression, newIndexer, parent))
            }
        }
        return noModifications
    }

    override fun after(initializer: StaticStructInitializer, parent: Node): Iterable<AstModification> {
        // see if a typecast is needed to convert the arguments into the required field type
        return if(initializer.args.isEmpty())
            noModifications
        else {
            val struct = initializer.structname.targetStructDecl()
            if(struct!=null) {
                val paramsPossibleDatatypes = struct.fields.map { listOf(it.type) }
                fixupArgumentList(paramsPossibleDatatypes, initializer.args, initializer)
            }
            else noModifications
        }
    }

    private fun fixupArgumentList(possibleDatatypes: List<List<DataType>>, args: List<Expression>, parent: Node): List<AstModification> {
        if (possibleDatatypes.size != args.size) {
            // This is a symptom of a previous validation failure. We can't fix it here.
            return noModifications
        }
        val modifications = mutableListOf<AstModification>()
        possibleDatatypes.zip(args).forEach {
            val possibleTargetDt = it.first.first()
            val targetDt = if(possibleTargetDt.isPointer) {
                options.compTarget.pointerType
            } else possibleTargetDt
            val argIdt = it.second.inferType(program)
            if (argIdt.isKnown && !targetDt.isStructInstance) {
                val argDt = argIdt.getOrUndef()
                if (argDt !in it.first) {
                    val identifier = it.second as? IdentifierReference
                    val number = it.second as? NumericLiteral
                    val array = it.second as? ArrayLiteral
                    if(number!=null) {
                        addTypecastOrCastedValueModification(modifications, it.second, targetDt, parent)
                    } else if (array != null) {
                        addTypecastOrCastedValueModification(modifications, it.second, targetDt, parent)
                    } else if(identifier!=null && (targetDt.isUnsignedWord || targetDt.isLong) && argDt.isPassByRef) {
                        if(!identifier.isSubroutineParameter()) {
                            // We allow STR/ARRAY values for UWORD/LONG (pointer-equivalent) parameters, via typed AddressOf.
                            if(!argDt.isString || it.second is IdentifierReference) {
                                modifications += AstReplaceNode(
                                    identifier,
                                    AddressOf(identifier, null, null, false, true, it.second.position),
                                    parent
                                )
                            }
                        }
                    } else if(targetDt.isBool) {
                        addTypecastOrCastedValueModification(modifications, it.second, DataType.BOOL, parent)
                    } else if(!targetDt.isIterable && argDt isAssignableTo targetDt) {
                        // a pointer value must not be narrowed into a word-width parameter on 32-bit-pointer
                        // targets: leave it uncoerced so argument type verification reports a mismatch instead
                        if(!(argDt.isPointer && targetDt.isUnsignedWord && options.compTarget.POINTER_MEM_SIZE > 2u)
                            && (!argDt.isString || !(targetDt.isUnsignedWord || targetDt.isLong)))
                            addTypecastOrCastedValueModification(modifications, it.second, targetDt, parent)
                    }
                }
            } else {
                val identifier = it.second as? IdentifierReference
                if(identifier!=null && (targetDt.isUnsignedWord || targetDt.isLong)) {
                    val dt = identifier.inferType(program)
                    val addressOfExpr: AddressOf? = when {
                        dt.isArray || dt.isString -> AddressOf(identifier, null, null, false, false, it.second.position)
                        dt.isUnknown -> {
                            val subOrLabel = identifier.targetStatement()
                            if(subOrLabel is Subroutine || subOrLabel is Label)
                                AddressOf(identifier, null, null, false, false, it.second.position)
                            else null
                        }
                        else -> null
                    }
                    if(addressOfExpr!=null) {
                        // On targets where untyped pointers are UWORD but the function expects LONG,
                        // we need to add a typecast after the AddressOf wrapping.
                        val addrofDt = addressOfExpr.inferType(program).getOrUndef()
                        if(targetDt==DataType.LONG && addrofDt==DataType.UWORD) {
                            val cast = TypecastExpression(addressOfExpr, DataType.LONG, true, it.second.position)
                            modifications += AstReplaceNode(it.second, cast, parent)
                        } else {
                            modifications += AstReplaceNode(it.second, addressOfExpr, parent)
                        }
                    }
                }
            }
        }
        return modifications
    }

    private fun addTypecastOrCastedValueModification(
        modifications: MutableList<AstModification>,
        expressionToCast: Expression,
        requiredType: DataType,
        parent: Node
    ) {
        if (expressionToCast is ArrayLiteral && requiredType.isArray) {
            val castedArray = expressionToCast.cast(requiredType, options.compTarget)
            if (castedArray != null && castedArray !== expressionToCast) {
                modifications += AstReplaceNode(expressionToCast, castedArray, parent)
            }
            return
        }

        val sourceDt = expressionToCast.inferType(program).getOrUndef()
        if(sourceDt.base == requiredType.base)
            return
        if(requiredType.isBool)
            return // don't allow any implicit cast to bool

        if(requiredType.isUnsignedWord && options.compTarget.POINTER_MEM_SIZE > 2u && (sourceDt.isPassByRef || sourceDt.isPointer))
            return

        // uwords are allowed to be assigned to pointers without a cast
        if(requiredType.isPointer && sourceDt.isUnsignedWord) {
            if(options.compTarget.POINTER_MEM_SIZE > 2u) {
                // On 32-bit targets, widen the word value to long for the pointer assignment
                if(expressionToCast is NumericLiteral) {
                    val widened = NumericLiteral(BaseDataType.LONG, expressionToCast.number, expressionToCast.position)
                    modifications += AstReplaceNode(expressionToCast, widened, parent)
                    return
                }
            } else {
                return
            }
        }
         // If source type is already the pointer's numeric equivalent type (LONG on m68k, UWORD on 6502), no cast is needed
        if(requiredType.isPointer) {
            val pointerNumericType = options.compTarget.pointerBaseType
            if(sourceDt.base == pointerNumericType)
                return
        }

        // Don't wrap NumericLiterals in TypecastExpressions — the SimplifiedAstMaker rejects them.
        // Instead, let the AstChecker report any type mismatch.
        if(expressionToCast is NumericLiteral && !requiredType.isNumericOrBool)
            return
        val isPointerHolderType = requiredType == options.compTarget.pointerType
        if (isPointerHolderType) {
            // & (address-of) is allowed to be assigned to a pointer-sized value without a cast
            if (expressionToCast is AddressOf) return
            // casting a pointer to a pointer-sized value is not needed
            if (expressionToCast.inferType(program).isPointer) return
        }

        if(expressionToCast is NumericLiteral && expressionToCast.type!=BaseDataType.FLOAT && requiredType.isNumericOrBool) { // refuse to automatically truncate floats
            val castedValue = expressionToCast.cast(requiredType.base, true, options.compTarget)
            if (castedValue.isValid) {
                val signOriginal = sign(expressionToCast.number)
                val signCasted = sign(castedValue.valueOrZero().number)
                if(signOriginal==signCasted) {
                    modifications += AstReplaceNode(expressionToCast, castedValue.valueOrZero(), parent)
                }
                return
            }
        }

        val cast = TypecastExpression(expressionToCast, requiredType, true, expressionToCast.position)
        modifications += AstReplaceNode(expressionToCast, cast, parent)
    }
}
