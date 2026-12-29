# M68k Codegen Quality Improvements (open items)

Trimmed to the items still open; newly completed items are marked [DONE].
Completed tiers and their measurement notes have been removed; see git history for the full record. Ordered roughly by
complexity/impact.

## Tier 4 - Register allocation & spilling (weeks)

### 4.1 Widen StackFrameLayout promotion
- **Where**: the promotion policy lives in `StackFrameLayout` (shared `codeGenIntermediate` module); `M68kCodeGenerator.kt` computes `StackFrameLayout.PromotionPressure` from the m68k register-pressure stats and applies the layout.
- Promote more vregs (not only long-lived) to A5 frame slots instead of the
  global `p8_regfile`.
- **Benefit**: removes `p8_regfile` traffic; frame-relative loads are cheaper
  and reentrant-safe.
- **Effort**: medium.
- Constraint already enforced: the 16384 frame size limit and `%option noframe`
  checks exist in `M68kCodeGenerator.kt`; this item is only the promotion policy.
- Re-measurement note: the allocator already sends virtually all spills to A5
  frame slots, so expected benefit is low. Consider combining with 4.3.

### 4.2 Prefer frames over regfile as the spill target
- Make the regfile a last resort (globals / non-reentrant state) rather than
  the default fallback for unallocated vregs.
- **Effort**: medium, depends on 4.1.
- Does NOT remove the regfile; actual removal is 4.5.

### 4.3 Improve coloring heuristic
- Current greedy by liveness. Add cost model: prefer keeping pointer-typed
  vregs in address regs (A2-A4), data in D2-D6; spill cheapest (fewest uses,
  longest live range) first.
- **Effort**: medium.
- Most promising Tier 4 item: frame-slot accesses are the dominant spill
  target (4-474/program); better coloring could reduce them.

### 4.4 Cross-chunk / limited interprocedural hints
- Inline small callees' register usage to avoid full caller-saved kill sets at
  call boundaries (when callee is known and small).
- **Effort**: high. Defer.

### 4.5 Eliminate `p8_regfile` / `p8_fregfile` entirely
- End state after 4.1/4.2: remove the section, not just the traffic. Stop
  emitting the `p8_regfile` / `p8_fregfile` BSS labels (`AsmGen.kt`
  `emitBssVars` tail) when nothing references them.
- **Where**: `AsmGen.kt` (emission + `resolveRegFileAddress` fallback),
  `M68kCodeGenerator.kt` (spill-slot path), `VregRenumber.kt` (bails when the
  regfile layout is observed).
- Remaining references are not from register spilling but from:
  - struct instance initialization staging (amiga1200)
  - system startup library code (amiga1200)
  - `sys.die.code` staging (qemu68k)
  - `%option noframe` subroutines, which bypass the allocator entirely and
    currently depend on `p8_regfile` for all temporaries. Strategy: noframe
    subs should revert to static in-memory variable allocation (like the 6502
    codegen), accessing dedicated BSS variables via absolute addressing.
- **Benefit**: smaller BSS, no global mutable spill state (reentrant-safe),
  cleaner listings; the assembler catches any missed reference as an
  undefined symbol.
- **Effort**: medium, depends on 4.1/4.2.

### 4.6 Interprocedural unpreserved-register propagation [low priority]
- **Problem**: callers of multi-return subroutines save the callee's return
  registers (d2-d4 for `bool,word,word,word,word`) unconditionally, even when
  nothing is live in them. The saves exist because a caller's caller may hold
  values in those registers across the call, and caller liveness is invisible
  from the callee's frame. A local fix (skipping the saves at multi-return
  call boundaries) is unsafe: it corrupts values one frame up.
- **Fix**: propagate an "unpreserved set" over the call graph as a fixpoint:
  `unpreserved(S) = returnRegisters(S) ∪ ⋃ unpreserved(ordinary callees)`.
  Call sites to S clobber `unpreserved(S)` (live values forbidden there,
  spilling instead of saving), and multi-return boundaries stop contributing
  to the caller's save set. Depends only on signatures and the call graph,
  not on allocation results, so one fixpoint pass before allocation suffices.
- **Where**: new pass next to the call-graph analysis in
  `StackFrameLayout.kt`, which already computes call sites per caller,
  indirect callers, dispatch targets and SCCs (recursion handling);
  `M68kRegisterAllocator` consumes the result.
