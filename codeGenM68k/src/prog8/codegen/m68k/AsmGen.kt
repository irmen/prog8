package prog8.codegen.m68k

import prog8.code.assembly.assemblerCommandComment
import prog8.code.core.*
import prog8.code.sanitize
import prog8.code.target.Amiga1200Target
import prog8.code.target.Amiga500Target
import prog8.codegen.intermediate.findPrunedReferencesInBackendAsm
import prog8.codegen.intermediate.isStripUnusedActive
import prog8.intermediate.*
import kotlin.math.max

internal const val FP_ACC = "fp0"   // primary FPU scratch / accumulator
internal const val FP_SRC = "fp1"   // secondary FPU scratch / source operand

// Scratch registers: permanently reserved translator scratch. These never hold an
// allocated vreg; route all references through these constants so the scratch
// set is explicit and auditable.
internal const val SCRATCH_D0 = "d0"
internal const val SCRATCH_D1 = "d1"
internal const val SCRATCH_A0 = "a0"
internal const val SCRATCH_A1 = "a1"
internal const val SCRATCH_FP0 = "fp0"
internal const val SCRATCH_FP1 = "fp1"

// dbra down counter of an IRLoopChunk; it holds a live value throughout the loop body.
internal const val LOOP_COUNTER = "d7"

// Allocatable (callee-saved) register pools, shared by allocator and codegen.
internal val ALLOCATABLE_DATA_REGS = listOf("d2", "d3", "d4", "d5", "d6")
internal val ALLOCATABLE_ADDR_REGS = listOf("a2", "a3", "a4", "a6")
internal val ALLOCATABLE_FP_REGS = listOf("fp2", "fp3", "fp4", "fp5", "fp6", "fp7")

/**
 * Single source of truth for the m68k register convention, shared by allocator and codegen.
 * Codegen scratch is d0/d1/a0/a1/fp0/fp1; [LOOP_COUNTER] holds the live counter of an IRLoopChunk,
 * so generated code changes it freely and any call may clobber it.
 * a5 is the frame pointer, a6 the AmigaOS library base, a7 the hardware stack pointer.
 */
object M68kRegisterConvention {
    val CALLER_SAVED = setOf(SCRATCH_D0, SCRATCH_D1, SCRATCH_A0, SCRATCH_A1, SCRATCH_FP0, SCRATCH_FP1)
    /** Registers that must never hold a vreg; this is not the caller/callee-saved split. */
    val RESERVED = CALLER_SAVED + setOf(LOOP_COUNTER, "a5", "a6", "a7")

    /** Registers that must never hold a vreg on [target]; a6 is the AmigaOS library base on the Amiga targets only. */
    fun reservedRegisters(target: ICompilationTarget): Set<String> =
        if (target.name == Amiga500Target.NAME || target.name == Amiga1200Target.NAME) RESERVED else RESERVED - "a6"
    const val RETURN_INT = "d0"
    const val RETURN_FLOAT = "fp0"
    // The assembler-visible symbol for an IR label.
    fun asmSymbolName(name: String): String {
        var n = name.replace("::", "_")
        // Vasm reads a trailing ".b"/".w" etc as a size extension, so mangle a last dot that introduces one.
        val lastDot = n.lastIndexOf('.')
        if (lastDot != -1 && lastDot < n.length - 1) {
            val suffix = n.substring(lastDot + 1)
            if (suffix.length == 1 && suffix.lowercase() in setOf("b", "w", "l", "s", "q", "d", "x", "p")) {
                n = n.substring(0, lastDot) + "_" + suffix
            }
        }
        return n
    }

    // Canonical name of a fixed calling-convention slot (asmsub/extsub arg and result slots).
    fun fixedRegister(slot: CallingConventionSlot): String = when (slot.value) {
        in 0..7 -> error("slots 0-7 should never be used on the M68K they are 6502 cpu registers")
        in 10..17 -> "d${slot.value - 10}"
        in 18..24 -> "a${slot.value - 18}"
        in 25..32 -> "fp${slot.value - 25}"
        else -> error("unknown calling convention slot: $slot")
    }
}

/**
 * The virtual register that an instruction writes into its primary destination slot,
 * but only when that slot is a pure definition (not a read-modify-write). This is the
 * "defining write" used by the call-argument forwarding analysis.
 */
internal fun IRInstruction.exclusiveDestination(): VirtualRegister? =
    dest?.takeIf { it.direction == OperandDirection.DEF }?.register

/**
 * The immediate value a LOAD instruction puts into [register], or null when this
 * instruction isn't a plain immediate load of that register. Symbol addresses are
 * not forwardable, only plain integer and float constants are.
 */
internal fun IRInstruction.forwardableImmediateFor(register: VirtualRegister, type: IRDataType): ImmediateOperand? {
    if (opcode != Opcode.LOAD || this.type != type || exclusiveDestination() != register)
        return null
    return when (immediate) {
        is ImmediateOperand.Integer -> if (register.isFloat) null else immediate
        is ImmediateOperand.FloatValue -> if (register.isFloat) immediate else null
        else -> null
    }
}

/**
 * Describes an atomic immediate-argument forwarding opportunity for one call.
 *
 * [loads] holds the contiguous run of immediate LOAD instructions that directly
 * precede the call (scanned backwards until a non-immediate-LOAD instruction).
 * It may contain registers that are NOT call arguments.
 * For every call argument register, the loaded immediate value is forwarded
 * directly into the argument's hardware register instead of going through the
 * register file. That is move #imm,dX instead of move p8_regfile+N,dX, and
 * fmovecr or a const-pool load into fpX instead of moving through p8_fregfile.
 *
 * [deadRegisters] are the registers from [loads] that are not read anywhere
 * else in the subroutine; their only use is the forwarded call argument, so
 * their register-file stores are omitted entirely. This can also remove
 * stores for registers that are not call arguments at all.
 *
 * The read check covers the subroutine's whole flattened instruction list
 * rather than only the part after the call (see `isRegisterReadElsewhere`),
 * so it is independent of control flow and remains sound in the presence of
 * backward branches (loops) and arbitrary branch targets. Suppression is
 * disabled for subroutines containing inline assembly chunks that can read
 * virtual registers, because those reads are invisible to the analysis
 * (see `canSuppressDeadStores`); the immediate forwarding itself does not
 * depend on liveness and is still applied in those cases.
 */
internal data class ImmediateCallOptimization(
    val loads: Map<VirtualRegister, IRInstruction>,
    val deadRegisters: Set<VirtualRegister>,
    val directMemoryPushes: Map<Int, MemoryReference> = emptyMap(),
    val deadPushLoads: List<IRInstruction> = emptyList(),
    val immediateStackPushes: Map<Int, ImmediateOperand> = emptyMap()
)

/**
 * Returns the 68881 fmovecr ROM constant encoding for common float values
 * (from the Motorola MC68881/MC68882 User's Manual Table 4-2),
 * or null if the value is not a native constant and must go through the constant pool.
 *
 * This lets the codegen emit a single `fmovecr #imm, fpN` instruction instead of
 * loading from the constant pool (lea + fmove.s).
 */
internal fun nativeFloatConst(value: Double): String? = when (value) {
    0.0 -> $$"$0f"               // 0.0
    1.0 -> $$"$32"               // 10^0 = 1.0
    10.0 -> $$"$33"              // 10^1
    100.0 -> $$"$34"             // 10^2
    10000.0 -> $$"$35"           // 10^4
    1.0e8 -> $$"$36"             // 10^8
    1.0e16 -> $$"$37"            // 10^16
    1.0e32 -> $$"$38"            // 10^32
    1.0e64 -> $$"$39"            // 10^64
    1.0e128 -> $$"$3a"           // 10^128
    1.0e256 -> $$"$3b"           // 10^256
    1.0e512 -> $$"$3c"           // 10^512
    kotlin.math.PI -> $$"$00"    // pi
    kotlin.math.E -> $$"$0c"     // e
    kotlin.math.ln(2.0) -> $$"$30"        // ln(2)
    kotlin.math.ln(10.0) -> $$"$31"       // ln(10)
    kotlin.math.log10(kotlin.math.E) -> $$"$0d"   // log2(e)
    kotlin.math.log10(2.0) -> $$"$0b"     // log10(2)
    kotlin.math.log10(kotlin.math.E) -> $$"$0e"   // log10(e)
    else -> null
}

/**
 * M68k codegen.
 * Targeting the QEMU M68k 'virt' system simulator.
 * For more info and a fully working example kernal assembly source as reference, see the documentation in the 'docs' directory of this module!
 *
 * Calling convention: follows the Prog8 calling convention as described in the docs.
 * There is NO stack handling involved in the calling convention (the CPU stack holds only return addresses from jsr/rts).
 * Arguments are put into the subroutine's parameter variables (BSS) by the caller before the jsr.
 * For asmsub/extsub calls with hardware register slots, the argument is loaded into the mapped register (D0-D2, FP0-FP1)
 * instead. Return values are passed via virtual registers mapped back to the caller's result register.
 */

internal class AsmGen(val program: IRProgram, internal val target: ICompilationTarget, internal val errors: IErrorReporter? = null) {
    private val output = StringBuilder()
    private val regsUsed by lazy { program.registersUsed() }
    // Current subroutine's vreg -> physical-register mapping. Vreg numbers are
    // reused across subroutines, so emitSubroutine swaps in that sub's map from
    // regAllocationBySub on entry and clears it on exit.
    internal val regAllocation: MutableMap<VirtualRegister, String> = mutableMapOf()
    // Authoritative per-subroutine allocation maps from the allocator.
    internal var regAllocationBySub: Map<IRSubroutine, Map<VirtualRegister, String>> = emptyMap()
    // Widths of the current subroutine's vregs: numbers may be reused with
    // different types across subroutines, so the program-wide intRegTypes map
    // cannot answer this. Empty outside subroutines.
    private var currentSubRegTypes: Map<RegisterNum, IRDataType> = emptyMap()

    internal var calleeSavedBySub: Map<IRSubroutine, Set<String>> = emptyMap()
    // Per-call-site fixed-register boundary metadata, keyed by subroutine and
    // call ordinal. Consumed by call-boundary handling (reserved-slot wrappers);
    // the allocator already enforces it during coloring.
    internal var callSiteEffects: Map<IRSubroutine, Map<Int, M68kRegisterAllocator.CallSiteRegisterEffects>> = emptyMap()
    // callee-saved registers used by the subroutine currently being emitted (for its epilogue)
    internal var currentSubCalleeSaved: Set<String> = emptySet()
    // source position of the subroutine currently being emitted, for codegen diagnostics
    internal var currentSubPosition: Position = Position.DUMMY

    // Scratch and reserved registers must never hold an allocated vreg: SCRATCH_* are permanent
    // translator scratch, d7 is the repeat-loop counter, a5 the frame pointer, a6 the AmigaOS
    // library base (on the Amiga targets only), a7 the hardware stack pointer.
    private val nonAllocatableRegs = M68kRegisterConvention.reservedRegisters(target)

    private fun assertAllocatable(phys: String?) {
        if (phys != null && phys.lowercase() in nonAllocatableRegs)
            error("allocator assigned a vreg to non-allocatable register $phys")
    }
    internal val cpu get() = target.cpu

    companion object {
        const val REGFILE_LABEL = "p8_regfile"
        const val FLOAT_REGFILE_LABEL = "p8_fregfile"
        // frames larger than this are reported with an INFO message; deep recursion multiplies the frame per call
        const val LARGE_FRAME_SIZE = 512
        // consecutive STOREZM LONG frame stores from which a dbra clear loop is smaller than straight clr.l
        const val ZERO_CLEAR_LOOP_THRESHOLD = 16
    }

    init {
        require(target.cpu.is68k) { "M68k codegen requires M680x0 cpu, got ${target.cpu}" }
    }

    private var labelSeqCounter = 0
    private var lastSourceLine = -1
    private var loopNestingDepth = 0
    val dataFloatConstants = mutableListOf<Pair<String, Double>>()

    // -------------------------------------------------------------------------
    // D0 reload cache: skips a `move mem,d0` reload when d0 already holds the same vreg and type; only
    // unallocated (spilled/regfile) operands benefit. CCR invariant: `move.x mem,d0` DOES set N/Z (only
    // movea leaves CCR alone), so this is sound only while no emitted sequence consumes those flags -
    // any write to d0 or the cached slot, and every branch target, MUST invalidate.
    // -------------------------------------------------------------------------
    private var d0CacheReg: Int = -1          // -1 means empty
    private var d0CacheType: IRDataType? = null

    fun invalidateD0Cache() {
        d0CacheReg = -1
        d0CacheType = null
    }

    fun invalidateD0CacheForSlot(reg: Int) {
        if (d0CacheReg == reg)
            invalidateD0Cache()
    }

    // Invalidate the cache when a memory operand that may be a register-file
    // slot is written directly (e.g. addq #1, p8_regfile+N). Variables that
    // are not part of the register file are ignored.
    fun invalidateD0CacheForAddress(address: String) {
        if (!address.startsWith(REGFILE_LABEL))
            return
        val suffix = address.removePrefix(REGFILE_LABEL)
        val offset = when {
            suffix.isEmpty() -> 0
            suffix.startsWith("+") -> suffix.removePrefix("+").toIntOrNull() ?: return
            else -> return
        }
        val reg = regNumForOffset(offset) ?: return
        invalidateD0CacheForSlot(reg)
    }

    // Load a virtual register into d0, skipping the move if d0 already holds
    // the same register at the same type. The type matters because a byte load
    // may leave stale upper bits that a later long consumer cannot trust.
    fun emitLoadD0(reg: Int, type: IRDataType) {
        if (d0CacheReg == reg && d0CacheType == type)
            return
        val source = if (VirtualRegister.int(reg) in regAllocation) operand(reg) else regAddr(reg)
        emitLine("move${dtSuffix(type)}  $source, $SCRATCH_D0")
        d0CacheReg = reg
        d0CacheType = type
    }

