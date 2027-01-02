package prog8.optimizer

import prog8.ast.FatalAstException
import prog8.ast.IStatementContainer
import prog8.ast.Node
import prog8.ast.Program
import prog8.ast.expressions.*
import prog8.ast.statements.*
import prog8.ast.walk.*
import prog8.code.core.*
import kotlin.math.floor


class ConstantFoldingOptimizer(private val program: Program, private val errors: IErrorReporter) : AstWalker() {

    private val evaluator = ConstExprEvaluator()
    private val substitutedInlineCalls = mutableMapOf<Position, MutableSet<Subroutine>>()

    override fun after(addressOf: AddressOf, parent: Node): Iterable<AstModification> {
        val constAddr = addressOf.constValue(program) ?: return noModifications
        return listOf(AstReplaceNode(addressOf, constAddr, parent))
    }

    override fun before(memread: DirectMemoryRead, parent: Node): Iterable<AstModification> {
        // @( &thing )  -->  thing  (but only if thing is unsigned byte or bool, this prevents sign extension errors)
        val addrOf = memread.addressExpression as? AddressOf
        if(addrOf!=null) {
            val it = addrOf.identifier?.inferType(program) 
            if(it?.isUnsignedByte==true || it?.isBool==true)
                return listOf(AstReplaceNode(memread, addrOf.identifier!!, parent))
        }
        return noModifications
    }

    override fun after(numLiteral: NumericLiteral, parent: Node): Iterable<AstModification> {

        if(numLiteral.type==BaseDataType.LONG) {
            // Do not reduce LONG literals that are the direct value of a const long declaration.
            // The declared type is long; shrinking the literal at the declaration site is unnecessary
            // because IdentifierReference.constValue() re-casts it back to long on substitution.
            val parentVarDecl = parent as? VarDecl
            if(parentVarDecl!=null && parentVarDecl.type==VarDeclType.CONST && parentVarDecl.datatype.isLong) {
                return noModifications
            }

            // see if LONG values may be reduced to something smaller
            val smaller = NumericLiteral.optimalInteger(numLiteral.number.toInt(), numLiteral.position)
            if(smaller.type!=BaseDataType.LONG) {
                if (parent !is Assignment) {
                    return listOf(AstReplaceNode(numLiteral, smaller, parent))
                }
                // do NOT reduce the type if the target of the assignment is a long, or a pointer on a 32 bit target
                val targetType = parent.target.inferType(program)
                if (!targetType.isLong && program.target.POINTER_MEM_SIZE==2u && !targetType.isPointer) {
                    return listOf(AstReplaceNode(numLiteral, smaller, parent))
                }
            }
        }

        if(parent is Assignment) {
            val iDt = parent.target.inferType(program)
            if(iDt.isKnown && !iDt.isBool && !(iDt issimpletype numLiteral.type)) {
                val casted = numLiteral.cast(iDt.getOrUndef().base, true, program.target)
                if(casted.isValid) {
                    return listOf(AstReplaceNode(numLiteral, casted.valueOrZero(), parent))
                }
            }
        }
        return noModifications
    }

    override fun after(containment: ContainmentCheck, parent: Node): Iterable<AstModification> {
        val result = containment.constValue(program)
        if(result!=null)
            return listOf(AstReplaceNode(containment, result, parent))
        return noModifications
    }

    override fun after(ifExpr: IfExpression, parent: Node): Iterable<AstModification> {
        // If the condition is a compile-time constant, fold the if-expression into
        // the selected branch only, so the dead branch is not compiled at all.
        val cond = ifExpr.condition.constValue(program) ?: return noModifications
        val selected = if (cond.asBooleanValue) ifExpr.truevalue else ifExpr.falsevalue
        return listOf(AstReplaceNode(ifExpr, selected.copy(), parent))
    }

    override fun after(expr: PrefixExpression, parent: Node): Iterable<AstModification> {
        val constValue = expr.constValue(program) ?: return noModifications
        return listOf(AstReplaceNode(expr, constValue, parent))
    }

    private fun getPointerConstValue(expr: Expression): NumericLiteral? {
        if (expr.inferType(program).isPointer) {
            if (expr is IdentifierReference) {
                val target = expr.definingScope.lookup(expr.nameInSource) as? VarDecl
                if (target?.type == VarDeclType.CONST) {
                    return target.value?.constValue(program)
                }
            }
        }
        return expr.constValue(program)
    }

