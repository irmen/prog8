package prog8

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.*
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import prog8.ast.AstException
import prog8.code.core.OutputFiles
import prog8.code.source.ImportFileSystem
import prog8.code.source.ImportFileSystem.expandTilde
import prog8.code.target.CompilationTargets
import prog8.code.target.Cx16Target
import prog8.code.target.VMTarget
import prog8.code.target.getCompilationTargetByName
import prog8.compiler.*
import prog8.intermediate.IRFileReader
import prog8.intermediate.IRParseException
import java.io.*
import java.net.ConnectException
import java.net.StandardProtocolFamily
import java.net.URI
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.*
import java.time.LocalDateTime
import kotlin.io.path.*
import kotlin.system.exitProcess


fun main(args: Array<String>) {
    if (args.contains("--daemon-server")) {
        val socketPath = CompilerDaemon.getDefaultSocketPath()
        CompilerDaemon(socketPath, args.contains("--daemon-quiet")).run()
        return
    }

    // NOTE: if your compiler/IDE complains here about "Unresolved reference: buildversion",
    //       it means that you have to run the gradle task once to generate this file.
    //       Do that with this command:  gradle createVersionFile

    val succes = compileMain(args)
    if(!succes)
        exitProcess(1)
}


fun pathFrom(stringPath: String, vararg rest: String): Path  = FileSystems.getDefault().getPath(stringPath, *rest)

private fun parseAddressArg(value: String): UInt {
    val v = value.trim()
    return when {
        v.startsWith("0x") -> v.drop(2).toUInt(16)
        v.startsWith("$") -> v.drop(1).toUInt(16)
        v.startsWith("%") -> v.drop(1).toUInt(2)
        else -> v.toUInt()
    }
}

private class CompilerCli : CliktCommand(name = "prog8c") {
    init {
        context {
            helpOptionNames = setOf("-h", "-help", "--help")
        }
    }

    val asmListfile by option("-asmlist", "--asmlist", help = "make the assembler produce a listing file as well").flag()
    val breakpointCpuInstruction by option("-breakinstr", "--breakinstr", help = "the CPU instruction to use as well for %breakpoint").choice("brk", "stp")
    val bytes2float by option("-bytes2float", "--bytes2float", help = "convert a comma separated list of bytes from the target system to a float value")
    val checkSource by option("-check", "--check", help = "quickly check program for errors, no output will be produced").flag()
    val symbolDefs by option("-D", "--D", help = "define assembly symbol(s) with -D SYMBOL=VALUE").multiple()
    val dumpSymbols by option("-dumpsymbols", "--dumpsymbols", help = "print a dump of the variable declarations and subroutine signatures").flag()
    val generateDocumentation by option("-gendoc", "--gendoc", help = "print AST nodes with documentation comments").flag()
    val dumpVariables by option("-dumpvars", "--dumpvars", help = "print a dump of the variables in the program").flag()
    val libSearch by option("-libsearch", "--libsearch", help = "search for a regex pattern in the embedded library files")
    val libDump by option("-libdump", "--libdump", help = "dump all the embedded library files into the specified output directory")
    val startEmulator1 by option("-emu", "--emu", help = "auto-start emulator after successful compilation").flag()
    val startEmulator2 by option("-emu2", "--emu2", help = "auto-start alternative emulator after successful compilation").flag()
    val newCodegen by option("-newcodegen", "--newcodegen", help = "use experimental/incomplete 6502 codegen based on IR instead of AST. Not for production code.").flag()
    val float2bytes by option("-float2bytes", "--float2bytes", help = "convert floating point number to a list of bytes for the target system")
    val ignoreFootguns by option("-ignorefootguns", "--ignorefootguns", help = "don't print warnings for 'footgun' issues").flag()
    val irComments by option("-ircomments", "--ircomments", help = "keep IR instruction echo comments in generated assembly (off by default)").flag()
    val profilingInstrumentation by option("-profiling", "--profiling", help = "add subroutine profiling instrumentation (cx16 only)").flag()
    val dontWriteAssembly by option("-noasm", "--noasm", help = "don't create assembly code").flag()
    val dontOptimize by option("-noopt", "--noopt", help = "don't perform code optimizations").flag()
    val noStripUnused by option("-nostripunused", "--no-stripunused", help = "don't remove unused subroutines and assembly chunks from the generated IR program (on by default for the virtual and m68k targets)").flag()
    val outputFile by option("-o", "--output", help = "name of the output program file (and directory for the other output files)")
    val outputDir by option("-out", "--out", help = "directory for output files instead of current directory")
        .transformAll(defaultForHelp = ".") { ValueWithDefault(it.lastOrNull(), ".") }
    val plainText by option("-plaintext", "--plaintext", help = "output only plain text, no colors or fancy symbols").flag()
    val printAst1 by option("-printast1", "--printast1", help = "print out the internal compiler AST").flag()
    val printAst2 by option("-printast2", "--printast2", help = "print out the simplified AST that is used for code generation").flag()
    val quietAll by option("-quiet", "--quiet", help = "don't print compiler and assembler messages, except warnings and errors").flag()
    val quietAssembler by option("-quietasm", "--quietasm", help = "don't print assembler messages").flag()
    val dontIncludeSourcelines by option("-nosourcelines", "--nosourcelines", help = "do not include original Prog8 source lines in generated asm code").flag()
    val sourceDirs by option("-srcdirs", "--srcdirs", help = "extra paths to search for imported modules").multiple()
    val compilationTarget by option("-target", "--target", help = "target output of the compiler (one of ${CompilationTargets.joinToString(",")} or a custom target properties file)")
    val showTimings by option("-timings", "--timings", help = "show internal compiler timings").flag()
    val varsGolden by option("-varsgolden", "--varsgolden", help = "put uninitialized variables and memory slabs in golden ram").flag()
    val varsHighBank by option("-varshigh", "--varshigh", help = "put uninitialized variables and memory slabs in high memory area").int()
    val varsAddressStr by option("-varsaddress", "--varsaddress", help = "put uninitialized variables and memory slabs at given address (e.g. $8000 or 32768)")
    val startVm by option("-vm", "--vm", help = "run a .p8ir IR source file in the embedded VM").flag()
    val vmTrace by option("-vmtrace", "--vmtrace", help = "trace VM execution instruction by instruction").flag()
    val traceImports by option("-traceimports", "--traceimports", help = "trace all module imports and loads").flag()
    val warnSymbolShadowing by option("-warnshadow", "--warnshadow", help = "show assembler warnings about symbol shadowing").flag()
    val warnImplicitTypeCasts by option("-warnimplicitcasts", "--warnimplicitcasts", help = "show compiler warnings about implicit casts").flag()
    val watchMode by option("-watch", "--watch", help = "continuous compilation mode").flag()
    val version by option("-version", "--version", help = "print compiler version and exit").flag()
    val compareIR by option("-compareir", "--compareir", help = "compare generated .p8ir file with existing .p8ir file")
    val daemonMode by option("-daemon", "--daemon", help = "use the prog8c compilation daemon").flag()
    val moduleFiles by argument().multiple()

