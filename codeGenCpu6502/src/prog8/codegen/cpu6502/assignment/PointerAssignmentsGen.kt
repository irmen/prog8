package prog8.codegen.cpu6502.assignment

import prog8.code.StStruct
import prog8.code.ast.*
import prog8.code.core.*
import prog8.codegen.cpu6502.AsmGen6502Internal
import prog8.codegen.cpu6502.VariableAllocator
import prog8.codegen.cpu6502.toLongHex
import kotlin.math.log2


internal class PtrTarget(target: AsmAssignTarget) {
    val dt = target.datatype
    val pointer = target.pointer!!
    val scope = target.scope
    val position = target.position
}

internal class IndexedPtrTarget(target: AsmAssignTarget) {
    val pointer = target.array!!.pointerderef!!
    val index = target.array!!.index
    val elementDt = target.array!!.type
    val scope = target.scope
    val position = target.position
}


internal class PointerAssignmentsGen(private val asmgen: AsmGen6502Internal, private val allocator: VariableAllocator) {
    lateinit var augmentableAsmGen: AugmentableAssignmentAsmGen

    internal fun assignAddressOf(target: PtrTarget, varName: String) {
        asmgen.out("  lda  #<$varName |  ldy  #>$varName")
        assignWordReg(target, RegisterOrPair.AY)
    }

    internal fun assignWordVar(target: PtrTarget, varName: String, sourceDt: DataType) {
        val (zpPtrVar, offset) = deref(target.pointer)
        asmgen.storeIndirectWordVar(varName, sourceDt, zpPtrVar, offset)
    }

    internal fun assignFAC1(target: PtrTarget) {
        val (zpPtrVar, offset) = deref(target.pointer)
        asmgen.storeIndirectFloatFP1(zpPtrVar, offset)
    }

    internal fun assignFloatAY(target: PtrTarget) {
        TODO("assign float from AY to pointer deref ${target.position}")
    }

    internal fun assignFloatVar(target: PtrTarget, varName: String) {
        val (zpPtrVar, offset) = deref(target.pointer)
        asmgen.storeIndirectFloatVar(varName, zpPtrVar, offset)
    }

    internal fun assignByteVar(target: PtrTarget, varName: String, extendToWord: Boolean, signed: Boolean) {
        val (zpPtrVar, offset) = deref(target.pointer)
        if(extendToWord) {
            asmgen.out("  lda  $varName")
            if(signed)
                asmgen.signExtendAXlsb(BaseDataType.BYTE)
            else
                asmgen.signExtendAXlsb(BaseDataType.UBYTE)
            asmgen.storeIndirectWordReg(RegisterOrPair.AX, zpPtrVar, offset)
        } else {
            asmgen.storeIndirectByteVar(varName, zpPtrVar, offset)
        }
    }

    internal fun assignByteReg(target: PtrTarget, register: CpuRegister, signed: Boolean, extendWord: Boolean) {
        asmgen.saveRegisterStack(register, false)
        val (zpPtrVar, offset) = deref(target.pointer)
        asmgen.restoreRegisterStack(register, false)
        asmgen.storeIndirectByteReg(register, zpPtrVar, offset, signed, extendWord && target.dt.isWord)
    }

    internal fun assignByteToWord(target: PtrTarget, value: PtExpression) {
        asmgen.assignExpressionToRegister(value, RegisterOrPair.AX, target.dt.isSigned)
        assignWordReg(target, RegisterOrPair.AX)
    }

    internal fun assignWordReg(target: PtrTarget, regs: RegisterOrPair) {
        saveOnStack(regs)
        val (zpPtrVar, offset) = deref(target.pointer)
        restoreFromStack(regs)
        asmgen.storeIndirectWordReg(regs, zpPtrVar, offset)
    }

    internal fun assignWord(target: PtrTarget, word: Int) {
        val directAddr = directStructInstanceFieldAddress(target.pointer)
        if (directAddr != null) {
            asmgen.out("  lda  #<($word) |  sta  $directAddr |  lda  #>($word) |  sta  $directAddr+1")
            return
        }
        val (zpPtrVar, offset) = deref(target.pointer)
        asmgen.storeIndirectWord(word, zpPtrVar, offset)
    }

    internal fun assignByte(target: PtrTarget, byte: Int) {
        val directAddr = directStructInstanceFieldAddress(target.pointer)
        if (directAddr != null) {
            asmgen.out("  lda  #${byte.toHex()} |  sta  $directAddr")
            return
        }
        val (zpPtrVar, offset) = deref(target.pointer)
        asmgen.storeIndirectByte(byte, zpPtrVar, offset)
    }

    internal fun assignFloat(target: PtrTarget, float: Double) {
        val directAddr = directStructInstanceFieldAddress(target.pointer)
        if (directAddr != null) {
            val floatConst = allocator.getFloatAsmConst(float)
            asmgen.out("""
                lda  #<$floatConst
                ldy  #>$floatConst
                sta  P8ZP_SCRATCH_W2
                sty  P8ZP_SCRATCH_W2+1
                lda  #<$directAddr
                ldy  #>$directAddr
                jsr  floats.copy_float2""")
            return
        }
        val (zpPtrVar, offset) = deref(target.pointer)
        asmgen.storeIndirectFloat(float, zpPtrVar, offset)
    }

    internal fun assignByteMemory(target: PtrTarget, address: UInt) {
        val (zpPtrVar, offset) = deref(target.pointer)
        asmgen.out("  lda  $address")
        asmgen.storeIndirectByteReg(CpuRegister.A, zpPtrVar, offset, false, false)
    }

    internal fun assignByteMemory(target: PtrTarget, identifier: PtIdentifier) {
        val (zpPtrVar, offset) = deref(target.pointer)
        asmgen.loadByteFromPointerIntoA(identifier, tempZpPtrVar = "P8ZP_SCRATCH_W1")
        asmgen.storeIndirectByteReg(CpuRegister.A, zpPtrVar, offset, false, false)
    }

    internal fun inplaceByteInvert(target: PtrTarget) {
        val (zpPtrVar, offset) = deref(target.pointer)
        val eorVal = if(target.dt.isBool) 1 else 255
        if(offset==0.toUByte() && asmgen.isTargetCpu(CpuType.CPU65C02)) {
            asmgen.out("  lda  ($zpPtrVar) |  eor  #$eorVal |  sta  ($zpPtrVar)")
        } else {
            asmgen.out("""
                ldy  #$offset
                lda  ($zpPtrVar),y
                eor  #$eorVal
                sta  ($zpPtrVar),y""")
        }
    }

    internal fun inplaceWordInvert(target: PtrTarget) {
        val (zpPtrVar, offset) = deref(target.pointer)
        asmgen.out("""
                ldy  #$offset
                lda  ($zpPtrVar),y
                eor  #255
                sta  ($zpPtrVar),y
                iny
                lda  ($zpPtrVar),y
                eor  #255
                sta  ($zpPtrVar),y""")
    }

    internal fun inplaceLongInvert(target: PtrTarget) {
        val (zpPtrVar, offset) = deref(target.pointer)
        asmgen.out("""
                ldy  #$offset
                lda  ($zpPtrVar),y
                eor  #255
                sta  ($zpPtrVar),y
                iny
                lda  ($zpPtrVar),y
                eor  #255
                sta  ($zpPtrVar),y
                iny
                lda  ($zpPtrVar),y
                eor  #255
                sta  ($zpPtrVar),y
                iny
                lda  ($zpPtrVar),y
                eor  #255
                sta  ($zpPtrVar),y""")
    }

    internal fun inplaceByteNegate(target: PtrTarget) {
        val (zpPtrVar, offset) = deref(target.pointer)
        if(asmgen.isTargetCpu(CpuType.CPU65C02)) {
            asmgen.out("""
                ldy  #$offset
                lda  ($zpPtrVar),y
                eor  #255
                ina
                sta  ($zpPtrVar),y""")
        } else {
            asmgen.out("""
                ldy  #$offset
                lda  ($zpPtrVar),y
                eor  #255
                clc
                adc  #1
                sta  ($zpPtrVar),y""")
        }
    }

    internal fun inplaceWordNegate(target: PtrTarget) {
        val (zpPtrVar, offset) = deref(target.pointer)
        asmgen.out("""
                ldy  #$offset
                sec
                lda  #0
                sbc  ($zpPtrVar),y
                sta  ($zpPtrVar),y
                iny
                lda  #0
                sbc  ($zpPtrVar),y
                sta  ($zpPtrVar),y""")
    }

    internal fun inplaceLongNegate(target: PtrTarget) {
        val (zpPtrVar, offset) = deref(target.pointer)
        asmgen.out("""
                ldy  #$offset
                sec
                lda  #0
                sbc  ($zpPtrVar),y
                sta  ($zpPtrVar),y
                iny
                lda  #0
                sbc  ($zpPtrVar),y
                sta  ($zpPtrVar),y
                iny
                lda  #0
                sbc  ($zpPtrVar),y
                sta  ($zpPtrVar),y
                iny
                lda  #0
                sbc  ($zpPtrVar),y
                sta  ($zpPtrVar),y""")
    }

    internal fun inplaceFloatNegate(target: PtrTarget) {
        val (zpPtrVar, offset) = deref(target.pointer)
        // flip sign bit in second byte of 5-byte float
        asmgen.out(
            $$"""
                ldy  #$$offset
                iny
                lda  ($$zpPtrVar),y
                eor  #$80
                sta  ($$zpPtrVar),y"""
        )
    }