    /*
     * Try to constfold a binary expression.
     * Compile-time constant sub expressions will be evaluated on the spot.
     * For instance, "9 * (4 + 2)" will be optimized into the integer literal 54.
     *
     * More complex stuff: reordering to group constants:
     * If one of our operands is a Constant,
     *   and the other operand is a Binary expression,
     *   and one of ITS operands is a Constant,
     *   and ITS other operand is NOT a Constant,
     *   ...it may be possible to rewrite the expression to group the two Constants together,
     *      to allow them to be const-folded away.
     *
     *  examples include:
     *        (X / c1) * c2  ->  X / (c2/c1)
     *        (X + c1) - c2  ->  X + (c1-c2)
     */
    override fun after(expr: BinaryExpression, parent: Node): Iterable<AstModification> {
        if(expr.operator==".")
            return noModifications

        val leftDt = expr.left.inferType(program)
        val rightDt = expr.right.inferType(program)

        // pointer arithmetic: ptr + offset, ptr - offset
        if (leftDt.isPointer && (expr.operator == "+" || expr.operator == "-") && !rightDt.isPointer) {
            val leftPtrConst = getPointerConstValue(expr.left)
            val rightOffsetConst = expr.right.constValue(program)
            if (leftPtrConst != null && rightOffsetConst != null) {
                val ptrDt = leftDt.getOrUndef()
                val subDt = ptrDt.sub
                val scale = if(subDt is BaseDataType) program.target.memorySize(subDt) else ptrDt.size(program.target)
                val offset = rightOffsetConst.number.toInt() * scale
                val result = if (expr.operator == "+") leftPtrConst.number + offset else leftPtrConst.number - offset
                val resultType = program.target.pointerBaseType
                if(result < 0.0 || result > resultType.maxUnsignedValue)
                    return noModifications
                return listOf(AstReplaceNode(expr, NumericLiteral(resultType, result, expr.position), parent))
            }
        }
        // commutative pointer arithmetic: offset + ptr
        if (rightDt.isPointer && expr.operator == "+" && !leftDt.isPointer) {
            val rightPtrConst = getPointerConstValue(expr.right)
            val leftOffsetConst = expr.left.constValue(program)
            if (rightPtrConst != null && leftOffsetConst != null) {
                val ptrDt = rightDt.getOrUndef()
                val subDt = ptrDt.sub
                val scale = if(subDt is BaseDataType) program.target.memorySize(subDt) else ptrDt.size(program.target)
                val offset = leftOffsetConst.number.toInt() * scale
                val result = rightPtrConst.number + offset
                val resultType = program.target.pointerBaseType
                if(result < 0.0 || result > resultType.maxUnsignedValue)
                    return noModifications
                return listOf(AstReplaceNode(expr, NumericLiteral(resultType, result, expr.position), parent))
            }
        }

        val modifications = mutableListOf<AstModification>()
        val leftconst = expr.left.constValue(program)
        val rightconst = expr.right.constValue(program)

        if(expr.left.inferType(program).isStringLy(program.target)) {
            if(expr.operator=="+" && expr.left is StringLiteral && expr.right is StringLiteral) {
                // concatenate two strings.
                val leftString = expr.left as StringLiteral
                val rightString = expr.right as StringLiteral
                val concatenated = if(leftString.encoding==rightString.encoding) {
                    leftString.value + rightString.value
                } else {
                    program.target.decodeString(
                        program.target.encodeString(leftString.value, leftString.encoding) + program.target.encodeString(rightString.value, rightString.encoding),
                        leftString.encoding)
                }
                val concatStr = StringLiteral.create(concatenated, leftString.encoding, expr.position)
                return listOf(AstReplaceNode(expr, concatStr, parent))
            }
            else if (expr.operator=="*" && expr.left is StringLiteral) {
                if (rightconst != null) {
                    // mutiply a string.
                    val part = expr.left as StringLiteral
                    if(part.value.isEmpty())
                        errors.warn("resulting string has length zero", part.position)
                    if(rightconst.number>255)
                        errors.err("string length must be 0-255", rightconst.position)
                    else if(!rightconst.type.isInteger)
                        errors.err("can only multiply string by integer constant", rightconst.position)
                    else {
                        val newStr = StringLiteral.create(part.value.repeat(rightconst.number.toInt()), part.encoding, expr.position)
                        return listOf(AstReplaceNode(expr, newStr, parent))
                    }
                }
                // other errors are reported later
                return noModifications
            }
        }

        if(expr.left.inferType(program).isArray) {
            if (expr.operator=="*") {
                if (rightconst != null) {
                    if (expr.left is ArrayLiteral) {
                        // concatenate array literal.
                        val part = expr.left as ArrayLiteral
                        if(part.value.isEmpty())
                            errors.warn("resulting array has length zero", part.position)
                        if(rightconst.number.toInt() !in 1..(255/part.value.size))
                            errors.err("array length must be 1-255", rightconst.position)
                        else if(!rightconst.type.isInteger)
                            errors.err("can only multiply array by integer constant", rightconst.position)
                        else {
                            val tmp = mutableListOf<Expression>()
                            repeat(rightconst.number.toInt()) {
                                part.value.forEach { tmp += it.copy() }
                            }
                            val newArray = ArrayLiteral(part.type, tmp.toTypedArray(), part.position)
                            return listOf(AstReplaceNode(expr, newArray, parent))
                        }
                    } else {
                        val leftTarget = (expr.left as? IdentifierReference)?.targetVarDecl()
                        if(leftTarget!=null && leftTarget.origin==VarDeclOrigin.ARRAYLITERAL)
                            throw FatalAstException("shouldn't see an array literal converted to an autovar here")
                    }
                } else {
                    errors.err("can only multiply an array by an integer value", expr.right.position)
                }
                return noModifications
            }
        }

        if(expr.operator=="==" && rightconst!=null) {
            val leftExpr = expr.left as? BinaryExpression
            // only do this shuffling when the LHS is not a constant itself (otherwise problematic nested replacements)
            if(leftExpr?.constValue(program) != null) {
                val leftRightConst = leftExpr.right.constValue(program)
                if(leftRightConst!=null) {
                    when (leftExpr.operator) {
                        "+" -> {
                            // X + С1 == C2  -->  X == C2 - C1
                            val newRightConst = NumericLiteral(rightconst.type, rightconst.number - leftRightConst.number, rightconst.position)
                            return listOf(
                                AstReplaceNode(leftExpr, leftExpr.left, expr),
                                AstReplaceNode(expr.right, newRightConst, expr)
                            )
                        }
                        "-" -> {
                            // X - С1 == C2  -->  X == C2 + C1
                            val newRightConst = NumericLiteral(rightconst.type, rightconst.number + leftRightConst.number, rightconst.position)
                            return listOf(
                                AstReplaceNode(leftExpr, leftExpr.left, expr),
                                AstReplaceNode(expr.right, newRightConst, expr)
                            )
                        }
                    }
                }
            }
        }

        if(expr.inferType(program) issimpletype BaseDataType.FLOAT) {
            val subExpr: BinaryExpression? = when {
                leftconst != null -> expr.right as? BinaryExpression
                rightconst != null -> expr.left as? BinaryExpression
                else -> null
            }
            if (subExpr != null) {
                val subleftconst = subExpr.left.constValue(program)
                val subrightconst = subExpr.right.constValue(program)
                if ((subleftconst != null && subrightconst == null) || (subleftconst == null && subrightconst != null)) {
                    // try reordering.
                    val change = groupTwoFloatConstsTogether(
                        expr, subExpr,
                        leftconst != null, rightconst != null,
                        subleftconst != null, subrightconst != null
                    )
                    if (change != null)
                        modifications += change
                }
            }
        }

        // const fold when both operands are a const.
        // if in a chained comparison, that one has to be desugared first though.
        if(leftconst != null && rightconst != null) {
            val result = evaluator.evaluate(leftconst, expr.operator, rightconst)
            modifications += AstReplaceNode(expr, result, parent)
        }

        if(leftconst==null && rightconst!=null && rightconst.number<0.0) {
            if (expr.operator == "-") {
                // X - -1 ---> X + 1
                val posNumber = NumericLiteral.optimalNumeric(rightconst.type, null, -rightconst.number, rightconst.position)
                val plusExpr = BinaryExpression(expr.left, "+", posNumber, expr.position)
                return listOf(AstReplaceNode(expr, plusExpr, parent))
            }
            else if (expr.operator == "+") {
                // X + -1 ---> X - 1
                val posNumber = NumericLiteral.optimalNumeric(rightconst.type, null, -rightconst.number, rightconst.position)
                val plusExpr = BinaryExpression(expr.left, "-", posNumber, expr.position)
                return listOf(AstReplaceNode(expr, plusExpr, parent))
            }
        }


        val leftBinExpr = expr.left as? BinaryExpression
        val rightBinExpr = expr.right as? BinaryExpression

        if(leftBinExpr!=null && rightconst!=null) {
            if(expr.operator=="+" || expr.operator=="-") {
                if(leftBinExpr.operator in listOf("+", "-")) {
                    val c2 = leftBinExpr.right.constValue(program)
                    if(c2!=null) {
                        // (X + C2) +/- rightConst  -->  X + (C2 +/- rightConst)
                        // (X - C2) +/- rightConst  -->  X - (C2 +/- rightConst)   mind the flipped right operator
                        val operator = if(leftBinExpr.operator=="+") expr.operator else if(expr.operator=="-") "+" else "-"
                        val constants = BinaryExpression(c2, operator, rightconst, c2.position)
                        val newExpr = BinaryExpression(leftBinExpr.left, leftBinExpr.operator, constants, expr.position)
                        return listOf(AstReplaceNode(expr, newExpr, parent))
                    }
                }
            }
            else if(expr.operator=="*") {
                val c2 = leftBinExpr.right.constValue(program)
                if(c2!=null) {
                    if(leftBinExpr.operator=="*") {
                        // (X * C2) * rightConst  -->  X * (rightConst*C2)
                        val constants = BinaryExpression(rightconst, "*", c2, c2.position)
                        val newExpr = BinaryExpression(leftBinExpr.left, "*", constants, expr.position)
                        return listOf(AstReplaceNode(expr, newExpr, parent))
                    } else if (leftBinExpr.operator=="/") {
                        if(expr.inferType(program) issimpletype BaseDataType.FLOAT) {
                            //  (X / C2) * rightConst   -->  X * (rightConst/C2)    only valid for floating point
                            val constants = BinaryExpression(rightconst, "/", c2, c2.position)
                            val newExpr = BinaryExpression(leftBinExpr.left, "*", constants, expr.position)
                            return listOf(AstReplaceNode(expr, newExpr, parent))
                        }
                    }
                }
            }
            else if(expr.operator=="/") {
                val c2 = leftBinExpr.right.constValue(program)
                if(c2!=null && leftBinExpr.operator=="/") {
                    // (X / C1) / C2   -->  X / (C1*C2)
                    // NOTE: do not optimize  (X * C1) / C2  for integers,  -->  X * (C1/C2)  because this causes precision loss on integers
                    val constants = BinaryExpression(c2, "*", rightconst, c2.position)
                    val newExpr = BinaryExpression(leftBinExpr.left, "/", constants, expr.position)
                    return listOf(AstReplaceNode(expr, newExpr, parent))
                }
            }
        }

        if(expr.operator=="+" || expr.operator=="-") {
            if(leftBinExpr!=null && rightBinExpr!=null) {
                val c1 = leftBinExpr.right.constValue(program)
                val c2 = rightBinExpr.right.constValue(program)
                if(leftBinExpr.operator=="+" && rightBinExpr.operator=="+") {
                    if (c1 != null && c2 != null) {
                        // (X + C1) <plusmin> (Y + C2)  =>  (X <plusmin> Y) + (C1 <plusmin> C2)
                        val c3 = evaluator.evaluate(c1, expr.operator, c2)
                        val xwithy = BinaryExpression(leftBinExpr.left, expr.operator, rightBinExpr.left, expr.position)
                        val newExpr = BinaryExpression(xwithy, "+", c3, expr.position)
                        modifications += AstReplaceNode(expr, newExpr, parent)
                    }
                }
                else if(leftBinExpr.operator=="-" && rightBinExpr.operator=="-") {
                    if (c1 != null && c2 != null) {
                        // (X - C1) <plusmin> (Y - C2)  =>  (X <plusmin> Y) - (C1 <plusmin> C2)
                        val c3 = evaluator.evaluate(c1, expr.operator, c2)
                        val xwithy = BinaryExpression(leftBinExpr.left, expr.operator, rightBinExpr.left, expr.position)
                        val newExpr = BinaryExpression(xwithy, "-", c3, expr.position)
                        modifications += AstReplaceNode(expr, newExpr, parent)
                    }
                }
                else if(leftBinExpr.operator=="*" && rightBinExpr.operator=="*"){
                    if (c1 != null && c2 != null && c1==c2) {
                        //(X * C) <plusmin> (Y * C)  =>  (X <plusmin> Y) * C    (only if types of X and Y are the same!)
                        val xDt = leftBinExpr.left.inferType(program)
                        val yDt = rightBinExpr.left.inferType(program)
                        if(xDt==yDt) {
                            val xwithy = BinaryExpression(leftBinExpr.left, expr.operator, rightBinExpr.left, expr.position)
                            val newExpr = BinaryExpression(xwithy, "*", c1, expr.position)
                            modifications += AstReplaceNode(expr, newExpr, parent)
                        }
                    }
                }
            }
        }

        return modifications
    }

