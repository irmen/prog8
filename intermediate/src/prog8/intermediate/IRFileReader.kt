package prog8.intermediate

// IR symbol names are fully scoped with type prefixes: p8b_, p8s_, p8v_, etc.
// Backends reading IR files get these already applied.

import prog8.code.core.*
import prog8.code.target.VMTarget
import prog8.code.target.getCompilationTargetByName
import java.io.StringReader
import java.nio.file.Path
import javax.xml.stream.XMLEventReader
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamException
import kotlin.io.path.Path
import kotlin.io.path.inputStream

private const val StMemorySlabBlockName = "prog8_slabs"

class IRFileReader {

    /**
     * Helper to parse a named XML section containing line-based text content.
     * Handles the skipText/startElement/readText/endElement pattern.
     */
    private fun <T> parseSection(reader: XMLEventReader, sectionName: String, parseLine: (String) -> T): List<T> {
        skipText(reader)
        val start = reader.nextEvent().asStartElement()
        require(start.name.localPart == sectionName) { "missing $sectionName" }
        val text = readText(reader).trim()
        require(reader.nextEvent().isEndElement)
        return if(text.isBlank()) emptyList() else text.lineSequence().map(parseLine).toList()
    }

    fun read(irSourceCode: String): IRProgram {
        StringReader(irSourceCode).use { stream ->
            val reader = XMLInputFactory.newInstance().createXMLEventReader(stream)
            try {
                return parseProgram(reader)
            } catch(x: XMLStreamException) {
                System.err.println("Error during parsing, this is not a well-formed P8IR source file")
                throw x
            } finally {
                reader.close()
            }
        }
    }

    fun read(irSourceFile: Path): IRProgram {
        println("Reading intermediate representation from $irSourceFile")

        irSourceFile.inputStream().use { stream ->
            val reader = XMLInputFactory.newInstance().createXMLEventReader(stream)
            try {
                return parseProgram(reader)
            } finally {
                reader.close()
            }
        }
    }
    
    private lateinit var options: CompilationOptions

    private fun resolveStructPlaceholders(st: IRSymbolTable) {
        // Replace IRSubtypePlaceholder subtypes (struct names read from IR text) with resolved
        // subtypes backed by the actual IRStStructDef, so memory sizing and field lookups work.
        for (node in st.allVariables()) {
            val dt = node.dt
            if (dt.subType is IRSubtypePlaceholder) {
                val def = st.lookup((dt.subType as IRSubtypePlaceholder).scopedNameString) as? IRStStructDef
                if (def != null)
                    dt.subType = IRStructSubtype(def)
            }
        }
    }

    private fun parseProgram(reader: XMLEventReader): IRProgram {
        require(reader.nextEvent().isStartDocument)
        val start = reader.nextEvent().asStartElement()
        require(start.name.localPart=="PROGRAM") { "missing PROGRAM" }
        val programName = start.attributes.asSequence().single { it.name.localPart == "NAME" }.value
        val compilerVersion = start.attributes.asSequence().single { it.name.localPart == "COMPILERVERSION" }.value
        val irFormat = start.attributes.asSequence().singleOrNull { it.name.localPart == "IRFORMAT" }?.value
            ?: throw IRParseException("missing IRFORMAT")
        if(irFormat.toIntOrNull() == null || irFormat.toInt() !in IR_FORMAT_MIN_SUPPORTED..IR_FORMAT_VERSION)
            throw IRParseException("unsupported IR format: $irFormat")
        options = parseOptions(reader, compilerVersion)
        val asmsymbols = parseAsmSymbols(reader)

        skipText(reader)
        val varsStart = reader.nextEvent().asStartElement()
        require(varsStart.name.localPart=="VARS") { "missing VARS" }

        val varsWithoutInitClean = parseVarsWithoutInit("NOINITCLEAN", false, reader)
        val varsWithoutInitDirty = parseVarsWithoutInit("NOINITDIRTY", true, reader)
        val variables = parseVariables(reader)
        val structsWithoutInit = parseStructInstancesNoInit(reader)
        val structs = parseStructInstances(reader)
        val structDefs = parseStructDefs(reader)
        val constants = parseConstants(reader)
        val memorymapped = parseMemMapped(reader)
        val slabs = parseSlabs(reader)

        skipText(reader)
        require(reader.nextEvent().isEndElement)

        val initGlobals = parseInitGlobals(reader)
        val blocks = parseBlocksUntilProgramEnd(reader)

        val st = IRSymbolTable()
        asmsymbols.forEach { (name, value) -> st.addAsmSymbol(name, value)}
        varsWithoutInitClean.forEach { st.add(it) }
        varsWithoutInitDirty.forEach { st.add(it) }
        variables.forEach { st.add(it) }
        constants.forEach { st.add(it) }
        memorymapped.forEach { st.add(it) }
        slabs.forEach { st.add(it) }
        structs.forEach { st.add(it) }
        structsWithoutInit.forEach { st.add(it) }
        structDefs.forEach { st.add(it) }

        resolveStructPlaceholders(st)

        val program = IRProgram(programName, st, options, options.compTarget)
        program.addGlobalInits(initGlobals)
        blocks.forEach{ program.addBlock(it) }

        program.convertAsmChunks()
        program.linkChunks()
        program.validate()

        return program
    }

