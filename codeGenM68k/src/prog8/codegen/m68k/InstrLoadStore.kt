package prog8.codegen.m68k

import prog8.intermediate.*

internal fun AsmGen.translateLoadStore(
    insn: IRInstruction,
    suppressRegfileStore: Boolean = false,
    nextInstruction: IRInstruction? = null,
    storedImmediate: Int? = null
) {
    val type = insn.type ?: IRDataType.BYTE

    if (type == IRDataType.FLOAT) {
        translateFloatLoadStore(insn, suppressRegfileStore)
        return
    }

    val s = dtSuffix(type)

    when (insn.opcode) {
        Opcode.LOAD -> {
            val dst = insn.requireIntDest().intNumber
            when (val value = insn.requireImmediate()) {
                is ImmediateOperand.Integer -> {
                    if (suppressRegfileStore)
                        return
                    if(value.value == 0) {
                        // moveq is faster than clr.l on a data register (4 vs 6 cycles on
                        // the 68000) with identical flags; the full-long clear is a safe
                        // superset for byte/word vregs, whose upper bits are don't-care.
                        val phys = regAllocation[VirtualRegister.int(dst)]
                        if (phys?.startsWith("a") == true)
                            emitLine("suba.l  ${operand(dst)}, ${operand(dst)}")
                        else if (phys?.startsWith("d") == true)
                            emitLine("moveq  #0, $phys")
                        else
                            emitLine("clr$s  ${operand(dst)}")
                    }
                    else
                        emitMoveToIntRegister("#${value.value}", dst, type)
                    invalidateD0CacheForSlot(dst)
                }
                is ImmediateOperand.SymbolAddress -> {
                    if (suppressRegfileStore)
                        return
                    val resolved = resolveSymbolRef(value.symbol)
                    val symOff = if (value.offset != 0) "$resolved+${value.offset}" else resolved
                    emitMoveToIntRegister("#$symOff", dst, type)
                    invalidateD0CacheForSlot(dst)
                }
                is ImmediateOperand.FloatValue -> error("LOAD: float immediate for an integer register")
            }
        }

        Opcode.LOADM -> {
            if (suppressRegfileStore) return
            val dst = insn.requireIntDest().intNumber
            val target = resolveMemory(insn.requireMemory())
            emitLine("move$s  $target, ${operand(dst)}")
            invalidateD0CacheForSlot(dst)
        }

        Opcode.LOADR -> {
            val dst = insn.requireIntDest().intNumber
            val src = insn.requireIntSourceA().intNumber
            emitMoveToIntRegister(operand(src), dst, type)
            invalidateD0CacheForSlot(dst)
        }

        Opcode.LOADX, Opcode.LOADI -> {
            if (suppressRegfileStore) return
            val dst = insn.requireIntDest().intNumber
            val source = resolveMemory(insn.requireMemory())
            emitMoveToIntRegister(source, dst, type)
            invalidateD0CacheForSlot(dst)
        }

        Opcode.LOADMZ -> {
            val dst = insn.requireIntDest().intNumber
            val memory = insn.requireMemory()
            val target = resolveMemory(memory)
            when (type) {
                IRDataType.BYTE -> {
                    if (isDeadExtendBeforeShift(insn, nextInstruction)) {
                        emitMoveToIntRegister(target, dst, IRDataType.BYTE)
                    } else {
                        val direct = directExtendedDest(dst, memory)
                        if (direct != null) {
                            emitDirectExtendedLoad(target, direct, IRDataType.BYTE, IRDataType.WORD, signed = false)
                            invalidateD0CacheForSlot(dst)
                        } else {
                            emitLoadD0ZeroExtendedFromAddress(target, IRDataType.BYTE)
                            emitStoreD0(dst, IRDataType.WORD)
                        }
                    }
                }
                IRDataType.WORD -> {
                    if (isDeadExtendBeforeShift(insn, nextInstruction)) {
                        emitMoveToIntRegister(target, dst, IRDataType.WORD)
                    } else {
                        val direct = directExtendedDest(dst, memory)
                        if (direct != null) {
                            emitDirectExtendedLoad(target, direct, IRDataType.WORD, IRDataType.LONG, signed = false)
                            invalidateD0CacheForSlot(dst)
                        } else {
                            emitLoadD0ZeroExtendedFromAddress(target, IRDataType.WORD)
                            emitStoreD0(dst, IRDataType.LONG)
                        }
                    }
                }
                else -> error("LOADMZ of unsupported type $type")
            }
        }

        Opcode.LOADMS -> {
            val dst = insn.requireIntDest().intNumber
            val memory = insn.requireMemory()
            val target = resolveMemory(memory)
            when (type) {
                IRDataType.BYTE -> {
                    if (isDeadExtendBeforeShift(insn, nextInstruction)) {
                        emitMoveToIntRegister(target, dst, IRDataType.BYTE)
                    } else {
                        val direct = directExtendedDest(dst, memory)
                        if (direct != null) {
                            emitDirectExtendedLoad(target, direct, IRDataType.BYTE, IRDataType.WORD, signed = true)
                            invalidateD0CacheForSlot(dst)
                        } else {
                            emitLoadD0FromAddress(target, IRDataType.BYTE)
                            emitLine("ext.w   d0")
                            emitStoreD0(dst, IRDataType.WORD)
                        }
                    }
                }
                IRDataType.WORD -> {
                    if (isDeadExtendBeforeShift(insn, nextInstruction)) {
                        emitMoveToIntRegister(target, dst, IRDataType.WORD)
                    } else {
                        val direct = directExtendedDest(dst, memory)
                        if (direct != null) {
                            emitDirectExtendedLoad(target, direct, IRDataType.WORD, IRDataType.LONG, signed = true)
                            invalidateD0CacheForSlot(dst)
                        } else {
                            emitLoadD0FromAddress(target, IRDataType.WORD)
                            emitLine("ext.l   d0")
                            emitStoreD0(dst, IRDataType.LONG)
                        }
                    }
                }
                else -> error("LOADMS of unsupported type $type")
            }
        }

        Opcode.LOADMZL -> {
            val dst = insn.requireIntDest().intNumber
            val memory = insn.requireMemory()
            val target = resolveMemory(memory)
            if (isDeadExtendBeforeShift(insn, nextInstruction)) {
                emitMoveToIntRegister(target, dst, IRDataType.BYTE)
            } else {
                val direct = directExtendedDest(dst, memory)
                if (direct != null) {
                    emitDirectExtendedLoad(target, direct, IRDataType.BYTE, IRDataType.LONG, signed = false)
                    invalidateD0CacheForSlot(dst)
                } else {
                    emitLoadD0ZeroExtendedFromAddress(target, IRDataType.BYTE)
                    emitStoreD0(dst, IRDataType.LONG)
                }
            }
        }

        Opcode.LOADMSL -> {
            val dst = insn.requireIntDest().intNumber
            val memory = insn.requireMemory()
            val target = resolveMemory(memory)
            if (isDeadExtendBeforeShift(insn, nextInstruction)) {
                emitMoveToIntRegister(target, dst, IRDataType.BYTE)
            } else {
                val direct = directExtendedDest(dst, memory)
                if (direct != null) {
                    emitDirectExtendedLoad(target, direct, IRDataType.BYTE, IRDataType.LONG, signed = true)
                    invalidateD0CacheForSlot(dst)
                } else {
                    emitLoadD0FromAddress(target, IRDataType.BYTE)
                    emitSignExtendByteToLong(SCRATCH_D0)
                    emitStoreD0(dst, IRDataType.LONG)
                }
            }
        }

        Opcode.LOADIZ, Opcode.LOADIS, Opcode.LOADIZL, Opcode.LOADISL -> {
            val dst = insn.requireIntDest().intNumber
            val memory = insn.requireMemory()
            val source = resolveMemory(memory)
            val isSign = insn.opcode in setOf(Opcode.LOADIS, Opcode.LOADISL)
            val isLong = insn.opcode in setOf(Opcode.LOADIZL, Opcode.LOADISL)
            val srcType = if (isLong) IRDataType.BYTE else type
            val destType = if (isLong) IRDataType.LONG else if (srcType == IRDataType.BYTE) IRDataType.WORD else IRDataType.LONG
            if (isDeadExtendBeforeShift(insn, nextInstruction)) {
                emitMoveToIntRegister(source, dst, srcType)
            } else {
                val direct = directExtendedDest(dst, memory)
                if (direct != null) {
                    emitDirectExtendedLoad(source, direct, srcType, destType, isSign)
                    invalidateD0CacheForSlot(dst)
                } else {
                    if (isSign) {
                        emitLoadD0FromAddress(source, srcType)
                        if (srcType == IRDataType.BYTE && destType == IRDataType.LONG)
                            emitSignExtendByteToLong(SCRATCH_D0)
                        else {
                            if (srcType == IRDataType.BYTE) emitLine("ext.w   d0")
                            if (destType == IRDataType.LONG) emitLine("ext.l   d0")
                        }
                    } else {
                        emitLoadD0ZeroExtendedFromAddress(source, srcType)
                    }
                    emitStoreD0(dst, destType)
                }
            }
        }

        Opcode.LOADHR -> {
            val dst = insn.requireIntDest().intNumber
            val hwReg = m68kSlotRegister(insn.requireHardwareSlot().slot)
            // the vreg already lives in its slot register: no move needed.
            if (operand(dst) != hwReg)
                emitMoveToIntRegister(hwReg, dst, type)
            invalidateD0CacheForSlot(dst)
        }

        Opcode.STOREM -> {
            val memory = insn.requireMemory()
            val target = resolveMemory(memory)
            if (storedImmediate != null) {
                if (storedImmediate == 0 && !memoryIsIOAddress(memory))
                    emitLine("clr$s  $target")
                else
                    emitLine("move$s  #$storedImmediate, $target")
            } else {
                val src = insn.requireIntSourceA().intNumber
                emitLine("move$s  ${operand(src)}, $target")
            }
            invalidateD0CacheForAddress(target)
        }

        Opcode.STOREIM -> {
            val value = insn.requireImmediateInt()
            val memory = insn.requireMemory()
            val target = resolveMemory(memory)
            // never clr an I/O address: the dummy read can hit hardware with read side effects.
            if(value == 0 && !memoryIsIOAddress(memory))
                emitLine("clr$s  $target")
            else
                emitLine("move$s  #$value, $target")
            invalidateD0CacheForAddress(target)
        }

        Opcode.STOREX -> {
            val target = resolveMemory(insn.requireMemory())
            if (storedImmediate != null) {
                emitLine("move$s  #$storedImmediate, $target")
                invalidateD0CacheForAddress(target)
            } else {
                val value = insn.requireIntSourceA().intNumber
                // the indexed effective address uses a0/d0 as scratch, so stage the value in d1
                emitLine("move$s  ${operand(value)}, $SCRATCH_D1")
                emitLine("move$s  $SCRATCH_D1, $target")
            }
        }

        Opcode.STOREZM, Opcode.STOREZI, Opcode.STOREZX -> {
            val memory = insn.requireMemory()
            val target = resolveMemory(memory)
            // never clr an I/O address: the dummy read can hit hardware with read side effects.
            if (memoryIsIOAddress(memory))
                emitLine("move$s  #0, $target")
            else
                emitLine("clr$s  $target")
            invalidateD0CacheForAddress(target)
        }

        Opcode.STOREHR -> {
            val src = insn.requireIntSourceA().intNumber
            val hwReg = m68kSlotRegister(insn.requireHardwareSlot().slot)
            // the vreg already lives in its slot register: no move needed.
            if (operand(src) != hwReg)
                emitLine("move$s  ${operand(src)}, $hwReg")
        }

        Opcode.STOREI -> {
            val target = resolveMemory(insn.requireMemory())
            if (storedImmediate != null) {
                emitLine("move$s  #$storedImmediate, $target")
                invalidateD0CacheForAddress(target)
            } else {
                val value = insn.requireIntSourceA().intNumber
                emitLine("move$s  ${operand(value)}, $target")
            }
        }

        Opcode.LOADP_INC -> {
            val dst = insn.requireIntDest().intNumber
            // r1 = *a; a += sizeof(type)   where a is a pointer variable (LONG) in memory
            val target = resolveMemory(insn.requireMemory())
            emitLine("move.l  $target, $SCRATCH_A0")
            emitMoveToIntRegister("($SCRATCH_A0)+", dst, type)
            emitLine("move.l  $SCRATCH_A0, $target")
            invalidateD0CacheForSlot(dst)
            invalidateD0CacheForAddress(target)
        }

        Opcode.STOREP_INC -> {
            val value = insn.requireIntSourceA().intNumber
            // *a = r1; a += sizeof(type)
            val target = resolveMemory(insn.requireMemory())
            emitLine("move.l  $target, $SCRATCH_A0")
            emitLine("move$s  ${operand(value)}, ($SCRATCH_A0)+")
            emitLine("move.l  $SCRATCH_A0, $target")
            invalidateD0CacheForAddress(target)
        }

        Opcode.LOADP_DEC -> {
            val dst = insn.requireIntDest().intNumber
            // a -= sizeof(type); r1 = *a
            val target = resolveMemory(insn.requireMemory())
            emitLine("move.l  $target, $SCRATCH_A0")
            emitMoveToIntRegister("-($SCRATCH_A0)", dst, type)
            emitLine("move.l  $SCRATCH_A0, $target")
            invalidateD0CacheForSlot(dst)
            invalidateD0CacheForAddress(target)
        }

        Opcode.STOREP_DEC -> {
            val value = insn.requireIntSourceA().intNumber
            // a -= sizeof(type); *a = r1
            val target = resolveMemory(insn.requireMemory())
            emitLine("move.l  $target, $SCRATCH_A0")
            emitLine("move$s  ${operand(value)}, -($SCRATCH_A0)")
            emitLine("move.l  $SCRATCH_A0, $target")
            invalidateD0CacheForAddress(target)
        }

        else -> error("Unknown load/store opcode: ${insn.opcode}")
    }
}