- Gates: `noframe` callees, address-taken/indirect-called subroutines
  (conservative: keep the saves), same gates as the re-entrancy check.
- **Benefit**: removes up to three `movem` registers per invocation in every
  intermediate caller of a multi-return subroutine; measured cost of the
  current conservative behavior is small (~8 bytes, ~48 cycles per
  invocation, zero for callers already using d2-d6), hence low priority.
- **Effort**: medium.

## Tier 5 - Bigger structural work (months)

### 5.1 Better D0 reload cache
- Extend cache validity analysis across more opcodes and branch targets;
  currently invalidated conservatively.
- **Effort**: medium-high.

### 5.2 Dead store / dead variable elimination at IR level for m68k
- Tighten `UnusedCodeRemover` / `VregRenumber` for m68k-specific spill patterns.
- **Effort**: medium.

### 5.3 Pointer-indexed array access: keep index + scale in the IR memory reference [DONE]
- **Done.** `MemoryReference.IndirectIndexed` combines a pointer base register
  with a scaled index register and displacement, e.g. `loadi.w r1.w,[r2.p+4+r3.w*2]`.
  `LOADI`/`STOREI` (and the extending/zero indirect forms) accept it, and the
  IR text codec, register-use accounting, `mapRegisters`, peephole safety checks
  and VM interpreter handle it.
- The IR generator keeps pointer indexing in this shape on 32-bit-pointer
  targets (m68k and virtual), eliminating the separate scale and `ADDR`
  instructions; 6502 still computes the address first. m68k emits scaled
  indexed addressing on 68020+, manual index scaling on 68000, and folds large
  displacements into the base pointer when the addressing mode cannot encode
  them. This covers pointer-indexed loads/stores and pointer-indexed struct
  fields.
- Tests: `TestStructuredOperands`, `TestInstructions`, `TestIRTextCodec`,
  `TestVm`, and `TestInstructionSelectionOptimizations` (68020 scaled,
  allocated registers, 68000 manual scaling/large offset, float).

### 5.5 Pre-decrement load/store: `LOADP_DEC` / `STOREP_DEC` [DONE]
- **Done.** `LOADP_DEC`/`STOREP_DEC` are in the IR schema, IR text codec,
  VM, m68k (lowering to `-(a0)`), new6502 (decrement plus indirect
  access), and the IR peephole optimizer (`fusePointerPreDec`, matching
  `decm`/`subim` decrements plus the access).