    private fun parseOptions(reader: XMLEventReader, compilerVersion: String): CompilationOptions {
        skipText(reader)
        val start = reader.nextEvent().asStartElement()
        require(start.name.localPart=="OPTIONS") { "missing OPTIONS" }
        val text = readText(reader).trim()
        require(reader.nextEvent().isEndElement)

        var target: ICompilationTarget = VMTarget()
        var outputType = OutputType.PRG
        var launcher = CbmPrgLauncherType.NONE
        var zeropage = ZeropageType.FULL
        val zpReserved = mutableListOf<UIntRange>()
        val zpAllowed = mutableListOf<UIntRange>()
        var loadAddress = target.PROGRAM_LOAD_ADDRESS
        var memtop = target.PROGRAM_MEMTOP_ADDRESS
        var optimize = true
        var romable = false
        var noSysInit = false
        var outputDir = Path("")
        var outputFile: Path? = null

        if(text.isNotBlank()) {
            text.lineSequence().forEach { line ->
                val (name, value) = line.split('=', limit=2)
                when(name) {
                    "compTarget" -> target = getCompilationTargetByName(value)
                    "output" -> outputType = OutputType.valueOf(value)
                    "launcher" -> launcher = CbmPrgLauncherType.valueOf(value)
                    "zeropage" -> zeropage = ZeropageType.valueOf(value)
                    "loadAddress" -> loadAddress = parseIRValue(value).toUInt()
                    "memtop" -> memtop = parseIRValue(value).toUInt()
                    "zpReserved" -> {
                        val (zpstart, zpend) = value.split(',')
                        zpReserved.add(UIntRange(zpstart.toUInt(), zpend.toUInt()))
                    }
                    "zpAllowed" -> {
                        val (zpstart, zpend) = value.split(',')
                        zpAllowed.add(UIntRange(zpstart.toUInt(), zpend.toUInt()))
                    }
                    "outputDir" -> outputDir = Path(value)
                    "outputFile" -> outputFile = Path(value)
                    "optimize" -> optimize = value.toBoolean()
                    "romable" -> romable = value.toBoolean()
                    "noSysInit" -> noSysInit = value.toBoolean()
                    else -> throw IRParseException("illegal OPTION $name")
                }
            }
        }

        return CompilationOptions.builder(target)
            .output(outputType)
            .launcher(launcher)
            .zeropage(zeropage)
            .zpReserved(zpReserved)
            .zpAllowed(zpAllowed)
            .romable(romable)
            .compilerVersion(compilerVersion)
            .loadAddress(loadAddress)
            .memtopAddress(memtop)
            .outputDir(outputDir)
            .outputFile(outputFile)
            .optimize(optimize)
            .noSysInit(noSysInit)
            .build()
    }

    private fun parseAsmSymbols(reader: XMLEventReader): Map<String, String> {
        skipText(reader)
        val start = reader.nextEvent().asStartElement()
        require(start.name.localPart=="ASMSYMBOLS") { "missing ASMSYMBOLS" }
        val text = readText(reader).trim()
        require(reader.nextEvent().isEndElement)

        return if(text.isBlank())
            emptyMap()
        else
            text.lineSequence().associate {
                val (name, value) = it.split('=')
                name to value
            }
    }

    private fun parseVarsWithoutInit(segmentname: String, dirty: Boolean, reader: XMLEventReader): List<IRStStaticVariable> =
        parseSection(reader, segmentname) { line ->
            parseNoInitVar(line, dirty)
        }