    // Store d0 to a virtual register and update the cache to reflect that d0
    // still holds that value.
    fun emitStoreD0(reg: Int, type: IRDataType) {
        val physical = regAllocation[VirtualRegister.int(reg)]
        if (physical != null) {
            val destination = operand(reg)
            if (physical.startsWith("a"))
                emitLine("movea.l  $SCRATCH_D0, $destination")
            else
                emitLine("move${dtSuffix(type)}  $SCRATCH_D0, $destination")
        } else {
            emitLine("move${dtSuffix(type)}  $SCRATCH_D0, ${regAddr(reg)}")
        }
        d0CacheReg = reg
        d0CacheType = type
    }

    // Load from an arbitrary address into d0. If the address is a register-file
    // slot, use the cache; otherwise emit a direct move and clear the cache.
    fun emitLoadD0FromAddress(address: String, type: IRDataType) {
        val reg = regNumForAddress(address)
        if (reg != null) {
            emitLoadD0(reg, type)
        } else {
            invalidateD0Cache()
            emitLine("move${dtSuffix(type)}  $address, $SCRATCH_D0")
        }
    }

    // Load a value from an arbitrary address and zero-extend it into d0.
    // Clears d0 first so the upper bits are zero; this is shorter and faster
    // than loading and then masking on the 68000.
    fun emitLoadD0ZeroExtendedFromAddress(address: String, srcType: IRDataType) {
        invalidateD0Cache()
        if (address.contains(SCRATCH_D0)) {
            // the address indexes through d0, so clearing d0 first would destroy the index
            emitLine("move${dtSuffix(srcType)}  $address, $SCRATCH_D0")
            emitLine("and.l  #${if (srcType == IRDataType.BYTE) 255 else 65535}, $SCRATCH_D0")
            return
        }
        emitLine("moveq  #0, $SCRATCH_D0")
        emitLine("move${dtSuffix(srcType)}  $address, $SCRATCH_D0")
    }

    // Store d0 to an arbitrary address. If the address is a register-file slot,
    // update the cache; otherwise clear it.
    fun emitStoreD0ToAddress(address: String, type: IRDataType) {
        val reg = regNumForAddress(address)
        if (reg != null) {
            emitStoreD0(reg, type)
        } else {
            invalidateD0Cache()
            emitLine("move${dtSuffix(type)}  $SCRATCH_D0, $address")
        }
    }

    fun makeLabel(prefix: String): String {
        val label = "${prefix}_$labelSeqCounter"
        labelSeqCounter++
        return label
    }

    fun emitSourceComment(positions: List<Position>) {
        val pos = positions.firstOrNull { it != Position.DUMMY } ?: return
        if (pos.line == lastSourceLine) return
        lastSourceLine = pos.line
        val fileOnly = pos.file.substringAfterLast('/').substringAfterLast('\\')
        emitRaw("; source: $fileOnly:${pos.line}")
    }

    fun emitLine(code: String, comment: String = "") {
        val clean = normalizeInstruction(code.replace(", ", ","))
        output.append("    ")
        output.append(clean)
        if (comment.isNotEmpty()) {
            output.append("        ; ")
            output.append(comment)
        }
        output.appendLine()
    }

    /**
     * Normalize a generated instruction line to vasm mot idiom: lowercase mnemonic
     * + exactly two spaces before the operands. Only the mnemonic is touched:
     * operands may hold case-sensitive text (string literals in dc.b) and colons
     * (d1:d0 register pairs), which stay verbatim. Comment-only lines pass through.
     */
    private fun normalizeInstruction(line: String): String {
        val text = line.trim()
        if (text.isEmpty() || text.startsWith(';'))
            return text
        var label = ""
        var rest = text
        val colon = rest.indexOf(':')
        val space = rest.indexOfFirst { it.isWhitespace() }
        if (colon >= 0 && (space < 0 || colon < space)) {
            label = rest.substring(0, colon + 1)
            rest = rest.substring(colon + 1).trim()
            if (rest.isEmpty())
                return label
        }
        val split = rest.indexOfFirst { it.isWhitespace() }
        if (split < 0) {
            val mnemonic = rest.lowercase()
            return if (label.isEmpty()) mnemonic else "$label  $mnemonic"
        }
        val mnemonic = rest.substring(0, split).lowercase()
        val operands = rest.substring(split).trim()
        val instr = if (operands.isEmpty()) mnemonic else "$mnemonic  $operands"
        return if (label.isEmpty()) instr else "$label  $instr"
    }

    fun emitLabel(label: String) {
        output.appendLine()
        output.appendLine("$label:")
    }

    fun emitRaw(code: String) {
        output.appendLine(code)
    }

    // === stack frame context ===
    // true while emitting a subroutine that has a frame (local area and/or incoming argument
    // area); the return translation emits `unlk a5` before each rts when this is set.
    internal var frameActive = false
    internal var framePointerOmitted = false

    // the code chunks of the subroutine currently being emitted, to tell a jump that stays
    // inside it apart from one that leaves it
    private var currentSubChunks: Set<IRCodeChunkBase> = emptySet()
    private var previousInsn: IRInstruction? = null

    // Virtual registers of the subroutine being emitted, by register number -> frame offset.
    // A re-entrant subroutine (one that can have two live activations) keeps them per-activation in
    // its stack frame; every other subroutine uses the flat program-static register file.
    private var frameVregSlots: Map<Int, Int> = emptyMap()

    private fun frameVregAddr(reg: Int): String? = frameVregSlots[reg]?.let { "$it(a5)" }

    /** emits the frame teardown for the subroutine currently being translated, if it has a frame.
     *  Any callee-saved registers saved in the prologue are restored first. This is called on
     *  every genuine exit from the subroutine (returns and tail-jumps), so it is the single
     *  place that pairs the prologue's movem save and link a5. */
    internal fun emitFrameUnlk() {
        emitCalleeRestore()
        if (frameActive)
            emitLine("unlk  a5")
    }

    /** formats a set of data or address registers as a movem register list. */
    private fun movemRegList(regs: Set<String>): String {
        val d = regs.filter { it.startsWith("d") }.map { it.drop(1).toInt() }.sorted()
        val a = regs.filter { it.startsWith("a") }.map { it.drop(1).toInt() }.sorted()
        val parts = listOfNotNull(rangeList(d, "d"), rangeList(a, "a"))
        return parts.joinToString("/")
    }

    private fun rangeList(nums: List<Int>, prefix: String): String? {
        if (nums.isEmpty()) return null
        val parts = mutableListOf<String>()
        var start = nums[0]
        var prev = nums[0]
        for (n in nums.drop(1)) {
            if (n == prev + 1) {
                prev = n
            } else {
                parts += if (start == prev) "$prefix$start" else "$prefix$start-$prefix$prev"
                start = n
                prev = n
            }
        }
        parts += if (start == prev) "$prefix$start" else "$prefix$start-$prefix$prev"
        return parts.joinToString("/")
    }

    /** formats a set of floating-point registers as an fmovem register list. */
    private fun fmovemRegList(regs: Set<String>): String {
        val fp = regs.filter { it.startsWith("fp") }.map { it.drop(2).toInt() }.sorted()
        return rangeList(fp, "fp") ?: ""
    }

    /** emits the callee-saved register save (movem into the stack) for the current subroutine. */
    internal fun emitCalleeSave() {
        if (currentSubCalleeSaved.isEmpty()) return
        val cpuRegs = currentSubCalleeSaved.filterNot { it.startsWith("fp") }.toSet()
        val fpRegs = currentSubCalleeSaved.filter { it.startsWith("fp") }.toSet()
        if (cpuRegs.isNotEmpty())
            emitLine("movem.l  ${movemRegList(cpuRegs)}, -(sp)")
        if (fpRegs.isNotEmpty())
            emitLine("fmovem.x  ${fmovemRegList(fpRegs)}, -(sp)")
    }

    /** emits the callee-saved register restore (movem out of the stack) for the current subroutine.
     *  Called just before frame teardown / rts at every exit point. */
    internal fun emitCalleeRestore() {
        if (currentSubCalleeSaved.isEmpty()) return
        val cpuRegs = currentSubCalleeSaved.filterNot { it.startsWith("fp") }.toSet()
        val fpRegs = currentSubCalleeSaved.filter { it.startsWith("fp") }.toSet()
        if (fpRegs.isNotEmpty())
            emitLine("fmovem.x  (sp)+, ${fmovemRegList(fpRegs)}")
        if (cpuRegs.isNotEmpty())
            emitLine("movem.l  (sp)+, ${movemRegList(cpuRegs)}")
    }

    /**
     * true when a jump to this label lands outside the subroutine currently being emitted.
     * An unresolvable label counts as inside: without the chunk map we cannot tell, and guessing
     * 'outside' would tear down frames of jumps that stay in the subroutine.
     */
    internal fun labelIsOutsideCurrentSub(labelName: String): Boolean {
        val target = program.resolveCodeTarget(CodeReference.Label(labelName)) ?: return false
        return target !in currentSubChunks
    }

    internal fun jumpTableStaysInCurrentSub(pointer: VirtualRegister): Boolean {
        val load = previousInsn ?: return false
        if (load.opcode != Opcode.LOADX) return false
        if (load.dest?.register != pointer) return false
        val indexed = load.memory as? MemoryReference.Indexed ?: return false
        val symbol = indexed.base as? AddressBase.Symbol ?: return false
        val variable = program.st.lookup(symbol.name) as? IRStStaticVariable ?: return false
        val initializer = variable.initializationValue as? IRVariableInitializer.Array ?: return false
        if (initializer.elements.isEmpty()) return false
        return initializer.elements.all { element ->
            val label = (element as? IRStSymbolicReference.Symbol)?.name ?: return@all false
            !labelIsOutsideCurrentSub(label)
        }
    }

    // === virtual register file layout (1, 2 or 4 bytes per slot depending on type, word-aligned) ===
    private data class RegFileLayout(val offsets: Map<Int, Int>, val totalSize: Int)

    private fun slotSizeForType(type: IRDataType): Int = when(type) {
        IRDataType.BYTE -> 1
        IRDataType.WORD -> 2
        IRDataType.LONG -> 4
        IRDataType.FLOAT -> target.FLOAT_MEM_SIZE.toInt()
        IRDataType.POINTER -> target.POINTER_MEM_SIZE.toInt()
    }

    // intRegsTypes is a derived (recomputed) view on RegistersUsed, so cache it: it is
    // consulted for every register operand that needs its natural width.
    private val intRegTypes: Map<RegisterNum, IRDataType> by lazy { regsUsed.intRegsTypes }

    private val regFileLayout: RegFileLayout by lazy {
        val allRegs = intRegTypes
        val offsets = mutableMapOf<Int, Int>()
        var currentOffset = 0
        for ((regNum, regType) in allRegs.entries.sortedBy { it.key.value }) {
            if (regNum.value < 0) continue
            // word-align each slot
            currentOffset = (currentOffset + 1) / 2 * 2
            offsets[regNum.value] = currentOffset
            currentOffset += slotSizeForType(regType)
        }
        RegFileLayout(offsets, currentOffset)
    }

    private val floatRegFileLayout: RegFileLayout by lazy {
        val used = regsUsed
        val allFpRegs = mutableMapOf<RegisterNum, IRDataType>()
        for (reg in used.floatRegsRead.keys + used.floatRegsWritten.keys) {
            allFpRegs[reg] = IRDataType.FLOAT
        }
        val offsets = mutableMapOf<Int, Int>()
        var currentOffset = 0
        for ((regNum, _) in allFpRegs.entries.sortedBy { it.key.value }) {
            // word-align each slot
            currentOffset = (currentOffset + 1) / 2 * 2
            offsets[regNum.value] = currentOffset
            currentOffset += target.FLOAT_MEM_SIZE.toInt()
        }
        RegFileLayout(offsets, currentOffset)
    }

    fun regAddr(reg: Int): String {
        frameVregAddr(reg)?.let { return it }
        val offset = regFileLayout.offsets[reg] ?: error("register r$reg has no layout info")
        return "$REGFILE_LABEL+$offset"
    }

    // Location-agnostic indirection: an unallocated vreg falls back to its
    // regfile/frame address.
    fun operand(reg: Int): String {
        // int vreg; consult map (keyed by IntReg). Empty map -> regfile address.
        val vreg = VirtualRegister.IntReg(RegisterNum(reg))
        val phys = regAllocation[vreg]
        assertAllocatable(phys)
        if (phys != null) return phys
        return regAddr(reg)
    }

    fun operand(op: RegisterOperand): String {
        val vreg = op.register
        val phys = regAllocation[vreg]
        assertAllocatable(phys)
        if (phys != null) return phys
        // Under allocation, a spilled float vreg lives in its A5 frame slot, not the static float regfile.
        if (op.isFloat)
            frameVregAddr(op.registerNumber)?.let { return it }
        return if (op.isFloat) floatRegFileAddr(op.number) else regAddr(op.registerNumber)
    }

    fun floatOperand(reg: RegisterNum): String {
        val vreg = VirtualRegister.FloatReg(reg)
        val phys = regAllocation[vreg]
        assertAllocatable(phys)
        if (phys != null) return phys
        // Under allocation, a spilled float vreg lives in its A5 frame slot (see operand()).
        frameVregAddr(reg.value)?.let { return it }
        return floatRegFileAddr(reg)
    }

    // Return the physical register name only if the operand is allocated to a
    // register of the required class; null => fall back to scratch.
    fun operandAsDataReg(op: RegisterOperand): String? {
        val phys = regAllocation[op.register] ?: return null
        return if (phys.lowercase() in ALLOCATABLE_DATA_REGS.map { it.lowercase() }.toSet()) phys else null
    }

