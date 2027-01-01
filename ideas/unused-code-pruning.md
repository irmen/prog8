# Unused code pruning for the IR codegen (m68k and virtual, v1)

Status: implemented (v1, 2027-01-01). Revised after source verification and design
review; verified facts are marked with file references. Scope decisions are recorded at
the end.

V1 scope decisions (all implemented as scoped):
- Code-only pruning: unreachable subroutines, asmsubroutines and library asm/equate
  chunks. Static variables, constants, memvars, slabs, structs and the symbol table are
  NOT pruned in v1 (follow-up).
- Targets: virtual and m68k (`amiga500`, `amiga1200`, `qemu68k`). new6502 is deferred
  (flag ignored with a warning on unsupported targets).
- `%option force_output` blocks (and fixed-address blocks) are kept wholesale: children
  and variables untouched.
- Flag spelling: `-stripunused` / `--stripunused` (matches `-noopt`, `-compareir`).

## Implementation status (current)

Implemented files:
- `codeCore/src/prog8/code/target/StripUnusedRoots.kt`: target support predicate and
  m68k hidden-root table.
- `codeGenIntermediate/.../StripUnusedScanner.kt`: asm comment/string stripper,
  definition scanner and identifier-token scanner.
- `codeGenIntermediate/.../IRGlobalPruner.kt`: global reachability pass, code-only
  removal, stale `globalInits.next` reset, relink/validate, dangling-reference check.
- `codeGenIntermediate/.../IRPeepholeOptimizer.kt` and `IRUnusedCodeRemover.kt`:
  integrated on optimized and `-noopt` paths; legacy cleanup guarded while pruning.
- `intermediate/.../IRSymbolTable.kt`: added `allNames()` for validation.
- CLI, options, daemon protocol, test helpers, tests, m68k emission-site comments,
  and `docs/source/compiling.rst` documentation.
- Tests: `compiler/test/vm/TestStripUnused.kt`,
  `codeGenIntermediate/test/TestStripUnusedScanner.kt`,
  `codeGenIntermediate/test/TestGlobalPruner.kt`, and `TestDaemonProtocol.kt`
  roundtrip coverage.

Implemented behavior notes:
- `CallLocation.ParameterMemory.name` can be short (for example `text`) and is resolved
  against the call target label (`txt.print.text`) for validation; the scanner accepts
  either form.
- The asm-token dangling check reports tokens that named a symbol before pruning and no
  longer resolve, since asm text also contains mnemonics, registers and directives.
- Jump-table root behavior is covered at the IR-pruner level
  (`TestGlobalPruner`), because `%jmptable` is rejected on m68k and not available for
  the virtual source-level gate.
- Removed top-level library asm chunks can also remove asm-defined BSS storage, so
  `.bss` may shrink slightly on some m68k examples; Prog8 variables/symbols are unchanged.