    private fun parseNoInitVar(line: String, dirty: Boolean): IRStStaticVariable {
        val match = IRFormat.VAR_NO_INIT.matchEntire(line)
            ?: throw IRParseException("invalid variable: $line")
        val type = match.groups["type"]!!.value
        val arrayspec = match.groups["arrayspec"]?.value ?: ""
        val name = match.groups["name"]!!.value
        val zpwish = match.groups["zp"]!!.value
        val alignment = match.groups["align"]?.value ?: ""
        val sharedStr = match.groups["shared"]?.value ?: ""
        val readonlyStr = match.groups["readonly"]?.value ?: ""

        if('.' !in name)
            throw IRParseException("unscoped name: $name")

        val arraysize = if(arrayspec.isNotBlank()) arrayspec.substring(1, arrayspec.length-1).toUInt() else null
        val dt = parseDatatype(type, arraysize!=null)
        val zp = if(zpwish.isBlank()) ZeropageWish.DONTCARE else ZeropageWish.valueOf(zpwish)
        val align = if(alignment.isBlank()) 0u else alignment.toUInt()
        val inBss = true  // NOINIT vars are always in BSS by definition
        val shared = sharedStr == "true"
        val readonly = readonlyStr == "true"
        return IRStStaticVariable(name, dt, null, arraysize, zp, align, dirty, inBss, readonly, shared)
    }

    private fun parseConstants(reader: XMLEventReader): List<IRStConstant> =
        parseSection(reader, "CONSTANTS") { line ->
            parseConstant(line)
        }

    private fun parseConstant(line: String): IRStConstant {
        val match = IRFormat.CONSTANT.matchEntire(line) 
            ?: throw IRParseException("invalid CONSTANT: $line")
        val (type, name, rawValue) = match.destructured
        if('.' !in name)
            throw IRParseException("unscoped name: $name")
        val dt = parseDatatype(type, false)
        val noPrefix = rawValue.endsWith(" noprefix")
        val valueStr = if(noPrefix) rawValue.removeSuffix(" noprefix") else rawValue
        val memorySlabName: String? = if(valueStr.startsWith("@$StMemorySlabBlockName.")) {
            valueStr.drop("$StMemorySlabBlockName.".length + 1)
        } else {
            null
        }
        val value: Double? = if(memorySlabName != null) null else parseIRValue(valueStr)
        return IRStConstant(name, dt, value, memorySlabName, noPrefix)
    }

    private fun parseVariables(reader: XMLEventReader): List<IRStStaticVariable> =
        parseSection(reader, "INIT") { line ->
            parseVarWithInit(line)
        }

    private fun parseVarWithInit(line: String): IRStStaticVariable {
        val match = IRFormat.VAR_INIT.matchEntire(line) 
            ?: throw IRParseException("invalid VARIABLE: $line")
        val type = match.groups["type"]!!.value
        val arrayspec = match.groups["arrayspec"]?.value ?: ""
        val name = match.groups["name"]!!.value
        val value = match.groups["value"]!!.value
        val zpwish = match.groups["zp"]!!.value
        val alignment = match.groups["align"]?.value ?: ""
        val inBssStr = match.groups["inBss"]?.value ?: ""
        val sharedStr = match.groups["shared"]?.value ?: ""
        val readonlyStr = match.groups["readonly"]?.value ?: ""
        
        if('.' !in name)
            throw IRParseException("unscoped varname: $name")
        
        val arraysize = if(arrayspec.isNotBlank()) arrayspec.substring(1, arrayspec.length-1).toUInt() else null
        val dt = parseDatatype(type, arraysize!=null)
        val zp = if(zpwish.isBlank()) ZeropageWish.DONTCARE else ZeropageWish.valueOf(zpwish)
        val align = if(alignment.isBlank()) 0u else alignment.toUInt()
        val inBss = inBssStr == "true"
        val shared = sharedStr == "true"
        val readonly = readonlyStr == "true"
        val dirty = false
        val initValue = parseInitValue(dt, value, arraysize)
        return IRStStaticVariable(name, dt, initValue, arraysize, zp, align, dirty, inBss, readonly, shared)
    }

    private fun parseInitValue(dt: DataType, value: String, arraysize: UInt?): IRVariableInitializer? {
        return when {
            dt.isNumericOrBool || dt.isPointer -> IRVariableInitializer.Numeric(parseIRValue(value))
            dt.isBoolArray -> {
                val elements = value.split(',').map {
                    IRStSymbolicReference.BoolValue(parseIRValue(it) != 0.0)
                }
                IRVariableInitializer.Array(elements)
            }
            dt.isArray -> {
                val elements = value.split(',').map {
                    if(it.startsWith('@'))
                        IRStSymbolicReference.Symbol(it.drop(1))
                    else
                        IRStSymbolicReference.Numeric(parseIRValue(it))
                }
                if(arraysize!=null && elements.all { it is IRStSymbolicReference.Numeric && it.value==0.0 })
                    null
                else
                    IRVariableInitializer.Array(elements)
            }
            dt.isString -> throw IRParseException("STR should have been converted to byte array")
            else -> throw IRParseException("weird dt")
        }
    }

