package prog8.vm

import prog8.code.SymbolNames
import prog8.code.core.*
import prog8.intermediate.*

private sealed interface InitializerValue {
    data class Numeric(val value: Double) : InitializerValue
    data class Bool(val value: Boolean) : InitializerValue
}

private const val StMemorySlabBlockName = "prog8_slabs"

class VmProgramLoader {
    private val placeholders = mutableMapOf<Pair<IRCodeChunk, Int>, String>()      // program chunk+index to symbolname
    private val subroutines = mutableMapOf<String, IRSubroutine>()                 // label to subroutine node
    private val artificialLabelAddresses = mutableMapOf<String, UInt>()

    fun load(irProgram: IRProgram, memory: Memory): Pair<List<IRCodeChunk>, Map<String, UInt>> {
        irProgram.validate()
        rejectFrameBasedIr(irProgram)
        irProgram.st.stripAllPrefixes()
        placeholders.clear()
        subroutines.clear()
        artificialLabelAddresses.clear()
        val allocations = VmVariableAllocator(irProgram.st, irProgram.encoding, irProgram.options.compTarget)
        val variableAddresses = allocations.allocations.toMutableMap()
        val programChunks = mutableListOf<IRCodeChunk>()

        assignArtificialLabelAddresses(irProgram)
        varsToMemory(irProgram, allocations, artificialLabelAddresses + variableAddresses, memory)

        // Resolve constants with memory() slab references to their actual addresses
        irProgram.st.allConstants().forEach { constant ->
            if(constant.memorySlabName != null) {
                // The slab is stored with the full name "prog8_slabs.memory_xxx"
                val fullSlabName = "$StMemorySlabBlockName.${constant.memorySlabName}"
                val slabAddress = allocations.allocations[fullSlabName]
                    ?: throw IRParseException("memory slab '$fullSlabName' not found for constant ${constant.name}")
                variableAddresses[constant.name] = slabAddress
            } else if(constant.value != null) {
                variableAddresses[constant.name] = constant.value!!.toUInt()
            }
        }

        var nextLoopReg = 50000
        // --- expand IRLoopChunks in place into linear IRCodeChunk sequences for VM ---
        fun expandLoopsInList(chunks: MutableList<IRCodeChunkBase>) {
            var idx = 0
            while(idx < chunks.size) {
                val chunk = chunks[idx]
                if(chunk is IRLoopChunk) {
                    val used = chunk.usedRegisters()
                    val usedNums = (used.intRegsRead.keys + used.intRegsWritten.keys).map { it.value }.toSet()
                    var loopReg = nextLoopReg
                    while(loopReg in usedNums || loopReg in 99000..99300) loopReg++
                    nextLoopReg = loopReg + 1
                    val initVal = if(chunk.trip==65536) 0 else chunk.trip
                    val header = IRCodeChunk(null, null)
                    header += IRInstructions.load(IRDataType.WORD, loopReg, initVal)
                    // recursively expand nested loops inside body first
                    expandLoopsInList(chunk.body)
                    val loopStart = IRCodeChunk(chunk.label, null)
                    val tail = IRCodeChunk(null, null)
                    tail += IRInstructions.unary(Opcode.DEC, IRDataType.WORD, loopReg)
                    tail += IRInstructions.compareImmediate(IRDataType.WORD, loopReg, 0)
                    tail += IRInstructions.branch(Opcode.BSTNE, codeLabel(chunk.label!!))
                    // replace loop chunk with header + loopStart + body + tail
                    chunks.removeAt(idx)
                    val replacement = mutableListOf<IRCodeChunkBase>()
                    replacement += header
                    replacement += loopStart
                    replacement.addAll(chunk.body)
                    replacement += tail
                    replacement.reversed().forEach { chunks.add(idx, it) }
                    idx += 2 + chunk.body.size + 1 // header + loopStart + body + tail
                } else {
                    idx++
                }
            }
        }
        // expand loops at block level and inside subroutines
        irProgram.blocks.forEach { block ->
            // expand loops that are direct children of block (rare)
            val blockLoops = block.children.filterIsInstance<IRLoopChunk>()
            if(blockLoops.isNotEmpty()) {
                // use helper via temporary mutable list view
                val mutable = block.children
                // collect indices
                var i=0
                while(i<mutable.size) {
                    val el = mutable[i]
                    if(el is IRLoopChunk) {
                        expandLoopsInList(el.body)
                        val used = el.usedRegisters()
                        val usedNums = (used.intRegsRead.keys + used.intRegsWritten.keys).map { it.value }.toSet()
                        var loopReg=nextLoopReg
                        while(loopReg in usedNums || loopReg in 99000..99300) loopReg++
                        nextLoopReg = loopReg + 1
                        val initVal = if(el.trip==65536) 0 else el.trip
                        val header = IRCodeChunk(null, null)
                        header += IRInstructions.load(IRDataType.WORD, loopReg, initVal)
                        val loopStart = IRCodeChunk(el.label, null)
                        val tail = IRCodeChunk(null, null)
                        tail += IRInstructions.unary(Opcode.DEC, IRDataType.WORD, loopReg)
                        tail += IRInstructions.compareImmediate(IRDataType.WORD, loopReg, 0)
                        tail += IRInstructions.branch(Opcode.BSTNE, codeLabel(el.label!!))
                        mutable.removeAt(i)
                        mutable.add(i, tail)
                        el.body.reversed().forEach { mutable.add(i, it) }
                        mutable.add(i, loopStart)
                        mutable.add(i, header)
                        i += 2 + el.body.size + 1 // header + loopStart + body + tail
                    } else i++
                }
            }
            block.children.filterIsInstance<IRSubroutine>().forEach { sub ->
                expandLoopsInList(sub.chunks)
            }
        }
        // relink after expanding loops so next pointers are correct
        irProgram.linkChunks()
        irProgram.validate()

        if(irProgram.globalInits.isNotEmpty())
            programChunks += irProgram.globalInits

        // make sure that if there is a "main.start" entrypoint, we jump to it
        // Note that the VM only ever executes IR code written for the 'virtual' target - and that has no symbol name prefixing applied.
        irProgram.blocks.firstOrNull()?.let {
            if(it.children.any { sub -> sub is IRSubroutine && SymbolNames.stripPrefixes(sub.label)=="main.start" }) {
                val previous = programChunks.lastOrNull()
                val chunk = IRCodeChunk(null, previous)
                placeholders[Pair(chunk, 0)] = "main.start"
                chunk += IRInstructions.jump(codeLabel("main.start"))
                // note: the "main.start" label doesn't need stripping since it's not prefixed
                previous?.let { p -> p.next = chunk }
                programChunks += chunk
            }
        }

        // helper to expand IRLoopChunk into dec/bne sequence for VM execution (fallback for any remaining loops during flat list building)
        fun expandLoop(loop: IRLoopChunk, out: MutableList<IRCodeChunk>) {
            // allocate a fresh WORD register not used by the body
            val used = loop.usedRegisters()
            val usedNums = (used.intRegsRead.keys + used.intRegsWritten.keys).map { it.value }.toSet()
            var loopReg = nextLoopReg
            while(loopReg in usedNums || loopReg in 99000..99300) loopReg++
            nextLoopReg = loopReg + 1
            // handle trip up to 65536: WORD register, 65536 wraps to 0
            val initVal = if(loop.trip==65536) 0 else loop.trip
            val header = IRCodeChunk(null, null)
            header += IRInstructions.load(IRDataType.WORD, loopReg, initVal)
            out += header
            val loopStart = IRCodeChunk(loop.label, null)
            out += loopStart
            // expand body (recursively handle nested loops)
            fun addBodyChunk(chunk: IRCodeChunkBase) {
                when(chunk) {
                    is IRLoopChunk -> expandLoop(chunk, out)
                    is IRCodeChunk -> out += chunk
                    is IRInlineAsmChunk -> {
                        val asmText = chunk.assembly.trim()
                        when (asmText) {
                            "clc" -> out.lastOrNull()?.instructions?.add(IRInstructions.simple(Opcode.CLC))
                            "sec" -> out.lastOrNull()?.instructions?.add(IRInstructions.simple(Opcode.SEC))
                            else -> throw IRParseException("the virtual machine cannot execute native assembly code in a loop; use %ir instead of %asm for code that must run on the virtual target")
                        }
                    }
                    is IRInlineBinaryChunk -> throw IRParseException("inline binary data not yet supported in the VM")
                }
            }
            loop.body.forEach { addBodyChunk(it) }
            val tail = IRCodeChunk(null, null)
            tail += IRInstructions.unary(Opcode.DEC, IRDataType.WORD, loopReg)
            tail += IRInstructions.compareImmediate(IRDataType.WORD, loopReg, 0)
            tail += IRInstructions.branch(Opcode.BSTNE, codeLabel(loop.label!!))
            out += tail
        }

        // load rest of the program into the list
        val chunkReplacements = mutableListOf<Pair<IRCodeChunkBase, IRCodeChunk>>()
        irProgram.blocks.forEach { block ->
            if(block.options.address!=null)
                throw IRParseException("blocks cannot have a load address for vm: ${block.label}")

            block.children.forEach { child ->
                when(child) {
                    is IRAsmSubroutine -> throw IRParseException("vm does not support asmsubs (use normal sub): ${child.label}")
                    is IRCodeChunk -> programChunks += child
                    is IRLoopChunk -> expandLoop(child, programChunks)
                    is IRInlineAsmChunk -> {
                        val asmText = child.assembly.trim()
                        when (asmText) {
                            "clc" -> programChunks.lastOrNull()?.instructions?.add(IRInstructions.simple(Opcode.CLC))
                            "sec" -> programChunks.lastOrNull()?.instructions?.add(IRInstructions.simple(Opcode.SEC))
                            else -> throw IRParseException("the virtual machine cannot execute native assembly code; use %ir instead of %asm for code that must run on the virtual target")
                        }
                    }
                    is IRInlineBinaryChunk -> throw IRParseException("inline binary data not yet supported in the VM")
                    is IRSubroutine -> {
                        subroutines[SymbolNames.stripPrefixes(child.label)] = child
                        child.chunks.forEach { subChunk ->
                            when (subChunk) {
                                is IRInlineAsmChunk -> {
                                    val asmText = subChunk.assembly.trim()
                                    when (asmText) {
                                        "clc" -> programChunks.lastOrNull()?.instructions?.add(IRInstructions.simple(Opcode.CLC))
                                        "sec" -> programChunks.lastOrNull()?.instructions?.add(IRInstructions.simple(Opcode.SEC))
                                        else -> throw IRParseException("the virtual machine cannot execute native assembly code; use %ir instead of %asm for code that must run on the virtual target")
                                    }
                                }
                                is IRInlineBinaryChunk -> throw IRParseException("inline binary data not yet supported in the VM")
                                is IRLoopChunk -> expandLoop(subChunk, programChunks)
                                is IRCodeChunk -> programChunks += subChunk
                            }
                        }
                    }
                }
            }
        }

        pass2translateSyscalls(programChunks + irProgram.globalInits)
        pass2replaceLabelsByProgIndex(programChunks, variableAddresses, subroutines)
        phase2relinkReplacedChunks(chunkReplacements, programChunks)

        (programChunks + irProgram.globalInits).forEach {
            it.instructions.forEach { ins ->
                if (ins.opcode !in OpcodesThatBranch) {
                    val stillUnresolved = ins.memory?.symbolName != null || ins.immediate is ImmediateOperand.SymbolAddress
                    require(!stillUnresolved) { "instruction still references symbol '${placeholderSymbol(ins)}' that should have been resolved to a memory address: $ins" }
                }
            }
        }

        return programChunks to artificialLabelAddresses
    }

