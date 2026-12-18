package prog8.codegen.intermediate

import prog8.code.*
import prog8.code.ast.*
import prog8.code.core.*
import prog8.intermediate.*


internal class ExpressionCodeResult(val chunks: IRCodeChunks, val dt: IRDataType, val resultReg: Int, val resultFpReg: Int,
                                    val multipleResultRegs: List<Int> = emptyList(), val multipleResultFpRegs: List<Int> = emptyList()
) {
    constructor(chunk: IRCodeChunk, dt: IRDataType, resultReg: Int, resultFpReg: Int, multipleResultRegs: List<Int> = emptyList(), multipleResultFpRegs: List<Int> = emptyList())
            : this(listOf(chunk), dt, resultReg, resultFpReg, multipleResultRegs, multipleResultFpRegs)

    companion object {
        val EMPTY: ExpressionCodeResult = ExpressionCodeResult(emptyList(), IRDataType.BYTE, -1, -1)
    }

    init {
        if(resultReg!=-1) require(resultFpReg==-1)
        if(resultFpReg!=-1) require(resultReg==-1)
    }
}

/**
 * True if the explicit CMPI #0 that would test a translated result value against zero can be
 * skipped, because the last emitted instruction of that translation already sets the status
 * bits. This is only allowed on targets that honor the "multi-byte ops set status bits based
 * on the full value" contract (see CpuType.statusBitsOnMultiByteOps): on 8-bit targets,
 * multi-byte ops may only set Z from the last byte, so the explicit CMPI is required there.
 *
 * Note: when the CMPI is skipped, a following branch tests Z meaning "the compared value is
 * zero". That is only meaningful when the last instruction was itself a CMP/CMPI/SGN/BITTST
 * (what OpcodesThatSetStatusbits guarantees). A future target that honors the contract while
 * setting status bits with other instructions must re-check this assumption.
 */
internal fun CpuType.canSkipExplicitCmpi(lastInstr: IRInstruction?): Boolean =
        statusBitsOnMultiByteOps && lastInstr != null && lastInstr.opcode in OpcodesThatSetStatusbits

internal class ExpressionGen(private val codeGen: IRCodeGen) {

    internal fun structInstanceLabel(name: String) = "$StStructInstanceBlockName.${name.replace('.', '_')}"

    // A memory-mapped struct instance has a fixed address instead of compiler-owned storage.
    internal fun structInstanceMemAddress(name: String): UInt? {
        val node = codeGen.symbolTable.lookup(name)
        return if(node is StMemVar && node.dt.isStructInstance) node.address else null
    }

    fun translateExpression(expr: PtExpression): ExpressionCodeResult {
        return when (expr) {
            is PtIrRegister -> {
                if(expr.type.isFloat)
                    ExpressionCodeResult(emptyList(), IRDataType.FLOAT, -1, expr.register)
                else
                    ExpressionCodeResult(emptyList(), codeGen.irType(expr.type), expr.register, -1)
            }
            is PtBool -> {
                val code = IRCodeChunk(null, null)
                val resultRegister = codeGen.registers.next(IRDataType.BYTE)
                code += IRInstructions.load(IRDataType.BYTE, resultRegister, expr.asInt())
                ExpressionCodeResult(code, IRDataType.BYTE, resultRegister, -1)
            }
            is PtNumber -> {
                val vmDt = codeGen.irType(expr.type)
                val code = IRCodeChunk(null, null)
                if(vmDt==IRDataType.FLOAT) {
                    val resultFpRegister = codeGen.registers.next(IRDataType.FLOAT)
                    code += IRInstructions.loadFloat(resultFpRegister, expr.number)
                    ExpressionCodeResult(code, vmDt,-1, resultFpRegister)
                }
                else {
                    val resultRegister = codeGen.registers.next(vmDt)
                    code += IRInstructions.load(vmDt, resultRegister, expr.number.toInt())
                    ExpressionCodeResult(code, vmDt, resultRegister, -1)
                }
            }
            is PtIdentifier -> {
                val code = IRCodeChunk(null, null)
                if(expr.type.isStructInstance) {
                    val dt = addressDtFor(codeGen.options.compTarget)
                    val resultRegister = codeGen.registers.next(dt)
                    val memAddress = structInstanceMemAddress(expr.name)
                    if(memAddress!=null)
                        code += IRInstructions.load(dt, resultRegister, memAddress.toInt())
                    else
                        code += IRInstructions.loadAddress(dt, resultRegister, structInstanceLabel(expr.name))
                    return ExpressionCodeResult(code, dt, resultRegister, -1)
                }
                // Check if this identifier is a constant - if so, use LOAD instead of LOADM to get the constant value directly
                val stNode = codeGen.symbolTable.lookup(expr.name)
                val isConstant = stNode is StConstant && stNode.value != null

                if (isConstant || expr.type.isPassByValue) {
                    val vmDt = codeGen.irType(expr.type)
                    if(vmDt==IRDataType.FLOAT) {
                        val resultFpRegister = codeGen.registers.next(IRDataType.FLOAT)
                        code += if (isConstant) {
                            IRInstructions.loadAddress(IRDataType.FLOAT, resultFpRegister, expr.name)
                        } else {
                            IRInstructions.loadMemory(Opcode.LOADM, IRDataType.FLOAT, resultFpRegister, IRMemory.direct(expr.name))
                        }
                        ExpressionCodeResult(code, vmDt, -1, resultFpRegister)
                    }
                    else {
                        val resultRegister = codeGen.registers.next(vmDt)
                        code += if (isConstant) {
                            IRInstructions.loadAddress(vmDt, resultRegister, expr.name)
                        } else {
                            IRInstructions.loadMemory(Opcode.LOADM, vmDt, resultRegister, IRMemory.direct(expr.name))
                        }
                        ExpressionCodeResult(code, vmDt, resultRegister, -1)
                    }
                } else {
                    // for strings and arrays etc., load the *address* of the value instead
                    // for arrays this could mean a split word array, in which case we take the address of the _lsb array which comes first
                    val vmDt = if(expr.type.isUndefined) IRDataType.WORD else codeGen.irType(expr.type)
                    val resultRegister = codeGen.registers.next(vmDt)
                    val labelsymbol = if(expr.type.isSplitWordArray(codeGen.options.compTarget)) expr.name+"_lsb" else expr.name
                    code += IRInstructions.loadAddress(vmDt, resultRegister, labelsymbol)
                    ExpressionCodeResult(code, vmDt, resultRegister, -1)
                }
            }
            is PtAddressOf -> translate(expr)
            is PtMemoryByte -> translate(expr)
            is PtTypeCast -> translate(expr)
            is PtPrefix -> translate(expr)
            is PtArrayIndexer -> translate(expr)
            is PtBinaryExpression -> translate(expr)
            is PtIfExpression -> translate(expr)
            is PtBranchCondExpression -> translate(expr)
            is PtFunctionCall -> translate(expr, true)
            is PtContainmentCheck -> translate(expr)
            is PtPointerDeref -> translate(expr)
            is PtConstant -> {
                val slab = expr.memorySlab
                // Check if the constant has a numeric value or is a memory slab reference
                if(slab != null) {
                    val slabDt = codeGen.irType(expr.type)
                    val code = IRCodeChunk(null, null)
                    val resultReg = codeGen.registers.next(slabDt)
                    code += IRInstructions.loadAddress(slabDt, resultReg, "${StMemorySlabBlockName}.${slab.name}")
                    ExpressionCodeResult(code, slabDt, resultReg, -1)
                } else if(expr.value != null) {
                    TODO("didn't expect PtConstant to appear here ${expr.position}")
//                    val vmDt = irType(expr.type)
//                    val code = IRCodeChunk(null, null)
//                    val resultRegister = codeGen.registers.next(vmDt)
//                    code += IRInstructions.load(vmDt, resultRegister, expr.value!!.toInt())
//                    ExpressionCodeResult(code, vmDt, resultRegister, -1)
                } else {
                    // Regular constant reference - look up in symbol table
                    TODO("didn't expect PtConstant to appear here ${expr.position}")
//                    val vmDt = irType(expr.type)
//                    val code = IRCodeChunk(null, null)
//                    val resultRegister = codeGen.registers.next(vmDt)
//                    code += IRInstructions.loadAddress(vmDt, resultRegister, name)
//                    ExpressionCodeResult(code, vmDt, resultRegister, -1)
                }
            }
            is PtRange,
            is PtArray,
            is PtString -> throw AssemblyError("range/arrayliteral/string should no longer occur as expression")
        }
    }

    internal fun getAddressAndOffset(expression: PtExpression): Pair<PtExpression?, Int?> {
        // if the expression is of the form  address + offset (where offset<=65535), return those components
        if(expression is PtBinaryExpression && expression.operator=="+") {
            val offset=expression.right as? PtNumber
            if(offset!=null && offset.number.toInt()<=65535) {
                return expression.left to offset.number.toInt()
            }
        }
        return null to null
    }

    private fun unwrapAddressCasts(expr: PtExpression): PtExpression {
        // only compiler-synthesized (implicit) casts are transparent; an explicit user cast
        // (e.g. ^^T as uword) narrows the address by intent and must not be treated as the pointer
        var e = expr
        while(e is PtTypeCast) {
            val inner = e.value
            if(e.implicit && inner.type.isPointer && (e.type.isPointer || e.type.isUnsignedWord || e.type.isLong))
                e = inner
            else break
        }
        return e
    }

    private fun unwrapIndexCasts(expr: PtExpression): PtExpression {
        var e = expr
        while(e is PtTypeCast) {
            val inner = e.value
            if((inner.type.isByte || inner.type.isWord) && (e.type.isLong || e.type.isPointer))
                e = inner
            else break
        }
        return e
    }

    private fun pointerElementSize(pointerType: DataType): Int =
        if(pointerType.sub!=null)
            codeGen.program.memsizer.memorySize(pointerType.sub!!)
        else
            pointerType.subType?.memsize(codeGen.program.memsizer) ?: 1

    private fun parseScaledIndex(expr: PtExpression): Pair<PtExpression, Int>? {
        var indexRaw: PtExpression
        val scale: Int
        val e = unwrapAddressCasts(expr)
        if(e is PtBinaryExpression && e.operator=="<<") {
            val shift = (e.right as? PtNumber)?.number ?: return null
            if(shift<0 || shift>15 || shift%1.0!=0.0) return null
            scale = 1 shl shift.toInt()
            indexRaw = e.left
        } else if(e is PtBinaryExpression && e.operator=="*") {
            val leftConst = e.left as? PtNumber
            val rightConst = e.right as? PtNumber
            val factor = rightConst?.number ?: leftConst?.number ?: return null
            if(factor<1 || factor>65535 || factor%1.0!=0.0) return null
            scale = factor.toInt()
            indexRaw = if(rightConst!=null) e.left else e.right
        } else {
            scale = 1
            indexRaw = e
        }
        val index = unwrapIndexCasts(indexRaw)
        if(index is PtNumber || index.asConstInteger()!=null) return null
        if(index.type.base !in setOf(BaseDataType.UBYTE, BaseDataType.BYTE, BaseDataType.UWORD, BaseDataType.WORD)) return null
        return index to scale
    }

    private fun translateIndexedAddress(
        pointerExpr: PtExpression,
        indexExpr: PtExpression,
        scale: Int,
        displacement: Int
    ): Pair<IRCodeChunks, MemoryReference>? {
        if(scale !in 1..65535 || displacement !in 0..65535) return null
        val chunks = mutableListOf<IRCodeChunkBase>()
        val pointerTr = translateExpression(pointerExpr)
        if(pointerTr.resultReg < 0 || (pointerTr.dt != IRDataType.POINTER && pointerTr.dt != IRDataType.LONG)) return null
        addToResult(chunks, pointerTr, pointerTr.resultReg, -1)
        val [indexChunks, indexReg] = codeGen.loadIndexReg(indexExpr, true)
        chunks += indexChunks
        val memory = IRMemory.indirectIndexed(pointerTr.resultReg, indexReg, IRDataType.WORD, scale = scale, displacement = displacement)
        return chunks to memory
    }

    /**
     * Recognizes pointer-plus-scaled-index address expressions (including opcodes' `PtAddressOf`
     * from array element form) and returns an IndirectIndexed memory reference when supported.
     */
    internal fun tryTranslateIndexedAddress(
        address: PtExpression
    ): Pair<IRCodeChunks, MemoryReference>? {
        if(!codeGen.supportsIndirectIndexedMemory) return null
        var extraOffset = 0
        var expr = unwrapAddressCasts(address)
        while(expr is PtBinaryExpression && expr.operator=="+" && expr.right is PtNumber) {
            val n = (expr.right as PtNumber).number
            if(n<0 || n%1.0!=0.0) return null
            extraOffset += n.toInt()
            if(extraOffset > 65535) return null
            expr = unwrapAddressCasts(expr.left)
        }
        if(extraOffset !in 0..65535) return null

        if(expr is PtAddressOf && expr.isFromArrayElement && expr.identifier?.type?.isPointer==true) {
            val pointer = expr.identifier!!
            val index = expr.arrayIndexExpr ?: return null
            if(index is PtNumber || index.asConstInteger()!=null) return null
            return translateIndexedAddress(pointer, unwrapIndexCasts(index), pointerElementSize(pointer.type), extraOffset)
        }

        if(expr !is PtBinaryExpression || expr.operator!="+") return null
        val left = unwrapAddressCasts(expr.left)
        val right = unwrapAddressCasts(expr.right)
        val pointer: PtExpression
        val indexPart: PtExpression
        when {
            left.type.isPointer && !right.type.isPointer -> { pointer = left; indexPart = right }
            right.type.isPointer && !left.type.isPointer -> { pointer = right; indexPart = left }
            else -> return null
        }
        val [indexExpr, scale] = parseScaledIndex(indexPart) ?: return null
        return translateIndexedAddress(pointer, indexExpr, scale, extraOffset)
    }


    /**
     * The memory reference for an access at [address]: an indexed reference when the address has the
     * pointer-plus-scaled-index form, otherwise the address in a register plus a zero (or, with
     * [splitConstantOffset], the constant offset of the address) displacement.
     */
    internal fun translateAddressMemory(
        address: PtExpression,
        splitConstantOffset: Boolean
    ): Pair<IRCodeChunks, MemoryReference> {
        tryTranslateIndexedAddress(address)?.let { return it }
        val [base, offset] = if(splitConstantOffset) getAddressAndOffset(address) else (null to null)
        val tr = translateExpression(base ?: address)
        return tr.chunks to IRMemory.indirect(tr.resultReg, offset ?: 0)
    }