    private fun parseStructInstancesNoInit(reader: XMLEventReader): List<IRStStructInstance> =
        parseSection(reader, "STRUCTINSTANCESNOINIT") { line ->
            parseStructInstanceNoInit(line)
        }

    private fun parseStructInstanceNoInit(line: String): IRStStructInstance {
        val (structName, name, sizeStr1) = line.split(' ')
        val sizeStr = sizeStr1.split('=')
        require(sizeStr[0]=="size")
        val size = sizeStr[1].toUInt()
        return IRStStructInstance(name, structName, emptyList(), size)
    }

    private fun parseStructDefs(reader: XMLEventReader): List<IRStStructDef> {
        skipText(reader)
        if(!reader.hasNext()) return emptyList()
        val peek = reader.peek()
        if(!peek.isStartElement || peek.asStartElement().name.localPart != "STRUCTDEFS")
            return emptyList()
        return parseSection(reader, "STRUCTDEFS") { line ->
            val parts = line.split(' ', limit = 3)
            val name = parts[0]
            require(parts[1].startsWith("size="))
            val size = parts[1].drop(5).toUInt()
            var isUnion = false
            val fields = if(parts.size > 2) {
                var remainder = parts[2]
                if(remainder == "union=true" || remainder.endsWith(" union=true")) {
                    isUnion = true
                    remainder = if(remainder == "union=true") "" else remainder.removeSuffix(" union=true")
                }
                if(remainder.startsWith("fields=")) {
                    val fieldsStr = remainder.drop(7)
                    if(fieldsStr.isEmpty()) emptyList()
                    else fieldsStr.split(';').map { fieldSpec ->
                        val spaceIdx = fieldSpec.lastIndexOf(' ')
                        require(spaceIdx > 0) { "invalid struct field spec: $fieldSpec" }
                        val typeStr = fieldSpec.substring(0, spaceIdx)
                        val fieldName = fieldSpec.substring(spaceIdx + 1)
                        val (type, arraySize) = parseStructFieldType(typeStr)
                        IRStStructField(type, fieldName, arraySize)
                    }
                } else emptyList()
            } else emptyList()
            IRStStructDef(name, fields, size, isUnion)
        }
    }

    private fun parseStructFieldType(typeStr: String): Pair<DataType, Int?> {
        val bracketIdx = typeStr.indexOf('[')
        return if(bracketIdx < 0) {
            parseDatatype(typeStr, false) to null
        } else {
            require(typeStr.endsWith(']')) { "invalid array type $typeStr" }
            val baseType = typeStr.substring(0, bracketIdx)
            val size = typeStr.substring(bracketIdx + 1, typeStr.length - 1).toInt()
            parseDatatype(baseType, true) to size
        }
    }

    private fun parseStructInstances(reader: XMLEventReader): List<IRStStructInstance> =
        parseSection(reader, "STRUCTINSTANCES") { line ->
            parseStructInstance(line)
        }

    private fun parseStructInstance(line: String): IRStStructInstance {
        val (structName, name, sizeStr1, valuesStr1) = line.split(' ')
        val sizeStr = sizeStr1.split('=')
        require(sizeStr[0]=="size")
        val size = sizeStr[1].toUInt()
        require(valuesStr1.startsWith("values="))
        val valuesStr = valuesStr1.drop(7).split(',')
        val values = valuesStr.map { vstr ->
            val (type, value) = vstr.split(':')
            val dt = parseDatatype(type, false)
            val ref = when {
                dt.isBool -> IRStSymbolicReference.BoolValue(parseIRValue(value) != 0.0)
                value.startsWith('@') -> IRStSymbolicReference.Symbol(value.drop(1))
                dt.isPointer -> IRStSymbolicReference.Numeric(parseIRValue(value))
                dt.isNumeric -> IRStSymbolicReference.Numeric(parseIRValue(value))
                else -> throw IRParseException("unexpected field datatype $dt")
            }
            IRStructInitValue(dt.base, ref)
        }
        return IRStStructInstance(name, structName, values, size)
    }

    private fun parseMemMapped(reader: XMLEventReader): List<IRStMemVar> =
        parseSection(reader, "MEMORYMAPPED") { line ->
            parseMemoryMapped(line)
        }

    private fun parseMemoryMapped(line: String): IRStMemVar {
        val match = IRFormat.MEMORY_MAPPED.matchEntire(line) 
            ?: throw IRParseException("invalid MEMORYMAPPED: $line")
        val (type, arrayspec, name, addressAndRest) = match.destructured
        val readonly = "readonly=true" in addressAndRest
        val addressStr = addressAndRest.split(" ").first()
        val arraysize = if(arrayspec.isNotBlank()) arrayspec.substring(1, arrayspec.length-1).toUInt() else null
        val dt = parseDatatype(type, arraysize!=null)
        return IRStMemVar(name, dt, parseIRValue(addressStr).toUInt(), arraysize, readonly)
    }