    /** the symbol name that an instruction still references unresolved (memory base, or address-of immediate), if any */
    private fun placeholderSymbol(instr: IRInstruction): String? = when {
        instr.memory?.symbolName != null -> instr.memory!!.symbolName
        instr.immediate is ImmediateOperand.SymbolAddress -> (instr.immediate as ImmediateOperand.SymbolAddress).symbol
        else -> null
    }

    /** the offset to add to that symbol's address (array indexing, "symbol+42") */
    private fun placeholderOffset(instr: IRInstruction): Int = when {
        instr.memory != null -> when(val m = instr.memory!!) {
            is MemoryReference.Direct -> m.displacement
            is MemoryReference.Indexed -> m.displacement
            is MemoryReference.Indirect -> 0
            is MemoryReference.IndirectIndexed -> 0
        }
        instr.immediate is ImmediateOperand.SymbolAddress -> (instr.immediate as ImmediateOperand.SymbolAddress).offset
        else -> 0
    }

    /** patch the resolved, final (base+offset already folded in) address into the instruction's memory or immediate operand */
    private fun resolvedSymbolInstruction(instr: IRInstruction, fullAddress: UInt): IRInstruction =
        if (instr.memory != null)
            instr.mapMemoryReferences { mem ->
                when (mem) {
                    is MemoryReference.Direct -> MemoryReference.Direct(AddressBase.Absolute(fullAddress.toAddress()))
                    is MemoryReference.Indexed -> MemoryReference.Indexed(AddressBase.Absolute(fullAddress.toAddress()), mem.index, mem.scale)
                    is MemoryReference.Indirect -> mem
                    is MemoryReference.IndirectIndexed -> mem
                }
            }
        else {
            // the resolved address must adopt the data type that the instruction's schema prescribes,
            // not the (default POINTER) type the unresolved symbol reference happened to carry.
            val immediate = if (instr.type == IRDataType.FLOAT)
                ImmediateOperand.FloatValue(fullAddress.toDouble())
            else
                ImmediateOperand.Integer(fullAddress.toInt(), instr.type ?: (instr.immediate as ImmediateOperand.SymbolAddress).type)
            instr.copy(immediate = immediate)
        }