    private fun translate(deref: PtPointerDeref): ExpressionCodeResult {
        // Direct struct instance field access: emit a direct memory load using the
        // instance's compile-time-constant storage label + field offset.
        // Only for scalar and pointer fields: for array (and nested struct) fields the
        // expression value is the field's address, which the generic path below handles.
        val startpointer = deref.startpointer
        if (startpointer.type.isStructInstance && !deref.derefLast && deref.chain.size == 1) {
            val struct = startpointer.type.subType as? StStruct
            if (struct != null) {
                val field = struct.getField(deref.chain[0], codeGen.program.memsizer)
                if (!field.first.isArray && !field.first.isStructInstance) {
                    val fieldVmDt = codeGen.irType(field.first)
                    val memAddress = structInstanceMemAddress(startpointer.name)
                    val instanceLabel = if (memAddress != null) null else structInstanceLabel(startpointer.name)
                    val result = mutableListOf<IRCodeChunkBase>()
                    if (fieldVmDt == IRDataType.FLOAT) {
                        val fpReg = codeGen.registers.next(IRDataType.FLOAT)
                        if (memAddress != null)
                            addInstr(result, IRInstructions.loadMemory(Opcode.LOADM, IRDataType.FLOAT, fpReg, IRMemory.direct(memAddress, field.second)), null)
                        else
                            addInstr(result, IRInstructions.loadMemory(Opcode.LOADM, IRDataType.FLOAT, fpReg, IRMemory.direct(instanceLabel!!, field.second)), null)
                        return ExpressionCodeResult(result, fieldVmDt, -1, fpReg)
                    } else {
                        val r = codeGen.registers.next(fieldVmDt)
                        if (memAddress != null)
                            addInstr(result, IRInstructions.loadMemory(Opcode.LOADM, fieldVmDt, r, IRMemory.direct(memAddress, field.second)), null)
                        else
                            addInstr(result, IRInstructions.loadMemory(Opcode.LOADM, fieldVmDt, r, IRMemory.direct(instanceLabel!!, field.second)), null)
                        return ExpressionCodeResult(result, fieldVmDt, r, -1)
                    }
                }
            }
        }

        val result = mutableListOf<IRCodeChunkBase>()
        val pointerReg: Int
        val tr = translateExpression(deref.startpointer)
        result += tr.chunks
        pointerReg = tr.resultReg

        val [instructions, offset] = traverseRestOfDerefChainToCalculateFinalAddress(deref, pointerReg)
        result += instructions

        // For inline array fields (not pointer fields), return the address (ptr+offset) instead of loading from it
        if(deref.type.isArray && !deref.derefLast) {
            if(offset > 0)
                addInstr(result, IRInstructions.binaryImmediate(Opcode.ADD, IRDataType.POINTER, pointerReg, offset), null)
            return ExpressionCodeResult(result, IRDataType.POINTER, pointerReg, -1)
        }

        return if(deref.type.isFloat) {
            val resultReg = codeGen.registers.next(IRDataType.FLOAT)
            addInstr(result, IRInstructions.loadMemory(Opcode.LOADI, IRDataType.FLOAT, resultReg, IRMemory.indirect(pointerReg, offset)), null)
            ExpressionCodeResult(result, IRDataType.FLOAT, -1, resultReg)
        } else {
            val irdt = codeGen.irType(deref.type)
            val resultReg = codeGen.registers.next(irdt)
            addInstr(result, IRInstructions.loadMemory(Opcode.LOADI, irdt, resultReg, IRMemory.indirect(pointerReg, offset)), null)
            ExpressionCodeResult(result, irdt, resultReg, -1)
        }
    }

    private fun translate(ifExpr: PtIfExpression): ExpressionCodeResult {

        if((ifExpr.condition as? PtPrefix)?.operator=="not")
            throw AssemblyError("not prefix in ifexpression should have been replaced by swapped values")

        val result = mutableListOf<IRCodeChunkBase>()
        val trueTr = translateExpression(ifExpr.truevalue)
        val falseTr = translateExpression(ifExpr.falsevalue)
        val falseLabel = codeGen.createLabelName()
        val endLabel = codeGen.createLabelName()
        val irDt = codeGen.irType(ifExpr.type)

        if(ifExpr.condition is PtBinaryExpression) {
            val useBIT = checkIfConditionCanUseBIT(ifExpr.condition as PtBinaryExpression)
            if(useBIT!=null) {
                // use a BITTST instruction to test any single bit
                val (testBitSet, expression, bitmask) = useBIT
                val bitPos = Integer.numberOfTrailingZeros(bitmask)
                val tr = translateExpression(expression)
                addToResult(result, tr, tr.resultReg, -1)
                addInstr(result, bitTest(tr.dt, tr.resultReg, bitPos), null)
                if(testBitSet)
                    addInstr(result, IRInstructions.branch(Opcode.BSTEQ, codeLabel(falseLabel)), null)
                else
                    addInstr(result, IRInstructions.branch(Opcode.BSTNE, codeLabel(falseLabel)), null)
                addToResult(result, trueTr, trueTr.resultReg, -1)
                addInstr(result, IRInstructions.jump(codeLabel(endLabel)), null)
                result += IRCodeChunk(falseLabel, null)
                addToResult(result, falseTr, trueTr.resultReg, -1)
                result += IRCodeChunk(endLabel, null)
                return ExpressionCodeResult(result, irDt, trueTr.resultReg, -1)
            }
        }


        // Use status flags from condition expression when possible, avoiding redundant CMPI #0
        val condTr = translateExpression(ifExpr.condition)
        addToResult(result, condTr, condTr.resultReg, -1)
        val lastInstr = condTr.chunks.lastOrNull()?.instructions?.lastOrNull()
        val skipCmpi = codeGen.options.compTarget.cpu.canSkipExplicitCmpi(lastInstr)
        if (!skipCmpi) {
            addInstr(result, IRInstructions.compareImmediate(IRDataType.BYTE, condTr.resultReg, 0), null)
        }
        addInstr(result, IRInstructions.branch(Opcode.BSTEQ, codeLabel(falseLabel)), null)

        if (irDt != IRDataType.FLOAT) {
            addToResult(result, trueTr, trueTr.resultReg, -1)
            addInstr(result, IRInstructions.jump(codeLabel(endLabel)), null)
            result += IRCodeChunk(falseLabel, null)
            addToResult(result, falseTr, trueTr.resultReg, -1)
            result += IRCodeChunk(endLabel, null)
            return ExpressionCodeResult(result, irDt, trueTr.resultReg, -1)
        } else {
            addToResult(result, trueTr, -1, trueTr.resultFpReg)
            addInstr(result, IRInstructions.jump(codeLabel(endLabel)), null)
            result += IRCodeChunk(falseLabel, null)
            addToResult(result, falseTr, -1, trueTr.resultFpReg)
            result += IRCodeChunk(endLabel, null)
            return ExpressionCodeResult(result, irDt, -1, trueTr.resultFpReg)
        }
    }

    private fun translate(branchExpr: PtBranchCondExpression): ExpressionCodeResult {
        val result = mutableListOf<IRCodeChunkBase>()
        val trueTr = translateExpression(branchExpr.truevalue)
        val falseTr = translateExpression(branchExpr.falsevalue)
        val trueLabel = codeGen.createLabelName()
        val endLabel = codeGen.createLabelName()
        val irDt = codeGen.irType(branchExpr.type)

        if(branchExpr.condition==BranchCondition.CC && irDt==IRDataType.BYTE) {
            if(branchExpr.truevalue.asConstInteger()==0 && branchExpr.falsevalue.asConstInteger()==1) {
                result.add(IRCodeChunk(null, null).also {
                    it += IRInstructions.load(irDt, trueTr.resultReg, 0)
                    it += IRInstructions.unary(Opcode.ROXL, irDt, trueTr.resultReg)
                })
                return ExpressionCodeResult(result, irDt, trueTr.resultReg, -1)
            }
            else if(branchExpr.truevalue.asConstInteger()==1 && branchExpr.falsevalue.asConstInteger()==0) {
                result.add(IRCodeChunk(null, null).also {
                    it += IRInstructions.load(irDt, trueTr.resultReg, 0)
                    it += IRInstructions.unary(Opcode.ROXL, irDt, trueTr.resultReg)
                    it += IRInstructions.binaryImmediate(Opcode.XOR, irDt, trueTr.resultReg, 1)
                })
                return ExpressionCodeResult(result, irDt, trueTr.resultReg, -1)
            }
        }
        else if(branchExpr.condition==BranchCondition.CS) {
            if(branchExpr.truevalue.asConstInteger()==0 && branchExpr.falsevalue.asConstInteger()==1) {
                result.add(IRCodeChunk(null, null).also {
                    it += IRInstructions.load(irDt, trueTr.resultReg, 0)
                    it += IRInstructions.unary(Opcode.ROXL, irDt, trueTr.resultReg)
                    it += IRInstructions.binaryImmediate(Opcode.XOR, irDt, trueTr.resultReg, 1)
                })
                return ExpressionCodeResult(result, irDt, trueTr.resultReg, -1)
            }
            else if(branchExpr.truevalue.asConstInteger()==1 && branchExpr.falsevalue.asConstInteger()==0) {
                result.add(IRCodeChunk(null, null).also {
                    it += IRInstructions.load(irDt, trueTr.resultReg, 0)
                    it += IRInstructions.unary(Opcode.ROXL, irDt, trueTr.resultReg)
                })
                return ExpressionCodeResult(result, irDt, trueTr.resultReg, -1)
            }
        }

        val branchInstr = codeGen.IRBranchInstr(branchExpr.condition, trueLabel)
        addInstr(result, branchInstr, null)

        if (irDt != IRDataType.FLOAT) {
            addToResult(result, falseTr, trueTr.resultReg, -1)
            addInstr(result, IRInstructions.jump(codeLabel(endLabel)), null)
            result += IRCodeChunk(trueLabel, null)
            addToResult(result, trueTr, trueTr.resultReg, -1)
            result += IRCodeChunk(endLabel, null)
            return ExpressionCodeResult(result, irDt, trueTr.resultReg, -1)
        } else {
            addToResult(result, falseTr, -1, trueTr.resultFpReg)
            addInstr(result, IRInstructions.jump(codeLabel(endLabel)), null)
            result += IRCodeChunk(trueLabel, null)
            addToResult(result, trueTr, -1, trueTr.resultFpReg)
            result += IRCodeChunk(endLabel, null)
            return ExpressionCodeResult(result, irDt, -1, trueTr.resultFpReg)
        }
    }

    private fun translate(expr: PtAddressOf): ExpressionCodeResult {
        val vmDt = IRDataType.POINTER
        // note: LOAD <symbol>  gets you the address of the symbol, whereas LOADM <symbol> would get you the value stored at that location
        val result = mutableListOf<IRCodeChunkBase>()
        val identifier = expr.identifier

        fun loadAddressOfArrayLabel(reg: Int) {
            if (identifier!!.type.isStructInstance) {
                val memAddress = structInstanceMemAddress(identifier.name)
                if(memAddress!=null)
                    addInstr(result, IRInstructions.load(vmDt, reg, memAddress.toInt()), null)
                else
                    addInstr(result, IRInstructions.loadAddress(vmDt, reg, structInstanceLabel(identifier.name)), null)
            } else if (expr.isMsbForSplitArray) {
                addInstr(result, IRInstructions.loadAddress(vmDt, reg, identifier.name + "_msb"), null)
            } else if (identifier.type.isSplitWordArray(codeGen.options.compTarget)) {
                // the _lsb split array comes first in memory
                addInstr(result, IRInstructions.loadAddress(vmDt, reg, identifier.name + "_lsb"), null)
            } else
                addInstr(result, IRInstructions.loadAddress(vmDt, reg, identifier.name), null)
        }

        if(expr.isFromArrayElement) {
            val indexTr = translateExpression(expr.arrayIndexExpr!!)
            addToResult(result, indexTr, indexTr.resultReg, -1)
            val indexWordReg = if(indexTr.dt==IRDataType.BYTE) {
                val ixWord = codeGen.registers.next(IRDataType.WORD)
                addInstr(result, IRInstructions.binary(Opcode.EXT, IRDataType.BYTE, ixWord, indexTr.resultReg), null)
                ixWord
            } else indexTr.resultReg
            val resultRegister = codeGen.registers.next(vmDt)
            if(identifier!!.type.isUnsignedWord) {
                require(!expr.isMsbForSplitArray)
                result += IRCodeChunk(null, null).also {
                    val ptr = codeGen.symbolTable.lookup(identifier.name)
                    it += if(ptr is StConstant) {
                        if(ptr.value != null)
                            IRInstructions.load(vmDt, resultRegister, ptr.value!!.toInt())
                        else
                            TODO("LOAD memory() address? $ptr")
                    }
                    else
                        IRInstructions.loadMemory(Opcode.LOADM, vmDt, resultRegister, IRMemory.direct(identifier.name))
                    it += IRInstructions.binary(Opcode.ADDR, IRDataType.POINTER, resultRegister, indexWordReg)
                }
            } else if(identifier.type.isPointer) {
                // apply pointer arithmetic for the array indexing
                val eltSize = if(identifier.type.sub!=null)
                        codeGen.program.memsizer.memorySize(identifier.type.sub!!)
                    else
                        identifier.type.subType!!.memsize(codeGen.program.memsizer)
                result += IRCodeChunk(null, null).also {
                    addInstr(result, IRInstructions.loadMemory(Opcode.LOADM, vmDt, resultRegister, IRMemory.direct(identifier.name)), null)
                    if (eltSize > 1) {
                        it += codeGen.multiplyByConst(DataType.UWORD, indexWordReg, eltSize)
                    }
                    it += IRInstructions.binary(Opcode.ADDR, IRDataType.POINTER, resultRegister, indexWordReg)
                }
            } else {
                // regular array indexing
                val eltSize = codeGen.program.memsizer.memorySize(identifier.type, 1)
                result += IRCodeChunk(null, null).also {
                    loadAddressOfArrayLabel(resultRegister)
                    if (eltSize > 1 && !identifier.type.isSplitWordArray(codeGen.options.compTarget)) {
                        it += codeGen.multiplyByConst(DataType.UWORD, indexWordReg, eltSize)
                    }
                    it += IRInstructions.binary(Opcode.ADDR, IRDataType.POINTER, resultRegister, indexWordReg)
                }
            }
            return ExpressionCodeResult(result, vmDt, resultRegister, -1)
        } else if(expr.identifier!=null ) {
            val resultRegister = codeGen.registers.next(vmDt)
            loadAddressOfArrayLabel(resultRegister)
            return ExpressionCodeResult(result, vmDt, resultRegister, -1)
        } else {
            require(vmDt == IRDataType.POINTER)
            val pointerTr = translateExpression(expr.dereference!!.startpointer)
            result += pointerTr.chunks
            val [instructions, offset] = traverseRestOfDerefChainToCalculateFinalAddress(expr.dereference!!, pointerTr.resultReg)
            result += instructions
            addInstr(result, IRInstructions.binaryImmediate(Opcode.ADD, IRDataType.POINTER, pointerTr.resultReg, offset), null)
            return ExpressionCodeResult(result, vmDt, pointerTr.resultReg, -1)
        }
    }

    private fun translate(mem: PtMemoryByte): ExpressionCodeResult {
        val result = mutableListOf<IRCodeChunkBase>()
        val resultRegister = codeGen.registers.next(IRDataType.BYTE)

        val constAddress = mem.address as? PtNumber
        if(constAddress!=null) {
            addInstr(result, IRInstructions.loadMemory(Opcode.LOADM, IRDataType.BYTE, resultRegister, IRMemory.direct(constAddress.number.toUInt().toAddress())), null)
            return ExpressionCodeResult(result, IRDataType.BYTE, resultRegister, -1)
        }

        val ptrWithOffset = mem.address as? PtBinaryExpression
        if(ptrWithOffset!=null) {
            if(ptrWithOffset.operator=="+" && ptrWithOffset.left is PtIdentifier) {
                val constOffset = (ptrWithOffset.right as? PtNumber)?.number?.toInt()
                if(constOffset!=null && constOffset in 0..65535) {
                    // load the pointer through the normal identifier translation, and fold the
                    // constant offset into the indirect load's displacement
                    val ptrTr = translateExpression(ptrWithOffset.left)
                    addToResult(result, ptrTr, ptrTr.resultReg, -1)
                    addInstr(result, IRInstructions.loadMemory(Opcode.LOADI, IRDataType.BYTE, resultRegister, IRMemory.indirect(ptrTr.resultReg, constOffset)), null)
                    return ExpressionCodeResult(result, IRDataType.BYTE, resultRegister, -1)
                }
            }
        }

        val [addressChunks, memory] = translateAddressMemory(mem.address, splitConstantOffset = false)
        result += addressChunks
        addInstr(result, IRInstructions.loadMemory(Opcode.LOADI, IRDataType.BYTE, resultRegister, memory), null)
        return ExpressionCodeResult(result, IRDataType.BYTE, resultRegister, -1)
    }

