package prog8.codegen.cpu6502

import com.github.michaelbull.result.fold
import prog8.code.*
import prog8.code.assembly.AssemblyProgram6502
import prog8.code.assembly.IAssemblyProgram
import prog8.code.ast.*
import prog8.code.core.*
import prog8.code.cpu6502.byteShiftAddExpansion
import prog8.code.cpu6502.wordShiftAddExpansion
import prog8.code.source.ImportFileSystem
import prog8.code.source.SourceCode
import prog8.code.target.Cx16Target
import prog8.codegen.cpu6502.assignment.*
import kotlin.io.path.Path
import kotlin.io.path.writeLines


internal const val subroutineFloatEvalResultVar1 = "prog8_float_eval_result1"
internal const val subroutineFloatEvalResultVar2 = "prog8_float_eval_result2"

class AsmGen6502(private val lastGeneratedLabelSequenceNr: Int,
                 private val preassignedCallSiteIds: Map<PtAsmSub, UByte> = emptyMap()
): ICodeGeneratorBackend {
    override fun generate(
        program: PtProgram,
        symbolTable: SymbolTable,
        options: CompilationOptions,
        errors: IErrorReporter,
    ): IAssemblyProgram? {
        val st = prefixSymbols(program, options, symbolTable)
        val asmgen = AsmGen6502Internal(program, st, options, errors, lastGeneratedLabelSequenceNr, preassignedCallSiteIds)
        return asmgen.compileToAssembly()
    }

    private fun prefixSymbols(program: PtProgram, options: CompilationOptions, st: SymbolTable): SymbolTable {
        return prog8.code.prefixSymbols(program, options, st)
    }
}