    private fun phase2relinkReplacedChunks(
        replacements: List<Pair<IRCodeChunkBase, IRCodeChunk>>,
        programChunks: List<IRCodeChunk>
    ) {
        replacements.forEach { [old, new] ->
            programChunks.forEach { chunk ->
                if(chunk.next === old) {
                    chunk.next = new
                }
                chunk.instructions.forEachIndexed { index, ins ->
                    val target = ins.codeTarget
                    if(target is CodeReference.Label && (target.name == old.label || target.name == new.label)) {
                        chunk.instructions[index] = ins.withTarget(codeLabel(new.label ?: old.label ?: target.name))
                    }
                }
            }
        }
    }

    private fun pass2translateSyscalls(chunks: List<IRCodeChunk>) {
        chunks.forEach { chunk ->
            chunk.instructions.withIndex().forEach { [index, ins] ->
                if(ins.opcode == Opcode.SYSCALL) {
                    // convert IR Syscall to VM Syscall
                    val callSite = ins.requireCallSite()
                    val syscallNumber = (callSite.target as CallTarget.SystemCall).number
                    val vmSyscall = when(syscallNumber) {
                        IMSyscall.COMPARE_STRINGS.number -> Syscall.COMPARE_STRINGS
                        IMSyscall.STRING_CONTAINS.number -> Syscall.STRING_CONTAINS
                        IMSyscall.BYTEARRAY_CONTAINS.number -> Syscall.BYTEARRAY_CONTAINS
                        IMSyscall.WORDARRAY_CONTAINS.number -> Syscall.WORDARRAY_CONTAINS
                        IMSyscall.SPLIT_WORDARRAY_CONTAINS.number -> Syscall.SPLIT_WORDARRAY_CONTAINS
                        IMSyscall.LONGARRAY_CONTAINS.number -> Syscall.LONGARRAY_CONTAINS
                        IMSyscall.FLOATARRAY_CONTAINS.number -> Syscall.FLOATARRAY_CONTAINS
                        IMSyscall.CLAMP_BYTE.number -> Syscall.CLAMP_BYTE
                        IMSyscall.CLAMP_UBYTE.number -> Syscall.CLAMP_UBYTE
                        IMSyscall.CLAMP_WORD.number -> Syscall.CLAMP_WORD
                        IMSyscall.CLAMP_UWORD.number -> Syscall.CLAMP_UWORD
                        IMSyscall.CLAMP_LONG.number -> Syscall.CLAMP_LONG
                        IMSyscall.CALLFAR.number -> throw IRParseException("vm doesn't support the callfar() syscall")
                        IMSyscall.CALLFAR2.number -> throw IRParseException("vm doesn't support the callfar2() syscall")
                        IMSyscall.MEMCOPY.number -> Syscall.MEMCOPY
                        else -> null
                    }

                    if(vmSyscall!=null)
                        chunk.instructions[index] = ins.copy(callSite = callSite.copy(target = CallTarget.SystemCall(vmSyscall.ordinal)))
                }

                val label = placeholderSymbol(ins)
                if (label != null && (ins.opcode !in OpcodesThatBranch)) {
                    placeholders[Pair(chunk, index)] = SymbolNames.stripPrefixes(label)
                }
            }
        }
    }