- Tests: `TestVm` ("vm execution: LOADP_DEC/STOREP_DEC pre-decrement the
  pointer before the access"), `TestIRPeepholeOpt` pointer pre-decrement
  fusion cases, and `TestM68k` ("pointer pre-decrement fuses to -(a0)
  on qemu68k", "typed word pointer pre-decrement fuses subim to -(a0)
  on qemu68k").

### 5.4 Memory-based multi-value return convention [low priority]
- **Problem**: multi-return subroutines return their values in d0, d1, d2, ...
  (fp0.. for floats). Values beyond d1 land in callee-saved pool registers, so
  the callee clobbers them, forcing callers to save/restore them and the
  allocator to force-spill every transfer temporary (see 4.6 for the
  propagation alternative).
- **Fix**: return multi-values through a caller-provided result area instead
  (hidden pointer argument, e.g. in a0, pointing at caller frame slots). The
  callee writes results to memory directly: no d2+ clobber, no caller saves,
  and today's d-register -> memory force-spill round trip disappears.
- Scope/gate: changes the ABI of every multi-return signature. Touches
  `returnsWhatWhere` (`AstStatements.kt`), `AssignmentGen` (LOADHR captures
  become memory reads), `IRCodeGen` (STOREHR emission for `return a, b, ...`
  and multi-value forwarding), `ExpressionGen` (call-site result slots), the
  6502 convention is unaffected but the shared code paths are. Re-entrancy is
  preserved because the result area lives in the caller's frame.
- **Effort**: large; supersedes 4.6 if ever done (4.6 becomes unnecessary).

### 5.6 Register argument passing [DONE]
- **Status**: implemented for framed normal `sub` routines. Up to two scalar integer
  parameters use `d0/d1`, two typed pointer parameters use `a0/a1`, two float parameters
  use `fp0/fp1`; remaining or non-promotable parameters stay in the word-packed stack
  area. The callee materializes register arguments into vregs with `LOADHR` at entry.
  `asmsub`/`extsub` parameters keep their explicit annotation-driven registers.
  The original plan and constraints are kept below as the implementation record.
- **Idea**: a deterministic register convention derived from the callee's signature
  (all normal calls are direct and compiled together, so caller and callee derive the same
  split from `IRSubroutine.parameters`): e.g. first integer scalar(s) in D0/D1, first
  pointer(s) in A0/A1, first float(s) in FP0/FP1, rest on stack. This is the m68k
  "register" convention (SAS/C `__regargs`, the AmigaOS library ABI, FPC's `register`
  convention); note that the System V m68k ABI itself passes all arguments on the stack.
  Apply it only where it measurably wins (small scalar signatures).
- **Why not more registers**: `d0/d1/a0/a1/fp0/fp1` are the only registers already dead
  at every call (caller-saved scratch, outside the allocator pool), so using them costs
  no register pressure and no save/restore. More argument registers would have to come
  from the allocatable callee-saved pool (`d2-d6`, `a2-a4`, `a6` on non-Amiga targets,
  `fp2-fp7`; `d7` is the loop counter, `a5` the frame pointer, `a6` the AmigaOS library
  base, `a7` the stack pointer): either the caller spills live values around the call,
  or the callee adds `movem` save/restore, and byte/word arguments occupy a full 32-bit
  register. The count per class is a tunable budget, not a hardware limit; start with
  two per class and measure before raising it.
- **Why it was deferred** (from `ideas/m68k-stack-memory-model.md` section 6.1,
  preserved in `ideas/m68k-frames-followups.md` section 2, then moved to
  `ideas/m68k-register-allocation.md` section 9 before that file was deleted):
  - Its efficiency gain is downstream of a real register allocator. Without one,
    every value lives in the memory `p8_regfile` and D0/D1/A0/A1 are translator
    scratch, so passing an argument "in D0" merely replaces
    `move.l x,-(sp)` with `move.l x,d0` at identical cost while adding
    slot-clobber ordering hazards at the call site.
  - It requires class-dependent argument splitting agreed exactly between caller,
    callee entry, and frame layout; register-passed parameters need mandatory
    copy-in to survive the first scratch clobber, destroying the uniform "all
    parameters at positive offsets" storage model.
  - It doubles the marshalling code paths and the test matrix (scalar, pointer,
    float and arity combinations; Prog8 has no struct-by-value parameters).
  - All-register cannot be absolute: struct-by-value parameters are arbitrarily
    large memory objects with no register representation. The hybrid register
    scheme (called "classic SysV m68k / Mac C ABI" in the old notes, although
    System V m68k itself is all-stack) was previously the recommended starting
    point and was rejected as the baseline, but kept as a follow-up.
- **What already exists**:
  - `CallLocation.HardwareRegister(CallingConventionSlot)` alongside `CallLocation.FrameSlot`
    in `intermediate/src/prog8/intermediate/IRCalls.kt`.
  - Caller lowering in `codeGenM68k/src/prog8/codegen/m68k/InstrControl.kt`:
    `translateCall` / `translateArgument` already load `CallLocation.HardwareRegister`
    arguments into any d/a/fp slot (including immediate forwarding and parallel-move
    scheduling in `scheduleHardwareRegisterMoves`), and caller cleanup after `bsr` only
    counts `FrameSlot` arguments (`pushedSlots` / `totalSize`).
  - Callee side: `Opcode.LOADHR` / `Opcode.STOREHR` in `InstrLoadStore.kt` can load from
    or store to a hardware register slot, and `StackFrameLayout` already has an entry-time
    copy-in mechanism for parameters (`copyInParams`, plus M9 promotion).
  - Register split: `d0/d1/a0/a1/fp0/fp1` are already `CALLER_SAVED` and `RESERVED`
    (`M68kRegisterConvention`), outside the allocator pool (`d2-d6`, `a2-a4`, `a6` on
    non-Amiga targets, `fp2-fp7`), so using them as argument registers costs no allocatable
    registers.
  - `M68kRegisterAllocator` already models fixed-register call boundaries
    (`CallSiteRegisterEffects`) for `asmsub`/library calls, and `M68kAstChecker` rejects
    register annotations on normal `sub` parameters on m68k (only `asmsub` may use them).
- **Implemented by**:
  - `StackFrameLayout.frameableSubroutine()` assigns `paramRegisters` per signature class
    (`PARAM_REGISTER_LIMIT_PER_CLASS = 2`) and computes stack slots/`incomingSize` only
    for stack-passed parameters; eligible register parameters are promoted to vregs and
    get a `LOADHR` prologue. `rewriteCallArgumentLocations()` emits `HardwareRegister` or
    `FrameSlot` locations and guards stack bytes against `incomingSize`.
  - `M68kRegisterAllocator.forwardedCallArgVregs()` and `AsmGen.optimizeCallArguments()`
    handle hardware-register arguments in mixed calls; stack-argument push folding avoids
    vregs also used by hardware arguments.
  - `InstrLoadStore` float `LOADHR` moves directly without clobbering another incoming FP
    register.
  - Tests: register/mixed/pointer/float argument coverage in
    `compiler/test/codegeneration/TestM68k.kt`, mixed-call marshalling in
    `codeGenM68k/test/TestStackFrameEmission.kt`, and constant hardware argument
    forwarding in `codeGenM68k/test/TestM68kRegisterAllocator.kt`.
  - amiga500 example sizes after implementation: `3d` 16956 -> 16868 bytes,
    `beachballs` 21300 -> 21152 bytes.
- **Original implementation plan (historical)**:
  - Convention selection per subroutine signature: which parameters get which registers
    (fixed limits per class, e.g. two integers, two pointers, two floats), derived
    identically by caller and callee.
  - `StackFrameLayout.rewriteCallArgumentLocations()`: currently rewrites every parameter
    to `CallLocation.FrameSlot` and keeps one incoming area. It must split arguments between
    `CallLocation.HardwareRegister` and `FrameSlot`, compute positive offsets and
    `incomingSize` only from the stack-passed parameters, and keep the existing
    caller/callee size guard (`pushedSize == incomingSizeByCallee[callee]`).
  - Subroutine entry: materialize register-passed parameters into the frame slots or static
    cells (simple version; mostly saves the caller's cleanup) or into IR vregs via `LOADHR`
    so the body can keep them in registers. A real win requires the allocator to keep an
    incoming value in a register across its live range without paying more in callee-saved
    `movem` save/restore than it saves; using `d0/d1/a0/a1/fp0/fp1` directly until they are
    clobbered would be a deeper allocator change (they are excluded from the pool and killed
    at every call).
  - Allocator and call-marshalling special cases: `M68kRegisterAllocator.fixedBoundaryEffects()`
    and `CallSiteRegisterEffects` (fixed-register call boundary metadata),
    `forwardedCallArgVregs()` and `AsmGen.optimizeCallArguments()` (immediate forwarding
    currently only applies when all arguments are `HardwareRegister`), M9 promotion, and the
    interaction with multi-return values in `d0..d7`/`fp0..fp7`.
- **Where**: `ExpressionGen.kt` (`StSub` arguments are currently
  `CallLocation.ParameterMemory`, rewritten to `CallLocation.FrameSlot` by
  `StackFrameLayout.rewriteCallArgumentLocations`),
  `codeGenIntermediate/src/prog8/codegen/intermediate/StackFrameLayout.kt` (frame layout and
  call-boundary metadata; invoked from `M68kCodeGenerator.generate()` only for targets with
  `supportsStackFrames`), `codeGenM68k/src/prog8/codegen/m68k/RegisterAllocator.kt`
  (fixed-boundary register effects, immediate-forwarding eligibility),
  `codeGenM68k/src/prog8/codegen/m68k/InstrControl.kt` (`translateCall`,
  `translateArgument`, `scheduleHardwareRegisterMoves`, cleanup),
  `codeGenM68k/src/prog8/codegen/m68k/AsmGen.kt` (`M68kRegisterConvention`,
  `optimizeCallArguments`, `ImmediateCallOptimization`) and
  `codeGenM68k/src/prog8/codegen/m68k/InstrLoadStore.kt` (`LOADHR` / `STOREHR`). The
  original plan says: when this lands, fold immediate forwarding into the call-boundary
  marshalling on allocator liveness and delete `ImmediateCallOptimization` (Stage 2 step 9).
- **Constraints / exclusions**: subroutines whose address is taken or that are called
  indirectly (`on ... call` dispatch tables, interrupt handlers), `%option noframe`, and
  legacy static-parameter subroutines must stay all-stack (or static), because their callers
  are unknown or manage the stack themselves; `StackFrameLayout`'s frameability test already
  excludes address-taken and indirect-call subs. `asmsub`/`extsub` and AmigaOS library calls
  keep their explicit annotation-driven registers. Inline assembly referencing a parameter
  still forces the static-cell `copyInParams` path.
- **Tests and docs to update**:
  `codeGenM68k/test/TestStackFrameEmission.kt`,
  `codeGenM68k/test/TestM68kRegisterAllocator.kt`,
  `codeGenM68k/test/TestInstructionSelectionOptimizations.kt`,
  `compiler/test/codegeneration/TestM68k.kt`,
  `compiler/test/TestCompilerOnExamples.kt` (expected sizes), and
  `docs/source/technical.rst` ("M68K memory model and calling convention"). The written
  `.p8ir` contains whatever `StackFrameLayout` produced, so doing the convention change as a
  backend-only pass after IR generation (like `framePointerOmitted` in `M68kCodeGenerator.kt`)
  is an option if VM compatibility matters.
- **Effort**: medium-high; changes the ABI of every normal subroutine, so caller and callee
  lowering, frame layout, the allocator, tests and `docs/source/technical.rst` all have to
  agree, and the payoff depends on how well the allocator can keep incoming values in
  registers.

## IR peephole: eliminate double pointer reload in `read_le_word`-like patterns [DONE]
- **Done.** `removeRedundantLoads` in `IRPeepholeOptimizer.kt` reuses an earlier
  compatible `LOADM`/`LOADI` result for a later load of the same memory reference
  within a chunk, replacing the second load with a typed `LOADR` (or removing it
  outright when the destination register is the same). Type compatibility (same
  type, or `POINTER` with `LONG` on 4-byte pointers / `WORD` on 2-byte pointers)
  lives in `RegisterPacker.memoryLoadTypesCompatible()`. Only frame-slot or
  named-variable direct loads are deduplicated (not raw absolute addresses);
  memory writes, control flow, side effects, and intervening register or
  memory-reference register definitions are barriers.
- Tests: `TestIRPeepholeOpt` ("redundant LOADM from same symbol becomes LOADR ...",
  "redundant LOADM frame slot into another register becomes LOADR",
  "redundant LOADM into the same register is removed",
  "redundant LOADI from same indirect memory becomes LOADR", plus negative
  compatibility and barrier cases).

## Assembly codegen improvements

### A.6 Frame-slot traffic and the base-pointer clobber [PARTIAL - copy coalescing DONE]
- The six sorting routines contain 112 frame-slot loads and 15 stores; the hot
  ones are reloaded per statement and per loop test.
- Concrete cause: the element address is computed *into* a2, clobbering the
  base pointer a2 already holds, so the base is reloaded (`move.l 10(a5),d6`)
  before every access. Keeping the base in one An and the target in another
  removes the reload.
- The double `loadr.w` (`move.w d3,d2` / `move.w d3,d4` for the same vreg value)
  is fixed by allocator copy coalescing [DONE]: same-class width-compatible
  `LOADR` copies with a dead source share a register, and `AsmOptimizer` drops
  the resulting data self-moves when flags are dead. Amiga1200 example sizes:
  444,676 -> 442,364 bytes (-2,312 across 39/40 files; 1,112 fewer asm lines).
- **Status: PARTIAL.** Copy coalescing is done; the base-pointer clobber and
  remaining frame-slot reloads are STILL TODO. That part is not a peephole pass;
  it requires changes to the m68k code generator's register allocation and
  address computation. Days-to-weeks, risks regressions across all m68k
  programs. Cannot be closed by AsmOptimizer passes alone.

### A.7 Constant indexed store as an immediate [DONE]
- **Done.** `LOAD` immediate definitions feeding `STOREX`/`STOREI` are emitted
  directly as immediate memory stores; the dead `LOAD` is suppressed when the
  register has no other uses. `d1` staging remains for non-constant values.
  A store whose value register is also its index is never folded, so the
  register's defining load survives for the memory reference.
- Tests: `TestInstructionSelectionOptimizations` ("constant indexed store writes the immediate directly (A.7)").

### A.8 Zero-extension directly into the destination register [DONE]
- **Done.** `LOADMZ`/`LOADMS`/`LOADMZL`/`LOADMSL` and the indirect extending
  loads target an allocated data register directly (`moveq #0,dN; move.b M,dN`,
  or load + `ext`), avoiding the `d0` bounce. The `d0` path remains for
  non-data-register destinations and when the destination is the index register.
- Tests: `TestInstructionSelectionOptimizations` ("extending loads target an allocated data register directly (A.8)").

### A.9 Caller-saved temporaries for values dead across calls
- Problem: the allocator only colors into `d2-d6` and `a2-a4`; `d0` and
  `d1` are scratch and are not allocatable. A value that is dead across a
  call can still end up in a callee-saved register, forcing `movem` saves.
  In `examples/test.p8`, `d2` and `d3` are both saved even though neither is
  live across `print_ub`.
- Fix options:
  - allow `d0`/`d1` for vregs whose live range does not cross a call or
    instruction that clobbers them;
  - or shrink `movem` lists based on which callee-saved registers are
    actually live across call boundaries.
- Scope/gate: register allocator change; must respect fixed-register call
  boundaries and reentrancy.
- Benefit: smaller prologues/epilogues and less register pressure.
- Effort: medium-high.

### A.10 Direct push from memory for call arguments [DONE]
- **Done.** Each stack argument whose register is defined by a
  `LOADM`/`LOADX` earlier in the same chunk is pushed directly from
  the memory operand (`move.s source,-(sp)`), and the dead load is suppressed.
  (`LOADI`'s indirect operand is never pushable, so it is not considered.)
  Address/index registers must remain unchanged between the load and the call;
  this includes any other vreg that shares an index register's physical
  register, since the push re-reads that register at the call. Intervening
  memory writes and unsafe forms fall back to the register push.
- Tests: `TestInstructionSelectionOptimizations` ("stack call argument pushes
  directly from memory (A.10)", "all stack call arguments push directly from
  memory (A.10)", "stack call argument is not pushed directly when memory
  changes after the load (A.10)", "stack call argument is not pushed directly
  when the index register is reused before the call (A.10)", "earlier stack
  argument falls back to a register push when a later load reuses its index
  register (A.10)").

### A.11 Target-gate the D6/A6 AmigaOS handling [DONE]
- The `(a6)` D6-write heuristic in `M68kSaveRules.unsavedWrites` is
  target-gated: `AstChecker` skips it on non-Amiga targets, so `qemu68k` does
  not warn on ordinary indirect calls through A6.
- `a6` joins the allocatable address pool on every non-Amiga m68k target
  (`M68kRegisterConvention.reservedRegisters` uses the same Amiga500/Amiga1200
  name check as `AstChecker`'s `isAmiga`), where no OS calls reload it;
  `M68kSaveRules` and the allocator tests enforce that it is saved on those
  targets. It stays reserved on the Amiga targets because asmsub bodies may use
  a6 for OS calls without the compiler knowing.
- Tests: `TestM68kRegisterAllocator` ("a6 joins the address pool on qemu68k but
  stays reserved on Amiga"), `TestInstructionSelectionOptimizations` ("a6 is
  allocatable on qemu68k (A.11)"), `TestM68kSaveRules`.

### A.12 Constant stack call arguments pushed as immediates [DONE]
- **Done.** A stack argument whose source register is defined by a `LOAD`
  immediate in the same chunk (and not used elsewhere in the subroutine) is
  pushed directly: `move.w/l/b #imm,-(sp)` or `pea symbol`, and the staging
  `LOAD` is suppressed. Only profitable cases are folded: byte immediates other
  than zero, and word/long/pointer immediates outside the signed 8-bit range
  where the load would use `moveq` (which is already smaller). Symbol addresses
  of pointer/long arguments use `pea`, which is at least as small as the
  staged form.
- This uses the same dead-load suppression path as A.10 and is disabled when
  the subroutine contains inline assembly that can read virtual registers.
- Tests: `TestInstructionSelectionOptimizations` ("constant stack call arguments
  are pushed as immediates", "small constant stack call arguments keep the
  moveq form", "constant stack call argument keeps its load when the register
  is used elsewhere").

### A.13 Optimizer liveness/flag soundness audit after copy coalescing [DONE]
- **Done (2026-12).** A sweep of every liveness, kill and flag check in
  `AsmOptimizer` for the "dst == reg means overwritten" and flag-reader
  assumptions that copy coalescing made dangerous (self-moves became common).
  Eight holes found and fixed:
  - `optimizeRedundantLea`: `(a0)+`/`-(a0)` postincrement/predecrement side
    effects were invisible after parenthesised-operand stripping, so a second
    `lea base,a0` after an unrolled block copy could be wrongly dropped.
  - `provenDeadAfter` / `registerUnreadBeforeRedefinition`: return instructions
    treated all data/FP registers as dead, although `m68kReturnRegisters` maps
    multi-value returns onto d0/d1/... and fp0/fp1/... Both scans now use a
    `RegCoverage` model: at `rts` a register counts as unread only once every
    byte the dropped write changed has been overwritten by a later write
    (required coverage is passed per call site: the dropped move's size for the
    staging folds, WORD for the zero-extend writeback, FULL elsewhere).
  - `registerUnreadBeforeRedefinition`: crossing a `bsr`/`jsr` is now only
    allowed once the changed bytes are covered, because the callee may read the
    register - ordinary callees preserve it, but asmsub/extsub contracts can
    declare any hardware register as an argument slot (`@D2`, `@A2`, ...).
  - `optimizeStagedAddCollapse`: any instruction with dst == reg counted as a
    full redefinition; read-modify-writes (`not.l`, `swap`), partial writes and
    1-operand ops now count as reads (redefinition requires a full, non-reading
    long write).
  - `optimizePeaForStackArgs`: Scc and `move sr,dN` lines between the removed
    move and the push now abort the fold (they read the removed move's flags).
  - `zeroExtendFlagDecision`: Scc flag readers misclassified as flag-opaque.
  - `optimizeConstOperateFold`: `clr.w`/`clr.b` no longer count as a kill for a
    full-long written value (only `clr.l` covers every byte).
  - `optimizeMoveqWordForm`: neither a control transfer nor a label acts as a
    safe scan boundary any more - on a taken path, and on the fall-through into
    a labelled instruction, a longword read of the register before a full
    rewrite would observe the `move.w #N` vs `moveq #N` upper-word difference.
    The upper-word read check also covers size-less 32-bit ops (`exg`, `swap`,
    `btst`) and `.s`-suffixed FPU ops (which read all 32 bits), not just
    `.l`-suffixed instructions. Exception: a `bsr`/`jsr` in the scan is safe
    for d0/d1, the caller-saved integer argument registers - the callee reads
    the argument at its declared width (the setup move's width) and nothing
    else can read the pre-call upper word. (Tail calls lose this: the earlier
    `bsr L / rts` -> `bra L` conversion is indistinguishable from a local
    branch, so `bra` stays unsafe.) This hole was live in the
    corpus: blitcop/gfxdemo rewrote `move.w #65535,d2` to `moveq #-1,d2`
    across a `bsr`.
- Measured cost on the full amiga example corpus: a500 +428 bytes, a1200
  +416 bytes (-4/-5 asm lines; the stricter rts/call rules block the moveq-word
  rewrites at block boundaries while the coverage rule unlocks folds the old
  mention-based scan rejected).
- Known conservative leftovers: the moveq-word scan rejects rewrites whose
  block ends at a label or control transfer even when every successor fully
  rewrites the register first (a branch-aware walk could recover those);
  `movem.l (sp)+,dN` pops are not recognised as full non-reading writes by the
  coverage helpers; `flagsDeadAfter` still assumes calls clobber the CCR for
  the legacy peepholes (staged-add collapse/pair, pea folding) - deliberate:
  flags are undefined across calls in the m68k ABI, compiler-emitted callees
  never read incoming flags, and requiring calls to be flag barriers would
  disable the pea fold entirely (every push is followed by its call). Only the
  self-move scan uses the stricter `flagsDeadForSelfMoveAfter` variant. Both
  leftovers are missed-optimization only.
- Tests: the "optimizer regression audit" block at the end of
  `TestInstructionSelectionOptimizations`, plus the coverage tests next to the
  zero-extend and pea sections.

## Decisions (won't do)

- 4.7 Avoid fixed A5 frame slots for simple locals - rejected. The peephole
  version miscompiled and saved only ~3 move pairs; the full vreg-based
  solution is the only viable path and is not pursued.
- Frame-pointer omission Phase 2 (movem save-size tracking) - rejected; Phase 1
  covers the bulk of leaf helpers.