    private fun parseSlabs(reader: XMLEventReader): List<IRStMemorySlab> =
        parseSection(reader, "MEMORYSLABS") { line ->
            parseMemorySlab(line)
        }

    private fun parseMemorySlab(line: String): IRStMemorySlab {
        val match = IRFormat.MEMORY_SLAB.matchEntire(line) 
            ?: throw IRParseException("invalid slab: $line")
        val (name, size, align) = match.destructured
        return IRStMemorySlab(name, size.toUInt(), align.toUInt())
    }

    private fun parseInitGlobals(reader: XMLEventReader): IRCodeChunk {
        skipText(reader)
        val start = reader.nextEvent().asStartElement()
        require(start.name.localPart=="INITGLOBALS") { "missing INITGLOBALS" }
        skipText(reader)
        val chunk: IRCodeChunk = if(reader.peek().isStartElement)
            parseCodeBlock(reader)
        else
            IRCodeChunk(null, null)
        skipText(reader)
        require(reader.nextEvent().isEndElement)
        return chunk
    }

    private fun parseCodeBlock(reader: XMLEventReader): IRCodeChunk {
        skipText(reader)
        val chunkStart = reader.nextEvent().asStartElement()
        require(chunkStart.name.localPart=="CHUNK") { "missing CHUNK" }

        // now skip <REGS> as it is informational
        val regsStart = reader.nextEvent().asStartElement()
        require(regsStart.name.localPart=="REGS") { "missing REGS" }
        require(reader.nextEvent().isCharacters)
        require(reader.nextEvent().isEndElement)

        val positions = mutableListOf<Position>()
        val next = reader.peek()
        if(next.isStartElement && next.asStartElement().name.localPart=="P8SRC") {
            reader.nextEvent()  // enter P8SRC
            val srcText = reader.nextEvent().asCharacters().data.trim()
            require(reader.nextEvent().isEndElement)   // close P8SRC
            // Parse each line: "[file: line N col start-end]  source code text"
            val linePattern = Regex("""^\[(.+): line (\d+) col (\d+)-(\d+)\]""")
            for (srcLine in srcText.lineSequence()) {
                val m = linePattern.find(srcLine)
                if (m != null) {
                    val (file, line, startCol, endCol) = m.destructured
                    positions.add(Position(file, line.toInt(), startCol.toInt(), endCol.toInt()))
                }
            }
        }
        val label = chunkStart.attributes.asSequence().singleOrNull { it.name.localPart == "LABEL" }?.value?.ifBlank { null }
        val isJumpTable = chunkStart.attributes.asSequence().singleOrNull { it.name.localPart == "JUMPTABLE" }?.value == "true"

        val codeStart = reader.nextEvent().asStartElement()
        require(codeStart.name.localPart=="CODE") { "missing CODE" }
        val text = readText(reader).trim()
        val chunk = IRCodeChunk(label, null, isJumpTable)
        chunk.sourceLinesPositions.addAll(positions)
        if(text.isNotBlank()) {
            text.lineSequence().forEach { line ->
                if (line.isNotBlank() && !line.startsWith(';')) {
                    when (val result = parseIRCodeLine(line)) {
                        is ParsedIRLine.Instruction -> chunk += result.value
                        is ParsedIRLine.Label -> throw IRParseException("code chunk should not contain a separate label line anymore, this should be the proper label of a new separate chunk")
                    }
                }
            }
        }

        require(reader.nextEvent().isEndElement)    // close CODE
        require(reader.nextEvent().isEndElement)    // close CHUNK
        return chunk
    }

    private fun parseBlocksUntilProgramEnd(reader: XMLEventReader): List<IRBlock> {
        val blocks = mutableListOf<IRBlock>()
        skipText(reader)
        while(reader.peek().isStartElement) {
            blocks.add(parseBlock(reader))
            skipText(reader)
        }
        return blocks
    }