    override fun run() = Unit
}


private fun compileMain(args: Array<String>): Boolean {
    val cli = CompilerCli()
    try {
        cli.parse(args)
    } catch (e: CliktError) {
        cli.echoFormattedHelp(e)
        return e.statusCode == 0
    }

    with(cli) {
    // Single presenter for all user-facing output in this invocation.
    // It only wraps a real Mordant Terminal on an interactive console;
    // everywhere else it is plain println output with no native code involved.
    val presenter = createPresenter(plainText)
    if(version) {
        banner(presenter)
        return true
    }

    if(!quietAll)
        banner(presenter)

    if(libDump!=null) {
        scanLibraryFiles(libDump, null, plainText)
        return true
    }

    if(libSearch!=null) {
        scanLibraryFiles(null, libSearch, plainText)
        return true
    }

    if(outputFile!=null && outputDir.explicit!=null) {
        presenter.printErrorLine("Use either -o (output file) or -out (output directory), not both.")
        return false
    }
    if(outputFile!=null && moduleFiles.size>1) {
        presenter.printErrorLine("The -o option can only be used with a single module file.")
        return false
    }
    val outputFilePath = outputFile?.let { pathFrom(it) }
    if(outputFilePath!=null && outputFilePath.isDirectory()) {
        presenter.printErrorLine("The -o option must name a file, not a directory: $outputFile")
        return false
    }

    if(profilingInstrumentation && compilationTarget!=Cx16Target.NAME) {
        presenter.printErrorLine("Profiling instrumentation is only available on the cx16 target.")
        return false
    }

    val faultyOption = moduleFiles.firstOrNull { it.startsWith('-') }
    if(faultyOption!=null) {
        presenter.printErrorLine("Unknown command line option given: $faultyOption")
        return false
    }

    val srcdirs = sourceDirs.flatMap { it.split(File.pathSeparator) }.map { expandTilde(it) }

    if(!startVm) {
        if(compilationTarget==null) {
            presenter.printErrorLine("No compilation target specified")
            return false
        }

        if (compilationTarget !in CompilationTargets) {
            val configfile = expandTilde(Path(compilationTarget!!))
            if(!configfile.isReadable()) {
                presenter.printErrorLine("Invalid compilation target: $compilationTarget")
                return false
            }
        }
    }

    if(bytes2float!=null) {
        convertBytesToFloat(bytes2float!!, compilationTarget!!)
        return true
    }
    if(float2bytes!=null) {
        convertFloatToBytes(float2bytes!!, compilationTarget!!)
        return true
    }

    if(moduleFiles.isEmpty()) {
        presenter.printErrorLine("No module file(s) specified")
        return false
    }

    if(varsHighBank==0 && compilationTarget==Cx16Target.NAME) {
        presenter.printErrorLine("On the Commander X16, HIRAM bank 0 is used by the kernal and can't be used.")
        return false
    }

    val varsAddress: UInt? = try {
        varsAddressStr?.let { parseAddressArg(it) }
    } catch(_: Exception) {
        presenter.printErrorLine("Invalid -varsaddress value: $varsAddressStr")
        return false
    }

    if(varsGolden && varsHighBank!=null) {
        presenter.printErrorLine("Either use -varsgolden or -varshigh, not both.")
        return false
    }
    if(varsAddress!=null && (varsGolden || varsHighBank!=null)) {
        presenter.printErrorLine("Either use -varsaddress or -varsgolden/-varshigh, not both.")
        return false
    }

    // NOTE: whether the target supports these options, and the valid address range, are both
    // checked in the compiler where the compilation target is resolved: it knows the actual
    // CpuType and pointer size, which also covers custom targets defined by a config file.

    if(startVm) {
        return runVm(moduleFiles.first(), quietAll, vmTrace, presenter)
    }

    val processedSymbols = processSymbolDefs(symbolDefs, presenter) ?: return false

    val outputPath = pathFrom(outputDir.value)
    outputFile?.let { pathFrom(it).parent?.createDirectories() }
    outputPath.createDirectories()

    if(watchMode) {
        val watchservice = FileSystems.getDefault().newWatchService()
        val allImportedFiles = mutableSetOf<Path>()
        val results = mutableListOf<CompilationResult>()
        while(true) {
            println("Continuous watch mode active. Modules: $moduleFiles")
            ImportFileSystem.clearCaches()
            results.clear()
            for(filepathRaw in moduleFiles) {
                val filepath = pathFrom(filepathRaw).normalize()
                val txtcolors = if(plainText) ErrorReporter.PlainText else ErrorReporter.AnsiColors
                val compilerArgs = CompilerArguments(
                    filepath,
                    !checkSource && !dontOptimize,
                    !checkSource && !dontWriteAssembly,
                    warnSymbolShadowing,
                    warnImplicitTypeCasts,
                    quietAll,
                    quietAll || quietAssembler,
                    showTimings,
                    asmListfile,
                    !dontIncludeSourcelines,
                    newCodegen,
                    dumpVariables,
                    dumpSymbols,
                    varsHighBank,
                    varsGolden,
                    varsAddress,
                    compilationTarget!!,
                    breakpointCpuInstruction,
                    printAst1,
                    printAst2,
                    printCompileInfo = true,
                    ignoreFootguns,
                    profilingInstrumentation,
                    traceImports,
                    processedSymbols,
                    srcdirs,
                    outputPath,
                    outputFile = outputFile?.let { pathFrom(it) },
                    errors = ErrorReporter(txtcolors),
                    assemble = true,
                    generateDocumentation = generateDocumentation,
                    irComments = irComments,
                    stripUnused = !noStripUnused,
                )
                val compilationResult = compileProgram(compilerArgs)

                if(checkSource)
                    println("No output produced.")

                if(compilationResult!=null)
                    results.add(compilationResult)
            }

            val allNewlyImportedFiles = results.flatMap { it.importedFiles }
            allImportedFiles.addAll(allNewlyImportedFiles)

            println("Imported files (now watching:)")
            for (importedFile in allImportedFiles) {
                print("  ")
                println(importedFile)
                val watchDir = importedFile.parent ?: Path("")
                watchDir.register(watchservice, StandardWatchEventKinds.ENTRY_MODIFY)
            }
            println("[${LocalDateTime.now().withNano(0)}]  Waiting for file changes.")

            fun determineRecompilationNeeded(event: WatchKey): Boolean {
                if(event.isValid) {
                    for (changed in event.pollEvents()) {
                        if (changed.kind() == StandardWatchEventKinds.ENTRY_MODIFY) {
                            val changedPath = changed.context() as Path
                            if (allImportedFiles.any { it.fileName == changedPath.fileName }) {
                                println("  change detected: $changedPath")
                                return true
                            }
                        }
                    }
                }
                return false
            }

            var recompile=false
            while(!recompile) {
                val event = watchservice.take()
                Thread.sleep(50)    // avoid multiple events on same file
                recompile = determineRecompilationNeeded(event)
                event.reset()
            }

            presenter.clearScreen()
        }

    } else if (daemonMode) {
        if((startEmulator1 || startEmulator2) && moduleFiles.size>1) {
            System.err.println("can't start emulator when multiple module files are specified")
            return false
        }
        for(filepathRaw in moduleFiles) {
            val filepath = pathFrom(filepathRaw).normalize().toAbsolutePath()
            val txtcolors = if(plainText) ErrorReporter.PlainText else ErrorReporter.AnsiColors
            val absoluteSrcDirs = srcdirs.map { Path.of(it).toAbsolutePath().toString() }
            val compilerArgs = CompilerArguments(
                filepath,
                !checkSource && !dontOptimize,
                !checkSource && !dontWriteAssembly,
                warnSymbolShadowing,
                warnImplicitTypeCasts,
                quietAll,
                quietAll || quietAssembler,
                showTimings,
                asmListfile,
                !dontIncludeSourcelines,
                newCodegen,
                dumpVariables,
                dumpSymbols,
                varsHighBank,
                varsGolden,
                varsAddress,
                compilationTarget!!,
                breakpointCpuInstruction,
                printAst1,
                printAst2,
                true,
                ignoreFootguns,
                profilingInstrumentation,
                traceImports,
                processedSymbols,
                absoluteSrcDirs,
                outputPath,
                outputFile = outputFile?.let { pathFrom(it) },
                cwd = Path.of(System.getProperty("user.dir")),
                errors = ErrorReporter(txtcolors),
                assemble = true,
                generateDocumentation = generateDocumentation,
                irComments = irComments,
                stripUnused = !noStripUnused,
            )
            val response = compileViaDaemon(compilerArgs, plainText)
            if (response == null || !response.ok)
                return false
            
            if (startEmulator1 || startEmulator2) {
                if (response.outputFiles.isEmpty()) {
                    println("\nCan't start emulator because no program was assembled.")
                } else {
                    val programFile = Path.of(response.outputFiles.first())

                    val target = getCompilationTargetByName(compilationTarget!!)
                    if (startEmulator1) {
                        if (target is VMTarget) {
                            if(!launchVirtualMachine(target, programFile, quietAll, vmTrace, presenter))
                                return false
                        } else {
                            target.launchEmulator(1, programFile, quietAll)
                        }
                    } else {
                        target.launchEmulator(2, programFile, quietAll)
                    }
                }
            }
        }
        return true
    } else {
        if((startEmulator1 || startEmulator2) && moduleFiles.size>1) {
            System.err.println("can't start emulator when multiple module files are specified")
            return false
        }
        for(filepathRaw in moduleFiles) {
            val filepath = pathFrom(filepathRaw).normalize()
            val compilationResult: CompilationResult
            try {
                val txtcolors = if(plainText) ErrorReporter.PlainText else ErrorReporter.AnsiColors
                val compilerArgs = CompilerArguments(
                    filepath,
                    !checkSource && !dontOptimize,
                    !checkSource && !dontWriteAssembly,
                    warnSymbolShadowing,
                    warnImplicitTypeCasts,
                    quietAll,
                    quietAll || quietAssembler,
                    showTimings,
                    asmListfile,
                    !dontIncludeSourcelines,
                    newCodegen,
                    dumpVariables,
                    dumpSymbols,
                    varsHighBank,
                    varsGolden,
                    varsAddress,
                    compilationTarget!!,
                    breakpointCpuInstruction,
                    printAst1,
                    printAst2,
                    true,
                    ignoreFootguns,
                    profilingInstrumentation,
                    traceImports,
                    processedSymbols,
                    srcdirs,
                    outputPath,
                    outputFile = outputFile?.let { pathFrom(it) },
                    errors = ErrorReporter(txtcolors),
                    assemble = true,
                    generateDocumentation = generateDocumentation,
                    irComments = irComments,
                    stripUnused = !noStripUnused,
                )
                val result = compileProgram(compilerArgs)

                if(checkSource)
                    println("No output produced.")

                if(result==null)
                    return false
                else
                    compilationResult = result
            } catch (_: AstException) {
                return false
            }

            if(startEmulator1 || startEmulator2) {
                if (compilationResult.compilerAst.name.isEmpty()) {
                    println("\nCan't start emulator because no program was assembled.")
                    return true
                }
            }

            val outs = OutputFiles.of(compilationResult.compilationOptions, compilationResult.compilerAst.name)

            if (compareIR != null) {
                compareIrFiles(outs.ir(), Path(compareIR!!), presenter)
            }

            if (startEmulator1) {
                if (compilationResult.compilationOptions.compTarget is VMTarget) {
                    if(!launchVirtualMachine(compilationResult.compilationOptions.compTarget as VMTarget,
                            outs.programFile, quietAll, vmTrace, presenter))
                        return false
                } else {
                    compilationResult.compilationOptions.compTarget.launchEmulator(1, outs.programFile, quietAll)
                }
            } else if (startEmulator2)
                compilationResult.compilationOptions.compTarget.launchEmulator(2, outs.programFile, quietAll)
        }
    }

    return true
    }
}

