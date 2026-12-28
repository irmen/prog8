/*
 * Main 6502/65C02 code generator for the new6502gen subproject.
 * Reads an IRProgram (from .p8ir files) and outputs 64tass-compatible assembly.
 *
 * Architecture:
 *   - 200 virtual word registers (r0-r199) in BSS at `p8_regfile` (400 bytes)
 *   - Calling convention slots s0-s5 map to physical CPU registers (A, X, Y, AX, AY, XY)
 *   - LOADHR/STOREHR transfer between virtual regs and physical CPU registers via slot number
 *   - Math routines (mul/div/mod) are emitted as jsr calls to external helpers
 *
 * TEMPORARY: All virtual registers are spilled to memory in the register file.
 * This is extremely wasteful - every operation on a LONG value requires
 * 4 separate load/op/store sequences from/to memory. A proper register
 * allocator should assign frequently-used virtual registers to real CPU
 * registers (zeropage or A/X/Y) to eliminate this spilling overhead.
 * The current approach is a placeholder until register allocation is implemented.
 *
 * IMPORTANT: inline asmsubs must be inlined at the call site, NOT emitted as subroutines.
 * An `inline asmsub` in Prog8 source has its assembly body inserted directly at the call
 * location - no jsr, no .proc/.pend, no rts. The old codegen (FunctionCallAsmGen.kt)
 * checks `sub.inline` and handles this. The IR does NOT preserve the `inline` flag, so
 * the new codegen must either:
 *   a) Add an INLINE attribute to ASMSUB in the IR format, or
 *   b) Rely on the optimizer to inline these before IR generation.
 * Currently inline asmsubs are emitted as regular subroutines which is WRONG - they lack
 * an rts and their return values in A/X/Y are not captured correctly.
 *
 * Instruction translation is dispatched to extension functions in separate files:
 *   InstrLoadStore.kt, InstrArithmetic.kt, InstrBitwise.kt, InstrBranch.kt, InstrControl.kt
 */

package prog8.codegen.new6502

import prog8.code.StStructInstanceBlockName
import prog8.code.assembly.assemblerCommand6502
import prog8.code.assembly.assemblerCommandComment
import prog8.code.core.*
import prog8.code.sanitize
import prog8.codegen.new6502.optimization.PeepholeOptimizer
import prog8.intermediate.*

internal class AsmGen(val program: IRProgram, private val target: ICompilationTarget, val errors: IErrorReporter) {
    private val output = StringBuilder()
    private val cpu get() = target.cpu
    private val regsUsed by lazy { program.registersUsed() }
    val floatMemSize: Int get() = target.FLOAT_MEM_SIZE.toInt()

    companion object {
        const val REGFILE_LABEL = "p8_regfile"
        const val FP_REGFILE_LABEL = "p8_fpregfile"
    }
    
    init {
        require(target.cpu != CpuType.VIRTUAL)
        require(target.FLOAT_MEM_SIZE==5u) { "only 5-byte float format supported"}
    }