    private fun parseBlock(reader: XMLEventReader): IRBlock {
        skipText(reader)
        val start = reader.nextEvent().asStartElement()
        require(start.name.localPart=="BLOCK") { "missing BLOCK" }
        val attrs = start.attributes.asSequence().associate { it.name.localPart to it.value }
        val block = IRBlock(
            attrs.getValue("NAME"),
            attrs.getValue("LIBRARY") != "" && attrs.getValue("LIBRARY").toBoolean(),
            IRBlock.Options(
                if(attrs.getOrDefault("ADDRESS", "")=="") null else parseIRValue(attrs.getValue("ADDRESS")).toUInt(),
                attrs.getOrDefault("FORCEOUTPUT", "false").toBoolean(),
                attrs.getOrDefault("NOPREFIXING", "false").toBoolean(),
                attrs.getOrDefault("VERAFXMULS", "false").toBoolean(),
                attrs.getOrDefault("IGNOREUNUSED", "false").toBoolean(),
                attrs.getOrDefault("AMIGACHIPRAM", "false").toBoolean()
            ),
            parsePosition(attrs.getValue("POS")))
        skipText(reader)
        while(reader.peek().isStartElement) {
            when(reader.peek().asStartElement().name.localPart) {
                "SUB" -> block += parseSubroutine(reader)
                "ASMSUB" -> block += parseAsmSubroutine(reader)
                "ASM" -> block += parseInlineAssembly(reader)
                "BYTES" -> block += parseBinaryBytes(reader)
                "LOOP" -> block += parseLoopChunk(reader)
                "CB" -> {
                    val chunk = parseCodeBlock(reader)
                    if(chunk.isNotEmpty() || chunk.label==null)
                        throw IRParseException("code chunk in block should only contain a label name")
                    block += chunk
                }
                "CHUNK" -> block += parseCodeBlock(reader)
                else -> throw IRParseException("invalid line in BLOCK: ${reader.peek()}")
            }
            skipText(reader)
        }
        require(reader.nextEvent().isEndElement)
        return block
    }

    private fun parseLoopChunk(reader: XMLEventReader): IRLoopChunk {
        skipText(reader)
        val start = reader.nextEvent().asStartElement()
        require(start.name.localPart=="LOOP") { "missing LOOP" }
        val attrs = start.attributes.asSequence().associate { it.name.localPart to it.value }
        val label = attrs.getValue("LABEL")
        val trip = attrs.getValue("TRIP").toInt()
        val body = mutableListOf<IRCodeChunkBase>()
        skipText(reader)
        while(reader.peek().isStartElement) {
            val elem = reader.peek().asStartElement().name.localPart
            val chunk: IRCodeChunkBase = when(elem) {
                "CHUNK" -> parseCodeBlock(reader)
                "BYTES" -> parseBinaryBytes(reader)
                "ASM" -> parseInlineAssembly(reader)
                "LOOP" -> parseLoopChunk(reader)
                else -> throw IRParseException("invalid line in LOOP: ${reader.peek()}")
            }
            body += chunk
            skipText(reader)
        }
        require(reader.nextEvent().isEndElement)
        return IRLoopChunk(label, trip, body, null)
    }

    private fun parseSubroutine(reader: XMLEventReader): IRSubroutine {
        skipText(reader)
        val start = reader.nextEvent().asStartElement()
        require(start.name.localPart=="SUB") { "missing SUB" }
        val attrs = start.attributes.asSequence().associate { it.name.localPart to it.value }
        val returns = attrs.getValue("RETURNS")
        skipText(reader)
        val sub = IRSubroutine(attrs.getValue("NAME"),
            parseParameters(reader),
            if(returns=="") emptyList() else returns.split(',').map { parseDatatype(it, false) },
            parsePosition(attrs.getValue("POS")),
            attrs["FRAMESIZE"]?.toIntOrNull() ?: 0,
            attrs["INCOMING"]?.toIntOrNull() ?: 0,
            attrs["VREGSLOTS"]?.let { parseFrameVregSlots(it) } ?: emptyMap(),
            attrs.getOrDefault("NOFRAME", "false").toBoolean(),
            attrs.getOrDefault("OMITFP", "false").toBoolean())

        skipText(reader)
        while(reader.peek().isStartElement) {
            sub += when(reader.peek().asStartElement().name.localPart) {
                "CHUNK" -> parseCodeBlock(reader)
                "BYTES" -> parseBinaryBytes(reader)
                "ASM" -> parseInlineAssembly(reader)
                "LOOP" -> parseLoopChunk(reader)
                else -> throw IRParseException("invalid line in SUB: ${reader.peek()}")
            }
            skipText(reader)
        }

        require(reader.nextEvent().isEndElement)
        return sub
    }

    private fun parseParameters(reader: XMLEventReader): List<IRSubroutine.IRParam> {
        val start = reader.nextEvent().asStartElement()
        require(start.name.localPart=="PARAMS") { "missing PARAMS" }
        val text = readText(reader).trim()
        require(reader.nextEvent().isEndElement)

        return if(text.isBlank())
            emptyList()
        else {
            text.lines().map { line ->
                val (datatype, name) = line.split(' ')
                val dt = parseDatatype(datatype, datatype.contains('['))
                // val orig = variables.single { it.dt==dt && it.name==name}
                IRSubroutine.IRParam(name, dt)
            }
        }
    }