    override fun after(array: ArrayLiteral, parent: Node): Iterable<AstModification> {
        // because constant folding can result in arrays that are now suddenly capable
        // of telling the type of all their elements (for instance, when they contained -2 which
        // was a prefix expression earlier), we recalculate the array's datatype.
        if(array.type.isKnown)
            return noModifications

        // if the array literalvalue is inside an array vardecl, take the type from that
        // otherwise infer it from the elements of the array
        val vardeclType = (array.parent as? VarDecl)?.datatype
        if(vardeclType!=null) {
            val newArray = array.cast(vardeclType, program.target)
            if (newArray != null && newArray != array)
                return listOf(AstReplaceNode(array, newArray, parent))
        } else {
            val arrayDt = array.guessDatatype(program)
            if (arrayDt.isKnown) {
                val newArray = array.cast(arrayDt.getOrUndef(), program.target)
                if (newArray != null && newArray != array)
                    return listOf(AstReplaceNode(array, newArray, parent))
            }
        }

        return noModifications
    }

    override fun after(arrayIndexedExpression: ArrayIndexedExpression, parent: Node): Iterable<AstModification> {
        if(parent is VarDecl && parent.parent is Block) {
            // only block level (global) initializers are considered here, because they're run just once at program startup

            val const = arrayIndexedExpression.constValue(program)
            if (const != null)
                return listOf(AstReplaceNode(arrayIndexedExpression, const, parent))

            val constIndex = arrayIndexedExpression.indexer.constIndex()
            if (constIndex != null) {
                if(arrayIndexedExpression.plainarrayvar!=null) {
                    val arrayVar = arrayIndexedExpression.plainarrayvar!!.targetVarDecl()
                    if(arrayVar!=null) {
                        val array =arrayVar.value as? ArrayLiteral
                        if(array!=null) {
                            val value = array.value[constIndex].constValue(program)
                            if(value!=null) {
                                return listOf(AstReplaceNode(arrayIndexedExpression, value, parent))
                            }
                        }
                    }
                } else if(arrayIndexedExpression.pointerderef!=null) {
                    // pointerderef[i]: the pointer value is runtime-only, nothing to constant-fold
                }
            }
        }
        return noModifications
    }