    /**
     * Walk the pointer deref chain. Always returns (zpVar, offset) such that one indirect
     * access through zpVar at byte offset reaches the final thing:
     *   derefLast=true  -> (zpVar),offset is the address of the value itself
     *   derefLast=false -> (zpVar),offset is the location of the field content
     * This contract holds for every chain length: the final pointer (if any) is already
     * followed inside deref(), so callers never need a second dereference.
     * zpVar is P8ZP_SCRATCH_PTR for non-empty chains or non-zeropage pointers; it may be
     * the original (zeropage) pointer variable only for an empty chain with derefLast=false.
     * loadPointerFieldValue: for addOffsetToPointer=true, also load the value if the final
     * field is a pointer-typed field (rather than returning its address).
     */
    internal fun deref(pointer: PtPointerDeref, addOffsetToPointer: Boolean=false, loadPointerFieldValue: Boolean=false): Pair<String, UByte> {

        fun addFieldOffsetToScratchPointer(fieldoffset: UInt) {
            if(fieldoffset==0u)
                return
            require(fieldoffset<=0xffu)
            asmgen.out("""
                lda  P8ZP_SCRATCH_PTR
                clc
                adc  #$fieldoffset
                sta  P8ZP_SCRATCH_PTR
                bcc  +
                inc  P8ZP_SCRATCH_PTR+1
+""")
        }

        fun updateScratchPointer() {
            asmgen.out("""
                ldy  #0
                lda  (P8ZP_SCRATCH_PTR),y
                tax
                iny
                lda  (P8ZP_SCRATCH_PTR),y
                sta  P8ZP_SCRATCH_PTR+1
                stx  P8ZP_SCRATCH_PTR""")
        }

        var struct: StStruct? = null
        if(pointer.startpointer.type.subType!=null)
            struct = pointer.startpointer.type.subType as StStruct

        // a direct struct instance variable is not a pointer: load the address of its storage instead
        fun loadStartPointer() {
            val startpointer = pointer.startpointer
            if(startpointer.type.isStructInstance) {
                val label = asmgen.structInstanceLabelForIdentifier(startpointer)
                asmgen.out("""
                    lda  #<$label
                    ldy  #>$label
                    sta  P8ZP_SCRATCH_PTR
                    sty  P8ZP_SCRATCH_PTR+1""")
            } else
                asmgen.assignExpressionToVariable(startpointer, "P8ZP_SCRATCH_PTR", DataType.UWORD)
        }

        if(pointer.chain.isEmpty()) {
            require(pointer.derefLast)
            // just return the pointer itself
            if (allocator.isZpVar(pointer.startpointer.name))
                return pointer.startpointer.name to 0u
            else {
                loadStartPointer()
                return "P8ZP_SCRATCH_PTR" to 0u
            }
        } else if(pointer.chain.size==1) {
            val field = struct!!.getField(pointer.chain[0], asmgen.program.memsizer)
            if(addOffsetToPointer) {
                loadStartPointer()
                addFieldOffsetToScratchPointer(field.second.toUInt())
                if(pointer.derefLast || (loadPointerFieldValue && field.first.isPointer))
                    updateScratchPointer()
                return "P8ZP_SCRATCH_PTR" to 0u
            } else {
                if (allocator.isZpVar(pointer.startpointer.name)) {
                    if(pointer.derefLast) {
                        loadStartPointer()
                        addFieldOffsetToScratchPointer(field.second.toUInt())
                        updateScratchPointer()
                        return "P8ZP_SCRATCH_PTR" to 0u
                    }
                    else
                        return pointer.startpointer.name to field.second.toUByte()
                }
                else {
                    // have to copy it to temp zp var
                    loadStartPointer()
                    if(pointer.derefLast) {
                        addFieldOffsetToScratchPointer(field.second.toUInt())
                        updateScratchPointer()
                        return "P8ZP_SCRATCH_PTR" to 0u
                    }
                    else
                        return "P8ZP_SCRATCH_PTR" to field.second.toUByte()
                }
            }
        }

        // walk pointer chain, calculate pointer address using P8ZP_SCRATCH_PTR
        loadStartPointer()

        // traverse deref chain
        for(deref in pointer.chain.dropLast(1)) {
            val fieldinfo = struct!!.getField(deref, asmgen.program.memsizer)
            val fieldoffset = fieldinfo.second
            struct = fieldinfo.first.subType as StStruct
            // get new pointer from field (P8ZP_SCRATCH_PTR += fieldoffset, read pointer from new location)
            addFieldOffsetToScratchPointer(fieldoffset.toUInt())
            updateScratchPointer()
        }

        val field = pointer.chain.last()
        val fieldinfo = struct!!.getField(field, asmgen.program.memsizer)

        if(pointer.derefLast) {
            addFieldOffsetToScratchPointer(fieldinfo.second.toUInt())
            require(fieldinfo.first.isPointer)
            updateScratchPointer()
            return "P8ZP_SCRATCH_PTR" to 0u
        } else {
            if(addOffsetToPointer) {
                addFieldOffsetToScratchPointer(fieldinfo.second.toUInt())
                if(loadPointerFieldValue && fieldinfo.first.isPointer)
                    updateScratchPointer()
                return "P8ZP_SCRATCH_PTR" to 0u
            } else
                return "P8ZP_SCRATCH_PTR" to fieldinfo.second.toUByte()
        }
    }

    // Returns the absolute address (label or hex) of a direct single struct instance field access,
    // or null if the pointer is not a direct struct instance field (or is a dereference, or has an
    // array index / chain); derefLast means the field content is a pointer that must be followed.
    internal fun directStructInstanceFieldAddress(pointer: PtPointerDeref): String? {
        if (pointer.derefLast) return null
        val startpointer = pointer.startpointer
        if (!startpointer.type.isStructInstance) return null
        if (pointer.chain.size > 1) return null
        val label = asmgen.structInstanceLabelForIdentifier(startpointer)
        val fieldOffset = if (pointer.chain.isEmpty()) 0 else {
            val struct = startpointer.type.subType as? StStruct ?: return null
            val field = struct.getField(pointer.chain[0], asmgen.program.memsizer)
            field.second
        }
        return if (fieldOffset == 0) label else "$label+$fieldOffset"
    }

    internal fun derefUsesScratchPointer(pointer: PtPointerDeref, addOffsetToPointer: Boolean=false): Boolean {
        // determine if deref() would need to keep the effective address in the shared
        // scratch pointer P8ZP_SCRATCH_PTR, which a subsequent evaluation of a source
        // expression could then clobber. Only if it doesn't, may the pointer itself (if
        // located in the zeropage) keep being used for the read-modify-write.
        if(pointer.chain.isEmpty())
            return !allocator.isZpVar(pointer.startpointer.name)
        if(pointer.chain.size > 1 || addOffsetToPointer)
            return true
        // chain==1 derefLast=true now fully follows into P8ZP_SCRATCH_PTR (see deref()),
        // so it always uses the scratch pointer regardless of isZpVar.
        return !(allocator.isZpVar(pointer.startpointer.name) && !pointer.derefLast)
    }

    internal fun indexedEffectiveAddress(target: IndexedPtrTarget): String {
        val eltSize = asmgen.program.memsizer.memorySize(target.elementDt, null)
        // generic: evaluate index as word, scale by element size, add field-corrected base pointer
        asmgen.assignExpressionToVariable(target.index, "P8ZP_SCRATCH_W1", DataType.UWORD)
        when (eltSize) {
            1 -> {}
            2 -> asmgen.out("  asl  P8ZP_SCRATCH_W1 |  rol  P8ZP_SCRATCH_W1+1")
            4 -> asmgen.out("  asl  P8ZP_SCRATCH_W1 |  rol  P8ZP_SCRATCH_W1+1 |  asl  P8ZP_SCRATCH_W1 |  rol  P8ZP_SCRATCH_W1+1")
            8 -> asmgen.out("  asl  P8ZP_SCRATCH_W1 |  rol  P8ZP_SCRATCH_W1+1 |  asl  P8ZP_SCRATCH_W1 |  rol  P8ZP_SCRATCH_W1+1 |  asl  P8ZP_SCRATCH_W1 |  rol  P8ZP_SCRATCH_W1+1")
            else -> {
                // generic multiply by eltSize
                asmgen.out("""
                    lda  P8ZP_SCRATCH_W1
                    ldy  P8ZP_SCRATCH_W1+1
                    sta  prog8_math.multiply_words.multiplier
                    sty  prog8_math.multiply_words.multiplier+1
                    lda  #<$eltSize
                    ldy  #>$eltSize
                    jsr  prog8_math.multiply_words
                    sta  P8ZP_SCRATCH_W1
                    sty  P8ZP_SCRATCH_W1+1""")
            }
        }
        // save scaled index to W2, compute base (field-corrected) into P8ZP_SCRATCH_PTR, then add
        asmgen.out("  lda  P8ZP_SCRATCH_W1 |  sta  P8ZP_SCRATCH_W2 |  lda  P8ZP_SCRATCH_W1+1 |  sta  P8ZP_SCRATCH_W2+1")
        val (basePtr, _) = deref(target.pointer, addOffsetToPointer = true, loadPointerFieldValue = true)
        if(basePtr != "P8ZP_SCRATCH_PTR") {
            // deref returned the original zp pointer variable; copy it so we don't mutate it
            asmgen.out("""
                lda  $basePtr
                sta  P8ZP_SCRATCH_PTR
                lda  $basePtr+1
                sta  P8ZP_SCRATCH_PTR+1""")
        }
        asmgen.out("""
            clc
            lda  P8ZP_SCRATCH_PTR
            adc  P8ZP_SCRATCH_W2
            sta  P8ZP_SCRATCH_PTR
            lda  P8ZP_SCRATCH_PTR+1
            adc  P8ZP_SCRATCH_W2+1
            sta  P8ZP_SCRATCH_PTR+1""")
        return "P8ZP_SCRATCH_PTR"
    }

    internal fun assignPointerDerefExpression(target: AsmAssignTarget, value: PtPointerDeref) {
        val directAddr = directStructInstanceFieldAddress(value)
        if (directAddr != null) {
            // optimal: absolute addressing, no zp pointer setup
            when {
                value.type.isByteOrBool -> {
                    asmgen.out("  lda  $directAddr")
                    asmgen.assignRegister(RegisterOrPair.A, target)
                }
                value.type.isWord || value.type.isPointer -> {
                    if (target.register == RegisterOrPair.AX) {
                        asmgen.out("  lda  $directAddr |  ldx  $directAddr+1")
                        asmgen.assignRegister(RegisterOrPair.AX, target)
                    } else if (target.register == RegisterOrPair.AY) {
                        asmgen.out("  lda  $directAddr |  ldy  $directAddr+1")
                        asmgen.assignRegister(RegisterOrPair.AY, target)
                    } else if (target.register == RegisterOrPair.XY) {
                        asmgen.out("  ldx  $directAddr |  ldy  $directAddr+1")
                        asmgen.assignRegister(RegisterOrPair.XY, target)
                    } else {
                        asmgen.out("  lda  $directAddr |  ldy  $directAddr+1")
                        asmgen.assignRegister(RegisterOrPair.AY, target)
                    }
                }
                value.type.isFloat -> {
                    asmgen.out("  lda  #<$directAddr |  ldy  #>$directAddr |  jsr  floats.MOVFM")
                    asmgen.assignRegister(RegisterOrPair.FAC1, target)
                    return
                }
                else -> { /* fall through to generic path below */ }
            }
            if (value.type.isByteOrBool || value.type.isWord || value.type.isPointer || value.type.isFloat) return
        }
        val (zpPtrVar, offset) = deref(value)
        if(value.type.isByteOrBool) {
            asmgen.loadIndirectByte(zpPtrVar, offset)
            asmgen.assignRegister(RegisterOrPair.A, target)
        }
        else if(value.type.isWord || value.type.isPointer) {
            if(target.register in arrayOf(RegisterOrPair.AX, RegisterOrPair.AY, RegisterOrPair.XY)) {
                asmgen.loadIndirectWordIntoRegisters(zpPtrVar, offset, target.register!!)
            } else {
                asmgen.loadIndirectWordAY(zpPtrVar, offset)
                asmgen.assignRegister(RegisterOrPair.AY, target)
            }
        }
        else if(value.type.isFloat) {
            asmgen.loadIndirectFloat(zpPtrVar, offset)
            asmgen.assignRegister(RegisterOrPair.FAC1, target)
        }
        else if(value.type.isLong) {
            when(target.kind) {
                TargetStorageKind.VARIABLE -> {
                    asmgen.out("""
                        ldy  #$offset
                        lda  ($zpPtrVar),y
                        sta  ${target.asmVarname}
                        iny
                        lda  ($zpPtrVar),y
                        sta  ${target.asmVarname}+1
                        iny
                        lda  ($zpPtrVar),y
                        sta  ${target.asmVarname}+2
                        iny
                        lda  ($zpPtrVar),y
                        sta  ${target.asmVarname}+3""")
                }
                TargetStorageKind.REGISTER -> {
                    require(target.register!! in CombinedLongRegisters)
                    asmgen.loadIndirectLongIntoCombinedLongRegister(zpPtrVar, offset, target.register)
                }
                TargetStorageKind.POINTER -> {
                    asmgen.loadIndirectLongIntoCombinedLongRegister(zpPtrVar, offset, RegisterOrPair.R14R15)
                    asmgen.assignRegister(RegisterOrPair.R14R15, target)
                }
                TargetStorageKind.ARRAY -> {
                    asmgen.loadIndirectLongIntoCombinedLongRegister(zpPtrVar, offset, RegisterOrPair.R14R15)
                    asmgen.assignRegister(RegisterOrPair.R14R15, target)
                }
                else -> {
                    asmgen.loadIndirectLongIntoCombinedLongRegister(zpPtrVar, offset, RegisterOrPair.R14R15)
                    asmgen.assignRegister(RegisterOrPair.R14R15, target)
                }
            }
        }
        else
            throw AssemblyError("weird dt ${value.type} in pointer deref assignment ${target.position}")
    }

