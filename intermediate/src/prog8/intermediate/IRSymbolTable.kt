package prog8.intermediate

import prog8.code.PROG8_CONTAINER_MODULES
import prog8.code.SymbolNames
import prog8.code.core.*


// In the Intermediate Representation, all nesting has been removed.
// So the symbol table is just a big flat mapping of (scoped)name to node.
// We define a stripped down symbol table for use in the IR phase only, rather than reuse the codegen symboltable

class IRSymbolTable {
    private val table = mutableMapOf<String, IRStNode>()
    private val asmSymbols = mutableMapOf<String, String>()

    fun allConstants(): Sequence<IRStConstant> =
        table.asSequence().map { it.value }.filterIsInstance<IRStConstant>()

    fun allVariables(): Sequence<IRStStaticVariable> =
        table.asSequence().map { it.value }.filterIsInstance<IRStStaticVariable>()

    fun allMemMappedVariables(): Sequence<IRStMemVar> =
        table.asSequence().map { it.value }.filterIsInstance<IRStMemVar>()

    fun allMemorySlabs(): Sequence<IRStMemorySlab> =
        table.asSequence().map { it.value }.filterIsInstance<IRStMemorySlab>()

    fun allStructInstances(): Sequence<IRStStructInstance> =
        table.asSequence().map { it.value }.filterIsInstance<IRStStructInstance>()

    fun allStructDefs(): Sequence<IRStStructDef> =
        table.asSequence().map { it.value }.filterIsInstance<IRStStructDef>()

    /**
     * Names of struct instances that are used as raw bytes inside inline struct-value
     * arrays. These instances should not be emitted as standalone data or allocated
     * separately because the array variable already contains their bytes.
     */
    fun inlineStructArrayInstanceNames(): Set<String> =
        allVariables()
            .filter { it.dt.base == BaseDataType.ARRAY && it.dt.sub == BaseDataType.STRUCT_INSTANCE }
            .flatMap { v -> (v.initializationValue as? IRVariableInitializer.Array)?.elements.orEmpty() }
            .mapNotNull { (it as? IRStSymbolicReference.Symbol)?.name?.removePrefix("@") }
            .toSet()

    fun lookup(name: String): IRStNode? = table[name]

    fun allNames(): Set<String> = table.keys

    fun add(node: IRStNode) {
        table[node.name] = node
    }

    fun addAsmSymbol(name: String, value: String) {
        asmSymbols[name] = value
    }

    fun getAsmSymbols(): Map<String, String> = asmSymbols

    fun removeTree(label: String) {
        val prefix = "$label."
        val vars = table.filter { it.key.startsWith(prefix) }
        vars.forEach {
            // check if attempt is made to delete fixed modules, if so, refuse that.
            if(!PROG8_CONTAINER_MODULES.any { containername -> it.key.startsWith(containername)})
                table.remove(it.key)
        }
    }

    fun stripAllPrefixes() {
        val entries = table.entries.toList()
        for((name, node) in entries) {
            val stripped = SymbolNames.stripPrefixes(name)
            if(stripped != name) {
                table.remove(name)
                node.name = stripped
                table[stripped] = node
            }
        }
    }

    fun validate() {
        require(table.all { it.key == it.value.name })
    }

    fun removeIfExists(labelSymbol: String) {
        table.remove(labelSymbol)
    }
}


enum class IRStNodeType {
    STATICVAR,
    MEMVAR,
    MEMORYSLAB,
    CONST,
    STRUCT,
    STRUCTINSTANCE
}

open class IRStNode(var name: String, val type: IRStNodeType)

class IRStMemVar(name: String,
                 val dt: DataType,
                 val address: UInt,
                 val length: UInt?,             // for arrays: the number of elements, for strings: number of characters *including* the terminating 0-byte
                 val readonly: Boolean = false
               ) :  IRStNode(name, IRStNodeType.MEMVAR) {
    init {
        require(!dt.isString)
    }

    val typeString: String = dt.irTypeString(length)
}

class IRStMemorySlab(
    name: String,
    val size: UInt,
    val align: UInt
):  IRStNode(name, IRStNodeType.MEMORYSLAB)


class IRStConstant(name: String, val dt: DataType, val value: Double?, val memorySlabName: String? = null, val noPrefix: Boolean = false) : IRStNode(name, IRStNodeType.CONST) {
    val typeString: String = dt.irTypeString(null)
}

/**
 * The initialization value for a static variable.
 * Replaces the previous parallel nullable properties (numericValue, stringValue, arrayValue).
 */
sealed class IRVariableInitializer {
    data class Numeric(val value: Double) : IRVariableInitializer()
    data class Str(val text: String, val encoding: Encoding) : IRVariableInitializer()
    data class Array(val elements: IRStArray) : IRVariableInitializer()
}

class IRStStaticVariable(name: String,
                       val dt: DataType,
                       val initializationValue: IRVariableInitializer?,
                       val length: UInt?,            // for arrays: the number of elements, for strings: number of characters *including* the terminating 0-byte
                       val zpwish: ZeropageWish,    // used in the variable allocator
                       val align: UInt,
                       val dirty: Boolean,
                       val inBss: Boolean = false,   // variable should be placed in BSS (RAM), not inline with code
                       val readonly: Boolean = false, // variable should be treated as read-only
                       val shared: Boolean = false,   // the @shared tag: keep the variable in program-static storage
                       val position: Position = Position.DUMMY
) : IRStNode(name, IRStNodeType.STATICVAR) {
    init {
        if(align > 0u) {
            require(dt.isString || dt.isArray)
            require(zpwish != ZeropageWish.REQUIRE_ZEROPAGE && zpwish != ZeropageWish.PREFER_ZEROPAGE)
        }
    }

    val uninitialized: Boolean
        get() = initializationValue == null

    val typeString: String = dt.irTypeString(length)
}

/**
 * A symbolic reference that can be resolved at runtime or assembly time.
 * Used for array initializer values and struct initialization.
 */
sealed class IRStSymbolicReference {
    data class BoolValue(val value: Boolean) : IRStSymbolicReference()
    data class Numeric(val value: Double) : IRStSymbolicReference()
    data class Symbol(val name: String) : IRStSymbolicReference() {
        init {
            require('.' in name) { "symbol name must be a scoped name" }
        }
    }
}

class IRStStructDef(name: String, val fields: List<IRStStructField>, val size: UInt, val isUnion: Boolean = false): IRStNode(name, IRStNodeType.STRUCT)

data class IRStStructField(val type: DataType, val name: String, val arraySize: Int? = null) 

class IRStStructInstance(name: String, val structName: String, val values: List<IRStructInitValue>, val size: UInt): IRStNode(name, IRStNodeType.STRUCTINSTANCE) {
    init {
        require('.' in structName) { "structName must be a scoped name" }
    }
}

class IRStructInitValue(val dt: BaseDataType, val value: IRStSymbolicReference)

typealias IRStArray = List<IRStSymbolicReference>
