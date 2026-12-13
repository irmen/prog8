package prog8.intermediate

import prog8.code.core.*
import prog8.code.source.ImportFileSystem
import java.nio.file.Path
import javax.xml.stream.XMLOutputFactory
import javax.xml.stream.XMLStreamWriter
import kotlin.io.path.absolute
import kotlin.io.path.bufferedWriter

private const val StMemorySlabBlockName = "prog8_slabs"

/**
 * Converts [IRStSymbolicReference] instances to IR XML text representation.
 * Used for serializing array initializers and struct field values.
 */
private object IRStSymbolicReferenceXml {
    fun formatForArray(ref: IRStSymbolicReference, floats: Boolean): String = when(ref) {
        is IRStSymbolicReference.BoolValue -> if(ref.value) "1" else "0"
        is IRStSymbolicReference.Numeric -> if(floats) ref.value.toString() else ref.value.toInt().toHex()
        is IRStSymbolicReference.Symbol -> "@${ref.name}"
    }

    fun formatLsb(ref: IRStSymbolicReference): String = when(ref) {
        is IRStSymbolicReference.Numeric -> (ref.value.toInt() and 255).toHex()
        is IRStSymbolicReference.Symbol -> "@<${ref.name}"
        is IRStSymbolicReference.BoolValue -> throw InternalCompilerException("bool in word array")
    }

    fun formatMsb(ref: IRStSymbolicReference): String = when(ref) {
        is IRStSymbolicReference.Numeric -> (ref.value.toInt() shr 8).toHex()
        is IRStSymbolicReference.Symbol -> "@>${ref.name}"
        is IRStSymbolicReference.BoolValue -> throw InternalCompilerException("bool in word array")
    }

    fun formatForStructField(ref: IRStSymbolicReference, dt: DataType): String = when(ref) {
        is IRStSymbolicReference.BoolValue -> if(ref.value) "1" else "0"
        is IRStSymbolicReference.Numeric -> if(dt.isFloat) ref.value.toString() else ref.value.toInt().toHex()
        is IRStSymbolicReference.Symbol -> "@${ref.name}"
    }
}


class IRFileWriter(private val irProgram: IRProgram, outfileOverride: Path?) {
    private val outfile = outfileOverride ?: OutputFiles.of(irProgram.options, irProgram.name).ir()
    private val out = outfile.bufferedWriter(charset=Charsets.UTF_8)
    private val xml = XMLOutputFactory.newInstance().createXMLStreamWriter(out)
    private var numChunks = 0
    private var numInstr = 0

    private fun emitLine(text: String) {
        xml.writeCharacters(text)
        xml.writeCharacters("\n")
    }

    fun write(): Path {
        if(!irProgram.options.quiet)
            println("Writing intermediate representation to $outfile")

        xml.writeStartDocument("utf-8", "1.0")
        xml.writeEndDocument()
        xml.writeCharacters("\n")
        xml.writeStartElement("PROGRAM")
        xml.writeAttribute("NAME", irProgram.name)
        xml.writeAttribute("COMPILERVERSION", irProgram.options.compilerVersion.version)
        xml.writeAttribute("IRFORMAT", IR_FORMAT_VERSION.toString())
        xml.writeCharacters("\n")
        writeOptions()
        writeAsmSymbols()
        writeVariables()
        xml.writeStartElement("INITGLOBALS")
        xml.writeCharacters("\n")
        writeCodeChunk(irProgram.globalInits)
        xml.writeEndElement()
        xml.writeCharacters("\n\n")
        writeBlocks()
        xml.writeEndElement()
        xml.writeCharacters("\n")
        xml.close()
        out.close()

        val used = irProgram.registersUsed()
        val numberUsed = (used.readRegs.keys + used.writeRegs.keys).size
        if(!irProgram.options.quiet && !irProgram.options.asmQuiet)
            println("($numInstr instructions in $numChunks chunks, $numberUsed registers)")
        return outfile
    }

    private fun writeAsmSymbols() {
        xml.writeStartElement("ASMSYMBOLS")
        xml.writeCharacters("\n")
        irProgram.asmSymbols.forEach { (name, value) -> emitLine("$name=$value")}
        xml.writeEndElement()
        xml.writeCharacters("\n")
    }

