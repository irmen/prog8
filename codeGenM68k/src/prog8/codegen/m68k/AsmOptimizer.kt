package prog8.codegen.m68k

import prog8.code.core.CpuType

// M68k assembly-level peephole optimizer over a MutableList<String> of assembly lines: only
// lines a peephole matches are modified or removed (comments stay intact), and all passes
// re-run until a full pass makes no changes. Add a pass by registering it in optimizeAssembly().

internal fun optimizeAssembly(lines: MutableList<String>, cpu: CpuType = CpuType.M68000) {
    val pretrimmed = lines.map { it.trimStart() }.toMutableList()
    var filt = filteredLines(pretrimmed)

    /** Applies modifications and refreshes the filtered instruction view. */
    fun apply(mods: List<Modification>): Boolean {
        if (mods.isEmpty()) return false
        applyModifications(mods, lines, pretrimmed)
        filt = filteredLines(pretrimmed)
        return true
    }

    while (true) {
        var modified = false

        fun applyAndMark(mods: List<Modification>): Boolean {
            if (!apply(mods)) return false
            modified = true
            return true
        }

        /** Runs a standalone pass until it no longer finds modifications, so self-cascading patterns converge within the round. */
        fun runToFixpoint(pass: (List<IndexedValue<String>>) -> List<Modification>) {
            while (applyAndMark(pass(filt))) { }
        }

        /** Runs a single optimization pass: applies any modifications, then recomputes the line windows. */
        fun runPass(
            mods: List<Modification>,
            windowSize: Int,
            currentLines: List<List<TrimmedLine>>
        ): List<List<TrimmedLine>> {
            if (applyAndMark(mods))
                return getLinesBy(filt, lines, windowSize)
            return currentLines
        }

        var by2 = getLinesBy(filt, lines, 2)
        by2 = runPass(optimizeJmpToNextLabel(by2), 2, by2)
        by2 = runPass(optimizeTailCall(by2), 2, by2)
        by2 = runPass(optimizeRedundantTst(by2), 2, by2)
        by2 = runPass(optimizeSwapBack(by2), 2, by2)
        by2 = runPass(optimizeRedundantMovePair(by2), 2, by2)
        by2 = runPass(optimizeStoreReloadToRegCopy(by2), 2, by2)
        by2 = runPass(optimizeRedundantExt(by2), 2, by2)
        // pointer-indexed staging cleanups: collapse the pointer-stage/D0-bounce/add trio into
        // one add.l, and drop the first of two consecutive identical An stagings. Applied before
        // the window-based passes so branch removals can then join straight-line runs.
        runToFixpoint { optimizeStagedAddCollapse(lines, it) }
        runToFixpoint { optimizeRedundantStagedMove(it) }
        runToFixpoint { optimizeStagedAddPair(lines, it) }
        runToFixpoint { optimizeLoadIntoCompare(lines, it) }
        runToFixpoint { optimizeDeadZeroExtendWriteback(it) }
        runToFixpoint { optimizePeaForStackArgs(lines, it) }
        runToFixpoint { optimizeBranchToBranchChain(lines, it) }
        runToFixpoint { optimizeStagingMoveFold(lines, it) }
        runToFixpoint { optimizeIndexedPointerLea(lines, it, cpu) }
        // single-line immediate-form rewrites: provably safe, no context needed.
        // plus single-line true no-ops (movea/exg with identical operands)
        // and the lsl #1 -> add dN,dN strength reduction.
        runToFixpoint {
            optimizeMoveqLongForm(lines, it) + optimizeAddSubQuick(lines, it) +
                optimizeMoveSelfNoOps(it) + optimizeLslOneToDouble(lines, it) +
                optimizeCmpZeroToTst(lines, it)
        }
        var by3 = getLinesBy(filt, lines, 3)
        by3 = runPass(optimizeConditionalOverJump(by3), 3, by3)
        // drop a `lea base,a0` when a0 already holds that same base.
        // a0 is a real CPU register, so this pass is independent of the
        // p8_regfile layout and of the register allocator. Runs inside the
        // loop: branch removals above can join straight-line runs and reveal
        // more, and lea removals can in turn enable further branch removals.
        runToFixpoint { optimizeRedundantLea(it) }
        // fold move+address-arithmetic into lea; creates lea lines the pass above may trim next round.
        runToFixpoint { optimizeAddressArithmetic(lines, it) }
        // standalone add/sub immediate on An; runs after the move+add fold above so it cannot hide that pattern
        runToFixpoint { optimizeAddSubAddressLea(lines, it) }

        // DBRA peephole for repeat loops is now obsolete: counted loops are emitted as IRLoopChunk and directly translated to dbra.
        // The old REGFILE-DEPENDENT pattern (move #N,p8_regfile+slot / label: body / subq #1,slot / bne label) no longer occurs.

        // fold move-#N plus operate into the immediate form; creates addi/andi/ori
        // lines other passes (tst removal, moveq forms) consume next round.
        runToFixpoint { optimizeConstOperateFold(lines, it) }

        if (!modified)
            break
    }
    // A5 .w form: rewrite move.w #N,dK to moveq #N,dK when safe (no longword read of dK
    // before a full write or block boundary in the same basic block).
    val moveqMods = optimizeMoveqWordForm(lines, filt)
    if (moveqMods.isNotEmpty()) {
        applyModifications(moveqMods, lines, pretrimmed)
    }
}

/**
 * Remove `lea base,a0` instructions that recompute a base a0 is already known to hold. The lea
 * itself is required (the m68k has no absolute-indexed addressing), but a sequence of accesses
 * to the same array reloads the base several times over.
 */
private fun optimizeRedundantLea(filtered: List<IndexedValue<String>>): List<Modification> {
    // Control transfers end the tracked value (a call clobbers a0); conditional branches
    // are included via dbcc and the unconditional set, their label resets it.
    // A lea whose destination is a0, and the value it leaves there.
    fun leaBase(instr: String): String? {
        if (!instr.startsWith("lea ") && !instr.startsWith("lea\t"))
            return null
        val operands = instr.substringAfter(' ').substringBefore(';')
        val parts = operands.split(',', limit = 2)
        if (parts.size != 2 || parts[1].trim() != SCRATCH_A0)
            return null
        return parts[0].trim()
    }

    val mods = mutableListOf<Modification>()
    var a0Base: String? = null
    for (entry in filtered) {
        val value = entry.value
        val instr = value.instructionPart()
        if (hasLabel(value)) {
            // fallthrough into a label is fine, but the label may also be entered from elsewhere
            a0Base = null
            continue
        }
        val mnemonic = instr.substringBefore(' ').substringBefore('\t').lowercase()
        if (mnemonic in controlTransfersNoConditionals) {
            a0Base = null
            continue
        }
        val base = leaBase(instr.lowercase())
        if (base != null) {
            if (base == a0Base)
                mods.add(Modification(entry.index, remove = true, replacement = null))
            else
                a0Base = base
            continue
        }
        // Any non-parenthesised mention of a0 means it is written; the postincrement/
        // predecrement addressing modes advance a0 even though the register sits inside
        // parentheses, so they invalidate the tracked base too.
        if (instr.replace(parenthesised, "").contains(SCRATCH_A0, ignoreCase = true) ||
            SCRATCH_A0 in sideEffectAddressRegs(instr))
            a0Base = null
    }
    return mods
}

/** Parse an m68k `#` numeric immediate (decimal/`$`/`0x`, with simple + - * / % and parentheses) or null. */
private fun parseImmediate(imm: String): Long? {
    val text = imm.trim()
    if (!text.startsWith("#"))
        return null
    val body = text.substring(1).trim()
    if (body.isEmpty())
        return null
    val parser = ImmediateExpressionParser(body)
    val value = parser.parseExpression() ?: return null
    return if (parser.atEnd()) value else null
}

private class ImmediateExpressionParser(private val text: String) {
    private var index = 0

    fun atEnd(): Boolean {
        skipSpaces()
        return index >= text.length
    }

    fun parseExpression(): Long? {
        var value = parseTerm() ?: return null
        while (true) {
            skipSpaces()
            if (index >= text.length) return value
            val op = text[index]
            if (op != '+' && op != '-') return value
            index++
            val rhs = parseTerm() ?: return null
            value = if (op == '+') value + rhs else value - rhs
        }
    }

    private fun parseTerm(): Long? {
        var value = parseFactor() ?: return null
        while (true) {
            skipSpaces()
            if (index >= text.length) return value
            val op = text[index]
            if (op != '*' && op != '/' && op != '%') return value
            index++
            val rhs = parseFactor() ?: return null
            if ((op == '/' || op == '%') && rhs == 0L) return null
            value = when (op) {
                '*' -> value * rhs
                '/' -> value / rhs
                else -> value % rhs
            }
        }
    }