    override fun after(functionCallExpr: FunctionCallExpression, parent: Node): Iterable<AstModification> {
        val constValues = functionCallExpr.constValues(program)
        if (constValues != null) {
            if (constValues.size == 1) {
                return listOf(AstReplaceNode(functionCallExpr, constValues[0], parent))
            } else {
                // Multi-value return
                val container = parent.parent as? IStatementContainer ?: return noModifications
                if (parent is Assignment && parent.target.multi?.size == constValues.size) {
                    val mods = mutableListOf<AstModification>()
                    for (i in constValues.indices.reversed()) {
                        val assign = Assignment(parent.target.multi!![i], constValues[i], AssignmentOrigin.USERCODE, parent.position)
                        mods.add(AstInsert.after(parent, assign, container))
                    }
                    mods.add(AstRemove(parent, container))
                    return mods
                } else if (parent is VarDecl && parent.names.size == constValues.size) {
                    val mods = mutableListOf<AstModification>()
                    for (i in constValues.indices.reversed()) {
                        val newDecl = VarDecl.builder(DataType.forDt(constValues[i].type), parent.position)
                            .copyFrom(parent)
                            .names(parent.names[i])
                            .type(VarDeclType.CONST)
                            .value(constValues[i])
                            .hasExplicitInitializer(true)
                            .build()
                        newDecl.allowInitializeWithZero = false
                        mods.add(AstInsert.after(parent, newDecl, container))
                    }
                    mods.add(AstRemove(parent, container))
                    return mods
                }
            }
        }

        val constvalue = functionCallExpr.constValue(program)
        return if(constvalue!=null)
            listOf(AstReplaceNode(functionCallExpr, constvalue, parent))
        else {
            val const2 = evaluator.evaluate(functionCallExpr, program)
            if(const2!=null)
                listOf(AstReplaceNode(functionCallExpr, const2, parent))
            else
                substituteInlineConstCall(functionCallExpr, parent)
        }
    }