    fun operandAsAddressReg(op: RegisterOperand): String? {
        val phys = regAllocation[op.register] ?: return null
        return if (phys.lowercase() in ALLOCATABLE_ADDR_REGS.map { it.lowercase() }.toSet()) phys else null
    }

    private fun regNumForOffset(offset: Int): Int? =
        regFileLayout.offsets.entries.find { it.value == offset }?.key

    // Resolve a register-file address string ("p8_regfile" or "p8_regfile+N", or a frame slot
    // like "-8(a5)" for a per-activation virtual register) back to a virtual register number,
    // or null if it is not a register-file slot.
    fun regNumForAddress(address: String): Int? {
        frameVregSlots.entries.firstOrNull { "$it.value(a5)" == address }?.let { return it.key }
        if (!address.startsWith(REGFILE_LABEL))
            return null
        val suffix = address.removePrefix(REGFILE_LABEL)
        val offset = when {
            suffix.isEmpty() -> 0
            suffix.startsWith("+") -> suffix.removePrefix("+").toIntOrNull() ?: return null
            else -> return null
        }
        return regNumForOffset(offset)
    }

    fun regAddrByte(reg: Int, byteOffset: Int): String {
        frameVregSlots[reg]?.let { return "${it + byteOffset}(a5)" }
        val offset = regFileLayout.offsets[reg] ?: error("register r$reg has no layout info")
        return "$REGFILE_LABEL+${offset + byteOffset}"
    }

    /** Returns the IR data type of the given integer virtual register. */
    fun regType(reg: Int): IRDataType =
        currentSubRegTypes[RegisterNum(reg)] ?: intRegTypes[RegisterNum(reg)] ?: IRDataType.BYTE

    /** Load a virtual register into d0, zero-extending if its natural width is smaller than [requiredType]. */
    fun loadRegOrZeroExtendToD0(reg: Int, requiredType: IRDataType) {
        val regType = regType(reg)
        fun sizeOf(t: IRDataType) = when(t) {
            IRDataType.BYTE -> 1
            IRDataType.WORD -> 2
            IRDataType.LONG, IRDataType.POINTER -> 4
            IRDataType.FLOAT -> target.FLOAT_MEM_SIZE.toInt()
        }
        if (sizeOf(regType) < sizeOf(requiredType)) {
            // Zero-extend: clear d0 (clobbers any cached value) and load the narrow part.
            emitLine("moveq  #0, $SCRATCH_D0")
            invalidateD0Cache()
            emitLoadD0(reg, regType)
            // d0 now holds the zero-extended wider value.
            d0CacheType = requiredType
        } else {
            emitLoadD0(reg, requiredType)
        }
    }

    fun loadPointerToA0(reg: Int) {
        val vreg = VirtualRegister.int(reg)
        if (vreg in regAllocation) {
            emitLine("movea.l  ${operand(reg)}, $SCRATCH_A0")
        } else {
            frameVregAddr(reg)?.let {
                emitLine("movea.l  $it, $SCRATCH_A0")
                return
            }
            val offset = regFileLayout.offsets[reg] ?: error("register r$reg has no layout info")
            val addr = if (offset == 0) REGFILE_LABEL else "$REGFILE_LABEL+$offset"
            emitLine("movea.l  $addr, $SCRATCH_A0")
        }
    }

    /** Move an integer value into a virtual register, preserving address-register allocation. */
    fun emitMoveToIntRegister(source: String, reg: Int, type: IRDataType) {
        val destination = operand(reg)
        val physical = regAllocation[VirtualRegister.int(reg)]
        if (physical?.startsWith("a") == true)
            emitLine("movea.l  $source, $destination")
        else
            emitLine("move${dtSuffix(type)}  $source, $destination")
    }

    // Direct emission: operate on resident registers instead of bouncing through d0. Null whenever
    // the d0 path is needed (spilled or address operand, width mismatch needing the extending path).
    // Pair form: both sides resident, widths matching.
    internal fun directDataPair(dstReg: Int, srcReg: Int, type: IRDataType): Pair<String, String>? {
        val d = regAllocation[VirtualRegister.int(dstReg)] ?: return null
        val s = regAllocation[VirtualRegister.int(srcReg)] ?: return null
        if (!d.startsWith("d") || !s.startsWith("d")) return null
        if (regType(srcReg) != type || regType(dstReg) != type) return null
        return operand(dstReg) to operand(srcReg)
    }

    // Destination form: compute in place (mulu.w d3,d4), matching the
    // load-op-store semantics for a DEF destination.
    internal fun directDataDst(dstReg: Int, type: IRDataType): String? {
        val d = regAllocation[VirtualRegister.int(dstReg)] ?: return null
        if (!d.startsWith("d")) return null
        if (regType(dstReg) != type) return null
        return operand(dstReg)
    }

    // Move form: plain copy between resident data registers. No width check:
    // a same-or-narrower move suffix only reads bits the source holds.
    internal fun directDataMove(dstReg: Int, srcReg: Int): Pair<String, String>? {
        val d = regAllocation[VirtualRegister.int(dstReg)] ?: return null
        val s = regAllocation[VirtualRegister.int(srcReg)] ?: return null
        if (!d.startsWith("d") || !s.startsWith("d")) return null
        return operand(dstReg) to operand(srcReg)
    }

    // Extension form (moveq #0,d; move.b s,d). Source read happens after the
    // destination write, so they must differ; the allocator guarantees it, so
    // a violation fails loudly instead of emitting a clobbered move.
    internal fun directExtend(dstReg: Int, srcReg: Int, dstType: IRDataType): String? {
        val d = regAllocation[VirtualRegister.int(dstReg)] ?: return null
        if (!d.startsWith("d")) return null
        if (regType(dstReg) != dstType) return null
        val s = regAllocation[VirtualRegister.int(srcReg)]
        if (s != null && !s.startsWith("d")) return null
        check(operand(srcReg) != d) { "extension source and destination share $d" }
        return operand(dstReg)
    }

    // Move-source form: data register or memory (move.b/move.w An,Dn is
    // illegal, so address registers take the d0 path).
    internal fun directMoveSrc(reg: Int): String? {
        val p = regAllocation[VirtualRegister.int(reg)]
        if (p != null && !p.startsWith("d")) return null
        return operand(reg)
    }

    // Float form: compute into a resident FP register. The source may be any
    // float operand; size suffixes are chosen per source by emitFmoveFloat.
    internal fun directFloatReg(dstReg: RegisterNum): String? {
        val d = floatOperand(dstReg)
        if (!d.startsWith("fp")) return null
        return d
    }

    // FPU move with a source-correct size: FP-to-FP uses the bare form (.s is
    // rejected); memory sources use .s for single-precision conversion.
    internal fun emitFmoveFloat(source: String, dest: String) {
        if (source.startsWith("fp") && dest.startsWith("fp"))
            emitLine("fmove  $source, $dest")
        else
            emitLine("fmove.s  $source, $dest")
    }

    // FPU arithmetic with a source-correct size: bare for FP sources, .s for
    // memory sources.
    internal fun emitFloatOpSrc(op: String, source: String, dest: String) {
        if (source.startsWith("fp"))
            emitLine("$op  $source, $dest")
        else
            emitLine("$op.s  $source, $dest")
    }

    // Longword source form for address-register destinations: add.l/sub.l accept any
    // Dn/An/memory source, so a full-width source needs no d0 bounce.
    internal fun directAddrArithSource(srcReg: Int, type: IRDataType): String? {
        if (type != IRDataType.LONG && type != IRDataType.POINTER) return null
        val srcType = regType(srcReg)
        if (srcType != IRDataType.LONG && srcType != IRDataType.POINTER) return null
        return operand(srcReg)
    }

    // True when the vreg is resident in one of the address registers.
    internal fun allocatesToAddressReg(reg: Int): Boolean =
        regAllocation[VirtualRegister.int(reg)]?.startsWith("a") == true

    // Source form: only the source must be resident, for reg->mem ops
    // (add.w d3,(a0)) and d0-free moves. Same fallback rule as the pair form.
    internal fun directDataSrc(srcReg: Int, type: IRDataType): String? {
        val s = regAllocation[VirtualRegister.int(srcReg)] ?: return null
        if (!s.startsWith("d")) return null
        if (regType(srcReg) != type) return null
        return operand(srcReg)
    }

    /** Store a byte constant into an integer virtual register. */
    fun emitByteConstantToRegister(value: Int, reg: Int) {
        val physical = regAllocation[VirtualRegister.int(reg)]
        if (physical != null)
            emitLine("move.b  #$value, ${operand(reg)}")
        else
            emitLine("move.b  #$value, ${regAddrByte(reg, 0)}")
        invalidateD0CacheForSlot(reg)
    }


    // === label/symbol helpers ===

    internal fun fixNameSymbols(name: String): String = M68kRegisterConvention.asmSymbolName(name)

    
    fun resolveSymbolRef(name: String): String {
        return when (val node = program.st.lookup(name)) {
            is IRStMemVar -> {
                val addr = node.address.toInt()
                val width = if (addr.toUInt() >= 0x1000000u) 8 else 6
                $$"$$${addr.toUInt().toString(16).padStart(width, '0')}"
            }
            is IRStConstant -> {
                if (node.memorySlabName != null)
                    constLabel(name)
                else {
                    val addr = node.value!!.toInt()
                    val width = if (addr.toUInt() >= 0x1000000u) 8 else 6
                    $$"$$${addr.toUInt().toString(16).padStart(width, '0')}"
                }
            }
            is IRStStructInstance, is IRStStaticVariable, is IRStMemorySlab -> fixNameSymbols(name)
            else -> fixNameSymbols(name)
        }
    }

    fun constLabel(name: String): String = "p8c_${fixNameSymbols(name)}"

    /**
     * Load an array index into d0 for use with `(a0,d0.w)` addressing.
     * Word indices can be loaded directly; byte indices must be zero-extended
     * because `move.w` from a byte regfile slot would read the adjacent byte too.
     */
    private fun loadIndexToD0(idx: Int) {
        if (regType(idx) == IRDataType.BYTE) {
            invalidateD0Cache()                 // moveq clobbers d0
            emitLine("moveq  #0, $SCRATCH_D0")
            emitLoadD0(idx, IRDataType.BYTE)    // cache as byte; consumer widens
        } else {
            emitLoadD0(idx, IRDataType.WORD)    // cache as word; consumer widens
        }
    }

    private fun loadIndexZeroExtendedToD0(idx: Int) {
        val source = if (VirtualRegister.int(idx) in regAllocation) operand(idx) else regAddr(idx)
        emitLoadD0ZeroExtendedFromAddress(source, if (regType(idx) == IRDataType.BYTE) IRDataType.BYTE else IRDataType.WORD)
    }

    private fun addIndirectOffset(offset: Int) {
        when (offset) {
            in 1..8 -> emitLine("addq.l  #$offset, $SCRATCH_A0")
            in -8..-1 -> emitLine("subq.l  #${-offset}, $SCRATCH_A0")
            else -> emitLine("adda.l  #$offset, $SCRATCH_A0")
        }
    }

    private fun resolveMemoryBase(base: AddressBase, displacement: Int): String {
        val resolved = when (base) {
            // combine slot offset and reference displacement into a single a5-relative displacement
            is AddressBase.FrameSlot -> {
                val adjustedOffset = if (framePointerOmitted) base.offset - 4 else base.offset
                val total = adjustedOffset + displacement
                if (total !in -32768..32767) error("frame displacement $total out of 16-bit range")
                return if (framePointerOmitted) "$total(sp)" else "$total(a5)"
            }
            is AddressBase.Symbol -> resolveSymbolRef(base.name)
            is AddressBase.Absolute -> base.address.value.toHex()
        }
        return if (displacement != 0) "$resolved+$displacement" else resolved
    }

    /**
     * True when a store-zero to [memory] must not use `clr`: the target is an
     * I/O address, which may be a hardware register with read side effects
     * (e.g. Amiga custom-chip registers at $dffxxx). `clr` performs a dummy read
     * before the write on the 68000, so these targets get `move #0` instead.
     * Delegates to the compilation target's [ICompilationTarget.isIOAddress];
     * frame slots, the regfile, plain RAM and unknown symbols keep `clr`.
     */
    fun memoryIsIOAddress(memory: MemoryReference): Boolean {
        val base: AddressBase = when (memory) {
            is MemoryReference.Direct -> memory.base
            is MemoryReference.Indexed -> memory.base
            is MemoryReference.Indirect -> return false
            is MemoryReference.IndirectIndexed -> return false
        }
        return when (base) {
            is AddressBase.Absolute -> target.isIOAddress(base.address.value)
            is AddressBase.FrameSlot -> false
            is AddressBase.Symbol -> when (val node = program.st.lookup(base.name)) {
                is IRStMemVar -> target.isIOAddress(node.address)
                is IRStConstant -> {
                    val value = node.value
                    node.memorySlabName == null && value != null &&
                        target.isIOAddress(value.toInt().toUInt())
                }
                else -> false
            }
        }
    }