private fun banner(presenter: Presenter) {
    presenter.printlnLine("")
    presenter.printlnLine("Prog8 compiler v${prog8.buildversion.VERSION} by Irmen de Jong (irmen@razorvine.net)")
    if('-' in prog8.buildversion.VERSION) {
        presenter.printlnLine("Prerelease version from git commit ${prog8.buildversion.GIT_SHA.take(8)} in branch ${prog8.buildversion.GIT_BRANCH}")
    }
    presenter.printlnLine("This software is licensed under the GNU GPL 3.0, see https://www.gnu.org/licenses/gpl.html")
    presenter.printlnLine("")
}

fun convertFloatToBytes(number: String, target: String) {
    val tgt = getCompilationTargetByName(target)
    val dbl = number.toDouble()
    val bytes = tgt.convertFloatToBytes(dbl)
    print("$dbl in bytes on '$target': ")
    println(bytes.joinToString(","))
}

fun convertBytesToFloat(bytelist: String, target: String) {
    val tgt = getCompilationTargetByName(target)
    val bytes = bytelist.split(',').map { it.trim().toUByte() }
    val number = tgt.convertBytesToFloat(bytes)
    println("floating point value on '$target': $number")
}

private fun processSymbolDefs(symbolDefs: List<String>, presenter: Presenter): Map<String, String>? {
    val result = mutableMapOf<String, String>()
    val defPattern = """(.+)\s*=\s*(.+)""".toRegex()
    for(def in symbolDefs) {
        val match = defPattern.matchEntire(def.trim())
        if(match==null) {
            presenter.printErrorLine("invalid symbol definition (expected NAME=VALUE): $def")
            return null
        }
        val (_, name, value) = match.groupValues
        result[name.trim()] = value.trim()
    }
    return result
}