    internal fun inplaceModification(target: PtrTarget, operator: String, value: AsmAssignSource) {
        when (operator) {
            "+" -> {
                if(target.dt.isByte && (value.number?.number==1.0 || value.number?.number==2.0)) {
                    val amount = value.number.number.toInt()
                    inplaceByteInc(target, amount)
                } else {
                    if (target.dt.isByte) inplaceByteAdd(target, value)
                    else if (target.dt.isWord || target.dt.isPointer) inplaceWordAdd(target, value)
                    else if (target.dt.isFloat) inplaceFloatAddOrMul(target, "FADD", value)
                    else if (target.dt.isLong) inplaceLongAdd(target, value)
                    else throw AssemblyError("weird dt ${target.dt} ${target.position}")
                }
            }
            "-" -> {
                if(target.dt.isByte && (value.number?.number==1.0 || value.number?.number==2.0)) {
                    val amount = value.number.number.toInt()
                    inplaceByteDec(target, amount)
                } else {
                    if (target.dt.isByte) inplaceByteSub(target, value)
                    else if (target.dt.isWord || target.dt.isPointer) inplaceWordSub(target, value)
                    else if (target.dt.isFloat) inplaceFloatSubOrDiv(target, "FSUB", value)
                    else if (target.dt.isLong) inplaceLongSub(target, value)
                    else throw AssemblyError("weird dt ${target.position}")
                }
            }
            "*" -> {
                when {
                    target.dt.isByte -> TODO("inplaceByteMul(target, value)  ${target.position}")
                    target.dt.isWord -> inplaceWordMul(target, value)
                    target.dt.isFloat -> inplaceFloatAddOrMul(target, "FMULT", value)
                    target.dt.isLong -> TODO("inplace long mul ${target.position}")
                    else -> throw AssemblyError("weird dt ${target.position}")
                }
            }
            "/" -> {
                when {
                    target.dt.isByte -> TODO("inplaceByteDiv(target, value)  ${target.position}")
                    target.dt.isWord -> inplaceWordDiv(target, value)
                    target.dt.isFloat -> inplaceFloatSubOrDiv(target, "FDIV", value)
                    target.dt.isLong -> TODO("inplace long div ${target.position}")
                    else -> throw AssemblyError("weird dt ${target.position}")
                }
            }
            "%" -> {
                when {
                    target.dt.isByte -> TODO("inplace byte pointer mod should have been handled via MEMORY target type  ${target.position}")
                    target.dt.isWord -> inplaceWordMod(target, value)
                    //target.dt.isFloat -> TODO("inplace float pointer mod  ${target.position}")
                    //target.dt.isLong -> TODO("inplace long pointer mod  ${target.position}")
                    else -> throw AssemblyError("weird dt ${target.position}")
                }
            }
            "<<" -> {
                when {
                    target.dt.isByte -> inplaceByteShiftLeft(target, value)
                    target.dt.isWord -> inplaceWordShiftLeft(target, value)
                    target.dt.isLong -> inplaceLongShiftLeft(target, value)
                    else -> throw AssemblyError("weird dt ${target.position}")
                }
            }
            ">>" -> {
                when {
                    target.dt.isByte -> inplaceByteShiftRight(target, value)
                    target.dt.isWord -> inplaceWordShiftRight(target, value)
                    target.dt.isLong -> inplaceLongShiftRight(target, value)
                    else -> throw AssemblyError("weird dt ${target.position}")
                }
            }
            "&", "and" -> {
                // byte targets are handled as direct memory access, not a pointer operation anymore however boolean targets are still to be handled here
                when {
                    target.dt.isByteOrBool -> inplaceByteAnd(target, value)
                    target.dt.isWord -> inplaceWordAnd(target, value)
                    target.dt.isLong -> inplaceLongAnd(target, value)
                    else -> throw AssemblyError("weird dt ${target.dt} ${target.position}")
                }
            }
            "|", "or" -> {
                // byte targets are handled as direct memory access, not a pointer operation anymore however boolean targets are still to be handled here
                when {
                    target.dt.isByteOrBool -> inplaceByteOr(target, value)
                    target.dt.isWord -> inplaceWordOr(target, value)
                    target.dt.isLong -> inplaceLongOr(target, value)
                    else -> throw AssemblyError("weird dt ${target.dt} ${target.position}")
                }
            }
            "^", "xor" -> {
                // byte targets are handled as direct memory access, not a pointer operation anymore however boolean targets are still to be handled here
                when {
                    target.dt.isByteOrBool -> inplaceByteXor(target, value)
                    target.dt.isWord -> inplaceWordXor(target, value)
                    target.dt.isLong -> inplaceLongXor(target, value)
                    else -> throw AssemblyError("weird dt ${target.dt} ${target.position}")
                }
            }
            else -> throw AssemblyError("invalid operator for in-place modification $operator")
        }
    }

    internal fun assignByte(target: IndexedPtrTarget, byte: Int) {
        val ptr = indexedEffectiveAddress(target)
        asmgen.storeIndirectByte(byte, ptr, 0u)
    }

    internal fun assignWord(target: IndexedPtrTarget, word: Int) {
        val ptr = indexedEffectiveAddress(target)
        asmgen.storeIndirectWord(word, ptr, 0u)
    }

    internal fun assignLong(target: IndexedPtrTarget, long: Int) {
        val ptr = indexedEffectiveAddress(target)
        val hex = long.toLongHex()
        asmgen.out("""
            ldy  #0
            lda  #$${hex.substring(6,8)}
            sta  ($ptr),y
            iny
            lda  #$${hex.substring(4,6)}
            sta  ($ptr),y
            iny
            lda  #$${hex.substring(2,4)}
            sta  ($ptr),y
            iny
            lda  #$${hex.take(2)}
            sta  ($ptr),y""")
    }

    internal fun assignFloat(target: IndexedPtrTarget, float: Double) {
        val ptr = indexedEffectiveAddress(target)
        asmgen.storeIndirectFloat(float, ptr, 0u)
    }

    internal fun assignFAC1(target: IndexedPtrTarget) {
        val ptr = indexedEffectiveAddress(target)
        asmgen.storeIndirectFloatFP1(ptr, 0u)
    }

    internal fun assignFloatAY(target: IndexedPtrTarget) {
        // A/Y contains a pointer to the source float. Save it, compute destination address,
        // restore source pointer into W1, load destination pointer into A/Y, and copy.
        if(asmgen.isTargetCpu(CpuType.CPU65C02))
            asmgen.out("  pha |  phy")
        else
            asmgen.out("  pha |  tya |  pha")
        val ptr = indexedEffectiveAddress(target)
        if(asmgen.isTargetCpu(CpuType.CPU65C02)) {
            asmgen.out("""
                ply
                pla
                sta  P8ZP_SCRATCH_W1
                sty  P8ZP_SCRATCH_W1+1
                lda  $ptr
                ldy  $ptr+1
                jsr  floats.copy_float""")
        } else {
            asmgen.out("""
                pla
                tay
                pla
                sta  P8ZP_SCRATCH_W1
                sty  P8ZP_SCRATCH_W1+1
                lda  $ptr
                ldy  $ptr+1
                jsr  floats.copy_float""")
        }
    }

    internal fun assignFloatVar(target: IndexedPtrTarget, varName: String) {
        val ptr = indexedEffectiveAddress(target)
        asmgen.storeIndirectFloatVar(varName, ptr, 0u)
    }

    internal fun assignByteReg(target: IndexedPtrTarget, register: CpuRegister) {
        // save register on the stack so indexedEffectiveAddress can freely use scratch regs
        asmgen.saveRegisterStack(register, false)
        val ptr = indexedEffectiveAddress(target)
        asmgen.restoreRegisterStack(register, false)
        asmgen.storeIndirectByteReg(register, ptr, 0u, false, false)
    }

    internal fun assignWordReg(target: IndexedPtrTarget, regs: RegisterOrPair) {
        // save word reg on the stack so indexedEffectiveAddress can freely use scratch regs
        saveOnStack(regs)
        val ptr = indexedEffectiveAddress(target)
        restoreFromStack(regs)
        asmgen.storeIndirectWordReg(regs, ptr, 0u)
    }

    internal fun assignByteVar(target: IndexedPtrTarget, varName: String, extendToWord: Boolean, signed: Boolean) {
        val ptr = indexedEffectiveAddress(target)
        if(extendToWord) {
            // need to store byte var extended to word
            asmgen.out("  lda  $varName")
            if(signed) asmgen.signExtendAXlsb(BaseDataType.BYTE) else asmgen.signExtendAXlsb(BaseDataType.UBYTE)
            asmgen.storeIndirectWordReg(RegisterOrPair.AX, ptr, 0u)
        } else {
            asmgen.storeIndirectByteVar(varName, ptr, 0u)
        }
    }

    internal fun assignWordVar(target: IndexedPtrTarget, varName: String) {
        val ptr = indexedEffectiveAddress(target)
        asmgen.storeIndirectWordVar(varName, DataType.UWORD, ptr, 0u)
    }

    internal fun assignLongVar(target: IndexedPtrTarget, varName: String) {
        val ptr = indexedEffectiveAddress(target)
        asmgen.out("""
            ldy  #0
            lda  $varName
            sta  ($ptr),y
            iny
            lda  $varName+1
            sta  ($ptr),y
            iny
            lda  $varName+2
            sta  ($ptr),y
            iny
            lda  $varName+3
            sta  ($ptr),y""")
    }

