package prog8.codegen.intermediate

import prog8.code.core.IErrorReporter
import prog8.code.core.Position
import prog8.code.target.stripUnusedHiddenRoots
import prog8.code.target.supportsStripUnused
import prog8.intermediate.*

fun isStripUnusedActive(irprog: IRProgram): Boolean =
    irprog.options.stripUnused && irprog.options.compTarget.supportsStripUnused

/**
 * Safety net for the hidden-roots table (StripUnusedRoots.kt): scan the final assembly
 * that a backend is about to write and report any reference to a symbol the pruner
 * removed that is not defined anywhere in that assembly either. Such a reference means
 * the backend emits a use of a routine with no IR-level reference, so pruning broke it -
 * the routine must be added as a hidden root. Returns the offending symbol names
 * (empty when everything is fine).
 */
fun findPrunedReferencesInBackendAsm(asmText: String, irprog: IRProgram): List<String> {
    if(irprog.prunedSymbols.isEmpty())
        return emptyList()
    val defined = StripUnusedScanner.definedSymbols(asmText).toSet()
    return StripUnusedScanner.referencedTokens(asmText)
        .filter { it in irprog.prunedSymbols && it !in defined }
}

/**
 * Global subroutine-level reachability pruner for `-stripunused`.
 * Keeps reachable subroutines, asmsubroutines and top-level library chunks whole;
 * variables and the symbol table are left untouched in v1.
 */
class IRGlobalPruner(private val irprog: IRProgram, private val errors: IErrorReporter) {
    private sealed class PruneUnit {
        class Sub(val sub: IRSubroutine, val block: IRBlock) : PruneUnit()
        class AsmSub(val asmSub: IRAsmSubroutine, val block: IRBlock) : PruneUnit()
        class TopChunk(val chunk: IRCodeChunkBase, val block: IRBlock) : PruneUnit()
        class Global : PruneUnit()
    }

    private val entrypointNames = setOf("p8b_main.p8s_start", "main.start")

    private val subUnits = mutableMapOf<IRSubroutine, PruneUnit.Sub>()
    private val asmSubUnits = mutableMapOf<IRAsmSubroutine, PruneUnit.AsmSub>()
    private val chunkUnits = mutableMapOf<IRCodeChunkBase, PruneUnit>()
    private val labelUnits = mutableMapOf<String, MutableSet<PruneUnit>>()
    private val asmDefUnits = mutableMapOf<String, MutableSet<PruneUnit>>()
    private val jumpTableUnits = mutableSetOf<PruneUnit>()
    private val forcedUnits = mutableSetOf<PruneUnit>()
    private val topLevelNonLibraryUnits = mutableSetOf<PruneUnit>()
    private val globalUnit = PruneUnit.Global()

    fun optimize(): Int {
        buildUnits()
        val reachable = computeReachable()
        recordPrunedNames(reachable)
        val numRemoved = removeUnreachable(reachable)
        irprog.linkChunks()
        irprog.validate()
        validateReferences(reachable)
        return numRemoved
    }

    /**
     * Remember the labels and asm-defined symbols of everything that is about to be removed,
     * so the backends can check their final assembly against this set (a backend that still
     * references a pruned symbol is missing a hidden root).
     */
    private fun recordPrunedNames(reachable: Set<PruneUnit>) {
        (labelUnits.keys + asmDefUnits.keys).forEach { name ->
            val units = labelUnits[name].orEmpty() + asmDefUnits[name].orEmpty()
            if(units.isNotEmpty() && units.all { it !in reachable })
                irprog.prunedSymbols += name
        }
    }