    /**
     * Centralized lowering of a MemoryReference (Direct/Indexed/Indirect) into the effective
     * m68k operand/addressing-mode text, emitting whatever setup instructions the mode requires
     * (lea for a symbol/index base, index register loading/scaling, or a pointer load into a0).
     * This replaces the old ad-hoc decoding of address/labelSymbol/symbolOffset/reg2/scale fields
     * that used to be duplicated across every load/store opcode and the memory-operand arithmetic ops.
     * [forFloat] selects the FPU indexed/indirect addressing conventions: a 32-bit index
     * (d0.l, or the allocated data register .l) with manual scaling when not allocated, and
     * address-register indirect addressing for pointers (falling back to a0 when not allocated
     * to an address register).
     */
    fun resolveMemory(memory: MemoryReference, forFloat: Boolean = false): String {
        return when (memory) {
            is MemoryReference.Direct -> resolveMemoryBase(memory.base, memory.displacement)
            is MemoryReference.Indexed -> {
                val idx = memory.index.intNumber
                val scale = memory.scale
                val baseAddr = resolveMemoryBase(memory.base, memory.displacement)
                val idxPhys = operandAsDataReg(memory.index)
                // Allocated path: use the index register directly when no manual staging/scaling is required.
                val useAllocated = idxPhys != null && (scale == 1 ||
                    (program.options.compTarget.cpu >= CpuType.M68020 && scale in setOf(2, 4, 8)))
                if (forFloat) {
                    if (!useAllocated) {
                        invalidateD0Cache()
                        emitLine("moveq  #0, $SCRATCH_D0")
                        emitLoadD0(idx, IRDataType.WORD)
                        // On the 68020 the scale folds into the full-extension form below;
                        // manual scaling is only needed on the 68000 or for other scales.
                        val scaled020 = program.options.compTarget.cpu >= CpuType.M68020 && scale in setOf(2, 4, 8)
                        if (scale != 1 && !scaled020) {
                            invalidateD0Cache()
                            when (scale) {
                                2 -> emitLine("add.l  $SCRATCH_D0,$SCRATCH_D0")
                                4 -> emitLine("lsl.l  #2, $SCRATCH_D0")
                                8 -> emitLine("lsl.l  #3, $SCRATCH_D0")
                                else -> emitLine("muls.w  #$scale, $SCRATCH_D0")
                            }
                        }
                        emitLine("lea  $baseAddr, $SCRATCH_A0")
                        if (scaled020) "(0, $SCRATCH_A0, $SCRATCH_D0.l*$scale)"
                        else "(0, $SCRATCH_A0, $SCRATCH_D0.l)"
                    } else {
                        emitLine("lea  $baseAddr, $SCRATCH_A0")
                        when {
                            scale == 2 -> "(0, $SCRATCH_A0, $idxPhys.l*2)"
                            scale == 4 -> "(0, $SCRATCH_A0, $idxPhys.l*4)"
                            scale == 8 -> "(0, $SCRATCH_A0, $idxPhys.l*8)"
                            else -> "(0, $SCRATCH_A0, $idxPhys.l)"
                        }
                    }
                } else {
                    if (!useAllocated) {
                        loadIndexToD0(idx)
                        if (scale != 1) {
                            invalidateD0Cache()
                            if (program.options.compTarget.cpu >= CpuType.M68020) {
                                if (scale != 2 && scale != 4 && scale != 8) emitLine("muls.w  #$scale, $SCRATCH_D0")
                            } else {
                                when (scale) {
                                    2 -> emitLine("add.w  $SCRATCH_D0,$SCRATCH_D0")
                                    4 -> emitLine("lsl.w  #2, $SCRATCH_D0")
                                    else -> emitLine("muls.w  #$scale, $SCRATCH_D0")
                                }
                            }
                        }
                        emitLine("lea  $baseAddr, $SCRATCH_A0")
                        when {
                            program.options.compTarget.cpu >= CpuType.M68020 && scale == 2 -> "($SCRATCH_A0,$SCRATCH_D0.w*2)"
                            program.options.compTarget.cpu >= CpuType.M68020 && scale == 4 -> "($SCRATCH_A0,$SCRATCH_D0.w*4)"
                            program.options.compTarget.cpu >= CpuType.M68020 && scale == 8 -> "($SCRATCH_A0,$SCRATCH_D0.w*8)"
                            else -> "($SCRATCH_A0,$SCRATCH_D0.w)"
                        }
                    } else {
                        emitLine("lea  $baseAddr, $SCRATCH_A0")
                        when {
                            scale == 2 -> "($SCRATCH_A0,$idxPhys.w*2)"
                            scale == 4 -> "($SCRATCH_A0,$idxPhys.w*4)"
                            scale == 8 -> "($SCRATCH_A0,$idxPhys.w*8)"
                            else -> "($SCRATCH_A0,$idxPhys.w)"
                        }
                    }
                }
            }
            is MemoryReference.IndirectIndexed -> {
                val idx = memory.index.intNumber
                val scale = memory.scale
                val off = memory.displacement
                val ptrPhys = operandAsAddressReg(memory.pointer)
                val is020 = program.options.compTarget.cpu >= CpuType.M68020
                // 68000 indexed addressing has only an 8-bit base displacement; 68020+ has a 16-bit one.
                val maxInlineDisp = if (is020) 32767 else 127
                val baseReg: String
                val disp: Int
                if (ptrPhys != null && off <= maxInlineDisp) {
                    baseReg = ptrPhys
                    disp = off
                } else {
                    loadPointerToA0(memory.pointer.intNumber)
                    if (off > maxInlineDisp) {
                        addIndirectOffset(off)
                        disp = 0
                    } else {
                        disp = off
                    }
                    baseReg = SCRATCH_A0
                }

                // The index is zero-extended to 32 bits in d0 and used as .l: a .w index is sign-extended
                // by the 68000/68020, which breaks offsets (index*scale) of 32768 and up.
                loadIndexZeroExtendedToD0(idx)
                val nativeScale = is020 && scale in setOf(2, 4, 8)
                if (scale != 1 && !nativeScale) {
                    when (scale) {
                        2 -> emitLine("add.l  $SCRATCH_D0,$SCRATCH_D0")
                        4 -> emitLine("lsl.l  #2, $SCRATCH_D0")
                        8 -> emitLine("lsl.l  #3, $SCRATCH_D0")
                        else -> emitLine("mulu.w  #$scale, $SCRATCH_D0")
                    }
                }
                val indexText = if (nativeScale) "$SCRATCH_D0.l*$scale" else "$SCRATCH_D0.l"
                if (forFloat) {
                    if (disp == 0) "(0, $baseReg, $indexText)" else "($disp, $baseReg, $indexText)"
                } else {
                    if (disp == 0) "($baseReg,$indexText)" else "($disp,$baseReg,$indexText)"
                }
            }
            is MemoryReference.Indirect -> {
                val ptrPhys = operandAsAddressReg(memory.pointer)
                val off = memory.displacement
                val useAllocated = ptrPhys != null && off in -32768..32767
                if (!useAllocated) {
                    loadPointerToA0(memory.pointer.intNumber)
                }
                val baseReg = if (useAllocated) ptrPhys else SCRATCH_A0
                if (forFloat) {
                    if (!useAllocated && off != 0) addIndirectOffset(off)
                    if (useAllocated) {
                        if (off == 0) "($baseReg)" else "($off,$baseReg)"
                    } else {
                        "($baseReg)"
                    }
                } else {
                    if (!useAllocated) {
                        when {
                            off < -32768 || off > 32767 -> { addIndirectOffset(off); "($baseReg)" }
                            off == 0 -> "($baseReg)"
                            else -> "($off,$baseReg)"
                        }
                    } else {
                        if (off == 0) "($baseReg)" else "($off,$baseReg)"
                    }
                }
            }
        }
    }

    // === FPU helpers (M680x0 with 68881/68882) ===

    fun floatRegFileAddr(reg: RegisterNum): String {
        frameVregAddr(reg.value)?.let { return it }
        val offset = floatRegFileLayout.offsets[reg.value] ?: error("float register fr${reg.value} has no layout info")
        return "$FLOAT_REGFILE_LABEL+$offset"
    }

    fun emitFloadConstantTo(dstReg: String, value: Double) {
        val native = nativeFloatConst(value)
        if (native != null) {
            emitLine("fmovecr  #$native, $dstReg")
        } else {
            val label = makeFloatConstLabel(value)
            emitLine("lea  $label, $SCRATCH_A0")
            emitLine("fmove.s  ($SCRATCH_A0), $dstReg")
        }
    }

    fun emitFloadConstantToAcc(value: Double) = emitFloadConstantTo(FP_ACC, value)

    // === size suffix helpers ===

    fun dtSuffix(type: IRDataType): String = when (type) {
        IRDataType.BYTE -> ".b"
        IRDataType.WORD -> ".w"
        IRDataType.LONG -> ".l"
        IRDataType.FLOAT -> ".f"     // IR float suffix (not the m68k asm ".s" suffix)
        IRDataType.POINTER -> ".l"
    }

    // === main entry point ===

    fun generate(): Boolean {
        CompilationTimings.measure("asm generation") {
            emitHeader()
            emitCode()
            emitDataSection()
            emitBssSection()

            if(program.options.output == OutputType.AMIGAHUNK) {
                emitRaw("prog8_program_end:     ; end of the program")
            } else {
                // label prog8_program_end is defined by the linker script (ELF)
            }
        }

        val options = program.options
        val asmFile = OutputFiles.of(options, program.name).asm()
        val finalAsm: String
        try {
            finalAsm = if (options.optimize) {
                val asmLines = output.toString().lines().toMutableList()
                CompilationTimings.measure("asm optimize") {
                    optimizeAssembly(asmLines, program.options.compTarget.cpu)
                }
                asmLines.joinToString("\n") + "\n"
            } else {
                // write the unmodified code
                output.toString()
            }
        } catch (e: Exception) {
            System.err.println("Failed to write assembly file: ${e.message}")
            return false
        }

        if(isStripUnusedActive(program)) {
            val prunedRefs = findPrunedReferencesInBackendAsm(finalAsm, program)
            if(prunedRefs.isNotEmpty()) {
                val message = "internal error: backend-emitted code still references pruned symbol(s): ${prunedRefs.joinToString(", ")}; add them as hidden root(s) in StripUnusedRoots.kt"
                if(errors != null) {
                    errors.err(message, Position.DUMMY)
                    errors.report()
                } else {
                    System.err.println(message)
                }
                return false
            }
        }

        try {
            asmFile.toFile().writeText(finalAsm)
        } catch (e: Exception) {
            System.err.println("Failed to write assembly file: ${e.message}")
            return false
        }

        if (!options.quiet)
            println("Assembly written to $asmFile")
        
        return true
    }

    // === header ===

    private fun emitHeader() {
        val options = program.options
        emitRaw("; Program: ${program.name}")
        emitRaw("; Generated by prog8 M68000 codegen")
        emitRaw("; prog8 compiler version: ${options.compilerVersion.version}")
        options.compilerVersion.gitSha?.let { emitRaw("; prog8 compiler commit: $it") }
        options.compilerVersion.gitDate?.let { emitRaw("; prog8 compiler date: $it") }
        emitRaw("; Target CPU: ${cpu.name}")
        emitRaw("; Output: ${options.output.name}")
        emitRaw("; Assembler: vasm with Motorola syntax (http://sun.hasenbraten.de/vasm/release/vasm.html)")
        val assemblerCommand = assemblerCommandM68k(options, program.name)
        if(assemblerCommand != null) emitRaw(assemblerCommandComment(assemblerCommand))
        emitRaw("\n    section  .text,code")

        // user-supplied symbol definitions
        if (options.symbolDefs.isNotEmpty()) {
            emitRaw("; -- user supplied symbols on the command line")
            for ((name, value) in options.symbolDefs) {
                emitRaw("$name = $value")
            }
            emitRaw("")
        }

        // emit all Prog8 constants as vasm symbols for inline asm use
        emitConstants()

        // emit struct/union type sizes and member offsets as vasm symbols for inline asm use
        emitStructDefs()

        // Set up stack pointer and jump to program start
        emitLabel("prog8_program_start")
        
        if(options.compTarget.name == "qemu68k")
            emitLine("move.l  #${options.memtopAddress.toHex()}, sp", "initialize stack pointer")
        
        // NOTE: the executable loader already zero-fills the BSS section (LoadSeg on Amiga HUNK, ELF loader on qemu68k); manual clear_bss_section call not needed here.
        
        // Startup calls are invisible to the register allocator, which relies on startup keeping no register values live across them.
        // Hidden pruning roots: see StripUnusedRoots.kt.
        if (!options.noSysInit)
            emitLine("bsr  ${fixNameSymbols("p8_sys_startup.init_system")}")
        emitLine("bsr  ${fixNameSymbols("p8_sys_startup.init_system_phase2")}")
        emitLine("bsr  ${fixNameSymbols("p8b_main.p8s_start")}")
        emitLine("moveq  #0, $SCRATCH_D0", "normal return status 0")
        val exitRoutine = if (options.compTarget.name == "qemu68k")
            "p8_sys_startup.terminate"
        else
            "p8_sys_startup.cleanup_at_exit"
        emitLine("bra  ${fixNameSymbols(exitRoutine)}")
    }

    // === code emission ===

    // Sign-extend a byte to a 32-bit long.
    // extb.l is a 68020+ instruction; on the 68000 use the two-step EXT sequence
    // (ext.w then ext.l) which is functionally equivalent.
    internal fun AsmGen.emitSignExtendByteToLong(reg: String) {
        if (cpu <= CpuType.M68000) {
            emitLine("ext.w  $reg")
            emitLine("ext.l  $reg")
        } else {
            emitLine("extb.l  $reg")
        }
    }
    

    private fun emitCode() {
        emitLabel("run_global_inits")
        translateChunk(program.globalInits)
        emitLine("rts")
        emitRaw("")

        for (block in program.blocks) {
            val blockLabel = fixNameSymbols(block.label)
            val chipram = target.name in setOf("amiga500", "amiga1200") && block.options.amigaChipram
            if (chipram) {
                emitRaw("    section  code_c,code,chip   ; amiga CHIP ram code")
            }
            emitRaw("; Block: $blockLabel")
            emitLabel(blockLabel)
            for (element in block.children) {
                when (element) {
                    is IRSubroutine -> emitSubroutine(element)
                    is IRAsmSubroutine -> {
                        if (element.isInline) continue
                        emitAsmSubroutine(element)
                    }
                    is IRCodeChunk -> {
                        val cl = element.label?.let { fixNameSymbols(it) }
                        if (cl != null) emitLabel(cl)
                        translateChunk(element)
                    }
                    is IRLoopChunk -> translateLoopChunk(element)
                    is IRInlineAsmChunk -> emitRaw(element.assembly)
                    is IRInlineBinaryChunk -> {
                        emitInlineBinaryData(element)
                    }
                }
            }
            if (chipram) {
                emitRaw("    section  .text,code  ; back to normal code section")
            }
            emitRaw("")
        }
    }