    private fun parseBinaryBytes(reader: XMLEventReader): IRInlineBinaryChunk {
        skipText(reader)
        val start = reader.nextEvent().asStartElement()
        require(start.name.localPart=="BYTES") { "missing BYTES" }
        val label = start.attributes.asSequence().singleOrNull { it.name.localPart == "LABEL" }?.value?.ifBlank { null }
        val attrs = start.attributes.asSequence().associate { it.name.localPart to it.value }
        val sourceFile = attrs["FILE"]?.ifBlank { null }?.let { Path(it) }
        val sourceOffset = attrs["OFFSET"]?.ifBlank { null }?.toUInt()
        val sourceLength = attrs["LENGTH"]?.ifBlank { null }?.toUInt()
        val text = readText(reader).replace("\n", "")
        require(reader.nextEvent().isEndElement)

        val bytes = text.windowed(2, step = 2).map { it.toUByte(16) }
        return IRInlineBinaryChunk(label, bytes, null, sourceFile, sourceOffset, sourceLength)
    }

    private fun parseAsmSubroutine(reader: XMLEventReader): IRAsmSubroutine {
        skipText(reader)
        val start = reader.nextEvent().asStartElement()
        require(start.name.localPart=="ASMSUB") { "missing ASMSUB" }
        val attrs = start.attributes.asSequence().associate { it.name.localPart to it.value }
        val params = parseAsmParameters(reader)
        val assembly = parseInlineAssembly(reader)
        skipText(reader)
        require(reader.nextEvent().isEndElement)

        val clobbers = attrs.getValue("CLOBBERS")
        val clobberRegs = if(clobbers.isBlank()) emptyList() else clobbers.split(',').map { CpuRegister.valueOf(it) }
        // absent marker (files written before it existed) means "not declared", which callers
        // must treat as unknown clobbers rather than as an empty set
        val clobbersDeclared = attrs["CLOBBERSDECLARED"]?.toBoolean() ?: false
        val returnsSpec = attrs.getValue("RETURNS")
        val returns = if(returnsSpec.isNullOrBlank()) emptyList() else returnsSpec.split(',').map { rs ->
            val (regstr, dtstr) = rs.split(':')
            val dt = parseDatatype(dtstr, false)
            val regsf = parseRegisterOrStatusflag(regstr)
            IRAsmSubroutine.IRAsmParam(regsf, dt)
        }
        return IRAsmSubroutine(
            attrs.getValue("NAME"),
            if(attrs.getValue("ADDRESS")=="") null else parseIRValue(attrs.getValue("ADDRESS")).toUInt(),
            clobberRegs.toSet(),
            clobbersDeclared,
            params,
            returns,
            assembly,
            parsePosition(attrs.getValue("POS")),
            attrs.getOrDefault("INLINE", "false").toBoolean()
        )
    }

    private fun parseAsmParameters(reader: XMLEventReader): List<IRAsmSubroutine.IRAsmParam> {
        skipText(reader)
        val start = reader.nextEvent().asStartElement()
        require(start.name.localPart=="ASMPARAMS") { "missing ASMPARAMS" }
        val text = readText(reader).trim()
        require(reader.nextEvent().isEndElement)

        return if(text.isBlank())
            emptyList()
        else {
            text.lines().map { line ->
                val (datatype, regOrSf) = line.split(' ')
                val dt = parseDatatype(datatype, datatype.contains('['))
                val regsf = parseRegisterOrStatusflag(regOrSf)
                IRAsmSubroutine.IRAsmParam(regsf, dt)
            }
        }
    }

    private fun parseInlineAssembly(reader: XMLEventReader): IRInlineAsmChunk {
        skipText(reader)
        val start = reader.nextEvent().asStartElement()
        require(start.name.localPart=="ASM") { "missing ASM" }
        val label = start.attributes.asSequence().firstOrNull { it.name.localPart == "LABEL" }?.value?.ifBlank { null }
        val isIr = start.attributes.asSequence().single { it.name.localPart == "IR" }.value.toBoolean()
        val text = readText(reader).trimStart('\n', '\r').trimEnd()
        require(reader.nextEvent().isEndElement)
        return IRInlineAsmChunk(label, text, isIr, null)
    }