    private fun substituteInlineConstCall(call: FunctionCallExpression, parent: Node): Iterable<AstModification> {
        val sub = call.target.targetStatement(program.builtinFunctions) as? Subroutine ?: return noModifications
        // Guard against direct or indirect self-recursive inline subs looping across folding iterations.
        if (sub in substitutedInlineCalls[call.position].orEmpty())
            return noModifications
        val substituted = evaluator.substituteInlineConstCall(call, program) ?: return noModifications
        substitutedInlineCalls.getOrPut(call.position) { mutableSetOf() } += sub
        sub.hasBeenInlined = true
        substituted.linkParents(parent)
        return listOf(AstReplaceNode(call, substituted, parent))
    }

    override fun after(forLoop: ForLoop, parent: Node): Iterable<AstModification> {
        fun adjustRangeDt(rangeFrom: NumericLiteral, targetDt: BaseDataType, rangeTo: NumericLiteral, stepLiteral: NumericLiteral?, range: RangeExpression): RangeExpression? {
            val fromCast = rangeFrom.cast(targetDt, true, program.target)
            val toCast = rangeTo.cast(targetDt, true, program.target)
            if(!fromCast.isValid || !toCast.isValid)
                return null

            val newStep =
                if(stepLiteral!=null) {
                    val stepCast = stepLiteral.cast(targetDt, true, program.target)
                    if(stepCast.isValid)
                        stepCast.valueOrZero()
                    else
                        range.step
                } else {
                    range.step
                }

            return RangeExpression(fromCast.valueOrZero(), toCast.valueOrZero(), newStep, range.position)
        }

        // adjust the datatype of a range expression in for loops to the loop variable.
        val iterableRange = forLoop.iterable as? RangeExpression ?: return noModifications
        val rangeFrom = iterableRange.from as? NumericLiteral
        val rangeTo = iterableRange.to as? NumericLiteral
        if(rangeFrom==null || rangeTo==null) return noModifications

        val loopvar = forLoop.loopVar.targetVarDecl() ?: return noModifications

        val stepLiteral = iterableRange.step as? NumericLiteral
        require(loopvar.datatype.isBasic)
        when(val loopvarSimpleDt = loopvar.datatype.base) {
            BaseDataType.UBYTE -> {
                if(rangeFrom.type != BaseDataType.UBYTE) {
                    // attempt to translate the iterable into ubyte values
                    val newIter = adjustRangeDt(rangeFrom, loopvarSimpleDt, rangeTo, stepLiteral, iterableRange)
                    if(newIter!=null)
                        return listOf(AstReplaceNode(forLoop.iterable, newIter, forLoop))
                }
            }
            BaseDataType.BYTE -> {
                if(rangeFrom.type != BaseDataType.BYTE) {
                    // attempt to translate the iterable into byte values
                    val newIter = adjustRangeDt(rangeFrom, loopvarSimpleDt, rangeTo, stepLiteral, iterableRange)
                    if(newIter!=null)
                        return listOf(AstReplaceNode(forLoop.iterable, newIter, forLoop))
                }
            }
            BaseDataType.UWORD -> {
                if(rangeFrom.type != BaseDataType.UWORD) {
                    // attempt to translate the iterable into uword values
                    val newIter = adjustRangeDt(rangeFrom, loopvarSimpleDt, rangeTo, stepLiteral, iterableRange)
                    if(newIter!=null)
                        return listOf(AstReplaceNode(forLoop.iterable, newIter, forLoop))
                }
            }
            BaseDataType.WORD -> {
                if(rangeFrom.type != BaseDataType.WORD) {
                    // attempt to translate the iterable into word values
                    val newIter = adjustRangeDt(rangeFrom, loopvarSimpleDt, rangeTo, stepLiteral, iterableRange)
                    if(newIter!=null)
                        return listOf(AstReplaceNode(forLoop.iterable, newIter, forLoop))
                }
            }
            else -> { /* nothing for floats, these are not allowed in for loops and will give an error elsewhere */ }
        }

        return noModifications
    }