    private fun emitSubroutine(sub: IRSubroutine) {
        val subLabel = fixNameSymbols(sub.label)
        val subUnscoped = unscopedName(sub.label)
        // asm-peephole boundary marker: the '; Subroutine:' lines delimit code units; do not alter or remove.
        emitRaw("; ---- Subroutine: $subLabel ----")
        val firstChunk = sub.chunks.filterIsInstance<IRCodeChunk>().firstOrNull()
        if (firstChunk != null)
            emitSourceComment(firstChunk.sourceLinesPositions)
        emitRaw("")
        emitLine("cnop  0,2")
        emitLabel(subLabel)
        val entrypointNames = setOf("p8b_main.p8s_start", "main.start")
        if(sub.label in entrypointNames)
            emitLine("bsr  run_global_inits")
        frameActive = sub.hasFrame && !sub.framePointerOmitted
        framePointerOmitted = sub.framePointerOmitted
        frameVregSlots = sub.frameVregSlots
        currentSubCalleeSaved = calleeSavedBySub[sub] ?: emptySet()
        currentSubPosition = sub.position
        // Swap in this sub's allocation and type maps: vreg numbers (and the d0 cache) may be reused across subs.
        if (regAllocationBySub.isNotEmpty()) {
            regAllocation.clear()
            regAllocationBySub[sub]?.let { regAllocation.putAll(it) }
        }
        currentSubRegTypes = buildMap {
            sub.forEachInstruction { ins ->
                for (ra in ins.registerAccesses)
                    if (ra.register is VirtualRegister.IntReg)
                        putIfAbsent(ra.register.number, ra.type)
            }
        }
        invalidateD0Cache()
        currentSubChunks = mutableSetOf<IRCodeChunkBase>().also { set -> sub.forEachChunk { set.add(it) } }
        if (sub.hasFrame && !sub.framePointerOmitted) {
            emitRaw("; stack frame: ${sub.frameSize} bytes of locals, ${sub.incomingSize} bytes of arguments")
            emitLine(if (sub.frameSize > 0) "link  a5,#-${sub.frameSize}" else "link  a5,#0")
            reportFrameSize(sub)
        } else if (sub.framePointerOmitted) {
            emitRaw("; stack frame: frame pointer omitted; incoming args addressed relative to SP")
        }
        emitCalleeSave()
        val livenessInstructions = sub.chunks.filterIsInstance<IRCodeChunk>().flatMap { it.instructions }
        val subInstructions = mutableListOf<IRInstruction>().also { all -> sub.forEachInstruction { all.add(it) } }
        val deadStoreSuppressionAllowed = canSuppressDeadStores(sub)
        var instructionOffset = 0
        for (chunk in sub.chunks) {
            when (chunk) {
                is IRCodeChunk -> {
                    val chunkLabel = chunk.label?.let { fixNameSymbols(it) }
                    if (chunkLabel != null && chunkLabel != subLabel && chunkLabel != subUnscoped)
                        emitLabel(chunkLabel)
                    translateChunk(chunk, livenessInstructions, instructionOffset, deadStoreSuppressionAllowed,
                        subInstructions = subInstructions)
                    instructionOffset += chunk.instructions.size
                }
                is IRLoopChunk -> {
                    translateLoopChunk(chunk, deadStoreSuppressionAllowed, subInstructions)
                    // loops contain no top-level instructions accounted in liveness offset
                }
                is IRInlineAsmChunk -> {
                    val cl = chunk.label?.let { fixNameSymbols(it) }
                    if (cl != null && cl != subLabel && cl != subUnscoped) emitLabel(cl)
                    invalidateD0Cache()
                    emitRaw(chunk.assembly)
                }
                is IRInlineBinaryChunk -> {
                    val cl = chunk.label?.let { fixNameSymbols(it) }
                    if (cl != null) emitLabel(cl)
                    emitInlineBinaryData(chunk)
                }
            }
        }
        emitRaw("; End of subroutine: $subLabel")
        emitRaw("")
        frameActive = false
        framePointerOmitted = false
        frameVregSlots = emptyMap()
        currentSubChunks = emptySet()
        currentSubCalleeSaved = emptySet()
        if (regAllocationBySub.isNotEmpty()) regAllocation.clear()
        currentSubRegTypes = emptyMap()
        invalidateD0Cache()
    }

    private fun emitAsmSubroutine(sub: IRAsmSubroutine) {
        val asmLabel = fixNameSymbols(sub.label)
        // asm-peephole boundary marker: the '; Subroutine:' lines delimit code units; do not alter or remove.
        emitRaw("")
        emitRaw("; ---- Subroutine: $asmLabel ----")
        emitLine("cnop  0,2")
        emitLabel(asmLabel)
        emitRaw(sub.asmChunk.assembly)
        emitRaw("; End of subroutine: $asmLabel")
        emitRaw("")
    }

    private fun unscopedName(scopedName: String): String =
        scopedName.substringAfterLast('.')

    /** emits an informational message for unusually large frames; deep recursion multiplies the frame per call */
    private fun reportFrameSize(sub: IRSubroutine) {
        if (sub.frameSize > LARGE_FRAME_SIZE)
            errors?.info("subroutine '${userFacingName(sub.label)}' uses a ${sub.frameSize} byte stack frame; deep recursion multiplies this per call", sub.position)
    }

    /** the scoped IR label without its internal scope markers, for use in user-facing messages */
    private fun userFacingName(scopedName: String): String =
        scopedName.split('.').joinToString(".") { it.removePrefix("p8b_").removePrefix("p8s_") }

    // Dead-store suppression checks whether a register is read anywhere else in the subroutine,
    // which is independent of control flow and therefore sound regardless of branch topology.
    // Inline asm contents are invisible to the analysis (see inlineAsmMayReadRegisters).
    private fun canSuppressDeadStores(sub: IRSubroutine): Boolean =
        sub.chunks.none { it is IRInlineAsmChunk && inlineAsmMayReadRegisters(it) }

    // The only way inline assembly can access virtual registers is through the
    // register file symbols: IR-form assembly is analyzed for register reads,
    // and raw assembly can only refer to the regfile symbols textually.
    private fun inlineAsmMayReadRegisters(chunk: IRInlineAsmChunk): Boolean {
        if (chunk.isIR) {
            val used = chunk.usedRegisters()
            return used.readRegs.isNotEmpty()
        }
        return REGFILE_LABEL in chunk.assembly || FLOAT_REGFILE_LABEL in chunk.assembly
    }

    private fun translateLoopChunk(
        loop: IRLoopChunk,
        deadStoreSuppressionAllowed: Boolean = true,
        subInstructions: List<IRInstruction> = emptyList()
    ) {
        // Preserve counted loop as efficient m68k dbra; d7 is the loop register, nesting saved on the stack.
        invalidateD0Cache()                 // loop entry is a control-flow target
        val label = fixNameSymbols(loop.label!!)
        val tripMinusOne = if(loop.trip==65536) 65535 else loop.trip-1
        val needsSave = loopNestingDepth > 0
        if(needsSave) emitLine("move.w  $LOOP_COUNTER,-(sp)", "save outer loop counter")
        if (tripMinusOne in 0..127)
            emitLine("moveq  #$tripMinusOne,$LOOP_COUNTER")
        else
            emitLine("move.w  #$tripMinusOne,$LOOP_COUNTER")
        emitLabel(label)
        loopNestingDepth++
        for(chunk in loop.body) {
            when(chunk) {
                is IRCodeChunk -> {
                    val cl = chunk.label?.let { fixNameSymbols(it) }
                    if(cl!=null && cl!=label) emitLabel(cl)
                    translateChunk(chunk, preserveLoopCounter = true,
                        deadStoreSuppressionAllowed = deadStoreSuppressionAllowed,
                        subInstructions = subInstructions)
                }
                is IRLoopChunk -> translateLoopChunk(chunk, deadStoreSuppressionAllowed, subInstructions)
                is IRInlineAsmChunk -> {
                    val cl = chunk.label?.let { fixNameSymbols(it) }
                    if(cl!=null) emitLabel(cl)
                    invalidateD0Cache()
                    emitLine("move.w  $LOOP_COUNTER,-(sp)", "save loop counter around inline assembly")
                    emitRaw(chunk.assembly)
                    emitLine("move.w  (sp)+,$LOOP_COUNTER", "restore loop counter after inline assembly")
                }
                is IRInlineBinaryChunk -> {
                    val cl = chunk.label?.let { fixNameSymbols(it) }
                    if(cl!=null) emitLabel(cl)
                    emitInlineBinaryData(chunk)
                }
            }
        }
        loopNestingDepth--
        emitLine("dbra  $LOOP_COUNTER,$label")
        if(needsSave) emitLine("move.w  (sp)+,$LOOP_COUNTER", "restore outer loop counter")
    }

    private fun translateChunk(
        chunk: IRCodeChunk,
        livenessInstructions: List<IRInstruction> = chunk.instructions,
        instructionOffset: Int = 0,
        deadStoreSuppressionAllowed: Boolean = true,
        preserveLoopCounter: Boolean = false,
        subInstructions: List<IRInstruction> = livenessInstructions
    ) {
        previousInsn = null
        invalidateD0Cache()                 // new basic block / branch target
        emitSourceComment(chunk.sourceLinesPositions)
        val callOptimizations = mutableMapOf<Int, ImmediateCallOptimization>()
        val deadLoadIndices = mutableSetOf<Int>()
        val storeImmediateValues = mutableMapOf<Int, Int>()

        // Constant stores: fold a LOAD immediate used only by memory stores directly into the store.
        data class ConstantStore(val load: IRInstruction, val loadIndex: Int, val value: Int)
        val constantStores = mutableMapOf<Int, ConstantStore>()
        for ([index, insn] in chunk.instructions.withIndex()) {
            if (insn.type == IRDataType.FLOAT) continue
            if (insn.opcode !in setOf(Opcode.STOREX, Opcode.STOREI)) continue
            val src = insn.srcA ?: continue
            if (src.isFloat) continue
            val reg = src.register
            // folding drops the srcA read; if the register also addresses through this store
            // (index or pointer), its load must stay: the memory reference still needs it.
            if (insn.memory?.registers.orEmpty().any { it.register == reg }) continue
            for (j in index - 1 downTo 0) {
                val prev = chunk.instructions[j]
                if (reg in prev.definitions) {
                    if (prev.exclusiveDestination() == reg && prev.opcode == Opcode.LOAD && prev.type == insn.type) {
                        val imm = prev.immediate as? ImmediateOperand.Integer
                        if (imm != null) {
                            constantStores[index] = ConstantStore(prev, j, imm.value)
                            storeImmediateValues[index] = imm.value
                        }
                    }
                    break
                }
                if (prev.controlFlow in setOf(ControlFlowEffect.BRANCH, ControlFlowEffect.JUMP, ControlFlowEffect.RETURN))
                    break
            }
        }
        val optimizedStores = constantStores.keys.map { chunk.instructions[it] }
        for ((loadIndex, load) in constantStores.values.associateBy({ it.loadIndex }, { it.load })) {
            val reg = load.dest?.takeIf { !it.isFloat }?.register ?: continue
            val usedElsewhere = subInstructions.any { other ->
                other !== load && optimizedStores.none { it === other } && reg in other.uses
            }
            if (!usedElsewhere && deadStoreSuppressionAllowed)
                deadLoadIndices.add(loadIndex)
        }

        for (index in chunk.instructions.indices) {
            val insn = chunk.instructions[index]
            if (insn.opcode != Opcode.CALL)
                continue
            val optimization = optimizeCallArguments(
                livenessInstructions,
                instructionOffset + index,
                instructionOffset,
                chunk,
                index,
                insn.callSite,
                subInstructions,
                insn.labelTarget != "sys.memcopy"
            ) ?: continue
            val effectiveOptimization =
                if (deadStoreSuppressionAllowed) optimization
                else optimization.copy(
                    deadRegisters = emptySet(),
                    directMemoryPushes = emptyMap(),
                    deadPushLoads = emptyList(),
                    immediateStackPushes = emptyMap()
                )
            callOptimizations[index] = effectiveOptimization
            // Mark the defining LOAD immediates for dead registers as dead; they may be non-contiguous with the CALL.
            for (register in effectiveOptimization.deadRegisters) {
                val forwardedLoad = effectiveOptimization.loads[register] ?: continue
                // Find the chunk-local index of this exact LOAD instruction
                for (loadIndex in index - 1 downTo 0) {
                    val load = chunk.instructions[loadIndex]
                    if (load === forwardedLoad) {
                        deadLoadIndices.add(loadIndex)
                        break
                    }
                    // Also match by reg and immediate value in case of different object identity
                    if (load.opcode == Opcode.LOAD && load.dest?.register == register && load.immediate == forwardedLoad.immediate) {
                        deadLoadIndices.add(loadIndex)
                        break
                    }
                    // If we hit another write to the same register, the forwarded LOAD is not in this chunk
                    if (load.exclusiveDestination() == register) break
                }
            }
            for (deadLoad in effectiveOptimization.deadPushLoads) {
                val loadIndex = chunk.instructions.indexOfFirst { it === deadLoad }
                if (loadIndex >= 0)
                    deadLoadIndices.add(loadIndex)
            }
        }
        var index = 0
        while (index < chunk.instructions.size) {
            val insn = chunk.instructions[index]
            // Long ascending STOREZM LONG runs lower to a dbra loop; short runs keep clr.l.
            val zeroRun = frameZeroRunLength(chunk.instructions, index)
            if (zeroRun >= ZERO_CLEAR_LOOP_THRESHOLD) {
                val mem = insn.memory as MemoryReference.Direct
                val slot = mem.base as AddressBase.FrameSlot
                emitFrameZeroLoop(slot.offset + mem.displacement, zeroRun)
                previousInsn = null
                index += zeroRun
                continue
            }
            val clobbersLoopCounter = preserveLoopCounter && mayClobberLoopCounter(insn)
            if (clobbersLoopCounter)
                emitLine("move.w  $LOOP_COUNTER,-(sp)", "save loop counter around call")
            val nextInsn = if (index + 1 < chunk.instructions.size) chunk.instructions[index + 1] else null
            translateInstruction(
                insn,
                callOptimizations[index],
                index in deadLoadIndices,
                nextInsn,
                storeImmediateValues[index]
            )
            previousInsn = insn
            if (clobbersLoopCounter)
                emitLine("move.w  (sp)+,$LOOP_COUNTER", "restore loop counter after call")
            index++
        }
    }