    private fun buildUnits() {
        registerChunk(irprog.globalInits, globalUnit)
        for(block in irprog.blocks) {
            val forced = block.options.forceOutput || block.options.address != null
            for(child in block.children) {
                val unit = when(child) {
                    is IRSubroutine -> {
                        val u = PruneUnit.Sub(child, block)
                        subUnits[child] = u
                        addLabel(child.label, u)
                        child.chunks.forEach { registerChunk(it, u) }
                        u
                    }
                    is IRAsmSubroutine -> {
                        val u = PruneUnit.AsmSub(child, block)
                        asmSubUnits[child] = u
                        addLabel(child.label, u)
                        registerChunk(child.asmChunk, u)
                        u
                    }
                    is IRCodeChunkBase -> {
                        val u = PruneUnit.TopChunk(child, block)
                        registerChunk(child, u)
                        if(!block.library)
                            topLevelNonLibraryUnits += u
                        u
                    }
                }
                if(forced)
                    forcedUnits += unit
            }
        }
    }

    private fun registerChunk(chunk: IRCodeChunkBase, unit: PruneUnit) {
        chunkUnits[chunk] = unit
        addLabel(chunk.label, unit)
        if(chunk is IRCodeChunk && chunk.isJumpTable)
            jumpTableUnits += unit
        if(chunk is IRInlineAsmChunk) {
            // asm inside a noSymbolPrefixing (library) block defines its symbols unscoped
            // ("pushFAC1 .proc"), while references to them can also be scoped
            // ("floats.pushFAC1"), so register both name forms
            val blockLabel = when(unit) {
                is PruneUnit.Sub -> unit.block.label
                is PruneUnit.AsmSub -> unit.block.label
                is PruneUnit.TopChunk -> unit.block.label
                is PruneUnit.Global -> null
            }
            StripUnusedScanner.definedSymbols(chunk.assembly).forEach { symbol ->
                asmDefUnits.getOrPut(symbol) { mutableSetOf() }.add(unit)
                if(blockLabel != null)
                    asmDefUnits.getOrPut("$blockLabel.$symbol") { mutableSetOf() }.add(unit)
            }
        }
        if(chunk is IRLoopChunk)
            chunk.body.forEach { registerChunk(it, unit) }
    }

    private fun addLabel(label: String?, unit: PruneUnit) {
        if(label != null) {
            labelUnits.getOrPut(label) { mutableSetOf() }.add(unit)
        }
    }

    /**
     * Resolve a name referenced from assembly text or an instruction to the unit-owning
     * symbol that defines it, or null when nothing defines it. Names may point at a parent
     * symbol of a nested data label ("a.b._data"), or be unprefixed and relative to the
     * enclosing noSymbolPrefixing (library) block ("jsr MOVFM" inside the floats block).
     * Resolution tries the name itself, then progressively shorter dotted prefixes,
     * then the name prefixed with the block label.
     */    private fun resolveDefinition(name: String, blockLabel: String?): PruneUnit? {
        var candidate = name
        while(true) {
            labelUnits[candidate]?.firstOrNull()?.let { return it }
            asmDefUnits[candidate]?.firstOrNull()?.let { return it }
            val dot = candidate.lastIndexOf('.')
            if(dot < 0)
                break
            candidate = candidate.substring(0, dot)
        }
        if(blockLabel != null) {
            labelUnits["$blockLabel.$name"]?.firstOrNull()?.let { return it }
            asmDefUnits["$blockLabel.$name"]?.firstOrNull()?.let { return it }
        }
        return null
    }

    private fun markReferencedName(name: String, blockLabel: String?, mark: (PruneUnit) -> Unit) {
        resolveDefinition(name, blockLabel)?.let(mark)
    }

    private fun staticInitRefs(): Sequence<String> = sequence {
        irprog.st.allVariables()
            .filter { !it.uninitialized }
            .forEach { variable ->
                val initValue = variable.initializationValue
                if(initValue is IRVariableInitializer.Array) {
                    initValue.elements
                        .filterIsInstance<IRStSymbolicReference.Symbol>()
                        .forEach { yield(it.name) }
                }
            }
        irprog.st.allStructInstances()
            .flatMap { instance -> instance.values.asSequence().map { it.value } }
            .filterIsInstance<IRStSymbolicReference.Symbol>()
            .forEach { yield(it.name) }
    }