    private fun parseFactor(): Long? {
        skipSpaces()
        if (index >= text.length) return null
        val c = text[index]
        if (c == '+') {
            index++
            return parseFactor()
        }
        if (c == '-') {
            index++
            return parseFactor()?.let { -it }
        }
        if (c == '(') {
            index++
            val value = parseExpression() ?: return null
            skipSpaces()
            if (index >= text.length || text[index] != ')') return null
            index++
            return value
        }
        if (c == '$') {
            val start = ++index
            advanceWhile { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            if (index == start) return null
            return text.substring(start, index).toLongOrNull(16)
        }
        if (c == '0' && index + 1 < text.length && (text[index + 1] == 'x' || text[index + 1] == 'X')) {
            val start = index + 2
            index = start
            advanceWhile { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            if (index == start) return null
            return text.substring(start, index).toLongOrNull(16)
        }
        val start = index
        advanceWhile { it in '0'..'9' }
        if (index == start) return null
        return text.substring(start, index).toLongOrNull()
    }

    private inline fun advanceWhile(predicate: (Char) -> Boolean) {
        while (index < text.length && predicate(text[index])) index++
    }

    private fun skipSpaces() {
        while (index < text.length && text[index].isWhitespace()) index++
    }
}

/**
 * Rewrite `move.l #N,dK` to `moveq #N,dK` when N fits in -128..127 (normalizing
 * unsigned 32-bit forms like $FFFFFF80 to their signed value). Always safe with no
 * forward scan: both are full 32-bit writes with identical flags. Symbol immediates
 * (`#label`) fail parsing and are skipped.
 */
private fun optimizeMoveqLongForm(lines: List<String>, filtered: List<IndexedValue<String>>): List<Modification> {

    val mods = mutableListOf<Modification>()

    for (entry in filtered) {
        val instr = entry.value.instructionPart().lowercase()
        if (!instr.startsWith("move.l"))
            continue
        val operands = entry.value.instructionOperands() ?: continue
        val parts = operands.split(',', limit = 2)
        if (parts.size != 2)
            continue
        val dst = parts[1].trim().lowercase()
        if (!dst.isDataReg())
            continue
        val value = parseImmediate(parts[0]) ?: continue
        val signed = if (value > 0x7fffffffL) value - 0x100000000L else value
        if (signed !in -128..127)
            continue
        val originalLine = lines[entry.index]
        val originalIndent = originalLine.takeWhile { it.isWhitespace() }
        val label = keepLabel(entry.value)
        val labelPrefix = if (label.isNotEmpty()) "$label  " else ""
        mods.add(Modification(entry.index, false, "$originalIndent$labelPrefix" + "moveq  #$signed,$dst"))
    }

    return mods
}

/**
 * Rewrite `add.S #N,dst` / `sub.S #N,dst` / `adda`/`suba` to `addq`/`subq` for N in
 * 1..8, flipping the operation for N in -8..-1 (`add #-3` -> `subq #3`). Identical
 * flags, shorter encoding. Skips ccr/sr destinations (quick forms cannot target them)
 * and non-numeric immediates. Address-register destinations use the long size.
 */
private fun optimizeAddSubQuick(lines: List<String>, filtered: List<IndexedValue<String>>): List<Modification> {

    val mods = mutableListOf<Modification>()

    for (entry in filtered) {
        val instr = entry.value.instructionPart()
        val token = instr.substringBefore(' ').substringBefore('\t').lowercase()
        val base = token.substringBefore('.')
        val size = token.substringAfter('.', "")
        if (base !in setOf("add", "sub", "adda", "suba") || size !in setOf("b", "w", "l"))
            continue
        val operands = entry.value.instructionOperands() ?: continue
        val parts = operands.split(',', limit = 2)
        if (parts.size != 2)
            continue
        val dst = parts[1].trim()
        if (dst.lowercase() in setOf("ccr", "sr"))
            continue
        val isAddressDst = dst.isAddressReg() || dst.equals("sp", ignoreCase = true)
        if ((base == "adda" || base == "suba") && !isAddressDst)
            continue
        val value = parseImmediate(parts[0]) ?: continue
        val isAdd = base.startsWith("add")
        val quickBase = if (isAdd) "addq" else "subq"
        val flippedBase = if (isAdd) "subq" else "addq"
        val quickSize = if (isAddressDst) "l" else size
        val replacement = when {
            value in 1..8 -> "$quickBase.$quickSize  #$value,$dst"
            value in -8..-1 -> "$flippedBase.$quickSize  #${-value},$dst"
            else -> continue
        }
        val originalLine = lines[entry.index]
        val originalIndent = originalLine.takeWhile { it.isWhitespace() }
        val label = keepLabel(entry.value)
        val labelPrefix = if (label.isNotEmpty()) "$label  " else ""
        mods.add(Modification(entry.index, false, "$originalIndent$labelPrefix$replacement"))
    }

    return mods
}

/**
 * Rewrite standalone `add`/`sub`/`adda`/`suba #N,An` with signed-16 N (outside the
 * quick range) to `lea N(An),An`. Address arithmetic does not affect CCR, so this is
 * equivalent. Runs after [optimizeAddressArithmetic] so a preceding `move` plus
 * `add #N,An` is still folded into one `lea`.
 */
private fun optimizeAddSubAddressLea(lines: List<String>, filtered: List<IndexedValue<String>>): List<Modification> {
    val mods = mutableListOf<Modification>()
    for (entry in filtered) {
        val instr = entry.value.instructionPart()
        val token = instr.substringBefore(' ').substringBefore('\t').lowercase()
        val base = token.substringBefore('.')
        val size = token.substringAfter('.', "")
        if (base !in setOf("add", "sub", "adda", "suba") || size !in setOf("w", "l"))
            continue
        val operands = entry.value.instructionOperands() ?: continue
        val parts = operands.split(',', limit = 2)
        if (parts.size != 2)
            continue
        val dst = parts[1].trim()
        if (!(dst.isAddressReg() || dst.equals("sp", ignoreCase = true)))
            continue
        val value = parseImmediate(parts[0]) ?: continue
        if (value !in -32768..32767 || value in -8..8)
            continue
        val delta = if (base.startsWith("add")) value else -value
        val replacement = "lea  ($delta,$dst),$dst"
        val originalLine = lines[entry.index]
        val originalIndent = originalLine.takeWhile { it.isWhitespace() }
        val label = keepLabel(entry.value)
        val labelPrefix = if (label.isNotEmpty()) "$label  " else ""
        mods.add(Modification(entry.index, false, "$originalIndent$labelPrefix$replacement"))
    }
    return mods
}

/** Foldable lea base: only registers and `#` immediates, since those read no memory. */
private sealed interface LeaBase {
    /** address register: no memory read at all. */
    data class Register(val reg: String) : LeaBase
    /** numeric address: no memory read at all. */
    data class Absolute(val value: Long) : LeaBase
    /** immediate `#symbol[+off]`: an address constant, no memory read. */
    data class Symbol(val name: String, val off: Long) : LeaBase
}

private val addressArithOpPattern = Regex("^(addq|subq|adda|suba|add|sub)\\.([wl])$")
private val symbolBasePattern = Regex("^([^$():,\\s]+?)([+-]\\d+)?$")

/**
 * Displacement of an `(off,a5)` frame-slot operand in any emitted form
 * (`8(a5)`, `-2(a5)`, `(-8,a5)`, `(a5)`), or null. Frame slots are RAM by
 * construction, so access has no side effects.
 */
private fun parseFrameSlot(text: String): Long? {
    val t = text.trim()
    val lower = t.lowercase()
    val inner = when {
        lower.endsWith("(a5)") -> t.substring(0, t.length - 4)
        lower.endsWith(",a5)") && t.startsWith("(") -> t.substring(1, t.length - 4)
        else -> return null
    }
    if (inner.isEmpty())
        return 0L
    return inner.toLongOrNull()
}

/**
 * Split a `movea.l`/`move.l` source into a foldable lea base, or null when folding
 * is unsafe or impossible. Only registers and `#` immediates qualify: a memory
 * source loads a value, whereas `lea` would compute the address of that operand.
 * `$hex` sources are rejected (may be hardware registers whose read must not be
 * dropped); anything unparseable is rejected too.
 */
private fun parseLeaBase(src: String): LeaBase? {
    val text = src.trim()
    if (text.startsWith("#")) {
        val body = text.substring(1).trim()
        val num = try {
            when {
                body.startsWith("$") -> body.substring(1).toLong(16)
                body.startsWith("0x", ignoreCase = true) -> body.substring(2).toLong(16)
                else -> body.toLong()
            }
        } catch (_: NumberFormatException) {
            null
        }
        if (num != null)
            return LeaBase.Absolute(num)
        // `#symbol[+off]`: no memory read, fold symbolically.
        if (body.lowercase() in setOf("d0","d1","d2","d3","d4","d5","d6","d7","a0","a1","a2","a3","a4","a5","a6","a7","sp","pc","sr","ccr","usp"))
            return null
        val m = symbolBasePattern.matchEntire(body) ?: return null
        return LeaBase.Symbol(m.groupValues[1], m.groupValues[2].ifEmpty { "0" }.toLong())
    }
    if (text.isAddressReg())
        return LeaBase.Register(text.lowercase())
    // Anything else reads memory (frame slot, symbol, indexed operand), so its
    // value cannot be reproduced by a `lea`.
    return null
}

/**
 * Fold `movea.l`/`move.l X,aY` + address-size `add`/`sub #N,aY` into a single
 * `lea (N+X),aY`. Only address-register destinations (all such ops are flag-free
 * there); data-register destinations are never folded. `movea` sources fold freely
 * (`movea` sets no flags); `move.l` sources additionally need the flag scan, since
 * the move sets N/Z that the folded `lea` would not.
 */
private fun optimizeAddressArithmetic(lines: List<String>, filtered: List<IndexedValue<String>>): List<Modification> {

    val mods = mutableListOf<Modification>()

    for (i in 0 until filtered.size - 1) {
        val first = filtered[i].value
        val second = filtered[i + 1].value
        if (hasLabel(second))
            continue
        val moveToken = first.instructionPart().substringBefore(' ').substringBefore('\t').lowercase()
        if (moveToken != "movea.l" && moveToken != "move.l")
            continue
        val moveOps = first.instructionOperands()?.let(::splitOperands) ?: continue
        if (moveOps.size != 2)
            continue
        val dst = moveOps[1].trim().lowercase()
        if (!dst.isAddressReg())
            continue
        val arithToken = second.instructionPart().substringBefore(' ').substringBefore('\t').lowercase()
        val arith = addressArithOpPattern.matchEntire(arithToken) ?: continue
        val arithOps = second.instructionOperands()?.let(::splitOperands) ?: continue
        if (arithOps.size != 2 || arithOps[1].trim().lowercase() != dst)
            continue
        val imm = parseImmediate(arithOps[0]) ?: continue
        val delta = if (arith.groupValues[1].startsWith("add")) imm else -imm
        val base = parseLeaBase(moveOps[0]) ?: continue
        // `move.l` sets N/Z; only fold when no later reader can observe them.
        if (moveToken == "move.l") {
            var flagSafe = false
            scan@ for (j in i + 2 until filtered.size) {
                val text = filtered[j].value
                if (hasLabel(text))
                    break@scan
                when (text.zeroExtendFlagDecision()) {
                    FlagDecision.Overwritten -> {
                        flagSafe = true
                        break@scan
                    }
                    FlagDecision.Unsafe -> break@scan
                    FlagDecision.Continue -> {}
                }
            }
            if (!flagSafe)
                continue
        }
        val folded = when (base) {
            is LeaBase.Register -> {
                val total = delta
                if (total !in -32768..32767)
                    continue
                "($total,${base.reg})"
            }
            is LeaBase.Absolute -> {
                val total = base.value + delta
                if (total !in 0..0xffffffffL)
                    continue
                "$" + total.toString(16)
            }
            is LeaBase.Symbol -> {
                val total = base.off + delta
                base.name + when {
                    total > 0 -> "+$total"
                    total < 0 -> "$total"
                    else -> ""
                }
            }
        }
        val originalLine = lines[filtered[i].index]
        val originalIndent = originalLine.takeWhile { it.isWhitespace() }
        val label = keepLabel(filtered[i].value)
        val labelPrefix = if (label.isNotEmpty()) "$label  " else ""
        mods.add(Modification(filtered[i].index, false, "$originalIndent$labelPrefix" + "lea  $folded,$dst"))
        mods.add(Modification(filtered[i + 1].index, true, null))
    }

    return mods
}

/**
 * A5 .w form: rewrite `move.w #N,dK` to `moveq #N,dK` when N fits in -128..127
 * (or $FF80..$FFFF unsigned), provided no subsequent longword read of dK occurs
 * before a full write, a label, or a control transfer in the same basic block.
 */
private fun optimizeMoveqWordForm(lines: MutableList<String>, filtered: List<IndexedValue<String>>): List<Modification> {
    // all control transfers incl. conditional branches end the scan block here

    val mods = mutableListOf<Modification>()

    for (i in filtered.indices) {
        val line = filtered[i].value
        // Match move.w #N,dK (strip any label first, so "label: move.w ..." is also handled)
        val instr = line.instructionPart().lowercase()
        if (!instr.startsWith("move.w")) continue
        val operands = line.instructionPart().instructionOperands() ?: continue
        val parts = operands.split(',', limit = 2)
        if (parts.size != 2) continue
        val src = parts[0].trim()
        val dst = parts[1].trim().lowercase()
        if (!src.startsWith("#")) continue
        if (!dst.isDataReg()) continue

        // Parse immediate
        val immStr = src.substring(1).trim()
        val value = try {
            when {
                immStr.startsWith("$") -> immStr.substring(1).toInt(16)
                immStr.startsWith("0x", ignoreCase = true) -> immStr.substring(2).toInt(16)
                else -> immStr.toInt()
            }
        } catch (_: NumberFormatException) { continue }
        // Normalize unsigned .w range to signed
        val signedValue = if (value > 32767) value - 65536 else value
        if (signedValue !in -128..127) continue

        // Check safety: scan forward in same basic block
        var safe = true
        for (j in i + 1 until filtered.size) {
            val nextLine = filtered[j].value
            val nextInstr = nextLine.substringBefore(';').trim()

            // A control transfer is unsafe: on its taken path a later longword read of dK
            // before a full rewrite would observe the difference between `move.w #N`
            // (upper word unchanged) and `moveq #N` (sign-extended). A label is unsafe too:
            // the fall-through path carries the rewritten register value into the labelled
            // instruction, and a jump may land there as well.
            // Exception: for d0/d1, the integer argument registers, a call is safe. The
            // callee reads the argument at its declared width, which equals the width of
            // the setup move (a `move.w #N,d1` last-writing d1 before the call can only be
            // a word/byte argument; a long/pointer argument would have been set up with
            // move.l), and after the call d0/d1 are caller-saved so nothing else can read
            // the pre-call upper word.
            if (hasLabel(nextLine)) { safe = false; break }
            val mnemonic = nextInstr.substringBefore(' ').substringBefore('\t').lowercase()
            if (mnemonic in controlTransfers) {
                safe = mnemonic in setOf("bsr", "jsr") && (dst == "d0" || dst == "d1")
                break
            }
            if (nextLine.trimStart().startsWith(';')) { continue }

            // Does this instruction fully overwrite dK without reading it?
            // A self-move or read-modify-write still observes the old upper bits.
            if (nextLine.fullyDefinesDataRegister(dst)) { break }

            // Check for reads of dK above the changed word: a .l instruction mentions it,
            // size-less 32-bit ops like exg/swap/btst do too, and .s FPU ops read all
            // 32 bits (fmove.s d3,fp0). Only .b/.w accesses read the low part, which
            // move.w #N and moveq #N leave identical.
            val nextInstrLower = nextInstr.lowercase()
            val nextMnemonic = nextInstr.substringBefore(' ').substringBefore('\t').lowercase()
            val nextSize = nextMnemonic.substringAfter('.', "")
            if (nextInstrLower.contains(dst) &&
                (nextInstrLower.contains(".l") || nextSize !in setOf("b", "w"))) {
                safe = false
                break
            }
        }

        if (safe) {
            val originalLine = lines[filtered[i].index]
            val originalIndent = originalLine.takeWhile { it.isWhitespace() }
            val label = keepLabel(filtered[i].value)
            val labelPrefix = if (label.isNotEmpty()) "$label  " else ""
            mods.add(Modification(filtered[i].index, false, "$originalIndent$labelPrefix" + "moveq  #${signedValue},$dst"))
        }
    }

    return mods
}

/** Immediate-form counterpart of a two-operand op, or null when folding would be illegal or flag-unsound. */
private fun constFoldMnemonic(op: String, size: Char, dst: String): String? {
    val dstLower = dst.lowercase()
    if (dstLower == "sr" || dstLower == "ccr")
        return null
    if (dstLower.isAddressReg() && op != "move")
        return null
    return when (op) {
        "add" -> "addi.$size"
        "sub" -> "subi.$size"
        "and" -> "andi.$size"
        "or" -> "ori.$size"
        "eor" -> "eori.$size"
        "cmp" -> "cmpi.$size"
        "move" -> "move.$size"
        else -> null
    }
}

/**
 * Fold `move.S #N,dX` (or `moveq #N,dX`) + `op.S dX,dY` into `opi.S #N,dY`.
 * Sound: the pair's end state (dY, flags) is a pure function of (dY, N), which
 * the replacement recomputes identically; the dropped `move` only survives in
 * dX, so dX must be dead after the pair (forward scan below). `btst`-style ops
 * are excluded (they preserve incoming flags, so dropping the move would leak
 * its flag state); `addi`-family destinations exclude address registers (the
 * immediate form cannot target `An`, unlike the register form).
 */
private fun optimizeConstOperateFold(lines: List<String>, filtered: List<IndexedValue<String>>): List<Modification> {
    // all control transfers incl. conditional branches end the scan block here

    val mods = mutableListOf<Modification>()

    for (i in 0 until filtered.size - 1) {
        val first = filtered[i].value
        val second = filtered[i + 1].value
        if (hasLabel(second))
            continue
        val firstLower = first.instructionPart().trim().lowercase()
        val secondLower = second.instructionPart().trim().lowercase()
        val firstMnemonic = firstLower.substringBefore(' ').substringBefore('\t')
        val opBase = secondLower.substringBefore(' ').substringBefore('\t').substringBefore('.')
        if (opBase !in setOf("add", "sub", "and", "or", "eor", "cmp", "move"))
            continue
        val secondSize = secondLower.substringBefore(' ').substringBefore('\t').substringAfter('.', "")
        if (secondSize.length != 1 || secondSize[0] !in "bwl")
            continue
        val m1 = first.instructionOperands()?.let(::splitOperands) ?: continue
        val m2 = second.instructionOperands()?.let(::splitOperands) ?: continue
        if (m1.size != 2 || m2.size != 2)
            continue
        val imm = m1[0].trim()
        val reg = m1[1].trim()
        if (!imm.startsWith("#") || !reg.isDataReg())
            continue
        if (firstMnemonic.startsWith("moveq")) {
            // full-long write: any second size reads the same low part.
        } else if (firstMnemonic == "move.$secondSize") {
            // same-size partial write: low part matches.
        } else {
            continue
        }
        if (!sameOperand(m2[0].trim(), reg))
            continue
        val dst = m2[1].trim()
        if (dst.startsWith("#"))
            continue
        val foldedMnemonic = constFoldMnemonic(opBase, secondSize[0], dst) ?: continue
        // dX must be dead after the pair: scan forward; safe only when the first
        // subsequent mention is an overwrite covering the written bytes. Labels and
        // control transfers end the scan as unsafe (another path may read dX).
        val writtenLong = firstMnemonic.startsWith("moveq") || firstMnemonic == "move.l"
        var dead = false
        scan@ for (j in i + 2 until filtered.size) {
            val text = filtered[j].value
            if (hasLabel(text))
                break@scan
            val low = text.instructionPart().trim().lowercase()
            val mn = low.substringBefore(' ').substringBefore('\t')
            if (mn in controlTransfers)
                break@scan
            if (!Regex("""\b${Regex.escape(reg.lowercase())}\b""").containsMatchIn(low))
                continue
            val ops = text.instructionOperands()?.let(::splitOperands) ?: break@scan
            val srcMentionsReg = ops.size == 2 && ops[0].regTokensMention(reg.lowercase())
            val kill = when {
                mn.startsWith("moveq") && ops.size == 2 && !srcMentionsReg && sameOperand(ops[1].trim(), reg) -> true
                (mn == "move.l" || (!writtenLong && mn == "move.$secondSize")) && ops.size == 2 &&
                        !srcMentionsReg && sameOperand(ops[1].trim(), reg) -> true
                // a clr only kills what the dropped move wrote: for a full-long write
                // (moveq/move.l) only clr.l covers every byte, so a clr.w/clr.b leaves the
                // upper bytes differing between the folded and unfolded versions.
                mn == "clr.$secondSize" && ops.size == 1 && sameOperand(ops[0].trim(), reg) &&
                        (!writtenLong || secondSize == "l") -> true
                else -> false
            }
            if (kill) {
                dead = true
                break@scan
            }
            break@scan
        }
        if (!dead)
            continue
        val originalLine = lines[filtered[i + 1].index]
        val originalIndent = originalLine.takeWhile { it.isWhitespace() }
        mods.add(Modification(filtered[i].index, true, null))
        mods.add(Modification(filtered[i + 1].index, false, "$originalIndent$foldedMnemonic  $imm,$dst"))
    }

    return mods
}

/** A move operand with no read/write side effects: plain register, safe memory, or immediate. */
private fun String.isSwizzleSafeOperand(): Boolean {
    val t = trim()
    if (t.isEmpty()) return false
    val l = t.lowercase()
    if (l in setOf("ccr", "sr", "usp", "sp", "pc")) return false
    if (l.matches(Regex("^(d[0-7]|a[0-7]|fp[0-9]+)$"))) return true
    return t.isSafeMemoryOperand()
}

/** Same operand: exact match, or case-insensitive for registers (symbols stay case-sensitive). */
private fun sameOperand(a: String, b: String): Boolean {
    if (a == b) return true
    val al = a.lowercase()
    return al == b.lowercase() && al.matches(Regex("^(d[0-7]|a[0-7]|fp[0-9]+)$"))
}

private fun optimizeRedundantMovePair(linesBy: List<List<TrimmedLine>>): List<Modification> {
    //  Drops the second of two consecutive moves when it provably does nothing:
    //  - duplicate `move.S X,Y` twice: same value, identical flags.
    //  - mirrored `move.S X,Y` / `move.S Y,X` (both plain `move.`, or both
    //    `movea.`, same size): after the first both hold the same value, so the
    //    second writes back what is already there with identical flags.
    //    Generalizes swap-back beyond data registers: real output contains
    //    `move.l d0,a2` / `move.l a2,d0` with no use of a2 between.
    //  Both operands must be side-effect-free (rules out `(aN)+`/`-(aN)` whose
    //  read/write advances a pointer, and `$hex` MMIO), and `#` immediates are
    //  never valid destinations. Mixed move./movea. mirrors are excluded: movea
    //  sets no flags, so the second line's flag state would differ. Flag-setting
    //  self-moves (`move.S X,X`) are excluded too: value no-op but flag-setter,
    //  needs a liveness proof this pass does not attempt.
    val mods = mutableListOf<Modification>()
    for (lines in linesBy) {
        // Mnemonic checks on a lowered copy; operands keep their original case
        // (symbols are case-sensitive, unlike registers).
        val firstLower = lines[0].instruction.lowercase()
        val secondLower = lines[1].instruction.lowercase()
        if (hasLabel(lines[1].trimmed)) continue
        val bothMove = firstLower.isMove() && secondLower.isMove()
        val bothMovea = firstLower.startsWith("movea.") && secondLower.startsWith("movea.")
        if (!bothMove && !bothMovea) continue
        if (firstLower.moveSize() != secondLower.moveSize()) continue
        val m1 = lines[0].instruction.instructionOperands()?.let(::splitOperands) ?: continue
        val m2 = lines[1].instruction.instructionOperands()?.let(::splitOperands) ?: continue
        if (m1.size != 2 || m2.size != 2) continue
        val src1 = m1[0].trim()
        val dst1 = m1[1].trim()
        val src2 = m2[0].trim()
        val dst2 = m2[1].trim()
        if (dst1.startsWith("#") || dst2.startsWith("#")) continue
        if (!src1.isSwizzleSafeOperand() || !dst1.isSwizzleSafeOperand()) continue
        if (!src2.isSwizzleSafeOperand() || !dst2.isSwizzleSafeOperand()) continue
        if (sameOperand(src1, dst1)) continue
        val dup = sameOperand(src1, src2) && sameOperand(dst1, dst2)
        val mirror = sameOperand(src1, dst2) && sameOperand(dst1, src2)
        if (!dup && !mirror) continue
        mods.add(Modification(lines[1].index, true, null))
    }
    return mods
}

/** True no-ops: `movea.S aN,aN` and `exg r,r` (flag-free), or a data `move.S dN,dN` whose flags are dead. */
private fun optimizeMoveSelfNoOps(filt: List<IndexedValue<String>>): List<Modification> {
    val mods = mutableListOf<Modification>()
    for ([pos, entry] in filt.withIndex()) {
        val index = entry.index
        val instr = entry.value.instructionPart().trim().lowercase()
        if (instr.startsWith("movea.")) {
            val ops = instr.instructionOperands()?.let(::splitOperands) ?: continue
            if (ops.size != 2) continue
            val src = ops[0].trim()
            val dst = ops[1].trim()
            if (src.matches(Regex("^a[0-7]$")) && src == dst)
                mods.add(Modification(index, true, null))
        } else if (instr.startsWith("exg")) {
            val ops = instr.instructionOperands()?.let(::splitOperands) ?: continue
            if (ops.size != 2) continue
            if (sameOperand(ops[0].trim(), ops[1].trim()))
                mods.add(Modification(index, true, null))
        } else if (instr.startsWith("move.")) {
            val ops = instr.instructionOperands()?.let(::splitOperands) ?: continue
            if (ops.size != 2) continue
            val src = ops[0].trim()
            val dst = ops[1].trim()
            if (!src.isDataReg() || !dst.isDataReg()) continue
            if (!sameOperand(src, dst)) continue
            if (!flagsDeadForSelfMoveAfter(filt, pos + 1)) continue
            mods.add(Modification(index, true, null))
        }
    }
    return mods
}

private fun optimizeSwapBack(linesBy: List<List<TrimmedLine>>): List<Modification> {
    //  move.S  dA,dB  /  move.S  dB,dA  ->  drop the second move (swap-back, register-only, always safe;
    //  both moves set identical flags since they move the same value at the same size)
    val mods = mutableListOf<Modification>()
    for (lines in linesBy) {
        val first = lines[0].instruction
        val second = lines[1].instruction
        if (hasLabel(lines[1].trimmed)) continue
        if (!first.isMove() || !second.isMove()) continue
        val m1 = first.moveOperands() ?: continue
        val m2 = second.moveOperands() ?: continue
        val [src1, dst1] = m1
        val [src2, dst2] = m2
        if (!src1.isDataReg() || !dst1.isDataReg()) continue
        if (src1.lowercase() == dst1.lowercase()) continue
        if (src2.lowercase() == dst1.lowercase() && dst2.lowercase() == src1.lowercase() && first.moveSize() == second.moveSize())
            mods.add(Modification(lines[1].index, true, null))
    }
    return mods
}

/** `(off,a5)` frame slot: RAM by construction, so the access has no read/write
 *  side effects and hits the same slot while a5 is untouched (consecutive lines). */
private fun String.isFrameSlotOperand(): Boolean = parseFrameSlot(this) != null

private fun optimizeStoreReloadToRegCopy(linesBy: List<List<TrimmedLine>>): List<Modification> {
    //  move.S  dN,M  /  move.S  M,dK  (K != N, same mem)  ->  keep store, replace reload with move.S dN,dK
    val mods = mutableListOf<Modification>()
    for (lines in linesBy) {
        val first = lines[0].instruction
        val second = lines[1].instruction
        if (hasLabel(lines[1].trimmed)) continue
        if (!first.isMove() || !second.isMove()) continue
        // paren-aware split: frame-slot operands embed a comma (`(-8,a5),d1`).
        val m1 = first.instructionOperands()?.let(::splitOperands) ?: continue
        val m2 = second.instructionOperands()?.let(::splitOperands) ?: continue
        if (m1.size != 2 || m2.size != 2) continue
        val [src1, dst1] = m1[0].trim() to m1[1].trim()
        val [src2, dst2] = m2[0].trim() to m2[1].trim()
        if (!src1.isDataReg()) continue
        if (dst1.isDataReg()) continue
        if (!dst2.isDataReg()) continue
        if (src2.lowercase() != dst1.lowercase()) continue
        if (dst2.lowercase() == src1.lowercase()) continue
        if (first.moveSize() != second.moveSize()) continue
        // memory safety: plain memory operands or (off,a5) frame slots; anything
        // else parenthesised (e.g. an (aX)+ increment) stays excluded since its
        // address or side effects would differ between read and no-read.
        if (!dst1.isSafeMemoryOperand() && !dst1.isFrameSlotOperand()) continue
        val sz = first.moveSize()
        val indent = lines[1].value.takeWhile { it.isWhitespace() }
        val label = keepLabel(lines[1].trimmed)
        val labelPrefix = if (label.isNotEmpty()) "$label  " else ""
        mods.add(Modification(lines[1].index, false, "$indent$labelPrefix" + "move.$sz  ${src1},${dst2}"))
    }
    return mods
}

private enum class FlagDecision { Overwritten, Continue, Unsafe }

/**
 * How much of a data register the dropped write changed. The return-value and call-argument
 * scans may only treat the register as unread at an `rts` (the caller may read it back as a
 * return value of any width) or cross a call (it may be read as a call argument) once every
 * changed byte has been overwritten by a later write. M68k partial writes always cover the
 * low part of the register.
 */
private enum class RegCoverage {
    NONE, BYTE, WORD, FULL;

    fun covers(required: RegCoverage): Boolean = ordinal >= required.ordinal

    companion object {
        /** Coverage of a `move.b/w/l`-style write of the given size. */
        fun ofSize(size: Char): RegCoverage = when (size) {
            'b' -> BYTE
            'w' -> WORD
            else -> FULL
        }
    }
}/**
 * How the A6 rewrite interacts with one instruction on the fall-through path: Continue keeps
 * scanning, Overwritten means N has been replaced so the rewrite becomes safe, Unsafe makes the
 * rewrite unsafe (an N-sensitive reader, or any control transfer whose taken path may still
 * observe our flags, or any unclassified instruction).
 */
private fun String.zeroExtendFlagDecision(): FlagDecision {
    val instr = substringBefore(';').trim().instructionPart().trim()
    if (instr.isEmpty()) return FlagDecision.Continue
    val tokens = instr.split(Regex("\\s+"), limit = 2)
    val base = tokens[0].substringBefore('.').lowercase()
    val operands = if (tokens.size > 1) tokens[1] else ""

    return when {
        base == "move" -> {
            val pair = operands.split(',', limit = 2)
            if (pair.size != 2) return FlagDecision.Unsafe
            val src = pair[0].trim().lowercase()
            val dst = pair[1].trim().lowercase()
            when {
                dst == "sr" || dst == "ccr" -> FlagDecision.Overwritten
                src == "sr" || src == "ccr" -> FlagDecision.Unsafe
                dst.matches(Regex("a[0-7]")) -> FlagDecision.Continue
                else -> FlagDecision.Overwritten
            }
        }
        // ADDA/SUBA forms leave CCR untouched: treat like other flag-preserving ops.
        base in setOf("add", "sub", "addq", "subq") -> {
            val ops = splitOperands(operands)
            if (ops.size == 2 && ops[1].trim().lowercase().isAddressReg()) FlagDecision.Continue
            else if (base in nFlagOverwriters) FlagDecision.Overwritten
            else FlagDecision.Unsafe
        }
        base in shiftFlagOps -> if (overwritesAllFlags()) FlagDecision.Overwritten else FlagDecision.Unsafe
        base in nFlagOverwriters -> FlagDecision.Overwritten
        isFlagReadingScc() || movesFromStatusRegister(this) -> FlagDecision.Unsafe
        base in nFlagOpaque -> FlagDecision.Continue
        else -> FlagDecision.Unsafe
    }
}

/**
 * True when the instruction defines N, Z, V and C from its own result without reading them.
 * `move` is checked separately because writing an address register does not touch the flags.
 * `add`/`sub`/`addq`/`subq` are checked separately because their ADDA/SUBA forms
 * (address-register destination) leave the CCR untouched, while their data-register forms
 * overwrite all flags.
 */
private fun String.overwritesAllFlags(): Boolean {
    val instr = substringBefore(';').trim().instructionPart().trim()
    if (instr.isEmpty()) return false
    val base = instr.mnemonic()
    if (base == "move") {
        val ops = instr.operandsList() ?: return false
        if (ops.size != 2) return false
        if (ops[0].trim().lowercase() in setOf("sr", "ccr")) return false
        return !ops[1].lowercase().isAddressReg()
    }
    if (base in setOf("add", "sub", "addq", "subq")) {
        val ops = instr.operandsList() ?: return false
        if (ops.size == 2 && ops[1].trim().lowercase().isAddressReg()) return false
        return true
    }
    if (base in shiftFlagOps) {
        val ops = instr.operandsList() ?: return false
        if (ops.size == 1) return true
        if (ops.size != 2) return false
        val count = ops[0].trim()
        if (!count.startsWith("#")) return false
        val value = parseImmediate(count) ?: return false
        return value in 1..8
    }
    return base in allFlagOverwriters
}

/**
 * True for Scc-style flag readers (sne, seq, smi, ...). `st`/`sf` do not read flags.
 */
private fun String.isFlagReadingScc(): Boolean {
    val base = mnemonic()
    if (!base.startsWith("s") || base.length < 2) return false
    if (base in setOf("st", "sf")) return false
    return base in setOf(
        "scc", "scs", "seq", "sne", "svc", "svs", "shi", "sls", "shs", "slo",
        "spl", "smi", "sge", "slt", "sgt", "sle"
    )
}

/**
 * Instructions that preserve the full CCR and do not read it: safe to skip when
 * proving that removed flag writes are dead. Excludes Scc (reads flags) and
 * bit ops (partially define flags).
 */
private fun String.isFlagPreservingOpaque(): Boolean {
    val base = mnemonic()
    if (base in setOf("lea", "movea", "adda", "suba", "exg", "link", "unlk", "nop", "movem")) return true
    if (base.startsWith("f")) return base in setOf(
        "fmove", "fadd", "fsub", "fmul", "fdiv", "ftst", "fcmp",
        "fsqrt", "fabs", "fneg", "fintrz", "fgetexp", "fgetman"
    )
    if (base == "move") {
        val ops = operandsList() ?: return false
        if (ops.size != 2) return false
        return ops[1].trim().lowercase().isAddressReg()
    }
    if (base == "pea") return true
    return false
}

/** `move.w/l sr,dN` / `move.w ccr,dN`: reads the incoming status register. */
private fun movesFromStatusRegister(line: String): Boolean {
    if (line.mnemonic() != "move") return false
    val ops = line.operandsList() ?: return false
    if (ops.size != 2) return false
    return ops[0].trim().lowercase() in setOf("sr", "ccr")
}

private fun flagsDeadAfter(filt: List<IndexedValue<String>>, pos: Int): Boolean =
    flagsDeadAfter(filt, pos, callsClobberFlags = true)

/** Stricter variant for a removable flag-setting move: a call may read the
 *  incoming flags and rts may return them, so neither makes them dead. */
private fun flagsDeadForSelfMoveAfter(filt: List<IndexedValue<String>>, pos: Int): Boolean =
    flagsDeadAfter(filt, pos, callsClobberFlags = false)

/**
 * True when every fall-through path from filtered position [pos] overwrites N/Z/V/C
 * before any flag reader. Returns and calls are barriers unless the caller states
 * calls clobber flags. Labels and unknown transfers are not dead.
 */
private fun flagsDeadAfter(filt: List<IndexedValue<String>>, pos: Int, callsClobberFlags: Boolean): Boolean {
    var cur = pos
    var steps = 0
    while (cur < filt.size && steps < 32) {
        val line = filt[cur].value
        if (hasLabel(line)) return false
        val base = line.mnemonic()
        if (base in conditionBranches || base in dbccBranches) return false
        if (line.isFlagReadingScc()) return false
        if (base in setOf("rts", "rtr", "rte")) return false
        if (base in setOf("bsr", "jsr")) return callsClobberFlags
        if (base == "bra" || base == "jmp" || base == "trap" || base == "trapv" || base == "chk" || base == "illegal") return false
        if (line.overwritesAllFlags()) return true
        if (line.isFlagPreservingOpaque()) { cur++; steps++; continue }
        return false
    }
    return false
}


/**
 * Rewrite `cmp.<size> #0,dN` and `cmpi.<size> #0,dN` to `tst.<size> dN`.
 * For a comparison against zero the flags are identical (N/Z reflect the
 * register, V and C are cleared), and `tst` is smaller than `cmpi`.
 */
private fun optimizeCmpZeroToTst(lines: List<String>, filtered: List<IndexedValue<String>>): List<Modification> {
    val mods = mutableListOf<Modification>()

    for (entry in filtered) {
        val line = entry.value
        val token = line.instructionPart().substringBefore(' ').substringBefore('\t').lowercase()
        val base = token.substringBefore('.')
        if (base !in setOf("cmp", "cmpi"))
            continue
        val size = token.substringAfter('.', "")
        if (size !in setOf("b", "w", "l"))
            continue
        val ops = line.instructionOperands() ?: continue
        val parts = splitOperands(ops)
        if (parts.size != 2)
            continue
        if (!isImmediateZero(parts[0].trim()))
            continue
        val dst = parts[1].trim().lowercase()
        if (!dst.isDataReg())
            continue
        val originalLine = lines[entry.index]
        val indent = originalLine.takeWhile { it.isWhitespace() }
        val label = keepLabel(originalLine)
        val labelPrefix = if (label.isNotEmpty()) "$label  " else ""
        mods.add(Modification(entry.index, false, "${indent}${labelPrefix}tst.$size  $dst"))
    }
    return mods
}

private fun isImmediateZero(s: String): Boolean {
    val value = s.trim().lowercase()
    if (!value.startsWith('#'))
        return false
    val num = value.substring(1).trim()
    return num == "0" || num == "$0" || num == "0x0" || num == "00"
}

/** Matches a parenthesised group, for stripping addressing modes. */
private val parenthesised = Regex("""\([^)]*\)""")

/** A single edit to apply: either remove a line (keeping its label if present) or replace it. */
private class Modification(val lineIndex: Int, val remove: Boolean, val replacement: String?)

/** Pre-trimmed assembly line that also knows its original text and source line index. */
private class TrimmedLine(val value: String, val trimmed: String, val index: Int) {
    val instruction: String = trimmed.instructionPart()
}

private fun isEquateLine(line: String): Boolean {
    val code = line.substringBefore(';')
    val eq = code.indexOf('=')
    if (eq <= 0 || ':' in code) return false
    val name = code.substring(0, eq).trimEnd()
    if (name.isEmpty()) return false
    return name.none { it.isWhitespace() } && (name[0].isLetter() || name[0] == '_' || name[0] == '.')
}

private fun filteredLines(pretrimmed: List<String>): List<IndexedValue<String>> {
    val result = ArrayList<IndexedValue<String>>(pretrimmed.size)
    for ([index, line] in pretrimmed.withIndex()) {
        if (line.isBlank()) continue
        if (line.startsWith(';')) continue
        if (isEquateLine(line)) continue
        result.add(IndexedValue(index, line))
    }
    return result
}

/**
 * The instruction windows of the given size, one list per window.
 *
 * Materialized once per caller: the same sequence is consumed by every pass in a round, so a lazy
 * sequence would re-parse every line once per pass.
 */
private fun getLinesBy(filt: List<IndexedValue<String>>, originalLines: List<String>, windowSize: Int): List<List<TrimmedLine>> =
    filt.map { TrimmedLine(originalLines[it.index], it.value, it.index) }
        .windowed(windowSize, partialWindows = false)

private fun applyModifications(modifications: List<Modification>, lines: MutableList<String>, pretrimmed: MutableList<String>) {
    for (modification in modifications.sortedBy { it.lineIndex }.reversed()) {
        val idx = modification.lineIndex
        if (modification.remove) {
            val pretrim = pretrimmed.getOrNull(idx)
            // Keep the line if it carries a label (other code may jump to it), else drop it entirely.
            if (pretrim.isNullOrBlank() || pretrim.startsWith(';')) {
                lines.removeAt(idx)
            } else if (hasLabel(pretrim)) {
                val label = keepLabel(pretrim)
                if (label.isNotEmpty())
                    lines[idx] = label
                else
                    lines.removeAt(idx)
            } else {
                lines.removeAt(idx)
            }
            pretrimmed.removeAt(idx)
        } else {
            lines[idx] = modification.replacement!!
            pretrimmed[idx] = modification.replacement.trimStart()
        }
    }
}

// === helpers ===

/** Strips a leading label (e.g. "mylabel:  move.l ..." -> "move.l ..."); inline comments never participate. */
internal fun String.instructionPart(): String {
    val idx = substringBefore(';').indexOf(':')
    return if (idx >= 0) substring(idx + 1).trimStart() else this
}

internal fun hasLabel(line: String): Boolean =
    line.substringBefore(';').trimStart().let { it.length > 1 && ':' in it }

/** Returns just the "label:" part of a line, or "" if there is no label. */
internal fun keepLabel(line: String): String {
    val idx = line.substringBefore(';').indexOf(':')
    return if (idx >= 0) line.substring(0, idx + 1) else ""
}

/** Operand part of an instruction line (separated by spaces or tabs, comments stripped), or null. */
internal fun String.instructionOperands(): String? {
    val trimmed = this.trimStart()
    val cut = trimmed.indexOfFirst { it.isWhitespace() }
    if (cut < 0) return null
    val ops = trimmed.substring(cut + 1).trim().substringBefore(';').trim()
    return ops.ifEmpty { null }
}

// Deliberately only recognizes move.b/w/l, not movea or movem: movea always writes to an address
// register and movem uses register-list operands, both rejected by isSafeMemoryOperand, so they
// never participate in the patterns we optimize.
private fun String.isMove(): Boolean =
    startsWith("move.b") || startsWith("move.w") || startsWith("move.l")

/** Size suffix of a move instruction: 'b', 'w' or 'l'. */
private fun String.moveSize(): Char = substringAfter('.').firstOrNull() ?: ' '

/** A data register d0-d7 (registers are case-insensitive, unlike symbols). */
private fun String.isDataReg(): Boolean =
    length == 2 && (this[0] == 'd' || this[0] == 'D') && this[1] in '0'..'7'

/** An address register a0-a7 (registers are case-insensitive, unlike symbols). */
private fun String.isAddressReg(): Boolean =
    length == 2 && (this[0] == 'a' || this[0] == 'A') && this[1] in '0'..'7'

/** Split an operand pair on commas at parenthesis depth 0 (m68k addressing modes embed commas, e.g. `(-8,a5),a2`). */
private fun splitOperands(operands: String): List<String> {
    val parts = mutableListOf<String>()
    var depth = 0
    var start = 0
    for (i in operands.indices) {
        when (operands[i]) {
            '(', '[' -> depth++
            ')', ']' -> if (depth > 0) depth--
            ',' -> if (depth == 0) {
                parts.add(operands.substring(start, i))
                start = i + 1
            }
        }
    }
    parts.add(operands.substring(start))
    return parts
}

/** Splits a move instruction "move.S  src, dst" into (src, dst), or null if it isn't a move. */
private fun String.moveOperands(): Pair<String, String>? {
    val ops = instructionOperands() ?: return null
    val parts = ops.split(',', limit = 2)
    if (parts.size != 2) return null
    return parts[0].trim() to parts[1].trim()
}

private fun String.isRegister(): Boolean =
    this.matches(Regex("^(d[0-7]|a[0-7]|fp[0-9]+|sp|pc)$"))

/**
 * A plain memory operand that can be safely read twice and assumed to hit the same location
 * (e.g. "p8_regfile+268", "sys.DOSBase", "symbol"); excludes registers, indirect or indexed
 * addressing, and absolute hardware addresses such as "$dff180" whose read may have side effects.
 */
private fun String.isSafeMemoryOperand(): Boolean {
    if (isEmpty()) return false
    if (isRegister()) return false
    if ('(' in this || ')' in this) return false
    // Reject absolute addresses: named symbols are safe, but raw numeric/hex addresses may be
    // hardware registers with read side effects (e.g., Amiga custom-chip registers).
    if (startsWith("$")) return false
    if (all { it.isDigit() }) return false
    return true
}

// === peephole passes ===

private fun optimizeJmpToNextLabel(linesBy: List<List<TrimmedLine>>): List<Modification> {
    //  bra  LABEL / LABEL:  ->  remove the branch; keep any label on the branch line (also the jmp form)
    val mods = mutableListOf<Modification>()
    for (lines in linesBy) {
        val firstInstr = lines[0].instruction
        val secondLine = lines[1].trimmed
        val branchMnemonic = when {
            firstInstr.startsWith("bra ") -> "bra"
            firstInstr.startsWith("jmp ") -> "jmp"
            else -> null
        } ?: continue
        val target = firstInstr.substringAfter("$branchMnemonic ").trim()
        // Skip indirect jumps like jmp ([p8_regfile+12]) or jmp (a0)
        if (target.startsWith("("))
            continue
        if (hasLabel(secondLine)) {
            val label = keepLabel(secondLine).removeSuffix(":")
            if (target == label) {
                if (hasLabel(lines[0].trimmed)) {
                    // The branch line also carries a label - keep the label, drop the branch
                    mods.add(Modification(lines[0].index, false, keepLabel(lines[0].trimmed)))
                } else {
                    mods.add(Modification(lines[0].index, true, null))
                }
            }
        }
    }
    return mods
}

private fun optimizeConditionalOverJump(linesBy: List<List<TrimmedLine>>): List<Modification> {
    //  bCOND  THEN
    //  bra    JOIN
    // THEN:
    //      ...                 ->  bINVERTED_COND  JOIN
    //  JOIN:                       THEN:
    //                              ...
    //
    // The conditional branch and unconditional jump are adjacent, so inverting the condition
    // makes the old fallthrough target the taken path and removes the unconditional jump.
    val inverse = mapOf(
        "bcc" to "bcs", "bcs" to "bcc",
        "beq" to "bne", "bne" to "beq",
        "bmi" to "bpl", "bpl" to "bmi",
        "bvc" to "bvs", "bvs" to "bvc",
        "bhi" to "bls", "bls" to "bhi",
        "bhs" to "blo", "blo" to "bhs",
        "bgt" to "ble", "ble" to "bgt",
        "bge" to "blt", "blt" to "bge"
    )
    val mods = mutableListOf<Modification>()
    for (window in linesBy) {
        val first = window[0]
        val second = window[1]
        val third = window[2]
        if (hasLabel(second.trimmed) || !hasLabel(third.trimmed))
            continue

        val firstParts = first.instruction.substringBefore(';').trim().split(Regex("\\s+"), limit = 2)
        val secondParts = second.instruction.substringBefore(';').trim().split(Regex("\\s+"), limit = 2)
        if (firstParts.size != 2 || secondParts.size != 2)
            continue
        val inverted = inverse[firstParts[0]] ?: continue
        if (secondParts[0] !in setOf("bra", "jmp"))
            continue
        if (secondParts[1].startsWith("(") || firstParts[1].startsWith("("))
            continue

        val conditionalTarget = firstParts[1].trim()
        val targetLabel = keepLabel(third.trimmed).removeSuffix(":")
        if (conditionalTarget != targetLabel)
            continue

        val indent = first.value.takeWhile { it.isWhitespace() }
        val label = keepLabel(first.trimmed)
        val replacement = "$indent$label$inverted  ${secondParts[1]}"
        mods += Modification(first.index, false, replacement)
        mods += Modification(second.index, true, null)
    }
    return mods
}

private fun optimizeTailCall(linesBy: List<List<TrimmedLine>>): List<Modification> {
    //  bsr  LABEL / rts  ->  bra  LABEL (tail call); only direct targets, also handles the jsr form
    val mods = mutableListOf<Modification>()
    for (lines in linesBy) {
        val firstInstr = lines[0].instruction
        val secondInstr = lines[1].instruction
        // Don't optimize if the rts line has a label (it's a jump target)
        if (hasLabel(lines[1].trimmed))
            continue
        val callMnemonic = when {
            firstInstr.startsWith("bsr ") -> "bsr"
            firstInstr.startsWith("jsr ") -> "jsr"
            else -> null
        } ?: continue
        if (secondInstr == "rts") {
            val target = firstInstr.substringAfter("$callMnemonic ").trim()
            // Skip indirect/library calls like bsr (a0), jsr (a0) or jsr dos.VPrintf(a6)
            if ('(' in target)
                continue
            val indent = lines[0].value.takeWhile { it.isWhitespace() }
            if (hasLabel(lines[0].trimmed)) {
                // Keep the label, replace call with branch and remove rts
                val label = keepLabel(lines[0].trimmed)
                mods.add(Modification(lines[0].index, false, "$label\n${indent}bra  $target"))
                mods.add(Modification(lines[1].index, true, null))
            } else {
                // Replace call with branch and remove rts
                mods.add(Modification(lines[0].index, false, "${indent}bra  $target"))
                mods.add(Modification(lines[1].index, true, null))
            }
        }
    }
    return mods
}

private fun optimizeRedundantTst(linesBy: List<List<TrimmedLine>>): List<Modification> {
    //  An instruction below that sets N/Z exactly like tst (clearing V/C, preserving X),
    //  followed by  tst.S  DST on the same operand at the same size  ->  remove the tst.
    val mods = mutableListOf<Modification>()
    for (lines in linesBy) {
        val first = lines[0].instruction
        val second = lines[1].instruction
        // Don't remove tst if it's a jump target
        if (hasLabel(lines[1].trimmed))
            continue
        if (!second.startsWith("tst."))
            continue
        val dst0 = first.flagSettingDest() ?: continue
        if (first.instrSize() != second.instrSize())
            continue
        val tstRaw = second.substringAfter('.').substringAfter(' ').trim()
        val tstOperand = if (';' in tstRaw) tstRaw.substringBefore(';').trim() else tstRaw
        val same = dst0 == tstOperand || (dst0.isDataReg() && dst0.equals(tstOperand, ignoreCase = true))
        if (same && (dst0.isSafeMemoryOperand() || dst0.isDataReg())) {
            mods.add(Modification(lines[1].index, true, null))
        }
    }
    return mods
}

/**
 * If this instruction sets N/Z exactly like a tst would (result in N/Z, V and C
 * cleared, X preserved) and writes to a single destination, return that destination.
 * Covers move, moveq, and, or, eor (all forms), clr, not, ext, extb, swap and tst
 * itself. Deliberately NOT covered: add/sub/cmp and friends set V/C/X from the
 * computation, so a following tst is only redundant when no V/C/X reader follows -
 * that needs liveness proof this pass does not attempt (and no such case occurs in
 * real output); movea/lea/adda set no flags at all.
 */
private fun String.flagSettingDest(): String? {
    val stripped = if (';' in this) substring(0, indexOf(';')).trim() else this
    val cut = stripped.indexOfFirst { it.isWhitespace() }
    if (cut < 0)
        return null
    val base = stripped.substring(0, cut).lowercase().substringBefore('.')
    val operands = stripped.substring(cut).trim()
    return when (base) {
        "move", "moveq", "and", "or", "eor", "andi", "ori", "eori" -> {
            val parts = splitOperands(operands)
            if (parts.size != 2)
                return null
            val dst = parts[1].trim()
            if (dst.lowercase() in setOf("ccr", "sr"))
                return null
            if (base == "moveq" && !dst.isDataReg())
                return null
            dst
        }
        "clr", "not", "ext", "extb", "swap", "tst" -> {
            val parts = splitOperands(operands)
            if (parts.size != 1)
                return null
            parts[0].trim()
        }
        else -> null
    }
}

/** Size letter of an instruction, mapping the sizeless flag-setting mnemonics to their width. */
private fun String.instrSize(): Char {
    val token = substringBefore(' ').substringBefore('\t').lowercase()
    val dot = token.indexOf('.')
    if (dot >= 0)
        return token.substring(dot + 1).firstOrNull() ?: ' '
    return when (token) {
        "swap", "moveq" -> 'l'
        else -> ' '
    }
}

/**
 * Rewrite `lsl.<size> #1,dN` to `add.<size> dN,dN` for data registers.
 * For a one-bit shift, N/Z/C/X are identical; V may differ (LSL clears V,
 * ADD sets it on overflow), but compiler-generated code never reads V after
 * a shift. Cheaper and smaller on 68000. Only immediate #1.
 */
private fun optimizeLslOneToDouble(lines: List<String>, filtered: List<IndexedValue<String>>): List<Modification> {

    val mods = mutableListOf<Modification>()

    for (entry in filtered) {
        val instrToken = entry.value.instructionPart().substringBefore(' ').substringBefore('\t').lowercase()
        if (!instrToken.startsWith("lsl."))
            continue
        val size = instrToken.substringAfter("lsl.")
        if (size !in setOf("b", "w", "l"))
            continue
        val operands = entry.value.instructionOperands() ?: continue
        val parts = operands.split(',', limit = 2)
        if (parts.size != 2)
            continue
        if (parts[0].trim() != "#1")
            continue
        val dst = parts[1].trim()
        if (!dst.isDataReg())
            continue
        val originalLine = lines[entry.index]
        val originalIndent = originalLine.takeWhile { it.isWhitespace() }
        val label = keepLabel(entry.value)
        val labelPrefix = if (label.isNotEmpty()) "$label  " else ""
        mods.add(Modification(entry.index, false, "$originalIndent$labelPrefix" + "add.$size  $dst,$dst"))
    }
    return mods
}

/**
 * Remove the second of two identical consecutive `ext.w` or `ext.l`
 * instructions into the same data register (e.g. `ext.w d0 ; ext.w d0`).
 * Both instructions set identical N/Z/V/C flags and leave X untouched,
 * so the second one has no effect.
 *
 * `move.w X,dN` + `ext.l dN` and `ext.w dN` + `ext.l dN` are intentionally
 * not folded: existing tests/codegen rely on `ext.l` being emitted explicitly.
 */

/** The space-separated operand tokens of an instruction, or null. */
private fun String.operandsList(): List<String>? {
    val ops = instructionOperands() ?: return null
    return splitOperands(ops).map { it.trim() }
}

/** Any appearance of the register name as a token inside the operand text, including inside
 *  addressing modes and register lists, but not as a fragment of a symbol name (`p8v_d2`). */
private fun String.regTokensMention(reg: String): Boolean {
    val text = instructionPart().lowercase()
    var idx = text.indexOf(reg)
    while (idx >= 0) {
        val before = if (idx > 0) text[idx - 1] else ' '
        val end = idx + reg.length
        val after = if (end < text.length) text[end] else ' '
        if (!isRegisterNameChar(before) && !isRegisterNameChar(after)) return true
        idx = text.indexOf(reg, idx + 1)
    }
    return false
}

private fun isRegisterNameChar(c: Char): Boolean =
    c.isLetterOrDigit() || c == '_' || c == '$' || c == '@'

/**
 * Removes the redundant first An staging of the pointer-indexed access sequence:
 *
 *     movea.l  d0,a3        <- first staging
 *     add.l    d0,d0        <- d0 recomputed in between, a3 untouched
 *     movea.l  d0,a3        <- second staging fully overwrites a3 before it is ever read
 *
 * The first staging is dead when a3 is fully rewritten before any read; the scan stops at
 * labels and control transfers, where an outside jump could enter with register expectations
 * we cannot see.
 */
private fun optimizeRedundantStagedMove(filt: List<IndexedValue<String>>): List<Modification> {
    val mods = mutableListOf<Modification>()

    for ([pos, entry] in filt.withIndex()) {
        val stage = entry.value
        if (stage.instructionName() != "movea.l") continue
        val ops = stage.operandsList() ?: continue
        if (ops.size != 2) continue
        val src = ops[0].lowercase()
        val dst = ops[1].lowercase()
        if (!src.isDataReg() || !dst.isAddressReg()) continue

        // scan forward: the An value may only be rewritten (fully, without reading it)
        var cur = pos + 1
        var steps = 0
        var terminated = false
        while (cur < filt.size && steps < 16) {
            val line = filt[cur].value
            if (hasLabel(line) || line.isControlTransfer()) break
            val lineOps = line.operandsList()
            val overwrite = (line.instructionName() == "movea.l" || line.instructionName() == "move.l" || line.instructionName() == "lea") &&
                lineOps != null && lineOps.size == 2 &&
                lineOps[1].equals(dst, ignoreCase = true) &&
                !lineOps[0].lowercase().contains(dst)
            if (overwrite) {
                terminated = true
                break
            }
            if (line.regTokensMention(dst)) break            // any other read or partial write: abort
            cur++
            steps++
        }
        if (terminated)
            mods.add(Modification(entry.index, true, null))
    }
    return mods
}

/**
 * Pointer-arithmetic staging collapse. The lowering of (pointer + index) through a data
 * register stage goes
 *
 *     move.l  aX,dY        ; pointer stage (dY dies right after)
 *     move.l  dY,d0        ; then D0 bounce for the add
 *     add.l   d0,aN        ; final effective address
 *
 * which is three instructions where one plain `add.l aX,aN` computes the same effective
 * address with identical flags. Replaces the trio with that single add when neither staged
 * data register is read afterwards before it is redefined, and the three lines carry no labels.
 */
private fun optimizeStagedAddCollapse(lines: List<String>, filt: List<IndexedValue<String>>): List<Modification> {
    val mods = mutableListOf<Modification>()

    for (i in 0 until filt.size - 2) {
        val l1 = filt[i].value
        val l2 = filt[i + 1].value
        val l3 = filt[i + 2].value
        if (hasLabel(l1) || hasLabel(l2) || hasLabel(l3)) continue
        if (l1.instructionName() != "move.l" || l2.instructionName() != "move.l") continue
        val o1 = l1.operandsList() ?: continue
        val o2 = l2.operandsList() ?: continue
        val o3 = l3.operandsList() ?: continue
        if (o1.size != 2 || o2.size != 2 || o3.size != 2) continue
        val [src1, dst1] = o1[0].lowercase() to o1[1].lowercase()
        val [src2, dst2] = o2[0].lowercase() to o2[1].lowercase()
        if (!src1.isAddressReg() || !dst1.isDataReg()) continue
        if (src2 != dst1 || !src2.isDataReg() || !dst2.isDataReg()) continue
        if (l3.instructionName() != "add.l") continue
        if (o3[0].lowercase() != dst2 || !o3[1].isAddressReg()) continue
        val dstAddr = o3[1].lowercase()

        // the staged data registers must be dead after the add: scan until both are redefined;
        // any intervening read invalidates the rewrite. A redefinition is a full-long write
        // that does not read the register (move.l/moveq/clr.l); anything else touching the
        // register counts as a read - read-modify-writes (add/not/swap/ext, any size), partial
        // writes (move.w/clr.w leave the upper word observable) and indexed addressing all
        // read the staged value.
        var needY = true
        var needZ = true
        var cursor = i + 3
        var steps = 0
        var safe = true
        while ((needY || needZ) && cursor < filt.size && steps < 24) {
            val line = filt[cursor].value
            if (hasLabel(line) || line.isControlTransfer()) { safe = false; break }
            if (line.operandsList() != null && line.operandsList()!!.isNotEmpty()) {
                val writesY = needY && line.writesDataRegisterWithoutReading(dst1)
                val writesZ = needZ && line.writesDataRegisterWithoutReading(dst2)
                if ((needY && !writesY && line.regTokensMention(dst1)) ||
                    (needZ && !writesZ && line.regTokensMention(dst2))) {
                    safe = false
                    break
                }
                if (writesY) needY = false
                if (writesZ) needZ = false
                if (!needY && !needZ) break
            }
            cursor++
            steps++
        }
        if (!safe || needY || needZ) continue
        // the two removed moves set N/Z; the ADDA replacement sets no flags.
        if (!flagsDeadAfter(filt, i + 3)) continue

        val indent = lines[filt[i + 2].index].takeWhile { it == ' ' }.ifEmpty { "        " }
        mods.add(Modification(filt[i].index, true, null))
        mods.add(Modification(filt[i + 1].index, true, null))
        mods.add(Modification(filt[i + 2].index, false, indent + "add.l  ${src1},${dstAddr}"))
    }
    return mods
}

/**
 * True when [reg] is provably not read after filtered position [pos]: either it is fully
 * overwritten without reading its old value before any read, or every path exits first.
 * Conservative: unknown writes, operand-less instructions, or a bounded scan that runs out mean alive.
 */
private fun buildLabelMap(filt: List<IndexedValue<String>>): Map<String, Int> {
    val map = linkedMapOf<String, Int>()
    for (i in filt.indices) {
        val line = filt[i].value
        if (hasLabel(line)) {
            val labelPart = line.substringBefore(';').trimStart()
            val colon = labelPart.indexOf(':')
            if (colon >= 0) {
                val name = labelPart.substring(0, colon).trim()
                if (name.isNotEmpty() && name !in map) map[name] = i
            }
        }
    }
    return map
}

/**
 * Branch-aware variant: a conditional branch is dead for [reg] only when [reg] is dead on
 * both of its successors. Unconditional transfers end the path (bsr/jsr/jmp/trap stay
 * conservative). At `rts`/`rtr`/`rte` the caller only observes the return value, whose
 * defining writes all come after the dropped write; so a data/FP register counts as dead
 * there once the bytes the dropped write changed ([required]) have all been overwritten by
 * a later partial or full write ([covered]) - a register whose changed bytes are still
 * uncovered may itself be the return value (m68kReturnRegisters maps return values onto
 * d0, d1, ... and fp0, fp1, ...). Address registers are never return registers. Labels are
 * stripped so a branch target's instruction can be scanned. Bounded by steps and depth.
 */
private fun provenDeadAfter(
    filt: List<IndexedValue<String>>,
    pos: Int,
    reg: String,
    labelMap: Map<String, Int>,
    required: RegCoverage
): Boolean =
    provenDeadAfter(filt, pos, reg, labelMap, RegCoverage.NONE, required, 0, mutableSetOf())

private fun provenDeadAfter(
    filt: List<IndexedValue<String>>,
    pos: Int,
    reg: String,
    labelMap: Map<String, Int>,
    covered: RegCoverage,
    required: RegCoverage,
    depth: Int,
    visited: MutableSet<Int>
): Boolean {
    if (depth > 6) return false
    var cur = pos
    var steps = 0
    var coveredAnywhere = covered
    while (cur < filt.size && steps < 24) {
        if (!visited.add(cur + depth * 100000)) return false
        val line = filt[cur].value
        val instr = line.instructionPart().trim()
        if (instr.isEmpty()) { cur++; steps++; continue }
        val base = line.mnemonic()
        if (base in conditionBranches) {
            val ops = line.operandsList()
            val targetName = ops?.lastOrNull()?.trim()
            val targetIdx = if (targetName != null) labelMap[targetName] else null
            if (targetIdx == null) return false
            // fall-through successor
            if (!provenDeadAfter(filt, cur + 1, reg, labelMap, coveredAnywhere, required, depth + 1, visited)) return false
            // branch target successor
            if (!provenDeadAfter(filt, targetIdx, reg, labelMap, coveredAnywhere, required, depth + 1, visited)) return false
            return true
        }
        if (base == "bra") {
            val ops = line.operandsList()
            val targetName = ops?.lastOrNull()?.trim()
            val targetIdx = if (targetName != null) labelMap[targetName] else null
            if (targetIdx == null) return false
            cur = targetIdx
            steps++
            continue
        }
        if (base in setOf("rts", "rtr", "rte"))
            return coveredAnywhere.covers(required) || !(reg.isDataReg() || reg.startsWith("fp"))
        if (line.isControlTransfer()) return false
        if (line.fullyDefinesDataRegister(reg)) return true
        if (line.partiallyWritesDataRegisterWithoutReading(reg)) {
            coveredAnywhere = maxOf(coveredAnywhere, RegCoverage.ofSize(line.instructionName().last()))
            cur++
            steps++
            continue
        }
        if (line.regTokensMention(reg)) return false
        cur++
        steps++
    }
    return false
}

private fun String.fullyDefinesDataRegister(reg: String): Boolean {
    val ops = operandsList() ?: return false
    return when (instructionName()) {
        "move.l" -> ops.size == 2 && ops[1].lowercase() == reg && !ops[0].regTokensMention(reg)
        "moveq" -> ops.size == 2 && ops[1].lowercase() == reg
        "clr.l" -> ops.size == 1 && ops[0].lowercase() == reg
        "movem.l" -> ops.size == 2 && movemRegisterListContains(ops[1], reg)
        else -> false
    }
}

/** True when a movem register list such as `d2-d5/a2-a4` contains [reg]. */
private fun movemRegisterListContains(list: String, reg: String): Boolean {
    for (part in list.split('/')) {
        val token = part.trim().lowercase()
        if (token == reg) return true
        val dash = token.indexOf('-')
        if (dash > 0) {
            val first = token.substring(0, dash).trim()
            val last = token.substring(dash + 1).trim()
            if (first.length == 2 && last.length == 2 && first[0] == last[0] && (first[0] == 'd' || first[0] == 'a') &&
                first[1] in '0'..'7' && last[1] in '0'..'7' && reg.length == 2 && reg[0] == first[0] &&
                reg[1] in first[1]..last[1])
                return true
        }
    }
    return false
}

private fun String.writesDataRegisterWithoutReading(reg: String): Boolean {
    // Only full-long writes kill a staged long value. Partial byte/word writes
    // leave the upper bytes live, so they must not count as redefinitions.
    val ops = operandsList() ?: return false
    return when (instructionName()) {
        "move.l" ->
            ops.size == 2 && ops[1].lowercase() == reg && !ops[0].regTokensMention(reg)
        "moveq" -> ops.size == 2 && ops[1].lowercase() == reg
        "clr.l" -> ops.size == 1 && ops[0].lowercase() == reg
        else -> false
    }
}

private fun String.partiallyWritesDataRegisterWithoutReading(reg: String): Boolean {
    val ops = operandsList() ?: return false
    return when (instructionName()) {
        "move.b", "move.w" ->
            ops.size == 2 && ops[1].lowercase() == reg && !ops[0].regTokensMention(reg)
        "clr.b", "clr.w" -> ops.size == 1 && ops[0].lowercase() == reg
        else -> false
    }
}

/**
 * True when [reg] is redefined before any read on the fall-through path from filtered position
 * [pos]. Unlike [provenDeadAfter] this may cross labels, but a `bsr`/`jsr` ends the scan as
 * unread: ordinary callees preserve the register, yet asmsub/extsub contracts can declare any
 * hardware register as an argument slot (@D2, @A2, ...), so the callee may still read the
 * value the dropped write left there. At `rts`/`rtr`/`rte` the caller only observes the
 * return value, whose defining writes all come after the dropped write, so the register
 * counts as unread once the bytes the dropped write changed ([required]) have been
 * overwritten - a register whose changed bytes are still uncovered may itself be the return
 * value (m68kReturnRegisters maps them onto d0/d1/... and fp0/fp1/...), and address registers
 * are never return registers.
 * Partial byte/word writes without reading the old value are not reads themselves: they
 * upgrade the covered-byte state, since only a later read would observe them.
 */
private fun registerUnreadBeforeRedefinition(
    filt: List<IndexedValue<String>>,
    pos: Int,
    reg: String,
    required: RegCoverage
): Boolean {
    var cur = pos
    var steps = 0
    var covered = RegCoverage.NONE
    while (cur < filt.size && steps < 32) {
        val line = filt[cur].value
        val base = line.mnemonic()
        if (base == "rts" || base == "rtr" || base == "rte")
            return covered.covers(required) || !(reg.isDataReg() || reg.startsWith("fp"))
        if (base == "bsr" || base == "jsr") {
            // the callee may read the register: ordinary callees preserve it, but
            // asmsub/extsub contracts can declare any hardware register as an argument
            // slot (@D2, @A2, ...), so crossing a call is only safe once every byte the
            // dropped write changed has been overwritten.
            if (!covered.covers(required))
                return false
            cur++
            steps++
            continue
        }
        if (line.isControlTransfer()) return false
        val lops = line.operandsList()
        if (!lops.isNullOrEmpty()) {
            if (line.writesDataRegisterWithoutReading(reg)) return true
            if (line.partiallyWritesDataRegisterWithoutReading(reg)) {
                covered = maxOf(covered, RegCoverage.ofSize(line.instructionName().last()))
                cur++
                steps++
                continue
            }
            if (line.regTokensMention(reg)) return false
        }
        cur++
        steps++
    }
    return false
}

/**
 * Retargets a `bra` whose target block begins with another `bra` to the terminal
 * target, removing intermediate branch hops in branch-to-branch chains. No bytes
 * are saved (intermediate labels stay reachable by fall-through); this is a
 * runtime-only win.
 */
private fun optimizeBranchToBranchChain(lines: List<String>, filt: List<IndexedValue<String>>): List<Modification> {
    val mods = mutableListOf<Modification>()
    val labelMap = buildLabelMap(filt)

    for (pos in filt.indices) {
        val line = filt[pos].value
        if (line.mnemonic() != "bra") continue
        val ops = line.operandsList() ?: continue
        if (ops.size != 1) continue
        val original = ops[0].trim()
        var target = original
        val visited = mutableSetOf<String>()
        var changed = false
        while (target !in visited) {
            visited.add(target)
            var idx = labelMap[target] ?: break
            while (idx < filt.size && filt[idx].value.instructionPart().trim().isEmpty()) idx++
            if (idx >= filt.size) break
            val firstInstr = filt[idx].value.instructionPart().trim()
            if (firstInstr.mnemonic() != "bra") break
            val nextOps = firstInstr.operandsList() ?: break
            if (nextOps.size != 1) break
            val next = nextOps[0].trim()
            if (next == target) break
            target = next
            changed = true
        }
        if (changed && target != original) {
            val originalLine = lines[filt[pos].index]
            val indent = originalLine.takeWhile { it == ' ' }
            val label = keepLabel(line)
            val labelPrefix = if (label.isNotEmpty()) "$label  " else ""
            val comment = originalLine.substringAfter(';', "").let { if (it.isEmpty()) "" else ";$it" }
            val commentSuffix = if (comment.isEmpty()) "" else "  $comment"
            mods.add(Modification(filt[pos].index, false, "$indent$labelPrefix" + "bra  $target$commentSuffix"))
        }
    }
    return mods
}

/**
 * Collapses a move staged through a temporary data register:
 *
 *     move.<size> S,dK
 *     move.<size> dK,D   ->   move.<size> S,D
 *
 * when the intermediate register dK is dead after the second move and the
 * combined move is valid. Covers register, memory, frame-slot and symbol
 * sources/destinations, including indirect operands and raw addresses (the
 * single read/write sequence is preserved). Addressing side effects
 * (`(An)+`, `-(An)`) are allowed only when the side-effected address register
 * is not used by the other operand.
 */
private fun optimizeStagingMoveFold(lines: List<String>, filt: List<IndexedValue<String>>): List<Modification> {
    val mods = mutableListOf<Modification>()
    val labelMap = buildLabelMap(filt)
    var skipUntil = 0

    for (pos in 0 until filt.size - 1) {
        if (pos < skipUntil) continue
        val l1 = filt[pos].value
        val l2 = filt[pos + 1].value
        if (hasLabel(l2)) continue
        val m1 = moveMnemonicAndSize(l1) ?: continue
        val m2 = moveMnemonicAndSize(l2) ?: continue
        if (m1 != m2) continue
        val [_, size] = m1
        val o1 = l1.operandsList() ?: continue
        val o2 = l2.operandsList() ?: continue
        if (o1.size != 2 || o2.size != 2) continue
        val src = o1[0].trim()
        val staged = o1[1].trim()
        if (!staged.isDataReg()) continue
        val stagedLower = staged.lowercase()
        if (!sameOperand(o2[0].trim(), staged)) continue
        val dst = o2[1].trim()
        if (!src.isSafeMoveOperand() || !dst.isSafeMoveDestination()) continue
        if (src.regTokensMention(stagedLower) || dst.regTokensMention(stagedLower)) continue
        // Side-effecting addressing modes must not share an address register with the other operand.
        if (sideEffectAddressRegs(src).any { dst.regTokensMention(it) }) continue
        if (sideEffectAddressRegs(dst).any { src.regTokensMention(it) }) continue
        if (!provenDeadAfter(filt, pos + 2, stagedLower, labelMap, RegCoverage.ofSize(size))) continue

        val indent = lines[filt[pos].index].takeWhile { it == ' ' }.ifEmpty { "        " }
        val label = keepLabel(l1)
        val labelPrefix = if (label.isNotEmpty()) "$label  " else ""
        mods.add(Modification(filt[pos].index, false, "$indent$labelPrefix" + "move.$size  $src,$dst"))
        mods.add(Modification(filt[pos + 1].index, true, null))
        skipUntil = pos + 2
    }
    return mods
}

/** (mnemonic, size) for a plain `move.b/w/l`, or null. */
private fun moveMnemonicAndSize(line: String): Pair<String, Char>? {
    val token = line.instructionPart().substringBefore(' ').substringBefore('\t').lowercase()
    return when (token) {
        "move.b", "move.w", "move.l" -> "move" to token.last()
        else -> null
    }
}

/** Source operand allowed in a folded move: register, immediate, or memory operand. */
private fun String.isSafeMoveOperand(): Boolean {
    val s = trim()
    if (s.isEmpty()) return false
    if (s.startsWith("#")) return true
    if (s.isDataReg() || s.isAddressReg()) return true
    if (s.isRegister() || s.lowercase() in setOf("ccr", "sr")) return false
    return true
}

/** Destination operand allowed in a folded move: data register or memory operand (never immediate/An/special). */
private fun String.isSafeMoveDestination(): Boolean {
    val s = trim()
    if (s.isEmpty() || s.startsWith("#")) return false
    if (s.isDataReg()) return true
    if (s.isRegister() || s.lowercase() in setOf("ccr", "sr")) return false
    return true
}

/** Address registers modified by postincrement/predecrement addressing in an operand. */
private fun sideEffectAddressRegs(operand: String): Set<String> {
    val regs = mutableSetOf<String>()
    for (match in Regex("""\(\s*(a[0-7]|sp)\s*\)\+""", RegexOption.IGNORE_CASE).findAll(operand))
        regs.add(match.groupValues[1].lowercase())
    for (match in Regex("""-\s*\(\s*(a[0-7]|sp)\s*\)""", RegexOption.IGNORE_CASE).findAll(operand))
        regs.add(match.groupValues[1].lowercase())
    return regs
}

/**
 * Drops the home-register writeback after a zero-extended byte/word load when the following
 * consumer reads the value through d0 and the home register is dead, with the very next
 * instruction defining all flags itself:
 *
 *     moveq  #0,d0
 *     move.b S,d0
 *     move.w d0,dK        <- removed
 *     add.w  d0,d0        ; reads d0 directly and defines N/Z/V/C
 */
private fun optimizeDeadZeroExtendWriteback(filt: List<IndexedValue<String>>): List<Modification> {
    val mods = mutableListOf<Modification>()

    for (pos in 0 until filt.size - 3) {
        val l1 = filt[pos].value
        val l2 = filt[pos + 1].value
        val l3 = filt[pos + 2].value
        if (hasLabel(l1) || hasLabel(l2) || hasLabel(l3)) continue
        if (l1.instructionName() != "moveq") continue
        val o1 = l1.operandsList() ?: continue
        if (o1.size != 2 || o1[0] != "#0" || o1[1].lowercase() != "d0") continue
        if (l2.instructionName() != "move.b" && l2.instructionName() != "move.w") continue
        val o2 = l2.operandsList() ?: continue
        if (o2.size != 2 || o2[1].lowercase() != "d0" || o2[0].lowercase().contains("d0")) continue
        if (!l3.isMove()) continue
        val o3 = l3.operandsList() ?: continue
        if (o3.size != 2 || o3[0].lowercase() != "d0") continue
        val home = o3[1].lowercase()
        if (!home.isDataReg() || home == "d0") continue
        if (!filt[pos + 3].value.overwritesAllFlags()) continue
        if (!registerUnreadBeforeRedefinition(filt, pos + 3, home, RegCoverage.WORD)) continue
        mods.add(Modification(filt[pos + 2].index, true, null))
    }
    return mods
}

/**
 * Replaces a constant address staged into a data register and then pushed with `pea`, keeping
 * the push at its original position so the argument order is unchanged:
 *
 *     move.l #sym,dK          ; removed
 *     move.l dK,-(sp)     ->  pea sym
 *
 * The staged register must be dead after the push, and an intervening instruction must have
 * overwritten the flags the removed move set.
 */
private fun optimizePeaForStackArgs(lines: List<String>, filt: List<IndexedValue<String>>): List<Modification> {
    val mods = mutableListOf<Modification>()
    val symbolImmediate = Regex("""^#[A-Za-z_.][A-Za-z0-9_.$@]*$""")

    for (pos in 0 until filt.size - 1) {
        val l1 = filt[pos].value
        if (hasLabel(l1)) continue
        if (l1.instructionName() != "move.l") continue
        val o1 = l1.operandsList() ?: continue
        if (o1.size != 2 || !symbolImmediate.matches(o1[0].trim())) continue
        val staged = o1[1].lowercase()
        if (!staged.isDataReg()) continue

        var push = -1
        var flagsOverwritten = false
        for (k in 1..3) {
            val idx = pos + k
            if (idx >= filt.size) break
            val line = filt[idx].value
            val ops = line.instructionPart().operandsList()
            if (line.instructionName() == "move.l" && ops != null && ops.size == 2 &&
                ops[0].lowercase() == staged && ops[1].replace(" ", "") == "-(sp)") {
                push = idx
                break
            }
            if (hasLabel(line) || line.isControlTransfer()) break
            if (line.regTokensMention(staged)) break
            // a line that reads the flags (Scc, move from sr/ccr) would observe the removed
            // move's flag state, which `pea` does not re-establish: the fold is unsafe.
            if (line.isFlagReadingScc() || movesFromStatusRegister(line)) break
            if (line.overwritesAllFlags()) flagsOverwritten = true
        }
        if (push < 0 || !flagsOverwritten) continue
        if (!registerUnreadBeforeRedefinition(filt, push + 1, staged, RegCoverage.FULL)) continue
        // the push itself (move.l) sets N/Z while pea leaves CCR untouched.
        if (!flagsDeadAfter(filt, push + 1)) continue

        val original = lines[filt[push].index]
        val indent = original.takeWhile { it == ' ' }.ifEmpty { "        " }
        val label = keepLabel(original)
        val labelPrefix = if (label.isNotEmpty()) "$label  " else ""
        val comment = original.substringAfter(';', "").let { if (it.isEmpty()) "" else ";$it" }
        val commentSuffix = if (comment.isEmpty()) "" else "  $comment"
        val address = o1[0].trim().removePrefix("#")
        mods.add(Modification(filt[pos].index, true, null))
        mods.add(Modification(filt[push].index, false, "${indent}${labelPrefix}pea $address$commentSuffix"))
    }
    return mods
}

/**
 * Two-instruction form of the pointer-stage add collapse:
 *
 *     move.l  <src>,dY      ; pointer/offset staged into a data register
 *     add.l   dY,aN         ->  add.l  <src>,aN
 *
 * `add.l` takes a Dn/An source directly, so the staged copy is dead weight whenever dY
 * is dead after the add. Unlike the three-instruction form (which stages through the d0
 * scratch bounce) only one register's liveness has to be proven, so this also folds when
 * a conditional branch follows immediately - the usual case in pointer-indexed loops.
 */
private fun optimizeStagedAddPair(lines: List<String>, filt: List<IndexedValue<String>>): List<Modification> {
    val mods = mutableListOf<Modification>()
    val labelMap = buildLabelMap(filt)

    for (pos in 0 until filt.size - 1) {
        val l1 = filt[pos].value
        val l2 = filt[pos + 1].value
        if (hasLabel(l2)) continue
        val o1 = l1.operandsList() ?: continue
        val o2 = l2.operandsList() ?: continue
        if (o1.size != 2 || o2.size != 2) continue
        val src = o1[0].lowercase()
        val staged = o1[1].lowercase()
        val stagedOk = when (l1.instructionName()) {
            "move.l" -> staged.isDataReg()
            "movea.l" -> staged.isAddressReg()
            else -> false
        }
        if (!stagedOk) continue
        if (!src.isAddressReg() && !src.isDataReg()) continue
        if (src.contains(staged)) continue
        if (l2.instructionName() != "add.l") continue
        if (o2[0].lowercase() != staged || !o2[1].isAddressReg()) continue
        // self-add changes meaning: movea.l d0,a1 + add.l a1,a1 is a1=2*d0,
        // while add.l d0,a1 is a1=old_a1+d0.
        if (o2[1].lowercase() == staged) continue

        // the staged register must be dead after the add
        if (!provenDeadAfter(filt, pos + 2, staged, labelMap, RegCoverage.FULL)) continue
        // the removed move set N/Z; the ADDA replacement sets no flags.
        if (l1.instructionName() == "move.l" && !flagsDeadAfter(filt, pos + 2)) continue

        val indent = lines[filt[pos].index].takeWhile { it == ' ' }.ifEmpty { "        " }
        val label = keepLabel(l1)
        val labelPrefix = if (label.isNotEmpty()) "$label  " else ""
        mods.add(Modification(filt[pos].index, false, "$indent$labelPrefix" + "add.l  $src,${o2[1].lowercase()}"))
        mods.add(Modification(filt[pos + 1].index, true, null))
    }
    return mods
}

/**
 * Folds a value load into the compare that is its only consumer:
 *
 *     move.<size> S,dK          move.<size> S,dK
 *     cmp.<size>  dK,dM   ->    cmp.<size>  S,dM
 *
 *     move.<size> S,dK          move.<size> S,dK
 *     cmpi.<size> #N,dK   ->    cmpi.<size> #N,S
 *
 * Both final forms set exactly the flags the pair set (the load's flag write was already
 * overwritten by the compare), and dK must be dead after the compare.
 */
private fun optimizeLoadIntoCompare(lines: List<String>, filt: List<IndexedValue<String>>): List<Modification> {
    val mods = mutableListOf<Modification>()
    val labelMap = buildLabelMap(filt)

    for (pos in 0 until filt.size - 1) {
        val l1 = filt[pos].value
        val l2 = filt[pos + 1].value
        if (hasLabel(l2)) continue
        if (!l1.isMove()) continue
        val size = l1.moveSize()
        if (size !in setOf('b', 'w', 'l')) continue
        val o1 = l1.operandsList() ?: continue
        if (o1.size != 2) continue
        val src = o1[0]
        val loaded = o1[1].lowercase()
        if (!loaded.isDataReg() || src.lowercase().contains(loaded)) continue
        val cmpName = "cmp.$size"
        val cmpiName = "cmpi.$size"
        val o2 = l2.operandsList() ?: continue
        if (o2.size != 2) continue

        val replacement: String = when {
            l2.instructionName() == cmpName -> {
                // cmp.<size> dK,dM  ->  cmp.<size> S,dM   (flags = dM - S either way)
                if (o2[0].lowercase() != loaded || !o2[1].isDataReg()) null
                else "cmp.$size  $src,${o2[1]}"
            }
            l2.instructionName() == cmpiName -> {
                // cmpi.<size> #N,dK  ->  cmpi.<size> #N,S
                if (o2[1].lowercase() != loaded || !src.isDataReg() && !src.contains('(')) null
                else "cmpi.$size  ${o2[0]},$src"
            }
            else -> null
        } ?: continue

        // the loaded register must be dead after the compare
        if (!provenDeadAfter(filt, pos + 2, loaded, labelMap, RegCoverage.ofSize(size))) continue

        val indent = lines[filt[pos].index].takeWhile { it == ' ' }.ifEmpty { "        " }
        val label = keepLabel(l1)
        val labelPrefix = if (label.isNotEmpty()) "$label  " else ""
        mods.add(Modification(filt[pos].index, false, "$indent$labelPrefix$replacement"))
        mods.add(Modification(filt[pos + 1].index, true, null))
    }
    return mods
}

/**
 * Collapses the pointer-indexed element-address sequence
 *
 *     moveq   #0,dN            ; zero-extend word index to long
 *     move.w  S,dN
 *     add.l   dN,dN            ; (or lsl.l #1/#2) scale by element size 2 or 4
 *     movea.l dN,aT
 *     add.l   aP,aT            ; aP = base pointer, already in an address register
 *
 * into a single indexed lea. On 68020+ the scale folds into the index too:
 *
 *     lea  (aP,dN.l*scale),aT
 *
 * and on plain 68000 the scale instruction stays but the stage/add pair folds:
 *
 *     lea  (aP,dN.l),aT
 *
 * The .l index form is what makes this safe: the word index is properly zero-extended,
 * so the full 32-bit index reaches the lea with no sign-extension surprises.
 * A staged variant where the base pointer is first copied (through a data register or
 * reloaded from memory) is folded likewise, provided the staged register dies at the add.
 * The removed `add.l` set flags; the fold requires the very next instruction to set flags
 * itself, so no consumer can observe them.
 */
private fun optimizeIndexedPointerLea(lines: List<String>, filt: List<IndexedValue<String>>, cpu: CpuType): List<Modification> {
    val mods = mutableListOf<Modification>()
    val labelMap = buildLabelMap(filt)
    val scaled = cpu >= CpuType.M68020

    fun flagMaskAfter(pos: Int): Boolean {
        // the line right after the removed add must set flags itself (a move to non-An)
        if (pos >= filt.size) return false
        val line = filt[pos].value
        if (hasLabel(line) || !line.isMove()) return false
        val ops = line.operandsList() ?: return false
        return !ops.last().lowercase().isAddressReg()
    }

    var pos = 0
    while (pos + 4 < filt.size) {
        val l1 = filt[pos].value
        val l2 = filt[pos + 1].value
        val l3 = filt[pos + 2].value
        val l4 = filt[pos + 3].value
        val l5 = filt[pos + 4].value
        if (hasLabel(l2) || hasLabel(l3) || hasLabel(l4) || hasLabel(l5)) { pos++; continue }
        if (l1.instructionName() != "moveq") { pos++; continue }
        val o1 = l1.operandsList() ?: run { pos++; continue }
        if (o1.size != 2 || o1[0] != "#0" || !o1[1].lowercase().isDataReg()) { pos++; continue }
        val idxReg = o1[1].lowercase()
        if (!l2.isMove() || l2.moveSize() != 'w') { pos++; continue }
        val o2 = l2.operandsList() ?: run { pos++; continue }
        if (o2.size != 2 || o2[1].lowercase() != idxReg || o2[0].lowercase().contains(idxReg)) { pos++; continue }
        val scale = when {
            l3.instructionName() == "add.l" && l3.operandsList()?.let { it.size == 2 && it[0].lowercase() == idxReg && it[1].lowercase() == idxReg } == true -> 2
            l3.instructionName() == "lsl.l" && l3.operandsList()?.let { it.size == 2 && it[0] == "#1" && it[1].lowercase() == idxReg } == true -> 2
            l3.instructionName() == "lsl.l" && l3.operandsList()?.let { it.size == 2 && it[0] == "#2" && it[1].lowercase() == idxReg } == true -> 4
            else -> 0
        }
        if (scale == 0) { pos++; continue }
        if (l4.instructionName() != "movea.l") { pos++; continue }
        val o4 = l4.operandsList() ?: run { pos++; continue }
        if (o4.size != 2 || o4[0].lowercase() != idxReg || !o4[1].lowercase().isAddressReg()) { pos++; continue }
        val addrT = o4[1].lowercase()

        fun leaLine(base: String): String =
            if (scaled) "lea  ($base,$idxReg.l*$scale),$addrT" else "lea  ($base,$idxReg.l),$addrT"

        val indent = lines[filt[pos].index].takeWhile { it == ' ' }.ifEmpty { "        " }

        // direct form: add.l aP,aT
        if (l5.instructionName() == "add.l") {
            val o5 = l5.operandsList()
            if (o5 != null && o5.size == 2 && o5[0].lowercase().isAddressReg() && o5[1].lowercase() == addrT && o5[0].lowercase() != addrT && flagMaskAfter(pos + 5)) {
                // removing the scale changes idxReg from scaled to unscaled for later readers.
                if (scaled && !provenDeadAfter(filt, pos + 5, idxReg, labelMap, RegCoverage.FULL)) { pos++; continue }
                mods.add(Modification(filt[pos + 3].index, true, null))   // movea
                mods.add(Modification(filt[pos + 4].index, false, indent + leaLine(o5[0].lowercase())))
                if (scaled) mods.add(Modification(filt[pos + 2].index, true, null))   // scale
                pos += 5
                continue
            }
        }

        // staged form: move.l M,dK + add.l dK,aT, dK dead afterwards
        if (pos + 5 < filt.size && l5.instructionName() == "move.l") {
            val l6 = filt[pos + 5].value
            val o5 = l5.operandsList()
            val o6 = l6.operandsList()
            if (!hasLabel(l6) && o5 != null && o6 != null && o5.size == 2 && o6.size == 2 &&
                l6.instructionName() == "add.l" && o6[1].lowercase() == addrT) {
                val base = o5[0].lowercase()
                val staged = o5[1].lowercase()
                if (staged.isDataReg() && staged != idxReg && o6[0].lowercase() == staged &&
                    !base.contains(staged) && !base.contains(idxReg) && !base.contains(addrT) &&
                    provenDeadAfter(filt, pos + 6, staged, labelMap, RegCoverage.FULL) && flagMaskAfter(pos + 6) &&
                    (!scaled || provenDeadAfter(filt, pos + 6, idxReg, labelMap, RegCoverage.FULL))) {
                    if (base.isAddressReg()) {
                        // base was staged through a data register: lea straight off the address register
                        mods.add(Modification(filt[pos + 3].index, true, null))   // movea
                        mods.add(Modification(filt[pos + 4].index, true, null))   // move.l aP,dK
                        mods.add(Modification(filt[pos + 5].index, false, indent + leaLine(base)))
                        if (scaled) mods.add(Modification(filt[pos + 2].index, true, null))
                    } else {
                        // base reloaded from memory: load it into aT, then index off aT
                        mods.add(Modification(filt[pos + 3].index, true, null))   // movea
                        mods.add(Modification(filt[pos + 4].index, false, indent + "movea.l  ${o5[0]},$addrT"))
                        mods.add(Modification(filt[pos + 5].index, false, indent + leaLine(addrT)))
                        if (scaled) mods.add(Modification(filt[pos + 2].index, true, null))
                    }
                    pos += 6
                    continue
                }
            }
        }
        pos++
    }
    return mods
}

private fun optimizeRedundantExt(linesBy: List<List<TrimmedLine>>): List<Modification> {
    //  ext.w dN / ext.w dN  and  ext.l dN / ext.l dN  ->  drop the second duplicate extension
    val mods = mutableListOf<Modification>()
    for (lines in linesBy) {
        val first = lines[0].instruction
        val second = lines[1].instruction
        if (hasLabel(lines[1].trimmed)) continue
        val firstToken = first.instructionPart().substringBefore(' ').substringBefore('\t').lowercase()
        val secondToken = second.instructionPart().substringBefore(' ').substringBefore('\t').lowercase()
        val secondOps = second.instructionOperands() ?: continue
        val secondParts = secondOps.split(',', limit = 2)
        if (secondParts.size != 1) continue
        val secondDst = secondParts[0].trim().lowercase()
        if (!secondDst.isDataReg()) continue

        // duplicate extension
        if ((firstToken == "ext.w" || firstToken == "ext.l") && firstToken == secondToken) {
            val firstOps = first.instructionOperands() ?: continue
            if (firstOps.trim().lowercase() == secondDst) {
                mods.add(Modification(lines[1].index, true, null))
                continue
            }
        }
    }
    return mods
}