    internal fun assignLongReg(target: IndexedPtrTarget, regs: RegisterOrPair) {
        // generic fallback for long array via pointer
        val startreg = regs.startregname()
        // save source long on the stack in case index expression evaluation uses the same registers
        asmgen.out("""
            lda  cx16.$startreg
            pha
            lda  cx16.$startreg+1
            pha
            lda  cx16.$startreg+2
            pha
            lda  cx16.$startreg+3
            pha""")
        val ptr = indexedEffectiveAddress(target)
        asmgen.out("""
            pla
            sta  cx16.$startreg+3
            pla
            sta  cx16.$startreg+2
            pla
            sta  cx16.$startreg+1
            pla
            sta  cx16.$startreg
            ldy  #0
            lda  cx16.$startreg
            sta  ($ptr),y
            iny
            lda  cx16.$startreg+1
            sta  ($ptr),y
            iny
            lda  cx16.$startreg+2
            sta  ($ptr),y
            iny
            lda  cx16.$startreg+3
            sta  ($ptr),y""")
    }

    internal fun assignLongVar(pointer: PtPointerDeref, varName: String) {
        val (ptrVar, offset) = deref(pointer)
        asmgen.out("""
            ldy  #$offset
            lda  $varName
            sta  ($ptrVar),y
            iny
            lda  $varName+1
            sta  ($ptrVar),y
            iny
            lda  $varName+2
            sta  ($ptrVar),y
            iny
            lda  $varName+3
            sta  ($ptrVar),y""")
    }

    internal fun assignLong(pointer: PtPointerDeref, long: Int) {
        val (ptrVar, offset) = deref(pointer)
        val hex = long.toLongHex()
        asmgen.out("""
            ldy  #$offset
            lda  #$${hex.substring(6,8)}
            sta  ($ptrVar),y
            iny
            lda  #$${hex.substring(4, 6)}
            sta  ($ptrVar),y
            iny
            lda  #$${hex.substring(2, 4)}
            sta  ($ptrVar),y
            iny
            lda  #$${hex.take(2)}
            sta  ($ptrVar),y""")
    }

    internal fun inplacemodificationBytePointerWithValue(pointervar: PtIdentifier, operator: String, value: PtExpression, signed: Boolean) {
        asmgen.assignExpressionToVariable(value, "P8ZP_SCRATCH_B1", DataType.UBYTE)
        inplacemodificationBytePointerWithVariable(pointervar, operator, "P8ZP_SCRATCH_B1", signed)
    }

    internal fun inplacemodificationBytePointerWithVariable(pointervar: PtIdentifier, operator: String, otherName: String, signed: Boolean) {
        val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)