private fun runVm(irFilename: String, quiet: Boolean, traceEnabled: Boolean, presenter: Presenter): Boolean {
    val irFile = Path(irFilename)
    // -vm accepts a bare module name, so append the .p8ir extension here; this fallback must not
    // live in launchEmulatorWithTrace, where an extension-less -o would otherwise be mangled
    val p8irFile = if(irFile.extension=="p8ir") irFile else irFile.resolveSibling("${irFile.name}.p8ir")
    if(!p8irFile.isReadable()) {
        presenter.printErrorLine("Can't run the virtual machine: no such file: $p8irFile")
        return false
    }
    val vmdef = VMTarget()
    return launchVirtualMachine(vmdef, p8irFile, quiet, traceEnabled, presenter)
}

private fun launchVirtualMachine(target: VMTarget, programFile: Path, quiet: Boolean, traceEnabled: Boolean, presenter: Presenter): Boolean {
    return try {
        target.launchEmulatorWithTrace(programFile, quiet, traceEnabled)
        true
    } catch (e: IRParseException) {
        presenter.printErrorLine("Can't run this program in the virtual machine: ${e.message}")
        false
    }
}

private fun compareIrFiles(newFile: Path, baselineFile: Path, presenter: Presenter) {
    if (!baselineFile.toFile().exists()) {
        presenter.printErrorLine("Compare error: baseline file not found: $baselineFile")
        return
    }
    if (!newFile.toFile().exists()) {
        presenter.printErrorLine("Compare error: generated file not found: $newFile")
        return
    }

    // Parse both IR files properly using IRFileReader
    val baselineProgram = IRFileReader().read(baselineFile)
    val newProgram = IRFileReader().read(newFile)

    // Extract metrics from parsed IR programs
    val baselineMetrics = extractIrMetrics(baselineProgram)
    val newMetrics = extractIrMetrics(newProgram)

    presenter.printlnLine("")
    presenter.printlnLine("IR File Comparison: ${newFile.fileName} vs ${baselineFile.fileName}")
    presenter.printMetricsTable(listOf(
        MetricsRow("Instructions", newMetrics.instructions.toString(), baselineMetrics.instructions.toString(), metricDelta(newMetrics.instructions, baselineMetrics.instructions)),
        MetricsRow("Chunks", newMetrics.chunks.toString(), baselineMetrics.chunks.toString(), metricDelta(newMetrics.chunks, baselineMetrics.chunks)),
        MetricsRow("Registers", newMetrics.registers.toString(), baselineMetrics.registers.toString(), metricDelta(newMetrics.registers, baselineMetrics.registers)),
        MetricsRow("File size", "${newFile.toFile().length()} bytes", "${baselineFile.toFile().length()} bytes", metricDelta(newFile.toFile().length(), baselineFile.toFile().length()))
    ))

    // Compare instruction sequences
    val baselineCode = extractCodeInstructions(baselineProgram)
    val newCode = extractCodeInstructions(newProgram)

    if (baselineCode == newCode) {
        presenter.printlnLine("")
        presenter.printlnLine(presenter.styleOk("✓ No code differences (generated IR instructions are identical)."))
    } else {
        val differences = findCodeDifferences(baselineCode, newCode)
        presenter.printlnLine("")
        presenter.printlnLine(presenter.styleFail("✗ Found ${differences.size} instruction difference(s) in code chunks."))

        // Show first few differences
        if (differences.isNotEmpty()) {
            presenter.printlnLine("")
            presenter.printlnLine("First differences:")
            differences.take(10).forEach { (index, baseline, new) ->
                presenter.printlnLine("  [$index] $baseline  →  $new")
            }
            if (differences.size > 10) {
                presenter.printlnLine("  ... and ${differences.size - 10} more differences")
            }
        }
        presenter.printlnLine("")
        presenter.printlnLine("  (Use 'diff' command on the .p8ir files for detailed comparison)")
    }
    presenter.printlnLine("")
}