    private var labelSeqCounter = 0
    private var lastSourceLine = -1
    private var loopNestingDepth = 0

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
        emitRaw("\t; source: $fileOnly:${pos.line}")
    }

    private val zpAllocator by lazy { ZeropageAllocator(program, target) }
    private val zpAllocations by lazy { zpAllocator.allocate() }
    private fun isZpVar(name: String) = zpAllocator.isZpVar(name)

    // On C64/PET32 the ROM float math routines that use both accumulators (FADDT, FMULTT, FDIVT)
    // skip CONUPK and need the NZ wrapper to set up arisgn and Z flag beforehand.
    // CX16 ROM entries are already fixed and handle this internally.
    val floatTMathSuffix: String get() =
        if(target.name in listOf("c64", "pet32")) "_NZ" else ""

    // On C64/PET32, FAC2 must be loaded last via CONUPK for correct math results
    // and bare T-variant entries need arisgn+Z flag set up (NZ wrapper).
    // On CX16, MOVAF rounds the LSB ("rounded the least significant bit"), so we don't use MOVAF.
    // CONUPK directly loads into FAC2 and is safe on all targets.
    // We use pushFAC1/popFAC (via CONUPK) on C64/PET32 for correct operand ordering (CONUPK quirk),
    // and direct CONUPK loading into FAC2 on other targets.
    val useC64PushPopOperands: Boolean get() =
        target.name in listOf("c64", "pet32")

    // === variable-size virtual register file layout ===
    // Each virtual register (r0-r199) has exactly one datatype throughout the entire program.
    // The regfile layout is computed by scanning all instructions for their register types.
    // Note: fp registers (fr0-fr?) use the FAC accumulator mechanism, not the regfile.
    private data class RegFileLayout(val offsets: Map<Int, Int>, val totalSize: Int)

    private val regFileLayout: RegFileLayout by lazy {
        val allRegs = regsUsed.intRegsTypes
        val offsets = mutableMapOf<Int, Int>()
        var currentOffset = 0
        for ((regNum, type) in allRegs.entries.sortedBy { it.key.value }) {
            if (regNum.value < 0) continue
            offsets[regNum.value] = currentOffset
            currentOffset += dataTypeSize(type)
        }
        RegFileLayout(offsets, currentOffset)
    }

    fun generate(): Boolean {
        PeepholeOptimizer(program).optimize()
        emitHeader()
        emitConstants()
        emitZeropageVariables()
        emitCode()
        emitDataSection()
        emitBssSection()

        val options = program.options
        val asmFile = OutputFiles.of(options, program.name).asm()
        try {
            asmFile.toFile().writeText(output.toString())
        } catch (e: Exception) {
            System.err.println("Failed to write assembly file: ${e.message}")
            return false
        }

        if (options.dumpVariables)
            dumpVariables(program) { name -> zpAllocator.getAllocation(name)?.address }

        if (!options.quiet)
            println("Assembly written to $asmFile")

        return true
    }


    // === emit helpers ===

    fun emitLine(code: String, comment: String = "") {
        output.append("    ")
        output.append(code)
        if (comment.isNotEmpty()) {
            output.append("        ; ")
            output.append(comment)
        }
        output.appendLine()
    }

    fun emitLabel(label: String) {
        // 64tass anonymous labels are single + (forward) or - (backward) only in label definitions.
        // In references you can use ++, +++, --, --- to refer to subsequent ones.
        require(label.length == 1 || label.any { it != '+' && it != '-' }) {
            "Invalid anonymous label '$label': only single '+' or '-' are allowed as label definitions"
        }
        if (label == "+" || label == "-")
            output.appendLine(label)
        else {
            output.appendLine()
            output.appendLine("$label:")
        }
    }

    fun emitRaw(code: String) {
        output.appendLine(code)
    }

    private fun emitInlineBinaryData(chunk: IRInlineBinaryChunk) {
        // same as the regular 6502 backend: reference the file via 64tass' .binary
        // directive instead of embedding every byte (keeps huge binaries out of the .asm)
        val sourceFile = chunk.sourceFile
        if(sourceFile != null) {
            try {
                val outputDir = program.options.outputDir.sanitize()
                val pathForAssembler = outputDir.relativize(sourceFile.sanitize())
                    .normalize()
                    .toString().replace('\\', '/')
                val offset = if(chunk.sourceOffset!=null) ", ${chunk.sourceOffset}" else ""
                val length = if(chunk.sourceLength!=null) ", ${chunk.sourceLength}" else ""
                emitRaw("    .binary \"$pathForAssembler\" $offset $length")
                return
            } catch(_: IllegalArgumentException) {
                // different drive/volume than the output dir: fall through to embedding
            }
        }
        val hexBytes = chunk.data.map { asmHexByte(it.toInt()) }
        for(bytes in hexBytes.chunked(32)) {
            if(bytes.isNotEmpty())
                emitRaw("    .byte  ${bytes.joinToString(", ")}")
        }
    }

    // === register helpers ===
    // Virtual register file layout: variable-size registers at p8_regfile + offset[reg]

    fun regAddrLo(reg: Int): String {
        val offset = regFileLayout.offsets[reg] ?: error("register r$reg has no layout info")
        return "$REGFILE_LABEL+$offset"
    }
    fun regAddrHi(reg: Int): String {
        val offset = regFileLayout.offsets[reg] ?: error("register r$reg has no layout info")
        return "$REGFILE_LABEL+${offset + 1}"
    }
    fun regAddr(reg: Int): String {
        val offset = regFileLayout.offsets[reg] ?: error("register r$reg has no layout info")
        return "$REGFILE_LABEL+$offset"
    }
    fun regAddrByte(reg: Int, byteOffset: Int): String {
        val offset = regFileLayout.offsets[reg] ?: error("register r$reg has no layout info")
        return "$REGFILE_LABEL+${offset + byteOffset}"
    }

    /** Emit CONUPK to load a float from an fp register directly into FAC2. */
    fun emitLoadFAC2FromFpReg(fpReg: Int) {
        emitLine("lda  #<${fpRegAddr(fpReg)}")
        emitLine("ldy  #>${fpRegAddr(fpReg)}")
        emitLine("jsr  floats.CONUPK")
    }

    // === label helpers ===
    // Convert Prog8 scoped names to 64tass-compatible assembly symbols.
    // Matches the naming mechanism from the existing 6502 codegen (AsmGen.fixNameSymbols)
    // but with extra handling for :: in enum constants and byte-selector prefixes from IR.

    fun fixNameSymbols(name: String): String {
        var n = name
        // Replace angle brackets used in auto-generated label names (like existing codegen)
        n = n.replace("<", "prog8_")
        n = n.replace(">", "")
        // Replace static variable hooks (like existing codegen)
        n = n.replace("prog8_lib.P8ZP_SCRATCH_", "P8ZP_SCRATCH_")
        // Prog8 :: scope operator in enum constants
        n = n.replace("::", "_")
        // Hyphens are not valid in 64tass labels
        n = n.replace("-", "_")
        return n
    }

    fun constLabel(name: String): String = "p8c_${fixNameSymbols(name).replace(".", "_")}"

    // Handle IR symbol references that may have LSB (<) or MSB (>) byte-selector prefix
    fun asmSymbolRef(name: String): String {
        val [prefix, rest] = when {
            name.startsWith('<') -> "<" to name.drop(1)
            name.startsWith('>') -> ">" to name.drop(1)
            else -> "" to name
        }
        return when (val node = program.st.lookup(rest)) {
            is IRStStructInstance -> "$prefix${structInstanceRef(node, rest)}"
            else -> "$prefix${fixNameSymbols(rest)}"
        }
    }

    private fun structInstanceRef(node: IRStStructInstance, name: String): String {
        // Uninitialized instances (empty initializer, or unions) are emitted into
        // the prog8_struct_instances_bss block, but the IR bakes in the plain
        // prog8_struct_instances prefix into every reference. Rewrite those to
        // match the emitted block label.
        val def = program.st.lookup(node.structName) as IRStStructDef
        val fixed = fixNameSymbols(name)
        return if (node.values.isEmpty() || def.isUnion) {
            "${StStructInstanceBlockName}_bss.${fixed.substringAfter('.')}"
        } else {
            fixed
        }
    }

    fun resolveSymbolRef(name: String): String {
        return when (val node = program.st.lookup(name)) {
            is IRStConstant -> constLabel(name)
            is IRStStaticVariable, is IRStMemVar,
            is IRStMemorySlab -> fixNameSymbols(name)
            is IRStStructInstance -> structInstanceRef(node, name)
            else -> name      // external/library symbol, keep as-is
        }
    }

    fun dataTypeSize(dt: IRDataType): Int = when (dt) {
        IRDataType.BYTE -> 1
        IRDataType.WORD -> 2
        IRDataType.POINTER -> target.POINTER_MEM_SIZE.toInt()
        IRDataType.LONG -> 4
        IRDataType.FLOAT -> target.FLOAT_MEM_SIZE.toInt()
    }

    // === float constant emission ===

    private val floatConsts = mutableMapOf<Double, String>()

    fun getFloatConstLabel(value: Double): String {
        val existing = floatConsts[value]
        if (existing != null) return existing
        val label = "prog8_float_const_${floatConsts.size}"
        floatConsts[value] = label
        return label
    }

    // === FP register file layout ===

    private val fpRegFileLayout: RegFileLayout by lazy {
        val allFpNums = (regsUsed.floatRegsRead.keys + regsUsed.floatRegsWritten.keys).map { it.value }.distinct().sorted()
        val offsets = mutableMapOf<Int, Int>()
        var currentOffset = 0
        val floatSize = target.FLOAT_MEM_SIZE.toInt()
        for (regNum in allFpNums) {
            offsets[regNum] = currentOffset
            currentOffset += floatSize
        }
        RegFileLayout(offsets, currentOffset)
    }

    fun fpRegAddr(reg: Int): String {
        val offset = fpRegFileLayout.offsets[reg]
            ?: error("fp register fr$reg has no layout info")
        return "$FP_REGFILE_LABEL+$offset"
    }

    private val fpRegFileTotalSize: Int get() = fpRegFileLayout.totalSize

    /** Zero-page temporary pointer address for address computation (2 bytes). */
    val ZP_TEMP: String get() = target.zeropage.SCRATCH_PTR.toHex()

    /** Format a byte value as `$xx` hex for .byte directives (always hex, even for 0-15). */
    private fun asmHexByte(v: Int): String = $$"$$${v.toUByte().toString(16).padStart(2, '0')}"

    // === CPU-aware instruction helpers ===
    // 65C02 supports stz, ina, dea; plain 6502 needs longer sequences

    fun emitStoreZero(target: String) {
        if (cpu == CpuType.CPU65C02)
            emitLine("stz  $target")
        else {
            emitLine("lda  #0")
            emitLine("sta  $target")
        }
    }

    fun emitIncrementA() {
        if (cpu == CpuType.CPU65C02)
            emitLine("ina")
        else {
            emitLine("clc")
            emitLine("adc  #1")
        }
    }

    fun emitDecrementA() {
        if (cpu == CpuType.CPU65C02)
            emitLine("dea")
        else {
            emitLine("sec")
            emitLine("sbc  #1")
        }
    }

    fun emitUnconditionalBranch(label: String) {
        if (cpu == CpuType.CPU65C02)
            emitLine("bra  $label")
        else
            emitLine("jmp  $label")
    }

    fun is65C02() = cpu == CpuType.CPU65C02

    /** Look up an asmsub parameter that maps to a CX16 virtual register. */
    fun asmSubParamTarget(fnLabel: String, argIndex: Int): String? {
        for (block in program.blocks) {
            for (element in block.children) {
                if (element is IRAsmSubroutine && element.label == fnLabel) {
                    if (argIndex < element.parameters.size) {
                        val reg = element.parameters[argIndex].reg.registerOrPair
                        if (reg != null && reg in Cx16VirtualRegisters) {
                            return "cx16.${reg.name.lowercase()}"
                        }
                    }
                    return null
                }
            }
        }
        return null
    }

    // === header and startup ===

    private fun emitHeader() {
        val options = program.options
        emitRaw("; Program: ${program.name}")
        emitRaw("; Generated by prog8 new 6502 codegen")
        emitRaw("; prog8 compiler version: ${options.compilerVersion.version}")
        options.compilerVersion.gitSha?.let { emitRaw("; prog8 compiler commit: $it") }
        options.compilerVersion.gitDate?.let { emitRaw("; prog8 compiler date: $it") }
        emitRaw("; Target CPU: ${cpu.name}")
        emitRaw("; Output: ${options.output.name}  Launcher: ${options.launcher.name}")
        assemblerCommand6502(options, program.name)?.let { emitRaw(assemblerCommandComment(it)) }
        emitRaw("")
        when (cpu) {
            CpuType.CPU65C02 -> emitRaw(".cpu  'w65c02'")
            CpuType.CPU6502 -> emitRaw(".cpu  '6502'")
            else -> throw IllegalArgumentException("invalid cpu type for this code generator: $cpu")
        }
        emitRaw(".enc 'none'")
        emitRaw("")
        emitRaw("; ASM PEEPHOLE OPTIMIZER")
        emitRaw(";   This codegen runs an asm-level peephole optimizer over the emitted")
        emitRaw(";   instructions. It uses the '; Subroutine:' markers (see below) to delimit")
        emitRaw(";   code units for scope-bounded analyses (e.g. dead register-slot detection).")
        emitRaw(";   Do NOT rename, remove, or otherwise alter those markers, or the")
        emitRaw(";   optimizer may produce incorrect output.")
        emitRaw("")
        val zp = target.zeropage
        emitRaw("; zero-page scratch registers (used for address computation and temp values)")
        emitRaw("P8ZP_SCRATCH_B1  = ${zp.SCRATCH_B1}    ; byte")
        emitRaw("P8ZP_SCRATCH_REG = ${zp.SCRATCH_REG}    ; byte  (must be B1+1)")
        emitRaw("P8ZP_SCRATCH_W1  = ${zp.SCRATCH_W1}    ; word  (2 bytes)")
        emitRaw("P8ZP_SCRATCH_W2  = ${zp.SCRATCH_W2}    ; word  (2 bytes)")
        emitRaw("P8ZP_SCRATCH_PTR = ${zp.SCRATCH_PTR}    ; word  (pointer)")
        if(target.name=="c64") {
            if(options.floats)
                emitRaw("PROG8_C64_BANK_CONFIG=31  ; basic+IO+kernal")
            else
                emitRaw("PROG8_C64_BANK_CONFIG=30  ; IO+kernal, no basic")
        }
        emitRaw("")

        // user-supplied symbol definitions
        if (options.symbolDefs.isNotEmpty()) {
            emitRaw("; -- user supplied symbols on the command line")
            for ((name, value) in options.symbolDefs) {
                emitRaw("$name = $value")
            }
            emitRaw("")
        }

        // launcher / output type header
        emitLauncher()
    }

    private fun emitLauncher() {
        val options = program.options
        val loadAddr = options.loadAddress

        when (options.output) {
            OutputType.LIBRARY -> {
                emitRaw("; ---- library assembler program ----")
                emitRaw("* = ${loadAddr.toHex()}")
                emitLabel("prog8_program_start")
                emitLine("jmp  p8b_main.p8s_start")
                emitRaw("")
            }

            OutputType.RAW -> {
                emitRaw("; ---- raw assembler program ----")
                emitRaw("* = ${loadAddr.toHex()}")
                emitLabel("prog8_program_start")
                emitStartupSequence()
            }

            OutputType.PRG -> {
                when (options.launcher) {
                    CbmPrgLauncherType.BASIC -> {
                        emitRaw("; ---- basic program with sys call ----")
                        emitRaw("* = ${loadAddr.toHex()}")
                        emitLabel("prog8_program_start")
                        emitRaw("    .word  (+), ${java.time.LocalDate.now().year}")
                        emitRaw($$"    .null  $9e, format(' %d ', prog8_entrypoint), $3a, $8f, ' prog8'")
                        emitLabel("+")
                        emitRaw("    .word  0")
                        emitLabel("prog8_entrypoint")
                        emitStartupSequence()
                    }
                    CbmPrgLauncherType.NONE -> {
                        emitRaw("; ---- program without basic sys call ----")
                        emitRaw("* = ${loadAddr.toHex()}")
                        emitLabel("prog8_program_start")
                        emitStartupSequence()
                    }
                }
            }

            OutputType.XEX -> {
                emitRaw("; ---- atari xex program ----")
                emitRaw("* = ${loadAddr.toHex()}")
                emitLabel("prog8_program_start")
                emitStartupSequence()
            }

            else -> error("Unsupported output type: ${options.output}")
        }
    }

    private fun emitStartupSequence() {
        emitLine("cld")
        emitLine("tsx")
        emitLine("stx  prog8_lib.orig_stackpointer")
        if (!program.options.noSysInit) {
            emitLine("jsr  p8_sys_startup.init_system")
        }
        emitLine("jsr  p8_sys_startup.init_system_phase2")
        if (program.options.zeropage !in arrayOf(ZeropageType.BASICSAFE, ZeropageType.DONTUSE)) {
            emitLine("lda  #>sys.reset_system")
            emitLine("pha")
            emitLine("lda  #<sys.reset_system")
            emitLine("pha")
        }
        if (target.name=="cx16" && program.options.floats) {
            emitLine("lda  #4")
            emitLine("sta  $01")    // to use floats, make sure Basic rom is banked in
        }
        emitLine("jsr  p8b_main.p8s_start")
        emitLine("jmp  p8_sys_startup.cleanup_at_exit")
    }

    private fun emitConstants() {
        val emitted = mutableSetOf<String>()
        emitRaw("; Constants")
        for (c in program.st.allConstants()) {
            val cv = c.value
            val csn = c.memorySlabName
            if (cv != null) {
                if (!c.noPrefix) {
                    val label = constLabel(c.name)
                    if (!emitted.add(label)) continue
                    emitRaw("$label = ${cv.toLong()}")
                }
                emitRaw("${fixNameSymbols(c.name)} = ${cv.toLong()}")
            } else if (csn != null) {
                val slab = program.st.lookup(csn) as? IRStMemorySlab
                if (slab != null) {
                    val slabRef = fixNameSymbols(slab.name)
                    if (!c.noPrefix) {
                        val label = constLabel(c.name)
                        if (!emitted.add(label)) continue
                        emitRaw("$label = $slabRef")
                    }
                    emitRaw("${fixNameSymbols(c.name)} = $slabRef")
                }
            }
        }
        emitRaw("")

        // Memory-mapped I/O addresses (used by inline assembly).
        // Skip P8ZP_SCRATCH variables - they're already defined in the header.
        val memMapped = program.st.allMemMappedVariables()
            .filterNot { it.name.startsWith("P8ZP_SCRATCH") || it.name.startsWith("prog8_lib.P8ZP_SCRATCH") }
            .toList()
        if (memMapped.isNotEmpty()) {
            emitRaw("; Memory-mapped variables")
            for (mm in memMapped) {
                emitRaw("${mm.name} = ${mm.address.toHex()}")
            }
            emitRaw("")
        }


    }

    // === main code emission ===

    private fun emitZpVariableInits() {
        val zpInitVars = program.st.allVariables().filter { v ->
            isZpVar(v.name) && v.initializationValue != null
        }.toList()
        if (zpInitVars.isEmpty()) return

        emitRaw("; initialize zeropage variables with initial values")
        for (v in zpInitVars.sortedBy { it.name }) {
            val label = fixNameSymbols(v.name)
            val init = v.initializationValue ?: continue
            when (init) {
                is IRVariableInitializer.Numeric -> {
                    val value = init.value.toInt()
                    when {
                        v.dt.isByte || v.dt.isBool -> {
                            emitZeroOrValue(value, label)
                        }
                        v.dt.isWord || v.dt.isPointer -> {
                            if (value == 0) {
                                emitStoreZero(label)
                                emitStoreZero("${label}+1")
                            } else {
                                emitLine("lda  #<${value.toHex()}")
                                emitLine("sta  $label")
                                emitLine("lda  #>${value.toHex()}")
                                emitLine("sta  ${label}+1")
                            }
                        }
                        v.dt.isLong -> {
                            for (i in 0 until 4) {
                                val byteVal = (value shr (i * 8)) and 0xFF
                                emitZeroOrValue(byteVal, "${label}+$i")
                            }
                        }
                        v.dt.isFloat -> {
                            val bytes = target.getFloatAsmBytes(init.value)
                            for ([i, b] in bytes.split(",").withIndex()) {
                                emitLine("lda  #$b")
                                emitLine("sta  ${label}+$i")
                            }
                        }
                        else -> {}
                    }
                }
                is IRVariableInitializer.Str, is IRVariableInitializer.Array -> {
                    // String/array ZP inits are handled by generateStringArrayInits in IRCodeGen
                    // which creates shadow variables and MEMCOPY instructions.
                }
            }
        }
    }

    private fun emitZeroOrValue(value: Int, label: String) {
        if (value == 0)
            emitStoreZero(label)
        else {
            emitLine("lda  #${value.toHex()}")
            emitLine("sta  $label")
        }
    }

    private fun emitCode() {
        if (program.options.output == OutputType.LIBRARY) {
            // The jump table ABI wants the main block's table at load address+3, directly
            // after the startup jmp; the init routine is only reached via jsr, so it can go last.
            emitBlocks()
            emitGlobalInits()
        } else {
            emitGlobalInits()
            emitBlocks()
        }
    }

    private fun emitGlobalInits() {
        emitLabel("run_global_inits")
        translateChunk(program.globalInits)
        emitZpVariableInits()
        emitLine("rts")
        emitRaw("")
    }

    private fun emitBlocks() {
        for (block in program.blocks) {
            val addr = block.options.address
            if (addr != null) {
                emitRaw("* = ${addr.toHex()}")
            }
            val scopeDirective = if (block.options.forceOutput) ".block" else ".proc"
            emitRaw("${block.label}  $scopeDirective")
            emitRaw("; Block: ${block.label}")
            // Collect all top-level subroutine labels to check for nesting
            val topLevelSubLabels = block.children.filterIsInstance<IRSubroutine>().map { it.label }.toSet()
            for (element in block.children) {
                when (element) {
                    is IRSubroutine -> {
                        // Skip subroutines that are nested inside another top-level subroutine
                        val isNested = topLevelSubLabels.any { subLabel ->
                            subLabel != element.label && element.label.startsWith("$subLabel.")
                        }
                        if (!isNested) emitSubroutine(element)
                    }
                    is IRAsmSubroutine -> {
                        // Skip inline ASMSUBs - they are inlined at the call site, not emitted as subroutines
                        if (element.isInline) continue
                        // Skip ASMSUBs that are nested inside a top-level subroutine
                        val isNested = topLevelSubLabels.any { subLabel -> element.label.startsWith("$subLabel.") }
                        if (!isNested) emitAsmSubroutine(element)
                    }
                    is IRCodeChunk -> {
                        if (element.label != null) emitLabel(element.label!!)
                        translateChunk(element)
                    }
                    is IRLoopChunk -> translateLoopChunk(element)
                    is IRInlineAsmChunk -> emitRaw(element.assembly)
                    is IRInlineBinaryChunk -> emitInlineBinaryData(element)
                }
            }
            val endDirective = if (block.options.forceOutput) ".bend" else ".pend"
            emitRaw("  $endDirective")
            emitRaw("")
        }
    }

    private fun unscopedName(scopedName: String): String =
        scopedName.substringAfterLast('.')

    /** Check if a child element (SUB or ASMSUB) is nested inside a parent subroutine */
    private fun isNestedChild(childLabel: String, parentSub: IRSubroutine): Boolean =
        childLabel.startsWith(parentSub.label + ".")

    private fun emitSubroutine(sub: IRSubroutine) {
        // asm-peephole boundary marker — the '; Subroutine:' and '; End of subroutine:'
        // lines emitted here are parsed by the asm peephole optimizer to delimit code
        // units (e.g. for dead register-slot detection). Do not alter/rename/remove them.
        emitRaw("; ---- Subroutine: ${sub.label} ----")
        val firstChunk = sub.chunks.filterIsInstance<IRCodeChunk>().firstOrNull()
        if (firstChunk != null)
            emitSourceComment(firstChunk.sourceLinesPositions)
        emitRaw("")
        emitRaw("${sub.label}  .proc")
        if (sub.label == "p8b_main.p8s_start") {
            // these need to happen even if something calls main.start directly (without startup logic - for example if this is a library)
            emitLine("jsr  prog8_lib.program_startup_clear_bss")
            emitLine("jsr  run_global_inits")
        }
        for (chunk in sub.chunks) {
            when (chunk) {
                is IRCodeChunk -> {
                    // skip chunk label if it matches the subroutine name (already defined by .proc)
                    val uname = unscopedName(sub.label)
                    if (chunk.label != sub.label && chunk.label != uname) {
                        val cl = chunk.label
                        if (cl != null) emitLabel(cl)
                    }
                    translateChunk(chunk)
                }
                is IRLoopChunk -> translateLoopChunk(chunk)
                is IRInlineAsmChunk -> {
                    val cl = chunk.label
                    // skip label if it matches the subroutine name (already defined by .proc)
                    val uname = unscopedName(sub.label)
                    if (cl != null && cl != sub.label && cl != uname) emitLabel(cl)
                    emitRaw(chunk.assembly)
                }
                is IRInlineBinaryChunk -> {
                    val cl = chunk.label
                    if (cl != null) emitLabel(cl)
                    emitInlineBinaryData(chunk)
                }
            }
        }
        // Emit nested SUBs and ASMSUBs (those whose name starts with this subroutine's label + ".")
        for (block in program.blocks) {
            for (element in block.children) {
                if (element is IRSubroutine && isNestedChild(element.label, sub)) {
                    emitNestedSubroutine(element)
                } else if (element is IRAsmSubroutine && isNestedChild(element.label, sub)) {
                    emitRaw("")
                    emitRaw("    ; source: ${element.position}")
                    emitRaw("    ${unscopedName(element.label)}  .proc")
                    emitRaw(element.asmChunk.assembly)
                    emitRaw("    .pend")
                }
            }
        }
        // Nested subroutines (.proc/.pend) are emitted inside the parent scope above.
        // They don't need their own '; Subroutine:' markers — they're bounded by the
        // parent's markers and the .pend here.
        emitRaw(".pend")
        emitRaw("; End of subroutine: ${sub.label}")
        emitRaw("")
    }

    /** Emit a nested subroutine (uses unscoped name since it's inside parent scope) */
    private fun emitNestedSubroutine(sub: IRSubroutine) {
        // asm-peephole boundary marker for this nested code unit — do not alter/rename/remove.
        emitRaw("")
        emitRaw("    ; ---- Subroutine: ${sub.label} ----")
        emitRaw("    ; source: ${sub.position}")
        emitRaw("    ${unscopedName(sub.label)}  .proc")
        for (chunk in sub.chunks) {
            when (chunk) {
                is IRCodeChunk -> {
                    val cl = chunk.label
                    if (cl != null && cl != sub.label) emitRaw("    $cl:")
                    for (index in chunk.instructions.indices) {
                        val insn = chunk.instructions[index]
                        emitRaw("        ; $insn")
                        translateInstruction(insn, chunk.instructions.getOrNull(index + 1))
                    }
                }
                is IRLoopChunk -> {
                    // nested loop inside nested sub: emit inline handling via labels and Y
                    val label = chunk.label!!
                    val tripVal = if(chunk.trip==256) 0 else chunk.trip
                    emitRaw("    ldy  #$tripVal")
                    emitRaw("    $label:")
                    for(bodyChunk in chunk.body) {
                        when(bodyChunk) {
                            is IRCodeChunk -> {
                                val cl2 = bodyChunk.label
                                if(cl2!=null && cl2!=label) emitRaw("    $cl2:")
                                emitRaw("    tya        ; save loop counter Y")
                                emitRaw("    pha")
                                for(index in bodyChunk.instructions.indices) {
                                    val insn = bodyChunk.instructions[index]
                                    emitRaw("        ; $insn")
                                    translateInstruction(insn, bodyChunk.instructions.getOrNull(index + 1))
                                }
                                emitRaw("    pla")
                                emitRaw("    tay        ; restore loop counter Y")
                            }
                            is IRLoopChunk -> {
                                // deep nesting: recurse via same handling (simplified)
                                emitRaw("    ; nested loop ${bodyChunk.label} trip ${bodyChunk.trip}")
                                val innerLabel = bodyChunk.label!!
                                val innerTrip = if(bodyChunk.trip==256) 0 else bodyChunk.trip
                                emitRaw("    tya")
                                emitRaw("    pha")
                                emitRaw("    ldy  #$innerTrip")
                                emitRaw("    $innerLabel:")
                                for(innerBody in bodyChunk.body) if(innerBody is IRCodeChunk) {
                                    emitRaw("    tya        ; save outer loop counter Y")
                                    emitRaw("    pha")
                                    for(index in innerBody.instructions.indices){
                                        val insn = innerBody.instructions[index]
                                        emitRaw("        ; $insn")
                                        translateInstruction(insn, innerBody.instructions.getOrNull(index + 1))
                                    }
                                    emitRaw("    pla")
                                    emitRaw("    tay        ; restore outer loop counter Y")
                                }
                                emitRaw("    dey")
                                emitRaw("    bne  $innerLabel")
                                emitRaw("    pla")
                                emitRaw("    tay")
                            }
                            else -> {}
                        }
                    }
                    emitRaw("    dey")
                    emitRaw("    bne  $label")
                }
                is IRInlineAsmChunk -> {
                    val cl = chunk.label
                    if (cl != null && cl != sub.label) emitRaw("    $cl:")
                    chunk.assembly.lineSequence().forEach { line ->
                        if (line.isNotBlank()) emitRaw("    $line")
                    }
                }
                is IRInlineBinaryChunk -> {
                    val cl = chunk.label
                    if (cl != null) emitRaw("    $cl:")
                    emitInlineBinaryData(chunk)
                }
            }
        }
        emitRaw("    .pend")
        emitRaw("    ; End of subroutine: ${sub.label}")
    }

    private fun emitAsmSubroutine(sub: IRAsmSubroutine) {
        // Skip ASMSUBs that are nested inside a subroutine - they are emitted by emitSubroutine
        for (block in program.blocks) {
            for (element in block.children) {
                if (element is IRSubroutine && isNestedChild(sub.label, element))
                    return
            }
        }
        val addr = sub.address
        if (addr != null) {
            emitLine("* = $addr")
        }
        // asm-peephole boundary marker — do not alter/rename/remove.
        emitRaw("")
        emitRaw("; ---- Subroutine: ${sub.label} ----")
        emitRaw("${sub.label}  .proc")
        emitRaw(sub.asmChunk.assembly)
        emitRaw(".pend")
        emitRaw("; End of subroutine: ${sub.label}")
        emitRaw("")
    }

    private fun translateLoopChunk(loop: IRLoopChunk) {
        val label = loop.label!!
        val needsSave = loopNestingDepth > 0
        if(needsSave) {
            emitLine("tya")
            emitLine("pha")
        }
        val tripVal = if(loop.trip==256) 0 else loop.trip
        // trip >256 should not occur on 6502 due to AstChecker; but handle truncated
        if(loop.trip>256) {
            // fallback: use WORD counter via p8_regfile? For now emit warning and truncate
            emitRaw("; WARNING: loop trip ${loop.trip} >256 truncated to byte for 6502")
        }
        emitLine("ldy  #$tripVal")
        emitLabel(label)
        loopNestingDepth++
        // Save/restore Y once around the whole body: a conditional branch between body chunks
        // would otherwise skip a per-chunk restore and leave the loop counter and stack corrupted.
        emitLine("tya", "save loop counter Y")
        emitLine("pha")
        for(chunk in loop.body) {
            when(chunk) {
                is IRCodeChunk -> {
                    val cl = chunk.label
                    if(cl!=null && cl!=label) emitLabel(cl)
                    translateChunk(chunk)
                }
                is IRLoopChunk -> translateLoopChunk(chunk)
                is IRInlineAsmChunk -> {
                    val cl = chunk.label
                    if(cl!=null) emitLabel(cl)
                    emitRaw(chunk.assembly)
                }
                is IRInlineBinaryChunk -> {
                    val cl = chunk.label
                    if(cl!=null) emitLabel(cl)
                    emitInlineBinaryData(chunk)
                }
            }
        }
        emitLine("pla")
        emitLine("tay", "restore loop counter Y")
        loopNestingDepth--
        emitLine("dey")
        emitLine("bne  $label")
        if(needsSave) {
            emitLine("pla")
            emitLine("tay")
        }
    }

    private fun translateChunk(chunk: IRCodeChunk) {
        emitSourceComment(chunk.sourceLinesPositions)
        for (index in chunk.instructions.indices) {
            translateInstruction(chunk.instructions[index], chunk.instructions.getOrNull(index + 1))
        }
    }

    // === instruction dispatch ===

    private fun translateInstruction(insn: IRInstruction, nextInstruction: IRInstruction? = null) {
        emitRaw("        ; $insn")
        insn.hardwareSlot?.let { hw ->
            val slotNames = mapOf(0 to "A", 1 to "X", 2 to "Y", 3 to "AX", 4 to "AY", 5 to "XY")
            slotNames[hw.slot.value]?.let { name -> emitRaw("        ; slot ${hw.slot} == $name") }
        }
        when (insn.opcode) {
            Opcode.NOP -> {}
            Opcode.BREAKPOINT -> emitLine("brk")

            Opcode.LOAD, Opcode.LOADM, Opcode.LOADR, Opcode.LOADX, Opcode.LOADHR, Opcode.LOADI,
            Opcode.LOADMZ, Opcode.LOADMS, Opcode.LOADMZL, Opcode.LOADMSL,
            Opcode.LOADIZ, Opcode.LOADIS, Opcode.LOADIZL, Opcode.LOADISL,
            Opcode.STOREM, Opcode.STOREX, Opcode.STOREZM, Opcode.STOREZI, Opcode.STOREIM, Opcode.STOREZX, Opcode.STOREHR, Opcode.STOREI,
            Opcode.LOADP_INC, Opcode.STOREP_INC,
            Opcode.LOADP_DEC, Opcode.STOREP_DEC,
            Opcode.LOADHFACZERO, Opcode.LOADHFACONE,
            Opcode.STOREHFACZERO, Opcode.STOREHFACONE -> translateLoadStore(insn, nextInstruction)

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
            Opcode.CMP, Opcode.CMPI -> translateArithmetic(insn)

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
            Opcode.SQRT, Opcode.SQUARE, Opcode.SGN,
            Opcode.FFROMUB, Opcode.FFROMSB, Opcode.FFROMUW, Opcode.FFROMSW, Opcode.FFROMSL,
            Opcode.FTOUB, Opcode.FTOSB, Opcode.FTOUW, Opcode.FTOSW, Opcode.FTOSL,
            Opcode.FABS, Opcode.FSIN, Opcode.FCOS, Opcode.FTAN, Opcode.FATAN,
            Opcode.FPOW, Opcode.FLN, Opcode.FLOG,
            Opcode.FROUND, Opcode.FFLOOR, Opcode.FCEIL,
            Opcode.FCOMP -> translateControl(insn)
        }
    }

    // === struct type definitions ===

    private fun emitStructDefs() {
        val structs = program.st.allStructDefs().toList()
        if (structs.isEmpty()) return
        emitRaw("; struct type definitions")
        for (sd in structs) {
            if(sd.isUnion) {
                // NB: .union takes no constructor parameters, unlike .struct
                emitRaw("${fixNameSymbols(sd.name)}  .union")
                emitStructDefFields(sd) { "?" }
                emitRaw("    .endunion")
                emitRaw("${fixNameSymbols(sd.name)}_size=${sd.size}")
            } else {
                val paramFields = sd.fields.filter { it.arraySize == null }
                val structargs = paramFields.indices.joinToString(",") { "f$it" }
                emitRaw("${fixNameSymbols(sd.name)}  .struct $structargs")
                var paramIdx = 0
                emitStructDefFields(sd) { "\\f${paramIdx++}" }
                emitRaw("    .endstruct")
                emitRaw("${fixNameSymbols(sd.name)}_size=${sd.size}")
            }
            emitRaw("")
        }
        emitRaw("")
    }

    private fun emitStructDefFields(sd: IRStStructDef, scalarValue: () -> String) {
        for (field in sd.fields) {
            val fieldName = "p8v_${field.name}"
            val arrSize = field.arraySize
            val effectiveDt = if(arrSize != null) field.type.elementType() else field.type
            if (effectiveDt.isFloat) {
                val floatSize = target.FLOAT_MEM_SIZE.toInt()
                if (arrSize != null) {
                    emitRaw("  $fieldName .fill ${floatSize*arrSize}, ?")
                } else {
                    emitRaw("  $fieldName .fill $floatSize, ${scalarValue()}")
                }
            } else {
                val type = structDefFieldAsmType(effectiveDt)
                if (arrSize != null) {
                    val anon = List(arrSize) { "?" }.joinToString(",")
                    emitRaw("  $fieldName $type $anon")
                } else {
                    emitRaw("  $fieldName $type ${scalarValue()}")
                }
            }
        }
    }

    private fun structDefFieldAsmType(type: DataType): String = when {
        type.isBool || type.isUnsignedByte -> ".byte"
        type.isSignedByte -> ".char"
        type.isUnsignedWord || type.isPointer -> ".word"
        type.isSignedWord -> ".sint"
        type.isLong -> ".dint"
        type.isFloat -> ".byte"
        else -> ".byte"
    }

    private fun emitFloatConstants() {
        if (floatConsts.isEmpty()) return
        emitRaw("; float constants")
        for ((value, label) in floatConsts) {
            val bytes = target.getFloatAsmBytes(value)
            emitRaw("$label  .byte  $bytes    ; float $value")
        }
        emitRaw("")
    }

    // === data section ===

    // Explicitly aligned items are grouped last in ascending order, so each align
    // directive pads once per class instead of once per variable (the same grouping
    // rule as emitBssVars, minus its name re-sort).
    private fun alignedVarsLast(vars: List<IRStStaticVariable>): List<IRStStaticVariable> {
        val [notAligned, aligned] = vars.partition { it.align <= 1u }
        return notAligned + aligned.sortedBy { it.align }
    }

    private fun emitDataSection() {
        emitStructDefs()
        emitRaw("")
        emitFloatConstants()

        // static variables with initialized values (non-BSS, inline with code)
        val initdVars = program.st.allVariables().filter { !it.inBss && !isZpVar(it.name) }.toList()
        if (initdVars.isNotEmpty()) {
            emitRaw("; static variables with initial values")
            // Group by scope prefix and wrap non-block scopes in .block/.bend
            // (so dots in labels are properly resolvable from inside .proc blocks)
            val blockLabels = program.blocks.map { it.label }.toSet()
            val varsByScope = LinkedHashMap<String?, MutableList<IRStStaticVariable>>()
            for (v in initdVars) {
                val scopeName = v.name.substringBefore('.', "")
                val wrapperScope = if (scopeName.isNotEmpty() && scopeName != v.name &&
                    blockLabels.none { it == scopeName || it.endsWith(".$scopeName") }) scopeName else null
                varsByScope.getOrPut(wrapperScope) { mutableListOf() } += v
            }
            for ((scope, vars) in varsByScope) {
                if (scope != null) emitRaw("$scope .block")
                for (v in alignedVarsLast(vars)) {
                    emitAlign(v.align)
                    emitInitializedVariable(v)
                }
                if (scope != null) emitRaw("    .bend")
            }
            emitRaw("")
        }

        // memory slabs in BSS_SLABS section
        val slabs = program.st.allMemorySlabs().toList()
        if (slabs.isNotEmpty()) {
            emitRaw("    .section BSS_SLABS")
            emitRaw("prog8_slabs  .block")
            for (slab in slabs) {
                emitAlign(slab.align)
                val label = fixNameSymbols(slab.name)
                val localLabel = label.substringAfter('.')
                emitLine("$localLabel  .fill  ${slab.size}")
            }
            emitRaw("    .bend")
            emitRaw("    .send BSS_SLABS")
            emitRaw("")
        }

        // struct instances without init values -> BSS (zeroed at startup)
        val allInstances = program.st.allStructInstances().toList()
        val inlineArrayInstanceNames = program.st.inlineStructArrayInstanceNames()
        val [instancesNoInit, instancesWithInit] = allInstances.partition {
            val def = program.st.lookup(it.structName) as IRStStructDef
            it.values.isEmpty() || def.isUnion
        }
        val standaloneInstancesNoInit = instancesNoInit.filterNot { it.name in inlineArrayInstanceNames }
        val standaloneInstancesWithInit = instancesWithInit.filterNot { it.name in inlineArrayInstanceNames }
        if (standaloneInstancesNoInit.isNotEmpty()) {
            emitRaw("    .section BSS")
            emitRaw("prog8_struct_instances_bss  .block")
            for (si in standaloneInstancesNoInit) {
                val label = fixNameSymbols(si.name)
                val instName = label.substringAfter('.')
                emitLine("$instName  .fill  ${si.size}")
            }
            emitRaw("    .bend")
            emitRaw("    .send BSS")
            emitRaw("")
        }

        // struct instances with init values -> STRUCTINSTANCES section
        if (standaloneInstancesWithInit.isNotEmpty()) {
            emitRaw("    .section STRUCTINSTANCES")
            emitRaw("prog8_struct_instances  .block")
            for (si in standaloneInstancesWithInit) {
                val label = fixNameSymbols(si.name)
                val instName = label.substringAfter('.')
                emitLabel(instName)
                emitStructInstanceValues(si)
            }
            emitRaw("    .bend")
            emitRaw("    .send STRUCTINSTANCES")
            emitRaw("")
        }
    }

    private fun emitStructInstanceValues(si: IRStStructInstance) {
        for (fieldValue in si.values) {
            when (val fv = fieldValue.value) {
                is IRStSymbolicReference.Numeric -> {
                    // FLOAT is 5 MFLPT bytes (6502), LONG is 4 bytes; both would
                    // be truncated if emitted as a 2-byte .word, corrupting the
                    // instance layout.
                    when (fieldValue.dt) {
                        BaseDataType.FLOAT -> emitLine("    .byte  [${target.getFloatAsmBytes(fv.value)}]    ; float ${fv.value}")
                        BaseDataType.LONG -> emitLine("    .dint  ${fv.value.toLong()}")
                        BaseDataType.BYTE -> emitLine("    .char  ${fv.value.toInt()}")
                        BaseDataType.UBYTE, BaseDataType.BOOL -> emitLine("    .byte  ${fv.value.toInt()}")
                        BaseDataType.WORD -> emitLine("    .sint  ${fv.value.toInt()}")
                        BaseDataType.UWORD, BaseDataType.STR, BaseDataType.POINTER -> emitLine("    .word  ${fv.value.toInt()}")
                        else -> error("unsupported datatype for struct instance field value: ${fieldValue.dt}")
                    }
                }
                is IRStSymbolicReference.Symbol -> {
                    // an address reference; the field type decides the width, a long field must not
                    // be emitted as a 2-byte .word or every field after it shifts
                    when (fieldValue.dt) {
                        BaseDataType.LONG -> emitLine("    .dword  ${asmSymbolRef(fv.name)}")
                        BaseDataType.BYTE -> emitLine("    .char  ${asmSymbolRef(fv.name)}")
                        BaseDataType.UBYTE, BaseDataType.BOOL -> emitLine("    .byte  ${asmSymbolRef(fv.name)}")
                        BaseDataType.WORD -> emitLine("    .sint  ${asmSymbolRef(fv.name)}")
                        else -> emitLine("    .word  ${asmSymbolRef(fv.name)}")
                    }
                }
                is IRStSymbolicReference.BoolValue -> {
                    val v = if (fv.value) 1 else 0
                    emitLine("    .byte  $v")
                }
            }
        }
    }

    private fun emitAlign(align: UInt) {
        if (align > 1u) {
            emitLine(".align  ${align.toHex()}")
        }
    }

    private fun emitInitializedVariable(v: IRStStaticVariable) {
        val dt = v.dt
        val label = fixNameSymbols(v.name)
        val init = v.initializationValue

        when {
            dt.isSplitWordArray(target) -> {
                // Emit _lsb/_msb halves directly as chunked .byte lines.
                // (Avoids a single giant := helper-array line for large arrays.)
                val numElements = v.length?.toInt() ?: 0
                val elements = when (init) {
                    is IRVariableInitializer.Array -> init.elements
                    else -> List(numElements) { IRStSymbolicReference.Numeric(0.0) }
                }
                val lsbValues = elements.map {
                    when (it) {
                        is IRStSymbolicReference.Numeric -> (it.value.toInt() and 0xFF).toString()
                        is IRStSymbolicReference.BoolValue -> if (it.value) "1" else "0"
                        is IRStSymbolicReference.Symbol -> "<${asmSymbolRef(it.name)}"
                    }
                }
                val msbValues = elements.map {
                    when (it) {
                        is IRStSymbolicReference.Numeric -> ((it.value.toInt() shr 8) and 0xFF).toString()
                        is IRStSymbolicReference.BoolValue -> "0"
                        is IRStSymbolicReference.Symbol -> ">${asmSymbolRef(it.name)}"
                    }
                }
                emitLabel("${label}_lsb")
                for (chunk in lsbValues.chunked(32)) {
                    if(chunk.isNotEmpty())
                        emitLine(".byte  ${chunk.joinToString(", ")}")
                }
                emitLabel("${label}_msb")
                for (chunk in msbValues.chunked(32)) {
                    if(chunk.isNotEmpty())
                        emitLine(".byte  ${chunk.joinToString(", ")}")
                }
            }

            dt.isString -> {
                when (init) {
                    is IRVariableInitializer.Str -> {
                        val bytes = program.encoding.encodeString(init.text, init.encoding) + 0.toUByte()
                        val hexBytes = bytes.map { "$${it.toString(16).padStart(2, '0')}" }
                        emitRaw("$label\t; ${init.encoding.name}:\"${init.text.escape()}\"")
                        for (chunk in hexBytes.chunked(16)) {
                            emitLine(".byte  ${chunk.joinToString(", ")}")
                        }
                    }
                    else -> emitRaw("$label  .byte  ?")
                }
            }

            dt.isArray -> {
                val hasExplicitInit = init is IRVariableInitializer.Array
                if(dt.sub == BaseDataType.STRUCT_INSTANCE) {
                    val elements = (init as? IRVariableInitializer.Array)?.elements.orEmpty()
                    emitLabel(label)
                    for(elt in elements) {
                        val sym = (elt as? IRStSymbolicReference.Symbol)?.name ?: error("expected struct instance symbol for ${v.name}")
                        val instanceName = sym.removePrefix("@")
                        val instance = program.st.lookup(instanceName) as? IRStStructInstance ?: error("struct instance $instanceName not found for ${v.name}")
                        if(instance.values.isEmpty()) {
                            emitLine(".fill  ${instance.size}, 0")
                        } else {
                            emitStructInstanceValues(instance)
                        }
                    }
                } else if (dt.elementType().isFloat) {
                    val bytes = when (init) {
                        is IRVariableInitializer.Array -> init.elements.map {
                            when (it) {
                                is IRStSymbolicReference.Numeric -> target.getFloatAsmBytes(it.value)
                                else -> List(target.FLOAT_MEM_SIZE.toInt()) { 0 }.joinToString(",") { $$"$00" }
                            }
                        }.flatMap { it.split(",").map { s -> s.trim() } }
                        else -> {
                            val numElements = v.length?.toInt() ?: 0
                            (0 until numElements).flatMap {
                                target.getFloatAsmBytes(0.0).split(",").map { s -> s.trim() }
                            }
                        }
                    }
                    val floatSize = target.FLOAT_MEM_SIZE.toInt()
                    emitLabel(label)
                    for (chunk in bytes.chunked(floatSize)) {
                        emitLine("  .byte  ${chunk.joinToString(", ")}")
                    }
                } else {
                    val values = when (init) {
                        is IRVariableInitializer.Array -> init.elements.map {
                            when (it) {
                                is IRStSymbolicReference.Numeric -> {
                                    val v = it.value.toInt()
                                    if(dt.elementType().isByteOrBool)
                                        asmHexByte(v)
                                    else
                                        "$v"
                                }
                                is IRStSymbolicReference.BoolValue -> if (it.value) "1" else "0"
                                is IRStSymbolicReference.Symbol -> asmSymbolRef(it.name)
                            }
                        }
                        else -> {
                            val numElements = v.length?.toInt() ?: 0
                            List(numElements.coerceAtLeast(1)) { "0" }
                        }
                    }
                    val directive = when {
                        dt.elementType().isUnsignedByte || dt.elementType().isBool -> ".byte"
                        dt.elementType().isSignedByte -> ".char"
                        dt.elementType().isUnsignedWord || dt.elementType().isPointer -> ".word"
                        dt.elementType().isSignedWord -> ".sint"
                        dt.elementType().isLong -> ".dint"
                        else -> ".byte"
                    }
                    // Use .fill for zero-initialized arrays (no explicit init values)
                    if (!hasExplicitInit && values.all { it == "0" || it == $$"$00" }) {
                        emitRaw("$label  .fill  ${values.size}")
                    } else if (values.size <= 16) {
                        emitRaw("$label  $directive ${values.joinToString(",")}")
                    } else {
                        emitLabel(label)
                        for (chunk in values.chunked(16)) {
                            emitLine("  $directive ${chunk.joinToString(",")}")
                        }
                    }
                }
            }

            dt.isFloat -> {
                when (init) {
                    is IRVariableInitializer.Numeric -> {
                        val bytes = target.getFloatAsmBytes(init.value)
                        emitRaw("$label  .byte  $bytes  ; float ${init.value}")
                    }
                    else -> {
                        val bytes = List(target.FLOAT_MEM_SIZE.toInt()) { 0 }.joinToString(",") { $$"$00" }
                        emitRaw("$label  .byte  $bytes  ; float 0")
                    }
                }
            }

            else -> {
                // single numeric value (byte/word/long)
                val value = when (init) {
                    is IRVariableInitializer.Numeric -> init.value.toInt()
                    else -> 0
                }
                val directive = when {
                    dt.isSignedByte -> ".char"
                    dt.isByteOrBool -> ".byte"
                    dt.isSignedWord -> ".sint"
                    dt.isWord || dt.isPointer -> ".word"
                    dt.isLong -> ".dint"
                    else -> TODO("unexpected dt for var: $dt  ${v.name}")
                }
                emitRaw("$label  $directive $value")
            }
        }
    }

    // === BSS sections ===

    private fun emitZeropageVariables() {
        val currentVarNames = program.st.allVariables().map { it.name }.toSet()
        val zpVars = zpAllocations
            .filter { it.key in currentVarNames }
            .toList()
            .sortedBy { it.second.address }

        if (zpVars.isEmpty()) return

        emitRaw("; zeropage variables")
        for ([scopedName, alloc] in zpVars) {
            if (scopedName.startsWith("cx16.r")) continue
            val label = fixNameSymbols(scopedName)
            if (alloc.dt.isSplitWordArray(target)) {
                val lsbAddr = alloc.address
                val msbAddr = alloc.address + (alloc.size.toUInt() / 2u)
                emitLine("${label}_lsb  = $lsbAddr")
                emitLine("${label}_msb  = $msbAddr")
            } else {
                emitLine("$label  = ${alloc.address.toHex()}")
            }
        }
        emitRaw("")
    }

    private fun emitBssSection() {
        val options = program.options

        // define section contents (collected by .dsection in the footer)
        val bssVars = program.st.allVariables().filter { it.inBss && !isZpVar(it.name) }.toList()
        emitBssVars(bssVars)

        emitRaw("")
        emitRaw("  .dsection STRUCTINSTANCES")
        emitRaw("")
        emitRaw("; bss sections")
        emitRaw("PROG8_VARSHIGH_RAMBANK = ${options.varsHighBank ?: 1}")

        var relocateVars = false
        var relocatedStart = 0u
        var relocatedEnd = 0u

        if(options.varsAddress != null) {
            relocateVars = true
            relocatedStart = options.varsAddress!!
            relocatedEnd = if(options.memtopAddress != 0u) options.memtopAddress else 0xFFFFu
        } else if(options.varsGolden) {
            relocateVars = true
            relocatedStart = options.compTarget.BSSGOLDENRAM_START
            relocatedEnd = options.compTarget.BSSGOLDENRAM_END
        } else if(options.varsHighBank != null) {
            relocateVars = true
            relocatedStart = options.compTarget.BSSHIGHRAM_START
            relocatedEnd = options.compTarget.BSSHIGHRAM_END
        }

        if (relocateVars) {
            emitLabel("prog8_program_end")
            emitRaw("  * = ${relocatedStart.toHex()}")
            emitRaw("  .dsection BSS_NOCLEAR")
            emitLabel("prog8_bss_section_start")
            emitRaw("  .dsection BSS")
            emitRaw("  .dsection BSS_SLABS")
            emitLine("    .cerror * > ${relocatedEnd.toHex()}, \"too many variables/data for BSS section\"")
            emitRaw("prog8_bss_section_size = * - prog8_bss_section_start")
        } else {
            emitRaw("  .dsection BSS_NOCLEAR")
            emitLabel("prog8_bss_section_start")
            emitRaw("  .dsection BSS")
            emitRaw("prog8_bss_section_size = * - prog8_bss_section_start")
            emitRaw("  .dsection BSS_SLABS")
            emitLabel("prog8_program_end")
        }

        emitRaw("")
        emitAsmSymbols()
        emitRaw("")
        if (options.memtopAddress > 0u) {
            val memtopHex = options.memtopAddress.toHex()
            emitLine("    .cerror * >= $memtopHex, \"Program too long by \", * - ${(options.memtopAddress - 1u).toHex()}, \" bytes, memtop=${options.memtopAddress.toHex()}\"")
        }
        emitRaw("")
    }

    private fun emitBssVars(vars: List<IRStStaticVariable>) {
        if (regFileLayout.totalSize > 0 || fpRegFileTotalSize > 0) {
            emitRaw("    .section BSS_NOCLEAR")
            emitLabel(REGFILE_LABEL)
            emitLine(".fill  ${regFileLayout.totalSize}")
            if (fpRegFileTotalSize > 0) {
                emitLabel(FP_REGFILE_LABEL)
                emitLine(".fill  $fpRegFileTotalSize")
            }
            emitRaw("    .send BSS_NOCLEAR")
            emitRaw("")
        }

        if (vars.isNotEmpty()) {
            emitRaw("    .section BSS")
            // User variables including @dirty must be in BSS so program_startup_clear_bss zeroes them once.
            val [notAligned, aligned] = vars.partition { it.align <= 1u }
            val ordered = notAligned.sortedBy { it.name } +
                aligned.sortedWith(compareBy<IRStStaticVariable> { it.align }.thenBy { it.name })
            for (v in ordered) {
                emitAlign(v.align)
                emitUninitializedVariable(v)
            }
            emitRaw("    .send BSS")
            emitRaw("")
        }

        // Emit temporary float storage (5 bytes in BSS) for FFROMSL/FTOSL
        emitRaw("    .section BSS")
        emitRaw("prog8_fp_temp  .byte  0,0,0,0,0")
        emitRaw("    .send BSS")
    }

    private fun emitUninitializedVariable(v: IRStStaticVariable) {
        val label = fixNameSymbols(v.name)
        val dt = v.dt

        when {
            dt.isSplitWordArray(target) -> {
                // two separate byte arrays: _lsb and _msb
                val numElements = v.length?.toInt() ?: 1
                emitLine("${label}_lsb  .fill  $numElements")
                emitLine("${label}_msb  .fill  $numElements")
            }
            dt.isBool || dt.isUnsignedByte -> emitRaw("$label  .byte  ?")
            dt.isSignedByte -> emitRaw("$label  .char  ?")
            dt.isUnsignedWord || dt.isPointer -> emitRaw("$label  .word  ?")
            dt.isSignedWord -> emitRaw("$label  .sint  ?")
            dt.isLong -> emitRaw("$label  .dint  ?")
            dt.isFloat -> emitRaw("$label  .fill  ${target.FLOAT_MEM_SIZE.toInt()}")
            dt.isArray || dt.isString -> emitRaw("$label  .fill  ${target.memorySize(dt, v.length?.toInt())}")
            else -> error("unsupported variable type $dt for ${v.name}")
        }
    }

    private fun emitAsmSymbols() {
        for ((name, value) in program.asmSymbols) {
            if (!name.startsWith(".")) {
                emitLabel(name)
                emitLine("= $value")
            }
        }
        for ((name, value) in program.st.getAsmSymbols()) {
            if (!name.startsWith(".")) {
                emitLabel(name)
                emitLine("= $value")
            }
        }
    }
}