    /**
     * Frame-based IR (stack frame slot memory model) is only supported by the m68k
     * backend for now; the VM's activation-record support is a follow-up
     * (the M68K stack-frame model). Reject explicitly instead of silently
     * mis-resolving frame references as static storage.
     */
    private fun rejectFrameBasedIr(program: IRProgram) {
        program.allSubs().forEach { sub ->
            if (sub.frameSize != 0)
                throw IRParseException("frame-based IR (subroutine ${sub.label} has frame size ${sub.frameSize}) is not (yet) supported on the virtual machine")
            if (sub.incomingSize != 0)
                throw IRParseException("frame-based IR (subroutine ${sub.label} has incoming size ${sub.incomingSize}) is not (yet) supported on the virtual machine")
        }
        program.forEachInstruction { instr ->
            val base = (instr.memory as? MemoryReference.Direct)?.base ?: (instr.memory as? MemoryReference.Indexed)?.base
            if (base is AddressBase.FrameSlot)
                throw IRParseException("frame-based IR (${instr.opcode} references frame slot ${base.offset}) is not (yet) supported on the virtual machine")
            instr.callSite?.arguments?.forEach { arg ->
                if (arg.location is CallLocation.FrameSlot)
                    throw IRParseException("frame-based IR (${instr.opcode} passes argument in frame slot ${(arg.location as CallLocation.FrameSlot).offset}) is not (yet) supported on the virtual machine")
            }
        }
    }

