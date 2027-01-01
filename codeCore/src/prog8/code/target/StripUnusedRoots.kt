package prog8.code.target

import prog8.code.core.CpuType
import prog8.code.core.ICompilationTarget

/**
 * True when IR code pruning (`-stripunused`) is supported for this target.
 * new6502 is deferred: its library model (64tass scope-relative assembly names,
 * `%asminclude` chunks with unscoped labels, and routine-scoped variables whose
 * dotted names require every ancestor scope to exist) needs a more principled
 * symbol-resolution model in the pruner first. See ideas/unused-code-pruning.md
 * for the concrete findings.
 */
val ICompilationTarget.supportsStripUnused: Boolean
    get() = cpu == CpuType.VIRTUAL || cpu.is68k

/**
 * Symbols that a backend emits uses of without any IR-level reference.
 * The pruner must treat these as reachability roots because it runs before
 * any backend AsmGen emits code. Unknown names are ignored, so one flat
 * m68k list works for every m68k target (amiga500, amiga1200, qemu68k).
 *
 * Emission sites that rely on this table point back here:
 * - codeGenM68k AsmGen startup/exit routines
 * - codeGenM68k InstrSyscall string compare helper
 * - codeGenM68k InstrArithmetic SQRT and long-math helpers
 * - codeGenM68k InstrControl amiga library base variables (variables are not pruned in v1)
 *
 * Amiga library call target names (CallTarget.AmigaLibrary.name) are not listed here:
 * the pruner keeps their asm-defined equate chunks via the call-site target name.
 *
 * When a backend starts emitting a reference to a new library routine, add it here.
 * As a safety net, the m68k backend scans its final assembly for references to pruned
 * symbols and fails the compilation when one is found (see
 * findPrunedReferencesInBackendAsm), so drift becomes a loud compile error instead
 * of broken output.
 */
val ICompilationTarget.stripUnusedHiddenRoots: Set<String>
    get() = when {
        cpu.is68k -> M68K_HIDDEN_ROOTS
        else -> emptySet()
    }

private val M68K_HIDDEN_ROOTS = setOf(
    "p8_sys_startup.init_system",
    "p8_sys_startup.init_system_phase2",
    "p8_sys_startup.cleanup_at_exit",
    "p8_sys_startup.terminate",
    "prog8_lib.strcmp",
    "math._sqrt_ub",
    "math._sqrt_uw",
    "math._sqrt_l",
    "p8_umult32",
    "p8_smult32",
    "p8_udivmod32",
    "p8_sdivmod32",
)