private fun metricDelta(newVal: Long, baselineVal: Long): String {
    val delta = newVal - baselineVal
    val pct = if (baselineVal != 0L) (delta * 100.0 / baselineVal) else 0.0
    return when {
        delta == 0L -> "no change"
        delta > 0L -> "+$delta (+${pct.toInt()}%)"
        else -> "$delta (${pct.toInt()}%)"
    }
}

private fun metricDelta(newVal: Int, baselineVal: Int): String = metricDelta(newVal.toLong(), baselineVal.toLong())

data class InstructionDiff(val index: Int, val baseline: String, val new: String)

private fun findCodeDifferences(baseline: List<String>, new: List<String>): List<InstructionDiff> {
    val diffs = mutableListOf<InstructionDiff>()
    val maxLines = maxOf(baseline.size, new.size)
    for (i in 0 until maxLines) {
        val newLine = if (i < new.size) new[i] else "<end>"
        val baselineLine = if (i < baseline.size) baseline[i] else "<end>"
        if (newLine != baselineLine) {
            diffs.add(InstructionDiff(i, baselineLine, newLine))
        }
    }
    return diffs
}

data class IrMetrics(val instructions: Int, val chunks: Int, val registers: Int)

private fun extractIrMetrics(program: prog8.intermediate.IRProgram): IrMetrics {
    var instructions = 0
    var chunks = 0
    val readRegs = mutableSetOf<prog8.intermediate.VirtualRegister>()
    val writeRegs = mutableSetOf<prog8.intermediate.VirtualRegister>()
    
    // Count chunks and instructions from all subroutines (loop-aware via shared traversal)
    program.allSubs().forEach { sub ->
        sub.forEachChunk { chunks++ }
        sub.forEachInstruction { ins ->
            instructions++

            // Extract register usage from each instruction
            readRegs.addAll(ins.uses)
            writeRegs.addAll(ins.definitions)
        }
    }
    
    // Also count global init chunks
    program.globalInits.instructions.forEach { ins ->
        readRegs.addAll(ins.uses)
        writeRegs.addAll(ins.definitions)
    }
    
    val registers = readRegs.size + writeRegs.size
    return IrMetrics(instructions, chunks, registers)
}

