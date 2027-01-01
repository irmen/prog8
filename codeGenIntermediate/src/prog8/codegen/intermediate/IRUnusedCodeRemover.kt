package prog8.codegen.intermediate

import prog8.code.core.IErrorReporter
import prog8.intermediate.*


class IRUnusedCodeRemover(
    private val irprog: IRProgram,
    private val errors: IErrorReporter
) {
    /**
     * The symbols that struct instance initializers take the address of. These are plain data
     * references: nothing ever calls them, so without this the code they point at is considered
     * unused and removed, leaving a dangling reference in the instance initializer.
     * The same reasoning applies to the array initializers of variables, which are handled
     * separately at each of the use sites below.
     */
    private fun structInstanceInitRefs(): Sequence<IRStSymbolicReference.Symbol> =
        irprog.st.allStructInstances()
            .flatMap { instance -> instance.values.asSequence().map { it.value } }
            .filterIsInstance<IRStSymbolicReference.Symbol>()

    /**
     * Labels referenced from static initializer data: array initializers of variables and
     * struct instance initializers. Nothing ever calls these, so they have to be treated as
     * reachability roots of their own, for regular subs and asmsubs alike.
     */
    private fun staticInitRefs(): Sequence<String> = sequence {
        irprog.st.allVariables()
            .filter { !it.uninitialized }
            .forEach { variable ->
                val initValue = variable.initializationValue
                if (initValue is IRVariableInitializer.Array) {
                    initValue.elements
                        .filterIsInstance<IRStSymbolicReference.Symbol>()
                        .forEach { yield(it.name) }
                }
            }
        structInstanceInitRefs().forEach { yield(it.name) }
    }

    fun optimize(): Int {
        val pruningActive = isStripUnusedActive(irprog)
        var numRemoved = removeUnusedSubroutines(pruningActive) + removeUnusedAsmSubroutines(pruningActive)

        // remove empty blocks (but keep blocks with %option force_output,
        // and also blocks that contain labels -- labels are addressable symbols,
        // and blocks that still have variables in the symbol table -- a block with variables is not truly empty)
        irprog.blocks.reversed().forEach { block ->
            val hasLabels = block.children.any { it.label != null }
            val hasVariables = irprog.st.allVariables().any { it.name.startsWith(block.label + ".") }
            if(!hasLabels && !hasVariables && block.isEmpty() && !block.options.forceOutput) {
                if(pruningActive && (block.library || block.options.address != null))
                    return@forEach
                irprog.blocks.remove(block)
                pruneSymboltable(block.label)
                numRemoved++
            }
        }

        return numRemoved
    }

    private fun pruneSymboltable(blockLabel: String) {
        // we could clean up the SymbolTable as well, but ONLY if these symbols aren't referenced somewhere still in an instruction or variable initializer value
        val prefix = "$blockLabel."
        val blockVars = irprog.st.allVariables().filter { it.name.startsWith(prefix) }

        // check if there are symbols referenced elsewhere that we should not prune (even though the rest of the block is empty)

        blockVars.forEach { stVar ->
            irprog.allSubs().flatMap { it.chunks }.forEach { chunk ->
                chunk.instructions.forEach { ins ->
                    if(ins.referencedSymbol() == stVar.name) {
                        return  // symbol occurs in an instruction
                    }
                }
            }

            irprog.st.allVariables().forEach { variable ->
                val initValue = variable.initializationValue
                if(initValue is IRVariableInitializer.Array) {
                    if(initValue.elements.any {
                        it is IRStSymbolicReference.Symbol && it.name.startsWith(blockLabel)
                    })
                        return   // symbol occurs in an initializer value (address-of this symbol)_
                }
            }

            irprog.st.allStructInstances().forEach { instance ->
                if(instance.values.any { fieldValue ->
                        val ref = fieldValue.value
                        ref is IRStSymbolicReference.Symbol && ref.name.startsWith(blockLabel)
                    })
                    return   // symbol occurs in a struct instance initializer value
            }
        }

        val blockStructs = irprog.st.allStructDefs().filter { it.name.startsWith(prefix) }
        blockStructs.forEach { struct ->
            irprog.st.allStructInstances().forEach { instance ->
                if(instance.structName == struct.name)
                    return  // a struct instance is declared using this struct type
            }
            irprog.st.allVariables().forEach { variable ->
                if(variable.dt.isPointer || variable.dt.isStructInstance)
                    if(variable.dt.subType != null && struct.name == variable.dt.subType!!.scopedNameString)
                        return   // a variable exists with the struct as (pointer) type
            }
        }

        irprog.st.removeTree(blockLabel)
        removeBlockInits(irprog, blockLabel)
    }

    private fun removeBlockInits(code: IRProgram, blockLabel: String) {
        val instructions = code.globalInits.instructions
        instructions.toTypedArray().forEach {ins ->
            if(ins.referencedSymbol()?.startsWith(blockLabel)==true) {
                instructions.remove(ins)
            }
        }

        // remove stray loads
        val readRegs = mutableSetOf<VirtualRegister>()
        instructions.forEach { ins ->
            val readRegsCounts = mutableMapOf<VirtualRegister, Int>()
            val writeRegsCounts = mutableMapOf<VirtualRegister, Int>()
            val regsTypes = mutableMapOf<VirtualRegister, IRDataType>()
            ins.addUsedRegistersCounts(readRegsCounts, writeRegsCounts, regsTypes, null)
            readRegs.addAll(readRegsCounts.keys)
        }
        instructions.toTypedArray().forEach { ins ->
            if(ins.opcode in arrayOf(Opcode.LOAD, Opcode.LOADR, Opcode.LOADM)) {
                val dest = ins.dest
                if(dest != null && dest.register !in readRegs) {
                    ins.referencedSymbol()?.let { code.st.removeIfExists(it) }
                    instructions.remove(ins)
                }
            }
        }
    }

    private fun removeUnusedSubroutines(pruningActive: Boolean): Int {
        val allLabeledChunks = mutableMapOf<String, IRCodeChunkBase>()
        irprog.foreachCodeChunk { chunk ->
            chunk.label?.let { allLabeledChunks[it] = chunk }
        }

        var numRemoved = removeSimpleUnlinked(allLabeledChunks) + removeUnreachable(allLabeledChunks)
        irprog.blocks.forEach { block ->
            block.children.filterIsInstance<IRSubroutine>().reversed().forEach { sub ->
                if(sub.isEmpty()) {
                    // Don't remove subroutines with @shared variables
                    val hasVariables = irprog.st.allVariables().any { it.name.startsWith(sub.label + ".") }
                    val keepInPruningMode = pruningActive && (block.library || block.options.forceOutput || block.options.address != null)
                    if(!hasVariables && !keepInPruningMode) {
                        if(!block.options.ignoreUnused) {
                            errors.info("unused subroutine '${sub.label}'", sub.position)
                        }
                        block.children.remove(sub)
                        irprog.st.removeTree(sub.label)
                        numRemoved++
                    }
                }
            }
        }

        return numRemoved
    }

    private fun removeUnusedAsmSubroutines(pruningActive: Boolean): Int {
        val allLabeledAsmsubs = irprog.blocks.asSequence().flatMap { it.children.filterIsInstance<IRAsmSubroutine>() }
            .associateBy { it.label }

        var numRemoved = removeSimpleUnlinkedAsmsubs(allLabeledAsmsubs)
        irprog.blocks.forEach { block ->
            block.children.filterIsInstance<IRAsmSubroutine>().reversed().forEach { sub ->
                if(sub.isEmpty()) {
                    val keepInPruningMode = pruningActive && (block.library || block.options.forceOutput || block.options.address != null)
                    if(!keepInPruningMode) {
                        if(!block.options.ignoreUnused) {
                            errors.info("unused subroutine '${sub.label}'", sub.position)
                        }
                        block.children.remove(sub)
                        irprog.st.removeTree(sub.label)
                        numRemoved++
                    }
                }
            }
        }

        return numRemoved
    }

    private fun removeSimpleUnlinkedAsmsubs(allSubs: Map<String, IRAsmSubroutine>): Int {
        val linkedAsmSubs = mutableSetOf<IRAsmSubroutine>()

        // TODO: asmsubs in library modules are never removed, we can't really tell here if they're actually being called or not...

        // check if asmsub is called from another asmsub
        irprog.blocks.asSequence().forEach { block ->
            block.children.filterIsInstance<IRAsmSubroutine>().forEach { sub ->
                if (block.options.forceOutput || block.library || (isStripUnusedActive(irprog) && block.options.address != null))
                    linkedAsmSubs += sub
                if (sub.asmChunk.isNotEmpty()) {
                    allSubs.forEach { (label, asmsub) ->
                        if (sub.asmChunk.assembly.contains(label))
                            linkedAsmSubs += asmsub
                    }
                }
                val inlineAsm = sub.asmChunk.next as? IRInlineAsmChunk
                if(inlineAsm!=null) {
                    allSubs.forEach { (label, asmsub) ->
                        if (inlineAsm.assembly.contains(label))
                            linkedAsmSubs += asmsub
                    }
                }
            }
        }

        // check if asmsub is linked or called from another regular subroutine
        irprog.foreachCodeChunk { chunk ->
            chunk.instructions.forEach {
                it.referencedSymbol()?.let { label -> allSubs[label]?.let { cc -> linkedAsmSubs += cc } }
                // note: codeTarget can't yet point to another IRAsmSubroutine, so do nothing when it's set
            }
        }

        // an address taken in static initializer data is a use too (bank bridges store asmsub addresses)
        staticInitRefs().forEach { label -> allSubs[label]?.let { linkedAsmSubs += it } }

        return removeUnlinkedAsmsubs(linkedAsmSubs)
    }

    private fun removeUnlinkedAsmsubs(linkedAsmSubs: Set<IRAsmSubroutine>): Int {
        var numRemoved = 0
        irprog.blocks.asSequence().forEach { block ->
            block.children.withIndex().reversed().forEach { [index, child] ->
                if(child is IRAsmSubroutine && child !in linkedAsmSubs) {
                    block.children.removeAt(index)
                    numRemoved++
                }
            }
        }
        return numRemoved
    }
    

    private val entrypointNames = setOf("p8b_main.p8s_start", "main.start")
    private val mainBlockNames = setOf("p8b_main", "main")
        

    private fun removeUnreachable(allLabeledChunks: MutableMap<String, IRCodeChunkBase>): Int {
        val entrypointSub = irprog.blocks.single { it.label in mainBlockNames }
            .children.single { it is IRSubroutine && it.label in entrypointNames }
        val reachable = mutableSetOf((entrypointSub as IRSubroutine).chunks.first())
        reachable.add(irprog.globalInits)

        // jump tables are ABI entry points (fixed 3-byte stubs): the table itself and every
        // entry target must be kept, also when nothing calls the entries directly
        irprog.foreachCodeChunk { chunk ->
            if(chunk is IRCodeChunk && chunk.isJumpTable)
                reachable.add(chunk)
        }

        // all chunks referenced in array initializer values are also 'reachable':
        irprog.st.allVariables()
            .filter { !it.uninitialized }
            .forEach {
                val initValue = it.initializationValue
                if(initValue is IRVariableInitializer.Array) {
                    initValue.elements.forEach {elt ->
                        if(elt is IRStSymbolicReference.Symbol)
                            allLabeledChunks[elt.name]?.let { chunk -> reachable.add(chunk) }
                    }
                }
            }

        // ... and likewise the ones referenced in struct instance initializers:
        structInstanceInitRefs()
            .forEach { ref -> allLabeledChunks[ref.name]?.let { reachable += it } }

        fun grow() {
            val new = mutableSetOf<IRCodeChunkBase>()
            reachable.forEach {
                it.next?.let { next -> new += next }
                if (it is IRLoopChunk) {
                    // A reachable counted loop makes every body chunk reachable too.
                    // The body is no longer represented by next pointers in the outer list.
                    new += it.body
                }
                it.instructions.forEach { instr ->
                    val codeTarget = instr.codeTarget
                    if (codeTarget == null) {
                        instr.referencedSymbol()?.let { label ->
                            val chunk = allLabeledChunks[label] ?: allLabeledChunks[label.substringBeforeLast('.')]
                            if(chunk!=null)
                                new+=chunk
                        }
                    }
                    else {
                        val chunk = irprog.resolveCodeTarget(codeTarget)
                            ?: codeTarget.labelName?.let { label -> allLabeledChunks[label] }
                        if(chunk!=null)
                            new += chunk
                    }
                }
            }
            reachable += new
        }

        var previousCount = reachable.size
        while(true) {
            grow()
            if(reachable.size<=previousCount)
                break
            previousCount = reachable.size
        }

        return removeUnlinkedChunks(reachable)
    }

    private fun removeSimpleUnlinked(allLabeledChunks: Map<String, IRCodeChunkBase>): Int {
        val linkedChunks = mutableSetOf<IRCodeChunkBase>()

        // jump tables are ABI: they are roots themselves, and the reachability pass keeps their targets
        irprog.foreachCodeChunk { chunk ->
            if(chunk is IRCodeChunk && chunk.isJumpTable)
                linkedChunks += chunk
        }

        // all chunks referenced in array initializer values are linked as well!:
        irprog.st.allVariables()
            .filter { !it.uninitialized }
            .forEach {
                if(it.initializationValue is IRVariableInitializer.Array) {
                    val initValue = it.initializationValue as IRVariableInitializer.Array
                    initValue.elements.forEach {elt ->
                        if(elt is IRStSymbolicReference.Symbol)
                            allLabeledChunks[elt.name]?.let { chunk -> linkedChunks += chunk }
                    }
                }
            }

        // ... and likewise the chunks referenced in struct instance initializers:
        structInstanceInitRefs()
            .forEach { ref -> allLabeledChunks[ref.name]?.let { linkedChunks += it } }

        irprog.foreachCodeChunk { chunk ->
            chunk.next?.let { next -> linkedChunks += next }
            chunk.instructions.forEach {
                val codeTarget = it.codeTarget
                if(codeTarget==null) {
                    it.referencedSymbol()?.let { label -> allLabeledChunks[label]?.let { cc -> linkedChunks += cc } }
                } else {
                    val target = irprog.resolveCodeTarget(codeTarget)
                        ?: codeTarget.labelName?.let { label -> allLabeledChunks[label] }
                    if(target!=null)
                        linkedChunks += target
                }
            }
            if (chunk.label in entrypointNames)
                linkedChunks += chunk
        }

        // make sure that chunks that are only used as a prefix of a label, are also marked as linked
        linkedChunks.toList().forEach { chunk ->
            chunk.instructions.forEach {
                it.referencedSymbol()?.let { symbol ->
                    val chunkName = symbol.substringBeforeLast('.')
                    allLabeledChunks[chunkName]?.let { c -> linkedChunks += c }
                }
            }
        }

        linkedChunks.add(irprog.globalInits)
        return removeUnlinkedChunks(linkedChunks)
    }

    private fun removeUnlinkedChunks(linkedChunks: Set<IRCodeChunkBase>): Int {
        var numRemoved = 0
        irprog.foreachSub { sub ->
            // don't remove stuff in library modules or with %forceoutput
            // TODO this is needed to keep the subroutine body of sqrt_long from being wiped !??!   Sounds like the bad solution to the problem: why is the *body* being cleared , making an empty sqrt_long subrotuine end up in the p8ir output (and eventually in the .asm, which crashes the resulting program) 
            // TODO this causes other stuff to end up in the output IR that is not used......
            // note: this wasn't a problem on the virtual target, but it is a problem when using the newcodegen targets (because on the virtual target, the VM simply executes the SQRT instruction directly without needing a library routine)
            val block = irprog.blocks.first { b -> b.children.any { it === sub } }
            if (block.library || block.options.forceOutput || (isStripUnusedActive(irprog) && block.options.address != null))
                return@foreachSub
            
            sub.chunks.withIndex().reversed().forEach { [index, chunk] ->
                if (chunk !in linkedChunks) {
                    if (chunk === sub.chunks[0]) {
                        when(chunk) {
                            is IRCodeChunk -> {
                                if (chunk.isNotEmpty()) {
                                    // don't remove the first chunk of the sub itself because it has to have the name of the sub as label
                                    chunk.instructions.clear()
                                    numRemoved++
                                }
                            }
                            is IRLoopChunk -> {
                                // keep loop at subroutine entry; don't remove
                            }
                            is IRInlineAsmChunk, is IRInlineBinaryChunk -> {
                                sub.chunks[index] = IRCodeChunk(chunk.label, chunk.next)
                                numRemoved++
                            }
                        }
                    } else {
                        sub.chunks.removeAt(index)
                        numRemoved++
                    }
                }
            }
        }
        return numRemoved
    }
}