    private fun writeBlocks() {
        irProgram.blocks.forEach { block ->
            xml.writeStartElement("BLOCK")
            xml.writeAttribute("NAME", block.label)
            xml.writeAttribute("ADDRESS", block.options.address?.toHex() ?: "")
            if(block.options.forceOutput) xml.writeAttribute("FORCEOUTPUT", "true")
            if(block.options.noSymbolPrefixing) xml.writeAttribute("NOPREFIXING", "true")
            if(block.options.veraFxMuls) xml.writeAttribute("VERAFXMULS", "true")
            if(block.options.ignoreUnused) xml.writeAttribute("IGNOREUNUSED", "true")
            if(block.options.amigaChipram) xml.writeAttribute("AMIGACHIPRAM", "true")
            xml.writeAttribute("LIBRARY", block.library.toString())
            xml.writeAttribute("POS", block.position.toString())
            xml.writeCharacters("\n")
            block.children.forEach { child ->
                when(child) {
                    is IRAsmSubroutine -> {
                        val clobbers = child.clobbers.joinToString(",")
                        val returns = child.returns.joinToString(",") { ret ->
                            if (ret.reg.registerOrPair != null) "${ret.reg.registerOrPair}:${ret.dt.irTypeString(null)}"
                            else "${ret.reg.statusflag}:${ret.dt.irTypeString(null)}"
                        }
                        xml.writeStartElement("ASMSUB")
                        xml.writeAttribute("NAME", child.label)
                        xml.writeAttribute("ADDRESS", child.address?.toHex() ?: "")
                        xml.writeAttribute("CLOBBERS", clobbers)
                        if(child.clobbersDeclared) xml.writeAttribute("CLOBBERSDECLARED", "true")
                        xml.writeAttribute("RETURNS", returns)
                        xml.writeAttribute("POS", child.position.toString())
                        xml.writeAttribute("INLINE", child.isInline.toString())
                        xml.writeCharacters("\n")
                        xml.writeStartElement("ASMPARAMS")
                        xml.writeCharacters("\n")
                        child.parameters.forEach { ret ->
                            val reg = if(ret.reg.registerOrPair!=null) ret.reg.registerOrPair.toString()
                            else ret.reg.statusflag.toString()
                            emitLine("${ret.dt.toString().lowercase()} $reg")
                        }
                        xml.writeEndElement()
                        xml.writeCharacters("\n")
                        writeInlineAsm(child.asmChunk)
                        xml.writeEndElement()
                        xml.writeCharacters("\n\n")
                    }
                    is IRCodeChunk -> writeCodeChunk(child)
                    is IRInlineAsmChunk -> writeInlineAsm(child)
                    is IRInlineBinaryChunk -> writeInlineBytes(child)
                    is IRLoopChunk -> writeLoopChunk(child)
                    is IRSubroutine -> {
                        xml.writeStartElement("SUB")
                        xml.writeAttribute("NAME", child.label)
                        xml.writeAttribute("RETURNS", child.returns.joinToString(",") { it.irTypeString(null).lowercase() })
                        xml.writeAttribute("POS", child.position.toString())
                        if (child.frameSize != 0)
                            xml.writeAttribute("FRAMESIZE", child.frameSize.toString())
                        if (child.incomingSize != 0)
                            xml.writeAttribute("INCOMING", child.incomingSize.toString())
                        if (child.frameVregSlots.isNotEmpty())
                            xml.writeAttribute("VREGSLOTS", child.frameVregSlots.entries.joinToString(",") { "${it.key}:${it.value}" })
                        if (child.noframe)
                            xml.writeAttribute("NOFRAME", "true")
                        if (child.framePointerOmitted)
                            xml.writeAttribute("OMITFP", "true")
                        xml.writeCharacters("\n")
                        xml.writeStartElement("PARAMS")
                        xml.writeCharacters("\n")
                        child.parameters.forEach { param -> emitLine("${param.dt.irTypeString(null)} ${param.name}") }
                        xml.writeEndElement()
                        xml.writeCharacters("\n")
                        child.chunks.forEach { chunk ->
                            numChunks++
                            when (chunk) {
                                is IRInlineAsmChunk -> writeInlineAsm(chunk)
                                is IRInlineBinaryChunk -> writeInlineBytes(chunk)
                                is IRCodeChunk -> writeCodeChunk(chunk)
                                is IRLoopChunk -> writeLoopChunk(chunk)
                            }
                        }
                        xml.writeEndElement()
                        xml.writeCharacters("\n\n")
                    }
                }
            }
            xml.writeEndElement()
            xml.writeCharacters("\n\n")
        }
    }