private fun extractCodeInstructions(program: prog8.intermediate.IRProgram): List<String> {
    val code = mutableListOf<String>()
    
    // Get all instructions from all subroutines (loop-aware via shared traversal)
    program.allSubs().forEach { sub ->
        sub.forEachInstruction { ins ->
            code.add(ins.toString())
        }
    }
    
    return code
}



private const val maxLibsearchHits = 100

private fun scanLibraryFiles(dump: String?, searchPattern: String?, plainText: Boolean) {
    val presenter = createPresenter(plainText)
    val libraryPrefix = "/prog8lib"

    val dumpPath = if(dump!=null) pathFrom(dump) else null
    val pattern = searchPattern?.toRegex(RegexOption.IGNORE_CASE)
    if(pattern!=null) {
        presenter.printlnLine("You can also have a look in the documentation for the libraries at https://prog8.readthedocs.io/en/latest/libraries.html")
        presenter.printlnLine("The library source files are available in the Github repository at https://github.com/irmen/prog8/tree/master/compiler/res/prog8lib")
        presenter.printlnLine("Searching for pattern '$searchPattern' in embedded library files.")
        presenter.printlnLine("")
    }
    if(dumpPath!=null) {
        presenter.printlnLine("Dumping embedded library files into $dumpPath")
        presenter.printlnLine("")
        dumpPath.createDirectories()
        val license = dumpPath / "${libraryPrefix.drop(1)}-${prog8.buildversion.VERSION}/LICENSE.txt"
        license.parent.createDirectories()
        license.writeText("These library files belong to the Prog8 compiler project, see https://github.com/irmen/prog8/\n" +
        "They are licensed under the GNU GPL 3.0 software license, see https://www.gnu.org/licenses/gpl.html\n")
        presenter.printlnLine("Note: the exported library source files have the same software license as the compiler itself.")
        presenter.printlnLine("")
    }

    var sharedModuleDisplayNames: Map<String, String> = emptyMap()
    fun displayLibraryPath(path: Path): String {
        val relativePath = path.absolutePathString().drop(libraryPrefix.length+1)
        return sharedModuleDisplayNames[relativePath] ?: relativePath
    }

    fun search(path: Path, currentPattern: Regex, maxHits: Int = Int.MAX_VALUE): List<Triple<String, Int, String>> {
        val hits = mutableListOf<Triple<String, Int, String>>()
        path.useLines { lines ->
            lines.forEachIndexed { index, line ->
                if (currentPattern.containsMatchIn(line)) {
                    hits.add(Triple(displayLibraryPath(path), index + 1, line.trimStart()))
                    if (hits.size >= maxHits) return@useLines
                }
            }
        }
        return hits
    }

    fun dump(path: Path) {
        val targetfolder = dumpPath!! / (path.first().pathString + "-${prog8.buildversion.VERSION}")
        val target = targetfolder / path.pathString.drop(libraryPrefix.length+1)
        target.parent.createDirectories()
        target.writeBytes(path.readBytes())
    }

    // Get the location of the current JAR
    val jarUrl = object {}.javaClass.protectionDomain.codeSource.location
    FileSystems.newFileSystem(URI.create("jar:$jarUrl"), emptyMap<String, String>()).use { fs ->
        val dir = fs.getPath(libraryPrefix)
        val allFiles = Files.walk(dir).use { paths -> paths.filter { Files.isRegularFile(it) }.toList() }
        if (searchPattern != null) {
            // Shared modules are implementation details. Show the public module
            // name used by their target-specific wrappers when it is unambiguous.
            val sharedModuleNames = allFiles
                .filter { it.parent == dir && it.fileName.toString().startsWith("shared_") }
                .map { it.fileName.toString().removeSuffix(".p8") }
                .toSet()
            val sharedModuleImporters = mutableMapOf<String, MutableSet<String>>()
            val importRegex = Regex("""(?m)^\s*%import\s+([A-Za-z_][A-Za-z0-9_]*)\b""")
            allFiles
                .filter { it.fileName.toString().endsWith(".p8") && !it.fileName.toString().startsWith("shared_") }
                .forEach { importer ->
                    val importerName = importer.fileName.toString()
                    importRegex.findAll(importer.readText()).forEach { match ->
                        val importedModule = match.groupValues[1]
                        if (importedModule in sharedModuleNames)
                            sharedModuleImporters.getOrPut(importedModule) { mutableSetOf() }.add(importerName)
                    }
                }
            sharedModuleDisplayNames = sharedModuleImporters.mapNotNull { (moduleName, importers) ->
                importers.singleOrNull()?.let { "$moduleName.p8" to it }
            }.toMap()
            val p = pattern!!
            val allHits = mutableListOf<Triple<String, Int, String>>()
            for (file in allFiles) {
                val remaining = maxLibsearchHits - allHits.size
                if (remaining <= 0) break
                allHits += search(file, p, remaining)
            }
            if (allHits.isEmpty() && searchPattern.length >= 2 && searchPattern.none { it in "\\.[]{}()^$|?*+" }) {
                val fuzzyPatternString = searchPattern.map { Regex.escape(it.toString()) }.joinToString(".{0,3}?")
                val fuzzyPattern = fuzzyPatternString.toRegex(RegexOption.IGNORE_CASE)
                presenter.printlnLine("No exact matches found. Trying fuzzy search...")
                presenter.printlnLine("")
                for (file in allFiles) {
                    val remaining = maxLibsearchHits - allHits.size
                    if (remaining <= 0) break
                    allHits += search(file, fuzzyPattern, remaining)
                }
            }
            presenter.printHitsTable(allHits)
            if (allHits.size >= maxLibsearchHits) {
                presenter.printlnLine("... (showing first $maxLibsearchHits hits, use a more specific pattern to narrow results)")
            }
        } else if (dumpPath != null) {
            allFiles.forEach { dump(it) }
        }
    }
}