    private fun assignArtificialLabelAddresses(program: IRProgram) {
        program.forEachChunk { chunk ->
            if(chunk !is IRCodeChunk && chunk !is IRLoopChunk)
                return@forEachChunk
            val label = chunk.label ?: return@forEachChunk
            val stripped = SymbolNames.stripPrefixes(label)
            if (!artificialLabelAddresses.containsKey(stripped))
                artificialLabelAddresses[stripped] = 0x1000000u + artificialLabelAddresses.size.toUInt()
        }
    }

    private fun pass2replaceLabelsByProgIndex(
        chunks: List<IRCodeChunk>,
        variableAddresses: MutableMap<String, UInt>,
        subroutines: MutableMap<String, IRSubroutine>
    ) {
        for((ref, label) in placeholders) {
            val [chunk, line] = ref
            val replacement = variableAddresses[label]
            val instr = chunk.instructions[line]
            val offset = placeholderOffset(instr).toUInt()
            if(replacement==null) {
                // it could be an address + index:   symbol+42
                if(offset>0u) {
                    val address = variableAddresses.getValue(label) + offset
                    chunk.instructions[line] = resolvedSymbolInstruction(instr, address)
                } else {
                    // placeholder is not a variable, so it must be a label of a code chunk instead
                    val target: IRCodeChunk? = chunks.firstOrNull { SymbolNames.stripPrefixes(it.label ?: "")==label }
                    if(target==null)
                        throw IRParseException("label '$label' not found in variables nor labels. VM cannot reference other things such as blocks, and constants should have been replaced by their value")
                    else if(instr.opcode in OpcodesThatBranch) {
                        // the instruction's code target already correctly refers to this label; nothing more to patch.
                    } else {
                        var address: UInt? = artificialLabelAddresses[label]
                        if(address==null) {
                            // generate an artificial address
                            address = 0x1000000u + artificialLabelAddresses.size.toUInt()
                            artificialLabelAddresses[label] = address
                        }
                        chunk.instructions[line] = resolvedSymbolInstruction(instr, address)
                    }
                }
            } else {
                chunk.instructions[line] = resolvedSymbolInstruction(instr, replacement + offset)
            }
        }

        subroutines.forEach {
            it.value.chunks.forEach { chunk ->
                chunk.instructions.withIndex().forEach { [index, ins] ->
                    if(ins.opcode==Opcode.CALL) {
                        val callSite = ins.requireCallSite()
                        val fixedAddress = (ins.codeTarget as? CodeReference.Absolute)?.address?.value
                        val argsWithAddresses = callSite.arguments.map { arg ->
                            val loc = arg.location
                            if(loc is CallLocation.ParameterMemory && loc.address==null) {
                                val address = fixedAddress ?: variableAddresses.getValue(SymbolNames.stripPrefixes(ins.labelTarget!!) + "." + SymbolNames.stripPrefixes(loc.name))
                                arg.copy(location = loc.copy(address = address.toAddress()))
                            } else arg
                        }
                        chunk.instructions[index] = ins.copy(callSite = callSite.copy(arguments = argsWithAddresses))
                    }
                }
            }
        }
    }