    /**
     * Counts consecutive STOREZM LONG instructions on ascending frame-slot displacements
     * starting at [instructions[from]], stepping by one longword with nothing interleaved.
     * Returns 0 when [instructions[from]] is not such a store.
     */
    private fun frameZeroRunLength(instructions: List<IRInstruction>, from: Int): Int {
        val first = instructions[from]
        if (first.opcode != Opcode.STOREZM || first.type != IRDataType.LONG) return 0
        val firstMem = first.memory as? MemoryReference.Direct ?: return 0
        if (firstMem.base !is AddressBase.FrameSlot) return 0
        var expected = (firstMem.base as AddressBase.FrameSlot).offset + firstMem.displacement
        var count = 0
        var index = from
        while (index < instructions.size) {
            val insn = instructions[index]
            if (insn.opcode != Opcode.STOREZM || insn.type != IRDataType.LONG) break
            val mem = insn.memory as? MemoryReference.Direct ?: break
            val slot = mem.base as? AddressBase.FrameSlot ?: break
            if (slot.offset + mem.displacement != expected) break
            count++
            expected += 4
            index++
        }
        return count
    }

    /**
     * Lowers [longwords] consecutive longword zero-clears at [startDisp](a5)
     * to a dbra loop using scratch d0/d1/a0 while preserving d7.
     * Assumes scratch registers are free at chunk boundaries (true at prologues).
     */
    private fun emitFrameZeroLoop(startDisp: Int, longwords: Int) {
        invalidateD0Cache()     // moveq clobbers d0
        emitLine("moveq  #0, $SCRATCH_D0")
        emitLine("lea  $startDisp(a5), $SCRATCH_A0")
        val iterations = longwords - 1
        if (iterations in 0..127)
            emitLine("moveq  #$iterations, $SCRATCH_D1")
        else
            emitLine("move.w  #$iterations, $SCRATCH_D1")
        val loopLabel = makeLabel("zeroloop")
        emitLabel(loopLabel)
        emitLine("move.l  $SCRATCH_D0,($SCRATCH_A0)+")
        emitLine("dbra  $SCRATCH_D1,$loopLabel")
        invalidateD0Cache()
    }

    /**
     * True when [insn] may destroy [LOOP_COUNTER] while it holds a live IRLoopChunk counter.
     * Calls and backend helper sequences (sqrt, 68000 long mul/div/mod) clobber d2-d7 with no IR
     * call edge, so every new helper-based lowering must be listed here or it silently corrupts
     * the enclosing loop count.
     */
    private fun mayClobberLoopCounter(insn: IRInstruction): Boolean {
        if (insn.opcode in setOf(Opcode.CALL, Opcode.CALLI, Opcode.CALLFAR, Opcode.CALLFARVB, Opcode.SYSCALL))
            return true
        if (insn.opcode == Opcode.SQRT)
            return true
        if (insn.type == IRDataType.LONG && cpu < CpuType.M68020) {
            if (insn.opcode in setOf(
                    Opcode.MUL, Opcode.MULR, Opcode.MULM,
                    Opcode.MULS, Opcode.MULSR, Opcode.MULSM,
                    Opcode.DIV, Opcode.DIVR, Opcode.DIVM,
                    Opcode.DIVS, Opcode.DIVSR, Opcode.DIVSM,
                    Opcode.MOD, Opcode.MODS,
                    Opcode.DIVMOD, Opcode.DIVMODR, Opcode.SDIVMOD, Opcode.SDIVMODR
                ))
                return true
        }
        return false
    }

    private fun isRegisterReadElsewhere(instructions: List<IRInstruction>, callIndex: Int, register: VirtualRegister): Boolean {
        for (index in instructions.indices) {
            if (index == callIndex)
                continue
            if (register in instructions[index].uses)
                return true
        }
        return false
    }

    private fun optimizeCallArguments(
        instructions: List<IRInstruction>,
        callIndex: Int,
        chunkStartIndex: Int,
        chunk: IRCodeChunk,
        chunkIndex: Int,
        callSite: CallSite?,
        subInstructions: List<IRInstruction>,
        allowDirectPush: Boolean
    ): ImmediateCallOptimization? {
        if (callSite == null) return null

        val loads = mutableMapOf<VirtualRegister, IRInstruction>()
        if (callSite.arguments.any { it.location is CallLocation.HardwareRegister }) {
            val stackArgRegisters = callSite.arguments
                .filter { it.location !is CallLocation.HardwareRegister }
                .mapNotNull { (it.source as? RegisterCallSource)?.register?.register }
                .toSet()
            // Find the most recent LOAD immediate defining each call argument, allowing gaps but no intervening write.
            for (arg in callSite.arguments) {
                if (arg.location !is CallLocation.HardwareRegister) continue
                if (arg.source !is RegisterCallSource) continue
                val register = arg.registerSource.register
                if (register in stackArgRegisters) continue
                // Immediate forwarding applies to spilled operands only; register-resident args go through call marshalling.
                if (register in regAllocation) continue
                // search backwards for the defining LOAD immediate
                for (idx in callIndex - 1 downTo chunkStartIndex) {
                    val insn = instructions[idx]
                    // If this instruction writes to the same register, it's the defining write
                    if (insn.exclusiveDestination() == register) {
                        if (insn.forwardableImmediateFor(register, arg.registerSource.type) != null)
                            loads[register] = insn
                        break // found the defining write, whether immediate or not
                    }
                }
            }
        }

        val directPushes = mutableMapOf<Int, MemoryReference>()
        val immediateStackPushes = mutableMapOf<Int, ImmediateOperand>()
        val deadPushLoads = mutableListOf<IRInstruction>()
        if (allowDirectPush && chunkIndex > 0 && callSite.target !is CallTarget.SystemCall) {
            val hardwareArgRegisters = callSite.arguments
                .filter { it.location is CallLocation.HardwareRegister }
                .mapNotNull { (it.source as? RegisterCallSource)?.register?.register }
                .toSet()
            for ([argIndex, arg] in callSite.arguments.withIndex()) {
                if (arg.location !is CallLocation.FrameSlot) continue
                val source = arg.source as? RegisterCallSource ?: continue
                if (source.type == IRDataType.FLOAT || source.register.isFloat) continue
                val destReg = source.register.register
                if (destReg in hardwareArgRegisters) continue
                val regArgs = callSite.arguments.count { (it.source as? RegisterCallSource)?.register?.register == destReg }
                if (regArgs != 1) continue
                // a constant stack argument is pushed as an immediate, and its staging LOAD is dropped
                for (idx in chunkIndex - 1 downTo 0) {
                    val insn = chunk.instructions[idx]
                    if (insn.controlFlow != ControlFlowEffect.FALLTHROUGH) break
                    if (destReg in insn.definitions) {
                        val imm = insn.forwardableStackImmediateFor(source.register.register, source.type)
                        if (imm != null) {
                            val usedElsewhere = subInstructions.any { other ->
                                other !== insn && other !== chunk.instructions[chunkIndex] && destReg in other.uses
                            }
                            if (!usedElsewhere) {
                                immediateStackPushes[argIndex] = imm
                                deadPushLoads.add(insn)
                            }
                        }
                        break
                    }
                }
                if (argIndex in immediateStackPushes) continue
                val earlierNonHwArePushes = callSite.arguments.take(argIndex).all {
                    it.location is CallLocation.HardwareRegister || it.location is CallLocation.FrameSlot
                }
                if (!earlierNonHwArePushes) continue

                var loadIndex = -1
                var load: IRInstruction? = null
                for (idx in chunkIndex - 1 downTo 0) {
                    val insn = chunk.instructions[idx]
                    if (insn.controlFlow != ControlFlowEffect.FALLTHROUGH) break
                    if (destReg in insn.definitions) {
                        if (insn.exclusiveDestination() == destReg &&
                            insn.opcode in setOf(Opcode.LOADM, Opcode.LOADX) &&
                            insn.type == source.type && insn.type != IRDataType.FLOAT
                        ) {
                            loadIndex = idx
                            load = insn
                        }
                        break
                    }
                }
                if (loadIndex < 0 || load == null) continue
                val memory = load.requireMemory()
                if (!directPushMemoryAllowed(memory)) continue
                val memoryRegs = memory.registers.map { it.register }.toSet()
                if (destReg in memoryRegs) continue
                // the push re-reads the memory registers at the call: no interval instruction may redefine a vreg sharing their physical register
                val memoryPhys = memoryRegs.mapNotNull { regAllocation[it] }.toSet()
                val stableInterval = (loadIndex + 1 until chunkIndex).all { idx ->
                    val between = chunk.instructions[idx]
                    between.controlFlow == ControlFlowEffect.FALLTHROUGH &&
                        (between.memoryEffect == MemoryEffect.NONE || between.memoryEffect == MemoryEffect.READ) &&
                        between.definitions.none { it in memoryRegs || regAllocation[it] in memoryPhys }
                }
                if (!stableInterval) continue
                val usedElsewhere = subInstructions.any { other ->
                    other !== load && other !== chunk.instructions[chunkIndex] && destReg in other.uses
                }
                if (!usedElsewhere) {
                    directPushes[argIndex] = memory
                    deadPushLoads.add(load)
                }
            }
        }

        if (loads.isEmpty() && directPushes.isEmpty() && immediateStackPushes.isEmpty()) return null
        val deadRegisters = loads.keys.filterTo(mutableSetOf()) {
            !isRegisterReadElsewhere(instructions, callIndex, it)
        }
        return ImmediateCallOptimization(loads, deadRegisters, directPushes, deadPushLoads, immediateStackPushes)
    }

    private fun IRInstruction.forwardableStackImmediateFor(register: VirtualRegister, type: IRDataType): ImmediateOperand? {
        if (opcode != Opcode.LOAD || exclusiveDestination() != register)
            return null
        return when (val imm = immediate) {
            is ImmediateOperand.Integer -> if (imm.type == type && immediatePushIsSmaller(type, imm.value)) imm else null
            is ImmediateOperand.SymbolAddress ->
                if (imm.type == type && (type == IRDataType.POINTER || type == IRDataType.LONG)) imm else null
            else -> null
        }
    }

    private fun immediatePushIsSmaller(type: IRDataType, value: Int): Boolean = when (type) {
        IRDataType.BYTE -> (value and 0xff) != 0
        IRDataType.WORD -> value.toShort().toInt() !in -128..127
        IRDataType.LONG, IRDataType.POINTER -> value !in -128..127
        else -> false
    }

    private fun directPushMemoryAllowed(memory: MemoryReference): Boolean {
        fun spRelative(base: AddressBase): Boolean = framePointerOmitted && base is AddressBase.FrameSlot
        return when (memory) {
            is MemoryReference.Direct -> !spRelative(memory.base)
            is MemoryReference.Indexed -> !spRelative(memory.base) && operandAsDataReg(memory.index) != null
            is MemoryReference.Indirect -> false
            is MemoryReference.IndirectIndexed -> false
        }
    }

    // === instruction dispatch ===

