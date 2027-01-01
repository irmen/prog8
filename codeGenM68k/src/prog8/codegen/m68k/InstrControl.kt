/*
 * Control flow IR instruction translations for the M68k code generator.
 *
 * Status flag returns (Pc/Pz/Pv/Pn) are handled by the IR's branch-based pattern
 * (bsteq/bstneg/bstvs). The backend skips status flag returns in translateCall/translateReturnValue
 * and trusts the IR to emit the appropriate branch instructions.
 *
 * PUSHST/POPST: save/restore CCR via the stack (Scc moves CCR to D0).
 *
 * Handles: JUMP, JUMPI, CALL, CALLI, CALLFAR, CALLFARVB, SYSCALL,
 * RETURN, RETURNR, RETURNI, PUSH, POP, PUSHST, POPST,
 * CLC, SEC, CLI, SEI, ALIGN,
 * byte/word extraction (LSIGB, LSIGW, MSIGB, MSIGW, BSIGB, MIDB),
 * sign extension (EXT, EXTS), and sign (SGN).
 */

package prog8.codegen.m68k

import prog8.code.core.CpuType
import prog8.code.core.toHex
import prog8.code.target.Amiga500Target
import prog8.intermediate.*

internal fun AsmGen.translateControl(insn: IRInstruction, forwardedImmediateCall: ImmediateCallOptimization? = null) {
    when (insn.opcode) {
        Opcode.JUMP -> {
            invalidateD0Cache()
            when (val t = insn.requireTarget()) {
                is CodeReference.Label -> {
                    // a jump to a label in another subroutine ends this activation: our frame must be gone first
                    if (labelIsOutsideCurrentSub(t.name))
                        emitFrameUnlk()
                    emitLine("bra  ${fixNameSymbols(t.name)}")     // PC-relative branch; vasm picks the optimal size and falls back to jmp if out of range
                }
                is CodeReference.Absolute -> {
                    // a fixed address can't be resolved to a chunk of this sub, so assume it leaves for good
                    emitFrameUnlk()
                    emitLine("jmp  ${t.address.value.toHex()}")
                }
                is CodeReference.Indirect -> error("JUMP needs target")
            }
        }

        Opcode.JUMPI -> {
            val ref = insn.requireTarget() as? CodeReference.Indirect ?: error("JUMPI needs an indirect target register")
            val reg = ref.pointer.intNumber
            invalidateD0Cache()
            // Keep the frame for a table whose targets all belong to this subroutine.
            if (!jumpTableStaysInCurrentSub(ref.pointer.register))
                emitFrameUnlk()
            if (program.options.compTarget.cpu >= CpuType.M68020 && VirtualRegister.int(reg) !in regAllocation) {
                // 68020+ memory-indirect addressing is only valid while the operand still lives in memory
                emitLine("jmp  ([${operand(reg)}])")
            } else {
                emitLine("movea.l  ${operand(reg).removeSuffix("+0")}, $SCRATCH_A0")
                emitLine("jmp  ($SCRATCH_A0)")
            }
        }

        Opcode.CALL -> {
            val callSite = insn.requireCallSite()
            val fnLabel = insn.labelTarget?.let { fixNameSymbols(it) }
                ?: (insn.codeTarget as? CodeReference.Absolute)?.address?.value?.toHex()
                ?: error("CALL needs label or address")
            invalidateD0Cache()
            translateCall(fnLabel, callSite, forwardedImmediateCall)
        }

        Opcode.CALLI -> {
            val ref = insn.codeTarget as? CodeReference.Indirect ?: error("CALLI needs an indirect target register")
            val reg = ref.pointer.intNumber
            invalidateD0Cache()
            if (program.options.compTarget.cpu >= CpuType.M68020 && VirtualRegister.int(reg) !in regAllocation) {
                // 68020+ memory-indirect addressing is only valid while the operand still lives in memory
                emitLine("jsr  ([${operand(reg)}])")
            } else {
                emitLine("movea.l  ${operand(reg).removeSuffix("+0")}, $SCRATCH_A0")
                emitLine("jsr  ($SCRATCH_A0)")
            }
        }

        Opcode.CALLFAR -> {
            // On amiga targets CALLFAR encodes a library LVO call: library number, lvo offset, name = jsr Symbol(a6)
            if(program.options.compTarget.name.contains("amiga")) {
                val callSite = insn.requireCallSite()
                val amigaTarget = callSite.target as? CallTarget.AmigaLibrary ?: error("CALLFAR needs an amiga library target")
                val offset = amigaTarget.lvo
                require(offset<0) { "amiga libcall offsets should all be <0" }
                val bank = amigaTarget.library
                if(bank==1) {
                    // exec.library is always at 4.w
                    emitLine("move.l  4.w,a6")
                } else {
                    val library = Amiga500Target.LibraryNumbers.getValue(bank)
                    // Hidden root (variables are not pruned in v1): sys.<lib>Base, see StripUnusedRoots.kt.
                    val baseVar = "sys.${library}Base"
                    emitLine("move.l  $baseVar,a6")
                }

                invalidateD0Cache()
                emitCallArguments(callSite)
                if(amigaTarget.name!=null) {
                    emitLine("jsr  ${amigaTarget.name}(a6)")    // do the actual call (symbolic ref)
                } else {
                    emitLine("jsr  $offset(a6)")    // do the actual call
                }
                // Skip status flag returns (handled by the IR branch pattern), and slot returns in multi-assign (LOADHR).
                val isMultiReturn = callSite.results.size > 1
                for(ret in callSite.results) {
                    if (ret.location is CallLocation.StatusFlag)
                        continue
                    if (isMultiReturn)
                        continue
                    translateReturnValue(ret)
                }
            }
            else  error("CALLFAR not applicable on this M68k")
        }

        Opcode.CALLFARVB -> {
            error("CALLFARVB not applicable on M68k")
        }

        Opcode.SYSCALL -> {
            val callSite = insn.requireCallSite()
            val num = (callSite.target as CallTarget.SystemCall).number
            invalidateD0Cache()
            if (callSite.arguments.isNotEmpty())
                translateSyscall(num, callSite)
            else
                emitLine("; syscall #$num   (no args)")
        }

        Opcode.RETURN -> {
            invalidateD0Cache()
            emitFrameUnlk()
            emitLine("rts")
        }

        Opcode.RETURNR -> {
            invalidateD0Cache()
            val type = insn.type ?: IRDataType.BYTE
            if (type == IRDataType.FLOAT) {
                val fpReg = insn.requireFloatSourceA().floatNumber
                emitFmoveFloat(floatOperand(fpReg), FP_ACC)
            } else {
                val reg = insn.requireIntSourceA().intNumber
                emitLoadD0(reg, type)
            }
            emitFrameUnlk()
            emitLine("rts")
        }

        Opcode.RETURNI -> {
            invalidateD0Cache()
            val value = insn.immediate?.integerValue ?: 0
            val type = insn.type ?: IRDataType.BYTE
            val s = dtSuffix(type)
            if (value in -128..127)
                emitLine("moveq  #$value, $SCRATCH_D0")
            else
                emitLine("move$s  #$value, $SCRATCH_D0")
            emitFrameUnlk()
            emitLine("rts")
        }

        // === Stack operations ===

        Opcode.PUSH -> {
            invalidateD0Cache()
            val reg = insn.requireIntSourceA().intNumber
            val type = insn.type ?: IRDataType.BYTE
            val s = dtSuffix(type)
            emitLine("move$s  ${operand(reg)}, -(sp)")
        }

        Opcode.POP -> {
            invalidateD0Cache()
            val reg = insn.requireIntDest().intNumber
            val type = insn.type ?: IRDataType.BYTE
            val s = dtSuffix(type)
            emitLine("move$s  (sp)+, ${operand(reg)}")
        }

        // === Status flag stack ops via Scc ===

        Opcode.PUSHST -> {
            // Save CCR to the stack; the 68010+ memory form is register-neutral and word-aligned.
            if(statusFlagsUnsupportedOn68000("PUSHST"))
                return
            emitLine("move  ccr, -(sp)")
        }

        Opcode.POPST -> {
            // Restore CCR from the stack (register-neutral on 68010+).
            if(statusFlagsUnsupportedOn68000("POPST"))
                return
            emitLine("move  (sp)+, ccr")
        }

        // === Flag manipulation ===

        // X (extend/CCR bit 4) is the rotate-carry and C (bit 0) is for comparisons; CLC/SEC manage both.
        Opcode.CLC -> emitLine($$"andi  #$ee, ccr")   // clear C and X
        Opcode.SEC -> emitLine($$"ori  #$11, ccr")    // set C and X
        Opcode.CLI -> emitLine($$"andi  #$fb, ccr")
        Opcode.SEI -> emitLine($$"ori  #$04, ccr")

        Opcode.ALIGN -> {
            val alignment = insn.immediate?.integerValue ?: 2
            if (alignment > 1)
                emitLine("cnop  0,$alignment")
        }

        // === Byte/word extraction (no Scc needed) ===

        Opcode.LSIGB -> {
            val dstReg = insn.requireIntDest().intNumber
            val srcReg = insn.requireIntSourceA().intNumber
            val type = insn.type ?: IRDataType.WORD
            directDataMove(dstReg, srcReg)?.let { [d, s] ->
                emitLine("move.b  $s, $d")
                invalidateD0CacheForSlot(dstReg)
                return
            }
            emitLoadD0(srcReg, type)
            emitStoreD0(dstReg, IRDataType.BYTE)
        }

        Opcode.LSIGW -> {
            val dstReg = insn.requireIntDest().intNumber
            val srcReg = insn.requireIntSourceA().intNumber
            directDataMove(dstReg, srcReg)?.let { [d, s] ->
                emitLine("move.w  $s, $d")
                invalidateD0CacheForSlot(dstReg)
                return
            }
            emitLoadD0(srcReg, IRDataType.LONG)
            emitStoreD0(dstReg, IRDataType.WORD)
        }

        Opcode.MSIGB -> {
            val dstReg = insn.requireIntDest().intNumber
            val srcReg = insn.requireIntSourceA().intNumber
            // Big-endian: MSB is at byte offset 0 for both word and long.
            val type = insn.type ?: IRDataType.WORD
            if (VirtualRegister.int(srcReg) in regAllocation) {
                val dd = directDataDst(dstReg, IRDataType.BYTE)
                val mv = directDataMove(dstReg, srcReg)
                if (dd != null && mv != null) {
                    emitLine("move${dtSuffix(type)}  ${mv.second}, $dd")
                    when (type) {
                        IRDataType.WORD -> emitLine("lsr.l  #8, $dd")
                        IRDataType.LONG, IRDataType.POINTER -> {
                            emitLine("move.w  #24, $SCRATCH_D1")
                            emitLine("lsr.l  $SCRATCH_D1, $dd")
                        }
                        else -> {}
                    }
                    invalidateD0CacheForSlot(dstReg)
                    return
                }
                emitLoadD0(srcReg, type)
                when (type) {
                    IRDataType.WORD -> emitLine("lsr.l  #8, $SCRATCH_D0")
                    IRDataType.LONG, IRDataType.POINTER -> {
                        emitLine("move.w  #24, $SCRATCH_D1")
                        emitLine("lsr.l  $SCRATCH_D1, $SCRATCH_D0")
                    }
                    else -> {}
                }
            } else {
                emitLoadD0FromAddress(regAddrByte(srcReg, 0), IRDataType.BYTE)
            }
            emitStoreD0(dstReg, IRDataType.BYTE)
        }

        Opcode.MSIGW -> {
            val dstReg = insn.requireIntDest().intNumber
            val srcReg = insn.requireIntSourceA().intNumber
            // Big-endian: word 0 (offset+0) is most significant. Extract directly.
            val type = insn.type ?: IRDataType.WORD
            if (VirtualRegister.int(srcReg) in regAllocation) {
                val dd = directDataDst(dstReg, IRDataType.WORD)
                val mv = directDataMove(dstReg, srcReg)
                if (dd != null && mv != null) {
                    if (type == IRDataType.LONG || type == IRDataType.POINTER) {
                        emitLine("move.l  ${mv.second}, $dd")
                        emitLine("swap  $dd")
                    } else {
                        emitLine("move.w  ${mv.second}, $dd")
                    }
                    invalidateD0CacheForSlot(dstReg)
                    return
                }
                emitLoadD0(srcReg, type)
                if (type == IRDataType.LONG || type == IRDataType.POINTER)
                    emitLine("swap  $SCRATCH_D0")
            } else {
                emitLoadD0FromAddress(regAddrByte(srcReg, 0), IRDataType.WORD)
            }
            emitStoreD0(dstReg, IRDataType.WORD)
        }

        Opcode.BSIGB -> {
            val dstReg = insn.requireIntDest().intNumber
            val srcReg = insn.requireIntSourceA().intNumber
            // Big-endian: bits 16-23 are at byte offset 1 of a long.
            if (VirtualRegister.int(srcReg) in regAllocation) {
                val dd = directDataDst(dstReg, IRDataType.BYTE)
                val mv = directDataMove(dstReg, srcReg)
                if (dd != null && mv != null) {
                    emitLine("move.l  ${mv.second}, $dd")
                    emitLine("move.w  #16, $SCRATCH_D1")
                    emitLine("lsr.l  $SCRATCH_D1, $dd")
                    invalidateD0CacheForSlot(dstReg)
                    return
                }
                emitLoadD0(srcReg, IRDataType.LONG)
                emitLine("move.w  #16, $SCRATCH_D1")
                emitLine("lsr.l  $SCRATCH_D1, $SCRATCH_D0")
            } else {
                emitLoadD0FromAddress(regAddrByte(srcReg, 1), IRDataType.BYTE)
            }
            emitStoreD0(dstReg, IRDataType.BYTE)
        }

        Opcode.MIDB -> {
            val dstReg = insn.requireIntDest().intNumber
            val srcReg = insn.requireIntSourceA().intNumber
            // Big-endian: bits 8-15 are at byte offset 2 of a long.
            if (VirtualRegister.int(srcReg) in regAllocation) {
                val dd = directDataDst(dstReg, IRDataType.BYTE)
                val mv = directDataMove(dstReg, srcReg)
                if (dd != null && mv != null) {
                    emitLine("move.l  ${mv.second}, $dd")
                    emitLine("lsr.l  #8, $dd")
                    invalidateD0CacheForSlot(dstReg)
                    return
                }
                emitLoadD0(srcReg, IRDataType.LONG)
                emitLine("lsr.l  #8, $SCRATCH_D0")
            } else {
                emitLoadD0FromAddress(regAddrByte(srcReg, 2), IRDataType.BYTE)
            }
            emitStoreD0(dstReg, IRDataType.BYTE)
        }

        // === Sign/zero extension ===

        Opcode.EXT -> {
            val dstReg = insn.requireIntDest().intNumber
            val srcReg = insn.requireIntSourceA().intNumber
            val type = insn.type ?: IRDataType.WORD
            when (type) {
                IRDataType.BYTE -> {
                    // zero-extend byte to word
                    directExtend(dstReg, srcReg, IRDataType.WORD)?.let { d ->
                        emitLine("moveq  #0, $d")
                        emitLine("move.b  ${operand(srcReg)}, $d")
                        invalidateD0CacheForSlot(dstReg)
                        return
                    }
                    invalidateD0Cache()
                    emitLine("moveq  #0, $SCRATCH_D0")
                    emitLoadD0(srcReg, IRDataType.BYTE)
                    emitStoreD0(dstReg, IRDataType.WORD)
                }
                IRDataType.WORD -> {
                    // zero-extend word to long
                    directExtend(dstReg, srcReg, IRDataType.LONG)?.let { d ->
                        emitLine("moveq  #0, $d")
                        emitLine("move.w  ${operand(srcReg)}, $d")
                        invalidateD0CacheForSlot(dstReg)
                        return
                    }
                    invalidateD0Cache()
                    emitLine("moveq  #0, $SCRATCH_D0")
                    emitLoadD0(srcReg, IRDataType.WORD)
                    emitStoreD0(dstReg, IRDataType.LONG)
                }
                IRDataType.LONG -> {
                    // no extension needed
                    directDataMove(dstReg, srcReg)?.let { [d, s] ->
                        emitLine("move.l  $s, $d")
                        invalidateD0CacheForSlot(dstReg)
                        return
                    }
                    emitLoadD0(srcReg, IRDataType.LONG)
                    emitStoreD0(dstReg, IRDataType.LONG)
                }
                else -> TODO("EXT for ${type.name}")  // unreachable
            }
        }

        Opcode.EXTS -> {
            val dstReg = insn.requireIntDest().intNumber
            val srcReg = insn.requireIntSourceA().intNumber
            val type = insn.type ?: IRDataType.WORD
            when (type) {
                IRDataType.BYTE -> {
                    // sign-extend byte to word
                    directExtend(dstReg, srcReg, IRDataType.WORD)?.let { d ->
                        emitLine("move.b  ${operand(srcReg)}, $d")
                        emitLine("ext.w  $d")
                        invalidateD0CacheForSlot(dstReg)
                        return
                    }
                    emitLoadD0(srcReg, IRDataType.BYTE)
                    emitLine("ext.w  $SCRATCH_D0")
                    emitStoreD0(dstReg, IRDataType.WORD)
                }
                IRDataType.WORD -> {
                    // sign-extend word to long
                    directExtend(dstReg, srcReg, IRDataType.LONG)?.let { d ->
                        emitLine("move.w  ${operand(srcReg)}, $d")
                        emitLine("ext.l  $d")
                        invalidateD0CacheForSlot(dstReg)
                        return
                    }
                    emitLoadD0(srcReg, IRDataType.WORD)
                    emitLine("ext.l  $SCRATCH_D0")
                    emitStoreD0(dstReg, IRDataType.LONG)
                }
                IRDataType.LONG -> {
                    // no extension needed
                    directDataMove(dstReg, srcReg)?.let { [d, s] ->
                        emitLine("move.l  $s, $d")
                        invalidateD0CacheForSlot(dstReg)
                        return
                    }
                    emitLoadD0(srcReg, IRDataType.LONG)
                    emitStoreD0(dstReg, IRDataType.LONG)
                }
                else -> TODO("EXTS for ${type.name}")  // unreachable
            }
        }

        Opcode.EXTL -> {
            val dstReg = insn.requireIntDest().intNumber
            val srcReg = insn.requireIntSourceA().intNumber
            // zero-extend byte to long: move.b only writes the low byte, so clear d0 first
            directExtend(dstReg, srcReg, IRDataType.LONG)?.let { d ->
                emitLine("moveq  #0, $d")
                emitLine("move.b  ${operand(srcReg)}, $d")
                invalidateD0CacheForSlot(dstReg)
                return
            }
            invalidateD0Cache()
            emitLine("moveq  #0, $SCRATCH_D0")
            emitLoadD0(srcReg, IRDataType.BYTE)
            emitStoreD0(dstReg, IRDataType.LONG)
        }

        Opcode.EXTLS -> {
            val dstReg = insn.requireIntDest().intNumber
            val srcReg = insn.requireIntSourceA().intNumber
            // sign-extend byte to long
            directExtend(dstReg, srcReg, IRDataType.LONG)?.let { d ->
                emitLine("move.b  ${operand(srcReg)}, $d")
                emitSignExtendByteToLong(d)
                invalidateD0CacheForSlot(dstReg)
                return
            }
            emitLoadD0(srcReg, IRDataType.BYTE)
            emitSignExtendByteToLong(SCRATCH_D0)
            emitStoreD0(dstReg, IRDataType.LONG)
        }

        // === Concatenation ===

        Opcode.CONCAT -> {
            val dstReg = insn.requireIntDest().intNumber
            val srcReg2 = insn.requireIntSourceA().intNumber
            val srcReg3 = insn.requireSrcB().intNumber
            val type = insn.type ?: IRDataType.BYTE
            when (type) {
                IRDataType.BYTE -> {
                    // r1 = WORD(r2 as MSB, r3 as LSB)
                    val d = directDataDst(dstReg, IRDataType.WORD)
                    val s2 = directMoveSrc(srcReg2)
                    val s3 = directMoveSrc(srcReg3)
                    if (d != null && s2 != null && s3 != null) {
                        check(s3 != d) { "concat source and destination share $d" }  // s3 is read after d is written
                        emitLine("move.b  $s2, $d")
                        emitLine("lsl.w  #8, $d")
                        emitLine("or.b  $s3, $d")
                        invalidateD0CacheForSlot(dstReg)
                        return
                    }
                    emitLoadD0(srcReg2, IRDataType.BYTE)
                    emitLine("lsl.w  #8, $SCRATCH_D0")
                    invalidateD0Cache()
                    emitLine("or.b  ${operand(srcReg3)}, $SCRATCH_D0")
                    emitStoreD0(dstReg, IRDataType.WORD)
                }
                IRDataType.WORD -> {
                    // r1 = LONG(r2 as MSW, r3 as LSW)
                    val d = directDataDst(dstReg, IRDataType.LONG)
                    val s2 = directMoveSrc(srcReg2)
                    val s3 = directMoveSrc(srcReg3)
                    if (d != null && s2 != null && s3 != null) {
                        check(s3 != d) { "concat source and destination share $d" }  // s3 is read after d is written
                        emitLine("move.w  $s2, $d")
                        emitLine("swap  $d")
                        emitLine("clr.w  $d")
                        emitLine("or.w  $s3, $d")
                        invalidateD0CacheForSlot(dstReg)
                        return
                    }
                    emitLoadD0(srcReg2, IRDataType.WORD)
                    emitLine("swap  $SCRATCH_D0")
                    invalidateD0Cache()
                    emitLine("clr.w  $SCRATCH_D0")
                    emitLine("or.w  ${operand(srcReg3)}, $SCRATCH_D0")
                    emitStoreD0(dstReg, IRDataType.LONG)
                }
                else -> TODO("CONCAT for ${type.name}")  // unreachable
            }
        }

        // === Math ===

        Opcode.SGN -> {
            val dstReg = insn.requireIntDest().intNumber
            if (insn.type == IRDataType.FLOAT) {
                val srcFp = insn.requireFloatSourceA().floatNumber
                invalidateD0Cache()
                emitLine("ftst.s  ${floatOperand(srcFp)}")
                emitLine("fslt  $SCRATCH_D0")
                emitLine("fsgt  $SCRATCH_D1")
                emitLine("neg.b  $SCRATCH_D1")
                emitLine("or.b  $SCRATCH_D1, $SCRATCH_D0")
                emitStoreD0(dstReg, IRDataType.BYTE)
            } else {
                val srcReg = insn.requireIntSourceA().intNumber
                val type = insn.type ?: IRDataType.BYTE
                val s = dtSuffix(type)
                val zeroLabel = makeLabel("sgn_zero")
                val doneLabel = makeLabel("sgn_done")
                val dd = directDataDst(dstReg, IRDataType.BYTE)
                val ms = directMoveSrc(srcReg)
                if (dd != null && ms != null) {
                    emitLine("move$s  $ms, $dd")
                    emitLine("tst$s  $dd")
                    emitLine("beq  $zeroLabel")
                    emitLine("smi  $SCRATCH_D1")
                    emitLine("bmi  $doneLabel")
                    emitLine("moveq  #1, $SCRATCH_D1")
                    emitLine("bra  $doneLabel")
                    emitLabel(zeroLabel)
                    emitLine("moveq  #0, $SCRATCH_D1")
                    emitLabel(doneLabel)
                    emitLine("move.b  $SCRATCH_D1, $dd")
                    invalidateD0CacheForSlot(dstReg)
                } else {
                    emitLoadD0(srcReg, type)
                    emitLine("tst$s  $SCRATCH_D0")
                    emitLine("beq  $zeroLabel")
                    emitLine("smi  $SCRATCH_D1")
                    emitLine("bmi  $doneLabel")
                    emitLine("moveq  #1, $SCRATCH_D1")
                    emitLine("bra  $doneLabel")
                    emitLabel(zeroLabel)
                    emitLine("moveq  #0, $SCRATCH_D1")
                    emitLabel(doneLabel)
                    emitLine("move.b  $SCRATCH_D1, ${operand(dstReg)}")
                    invalidateD0CacheForSlot(dstReg)    // raw store bypasses emitStoreD0
                }
            }
        }

        // === Floating point operations via 68881/68882 FPU ===

        Opcode.FFROMUB -> {
            val fpDst = insn.requireFloatDest().floatNumber
            val srcReg = insn.requireIntSourceA().intNumber
            emitLine("moveq  #0, $SCRATCH_D0")
            invalidateD0Cache()
            emitLoadD0(srcReg, IRDataType.BYTE)
            emitLine("fmove.l  $SCRATCH_D0, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(fpDst))
        }

        Opcode.FFROMSB -> {
            val fpDst = insn.requireFloatDest().floatNumber
            val srcReg = insn.requireIntSourceA().intNumber
            emitLoadD0(srcReg, IRDataType.BYTE)
            emitSignExtendByteToLong(SCRATCH_D0)
            emitLine("fmove.l  $SCRATCH_D0, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(fpDst))
        }

        Opcode.FFROMUW -> {
            val fpDst = insn.requireFloatDest().floatNumber
            val srcReg = insn.requireIntSourceA().intNumber
            emitLine("moveq  #0, $SCRATCH_D0")
            invalidateD0Cache()
            emitLoadD0(srcReg, IRDataType.WORD)
            emitLine("fmove.l  $SCRATCH_D0, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(fpDst))
        }

        Opcode.FFROMSW -> {
            val fpDst = insn.requireFloatDest().floatNumber
            val srcReg = insn.requireIntSourceA().intNumber
            emitLoadD0(srcReg, IRDataType.WORD)
            emitLine("ext.l  $SCRATCH_D0")
            emitLine("fmove.l  $SCRATCH_D0, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(fpDst))
        }

        Opcode.FFROMSL -> {
            val fpDst = insn.requireFloatDest().floatNumber
            val srcReg = insn.requireIntSourceA().intNumber
            emitLoadD0(srcReg, IRDataType.LONG)
            emitLine("fmove.l  $SCRATCH_D0, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(fpDst))
        }

        Opcode.FTOUB -> {
            val dstReg = insn.requireIntDest().intNumber
            val fpSrc = insn.requireFloatSourceA().floatNumber
            emitFmoveFloat(floatOperand(fpSrc), FP_ACC)
            emitLine("moveq  #0, $SCRATCH_D0")
            invalidateD0Cache()
            emitLine("fmove.b  $FP_ACC, $SCRATCH_D0")
            emitStoreD0(dstReg, IRDataType.BYTE)
        }

        Opcode.FTOSB -> {
            val dstReg = insn.requireIntDest().intNumber
            val fpSrc = insn.requireFloatSourceA().floatNumber
            emitFmoveFloat(floatOperand(fpSrc), FP_ACC)
            invalidateD0Cache()
            emitLine("fmove.b  $FP_ACC, $SCRATCH_D0")
            emitStoreD0(dstReg, IRDataType.BYTE)
        }

        Opcode.FTOUW -> {
            val dstReg = insn.requireIntDest().intNumber
            val fpSrc = insn.requireFloatSourceA().floatNumber
            emitFmoveFloat(floatOperand(fpSrc), FP_ACC)
            invalidateD0Cache()
            emitLine("fmove.w  $FP_ACC, $SCRATCH_D0")
            emitStoreD0(dstReg, IRDataType.WORD)
        }

        Opcode.FTOSW -> {
            val dstReg = insn.requireIntDest().intNumber
            val fpSrc = insn.requireFloatSourceA().floatNumber
            emitFmoveFloat(floatOperand(fpSrc), FP_ACC)
            invalidateD0Cache()
            emitLine("fmove.w  $FP_ACC, $SCRATCH_D0")
            emitStoreD0(dstReg, IRDataType.WORD)
        }

        Opcode.FTOSL -> {
            val dstReg = insn.requireIntDest().intNumber
            val fpSrc = insn.requireFloatSourceA().floatNumber
            emitFmoveFloat(floatOperand(fpSrc), FP_ACC)
            invalidateD0Cache()
            emitLine("fmove.l  $FP_ACC, $SCRATCH_D0")
            emitStoreD0(dstReg, IRDataType.LONG)
        }

        Opcode.FABS -> {
            val dst = insn.requireFloatDest().floatNumber
            val src = insn.requireFloatSourceA().floatNumber
            directFloatReg(dst)?.let { d ->
                emitFloatOpSrc("fabs", floatOperand(src), d)
                return
            }
            emitFmoveFloat(floatOperand(src), FP_ACC)
            emitLine("fabs  $FP_ACC, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(dst))
        }

        Opcode.FSIN -> {
            val dst = insn.requireFloatDest().floatNumber
            val src = insn.requireFloatSourceA().floatNumber
            directFloatReg(dst)?.let { d ->
                emitFloatOpSrc("fsin", floatOperand(src), d)
                return
            }
            emitFmoveFloat(floatOperand(src), FP_ACC)
            emitLine("fsin  $FP_ACC, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(dst))
        }

        Opcode.FCOS -> {
            val dst = insn.requireFloatDest().floatNumber
            val src = insn.requireFloatSourceA().floatNumber
            directFloatReg(dst)?.let { d ->
                emitFloatOpSrc("fcos", floatOperand(src), d)
                return
            }
            emitFmoveFloat(floatOperand(src), FP_ACC)
            emitLine("fcos  $FP_ACC, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(dst))
        }

        Opcode.FTAN -> {
            val dst = insn.requireFloatDest().floatNumber
            val src = insn.requireFloatSourceA().floatNumber
            directFloatReg(dst)?.let { d ->
                emitFloatOpSrc("ftan", floatOperand(src), d)
                return
            }
            emitFmoveFloat(floatOperand(src), FP_ACC)
            emitLine("ftan  $FP_ACC, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(dst))
        }

        Opcode.FATAN -> {
            val dst = insn.requireFloatDest().floatNumber
            val src = insn.requireFloatSourceA().floatNumber
            directFloatReg(dst)?.let { d ->
                emitFloatOpSrc("fatan", floatOperand(src), d)
                return
            }
            emitFmoveFloat(floatOperand(src), FP_ACC)
            emitLine("fatan  $FP_ACC, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(dst))
        }

        Opcode.FPOW -> {
            val dst = insn.requireFloatDest().floatNumber
            val src = insn.requireFloatSourceA().floatNumber
            directFloatReg(dst)?.let { d ->
                emitFloatOpSrc("fpow", floatOperand(src), d)
                return
            }
            emitFmoveFloat(floatOperand(src), FP_ACC)
            emitLine("fpow  $FP_ACC, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(dst))
        }

        Opcode.FLN -> {
            val dst = insn.requireFloatDest().floatNumber
            val src = insn.requireFloatSourceA().floatNumber
            directFloatReg(dst)?.let { d ->
                emitFloatOpSrc("flogn", floatOperand(src), d)
                return
            }
            emitFmoveFloat(floatOperand(src), FP_ACC)
            emitLine("flogn  $FP_ACC, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(dst))
        }

        Opcode.FLOG -> {
            val dst = insn.requireFloatDest().floatNumber
            val src = insn.requireFloatSourceA().floatNumber
            directFloatReg(dst)?.let { d ->
                emitFloatOpSrc("flog2", floatOperand(src), d)
                return
            }
            emitFmoveFloat(floatOperand(src), FP_ACC)
            emitLine("flog2  $FP_ACC, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(dst))
        }

        Opcode.FROUND -> {
            val dst = insn.requireFloatDest().floatNumber
            val src = insn.requireFloatSourceA().floatNumber
            directFloatReg(dst)?.let { d ->
                emitFloatOpSrc("fround", floatOperand(src), d)
                return
            }
            emitFmoveFloat(floatOperand(src), FP_ACC)
            emitLine("fround  $FP_ACC, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(dst))
        }

        Opcode.FFLOOR -> {
            val dst = insn.requireFloatDest().floatNumber
            val src = insn.requireFloatSourceA().floatNumber
            directFloatReg(dst)?.let { d ->
                emitFloatOpSrc("ffloor", floatOperand(src), d)
                return
            }
            emitFmoveFloat(floatOperand(src), FP_ACC)
            emitLine("ffloor  $FP_ACC, $FP_ACC")
            emitFmoveFloat(FP_ACC, floatOperand(dst))
        }

        Opcode.FCEIL -> {
            // 68881 has no fceil; implement as: if x == int(x) then x else x > 0 ? int(x)+1 : int(x)
            val dst = insn.requireFloatDest().floatNumber
            val src = insn.requireFloatSourceA().floatNumber
            val isIntLabel = makeLabel("fceil_is_int")
            val doneLabel = makeLabel("fceil_done")
            val posLabel = makeLabel(".fceil_pos")
            emitFmoveFloat(floatOperand(src), FP_ACC)
            emitFmoveFloat(FP_ACC, FP_SRC)
            emitLine("fintrz  $FP_SRC, $FP_SRC")  // truncate toward zero
            emitLine("fcmp  $FP_ACC, $FP_SRC")
            emitLine("fbeq  $isIntLabel")              // if equal, already integer
            emitLine("ftst  $FP_ACC")
            emitLine("fbgt  $posLabel")                // if >0, need to add 1
            emitLine("bra  $doneLabel")
            emitLabel(posLabel)
            emitLine("fadd.s  #1.0, $FP_SRC")
            emitLine("bra  $doneLabel")
            emitLabel(isIntLabel)
            // dst already holds the integer (from fintrz)
            emitLabel(doneLabel)
            emitFmoveFloat(FP_SRC, floatOperand(dst))
        }

        Opcode.FCOMP -> {
            val dstReg = insn.requireIntDest().intNumber
            val fr1 = insn.requireFloatSourceA().floatNumber
            val fr2 = insn.requireSrcB().floatNumber
            val eqLabel = makeLabel("fcomp_eq")
            val doneLabel = makeLabel("fcomp_done")
            val gtLabel = makeLabel("fcomp_gt")
            invalidateD0Cache()
            emitFmoveFloat(floatOperand(fr1), FP_ACC)
            emitFloatOpSrc("fcmp", floatOperand(fr2), FP_ACC)
            emitLine("fbeq  $eqLabel")
            emitLine("fbgt  $gtLabel")
            val acc = directDataDst(dstReg, IRDataType.BYTE)
            if (acc != null) {
                emitLine("moveq  #-1, $acc")
                emitLine("bra  $doneLabel")
                emitLabel(gtLabel)
                emitLine("moveq  #1, $acc")
                emitLine("bra  $doneLabel")
                emitLabel(eqLabel)
                emitLine("moveq  #0, $acc")
                emitLabel(doneLabel)
                invalidateD0CacheForSlot(dstReg)
            } else {
                emitLine("moveq  #-1, $SCRATCH_D0")
                emitLine("bra  $doneLabel")
                emitLabel(gtLabel)
                emitLine("moveq  #1, $SCRATCH_D0")
                emitLine("bra  $doneLabel")
                emitLabel(eqLabel)
                emitLine("moveq  #0, $SCRATCH_D0")
                emitLabel(doneLabel)
                emitStoreD0(dstReg, IRDataType.BYTE)
            }
        }

        Opcode.LOADHFACZERO, Opcode.LOADHFACONE, Opcode.STOREHFACZERO, Opcode.STOREHFACONE ->
            error("${insn.opcode} should have been handled by translateLoadStore")

        else -> error("Unknown control opcode: ${insn.opcode}")
    }
}

/**
 * The 68000 has no nonprivileged instruction that reads or writes the CCR, so PUSHST/POPST cannot
 * be implemented on it. Reports a clean compile error (or throws without an error reporter) and
 * returns true when the instruction must be skipped.
 */
private fun AsmGen.statusFlagsUnsupportedOn68000(op: String): Boolean {
    if(program.options.compTarget.cpu != CpuType.M68000)
        return false
    val msg = "the 68000 cpu cannot save/restore the status bits with a nonprivileged instruction, " +
        "which the '$op' IR instruction needs (status flag values or carry-dependent expressions). " +
        "Compile for 68010 or higher (amiga1200, qemu68k) or change the code so that the status flags don't have to be preserved"
    if(errors == null)
        error(msg)
    errors.err(msg, currentSubPosition)
    return true
}

// === CALL translation with argument handling ===

private data class HardwareRegisterMove(var source: String, val target: String, val type: IRDataType)

private fun AsmGen.emitHardwareRegisterMove(source: String, target: String, type: IRDataType) {
    // The cycle save is a longword; select the low byte or word in big-endian stack order.
    val sourceOperand = if (source == "(sp)") when (type) {
        IRDataType.BYTE -> "3(sp)"
        IRDataType.WORD -> "2(sp)"
        else -> source
    } else source
    if (target.startsWith("a") && type in setOf(IRDataType.LONG, IRDataType.POINTER))
        emitLine("movea.l  $sourceOperand,$target")
    else
        emitLine("move${dtSuffix(type)}  $sourceOperand,$target")
}

private fun AsmGen.scheduleHardwareRegisterMoves(moves: List<HardwareRegisterMove>, unavailableRegisters: Set<String>) {
    val pending = moves.map { it.copy() }.toMutableList()
    // D0/D1 are outside the allocator pool; use one only if this call does not need it.
    val scratch = listOf("d0", "d1").firstOrNull { it !in unavailableRegisters }
    var stackTemporary = false

    while (pending.isNotEmpty()) {
        // Emit a move once its destination no longer holds another pending source.
        val ready = pending.indexOfFirst { move ->
            pending.none { it.source.equals(move.target, ignoreCase = true) }
        }
        if (ready >= 0) {
            val move = pending.removeAt(ready)
            emitHardwareRegisterMove(move.source, move.target, move.type)
            if (stackTemporary && pending.none { it.source == "(sp)" }) {
                emitLine("lea  4(sp),sp")
                stackTemporary = false
            }
            continue
        }

        val source = pending.first().source
        if (scratch != null) {
            emitLine("move.l  $source,$scratch")
            pending.filter { it.source.equals(source, ignoreCase = true) }.forEach { it.source = scratch }
        } else {
            check(!stackTemporary) { "cyclic hardware-register arguments require a second stack temporary" }
            emitLine("move.l  $source,-(sp)")
            pending.filter { it.source.equals(source, ignoreCase = true) }.forEach { it.source = "(sp)" }
            stackTemporary = true
        }
    }
}

private fun AsmGen.emitCallArguments(
    callSite: CallSite,
    fnLabel: String? = null,
    forwardedImmediateCall: ImmediateCallOptimization? = null,
    paramNameFor: (Int) -> String? = { null }
) {
    // Emit non-constant arguments first, then constant immediates just before the call to avoid clobbering.
    val forwardedRegs = forwardedImmediateCall?.loads?.keys ?: emptySet()
    fun slotTargetReg(arg: CallArgument): String? {
        val slot = (arg.location as? CallLocation.HardwareRegister)?.slot ?: return null
        return m68kSlotRegister(slot)
    }
    fun sourcePhysReg(arg: CallArgument): String? {
        val regSource = arg.source as? RegisterCallSource ?: return null
        return regAllocation[regSource.register.register]
    }
    fun isM68kRegister(register: String): Boolean =
        register.length == 2 && register[0].lowercaseChar() in setOf('d', 'a') && register[1] in '0'..'7'

    val scheduledArguments = mutableSetOf<Int>()
    val registerMoves = mutableListOf<HardwareRegisterMove>()
    for ([index, arg] in callSite.arguments.withIndex()) {
        if (arg.source !is RegisterCallSource) continue
        if (arg.registerSource.register in forwardedRegs || arg.registerSource.isFloat) continue
        val target = slotTargetReg(arg) ?: continue
        if (!isM68kRegister(target)) continue
        val source = sourcePhysReg(arg) ?: continue
        if (!isM68kRegister(source)) continue
        scheduledArguments.add(index)
        if (!source.equals(target, ignoreCase = true))
            registerMoves.add(HardwareRegisterMove(source, target, arg.registerSource.type))
    }
    val unavailableScratchRegisters = buildSet {
        registerMoves.forEach {
            add(it.source.lowercase())
            add(it.target.lowercase())
        }
        callSite.arguments.mapNotNull(::sourcePhysReg).forEach { add(it.lowercase()) }
    }

    val preEmittedArguments = mutableSetOf<Int>()
    for ([index, arg] in callSite.arguments.withIndex()) {
        if (arg.location is CallLocation.HardwareRegister) continue
        if (arg.source !is RegisterCallSource) continue
        if (arg.registerSource.register in forwardedRegs) continue
        translateArgument(arg, fnLabel, forwardedImmediateCall, paramNameFor(index), index)
        preEmittedArguments.add(index)
    }

    // Address-slot arguments staged through a data register (or reloaded from memory)
    // must move before any data-slot load: an earlier-indexed data load would otherwise
    // destroy the staged value first (e.g. a pointer staged in D2 bound for A1, with x2's
    // slot also D2). Hoisted moves only write their own slot and movea leaves CCR alone,
    // so this preserves every working order; skip any argumentTuple whose target is read by a
    // later argumentTuple.
    val hoisted = mutableSetOf<Int>()
    for ([index, arg] in callSite.arguments.withIndex()) {
        if (index in scheduledArguments || index in preEmittedArguments) continue
        // Only staged register reads need hoisting; immediates read nothing.
        // Stack-slot pushes keep their order (layout!), other locations too.
        val regSource = arg.source as? RegisterCallSource ?: continue
        if (regSource.register.register in forwardedRegs) continue
        val target = slotTargetReg(arg) ?: continue
        if (!target.lowercase().startsWith("a")) continue
        if (registerMoves.any { it.source.equals(target, ignoreCase = true) }) continue
        val source = sourcePhysReg(arg)
        if (source != null && !source.lowercase().startsWith("d")) continue
        val targetReadLater = ((index + 1) until callSite.arguments.size).any { later ->
            sourcePhysReg(callSite.arguments[later])?.lowercase() == target.lowercase()
        }
        if (!targetReadLater) hoisted.add(index)
    }
    for (index in hoisted)
        translateArgument(callSite.arguments[index], fnLabel, forwardedImmediateCall, paramNameFor(index), index)
    scheduleHardwareRegisterMoves(registerMoves, unavailableScratchRegisters)
    for ([index, arg] in callSite.arguments.withIndex()) {
        if (index in hoisted || index in scheduledArguments || index in preEmittedArguments) continue
        if (arg.source is RegisterCallSource && arg.registerSource.register in forwardedRegs) continue
        translateArgument(arg, fnLabel, forwardedImmediateCall, paramNameFor(index), index)
    }
    for ([index, arg] in callSite.arguments.withIndex()) {
        if (arg.source !is RegisterCallSource || arg.registerSource.register !in forwardedRegs) continue
        translateArgument(arg, fnLabel, forwardedImmediateCall, paramNameFor(index), index)
    }
}

private fun AsmGen.translateCall(fnLabel: String, callSite: CallSite, forwardedImmediateCall: ImmediateCallOptimization? = null) {
    if (fnLabel == "sys.memcopy" && emitInlineMemcopyCall(callSite, forwardedImmediateCall))
        return

    val paramNames = program.allSubs().find { it.label == fnLabel }?.parameters?.map { it.name } ?: emptyList()
    fun paramNameFor(index: Int): String? =
        paramNames.getOrNull(index)?.substringAfterLast('.')?.removePrefix("p8v_")
    emitCallArguments(callSite, fnLabel, forwardedImmediateCall, ::paramNameFor)

    // Check if this call targets an inline asmsub — emit its body directly instead of jsr
    val inlineTarget = program.allAsmSubs().find { it.label == fnLabel && it.isInline }
    if (inlineTarget != null) {
        emitRaw(inlineTarget.asmChunk.assembly)
    } else {
        // PC-relative call; vasm picks the optimal size and falls back to jsr if out of range
        emitLine("bsr  $fnLabel")
    }

    // caller cleanup of the all-stack argument area (each argument was pushed into its own word-packed slot)
    val pushedSlots = callSite.arguments.count { it.location is CallLocation.FrameSlot }
    if (pushedSlots > 0) {
        val totalSize = callSite.arguments
            .filter { it.location is CallLocation.FrameSlot }
            .sumOf { incomingSlotSize(it.source.type, target) }
        val needsCcr = callSite.results.any { it.location is CallLocation.StatusFlag }
        when {
            // addq is compact but updates CCR; lea preserves it so status-flag returns stay visible.
            totalSize in 1..8 && !needsCcr -> emitLine("addq.l  #$totalSize,sp")
            else -> emitLine("lea  $totalSize(sp),sp")
        }
    }

    // Skip status flag returns (IR branch pattern) and, in multi-assign, slot returns (LOADHR would clobber flags).
    val isMultiReturn = callSite.results.size > 1
    for (ret in callSite.results) {
        if (ret.location is CallLocation.StatusFlag)
            continue
        if (isMultiReturn)
            continue
        translateReturnValue(ret)
    }
}

private fun AsmGen.emitInlineMemcopyCall(callSite: CallSite, forwardedImmediateCall: ImmediateCallOptimization?): Boolean {
    if (callSite.arguments.size != 3) return false
    val fwd = forwardedImmediateCall
    val srcArg = callSite.arguments[0]
    val tgtArg = callSite.arguments[1]
    val countArg = callSite.arguments[2]
    // size must be a constant immediate (either directly or forwarded); non-constant -> always call
    val count = when (countArg.source) {
        is ImmediateCallSource -> countArg.immediateSource.integerValue
        is RegisterCallSource -> fwd?.loads?.get(countArg.registerSource.register)?.immediate?.integerValue
    } ?: return false
    if (count <= 0) return true

    // Only .w/.l when both pointers are provably aligned; computed addresses fall back to byte copies.
    fun immediateIntegerValue(arg: CallArgument): Int? = when (arg.source) {
        is ImmediateCallSource -> arg.immediateSource.integerValue
        is RegisterCallSource -> fwd?.loads?.get(arg.registerSource.register)?.immediate?.integerValue
    }
    val srcImm = immediateIntegerValue(srcArg)
    val tgtImm = immediateIntegerValue(tgtArg)
    val bothEven = srcImm != null && tgtImm != null && srcImm % 2 == 0 && tgtImm % 2 == 0
    val bothLongAligned = srcImm != null && tgtImm != null && srcImm % 4 == 0 && tgtImm % 4 == 0
    val useLong = bothLongAligned && count % 4 == 0
    val useWord = bothEven && count % 2 == 0
    // Heuristics: inline small copies, dbra loop for the medium range; memcopy/CopyMem wins for large ones.
    val threshold = when {
        useLong -> 64
        useWord -> 32
        else -> 16
    }
    if (count > threshold) return false
    // Load pointers into a0/a1 (benefit from forwarded immediates)
    translateArgument(srcArg, "sys.memcopy", fwd)
    translateArgument(tgtArg, "sys.memcopy", fwd)
    // count is constant, no need to load d0
    // For larger small counts a dbra loop is smaller than unrolled moves (~10 bytes setup vs ~5 moves).
    val unrolledLimit = 5
    when {
        useLong -> {
            val longs = count / 4
            emitRaw("        ; inline memcopy $count bytes as $longs longwords")
            if (longs <= unrolledLimit) {
                repeat(longs) { emitLine("move.l  ($SCRATCH_A0)+,($SCRATCH_A1)+") }
            } else {
                emitInlineCopyLoop(longs, 4)
            }
        }
        useWord -> {
            val words = count / 2
            emitRaw("        ; inline memcopy $count bytes as $words words")
            if (words <= unrolledLimit) {
                repeat(words) { emitLine("move.w  ($SCRATCH_A0)+,($SCRATCH_A1)+") }
            } else {
                emitInlineCopyLoop(words, 2)
            }
        }
        else -> {
            emitRaw("        ; inline memcopy $count bytes")
            if (count <= unrolledLimit) {
                repeat(count) { emitLine("move.b  ($SCRATCH_A0)+,($SCRATCH_A1)+") }
            } else {
                emitInlineCopyLoop(count, 1)
            }
        }
    }
    return true
}

private fun AsmGen.emitInlineCopyLoop(iterations: Int, size: Int) {
    val loopLabel = makeLabel("memcpy_inline")
    val moveInsn = when (size) {
        4 -> "move.l"
        2 -> "move.w"
        else -> "move.b"
    }
    // dbra executes iterations+1 times for a start value of iterations,
    // so preload iterations-1.
    emitLine("moveq  #${iterations - 1}, $SCRATCH_D0")
    emitLabel(loopLabel)
    emitLine("$moveInsn  ($SCRATCH_A0)+,($SCRATCH_A1)+")
    emitLine("dbra  $SCRATCH_D0,$loopLabel")
}

private fun AsmGen.translateArgument(
    arg: CallArgument,
    fnLabel: String? = null,
    forwardedImmediateCall: ImmediateCallOptimization? = null,
    paramName: String? = null,
    argIndex: Int = -1
) {
    // If the argument has a calling convention slot, load it into that hardware register
    val slot = (arg.location as? CallLocation.HardwareRegister)?.slot
    if (slot != null) {
        val hwReg = m68kSlotRegister(slot)
        when (arg.source) {
            is ImmediateCallSource -> emitImmediateToHardwareRegister(arg.immediateSource, hwReg)
            is RegisterCallSource -> {
                val argReg = arg.registerSource
                val forwarded = forwardedImmediateCall?.loads?.get(argReg.register)
                if (argReg.isFloat) {
                    if (forwarded != null) {
                        emitFloadConstantTo(hwReg, forwarded.requireImmediateFloat())
                    } else {
                        emitFmoveFloat(floatOperand(argReg.floatNumber), hwReg)
                    }
                } else {
                    if (forwarded != null) {
                        emitImmediateToHardwareRegister(forwarded.requireImmediate(), hwReg)
                    } else {
                        val source = operand(argReg.intNumber)
                        if (hwReg.startsWith("a") && argReg.type in setOf(IRDataType.LONG, IRDataType.POINTER)) {
                            // loading a pointer into an address register; movea.l is the proper form and skips the +0 offset
                            emitLine("movea.l  ${source.removeSuffix("+0")}, $hwReg")
                        } else {
                            val s = dtSuffix(argReg.type)
                            emitLine("move$s  $source, $hwReg")
                        }
                    }
                }
            }
        }
    } else {
        // Immediate arguments are only supported for hardware-register locations.
        require(arg.source is RegisterCallSource) { "immediate call argument requires a hardware register location: $arg" }
        val argReg = arg.registerSource

        // Stack argument: push into the parameter's word-packed slot, landing at the slot's base byte.
        if (arg.location is CallLocation.FrameSlot) {
            val directMemory = if (argIndex >= 0) forwardedImmediateCall?.directMemoryPushes?.get(argIndex) else null
            if (directMemory != null) {
                val target = resolveMemory(directMemory)
                val comment = when (argReg.type) {
                    IRDataType.BYTE -> (if (paramName != null) "$paramName " else "") + "(note: pushed as a word)"
                    else -> paramName.orEmpty()
                }
                emitLine("move${dtSuffix(argReg.type)}  $target,-(sp)", comment)
                return
            }
            val immediatePush = if (argIndex >= 0) forwardedImmediateCall?.immediateStackPushes?.get(argIndex) else null
            if (immediatePush is ImmediateOperand.Integer || immediatePush is ImmediateOperand.SymbolAddress) {
                val comment = when (argReg.type) {
                    IRDataType.BYTE -> (if (paramName != null) "$paramName " else "") + "(note: pushed as a word)"
                    else -> paramName.orEmpty()
                }
                if (immediatePush is ImmediateOperand.Integer) {
                    emitLine("move${dtSuffix(argReg.type)}  #${immediatePush.value},-(sp)", comment)
                } else if (immediatePush is ImmediateOperand.SymbolAddress) {
                    val resolved = resolveSymbolRef(immediatePush.symbol)
                    val addr = if (immediatePush.offset != 0) "$resolved+${immediatePush.offset}" else resolved
                    emitLine("pea  $addr", comment)
                }
                return
            }
            if (argReg.isFloat) {
                // the FPU has no absolute-long addressing mode, so the value travels via fp0; the push reserves the slot
                emitFmoveFloat(floatOperand(argReg.floatNumber), FP_ACC)
                emitLine("fmove.s  $FP_ACC,-(sp)", paramName.orEmpty())
            } else {
                when (argReg.type) {
                    IRDataType.BYTE ->
                        // on the stack pointer a byte predecrement steps by 2, so this reserves the 2-byte slot in one go
                        emitLine("move.b  ${operand(argReg.intNumber)},-(sp)",
                            (if (paramName != null) "$paramName " else "") + "(note: pushed as a word)")
                    // a 2-byte predecrement push reserves and stores the word slot in one instruction
                    IRDataType.WORD ->
                        emitLine("move.w  ${operand(argReg.intNumber)},-(sp)", paramName.orEmpty())
                    // longs and pointers fill the whole slot, so reserve and store in one push
                    else -> emitLine("move.l  ${operand(argReg.intNumber)},-(sp)", paramName.orEmpty())
                }
            }
            return
        }
        // Store to the callee's parameter variable (if this is a named param)
        val paramName = (arg.location as? CallLocation.ParameterMemory)?.name.orEmpty()
        if (paramName.isNotEmpty() && fnLabel != null) {
            val target = fixNameSymbols("$fnLabel.$paramName")
            if (argReg.isFloat) {
                emitFmoveFloat(floatOperand(argReg.floatNumber), FP_ACC)
                emitLine("fmove.s  $FP_ACC, $target")
            } else {
                val s = dtSuffix(argReg.type)
                emitLine("move$s  ${operand(argReg.intNumber)}, $target")
            }
        }
    }
}

private fun AsmGen.emitImmediateToHardwareRegister(immediate: ImmediateOperand, hwReg: String) {
    when (immediate) {
        is ImmediateOperand.FloatValue -> emitFloadConstantTo(hwReg, immediate.value)
        is ImmediateOperand.SymbolAddress -> {
            val addr = if (immediate.offset != 0) "#${immediate.symbol}+${immediate.offset}" else "#${immediate.symbol}"
            // address registers only accept movea/suba, not clr or moveq
            if (hwReg.startsWith("a")) {
                emitLine("movea.l  $addr, $hwReg")
            } else {
                val s = dtSuffix(immediate.type)
                emitLine("move$s  $addr, $hwReg")
            }
        }
        is ImmediateOperand.Integer -> {
            val value = immediate.value
            val s = dtSuffix(immediate.type)
            if (hwReg.startsWith("a")) {
                // address registers only accept movea/suba, not clr or moveq
                when (value) {
                    0 -> emitLine("suba.l  $hwReg, $hwReg")
                    else -> emitLine("movea.l  #$value, $hwReg")
                }
            } else {
                // moveq is faster than clr on a data register with identical flags;
                // the full-long clear is a safe superset for byte/word arguments.
                if (value == 0)
                    emitLine("moveq  #0, $hwReg")
                else {
                    // use moveq (2 bytes, 4 cycles) when the value fits its signed 8-bit range; bytes 128-255 map to -128..-1
                    val moveqValue = if (immediate.type == IRDataType.BYTE && value in 128..255) value - 256 else value
                    if (moveqValue in -128..127)
                        emitLine("moveq  #$moveqValue, $hwReg")
                    else
                        emitLine("move$s  #$value, $hwReg")
                }
            }
        }
    }
}

private fun AsmGen.translateReturnValue(ret: CallResult) {
    // Status flag returns are handled by the IR's branch pattern; emitting Scc here would clobber the flags.
    if (ret.location is CallLocation.StatusFlag)
        return

    val destination = ret.destination ?: return

    // Otherwise, return value is in a hardware register
    val slot = (ret.location as? CallLocation.HardwareRegister)?.slot
    if (slot != null) {
        val hwReg = m68kSlotRegister(slot)
        if (destination.isFloat) {
            // the vreg already lives in its slot register: no move needed.
            if (floatOperand(destination.floatNumber) == hwReg)
                return
            emitFmoveFloat(hwReg, floatOperand(destination.floatNumber))
        } else {
            // the vreg already lives in its slot register: no move needed.
            if (operand(destination.intNumber) == hwReg)
                return
            emitMoveToIntRegister(hwReg, destination.intNumber, destination.type)
        }
    } else {
        // Default: return value in d0; all non-float returns use data registers, explicit @A0 serves hot paths.
        if (destination.isFloat) {
            emitFmoveFloat(FP_ACC, floatOperand(destination.floatNumber))
        } else {
            emitStoreD0(destination.intNumber, destination.type)
        }
    }
}

// === Slot to M68k hardware register mapping ===

// Slots 0..7 are the 6502/cx16-style scalar registers (A, X, Y, AX, AY, XY, FAC1, FAC2) used by
// target-independent builtins (e.g. divmod returns its quotient in AY); map them onto distinct
// M68k hardware registers so the backend can emit code for them.
fun m68kSlotRegister(slot: CallingConventionSlot): String = M68kRegisterConvention.fixedRegister(slot)