    private fun parseDatatype(type: String, isArray: Boolean): DataType {
        if(isArray) {
            if(type.startsWith("^^")) {
                return when(val pointee = type.drop(2)) {
                    "bool" -> DataType.arrayOfPointersTo(BaseDataType.BOOL)
                    "byte" -> DataType.arrayOfPointersTo(BaseDataType.BYTE)
                    "ubyte", "str" -> DataType.arrayOfPointersTo(BaseDataType.UBYTE)
                    "word" -> DataType.arrayOfPointersTo(BaseDataType.WORD)
                    "uword" -> DataType.arrayOfPointersTo(BaseDataType.UWORD)
                    "float" -> DataType.arrayOfPointersTo(BaseDataType.FLOAT)
                    "long" -> DataType.arrayOfPointersTo(BaseDataType.LONG)
                    else -> DataType.arrayOfPointersTo(IRSubtypePlaceholder(pointee))
                }
            }
            return when(type) {
                "bool" -> DataType.arrayFor(BaseDataType.BOOL, options.compTarget)
                "byte" -> DataType.arrayFor(BaseDataType.BYTE, options.compTarget)
                "ubyte", "str" -> DataType.arrayFor(BaseDataType.UBYTE, options.compTarget)
                "word" -> DataType.arrayFor(BaseDataType.WORD, options.compTarget)
                "uword" -> DataType.arrayFor(BaseDataType.UWORD, options.compTarget)
                "float" -> DataType.arrayFor(BaseDataType.FLOAT, options.compTarget)
                "long" -> DataType.arrayFor(BaseDataType.LONG, options.compTarget)
                else -> {
                    DataType.arrayOfStructs(IRSubtypePlaceholder(type))
                }
            }
        } else {
            if(type[0]=='^') {
                // pointer type to either a base datatype, or a struct name
                return when(type.drop(1)) {
                    "bool" -> DataType.pointer(BaseDataType.BOOL)
                    "byte" -> DataType.pointer(BaseDataType.BYTE)
                    "ubyte" -> DataType.pointer(BaseDataType.UBYTE)
                    "word" -> DataType.pointer(BaseDataType.WORD)
                    "uword" -> DataType.pointer(BaseDataType.UWORD)
                    "float" -> DataType.pointer(BaseDataType.FLOAT)
                    "long" -> DataType.pointer(BaseDataType.LONG)
                    "str" -> error("'str' should not occur anymore in IR. Should be uword or ulong or ^^ubyte")
                    else -> DataType.pointer(IRSubtypePlaceholder(type.drop(1)))
                }
            }
            return when(type) {
                "bool" -> DataType.BOOL
                "byte" -> DataType.BYTE
                "ubyte" -> DataType.UBYTE
                "word" -> DataType.WORD
                "uword" -> DataType.UWORD
                "float" -> DataType.FLOAT
                "long" -> DataType.LONG
                "pointer" -> DataType.pointer(BaseDataType.UBYTE)  // pointer-sized, resolved at runtime
                "str" -> error("'str' should not occur anymore in IR. Should be uword or ulong or ^^ubyte")
                else -> {
                    if('.' in type)
                        DataType.structInstance(IRSubtypePlaceholder(type))
                    else
                        throw IRParseException("invalid dt  $type")
                }
            }
        }
    }

    /** parse the SUB VREGSLOTS attribute: a comma separated list of "register:offset" pairs, e.g. "5:-8,7:-12" */
    private fun parseFrameVregSlots(str: String): Map<Int, Int> {
        if (str.isBlank())
            return emptyMap()
        val result = mutableMapOf<Int, Int>()
        for (pair in str.split(',')) {
            val regOffset = pair.split(':')
            if (regOffset.size != 2)
                throw IRParseException("invalid VREGSLOTS entry: $pair")
            val reg = regOffset[0].trim().toIntOrNull()
            val offset = regOffset[1].trim().toIntOrNull()
            if (reg == null || offset == null)
                throw IRParseException("invalid VREGSLOTS entry: $pair")
            result[reg] = offset
        }
        return result
    }

    private fun parsePosition(strpos: String): Position {
        // example: "[library:/prog8lib/virtual/textio.p8: line 5 col 2-4]"
        IRFormat.POSITION_SINGLE.matchEntire(strpos)?.let { match ->
            val (file, line, startCol, endCol) = match.destructured
            return Position(file, line.toInt(), startCol.toInt(), endCol.toInt())
        }
        throw IRParseException("invalid Position: $strpos")
    }

    private fun readText(reader: XMLEventReader): String {
        val sb = StringBuilder()
        while(reader.peek().isCharacters) {
            sb.append(reader.nextEvent().asCharacters().data)
        }
        return sb.toString()
    }

    private fun skipText(reader: XMLEventReader) {
        while(reader.peek().isCharacters)
            reader.nextEvent()
    }
}