private fun AsmGen.directExtendedDest(dst: Int, memory: MemoryReference): String? {
    val phys = regAllocation[VirtualRegister.int(dst)] ?: return null
    if (!phys.startsWith("d")) return null
    // writing the destination before the indexed load would destroy an address it uses
    if (memory is MemoryReference.Indexed && memory.index.registerNumber == dst) return null
    if (memory is MemoryReference.IndirectIndexed &&
        (memory.pointer.registerNumber == dst || memory.index.registerNumber == dst)) return null
    return phys
}

private fun AsmGen.emitDirectExtendedLoad(
    source: String,
    dst: String,
    sourceType: IRDataType,
    resultType: IRDataType,
    signed: Boolean
) {
    if (!signed) {
        if (resultType != sourceType)
            emitLine("moveq  #0, $dst")
        emitLine("move${dtSuffix(sourceType)}  $source, $dst")
    } else {
        emitLine("move${dtSuffix(sourceType)}  $source, $dst")
        when {
            sourceType == IRDataType.BYTE && resultType == IRDataType.WORD -> emitLine("ext.w  $dst")
            sourceType == IRDataType.BYTE && resultType == IRDataType.LONG -> emitSignExtendByteToLong(dst)
            sourceType == IRDataType.WORD && resultType == IRDataType.LONG -> emitLine("ext.l  $dst")
            else -> error("unsupported sign extension $sourceType -> $resultType")
        }
    }
}