    private fun varsToMemory(
        program: IRProgram,
        allocations: VmVariableAllocator,
        symbolAddresses: Map<String, UInt>,
        memory: Memory
    ) {
        program.st.allVariables().forEach { variable ->
            var addr: UInt = allocations.allocations.getValue(variable.name)

            // Zero out uninitialized both clean AND dirty variables.
            // Dirty vars actually are ALSO are zero'd out here at program startup,
            // but NOT at each entry of the subroutine they're declared in.
            // This saves the clear to zero overhead in the subroutine, while still having deterministic start state.
            if(variable.uninitialized) {
                val dt = variable.dt
                if(variable.dt.isArray) {
                    repeat(variable.length!!.toInt()) {
                        when {
                            dt.isPointerArray -> {
                                memory.setUL(addr, 0u)      // array of pointers is array of 32-bit addresses
                                addr += 4u
                            }
                            dt.isString || dt.isBoolArray || dt.isByteArray -> {
                                memory.setUB(addr, 0u)
                                addr++
                            }
                            dt.isWordArray -> {
                                // note: vm is 32 bits and never has split word arrays anymore
                                memory.setUW(addr, 0u)
                                addr += 2u
                            }
                            dt.isFloatArray -> {
                                memory.setFloat(addr, 0.0)
                                addr += program.options.compTarget.FLOAT_MEM_SIZE
                            }
                            dt.isLongArray -> {
                                memory.setSL(addr, 0)
                                addr += 4u
                            }
                            dt.sub == BaseDataType.STRUCT_INSTANCE -> {
                                val elemSize = dt.subType?.memsize(program.options.compTarget) ?: 0
                                repeat(elemSize) {
                                    memory.setUB(addr, 0u)
                                    addr++
                                }
                            }
                            else -> throw IRParseException("invalid dt")
                        }
                    }
                } else {
                    when {
                        dt.isUnsignedByte || dt.isBool -> memory.setUB(addr, 0u)
                        dt.isSignedByte -> memory.setSB(addr, 0)
                        dt.isUnsignedWord -> memory.setUW(addr, 0u)
                        dt.isPointer -> memory.setUL(addr, 0u)
                        dt.isSignedWord -> memory.setSW(addr, 0)
                        dt.isLong -> memory.setSL(addr, 0)
                        dt.isFloat -> memory.setFloat(addr, 0.0)
                        else -> throw IRParseException("invalid dt")
                    }
                }
            }

            variable.initializationValue?.let { initVal ->
                when(initVal) {
                    is IRVariableInitializer.Numeric -> {
                        when {
                            variable.dt.isUnsignedByte || variable.dt.isBool -> memory.setUB(addr, initVal.value.toInt().toUByte())
                            variable.dt.isSignedByte -> memory.setSB(addr, initVal.value.toInt().toByte())
                            variable.dt.isUnsignedWord -> memory.setUW(addr, initVal.value.toInt().toUShort())
                            variable.dt.isSignedWord -> memory.setSW(addr, initVal.value.toInt().toShort())
                            variable.dt.isPointer -> memory.setUL(addr, initVal.value.toUInt())
                            variable.dt.isLong -> memory.setSL(addr, initVal.value.toInt())
                            variable.dt.isFloat -> memory.setFloat(addr, initVal.value)
                            else -> throw IRParseException("invalid dt")
                        }
                    }
                    is IRVariableInitializer.Array -> {
                        require(variable.length==initVal.elements.size.toUInt())
                        initializeWithValues(variable, initVal.elements, addr, symbolAddresses, memory, program)
                    }
                    is IRVariableInitializer.Str -> {
                        throw IRParseException("in vm/ir, strings should have been converted into bytearrays.")
                    }
                }
            }
        }

        program.st.allStructInstances().filterNot { it.name in program.st.inlineStructArrayInstanceNames() }.forEach { instance ->
            val address = allocations.allocations.getValue(instance.name)
            var a: UInt = address
            if(instance.values.isEmpty()) {
                // Zero out BSS for this uninitialized instance
                repeat(instance.size.toInt()) {
                    memory.setUB(a, 0u)
                    a++
                }
            } else {
                instance.values.forEach {
                    val value: Double = when(val ref = it.value) {
                        is IRStSymbolicReference.BoolValue -> if(ref.value) 1.0 else 0.0
                        is IRStSymbolicReference.Numeric -> ref.value
                        is IRStSymbolicReference.Symbol -> {
                            val stripped = SymbolNames.stripPrefixes(ref.name)
                            val symbolAddress = symbolAddresses[stripped]
                                ?: throw IRParseException("vm cannot yet load a label address as a value: ${ref.name}")
                            symbolAddress.toDouble()
                        }
                    }

                    when {
                        it.dt.isByteOrBool -> {
                            memory.setUB(a, value.toInt().toUByte())
                            a++
                        }
                        it.dt.isWord -> {
                            memory.setUW(a, value.toInt().toUShort())
                            a += 2u
                        }
                        it.dt.isPointer -> {
                            memory.setUL(a, value.toUInt())
                            a += 4u
                        }
                        it.dt == BaseDataType.LONG -> {
                            memory.setSL(a, value.toInt())
                            a += 4u
                        }
                        it.dt == BaseDataType.FLOAT -> {
                            memory.setFloat(a, value)
                            a += program.options.compTarget.FLOAT_MEM_SIZE
                        }
                        else -> throw IRParseException("invalid dt")
                    }
                }
            }
            require(a-address == instance.size)  {
                "invalid struct init size, expected ${instance.size}, got ${a-address}"
            }
        }
    }