Verification results:
- Full `gradle build` passes (flag off unchanged, all existing tests green).
- New scanner, pruner, virtual, new6502-warning and daemon tests pass.
- `examples/amiga/window.p8` on amiga1200: `.text` 4996 -> 1848 bytes (current tree
  baseline; plan's earlier 5408 baseline predates recent code changes), subroutine
  markers 83 -> 11.
- All 40 `examples/amiga/*.p8` examples compiled and assembled for amiga1200 with the
  flag off and on; no missing symbols or assembler errors. amiga500 and qemu68k also
  compile-checked successfully with pruning.
- Not done: live emulator smoke-runs of the pruned amiga binaries (compile+assemble only).

## Implementation order (completed)

Steps 1-6 below are done; this section is retained as the record of the work order.

## Problem

On the classic 6502 path, 64tass `.proc` blocks are compiled only if used. Unused library
procedures therefore never reach the binary, even though library modules are included as
source.

The IR-based codegens (m68k, virtual, new6502) have no equivalent. In the current pipeline
(all verified):

- Compiler AST `CallGraph.usedBlocks` unconditionally adds every library block
  (`compilerAst/.../CallGraph.kt:32-48`), so library blocks and their variables are never
  removed at AST level. Interned string literals are already pruned pre-IR
  (`VerifyFunctionArgTypes.kt`), so `prog8_interned_strings` needs no special handling.
- `IRUnusedCodeRemover.removeUnlinkedChunks` returns early for
  `block.library || block.options.forceOutput` (`IRUnusedCodeRemover.kt:382`).
- `removeSimpleUnlinkedAsmsubs` marks every asmsub in a library or force-output block as
  linked, and finds asmsub-to-asmsub references via raw `assembly.contains(label)`
  substring matching (`IRUnusedCodeRemover.kt:197-211`) - substring matching is both
  over- and under-approximate; the new pass must not copy it.
- The IR reachability walk only looks at instruction operands, not inline assembly.
- Some backends emit calls/uses of helper symbols that have no IR-level reference
  (details below). A pruner must treat these as roots.

Result on `examples/amiga/window.p8` (amiga1200, default options): 5408 bytes of `.text`,
3692 of which is unreachable library code (`custom` 1808, `strings` 824, unused `sys` 708,
`textio` 300, etc.). Only about 1716 bytes of code are reachable. Baseline re-verified:
the generated `.asm` contains exactly 83 `; ---- Subroutine:` markers.

## Goal

Add a command line flag that removes unused subroutines, asmsubroutines and
library asm chunks from the IR program (v1: code-only), first validated on the virtual
target as a gate before checking m68k results. New6502 and data/symbol pruning are
deferred. (Originally built as opt-in `-stripunused`, default off; flipped to
default-on with `-nostripunused` as the disable switch after v1 verification - see
Decisions.)

## CLI and option plumbing

- Add CLI flag `-stripunused` / `--stripunused` in `CompilerMain.kt` (same style as
  `-noopt` at line 90), default off. There are three `CompilerArguments(...)` construction
  sites in `CompilerMain.kt` (watch mode ~line 255, plus the normal and check paths around
  lines 347 and 417); thread the flag through all of them.
- Add `stripUnused: Boolean = false` to:
  - `CompilationOptions` + builder (`codeCore/.../CompilationOptions.kt`; builder method
    `stripUnused(...)` plus an `.apply { }` assignment in `Compiler.kt`'s
    `CompilationOptions.builder(...)` call site, like `privateSymbols` is handled).
  - `CompilerArguments` (positional constructor: update every construction site:
    `CompilerMain.kt` x3, `CompilerDaemon.kt:203`, test helper `compileXyz.kt`).
  - `DaemonRequest` fields + `DaemonProtocol` encode/decode (`prop("stripUnused", ...)`)
    and `CompilerDaemon.toCompilerArguments`.
- Copy `args.stripUnused` into `compilationOptions.stripUnused` where the other
  `CompilerArguments` fields are copied into options in `compileProgram`.
- The flag does NOT need to be threaded into `IRPeepholeOptimizer.optimize(...)` as a
  parameter: `IRProgram` already carries `options: CompilationOptions`
  (`IRProgram.kt:83-86`), so `IRUnusedCodeRemover` can read
  `irprog.options.stripUnused` directly. Fewer signatures touched. (A parameter is the
  alternative if we want the pruner testable without options.)
- `-noopt` + `-stripunused`: pruning is explicitly requested, so run the pruning pass
  after the chunk-joining step also on the `optimizeOnlyJoinChunks` path. Concretely:
  `IRPeepholeOptimizer.optimize` currently returns early via
  `optimizeOnlyJoinChunks(retainSSA)` when optimizations are disabled
  (`IRPeepholeOptimizer.kt:13-16`); in prune mode, run `joinChunks`/`removeEmptyChunks`
  as today and then run the global pruning pass + `linkChunks()` there.
- Document in CLI help; optionally mention in `docs/source/compiling.rst` as experimental.
- The language server needs no changes (it does not construct options itself; flag
  defaults to off).
- Target gate for v1: enable pruning only when `options.compTarget` is VMTarget or a 68k
  target (`compTarget.cpu.is68k`). On other targets (new6502) the flag is a no-op with a
  compiler warning that pruning is not supported for that target yet.

## Pruning design (IR level)

Keep existing default behavior untouched. Add a separate global pruning mode inside
`IRUnusedCodeRemover` (or a sibling class `IRGlobalPruner` next to it - see implementation
order), enabled only by `stripUnused`, using subroutine-level reachability (the 64tass
`.proc` model: a reachable subroutine is kept whole; an unreachable one is removed).
Within-subroutine dead chunk elimination stays with the existing legacy pass.

### Pass ordering

1. Run the existing legacy passes first (`removeUnusedSubroutines`,
   `removeUnusedAsmSubroutines`, in the existing fixpoint loop). They only touch
   non-library blocks, and removing their dead chunks can remove calls into library
   subs, which makes the subsequent global pass more precise.
2. Run the global reachability pass ONCE. Removals never create new references, so a
   single pass reaches fixpoint. (Cheap to loop, but unnecessary.)
3. In v1, do NOT prune the symbol table or remove library blocks that become empty as a
   result of code pruning. Guard/suppress the existing empty-block + `pruneSymboltable`
   cleanup for library blocks when pruning is active, so constants/equates/variables that
   v1 does not track stay intact.
4. `irprog.linkChunks()` and `irprog.validate()`; plus the dangling-reference check
   described below.

Legacy quirks to leave alone (flag-off behavior must not change):
`pruneSymboltable`'s `return` inside `forEach` aborts the whole table prune for a block as
soon as any variable is still referenced anywhere; not relevant to the code-only v1 pass.

### Reachability roots

- Entry subroutine: `p8b_main.p8s_start` or `main.start` (both spellings already in
  `entrypointNames`; the VM additionally looks for a stripped `main.start` in the FIRST
  block - `VmProgramLoader.kt:128-140` - so keep the entry sub in its current block).
- `irprog.globalInits` chunk (and see the stale-`next` note under Removal).
- Whole content of `%option force_output` blocks: all children (subs, asmsubs, top-level
  chunks); variables are untouched in v1 anyway. This matches current behavior (legacy
  never removes anything from force-output blocks). Cost: virtual/qemu68k/amiga
  `prog8_lib`/`p8_sys_startup` blocks stay wholesale - acceptable, they are small.
  Also treat blocks with `options.address != null` like force-output (a block placed at a
  fixed address should not have its contents thinned in v1).
- All jump-table chunks (`IRCodeChunk.isJumpTable`) and everything they reference.
- Code symbols referenced from static initializers: array initializer elements and struct
  instance field values (`staticInitRefs()` / `structInstanceInitRefs()`), so function
  pointers in tables/structs keep their target subroutines/asmsubs reachable.
- Hidden backend roots, see next section. (Variables are not pruned in v1, so variable
  roots are not needed; they are listed below only for the deferred v2.)

### Hidden backend roots (verified inventory)

Backends emit uses of symbols that no IR instruction references. Because the pruner runs
inside `IRPeepholeOptimizer.optimize` BEFORE any backend `AsmGen` runs, roots must be
declared statically per target, not discovered from emitted code. Verified emission sites:

- m68k (`codeGenM68k`) - the only target root list needed in v1:
  - startup: `p8_sys_startup.init_system`, `.init_system_phase2`, `.cleanup_at_exit`
    (amiga) / `.terminate` (qemu68k) - `AsmGen.kt:1149-1158`.
  - `prog8_lib.strcmp` - emitted by SYSCALL COMPARE_STRINGS (`InstrSyscall.kt:52`).
  - `math._sqrt_ub/_uw/_l` - emitted by IR SQRT (`InstrArithmetic.kt:236-250`). These are
    labels inside the single top-level `%asminclude` chunk of the `prog8_math` block
    (`amiga*/prog8_math.p8` includes `shared_m68k_prog8_math.asm`, which also defines the
    `math._sqrt_*.value` BSS vars in the same chunk). Keeping one label keeps the whole
    chunk - that is fine and unavoidable without asm-file splitting (deferred).
  - `p8_umult32`, `p8_smult32`, `p8_udivmod32`, `p8_sdivmod32` - only emitted for
    `cpu < M68020` (`InstrArithmetic.kt:280-287, 459-462`), labels inside
    `m68k_prog8_longmath.asm` (amiga500 only; absent on amiga1200).
  - `sys.<lib>Base` variables (amiga libcall base pointers, `InstrControl.kt:95`) are
    referenced from emitted code but live as block-level vars in the library `sys`/`exec`
    blocks with no IR reference. Variables are not pruned in v1, so no root is needed now;
    add them if/when variable pruning is introduced.
- new6502 (`codeGenNew6502`): NOT supported in v1 (flag ignored with warning). Its
  opcode/syscall-conditional roots (`prog8_lib.*`, `prog8_math.*`, `floats.*`,
  `floats.*` helpers, `orig_stackpointer`) are deferred together with the target.
- virtual: no hidden roots (VM executes SQRT/syscalls natively; its `prog8_lib` block is
  force-output anyway).

Root resolution rule: a root name that matches nothing on the current target (e.g.
`p8_umult32` on amiga1200) is silently ignored. That lets one flat m68k list work without
conditional logic.

V1 root table design (replaces the "single central list" idea):
- Keep the list OUT of `IRUnusedCodeRemover` if possible; put a
  `hiddenRootSymbols(): Set<String>`-style declaration next to the target definitions in
  `codeCore/prog8/code/target` (or a small data file in `intermediate`), so the names sit
  near the code that knows the targets and every backend can see the same table. The
  m68k codegen module cannot be referenced from `codeGenIntermediate` (dependency
  direction is the other way), so the table cannot live in the backend itself in v1.
- For v1, opcode/syscall-conditional roots may be treated as always-keep (cost: a few
  hundred bytes of `prog8_lib`/`prog8_math` code even when unused). The precise form
  (opcode -> roots, syscall number -> roots) is the documented follow-up and makes the
  table data-driven.
- Add a comment at each emission site listed above pointing at the table, and a comment
  at the table pointing back. (The plan's "codegen reports its roots" idea only works
  statically for the same reason: pruning happens before codegen.)

### Reference scanning and graph edges

Build these maps once:

- `IRSubroutine` label -> sub (note: the sub's entry label lives on its first chunk;
  `linkChunks` maps it, but for whole-sub reachability simply key on `sub.label`).
- `IRAsmSubroutine` label -> asmsub.
- Asm-defined symbol -> defining chunk, built by scanning the TEXT of every
  `IRInlineAsmChunk` (top-level block children, asmsub bodies, and inline-asm chunks
  inside subs). This is required because extsub equates are emitted as label-less
  `IRInlineAsmChunk(null, "intuition.OpenWindow = $fffff...c", false, null)` chunks
  (`IRCodeGen.kt:1986-1996`): they have NO chunk label, so a label-based map misses them.
  Definitions to recognize: `name:` at line start, `name = expr` (vasm equate, e.g.
  `intuition.OpenWindow = -204`), `name: ds.b/w/l n` (BSS vars like
  `math._sqrt_ub.value`).
- Symbol-table names (vars, constants, memvars, slabs, struct defs/instances).

Edges collected from every reachable subroutine/chunk:

1. Instruction operand symbols: memory base (`MemoryReference.symbolName`),
   `ImmediateOperand.SymbolAddress.symbol`, and code/label targets - i.e.
   `referencedSymbol()` is sufficient per instruction, BUT:
2. NEW (verified gap): `referencedSymbol()` misses two symbol-carrying fields:
   - `CallTarget.AmigaLibrary.name` (`IRCalls.kt:33`): the m68k backend emits
     `jsr <name>(a6)` from it (`InstrControl.kt:101-102`), and it is NOT a
     `CodeReference.Label`, so neither `codeTarget` nor `labelTarget` sees it. Every
     reachable CALLFAR with an AmigaLibrary target must keep the extsub's defining
     equate chunk (resolved via the asm-definition map).
   - `CallLocation.ParameterMemory.name` (`IRCalls.kt:50`): call arguments/results
     passed via statically allocated parameter variables reference st symbols; collect
     them into the used-symbol set.
   Collect these from `requireCallSite()` on call instructions.
3. Subroutine bodies written as non-IR inline asm (`IRInlineAsmChunk` inside subs) and
   `IRAsmSubroutine` bodies: scan assembly text.
4. Reachable top-level inline asm chunks: scan their text.
5. `next` sequential chunks and loop bodies (whole reachable subs are kept, so this is
   only needed if chunk-level pruning of library subs is ever attempted - not in v1).

Assembly text scanning:

- Strip `;` comments and double-quoted string literals first, then tokenize
  identifier-like tokens including dots (`[A-Za-z][A-Za-z0-9_.]*`).
- Skip tokens that are purely local: leading `.` (` .done_ub`, `.loop_ub` in
  `shared_m68k_prog8_math.asm`) and numeric-suffix locals (`1$`, `2$` - used in amiga
  library asm). Do NOT strip the leading dot and then resolve: a local `.value` must
  never resolve to a real `value` symbol.
- Resolve each remaining token against: subroutine labels, asmsub labels, the
  asm-definition map (which keeps the defining chunk alive), and the symbol table
  (marks st node used).
- On m68k the emitted names are pre-`fixNameSymbols` IR names; scanning IR asm text sees
  the same names, so no mangling handling is needed.

### Removal

- Remove unreachable `IRSubroutine` and `IRAsmSubroutine` children from all blocks
  including library blocks. Force-output and fixed-address blocks are roots wholesale
  (above), so nothing in them is removed. `inline` asmsubs are removed like any other
  when unreachable.
- Remove unreachable top-level asm/equate/binary chunks in library blocks (non
  force-output). This covers extsub equates (`intuition.*` etc. when the intuition block
  has no reachable wrapper code), unused `%asminclude` data, and BSS-defining asm.
  Do not remove top-level non-library user chunks.
- Do NOT remove symbol-table entries, variables, or blocks in v1 (code-only scope). A
  library block whose subroutines/asmsubs were all pruned may remain as an empty block
  with its variables/constants; that is intentional until v2. Ensure the existing
  empty-block/`pruneSymboltable` cleanup does not delete library blocks newly emptied by
  the pruner in v1.
- Stale `next` pointers: `linkChunks()` re-derives every `next` EXCEPT `globalInits.next`,
  which is only set when null (`IRProgram.kt:208-230`). If pruning removes the chunk
  `globalInits.next` points at, the pointer dangles. Mitigation: the chunk that
  `globalInits` falls through into is marked as a reachability root before removals
  (it is executed at startup even when nothing else references it), so its owning unit
  is always kept and the pointer can never dangle.
- After all removals: `irprog.linkChunks()`, `irprog.validate()`, and a
  dangling-reference check (new, cheap): every symbol referenced by remaining IR
  instructions (memory bases, SymbolAddress immediates, label targets, call-site names,
  ParameterMemory names) and every identifier token in remaining asm text must resolve
  to either an st entry or an asm-defined label/equate; report an internal error (fail the
  compilation) rather than emitting broken output. The VM loader already enforces a
  subset of this at load time (`VmProgramLoader.kt:227-234` "instruction still references
  symbol ... should have been resolved"), which is exactly why virtual is the first gate.

### What is explicitly deferred (v2+)

- Static variable pruning in library blocks, and with it: `globalInits` cleanup,
  `ParameterMemory`/hidden-variable roots (`sys.<lib>Base`, `orig_stackpointer`),
  `removeTree` used-symbol guards, and empty-block/symbol-table pruning for library
  blocks.
- Splitting multi-routine `%asminclude` files (e.g. `prog8_math`, `prog8_funcs`,
  `floats.asm`) into separately prunable pieces. Without it, one used routine keeps the
  whole file.
- Opcode/syscall-conditional hidden roots (always-keep in v1).
- Pruning constants, memvars, slabs, struct defs/instances.
- AST-level changes (letting `CallGraph` treat library blocks as unused) - bigger blast
  radius, would also change classic-backend behavior.
- new6502 support entirely (deferred; flag ignored with warning in v1).

## Virtual target gate

Implement and verify on `virtual` first (IR->VM, no assembler), then m68k.

1. Build/install, then write targeted tests (new test file, e.g.
   `compiler/test/vm/TestStripUnused.kt`; helpers get a `stripUnused` parameter):
   - Compile a virtual program with `%import textio`, `%import strings`, used and unused
     library calls; flag off vs on; run both in the VM and compare stdout/exit.
   - Assert pruned `.p8ir` no longer contains the known-unused library subs
     (unused `strings.*`/`txt.*`/`sys.*`) while used ones remain; assert flag off keeps
     the identical sub set/IR; assert symbol table/variables are unchanged (v1
     code-only).
   - Regression cases: indirect calls via pointer arrays and struct initializers;
     `%option force_output`; `%jmptable`; `%ir`/`%asm` inline references to library
     labels; extsub-equated blocks are covered in the m68k stage; keep the token scanner
     unit-tested with crafted IR/asm strings.
2. Run existing suites: `TestCompilerVirtual`, `TestVm*`, codeGenIntermediate IR tests,
   then full `gradle build`. Flag off: everything unchanged.
3. m68k stage:
   - `examples/amiga/window.p8` for amiga500/amiga1200 with `-stripunused`: compare
     `.text` size and sub count against the recorded baseline (83 subs / 5408 text bytes
     verified on amiga1200); program must assemble with vasm with no missing symbols;
     smoke-run in an emulator if available.
   - Full amiga example set, with and without the flag; compare sizes (expect `.text`
     reduction; `.data`/`.bss` expected largely unchanged in v1 because variables are not
     pruned); missing-symbol scan in the generated asm.
   - qemu68k (terminate root instead of cleanup_at_exit).
4. new6502: out of scope in v1; verify the flag is ignored with the warning on a new6502
   target and causes no output changes.

## Acceptance criteria

- Flag `-stripunused` / `--stripunused` exists, defaults to off, is documented in help,
  and is threaded through daemon mode and test helpers.
- Flag off: no output changes, full existing test suite passes.
- Flag on, virtual target: VM behavior identical for the regression corpus; unused
  library subroutines removed; symbol table/variables unchanged; `validate()` and the
  dangling-reference check pass.
- Flag on, m68k: amiga examples compile and assemble; `window.p8` loses the unreachable
  library code (expected `.text` reduction on the order of 3 KB, subject to
  always-keeping `prog8_math`/`prog8_lib` chunks and force-output blocks); no missing
  symbols; `.data`/`.bss` are not expected to shrink in v1.
- new6502: flag ignored with a warning, no output changes.
- A `TODO`/comment trail links every hidden emission site with the root table.

## Implementation order

1. Plumbing: CLI flag, `CompilationOptions.stripUnused` (+builder), `CompilerArguments`,
   daemon protocol, test helper parameter. No behavior yet. Quick check:
   `gradle :compiler:compileKotlin --console=plain`.
2. Pruner core in `codeGenIntermediate`: symbol/definition maps (instruction fields +
   call-site names + ParameterMemory + asm text scanner with the tokenizer rules
   above), reachability walk from roots, per-target hidden root table (v1: m68k flat
   list; virtual = empty set), code-only removal + `linkChunks` + `validate`, gated on
   `irprog.options.stripUnused` and supported target (virtual/68k). Wire into
   `IRPeepholeOptimizer.optimize` on both the optimize and `-noopt` paths; suppress
   library empty-block/symbol cleanup while pruning. Unit-test the scanner with crafted
   IR/asm strings (equates, `ds.` defs, local labels, comments, string literals).
3. Virtual gate: regression tests as above; full suite green with flag off.
4. m68k roots + example verification (window.p8 first, then the full amiga set and
   qemu68k).
5. new6502 warning/no-op path and dangling-reference check hardened into a test.
6. Documentation + plan file status update.

## Key risks

- Hidden roots are the main correctness hazard: any future codegen change that emits a
  new helper call must add a root or pruning breaks it (silent missing symbol at
  assembly time at best, garbage behavior at worst). Mitigation: the root table sits next
  to the targets, emission sites carry pointers to it, and the dangling-reference check
  plus assembler missing-symbol scans are part of the gate.
- `globalInits.next` staleness (described under Removal) - the fall-through target is
  marked as a reachability root, so its owner is never pruned and the pointer cannot
  dangle; covered by a unit test in `TestGlobalPruner`.
- Asm token scanning false positives (a token that coincides with a library symbol name
  keeps a chunk) only cost size, never correctness; false negatives (scanner misses a
  reference) cost correctness - err on the side of over-keeping (e.g. also scan kept
  extsub equate values? no - equate values are numeric; but scan ALL kept asm, including
  chunks kept for other reasons).
- `removeTree` on a removed sub whose static parameter variables are still referenced
  from kept code (banked-call pattern) - covered by the used-symbol guard.
- TestCompilerOnExamples: flag off means no expected-size churn; flag on is not part of
  that test, keep it that way for now.

## Decisions (resolved)

1. V1 scope: code-only (subroutines, asmsubroutines, library asm/equate chunks). Static
   variable/symbol-table pruning deferred to v2.
2. new6502: deferred; flag is a no-op with a warning on unsupported targets in v1.
3. `%option force_output`: keep the whole block (children and variables) untouched.
4. Flag spelling: pruning is default-on for the targets that support it (virtual, m68k);
   `-nostripunused` / `--no-stripunused` disables it. (Originally opt-in `-stripunused`,
   default off; flipped after v1 verification. On unsupported targets such as the 6502
   ones it is silently skipped: pruning there must wait for the v2 work below.)
   TestCompilerOnExamples' virtual instruction/register counts now include pruning.
5. `-noopt` also disables the pruning pass: it is an optimization phase, and `-noopt`
   must remain the "no transformations" baseline for isolating optimization problems.
   (The AST-level unused-code removal is unaffected and keeps running, as before.)

## Appendix: new6502 enablement attempt (recorded findings)

An attempt to enable `-stripunused` for the new6502 code generator (CX16 + C64, IR-based)
was made and rolled back. The pruner itself is target-independent, but the 6502 library
model defeated it in four independent ways. These are the concrete v2 work items, in the
order they must be solved:

### 1. Routine-scoped variables break 64tass scope chains (the blocker)

6502 routine locals are symbol-table variables scoped under the routine's label, and the
64tass-based backends emit their addresses as dotted equates such as
`floats.internal_long_R1_to_float_AY.vptr = $24`. 64tass requires every ancestor scope of
a dotted name to exist, so pruning a routine while keeping its variables (the v1
"variables untouched" rule) produces `not defined symbol 'internal_long_R1_to_float_AY'`
at assembly time. Nearly every prunable 6502 routine owns locals, so "keep units that own
variables" would keep everything. The fix is real variable pruning: variables owned by a
removed unit must be removed with it, which requires variable-aware marking first (a kept
reference to `sub.var` must keep `sub`, including via `@shared` variables referenced only
from kept code, and via split-array half names). vasm treats dots as literal label
characters, so m68k is unaffected and this problem does not exist there.

### 2. Scope-relative assembly references

6502 library assembly (64tass style, e.g. `floats.asm`) references symbols unscoped
within its block: `jsr MOVFM`, `jmp cast_FAC1_as_uw_into_ya`, block-local equates
(`FACHO = FAC_ADDR + 1`), and references to parent labels of nested data
(`sys.restore_irq._orig_irqvec`). The pruner's reachability marking assumed fully
qualified IR label names, so these references marked nothing and kept code lost its
callees. The working fix (now in the v1 pruner): resolution tries the name itself, then
progressively shorter dotted prefixes, then the name prefixed with the owning block
label, and library asm-defined symbols are registered both unscoped and block-scoped.
A v2 rework should make this a proper scope-aware symbol model rather than name
heuristics.

### 3. Per-target library idioms differ

The float library is Prog8 `asmsub`s on CX16 (IR labels `floats.pushFAC1` directly) but a
64tass `%asminclude` of unscoped `.proc` labels on C64/PET32 (`pushFAC1 .proc`). The same
symbol has a different IR label form per target, and some symbols have target-dependent
variants (`floats.FADDT` vs `floats.FADDT_NZ` via `floatTMathSuffix`). The flat
"unknown names are ignored" root table absorbs the variants, but the pruner must resolve
both label forms (covered by the fix in item 2's second half).

### 4. The hidden roots table for new6502 is ~3x the m68k one

The new6502 backend emits `jsr`/`lda` to roughly 50 library symbols with no IR-level
reference: the startup sequence (`p8_sys_startup.init_system`, `_phase2`,
`cleanup_at_exit`, `prog8_lib.orig_stackpointer`, `sys.reset_system`), the FAC float ROM
entry points (`floats.MOVFM/MOVMF/MOVFA/MOVAF/pushFAC1/popFAC/CONUPK/FADD/FSUBT/FADDT[+_NZ]/
FMULT/FMULTT[+_NZ]/FDIVT[+_NZ]/NEGOP/GIVAYFAY/GIVUAYFAY/QINT/INT/SIGN/FPWRT/FREADSA/
FREADUY/cast_as_uw_into_ya/cast_as_w_into_ay/containment_floatarray/ABS/ATN/COS/SIN/TAN/
LOG/SQR/ROUND/FAC_ADDR`), the integer helpers (`prog8_math.multiply_bytes/words/longs`,
`div_longs`, `square`, `square_long`, `divmod_*_asm`, `remainder_*_asm`), and the
clamp/containment/sqrt/compare/memcopy helpers (`prog8_lib.func_clamp_*`,
`containment_*`, `func_sqrt16_into_A`, `sqrt_long`, `strcmp_mem`, `memcopy_small`,
`program_startup_clear_bss`). Also note the scanner must recognize `.byte`/`dc.b` data
definitions as symbol definitions (it previously only knew labels, equates, `equ`,
`ds.x`, `.proc`/`.block`). Deriving the list worked well: compile a feature-rich program
plus examples with the flag on, collect the 64tass "not defined symbol" errors, and
cross-check against a grep of backend emission sites.

### What already works and stays in v1

- Scope-relative reference resolution (item 2's fix) is in the pruner now; it also
  hardens the m68k and virtual paths, and the split word-array validator fix
  (`_lsb`/`_msb` names synthesized by the IR writer) is covered by a virtual test.
- The backend final-assembly scan for references to pruned symbols
  (`findPrunedReferencesInBackendAsm`, wired into the m68k AsmGen) turns root-table drift
  into a loud compile error and is the template for the new6502 hook.
- The differential enablement method (probe programs + assembler undefined-symbol
  errors + emission-site grep) converged on all four issues above and is the
  recommended procedure for the v2 attempt.