    private fun translateInstruction(
        insn: IRInstruction,
        forwardedImmediateCall: ImmediateCallOptimization? = null,
        suppressRegfileStore: Boolean = false,
        nextInstruction: IRInstruction? = null,
        storedImmediate: Int? = null
    ) {
        // No IR echo for zero-clear stores: prologue clear runs would drown in "; storezm" noise.
        // IR echo comments are opt-in via -ircomments (off by default); source-line comments are unaffected.
        if (insn.opcode != Opcode.STOREZM && program.options.irComments)
            emitRaw("        ; $insn")
        when (insn.opcode) {
            Opcode.NOP -> {}
            Opcode.BREAKPOINT -> emitLine("illegal")

            Opcode.LOAD, Opcode.LOADM, Opcode.LOADR, Opcode.LOADX, Opcode.LOADHR, Opcode.LOADI,
            Opcode.LOADMZ, Opcode.LOADMS, Opcode.LOADMZL, Opcode.LOADMSL,
            Opcode.LOADIZ, Opcode.LOADIS, Opcode.LOADIZL, Opcode.LOADISL,
            Opcode.LOADP_INC, Opcode.STOREP_INC,
            Opcode.LOADP_DEC, Opcode.STOREP_DEC,
            Opcode.STOREM, Opcode.STOREX, Opcode.STOREZM, Opcode.STOREZI, Opcode.STOREIM, Opcode.STOREZX, Opcode.STOREHR, Opcode.STOREI,
            Opcode.LOADHFACZERO, Opcode.LOADHFACONE,
            Opcode.STOREHFACZERO, Opcode.STOREHFACONE ->
                translateLoadStore(insn, suppressRegfileStore, nextInstruction, storedImmediate)

            Opcode.INC, Opcode.INCM, Opcode.DEC, Opcode.DECM,
            Opcode.NEG, Opcode.NEGM,
            Opcode.ADDR, Opcode.ADD, Opcode.ADDM, Opcode.ADDIM,
            Opcode.SUBR, Opcode.SUB, Opcode.SUBM, Opcode.SUBIM,
            Opcode.MULR, Opcode.MUL, Opcode.MULM,
            Opcode.MULSR, Opcode.MULS, Opcode.MULSM,
            Opcode.DIVR, Opcode.DIV, Opcode.DIVM,
            Opcode.DIVSR, Opcode.DIVS, Opcode.DIVSM,
            Opcode.MODR, Opcode.MOD, Opcode.MODSR, Opcode.MODS,
            Opcode.DIVMODR, Opcode.DIVMOD, Opcode.SDIVMODR, Opcode.SDIVMOD,
            Opcode.CMP, Opcode.CMPI,
            Opcode.SQRT, Opcode.SQUARE -> translateArithmetic(insn)

            Opcode.ANDR, Opcode.AND, Opcode.ANDM,
            Opcode.ORR, Opcode.OR, Opcode.ORM,
            Opcode.XORR, Opcode.XOR, Opcode.XORM,
            Opcode.INV, Opcode.INVM,
            Opcode.ASRN, Opcode.ASRNM, Opcode.LSRN, Opcode.LSRNM, Opcode.LSLN, Opcode.LSLNM,
            Opcode.ASRI, Opcode.LSRI, Opcode.LSLI,
            Opcode.ASR, Opcode.ASRM, Opcode.LSR, Opcode.LSRM, Opcode.LSL, Opcode.LSLM,
            Opcode.ROR, Opcode.RORM, Opcode.ROL, Opcode.ROLM,
            Opcode.ROXR, Opcode.ROXRM, Opcode.ROXL, Opcode.ROXLM,
            Opcode.BITTST, Opcode.BITSET, Opcode.BITCLR, Opcode.BITTOG -> translateBitwise(insn)

            Opcode.BSTCC, Opcode.BSTCS, Opcode.BSTEQ, Opcode.BSTNE,
            Opcode.BSTNEG, Opcode.BSTPOS, Opcode.BSTVC, Opcode.BSTVS,
            Opcode.BGTR, Opcode.BGT, Opcode.BLT, Opcode.BLE,
            Opcode.BGTSR, Opcode.BGTS, Opcode.BLTS, Opcode.BGESR, Opcode.BGES, Opcode.BLES,
            Opcode.BGER, Opcode.BGE -> translateBranch(insn)

            Opcode.JUMP, Opcode.JUMPI,
            Opcode.CALL, Opcode.CALLI, Opcode.CALLFAR, Opcode.CALLFARVB,
            Opcode.SYSCALL,
            Opcode.RETURN, Opcode.RETURNR, Opcode.RETURNI,
            Opcode.PUSH, Opcode.POP,
            Opcode.PUSHST, Opcode.POPST,
            Opcode.CLC, Opcode.SEC, Opcode.CLI, Opcode.SEI,
            Opcode.ALIGN,
            Opcode.LSIGB, Opcode.LSIGW, Opcode.MSIGB, Opcode.MSIGW, Opcode.BSIGB,
            Opcode.MIDB, Opcode.CONCAT,
            Opcode.EXT, Opcode.EXTS, Opcode.EXTL, Opcode.EXTLS,
            Opcode.SGN,
            Opcode.FFROMUB, Opcode.FFROMSB, Opcode.FFROMUW, Opcode.FFROMSW, Opcode.FFROMSL,
            Opcode.FTOUB, Opcode.FTOSB, Opcode.FTOUW, Opcode.FTOSW, Opcode.FTOSL,
            Opcode.FABS, Opcode.FSIN, Opcode.FCOS, Opcode.FTAN, Opcode.FATAN,
            Opcode.FPOW, Opcode.FLN, Opcode.FLOG,
            Opcode.FROUND, Opcode.FFLOOR, Opcode.FCEIL,
            Opcode.FCOMP -> translateControl(insn, forwardedImmediateCall)
        }
    }

    // === data section ===

    // Natural alignment must match the align directives emitted for the variable
    // (see emitInitializedVariable): the 68000 faults on misaligned word/long access,
    // and arrays of 4-byte elements need a 4-aligned base.
    private fun dataLayout(v: IRStStaticVariable): Triple<IRStStaticVariable, Int, Int> {
        val size = target.memorySize(v.dt, v.length?.toInt())
        val natural = when {
            v.dt.isPointer || v.dt.isLong || v.dt.isFloat -> 4
            v.dt.isWord || v.dt.isString -> 2
            v.dt.isArray ->
                if (v.dt.sub == BaseDataType.STRUCT_INSTANCE) 2
                else {
                    val elemDt = v.dt.elementType()
                    max(2, if (elemDt.isByte || elemDt.isBool) 1 else target.memorySize(elemDt.base))
                }
            else -> 1
        }
        return Triple(v, size, max(natural, v.align.toInt()))
    }

    // Pack data section items: highest alignment first, largest first within an alignment
    // class, so alignment padding happens only at class boundaries instead of per variable.
    // The sort is stable, so equal-key items keep declaration order.
    private fun packedLayouts(vars: List<IRStStaticVariable>): List<Triple<IRStStaticVariable, Int, Int>> =
        vars.map(::dataLayout)
            .sortedWith(compareByDescending<Triple<IRStStaticVariable, Int, Int>> { it.third }.thenByDescending { it.second })

    private fun packedVars(vars: List<IRStStaticVariable>): List<IRStStaticVariable> =
        packedLayouts(vars).map { it.first }

    private fun emitDataSection() {
        val chipramBlocks = if (target.name in setOf("amiga500", "amiga1200")) chipramBlockLabels() else emptySet()
        val initdVars: List<IRStStaticVariable> = program.st.allVariables().filter { !it.inBss }.toList()
        val [chipramVars: List<IRStStaticVariable>, normalVars: List<IRStStaticVariable>] =
            if (chipramBlocks.isNotEmpty()) {
                initdVars.partition { it.name.substringBefore('.') in chipramBlocks }
            } else {
                emptyList<IRStStaticVariable>() to initdVars
            }
        // struct instances used as inline array element initializers are already emitted as raw
        // bytes inside the array variable's data; their standalone copy would be dead data
        val inlineArrayInstanceNames = program.st.inlineStructArrayInstanceNames()
        val structInstancesWithInit: List<IRStStructInstance> = program.st.allStructInstances().filter {
            val def = program.st.lookup(it.structName) as IRStStructDef
            it.values.isNotEmpty() && !def.isUnion && it.name !in inlineArrayInstanceNames
        }.toList()
        val [chipramStructs: List<IRStStructInstance>, normalStructs: List<IRStStructInstance>] =
            if (chipramBlocks.isNotEmpty()) {
                structInstancesWithInit.partition { it.name.substringBefore('.') in chipramBlocks }
            } else {
                emptyList<IRStStructInstance>() to structInstancesWithInit
            }

        if (chipramVars.isNotEmpty() || chipramStructs.isNotEmpty()) {
            emitRaw("    section  data_c,data,chip   ; amiga CHIP ram initialized data")
        }
        if (chipramVars.isNotEmpty()) {
            emitRaw("; static variables with initial values (amiga chip ram)")
            for (v in packedVars(chipramVars)) {
                emitInitializedVariable(v)
            }
            emitRaw("")
        }
        if (chipramStructs.isNotEmpty()) {
            emitRaw("; struct instances with initial values (amiga chip ram)")
            for (si in chipramStructs) {
                emitRaw("    cnop  0,2")
                emitLabel(fixNameSymbols(si.name))
                for (fieldValue in si.values) {
                    val m68kSize = when (fieldValue.dt) {
                        BaseDataType.POINTER, BaseDataType.LONG, BaseDataType.FLOAT -> 4
                        BaseDataType.UWORD, BaseDataType.WORD -> 2
                        else -> 1
                    }
                    when (val fv = fieldValue.value) {
                        is IRStSymbolicReference.Numeric -> {
                            when {
                                fieldValue.dt == BaseDataType.FLOAT -> emitLine("dc.s  ${fv.value}")
                                m68kSize == 4 -> emitLine("dc.l  ${fv.value.toInt()}")
                                m68kSize == 2 -> emitLine("dc.w  ${fv.value.toInt()}")
                                else -> emitLine("dc.b  ${fv.value.toInt()}")
                            }
                        }
                        is IRStSymbolicReference.Symbol -> {
                            when (m68kSize) {
                                4 -> emitLine("dc.l  ${fixNameSymbols(fv.name)}")
                                2 -> emitLine("dc.w  ${fixNameSymbols(fv.name)}")
                                else -> emitLine("dc.b  ${fixNameSymbols(fv.name)}")
                            }
                        }
                        is IRStSymbolicReference.BoolValue -> {
                            val v = if (fv.value) 1 else 0
                            emitLine("dc.b  $v")
                        }
                    }
                }
            }
            emitRaw("")
        }
        if (normalVars.isNotEmpty() || normalStructs.isNotEmpty() || dataFloatConstants.isNotEmpty()) {
            emitRaw("    section  .data,data  ; initialized variables (writable)")
        }
        if (normalVars.isNotEmpty()) {
            emitRaw("; static variables with initial values")
            for (v in packedVars(normalVars)) {
                emitInitializedVariable(v)
            }
            emitRaw("")
        }

        if (dataFloatConstants.isNotEmpty()) {
            emitRaw("; float constants (single precision, 4 bytes each)")
            for ([label, value] in dataFloatConstants) {
                emitRaw("    cnop  0,4")
                emitRaw("$label:")
                emitRaw("    dc.s  $value")
            }
            emitRaw("")
        }

        // struct instances with init values
        if (normalStructs.isNotEmpty()) {
            emitRaw("; struct instances with initial values")
            for (si in normalStructs) {
                emitRaw("    cnop  0,2")
                emitLabel(fixNameSymbols(si.name))
                for (fieldValue in si.values) {
                    val m68kSize = when (fieldValue.dt) {
                        BaseDataType.POINTER, BaseDataType.LONG, BaseDataType.FLOAT -> 4
                        BaseDataType.UWORD, BaseDataType.WORD -> 2
                        else -> 1
                    }
                    when (val fv = fieldValue.value) {
                        is IRStSymbolicReference.Numeric -> {
                            when {
                                fieldValue.dt == BaseDataType.FLOAT -> emitLine("dc.s  ${fv.value}")
                                m68kSize == 4 -> emitLine("dc.l  ${fv.value.toInt()}")
                                m68kSize == 2 -> emitLine("dc.w  ${fv.value.toInt()}")
                                else -> emitLine("dc.b  ${fv.value.toInt()}")
                            }
                        }
                        is IRStSymbolicReference.Symbol -> {
                            when (m68kSize) {
                                4 -> emitLine("dc.l  ${fixNameSymbols(fv.name)}")
                                2 -> emitLine("dc.w  ${fixNameSymbols(fv.name)}")
                                else -> emitLine("dc.b  ${fixNameSymbols(fv.name)}")
                            }
                        }
                        is IRStSymbolicReference.BoolValue -> {
                            val v = if (fv.value) 1 else 0
                            emitLine("dc.b  $v")
                        }
                    }
                }
            }
            emitRaw("")
        }

        if (normalVars.isNotEmpty() || dataFloatConstants.isNotEmpty() || normalStructs.isNotEmpty()) {
            emitRaw("    section  .text,code  ; back to code section")
        }
    }

    private fun chipramBlockLabels(): Set<String> =
        program.blocks.filter { it.options.amigaChipram }.map { it.label }.toSet()

    private fun emitChunkedDc(directive: String, values: List<String>, comment: String = "", maxPerLine: Int = 32) {
        if(values.isEmpty())
            return
        var first = true
        for(chunk in values.chunked(maxPerLine)) {
            val text = "$directive  ${chunk.joinToString(",")}"
            if(first && comment.isNotEmpty()) {
                emitLine(text, comment)
                first = false
            } else {
                emitLine(text)
            }
        }
    }

    private fun emitInlineBinaryData(chunk: IRInlineBinaryChunk) {
        // mimic the 64tass backend: reference the file via vasm's incbin instead of
        // embedding every byte as dc.b (keeps huge binaries out of the .asm)
        val sourceFile = chunk.sourceFile
        if(sourceFile != null) {
            try {
                val outputDir = program.options.outputDir.sanitize()
                val pathForAssembler = outputDir.relativize(sourceFile.sanitize())
                    .normalize()
                    .toString().replace('\\', '/')
                val offset = if(chunk.sourceOffset!=null) ", ${chunk.sourceOffset}" else ""
                val length = if(chunk.sourceLength!=null) ", ${chunk.sourceLength}" else ""
                emitLine("incbin  \"$pathForAssembler\"$offset$length")
                return
            } catch(_: IllegalArgumentException) {
                // different drive/volume than the output dir: fall through to embedding
            }
        }
        val hexBytes = chunk.data.map { "$${it.toString(16).padStart(2, '0')}" }
        emitChunkedDc("dc.b", hexBytes)
    }

    // Numeric/symbol text form of a struct field initializer value (floats handled by the caller).
    private fun structFieldAsmValue(fieldVal: IRStructInitValue): String =
        when (val ref = fieldVal.value) {
            is IRStSymbolicReference.Numeric -> ref.value.toInt().toString()
            is IRStSymbolicReference.Symbol -> fixNameSymbols(ref.name)
            is IRStSymbolicReference.BoolValue -> if (ref.value) "1" else "0"
        }