/**
 * Check if an extending load (LOADMZ/LOADMS/LOADMZL/LOADMSL/LOADIZ/LOADIS/LOADIZL/LOADISL)
 * is immediately followed by a left logical shift whose count is large enough to shift out
 * all the extended/sign-replicated bits. In that case the extension is dead: the shift result
 * only depends on the narrow source bits.
 *
 * Conditions:
 * - next instruction is LSLI with the same destination register as the load
 * - shift count N satisfies  (resultSize - sourceSize) <= N < resultSize
 * - the value is resident in a data register (the narrow move must target a Dn directly)
 */
private fun AsmGen.isDeadExtendBeforeShift(loadInsn: IRInstruction, nextInsn: IRInstruction?): Boolean {
    if (nextInsn?.opcode != Opcode.LSLI) return false
    val shiftAmount = nextInsn.immediate?.integerValue ?: return false
    val loadDest = loadInsn.dest?.registerNumber ?: return false
    if (nextInsn.dest?.registerNumber != loadDest) return false

    val [sourceBits, resultBits] = when (loadInsn.opcode) {
        Opcode.LOADMZ, Opcode.LOADMS, Opcode.LOADIZ, Opcode.LOADIS -> when (loadInsn.type) {
            IRDataType.BYTE -> 8 to 16
            IRDataType.WORD -> 16 to 32
            else -> return false
        }
        Opcode.LOADMZL, Opcode.LOADMSL, Opcode.LOADIZL, Opcode.LOADISL -> 8 to 32
        else -> return false
    }

    val shiftBits = when (nextInsn.type) {
        IRDataType.WORD -> 16
        IRDataType.LONG -> 32
        else -> return false
    }
    if (shiftBits != resultBits) return false
    if (shiftAmount < resultBits - sourceBits || shiftAmount >= resultBits) return false

    val phys = regAllocation[VirtualRegister.int(loadDest)]
    return phys?.startsWith("d") == true
}