    private fun initializeWithValues(
        variable: IRStStaticVariable,
        iElts: IRStArray,
        startAddress: UInt,
        symbolAddresses: Map<String, UInt>,
        memory: Memory,
        program: IRProgram
    ) {
        var address: UInt = startAddress
        when {
            variable.dt.isBoolArray -> {
                for (elt in iElts) {
                    when (val value = getInitializerValue(variable.dt, elt, symbolAddresses)) {
                        is InitializerValue.Numeric -> throw IRParseException("didn't expect float")
                        is InitializerValue.Bool -> memory.setUB(address, if(value.value) 1u else 0u)
                    }
                    address++
                }
            }
            variable.dt.isString || variable.dt.isUnsignedByteArray -> {
                for (elt in iElts) {
                    when (val value = getInitializerValue(variable.dt, elt, symbolAddresses)) {
                        is InitializerValue.Numeric -> memory.setUB(address, value.value.toInt().toUByte())
                        is InitializerValue.Bool -> throw IRParseException("didn't expect bool")
                    }
                    address++
                }
            }

            variable.dt.isSignedByteArray -> {
                for (elt in iElts) {
                    when (val value = getInitializerValue(variable.dt, elt, symbolAddresses)) {
                        is InitializerValue.Numeric -> memory.setSB(address, value.value.toInt().toByte())
                        is InitializerValue.Bool -> throw IRParseException("didn't expect bool")
                    }
                    address++
                }
            }

            variable.dt.isUnsignedWordArray -> {
                for (elt in iElts) {
                    when (val value = getInitializerValue(variable.dt, elt, symbolAddresses)) {
                        is InitializerValue.Numeric -> memory.setUW(address, value.value.toInt().toUShort())
                        is InitializerValue.Bool -> throw IRParseException("didn't expect bool")
                    }
                    address += 2u
                }
            }

            variable.dt.isSignedWordArray -> {
                for (elt in iElts) {
                    when (val value = getInitializerValue(variable.dt, elt, symbolAddresses)) {
                        is InitializerValue.Numeric -> memory.setSW(address, value.value.toInt().toShort())
                        is InitializerValue.Bool -> throw IRParseException("didn't expect bool")
                    }
                    address += 2u
                }
            }

            variable.dt.isLongArray -> {
                for (elt in iElts) {
                    when (val value = getInitializerValue(variable.dt, elt, symbolAddresses)) {
                        is InitializerValue.Numeric -> memory.setSL(address, value.value.toInt())
                        is InitializerValue.Bool -> throw IRParseException("didn't expect bool")
                    }
                    address += 4u
                }
            }

            variable.dt.isFloatArray -> {
                for (elt in iElts) {
                    when (val value = getInitializerValue(variable.dt, elt, symbolAddresses)) {
                        is InitializerValue.Numeric -> memory.setFloat(address, value.value)
                        is InitializerValue.Bool -> throw IRParseException("didn't expect bool")
                    }
                    address += program.options.compTarget.FLOAT_MEM_SIZE
                }
            }

            variable.dt.isPointerArray -> {
                for (elt in iElts) {
                    when (val value = getInitializerValue(variable.dt, elt, symbolAddresses)) {
                        is InitializerValue.Numeric -> memory.setUL(address, value.value.toInt().toUInt())
                        is InitializerValue.Bool -> throw IRParseException("didn't expect bool")
                    }
                    address += program.options.compTarget.POINTER_MEM_SIZE
                }
            }

            variable.dt.base==BaseDataType.ARRAY && variable.dt.sub==BaseDataType.STRUCT_INSTANCE -> {
                for (elt in iElts) {
                    val sym = (elt as? IRStSymbolicReference.Symbol)?.name ?: throw IRParseException("expected struct instance symbol for struct array init")
                    val instanceName = sym.removePrefix("@")
                    val instance = program.st.lookup(instanceName) as? IRStStructInstance ?: throw IRParseException("struct instance $instanceName not found for array init")
                    if(instance.values.isEmpty()) {
                        repeat(instance.size.toInt()) {
                            memory.setUB(address, 0u)
                            address++
                        }
                    } else {
                        for (fieldVal in instance.values) {
                            val value: Double = when(val ref = fieldVal.value) {
                                is IRStSymbolicReference.BoolValue -> if(ref.value) 1.0 else 0.0
                                is IRStSymbolicReference.Numeric -> ref.value
                                is IRStSymbolicReference.Symbol -> {
                                    val s = SymbolNames.stripPrefixes(ref.name)
                                    val a = symbolAddresses[s] ?: throw IRParseException("symbol $s not found")
                                    a.toDouble()
                                }
                            }
                            when {
                                fieldVal.dt.isByteOrBool -> { memory.setUB(address, value.toInt().toUByte()); address++ }
                                fieldVal.dt.isWord -> { memory.setUW(address, value.toInt().toUShort()); address += 2u }
                                fieldVal.dt.isPointer -> { memory.setUL(address, value.toUInt()); address += program.options.compTarget.POINTER_MEM_SIZE }
                                fieldVal.dt==BaseDataType.LONG -> { memory.setSL(address, value.toInt()); address += 4u }
                                fieldVal.dt==BaseDataType.FLOAT -> { memory.setFloat(address, value); address += program.options.compTarget.FLOAT_MEM_SIZE }
                                else -> throw IRParseException("invalid dt for struct field")
                            }
                        }
                    }
                }
            }

            else -> throw IRParseException("invalid dt ${variable.name} sub=${variable.dt.sub} length=${variable.length}")
        }
    }

