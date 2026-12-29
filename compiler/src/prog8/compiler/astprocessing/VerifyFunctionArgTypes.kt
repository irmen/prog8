package prog8.compiler.astprocessing

import prog8.ast.IFunctionCall
import prog8.ast.Program
import prog8.ast.expressions.*
import prog8.ast.statements.*
import prog8.ast.walk.IAstVisitor
import prog8.code.INTERNED_STRINGS_MODULENAME
import prog8.code.core.*

internal class VerifyFunctionArgTypes(val program: Program, val options: CompilationOptions, val errors: IErrorReporter) : IAstVisitor {

    override fun visit(program: Program) {
        super.visit(program)

        // detect invalid (double) memory slabs
        for(slab in memorySlabs) {
            val other = memorySlabs.first { it.name==slab.name }
            if(other!==slab && (other.size!=slab.size || other.align!=slab.align)) {
                errors.err("memory block '${slab.name}' already exists with a different size and/or alignment at ${other.position}", slab.position)
            }
        }

        // check for missing reservations
        val slabNames = memorySlabs.map { it.name }.toSet()
        for (ref in memorySlabRefs) {
            if (ref.slabName !in slabNames) {
                errors.err("missing memory reservation with name '${ref.slabName}'", ref.position)
            }
        }

        // remove unused strings from interned strings block
        val internedBlock = program.allBlocks.singleOrNull { it.name == INTERNED_STRINGS_MODULENAME }
        internedBlock?.statements?.withIndex()?.reversed()?.forEach { [index, st] ->
            if(st is VarDecl && st.scopedName !in allStringRefs) {
                internedBlock.statements.removeAt(index)
            }
        }
    }

    override fun visit(identifier: IdentifierReference) {
        if(identifier.wasStringLiteral()) {
            allStringRefs.add(identifier.nameInSource)
        }
    }

    private val allStringRefs = mutableListOf<List<String>>()

    private class Slab(val name: String, val size: Int, val align: Int, val position: Position)
    private val memorySlabs = mutableListOf<Slab>()
    private val memorySlabRefs = mutableListOf<MemorySlabRef>()

    override fun visit(reservation: MemorySlabReservation) {
        memorySlabs.add(Slab(reservation.slabName, reservation.size.toInt(), reservation.align.toInt(), reservation.position))
    }

    override fun visit(ref: MemorySlabRef) {
        memorySlabRefs.add(ref)
    }

    override fun visit(functionCallExpr: FunctionCallExpression) {
        val error = checkTypes(functionCallExpr as IFunctionCall, program)
        if(error!=null)
            errors.err(error.first, error.second)

        super.visit(functionCallExpr)
    }

    override fun visit(functionCallStatement: FunctionCallStatement) {
        val error = checkTypes(functionCallStatement as IFunctionCall, program)
        if(error!=null)
            errors.err(error.first, error.second)

        super.visit(functionCallStatement)
    }

    override fun visit(decl: VarDecl) {
        if(options.zeropage==ZeropageType.DONTUSE && decl.zeropage == ZeropageWish.REQUIRE_ZEROPAGE) {
            // on targets that have no zeropage at all (m68k, virtual) this is just a warning so that
            // otherwise portable code still compiles; on 6502 targets the requirement is unsatisfiable
            if(options.compTarget.cpu.is6502)
                errors.err("zeropage usage has been disabled by options", decl.position)
            else
                errors.warn("@requirezp is redundant on the ${options.compTarget.name} target, it has no zeropage", decl.position)
        }

        super.visit(decl)
    }