    private fun writeCodeChunk(chunk: IRCodeChunk) {
        val usedRegs = chunk.usedRegisters()
        val regs = StringBuilder()
        val intRead = usedRegs.intRegsRead.toSortedMap()
        val intWritten = usedRegs.intRegsWritten.toSortedMap()
        val floatRead = usedRegs.floatRegsRead.toSortedMap()
        val floatWritten = usedRegs.floatRegsWritten.toSortedMap()
        if(intRead.any() || intWritten.any()) {
            regs.append("\nINT REGS:\n")
            if (intRead.any())
                regs.append(" read: ${intRead.map { (reg, amount) -> "$reg=${amount}" }}\n")
            if (intWritten.any())
                regs.append(" write: ${intWritten.map { (reg, amount) -> "$reg=${amount}" }}\n")
            regs.append(" types:\n")
            for ((regnum, type) in usedRegs.intRegsTypes.toSortedMap()) {
                regs.append("  $regnum -> $type\n")
            }
        }
        if(floatRead.any() || floatWritten.any()) {
            regs.append("\nFP REGS:\n")
            if(floatRead.any())
                regs.append(" read: ${floatRead.map { (reg, amount) -> "fr${reg.value}=${amount}" }}\n")
            if(floatWritten.any())
                regs.append(" write: ${floatWritten.map { (reg, amount) -> "fr${reg.value}=${amount}" }}\n")
        }

        xml.writeStartElement("CHUNK")
        chunk.label?.let { xml.writeAttribute("LABEL", it) }
        if (chunk.isJumpTable) xml.writeAttribute("JUMPTABLE", "true")

        // xml.writeAttribute("used-registers", chunk.usedRegisters().toString())
        xml.writeStartElement("REGS")
        xml.writeCData(regs.toString())
        xml.writeEndElement()
        writeSourcelines(xml, chunk)
        xml.writeStartElement("CODE")
        xml.writeCharacters("\n")
        chunk.instructions.forEach { instr ->
            numInstr++
            xml.writeCharacters(instr.toString())
            xml.writeCharacters("\n")
        }
        xml.writeEndElement()
        xml.writeEndElement()
        xml.writeCharacters("\n")
    }

    private fun writeLoopChunk(loop: IRLoopChunk) {
        xml.writeStartElement("LOOP")
        xml.writeAttribute("LABEL", loop.label!!)
        xml.writeAttribute("TRIP", loop.trip.toString())
        xml.writeCharacters("\n")
        loop.body.forEach { chunk ->
            numChunks++
            when(chunk) {
                is IRInlineAsmChunk -> writeInlineAsm(chunk)
                is IRInlineBinaryChunk -> writeInlineBytes(chunk)
                is IRCodeChunk -> writeCodeChunk(chunk)
                is IRLoopChunk -> writeLoopChunk(chunk)
            }
        }
        xml.writeEndElement()
        xml.writeCharacters("\n")
    }

    private fun writeSourcelines(xml: XMLStreamWriter, code: IRCodeChunk) {
        if(irProgram.options.includeSourcelines) {
            if(code.sourceLinesPositions.any {it !== Position.DUMMY}) {
                xml.writeStartElement("P8SRC")
                val sourceTxt = StringBuilder("\n")
                code.sourceLinesPositions
                    .asSequence()
                    .filter { it !== Position.DUMMY }
                    .sortedBy { it.line }
                    .forEach { pos ->
                        val line = ImportFileSystem.retrieveSourceLine(pos)
                        sourceTxt.append("$pos  $line\n")
                    }
                xml.writeCData(sourceTxt.toString())
                xml.writeEndElement()
            }
        }
    }