        when (operator) {
            "+" -> asmgen.out("  clc |  adc  $otherName")
            "-" -> asmgen.out("  sec |  sbc  $otherName")
            "*" -> asmgen.out("  ldy  $otherName |  jsr  prog8_math.multiply_bytes")
            "/" -> {
                if(signed)
                    asmgen.out("  ldy  $otherName |  jsr  prog8_math.divmod_b_asm |  tya")
                else
                    asmgen.out("  ldy  $otherName |  jsr  prog8_math.divmod_ub_asm |  tya")
            }
            "%" -> {
                if(signed)
                    asmgen.out("  ldy  $otherName |  jsr  prog8_math.divmod_b_asm |  lda  prog8_math.divmod_b_asm._remainder")
                else
                    asmgen.out("  ldy  $otherName |  jsr  prog8_math.remainder_ub_asm")
            }
            "<<" -> {
                asmgen.out("""
                        ldy  $otherName
                        beq  + 
-                       asl  a
                        dey
                        bne  -
+""")
            }
            ">>" -> {
                asmgen.out("""
                        ldy  $otherName
                        beq  + 
-                       lsr  a
                        dey
                        bne  -
+""")
            }
            "&" -> asmgen.out(" and  $otherName")
            "|" -> asmgen.out(" ora  $otherName")
            "^" -> asmgen.out(" eor  $otherName")
            "==" -> {
                asmgen.out("""
                    cmp  $otherName
                    beq  +
                    lda  #0
                    beq  ++
+                   lda  #1
+""")
            }
            "!=" -> {
                asmgen.out("""
                    cmp  $otherName
                    bne  +
                    lda  #0
                    beq  ++
+                   lda  #1
+""")
            }
            // pretty uncommon, who's going to assign a comparison boolean expression to a pointer?
            "<", "<=", ">", ">=" -> TODO("byte-var-to-pointer comparisons ${pointervar.position}")
            else -> throw AssemblyError("invalid operator for in-place modification $operator")
        }
        asmgen.storeAIntoZpPointerVar(sourceName, false)
    }

    internal fun inplacemodificationBytePointerWithLiteralval(pointervar: PtIdentifier, operator: String, value: Int, signed: Boolean) {
        // note: this contains special optimized cases because we know the exact value. Don't replace this with another routine.
        when (operator) {
            "+" -> {
                if(value==1) {
                    if(asmgen.options.romable) {
                        val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)
                        if(asmgen.isTargetCpu(CpuType.CPU65C02))
                            asmgen.out("  inc  a")
                        else
                            asmgen.out("  clc |  adc  #1")
                        asmgen.storeAIntoZpPointerVar(sourceName, false)
                    } else {
                        asmgen.assignExpressionToRegister(pointervar, RegisterOrPair.AY)
                        asmgen.out("  sta  (+) + 1 |  sty  (+) + 2")
                        asmgen.out($$"+\tinc  $ffff\t; modified")
                    }
                } else {
                    val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)
                    asmgen.out("  clc |  adc  #$value")
                    asmgen.storeAIntoZpPointerVar(sourceName, false)
                }
            }
            "-" -> {
                if(value==1) {
                    if(asmgen.options.romable) {
                        val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)
                        if(asmgen.isTargetCpu(CpuType.CPU65C02))
                            asmgen.out("  dec  a")
                        else
                            asmgen.out("  sec |  sbc  #1")
                        asmgen.storeAIntoZpPointerVar(sourceName, false)
                    } else {
                        asmgen.assignExpressionToRegister(pointervar, RegisterOrPair.AY)
                        asmgen.out("  sta  (+) + 1 |  sty  (+) + 2")
                        asmgen.out($$"+\tdec  $ffff\t; modified")
                    }
                } else {
                    val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)
                    asmgen.out("  sec |  sbc  #$value")
                    asmgen.storeAIntoZpPointerVar(sourceName, false)
                }
            }
            "*" -> {
                val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)
                if(value in asmgen.optimizedByteMultiplications)
                    asmgen.out("  jsr  prog8_math.mul_byte_${value}")
                else
                    asmgen.out("  ldy  #$value |  jsr  prog8_math.multiply_bytes")
                asmgen.storeAIntoZpPointerVar(sourceName, false)
            }
            "/" -> {
                val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)
                if(value==0)
                    throw AssemblyError("division by zero")
                if(signed)
                    asmgen.out("  ldy  #$value |  jsr  prog8_math.divmod_b_asm |  tya")
                else
                    asmgen.out("  ldy  #$value |  jsr  prog8_math.divmod_ub_asm |  tya")
                asmgen.storeAIntoZpPointerVar(sourceName, false)
            }
            "%" -> {
                val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)
                if(value==0)
                    throw AssemblyError("division by zero")
                if(signed)
                    asmgen.out("  ldy  #$value |  jsr  prog8_math.divmod_b_asm |  lda  prog8_math.divmod_b_asm._remainder")
                else
                    asmgen.out("  ldy  #$value |  jsr  prog8_math.remainder_ub_asm")
                asmgen.storeAIntoZpPointerVar(sourceName, false)
            }
            "<<" -> {
                if (value > 0) {
                    val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)
                    repeat(value) { asmgen.out("  asl  a") }
                    asmgen.storeAIntoZpPointerVar(sourceName, false)
                }
            }
            ">>" -> {
                if (value > 0) {
                    val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)
                    repeat(value) { asmgen.out("  lsr  a") }
                    asmgen.storeAIntoZpPointerVar(sourceName, false)
                }
            }
            "&" -> {
                val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)
                asmgen.out("  and  #$value")
                asmgen.storeAIntoZpPointerVar(sourceName, false)
            }
            "|"-> {
                val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)
                asmgen.out("  ora  #$value")
                asmgen.storeAIntoZpPointerVar(sourceName, false)
            }
            "^" -> {
                val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)
                asmgen.out("  eor  #$value")
                asmgen.storeAIntoZpPointerVar(sourceName, false)
            }
            "==" -> {
                val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)
                asmgen.out("""
                    cmp  #$value
                    beq  +
                    lda  #0
                    beq  ++
+                   lda  #1
+""")
                asmgen.storeAIntoZpPointerVar(sourceName, false)
            }
            "!=" -> {
                val sourceName = asmgen.loadByteFromPointerIntoA(pointervar)
                asmgen.out("""
                    cmp  #$value
                    bne  +
                    lda  #0
                    beq  ++
+                   lda  #1
+""")
                asmgen.storeAIntoZpPointerVar(sourceName, false)
            }
            // pretty uncommon, who's going to assign a comparison boolean expression to a pointer?:
            "<", "<=", ">", ">=" -> TODO("byte-litval-to-pointer comparisons ${pointervar.position}")
            else -> throw AssemblyError("invalid operator for in-place modification $operator")
        }
    }

    internal fun readByteByAddressOfDereference(addressOfDereference: PtAddressOf, constOffset: Int): Boolean {
        require(addressOfDereference.dereference!=null)
        val (zpPtrVar, offset) = deref(addressOfDereference.dereference!!)
        val finalOffset = offset.toInt()+constOffset
        if(finalOffset<=255) {
            asmgen.loadIndirectByte(zpPtrVar, finalOffset.toUByte())
            return true
        }

        TODO("read &dereference with word offset $finalOffset ${addressOfDereference.position}")
    }


    internal fun operatorDereference(binExpr: PtBinaryExpression): Triple<String, UByte, DataType> {
        // the only case we support here is:   a.b.c[i] . value
        // returns the ZP var to use as a pointer, and a Y register offset (which can be zero), and finally the datatype of the field
        val left = binExpr.left as? PtArrayIndexer
        val right = binExpr.right as? PtIdentifier
        require(binExpr.operator=="." && left!=null && right!=null) {"invalid dereference expression ${binExpr.position}"}

        val field: Pair<DataType, Int>
        var extraFieldOffset = 0

        if(left.type.isStructInstance) {

            // indexing on a pointer directly
            // fetch pointer address, determine struct and field, add index * structsize
            if(left.variable!=null) {
                asmgen.assignExpressionToRegister(left.variable!!, RegisterOrPair.AY)
            } else if(left.pointerderef!=null) {
                TODO("get pointer from deref $left  ${left.position}")
            } else {
                throw AssemblyError("weird arrayindexer $left")
            }
            val struct = left.type.subType!! as StStruct
            val constindex = left.index as? PtNumber
            if(constindex!=null) {
                extraFieldOffset = struct.size.toInt() * constindex.number.toInt()
            } else {
                addUnsignedByteOrWordToAY(left.index, struct.size.toInt())
            }
            field = struct.getField(right.name, asmgen.program.memsizer)

        } else {
            // indexing on an array with pointers
            // fetch the pointer from the array, determine the struct & field
            asmgen.assignExpressionToRegister(left, RegisterOrPair.AY)
            val struct = left.type.dereference().subType as StStruct
            field = struct.getField(right.name, asmgen.program.memsizer)
        }

        val offset = extraFieldOffset + field.second
        // TODO avoid always using a zp scratch reg below if the only thing we dereferenced above is a pointer variable that is already in zeropage itself
        if(offset>=256) {
            // add field offset to pointer if it doesn't fit in the index register
            asmgen.out("""
                clc
                adc  #<$offset
                sta  P8ZP_SCRATCH_PTR
                tya
                adc  #>$offset
                sta  P8ZP_SCRATCH_PTR+1""")
            return Triple("P8ZP_SCRATCH_PTR", 0u, field.first)
        } else {
            asmgen.out("  sta  P8ZP_SCRATCH_PTR |  sty  P8ZP_SCRATCH_PTR+1")
            return Triple("P8ZP_SCRATCH_PTR", offset.toUByte(), field.first)
        }
    }

    private fun addUnsignedByteOrWordToAY(value: PtExpression, scale: Int?) {

        fun complicatedFallback() {
            // slow fallback routine that can deal with any expression for value (const number and variable have been dealt with already)

            fun restoreAYandAddAsmVariable(varname: String, isByte: Boolean) {
                asmgen.restoreRegisterStack(CpuRegister.Y, false)       // msb
                asmgen.restoreRegisterStack(CpuRegister.A, false)       // lsb
                if(isByte) {
                    asmgen.out("""
                        clc
                        adc  $varname
                        bcc  +
                        iny
+""")
                } else {
                    asmgen.out("""
                        clc
                        adc  $varname
                        pha
                        tya
                        adc  $varname+1
                        tay
                        pla""")
                }
            }

            if (scale == null || scale == 1) {
                asmgen.saveRegisterStack(CpuRegister.A, false)
                asmgen.saveRegisterStack(CpuRegister.Y, false)
                if(value.type.isUnsignedWord) {
                    asmgen.assignExpressionToVariable(value, "P8ZP_SCRATCH_PTR", DataType.UWORD)
                    restoreAYandAddAsmVariable("P8ZP_SCRATCH_PTR", false)
                } else {
                    asmgen.assignExpressionToVariable(value, "P8ZP_SCRATCH_REG", DataType.UBYTE)
                    restoreAYandAddAsmVariable("P8ZP_SCRATCH_REG", true)
                }
            } else {
                // P8ZP_SCRATCH_PTR = value * scale
                when (value) {
                    is PtBinaryExpression if value.operator == "+" && value.right is PtNumber -> {
                        // (x + y) * scale == (x * scale) + (y * scale)
                        addUnsignedByteOrWordToAY(value.left, scale)
                        addUnsignedByteOrWordToAY(value.right, scale)
                    }

                    is PtIdentifier -> {
                        // no need to save AY on the stack in this case we can slightly optimize it by storing them in a temp variable instead
                        asmgen.out("  sta  P8ZP_SCRATCH_PTR |  sty  P8ZP_SCRATCH_PTR+1")
                        val mult = PtBinaryExpression("*", DataType.UWORD, value.position)
                        mult.parent = value.parent
                        mult.add(value)
                        mult.add(PtNumber(BaseDataType.UWORD, scale.toDouble(), value.position))
                        val multSrc = AsmAssignSource.fromAstSource(mult, asmgen.program, asmgen)
                        val target = AsmAssignTarget(
                            TargetStorageKind.REGISTER,
                            asmgen,
                            DataType.UWORD,
                            value.definingISub(),
                            value.position,
                            register = RegisterOrPair.AY
                        )
                        val assign = AsmAssignment(multSrc, listOf(target), asmgen.program.memsizer, value.position)
                        asmgen.translateNormalAssignment(assign, value.definingISub())
                        asmgen.out(
                            """
                                    clc
                                    adc  P8ZP_SCRATCH_PTR
                                    pha
                                    tya
                                    adc  P8ZP_SCRATCH_PTR+1
                                    tay
                                    pla"""
                        )
                    }

                    else -> {
                        asmgen.saveRegisterStack(CpuRegister.A, false)
                        asmgen.saveRegisterStack(CpuRegister.Y, false)
                        val mult = PtBinaryExpression("*", DataType.UWORD, value.position)
                        mult.parent = value.parent
                        mult.add(value)
                        mult.add(PtNumber(BaseDataType.UWORD, scale.toDouble(), value.position))
                        val multSrc = AsmAssignSource.fromAstSource(mult, asmgen.program, asmgen)
                        val target = AsmAssignTarget(
                            TargetStorageKind.VARIABLE,
                            asmgen,
                            DataType.UWORD,
                            value.definingISub(),
                            value.position,
                            variableAsmName = "P8ZP_SCRATCH_PTR"
                        )
                        val assign = AsmAssignment(multSrc, listOf(target), asmgen.program.memsizer, value.position)
                        asmgen.translateNormalAssignment(assign, value.definingISub())
                        restoreAYandAddAsmVariable("P8ZP_SCRATCH_PTR", false)
                    }
                }
            }
        }

        when(value) {
            is PtNumber -> {
                val num = if(scale!=null) value.number.toInt() * scale else value.number.toInt()
                require(num>=0)
                if(num<1)
                    return
                else if (num<256) {
                    asmgen.out("""
                        clc
                        adc  #$num
                        bcc  +
                        iny
+""")
                } else {
                    asmgen.out("""
                        clc
                        adc  #<$num
                        pha
                        tya
                        adc  #>$num
                        tay
                        pla""")
                }
            }
            is PtIdentifier -> {
                val varname = asmgen.asmVariableName(value)
                if(scale==null || scale==1) {
                    if(value.type.isUnsignedWord)
                        asmgen.out("""
                            clc
                            adc  $varname
                            pha
                            tya
                            adc  $varname+1
                            tay
                            pla""")
                    else if(value.type.isUnsignedByte) {
                        asmgen.out("""
                            clc
                            adc  $varname
                            bcc  +
                            iny
+""")
                    } else {
                        throw AssemblyError("weird index type ${value.type} ${value.position}")
                    }
                } else {
                    // AY += var * scale
                    complicatedFallback()
                }
            }
            else -> {
                // AY += var * scale
                complicatedFallback()
            }
        }
    }

    internal fun assignAddressOfIndexedPointer(target: AsmAssignTarget, arrayVarName: String, arrayDt: DataType, index: PtExpression) {
        // use pointer arithmetic to get the address of the array element
        val constIndex = index.asConstInteger()
        val eltSize = if(arrayDt.sub!=null)
            asmgen.program.memsizer.memorySize(arrayDt.sub!!)
        else
            arrayDt.subType!!.memsize(asmgen.program.memsizer)

        fun addArrayBaseAddressToOffsetInAY() {
            asmgen.out("""
                clc
                adc  $arrayVarName
                pha
                tya
                adc  $arrayVarName+1
                tay
                pla""")
        }

        if(constIndex!=null) {
            val offset = eltSize * constIndex
            if(offset>255) {
                asmgen.out(" lda  #<$offset |  ldy  #>$offset")
                addArrayBaseAddressToOffsetInAY()
            } else if(offset>0) {
                asmgen.out("""
                    lda  $arrayVarName
                    ldy  $arrayVarName+1
                    clc
                    adc  #$offset
                    bcc  +
                    iny
+""")
            }
        } else {
            asmgen.assignExpressionToRegister(index, RegisterOrPair.AY)
            if(eltSize>1) {
                when (eltSize) {
                    in powersOfTwoInt -> {
                        val shift = log2(eltSize.toDouble()).toInt()
                        asmgen.out("  sty  P8ZP_SCRATCH_REG")
                        repeat(shift) {
                            asmgen.out("  asl  a |  rol  P8ZP_SCRATCH_REG")
                        }
                        asmgen.out("  ldy  P8ZP_SCRATCH_REG")
                    }
                    in asmgen.optimizedWordMultiplications -> {
                        asmgen.out("  jsr  prog8_math.mul_word_${eltSize}")
                    }
                    else -> {
                        asmgen.out(
                            """
                                    sta  prog8_math.multiply_words.multiplier
                                    sty  prog8_math.multiply_words.multiplier+1
                                    lda  #<$eltSize
                                    ldy  #>$eltSize
                                    jsr  prog8_math.multiply_words"""
                        )
                    }
                }
            }
            addArrayBaseAddressToOffsetInAY()
        }
        asmgen.assignRegister(RegisterOrPair.AY, target)
    }

    private fun inplaceLongShiftRight(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)

        fun shift1signed() {
            asmgen.out("""
                ldy  #${offset}+3
                lda  ($zpPtrVar),y
                asl  a      ; save sign bit
                lda  ($zpPtrVar),y
                ror  a
                sta  ($zpPtrVar),y
                dey
                lda  ($zpPtrVar),y
                ror  a
                sta  ($zpPtrVar),y
                dey
                lda  ($zpPtrVar),y
                ror  a
                sta  ($zpPtrVar),y
                dey
                lda  ($zpPtrVar),y
                ror  a
                sta  ($zpPtrVar),y""")
        }

        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                if(number==1) {
                    shift1signed()
                } else if(number>1) {
                    asmgen.out("  ldx  #$number")
                    asmgen.out("-")
                    shift1signed()
                    asmgen.out("  dex |  bne  -")
                }
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isByte)
                val varname = value.asmVarname
                asmgen.out("  ldx  $varname")
                asmgen.out("-")
                shift1signed()
                asmgen.out("  dex |  bne  -")
            }
            SourceStorageKind.EXPRESSION -> {
                require(value.datatype.isByte)
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.X)
                asmgen.out("-")
                shift1signed()
                asmgen.out("  dex |  bne  -")
            }
            SourceStorageKind.REGISTER -> {
                require(value.datatype.isByte)
                val register = value.register!!
                asmgen.assignRegister(register, AsmAssignTarget(TargetStorageKind.REGISTER, asmgen, DataType.UBYTE, null, target.position, register = RegisterOrPair.X))
                asmgen.out("-")
                shift1signed()
                asmgen.out("  dex |  bne  -")
            }
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceWordShiftRight(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)

        if(target.dt.isSigned) {
            // signed word shift right
            fun shift1signed() {
                asmgen.out("""
                ldy  #${offset+1u}
                lda  ($zpPtrVar),y
                asl  a      ; save sign bit
                lda  ($zpPtrVar),y
                ror  a
                sta  ($zpPtrVar),y
                dey
                lda  ($zpPtrVar),y
                ror  a
                sta  ($zpPtrVar),y""")
            }

            when(value.kind) {
                SourceStorageKind.LITERALNUMBER -> {
                    val number = value.number!!.number.toInt()
                    if(number==1) {
                        shift1signed()
                    } else if(number>1) {
                        asmgen.out("  ldx  #$number")
                        asmgen.out("-")
                        shift1signed()
                        asmgen.out("  dex |  bne  -")
                    }
                }
                SourceStorageKind.VARIABLE -> {
                    require(value.datatype.isByte)
                    val varname = value.asmVarname
                    asmgen.out("  ldx  $varname")
                    asmgen.out("-")
                    shift1signed()
                    asmgen.out("  dex |  bne  -")
                }
                SourceStorageKind.EXPRESSION -> {
                    require(value.datatype.isByte)
                    asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.X)
                    asmgen.out("-")
                    shift1signed()
                    asmgen.out("  dex |  bne  -")
                }
                SourceStorageKind.REGISTER -> {
                    require(value.datatype.isByte)
                    val register = value.register!!
                    asmgen.assignRegister(register, AsmAssignTarget(TargetStorageKind.REGISTER, asmgen, DataType.UBYTE, null, target.position, register = RegisterOrPair.X))
                    asmgen.out("-")
                    shift1signed()
                    asmgen.out("  dex |  bne  -")
                }
                else -> throw AssemblyError("weird source value $value")
            }

        } else {
            // unsigned word shift right

            fun shift1unsigned() {
                asmgen.out("""
                ldy  #${offset+1u}
                lda  ($zpPtrVar),y
                lsr  a
                sta  ($zpPtrVar),y
                dey
                lda  ($zpPtrVar),y
                ror  a
                sta  ($zpPtrVar),y""")
            }

            when(value.kind) {
                SourceStorageKind.LITERALNUMBER -> {
                    val number = value.number!!.number.toInt()
                    if(number==1) {
                        shift1unsigned()
                    } else if(number>1) {
                        asmgen.out("  ldx  #$number")
                        asmgen.out("-")
                        shift1unsigned()
                        asmgen.out("  dex |  bne  -")
                    }
                }
                SourceStorageKind.VARIABLE -> {
                    require(value.datatype.isByte)
                    val varname = value.asmVarname
                    asmgen.out("  ldx  $varname")
                    asmgen.out("-")
                    shift1unsigned()
                    asmgen.out("  dex |  bne  -")
                }
                SourceStorageKind.EXPRESSION -> {
                    require(value.datatype.isByte)
                    asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.X)
                    asmgen.out("-")
                    shift1unsigned()
                    asmgen.out("  dex |  bne  -")
                }
                SourceStorageKind.REGISTER -> {
                    require(value.datatype.isByte)
                    val register = value.register!!
                    asmgen.assignRegister(register, AsmAssignTarget(TargetStorageKind.REGISTER, asmgen, DataType.UBYTE, null, target.position, register = RegisterOrPair.X))
                    asmgen.out("-")
                    shift1unsigned()
                    asmgen.out("  dex |  bne  -")
                }
                else -> throw AssemblyError("weird source value $value")
            }
        }
    }

    private fun inplaceByteShiftRight(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)

        if(target.dt.isSigned)
            TODO("signed byte shift right ${target.position} $value")

        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                if(number==1) {
                    asmgen.out("""
                        ldy  #$offset
                        lda  ($zpPtrVar),y
                        lsr  a
                        sta  ($zpPtrVar),y""")
                } else if(number>1) {
                    asmgen.out("""
                        ldx  #$number
                        ldy  #$offset
                        lda  ($zpPtrVar),y
-                       lsr  a
                        dex
                        bne -
                        sta  ($zpPtrVar),y""")
                }
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isByte)
                val varname = value.asmVarname
                asmgen.out("""
                    ldx  $varname
                    ldy  #$offset
                    lda  ($zpPtrVar),y
-                   lsr  a
                    dex
                    bne -
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                require(value.datatype.isByte)
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.X)
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
-                   lsr  a
                    dex
                    bne -
                    sta  ($zpPtrVar),y""")
        }
            SourceStorageKind.REGISTER -> {
                require(value.datatype.isByte)
                val register = value.register!!
                asmgen.assignRegister(register, AsmAssignTarget(TargetStorageKind.REGISTER, asmgen, DataType.UWORD, null, target.position, register = RegisterOrPair.X))
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
-                   lsr  a
                    dex
                    bne -
                    sta  ($zpPtrVar),y""")
            }
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceLongShiftLeft(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)

        fun shift1() {
            asmgen.out("""
                ldy  #$offset
                lda  ($zpPtrVar),y
                asl  a
                sta  ($zpPtrVar),y
                iny
                lda  ($zpPtrVar),y
                rol  a
                sta  ($zpPtrVar),y
                iny
                lda  ($zpPtrVar),y
                rol  a
                sta  ($zpPtrVar),y
                iny
                lda  ($zpPtrVar),y
                rol  a
                sta  ($zpPtrVar),y""")
        }

        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                if(number==1) {
                    shift1()
                } else if(number>1) {
                    asmgen.out("  ldx  #$number")
                    asmgen.out("-")
                    shift1()
                    asmgen.out("  dex |  bne  -")
                }
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isByte)
                val varname = value.asmVarname
                asmgen.out("  ldx  $varname")
                asmgen.out("-")
                shift1()
                asmgen.out("  dex |  bne  -")
            }
            SourceStorageKind.EXPRESSION -> {
                require(value.datatype.isByte)
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.X)
                asmgen.out("-")
                shift1()
                asmgen.out("  dex |  bne  -")
            }
            SourceStorageKind.REGISTER -> {
                require(value.datatype.isByte)
                val register = value.register!!
                asmgen.assignRegister(register, AsmAssignTarget(TargetStorageKind.REGISTER, asmgen, DataType.UBYTE, null, target.position, register = RegisterOrPair.X))
                asmgen.out("-")
                shift1()
                asmgen.out("  dex |  bne  -")
            }
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceWordShiftLeft(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)

        fun shift1() {
            asmgen.out("""
                ldy  #$offset
                lda  ($zpPtrVar),y
                asl  a
                sta  ($zpPtrVar),y
                iny
                lda  ($zpPtrVar),y
                rol  a
                sta  ($zpPtrVar),y""")
        }

        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                if(number==1) {
                    shift1()
                } else if(number>1) {
                    asmgen.out("  ldx  #$number")
                    asmgen.out("-")
                    shift1()
                    asmgen.out("  dex |  bne  -")
                }
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isByte)
                val varname = value.asmVarname
                asmgen.out("  ldx  $varname")
                asmgen.out("-")
                shift1()
                asmgen.out("  dex |  bne  -")
            }
            SourceStorageKind.EXPRESSION -> {
                require(value.datatype.isByte)
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.X)
                asmgen.out("-")
                shift1()
                asmgen.out("  dex |  bne  -")
            }
            SourceStorageKind.REGISTER -> {
                require(value.datatype.isByte)
                val register = value.register!!
                asmgen.assignRegister(register, AsmAssignTarget(TargetStorageKind.REGISTER, asmgen, DataType.UBYTE, null, target.position, register = RegisterOrPair.X))
                asmgen.out("-")
                shift1()
                asmgen.out("  dex |  bne  -")
            }
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceByteShiftLeft(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)

        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                if(number==1) {
                    asmgen.out("""
                        ldy  #$offset
                        lda  ($zpPtrVar),y
                        asl  a
                        sta  ($zpPtrVar),y""")
                } else if(number>1) {
                    asmgen.out("""
                        ldx  #$number
                        ldy  #$offset
                        lda  ($zpPtrVar),y
-                       asl  a
                        dex
                        bne -
                        sta  ($zpPtrVar),y""")
                }
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isByte)
                val varname = value.asmVarname
                asmgen.out("""
                    ldx  $varname
                    ldy  #$offset
                    lda  ($zpPtrVar),y
-                   asl  a
                    dex
                    bne -
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                require(value.datatype.isByte)
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.X)
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
-                   asl  a
                    dex
                    bne -
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.REGISTER -> {
                require(value.datatype.isByte)
                val register = value.register!!
                asmgen.assignRegister(register, AsmAssignTarget(TargetStorageKind.REGISTER, asmgen, DataType.UBYTE, null, target.position, register = RegisterOrPair.X))
                asmgen.out("-")
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
-                   asl  a
                    dex
                    bne -
                    sta  ($zpPtrVar),y""")
            }
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceLongAdd(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val hex = value.number!!.number.toLongHex()
                asmgen.out("""
                    ldy  #$offset
                    clc
                    lda  ($zpPtrVar),y
                    adc  #$${hex.substring(6, 8)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    adc  #$${hex.substring(4, 6)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    adc  #$${hex.substring(2, 4)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    adc  #$${hex.take(2)}
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                asmgen.out("""
                    ldy  #$offset
                    clc
                    lda  ($zpPtrVar),y
                    adc  ${value.asmVarname}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    adc  ${value.asmVarname}+1
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    adc  ${value.asmVarname}+2
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    adc  ${value.asmVarname}+3
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                // it's not an expression so no need to preserve R14-R15
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.R14R15, true)
                asmgen.out("""
                    ldy  #$offset
                    clc
                    lda  ($zpPtrVar),y
                    adc  cx16.r14
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    adc  cx16.r14+1
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    adc  cx16.r14+2
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    adc  cx16.r14+3
                    sta  ($zpPtrVar),y""")
            }
            else -> TODO("inplace long add with ${value.kind} ${target.position}")
        }
    }

    private fun inplaceLongSub(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val hex = value.number!!.number.toLongHex()
                asmgen.out("""
                    ldy  #$offset
                    sec
                    lda  ($zpPtrVar),y
                    sbc  #$${hex.substring(6, 8)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    sbc  #$${hex.substring(4, 6)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    sbc  #$${hex.substring(2, 4)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    sbc  #$${hex.take(2)}
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                asmgen.out("""
                    ldy  #$offset
                    sec
                    lda  ($zpPtrVar),y
                    sbc  ${value.asmVarname}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    sbc  ${value.asmVarname}+1
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    sbc  ${value.asmVarname}+2
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    sbc  ${value.asmVarname}+3
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                // it's not an expression so no need to preserve R14-R15
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.R14R15, true)
                asmgen.out("""
                    ldy  #$offset
                    sec
                    lda  ($zpPtrVar),y
                    sbc  cx16.r14
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    sbc  cx16.r14+1
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    sbc  cx16.r14+2
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    sbc  cx16.r14+3
                    sta  ($zpPtrVar),y""")
            }
            else -> TODO("inplace long sub with ${value.kind} ${target.position}")
        }
    }

    private fun inplaceWordAdd(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    clc
                    adc  #<$number
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    adc  #>$number
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isWord)
                val varname = value.asmVarname
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    clc
                    adc  $varname
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    adc  $varname+1
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                require(value.datatype.isWord)
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.AX)
                asmgen.out("""
                    ldy  #$offset
                    clc
                    adc  ($zpPtrVar),y
                    sta  ($zpPtrVar),y
                    iny
                    txa
                    adc  ($zpPtrVar),y
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.REGISTER -> {
                require(value.datatype.isWord)
                val register = value.register!!
                asmgen.assignRegister(register, AsmAssignTarget(TargetStorageKind.VARIABLE, asmgen, DataType.UWORD, null, target.position, variableAsmName = "P8ZP_SCRATCH_PTR"))
                require(register.isWord())
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    clc
                    adc  P8ZP_SCRATCH_PTR
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    adc  P8ZP_SCRATCH_PTR+1
                    sta  ($zpPtrVar),y""")
            }
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceFloatAddOrMul(target: PtrTarget, floatoperation: String, value: AsmAssignSource) {
        require(floatoperation=="FADD" || floatoperation=="FMULT")
        val (zpPtrVar, offset) = deref(target.pointer, addOffsetToPointer = true)
        require(offset==0.toUByte())
        asmgen.out("""
            lda  $zpPtrVar
            ldy  $zpPtrVar+1
            jsr  floats.MOVFM""")
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val floatConst = allocator.getFloatAsmConst(value.number!!.number)
                asmgen.out("""
                    lda  #<$floatConst
                    ldy  #>$floatConst
                    jsr  floats.$floatoperation
                    ldx  $zpPtrVar
                    ldy  $zpPtrVar+1
                    jsr  floats.MOVMF""")
            }
            SourceStorageKind.VARIABLE -> TODO("variable + * float  ${target.position}")
            SourceStorageKind.EXPRESSION -> TODO("expression + * float  ${target.position}")
            SourceStorageKind.REGISTER -> TODO("register + * float  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceWordSub(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    sec
                    sbc  #<$number
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    sbc  #>$number
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isWord)
                val varname = value.asmVarname
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    sec
                    sbc  $varname
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    sbc  $varname+1
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                require(value.datatype.isWord)
                asmgen.assignExpressionToVariable(value.expression!!, "P8ZP_SCRATCH_W1", DataType.UWORD)
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    sec
                    sbc  P8ZP_SCRATCH_W1
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y  
                    sbc  P8ZP_SCRATCH_W1+1
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.REGISTER -> TODO("register - word  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceWordMul(target: PtrTarget, value: AsmAssignSource) {

        val (zpPtrVar, offset) = deref(target.pointer, addOffsetToPointer = true)
        require(offset==0.toUByte())

        fun multiply() {
            // on entry here: number placed in routine argument variable
            asmgen.loadIndirectWordAY(zpPtrVar, 0u)
            asmgen.out("""
                jsr  prog8_math.multiply_words
                tax
                tya
                ldy  #1
                sta  ($zpPtrVar),y
                dey
                txa
                sta  ($zpPtrVar),y""")
        }

        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                if(number in powersOfTwoInt)
                    throw AssemblyError("multiply by power of two should have been a shift $value.position")
                asmgen.out("""
                    lda  #<$number
                    ldy  #>$number
                    sta  prog8_math.multiply_words.multiplier
                    sty  prog8_math.multiply_words.multiplier+1""")
                multiply()
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isWord)
                val varname = value.asmVarname
                asmgen.out("""
                    lda  $varname
                    ldy  $varname+1
                    sta  prog8_math.multiply_words.multiplier
                    sty  prog8_math.multiply_words.multiplier+1""")
                multiply()
            }
            SourceStorageKind.REGISTER -> {
                val register = value.register!!
                require(register.isWord())
                val multiplyArg = AsmAssignTarget(TargetStorageKind.VARIABLE, asmgen, DataType.UWORD, null, target.position, variableAsmName = " prog8_math.multiply_words.multiplier")
                asmgen.assignRegister(register, multiplyArg)
                multiply()
            }
            SourceStorageKind.EXPRESSION -> TODO("ptr * expr (word)  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceWordDiv(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer, addOffsetToPointer = true)
        require(offset==0.toUByte())

        fun divide(signed: Boolean) {
            // on entry here: number placed in P8ZP_SCRATCH_W1, divisor placed in AY
            if(signed) asmgen.out("  jsr  prog8_math.divmod_w_asm")
            else asmgen.out("  jsr  prog8_math.divmod_uw_asm")
            asmgen.out("""
                tax
                tya
                ldy  #1
                sta  ($zpPtrVar),y
                dey
                txa
                sta  ($zpPtrVar),y""")
        }

        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                if(number in powersOfTwoInt)
                    throw AssemblyError("divide by power of two should have been a shift $value.position")
                asmgen.loadIndirectWordAY(zpPtrVar, 0u)
                asmgen.out("""
                    sta  P8ZP_SCRATCH_W1
                    sty  P8ZP_SCRATCH_W1+1
                    lda  #<$number
                    ldy  #>$number""")
                divide(target.dt.isSigned)
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isWord)
                val varname = value.asmVarname
                asmgen.loadIndirectWordAY(zpPtrVar, 0u)
                asmgen.out("""
                    sta  P8ZP_SCRATCH_W1
                    sty  P8ZP_SCRATCH_W1+1
                    lda  $varname
                    ldy  $varname+1""")
                divide(target.dt.isSigned)
            }
            SourceStorageKind.REGISTER -> {
                val register = value.register!!
                require(register.isWord())
                val regname = asmgen.asmSymbolName(register)
                asmgen.loadIndirectWordAY(zpPtrVar, 0u)
                asmgen.out("""
                    sta  P8ZP_SCRATCH_W1
                    sty  P8ZP_SCRATCH_W1+1
                    lda  $regname
                    ldy  $regname+1""")
                divide(target.dt.isSigned)
            }
            SourceStorageKind.EXPRESSION -> {
                asmgen.loadIndirectWordAY(zpPtrVar, 0u)
                asmgen.out("  sta  P8ZP_SCRATCH_W1 |  sty  P8ZP_SCRATCH_W1+1")
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.AY)
                divide(target.dt.isSigned)
            }
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceWordMod(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer, addOffsetToPointer = true)
        require(offset==0.toUByte())

        fun modulus() {
            // on entry here: number placed in P8ZP_SCRATCH_W1, divisor placed in AY
            val divmodRoutine = if(target.dt.isSigned) "prog8_math.divmod_w_asm" else "prog8_math.divmod_uw_asm"
            asmgen.out("""
                jsr  $divmodRoutine
                lda  P8ZP_SCRATCH_W2
                ldy  #0
                sta  ($zpPtrVar),y
                iny
                lda  P8ZP_SCRATCH_W2+1
                sta  ($zpPtrVar),y""")
        }

        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                if(number in powersOfTwoInt)
                    throw AssemblyError("divide by power of two should have been a shift $value.position")
                asmgen.loadIndirectWordAY(zpPtrVar, 0u)
                asmgen.out("""
                    sta  P8ZP_SCRATCH_W1
                    sty  P8ZP_SCRATCH_W1+1
                    lda  #<$number
                    ldy  #>$number""")
                modulus()
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isWord)
                val varname = value.asmVarname
                asmgen.loadIndirectWordAY(zpPtrVar, 0u)
                asmgen.out("""
                    sta  P8ZP_SCRATCH_W1
                    sty  P8ZP_SCRATCH_W1+1
                    lda  $varname
                    ldy  $varname+1""")
                modulus()
            }
            SourceStorageKind.REGISTER -> {
                val register = value.register!!
                require(register.isWord())
                val regname = asmgen.asmSymbolName(register)
                asmgen.loadIndirectWordAY(zpPtrVar, 0u)
                asmgen.out("""
                    sta  P8ZP_SCRATCH_W1
                    sty  P8ZP_SCRATCH_W1+1
                    lda  $regname
                    ldy  $regname+1""")
                modulus()
            }
            SourceStorageKind.EXPRESSION -> {
                asmgen.loadIndirectWordAY(zpPtrVar, 0u)
                asmgen.out("  sta  P8ZP_SCRATCH_W1 |  sty  P8ZP_SCRATCH_W1+1")
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.AY)
                modulus()
            }
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceFloatSubOrDiv(target: PtrTarget, floatoperation: String, value: AsmAssignSource) {
        require(floatoperation=="FSUB" || floatoperation=="FDIV")
        val (zpPtrVar, offset) = deref(target.pointer, addOffsetToPointer = true)
        require(offset==0.toUByte())
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val floatConst = allocator.getFloatAsmConst(value.number!!.number)
                asmgen.out("""
                    lda  #<$floatConst
                    ldy  #>$floatConst
                    jsr  floats.MOVFM
                    lda  $zpPtrVar
                    ldy  $zpPtrVar+1
                    jsr  floats.$floatoperation
                    ldx  $zpPtrVar
                    ldy  $zpPtrVar+1
                    jsr  floats.MOVMF""")
            }
            SourceStorageKind.VARIABLE -> TODO("variable - / float  ${target.position}")
            SourceStorageKind.EXPRESSION -> TODO("expression - / float  ${target.position}")
            SourceStorageKind.REGISTER -> TODO("register - / float  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceByteInc(target: PtrTarget, amount: Int) {
        require(amount==1 || amount==2)
        val directAddr = directStructInstanceFieldAddress(target.pointer)
        if (directAddr != null) {
            repeat(amount) { asmgen.out("  inc  $directAddr") }
            return
        }
        val (zpPtrVar, offset) = deref(target.pointer)
        if(offset==0.toUByte() && asmgen.isTargetCpu(CpuType.CPU65C02)) {
            asmgen.out("  lda  ($zpPtrVar)")
            repeat(amount) {
                asmgen.out("  inc  a")
            }
            asmgen.out("  sta  ($zpPtrVar)")
        }
        else {
            asmgen.out("""
                ldy  #$offset
                lda  ($zpPtrVar),y
                clc
                adc  #$amount
                sta  ($zpPtrVar),y""")
        }
    }

    private fun inplaceByteDec(target: PtrTarget, amount: Int) {
        require(amount==1 || amount==2)
        val directAddr = directStructInstanceFieldAddress(target.pointer)
        if (directAddr != null) {
            repeat(amount) { asmgen.out("  dec  $directAddr") }
            return
        }
        val (zpPtrVar, offset) = deref(target.pointer)
        if(offset==0.toUByte() && asmgen.isTargetCpu(CpuType.CPU65C02)) {
            asmgen.out("  lda  ($zpPtrVar)")
            repeat(amount) {
                asmgen.out("  dec  a")
            }
            asmgen.out("  sta  ($zpPtrVar)")
        }
        else {
            asmgen.out("""
                ldy  #$offset
                lda  ($zpPtrVar),y
                sec
                sbc  #$amount
                sta  ($zpPtrVar),y""")
        }
    }

    private fun inplaceByteAdd(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                if(offset==0.toUByte() && asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("""
                        lda  ($zpPtrVar)
                        clc
                        adc  #$number
                        sta  ($zpPtrVar)""")
                else
                    asmgen.out("""
                        ldy  #$offset
                        lda  ($zpPtrVar),y
                        clc
                        adc  #$number
                        sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                val varname = value.asmVarname
                if(offset==0.toUByte() && asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("""
                        lda  ($zpPtrVar)
                        clc
                        adc $varname
                        sta  ($zpPtrVar)""")
                else
                    asmgen.out("""
                        ldy  #$offset
                        lda  ($zpPtrVar),y
                        clc
                        adc  $varname
                        sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.A)
                asmgen.out("""
                    ldy  #$offset
                    clc
                    adc  ($zpPtrVar),y
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.REGISTER -> TODO("register + byte  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceByteSub(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                if(offset==0.toUByte() && asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("""
                        lda  ($zpPtrVar)
                        sec
                        sbc  #$number
                        sta  ($zpPtrVar)""")
                else
                    asmgen.out("""
                        ldy  #$offset
                        lda  ($zpPtrVar),y
                        sec
                        sbc  #$number
                        sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                val varname = value.asmVarname
                if(offset==0.toUByte() && asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("""
                        lda  ($zpPtrVar)
                        sec
                        sbc $varname
                        sta  ($zpPtrVar)""")
                else
                    asmgen.out("""
                        ldy  #$offset
                        lda  ($zpPtrVar),y
                        sec
                        sbc  $varname
                        sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                asmgen.assignExpressionToVariable(value.expression!!, "P8ZP_SCRATCH_REG", DataType.UBYTE)
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    sec
                    sbc  P8ZP_SCRATCH_REG
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.REGISTER -> TODO("register - byte  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceByteXor(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                if(offset==0.toUByte() && asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("""
                        lda  ($zpPtrVar)
                        eor  #$number
                        sta  ($zpPtrVar)""")
                else
                    asmgen.out("""
                        ldy  #$offset
                        lda  ($zpPtrVar),y
                        eor  #$number
                        sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                val varname = value.asmVarname
                if(offset==0.toUByte() && asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("""
                        lda  ($zpPtrVar)
                        eor  $varname
                        sta  ($zpPtrVar)""")
                else
                    asmgen.out("""
                        ldy  #$offset
                        lda  ($zpPtrVar),y
                        eor  $varname
                        sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.A)
                asmgen.out("""
                    ldy  #$offset
                    eor  ($zpPtrVar),y
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.REGISTER -> TODO("register ^ byte  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceWordXor(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    eor  #<$number
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    eor  #>$number
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isWord)
                val varname = value.asmVarname
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    eor  $varname
                    sta  ($zpPtrVar),y
                    lda  ($zpPtrVar),y
                    eor  $varname+1
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                require(value.datatype.isWord)
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.AX)
                asmgen.out("""
                    ldy  #$offset
                    eor  ($zpPtrVar),y
                    sta  ($zpPtrVar),y
                    iny
                    txa
                    eor  ($zpPtrVar),y
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.REGISTER -> TODO("register ^ word  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceByteOr(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                if(offset==0.toUByte() && asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("""
                        lda  ($zpPtrVar)
                        ora  #$number
                        sta  ($zpPtrVar)""")
                else
                    asmgen.out("""
                        ldy  #$offset
                        lda  ($zpPtrVar),y
                        ora  #$number
                        sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                val varname = value.asmVarname
                if(offset==0.toUByte() && asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("""
                        lda  ($zpPtrVar)
                        ora  $varname
                        sta  ($zpPtrVar)""")
                else
                    asmgen.out("""
                        ldy  #$offset
                        lda  ($zpPtrVar),y
                        ora  $varname
                        sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.A)
                asmgen.out("""
                    ldy  #$offset
                    ora  ($zpPtrVar),y
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.REGISTER -> TODO("register | byte  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceWordOr(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    ora  #<$number
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    ora  #>$number
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isWord)
                val varname = value.asmVarname
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    ora  $varname
                    sta  ($zpPtrVar),y
                    lda  ($zpPtrVar),y
                    ora  $varname+1
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                require(value.datatype.isWord)
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.AX)
                asmgen.out("""
                    ldy  #$offset
                    ora  ($zpPtrVar),y
                    sta  ($zpPtrVar),y
                    iny
                    txa
                    ora  ($zpPtrVar),y
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.REGISTER -> TODO("register | word  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceByteAnd(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                if(offset==0.toUByte() && asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("""
                        lda  ($zpPtrVar)
                        and  #$number
                        sta  ($zpPtrVar)""")
                else
                    asmgen.out("""
                        ldy  #$offset
                        lda  ($zpPtrVar),y
                        and  #$number
                        sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                val varname = value.asmVarname
                if(offset==0.toUByte() && asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("""
                        lda  ($zpPtrVar)
                        and  $varname
                        sta  ($zpPtrVar)""")
                else
                    asmgen.out("""
                        ldy  #$offset
                        lda  ($zpPtrVar),y
                        and  $varname
                        sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.A)
                asmgen.out("""
                    ldy  #$offset
                    and  ($zpPtrVar),y
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.REGISTER -> TODO("register & byte  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceWordAnd(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toInt()
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    and  #<$number
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    and  #>$number
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isWord)
                val varname = value.asmVarname
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    and  $varname
                    sta  ($zpPtrVar),y
                    lda  ($zpPtrVar),y
                    and  $varname+1
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                require(value.datatype.isWord)
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.AX)
                asmgen.out("""
                    ldy  #$offset
                    and  ($zpPtrVar),y
                    sta  ($zpPtrVar),y
                    iny
                    txa
                    and  ($zpPtrVar),y
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.REGISTER -> TODO("register & word  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceLongAnd(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toLongHex()
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    and  #$${number.substring(6,8)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    and  #$${number.substring(4, 6)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    and  #$${number.substring(2, 4)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    and  #$${number.take(2)}
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isLong)
                val varname = value.asmVarname
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    and  $varname
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    and  $varname+1
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    and  $varname+2
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    and  $varname+3
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                require(value.datatype.isLong)
                // not an expression so no need to preserve R14/R15
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.R14R15, target.dt.isSigned)
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    and  cx16.r14
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    and  cx16.r14+1
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    and  cx16.r14+2
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    and  cx16.r14+3
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.REGISTER -> TODO("inplace long &= register  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceLongOr(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toLongHex()
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    ora  #$${number.substring(6,8)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    ora  #$${number.substring(4, 6)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    ora  #$${number.substring(2, 4)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    ora  #$${number.take(2)}
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isLong)
                val varname = value.asmVarname
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    ora  $varname
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    ora  $varname+1
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    ora  $varname+2
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    ora  $varname+3
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                require(value.datatype.isLong)
                // not an expression so no need to preserve R14/R15
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.R14R15, target.dt.isSigned)
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    ora  cx16.r14
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    ora  cx16.r14+1
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    ora  cx16.r14+2
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    ora  cx16.r14+3
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.REGISTER -> TODO("inplace long |= register  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    private fun inplaceLongXor(target: PtrTarget, value: AsmAssignSource) {
        val (zpPtrVar, offset) = deref(target.pointer)
        when(value.kind) {
            SourceStorageKind.LITERALNUMBER -> {
                val number = value.number!!.number.toLongHex()
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    eor  #$${number.substring(6,8)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    eor  #$${number.substring(4, 6)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    eor  #$${number.substring(2, 4)}
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    eor  #$${number.take(2)}
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.VARIABLE -> {
                require(value.datatype.isLong)
                val varname = value.asmVarname
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    eor  $varname
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    eor  $varname+1
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    eor  $varname+2
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    eor  $varname+3
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.EXPRESSION -> {
                require(value.datatype.isLong)
                // not an expression so no need to preserve R14/R15
                asmgen.assignExpressionToRegister(value.expression!!, RegisterOrPair.R14R15, target.dt.isSigned)
                asmgen.out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    eor  cx16.r14
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    eor  cx16.r14+1
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    eor  cx16.r14+2
                    sta  ($zpPtrVar),y
                    iny
                    lda  ($zpPtrVar),y
                    eor  cx16.r14+3
                    sta  ($zpPtrVar),y""")
            }
            SourceStorageKind.REGISTER -> TODO("inplace long ^= register  ${target.position}")
            else -> throw AssemblyError("weird source value $value")
        }
    }

    internal fun assignIndexedPointer(target: AsmAssignTarget, arrayVarName: String, arrayIndexer: PtArrayIndexer) {
        // Load value from array[index] and store to pointer target
        if(target.datatype.isLong) {
            // Get address of array[index] into AY, then 4-byte copy loop to target pointer
            val index = arrayIndexer.index
            asmgen.assignExpressionToRegister(index, RegisterOrPair.AY, false)
            asmgen.out("  sty  P8ZP_SCRATCH_REG")
            asmgen.out("  asl  a |  rol  P8ZP_SCRATCH_REG")  // *2
            asmgen.out("  asl  a |  rol  P8ZP_SCRATCH_REG")  // *4
            asmgen.out("  ldy  P8ZP_SCRATCH_REG")
            asmgen.out("""
                clc
                adc  $arrayVarName
                pha
                tya
                adc  $arrayVarName+1
                tay
                pla""")
            // Now AY = address of array[index], save to scratch pointer
            asmgen.out("  sta  P8ZP_SCRATCH_W1 |  sty  P8ZP_SCRATCH_W1+1")
            // Get target pointer address
            target.pointer?.let { ptr ->
                val (ptrVar, offset) = deref(ptr)
                // 4-byte copy loop from (P8ZP_SCRATCH_W1) to (ptrVar)+offset
                asmgen.out("""
                    ldx  #4
                    ldy  #$offset
-                   lda  (P8ZP_SCRATCH_W1),y
                    sta  ($ptrVar),y
                    iny
                    dex
                    bne  -""")
            } ?: throw AssemblyError("expected pointer target ${target.position}")
        } else {
            throw AssemblyError("unsupported type for indexed pointer assignment ${target.datatype} ${target.position}")
        }
    }

    private fun saveOnStack(regs: RegisterOrPair) {
        when(regs) {
            RegisterOrPair.AX -> {
                if(asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("  pha |  phx")
                else
                    asmgen.out("  pha |  txa |  pha")
            }
            RegisterOrPair.AY -> {
                if(asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("  pha |  phy")
                else
                    asmgen.out("  pha |  tya |  pha")
            }
            RegisterOrPair.XY -> {
                if(asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("  phx |  phy")
                else
                    asmgen.out("  txa |  pha |  tya |  pha")
            }
            in Cx16VirtualRegisters -> {
                val regname = asmgen.asmSymbolName(regs)
                asmgen.out("""
                    lda  $regname
                    pha
                    lda  $regname+1
                    pha""")
            }
            in CombinedLongRegisters -> {
                TODO("save on stack long register pair - do we really want to do this? please report this error")
            }
            else -> asmgen.saveRegisterStack(regs.asCpuRegister(), false)
        }
    }

    private fun restoreFromStack(regs: RegisterOrPair) {
        when(regs) {
            RegisterOrPair.AX -> {
                if(asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("  plx |  pla")
                else
                    asmgen.out("  pla |  tax |  pla")
            }
            RegisterOrPair.AY -> {
                if(asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("  ply |  pla")
                else
                    asmgen.out("  pla |  tay |  pla")
            }
            RegisterOrPair.XY -> {
                if(asmgen.isTargetCpu(CpuType.CPU65C02))
                    asmgen.out("  ply |  plx")
                else
                    asmgen.out("  pla |  tay |  pla |  tax")
            }
            in Cx16VirtualRegisters -> {
                val regname = asmgen.asmSymbolName(regs)
                asmgen.out("""
                    pla
                    sta  $regname+1
                    pla
                    sta  $regname""")
            }
            in CombinedLongRegisters -> {
                TODO("restore from stack long register - do we really want to do this? please report this error")
            }
            else -> asmgen.restoreRegisterStack(regs.asCpuRegister(), false)
        }
    }
}