    companion object {

        private fun argTypeCompatible(argDt: DataType, paramDt: DataType, target: ICompilationTarget): Boolean {
            if(argDt==paramDt)
                return true

            // on 32 bits platforms the pointer type is long, so long can be used as an (untyped) pointer
            val is32bit = target.POINTER_MEM_SIZE > 2u

            // there are some exceptions that are considered compatible, such as STR <> UWORD,  UWORD <> pointer
            if(argDt.isUnsignedWord)
                if((paramDt.isString || paramDt.isUnsignedByteArray || paramDt.isPointer))
                    return true
            if(argDt.isString) {
                if(paramDt.isUnsignedWord || paramDt.isUnsignedByteArray)
                    return true
                if(paramDt.isPointer && paramDt.sub==BaseDataType.UBYTE)
                    return true
            }

            // if array is passed, check if the parameter type is pointer to array element type
            if(argDt.isArray && paramDt.isPointer) {
                if(argDt.sub==paramDt.sub)
                    return true
                // allow if element types have the same memory size (e.g. bool[] ↔ ^^ubyte, byte[] ↔ ^^ubyte, etc.)
                val aSub = argDt.sub
                val pSub = paramDt.sub
                if(aSub!=null && pSub!=null) {
                    val sameSize = (aSub.isByteOrBool && pSub.isByteOrBool) ||
                                   (aSub.isWord && pSub.isWord) ||
                                   (aSub.isLong && pSub.isLong)
                    if(sameSize)
                        return true
                }
            }

            // if expected is UWORD and actual is any pointer, we allow it on 16-bit-pointer targets
            // (uword is untyped pointer there, for backwards compatibility); on 32-bit-pointer targets
            // the widths differ, so this must be an explicit cast by the caller
            if(paramDt.isUnsignedWord && argDt.isPointer && !is32bit)
                return true

            // if expected is any pointer and actual is long, we allow it (long is untyped 32-bit pointer)
            if(paramDt.isPointer && argDt.base==BaseDataType.LONG && is32bit)
                return true

            // if expected is LONG and actual is an array, we allow it (address of array is a long on 32-bit targets)
            if(paramDt.isLong && argDt.isArray && is32bit)
                return true

            // if expected is LONG and actual is any pointer, we allow it (pointer is a long on m68k)
            if(paramDt.isLong && argDt.isPointer && is32bit)
                return true

            if(paramDt.isString && ((argDt.isPointer && argDt.sub==BaseDataType.UBYTE) || (argDt.isLong && is32bit)))
                return true

            return false
        }

        fun checkTypes(call: IFunctionCall, program: Program): Pair<String, Position>? {
            val argITypes = call.args.map { it.inferType(program) }
            val firstUnknownDt = argITypes.indexOfFirst { it.isUnknown }
            if(firstUnknownDt>=0) {
                // if an uword is expected but a pointer is provided, that is okay without a cast
                val identifier = call.args[0] as? IdentifierReference
                return if(identifier==null || identifier.targetStatement(program.builtinFunctions)!=null)
                    Pair("argument ${firstUnknownDt + 1} invalid argument type", call.args[firstUnknownDt].position)
                else
                    null
            }
            val argtypes = argITypes.map { it.getOrUndef() }
            val target = call.target.targetStatement(program.builtinFunctions)
            if (target is Subroutine) {
                val consideredParamTypes: List<DataType> = target.parameters.map { it.type }
                require(argtypes.size == consideredParamTypes.size)
                val mismatch = argtypes.zip(consideredParamTypes).indexOfFirst { !argTypeCompatible(it.first, it.second, program.target) }
                if(mismatch>=0) {
                    val actual = argtypes[mismatch]
                    val expected = consideredParamTypes[mismatch]
                    if (expected.isPointer) {
                        if (expected.sub?.isWord == true) {
                            val arg = call.args[mismatch]
                            val argArray = if(arg is AddressOf) arg.identifier else arg
                            return if(argArray?.inferType(program)?.getOrUndef()?.isSplitWordArray(program.target)==true)
                                Pair("argument ${mismatch + 1} cannot pass address to a split words array where a word pointer argument is expected, use a @nosplit word array instead", call.args[mismatch].position)
                            else
                                Pair("argument ${mismatch + 1} type mismatch, was: $actual expected: $expected", call.args[mismatch].position)
                        }
                        else if(actual.isPointer && actual.sub?.isByte==true) {
                            val addrOf = call.args[mismatch] as? AddressOf
                            if(addrOf!=null) {
                                val identType = addrOf.identifier?.inferType(program)?.getOrUndef()
                                if(identType?.isSplitWordArray(program.target)==true) {
                                    return Pair("argument ${mismatch + 1} type mismatch, was: $actual (because arg is a split word array) expected: $expected", call.args[mismatch].position)
                                }
                            }
                        }
                    }
                    return Pair("argument ${mismatch + 1} type mismatch, was: $actual expected: $expected", call.args[mismatch].position)
                }
                if(target.isAsmSubroutine) {
                    if(target.asmReturnvaluesRegisters.size>1) {
                        // multiple return values will NOT work inside an expression. Use an assignment first.
                        val parent = if(call is Statement) call.parent else if(call is Expression) call.parent else null
                        if (call !is FunctionCallStatement) {
                            val checkParent =
                                if(parent is TypecastExpression)
                                    parent.parent
                                else
                                    parent
                            if (checkParent !is Assignment && checkParent !is VarDecl) {
                                if (target.asmReturnvaluesRegisters.size>1) {
                                    return Pair("can't use subroutine call that returns multiple return values here", call.position)
                                }
                            }
                        }
                    }
                }
            }
            else if (target is BuiltinFunctionPlaceholder) {
                val func = BuiltinFunctions.getValue(target.name)
                val consideredParamTypes = func.parameters.map { it.possibleDatatypes }
                require(argtypes.size==consideredParamTypes.size)
                argtypes.zip(consideredParamTypes).forEachIndexed { index, pair ->
                    val anyCompatible = pair.second.any {
                        if(it.isArray)
                            pair.first.isArray
                        else
                            argTypeCompatible(pair.first, DataType.forDt(it), program.target)
                    }
                    if (!anyCompatible) {
                        val actual = pair.first
                        return if(pair.second.size==1) {
                            val expected = pair.second[0]
                            Pair("argument ${index + 1} type mismatch, was: $actual expected: $expected", call.args[index].position)
                        } else {
                            val expected = pair.second.toList().toString()
                            Pair("argument ${index + 1} type mismatch, was: $actual expected one of: $expected", call.args[index].position)
                        }
                    }
                }
            }

            return null
        }
    }
}