    private fun writeInlineBytes(chunk: IRInlineBinaryChunk) {
        xml.writeStartElement("BYTES")
        chunk.label?.let { xml.writeAttribute("LABEL", it) }
        chunk.sourceFile?.let { xml.writeAttribute("FILE", it.toString()) }
        chunk.sourceOffset?.let { xml.writeAttribute("OFFSET", it.toString()) }
        chunk.sourceLength?.let { xml.writeAttribute("LENGTH", it.toString()) }
        chunk.data.withIndex().forEach {(index, byte) ->
            xml.writeCharacters(byte.toString(16).padStart(2,'0'))
            if(index and 63 == 63 && index < chunk.data.size-1)
                xml.writeCharacters("\n")
        }
        xml.writeEndElement()
        xml.writeCharacters("\n")
    }

    private fun writeInlineAsm(chunk: IRInlineAsmChunk) {
        xml.writeStartElement("ASM")
        chunk.label?.let { xml.writeAttribute("LABEL", it) }
        xml.writeAttribute("IR", chunk.isIR.toString())
        xml.writeCharacters("\n")
        xml.writeCharacters(chunk.assembly)
        xml.writeEndElement()
        xml.writeCharacters("\n")
    }

    private fun writeOptions() {
        xml.writeStartElement("OPTIONS")
        xml.writeCharacters("\n")
        emitLine("compTarget=${irProgram.options.compTarget.name}")
        emitLine("output=${irProgram.options.output}")
        emitLine("launcher=${irProgram.options.launcher}")
        emitLine("zeropage=${irProgram.options.zeropage}")
        for(range in irProgram.options.zpReserved) {
            emitLine("zpReserved=${range.first},${range.last}")
        }
        for(range in irProgram.options.zpAllowed) {
            emitLine("zpAllowed=${range.first},${range.last}")
        }
        emitLine("loadAddress=${irProgram.options.loadAddress.toHex()}")
        emitLine("memtop=${irProgram.options.memtopAddress.toHex()}")
        emitLine("optimize=${irProgram.options.optimize}")
        emitLine("romable=${irProgram.options.romable}")
        emitLine("noSysInit=${irProgram.options.noSysInit}")
        emitLine("outputDir=${irProgram.options.outputDir.absolute()}")
        // emit only when set (older readers throw on unknown OPTION keys) and it must be absolute:
        // standalone codegen tools resolve the recorded path against their own cwd
        irProgram.options.outputFile?.let { emitLine("outputFile=${it.absolute()}") }
        xml.writeEndElement()
        xml.writeCharacters("\n\n")
    }

    private fun initArrayInXml(array: IRStArray, floats: Boolean): String =
        array.joinToString(",") { IRStSymbolicReferenceXml.formatForArray(it, floats) }

    private fun writeVariables() {
        xml.writeStartElement("VARS")
        xml.writeCharacters("\n")
        writeNoInitVariables()
        writeInitializedVariables()
        writeStructInstancesNoInit()
        writeStructInstances()
        writeStructDefs()
        writeConstants()
        writeMemoryMappedVariables()
        writeMemorySlabs()
        xml.writeEndElement()
        xml.writeCharacters("\n")
    }

    private fun writeNoInitVar(variable: IRStStaticVariable) {
        val pname = variable.name
        if(variable.dt.isSplitWordArray(irProgram.options.compTarget)) {
            emitLine(buildString {
                append("ubyte[${variable.length}] ${pname}_lsb zp=${variable.zpwish} split=true")
                if(variable.align!=0u) append(" align=${variable.align}")
                if(variable.shared) append(" shared=true")
                if(variable.readonly) append(" readonly=true")
            })
            emitLine("ubyte[${variable.length}] ${pname}_msb zp=${variable.zpwish} split=true")
        } else {
            emitLine(buildString {
                append("${variable.typeString} $pname zp=${variable.zpwish}")
                if(variable.align!=0u) append(" align=${variable.align}")
                if(variable.shared) append(" shared=true")
                if(variable.readonly) append(" readonly=true")
            })
        }
    }

    private fun writeNoInitVars(segmentname: String, variables: List<IRStStaticVariable>) {
        xml.writeStartElement(segmentname)
        xml.writeCharacters("\n")
        val (noinitNotAligned, noinitAligned) = variables.partition { it.align==0u || it.align==1u }
        for (variable in noinitNotAligned) {
            writeNoInitVar(variable)
        }
        for (variable in noinitAligned.sortedBy { it.align }) {
            writeNoInitVar(variable)
        }
        xml.writeEndElement()
        xml.writeCharacters("\n")
    }