    private fun getInitializerValue(arrayDt: DataType, elt: IRStSymbolicReference, symbolAddresses: Map<String, UInt>): InitializerValue {
        return when(elt) {
            is IRStSymbolicReference.Symbol -> {
                when {
                    arrayDt.isString || arrayDt.isByteArray || arrayDt.isBoolArray -> {
                        val prefix = elt.name[0]
                        val stripped = SymbolNames.stripPrefixes(elt.name.drop(1))
                        val sym = symbolAddresses[stripped]
                            ?: symbolAddresses["${stripped}_lsb"]  // split-word array base address
                            ?: throw IRParseException("vm cannot yet load a label address as a value: <$stripped")
                        val symbolAddress: UInt = when (prefix) {
                            '<' -> sym.and(255u)
                            '>' -> sym.shr(8)
                            else -> throw IRParseException("for byte-array address-of, expected < or > (lsb/msb)")
                        }
                        InitializerValue.Numeric(symbolAddress.toDouble())
                    }
                    else -> {
                        val stripped = SymbolNames.stripPrefixes(elt.name)
                        val symbolAddress = symbolAddresses[stripped]
                            ?: symbolAddresses["${stripped}_lsb"]  // split-word array base address
                            ?: throw IRParseException("vm cannot yet load a label address as a value: $stripped")
                        InitializerValue.Numeric(symbolAddress.toInt().toDouble())
                    }
                }
            }
            is IRStSymbolicReference.Numeric -> InitializerValue.Numeric(elt.value)
            is IRStSymbolicReference.BoolValue -> InitializerValue.Bool(elt.value)
        }
    }
}