// === Float load/store via FPU (68881/68882) ===

private fun AsmGen.translateFloatLoadStore(insn: IRInstruction, suppressRegfileStore: Boolean = false) {
    when (insn.opcode) {
        Opcode.STOREZM, Opcode.STOREZI, Opcode.STOREZX -> {
            val target = resolveMemory(insn.requireMemory(), forFloat = true)
            emitLine("fmovecr  #\$0f, $SCRATCH_FP0")
            emitLine("fmove.s  $SCRATCH_FP0, $target")
            invalidateD0CacheForAddress(target)
        }

        Opcode.STOREIM -> {
            val target = resolveMemory(insn.requireMemory(), forFloat = true)
            emitFloadConstantTo(SCRATCH_FP0, insn.requireImmediateFloat())
            emitLine("fmove.s  $SCRATCH_FP0, $target")
            invalidateD0CacheForAddress(target)
        }

        Opcode.LOAD -> {
            val dst = insn.requireFloatDest().floatNumber
            when (val value = insn.requireImmediate()) {
                is ImmediateOperand.FloatValue -> {
                    if (suppressRegfileStore)
                        return
                    emitFloadConstantToAcc(value.value)
                    emitFmoveFloat(FP_ACC, floatOperand(dst))
                }
                is ImmediateOperand.SymbolAddress -> {
                    val resolved = resolveSymbolRef(value.symbol)
                    val symOff = if (value.offset != 0) "$resolved+${value.offset}" else resolved
                    emitLine("lea  $symOff, $SCRATCH_A0")
                    emitFmoveFloat("($SCRATCH_A0)", FP_ACC)
                    emitFmoveFloat(FP_ACC, floatOperand(dst))
                }
                is ImmediateOperand.Integer -> error("LOAD.f: integer immediate for a float register")
            }
        }

        Opcode.LOADM, Opcode.LOADX, Opcode.LOADI -> {
            val dst = insn.requireFloatDest().floatNumber
            val source = resolveMemory(insn.requireMemory(), forFloat = true)
            directFloatReg(dst)?.let { d ->
                emitLine("fmove.s  $source, $d")
                return
            }
            emitLine("fmove.s  $source, $FP_ACC")
            emitLine("fmove.s  $FP_ACC, ${floatOperand(dst)}")
        }

        Opcode.LOADR -> {
            val dst = insn.requireFloatDest().floatNumber
            val src = insn.requireFloatSourceA().floatNumber
            directFloatReg(dst)?.let { d ->
                emitFmoveFloat(floatOperand(src), d)
                return
            }
            emitFmoveFloat(floatOperand(src), FP_ACC)
            emitLine("fmove.s  $FP_ACC, ${floatOperand(dst)}")
        }

        Opcode.LOADHR -> {
            val dst = insn.requireFloatDest().floatNumber
            val hwReg = m68kSlotRegister(insn.requireHardwareSlot().slot)
            // the vreg already lives in its slot register: no move needed.
            if (floatOperand(dst) == hwReg)
                return
            directFloatReg(dst)?.let { d ->
                emitLine("fmove  $hwReg, $d")
                return
            }
            emitLine("fmove  $hwReg, $FP_ACC")
            emitLine("fmove.s  $FP_ACC, ${floatOperand(dst)}")
        }

        Opcode.STOREM, Opcode.STOREX, Opcode.STOREI -> {
            val src = insn.requireFloatSourceA().floatNumber
            val target = resolveMemory(insn.requireMemory(), forFloat = true)
            directFloatReg(src)?.let { s ->
                // Source resident: fmove.s FPn,<ea> is legal, so no accumulator is needed.
                emitLine("fmove.s  $s, $target")
                invalidateD0CacheForAddress(target)
                return
            }
            emitLine("fmove.s  ${floatOperand(src)}, $FP_ACC")
            emitLine("fmove.s  $FP_ACC, $target")
            invalidateD0CacheForAddress(target)
        }

        Opcode.STOREHR -> {
            val src = insn.requireFloatSourceA().floatNumber
            val hwReg = m68kSlotRegister(insn.requireHardwareSlot().slot)
            // the vreg already lives in its slot register: no move needed.
            if (floatOperand(src) == hwReg)
                return
            emitLine("fmove.s  ${floatOperand(src)}, $FP_ACC")
            emitLine("fmove  $FP_ACC, $hwReg")
        }

        // 'FAC' registers only exist on the 6502 targets; here they are the 0.0 / 1.0 FPU constants.
        Opcode.LOADHFACZERO -> {
            val dst = insn.requireFloatDest().floatNumber
            emitLine($$"fmovecr  #$0f, $$FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(dst))
        }
        Opcode.LOADHFACONE -> {
            val dst = insn.requireFloatDest().floatNumber
            emitLine("fmovecr  #$32, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(dst))
        }
        Opcode.STOREHFACZERO -> {
            val src = insn.requireFloatSourceA().floatNumber
            emitFmoveFloat(floatOperand(src), FP_ACC)
        }
        Opcode.STOREHFACONE -> {
            val src = insn.requireFloatSourceA().floatNumber
            emitFmoveFloat(floatOperand(src), FP_SRC)
        }

        else -> error("Unknown float load/store opcode: ${insn.opcode}")
    }
}


private var floatConstCounter = 0
internal fun AsmGen.makeFloatConstLabel(value: Double): String {
    floatConstCounter++
    val label = "p8c_fconst_$floatConstCounter"
    this.dataFloatConstants.add(Pair(label, value))
    return label
}