    private fun writeNoInitVariables() {
        val (variablesNoInit, _) = irProgram.st.allVariables().partition { it.uninitialized }
        val (dirtyvars, cleanvars) = variablesNoInit.partition { it.dirty }
        writeNoInitVars("NOINITCLEAN", cleanvars)
        writeNoInitVars("NOINITDIRTY", dirtyvars)
    }

    private fun writeInitializedVariables() {
        xml.writeStartElement("INIT")
        xml.writeCharacters("\n")
        val (_, variablesWithInit) = irProgram.st.allVariables().partition { it.uninitialized }
        val (initNotAligned, initAligned) = variablesWithInit.partition { it.align==0u || it.align==1u }
        for (variable in initNotAligned) {
            writeVarWithInit(variable)
        }
        for (variable in initAligned.sortedBy { it.align }) {
            writeVarWithInit(variable)
        }
        xml.writeEndElement()
        xml.writeCharacters("\n")
    }

    private fun writeVarWithInit(variable: IRStStaticVariable) {
        if(variable.dt.isSplitWordArray(irProgram.options.compTarget)) {
            writeSplitWordArrayVariable(variable)
        } else {
            writeRegularVariableWithInit(variable)
        }
    }

    private fun writeSplitWordArrayVariable(variable: IRStStaticVariable) {
        val lsbValue: String
        val msbValue: String
        if(variable.initializationValue is IRVariableInitializer.Array) {
            lsbValue = variable.initializationValue.elements.joinToString(",") { elt ->
                IRStSymbolicReferenceXml.formatLsb(elt)
            }
            msbValue = variable.initializationValue.elements.joinToString(",") { elt ->
                IRStSymbolicReferenceXml.formatMsb(elt)
            }
        } else {
            lsbValue = ""
            msbValue = ""
        }
        emitLine(buildString {
            append("ubyte[${variable.length}] ${variable.name}_lsb=$lsbValue zp=${variable.zpwish} split=true")
            if(variable.align!=0u) append(" align=${variable.align}")
            if(variable.inBss) append(" inBss=true")
            if(variable.shared) append(" shared=true")
            if(variable.readonly) append(" readonly=true")
        })
        emitLine("ubyte[${variable.length}] ${variable.name}_msb=$msbValue zp=${variable.zpwish} split=true")
    }

    private fun writeRegularVariableWithInit(variable: IRStStaticVariable) {
        val dt = variable.dt
        val initValue = variable.initializationValue
        val value: String = when {
            dt.isBool -> (initValue as? IRVariableInitializer.Numeric)?.value?.toInt()?.toString() ?: ""
            dt.isFloat -> (initValue as? IRVariableInitializer.Numeric)?.value?.toString() ?: ""
            dt.isInteger || dt.isPointer -> {
                val num = (initValue as? IRVariableInitializer.Numeric)?.value
                if (num != null) {
                    if (dt.base == BaseDataType.LONG)
                        num.toLong().toHex()
                    else
                        num.toInt().toHex()
                } else {
                    ""
                }
            }
            dt.isString -> {
                val strInit = initValue as? IRVariableInitializer.Str
                    ?: error("String variable missing initialization value")
                val encoded = irProgram.encoding.encodeString(strInit.text, strInit.encoding) + listOf(0u)
                encoded.joinToString(",") { it.toInt().toString() }
            }
            dt.isFloatArray -> {
                if(initValue is IRVariableInitializer.Array) {
                    initArrayInXml(initValue.elements, true)
                } else {
                    ""     // array will be zero'd out at program start
                }
            }
            dt.isArray -> {
                if(initValue is IRVariableInitializer.Array) {
                    initArrayInXml(initValue.elements, false)
                } else {
                    ""     // array will be zero'd out at program start
                }
            }
            else -> throw InternalCompilerException("weird dt $dt")
        }
        emitLine(buildString {
            append("${variable.typeString} ${variable.name}=$value zp=${variable.zpwish}")
            if(variable.align!=0u) append(" align=${variable.align}")
            if(variable.inBss) append(" inBss=true")
            if(variable.shared) append(" shared=true")
            if(variable.readonly) append(" readonly=true")
        })
    }