    override fun after(decl: VarDecl, parent: Node): Iterable<AstModification> {
        if (decl.type == VarDeclType.CONST && decl.datatype.isPointer) {
            val sizer = program.target
            if (decl.datatype.size(sizer) > 1) {
                errors.err("due to internal compiler complexity, currently pointer variables with data type size > 1 cannot be const", decl.position)
            }
        }

        val numval = decl.value as? NumericLiteral
        if(decl.type== VarDeclType.CONST && numval!=null) {
            val valueDt = numval.inferType(program)
            if(valueDt issimpletype BaseDataType.LONG || decl.datatype.isLong) {
                return noModifications  // this is handled in the numericalvalue case
            }
            if(!(valueDt istype decl.datatype)) {
                if (decl.datatype.isPointer) {
                    // do not cast the value to the pointer's base numeric type here: on 32-bit pointer
                    // targets that makes the const value a LONG, which the numericalvalue case then
                    // shrinks back to a byte -> endless loop. The value is re-cast to the pointer base
                    // type on substitution by IdentifierReference.constValue() instead.
                    return noModifications
                }
                val cast = numval.cast(decl.datatype.base, true, program.target)
                if (cast.isValid) {
                    return listOf(AstReplaceNode(numval, cast.valueOrZero(), decl))
                }
            }
        }
        return noModifications
    }