    private fun computeReachable(): Set<PruneUnit> {
        val reachable = mutableSetOf<PruneUnit>()
        val queue = ArrayDeque<PruneUnit>()
        fun mark(unit: PruneUnit) {
            if(reachable.add(unit))
                queue.add(unit)
        }

        entrypointNames.forEach { name -> labelUnits[name]?.forEach(::mark) }
        mark(globalUnit)
        // the chunk the global initializers fall through into is executed at startup,
        // so it is live even when nothing else references it
        irprog.globalInits.next?.let { next -> chunkUnits[next]?.let(::mark) }
        jumpTableUnits.forEach(::mark)
        forcedUnits.forEach(::mark)
        topLevelNonLibraryUnits.forEach(::mark)
        staticInitRefs().forEach { markReferencedName(it, null, ::mark) }
        // Assembler aliases are emitted unconditionally and can hide references to code labels.
        irprog.asmSymbols.values.asSequence()
            .flatMap { StripUnusedScanner.referencedTokens(it).asSequence() }
            .forEach { markReferencedName(it, null, ::mark) }
        irprog.options.compTarget.stripUnusedHiddenRoots.forEach { markReferencedName(it, null, ::mark) }

        while(queue.isNotEmpty()) {
            val unit = queue.removeFirst()
            val blockLabel = when(unit) {
                is PruneUnit.Sub -> unit.block.label
                is PruneUnit.AsmSub -> unit.block.label
                is PruneUnit.TopChunk -> unit.block.label
                is PruneUnit.Global -> null
            }
            forEachChunkInUnit(unit) { chunk ->
                if(chunk is IRCodeChunk) {
                    chunk.instructions.forEach { instr ->
                        collectInstructionRefs(instr) { name -> markReferencedName(name, blockLabel, ::mark) }
                    }
                } else if(chunk is IRInlineAsmChunk) {
                    StripUnusedScanner.referencedTokens(chunk.assembly).forEach { token ->
                        markReferencedName(token, blockLabel, ::mark)
                    }
                }
                if(unit !is PruneUnit.Global) {
                    chunk.next?.let { next -> chunkUnits[next]?.let(::mark) }
                }
            }
        }
        return reachable
    }

    private fun forEachChunkInUnit(unit: PruneUnit, action: (IRCodeChunkBase) -> Unit) {
        when(unit) {
            is PruneUnit.Sub -> unit.sub.chunks.forEach { it.forEachChunkRecursive(action) }
            is PruneUnit.AsmSub -> unit.asmSub.asmChunk.forEachChunkRecursive(action)
            is PruneUnit.TopChunk -> unit.chunk.forEachChunkRecursive(action)
            is PruneUnit.Global -> irprog.globalInits.forEachChunkRecursive(action)
        }
    }

    private fun parameterSymbolName(insn: IRInstruction, name: String): String {
        if(irprog.st.lookup(name) != null)
            return name
        val label = insn.labelTarget
        if(label != null) {
            val prefixed = "$label.$name"
            if(irprog.st.lookup(prefixed) != null)
                return prefixed
        }
        return name
    }

    private fun collectInstructionRefs(insn: IRInstruction, add: (String) -> Unit) {
        insn.memory?.symbolName?.let(add)
        (insn.immediate as? ImmediateOperand.SymbolAddress)?.let { add(it.symbol) }
        (insn.target as? CodeReference.Label)?.let { add(it.name) }
        val site = insn.callSite
        if(site != null) {
            (site.codeReference as? CodeReference.Label)?.let { add(it.name) }
            val target = site.target
            if(target is CallTarget.AmigaLibrary && target.name != null)
                add(target.name!!)
            for(arg in site.arguments) {
                if(arg.source is ImmediateCallSource) {
                    (arg.immediateSource as? ImmediateOperand.SymbolAddress)?.let { add(it.symbol) }
                }
                val loc = arg.location
                if(loc is CallLocation.ParameterMemory && loc.name.isNotEmpty())
                    add(parameterSymbolName(insn, loc.name))
            }
            for(result in site.results) {
                val loc = result.location
                if(loc is CallLocation.ParameterMemory && loc.name.isNotEmpty())
                    add(parameterSymbolName(insn, loc.name))
            }
        }
    }

