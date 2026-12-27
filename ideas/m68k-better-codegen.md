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

### A.6 Frame-slot traffic and the base-pointer clobber [STILL TODO - high complexity]
- The six sorting routines contain 112 frame-slot loads and 15 stores; the hot
  ones are reloaded per statement and per loop test.
- Concrete cause: the element address is computed *into* a2, clobbering the
  base pointer a2 already holds, so the base is reloaded (`move.l 10(a5),d6`)
  before every access. Keeping the base in one An and the target in another
  removes the reload.
- Also: the double `loadr.w` (`move.w d3,d2` / `move.w d3,d4` for the same
  vreg value) needs copy coalescing in the allocator.
- **Status: STILL TODO.** Not a peephole pass. Requires changes to the m68k
  code generator's register allocation and address computation. Days-to-weeks,
  risks regressions across all m68k programs. Cannot be closed by AsmOptimizer
  passes alone.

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

## Decisions (won't do)

- 4.7 Avoid fixed A5 frame slots for simple locals - rejected. The peephole
  version miscompiled and saved only ~3 move pairs; the full vreg-based
  solution is the only viable path and is not pursued.
- Frame-pointer omission Phase 2 (movem save-size tracking) - rejected; Phase 1
  covers the bulk of leaf helpers.