    private fun writeStructInstancesNoInit() {
        val (instancesNoInit, _) = irProgram.st.allStructInstances().partition { it.values.isEmpty() }
        xml.writeStartElement("STRUCTINSTANCESNOINIT")
        xml.writeCharacters("\n")
        for (instance in instancesNoInit) {
            val struct = irProgram.st.lookup(instance.structName) as IRStStructDef
            require(struct.size == instance.size)
            emitLine("${instance.structName} ${instance.name} size=${instance.size}")
        }
        xml.writeEndElement()
        xml.writeCharacters("\n")
    }

    private fun writeStructInstances() {
        val (_, instances) = irProgram.st.allStructInstances().partition { it.values.isEmpty() }
        xml.writeStartElement("STRUCTINSTANCES")
        xml.writeCharacters("\n")
        for (instance in instances) {
            val struct = irProgram.st.lookup(instance.structName) as IRStStructDef
            require(struct.size == instance.size)
            val expectedValues = struct.fields.sumOf { it.arraySize ?: 1 }
            require(expectedValues == instance.values.size)
            emitLine(buildString {
                append("${instance.structName} ${instance.name} size=${instance.size} values=")
                val expandedTypes = struct.fields.flatMap { field ->
                    val arraySz = field.arraySize
                    if(arraySz!=null)
                        List(arraySz) { DataType.forDt(field.type.sub!!) }
                    else
                        listOf(field.type)
                }
                val values = expandedTypes.zip(instance.values).map {(dt, value) ->
                    val valuestr = IRStSymbolicReferenceXml.formatForStructField(value.value, dt)
                    dt to valuestr
                }
                append(values.joinToString(",") { "${it.first}:${it.second}" })
            })
        }
        xml.writeEndElement()
        xml.writeCharacters("\n")
    }

    private fun writeStructDefs() {
        val defs = irProgram.st.allStructDefs()
        xml.writeStartElement("STRUCTDEFS")
        xml.writeCharacters("\n")
        for (def in defs) {
            val fields = def.fields.joinToString(";") { "${it.type.irTypeString(it.arraySize?.toUInt())} ${it.name}" }
            val unionFlag = if(def.isUnion) " union=true" else ""
            emitLine("${def.name} size=${def.size} fields=${fields}${unionFlag}")
        }
        xml.writeEndElement()
        xml.writeCharacters("\n")
    }

    private fun writeConstants() {
        xml.writeStartElement("CONSTANTS")
        xml.writeCharacters("\n")
        for (constant in irProgram.st.allConstants()) {
            writeConstant(constant)
        }
        xml.writeEndElement()
        xml.writeCharacters("\n")
    }

    private fun writeConstant(constant: IRStConstant) {
        val dt = constant.dt
        val value: String = when {
            dt.isBool -> constant.value?.toInt()?.toString() ?: ""
            dt.isFloat -> constant.value?.toString() ?: ""
            dt.isInteger || dt.isPointer -> {
                if (constant.value != null) {
                    if (dt.base == BaseDataType.LONG)
                        constant.value.toLong().toHex()
                    else
                        constant.value.toInt().toHex()
                } else if (constant.memorySlabName != null) {
                    "@$StMemorySlabBlockName.${constant.memorySlabName}"
                } else {
                    throw InternalCompilerException("constant without value or memory slab: $constant")
                }
            }
            else -> throw InternalCompilerException("weird dt $dt")
        }
        emitLine("${constant.typeString} ${constant.name}=$value" + if(constant.noPrefix) " noprefix" else "")
    }

    private fun writeMemoryMappedVariables() {
        xml.writeStartElement("MEMORYMAPPED")
        xml.writeCharacters("\n")
        for (variable in irProgram.st.allMemMappedVariables()) {
            val line = buildString {
                append("@${variable.typeString} ${variable.name}=${variable.address.toHex()}")
                if(variable.readonly) append(" readonly=true")
            }
            emitLine(line)
        }
        xml.writeEndElement()
        xml.writeCharacters("\n")
    }

    private fun writeMemorySlabs() {
        xml.writeStartElement("MEMORYSLABS")
        xml.writeCharacters("\n")
        irProgram.st.allMemorySlabs().forEach{ slab ->
            emitLine("${slab.name} ${slab.size} ${slab.align}")
        }
        xml.writeEndElement()
        xml.writeCharacters("\n")
    }
}