    private fun removeUnreachable(reachable: Set<PruneUnit>): Int {
        var numRemoved = 0
        for(block in irprog.blocks) {
            if(block.options.forceOutput || block.options.address != null)
                continue
            val iterator = block.children.iterator()
            while(iterator.hasNext()) {
                val child = iterator.next()
                val unit: PruneUnit? = when(child) {
                    is IRSubroutine -> subUnits[child]
                    is IRAsmSubroutine -> asmSubUnits[child]
                    is IRCodeChunkBase -> if(block.library) chunkUnits[child] else null
                }
                if(unit != null && unit !in reachable) {
                    iterator.remove()
                    numRemoved++
                }
            }
        }
        return numRemoved
    }

    private fun validateReferences(reachable: Set<PruneUnit>) {
        val remainingCodeLabels = mutableSetOf<String>()
        val remainingAsmDefs = mutableSetOf<String>()

        fun collectChunk(chunk: IRCodeChunkBase) {
            chunk.forEachChunkRecursive { c ->
                c.label?.let { remainingCodeLabels += it }
                if(c is IRInlineAsmChunk)
                    remainingAsmDefs += StripUnusedScanner.definedSymbols(c.assembly)
            }
        }

        collectChunk(irprog.globalInits)
        irprog.blocks.forEach { block ->
            block.children.forEach { child ->
                when(child) {
                    is IRSubroutine -> {
                        remainingCodeLabels += child.label
                        child.chunks.forEach { collectChunk(it) }
                    }
                    is IRAsmSubroutine -> {
                        remainingCodeLabels += child.label
                        collectChunk(child.asmChunk)
                    }
                    is IRCodeChunkBase -> collectChunk(child)
                }
            }
        }

        // split word arrays exist in the symbol table under their base name only; the _lsb/_msb
        // halves are synthesized by the IR writer and referenced directly by instructions
        val stNames = irprog.st.allNames() + irprog.st.allVariables()
            .filter { it.dt.isSplitWordArray(irprog.options.compTarget) }
            .flatMap { sequenceOf("${it.name}_lsb", "${it.name}_msb") }
        val knownNames = HashSet<String>()
        knownNames += stNames
        knownNames += irprog.blocks.map { it.label }
        knownNames += irprog.asmSymbols.keys
        knownNames += remainingCodeLabels
        knownNames += remainingAsmDefs

        val dangling = sortedSetOf<String>()

        fun checkChunk(chunk: IRCodeChunkBase, blockLabel: String?) {
            chunk.forEachChunkRecursive { c ->
                if(c is IRCodeChunk) {
                    c.instructions.forEach { insn ->
                        collectInstructionRefs(insn) { name ->
                            if(name !in knownNames)
                                dangling += name
                        }
                    }
                } else if(c is IRInlineAsmChunk) {
                    StripUnusedScanner.referencedTokens(c.assembly).forEach { token ->
                        // the token must resolve to a definition that still exists after pruning;
                        // unresolved tokens are mnemonics/directives/variables and are ignored
                        val resolved = resolveDefinition(token, blockLabel)
                        if(resolved != null && resolved !in reachable)
                            dangling += token
                    }
                }
            }
        }

        checkChunk(irprog.globalInits, null)
        irprog.blocks.forEach { block ->
            block.children.forEach { child ->
                when(child) {
                    is IRSubroutine -> child.chunks.forEach { checkChunk(it, block.label) }
                    is IRAsmSubroutine -> checkChunk(child.asmChunk, block.label)
                    is IRCodeChunkBase -> checkChunk(child, block.label)
                }
            }
        }

        if(dangling.isNotEmpty()) {
            errors.err("internal error: unused code pruning left dangling reference(s): ${dangling.joinToString(", ")}", Position.DUMMY)
            errors.report()
        }
    }
}