// ---- daemon client ----

private fun compileViaDaemon(compilerArgs: CompilerArguments, plainText: Boolean): DaemonResponse? {
    val socketPath = CompilerDaemon.getDefaultSocketPath()
    var channel = connectToDaemon(socketPath)
    var wasExisting = true
    // Suppress the informational daemon messages when output should be quiet,
    // or when only a symbol/variable dump is requested (its output must not be polluted).
    // This also starts the daemon itself in quiet mode (no banner on stderr, which would
    // otherwise pollute e.g. a redirected `-dumpsymbols` output file).
    val silent = compilerArgs.quietAll || compilerArgs.dumpSymbols || compilerArgs.dumpVariables

    if (channel == null) {
        wasExisting = false
        if (!silent) println("Starting prog8c daemon...")
        if (!startDaemonProcess(silent)) {
            System.err.println("Failed to start prog8c daemon")
            return null
        }
        channel = connectToDaemon(socketPath, 4_000)
        if (channel == null) {
            System.err.println("prog8c daemon did not start in time")
            return null
        }
        if (!silent) println("prog8c daemon started.")
    } else {
        if (!silent) println("Using existing prog8c daemon at $socketPath")
    }

    printCompileStart(compilerArgs)
    val response = communicateWithDaemon(channel, compilerArgs, plainText)
    if (response != null && (response.ok || !wasExisting || response.versionError == null)) return response

    // Existing daemon rejected us (version mismatch) and has self-terminated.
    // Start a fresh daemon.
    if (!silent) println("Starting new prog8c daemon (previous was stale)...")
    if (!startDaemonProcess(silent)) {
        System.err.println("Failed to start prog8c daemon")
        return null
    }
    channel = connectToDaemon(socketPath, 4_000)
    if (channel == null) {
        System.err.println("prog8c daemon did not start in time")
        return null
    }
    if (!silent) println("prog8c daemon (new) started.")

    return communicateWithDaemon(channel, compilerArgs, plainText)
}