    private fun translate(check: PtContainmentCheck): ExpressionCodeResult {
        val elementDt = check.needle.type
        val result = mutableListOf<IRCodeChunkBase>()

        if(check.haystackValues!=null) {
            val haystack = check.haystackValues!!.children.map {
                if(it is PtBool) it.asInt()
                else (it as PtNumber).number.toInt()
            }
            when {
                elementDt.isWordOrByteOrBool || elementDt.isPointer -> {
                    if (elementDt.isByteOrBool) require(haystack.size in 0..PtContainmentCheck.MAX_SIZE_FOR_INLINE_CHECKS_BYTE)
                    if (elementDt.isWord) require(haystack.size in 0..PtContainmentCheck.MAX_SIZE_FOR_INLINE_CHECKS_WORD)
                    val gottemLabel = codeGen.createLabelName()
                    val endLabel = codeGen.createLabelName()
                    val elementTr = translateExpression(check.needle)
                    addToResult(result, elementTr, elementTr.resultReg, -1)
                    val boolResultRegister = if(elementDt.isByteOrBool) elementTr.resultReg else codeGen.registers.next(IRDataType.BYTE)
                    result += IRCodeChunk(null, null).also {
                        for(value in haystack){
                            it += IRInstructions.compareImmediate(codeGen.irType(elementDt), elementTr.resultReg, value)
                            it += IRInstructions.branch(Opcode.BSTEQ, codeLabel(gottemLabel))
                        }
                        it += IRInstructions.load(IRDataType.BYTE, boolResultRegister, 0)
                        it += IRInstructions.jump(codeLabel(endLabel))
                    }
                    addInstr(result, IRInstructions.load(IRDataType.BYTE, boolResultRegister, 1), gottemLabel)
                    result += IRCodeChunk(endLabel, null)
                    return ExpressionCodeResult(result, IRDataType.BYTE, boolResultRegister, -1)
                }
                elementDt.isFloat -> throw AssemblyError("containmentchecks for floats should always be done on an array variable with subroutine")
                else -> throw AssemblyError("weird dt $elementDt")
            }
        }

        val haystackVar = check.haystackHeapVar!!
        val addressDt = codeGen.addressDt
        when {
            haystackVar.type.isString -> {
                val elementTr = translateExpression(check.needle)
                addToResult(result, elementTr, elementTr.resultReg, -1)
                val iterableTr = translateExpression(haystackVar)
                addToResult(result, iterableTr, iterableTr.resultReg, -1)
                val resultReg = codeGen.registers.next(IRDataType.BYTE)
                result += codeGen.makeSyscall(IMSyscall.STRING_CONTAINS, listOf(IRDataType.BYTE to elementTr.resultReg, addressDt to iterableTr.resultReg), IRDataType.BYTE to resultReg)
                addInstr(result, IRInstructions.compareImmediate(IRDataType.BYTE, resultReg, 0), null)
                return ExpressionCodeResult(result, IRDataType.BYTE, resultReg, -1)
            }
            haystackVar.type.isByteArray -> {
                val elementTr = translateExpression(check.needle)
                addToResult(result, elementTr, elementTr.resultReg, -1)
                val iterableTr = translateExpression(haystackVar)
                addToResult(result, iterableTr, iterableTr.resultReg, -1)
                val lengthReg = codeGen.registers.next(IRDataType.WORD)
                val iterableLength = codeGen.symbolTable.getLength(haystackVar.name)
                addInstr(result, IRInstructions.load(IRDataType.WORD, lengthReg, iterableLength!!), null)
                val resultReg = codeGen.registers.next(IRDataType.BYTE)
                result += codeGen.makeSyscall(IMSyscall.BYTEARRAY_CONTAINS, listOf(IRDataType.BYTE to elementTr.resultReg, addressDt to iterableTr.resultReg, IRDataType.WORD to lengthReg), IRDataType.BYTE to resultReg)
                addInstr(result, IRInstructions.compareImmediate(IRDataType.BYTE, resultReg, 0), null)
                return ExpressionCodeResult(result, IRDataType.BYTE, resultReg, -1)
            }
            haystackVar.type.isWordArray -> {
                val elementTr = translateExpression(check.needle)
                addToResult(result, elementTr, elementTr.resultReg, -1)
                val iterableTr = translateExpression(haystackVar)
                addToResult(result, iterableTr, iterableTr.resultReg, -1)
                val lengthReg = codeGen.registers.next(IRDataType.WORD)
                val iterableLength = codeGen.symbolTable.getLength(haystackVar.name)
                addInstr(result, IRInstructions.load(IRDataType.WORD, lengthReg, iterableLength!!), null)
                val resultReg = codeGen.registers.next(IRDataType.BYTE)
                val syscall = if(haystackVar.type.isSplitWordArray(codeGen.options.compTarget)) IMSyscall.SPLIT_WORDARRAY_CONTAINS else IMSyscall.WORDARRAY_CONTAINS
                result += codeGen.makeSyscall(syscall, listOf(IRDataType.WORD to elementTr.resultReg, addressDt to iterableTr.resultReg, IRDataType.WORD to lengthReg), IRDataType.BYTE to resultReg)
                addInstr(result, IRInstructions.compareImmediate(IRDataType.BYTE, resultReg, 0), null)
                return ExpressionCodeResult(result, IRDataType.BYTE, resultReg, -1)
            }
            haystackVar.type.isLongArray -> {
                val elementTr = translateExpression(check.needle)
                addToResult(result, elementTr, elementTr.resultReg, -1)
                val iterableTr = translateExpression(haystackVar)
                addToResult(result, iterableTr, iterableTr.resultReg, -1)
                val lengthReg = codeGen.registers.next(IRDataType.WORD)
                val resultReg = codeGen.registers.next(IRDataType.BYTE)
                val iterableLength = codeGen.symbolTable.getLength(haystackVar.name)
                addInstr(result, IRInstructions.load(IRDataType.WORD, lengthReg, iterableLength!!), null)
                result += codeGen.makeSyscall(IMSyscall.LONGARRAY_CONTAINS, listOf(IRDataType.LONG to elementTr.resultReg, addressDt to iterableTr.resultReg, IRDataType.WORD to lengthReg), IRDataType.BYTE to resultReg)
                addInstr(result, IRInstructions.compareImmediate(IRDataType.BYTE, resultReg, 0), null)
                return ExpressionCodeResult(result, IRDataType.BYTE, resultReg, -1)
            }
            haystackVar.type.isFloatArray -> {
                val elementTr = translateExpression(check.needle)
                addToResult(result, elementTr, -1, elementTr.resultFpReg)
                val iterableTr = translateExpression(haystackVar)
                addToResult(result, iterableTr, iterableTr.resultReg, -1)
                val lengthReg = codeGen.registers.next(IRDataType.WORD)
                val resultReg = codeGen.registers.next(IRDataType.BYTE)
                val iterableLength = codeGen.symbolTable.getLength(haystackVar.name)
                addInstr(result, IRInstructions.load(IRDataType.WORD, lengthReg, iterableLength!!), null)
                result += codeGen.makeSyscall(IMSyscall.FLOATARRAY_CONTAINS, listOf(IRDataType.FLOAT to elementTr.resultFpReg, addressDt to iterableTr.resultReg, IRDataType.WORD to lengthReg), IRDataType.BYTE to resultReg)
                addInstr(result, IRInstructions.compareImmediate(IRDataType.BYTE, resultReg, 0), null)
                return ExpressionCodeResult(result, IRDataType.BYTE, resultReg, -1)
            }
            else -> throw AssemblyError("weird iterable dt ${haystackVar.type} for ${haystackVar.name}")
        }
    }

    private fun translate(arrayIx: PtArrayIndexer): ExpressionCodeResult {
        if(arrayIx.type.isStructInstance)
            throw AssemblyError("cannot translate array[x] resulting in a struct instance; this is likely part of a larger expression array[x].field and that has to be translated earlier as a whole")

        val eltSize = codeGen.program.memsizer.memorySize(arrayIx.type, null)
        val vmDt = codeGen.irType(arrayIx.type)
        val result = mutableListOf<IRCodeChunkBase>()
        val arrayVar = arrayIx.variable
        if(arrayVar==null) {
            val pointerTr = translateExpression(arrayIx.pointerderef!!)
            result += pointerTr.chunks
            val pointerReg = pointerTr.resultReg
            return translatePointerIndexing(result, pointerReg, arrayIx.index, eltSize, vmDt)
        }
        if(arrayVar.type.isPointer) {
            val pointerTr = translateExpression(arrayVar)
            result += pointerTr.chunks
            val pointerReg = pointerTr.resultReg
            return translatePointerIndexing(result, pointerReg, arrayIx.index, eltSize, vmDt)
        }

        require(!arrayVar.type.isPointer) { "only regular array indexing here ${arrayIx.position}" }
        var resultRegister = -1
        var resultFpRegister = -1
        val arrayVarSymbol = arrayVar.name

        if(arrayIx.splitWords) {
            require(vmDt in setOf(IRDataType.WORD, IRDataType.POINTER))
            resultRegister = codeGen.registers.next(IRDataType.BYTE)
            val finalResultReg = codeGen.registers.next(IRDataType.WORD)
            if(arrayIx.index is PtNumber) {
                val memOffset = (arrayIx.index as PtNumber).number.toInt()
                result += IRCodeChunk(null, null).also {
                    val tmpRegMsb = codeGen.registers.next(IRDataType.BYTE)
                    it += IRInstructions.loadMemory(Opcode.LOADM, IRDataType.BYTE, tmpRegMsb, IRMemory.direct("${arrayVarSymbol}_msb", memOffset))
                    it += IRInstructions.loadMemory(Opcode.LOADM, IRDataType.BYTE, resultRegister, IRMemory.direct("${arrayVarSymbol}_lsb", memOffset))
                    it += IRInstructions.concat(IRDataType.BYTE, finalResultReg, tmpRegMsb, resultRegister)
                }
            } else {
                val tr = translateExpression(arrayIx.index)
                addToResult(result, tr, tr.resultReg, -1)
                val indexReg = codeGen.canonicalizeIndexReg(result, tr)
                result += IRCodeChunk(null, null).also {
                    val tmpRegMsb = codeGen.registers.next(IRDataType.BYTE)
                    it += IRInstructions.loadMemory(Opcode.LOADX, IRDataType.BYTE, tmpRegMsb, IRMemory.indexed("${arrayVarSymbol}_msb", indexReg, codeGen.options.compTarget.indexRegType))
                    it += IRInstructions.loadMemory(Opcode.LOADX, IRDataType.BYTE, resultRegister, IRMemory.indexed("${arrayVarSymbol}_lsb", indexReg, codeGen.options.compTarget.indexRegType))
                    it += IRInstructions.concat(IRDataType.BYTE, finalResultReg, tmpRegMsb, resultRegister)
                }
            }
            return ExpressionCodeResult(result, vmDt, finalResultReg, -1)
        }

        fun indexByNumber(index: Int) {
            val memOffset = index * eltSize
            if(vmDt==IRDataType.FLOAT) {
                resultFpRegister = codeGen.registers.next(IRDataType.FLOAT)
                addInstr(result, IRInstructions.loadMemory(Opcode.LOADM, IRDataType.FLOAT, resultFpRegister, IRMemory.direct(arrayVarSymbol, memOffset)), null)
            }
            else {
                resultRegister = codeGen.registers.next(vmDt)
                addInstr(result, IRInstructions.loadMemory(Opcode.LOADM, vmDt, resultRegister, IRMemory.direct(arrayVarSymbol, memOffset)), null)
            }
        }

        fun indexByExpression() {
            val [code, indexReg] = codeGen.loadIndexReg(arrayIx.index, codeGen.wordArrayIndex)
            result += code
            val scale = if(arrayIx.splitWords) 1 else eltSize
            if(vmDt==IRDataType.FLOAT) {
                resultFpRegister = codeGen.registers.next(IRDataType.FLOAT)
                addInstr(result, IRInstructions.loadMemory(Opcode.LOADX, IRDataType.FLOAT, resultFpRegister, IRMemory.indexed(arrayVarSymbol, indexReg, codeGen.options.compTarget.indexRegType, scale = scale)), null)
            }
            else {
                resultRegister = codeGen.registers.next(vmDt)
                addInstr(result, IRInstructions.loadMemory(Opcode.LOADX, vmDt, resultRegister, IRMemory.indexed(arrayVarSymbol, indexReg, codeGen.options.compTarget.indexRegType, scale = scale)), null)
            }
        }

        if(arrayIx.index is PtNumber)
            indexByNumber((arrayIx.index as PtNumber).number.toInt())
        else
            indexByExpression()
        return ExpressionCodeResult(result, vmDt, resultRegister, resultFpRegister)
    }

    private fun translatePointerIndexing(
        result: MutableList<IRCodeChunkBase>,
        pointerReg: Int,
        index: PtExpression,
        eltSize: Int,
        resultDt: IRDataType
    ): ExpressionCodeResult {
        var resultRegister = -1
        var resultFpRegister = -1

        val memory: MemoryReference
        if(index is PtNumber) {
            val memOffset = eltSize * index.number.toInt()
            if(memOffset>0)
                addInstr(result, IRInstructions.binaryImmediate(Opcode.ADD, IRDataType.POINTER, pointerReg, memOffset), null)
            memory = IRMemory.indirect(pointerReg, 0)
        }
        else if(codeGen.supportsIndirectIndexedMemory) {
            val [code, indexWordReg] = codeGen.loadIndexReg(index, true)
            result += code
            memory = IRMemory.indirectIndexed(pointerReg, indexWordReg, IRDataType.WORD, scale = eltSize)
        }
        else {
            val [code, indexWordReg] = codeGen.loadIndexReg(index, true)
            result += code
            if(eltSize!=1)
                result += codeGen.multiplyByConst(DataType.UWORD, indexWordReg, eltSize)
            addInstr(result, IRInstructions.binary(Opcode.ADDR, IRDataType.POINTER, pointerReg, indexWordReg), null)
            memory = IRMemory.indirect(pointerReg, 0)
        }

        if(resultDt==IRDataType.FLOAT) {
            resultFpRegister = codeGen.registers.next(IRDataType.FLOAT)
            addInstr(result, IRInstructions.loadMemory(Opcode.LOADI, IRDataType.FLOAT, resultFpRegister, memory), null)
        }
        else {
            resultRegister = codeGen.registers.next(resultDt)
            addInstr(result, IRInstructions.loadMemory(Opcode.LOADI, resultDt, resultRegister, memory), null)
        }

        return ExpressionCodeResult(result, resultDt, resultRegister, resultFpRegister)
    }

