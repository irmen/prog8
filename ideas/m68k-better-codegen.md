# M68k Codegen Quality Improvements (open items)

This file tracks open items and rejected approaches. Completed work and its
implementation notes have been removed. Items are ordered roughly by complexity
and impact.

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

### 4.2 Reduce default static register-file traffic
- Allocator spills already use A5 frame slots (`M68kCodeGenerator.kt`,
  `appendSpillSlotsToFrame`). This item concerns non-spilled vregs that still use
  the flat `p8_regfile` in non-reentrant subroutines (`AsmGen.kt:405-408`).
- Promote more eligible vregs into CPU registers or per-activation frame slots,
  while retaining the regfile for state that must remain static. This overlaps
  with 4.1 and should be planned together.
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

### 5.3 Memory-based multi-value return convention [low priority]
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

## Assembly codegen improvements

### A.6 Frame-slot traffic and the base-pointer clobber
- The six sorting routines contain 112 frame-slot loads and 15 stores; the hot
  ones are reloaded per statement and per loop test.
- Concrete cause: the element address is computed *into* a2, clobbering the
  base pointer a2 already holds, so the base is reloaded (`move.l 10(a5),d6`)
  before every access. Keeping the base in one An and the target in another
  removes the reload.
- Open work: change register allocation and address computation to keep the
  base pointer live separately from the element address. This is not a
  peephole-only fix and carries regression risk across m68k programs.

### A.7 Caller-saved temporaries for values dead across calls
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

## Decisions (won't do)

- 4.7 Avoid fixed A5 frame slots for simple locals - rejected. The peephole
  version miscompiled and saved only ~3 move pairs; the full vreg-based
  solution is the only viable path and is not pursued.
- Frame-pointer omission Phase 2 (movem save-size tracking) - rejected as a
  low-impact follow-up.
