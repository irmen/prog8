import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowWithMessage
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import prog8.code.core.*
import prog8.code.target.C64Target
import prog8.code.target.Cx16Target
import prog8.code.target.VMTarget
import prog8.intermediate.*
import prog8.vm.VirtualMachine
import prog8.vm.VmRunner

class TestVm: FunSpec( {

    fun getTestOptions(): CompilationOptions {
        val target = VMTarget()
        return CompilationOptions.builder(target)
            .output(OutputType.RAW)
            .zeropage(ZeropageType.DONTUSE)
            .floats(true)
            .compilerVersion("99.99")
            .loadAddress(target.PROGRAM_LOAD_ADDRESS)
            .memtopAddress(0xffffu)
            .build()
    }

    test("vm execution: empty program") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val vm = VirtualMachine(program)
        vm.callStack.shouldBeEmpty()
        vm.valueStack.shouldBeEmpty()
        vm.pcIndex shouldBe 0
        vm.stepCount shouldBe 0
        vm.run(false)
        vm.callStack.shouldBeEmpty()
        vm.valueStack.shouldBeEmpty()
        vm.pcIndex shouldBe 0
        vm.stepCount shouldBe 0
    }

    test("vm rejects frame-based IR (frameSize set)") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("testmain", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRSubroutine("testmain.testsub", emptyList(), emptyList(), Position.DUMMY, frameSize = 8)
        val code = IRCodeChunk(startSub.label, null)
        code += IRInstructions.returnVoid()
        startSub += code
        block += startSub
        program.addBlock(block)
        shouldThrow<IRParseException> { VirtualMachine(program) }
            .message!!.contains("not (yet) supported on the virtual machine") shouldBe true
    }

    test("vm rejects frame-based IR (FrameSlot memory reference)") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("testmain", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRSubroutine("testmain.testsub", emptyList(), emptyList(), Position.DUMMY)
        val code = IRCodeChunk(startSub.label, null)
        code += IRInstructions.storeZero(Opcode.STOREZM, IRDataType.BYTE, IRMemory.frameDirect(-1))
        code += IRInstructions.returnVoid()
        startSub += code
        block += startSub
        program.addBlock(block)
        shouldThrow<IRParseException> { VirtualMachine(program) }
            .message!!.contains("not (yet) supported on the virtual machine") shouldBe true
    }

    test("vm execution: modify memory") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("testmain", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRSubroutine("testmain.testsub", emptyList(), emptyList(), Position.DUMMY)
        val code = IRCodeChunk(startSub.label, null)
        code += IRInstruction(Opcode.NOP)
        code += IRInstructions.load(IRDataType.WORD, 1, 12345)
        code += IRInstructions.storeMemory(Opcode.STOREM, IRDataType.WORD, 1, IRMemory.direct(1000u))
        code += IRInstructions.returnVoid()
        startSub += code
        block += startSub
        program.addBlock(block)
        val vm = VirtualMachine(program)
        vm.memory.setUW(1000u, 0u)

        vm.memory.getUW(1000u) shouldBe 0u
        vm.callStack.shouldBeEmpty()
        vm.valueStack.shouldBeEmpty()
        vm.pcIndex shouldBe 0
        vm.stepCount shouldBe 0
        vm.run(false)
        vm.stepCount shouldBe 4
        vm.memory.getUW(1000u) shouldBe 12345u
        vm.callStack.shouldBeEmpty()
        vm.valueStack.shouldBeEmpty()
        vm.pcIndex shouldBe code.instructions.size-1
        vm.stepCount shouldBe code.instructions.size
    }

    test("vm executes pointer-indexed indirect memory references") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("testmain", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRSubroutine("testmain.testsub", emptyList(), emptyList(), Position.DUMMY)
        val code = IRCodeChunk(startSub.label, null)
        val pointer = 2
        val index = 3
        val value = 4
        code += IRInstructions.load(IRDataType.POINTER, pointer, 0x2000)
        code += IRInstructions.load(IRDataType.WORD, index, 1)
        code += IRInstructions.load(IRDataType.WORD, value, 0x1234)
        code += IRInstructions.storeMemory(
            Opcode.STOREI, IRDataType.WORD, value,
            IRMemory.indirectIndexed(pointer, index, IRDataType.WORD, scale = 2, displacement = 4)
        )
        code += IRInstructions.storeZero(
            Opcode.STOREZI, IRDataType.BYTE,
            IRMemory.indirectIndexed(pointer, index, IRDataType.WORD, scale = 2)
        )
        code += IRInstructions.loadMemory(
            Opcode.LOADI, IRDataType.WORD, 5,
            IRMemory.indirectIndexed(pointer, index, IRDataType.WORD, scale = 2, displacement = 4)
        )
        code += IRInstructions.loadMemory(
            Opcode.LOADIZ, IRDataType.BYTE, 6,
            IRMemory.indirectIndexed(pointer, index, IRDataType.WORD, scale = 2, displacement = 4)
        )
        code += IRInstructions.returnVoid()
        startSub += code
        block += startSub
        program.addBlock(block)

        val vm = VirtualMachine(program)
        vm.memory.setUB(0x2002u, 0xffu)
        vm.run(false)
        vm.memory.getUW(0x2006u) shouldBe 0x1234u   // 0x2000 + 1*2 + 4
        vm.memory.getUB(0x2002u) shouldBe 0u        // 0x2000 + 1*2
        vm.registers.getUW(5) shouldBe 0x1234u
        vm.registers.getUW(6) shouldBe 0x34u
    }

    test("vm loads label-valued array and struct initializers") {
        val target = VMTarget()
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), target)
        val block = IRBlock("main", false, IRBlock.Options(), Position.DUMMY)
        val targetChunk = IRCodeChunk("main.target", null)
        targetChunk += IRInstructions.returnVoid()
        block += targetChunk
        program.addBlock(block)

        val arrayType = DataType.arrayFor(BaseDataType.LONG, target)
        program.st.add(IRStStaticVariable(
            "main.array",
            arrayType,
            IRVariableInitializer.Array(listOf(IRStSymbolicReference.Symbol("main.target"))),
            1u,
            ZeropageWish.DONTCARE,
            0u,
            false
        ))
        program.st.add(IRStStructInstance(
            "main.instance",
            "main.State",
            listOf(IRStructInitValue(BaseDataType.POINTER, IRStSymbolicReference.Symbol("main.target"))),
            4u
        ))

        val vm = VirtualMachine(program)
        vm.memory.getUB(0u) shouldBe 0u
        vm.memory.getSL(0u) shouldBe 0x1000000
        vm.memory.getUL(4u) shouldBe 0x1000000u
        vm.artificialLabelAddresses.keys shouldBe setOf(0x1000000u)
    }

    test("asmsub not supported in vm even with IR") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("main", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRAsmSubroutine(
            "main.asmstart",
            0x2000u,
            emptySet(),
            false,
            emptyList(),
            emptyList(),
            IRInlineAsmChunk("main.asmstart", "return", false, null),
            Position.DUMMY
        )
        block += startSub
        program.addBlock(block)
        shouldThrowWithMessage<IRParseException>("vm does not support asmsubs (use normal sub): main.asmstart") {
            VirtualMachine(program)
        }
    }

    test("vmrunner") {
        val runner = VmRunner()
        val irSource="""<?xml version="1.0" encoding="utf-8"?>
<PROGRAM NAME="test" COMPILERVERSION="99.99" IRFORMAT="8">
<OPTIONS>
</OPTIONS>

<ASMSYMBOLS>
</ASMSYMBOLS>

<VARS>

<NOINITCLEAN>
</NOINITCLEAN>
<NOINITDIRTY>
</NOINITDIRTY>
<INIT>
</INIT>

<STRUCTINSTANCESNOINIT>
</STRUCTINSTANCESNOINIT>
<STRUCTINSTANCES>
</STRUCTINSTANCES>

<CONSTANTS>
</CONSTANTS>

<MEMORYMAPPED>
</MEMORYMAPPED>

<MEMORYSLABS>
</MEMORYSLABS>

</VARS>

<INITGLOBALS>
</INITGLOBALS>

<BLOCK NAME="main" ADDRESS="" LIBRARY="false" FORCEOUTPUT="false" ALIGN="NONE" POS="[unittest: line 42 col 1-9]">
</BLOCK>
</PROGRAM>
"""
        runner.runProgram(irSource, false)
    }

    test("vm machine float bits") {
        val cx16machine = Cx16Target()
        cx16machine.getFloatAsmBytes(Math.PI) shouldBe $$"$82, $49, $0f, $da, $a2"
        val c64machine = C64Target()
        c64machine.getFloatAsmBytes(Math.PI) shouldBe $$"$82, $49, $0f, $da, $a2"

        val vm = VMTarget()
        vm.getFloatAsmBytes(Math.PI) shouldBe $$"$40, $09, $21, $fb, $54, $44, $2d, $18"
    }

    test("vm signed long division") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("main", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRSubroutine("main.test", emptyList(), emptyList(), Position.DUMMY)
        val code = IRCodeChunk(startSub.label, null)

        code += IRInstructions.move(IRDataType.LONG, 1, 3)
        code += IRInstructions.move(IRDataType.LONG, 2, 4)
        code += IRInstructions.binary(Opcode.DIVSR, IRDataType.LONG, 1, 2)
        code += IRInstructions.returnVoid()

        startSub += code
        block += startSub
        program.addBlock(block)

        val vm = VirtualMachine(program)
        vm.registers.setSL(3, 100)
        vm.registers.setSL(4, 7)
        vm.run(false)
        vm.registers.getSL(1) shouldBe 14
    }

    test("vm signed long modulo") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("main", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRSubroutine("main.test", emptyList(), emptyList(), Position.DUMMY)
        val code = IRCodeChunk(startSub.label, null)

        code += IRInstructions.move(IRDataType.LONG, 1, 2)
        code += IRInstructions.binaryImmediate(Opcode.MODS, IRDataType.LONG, 1, 7)
        code += IRInstructions.returnVoid()

        startSub += code
        block += startSub
        program.addBlock(block)

        val vm = VirtualMachine(program)
        vm.registers.setSL(2, 100)
        vm.run(false)
        vm.registers.getSL(1) shouldBe 2
    }

    test("vm signed long division constant divisor") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("main", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRSubroutine("main.test", emptyList(), emptyList(), Position.DUMMY)
        val code = IRCodeChunk(startSub.label, null)

        code += IRInstructions.move(IRDataType.LONG, 1, 2)
        code += IRInstructions.binaryImmediate(Opcode.DIVS, IRDataType.LONG, 1, 8)
        code += IRInstructions.returnVoid()

        startSub += code
        block += startSub
        program.addBlock(block)

        val vm = VirtualMachine(program)
        vm.registers.setSL(2, 50)
        vm.run(false)
        vm.registers.getSL(1) shouldBe 6
    }

    test("vm signed long division by zero") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("main", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRSubroutine("main.test", emptyList(), emptyList(), Position.DUMMY)
        val code = IRCodeChunk(startSub.label, null)

        code += IRInstructions.move(IRDataType.LONG, 1, 3)
        code += IRInstructions.move(IRDataType.LONG, 2, 4)
        code += IRInstructions.binary(Opcode.DIVSR, IRDataType.LONG, 1, 2)
        code += IRInstructions.returnVoid()

        startSub += code
        block += startSub
        program.addBlock(block)

        val vm = VirtualMachine(program)
        vm.registers.setSL(3, 100)
        vm.registers.setSL(4, 0)
        vm.run(false)
        vm.registers.getSL(1) shouldBe Int.MAX_VALUE
    }

    test("vm register usage: LOADI") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("main", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRSubroutine("main.test", emptyList(), emptyList(), Position.DUMMY)
        val code = IRCodeChunk(startSub.label, null)

        // BWL: memory[pointer register + displacement] -> destination register
        code += IRInstructions.loadMemory(Opcode.LOADI, IRDataType.WORD, 1, IRMemory.indirect(2, 10))
        // FLOAT: memory[pointer register + displacement] -> float destination register
        code += IRInstructions.loadMemory(Opcode.LOADI, IRDataType.FLOAT, 3, IRMemory.indirect(2, 20))
        code += IRInstructions.returnVoid()

        startSub += code
        block += startSub
        program.addBlock(block)

        val vm = VirtualMachine(program)
        vm.registers.setUW(2, 1000u)
        vm.memory.setUW(1010u, 1234u)
        vm.memory.setFloat(1020u, 3.14)
        vm.run(false)

        vm.registers.getUW(1) shouldBe 1234u
        vm.registers.getFloat(RegisterNum(3)) shouldBe 3.14
    }

    test("vm execution: LOADP_DEC/STOREP_DEC pre-decrement the pointer before the access") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("main", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRSubroutine("main.test", emptyList(), emptyList(), Position.DUMMY)
        val code = IRCodeChunk(startSub.label, null)

        code += IRInstructions.loadMemory(Opcode.LOADP_DEC, IRDataType.WORD, 1, IRMemory.direct(2000u))
        code += IRInstructions.storeMemory(Opcode.STOREP_DEC, IRDataType.WORD, 2, IRMemory.direct(2000u))
        code += IRInstructions.loadMemory(Opcode.LOADP_DEC, IRDataType.BYTE, 3, IRMemory.direct(2010u))
        code += IRInstructions.storeMemory(Opcode.STOREP_DEC, IRDataType.BYTE, 4, IRMemory.direct(2010u))
        code += IRInstructions.returnVoid()

        startSub += code
        block += startSub
        program.addBlock(block)

        val vm = VirtualMachine(program)
        vm.memory.setSL(2000u, 3004)
        vm.memory.setUW(3002u, 0x1234u)
        vm.registers.setUW(2, 0x5678u)
        vm.memory.setSL(2010u, 4008)
        vm.memory.setUB(4007u, 0x9au)
        vm.registers.setUB(4, 0xbcu)
        vm.run(false)

        vm.registers.getUW(1) shouldBe 0x1234u
        vm.memory.getSL(2000u) shouldBe 3000
        vm.memory.getUW(3000u) shouldBe 0x5678u
        vm.registers.getUB(3) shouldBe 0x9au
        vm.memory.getSL(2010u) shouldBe 4006
        vm.memory.getUB(4006u) shouldBe 0xbcu
    }

    test("vm register usage: LOADX") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("main", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRSubroutine("main.test", emptyList(), emptyList(), Position.DUMMY)
        val code = IRCodeChunk(startSub.label, null)

        // BWL: memory[base + index register * scale] -> destination register
        code += IRInstructions.loadMemory(Opcode.LOADX, IRDataType.WORD, 1, IRMemory.indexed(1000u, 2, IRDataType.WORD))
        // FLOAT: memory[base + index register * scale] -> float destination register
        code += IRInstructions.loadMemory(Opcode.LOADX, IRDataType.FLOAT, 3, IRMemory.indexed(2000u, 2, IRDataType.WORD))
        code += IRInstructions.returnVoid()

        startSub += code
        block += startSub
        program.addBlock(block)

        val vm = VirtualMachine(program)
        vm.registers.setUB(2, 10u)
        vm.memory.setUW(1010u, 5678u)
        vm.memory.setFloat(2010u, 2.718)
        vm.run(false)

        vm.registers.getUW(1) shouldBe 5678u
        vm.registers.getFloat(RegisterNum(3)) shouldBe 2.718
    }

    test("vm register usage: STOREI") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("main", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRSubroutine("main.test", emptyList(), emptyList(), Position.DUMMY)
        val code = IRCodeChunk(startSub.label, null)

        // BWL: source register -> memory[pointer register + displacement]
        code += IRInstructions.storeMemory(Opcode.STOREI, IRDataType.WORD, 1, IRMemory.indirect(2, 10))
        // FLOAT: float source register -> memory[pointer register + displacement]
        code += IRInstructions.storeMemory(Opcode.STOREI, IRDataType.FLOAT, 3, IRMemory.indirect(2, 20))
        code += IRInstructions.returnVoid()

        startSub += code
        block += startSub
        program.addBlock(block)

        val vm = VirtualMachine(program)
        vm.registers.setUW(1, 9999u)
        vm.registers.setFloat(RegisterNum(3), 1.23)
        vm.registers.setUW(2, 1000u)
        vm.run(false)

        vm.memory.getUW(1010u) shouldBe 9999u
        vm.memory.getFloat(1020u) shouldBe 1.23
    }

    test("vm register usage: STOREX") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("main", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRSubroutine("main.test", emptyList(), emptyList(), Position.DUMMY)
        val code = IRCodeChunk(startSub.label, null)

        // BWL: source register -> memory[base + index register * scale]
        code += IRInstructions.storeMemory(Opcode.STOREX, IRDataType.WORD, 1, IRMemory.indexed(1000u, 2, IRDataType.WORD))
        // FLOAT: float source register -> memory[base + index register * scale]
        code += IRInstructions.storeMemory(Opcode.STOREX, IRDataType.FLOAT, 3, IRMemory.indexed(2000u, 2, IRDataType.WORD))
        code += IRInstructions.returnVoid()

        startSub += code
        block += startSub
        program.addBlock(block)

        val vm = VirtualMachine(program)
        vm.registers.setUW(1, 8888u)
        vm.registers.setFloat(RegisterNum(3), 4.56)
        vm.registers.setUB(2, 10u)
        vm.run(false)

        vm.memory.getUW(1010u) shouldBe 8888u
        vm.memory.getFloat(2010u) shouldBe 4.56
    }

    test("vm register usage: LSR.l") {
        val program = IRProgram("test", IRSymbolTable(), getTestOptions(), VMTarget())
        val block = IRBlock("main", false, IRBlock.Options(), Position.DUMMY)
        val startSub = IRSubroutine("main.test", emptyList(), emptyList(), Position.DUMMY)
        val code = IRCodeChunk(startSub.label, null)

        code += IRInstructions.unary(Opcode.LSR, IRDataType.LONG, 1)
        code += IRInstructions.returnVoid()

        startSub += code
        block += startSub
        program.addBlock(block)

        val vm = VirtualMachine(program)
        vm.registers.setSL(1, -1) // 0xFFFFFFFF
        vm.run(false)
        // Logical shift right of 0xFFFFFFFF should be 0x7FFFFFFF (2147483647)
        vm.registers.getSL(1) shouldBe 2147483647
    }
})