    private fun translate(expr: PtPrefix): ExpressionCodeResult {
        val result = mutableListOf<IRCodeChunkBase>()
        val tr = translateExpression(expr.value)
        addToResult(result, tr, tr.resultReg, tr.resultFpReg)
        val vmDt = codeGen.irType(expr.type)
        when(expr.operator) {
            "+" -> { }
            "-" -> {
                if(vmDt==IRDataType.FLOAT)
                    addInstr(result, IRInstructions.unary(Opcode.NEG, vmDt, tr.resultFpReg), null)
                else
                    addInstr(result, IRInstructions.unary(Opcode.NEG, vmDt, tr.resultReg), null)
            }
            "~" -> {
                addInstr(result, IRInstructions.unary(Opcode.INV, vmDt, tr.resultReg), null)
            }
            "not" -> {
                addInstr(result, IRInstructions.binaryImmediate(Opcode.XOR, vmDt, tr.resultReg, 1), null)
            }
            else -> throw AssemblyError("weird prefix operator")
        }
        return ExpressionCodeResult(result, vmDt, tr.resultReg, tr.resultFpReg)
    }

    private fun translate(cast: PtTypeCast): ExpressionCodeResult {
        if(cast.type==cast.value.type)
            return ExpressionCodeResult.EMPTY
        val result = mutableListOf<IRCodeChunkBase>()
        val tr = translateExpression(cast.value)
        addToResult(result, tr, tr.resultReg, tr.resultFpReg)
        var actualResultReg2 = -1
        var actualResultFpReg2 = -1
        val valueDt = cast.value.type
        when(cast.type.base) {
            BaseDataType.BOOL -> {
                when {
                    valueDt.isByte -> {
                        addInstr(result, IRInstructions.compareImmediate(IRDataType.BYTE, tr.resultReg, 0), null)
                        actualResultReg2 = loadStatusAsBooleanResult(Opcode.BSTNE, result)
                    }
                    valueDt.isWord || valueDt.isPointer -> {
                        addInstr(result, IRInstructions.compareImmediate(IRDataType.WORD, tr.resultReg, 0), null)
                        actualResultReg2 = loadStatusAsBooleanResult(Opcode.BSTNE, result)
                    }
                    valueDt.isLong -> {
                        addInstr(result, IRInstructions.compareImmediate(IRDataType.LONG, tr.resultReg, 0), null)
                        actualResultReg2 = loadStatusAsBooleanResult(Opcode.BSTNE, result)
                    }
                    valueDt.isFloat -> {
                        actualResultReg2 = codeGen.registers.next(IRDataType.BYTE)
                        result += IRCodeChunk(null, null).also {
                            it += IRInstructions.binary(Opcode.SGN, IRDataType.FLOAT, actualResultReg2, tr.resultFpReg)
                            it += IRInstructions.binaryImmediate(Opcode.AND, IRDataType.BYTE, actualResultReg2, 1)
                        }
                    }
                    else -> throw AssemblyError("weird cast value type ${cast.position}")
                }
            }
            BaseDataType.UBYTE -> {
                when(valueDt.base) {
                    BaseDataType.BOOL, BaseDataType.BYTE -> {
                        actualResultReg2 = tr.resultReg
                    }
                    BaseDataType.UWORD, BaseDataType.WORD -> {
                        actualResultReg2 = codeGen.registers.next(IRDataType.BYTE)
                        addInstr(result, IRInstructions.binary(Opcode.LSIGB, IRDataType.WORD, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.LONG -> {
                        actualResultReg2 = codeGen.registers.next(IRDataType.BYTE)
                        addInstr(result, IRInstructions.binary(Opcode.LSIGB, IRDataType.LONG, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.FLOAT -> {
                        actualResultReg2 = codeGen.registers.next(IRDataType.BYTE)
                        addInstr(result, IRInstructions.binary(Opcode.FTOUB, IRDataType.FLOAT, actualResultReg2, tr.resultFpReg), null)
                    }
                    else -> throw AssemblyError("weird cast value type ${cast.position}")
                }
            }
            BaseDataType.BYTE -> {
                when(valueDt.base) {
                    BaseDataType.BOOL, BaseDataType.UBYTE -> {
                        actualResultReg2 = tr.resultReg
                    }
                    BaseDataType.UWORD, BaseDataType.WORD -> {
                        actualResultReg2 = codeGen.registers.next(IRDataType.BYTE)
                        addInstr(result, IRInstructions.binary(Opcode.LSIGB, IRDataType.WORD, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.LONG -> {
                        actualResultReg2 = codeGen.registers.next(IRDataType.BYTE)
                        addInstr(result, IRInstructions.binary(Opcode.LSIGB, IRDataType.LONG, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.FLOAT -> {
                        actualResultReg2 = codeGen.registers.next(IRDataType.BYTE)
                        addInstr(result, IRInstructions.binary(Opcode.FTOSB, IRDataType.FLOAT, actualResultReg2, tr.resultFpReg), null)
                    }
                    else -> throw AssemblyError("weird cast value type ${cast.position}")
                }
            }
            BaseDataType.UWORD -> {
                when(valueDt.base) {
                    BaseDataType.BYTE -> {
                        // byte -> uword:   sign extend
                        actualResultReg2 = codeGen.registers.next(IRDataType.WORD)
                        addInstr(result, IRInstructions.binary(Opcode.EXTS, IRDataType.BYTE, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.BOOL, BaseDataType.UBYTE -> {
                        // ubyte -> uword:   sign extend
                        actualResultReg2 = codeGen.registers.next(IRDataType.WORD)
                        addInstr(result, IRInstructions.binary(Opcode.EXT, IRDataType.BYTE, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.WORD -> {
                        actualResultReg2 = tr.resultReg
                    }
                    BaseDataType.LONG -> {
                        actualResultReg2 = codeGen.registers.next(IRDataType.WORD)
                        addInstr(result, IRInstructions.binary(Opcode.LSIGW, IRDataType.LONG, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.FLOAT -> {
                        actualResultReg2 = codeGen.registers.next(IRDataType.WORD)
                        addInstr(result, IRInstructions.binary(Opcode.FTOUW, IRDataType.FLOAT, actualResultReg2, tr.resultFpReg), null)
                    }
                    BaseDataType.POINTER -> {
                        actualResultReg2 = tr.resultReg
                    }
                    else -> throw AssemblyError("weird cast value type ${cast.position}")
                }
            }
            BaseDataType.WORD -> {
                when(valueDt.base) {
                    BaseDataType.BYTE -> {
                        // byte -> word:   sign extend
                        actualResultReg2 = codeGen.registers.next(IRDataType.WORD)
                        addInstr(result, IRInstructions.binary(Opcode.EXTS, IRDataType.BYTE, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.BOOL, BaseDataType.UBYTE -> {
                        // byte -> word:   sign extend
                        actualResultReg2 = codeGen.registers.next(IRDataType.WORD)
                        addInstr(result, IRInstructions.binary(Opcode.EXT, IRDataType.BYTE, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.UWORD -> {
                        actualResultReg2 = tr.resultReg
                    }
                    BaseDataType.LONG -> {
                        actualResultReg2 = codeGen.registers.next(IRDataType.WORD)
                        addInstr(result, IRInstructions.binary(Opcode.LSIGW, IRDataType.LONG, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.FLOAT -> {
                        actualResultReg2 = codeGen.registers.next(IRDataType.WORD)
                        addInstr(result, IRInstructions.binary(Opcode.FTOSW, IRDataType.FLOAT, actualResultReg2, tr.resultFpReg), null)
                    }
                    else -> throw AssemblyError("weird cast value type ${cast.position}")
                }
            }
            BaseDataType.LONG -> {
                when(valueDt.base) {
                    BaseDataType.UBYTE, BaseDataType.BOOL -> {
                        // ubyte to long: single zero-extend byte->long
                        actualResultReg2 = codeGen.registers.next(IRDataType.LONG)
                        addInstr(result, IRInstructions.binary(Opcode.EXTL, IRDataType.BYTE, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.BYTE -> {
                        // byte to long: single sign-extend byte->long
                        actualResultReg2 = codeGen.registers.next(IRDataType.LONG)
                        addInstr(result, IRInstructions.binary(Opcode.EXTLS, IRDataType.BYTE, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.UWORD -> {
                        actualResultReg2 = codeGen.registers.next(IRDataType.LONG)
                        addInstr(result, IRInstructions.binary(Opcode.EXT, IRDataType.WORD, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.WORD -> {
                        actualResultReg2 = codeGen.registers.next(IRDataType.LONG)
                        addInstr(result, IRInstructions.binary(Opcode.EXTS, IRDataType.WORD, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.FLOAT -> {
                        actualResultReg2 = codeGen.registers.next(IRDataType.LONG)
                        addInstr(result, IRInstructions.binary(Opcode.FTOSL, IRDataType.FLOAT, actualResultReg2, tr.resultFpReg), null)
                    }
                    BaseDataType.POINTER -> {
                        actualResultReg2 = tr.resultReg
                    }
                    else -> throw AssemblyError("weird cast $valueDt to long ${cast.position}")
                }
            }
            BaseDataType.FLOAT -> {
                actualResultFpReg2 = codeGen.registers.next(IRDataType.FLOAT)
                when(valueDt.base) {
                    BaseDataType.BOOL, BaseDataType.UBYTE -> {
                        addInstr(result, IRInstructions.binary(Opcode.FFROMUB, IRDataType.FLOAT, actualResultFpReg2, tr.resultReg), null)
                    }
                    BaseDataType.BYTE -> {
                        addInstr(result, IRInstructions.binary(Opcode.FFROMSB, IRDataType.FLOAT, actualResultFpReg2, tr.resultReg), null)
                    }
                    BaseDataType.UWORD -> {
                        addInstr(result, IRInstructions.binary(Opcode.FFROMUW, IRDataType.FLOAT, actualResultFpReg2, tr.resultReg), null)
                    }
                    BaseDataType.WORD -> {
                        addInstr(result, IRInstructions.binary(Opcode.FFROMSW, IRDataType.FLOAT, actualResultFpReg2, tr.resultReg), null)
                    }
                    BaseDataType.LONG ->  {
                        addInstr(result, IRInstructions.binary(Opcode.FFROMSL, IRDataType.FLOAT, actualResultFpReg2, tr.resultReg), null)
                    }
                    else -> throw AssemblyError("weird cast value type ${cast.position}")
                }
            }
            BaseDataType.POINTER -> {
                val pointerIrDt = codeGen.irType(cast.type)
                when(valueDt.base) {
                    BaseDataType.BOOL, BaseDataType.UBYTE -> {
                        actualResultReg2 = codeGen.registers.next(pointerIrDt)
                        val op = if(pointerIrDt==IRDataType.LONG) Opcode.EXTL else Opcode.EXT
                        addInstr(result, IRInstructions.binary(op, IRDataType.BYTE, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.BYTE -> {
                        actualResultReg2 = codeGen.registers.next(pointerIrDt)
                        val op = if(pointerIrDt==IRDataType.LONG) Opcode.EXTLS else Opcode.EXTS
                        addInstr(result, IRInstructions.binary(op, IRDataType.BYTE, actualResultReg2, tr.resultReg), null)
                    }
                    BaseDataType.WORD -> {
                        actualResultReg2 = if(pointerIrDt==IRDataType.LONG) {
                            val r = codeGen.registers.next(IRDataType.LONG)
                            addInstr(result, IRInstructions.binary(Opcode.EXT, IRDataType.WORD, r, tr.resultReg), null)
                            r
                        } else tr.resultReg
                    }
                    else -> {
                        require(valueDt.isUnsignedWord || valueDt.isPointer || valueDt.isLong)
                        actualResultReg2 = tr.resultReg
                        // no further conversion required, pointers are all just uwords or longs
                    }
                }
            }
            else -> throw AssemblyError("weird cast value type ${cast.position}")
        }

        return ExpressionCodeResult(result, codeGen.irType(cast.type), actualResultReg2, actualResultFpReg2)
    }

    private fun translate(binExpr: PtBinaryExpression): ExpressionCodeResult {
        val signed = binExpr.left.type.isSigned
        if(binExpr.operator==".") {
            return operatorDereference(binExpr)       // eww, nasty, would rather not have any such expressions anymore
        } else {
            val vmDt = codeGen.irType(binExpr.left.type)
            return when (binExpr.operator) {
                "+" -> operatorPlus(binExpr, vmDt)
                "-" -> operatorMinus(binExpr, vmDt)
                "*" -> operatorMultiply(binExpr, binExpr.left.type)
                "/" -> operatorDivide(binExpr, binExpr.left.type)
                "%" -> operatorModulo(binExpr, vmDt, binExpr.left.type)
                "|" -> operatorOr(binExpr, vmDt, true)
                "&" -> operatorAnd(binExpr, vmDt, true)
                "^", "xor" -> operatorXor(binExpr, vmDt)
                "or" -> operatorOr(binExpr, vmDt, false)
                "and" -> operatorAnd(binExpr, vmDt, false)
                "<<" -> operatorShiftLeft(binExpr, vmDt)
                ">>" -> operatorShiftRight(binExpr, vmDt, signed)
                "==" -> operatorEquals(binExpr, vmDt, false)
                "!=" -> operatorEquals(binExpr, vmDt, true)
                "<" -> operatorLessThan(binExpr, vmDt, signed, false)
                ">" -> operatorGreaterThan(binExpr, vmDt, signed, false)
                "<=" -> operatorLessThan(binExpr, vmDt, signed, true)
                ">=" -> operatorGreaterThan(binExpr, vmDt, signed, true)
                else -> throw AssemblyError("weird operator ${binExpr.operator}")
            }
        }
    }

    internal fun translate(fcall: PtFunctionCall, resultUsedAsExpression: Boolean = false): ExpressionCodeResult {
        if(fcall.builtin)
            return codeGen.translateBuiltinFunc(fcall)

        val callTarget = codeGen.symbolTable.lookup(fcall.name)!!

        when(callTarget.scopedNameString) {
            "sys.clear_carry" -> {
                val chunk = mutableListOf<IRCodeChunkBase>()
                addInstr(chunk, IRInstructions.simple(Opcode.CLC), null)
                return ExpressionCodeResult(chunk, IRDataType.BYTE, -1, -1)
            }
            "sys.set_carry" -> {
                val chunk = mutableListOf<IRCodeChunkBase>()
                addInstr(chunk, IRInstructions.simple(Opcode.SEC), null)
                return ExpressionCodeResult(chunk, IRDataType.BYTE, -1, -1)
            }
            "sys.clear_irqd" -> {
                val chunk = mutableListOf<IRCodeChunkBase>()
                addInstr(chunk, IRInstructions.simple(Opcode.CLI), null)
                return ExpressionCodeResult(chunk, IRDataType.BYTE, -1, -1)
            }
            "sys.set_irqd" -> {
                val chunk = mutableListOf<IRCodeChunkBase>()
                addInstr(chunk, IRInstructions.simple(Opcode.SEI), null)
                return ExpressionCodeResult(chunk, IRDataType.BYTE, -1, -1)
            }
        }

        when (callTarget) {
            is StSub -> {
                val result = mutableListOf<IRCodeChunkBase>()
                // assign the arguments
                val argRegisters = mutableListOf<CallArgument>()
                for ([arg, parameter] in fcall.args.zip(callTarget.parameters)) {
                    val paramDt = codeGen.irType(parameter.type)
                    if(parameter.register==null) {
                        val tr = translateExpression(arg)
                    // Note: explicit setCpuRegister is not needed here because the CALL instruction
                    // carries the same slot information in its argument specs, and the code generator
                    // backend uses those to load the CPU registers directly.
                    result += tr.chunks
                        if(paramDt==IRDataType.FLOAT)
                            argRegisters.add(Calls.argument(tr.resultFpReg, IRDataType.FLOAT, CallLocation.ParameterMemory(parameter.name)))
                        else
                            argRegisters.add(Calls.argument(tr.resultReg, paramDt, CallLocation.ParameterMemory(parameter.name)))
                    } else {
                        require(parameter.register in Cx16VirtualRegisters || parameter.register in CombinedLongRegisters || parameter.register in M68kRegisters) { "can only use R0-R15, D0-D7, A0-A6, or FP0-FP7 'registers' here" }
                        if(parameter.register in Cx16VirtualRegisters || parameter.register in CombinedLongRegisters) {
                            val regname = parameter.register!!.asScopedNameVirtualReg(parameter.type).joinToString(".")
                            val assign = PtAssignment(fcall.position)
                            val target = PtAssignTarget(false, fcall.position)
                            target.add(PtIdentifier(regname, parameter.type, fcall.position))
                            assign.add(target)
                            assign.add(arg)
                            result += codeGen.translateNode(assign)
                        } else {
                            // M68k registers: pass as regular argument, the backend handles the register mapping
                            val tr = translateExpression(arg)
                            result += tr.chunks
                            if(paramDt==IRDataType.FLOAT)
                                argRegisters.add(Calls.argument(tr.resultFpReg, IRDataType.FLOAT, CallLocation.ParameterMemory(parameter.name)))
                            else
                                argRegisters.add(Calls.argument(tr.resultReg, paramDt, CallLocation.ParameterMemory(parameter.name)))
                        }
                    }
                }
                // return value(s)
                // Multi-return values are never captured as IR virtual registers: they are
                // transferred through CPU registers (6502/virtual: A or AY + R15..R0, M68K:
                // D0..D7 / FP0..FP7) and read back with hardware loads. On M68K the hardware
                // outputs are recorded as null-destination CallResults so that register
                // allocation treats those registers as clobbered by the call.
                val returnResults: List<CallResult> = if(callTarget.returns.size>1) {
                    if (codeGen.options.compTarget.cpu == CpuType.M68000 || codeGen.options.compTarget.cpu == CpuType.M68020) {
                        val astNode = callTarget.astNode
                            ?: throw AssemblyError("multi-return subroutine ${fcall.name} has no AST node ${fcall.position}")
                        (astNode as IPtSubroutine).returnsWhatWhere(codeGen.options.compTarget).map {
                            val [slot, _] = registerOrStatusflagToSlotAndFlag(it.first)
                            CallResult(null, CallLocation.HardwareRegister(slot
                                ?: throw AssemblyError("M68K multi-return value has no hardware register")))
                        }
                    } else {
                        emptyList()
                    }
                } else if(fcall.void) emptyList() else {
                    callTarget.returns.map {
                        val returnIrType = codeGen.irType(it)
                        Calls.result(codeGen.registers.next(returnIrType), returnIrType)
                    }
                }
                // create the call
                val site = CallSite(CallTarget.Direct(codeLabel(fcall.name)), argRegisters, returnResults)
                addInstr(result, IRInstructions.call(site), null)
                return if(fcall.void)
                    ExpressionCodeResult(result, IRDataType.BYTE, -1, -1)
                else if(returnResults.size==1) {
                    val returnResult = returnResults.single().destination!!
                    if (fcall.type.isFloat)
                        ExpressionCodeResult(result, returnResult.type, -1, returnResult.registerNumber)
                    else
                        ExpressionCodeResult(result, returnResult.type, returnResult.registerNumber, -1)
                } else {
                    // note: multi-value returns are passed throug A or AY (for the first value) then cx16.R15 down to R0
                    // so the actual result of the expression here is 'void' (doesn't use IR virtual registers at all)
                    ExpressionCodeResult(result, IRDataType.BYTE, -1, -1)
                }
            }
            is StExtSub -> {
                val result = mutableListOf<IRCodeChunkBase>()
                // assign the arguments
                val argRegisters = mutableListOf<CallArgument>()
                for ([arg, parameter] in fcall.args.zip(callTarget.parameters)) {
                    val paramDt = codeGen.irType(parameter.type)
                    val [slot, flag] = registerOrStatusflagToSlotAndFlag(parameter.register)
                    val argName = if(slot==null && flag==null) {
                        val reg = parameter.register.registerOrPair
                        if(reg != null && reg in Cx16VirtualRegisters) {
                            // CX16 virtual register parameter - use the cx16 symbol name
                            // so the codegen can resolve it to the correct address
                            "cx16.${reg.toString().lowercase()}"
                        } else {
                            parameter.name
                        }
                    } else ""
                    val loc: CallLocation = when {
                        slot != null -> CallLocation.HardwareRegister(slot)
                        flag != null -> CallLocation.StatusFlag(flag)
                        argName.isNotEmpty() -> CallLocation.ParameterMemory(argName)
                        else -> CallLocation.Default
                    }
                    val immediateArg = if (loc is CallLocation.HardwareRegister && slotSupportsImmediate(loc.slot))
                        asImmediateCallArgument(arg, paramDt)
                    else
                        null
                    if (immediateArg != null) {
                        argRegisters.add(Calls.argument(immediateArg, loc))
                    } else {
                        val tr = translateExpression(arg)
                        if(paramDt==IRDataType.FLOAT)
                            argRegisters.add(Calls.argument(tr.resultFpReg, IRDataType.FLOAT, loc))
                        else
                            argRegisters.add(Calls.argument(tr.resultReg, paramDt, loc))
                        result += tr.chunks
                    }
                }

                if(callTarget.returns.size>1)
                    return callExtSubWithMultipleReturnValues(callTarget, fcall, argRegisters, result)

                // return a single value (or nothing)
                val returnResult: CallResult? = if(fcall.void) null else {
                    if(callTarget.returns.isEmpty())
                        null
                    else {
                        val returns = callTarget.returns[0]
                        val returnIrType = codeGen.irType(returns.type)
                        val [retSlot, retFlag] = registerOrStatusflagToSlotAndFlag(returns.register)
                        val loc: CallLocation = when {
                            retSlot != null -> CallLocation.HardwareRegister(retSlot)
                            retFlag != null -> CallLocation.StatusFlag(retFlag)
                            else -> CallLocation.Default
                        }
                        Calls.result(codeGen.registers.next(returnIrType), returnIrType, loc)
                    }
                }
                // create the call
                val returnResults = if(returnResult==null) emptyList() else listOf(returnResult)
                val call = emitExtSubCall(callTarget, fcall, argRegisters, returnResults, result)
                addInstr(result, call, null)
                var finalReturnRegister = returnResult?.destination?.registerNumber ?: -1

                if(resultUsedAsExpression) {
                    // look if the status flag bit should actually be returned as a 0/1 byte value in a result register (so it can be assigned)
                    val statusFlagResult = (returnResult?.location as? CallLocation.StatusFlag)?.flag
                    if(statusFlagResult!=null) {
                        // assign status flag bit to the return value register
                        val returnDt = returnResult.destination!!.type
                        finalReturnRegister = returnResult.destination!!.registerNumber
                        if(finalReturnRegister<0)
                            finalReturnRegister = codeGen.registers.next(returnDt)
                        when(statusFlagResult) {
                            Statusflag.Pc -> {
                                result += IRCodeChunk(null, null).also {
                                    it += IRInstructions.load(returnDt, finalReturnRegister, 0)
                                    it += IRInstructions.unary(Opcode.ROXL, returnDt, finalReturnRegister)
                                }
                            }
                            else -> {
                                val branchOpcode = when(statusFlagResult) {
                                    Statusflag.Pc -> throw AssemblyError("carry should be treated separately")
                                    Statusflag.Pz -> Opcode.BSTEQ
                                    Statusflag.Pv -> Opcode.BSTVS
                                    Statusflag.Pn -> Opcode.BSTNEG
                                }
                                val setLabel = codeGen.createLabelName()
                                val endLabel = codeGen.createLabelName()
                                result += IRCodeChunk(null, null).also {
                                    it += IRInstructions.branch(branchOpcode, codeLabel(setLabel))
                                    it += IRInstructions.load(returnDt, finalReturnRegister, 0)
                                    it += IRInstructions.jump(codeLabel(endLabel))
                                }
                                result += IRCodeChunk(setLabel, null).also {
                                    it += IRInstructions.load(returnDt, finalReturnRegister, 1)
                                }
                                result += IRCodeChunk(endLabel, null)
                            }
                        }
                    }
                }

                return if(fcall.void)
                    ExpressionCodeResult(result, IRDataType.BYTE, -1, -1)
                else if(fcall.type.isFloat)
                    ExpressionCodeResult(result, returnResult!!.destination!!.type, -1, finalReturnRegister)
                else
                    ExpressionCodeResult(result, returnResult!!.destination!!.type, finalReturnRegister, -1)
            }
            is StStruct -> {
                throw AssemblyError("stray struct constructor should have been removed (normally it can only occur as initialization expression for a pointer variable)")
            }
            else -> {
                if(callTarget.type == StNodeType.LABEL) {
                    require(fcall.void)
                    val result = mutableListOf<IRCodeChunkBase>()
                    val site = CallSite(CallTarget.Direct(codeLabel(fcall.name)))
                    addInstr(result, IRInstructions.call(site), null)
                    return ExpressionCodeResult(result, IRDataType.BYTE, -1, -1)
                }
                else {
                    throw AssemblyError("invalid node type ${callTarget.type} at ${callTarget.astNode?.position}")
                }
            }
        }
    }

    data class BitTestResult(val testBitSet: Boolean, val expression: PtExpression, val bitmask: Int)

    internal fun checkIfConditionCanUseBIT(condition: PtBinaryExpression): BitTestResult? {
        // test for occurrence of:  x & power_of_2 != 0    (or == 0) , this can be performed with a BITTST instruction
        if(condition.operator == "==" || condition.operator == "!=") {
            if (condition.right.asConstInteger() == 0) {
                val and = condition.left as? PtBinaryExpression
                if (and != null && and.operator == "&") {
                    val bitmask = and.right.asConstInteger() ?: return null
                    if(bitmask > 0 && bitmask and (bitmask - 1) == 0) {   // power of two
                        val expr = and.left
                        if(expr is PtIdentifier || expr is PtTypeCast || expr is PtArrayIndexer)
                            return BitTestResult(condition.operator=="!=", expr, bitmask)
                    }
                }
            }
        }
        return null
    }

    private fun callExtSubWithMultipleReturnValues(
        callTarget: StExtSub,
        fcall: PtFunctionCall,
        argRegisters: List<CallArgument>,
        result: MutableList<IRCodeChunkBase>
    ): ExpressionCodeResult {
        // return multiple values
        val returnResults = callTarget.returns.map {
            val regnum = codeGen.registers.next(codeGen.irType(it.type))
            val [slot, flag] = registerOrStatusflagToSlotAndFlag(it.register)
            val loc: CallLocation = when {
                slot != null -> CallLocation.HardwareRegister(slot)
                flag != null -> CallLocation.StatusFlag(flag)
                else -> CallLocation.Default
            }
            Calls.result(regnum, codeGen.irType(it.type), loc)
        }
        // create the call
        val call = emitExtSubCall(callTarget, fcall, argRegisters, returnResults, result)
        addInstr(result, call, null)
        val resultRegs = returnResults.filter{it.destination!!.type!=IRDataType.FLOAT}.map{it.destination!!.registerNumber}
        val resultFpRegs = returnResults.filter{it.destination!!.type==IRDataType.FLOAT}.map{it.destination!!.registerNumber}
        return ExpressionCodeResult(result, IRDataType.BYTE, -1, -1, resultRegs, resultFpRegs)
    }

    private fun emitExtSubCall(
        callTarget: StExtSub,
        fcall: PtFunctionCall,
        arguments: List<CallArgument>,
        results: List<CallResult>,
        result: MutableList<IRCodeChunkBase>
    ): IRInstruction {
        val address = callTarget.address
        return if (address == null) {
            IRInstructions.call(CallSite(CallTarget.Direct(codeLabel(fcall.name)), arguments, results))
        } else if (address.constbank == null && address.varbank == null) {
            IRInstructions.call(CallSite(CallTarget.Direct(codeAddress(address.address.toAddress())), arguments, results))
        } else if (address.constbank != null) {
            val bank = address.constbank!!.toInt()
            val addr = address.address.toAddress()
            val target = if (addr.value > 0x7fffffffu)
                CallTarget.AmigaLibrary(bank, addr.value.toInt(), callTarget.scopedNameString)
            else
                CallTarget.Banked(bank, codeAddress(addr), callTarget.scopedNameString)
            IRInstructions.call(Opcode.CALLFAR, CallSite(target, arguments, results))
        } else {
            val varBank = address.varbank!!
            val target = codeGen.symbolTable.lookup(varBank.name) ?: codeGen.symbolTable.lookupUnscoped(varBank.name)
            val bankReg = if (target?.type == StNodeType.SUBROUTINE || target?.type == StNodeType.EXTSUB) {
                // generate a call to the bank subroutine with the call ID as argument
                val bankFcall = PtFunctionCall(varBank.name, false, false, arrayOf(DataType.UBYTE), varBank.position)
                val callId = codeGen.extsubCallSiteIds[fcall.name]
                if (callId != null) {
                    bankFcall.add(PtNumber(BaseDataType.UBYTE, callId.toDouble(), varBank.position))
                }
                val tr = translate(bankFcall, true)
                result += tr.chunks
                tr.resultReg
            } else {
                val tr = translateExpression(varBank)
                require(tr.dt == IRDataType.BYTE)
                result += tr.chunks
                tr.resultReg
            }
            val bankRegOperand = RegisterOperand(VirtualRegister.int(bankReg), IRDataType.BYTE, OperandRole.VALUE, OperandDirection.USE)
            val callTargetVb = CallTarget.BankedVariable(bankRegOperand, codeAddress(address.address.toAddress()))
            IRInstructions.call(Opcode.CALLFARVB, CallSite(callTargetVb, arguments, results))
        }
    }

    private fun operatorGreaterThan(
        binExpr: PtBinaryExpression,
        vmDt: IRDataType,
        signed: Boolean,
        greaterEquals: Boolean
    ): ExpressionCodeResult {
        val result = mutableListOf<IRCodeChunkBase>()
        if(vmDt==IRDataType.FLOAT) {
            val leftTr = translateExpression(binExpr.left)
            addToResult(result, leftTr, -1, leftTr.resultFpReg)
            val rightTr = translateExpression(binExpr.right)
            addToResult(result, rightTr, -1, rightTr.resultFpReg)
            val resultRegister = codeGen.registers.next(IRDataType.BYTE)
            addInstr(result, IRInstructions.floatCompare(resultRegister, leftTr.resultFpReg, rightTr.resultFpReg), null)
            val branch = if(greaterEquals) Opcode.BGES else Opcode.BGTS
            val resultReg = loadBooleanStatusAsByte(branch, resultRegister, result)
            return ExpressionCodeResult(result, IRDataType.BYTE, resultReg, -1)
        } else {
            if(binExpr.left.type.isString || binExpr.right.type.isString) {
                throw AssemblyError("str compares should have been replaced with builtin function call to do the compare")
            } else {
                val rightConst = binExpr.right.asConstValue()
                if (rightConst != null) {
                    val leftTr = translateExpression(binExpr.left)
                    addToResult(result, leftTr, leftTr.resultReg, -1)
                    val branch = if (signed) {
                        if (greaterEquals) Opcode.BGES else Opcode.BGTS
                    } else {
                        if (greaterEquals) Opcode.BGE else Opcode.BGT
                    }
                    val resultReg = compareImmediateAsBooleanResult(branch, leftTr.dt, leftTr.resultReg, rightConst.toInt(), result)
                    return ExpressionCodeResult(result, IRDataType.BYTE, resultReg, -1)
                } else {
                    val leftTr = translateExpression(binExpr.left)
                    addToResult(result, leftTr, leftTr.resultReg, -1)
                    val rightTr = translateExpression(binExpr.right)
                    addToResult(result, rightTr, rightTr.resultReg, -1)
                    val branch = if (signed) {
                        if (greaterEquals) Opcode.BGESR else Opcode.BGTSR
                    } else {
                        if (greaterEquals) Opcode.BGER else Opcode.BGTR
                    }
                    val resultReg = compareRegisterAsBooleanResult(branch, leftTr.dt, leftTr.resultReg, rightTr.resultReg, result)
                    return ExpressionCodeResult(result, IRDataType.BYTE, resultReg, -1)
                }
            }
        }
    }

    private fun operatorLessThan(
        binExpr: PtBinaryExpression,
        vmDt: IRDataType,
        signed: Boolean,
        lessEquals: Boolean
    ): ExpressionCodeResult {
        val result = mutableListOf<IRCodeChunkBase>()
        if(vmDt==IRDataType.FLOAT) {
            val leftTr = translateExpression(binExpr.left)
            addToResult(result, leftTr, -1, leftTr.resultFpReg)
            val rightTr = translateExpression(binExpr.right)
            addToResult(result, rightTr, -1, rightTr.resultFpReg)
            val resultRegister = codeGen.registers.next(IRDataType.BYTE)
            addInstr(result, IRInstructions.floatCompare(resultRegister, leftTr.resultFpReg, rightTr.resultFpReg), null)
            val branch = if(lessEquals) Opcode.BLES else Opcode.BLTS
            val resultReg = loadBooleanStatusAsByte(branch, resultRegister, result)
            return ExpressionCodeResult(result, IRDataType.BYTE, resultReg, -1)
        } else {
            if(binExpr.left.type.isString || binExpr.right.type.isString) {
                throw AssemblyError("str compares should have been replaced with builtin function call to do the compare")
            } else {
                val rightConst = binExpr.right.asConstValue()
                if (rightConst != null) {
                    val leftTr = translateExpression(binExpr.left)
                    addToResult(result, leftTr, leftTr.resultReg, -1)
                    val branch = if (signed) {
                        if (lessEquals) Opcode.BLES else Opcode.BLTS
                    } else {
                        if (lessEquals) Opcode.BLE else Opcode.BLT
                    }
                    val resultReg = compareImmediateAsBooleanResult(branch, leftTr.dt, leftTr.resultReg, rightConst.toInt(), result)
                    return ExpressionCodeResult(result, IRDataType.BYTE, resultReg, -1)
                } else {
                    val leftTr = translateExpression(binExpr.left)
                    addToResult(result, leftTr, leftTr.resultReg, -1)
                    val rightTr = translateExpression(binExpr.right)
                    addToResult(result, rightTr, rightTr.resultReg, -1)
                    val branch = if (signed) {
                        if (lessEquals) Opcode.BGESR else Opcode.BGTSR
                    } else {
                        if (lessEquals) Opcode.BGER else Opcode.BGTR
                    }
                    val resultReg = compareRegisterAsBooleanResult(branch, leftTr.dt, rightTr.resultReg, leftTr.resultReg, result)
                    return ExpressionCodeResult(result, IRDataType.BYTE, resultReg, -1)
                }
            }
        }
    }

    private fun operatorEquals(binExpr: PtBinaryExpression, vmDt: IRDataType, notEquals: Boolean): ExpressionCodeResult {
        val result = mutableListOf<IRCodeChunkBase>()
        if(vmDt==IRDataType.FLOAT) {
            val leftTr = translateExpression(binExpr.left)
            addToResult(result, leftTr, -1, leftTr.resultFpReg)
            val rightTr = translateExpression(binExpr.right)
            addToResult(result, rightTr, -1, rightTr.resultFpReg)
            val valueReg = codeGen.registers.next(IRDataType.BYTE)
            addInstr(result, IRInstructions.floatCompare(valueReg, leftTr.resultFpReg, rightTr.resultFpReg), null)
            addInstr(result, IRInstructions.compareImmediate(IRDataType.BYTE, valueReg, 0), null)
            val resultReg = loadStatusAsBooleanResult(if(notEquals) Opcode.BSTNE else Opcode.BSTEQ, result)
            return ExpressionCodeResult(result, IRDataType.BYTE, resultReg, -1)
        } else {
            if(binExpr.left.type.isString || binExpr.right.type.isString) {
                throw AssemblyError("str compares should have been replaced with builtin function call to do the compare")
            } else {
                val rightConst = binExpr.right.asConstValue()
                return if(rightConst!=null) {
                    val leftTr = translateExpression(binExpr.left)
                    addToResult(result, leftTr, leftTr.resultReg, -1)
                    val lastInstr = leftTr.chunks.lastOrNull()?.instructions?.lastOrNull()
                    val skipCmpi = rightConst.toInt() == 0
                            && codeGen.options.compTarget.cpu.canSkipExplicitCmpi(lastInstr)
                    if (!skipCmpi) {
                        addInstr(result, IRInstructions.compareImmediate(leftTr.dt, leftTr.resultReg, rightConst.toInt()), null)
                    }
                    val resultReg = loadStatusAsBooleanResult(if(notEquals) Opcode.BSTNE else Opcode.BSTEQ, result)
                    ExpressionCodeResult(result, IRDataType.BYTE, resultReg, -1)
                } else {
                    val leftTr = translateExpression(binExpr.left)
                    addToResult(result, leftTr, leftTr.resultReg, -1)
                    val rightTr = translateExpression(binExpr.right)
                    addToResult(result, rightTr, rightTr.resultReg, -1)
                    addInstr(result, IRInstructions.compare(leftTr.dt, leftTr.resultReg, rightTr.resultReg), null)
                    val resultReg = loadStatusAsBooleanResult(if(notEquals) Opcode.BSTNE else Opcode.BSTEQ, result)
                    ExpressionCodeResult(result, IRDataType.BYTE, resultReg, -1)
                }
            }
        }
    }

    private fun loadStatusAsBooleanResult(branchForTrue: Opcode, result: MutableList<IRCodeChunkBase>): Int {
        val labelTrue = codeGen.createLabelName()
        val labelDone = codeGen.createLabelName()
        val resultReg = codeGen.registers.next(IRDataType.BYTE)
        result += IRCodeChunk(null, null).also {
            it += IRInstructions.branch(branchForTrue, codeLabel(labelTrue))
            it += IRInstructions.load(IRDataType.BYTE, resultReg, 0)
            it += IRInstructions.jump(codeLabel(labelDone))
        }
        result += IRCodeChunk(labelTrue, null).also {
            it += IRInstructions.load(IRDataType.BYTE, resultReg, 1)
        }
        result += IRCodeChunk(labelDone, null)
        return resultReg
    }

    private fun compareRegisterAsBooleanResult(branchForTrue: Opcode, dt: IRDataType, reg1: Int, reg2: Int, result: MutableList<IRCodeChunkBase>): Int {
        val labelTrue = codeGen.createLabelName()
        val labelDone = codeGen.createLabelName()
        val resultReg = codeGen.registers.next(IRDataType.BYTE)
        result += IRCodeChunk(null, null).also {
            it += IRInstructions.branchRegister(branchForTrue, dt, reg1, reg2, codeLabel(labelTrue))
            it += IRInstructions.load(IRDataType.BYTE, resultReg, 0)
            it += IRInstructions.jump(codeLabel(labelDone))
        }
        result += IRCodeChunk(labelTrue, null).also {
            it += IRInstructions.load(IRDataType.BYTE, resultReg, 1)
        }
        result += IRCodeChunk(labelDone, null)
        return resultReg
    }

    private fun compareImmediateAsBooleanResult(branchForTrue: Opcode, dt: IRDataType, reg1: Int, imm: Int, result: MutableList<IRCodeChunkBase>): Int {
        val labelTrue = codeGen.createLabelName()
        val labelDone = codeGen.createLabelName()
        val resultReg = codeGen.registers.next(IRDataType.BYTE)
        result += IRCodeChunk(null, null).also {
            it += IRInstructions.branchImmediate(branchForTrue, dt, reg1, imm, codeLabel(labelTrue))
            it += IRInstructions.load(IRDataType.BYTE, resultReg, 0)
            it += IRInstructions.jump(codeLabel(labelDone))
        }
        result += IRCodeChunk(labelTrue, null).also {
            it += IRInstructions.load(IRDataType.BYTE, resultReg, 1)
        }
        result += IRCodeChunk(labelDone, null)
        return resultReg
    }

    private fun loadBooleanStatusAsByte(branchForTrue: Opcode, reg1: Int, result: MutableList<IRCodeChunkBase>): Int {
        val labelTrue = codeGen.createLabelName()
        val labelDone = codeGen.createLabelName()
        val resultReg = codeGen.registers.next(IRDataType.BYTE)
        result += IRCodeChunk(null, null).also {
            it += IRInstructions.branchImmediate(branchForTrue, IRDataType.BYTE, reg1, 0, codeLabel(labelTrue))
            it += IRInstructions.load(IRDataType.BYTE, resultReg, 0)
            it += IRInstructions.jump(codeLabel(labelDone))
        }
        result += IRCodeChunk(labelTrue, null).also {
            it += IRInstructions.load(IRDataType.BYTE, resultReg, 1)
        }
        result += IRCodeChunk(labelDone, null)
        return resultReg
    }

    private fun operatorShiftRight(binExpr: PtBinaryExpression, vmDt: IRDataType, signed: Boolean): ExpressionCodeResult {
        val result = mutableListOf<IRCodeChunkBase>()
        return if(codeGen.isOne(binExpr.right)) {
            val tr = translateExpression(binExpr.left)
            addToResult(result, tr, tr.resultReg, -1)
            val opc = if (signed) Opcode.ASR else Opcode.LSR
            addInstr(result, IRInstructions.unary(opc, vmDt, tr.resultReg), null)
            ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
        } else {
            val constCount = binExpr.right.asConstInteger()
            if(constCount != null) {
                val leftTr = translateExpression(binExpr.left)
                addToResult(result, leftTr, leftTr.resultReg, -1)
                if(vmDt == IRDataType.LONG && !signed && constCount == 16) {
                    addInstr(result, IRInstructions.binary(Opcode.MSIGW, IRDataType.LONG, leftTr.resultReg, leftTr.resultReg), null)
                } else {
                    val opc = if (signed) Opcode.ASRI else Opcode.LSRI
                    addInstr(result, IRInstructions.binaryImmediate(opc, vmDt, leftTr.resultReg, constCount), null)
                }
                ExpressionCodeResult(result, vmDt, leftTr.resultReg, -1)
            } else {
                val leftTr = translateExpression(binExpr.left)
                addToResult(result, leftTr, leftTr.resultReg, -1)
                val rightTr = translateExpression(binExpr.right)
                require(rightTr.dt== IRDataType.BYTE) { "can only shift by 0-255" }
                addToResult(result, rightTr, rightTr.resultReg, -1)
                val opc = if (signed) Opcode.ASRN else Opcode.LSRN
                addInstr(result, IRInstructions.binary(opc, vmDt, leftTr.resultReg, rightTr.resultReg), null)
                ExpressionCodeResult(result, vmDt, leftTr.resultReg, -1)
            }
        }
    }

    private fun operatorShiftLeft(binExpr: PtBinaryExpression, vmDt: IRDataType): ExpressionCodeResult {
        val result = mutableListOf<IRCodeChunkBase>()
        return if(codeGen.isOne(binExpr.right)){
            val tr = translateExpression(binExpr.left)
            addToResult(result, tr, tr.resultReg, -1)
            addInstr(result, IRInstructions.unary(Opcode.LSL, vmDt, tr.resultReg), null)
            ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
        } else {
            val constCount = binExpr.right.asConstInteger()
            if(constCount != null) {
                val leftTr = translateExpression(binExpr.left)
                addToResult(result, leftTr, leftTr.resultReg, -1)
                addInstr(result, IRInstructions.binaryImmediate(Opcode.LSLI, vmDt, leftTr.resultReg, constCount), null)
                ExpressionCodeResult(result, vmDt, leftTr.resultReg, -1)
            } else {
                val leftTr = translateExpression(binExpr.left)
                addToResult(result, leftTr, leftTr.resultReg, -1)
                val rightTr = translateExpression(binExpr.right)
                require(rightTr.dt== IRDataType.BYTE) { "can only shift by 0-255" }
                addToResult(result, rightTr, rightTr.resultReg, -1)
                addInstr(result, IRInstructions.binary(Opcode.LSLN, vmDt, leftTr.resultReg, rightTr.resultReg), null)
                ExpressionCodeResult(result, vmDt, leftTr.resultReg, -1)
            }
        }
    }

    private fun operatorXor(binExpr: PtBinaryExpression, vmDt: IRDataType): ExpressionCodeResult {
        val result = mutableListOf<IRCodeChunkBase>()
        val tr = translateExpression(binExpr.left)
        addToResult(result, tr, tr.resultReg, -1)
        return when (binExpr.right) {
            is PtNumber -> {
                addInstr(result, IRInstructions.binaryImmediate(Opcode.XOR, vmDt, tr.resultReg, (binExpr.right as PtNumber).number.toInt()), null)
                ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
            }
            is PtBool -> {
                addInstr(result, IRInstructions.binaryImmediate(Opcode.XOR, vmDt, tr.resultReg, (binExpr.right as PtBool).asInt()), null)
                ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
            }
            else -> {
                val rightTr = translateExpression(binExpr.right)
                addToResult(result, rightTr, rightTr.resultReg, -1)
                addInstr(result, IRInstructions.binary(Opcode.XORR, vmDt, tr.resultReg, rightTr.resultReg), null)
                ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
            }
        }
    }

    /**
     * Emit the branch that decides if the short-circuit evaluation of a boolean `or`/`and` has to
     * skip its right hand side: [branchWhenZeroTrue] selects if the branch is taken when the left
     * hand side value in the register is zero (false) instead of when it is non-zero (true).
     * The status bits have to be set from that register first, because only CMP/CMPI/SGN/BITTST do
     * that on targets that don't honor CpuType.statusBitsOnMultiByteOps, and the value can also come
     * straight from a load or a register move. [canSkipExplicitCmpi] decides if setting them can be
     * skipped on this target.
     */
    private fun addShortCircuitBranch(result: MutableList<IRCodeChunkBase>, leftTr: ExpressionCodeResult, shortcutLabel: String, branchWhenZeroTrue: Boolean) {
        val lastInstr = leftTr.chunks.lastOrNull()?.instructions?.lastOrNull()
        val skipCmpi = codeGen.options.compTarget.cpu.canSkipExplicitCmpi(lastInstr)
        if (!skipCmpi) {
            addInstr(result, IRInstructions.compareImmediate(IRDataType.BYTE, leftTr.resultReg, 0), null)
        }
        val branchOpcode = if (branchWhenZeroTrue) Opcode.BSTEQ else Opcode.BSTNE
        addInstr(result, IRInstructions.branch(branchOpcode, codeLabel(shortcutLabel)), null)
    }

    private fun operatorAnd(binExpr: PtBinaryExpression, vmDt: IRDataType, bitwise: Boolean): ExpressionCodeResult {
        val result = mutableListOf<IRCodeChunkBase>()
        if(!bitwise && !binExpr.right.isSimple()) {
            // short-circuit  LEFT and RIGHT  -->  if LEFT then RIGHT else LEFT   (== if !LEFT then LEFT else RIGHT)
            val leftTr = translateExpression(binExpr.left)
            addToResult(result, leftTr, leftTr.resultReg, -1)
            val shortcutLabel = codeGen.createLabelName()
            addShortCircuitBranch(result, leftTr, shortcutLabel, branchWhenZeroTrue = true)
            val rightTr = translateExpression(binExpr.right)
            addToResult(result, rightTr, leftTr.resultReg, -1)
            result += IRCodeChunk(shortcutLabel, null)
            return ExpressionCodeResult(result, vmDt, leftTr.resultReg, -1)
        } else {
            val tr = translateExpression(binExpr.left)
            addToResult(result, tr, tr.resultReg, -1)
            return when (binExpr.right) {
                is PtNumber -> {
                    addInstr(result, IRInstructions.binaryImmediate(Opcode.AND, vmDt, tr.resultReg, (binExpr.right as PtNumber).number.toInt()), null)
                    ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
                }
                is PtBool -> {
                    addInstr(result, IRInstructions.binaryImmediate(Opcode.AND, vmDt, tr.resultReg, (binExpr.right as PtBool).asInt()), null)
                    ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
                }
                else -> {
                    val rightTr = translateExpression(binExpr.right)
                    addToResult(result, rightTr, rightTr.resultReg, -1)
                    addInstr(result, IRInstructions.binary(Opcode.ANDR, vmDt, tr.resultReg, rightTr.resultReg), null)
                    ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
                }
            }
        }
    }

    private fun operatorOr(binExpr: PtBinaryExpression, vmDt: IRDataType, bitwise: Boolean): ExpressionCodeResult {
        val result = mutableListOf<IRCodeChunkBase>()
        if(!bitwise && !binExpr.right.isSimple()) {
            // short-circuit  LEFT or RIGHT  -->  if LEFT then LEFT else RIGHT
            val leftTr = translateExpression(binExpr.left)
            addToResult(result, leftTr, leftTr.resultReg, -1)
            val shortcutLabel = codeGen.createLabelName()
            addShortCircuitBranch(result, leftTr, shortcutLabel, branchWhenZeroTrue = false)
            val rightTr = translateExpression(binExpr.right)
            addToResult(result, rightTr, leftTr.resultReg, -1)
            result += IRCodeChunk(shortcutLabel, null)
            return ExpressionCodeResult(result, vmDt, leftTr.resultReg, -1)
        } else {
            val tr = translateExpression(binExpr.left)
            addToResult(result, tr, tr.resultReg, -1)
            return when (binExpr.right) {
                is PtNumber -> {
                    addInstr(result, IRInstructions.binaryImmediate(Opcode.OR, vmDt, tr.resultReg, (binExpr.right as PtNumber).number.toInt()), null)
                    ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
                }
                is PtBool -> {
                    addInstr(result, IRInstructions.binaryImmediate(Opcode.OR, vmDt, tr.resultReg, (binExpr.right as PtBool).asInt()), null)
                    ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
                }
                else -> {
                    val rightTr = translateExpression(binExpr.right)
                    addToResult(result, rightTr, rightTr.resultReg, -1)
                    addInstr(result, IRInstructions.binary(Opcode.ORR, vmDt, tr.resultReg, rightTr.resultReg), null)
                    ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
                }
            }
        }
    }

    private fun operatorModulo(binExpr: PtBinaryExpression, vmDt: IRDataType, dt: DataType): ExpressionCodeResult {
        require(vmDt!=IRDataType.FLOAT) {"floating-point modulo not supported ${binExpr.position}"}
        val isSigned = dt.isSigned
        val result = mutableListOf<IRCodeChunkBase>()
        return if(binExpr.right is PtNumber) {
            val tr = translateExpression(binExpr.left)
            addToResult(result, tr, tr.resultReg, -1)
            val opcode = if(isSigned) Opcode.MODS else Opcode.MOD
            addInstr(result, IRInstructions.binaryImmediate(opcode, vmDt, tr.resultReg, (binExpr.right as PtNumber).number.toInt()), null)
            ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
        } else {
            val leftTr = translateExpression(binExpr.left)
            addToResult(result, leftTr, leftTr.resultReg, -1)
            val rightTr = translateExpression(binExpr.right)
            addToResult(result, rightTr, rightTr.resultReg, -1)
            val opcode = if(isSigned) Opcode.MODSR else Opcode.MODR
            addInstr(result, IRInstructions.binary(opcode, vmDt, leftTr.resultReg, rightTr.resultReg), null)
            ExpressionCodeResult(result, vmDt, leftTr.resultReg, -1)
        }
    }

    private fun operatorDivide(binExpr: PtBinaryExpression, dt: DataType): ExpressionCodeResult {
        val vmDt = codeGen.irType(dt)
        val result = mutableListOf<IRCodeChunkBase>()
        val constFactorRight = binExpr.right as? PtNumber
        if(vmDt==IRDataType.FLOAT) {
            if(constFactorRight!=null && !constFactorRight.type.isFloat) {
                val tr = translateExpression(binExpr.left)
                addToResult(result, tr, -1, tr.resultFpReg)
                val factor = constFactorRight.number
                result += codeGen.divideByConstFloat(tr.resultFpReg, factor)
                return ExpressionCodeResult(result, vmDt, -1, tr.resultFpReg)
            } else {
                val leftTr = translateExpression(binExpr.left)
                addToResult(result, leftTr, -1, leftTr.resultFpReg)
                val rightTr = translateExpression(binExpr.right)
                addToResult(result, rightTr, -1, rightTr.resultFpReg)
                addInstr(result, if(dt.isSigned)
                    IRInstructions.binary(Opcode.DIVSR, IRDataType.FLOAT, leftTr.resultFpReg, rightTr.resultFpReg)
                else
                    IRInstructions.binary(Opcode.DIVR, IRDataType.FLOAT, leftTr.resultFpReg, rightTr.resultFpReg)
                    , null)
                return ExpressionCodeResult(result, vmDt, -1, leftTr.resultFpReg)
            }
        } else {
            return if(constFactorRight!=null && !constFactorRight.type.isFloat) {
                val tr = translateExpression(binExpr.left)
                addToResult(result, tr, tr.resultReg, -1)
                val factor = constFactorRight.number.toInt()
                result += codeGen.divideByConst(vmDt, tr.resultReg, factor, dt.isSigned)
                ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
            } else {
                if(binExpr.right is PtNumber) {
                    val leftTr = translateExpression(binExpr.left)
                    addToResult(result, leftTr, leftTr.resultReg, -1)
                    addInstr(result, if (dt.isSigned)
                        IRInstructions.binaryImmediate(Opcode.DIVS, vmDt, leftTr.resultReg, (binExpr.right as PtNumber).number.toInt())
                    else
                        IRInstructions.binaryImmediate(Opcode.DIV, vmDt, leftTr.resultReg, (binExpr.right as PtNumber).number.toInt())
                        , null)
                    ExpressionCodeResult(result, vmDt, leftTr.resultReg, -1)
                } else {
                    val leftTr = translateExpression(binExpr.left)
                    addToResult(result, leftTr, leftTr.resultReg, -1)
                    val rightTr = translateExpression(binExpr.right)
                    addToResult(result, rightTr, rightTr.resultReg, -1)
                    addInstr(result, if (dt.isSigned)
                        IRInstructions.binary(Opcode.DIVSR, vmDt, leftTr.resultReg, rightTr.resultReg)
                    else
                        IRInstructions.binary(Opcode.DIVR, vmDt, leftTr.resultReg, rightTr.resultReg)
                        , null)
                    ExpressionCodeResult(result, vmDt, leftTr.resultReg, -1)
                }
            }
        }
    }

    private fun operatorMultiply(binExpr: PtBinaryExpression, dt: DataType): ExpressionCodeResult {
        val vmDt = codeGen.irType(dt)
        val result = mutableListOf<IRCodeChunkBase>()
        val constFactorLeft = binExpr.left as? PtNumber
        val constFactorRight = binExpr.right as? PtNumber
        if(vmDt==IRDataType.FLOAT) {
            return if(constFactorLeft!=null) {
                val tr = translateExpression(binExpr.right)
                addToResult(result, tr, -1, tr.resultFpReg)
                val factor = constFactorLeft.number
                result += codeGen.multiplyByConstFloat(tr.resultFpReg, factor)
                ExpressionCodeResult(result, vmDt, -1, tr.resultFpReg)
            } else if(constFactorRight!=null) {
                val tr = translateExpression(binExpr.left)
                addToResult(result, tr, -1, tr.resultFpReg)
                val factor = constFactorRight.number
                result += codeGen.multiplyByConstFloat(tr.resultFpReg, factor)
                ExpressionCodeResult(result, vmDt, -1, tr.resultFpReg)
            } else {
                val leftTr = translateExpression(binExpr.left)
                addToResult(result, leftTr, -1, leftTr.resultFpReg)
                val rightTr = translateExpression(binExpr.right)
                addToResult(result, rightTr, -1, rightTr.resultFpReg)
                addInstr(result, IRInstructions.binary(Opcode.MULSR, IRDataType.FLOAT, leftTr.resultFpReg, rightTr.resultFpReg), null)
                ExpressionCodeResult(result, vmDt, -1, leftTr.resultFpReg)
            }
        } else {
            return if(constFactorLeft!=null && !constFactorLeft.type.isFloat) {
                val tr = translateExpression(binExpr.right)
                addToResult(result, tr, tr.resultReg, -1)
                val factor = constFactorLeft.number.toInt()
                result += codeGen.multiplyByConst(dt, tr.resultReg, factor)
                ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
            } else if(constFactorRight!=null && !constFactorRight.type.isFloat) {
                val tr = translateExpression(binExpr.left)
                addToResult(result, tr, tr.resultReg, -1)
                val factor = constFactorRight.number.toInt()
                result += codeGen.multiplyByConst(dt, tr.resultReg, factor)
                ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
            } else {
                val leftTr = translateExpression(binExpr.left)
                addToResult(result, leftTr, leftTr.resultReg, -1)
                val rightTr = translateExpression(binExpr.right)
                addToResult(result, rightTr, rightTr.resultReg, -1)
                val opcode = if(dt.isSigned) Opcode.MULSR else Opcode.MULR
                addInstr(result, IRInstructions.binary(opcode, vmDt, leftTr.resultReg, rightTr.resultReg), null)
                ExpressionCodeResult(result, vmDt, leftTr.resultReg, -1)
            }
        }
    }

    private fun operatorMinus(binExpr: PtBinaryExpression, vmDt: IRDataType): ExpressionCodeResult {
        val result = mutableListOf<IRCodeChunkBase>()
        if(vmDt==IRDataType.FLOAT) {
            if((binExpr.right as? PtNumber)?.number==1.0) {
                val tr = translateExpression(binExpr.left)
                addToResult(result, tr, -1, tr.resultFpReg)
                addInstr(result, IRInstructions.unary(Opcode.DEC, vmDt, tr.resultFpReg), null)
                return ExpressionCodeResult(result, vmDt, -1, tr.resultFpReg)
            }
            else {
                return if(binExpr.right is PtNumber) {
                    val tr = translateExpression(binExpr.left)
                    addToResult(result, tr, -1, tr.resultFpReg)
                    addInstr(result, IRInstructions.binaryImmediateFloat(Opcode.SUB, tr.resultFpReg, (binExpr.right as PtNumber).number), null)
                    ExpressionCodeResult(result, vmDt, -1, tr.resultFpReg)
                } else {
                    val leftTr = translateExpression(binExpr.left)
                    addToResult(result, leftTr, -1, leftTr.resultFpReg)
                    val rightTr = translateExpression(binExpr.right)
                    addToResult(result, rightTr, -1, rightTr.resultFpReg)
                    addInstr(result, IRInstructions.binary(Opcode.SUBR, IRDataType.FLOAT, leftTr.resultFpReg, rightTr.resultFpReg), null)
                    ExpressionCodeResult(result, vmDt, -1, leftTr.resultFpReg)
                }
            }
        } else {
            if((binExpr.right as? PtNumber)?.number==1.0) {
                val tr = translateExpression(binExpr.left)
                addToResult(result, tr, tr.resultReg, -1)
                addInstr(result, IRInstructions.unary(Opcode.DEC, vmDt, tr.resultReg), null)
                return ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
            }
            else {
                return if(binExpr.right is PtNumber) {
                    val tr = translateExpression(binExpr.left)
                    addToResult(result, tr, tr.resultReg, -1)
                    addInstr(result, IRInstructions.binaryImmediate(Opcode.SUB, vmDt, tr.resultReg, (binExpr.right as PtNumber).number.toInt()), null)
                    ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
                } else {
                    val leftTr = translateExpression(binExpr.left)
                    addToResult(result, leftTr, leftTr.resultReg, -1)
                    val rightTr = translateExpression(binExpr.right)
                    addToResult(result, rightTr, rightTr.resultReg, -1)
                    addInstr(result, IRInstructions.binary(Opcode.SUBR, vmDt, leftTr.resultReg, rightTr.resultReg), null)
                    ExpressionCodeResult(result, vmDt, leftTr.resultReg, -1)
                }
            }
        }
    }

    private fun operatorPlus(binExpr: PtBinaryExpression, vmDt: IRDataType): ExpressionCodeResult {
        val result = mutableListOf<IRCodeChunkBase>()
        if(vmDt==IRDataType.FLOAT) {
            if((binExpr.left as? PtNumber)?.number==1.0) {
                val tr = translateExpression(binExpr.right)
                addToResult(result, tr, -1, tr.resultFpReg)
                addInstr(result, IRInstructions.unary(Opcode.INC, vmDt, tr.resultFpReg), null)
                return ExpressionCodeResult(result, vmDt, -1, tr.resultFpReg)
            }
            else if((binExpr.right as? PtNumber)?.number==1.0) {
                val tr = translateExpression(binExpr.left)
                addToResult(result, tr, -1, tr.resultFpReg)
                addInstr(result, IRInstructions.unary(Opcode.INC, vmDt, tr.resultFpReg), null)
                return ExpressionCodeResult(result, vmDt, -1, tr.resultFpReg)
            }
            else {
                return if(binExpr.right is PtNumber) {
                    val tr = translateExpression(binExpr.left)
                    addToResult(result, tr, -1, tr.resultFpReg)
                    addInstr(result, IRInstructions.binaryImmediateFloat(Opcode.ADD, tr.resultFpReg, (binExpr.right as PtNumber).number), null)
                    ExpressionCodeResult(result, vmDt, -1, tr.resultFpReg)
                } else {
                    val leftTr = translateExpression(binExpr.left)
                    addToResult(result, leftTr, -1, leftTr.resultFpReg)
                    val rightTr = translateExpression(binExpr.right)
                    addToResult(result, rightTr, -1, rightTr.resultFpReg)
                    addInstr(result, IRInstructions.binary(Opcode.ADDR, IRDataType.FLOAT, leftTr.resultFpReg, rightTr.resultFpReg), null)
                    ExpressionCodeResult(result, vmDt, -1, leftTr.resultFpReg)
                }
            }
        } else {
            if((binExpr.left as? PtNumber)?.number==1.0) {
                val tr = translateExpression(binExpr.right)
                addToResult(result, tr, tr.resultReg, -1)
                addInstr(result, IRInstructions.unary(Opcode.INC, vmDt, tr.resultReg), null)
                return ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
            }
            else if((binExpr.right as? PtNumber)?.number==1.0) {
                val tr = translateExpression(binExpr.left)
                addToResult(result, tr, tr.resultReg, -1)
                addInstr(result, IRInstructions.unary(Opcode.INC, vmDt, tr.resultReg), null)
                return ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
            }
            else {
                return if(binExpr.right is PtNumber) {
                    val tr = translateExpression(binExpr.left)
                    addToResult(result, tr, tr.resultReg, -1)
                    addInstr(result, IRInstructions.binaryImmediate(Opcode.ADD, vmDt, tr.resultReg, (binExpr.right as PtNumber).number.toInt()), null)
                    ExpressionCodeResult(result, vmDt, tr.resultReg, -1)
                } else {
                    val leftTr = translateExpression(binExpr.left)
                    addToResult(result, leftTr, leftTr.resultReg, -1)
                    val rightTr = translateExpression(binExpr.right)
                    addToResult(result, rightTr, rightTr.resultReg, -1)
                    addInstr(result, IRInstructions.binary(Opcode.ADDR, vmDt, leftTr.resultReg, rightTr.resultReg), null)
                    ExpressionCodeResult(result, vmDt, leftTr.resultReg, -1)
                }
            }
        }
    }

    private fun operatorDereference(binExpr: PtBinaryExpression): ExpressionCodeResult {
        // the only case we support here is:   a.b.c[i] . value
        val left = binExpr.left as? PtArrayIndexer
        val right = binExpr.right as? PtIdentifier
        require(binExpr.operator=="." && left!=null && right!=null) {"invalid dereference expression ${binExpr.position}"}
        val result = mutableListOf<IRCodeChunkBase>()
        val field: Pair<DataType, Int>
        val pointerReg: Int
        var extraFieldOffset = 0
        var indexedIndexReg = -1
        var indexedScale = 1

        if(left.type.isStructInstance) {

            // indexing on a struct array: left is struct instance element
            val struct = left.type.subType!! as StStruct
            field = struct.getField(right.name, codeGen.program.memsizer)
            val fieldVmDt = codeGen.irType(field.first)
            val fieldOffset = field.second
            if(left.variable!=null) {
                val constindex = left.index as? PtNumber
                if(constindex!=null) {
                    // const index: keep pointer+loadi path (extraFieldOffset folded into loadi)
                    val pointerTr = translateExpression(left.variable!!)
                    result += pointerTr.chunks
                    pointerReg = pointerTr.resultReg
                    extraFieldOffset = struct.size.toInt() * constindex.number.toInt()
                } else if(left.variable!!.type.isArray) {
                    // variable index: fold to single LOADX with scale=structSize, disp=fieldOffset
                    // only for known array symbols (not generic pointer derefs)
                    val [chunks, indexReg] = codeGen.loadIndexReg(left.index, codeGen.wordArrayIndex)
                    result += chunks
                    if (fieldVmDt == IRDataType.FLOAT) {
                        val fpReg = codeGen.registers.next(IRDataType.FLOAT)
                        addInstr(result, IRInstructions.loadMemory(Opcode.LOADX, IRDataType.FLOAT, fpReg, IRMemory.indexed(left.variable!!.name, indexReg, codeGen.options.compTarget.indexRegType, scale = struct.size.toInt(), displacement = fieldOffset)), null)
                        return ExpressionCodeResult(result, fieldVmDt, -1, fpReg)
                    } else {
                        val r = codeGen.registers.next(fieldVmDt)
                        addInstr(result, IRInstructions.loadMemory(Opcode.LOADX, fieldVmDt, r, IRMemory.indexed(left.variable!!.name, indexReg, codeGen.options.compTarget.indexRegType, scale = struct.size.toInt(), displacement = fieldOffset)), null)
                        return ExpressionCodeResult(result, fieldVmDt, r, -1)
                    }
                } else {
                    // variable index on a pointer variable: pointer + index*structSize, then load the field
                    val pointerTr = translateExpression(left.variable!!)
                    result += pointerTr.chunks
                    pointerReg = pointerTr.resultReg
                    val [chunks, indexReg] = codeGen.loadIndexReg(left.index, true)
                    result += chunks
                    if(codeGen.supportsIndirectIndexedMemory) {
                        indexedIndexReg = indexReg
                        indexedScale = struct.size.toInt()
                    } else {
                        if(struct.size.toInt()!=1)
                            result += codeGen.multiplyByConst(DataType.UWORD, indexReg, struct.size.toInt())
                        addInstr(result, IRInstructions.binary(Opcode.ADDR, IRDataType.POINTER, pointerReg, indexReg), null)
                    }
                }
            } else if(left.pointerderef!=null) {
                TODO("get pointer from deref $left  ${left.position}")
            } else {
                throw AssemblyError("weird arrayindexer $left  ${left.position}")
            }

        } else {

            // indexing on an array with pointers
            // fetch the pointer from the array, determine the struct & field
            val indexedTr = translateExpression(left)
            result += indexedTr.chunks
            pointerReg = indexedTr.resultReg
            val struct = left.type.dereference().subType as? StStruct
            require(indexedTr.dt in setOf(IRDataType.WORD, IRDataType.POINTER) && struct != null)
            field = struct.getField(right.name, codeGen.program.memsizer)
        }

        // add field offset to pointer and load the value into the result register
        val fieldVmDt = codeGen.irType(field.first)
        val fieldOffset = field.second + extraFieldOffset
        var resultFpReg = -1
        var resultReg = -1
        if (fieldVmDt == IRDataType.FLOAT)
            resultFpReg = codeGen.registers.next(IRDataType.FLOAT)
        else
            resultReg = codeGen.registers.next(fieldVmDt)
        require(fieldOffset<=65535)
        val memory = if(indexedIndexReg < 0)
            IRMemory.indirect(pointerReg, fieldOffset)
        else
            IRMemory.indirectIndexed(pointerReg, indexedIndexReg, IRDataType.WORD, scale = indexedScale, displacement = fieldOffset)
        if(fieldVmDt==IRDataType.FLOAT)
            addInstr(result, IRInstructions.loadMemory(Opcode.LOADI, IRDataType.FLOAT, resultFpReg, memory), null)
        else
            addInstr(result, IRInstructions.loadMemory(Opcode.LOADI, fieldVmDt, resultReg, memory), null)
        return ExpressionCodeResult(result, fieldVmDt, resultReg, resultFpReg)
    }

    internal fun traverseRestOfDerefChainToCalculateFinalAddress(targetPointerDeref: PtPointerDeref, pointerReg: Int): Pair<IRCodeChunks, Int> {
        // returns instructions to calculate the pointer address, and the offset into the struct it points to
        // so that LOADI and STOREFIELD opcodes can be used instead of having an explicit extra ADD

        val result = mutableListOf<IRCodeChunkBase>()

        if(targetPointerDeref.chain.isEmpty())
            return result to 0   // nothing to do; there's no deref chain

        var struct: StStruct? = null
        if(targetPointerDeref.startpointer.type.subType!=null)
            struct = targetPointerDeref.startpointer.type.subType as StStruct
        if(targetPointerDeref.chain.isNotEmpty()) {
            // traverse deref chain
            for(deref in targetPointerDeref.chain.dropLast(1)) {
                val fieldinfo = struct!!.getField(deref, codeGen.program.memsizer)
                struct = fieldinfo.first.subType as StStruct
                result += updatePointerFromField(fieldinfo, pointerReg)
            }
        }

        val field = targetPointerDeref.chain.last()
        val fieldinfo = struct!!.getField(field, codeGen.program.memsizer)
        if(fieldinfo.second>0) {
            if(targetPointerDeref.derefLast) {
                require(fieldinfo.first.isPointer)
                result += updatePointerFromField(fieldinfo, pointerReg)
                return result to 0
            } else {
                return result to fieldinfo.second
            }
        }
        if(targetPointerDeref.derefLast) {
            require(fieldinfo.first.isPointer)
            // LOADI has an exception to allow reg1 and reg2 to be the same, so we can avoid using extra temporary registers and LOADs
            addInstr(result, IRInstructions.loadMemory(Opcode.LOADI, IRDataType.POINTER, pointerReg, IRMemory.indirect(pointerReg, 0)), null)
        }
        return result to 0
    }

    private fun updatePointerFromField(fieldinfo: Pair<DataType, Int>, pointerReg: Int): IRCodeChunk {
        return IRCodeChunk(null, null).also {
            // LOADI has an exception to allow reg1 and reg2 to be the same, so we can avoid using extra temporary registers and LOADs
            it += IRInstructions.loadMemory(Opcode.LOADI, IRDataType.POINTER, pointerReg, IRMemory.indirect(pointerReg, fieldinfo.second))
        }
    }

    internal fun registerOrStatusflagToSlotAndFlag(reg: RegisterOrStatusflag): Pair<CallingConventionSlot?, Statusflag?> {
        if (reg.statusflag != null) return null to reg.statusflag
        if (reg.registerOrPair == null) return null to null
        if (reg.registerOrPair in Cx16VirtualRegisters || reg.registerOrPair in CombinedLongRegisters) return null to null
        return when (reg.registerOrPair) {
            RegisterOrPair.A -> CallingConventionSlot(0) to null
            RegisterOrPair.X -> CallingConventionSlot(1) to null
            RegisterOrPair.Y -> CallingConventionSlot(2) to null
            RegisterOrPair.AX -> CallingConventionSlot(3) to null
            RegisterOrPair.AY -> CallingConventionSlot(4) to null
            RegisterOrPair.XY -> CallingConventionSlot(5) to null
            RegisterOrPair.FAC1 -> CallingConventionSlot(6) to null
            RegisterOrPair.FAC2 -> CallingConventionSlot(7) to null
            RegisterOrPair.D0 -> CallingConventionSlot(10) to null
            RegisterOrPair.D1 -> CallingConventionSlot(11) to null
            RegisterOrPair.D2 -> CallingConventionSlot(12) to null
            RegisterOrPair.D3 -> CallingConventionSlot(13) to null
            RegisterOrPair.D4 -> CallingConventionSlot(14) to null
            RegisterOrPair.D5 -> CallingConventionSlot(15) to null
            RegisterOrPair.D6 -> CallingConventionSlot(16) to null
            RegisterOrPair.D7 -> CallingConventionSlot(17) to null
            RegisterOrPair.A0 -> CallingConventionSlot(18) to null
            RegisterOrPair.A1 -> CallingConventionSlot(19) to null
            RegisterOrPair.A2 -> CallingConventionSlot(20) to null
            RegisterOrPair.A3 -> CallingConventionSlot(21) to null
            RegisterOrPair.A4 -> CallingConventionSlot(22) to null
            RegisterOrPair.A5 -> CallingConventionSlot(23) to null
            RegisterOrPair.A6 -> CallingConventionSlot(24) to null
            RegisterOrPair.FP0 -> CallingConventionSlot(25) to null
            RegisterOrPair.FP1 -> CallingConventionSlot(26) to null
            RegisterOrPair.FP2 -> CallingConventionSlot(27) to null
            RegisterOrPair.FP3 -> CallingConventionSlot(28) to null
            RegisterOrPair.FP4 -> CallingConventionSlot(29) to null
            RegisterOrPair.FP5 -> CallingConventionSlot(30) to null
            RegisterOrPair.FP6 -> CallingConventionSlot(31) to null
            RegisterOrPair.FP7 -> CallingConventionSlot(32) to null
            else -> throw AssemblyError("unsupported register $reg")
        }
    }

    /**
     * Returns true if the given calling-convention slot can accept an immediate argument
     * on the current target. M68k data/address/float slots all do; 6502 only the single-byte
     * A/X/Y slots (s0-s2) do.
     */
    private fun slotSupportsImmediate(slot: CallingConventionSlot): Boolean {
        val cpu = codeGen.options.compTarget.cpu
        return cpu.is68k || (cpu.is6502 && slot.value <= 2)
    }

    /**
     * If [expr] is a constant that can be passed as an immediate hardware-register argument,
     * return its immediate IR operand. Handles integer and float constants and simple symbol
     * addresses (address-of a global identifier without indexing).
     */
    private fun asImmediateCallArgument(expr: PtExpression, paramDt: IRDataType): ImmediateOperand? {
        return when {
            expr is PtAddressOf -> {
                val identifier = expr.identifier
                // Only global symbols have a fixed address; locals and parameters live in a
                // stack frame and must be loaded via the frame pointer rather than referenced
                // by name. After symbol prefixing, subroutine-scoped names contain `.p8s_`.
                if (identifier != null && identifier.name.isGlobalScopedSymbol &&
                    expr.arrayIndexExpr == null && expr.dereference == null) {
                    val name = identifier.name
                    if(identifier.type.isStructInstance) {
                        val memAddress = structInstanceMemAddress(name)
                        if(memAddress!=null)
                            return ImmediateOperand.Integer(memAddress.toInt(), paramDt)
                    }
                    val symbol = when {
                        identifier.type.isStructInstance -> structInstanceLabel(name)
                        expr.isMsbForSplitArray -> "${name}_msb"
                        identifier.type.isSplitWordArray(codeGen.options.compTarget) -> "${name}_lsb"
                        else -> name
                    }
                    ImmediateOperand.SymbolAddress(symbol, 0, paramDt)
                } else null
            }
            paramDt == IRDataType.FLOAT -> {
                val value = expr.asConstValue()
                if (value != null) ImmediateOperand.FloatValue(value) else null
            }
            expr.asConstInteger() != null -> ImmediateOperand.Integer(expr.asConstInteger()!!, paramDt)
            else -> null
        }
    }
}


/**
 * True if [this] scoped symbol name refers to a global entity (block-level variable/constant,
 * subroutine, label, etc.) that has a fixed assembly address. Names that contain a `.p8s_`
 * subroutine scope before the variable part denote locals or parameters living in a stack frame.
 */
internal val String.isGlobalScopedSymbol: Boolean get() = !this.contains(".p8s_")


internal fun addInstr(code: MutableList<IRCodeChunkBase>, instr: IRInstruction, label: String?) {
    val chunk = IRCodeChunk(label, null)
    chunk.instructions.add(instr)
    code += chunk
}

internal fun addToResult(
    result: MutableList<IRCodeChunkBase>,
    codeResult: ExpressionCodeResult,
    requiredResultReg: Int,
    requiredResultFpReg: Int
) {
    if(requiredResultReg!=-1) require(requiredResultFpReg==-1)
    if(requiredResultFpReg!=-1) require(requiredResultReg==-1)

    if(requiredResultReg>=0 && requiredResultReg!=codeResult.resultReg) {
        codeResult.chunks.last().instructions += IRInstructions.move(codeResult.dt, requiredResultReg, codeResult.resultReg)
    }
    if(requiredResultFpReg>=0 && requiredResultFpReg!=codeResult.resultFpReg) {
        codeResult.chunks.last().instructions += IRInstructions.move(IRDataType.FLOAT, requiredResultFpReg, codeResult.resultFpReg)
    }
    result += codeResult.chunks
}