private fun printCompileStart(args: CompilerArguments) {
    if (args.quietAll)
        return
    val programPath = args.filepath.toAbsolutePath().normalize()
    val display = args.cwd.toAbsolutePath().relativize(programPath)
    println("Compiling program $display")
    println("Compiler target: ${getCompilationTargetByName(args.compilationTarget).name}")
}

private fun startDaemonProcess(quiet: Boolean = false): Boolean {
    return try {
        val javaHome = System.getProperty("java.home")
        val javaCmd = "$javaHome/bin/java"
        val classpath = System.getProperty("java.class.path")

        // Shadow JAR (fat JAR with Main-Class manifest) takes priority
        val shadowJar = classpath.split(File.pathSeparatorChar)
            .firstOrNull { it.contains("prog8c") && it.endsWith("-all.jar") }

        val cmd = mutableListOf<String>()
        cmd.add(javaCmd)
        if (shadowJar != null) {
            cmd.addAll(listOf("-jar", shadowJar))
        } else {
            cmd.addAll(listOf("-cp", classpath, "prog8.CompilerMainKt"))
        }
        cmd.add("--daemon-server")
        if (quiet)
            cmd.add("--daemon-quiet")

        val pb = ProcessBuilder(cmd)
        pb.directory(ImportFileSystem.userHome.toFile())
        pb.inheritIO()
        pb.start()
        true
    } catch (e: Exception) {
        System.err.println("Cannot start daemon: ${e.message}")
        false
    }
}

private fun connectToDaemon(socketPath: Path): SocketChannel? {
    return try {
        val address = UnixDomainSocketAddress.of(socketPath)
        val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
        channel.connect(address)
        channel
    } catch (_: ConnectException) {
        null
    } catch (_: Exception) {
        null
    }
}

private fun connectToDaemon(socketPath: Path, timeoutMs: Long): SocketChannel? {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        connectToDaemon(socketPath)?.let { return it }
        Thread.sleep(100)
    }
    return null
}

private fun communicateWithDaemon(channel: SocketChannel, compilerArgs: CompilerArguments, plainText: Boolean): DaemonResponse? {
    try {
        val writer = BufferedWriter(OutputStreamWriter(Channels.newOutputStream(channel), Charsets.UTF_8))
        val reader = BufferedReader(InputStreamReader(Channels.newInputStream(channel), Charsets.UTF_8))

        val request = DaemonRequest(
            version = prog8.buildversion.BUILD_UNIX_TIME.toString(),
            plainText = plainText,
            filepath = compilerArgs.filepath.toString(),
            optimize = compilerArgs.optimize,
            writeAssembly = compilerArgs.writeAssembly,
            warnSymbolShadowing = compilerArgs.warnSymbolShadowing,
            warnImplicitTypeCasts = compilerArgs.warnImplicitTypeCasts,
            quietAll = compilerArgs.quietAll,
            quietAssembler = compilerArgs.quietAssembler,
            showTimings = compilerArgs.showTimings,
            asmListfile = compilerArgs.asmListfile,
            includeSourcelines = compilerArgs.includeSourcelines,
            newCodegen = compilerArgs.newCodegen,
            dumpVariables = compilerArgs.dumpVariables,
            dumpSymbols = compilerArgs.dumpSymbols,
            varsHighBank = compilerArgs.varsHighBank,
            varsGolden = compilerArgs.varsGolden,
            varsAddress = compilerArgs.varsAddress,
            compilationTarget = compilerArgs.compilationTarget,
            breakpointCpuInstruction = compilerArgs.breakpointCpuInstruction,
            printAst1 = compilerArgs.printAst1,
            printAst2 = compilerArgs.printAst2,
            ignoreFootguns = compilerArgs.ignoreFootguns,
            irComments = compilerArgs.irComments,
            stripUnused = compilerArgs.stripUnused,
            profilingInstrumentation = compilerArgs.profilingInstrumentation,
            traceImports = compilerArgs.traceImports,
            symbolDefs = compilerArgs.symbolDefs,
            sourceDirs = compilerArgs.sourceDirs,
            outputDir = compilerArgs.outputDir.toString(),
            outputFile = compilerArgs.outputFile?.toString(),
            cwd = compilerArgs.cwd.toString(),
            generateDocumentation = compilerArgs.generateDocumentation
        )

        val requestJson = DaemonProtocol.encodeRequest(request)
        writer.write(requestJson)
        writer.newLine()
        writer.flush()

        val responseJson = try {
            reader.readLine()
        } catch (e: IOException) {
            System.err.println("daemon connection lost: ${e.message}")
            return null
        }
        if (responseJson == null) {
            System.err.println("daemon connection lost")
            return null
        }

        val response = DaemonProtocol.decodeResponse(responseJson)

        if (response.versionError != null) {
            val silent = compilerArgs.quietAll || compilerArgs.dumpSymbols || compilerArgs.dumpVariables
            if (!silent)
                System.err.println(response.versionError)
            return response
        }

        print(response.stdout)
        System.out.flush()
        System.err.print(response.stderr)
        System.err.flush()

        return response
    } finally {
        try { channel.close() } catch (_: Exception) {}
    }
}