class AsmGen6502Internal (
    val program: PtProgram,
    internal val symbolTable: SymbolTable,
    internal val options: CompilationOptions,
    internal val errors: IErrorReporter,
    private var generatedLabelSequenceNumber: Int,
    preassignedCallSiteIds: Map<PtAsmSub, UByte> = emptyMap()
) {

    // 40, 50, 80 and 100 are deliberately absent: the removed table-based routines for them were
    // wrong (their tables were smaller than the true period 256/gcd(k,256)). The generic expansion
    // below handles them correctly in 8-11 instructions.
    internal val optimizedByteMultiplications = setOf(3,5,6,7,9,10,11,12,13,14,15,20,25)
    // 320 and 640 are deliberately absent: the removed routines ignored the multiplicand's high
    // byte. The generic expansion handles them in 27-29 instructions.
    internal val optimizedWordMultiplications = setOf(3,5,6,7,9,10,12,14,15,20,25,40,50,80,100)
    // unsigned byte division by a constant, handled by prog8_math.div_byte_N.
    // Powers of two are not listed, the optimizer turns those into shifts.
    internal val optimizedByteDivisions = setOf(3,5,6,7,9,10,11,12,13,14,15,17,18,19,20,21,22,23,24,25,26,27,28,29,30,31,40,60)
    // the divisors that also have a mul_byte_N routine, and therefore a mod_byte_N routine.
    // 24, 30, 40 and 60 are exceptions: their mod_byte_N routine inlines the multiplication instead.
    internal val optimizedByteRemainders = optimizedByteDivisions.intersect(optimizedByteMultiplications) + setOf(24,30,40,60)

    // Thin wrappers over the shared expansion in codeCore, so this backend and codeGenNew6502 emit
    // an identical sequence. Works on the raw bit pattern, exactly like the hand-written
    // prog8_math.mul_word_N / mul_byte_N routines, so signed and unsigned agree because both
    // truncate mod 2^n and no sign extension is applied afterwards.
    internal fun emitWordShiftAdd(value: Int): Boolean {
        val expansion = wordShiftAddExpansion(value) ?: return false
        out("  sta  P8ZP_SCRATCH_W2 |  sty  P8ZP_SCRATCH_W2+1")   // x
        out("  sta  P8ZP_SCRATCH_W1 |  sty  P8ZP_SCRATCH_W1+1")   // r = x
        expansion.forEach { out("  $it") }
        return true
    }

    internal fun emitByteShiftAdd(value: Int): Boolean {
        val expansion = byteShiftAddExpansion(value) ?: return false
        expansion.forEach { out("  $it") }
        return true
    }

    // Emits code that multiplies A (byte) by the given constant. Clobbers A, Y and P8ZP_SCRATCH_REG.
    internal fun emitByteMultiplyByConstant(value: Int) {
        when {
            value in optimizedByteMultiplications -> out("  jsr  prog8_math.mul_byte_$value")
            value in powersOfTwoInt -> {
                val shifts = Integer.numberOfTrailingZeros(value)
                if (shifts >= 8) out("  lda  #0") else repeat(shifts) { out("  asl  a") }
            }
            byteShiftAddExpansion(value) != null -> emitByteShiftAdd(value)
            else -> out("  ldy  #$value |  jsr  prog8_math.multiply_bytes")
        }
    }

    // Emits code that computes A = A % divisor for an unsigned byte, via the
    // mod_byte_N subroutine (which reuses div_byte_N plus a multiply and subtract).
    internal fun emitUnsignedByteRemainderByConstant(divisor: Int) {
        out("  jsr  prog8_math.mod_byte_$divisor")
    }

    internal val loopEndLabels = ArrayDeque<String>()
    private val zeropage = options.compTarget.zeropage
    private val allocator = VariableAllocator(symbolTable, options, errors, program)
    private val assembly = mutableListOf<String>()
    private val breakpointLabels = mutableListOf<String>()
    private val forloopsAsmGen = ForLoopsAsmGen(this, zeropage)
    private val functioncallAsmGen = FunctionCallAsmGen(program, this)
    private val programGen = ProgramAndVarsGen(program, options, errors, symbolTable, functioncallAsmGen, this, allocator, zeropage)
    private val anyExprGen = AnyExprAsmGen(this)
    private val pointerGen = PointerAssignmentsGen(this, allocator)
    private val assignmentAsmGen = AssignmentAsmGen(program, this, pointerGen, anyExprGen, allocator)
    internal val builtinFunctionsAsmGen = BuiltinFunctionsAsmGen(program, this, pointerGen,assignmentAsmGen)
    private val ifElseAsmgen = IfElseAsmGen(program, symbolTable, this, pointerGen, assignmentAsmGen, errors)
    private val ifExpressionAsmgen = IfExpressionAsmGen(this, pointerGen, assignmentAsmGen, errors)
    private val augmentableAsmGen = AugmentableAssignmentAsmGen(program, assignmentAsmGen, this, pointerGen, allocator)
    internal val extsubCallSiteIds: MutableMap<PtAsmSub, UByte> = preassignedCallSiteIds.toMutableMap()

    init {
        assignmentAsmGen.augmentableAsmGen = augmentableAsmGen
        pointerGen.augmentableAsmGen = augmentableAsmGen
    }

    fun compileToAssembly(): IAssemblyProgram? {

        assembly.clear()
        loopEndLabels.clear()

        if(!options.quiet)
            println("Generating assembly code... ")

        CompilationTimings.measure("asm generation") {
            programGen.generate()
        }

        if(errors.noErrors()) {
            val output = OutputFiles.of(options, program.name).asm()
            val asmLines = assembly.toMutableList()
            if(options.compTarget.name==Cx16Target.NAME) {
                scanInvalid65816instructions(asmLines)
                if(!errors.noErrors()) {
                    errors.report()
                    return null
                }
            }
            if(options.optimize) {
                CompilationTimings.measure("asm optimize") {
                    optimizeAssembly(asmLines, options.compTarget, symbolTable)
                }
                output.writeLines(asmLines)
            } else {
                // write the unmodified code
                output.writeLines(assembly)
            }

            if(options.dumpVariables)
                dumpVariables()

            return AssemblyProgram6502(program.name, options, options.compTarget)
        } else {
            errors.report()
            return null
        }
    }

    private fun dumpVariables() {
        println("---- VARIABLES DUMP ----")
        if(allocator.zeropageVars.isNotEmpty()) {
            println("ZeroPage:")
            val allvars = allocator.zeropageVars.map { (name, alloc) -> Triple(name, alloc.address, alloc.dt) } + symbolTable.allMemMappedVariables.map { Triple(it.name, it.address, it.dt) }
            allvars
                .filter { it.second in 0u..255u }
                .distinct()
                .sortedWith( compareBy( {it.second}, {it.first} ))
                .forEach {
                    println("  $${it.second.toString(16).padStart(2, '0')}\t${it.third}\t${it.first}")
                }
        }
        if(symbolTable.allVariables.isNotEmpty()) {
            println("Static variables (not in ZeroPage):")
            symbolTable.allVariables
                .filterNot { allocator.isZpVar(it.scopedNameString) }
                .sortedBy { it.scopedNameString }.forEach {
                    println("  ${it.dt}\t${it.scopedNameString}\t")
                }
        }
        if(allocator.globalFloatConsts.isNotEmpty()) {
            println("Floats:")
            allocator.globalFloatConsts.forEach { (value, name) ->
                println("  $name = $value")
            }
        }
        if(symbolTable.allMemMappedVariables.isNotEmpty()) {
            println("Memory mapped:")
            symbolTable.allMemMappedVariables
                .sortedWith( compareBy( {it.address}, {it.scopedNameString} ))
                .forEach { mvar ->
                    println("  $${mvar.address.toString(16).padStart(4, '0')}\t${mvar.dt}\t${mvar.scopedNameString}")
                }
        }
        if(symbolTable.allMemorySlabs.isNotEmpty()) {
            println("Memory slabs:")
            symbolTable.allMemorySlabs.sortedBy { it.name }.forEach { slab ->
                println("  ${slab.name}  ${slab.size}  align ${slab.align}")
            }
        }
        println("---- VARIABLES DUMP END ----")
    }

    private fun scanInvalid65816instructions(asmLines: MutableList<String>) {
        // The CommanderX16 ships with a WDC 65C02 CPU or a WDC 65816 CPU
        // The latter is compatible with the 65C02 except for 4 instructions: RMB, SMB, BBS, BBR.
        // We cannot set a different 6502 CPU target for the 64tass assembler, because we still need to support the STP and WAI instructions...
        // so we have to scan for these instructions ourselves.
        val invalid = Regex("""\s*((rmb\s|smb\s|bbs\s|bbr\s)|(rmb[0-7]|smb[0-7]|bbs[0-7]|bbr[0-7]))""", RegexOption.IGNORE_CASE)
        for([index, line] in asmLines.withIndex()) {
            if(line.length>=4 && invalid.matchesAt(line, 0)) {
                errors.err(
                    "invalid assembly instruction used (not compatible with the 65816 CPU): ${line.trim()}",
                    Position("~output-assemblycode~", index+1, 1, 1)
                )
            }
        }
    }

    internal fun isTargetCpu(cpu: CpuType) = options.compTarget.cpu == cpu

    private var lastSourceLineNumber: Int = -1

    internal fun outputSourceLine(node: PtNode) {
        if(!options.includeSourcelines || node.position===Position.DUMMY || node.position.line==lastSourceLineNumber)
            return

        lastSourceLineNumber = node.position.line
        val srcComment = "\t; source: ${node.position.file}:${node.position.line}"
        if(node.position.line>0) {
            val line = ImportFileSystem.retrieveSourceLine(node.position)
            out("$srcComment   $line", false)
        }
    }

    internal fun out(str: String, splitlines: Boolean = true) {
        if (splitlines) {
            if ('\n' in str || '|' in str) {
                val fragment = if (" | " in str) str.replace("|", "\n").trim('\r', '\n') else str.trim('\r', '\n')
                val lines = fragment.split('\n')
                for (i in lines.indices) {
                    val line = lines[i]
                    assembly.add(if (line.startsWith(' ')) "\t${line.trim()}" else line)
                }
            } else {
                val trimmed = str.trim()
                assembly.add(if (str.startsWith(' ')) "\t$trimmed" else trimmed)
            }
        } else {
            assembly.add(str.trim('\r', '\n'))
        }
    }

    fun asmSymbolName(regs: RegisterOrPair): String =
        if (regs in Cx16VirtualRegisters)
            "cx16." + regs.toString().lowercase()
        else
            throw AssemblyError("no symbol name for register $regs")

    fun asmSymbolName(name: String) = fixNameSymbols(name)
    fun asmVariableName(name: String) = fixNameSymbols(name)
    fun asmSymbolName(name: Iterable<String>) = fixNameSymbols(name.joinToString("."))
    fun asmVariableName(name: Iterable<String>) = fixNameSymbols(name.joinToString("."))
    fun asmSymbolName(identifier: PtIdentifier): String {
        if(identifier.type.isStructInstance)
            return structInstanceLabelForIdentifier(identifier)
        val name = asmSymbolName(identifier.name)

        // see if we're inside a subroutine, if so, remove the whole prefix and just make the variable name locally scoped (64tass scopes it to the proper .proc block)
        val subName = identifier.definingISub()?.scopedName
        return if (subName != null && name.length>subName.length && name.startsWith(subName) && name[subName.length] == '.')
            name.drop(subName.length + 1)
        else
            name
    }

    fun asmVariableName(identifier: PtIdentifier): String {
        if(identifier.type.isStructInstance)
            return structInstanceLabelForIdentifier(identifier)
        val name = asmVariableName(identifier.name)

        // see if we're inside a subroutine, if so, remove the whole prefix and just make the variable name locally scoped (64tass scopes it to the proper .proc block)
        val subName = identifier.definingISub()?.scopedName
        return if (subName != null && name.length>subName.length && name.startsWith(subName) && name[subName.length] == '.')
            name.drop(subName.length+1)
        else
            name
    }

    // Label of a struct instance's storage. Direct struct instance variables are declared with a
    // 'v' prefix but referenced with an 'i' prefix, so the declaration name is rewritten to match
    // the references. Uninitialized instances (and unions) live in the zeroed BSS block.
    internal fun structInstanceLabel(instance: StStructInstance): String {
        val baseLabel = if(instance.astNode is PtVariable) {
            val parts = instance.scopedNameString.split('.').toMutableList()
            val last = parts.last()
            if(last.startsWith("p8v_"))
                parts[parts.lastIndex] = "p8i_" + last.drop(4)
            parts.joinToString("_")
        } else {
            instance.name.substringAfter('.')
        }
        val structtype = symbolTable.lookup(instance.structName) as? StStruct
        val blockName = if(instance.initialValues.isEmpty() || structtype?.isUnion==true)
            "${StStructInstanceBlockName}_bss"
        else
            StStructInstanceBlockName
        return "$blockName.${fixNameSymbols(baseLabel)}"
    }

    internal fun structInstanceLabelForIdentifier(identifier: PtIdentifier): String {
        val parts = identifier.name.split('.').toMutableList()
        val last = parts.last()
        if(last.startsWith("p8i_"))
            parts[parts.lastIndex] = "p8v_" + last.drop(4)
        val scopedName = parts.joinToString(".")
        val memvar = symbolTable.lookup(scopedName) as? StMemVar
        if(memvar!=null && memvar.dt.isStructInstance) {
            // a memory-mapped struct instance has a fixed address instead of a storage label
            return memvar.address.toHex()
        }
        val instance = symbolTable.lookup(scopedName) as? StStructInstance
            ?: throw AssemblyError("not a direct struct instance variable: ${identifier.name} ${identifier.position}")
        return structInstanceLabel(instance)
    }

    // Returns the absolute address (label or hex) of a direct single struct instance field access,
    // or null if the pointer is not a direct struct instance field (or is a dereference, or has an
    // array index / chain); derefLast means the field content is a pointer that must be followed.
    internal fun directStructInstanceFieldAddress(pointer: PtPointerDeref): String? {
        if (pointer.derefLast) return null
        val startpointer = pointer.startpointer
        if (!startpointer.type.isStructInstance) return null
        if (pointer.chain.size > 1) return null
        val label = structInstanceLabelForIdentifier(startpointer)
        val fieldOffset = if (pointer.chain.isEmpty()) 0 else {
            val struct = startpointer.type.subType as? StStruct ?: return null
            val field = struct.getField(pointer.chain[0], program.memsizer)
            field.second
        }
        return if (fieldOffset == 0) label else "$label+$fieldOffset"
    }

    fun unwrapCasts(expr: PtExpression): PtExpression {
        var e = expr
        while (e is PtTypeCast) e = e.value
        return e
    }

    // Try to get a static address for a simple variable or constant-indexed array element.
    // Returns the asm label if the expression is a variable/array with constant index,
    // or null if it is more complex. The requested variableMemSize must match the
    // variable's actual size, otherwise null is returned to force the generic path
    // that correctly handles size conversions (e.g. ubyte promoted to uword).
    fun tryGetStaticAddress(expr: PtExpression, variableMemSize: Int): String? {
        val e = unwrapCasts(expr)
        if (e is PtIdentifier) {
            val actualSize = when {
                e.type.isByte -> 1
                e.type.isWord -> 2
                e.type.isLong -> 4
                e.type.isFloat -> options.compTarget.FLOAT_MEM_SIZE
                else -> variableMemSize
            }
            if (actualSize != variableMemSize) return null
            return asmVariableName(e)
        }
        if (e is PtArrayIndexer) {
            // a split-word array isn't a contiguous block, callers address lsb/msb separately
            if (e.splitWords) return null
            val idx = e.index.asConstInteger()
            if (idx != null && e.variable != null) {
                val actualSize = when {
                    e.type.isByte -> 1
                    e.type.isWord -> 2
                    e.type.isLong -> 4
                    e.type.isFloat -> options.compTarget.FLOAT_MEM_SIZE
                    else -> variableMemSize
                }
                if (actualSize != variableMemSize) return null
                val offset = program.memsizer.memorySize(e.type, idx)
                if (offset + (variableMemSize - 1) < 256) return "${asmVariableName(e.variable!!)}+$offset"
            }
        }
        return null
    }

    fun getStaticAddressLowHigh(expr: PtExpression): Pair<String, String>? {
        val e = unwrapCasts(expr)
        if (e is PtIdentifier) {
            val name = asmVariableName(e)
            return Pair(name, "$name+1")
        }
        if (e is PtConstant) {
            if (e.memorySlab != null) {
                val label = "$StMemorySlabBlockName.${e.memorySlab!!.name}"
                return Pair("#<$label", "#>$label")
            } else if (e.value != null) {
                val value = e.value!!.toInt()
                return Pair("#<${value.toHex()}", "#>${value.toHex()}")
            }
        }
        if (e is PtNumber) {
            val value = e.number.toInt()
            return Pair("#<${value.toHex()}", "#>${value.toHex()}")
        }
        if (e is PtAddressOf && e.identifier != null && !e.isFromArrayElement && e.dereference == null) {
            var symbol = asmVariableName(e.identifier!!)
            if (e.identifier!!.type.isSplitWordArray(options.compTarget)) {
                symbol = if (e.isMsbForSplitArray) symbol + "_msb" else symbol + "_lsb"
            }
            return Pair("#<$symbol", "#>$symbol")
        }
        return null
    }

    fun asmVariableName(st: StNode, scope: IPtSubroutine?): String {
        val name = asmVariableName(st.scopedNameString)
        if(scope==null)
            return name
        // remove the whole prefix and just make the variable name locally scoped (64tass scopes it to the proper .proc block)
        val subName = scope.scopedName
        return if (name.length>subName.length && name.startsWith(subName) && name[subName.length] == '.')
            name.drop(subName.length+1)
        else
            name
    }


    internal fun loadByteFromPointerIntoA(pointervar: PtIdentifier, tempZpPtrVar: String = "P8ZP_SCRATCH_PTR"): String {
        // returns the source name of the zero page pointervar if it's already in the ZP,
        // otherwise returns "P8ZP_SCRATCH_PTR" which is the intermediary
        val symbol = symbolTable.lookup(pointervar.name)
        when (val target = symbol!!.astNode) {
            is PtLabel -> {
                val sourceName = asmSymbolName(pointervar)
                out("  lda  $sourceName")
                return sourceName
            }
            is PtVariable, is PtMemMapped -> {
                val sourceName = asmVariableName(pointervar)
                if (isTargetCpu(CpuType.CPU65C02)) {
                    return if (allocator.isZpVar((target as PtNamedNode).scopedName)) {
                        // pointervar is already in the zero page, no need to copy
                        out("  lda  ($sourceName)")
                        sourceName
                    } else {
                        out("""
                            lda  $sourceName
                            ldy  $sourceName+1
                            sta  $tempZpPtrVar
                            sty  $tempZpPtrVar+1
                            lda  ($tempZpPtrVar)""")
                        tempZpPtrVar
                    }
                } else {
                    return if (allocator.isZpVar((target as PtNamedNode).scopedName)) {
                        // pointervar is already in the zero page, no need to copy
                        loadAFromZpPointerVar(sourceName)
                        sourceName
                    } else {
                        out("""
                            lda  $sourceName
                            ldy  $sourceName+1
                            sta  $tempZpPtrVar
                            sty  $tempZpPtrVar+1
                            ldy  #0
                            lda  ($tempZpPtrVar),y""")
                        tempZpPtrVar
                    }
                }
            }
            else -> throw AssemblyError("invalid pointervar $target")
        }
    }

    internal fun storeAIntoPointerVar(pointervar: PtIdentifier) {
        val sourceName = asmVariableName(pointervar)
        if (isTargetCpu(CpuType.CPU65C02)) {
            if (allocator.isZpVar(pointervar.name)) {
                // pointervar is already in the zero page, no need to copy
                out("  sta  ($sourceName)")
            } else {
                out("""
                    ldy  $sourceName
                    sty  P8ZP_SCRATCH_PTR
                    ldy  $sourceName+1
                    sty  P8ZP_SCRATCH_PTR+1
                    sta  (P8ZP_SCRATCH_PTR)""")
            }
        } else {
            if (allocator.isZpVar(pointervar.name)) {
                // pointervar is already in the zero page, no need to copy
                out(" ldy  #0 |  sta  ($sourceName),y")
            } else {
                out("""
                    ldy  $sourceName
                    sty  P8ZP_SCRATCH_PTR
                    ldy  $sourceName+1
                    sty  P8ZP_SCRATCH_PTR+1
                    ldy  #0
                    sta  (P8ZP_SCRATCH_PTR),y""")
            }
        }
    }

    internal fun storeAIntoZpPointerVar(zpPointerVar: String, keepY: Boolean) {
        if (isTargetCpu(CpuType.CPU65C02))
            out("  sta  ($zpPointerVar)")
        else {
            if(keepY)
                out("  sty  P8ZP_SCRATCH_REG |  ldy  #0 |  sta  ($zpPointerVar),y |  ldy  P8ZP_SCRATCH_REG")
            else
                out("  ldy  #0 |  sta  ($zpPointerVar),y")
        }
    }

    internal fun loadAFromZpPointerVar(zpPointerVar: String, keepY: Boolean=false) {
        if (isTargetCpu(CpuType.CPU65C02))
            out("  lda  ($zpPointerVar)")
        else {
            if(keepY)
                out("  sty  P8ZP_SCRATCH_REG |  ldy  #0 |  lda  ($zpPointerVar),y |  php |  ldy  P8ZP_SCRATCH_REG |  plp")
            else
                out("  ldy  #0 |  lda  ($zpPointerVar),y")
        }
    }

    private  fun fixNameSymbols(name: String): String {
        val name2 = name.replace("<", "prog8_").replace(">", "")     // take care of the autogenerated invalid (anon) label names
        return name2.replace("prog8_lib.P8ZP_SCRATCH_", "P8ZP_SCRATCH_")    // take care of the 'hooks' to the temp vars -> reference zp symbols directly
    }

    internal fun saveRegisterStack(register: CpuRegister, keepA: Boolean) {
        when (register) {
            CpuRegister.A -> out("  pha")
            CpuRegister.X -> {
                if (isTargetCpu(CpuType.CPU65C02)) out("  phx")
                else {
                    if(keepA)
                        out("  sta  P8ZP_SCRATCH_REG |  txa |  pha  |  lda  P8ZP_SCRATCH_REG")
                    else
                        out("  txa |  pha")
                }
            }
            CpuRegister.Y -> {
                if (isTargetCpu(CpuType.CPU65C02)) out("  phy")
                else {
                    if(keepA)
                        out("  sta  P8ZP_SCRATCH_REG |  tya |  pha  |  lda  P8ZP_SCRATCH_REG")
                    else
                        out("  tya |  pha")
                }
            }
            else -> throw AssemblyError("register not available on this target")
        }
    }

    internal fun restoreRegisterStack(register: CpuRegister, keepA: Boolean) {
        when (register) {
            CpuRegister.A -> {
                if(keepA)
                    throw AssemblyError("can't set keepA if A is restored")
                out("  pla")
            }
            CpuRegister.X -> {
                if (isTargetCpu(CpuType.CPU65C02)) out("  plx")
                else {
                    if(keepA)
                        out("  sta  P8ZP_SCRATCH_REG |  pla |  tax |  lda  P8ZP_SCRATCH_REG")
                    else
                        out("  pla |  tax")
                }
            }
            CpuRegister.Y -> {
                if (isTargetCpu(CpuType.CPU65C02)) out("  ply")
                else {
                    if(keepA)
                        out("  sta  P8ZP_SCRATCH_REG |  pla |  tay |  lda  P8ZP_SCRATCH_REG")
                    else
                        out("  pla |  tay")
                }
            }
            else -> throw AssemblyError("register not available on this target")
        }
    }

    internal fun translate(stmt: PtNode) {
        outputSourceLine(stmt)
        when(stmt) {
            is PtAlign -> if(stmt.align > 1u) out("  .align  ${stmt.align.toHex()}")
            is PtReturn -> translate(stmt)
            is PtSub -> programGen.translateSubroutine(stmt)
            is PtAsmSub -> programGen.translateAsmSubroutine(stmt)
            is PtInlineAssembly -> translate(stmt)
            is PtFunctionCall -> {
                if(stmt.builtin)
                    builtinFunctionsAsmGen.translateFunctioncallStatement(stmt)
                else
                    functioncallAsmGen.translateFunctionCallStatement(stmt)
            }
            is PtAssignment -> {
                if(stmt.multiTarget) assignmentAsmGen.translateMultiAssign(stmt)
                else assignmentAsmGen.translate(stmt)
            }
            is PtAugmentedAssign -> assignmentAsmGen.translate(stmt)
            is PtJump -> {
                val target = getJumpTarget(stmt)
                require(!target.needsExpressionEvaluation)
                jmp(target.asmLabel, target.indirect, target.indexedX)
            }
            is PtLabel -> translate(stmt)
            is PtConditionalBranch -> translate(stmt)
            is PtIfElse -> ifElseAsmgen.translate(stmt)
            is PtForLoop -> forloopsAsmGen.translate(stmt)
            is PtRepeatLoop -> translate(stmt)
            is PtWhen -> translate(stmt)
            is PtIncludeBinary -> translate(stmt)
            is PtBreakpoint -> translateBrk()
            is PtVariable, is PtConstant, is PtMemMapped -> { /* do nothing; variables are handled elsewhere */ }
            is PtBlock -> throw AssemblyError("block should have been handled elsewhere")
            is PtDefer -> throw AssemblyError("defer should have been transformed")
            is PtNodeGroup -> translateStatements(stmt.children)
            is PtJmpTable -> translate(stmt)
            is PtSwap -> translate(stmt)
            is PtMemorySlabReservation -> { /* handled via symbol table */ }
            is PtNop, is PtStructDecl, is PtSubSignature -> {}
            else -> throw AssemblyError("missing asm translation for $stmt")
        }
    }

    internal fun translateStatements(statements: List<PtNode>) {
        var index = 0
        while(index < statements.size) {
            val first = statements[index] as? PtAssignment
            val second = statements.getOrNull(index + 1) as? PtAssignment
            if(first!=null && second!=null && assignmentAsmGen.tryTranslateMemoryStorePair(first, second)) {
                index += 2
            } else {
                translate(statements[index])
                index++
            }
        }
    }

    internal fun loadScaledArrayIndexIntoRegister(expr: PtArrayIndexer, register: CpuRegister) {
        val reg = register.toString().lowercase()
        val indexnum = expr.index.asConstInteger()
        if (indexnum != null) {
            if(indexnum > 255)
                throw AssemblyError("array index $indexnum is larger than a byte ${expr.position}")
            val indexValue = if(expr.splitWords)
                indexnum
            else
                indexnum * options.compTarget.memorySize(expr.type, null)
            out("  ld$reg  #$indexValue")
            return
        }

        if(!expr.index.type.isByte)
            throw AssemblyError("array index $indexnum is larger than a byte ${expr.position}")

        if(expr.splitWords) {
            assignExpressionToRegister(expr.index, RegisterOrPair.fromCpuRegister(register))
            return
        }

        when  {
            expr.type.isByteOrBool -> {
                assignExpressionToRegister(expr.index, RegisterOrPair.fromCpuRegister(register))
            }
            expr.type.isWord -> {
                assignExpressionToRegister(expr.index, RegisterOrPair.A)
                out("  asl  a")
                when (register) {
                    CpuRegister.A -> {}
                    CpuRegister.X -> out(" tax")
                    CpuRegister.Y -> out(" tay")
                    else -> throw AssemblyError("register not available on this target")
                }
            }
            expr.type.isLong -> {
                assignExpressionToRegister(expr.index, RegisterOrPair.A)
                out("  asl  a |  asl  a")
                when (register) {
                    CpuRegister.A -> {}
                    CpuRegister.X -> out(" tax")
                    CpuRegister.Y -> out(" tay")
                    else -> throw AssemblyError("register not available on this target")
                }
            }
            expr.type.isFloat -> {
                if(options.compTarget.FLOAT_MEM_SIZE != 5u)
                    TODO("support float size other than 5 ${expr.position}")
                assignExpressionToRegister(expr.index, RegisterOrPair.A)
                out("""
                    sta  P8ZP_SCRATCH_REG
                    asl  a
                    asl  a
                    clc
                    adc  P8ZP_SCRATCH_REG"""
                )
                when (register) {
                    CpuRegister.A -> {}
                    CpuRegister.X -> out(" tax")
                    CpuRegister.Y -> out(" tay")
                    else -> throw AssemblyError("register not available on this target")
                }
            }
            else -> throw AssemblyError("weird dt")
        }
    }

    internal fun translateBuiltinFunctionCallExpression(bfc: PtFunctionCall, firstReturnRegister: RegisterOrPair?): Array<RegisterOrPair> =
            builtinFunctionsAsmGen.translateFunctioncallExpression(bfc, firstReturnRegister)  // returns the actual register(s) that the return value is in, so the caller should still make sure to place it into the actual correct destination

    internal fun translateFunctionCall(functionCallExpr: PtFunctionCall) =
            functioncallAsmGen.translateFunctionCall(functionCallExpr)

    internal fun translateNormalAssignment(assign: AsmAssignment, scope: IPtSubroutine?) =
            assignmentAsmGen.translateNormalAssignment(assign, scope)

    internal fun assignExpressionToRegister(expr: PtExpression, register: RegisterOrPair, signed: Boolean=false) =
            assignmentAsmGen.assignExpressionToRegister(expr, register, signed)

    internal fun assignExpressionToVariable(expr: PtExpression, asmVarName: String, dt: DataType) =
            assignmentAsmGen.assignExpressionToVariable(expr, asmVarName, dt)

    internal fun assignVariableToRegister(asmVarName: String, register: RegisterOrPair, scope: IPtSubroutine?, pos: Position, signed: Boolean=false) =
            assignmentAsmGen.assignVariableToRegister(asmVarName, register, signed, scope, pos)

    internal fun assignRegister(reg: RegisterOrPair, target: AsmAssignTarget) {
        when(reg) {
            RegisterOrPair.A,
            RegisterOrPair.X,
            RegisterOrPair.Y -> assignmentAsmGen.assignRegisterByte(target, reg.asCpuRegister(), target.datatype.isSigned, true)
            RegisterOrPair.AX,
            RegisterOrPair.AY,
            RegisterOrPair.XY -> assignmentAsmGen.assignRegisterpairWord(target, reg)
            in Cx16VirtualRegisters -> assignmentAsmGen.assignVirtualRegister(target, reg)
            in CombinedLongRegisters -> assignmentAsmGen.assignVirtualRegister(target, reg)
            RegisterOrPair.FAC1 -> assignmentAsmGen.assignFAC1float(target)
            RegisterOrPair.FAC2 -> assignmentAsmGen.assignFAC2float(target)
            else -> throw AssemblyError("invalid register")
        }
    }

    internal fun moveValueBetweenCpuRegisters(fromReg: RegisterOrStatusflag, fromType: DataType, toReg: RegisterOrStatusflag, toType: DataType) {
        require(fromType == toType) { "moveValueBetweenCpuRegisters: type mismatch" }
        
        // Optimize for direct register-to-register transfers when possible
        val fromRegPair = fromReg.registerOrPair
        val toRegPair = toReg.registerOrPair
        
        when {
            // Same register - nothing to do
            fromReg == toReg -> return
            
            // Direct 8-bit transfers
            fromRegPair == RegisterOrPair.A && toRegPair == RegisterOrPair.X -> out("  tax")
            fromRegPair == RegisterOrPair.A && toRegPair == RegisterOrPair.Y -> out("  tay")
            fromRegPair == RegisterOrPair.X && toRegPair == RegisterOrPair.A -> out("  txa")
            fromRegPair == RegisterOrPair.Y && toRegPair == RegisterOrPair.A -> out("  tya")
            fromRegPair == RegisterOrPair.X && toRegPair == RegisterOrPair.Y -> out("  txa | tay")
            fromRegPair == RegisterOrPair.Y && toRegPair == RegisterOrPair.X -> out("  tya | tax")
            
            // Word transfers (AX, AY, XY, Virtual Registers)
            fromRegPair == RegisterOrPair.AX && toRegPair == RegisterOrPair.AY -> out("  tay")  // X already in A, Y gets X
            fromRegPair == RegisterOrPair.AY && toRegPair == RegisterOrPair.AX -> out("  tax")  // Y already in A, X gets Y
            fromRegPair == RegisterOrPair.AX && toRegPair == RegisterOrPair.XY -> out("  tay")  // A->X (already there), X->Y
            fromRegPair == RegisterOrPair.AY && toRegPair == RegisterOrPair.XY -> out("  tax")  // A->Y (already there), Y->X
            
            fromRegPair in Cx16VirtualRegisters && toRegPair in Cx16VirtualRegisters -> {
                val fromName = fromRegPair.toString().lowercase()
                val toName = toRegPair.toString().lowercase()
                out("  lda  cx16.$fromName |  sta  cx16.$toName")
                out("  lda  cx16.$fromName+1 |  sta  cx16.$toName+1")
            }
            fromRegPair == RegisterOrPair.AX && toRegPair in Cx16VirtualRegisters -> {
                val toName = toRegPair.toString().lowercase()
                out("  sta  cx16.$toName |  stx  cx16.$toName+1")
            }
            fromRegPair in Cx16VirtualRegisters && toRegPair == RegisterOrPair.AX -> {
                val fromName = fromRegPair.toString().lowercase()
                out("  lda  cx16.$fromName |  ldx  cx16.$fromName+1")
            }
            
            // Long transfers (CombinedLongRegisters)
            fromRegPair in CombinedLongRegisters && toRegPair in CombinedLongRegisters -> {
                val fromStart = fromRegPair!!.startregname()
                val toStart = toRegPair!!.startregname()
                out("  lda  cx16.${fromStart} |  sta  cx16.${toStart}")
                out("  lda  cx16.${fromStart}+1 |  sta  cx16.${toStart}+1")
                out("  lda  cx16.${fromStart}+2 |  sta  cx16.${toStart}+2")
                out("  lda  cx16.${fromStart}+3 |  sta  cx16.${toStart}+3")
            }

            // For everything else, use temp register
            else -> {
                val tempReg = "P8ZP_SCRATCH_REG"
                if (!fromType.isByteOrBool) {
                    // Fallback for multi-byte moves that are not handled above.
                    // To avoid memory corruption, we must NOT use P8ZP_SCRATCH_REG as a multi-byte buffer.
                    // We can just use A as a temporary byte and unroll the copy.
                    
                    val fromAddr = when(fromRegPair) {
                        in Cx16VirtualRegisters -> "cx16.${fromRegPair.toString().lowercase()}"
                        in CombinedLongRegisters -> "cx16.${fromRegPair!!.startregname()}"
                        else -> throw AssemblyError("unsupported multi-byte source register $fromRegPair")
                    }
                    val toAddr = when(toRegPair) {
                        in Cx16VirtualRegisters -> "cx16.${toRegPair.toString().lowercase()}"
                        in CombinedLongRegisters -> "cx16.${toRegPair!!.startregname()}"
                        else -> throw AssemblyError("unsupported multi-byte destination register $toRegPair")
                    }
                    val bytes = if (fromType.isLong) 4 else 2
                    repeat(bytes) {
                        val offset = if (it == 0) "" else "+$it"
                        out("  lda  $fromAddr$offset |  sta  $toAddr$offset")
                    }
                    return
                }

                // Load from source register to temp
                when(fromRegPair) {
                    RegisterOrPair.A -> out("  sta  $tempReg")
                    RegisterOrPair.X -> out("  stx  $tempReg")
                    RegisterOrPair.Y -> out("  sty  $tempReg")
                    in Cx16VirtualRegisters -> out("  lda  cx16.${fromRegPair.toString().lowercase()} |  sta  $tempReg")
                    null -> when(fromReg.statusflag) {
                        Statusflag.Pc -> out("  lda  #0 |  rol  a |  sta  $tempReg")
                        else -> throw AssemblyError("unsupported statusflag ${fromReg.statusflag}")
                    }
                    else -> throw AssemblyError("weird CPU register $fromReg")
                }
                
                // Store from temp to destination register
                when(toRegPair) {
                    RegisterOrPair.A -> out("  lda  $tempReg")
                    RegisterOrPair.X -> out("  ldx  $tempReg")
                    RegisterOrPair.Y -> out("  ldy  $tempReg")
                    in Cx16VirtualRegisters -> out("  lda  $tempReg |  sta  cx16.${toRegPair.toString().lowercase()}")
                    null -> when(toReg.statusflag) {
                        Statusflag.Pc -> out("  lda  $tempReg |  asl  a")
                        else -> throw AssemblyError("unsupported statusflag ${toReg.statusflag}")
                    }
                    else -> throw AssemblyError("weird CPU register $toReg")
                }
            }
        }
    }

    internal fun assignExpressionTo(value: PtExpression, target: AsmAssignTarget) {

        // this is basically the fallback assignment routine, it is RARELY called

        when {
            target.datatype.isByteOrBool -> {
                if (value.asConstInteger()==0) {
                    when(target.kind) {
                        TargetStorageKind.VARIABLE -> {
                            if (isTargetCpu(CpuType.CPU6502))
                                out("  lda  #0 |  sta  ${target.asmVarname}")
                            else
                                out("  stz  ${target.asmVarname}")
                        }
                        TargetStorageKind.MEMORY -> {
                            val address = target.memory!!.address.asConstInteger()
                            if(address!=null) {
                                if (isTargetCpu(CpuType.CPU6502))
                                    out("  lda  #0 |  sta  ${address.toHex()}")
                                else
                                    out("  stz  ${address.toHex()}")
                                return
                            }
                        }
                        TargetStorageKind.REGISTER -> {
                            val zero = PtNumber(BaseDataType.UBYTE, 0.0, value.position)
                            zero.parent = value
                            assignExpressionToRegister(zero, target.register!!)
                            return
                        }
                        TargetStorageKind.POINTER -> {
                            pointerGen.assignByte(PtrTarget(target), 0)
                            return
                        }
                        else -> { }
                    }
                }

                assignExpressionToRegister(value, RegisterOrPair.A)
                assignmentAsmGen.assignRegisterByte(target, CpuRegister.A, target.datatype.isSigned, false)
            }
            target.datatype.isPointer -> {
                if(target.kind == TargetStorageKind.REGISTER) {
                    assignExpressionToRegister(value, target.register!!)
                } else {
                    assignExpressionToRegister(value, RegisterOrPair.AX)
                    assignmentAsmGen.assignRegisterpairWord(target, RegisterOrPair.AX)
                }
            }
            target.datatype.isWord || target.datatype.isPassByRef -> {
                assignExpressionToRegister(value, RegisterOrPair.AY)
                translateNormalAssignment(
                    AsmAssignment(
                        AsmAssignSource(SourceStorageKind.REGISTER, program, this, target.datatype, register=RegisterOrPair.AY),
                            listOf(target), program.memsizer, value.position
                    ), value.definingISub()
                )
            }
            target.datatype.isLong -> {
                if(value is PtNumber) {
                    val hex = value.asConstInteger()!!.toLongHex()
                    when(target.kind) {
                        TargetStorageKind.VARIABLE -> {
                            out("""
                                lda  #$${hex.substring(6,8)}
                                sta  ${target.asmVarname}
                                lda  #$${hex.substring(4, 6)}
                                sta  ${target.asmVarname}+1
                                lda  #$${hex.substring(2, 4)}
                                sta  ${target.asmVarname}+2
                                lda  #$${hex.take(2)}
                                sta  ${target.asmVarname}+3""")
                        }
                        TargetStorageKind.ARRAY -> {
                            val deref = target.array!!.pointerderef
                            if(deref!=null) {
                                pointerGen.assignLong(IndexedPtrTarget(target), value.asConstInteger()!!)
                            } else {
                                TODO("assign long to array  ${target.position}")
                            }
                        }
                        TargetStorageKind.MEMORY -> throw AssemblyError("memory is bytes not long ${target.position}")
                        TargetStorageKind.REGISTER -> assignExpressionToRegister(value, target.register!!, true)
                        TargetStorageKind.POINTER -> pointerGen.assignLong(target.pointer!!, value.number.toInt())
                        TargetStorageKind.VOID -> { /* do nothing */ }
                    }
                } else if(value is PtIdentifier && value.type.isLong) {
                    when (target.kind) {
                        TargetStorageKind.VARIABLE -> {
                            val valuesym = asmSymbolName(value)
                            out(
                                """
                                lda  $valuesym
                                sta  ${target.asmVarname}
                                lda  $valuesym+1
                                sta  ${target.asmVarname}+1
                                lda  $valuesym+2
                                sta  ${target.asmVarname}+2
                                lda  $valuesym+3
                                sta  ${target.asmVarname}+3"""
                            )
                        }

                        TargetStorageKind.ARRAY -> {
                            val deref = target.array!!.pointerderef
                            if(deref!=null) {
                                pointerGen.assignLongVar(IndexedPtrTarget(target), asmSymbolName(value))
                            } else {
                                TODO("assign long to array  ${target.position}")
                            }
                        }
                        TargetStorageKind.MEMORY -> throw AssemblyError("memory is bytes not long ${target.position}")
                        TargetStorageKind.REGISTER -> assignExpressionToRegister(value, target.register!!, true)
                        TargetStorageKind.POINTER -> pointerGen.assignLongVar(target.pointer!!, asmSymbolName(value))
                        TargetStorageKind.VOID -> { /* do nothing */ }
                    }
                } else if(value is PtTypeCast && value.type.isLong) {
                    if(value.value is PtIdentifier) {
                        val valuesym = asmSymbolName((value.value as PtIdentifier).name)
                        if(value.value.type.isByte) {
                            when (target.kind) {
                                TargetStorageKind.VARIABLE -> {
                                    out("  lda  $valuesym |  sta  ${target.asmVarname}")
                                    signExtendLongVariable(target.asmVarname, value.value.type.base)
                                }
                                TargetStorageKind.ARRAY -> {
                                    val deref = target.array!!.pointerderef
                                    if(deref!=null) {
                                        // generic fallback: evaluate full long value into register then store via indexed pointer
                                        assignmentAsmGen.assignExpressionToRegister(value, RegisterOrPair.R12R13, true)
                                        assignmentAsmGen.assignRegisterLong(target, RegisterOrPair.R12R13)
                                    } else {
                                        TODO("assign typecasted long to array  ${target.position}")
                                    }
                                }
                                TargetStorageKind.MEMORY -> throw AssemblyError("memory is bytes not long ${target.position}")
                                TargetStorageKind.REGISTER -> assignExpressionToRegister(value, target.register!!, true)
                                TargetStorageKind.POINTER -> {
                                    // generic fallback for pointer
                                    assignmentAsmGen.assignExpressionToRegister(value, RegisterOrPair.R12R13, true)
                                    assignmentAsmGen.assignRegisterLong(target, RegisterOrPair.R12R13)
                                }
                                TargetStorageKind.VOID -> { /* do nothing */ }
                            }
                        } else if(value.value.type.isWord) {
                            when (target.kind) {
                                TargetStorageKind.VARIABLE -> {
                                    out("""
                                        lda  $valuesym
                                        sta  ${target.asmVarname}
                                        lda  $valuesym+1
                                        sta  ${target.asmVarname}+1""")
                                    signExtendLongVariable(target.asmVarname, value.value.type.base)
                                }
                                TargetStorageKind.ARRAY -> {
                                    val deref = target.array!!.pointerderef
                                    if(deref!=null) {
                                        // generic fallback: evaluate full long value into register then store via indexed pointer
                                        assignmentAsmGen.assignExpressionToRegister(value, RegisterOrPair.R12R13, true)
                                        assignmentAsmGen.assignRegisterLong(target, RegisterOrPair.R12R13)
                                    } else {
                                        TODO("assign typecasted long to array  ${target.position}")
                                    }
                                }
                                TargetStorageKind.MEMORY -> throw AssemblyError("memory is bytes not long ${target.position}")
                                TargetStorageKind.REGISTER -> {
                                    require(target.register in CombinedLongRegisters)
                                    val startreg = target.register!!.startregname()
                                    out("""
                                        lda  $valuesym
                                        sta  cx16.$startreg
                                        lda  $valuesym+1
                                        sta  cx16.$startreg+1""")
                                    signExtendLongVariable("cx16.$startreg", value.value.type.base)
                                }
                                TargetStorageKind.POINTER -> {
                                    // generic fallback for pointer
                                    assignmentAsmGen.assignExpressionToRegister(value, RegisterOrPair.R12R13, true)
                                    assignmentAsmGen.assignRegisterLong(target, RegisterOrPair.R12R13)
                                }
                                TargetStorageKind.VOID -> { /* do nothing */ }
                            }
                        } else if(value.value.type.isFloat) {
                            // first evaluate the float expression into FAC1
                            assignExpressionToRegister(value.value, RegisterOrPair.FAC1)
                            // then convert float in FAC1 to long and store to target
                            when (target.kind) {
                                TargetStorageKind.VARIABLE -> {
                                    out("""
                                        jsr  floats.QINT
                                        lda  floats.FAC_ADDR+4
                                        sta  ${target.asmVarname}
                                        lda  floats.FAC_ADDR+3
                                        sta  ${target.asmVarname}+1
                                        lda  floats.FAC_ADDR+2
                                        sta  ${target.asmVarname}+2
                                        lda  floats.FAC_ADDR+1
                                        sta  ${target.asmVarname}+3""")
                                }
                                TargetStorageKind.REGISTER -> {
                                    require(target.register in CombinedLongRegisters)
                                    val startreg = target.register!!.startregname()
                                    out("""
                                        jsr  floats.QINT
                                        lda  floats.FAC_ADDR+4
                                        sta  cx16.$startreg
                                        lda  floats.FAC_ADDR+3
                                        sta  cx16.$startreg+1
                                        lda  floats.FAC_ADDR+2
                                        sta  cx16.$startreg+2
                                        lda  floats.FAC_ADDR+1
                                        sta  cx16.$startreg+3""")
                                }
                                TargetStorageKind.ARRAY -> TODO("assign typecasted float to long array  ${target.position}")
                                TargetStorageKind.MEMORY -> throw AssemblyError("memory is bytes not long ${target.position}")
                                TargetStorageKind.POINTER -> TODO("assign typecasted float to long pointer  ${target.position}")
                                TargetStorageKind.VOID -> { /* do nothing */ }
                            }
                        } else throw AssemblyError("weird casted type ${value.value.type} as ${value.type} at $value")
                    } else {
                        // inner value is not a plain identifier (e.g. an array element or function result)
                        when {
                            value.value.type.isByte -> {
                                when (target.kind) {
                                    TargetStorageKind.VARIABLE -> {
                                        assignExpressionToRegister(value.value, RegisterOrPair.A, false)
                                        out("  sta  ${target.asmVarname}")
                                        signExtendLongVariable(target.asmVarname, value.value.type.base)
                                    }
                                    TargetStorageKind.ARRAY -> {
                                    val deref = target.array!!.pointerderef
                                    if(deref!=null) {
                                        // generic fallback: evaluate full long value into register then store via indexed pointer
                                        assignmentAsmGen.assignExpressionToRegister(value, RegisterOrPair.R12R13, true)
                                        assignmentAsmGen.assignRegisterLong(target, RegisterOrPair.R12R13)
                                    } else {
                                        TODO("assign typecasted long to array  ${target.position}")
                                    }
                                }
                                    TargetStorageKind.MEMORY -> throw AssemblyError("memory is bytes not long ${target.position}")
                                    TargetStorageKind.REGISTER -> assignExpressionToRegister(value, target.register!!, true)
                                    TargetStorageKind.POINTER -> {
                                    // generic fallback for pointer
                                    assignmentAsmGen.assignExpressionToRegister(value, RegisterOrPair.R12R13, true)
                                    assignmentAsmGen.assignRegisterLong(target, RegisterOrPair.R12R13)
                                }
                                    TargetStorageKind.VOID -> { /* do nothing */ }
                                }
                            }
                            value.value.type.isWord -> {
                                when (target.kind) {
                                    TargetStorageKind.VARIABLE -> {
                                        assignExpressionToRegister(value.value, RegisterOrPair.AY, value.value.type.isSigned)
                                        out("""
                                            sta  ${target.asmVarname}
                                            sty  ${target.asmVarname}+1""")
                                        signExtendLongVariable(target.asmVarname, value.value.type.base)
                                    }
                                    TargetStorageKind.ARRAY -> {
                                    val deref = target.array!!.pointerderef
                                    if(deref!=null) {
                                        // generic fallback: evaluate full long value into register then store via indexed pointer
                                        assignmentAsmGen.assignExpressionToRegister(value, RegisterOrPair.R12R13, true)
                                        assignmentAsmGen.assignRegisterLong(target, RegisterOrPair.R12R13)
                                    } else {
                                        TODO("assign typecasted long to array  ${target.position}")
                                    }
                                }
                                    TargetStorageKind.MEMORY -> throw AssemblyError("memory is bytes not long ${target.position}")
                                    TargetStorageKind.REGISTER -> {
                                        require(target.register in CombinedLongRegisters)
                                        val startreg = target.register!!.startregname()
                                        assignExpressionToRegister(value.value, RegisterOrPair.AY, value.value.type.isSigned)
                                        out("""
                                            sta  cx16.$startreg
                                            sty  cx16.$startreg+1""")
                                        signExtendLongVariable("cx16.$startreg", value.value.type.base)
                                    }
                                    TargetStorageKind.POINTER -> {
                                    // generic fallback for pointer
                                    assignmentAsmGen.assignExpressionToRegister(value, RegisterOrPair.R12R13, true)
                                    assignmentAsmGen.assignRegisterLong(target, RegisterOrPair.R12R13)
                                }
                                    TargetStorageKind.VOID -> { /* do nothing */ }
                                }
                            }
                            value.value.type.isFloat -> {
                                assignExpressionToRegister(value.value, RegisterOrPair.FAC1)
                                when (target.kind) {
                                    TargetStorageKind.VARIABLE -> {
                                        out("""
                                            jsr  floats.QINT
                                            lda  floats.FAC_ADDR+4
                                            sta  ${target.asmVarname}
                                            lda  floats.FAC_ADDR+3
                                            sta  ${target.asmVarname}+1
                                            lda  floats.FAC_ADDR+2
                                            sta  ${target.asmVarname}+2
                                            lda  floats.FAC_ADDR+1
                                            sta  ${target.asmVarname}+3""")
                                    }
                                    TargetStorageKind.REGISTER -> {
                                        require(target.register in CombinedLongRegisters)
                                        val startreg = target.register!!.startregname()
                                        out("""
                                            jsr  floats.QINT
                                            lda  floats.FAC_ADDR+4
                                            sta  cx16.$startreg
                                            lda  floats.FAC_ADDR+3
                                            sta  cx16.$startreg+1
                                            lda  floats.FAC_ADDR+2
                                            sta  cx16.$startreg+2
                                            lda  floats.FAC_ADDR+1
                                            sta  cx16.$startreg+3""")
                                    }
                                    TargetStorageKind.ARRAY -> TODO("assign typecasted float to long array  ${target.position}")
                                    TargetStorageKind.MEMORY -> throw AssemblyError("memory is bytes not long ${target.position}")
                                    TargetStorageKind.POINTER -> TODO("assign typecasted float to long pointer  ${target.position}")
                                    TargetStorageKind.VOID -> { /* do nothing */ }
                                }
                            }
                            else -> throw AssemblyError("weird casted type ${value.value.type} as ${value.type} at $value")
                        }
                    }
                } else if(target.kind == TargetStorageKind.REGISTER) {
                    assignExpressionToRegister(value, target.register!!, true)
                } else if(target.kind == TargetStorageKind.VARIABLE) {
                    assignExpressionToVariable(value, target.asmVarname, target.datatype)
                } else {
                    TODO("assign long expression $value to a target ${target.kind} at  ${target.position} - please report this issue. Use simple expressions and temporary variables for now")
                }
            }
            target.datatype.isFloat -> {
                assignExpressionToRegister(value, RegisterOrPair.FAC1)
                assignRegister(RegisterOrPair.FAC1, target)
            }
            else -> throw AssemblyError("weird dt ${target.datatype}")
        }
    }

    internal fun branchInstruction(condition: BranchCondition, complement: Boolean) =
            if(complement) {
                when (condition) {
                    BranchCondition.CS -> "bcc"
                    BranchCondition.CC -> "bcs"
                    BranchCondition.EQ, BranchCondition.Z -> "bne"
                    BranchCondition.NE, BranchCondition.NZ -> "beq"
                    BranchCondition.VS -> "bvc"
                    BranchCondition.VC -> "bvs"
                    BranchCondition.MI, BranchCondition.NEG -> "bpl"
                    BranchCondition.PL, BranchCondition.POS -> "bmi"
                }
            } else {
                when (condition) {
                    BranchCondition.CS -> "bcs"
                    BranchCondition.CC -> "bcc"
                    BranchCondition.EQ, BranchCondition.Z -> "beq"
                    BranchCondition.NE, BranchCondition.NZ -> "bne"
                    BranchCondition.VS -> "bvs"
                    BranchCondition.VC -> "bvc"
                    BranchCondition.MI, BranchCondition.NEG -> "bmi"
                    BranchCondition.PL, BranchCondition.POS -> "bpl"
                }
            }

    private fun translate(stmt: PtRepeatLoop) {
        val endLabel = makeLabel("repeatend")
        loopEndLabels.add(endLabel)

        when (stmt.count) {
            is PtNumber -> {
                val number = (stmt.count as PtNumber).number
                val iterations = number.toLong()
                when {
                    number < 0.0 -> {}
                    iterations == 0L -> {}
                    iterations == 1L -> translate(stmt.statements)
                    iterations > 65536L -> repeatLongCount(iterations, stmt)
                    iterations <= 256L -> repeatByteCount(iterations.toInt(), stmt)
                    else -> repeatWordCount(iterations.toInt(), stmt)
                }
            }
            is PtIdentifier -> {
                val symbol = symbolTable.lookup((stmt.count as PtIdentifier).name)
                val vardecl = symbol!!.astNode as IPtVariable
                val name = asmVariableName(stmt.count as PtIdentifier)
                when {
                    vardecl.type.isByte -> {
                        assignVariableToRegister(name, RegisterOrPair.Y, stmt.definingISub(), stmt.count.position, vardecl.type.isSigned)
                        repeatCountInY(stmt, endLabel)
                    }
                    vardecl.type.isWord -> {
                        assignVariableToRegister(name, RegisterOrPair.AY, stmt.definingISub(), stmt.count.position, vardecl.type.isSigned)
                        repeatWordCountInAY(endLabel, stmt)
                    }
                    vardecl.type.isLong -> {
                        val reg = CombinedLongRegisters.last()
                        assignVariableToRegister(name, reg, stmt.definingISub(), (stmt.count as PtIdentifier).position, vardecl.type.isSigned)
                        repeatLongCountInReg(reg, endLabel, stmt)
                    }
                    else -> throw AssemblyError("invalid loop variable datatype ${vardecl.type}")
                }
            }
            else -> {
                when {
                    stmt.count.type.isByte -> {
                        assignExpressionToRegister(stmt.count, RegisterOrPair.Y, stmt.count.type.isSigned)
                        repeatCountInY(stmt, endLabel)
                    }
                    stmt.count.type.isWord -> {
                        assignExpressionToRegister(stmt.count, RegisterOrPair.AY, stmt.count.type.isSigned)
                        repeatWordCountInAY(endLabel, stmt)
                    }
                    stmt.count.type.isLong -> {
                        val reg = CombinedLongRegisters.last()
                        assignExpressionToRegister(stmt.count, reg, stmt.count.type.isSigned)
                        repeatLongCountInReg(reg, endLabel, stmt)
                    }
                    else -> throw AssemblyError("invalid loop expression datatype ${stmt.count.type}")
                }
            }
        }

        loopEndLabels.removeLast()
    }
    
    private fun repeatLongCount(iterations: Long, stmt: PtRepeatLoop) {
        require(iterations > 65536) { "invalid repeat count ${stmt.position}" }
        val repeatLabel = makeLabel("repeat")
        val counterVar = createTempVarReused(BaseDataType.LONG, true, stmt)

        val bytes = mutableListOf<Int>()
        var currentN = iterations
        while (currentN > 0) {
            val b = (currentN % 256).toInt()
            bytes.add(b)
            currentN = if (b == 0) currentN / 256 else currentN / 256 + 1
            if (currentN == 1L) break
        }

        for (i in bytes.indices) {
            val v = bytes[i]
            val suffix = if (i > 0) "+$i" else ""
            if (v == 0 && isTargetCpu(CpuType.CPU65C02)) {
                out("  stz  $counterVar$suffix")
            } else {
                out("  lda  #$v")
                out("  sta  $counterVar$suffix")
            }
        }

        out(repeatLabel)
        translate(stmt.statements)

        for (i in bytes.indices) {
            val suffix = if (i > 0) "+$i" else ""
            out("  dec  $counterVar$suffix")
            out("  bne  $repeatLabel")
        }
    }

    private fun repeatLongCountInReg(reg: RegisterOrPair, endLabel: String, stmt: PtRepeatLoop) {
        require(reg in CombinedLongRegisters)
        val repeatLabel = makeLabel("repeat")
        val regName = "cx16." + reg.startregname()
        val d1 = makeLabel("skip_dec1")
        val d2 = makeLabel("skip_dec2")
        val d3 = makeLabel("skip_dec3")
        out("""
            lda  $regName
            ora  $regName+1
            ora  $regName+2
            ora  $regName+3
            beq  $endLabel
$repeatLabel""")
        translate(stmt.statements)
        out("""
            lda  $regName
            bne  $d3
            lda  $regName+1
            bne  $d2
            lda  $regName+2
            bne  $d1
            dec  $regName+3
$d1         dec  $regName+2
$d2         dec  $regName+1
$d3         dec  $regName
            lda  $regName
            ora  $regName+1
            ora  $regName+2
            ora  $regName+3
            bne  $repeatLabel""")
        out(endLabel)
    }

    private fun repeatWordCount(iterations: Int, stmt: PtRepeatLoop) {
        require(iterations in 257..65536) { "invalid repeat count ${stmt.position}" }
        val repeatLabel = makeLabel("repeat")
        val counterVar = createTempVarReused(BaseDataType.UWORD, true, stmt)
        val loopcount = if(iterations==65536) 0 else if(iterations and 0x00ff == 0) iterations else iterations + 0x0100   // so that the loop can simply use a double-dec
        if(isTargetCpu(CpuType.CPU65C02) && loopcount == 0) {
            out("""
                stz  $counterVar
                stz  $counterVar+1
$repeatLabel""")
        } else {
            out("""
                ldy  #>$loopcount
                lda  #<$loopcount
                sta  $counterVar
                sty  $counterVar+1
$repeatLabel""")
        }
        translate(stmt.statements)
        out("""
            dec  $counterVar
            bne  $repeatLabel
            dec  $counterVar+1
            bne  $repeatLabel""")
    }

    private fun repeatWordCountInAY(endLabel: String, stmt: PtRepeatLoop) {
        // note: A/Y must have been loaded with the number of iterations!
        // the iny + double dec is microoptimization of the 16 bit loop
        val repeatLabel = makeLabel("repeat")
        val counterVar = createTempVarReused(BaseDataType.UWORD, true, stmt)
        out("""
            cmp  #0
            beq  +
            iny
+           sta  $counterVar
            sty  $counterVar+1
            ora  $counterVar+1
            beq  $endLabel
$repeatLabel""")
        translate(stmt.statements)
        out("""
            dec  $counterVar
            bne  $repeatLabel
            dec  $counterVar+1
            bne  $repeatLabel""")
        out(endLabel)
    }

    private fun repeatByteCount(count: Int, stmt: PtRepeatLoop) {
        require(count in 2..256) { "invalid repeat count ${stmt.position}" }
        val repeatLabel = makeLabel("repeat")
        val actualCount = count and 255
        val counterVar = createTempVarReused(BaseDataType.UBYTE, isTargetCpu(CpuType.CPU65C02), stmt)
        if(isTargetCpu(CpuType.CPU65C02) && actualCount==0) 
            out("  stz  $counterVar") 
        else 
            out("  lda  #$actualCount |  sta  $counterVar")
        out(repeatLabel)
        translate(stmt.statements)
        out("  dec  $counterVar |  bne  $repeatLabel")
    }

    private fun repeatCountInY(stmt: PtRepeatLoop, endLabel: String) {
        val repeatLabel = makeLabel("repeat")
        out("  cpy  #0")
        if(isTargetCpu(CpuType.CPU65C02)) {
            val counterVar = createTempVarReused(BaseDataType.UBYTE, true, stmt)
            out("  beq  $endLabel |  sty  $counterVar")
            out(repeatLabel)
            translate(stmt.statements)
            out("  dec  $counterVar |  bne  $repeatLabel")
        } else {
            val counterVar = createTempVarReused(BaseDataType.UBYTE, false, stmt)
            out("  beq  $endLabel |  sty  $counterVar")
            out(repeatLabel)
            translate(stmt.statements)
            out("  dec  $counterVar |  bne  $repeatLabel")
        }
        out(endLabel)
    }

    private fun translate(stmt: PtWhen) {
        val endLabel = makeLabel("when_end")
        val choiceBlocks = mutableListOf<Pair<String, PtWhenChoice>>()
        val conditionDt = stmt.value.type
        if(conditionDt.isByte)
            assignExpressionToRegister(stmt.value, RegisterOrPair.A)
        else
            assignExpressionToRegister(stmt.value, RegisterOrPair.AY)

        for(choiceNode in stmt.choices.children) {
            val choice = choiceNode as PtWhenChoice
            var choiceLabel = makeLabel("choice")
            if(choice.isElse) {
                require(choice.parent.children.last() === choice)
                translate(choice.statements)
                // is always the last node so can fall through
            } else {
                if(choice.statements.children.isEmpty()) {
                    // no statements for this choice value, jump to the end immediately
                    choiceLabel = endLabel
                } else {
                    val onlyJumpLabel = ((choice.statements.children.singleOrNull() as? PtJump)?.target as? PtIdentifier)?.name
                    if(onlyJumpLabel==null) {
                        choiceBlocks.add(choiceLabel to choice)
                    } else {
                        choiceLabel = onlyJumpLabel
                    }
                }
                for (cv in choice.values.children) {
                    val value = (cv as PtNumber).number.toInt()
                    if(conditionDt.isByte) {
                        out("  cmp  #${value.toHex()} |  beq  $choiceLabel")
                    } else {
                        out("""
                        cmp  #<${value.toHex()}
                        bne  +
                        cpy  #>${value.toHex()}
                        beq  $choiceLabel
+""")
                    }
                }
            }
        }

        if(choiceBlocks.isNotEmpty())
            jmp(endLabel)

        for(choiceBlock in choiceBlocks.withIndex()) {
            out(choiceBlock.value.first)
            translate(choiceBlock.value.second.statements)
            if (choiceBlock.index < choiceBlocks.size - 1 && !choiceBlock.value.second.isOnlyGotoOrReturn())
                jmp(endLabel)
        }
        out(endLabel)
    }

    private fun translate(stmt: PtLabel) {
        out(stmt.name)
    }

    private fun translate(stmt: PtJmpTable) {
        out("  ; jumptable")
        for(name in stmt.children) {
            out("  jmp  ${asmSymbolName((name as PtIdentifier).name)}")
        }
        out("  ; end jumptable")
    }

    private fun translate(swap: PtSwap) {
        // TODO only supports a select few combinations of swappable arguments

        fun swapByte() {
            if(swap.target1.identifier!=null && swap.target2.identifier!=null) {
                val varname1 = asmVariableName(swap.target1.identifier!!)
                val varname2 = asmVariableName(swap.target2.identifier!!)
                out("""
                    lda  $varname1
                    ldy  $varname2
                    sta  $varname2
                    sty  $varname1""")
            }
            else if(swap.target1.memory!=null && swap.target2.memory!=null) {
                var var1ZpPtrVar = ""
                var var2ZpPtrVar = ""
                val v1 = swap.target1.memory!!
                val v2 = swap.target2.memory!!

                if(v1.address is PtIdentifier && v2.address is PtIdentifier) {
                    var1ZpPtrVar = asmVariableName(v1.address as PtIdentifier)
                    var2ZpPtrVar = asmVariableName(v2.address as PtIdentifier)
                    if(!isZpVar(v1.address as PtIdentifier)) {
                        out("  lda  $var1ZpPtrVar |  ldy  $var1ZpPtrVar+1 |  sta  P8ZP_SCRATCH_W1 |  sty  P8ZP_SCRATCH_W1+1")
                        var1ZpPtrVar = "P8ZP_SCRATCH_W1"
                    }
                    if(!isZpVar(v2.address as PtIdentifier)) {
                        out("  lda  $var2ZpPtrVar |  ldy  $var2ZpPtrVar+1 |  sta  P8ZP_SCRATCH_W2 |  sty  P8ZP_SCRATCH_W2+1")
                        var2ZpPtrVar = "P8ZP_SCRATCH_W2"
                    }
                    out("""
                        ldy  #0
                        lda  ($var1ZpPtrVar),y
                        pha
                        lda  ($var2ZpPtrVar),y
                        sta  ($var1ZpPtrVar),y
                        pla
                        sta  ($var2ZpPtrVar),y""")
                } else {
                    when (v1.address) {
                        is PtNumber -> {
                            out("  lda  ${v1.address.asConstInteger()!!.toHex()} |  pha")
                        }

                        is PtIdentifier -> {
                            var1ZpPtrVar = loadByteFromPointerIntoA(v1.address as PtIdentifier)
                            out("  pha")
                        }

                        else -> {
                            TODO("swap bytes not supported for this expression. Use a simpler expression, or even just a temporary variable and assignments for now. ${v1.position}")
                        }
                    }
                    when (v2.address) {
                        is PtNumber -> {
                            out("  lda  ${v2.address.asConstInteger()!!.toHex()}")
                        }

                        is PtIdentifier -> {
                            var2ZpPtrVar = loadByteFromPointerIntoA(
                                v2.address as PtIdentifier,
                                tempZpPtrVar = "P8ZP_SCRATCH_W1"
                            )
                        }

                        else -> {
                            TODO("swap bytes not supported for this expression. Use a simpler expression, or even just a temporary variable and assignments for now. ${v2.position}")
                        }
                    }

                    if (v1.address is PtNumber) {
                        out("  sta  ${v1.address.asConstInteger()!!.toHex()}")
                    } else if (v1.address is PtIdentifier) {
                        storeIndirectByteReg(CpuRegister.A, var1ZpPtrVar, 0u, false, false)
                    }
                    if (v2.address is PtNumber) {
                        out("  pla |  sta  ${v2.address.asConstInteger()!!.toHex()}")
                    } else if (v2.address is PtIdentifier) {
                        out("  pla")
                        storeIndirectByteReg(CpuRegister.A, var2ZpPtrVar, 0u, false, false)
                    }
                }
            }
            else if(swap.target1.pointerDeref!=null || swap.target2.pointerDeref!=null) {
                throw AssemblyError("swap bytes pointer dereference should have been replaced by swap memorybytes ${swap.position}")
            }
            else if(swap.target1.array?.variable?.type?.isPointer==true || swap.target2.array?.variable?.type?.isPointer==true) {
                TODO("swap bytes expressions not supported yet for these expressions. Use a simpler expression, or even just a temporary variable and assignments for now. ${swap.position}")
            }
            else if(swap.target1.array?.pointerderef==null && swap.target1.array?.index?.isSimple()==true && swap.target2.array?.pointerderef==null && swap.target2.array?.index?.isSimple()==true) {
                loadScaledArrayIndexIntoRegister(swap.target1.array!!, CpuRegister.X)
                loadScaledArrayIndexIntoRegister(swap.target2.array!!, CpuRegister.Y)
                val varname1 = asmVariableName(swap.target1.array!!.variable!!.name)
                val varname2 = asmVariableName(swap.target2.array!!.variable!!.name)
                out("""
                    lda  $varname1,x
                    pha
                    lda  $varname2,y
                    sta  $varname1,x
                    pla
                    sta  $varname2,y""")
            }
            else if(swap.target1.array!=null && swap.target2.array!=null && swap.target1.array!!.pointerderef==null && swap.target2.array!!.pointerderef==null) {
                val offset1 = simpleOffsetIndexer(swap.target1.array!!)
                val offset2 = simpleOffsetIndexer(swap.target2.array!!)
                if(offset1==null || offset2==null)
                    TODO("swap bytes not supported yet for nontrivial indexed[] expressions. Use a simpler index expression, or even just temporary variable and assignments for now. ${swap.position}")
                else {
                    val arrayname1 = asmVariableName(swap.target1.array!!.variable!!.name)
                    val arrayname2 = asmVariableName(swap.target1.array!!.variable!!.name)
                    val offsetname1 = asmVariableName(offset1.first)
                    val offsetname2 = asmVariableName(offset2.first)
                    val op1 = offset1.second
                    val op2 = offset2.second
                    out("""
                        ldx  $offsetname1
                        ldy  $offsetname2
                        lda  $arrayname1 $op1 ${offset1.third},x
                        pha
                        lda  $arrayname2 $op2 ${offset2.third},y
                        sta  $arrayname1 $op1 ${offset1.third},x
                        pla
                        sta  $arrayname2 $op2 ${offset2.third},y""")
                }
            }
            else {
                TODO("swap bytes not supported yet for these expressions. Use a simpler expression, or even just temporary variable and assignments for now. ${swap.position}")
            }
        }

        fun swapWord() {
            if(swap.target1.identifier!=null && swap.target2.identifier!=null) {
                val varname1 = asmVariableName(swap.target1.identifier!!)
                val varname2 = asmVariableName(swap.target2.identifier!!)
                out("""
                    lda  $varname1
                    ldy  $varname2
                    sta  $varname2
                    sty  $varname1
                    lda  $varname1+1
                    ldy  $varname2+1
                    sta  $varname2+1
                    sty  $varname1+1""")
            }
            else if(swap.target1.pointerDeref!=null && swap.target2.pointerDeref!=null) {
                val v1 = swap.target1.pointerDeref!!
                val v2 = swap.target2.pointerDeref!!
                if(v1.derefLast && v1.chain.isEmpty() && v2.derefLast && v2.chain.isEmpty() && isZpVar(v1.startpointer) && isZpVar(v2.startpointer)) {
                    // optimized case where v1 and v2 are both already zeropage pointer variables
                    val name1 = asmVariableName(v1.startpointer)
                    val name2 = asmVariableName(v2.startpointer)
                    out("""
                        ldy  #0
                        lda  ($name1),y
                        pha
                        lda  ($name2),y
                        sta  ($name1),y
                        pla
                        sta  ($name2),y
                        iny
                        lda  ($name1),y
                        pha
                        lda  ($name2),y
                        sta  ($name1),y
                        pla
                        sta  ($name2),y""")
                } else {
                    val [zpVar, offset] = pointerGen.deref(v1, true)
                    require(offset == 0.toUByte())
                    out("  lda  $zpVar |  ldy  $zpVar+1 |  sta  P8ZP_SCRATCH_W1 |  sty  P8ZP_SCRATCH_W1+1")
                    val [zpVar2, offset2] = pointerGen.deref(v2, true)
                    require(offset2 == 0.toUByte())
                    out("  lda  $zpVar2 |  ldy  $zpVar2+1 |  jsr  prog8_lib.swap_words")
                }
            }
            else if(swap.target1.array?.variable?.type?.isPointer==true || swap.target2.array?.variable?.type?.isPointer==true) {
                TODO("swap words expressions not supported yet for these expressions. Use a simpler expression, or even just a temporary variable and assignments for now. ${swap.position}")
            }
            else if(swap.target1.array?.pointerderef==null && swap.target1.array?.index?.isSimple()==true && swap.target2.array?.pointerderef==null && swap.target2.array?.index?.isSimple()==true) {
                val v1 = swap.target1.array!!
                val v2 = swap.target2.array!!
                loadScaledArrayIndexIntoRegister(v1, CpuRegister.X)
                loadScaledArrayIndexIntoRegister(v2, CpuRegister.Y)
                val varname1 = asmVariableName(v1.variable!!.name)
                val varname2 = asmVariableName(v2.variable!!.name)
                if(v1.splitWords && v2.splitWords) {
                    // both of them are split-words arrays
                    out("""
                        lda  ${varname1}_lsb,x
                        pha
                        lda  ${varname2}_lsb,y
                        sta  ${varname1}_lsb,x
                        pla
                        sta  ${varname2}_lsb,y
                        lda  ${varname1}_msb,x
                        pha
                        lda  ${varname2}_msb,y
                        sta  ${varname1}_msb,x
                        pla
                        sta  ${varname2}_msb,y""")
                } else if(v1.splitWords || v2.splitWords) {
                    TODO("swap words expressions not supported yet for 1 @split and 1 normal word array. Make them both the same, or use a temporary variable and assignments for now. ${swap.position}")
                } else {
                    out("""
                        lda  $varname1,x
                        pha
                        lda  $varname2,y
                        sta  $varname1,x
                        pla
                        sta  $varname2,y
                        lda  $varname1+1,x
                        pha
                        lda  $varname2+1,y
                        sta  $varname1+1,x
                        pla
                        sta  $varname2+1,y""")
                }
            }
            else if(swap.target1.array!=null && swap.target2.array!=null && swap.target1.array!!.pointerderef==null && swap.target2.array!!.pointerderef==null) {
                val v1 = swap.target1.array!!
                val v2 = swap.target2.array!!
                val offset1 = simpleOffsetIndexer(v1)
                val offset2 = simpleOffsetIndexer(v2)
                if(offset1==null || offset2==null)
                    TODO("swap words not supported yet for nontrivial indexed[] expressions. Use a simpler index expression, or even just temporary variable and assignments for now. ${swap.position}")
                else {
                    val arrayname1 = asmVariableName(v1.variable!!.name)
                    val arrayname2 = asmVariableName(v2.variable!!.name)
                    val offsetname1 = asmVariableName(offset1.first)
                    val offsetname2 = asmVariableName(offset2.first)
                    val op1 = offset1.second
                    val op2 = offset2.second
                    if(v1.splitWords && v2.splitWords) {
                        out("""
                            ldx  $offsetname1
                            ldy  $offsetname2
                            lda  ${arrayname1}_lsb $op1 ${offset1.third},x
                            pha
                            lda  ${arrayname2}_lsb $op2 ${offset2.third},y
                            sta  ${arrayname1}_lsb $op1 ${offset1.third},x
                            pla
                            sta  ${arrayname2}_lsb $op2 ${offset2.third},y
                            lda  ${arrayname1}_msb $op1 ${offset1.third},x
                            pha
                            lda  ${arrayname2}_msb $op2 ${offset2.third},y
                            sta  ${arrayname1}_msb $op1 ${offset1.third},x
                            pla
                            sta  ${arrayname2}_msb $op2 ${offset2.third},y""")
                    }
                    else {
                        out("""
                            lda  $offsetname1
                            asl  a
                            tax
                            lda  $offsetname2
                            asl  a
                            tay
                            lda  $arrayname1 $op1 ${offset1.third * 2},x
                            pha
                            lda  $arrayname2 $op2 ${offset2.third * 2},y
                            sta  $arrayname1 $op1 ${offset1.third * 2},x
                            pla
                            sta  $arrayname2 $op2 ${offset2.third * 2},y
                            lda  $arrayname1+1 $op1 ${offset1.third * 2},x
                            pha
                            lda  $arrayname2+1 $op2 ${offset2.third * 2},y
                            sta  $arrayname1+1 $op1 ${offset1.third * 2},x
                            pla
                            sta  $arrayname2+1 $op2 ${offset2.third * 2},y""")
                    }
                }
            }
            else {
                TODO("swap words expressions not supported yet for these expressions. Use a simpler expression, or even just a temporary variable and assignments for now. ${swap.position}")
            }
        }

        fun swapLong() {
            if(swap.target1.identifier!=null && swap.target2.identifier!=null) {
                val varname1 = asmVariableName(swap.target1.identifier!!)
                val varname2 = asmVariableName(swap.target2.identifier!!)
                out("""
                    lda  $varname1
                    ldy  $varname2
                    sta  $varname2
                    sty  $varname1
                    lda  $varname1+1
                    ldy  $varname2+1
                    sta  $varname2+1
                    sty  $varname1+1
                    lda  $varname1+2
                    ldy  $varname2+2
                    sta  $varname2+2
                    sty  $varname1+2
                    lda  $varname1+3
                    ldy  $varname2+3
                    sta  $varname2+3
                    sty  $varname1+3""")
            }
            else if(swap.target1.pointerDeref!=null && swap.target2.pointerDeref!=null) {
                val [zpVar, offset] = pointerGen.deref(swap.target1.pointerDeref!!, true)
                require(offset == 0.toUByte())
                out("  lda  $zpVar |  ldy  $zpVar+1 |  sta  P8ZP_SCRATCH_W1 |  sty  P8ZP_SCRATCH_W1+1")
                val [zpVar2, offset2] = pointerGen.deref(swap.target2.pointerDeref!!, true)
                require(offset2 == 0.toUByte())
                out("  lda  $zpVar2 |  ldy  $zpVar2+1 |  jsr  prog8_lib.swap_longs")
            }
            else if(swap.target1.array?.variable?.type?.isPointer==true || swap.target2.array?.variable?.type?.isPointer==true) {
                TODO("swap longs expressions not supported yet for these expressions. Use a simpler expression, or even just a temporary variable and assignments for now. ${swap.position}")
            }
            else if(swap.target1.array?.pointerderef==null && swap.target1.array?.index?.isSimple()==true && swap.target2.array?.pointerderef==null && swap.target2.array?.index?.isSimple()==true) {
                val v1 = swap.target1.array!!
                val v2 = swap.target2.array!!
                loadScaledArrayIndexIntoRegister(v1, CpuRegister.X)
                loadScaledArrayIndexIntoRegister(v2, CpuRegister.Y)
                val varname1 = asmVariableName(v1.variable!!.name)
                val varname2 = asmVariableName(v2.variable!!.name)
                out("""
                    lda  #4
                    sta  P8ZP_SCRATCH_REG
-                   lda  $varname1,x
                    pha
                    lda  $varname2,y
                    sta  $varname1,x
                    pla
                    sta  $varname2,y
                    inx
                    iny
                    dec  P8ZP_SCRATCH_REG
                    bne  -""")
            }
            else if(swap.target1.array!=null && swap.target2.array!=null && swap.target1.array!!.pointerderef==null && swap.target2.array!!.pointerderef==null) {
                val v1 = swap.target1.array!!
                val v2 = swap.target2.array!!
                val offset1 = simpleOffsetIndexer(v1)
                val offset2 = simpleOffsetIndexer(v2)
                if(offset1==null || offset2==null)
                    TODO("swap longs not supported yet for nontrivial indexed[] expressions. Use a simpler expression, or even just temporary variable and assignments for now. ${swap.position}")
                else {
                    val arrayname1 = asmVariableName(v1.variable!!.name)
                    val arrayname2 = asmVariableName(v2.variable!!.name)
                    val offsetname1 = asmVariableName(offset1.first)
                    val offsetname2 = asmVariableName(offset2.first)
                    val op1 = offset1.second
                    val op2 = offset2.second
                    out("""
                        lda  $offsetname1
                        asl  a
                        asl  a
                        tax
                        lda  $offsetname2
                        asl  a
                        asl  a
                        tay
                        lda  #4
                        sta  P8ZP_SCRATCH_REG
-                       lda  $arrayname1 $op1 ${offset1.third * 4},x
                        pha
                        lda  $arrayname2 $op2 ${offset2.third * 4},y
                        sta  $arrayname1 $op1 ${offset1.third * 4},x
                        pla
                        sta  $arrayname2 $op2 ${offset2.third * 4},y
                        inx
                        iny
                        dec  P8ZP_SCRATCH_REG
                        bne  -""")
                }
            }
            else {
                TODO("swap longs expressions not supported yet for these expressions. Use a simpler expression, or even just a temporary variable and assignments for now. ${swap.position}")
            }
        }

        fun swapFloat() {
            if(swap.target1.identifier!=null && swap.target2.identifier!=null) {
                val varname1 = asmVariableName(swap.target1.identifier!!)
                val varname2 = asmVariableName(swap.target2.identifier!!)
                out("""
                    lda  #<$varname1
                    ldy  #>$varname1
                    sta  P8ZP_SCRATCH_W1
                    sty  P8ZP_SCRATCH_W1+1
                    lda  #<$varname2
                    ldy  #>$varname2
                    jsr  floats.swap_floats""")
            }
            else if(swap.target1.pointerDeref!=null || swap.target2.pointerDeref!=null) {
                val [zpVar, offset] = pointerGen.deref(swap.target1.pointerDeref!!, true)
                require(offset == 0.toUByte())
                out("  lda  $zpVar |  ldy  $zpVar+1 |  sta  P8ZP_SCRATCH_W1 |  sty  P8ZP_SCRATCH_W1+1")
                val [zpVar2, offset2] = pointerGen.deref(swap.target2.pointerDeref!!, true)
                require(offset2 == 0.toUByte())
                out("  lda  $zpVar2 |  ldy  $zpVar2+1 |  jsr  floats.swap_floats")
            }
            else if(swap.target1.array?.variable?.type?.isPointer==true || swap.target2.array?.variable?.type?.isPointer==true) {
                TODO("swap floats expressions not supported yet for these expressions. Use a simpler expression, or even just a temporary variable and assignments for now. ${swap.position}")
            }
            else if(swap.target1.array?.pointerderef==null && swap.target1.array?.index?.isSimple()==true && swap.target2.array?.pointerderef==null && swap.target2.array?.index?.isSimple()==true) {
                val v1 = swap.target1.array!!
                val v2 = swap.target2.array!!
                loadScaledArrayIndexIntoRegister(v1, CpuRegister.X)
                loadScaledArrayIndexIntoRegister(v2, CpuRegister.Y)
                val varname1 = asmVariableName(v1.variable!!.name)
                val varname2 = asmVariableName(v2.variable!!.name)
                out("""
                    lda  #5
                    sta  P8ZP_SCRATCH_REG
-                   lda  $varname1,x
                    pha
                    lda  $varname2,y
                    sta  $varname1,x
                    pla
                    sta  $varname2,y
                    inx
                    iny
                    dec  P8ZP_SCRATCH_REG
                    bne  -""")
            }
            else if(swap.target1.array!=null && swap.target2.array!=null && swap.target1.array!!.pointerderef==null && swap.target2.array!!.pointerderef==null) {
                val v1 = swap.target1.array!!
                val v2 = swap.target2.array!!
                val offset1 = simpleOffsetIndexer(v1)
                val offset2 = simpleOffsetIndexer(v2)
                if(offset1==null || offset2==null)
                    TODO("swap floats not supported yet for nontrivial indexed[] expressions. Use a simpler expression, or even just temporary variable and assignments for now. ${swap.position}")
                else {
                    require(options.compTarget.FLOAT_MEM_SIZE == 5u)
                    val arrayname1 = asmVariableName(v1.variable!!.name)
                    val arrayname2 = asmVariableName(v2.variable!!.name)
                    val offsetname1 = asmVariableName(offset1.first)
                    val offsetname2 = asmVariableName(offset2.first)
                    val op1 = offset1.second
                    val op2 = offset2.second
                    out("""
                        lda  $offsetname1
                        asl  a
                        asl  a
                        clc
                        adc  $offsetname1
                        tax
                        lda  $offsetname2
                        asl  a
                        asl  a
                        clc
                        adc  $offsetname2
                        tay
                        lda  #5
                        sta  P8ZP_SCRATCH_REG
-                       lda  $arrayname1 $op1 ${offset1.third * 5},x
                        pha
                        lda  $arrayname2 $op2 ${offset2.third * 5},y
                        sta  $arrayname1 $op1 ${offset1.third * 5},x
                        pla
                        sta  $arrayname2 $op2 ${offset2.third * 5},y
                        inx
                        iny
                        dec  P8ZP_SCRATCH_REG
                        bne  -""")
                }
            }
            else {
                TODO("swap floats expressions not supported yet for these expressions. Use a simpler expression, or even just a temporary variable and assignments for now. ${swap.position}")
            }
        }

        val dt = swap.target1.type
        when {
            dt.isByteOrBool -> swapByte()
            dt.isWord || dt.isPointer -> swapWord()
            dt.isLong -> swapLong()
            dt.isFloat -> swapFloat()
            else -> throw AssemblyError("weird type $dt")
        }        
    }

    private fun simpleOffsetIndexer(indexer: PtArrayIndexer): Triple<PtIdentifier, Char, Int>? {
        val expr = indexer.index as? PtBinaryExpression
        if(expr!=null && expr.operator in "+-") {
            val identifier = expr.left as? PtIdentifier ?: return null
            val offset = expr.right as? PtNumber ?: return null
            return Triple(identifier, expr.operator.first(), offset.number.toInt())
        }
        val identifier = indexer.index as? PtIdentifier
        return if(identifier!=null)
            Triple(identifier,'+',0)
        else
            null
    }

    private fun translate(stmt: PtConditionalBranch) {
        if(stmt.trueScope.children.isEmpty() && stmt.falseScope.children.isNotEmpty()) {
            val instruction = branchInstruction(stmt.condition, false)
            val endLabel = makeLabel("branch_end")
            out("  $instruction  $endLabel")
            translate(stmt.falseScope)
            out(endLabel)
            return
        }

        val jump = stmt.trueScope.children.firstOrNull() as? PtJump
        if(jump!=null) {
            // branch with only a jump (goto)
            val instruction = branchInstruction(stmt.condition, false)
            val target = getJumpTarget(jump)
            require(!target.needsExpressionEvaluation)
            if(target.indirect) {
                require(!target.indexedX)
                val complementedInstruction = branchInstruction(stmt.condition, true)
                out("""
                    $complementedInstruction +
                    jmp  (${target.asmLabel})
+""")
            }
            else {
                out("  $instruction  ${target.asmLabel}")
            }
            translate(stmt.falseScope)
        } else {
            if(stmt.falseScope.children.isEmpty()) {
                if(stmt.trueScope.children.isNotEmpty()) {
                    val instruction = branchInstruction(stmt.condition, true)
                    val elseLabel = makeLabel("branch_else")
                    out("  $instruction  $elseLabel")
                    translate(stmt.trueScope)
                    out(elseLabel)
                }
            } else {
                val instruction = branchInstruction(stmt.condition, true)
                val elseLabel = makeLabel("branch_else")
                val endLabel = makeLabel("branch_end")
                out("  $instruction  $elseLabel")
                translate(stmt.trueScope)
                jmp(endLabel)
                out(elseLabel)
                translate(stmt.falseScope)
                out(endLabel)
            }
        }
    }

    class JumpTarget(val asmLabel: String, val indirect: Boolean, val indexedX: Boolean, val needsExpressionEvaluation: Boolean)

    internal fun getJumpTarget(jump: PtJump, evaluateAddressExpression: Boolean = true): JumpTarget {
        val ident = jump.target as? PtIdentifier
        if(ident!=null) {
            // can be a label, or a pointer variable
            val symbol = symbolTable.lookup(ident.name)
            return if(symbol?.type in arrayOf(StNodeType.STATICVAR, StNodeType.MEMVAR, StNodeType.CONSTANT))
                JumpTarget(asmSymbolName(ident), true, false,false)        // indirect jump if the jump symbol is a variable
            else
                JumpTarget(asmSymbolName(ident), false, false,false)
        }
        val addr = jump.target.asConstInteger()
        if(addr!=null)
            return JumpTarget(addr.toHex(), false, false,false)
        else {
            if(evaluateAddressExpression) {
                val arrayIdx = jump.target as? PtArrayIndexer
                if (arrayIdx!=null) {
                    val arrayVariable = arrayIdx.variable ?: TODO("support for ptr indexing ${arrayIdx.position}")
                    if (isTargetCpu(CpuType.CPU65C02)) {
                        if (!arrayIdx.splitWords) {
                            // if the jump target is an address in a non-split array (like a jump table of only pointers),
                            // on the 65c02, more optimal assembly can be generated using JMP (address,X)
                            assignExpressionToRegister(arrayIdx.index, RegisterOrPair.A)
                            out("  asl  a |  tax")
                            return JumpTarget(asmSymbolName(arrayVariable), true, true, false)
                        } else {
                            // print a message when more optimal code is possible for 65C02 cpu
                            val variable = symbolTable.lookup(arrayVariable.name)!!
                            if(variable is StStaticVariable && variable.length!!<=128u)
                                errors.info("the jump address array is split, but @nosplit would create more efficient code here", jump.position)
                        }
                    } else {
                        // print a message when more optimal code is possible for 6502 cpu
                        if(!arrayIdx.splitWords)
                            errors.info("the jump address array is @nosplit, but split would create more efficient code here", jump.position)
                    }
                }
                // we can do the address evaluation right now and just use a temporary pointer variable
                assignExpressionToVariable(jump.target, "P8ZP_SCRATCH_W1", DataType.UWORD)
                return JumpTarget("P8ZP_SCRATCH_W1", true, false,false)
            } else {
                return JumpTarget("PROG8_JUMP_TARGET_IS_UNEVALUATED_ADDRESS_EXPRESSION", true, false,true)
            }
        }
    }

    private fun translate(ret: PtReturn) {
        val returnvalue = ret.children.singleOrNull() as? PtExpression      // could be a multi-value returning functioncall
        val sub = ret.definingSub()!!
        val returnRegs = sub.returnsWhatWhere(options.compTarget)

        if(returnvalue!=null) {

            if(ret.children.size < ret.numReturnValues()) {
                // Return values come from a multi-value function call (e.g., "return multi2(99)")
                // We need to call the function and then move its return values to our return registers
                val fcall = ret.children.single() as? PtFunctionCall
                    ?: throw AssemblyError("expected function call for multi-value return ${ret.position}")
                
                // Get the return register specs for the called function
                val calledReturnRegs = when(val calledSub = symbolTable.lookup(fcall.name)) {
                    is StSub -> (calledSub.astNode!! as IPtSubroutine).returnsWhatWhere(options.compTarget)
                    is StExtSub -> calledSub.returns.map { it.register to it.type }
                    else -> throw AssemblyError("unexpected subroutine type for multi-value return ${ret.position}")
                }
                
                // Generate the function call (this writes directly to assembly)
                translateFunctionCall(fcall)
                
                // Move each return value from the called function's return registers to our return registers
                calledReturnRegs.zip(returnRegs).forEachIndexed { index, [fromRegTo, toRegTo] ->
                    val [fromReg, fromType] = fromRegTo
                    val [toReg, toType] = toRegTo
                    require(fromType == toType) { "return type mismatch at position $index" }

                    if(fromType.isFloat) {
                        // For float returns, use FAC1
                        require(fromReg.registerOrPair == RegisterOrPair.FAC1 && toReg.registerOrPair == RegisterOrPair.FAC1)
                        // FAC1 already contains the result, no move needed if both use FAC1
                    } else {
                        moveValueBetweenCpuRegisters(fromReg, fromType, toReg, toType)
                    }
                }
                out("  rts")
                return
            }

            if(sub.signature.returns.isEmpty()) {
                // a void subroutine may return the result of a void function call (e.g. "return voidfunc(args)"):
                // perform the call for its side effects, then return
                val fcall = ret.children.single() as? PtFunctionCall
                    ?: throw AssemblyError("void subroutine can only return the result of a void function call ${ret.position}")
                functioncallAsmGen.translateFunctionCall(fcall)
                out("  rts")
                return
            }

            val returnDt = sub.signature.returns.single()
            if (returnDt.isNumericOrBool || returnDt.isPointer) {
                assignExpressionToRegister(returnvalue, returnRegs.single().first.registerOrPair!!, returnDt.isSigned)
            }
            else {
                // all else take its address and assign that also to AY register pair
                val addrOfDt = returnvalue.type.typeForUntypedAddressOf(false, program.memsizer)
                val addrofValue = PtAddressOf(addrOfDt, false, returnvalue.position)
                addrofValue.add(returnvalue)
                addrofValue.parent = ret.parent
                assignmentAsmGen.assignExpressionToRegister(addrofValue, returnRegs.single().first.registerOrPair!!, false)
            }
        }
        else if(ret.numReturnValues()>1) {
            // note: multi-value returns are passed through A or AY (for the first value) then cx16.R15 down to R0
            // (this allows unencumbered use of many Rx registers if you don't return that many values)
            // to avoid register clobbering, assign the first return value last in row.
            // IMPORTANT: Float returns (FAC1) must be assigned LAST because other return value computations
            // may involve float operations that clobber FAC1 (e.g., type casts like float.as ubyte).

            require(ret.children.size == ret.numReturnValues())
            val assigns = ret.children.zip(returnRegs).map { it.first to it.second }
            
            // Find float return (if any) - it must be assigned last
            val floatIdx = assigns.indexOfFirst { it.second.second.isFloat }
            val nonFloatAssigns = if(floatIdx >= 0) assigns.filterIndexed { i, _ -> i != floatIdx } else assigns
            val floatAssign = if(floatIdx >= 0) assigns[floatIdx] else null

            // Assign non-float returns first (all except first, then first - same logic as before)
            nonFloatAssigns.drop(1).forEach {
                val targetDt = if(it.second.second.isPointer) DataType.UWORD else it.second.second
                val tgt = AsmAssignTarget(TargetStorageKind.REGISTER, this, targetDt, null, it.first.position, register = it.second.first.registerOrPair!!)
                assignExpressionTo(it.first as PtExpression, tgt)
            }
            // if the float is not the first value, assign it now: the float load (MOVFM) clobbers A/Y,
            // and the first non-float value is passed in AY, so it must be loaded after the float
            if(floatIdx > 0 && floatAssign != null) {
                assignExpressionToRegister(floatAssign.first as PtExpression, floatAssign.second.first.registerOrPair!!, false)
            }
            if(nonFloatAssigns.isNotEmpty()) {
                nonFloatAssigns.first().also {
                    assignExpressionToRegister(it.first as PtExpression, it.second.first.registerOrPair!!, (it.first as PtExpression).type.isSigned)
                }
            }

            // Assign float return LAST (so FAC1 has the correct value when we RTS)
            if(floatIdx == 0 && floatAssign != null) {
                assignExpressionToRegister(floatAssign.first as PtExpression, floatAssign.second.first.registerOrPair!!, false)
            }
        }
        out("  rts")
    }

    private fun translate(asm: PtInlineAssembly) {
        if(asm.isIR)
            throw AssemblyError("%asm containing IR code cannot be translated to 6502 assembly")
        else
            // User-supplied assembly should be passed through verbatim. It may contain
            // characters such as '|' (64tass bitwise OR) that out() would otherwise
            // misinterpret as a statement separator, and the user's indentation/spacing
            // should be preserved rather than re-tabbed.
            assembly.add(asm.assembly.trim('\r', '\n'))
    }

    private fun translate(incbin: PtIncludeBinary) {
        val offset = if(incbin.offset!=null) ", ${incbin.offset}" else ""
        val length = if(incbin.length!=null) ", ${incbin.length}" else ""
        if(incbin.definingBlock()!!.source is SourceCode.Generated)
            throw AssemblyError("%asmbinary inside non-library/non-filesystem module not yet supported")
        val sourcePath = Path(incbin.definingBlock()!!.source.origin)
        val includedPath = sourcePath.resolveSibling(incbin.file)
        val pathForAssembler = try {
            options.outputDir // #54: 64tass needs the path *relative to the .asm file*
                .sanitize()
                .relativize(includedPath.sanitize())
                .normalize() // avoid assembler warnings (-Wportable; only some, not all)
                .toString().replace('\\', '/')
        } catch (_: IllegalArgumentException) {
            // Path.relativize throws when the two paths have different roots (different drive/volume)
            errors.err("cannot determine relative path for %asmbinary file '${incbin.file}' (at ${includedPath}): it must be on the same drive/volume as the generated assembly in ${options.outputDir}", incbin.position)
            return
        }
        out("  .binary \"$pathForAssembler\" $offset $length")
    }

    private fun translateBrk() {
        val label = "_prog8_breakpoint_${breakpointLabels.size+1}"
        breakpointLabels.add(label)
        out(label)
        if(options.breakpointCpuInstruction!=null) {
            out("  ${options.breakpointCpuInstruction}")
        }
    }

    internal fun signExtendAYlsb(valueDt: BaseDataType) {
        // sign extend signed byte in A to full word in AY
        when(valueDt) {
            BaseDataType.UBYTE -> out("  ldy  #0")
            BaseDataType.BYTE -> out("""
                ldy  #0
                cmp  #$80
                bcc  +
                dey
+""")
            else -> throw AssemblyError("need byte type")
        }
    }

    internal fun signExtendAXlsb(valueDt: BaseDataType) {
        // sign extend signed byte in A to full word in AX
        when(valueDt) {
            BaseDataType.UBYTE -> out("  ldx  #0")
            BaseDataType.BYTE -> out("""
                ldx  #0
                cmp  #$80
                bcc  +
                dex
+""")
            else -> throw AssemblyError("need byte type")
        }
    }

    internal fun signExtendVariableLsb(asmvar: String, valueDt: BaseDataType) {
        // sign extend signed byte in a var to a full word in that variable
        when(valueDt) {
            BaseDataType.UBYTE -> {
                if(isTargetCpu(CpuType.CPU65C02))
                    out("  stz  $asmvar+1")
                else
                    out("  lda  #0 |  sta  $asmvar+1")
            }
            BaseDataType.BYTE -> {
                out("""
                    lda  $asmvar
                    ora  #$7f
                    bmi  +
                    lda  #0
+                   sta  $asmvar+1""")
            }
            else -> throw AssemblyError("need byte type")
        }
    }

    internal fun signExtendLongVariable(asmvar: String, valueDt: BaseDataType) {
        // sign extend signed word in a var to a full long in that variable
        when(valueDt) {
            BaseDataType.UBYTE -> {
                if(isTargetCpu(CpuType.CPU65C02)) {
                    out("""
                        stz  $asmvar+1
                        stz  $asmvar+2
                        stz  $asmvar+3""")
                }
                else {
                    out("""
                        lda  #0
                        sta  $asmvar+1
                        sta  $asmvar+2
                        sta  $asmvar+3""")
                }
            }
            BaseDataType.BYTE -> {
                out("""
                    lda  $asmvar
                    ora  #$7f
                    bmi  +
                    lda  #0
+                   sta  $asmvar+1
                    sta  $asmvar+2
                    sta  $asmvar+3""")
            }
            BaseDataType.UWORD -> {
                if(isTargetCpu(CpuType.CPU65C02))
                    out("  stz  $asmvar+2 |  stz  $asmvar+3")
                else
                    out("  lda  #0 |  sta  $asmvar+2 |  sta  $asmvar+3")
            }
            BaseDataType.WORD -> {
                out("""
                    lda  $asmvar+1
                    ora  #$7f
                    bmi  +
                    lda  #0
+                   sta  $asmvar+2
                    sta  $asmvar+3""")
            }
            else -> throw AssemblyError("need byte or word type")
        }
    }

    internal fun isZpVar(variable: PtIdentifier): Boolean = allocator.isZpVar(variable.name)

    internal fun isZpVar(scopedName: String): Boolean = allocator.isZpVar(scopedName)

    internal fun jmp(asmLabel: String, indirect: Boolean=false, indexedX: Boolean=false) {
        if(indirect) {
            // NOTE: `jmp (ptr)` / `jmp (ptr,x)` have the 6502 page-wrap bug
            // on plain 6502: if the pointer's address ends in $FF, the
            // high byte of the target is read from the same page instead
            // of the next. 65C02 is fine. Latent: only misbehaves when the
            // pointer variable (the operand, e.g. a computed-goto target)
            // is placed at a $xxFF address. The new6502 codegen has the
            // same hazard for its JUMPI/CALLI emitters.
            if(indexedX)
                out("  jmp  ($asmLabel,x)")
            else
                out("  jmp  ($asmLabel)")
        } else {
            require(!indexedX) { "indexedX only allowed for indirect jumps" }
            if (isTargetCpu(CpuType.CPU65C02))
                out("  bra  $asmLabel")     // note: 64tass will convert this automatically to a jmp if the relative distance is too large
            else
                out("  jmp  $asmLabel")
        }
    }

    internal fun pointerViaIndexRegisterPossible(pointerOffsetExpr: PtExpression, allowNegativeIndex: Boolean=false): Pair<PtExpression, PtExpression>? {
        if (pointerOffsetExpr !is PtBinaryExpression) return null
        val operator = pointerOffsetExpr.operator
        val left = pointerOffsetExpr.left
        val right = pointerOffsetExpr.right
        if (operator != "+" && (operator != "-" || !allowNegativeIndex))
            return null
        val leftDt = left.type
        val rightDt = right.type
        if((leftDt.isUnsignedWord || leftDt.isPointer) && rightDt.isUnsignedByte)
            return Pair(left, right)
        if(leftDt.isUnsignedByte && (rightDt.isUnsignedWord || rightDt.isPointer))
            return Pair(right, left)
        if((leftDt.isUnsignedWord || leftDt.isPointer) && (rightDt.isUnsignedWord || rightDt.isPointer)) {
            // could be that the index was a constant numeric byte but converted to word, check that
            val constIdx = right as? PtNumber
            if(constIdx!=null && constIdx.number.toInt()>=0 && constIdx.number.toInt()<=255) {
                val num = PtNumber(BaseDataType.UBYTE, constIdx.number, constIdx.position)
                num.parent = right.parent
                return Pair(left, num)
            }
            val constIdxLeft = left as? PtNumber
            if(constIdxLeft!=null && constIdxLeft.number.toInt()>=0 && constIdxLeft.number.toInt()<=255) {
                val num = PtNumber(BaseDataType.UBYTE, constIdxLeft.number, constIdxLeft.position)
                num.parent = left.parent
                return Pair(right, num)
            }
            // could be that the index was typecasted into uword, check that
            val rightTc = right as? PtTypeCast
            if(rightTc!=null && rightTc.value.type.isUnsignedByte)
                return Pair(left, rightTc.value)
            val leftTc = left as? PtTypeCast
            if(leftTc!=null && leftTc.value.type.isUnsignedByte)
                return Pair(right, leftTc.value)
        }
        return null
    }

    internal fun tryOptimizedPointerAccessWithA(addressExpr: PtBinaryExpression, write: Boolean): Boolean {
        // optimize pointer,indexregister if possible

        fun evalBytevalueWillClobberA(expr: PtExpression): Boolean {
            return !expr.type.isByte || when(expr) {
                is PtIdentifier -> false
                is PtNumber -> false
                is PtBool -> false
                is PtMemoryByte -> expr.address !is PtIdentifier && expr.address !is PtNumber
                is PtTypeCast -> evalBytevalueWillClobberA(expr.value)
                else -> true
            }
        }

        if(addressExpr.operator=="+") {
            val ptrAndIndex = pointerViaIndexRegisterPossible(addressExpr) ?: return false
            if(write) {

                // WRITING TO pointer + offset

                val addrOf = ptrAndIndex.first as? PtAddressOf
                val constOffset = (ptrAndIndex.second as? PtNumber)?.number?.toInt()
                if(addrOf!=null && constOffset!=null) {
                    if(addrOf.isFromArrayElement) {
                        val arrayId = addrOf.identifier
                        val arrayDt = arrayId?.type
                        if(arrayDt?.sub == BaseDataType.STRUCT_INSTANCE) {
                            val base = asmSymbolName(arrayId)
                            out("  pha")
                            assignmentAsmGen.computeStructArrayOffsetY(arrayDt, addrOf.arrayIndexExpr!!, constOffset)
                            out("  pla")
                            out("  sta  $base,y")
                            return true
                        }
                        TODO("address-of array element ${addrOf.position}")
                    } else if(addrOf.dereference!=null) {
                        throw AssemblyError("write &dereference, makes no sense at ${addrOf.position}")
                    } else {
                        var symbolName = asmSymbolName(addrOf.identifier!!)
                        if(addrOf.identifier!!.type.isSplitWordArray(options.compTarget)) {
                            symbolName = if(addrOf.isMsbForSplitArray) symbolName+"_msb" else symbolName+"_lsb"
                        }
                        out("  sta  $symbolName+${constOffset}")
                        return true
                    }
                }

                val pointervar = ptrAndIndex.first as? PtIdentifier
                if(pointervar!=null && isZpVar(pointervar)) {
                    val saveA = evalBytevalueWillClobberA(ptrAndIndex.second)
                    if(saveA) out("  pha")
                    assignExpressionToRegister(ptrAndIndex.second, RegisterOrPair.Y)
                    if(saveA) out("  pla")
                    out("  sta  (${asmSymbolName(pointervar)}),y")
                } else {
                    // copy the pointer var to zp first
                    // assignExpressionToVariable always clobbers A, so always save it
                    out("  pha")
                    if(ptrAndIndex.second.isSimple()) {
                        assignExpressionToVariable(ptrAndIndex.first, "P8ZP_SCRATCH_W2", DataType.UWORD)
                        assignExpressionToRegister(ptrAndIndex.second, RegisterOrPair.Y)
                        out("  pla")
                        out("  sta  (P8ZP_SCRATCH_W2),y")
                    } else {
                        pushCpuStack(BaseDataType.UBYTE,  ptrAndIndex.second)
                        assignExpressionToVariable(ptrAndIndex.first, "P8ZP_SCRATCH_W2", DataType.UWORD)
                        restoreRegisterStack(CpuRegister.Y, true)
                        out("  pla")
                        out("  sta  (P8ZP_SCRATCH_W2),y")
                    }
                }
                return true
            }

            // READING FROM pointer + offset

            val addrOf = ptrAndIndex.first as? PtAddressOf
            val constOffset = (ptrAndIndex.second as? PtNumber)?.number?.toInt()
            if(addrOf!=null && constOffset!=null) {
                if(addrOf.isFromArrayElement) {
                    val arrayId = addrOf.identifier
                    val arrayDt = arrayId?.type
                    if(arrayDt?.sub == BaseDataType.STRUCT_INSTANCE) {
                        val base = asmSymbolName(arrayId)
                        assignmentAsmGen.computeStructArrayOffsetY(arrayDt, addrOf.arrayIndexExpr!!, constOffset)
                        out("  lda  $base,y")
                        return true
                    }
                    TODO("address-of array element ${addrOf.position}")
                } else if(addrOf.dereference!=null) {
                    if(pointerGen.readByteByAddressOfDereference(addrOf, constOffset))
                        return true
                } else {
                    var symbolName = asmSymbolName(addrOf.identifier!!)
                    if(addrOf.identifier!!.type.isSplitWordArray(options.compTarget)) {
                        symbolName = if(addrOf.isMsbForSplitArray) symbolName+"_msb" else symbolName+"_lsb"
                    }
                    out("  lda  $symbolName+${constOffset}")
                    return true
                }
            }

            val pointervar = ptrAndIndex.first as? PtIdentifier
            val targetVariable = if(pointervar==null) null else symbolTable.lookup(pointervar.name)!!.astNode
            when(targetVariable) {
                is PtLabel -> {
                    assignExpressionToRegister(ptrAndIndex.second, RegisterOrPair.Y)
                    out("  lda  ${asmSymbolName(pointervar!!)},y")
                    return true
                }
                is IPtVariable, null -> {
                    if(pointervar!=null && isZpVar(pointervar)) {
                        assignExpressionToRegister(ptrAndIndex.second, RegisterOrPair.Y)
                        out("  lda  (${asmSymbolName(pointervar)}),y")
                    } else {
                        // copy the pointer var to zp first
                        if(ptrAndIndex.second.isSimple()) {
                            assignExpressionToVariable(ptrAndIndex.first, "P8ZP_SCRATCH_W2", DataType.UWORD)
                            assignExpressionToRegister(ptrAndIndex.second, RegisterOrPair.Y)
                            out("  lda  (P8ZP_SCRATCH_W2),y")
                        } else {
                            pushCpuStack(BaseDataType.UBYTE, ptrAndIndex.second)
                            assignExpressionToVariable(ptrAndIndex.first, "P8ZP_SCRATCH_W2", DataType.UWORD)
                            restoreRegisterStack(CpuRegister.Y, false)
                            out("  lda  (P8ZP_SCRATCH_W2),y")
                        }
                    }
                    return true
                }
                else -> throw AssemblyError("invalid pointervar $pointervar")
            }
        }

        else if(addressExpr.operator=="-") {
            val ptrAndIndex = pointerViaIndexRegisterPossible(addressExpr, true) ?: return false
            if(write) {

                // WRITING TO pointer - offset

                val addrOf = ptrAndIndex.first as? PtAddressOf
                val constOffset = (ptrAndIndex.second as? PtNumber)?.number?.toInt()
                if(addrOf!=null && constOffset!=null) {
                    if(addrOf.isFromArrayElement) {
                        TODO("address-of array element ${addrOf.position}")
                    } else if(addrOf.dereference!=null) {
                        throw AssemblyError("write &dereference, makes no sense at ${addrOf.position}")
                    } else {
                        var symbolName = asmSymbolName(addrOf.identifier!!)
                        if(addrOf.identifier!!.type.isSplitWordArray(options.compTarget)) {
                            symbolName = if(addrOf.isMsbForSplitArray) symbolName+"_msb" else symbolName+"_lsb"
                        }
                        out("  sta  $symbolName-${constOffset}")
                        return true
                    }
                }

                if(constOffset!=null) {
                    val pointervar = ptrAndIndex.first as? PtIdentifier
                    if(pointervar!=null && isZpVar(pointervar)) {
                        val varname = asmSymbolName(pointervar)
                        out("  ldy  #${256-constOffset}     ; negative offset $constOffset")
                        out("  dec  $varname+1 |  sta  ($varname),y |  inc  $varname+1")        // temporarily make MSB 1 less to be able to use the negative Y offset
                        return true
                    } else {
                        // copy the pointer var to zp first
                        out("  pha")
                        assignExpressionToVariable(ptrAndIndex.first, "P8ZP_SCRATCH_W2", DataType.UWORD)
                        out("  ldy  #${256-constOffset}     ; negative offset $constOffset")
                        out("  dec  P8ZP_SCRATCH_W2+1 |  pla |  sta  (P8ZP_SCRATCH_W2),y")        // temporarily make MSB 1 less to be able to use the negative Y offset
                        return true
                    }
                }
            } else {

                // READING FROM pointer - offset

                val addrOf = ptrAndIndex.first as? PtAddressOf
                val constOffset = (ptrAndIndex.second as? PtNumber)?.number?.toInt()
                if(addrOf!=null && constOffset!=null) {
                    if(addrOf.isFromArrayElement) {
                        TODO("address-of array element ${addrOf.position}")
                    } else if(addrOf.dereference!=null) {
                        TODO("read &dereference ${addrOf.position}")
                    } else {
                        var symbolName = asmSymbolName(addrOf.identifier!!)
                        if(addrOf.identifier!!.type.isSplitWordArray(options.compTarget)) {
                            symbolName = if(addrOf.isMsbForSplitArray) symbolName+"_msb" else symbolName+"_lsb"
                        }
                        out("  lda  $symbolName-${constOffset}")
                        return true
                    }
                }

                if(constOffset!=null) {
                    val pointervar = ptrAndIndex.first as? PtIdentifier
                    if(pointervar!=null && isZpVar(pointervar)) {
                        val varname = asmSymbolName(pointervar)
                        out("  ldy  #${256-constOffset}     ; negative offset $constOffset")
                        out("  dec  $varname+1 |  lda  ($varname),y |  inc  $varname+1")        // temporarily make MSB 1 less to be able to use the negative Y offset
                        return true
                    } else {
                        // copy the pointer var to zp first
                        assignExpressionToVariable(ptrAndIndex.first, "P8ZP_SCRATCH_W2", DataType.UWORD)
                        out("  ldy  #${256-constOffset}     ; negative offset $constOffset")
                        out("  dec  P8ZP_SCRATCH_W2+1 |  lda  (P8ZP_SCRATCH_W2),y")        // temporarily make MSB 1 less to be able to use the negative Y offset
                        return true
                    }
                }
            }
        }

        return false
    }

    internal fun findSubroutineParameter(name: String, asmgen: AsmGen6502Internal): PtSubroutineParameter? {
        val stScope = asmgen.symbolTable.lookup(name) ?: return null
        val node = stScope.astNode
        if(node is PtSubroutineParameter)
            return node
        val params = node!!.definingSub()?.signature?.children
        if(params!=null) {
            for(param in params) {
                param as PtSubroutineParameter
                if(param.scopedName==name)
                    return param
            }
        }
        return null
    }

    internal fun assignByteOperandsToAAndVar(left: PtExpression, right: PtExpression, rightVarName: String) {
        // NOTE: do NOT optimize/alter this further! Will result in invalid code!
        if(left.isSimple()) {
            assignExpressionToVariable(right, rightVarName, DataType.UBYTE)
            assignExpressionToRegister(left, RegisterOrPair.A)
        } else {
            pushCpuStack(BaseDataType.UBYTE, left)
            assignExpressionToVariable(right, rightVarName, DataType.UBYTE)
            out("  pla")
        }
    }

    internal fun assignWordOperandsToAYAndVar(left: PtExpression, right: PtExpression, rightVarname: String) {
        // NOTE: do NOT optimize/alter this further! Will result in invalid code!
        if(left.isSimple()) {
            assignExpressionToVariable(right, rightVarname, DataType.UWORD)
            assignExpressionToRegister(left, RegisterOrPair.AY)
        } else {
            pushCpuStack(BaseDataType.UWORD, left)
            assignExpressionToVariable(right, rightVarname, DataType.UWORD)
            restoreRegisterStack(CpuRegister.Y, false)
            restoreRegisterStack(CpuRegister.A, false)
        }
    }

    internal fun translateDirectMemReadExpressionToRegA(expr: PtMemoryByte) {

        fun assignViaExprEval() {
            assignExpressionToVariable(expr.address, "P8ZP_SCRATCH_W2", DataType.UWORD)
            if (isTargetCpu(CpuType.CPU65C02)) {
                out("  lda  (P8ZP_SCRATCH_W2)")
            } else {
                out("  ldy  #0 |  lda  (P8ZP_SCRATCH_W2),y")
            }
        }

        when(expr.address) {
            is PtNumber -> {
                val address = (expr.address as PtNumber).number.toInt()
                out("  lda  ${address.toHex()}")
            }
            is PtIdentifier -> {
                // the identifier is a pointer variable, so read the value from the address in it
                loadByteFromPointerIntoA(expr.address as PtIdentifier)
            }
            is PtBinaryExpression -> {
                val addrExpr = expr.address as PtBinaryExpression
                if(!tryOptimizedPointerAccessWithA(addrExpr, false)) {
                    assignViaExprEval()
                }
            }
            else -> assignViaExprEval()
        }
    }

    internal fun pushCpuStack(dt: BaseDataType, value: PtExpression) {
        val signed = value.type.isSigned
        if(dt.isByteOrBool) {
            assignExpressionToRegister(value, RegisterOrPair.A, signed)
            out("  pha")
        } else if(dt.isWord) {
            assignExpressionToRegister(value, RegisterOrPair.AY, signed)
            if (isTargetCpu(CpuType.CPU65C02))
                out("  pha |  phy")
            else
                out("  pha |  tya |  pha")
        } else {
            throw AssemblyError("can't push $dt")
        }
    }

    internal fun pushFAC1() {
        out("  jsr  floats.pushFAC1")
    }

    internal fun popFAC1() {
        out("  clc |  jsr  floats.popFAC")
    }

    internal fun popFAC2() {
        out("  sec |  jsr  floats.popFAC")
    }

    internal fun needAsaveForExpr(arg: PtExpression): Boolean =
        arg !is PtNumber && arg !is PtBool && arg !is PtIdentifier && (arg !is PtMemoryByte || !arg.isSimple())

    private val subroutineExtrasCache = mutableMapOf<IPtSubroutine, SubroutineExtraAsmInfo>()

    internal fun subroutineExtra(sub: IPtSubroutine): SubroutineExtraAsmInfo {
        var extra = subroutineExtrasCache[sub]
        return if(extra==null) {
            extra = SubroutineExtraAsmInfo()
            subroutineExtrasCache[sub] = extra
            extra
        }
        else
            extra
    }

    internal fun makeLabel(postfix: String): String {
        generatedLabelSequenceNumber++
        return "$GENERATED_LABEL_PREFIX${generatedLabelSequenceNumber}_$postfix"
    }

    internal fun createTempVarReused(dt: BaseDataType, preferZeropage: Boolean, stmt: PtNode): String {
        val scope = stmt.definingISub()!!
        val asmInfo = subroutineExtra(scope)
        var parent = stmt.parent
        while(parent !is PtProgram) {
            if(parent is PtRepeatLoop || parent is PtForLoop)
                break
            parent = parent.parent
        }
        val isNested = parent is PtRepeatLoop || parent is PtForLoop

        if(!isNested) {
            // we can re-use a counter var from the subroutine if it already has one for that datatype
            val existingVar = asmInfo.extraVars.firstOrNull { it.first==dt && it.second.endsWith("tempv") }
            if(existingVar!=null) {
                if(!preferZeropage || existingVar.third!=null) {
                    // println("reuse temp counter var: $dt ${existingVar.second}  @${stmt.position}")
                    return existingVar.second
                }
            }
        }

        val counterVar = makeLabel("tempv")
        // println("new temp counter var: $dt $counterVar  @${stmt.position}")
        when {
            dt.isIntegerOrBool -> {
                if(preferZeropage) {
                    val result = zeropage.allocate(counterVar, DataType.forDt(dt), null, stmt.position, errors)
                    val address = result.fold(
                        success = { it.address },
                        failure = { null }
                    )
                    asmInfo.extraVars.add(Triple(dt, counterVar, address))  // null: allocate normally
                } else {
                    asmInfo.extraVars.add(Triple(dt, counterVar, null))  // allocate normally
                }
                return counterVar
            }
            dt == BaseDataType.FLOAT -> {
                asmInfo.extraVars.add(Triple(dt, counterVar, null)) // allocate normally, floats never on zeropage
                return counterVar
            }
            else -> throw AssemblyError("invalid dt")
        }
    }

    internal fun assignConstFloatToPointerAY(number: PtNumber) {
        val floatConst = allocator.getFloatAsmConst(number.number)
        out("""
            pha
            lda  #<$floatConst
            sta  P8ZP_SCRATCH_W1
            lda  #>$floatConst
            sta  P8ZP_SCRATCH_W1+1
            pla
            jsr  floats.copy_float""")
    }

    internal fun assignIfExpression(target: AsmAssignTarget, value: PtIfExpression) {
        ifExpressionAsmgen.assignIfExpression(target, value)
    }

    internal fun assignBranchCondExpression(target: AsmAssignTarget, value: PtBranchCondExpression) {
        ifExpressionAsmgen.assignBranchCondExpression(target, value)
    }

    internal fun cmpAwithByteValue(value: PtExpression, useSbc: Boolean) {
        val compare = if(useSbc) "sec |  sbc" else "cmp"
        fun cmpViaScratch() {
            if(assignmentAsmGen.directIntoY(value)) {
                assignExpressionToRegister(value, RegisterOrPair.Y)
                out("  sty  P8ZP_SCRATCH_REG")
            } else {
                out("  pha")
                assignExpressionToVariable(value, "P8ZP_SCRATCH_REG", value.type)
                out("  pla")
            }
            out("  $compare  P8ZP_SCRATCH_REG")
        }

        when(val e = unwrapCasts(value)) {
            is PtArrayIndexer -> {
                val constIndex = e.index.asConstInteger()
                if(constIndex!=null) {
                    val offset = program.memsizer.memorySize(e.type, constIndex)
                    if(offset<256) {
                        if(e.variable==null)
                            TODO("support for ptr indexing ${e.position}")
                        return out("  ldy  #$offset |  $compare  ${asmVariableName(e.variable!!)},y")
                    }
                }
                cmpViaScratch()
            }
            is PtMemoryByte -> {
                val constAddr = e.address.asConstInteger()
                if(constAddr!=null) {
                    out("  $compare  ${constAddr.toHex()}")
                } else {
                    cmpViaScratch()
                }
            }
            is PtIdentifier -> {
                out("  $compare  ${asmVariableName(e)}")
            }
            is PtNumber -> {
                if(e.number!=0.0)
                    out("  $compare  #${e.number.toInt()}")
            }
            else -> {
                cmpViaScratch()
            }
        }
    }

    internal fun immediateAndInplace(name: String, value: Int) {
        if(isTargetCpu(CpuType.CPU65C02)) {
            out(" lda  #${value xor 255} |  trb  $name")     // reset bit
        } else  {
            out(" lda  $name |  and  #$value |  sta  $name")
        }
    }

    internal fun immediateOrInplace(name: String, value: Int) {
        if(isTargetCpu(CpuType.CPU65C02)) {
            out(" lda  #$value |  tsb  $name")       // set bit
        } else  {
            out(" lda  $name |  ora  #$value |  sta  $name")
        }
    }

    internal fun assignConditionValueToRegisterAndTest(condition: PtExpression) {
        assignExpressionToRegister(condition, RegisterOrPair.A)
        when(condition) {
            is PtNumber,
            is PtBool,
            is PtIdentifier,
            is PtIrRegister,
            is PtArrayIndexer,
            is PtPrefix,
            is PtIfExpression,
            is PtBinaryExpression -> { /* no cmp necessary the lda has been done just prior */ }
            is PtTypeCast -> {
                if(!condition.value.type.isByte && !condition.value.type.isWord)
                    out("  cmp  #0")
            }
            else -> out("  cmp  #0")
        }
    }

    internal fun translateFloatsEqualsConditionIntoA(left: PtExpression, right: PtExpression) {
        fun equalf(leftName: String, rightName: String) {
            out("""
                    lda  #<$leftName
                    ldy  #>$leftName
                    sta  P8ZP_SCRATCH_W1
                    sty  P8ZP_SCRATCH_W1+1
                    lda  #<$rightName
                    ldy  #>$rightName
                    jsr  floats.vars_equal_f""")
        }
        fun equalf(expr: PtExpression, rightName: String) {
            assignExpressionToRegister(expr, RegisterOrPair.FAC1, true)
            out("""
                    lda  #<$rightName
                    ldy  #>$rightName
                    jsr  floats.var_fac1_equal_f""")
        }
        if(left is PtIdentifier) {
            when (right) {
                is PtIdentifier -> equalf(asmVariableName(left), asmVariableName(right))
                is PtNumber -> equalf(asmVariableName(left), allocator.getFloatAsmConst(right.number))
                else -> {
                    assignExpressionToVariable(right, subroutineFloatEvalResultVar1, DataType.FLOAT)
                    equalf(asmVariableName(left), subroutineFloatEvalResultVar1)
                    subroutineExtra(left.definingISub()!!).usedFloatEvalResultVar1 = true
                }
            }
        } else {
            when (right) {
                is PtIdentifier -> equalf(left, asmVariableName(right))
                is PtNumber -> equalf(left, allocator.getFloatAsmConst(right.number))
                else -> {
                    assignExpressionToVariable(right, subroutineFloatEvalResultVar1, DataType.FLOAT)
                    equalf(left, subroutineFloatEvalResultVar1)
                    subroutineExtra(left.definingISub()!!).usedFloatEvalResultVar1 = true
                }
            }
        }
    }

    internal fun translateFloatsLessConditionIntoA(left: PtExpression, right: PtExpression, lessOrEquals: Boolean) {
        fun lessf(leftName: String, rightName: String) {
            out("""
                lda  #<$rightName
                ldy  #>$rightName
                sta  P8ZP_SCRATCH_W2
                sty  P8ZP_SCRATCH_W2+1
                lda  #<$leftName
                ldy  #>$leftName""")
            if(lessOrEquals)
                out("  jsr  floats.vars_lesseq_f")
            else
                out("  jsr  floats.vars_less_f")
        }
        fun lessf(expr: PtExpression, rightName: String) {
            assignExpressionToRegister(expr, RegisterOrPair.FAC1, true)
            out("  lda  #<$rightName |  ldy  #>$rightName")
            if(lessOrEquals)
                out("  jsr  floats.var_fac1_lesseq_f")
            else
                out("  jsr  floats.var_fac1_less_f")
        }
        if(left is PtIdentifier) {
            when (right) {
                is PtIdentifier -> lessf(asmVariableName(left), asmVariableName(right))
                is PtNumber -> lessf(asmVariableName(left), allocator.getFloatAsmConst(right.number))
                else -> {
                    assignExpressionToVariable(right, subroutineFloatEvalResultVar1, DataType.FLOAT)
                    lessf(asmVariableName(left), subroutineFloatEvalResultVar1)
                    subroutineExtra(left.definingISub()!!).usedFloatEvalResultVar1 = true
                }
            }
        } else {
            when (right) {
                is PtIdentifier -> lessf(left, asmVariableName(right))
                is PtNumber -> lessf(left, allocator.getFloatAsmConst(right.number))
                else -> {
                    assignExpressionToVariable(right, subroutineFloatEvalResultVar1, DataType.FLOAT)
                    lessf(left, subroutineFloatEvalResultVar1)
                    subroutineExtra(left.definingISub()!!).usedFloatEvalResultVar1 = true
                }
            }
        }
    }

    internal fun checkIfConditionCanUseBIT(condition: PtBinaryExpression): Triple<Boolean, String, Int>? {
        if(condition.operator == "==" || condition.operator == "!=") {
            if (condition.right.asConstInteger() == 0) {
                var and = condition.left as? PtBinaryExpression
                if (and == null && condition.left is PtTypeCast) {
                    and = (condition.left as PtTypeCast).value as? PtBinaryExpression
                }
                if (and != null && and.operator == "&" && and.type.isUnsignedByte) {
                    val bitmask = and.right.asConstInteger()
                    if(bitmask==128 || bitmask==64) {
                        // handle msb(x) or lsb(x) calls
                        val leftExpr = and.left
                        if (leftExpr is PtFunctionCall) {
                            if (leftExpr.name == "msb" || leftExpr.name == "lsb") {
                                val arg = leftExpr.args.singleOrNull()
                                if (arg is PtIdentifier && arg.type.isWord) {
                                    val offset = if (leftExpr.name == "msb") 1 else 0
                                    val variableName = "${asmVariableName(arg)}+$offset"
                                    return Triple(condition.operator == "!=", variableName, bitmask)
                                }
                            }
                        }

                        val variable = and.left as? PtIdentifier
                        if (variable != null && variable.type.isByte) {
                            return Triple(condition.operator=="!=", asmVariableName(variable), bitmask)
                        }
                        val typecast = and.left as? PtTypeCast
                        if (typecast != null && typecast.type.isUnsignedByte) {
                            val castedVariable = typecast.value as? PtIdentifier
                            if(castedVariable!=null && castedVariable.type.isByte)
                                return Triple(condition.operator=="!=", asmVariableName(castedVariable), bitmask)
                        }
                    }
                }
            }
        }
        return null
    }

    internal fun loadIndirectByte(zpPtrVar: String, offset: UByte) {
        // loads byte pointed to by the ptrvar into A
        if (offset > 0u) {
            out("  ldy  #$offset |  lda  ($zpPtrVar),y")
        } else {
            if(isTargetCpu(CpuType.CPU65C02))
                out("  lda  ($zpPtrVar)")
            else
                out("  ldy  #0 |  lda  ($zpPtrVar),y")
        }
    }

    internal fun loadIndirectFloat(zpPtrVar: String, offset: UByte) {
        // loads float pointed to by the ptrvar into FAC1
        if (offset > 0u) {
            out("""
                lda  $zpPtrVar
                ldy  $zpPtrVar+1
                clc
                adc  #$offset
                bcc  +
                iny
+               jsr  floats.MOVFM""")
            return
        }

        out("""
            lda  $zpPtrVar
            ldy  $zpPtrVar+1
            jsr  floats.MOVFM""")
    }

    internal fun loadIndirectWordAY(zpPtrVar: String, offset: UByte) {
        // loads word pointed to by the ptr var into AY
        if (offset > 0u) {
            out("""
                    ldy  #$offset
                    lda  ($zpPtrVar),y
                    tax
                    iny
                    lda  ($zpPtrVar),y
                    tay
                    txa""")
        } else {
            if(isTargetCpu(CpuType.CPU65C02))
                out("""
                    ldy  #1
                    lda  ($zpPtrVar),y
                    tay
                    lda  ($zpPtrVar)""")
            else
                out("""
                    ldy  #0
                    lda  ($zpPtrVar),y
                    tax
                    iny
                    lda  ($zpPtrVar),y
                    tay
                    txa""")
        }
    }

    internal fun loadIndirectWordAX(zpPtrVar: String, offset: UByte) {
        // loads word pointed to by the ptr var into AX
        if (offset > 0u) {
            out("""
                    ldy  #$offset+1
                    lda  ($zpPtrVar),y
                    tax
                    dey
                    lda  ($zpPtrVar),y""")
        } else {
            if(isTargetCpu(CpuType.CPU65C02))
                out("""
                    ldy  #1
                    lda  ($zpPtrVar),y
                    tax
                    lda  ($zpPtrVar)""")
            else
                out("""
                    ldy  #1
                    lda  ($zpPtrVar),y
                    tax
                    dey
                    lda  ($zpPtrVar),y""")
        }
    }

    internal fun loadIndirectWordIntoRegisters(zpPtrVar: String, offset: UByte, register: RegisterOrPair) {
        when(register) {
            RegisterOrPair.AY -> loadIndirectWordAY(zpPtrVar, offset)
            RegisterOrPair.AX -> loadIndirectWordAX(zpPtrVar, offset)
            RegisterOrPair.XY -> TODO("load into XY")
            in Cx16VirtualRegisters -> {
                loadIndirectWordAY(zpPtrVar, offset)
                val regname = register.asScopedNameVirtualReg(null).joinToString(".")
                out(" sta  $regname |  sty  $regname+1")
            }
            else -> throw AssemblyError("invalid register for indirect load word $register")
        }
    }

    internal fun loadIndirectLongIntoCombinedLongRegister(zpPtrVar: String, offset: UByte, targetRegPair: RegisterOrPair) {
        val regstart = targetRegPair.startregname()
        out("""
            ldy  #$offset
            lda  ($zpPtrVar),y
            sta  cx16.$regstart
            iny
            lda  ($zpPtrVar),y
            sta  cx16.$regstart+1
            iny
            lda  ($zpPtrVar),y
            sta  cx16.$regstart+2
            iny
            lda  ($zpPtrVar),y
            sta  cx16.$regstart+3""")
    }

    internal fun storeIndirectByte(byte: Int, zpPtrVar: String, offset: UByte) {
        if (offset > 0u) {
            out("  lda  #$byte |  ldy  #$offset |  sta  ($zpPtrVar),y")
        } else {
            if(isTargetCpu(CpuType.CPU65C02)) {
                out("  lda  #$byte |  sta  ($zpPtrVar)")
            } else {
                if (byte == 0)
                    out("  lda  #0 |  tay |  sta  ($zpPtrVar),y")
                else
                    out("  lda  #$byte |  ldy  #0 |  sta  ($zpPtrVar),y")
            }
        }
    }

    internal fun storeIndirectByteVar(varname: String, zpPtrVar: String, offset: UByte) {
        if (offset > 0u) {
            out("  lda  $varname |  ldy  #$offset |  sta  ($zpPtrVar),y")
        } else {
            if(isTargetCpu(CpuType.CPU65C02))
                out("  lda  $varname |  sta  ($zpPtrVar)")
            else
                out("  lda  $varname |  ldy  #0 |  sta  ($zpPtrVar),y")
        }
    }

    internal fun storeIndirectWord(word: Int, zpPtrVar: String, offset: UByte) {
        if (offset > 0u) {
            out("""
                lda  #<$word
                ldy  #$offset
                sta  ($zpPtrVar),y
                lda  #>$word
                iny
                sta  ($zpPtrVar),y""")
        } else {
            if(word==0) {
                out("""
                    lda  #0
                    tay
                    sta  ($zpPtrVar),y
                    iny
                    sta  ($zpPtrVar),y""")
            } else {
                out("""
                    lda  #<$word
                    ldy  #0
                    sta  ($zpPtrVar),y
                    lda  #>$word
                    iny
                    sta  ($zpPtrVar),y""")
            }
        }
    }

    internal fun storeIndirectByteReg(
        register: CpuRegister,
        zpPtrVar: String,
        offset: UByte,
        signed: Boolean,
        extendWord: Boolean
    ) {
        if(extendWord) {
            when(register) {
                CpuRegister.A -> {}
                CpuRegister.X -> out("  txa")
                CpuRegister.Y -> out("  tya")
                else -> throw AssemblyError("register not available on this target")
            }
            signExtendAXlsb(if(signed) BaseDataType.BYTE else BaseDataType.UBYTE)
            out("""
                ldy  #$offset
                sta  ($zpPtrVar),y
                iny
                txa
                sta  ($zpPtrVar),y""")
            return
        }

        if(offset > 0u) {
            when(register) {
                CpuRegister.A -> out("  ldy  #$offset |  sta  ($zpPtrVar),y")
                CpuRegister.X -> out("  txa |  ldy  #$offset |  sta  ($zpPtrVar),y")
                CpuRegister.Y -> out("  tya |  ldy  #$offset |  sta  ($zpPtrVar),y")
                else -> throw AssemblyError("register not available on this target")
            }
            return
        }

        when(register) {
            CpuRegister.A -> {
                if(isTargetCpu(CpuType.CPU65C02)) out("  sta  ($zpPtrVar)") else out("  ldy  #0 |  sta  ($zpPtrVar),y")
            }
            CpuRegister.X -> {
                out("  txa")
                if(isTargetCpu(CpuType.CPU65C02)) out("  sta  ($zpPtrVar)") else out("  ldy  #0 |  sta  ($zpPtrVar),y")
            }
            CpuRegister.Y -> {
                out("  tya")
                if(isTargetCpu(CpuType.CPU65C02)) out("  sta  ($zpPtrVar)") else out("  ldy  #0 |  sta  ($zpPtrVar),y")
            }
            else -> throw AssemblyError("register not available on this target")
        }
    }

    internal fun storeIndirectWordReg(regs: RegisterOrPair, zpPtrVar: String, offset: UByte) {
        if (offset > 0u) {
            when(regs) {
                RegisterOrPair.AX -> {
                    out("""
                        ldy  #$offset
                        sta  ($zpPtrVar),y
                        txa
                        iny
                        sta  ($zpPtrVar),y""")
                }

                RegisterOrPair.AY -> {
                    out("""
                        sty  P8ZP_SCRATCH_REG
                        ldy  #$offset
                        sta  ($zpPtrVar),y
                        lda  P8ZP_SCRATCH_REG
                        iny
                        sta  ($zpPtrVar),y""")
                }

                RegisterOrPair.XY -> {
                    out("""
                        sty  P8ZP_SCRATCH_REG
                        txa
                        ldy  #$offset
                        sta  ($zpPtrVar),y
                        lda  P8ZP_SCRATCH_REG
                        iny
                        sta  ($zpPtrVar),y""")
                }

                in Cx16VirtualRegisters -> {
                    val regname = regs.asScopedNameVirtualReg(DataType.UWORD).joinToString(".")
                    out("""
                        lda  $regname
                        ldy  #$offset
                        sta  ($zpPtrVar),y
                        lda  $regname+1
                        iny
                        sta  ($zpPtrVar),y""")
                }

                else -> throw AssemblyError("wrong word reg")
            }
        } else {
            when(regs) {
                RegisterOrPair.AX -> {
                    if(isTargetCpu(CpuType.CPU65C02))
                        out("""
                            sta  ($zpPtrVar)
                            txa
                            ldy  #1
                            sta  ($zpPtrVar),y""")
                    else
                        out("""
                            ldy  #0
                            sta  ($zpPtrVar),y
                            txa
                            iny
                            sta  ($zpPtrVar),y""")
                }

                RegisterOrPair.AY -> {
                    if(isTargetCpu(CpuType.CPU65C02))
                        out("""
                            sta  ($zpPtrVar)
                            tya
                            ldy  #1
                            sta  ($zpPtrVar),y""")
                    else
                        out("""
                            sty  P8ZP_SCRATCH_REG
                            ldy  #0
                            sta  ($zpPtrVar),y
                            lda  P8ZP_SCRATCH_REG
                            iny
                            sta  ($zpPtrVar),y""")
                }

                RegisterOrPair.XY -> {
                    if(isTargetCpu(CpuType.CPU65C02))
                        out("""
                            txa
                            sta  ($zpPtrVar)
                            tya
                            ldy  #1
                            sta  ($zpPtrVar),y""")
                    else
                        out("""
                            sty  P8ZP_SCRATCH_REG
                            txa
                            ldy  #0
                            sta  ($zpPtrVar),y
                            lda  P8ZP_SCRATCH_REG
                            iny
                            sta  ($zpPtrVar),y""")
                }

                in Cx16VirtualRegisters -> {
                    val regname = regs.asScopedNameVirtualReg(DataType.UWORD).joinToString(".")
                    out("""
                        lda  $regname
                        ldy  #0
                        sta  ($zpPtrVar),y
                        lda  $regname+1
                        iny
                        sta  ($zpPtrVar),y""")
                }

                else -> throw AssemblyError("wrong word reg")
            }
        }
    }

    internal fun storeIndirectWordVar(varname: String, sourceDt: DataType, zpPtrVar: String, offset: UByte) {
        if(sourceDt.isByteOrBool) TODO("implement byte/bool to word pointer assignment")
        if (offset > 0u) {
            out("""
                lda  $varname
                ldy  #$offset
                sta  ($zpPtrVar),y
                lda  $varname+1
                iny
                sta  ($zpPtrVar),y""")
        } else {
            if(isTargetCpu(CpuType.CPU65C02))
                out("""
                    lda  $varname
                    sta  ($zpPtrVar)
                    lda  $varname+1
                    ldy  #1
                    sta  ($zpPtrVar),y""")
            else
                out("""
                    lda  $varname
                    ldy  #0
                    sta  ($zpPtrVar),y
                    lda  $varname+1
                    iny
                    sta  ($zpPtrVar),y""")
        }
    }

    internal fun storeIndirectFloat(float: Double, zpPtrVar: String, offset: UByte) {
        val floatConst = allocator.getFloatAsmConst(float)
        if (offset > 0u) {
            out("""
                lda  #<$floatConst
                ldy  #>$floatConst
                sta  P8ZP_SCRATCH_W2
                sty  P8ZP_SCRATCH_W2+1
                lda  $zpPtrVar
                ldy  $zpPtrVar+1
                clc
                adc  #$offset
                bcc  +
                iny
+               jsr  floats.copy_float2""")
            return
        }

        out("""
            lda  #<$floatConst
            ldy  #>$floatConst
            sta  P8ZP_SCRATCH_W2
            sty  P8ZP_SCRATCH_W2+1
            lda  $zpPtrVar
            ldy  $zpPtrVar+1
            jsr  floats.copy_float2""")
    }

    internal fun storeIndirectFloatVar(varname: String, zpPtrVar: String, offset: UByte) {
        if (offset > 0u) {
            out("""
                lda  #<$varname
                ldy  #>$varname+1
                sta  P8ZP_SCRATCH_W1
                sty  P8ZP_SCRATCH_W1+1
                lda  $zpPtrVar
                ldy  $zpPtrVar+1
                clc
                adc  #$offset
                bcc  +
                iny
+               jsr  floats.copy_float""")
            return
        }

        out("""
            lda  #<$varname
            ldy  #>$varname+1
            sta  P8ZP_SCRATCH_W1
            sty  P8ZP_SCRATCH_W1+1
            lda  $zpPtrVar
            ldy  $zpPtrVar+1
            jsr  floats.copy_float""")
    }

    internal fun storeIndirectFloatFP1(zpPtrVar: String, offset: UByte) {
        val floattempvar = AsmAssignTarget(TargetStorageKind.VARIABLE, this, DataType.FLOAT, null, Position.DUMMY, variableAsmName = "floats.floats_temp_var")
        assignRegister(RegisterOrPair.FAC1, floattempvar)
        if(offset>0u) {
            out("""
                lda  #<floats.floats_temp_var
                ldy  #>floats.floats_temp_var
                sta  P8ZP_SCRATCH_W1
                sty  P8ZP_SCRATCH_W1+1
                lda  $zpPtrVar
                ldy  $zpPtrVar+1
                clc
                adc  #$offset
                bcc  +
                iny
+               jsr  floats.copy_float""")
            return
        }
        
        out("""
            lda  #<floats.floats_temp_var
            ldy  #>floats.floats_temp_var
            sta  P8ZP_SCRATCH_W1
            sty  P8ZP_SCRATCH_W1+1
            lda  $zpPtrVar
            ldy  $zpPtrVar+1
            jsr  floats.copy_float""")                        
    }

    internal fun romableError(problem: String, pos: Position, assemblerShouldFail: Boolean = true) {
        if(options.romable) {
            // until the code generation can provide an alternative, we have to report about code generated that is incompatible with ROMable code mode...
            errors.warn("problem for ROMable code: $problem", pos)
            if(assemblerShouldFail) {
                out("  .error \"ROMable code selected but incompatible code was generated: $problem  $pos\"")
            }
        }
    }

    internal fun pushLongRegisters(startreg: RegisterOrPair, numberOfLongs: Int) {
        // may clobber P8ZP_SCRATCH_B1, X, Y.
        if(numberOfLongs==0) return

        val startregName = startreg.startregname()
        if(numberOfLongs==1) {
            out("""
                tax
                lda  cx16.$startregName
                pha
                lda  cx16.$startregName+1
                pha
                lda  cx16.$startregName+2
                pha
                lda  cx16.$startregName+3
                pha
                txa""")
            return
        }
        val numbytes = numberOfLongs * options.compTarget.memorySize(BaseDataType.LONG)
        out("""
            tax
            sty  P8ZP_SCRATCH_B1
            ldy  #0
-           lda  cx16.$startregName,y
            pha
            iny
            cpy  #$numbytes
            bne  -
            ldy  P8ZP_SCRATCH_B1
            txa""")
    }

    internal fun popLongRegisters(startreg: RegisterOrPair, numberOfLongs: Int) {
        if(numberOfLongs==0) return

        val startregName = startreg.startregname()
        if(numberOfLongs==1) {
            out("""
                tax
                pla
                sta  cx16.$startregName+3
                pla
                sta  cx16.$startregName+2
                pla
                sta  cx16.$startregName+1
                pla
                sta  cx16.$startregName
                txa""")
            return
        }
        val numbytes = numberOfLongs * options.compTarget.memorySize(BaseDataType.LONG)
        out("""
            tax
            sty  P8ZP_SCRATCH_B1
            ldy  #$numbytes-1
-           pla
            sta  cx16.$startregName,y
            dey
            bpl  -
            ldy  P8ZP_SCRATCH_B1
            txa""")
    }

}

/**
 * Contains various attributes that influence the assembly code generator.
 * Conceptually it should be part of any INameScope.
 * But because the resulting code only creates "real" scopes on a subroutine level,
 * it's more consistent to only define these attributes on a Subroutine node.
 */
internal class SubroutineExtraAsmInfo {
    var usedFloatEvalResultVar1 = false
    var usedFloatEvalResultVar2 = false

    typealias ExtraVar = Triple<BaseDataType, String, UInt?>

    val extraVars = mutableListOf<ExtraVar>()
}


internal fun Int.toLongHex(): String = this.toUInt().toString(16).padStart(8, '0')
internal fun Long.toLongHex(): String = this.toUInt().toString(16).padStart(8, '0')
internal fun Double.toLongHex(): String = this.toLong().toLongHex()