    override fun after(repeatLoop: RepeatLoop, parent: Node): Iterable<AstModification> {
        val count = (repeatLoop.iterations as? NumericLiteral)?.number
        if(count!=null && floor(count)!=count) {
            val integer = NumericLiteral.optimalInteger(count.toInt(), repeatLoop.position)
            repeatLoop.iterations = integer
            integer.linkParents(repeatLoop)
        }
        return noModifications
    }

    override fun after(typecast: TypecastExpression, parent: Node): Iterable<AstModification> {
        val constValue = typecast.constValue(program) ?: return noModifications
        return listOf(AstReplaceNode(typecast, constValue, parent))
    }

    override fun after(subroutine: Subroutine, parent: Node): Iterable<AstModification> {
        val address = subroutine.asmAddress?.address
        if(address!=null) {
            val constAddress = address.constValue(program)
            if(constAddress!=null) {
                subroutine.asmAddress!!.address = constAddress
                constAddress.parent = subroutine
            }
        }
        return noModifications
    }

    private fun groupTwoFloatConstsTogether(expr: BinaryExpression,
       subExpr: BinaryExpression,
       leftIsConst: Boolean,
       rightIsConst: Boolean,
       subleftIsConst: Boolean,
       subrightIsConst: Boolean): AstModification?
    {
        // NOTE: THESE REORDERINGS ARE ONLY VALID FOR FLOATING POINT CONSTANTS

        if(expr.operator==subExpr.operator) {
            // both operators are the same.

            // If commutative,  we can simply shuffle the const operands around to optimize.
            if(expr.operator in CommutativeOperators && expr.maySwapOperandOrder()) {
                return if(leftIsConst) {
                    if(subleftIsConst)
                        AstShuffleOperands(expr, null, subExpr, subExpr.right, null, null, expr.left)
                    else
                        AstShuffleOperands(expr, null, subExpr, subExpr.left, null, expr.left, null)
                } else {
                    if(subleftIsConst)
                        AstShuffleOperands(expr, null, subExpr, null, subExpr.right, null, expr.right)
                    else
                        AstShuffleOperands(expr, null, subExpr, null, subExpr.left, expr.right, null)
                }
            }

            // If - or /,  we simetimes must reorder more, and flip operators (- -> +, / -> *)
            if(expr.operator=="-" || expr.operator=="/") {
                if(leftIsConst) {
                    return if (subleftIsConst) {
                        AstShuffleOperands(expr, if (expr.operator == "-") "+" else "*", subExpr, subExpr.right, null, expr.left, subExpr.left)
                    } else {
                        AstReplaceNode(expr,
                                BinaryExpression(
                                        BinaryExpression(expr.left, if (expr.operator == "-") "+" else "*", subExpr.right, subExpr.position),
                                        expr.operator, subExpr.left, expr.position),
                                expr.parent)
                    }
                } else {
                    return if(subleftIsConst) {
                        AstShuffleOperands(expr, null, subExpr, null, subExpr.right, null, expr.right)
                    } else {
                        AstReplaceNode(expr,
                                BinaryExpression(
                                        subExpr.left, expr.operator,
                                        BinaryExpression(expr.right, if (expr.operator == "-") "+" else "*", subExpr.right, subExpr.position),
                                        expr.position),
                                expr.parent)
                    }
                }
            }
            return null

        }
        else
        {

            if(expr.operator=="/" && subExpr.operator=="*") {
                if(leftIsConst) {
                    val change = if(subleftIsConst) {
                        // C1/(C2*V) -> (C1/C2)/V
                        BinaryExpression(
                                BinaryExpression(expr.left, "/", subExpr.left, subExpr.position),
                                "/",
                                subExpr.right, expr.position)
                    } else {
                        // C1/(V*C2) -> (C1/C2)/V
                        BinaryExpression(
                                BinaryExpression(expr.left, "/", subExpr.right, subExpr.position),
                                "/",
                                subExpr.left, expr.position)
                    }
                    return AstReplaceNode(expr, change, expr.parent)
                } else {
                    val change = if(subleftIsConst) {
                        // (C1*V)/C2 -> (C1/C2)*V
                        BinaryExpression(
                                BinaryExpression(subExpr.left, "/", expr.right, subExpr.position),
                                "*",
                                subExpr.right, expr.position)
                    } else {
                        // (V*C1)/C2 -> (C1/C2)*V
                        BinaryExpression(
                                BinaryExpression(subExpr.right, "/", expr.right, subExpr.position),
                                "*",
                                subExpr.left, expr.position)
                    }
                    return AstReplaceNode(expr, change, expr.parent)
                }
            }
            else if(expr.operator=="*" && subExpr.operator=="/" && subExpr.inferType(program) issimpletype BaseDataType.FLOAT) {
                // division optimizations only valid for floats
                if(leftIsConst) {
                    val change = if(subleftIsConst) {
                        // C1*(C2/V) -> (C1*C2)/V
                        BinaryExpression(
                                BinaryExpression(expr.left, "*", subExpr.left, subExpr.position),
                                "/",
                                subExpr.right, expr.position)
                    } else {
                        // C1*(V/C2) -> (C1/C2)*V
                        BinaryExpression(
                                BinaryExpression(expr.left, "/", subExpr.right, subExpr.position),
                                "*",
                                subExpr.left, expr.position)
                    }
                    return AstReplaceNode(expr, change, expr.parent)
                } else {
                    val change = if(subleftIsConst) {
                        // (C1/V)*C2 -> (C1*C2)/V
                        BinaryExpression(
                                BinaryExpression(subExpr.left, "*", expr.right, subExpr.position),
                                "/",
                                subExpr.right, expr.position)
                    } else {
                        // (V/C1)*C2 -> (C1/C2)*V
                        BinaryExpression(
                                BinaryExpression(expr.right, "/", subExpr.right, subExpr.position),
                                "*",
                                subExpr.left, expr.position)
                    }
                    return AstReplaceNode(expr, change, expr.parent)
                }
            }
            else if(expr.operator=="+" && subExpr.operator=="-") {
                if(leftIsConst){
                    val change = if(subleftIsConst){
                        // c1+(c2-v)  ->  (c1+c2)-v
                        BinaryExpression(
                                BinaryExpression(expr.left, "+", subExpr.left, subExpr.position),
                                "-",
                                subExpr.right, expr.position)
                    } else {
                        // c1+(v-c2)  ->  v+(c1-c2)
                        BinaryExpression(
                                BinaryExpression(expr.left, "-", subExpr.right, subExpr.position),
                                "+",
                                subExpr.left, expr.position)
                    }
                    return AstReplaceNode(expr, change, expr.parent)
                } else {
                    val change = if(subleftIsConst) {
                        // (c1-v)+c2  ->  (c1+c2)-v
                        BinaryExpression(
                                BinaryExpression(subExpr.left, "+", expr.right, subExpr.position),
                                "-",
                                subExpr.right, expr.position)
                    } else {
                        // (v-c1)+c2  ->  v+(c2-c1)
                        BinaryExpression(
                                BinaryExpression(expr.right, "-", subExpr.right, subExpr.position),
                                "+",
                                subExpr.left, expr.position)
                    }
                    return AstReplaceNode(expr, change, expr.parent)
                }
            }
            else if(expr.operator=="-" && subExpr.operator=="+") {
                if(leftIsConst) {
                    val change = if(subleftIsConst) {
                        // c1-(c2+v)  ->  (c1-c2)-v
                        BinaryExpression(
                                BinaryExpression(expr.left, "-", subExpr.left, subExpr.position),
                                "-",
                                subExpr.right, expr.position)
                    } else {
                        // c1-(v+c2)  ->  (c1-c2)-v
                        BinaryExpression(
                                BinaryExpression(expr.left, "-", subExpr.right, subExpr.position),
                                "-",
                                subExpr.left, expr.position)
                    }
                    return AstReplaceNode(expr, change, expr.parent)
                } else {
                    val change = if(subleftIsConst) {
                        // (c1+v)-c2  ->  v+(c1-c2)
                        BinaryExpression(
                                BinaryExpression(subExpr.left, "-", expr.right, subExpr.position),
                                "+",
                                subExpr.right, expr.position)
                    } else {
                        // (v+c1)-c2  ->  v+(c1-c2)
                        BinaryExpression(
                                BinaryExpression(subExpr.right, "-", expr.right, subExpr.position),
                                "+",
                                subExpr.left, expr.position)
                    }
                    return AstReplaceNode(expr, change, expr.parent)
                }
            }

            return null
        }
    }
}

/**
 * Custom modification to shuffle operands in binary expressions.
 * This is specific to constant folding optimization.
 */
private class AstShuffleOperands(
    val expr: BinaryExpression,
    val exprOperator: String?,
    val subExpr: BinaryExpression,
    val newExprLeft: Expression?,
    val newExprRight: Expression?,
    val newSubexprLeft: Expression?,
    val newSubexprRight: Expression?
) : AstModification() {
    override val affectedNodes = listOf(expr, subExpr)

    override fun perform() {
        if(exprOperator!=null) expr.operator = exprOperator
        if(newExprLeft!=null) expr.left = newExprLeft
        if(newExprRight!=null) expr.right = newExprRight
        if(newSubexprLeft!=null) subExpr.left = newSubexprLeft
        if(newSubexprRight!=null) subExpr.right = newSubexprRight
    }
}