    private fun emitInitializedVariable(v: IRStStaticVariable) {
        val dt = v.dt
        val label = fixNameSymbols(v.name)
        val init = v.initializationValue
        when {
            dt.isString && init is IRVariableInitializer.Str -> {
                val bytes = program.encoding.encodeString(init.text, init.encoding)
                val values = bytes.map { it.toString(10) } + "0"
                emitLine("cnop  0,${max(2, v.align.toInt())}")
                emitRaw("$label:")
                emitChunkedDc("dc.b", values, v.name)
            }
            dt.isArray && init is IRVariableInitializer.Array -> {
                if(dt.sub==BaseDataType.STRUCT_INSTANCE) {
                    emitLine("cnop  0,${max(2, v.align.toInt())}")
                    emitRaw("$label:")
                    for(elt in init.elements) {
                        val sym = (elt as? IRStSymbolicReference.Symbol)?.name ?: error("expected struct instance symbol for ${v.name}")
                        val instanceName = sym.removePrefix("@")
                        val instance = program.st.lookup(instanceName) as? IRStStructInstance ?: error("struct instance $instanceName not found for ${v.name}")
                        if(instance.values.isEmpty()) {
                            emitLine("dcb.b  ${instance.size},0")
                        } else {
                            for(fieldVal in instance.values) {
                                if (fieldVal.dt == BaseDataType.FLOAT) {
                                    // m68k floats are 4-byte IEEE singles; the 6502 MFLPT helper
                                    // getFloatAsmBytes does not exist here (and truncates anyway)
                                    val floatRef = fieldVal.value
                                    if (floatRef is IRStSymbolicReference.Numeric) {
                                        emitLine("dc.s  ${floatRef.value}")
                                    } else {
                                        errors?.err("float field of ${v.name} is initialized with a symbol reference; only a numeric value is supported here", v.position)
                                        emitLine("dc.s  0.0")
                                    }
                                    continue
                                }
                                val valueStr = structFieldAsmValue(fieldVal)
                                when(fieldVal.dt) {
                                    BaseDataType.UBYTE, BaseDataType.BOOL -> emitLine("dc.b  $valueStr")
                                    BaseDataType.BYTE -> emitLine("dc.b  $valueStr")
                                    BaseDataType.UWORD, BaseDataType.WORD -> emitLine("dc.w  $valueStr")
                                    BaseDataType.LONG -> emitLine("dc.l  $valueStr")
                                    BaseDataType.POINTER -> emitLine("dc.l  $valueStr")
                                    else -> error("unsupported struct field type ${fieldVal.dt} for ${v.name}")
                                }
                            }
                        }
                    }
                } else if (dt.elementType().isFloat) {
                    // 4-byte IEEE singles; the integer path below would store truncated values
                    if (init.elements.any { it is IRStSymbolicReference.Symbol }) {
                        errors?.err("float array '${v.name}' is initialized with a symbol reference; only numeric values are supported here", v.position)
                    }
                    val floatValues = init.elements.map { elt ->
                        when (elt) {
                            is IRStSymbolicReference.Numeric -> elt.value.toString()
                            is IRStSymbolicReference.BoolValue -> if (elt.value) "1.0" else "0.0"
                            else -> "0.0"
                        }
                    }
                    emitLine("cnop  0,${max(4, v.align.toInt())}")
                    emitRaw("$label:")
                    emitChunkedDc("dc.s", floatValues, v.name)
                } else {
                    // The element stride follows the declared element type: the access code indexes
                    // with target.memorySize(elementType), so a word array must be dc.w.
                    val elemDt = dt.elementType()
                    val elemSize = if (elemDt.isByte || elemDt.isBool) 1 else target.memorySize(elemDt.base)
                    if (elemSize < target.POINTER_MEM_SIZE.toInt() &&
                        init.elements.any { it is IRStSymbolicReference.Symbol }) {
                        // vasm cannot relocate an 8/16-bit symbol reference on this target
                        errors?.err("array '${v.name}' has ${elemSize}-byte elements but is initialized with addresses; use a pointer[] array on this target", v.position)
                    }
                    val values = init.elements.map { elt ->
                        when(elt) {
                            is IRStSymbolicReference.Numeric -> elt.value.toInt().toString()
                            is IRStSymbolicReference.Symbol -> fixNameSymbols(elt.name)
                            is IRStSymbolicReference.BoolValue -> if(elt.value) "1" else "0"
                        }
                    }
                    when (elemSize) {
                        1 -> {
                            emitLine("cnop  0,${max(2, v.align.toInt())}")
                            emitRaw("$label:")
                            emitChunkedDc("dc.b", values, v.name)
                        }
                        2 -> {
                            emitLine("cnop  0,${max(2, v.align.toInt())}")
                            emitRaw("$label:")
                            emitChunkedDc("dc.w", values, v.name)
                        }
                        4 -> {
                            emitLine("cnop  0,${max(elemSize, v.align.toInt())}")
                            emitRaw("$label:")
                            emitChunkedDc("dc.l", values, v.name)
                        }
                        else -> error("expected array element size 1,2 or 4 for ${v.name}")
                    }
                }
            }
            dt.isNumeric || dt.isBool -> {
                val initValue = when(init) {
                    is IRVariableInitializer.Numeric -> init.value.toInt()
                    is IRVariableInitializer.Array -> 0
                    is IRVariableInitializer.Str -> 0
                    null -> 0
                }
                val initFloat = when(init) {
                    is IRVariableInitializer.Numeric -> init.value
                    else -> 0.0
                }
                when(dt) {
                    DataType.BYTE, DataType.UBYTE, DataType.BOOL -> {
                        emitRaw("$label:")
                        emitLine("dc.b  $initValue", v.name)
                    }
                    DataType.WORD, DataType.UWORD -> {
                        emitLine("cnop  0,2")
                        emitRaw("$label:")
                        emitLine("dc.w  $initValue", v.name)
                    }
                    DataType.LONG -> {
                        emitLine("cnop  0,4")
                        emitRaw("$label:")
                        emitLine("dc.l  $initValue", v.name)
                    }
                    DataType.FLOAT -> {
                        emitLine("cnop  0,4")
                        emitRaw("$label:")
                        emitLine("dc.s  $initFloat", v.name)
                    }
                    else -> TODO("initialization value for dt $dt variable ${v.name}")
                }
            }
            dt.isPointer -> {
                val initValue = (init as? IRVariableInitializer.Numeric)?.value?.toLong() ?: 0L
                emitLine("cnop  0,4")
                emitRaw("$label:")
                emitLine("dc.l  $initValue", v.name)
            }
            else -> error("unsupported variable type $dt for ${v.name}")
        }
    }

    // === BSS section ===

    private fun emitConstants() {
        val emitted = mutableSetOf<String>()
        emitRaw("; Constants")
        for (c in program.st.allConstants()) {
            val cv = c.value
            val csn = c.memorySlabName
            if (cv != null) {
                if(c.dt.isFloat) continue     // float constants are emitted as data, not as integer = values
                if (!c.noPrefix) {
                    val label = fixNameSymbols(constLabel(c.name))
                    if (!emitted.add(label)) continue
                    emitRaw("$label = ${cv.toLong()}")
                }
                emitRaw("${fixNameSymbols(c.name)} = ${cv.toLong()}")
            } else if (csn != null) {
                val slab = program.st.lookup(csn) as? IRStMemorySlab
                if (slab != null) {
                    val slabRef = fixNameSymbols(slab.name)
                    if (!c.noPrefix) {
                        val label = fixNameSymbols(constLabel(c.name))
                        if (!emitted.add(label)) continue
                        emitRaw("$label = $slabRef")
                    }
                    emitRaw("${fixNameSymbols(c.name)} = $slabRef")
                }
            }
        }

        // memory-mapped variables (fixed addresses)
        val memvars = program.st.allMemMappedVariables()
        for (mv in memvars.sortedBy { it.address }) {
            emitRaw("${fixNameSymbols(mv.name)} = $${mv.address.toString(16)}")
        }

        if (emitted.isNotEmpty() || memvars.count() > 0)
            emitRaw("")
    }

    // Emit struct/union types as vasm RS structure definitions, so inline asm can reference the
    // size and member offsets by name. RS only defines symbols (no bytes emitted); the counter
    // uses the same packed layout (no alignment padding) as the compiler's member-access codegen.
    private fun emitStructDefs() {
        val structs = program.st.allStructDefs().toList()
        if (structs.isEmpty()) return
        emitRaw("; struct type definitions")
        for (sd in structs) {
            val base = fixNameSymbols(sd.name)
            emitRaw("            RSRESET")
            for ([index, field] in sd.fields.withIndex()) {
                if (sd.isUnion && index > 0)
                    emitRaw("            RSRESET")
                emitRaw("${base}.p8v_${field.name} ${rsFieldSize(field)}")
            }
            if (sd.isUnion)
                emitRaw("            RSSET ${sd.size}")
            emitRaw("${base}_size RS.B 0")
            emitRaw("")
        }
        emitRaw("")
    }

    private fun rsFieldSize(field: IRStStructField): String {
        val elementSize = target.memorySize(field.type, 1)
        val count = field.arraySize ?: 1
        return when (elementSize) {
            1 -> "RS.B $count"
            2 -> "RS.W $count"
            4 -> "RS.L $count"
            else -> "RS.B ${elementSize * count}"
        }
    }


    private fun emitBssSection() {
        val chipramBlocks = if (target.name in setOf("amiga500", "amiga1200")) chipramBlockLabels() else emptySet()

        // 1. Map variables to their sizes and actual M68k alignment requirements
        val allBssVars: List<IRStStaticVariable> = program.st.allVariables().filter { it.inBss }.toList()
        val [chipramBssVars: List<IRStStaticVariable>, normalBssVars: List<IRStStaticVariable>] =
            if (chipramBlocks.isNotEmpty()) {
                allBssVars.partition { it.name.substringBefore('.') in chipramBlocks }
            } else {
                emptyList<IRStStaticVariable>() to allBssVars
            }
        val inlineArrayInstanceNames = program.st.inlineStructArrayInstanceNames()
        val allStructsNoInit: List<IRStStructInstance> = program.st.allStructInstances().filter {
            val def = program.st.lookup(it.structName) as IRStStructDef
            (it.values.isEmpty() || def.isUnion) && it.name !in inlineArrayInstanceNames
        }.toList()
        val [chipramStructsNoInit: List<IRStStructInstance>, normalStructsNoInit: List<IRStStructInstance>] =
            if (chipramBlocks.isNotEmpty()) {
                allStructsNoInit.partition { it.name.substringBefore('.') in chipramBlocks }
            } else {
                emptyList<IRStStructInstance>() to allStructsNoInit
            }
        val allSlabs: List<IRStMemorySlab> = program.st.allMemorySlabs().toList()
        val [chipramSlabs: List<IRStMemorySlab>, normalSlabs: List<IRStMemorySlab>] =
            if (chipramBlocks.isNotEmpty()) {
                allSlabs.partition { it.name.substringBefore('.') in chipramBlocks }
            } else {
                emptyList<IRStMemorySlab>() to allSlabs
            }

        fun emitBssVars(vars: List<IRStStaticVariable>) {
            for ([v, size, alignment] in packedLayouts(vars)) {
                if (alignment >= 2) {
                    emitRaw("    cnop  0,$alignment")
                }
                emitLabel(fixNameSymbols(v.name))
                val typeComment = if(v.dt.isArray) {
                    "array of ${v.length} ${v.dt.elementType()}"
                } else 
                    v.dt.toString()
                emitLine("ds.b  $size    ; $typeComment")
            }
        }

        fun emitStructsNoInit(structs: List<IRStStructInstance>) {
            if (structs.isEmpty()) return
            emitRaw("")
            emitRaw("; struct instances (zeroed)")
            for (si in structs) {
                emitRaw("    cnop  0,2")
                emitLabel(fixNameSymbols(si.name))
                emitLine("ds.b  ${si.size}     ; struct ${si.structName}")
            }
        }

        fun emitSlabs(slabs: List<IRStMemorySlab>) {
            if (slabs.isEmpty()) return
            emitRaw("")
            emitRaw("; memory slabs")
            for (slab in slabs) {
                val alignment = max(2, slab.align.toInt())
                emitRaw("    cnop  0,$alignment")
                emitLabel(fixNameSymbols(slab.name))
                emitLine("ds.b  ${slab.size}")
            }
        }

        // amiga CHIP ram BSS (variables, structs and slabs belonging to chipram blocks)
        if (chipramBssVars.isNotEmpty() || chipramStructsNoInit.isNotEmpty() || chipramSlabs.isNotEmpty()) {
            emitRaw("    section  bss_c,bss,chip   ; amiga CHIP ram bss")
            emitRaw("    cnop  0,4")
            emitBssVars(chipramBssVars)
            emitStructsNoInit(chipramStructsNoInit)
            emitSlabs(chipramSlabs)
        }

        // normal bss section
        emitRaw("    section  .bss,bss    ; bss section")
        emitRaw("    cnop  0,4")
        emitLabel("prog8_bss_section_start")
        emitBssVars(normalBssVars)
        emitStructsNoInit(normalStructsNoInit)
        emitSlabs(normalSlabs)

        // register file (always at the end of BSS variables)
        emitRaw("    ; flat integer virtual register file:")
        emitRaw("    cnop  0,4")
        emitLabel(REGFILE_LABEL)
        emitLine("ds.b  ${regFileLayout.totalSize}")

        // float register file
        if (floatRegFileLayout.totalSize > 0) {
            emitRaw("    ; flat float virtual register file:")
            emitRaw("    cnop  0,4")
            emitLabel(FLOAT_REGFILE_LABEL)
            emitLine("ds.b  ${floatRegFileLayout.totalSize}")
        }

        // define the end of the program (used by startup code for BSS clearing); ELF uses the linker file
        if(program.options.output == OutputType.RAW)
            emitLabel("prog8_program_end")

        emitRaw("    section  .text,code  ; end of bss section")
        emitRaw("")
    }
}
