# Free Pascal m68k codegen vs Prog8 m68k codegen

Comparison of Free Pascal's m68k code generation with Prog8's current m68k pipeline,
and a list of FPC techniques that could be applied to Prog8.
FPC sources inspected from the local clone at `~/Projects/FreePascal`
(commit `c5e14238`); Prog8 sources from `/home/irmen/Projects/prog8`.

This is a qualitative, source-level comparison of implemented mechanisms, not a
benchmark. No matched programs were compiled with both compilers to compare code
size, speed, or runtime behavior. FPC results also depend on target system, CPU/FPU,
optimization settings, and calling convention; the feature inventory below should
not be read as a general ranking of generated code quality.

## Bottom line

FPC and Prog8 already share the same underlying m68k register roles. The significant
differences are:

- **FPC's default Pascal `register` convention uses argument registers**: eligible integer,
  pointer, and hardware-FPU arguments use separate pools (`D0/D1`, `A0/A1`, and
  `FP0/FP1`); other arguments go on the stack. This is not the System V m68k ABI or a
  description of FPC's `cdecl` interoperability convention. Prog8 uses all-stack
  word-packed arguments for normal `sub` calls; only `asmsub`/`extsub` use fixed hardware
  registers.
- **FPC's allocator has more advanced allocation mechanisms**: Chaitin-Briggs-style graph
  coloring over its allocatable register classes, with move coalescing, spill costs, and
  spill-to-operand rewriting. Prog8 has a greedy allocator limited to the callee-saved
  pool (`d2-d6`, `a2-a4`, `a6` only on non-Amiga targets, `fp2-fp7`). This describes
  algorithmic capabilities, not measured output quality.
- **FPC has deeper AST/CFG optimizers**: DFA liveness, cross-block constant propagation,
  loop induction strength reduction, tail-recursion elimination, loop unrolling,
  tree-level CSE, dead-store elimination.
- **Prog8 has several m68k-specific mechanisms not mirrored in the same way by FPC**:
  `IRLoopChunk` -> `dbra d7` for ordinary counted loops, a restricted frame-pointer
  omission case on the 68000 as well as 68020, whole-program re-entrancy analysis,
  per-activation vreg slots, M9 promotion, zero-clear coalescing, and 26 named m68k
  assembly rewrite helpers.

The most interesting borrowable items are ranked at the end.

---

## 1. Pipeline comparison

| Aspect | Free Pascal (m68k) | Prog8 (m68k) |
|---|---|---|
| Front end | Typed Pascal AST, many AST passes | Compiler AST -> Simple AST -> IR (`codeGenIntermediate`) |
| Optimizers | AST passes (`optcall`, `optconstprop`, `optcse`, `optloop`, `optdeadstore`, `opttail`, ...), WPO feedback | AST passes (`ConstantFoldingOptimizer`, `Inliner`, `StatementOptimizer`, `UnusedCodeRemover`), `IRPeepholeOptimizer` (20 distinct code-chunk rewrites plus loop-counter optimization), `IRUnusedCodeRemover` |
| Codegen | Node codegen -> HLCG -> low-level `cg68k` -> assembly list | IR -> `M68kCodeGenerator` -> M68k-specific `StackFrameLayout`, `M68kRegisterAllocator`, `AsmGen` |
| Register allocation | Generic `rgobj.pas` graph coloring with m68k hooks in `rgcpu.pas`, all register classes | `M68kRegisterAllocator` greedy coloring with `LOADR` copy coalescing, callee-saved pool only |
| Assembly optimization | Four-phase `TAOptObj` peephole framework, m68k passes in `aoptcpu.pas` | `AsmOptimizer.kt`, 26 named m68k rewrite helpers; most run in a fixpoint loop |
| Assembler | GNU `as` or `vasm` (`ag68kgas.pas`, `ag68kvasm.pas`) | `vasm` only (`vasmm68k_mot`) |
| Optimization control | `-O1`..`-O4`, `-Os`, `-Oo<switch>`, WPO `-Ow`/`-OW` | `-optimize` on/off (`-noopt`) |

FPC's pipeline for one routine is: AST optimization (`TransformNodeTree`
at `compiler/psub.pas:1198-1337`) -> `pass_2` code generation -> register allocation
(`psub.pas:2284`) -> assembly peephole optimizer (`psub.pas:2368`) -> assembler text
writer. Prog8's m68k pipeline is: `IRCodeGen` -> `IRPeepholeOptimizer` and
`IRUnusedCodeRemover` -> `VregRenumber` -> baseline allocation + `StackFrameLayout` ->
post-promotion CSE -> final allocation + spill slots -> frame-pointer-omission marking ->
`AsmGen` -> `AsmOptimizer` -> vasm.

FPC exposes many fine-grained optimization switches
(`compiler/globtype.pas:369-392`, parsed in `compiler/options.pas:3467-3544`) whereas
Prog8 has a single `options.optimize` toggle.

---

## 2. Calling convention and parameter passing

### Free Pascal

The default calling convention on m68k is `register`
(`compiler/globtype.pas:727-729`: `pocall_default = pocall_register`). The register
pools are in `compiler/m68k/cpupara.pas`:

```pascal
intparasupregs   : array[0..1] of tsuperregister = (RS_D0,RS_D1);
addrparasupregs  : array[0..1] of tsuperregister = (RS_A0,RS_A1);
floatparasupregs : array[0..1] of tsuperregister = (RS_FP0,RS_FP1);
```

(`cpupara.pas:76-79`)

This is FPC's default Pascal calling convention, not the System V m68k ABI. FPC
uses other conventions, including `cdecl`, for foreign-function interoperability;
their argument and return locations can differ.

`create_register_paraloc_info()` (`cpupara.pas:445-637`) works in two passes:

- Pass 1 walks parameters left-to-right and assigns:
  - floating point (`R_FPUREGISTER`) to `fp0/fp1` if available, represented in FPU
    registers, and not passed by address,
  - integer to `d0/d1` and pointer/address to `a0/a1`,
  - only if the value is at most `sizeof(aint)` (4 bytes) and is not a by-value
    record/array or 64-bit value.
- Pass 2 places all unassigned parameters on the stack.

`first_parm_offset` is 8 on all m68k targets, so the first stack parameter is at
`8(FP)` (`0(FP)` = saved frame pointer, `4(FP)` = return address).
Stack parameters are laid out in declaration order from `8(FP)` upwards; the caller pushes
them in reverse order (`ncal.pas:5214-5235`).
`stackalign` is 2 on Amiga/Atari/MacOS/QL/Human68k and 4 on Linux/AROS/NetBSD/embedded
(`compiler/systems/i_amiga.pas:91-93`, `i_linux.pas:239-241`, etc.).
Sub-word stack values are placed at the high-address end of their slot
(`cpupara.pas:433-435, 574-577, 619-621`), reflecting big-endian 68k alignment.

For the default `register` convention, returns (`cpupara.pas:209-302`) are a 32-bit
integer/pointer in `d0`, 64-bit integer in `d0/d1`, hardware float in `fp0`, and larger
records via a hidden pointer. Return locations can differ for other calling
conventions and targets; for example, some Linux/Palmos `cdecl`/`cppdecl` pointer-like
results use `a0` (with backend handling that also copies the result to `d0`).

Stack cleanup (`cgcpu.pas:1949-2048`): for `pocall_register` and `stdcall`, the
**callee** removes stack arguments: `RTD #parasize` when supported (68020+), otherwise the
68000 path saves the return address in `A1`, adjusts `SP`, and `JMP (A1)`.
`cdecl`/`cppdecl`/`syscall` are caller-cleanup (`options.pas:6076-6082`).
Prog8 uses caller cleanup.

`asmsub`/`extsub` and Amiga syscalls use explicit register annotations; FPC has
`vo_has_explicit_paraloc` for those.

### Prog8

Normal Prog8 subroutines use the all-stack word-packed convention:

- `incomingSlotSize()` in `intermediate/src/prog8/intermediate/IRProgram.kt:23-28`:
  byte/word -> 2-byte slot, float/long/pointer -> 4-byte slot.
- `StackFrameLayout.kt:428-438`: parameters are assigned in reverse order, so the rightmost
  parameter is at `8(a5)` and the first parameter is at the highest offset.
- `StackFrameLayout.rewriteCallArgumentLocations()` (`StackFrameLayout.kt:1164-1208`)
  rewrites every normal call argument from `ParameterMemory` to
  `CallLocation.FrameSlot(offset)` and enforces agreement:

```kotlin
val pushedSize = site.arguments.sumOf { incomingSlotSize(it.source.type, target) }
require(pushedSize == incomingSizeByCallee[callee]) { ... }
```

- Caller cleanup is emitted after each `bsr` in `InstrControl.kt:999-1013`
  (`addq.l #N,sp` or `lea N(sp),sp`).
- `asmsub`/`extsub` parameters use `CallLocation.HardwareRegister` and annotations like
  `@D0`, `@A0`, `@FP0`; `M68kAstChecker.kt:96-103` rejects register annotations on normal
  `sub` parameters.

Concrete example: compiling this with `-target amiga500`:

```prog8
sub add(ubyte a, ubyte b) -> ubyte {
    return a + b
}
```

produced:

```asm
p8b_main.p8s_add:
; stack frame: 0 bytes of locals, 4 bytes of arguments
    link  a5,#0
    movem.l  d2-d3,-(sp)
    move.b  10(a5),d2
    move.b  8(a5),d3
    add.b  d3,d2
    move.b  d2,d0
    movem.l  (sp)+,d2-d3
    unlk  a5
    rts
...
    move.b  #3,-(sp)        ; a (note: pushed as a word)
    move.b  #4,-(sp)        ; b (note: pushed as a word)
    bsr  p8b_main.p8s_add
    addq.l  #4,sp
```

with allocator output:

```text
m68k register allocation: 6 subs, 76 vregs, 166/166 refs (100.0% residency), spills=0 (0 vregs, demand 0)
```

Even with 100% resident allocation, the tiny `add` pays a stack argument area, a
`link`/`unlk`, `movem.l d2-d3` save/restore, two stack reads, two stack pushes and
`addq.l #4,sp`. With FPC's `register` convention, `a` and `b` arrive in `d0` and `d1`,
and there is no incoming stack area. The callee may still save whatever callee-saved
registers its allocator picks.

FPC's `cpupara.pas` was the design model for Prog8's plan item 5.6, which is now
implemented: parameter locations are derived from the same signature for caller and
callee, and a size guard verifies stack argument agreement.

---

## 3. Register allocation

### Free Pascal

- **Generic graph coloring**: `compiler/rgobj.pas`, class `trgobj`. It is a
  Chaitin-Briggs style allocator with worklists (`make_work_list`, `simplify`,
  `coalesce`, `freeze`, `select_spill`, `assign_colours`, `spill_registers`) and move
  coalescing (`adjacent_ok`, `conservative`, `combine`, `set_alias`).
- **Separate allocators per register class**: `tcg68k.init_register_allocators()`
  (`cgcpu.pas:252-280`) registers integer `d0..d7`, address `a0..a6` (minus frame pointer
  or PIC register when applicable), and FPU `fp0..fp7`.
- FPC allocates caller-saved `d0/d1/a0/a1/fp0/fp1` for short-lived values and keeps
  values that cross calls in callee-saved registers. Volatile sets are in
  `cpubase.pas:101-103` and `cpupara.pas:82-126`; callee-saved are `d2-d7`, `a2-a6`,
  `fp2-fp7`.
- **Spill handling**: `rgcpu.pas` implements m68k-specific spill rewriting:
  - `do_spill_replace()` (`rgcpu.pas:124-187`) folds a spill load/store directly into an
    instruction operand for `TST`, `CLR`, `MOVE`, `ADD`, `SUB`, `AND`, `OR`, `CMP`,
    `ADDQ`, `SUBQ`, `MOV3Q`, with big-endian sub-size offset adjustments (`+3` for byte,
    `+2` for word).
  - `do_spill_read()` / `do_spill_written()` (`rgcpu.pas:57-121`) materialize large
    offsets (> 32767) via `base + index` when the CPU lacks 32-bit based displacement.
  - `add_cpu_interferences()` (`rgcpu.pas:189-208`) forces operands 1 and 2 of 3-operand
    `DIVUL/DIVSL/REMU/REMS` to be different registers.
  - `aasmcpu.pas:625-696` classifies operand read/write/read-write roles, driving both
    spilling and peephole register liveness.
- **Execution weights**: `optutils.CalcExecutionWeights()` (`optutils.pas:446-489`)
  estimates loop bodies x8, `if` branches /2, `case` branches divided by label count;
  `pass_2.pas:203-207` passes this into codegen and `cgobj.pas:889` uses it in allocation
  decisions.

### Prog8

`codeGenM68k/src/prog8/codegen/m68k/RegisterAllocator.kt`:

- Intraprocedural chunk-granular liveness (`allocateSubroutine`, lines 206-480) and
  instruction-granular interference cliques within chunks.
- Greedy coloring in descending interference degree (around lines 447-459), biased toward
  an already-colored copy partner's register. Coalescing handles same-class,
  width-compatible `LOADR` copies whose source dies at the copy; the dead-source copy
  pair edge is omitted from interference. AsmOptimizer drops the resulting data self-moves
  when flags are proven dead without crossing calls or returns.
- Only the callee-saved pool: `d2-d6`, `a2-a4` (`a6` only on non-Amiga targets),
  `fp2-fp7` (`AsmGen.kt:28-30`, `RegisterAllocator.kt:56-60`). `d0/d1/a0/a1/fp0/fp1` are
  reserved scratch (`M68kRegisterConvention.CALLER_SAVED`, `AsmGen.kt:39`); `d7` is the
  loop counter, `a5` frame pointer, `a6` Amiga library base on Amiga targets, `a7` stack
  pointer (`AsmGen.kt:41-45`).
- Hints for `PREFER_ADDRESS`, return-value class pinning, fixed-register call-boundary
  metadata (`fixedBoundaryEffects`, lines 87-113), and immediate-call-argument forwarding.
- Limits: no caller-saved registers in the pool, no general Chaitin-Briggs coalescing
  beyond dead-source `LOADR` pairs, no spill-cost model, no recoloring, no live-range
  splitting, and no spill-to-operand rewriting (an uncolored vreg stays in its frame slot
  or static regfile).
- Spill slots are appended to the A5 frame by `appendSpillSlotsToFrame()` in
  `M68kCodeGenerator.kt:125-168`.

### Concrete allocator ideas for Prog8

1. **Add caller-saved registers to the allocator pool** for values whose live range does
   not cross a call or fixed-register boundary. This is probably the highest-value
   allocator change: small leaf functions and expression temporaries would use
   `d0/d1/a0/a1/fp0/fp1` without `movem` save/restore. It requires modeling ordinary calls
   as defining `CALLER_SAVED` (currently `fixedBoundaryEffects()` returns `null` for
   ordinary Prog8 calls because the pool excludes them), plus accounting for the `d0` cache,
   scratch registers and call argument registers. FPC's per-class allocator is a working
   reference.
2. **Move coalescing** for `LOAD`/`STOREM`/`LOADR` chains. **Done for `LOADR`**:
   same-class width-compatible copies with a dead source are coalesced via biased coloring,
   and the resulting flag-dead data self-moves are removed in `AsmOptimizer`. Amiga1200
   example sizes: 444,676 -> 442,364 bytes (-2,312 across 39/40 files), with 1,112 fewer
   asm instruction lines. `LOAD`/`STOREM` chain coalescing is not separately implemented.
3. **Spill-cost / execution-weight heuristic** (loop x8, branch /2) for coloring and spill
   selection.
4. **Spill operand folding** in `AsmGen`: FPC's `do_spill_replace` allowed-opcode list is
   a useful checklist; Prog8 already has direct-data-register and direct-memory helpers in
   `AsmGen.kt` (`directDataDst`, `directDataSrc`, `directDataPair`, `directDataMove`).
5. **Keep the m68k-specific fixed-boundary handling**, but consider propagating
   "unpreserved register" information across calls to reduce over-saving (open item 4.6).

---

## 4. Instruction selection and m68k-specific techniques

| Technique | FPC | Prog8 status |
|---|---|---|
| Register-based arguments | Default `pocall_register`, `cpupara.pas:76-79, 445-637` | Implemented for framed normal `sub`: up to 2 integers in `d0/d1`, 2 typed pointers in `a0/a1`, 2 floats in `fp0/fp1`, rest on stack (`StackFrameLayout.kt`). `asmsub`/`extsub` keep annotation-driven registers. |
| Constant multiply by shift/add/sub | `optimize_const_mul_to_shift_sub_add()` (`cgcpu.pas:2429-2489`): popcount-based sum or `(x << k) - sum`, op budget **5** on 68000 | `MultiplyByConstant.kt`: same signed power-of-two recipe search, but `maxTerms` **3** on M68000 and **2** on M68020 (`MultiplyByConstant.kt:25-29`). Only WORD/BYTE and 68020 LONG use it; M68000 LONG constant multiplies bypass it and always call the software helper (`InstrArithmetic.kt:457-462`). Wiring it into the M68000 LONG path is the bigger win; 4-5 terms only adds a recipe for 1,000,000 in the examples (see section 7 item 6). |
| Shift by 16 special cases | `SHL 16`: `swap` + `clr.w`; `SHR 16`: `clr.w` + `swap`; `SAR 16`: `swap` + `ext.l`; `ROL/ROR 16`: `swap` (`cgcpu.pas:1289-1305`) | Only `lsl.l #16` (`InstrBitwise.kt:278-280, 289-293`). Other shift-by-16 forms and rotates are not special-cased. |
| Immediate shifts 9..15 | Split into two immediate shifts: 8 then `a-8`, same code size but avoids a scratch register (`cgcpu.pas:1311-1318`) | Done in `InstrBitwise.shiftRegister` for both direct-register and d0 paths; no `d1` count load. Compiled example sizes are unchanged (the old `moveq`/`move.w` + register-shift pair has the same size as two immediate shifts). |
| `CMP #0,<ea>` -> `TST` | `aoptcpu.pas:576-590`, `n68kadd.pas:515-539` | Already done: `AsmOptimizer.optimizeCmpZeroToTst` (`AsmOptimizer.kt:858-886`), `IRPeepholeOptimizer.removeNeedlessCompares` (`398-421`). |
| `FCMP #0.0,<ea>` -> `FTST` | `aoptcpu.pas:591-603` | Not applicable as an asm peephole on generated code: `fcomp` lowers to `fmovecr #$0f` (0.0) plus `fcmp reg,reg`, never `fcmp #0.0`; a separate codegen-level zero-compare -> `ftst` optimization could be considered. |
| `CLR.L Dx` -> `MOVEQ #0,Dx` on 68000 | `aoptcpu.pas:542-554` | Handled at the source: codegen never emits `clr.l dN` (`LOAD 0` uses `moveq` for data registers, `suba` for address registers, `clr` only for memory), and the embedded/library asm full-register clears now use `moveq #0,dN`. No asm peephole needed. |
| `MOVEA #0,Ax` -> `SUBA.L Ax,Ax` | `aoptcpu.pas:531-540` | Not needed as a peephole: `LOAD 0` emits `suba` for address-register destinations, and vasm itself rewrites `movea #0,An` to `suba.l An,An`; 0 occurrences in the examples. |
| `LEA 0(Ax),Ax` removal | `aoptcpu.pas:390-407` | Not needed: codegen does not emit self-`lea`, and vasm removes it; 0 occurrences. |
| Double `AND` fold | `TryToFoldDoubleAND` (`aoptcpu.pas:225-245`) | Not needed at asm level for generated code: IR `removeUselessArithmetic` folds adjacent same-target/type `AND` immediates; 0 consecutive same-register pairs in the examples. |
| `JSR; RTS` -> `JMP` | `aoptcpu.pas:555-574` (requires `-O4`) | Already done: `AsmOptimizer.optimizeTailCall` (`AsmOptimizer.kt:1135-1168`), plus IR-level tail jump rewriting in `StackFrameLayout.rewriteOutgoingJumps`. |
| `LEA -4N(SP),SP; MOVEM` -> predecrement `MOVEM` | `aoptcpu.pas:390-429` | Not applicable in the same form: Prog8 emits `movem.l regs,-(sp)` directly (`AsmGen.kt:450-459`). |
| `Scc` + `NEG.B`/`AND #1` | `g_flags2reg()` (`cgcpu.pas:1742-1776`): `Scc` writes 0xFF, then `NEG.B` for byte or `AND #1` for larger sizes | Prog8 materializes most boolean expressions through explicit branches (`InstrBranch.kt`); only `SGN` uses `smi`. A flag-to-boolean sequence could be compact. |
| Unsigned int -> float | 2^52 magic trick (`$43300000`, subtract `1 shl 52`) in `n68kcnv.pas:148-176` | Not compared directly; relevant only if Prog8 adds soft/unsigned FPU conversions. |
| Inline memory copy | `g_concatcopy()` (`cgcpu.pas:1780-1884`): 1/2/4-byte fast path, alignment-aware `MOVE.L (src)+,(dst)+` loop with `DBRA`, byte fallback for unaligned 68000/010 | Prog8 has `sys.memcopy` inline lowering with alignment/evenness-based long/word/byte copies, thresholds 64/32/16, unroll limit 5 and `dbra` (`InstrControl.kt:1024-1105`). Comparable. |
| Index scaling / address normalization | `fixref()` (`cgcpu.pas:430-568`), `update_reference_reg_mul()` (`n68kmem.pas:65-135`), unsigned index zero-extension, scale factors 2/4/8 on 68020+ | Prog8 has `resolveMemory`/`resolveMemoryBase` (`AsmGen.kt:834-1034`) with 68020 scaled EA, manual 68000 scaling and unsigned index zero-extension. Comparable. |
| `LINK` localsize alignment | 4-byte (`cgcpu.pas:1928`) | 2-byte (`StackFrameLayout` rounds `frameSize` to even); 68000 only needs word alignment. |
| Frame-pointer elimination | Only when `CPUM68K_HAS_BASEDISP` (68020+), `psub.pas:1104-1106` | Prog8 can omit `link`/`unlk` on both 68000 and 68020 in a restricted case: framed subs with incoming stack arguments but no locals, spills, callee-saved registers, A5 references, or stack operations (`M68kCodeGenerator.kt:74-90`). This establishes a 68000 capability, not broader FPO superiority. |
| Counted loops with `DBRA` | Only in `g_concatcopy`; ordinary Pascal `for` loops are converted to while loops in `nflw.pas:1061-1080` and compared each iteration | `IRLoopChunk` -> `dbra d7` with nested loop-counter save/restore (`AsmGen.kt:1339-1384`). Prog8 is ahead here. |
| Callee stack cleanup | `RTD #N` on 68020+, `A1`/`ADD`/`LEA`/`JMP` on 68000 (`cgcpu.pas:1949-2048`) | Caller cleanup (`InstrControl.kt:999-1013`). Tradeoff: FPC saves one cleanup instruction per call; Prog8's approach avoids callee-side epilogue variants and supports variable argument areas. |

`a_load_const_reg` (`cgcpu.pas:658-723`) also uses `MOVEQ` for signed 8-bit constants,
`MOVEA.W` for signed 16-bit address constants, `CLR.L` for zero data regs, and `MOV3Q` on
ColdFire. Prog8 has similar fast paths in `InstrLoadStore.kt` and
`AsmOptimizer.optimizeMoveqLongForm`/`optimizeMoveqWordForm`.

---

## 5. AST/IR optimization passes worth borrowing

1. **Cross-chunk dead-store elimination with CFG liveness** (`optdfa.pas`,
   `optdeadstore.pas`):
   - FPC builds `toptinfo` with `def/use/life/defsum/usesum` (`optbase.pas:36-50`),
     explicit successors (`optutils.pas:221-415`) including loop back edges, and iterates
     `life = (succ.life - def) + use` (`optdfa.pas:295-312`).
   - `optdeadstore.pas:49-107` removes assignments whose target is not in the successor's
     `life` set.
   - Prog8 has `removeDeadStores()` (`IRPeepholeOptimizer.kt:1757-1816`), but it is
     intra-chunk only. A CFG-level version could remove stores across chunk boundaries,
     especially after M9 promotion and frame rewrites.

2. **Statement-level constant propagation** (`optconstprop.pas:78-403`):
   - Replaces loads of locals assigned a constant within the same statement list, with
     explicit barrier rules (address taken, deref, asm, loops, labels, etc., lines
     100-104), and rewrites `inc`/`dec` of constants (lines 221-259).
   - Prog8's `ConstantFoldingOptimizer` handles AST constants, but post-inlining and
     post-frame-layout IR may still have opportunities.

3. **Loop induction variable strength reduction** (`optloop.pas:294-471, 480-535,
   553-563`):
   - In a counted `for` loop, replaces `i * invariant` with a temporary incremented by
     the invariant and `arr[i]` with a pointer temp incremented by the element size, after
     checking loop invariance and DFA `defsum` safety.
   - Directly relevant to m68k and 6502: removes multiplies and repeated index scaling
     from hot loops. Prog8 has `MultiplyByConstant` and `fusePointerIncDec`, but there is
     no induction-variable pass.

4. **Tail recursion elimination** (`opttail.pas:52-331`):
   - Rewrites a tail-recursive call to evaluate arguments into temps, assign them back to
     parameters, and `goto` an `$opttail` label at the body start.
   - Prog8 has asm-level tail call optimization (`optimizeTailCall`) and
     `rewriteOutgoingJumps`, but not recursive-call-to-loop conversion for normal `sub`s.

5. **Loop unrolling** (`optloop.pas:57-66, 107-181`):
   - Fully unrolls small constant-bound loops when `unrolls * 2 >= counts`, with
     `number_unrolls = round((60 + 60*[nodeCount<15])/max(nodeCount,1))` (or the 30/60
     variant), disabled under `-Os`, and refuses loops with `break`/`continue`/`goto`/
     labels/`exit`/`raise` or address-taken counters.
   - Lower priority because of code size, but the safety checklist and heuristic are well
     specified.

6. **Load-modify-store recognition** (`optloadmodifystore.pas:56-635`):
   - Normalizes `x := x + k`, `x := x shl k`, `x := not x`, etc., including
     type-conversion-wrapped forms, into special internal operations.

7. **CSE enhancements** (`optcse.pas:184-232, 246-499, 502-789`):
   - Structural hashing with power-of-two buckets, commutative operations marked
     `tnf_swapable`, short-circuit boolean chain handling, and reassociation of binary
     trees to enlarge CSE domains.
   - Prog8's `eliminateCommonSubexpressions()` (`IRPeepholeOptimizer.kt:1581-1755`) is
     local value numbering within a single chunk.

8. **Generic assembler optimizer framework** (`aoptbase.pas`, `aoptobj.pas`):
   - Jump/label cleanup: `RemoveDeadCodeAfterJump` (`1820-1884`), `StripDeadLabels`
     (`1885-2070`), `OptimizeConditionalJump` (`2143-2370`), `CollapseZeroDistJump`
     (`2371`), `DoJumpOptimizations` (`2409-2470`).
   - Register tracking helpers (`TUsedRegs` at `aoptobj.pas:80-100, 515-600`,
     `RegEndOfLife` at `1639`), four-phase pass driver with level-dependent iteration
     counts (`MaxPasses_Pass1` = 1/2/8, `aoptobj.pas:2730-2815`).

---

## 6. Where Prog8 is already ahead or should not regress

- **Loop code**: Prog8's `IRLoopChunk` lowers counted loops directly to `dbra d7` and
  preserves nested loop counters around calls/asm (`AsmGen.kt:1339-1384, 1571-1588`).
  FPC only uses `DBRA` inside `g_concatcopy` in the m68k backend.
- **Frame-pointer omission**: Prog8 can omit `link`/`unlk` in the restricted zero-local,
  zero-spill argument-frame case on the 68000 (`M68kCodeGenerator.kt:74-90`); FPC's
  generic frame-pointer omission is restricted to 68020+ because the 68000 lacks 32-bit
  base displacement (`psub.pas:1104-1108`). This is a target-capability difference, not
  evidence that Prog8's FPO is broader overall.
- **Whole-program stack model**: `StackFrameLayout` does Tarjan SCC re-entrancy detection,
  per-activation vreg slots, M9 promotion, static-cell copy-in for asm/defer parameters,
  zero-clear coalescing and a `dbra` clear loop (`AsmGen.kt:1490-1563`).
- **Word-packed arguments**: Prog8 always uses 2-byte slots for byte/word and 4-byte for
  long/pointer/float. FPC on Amiga also uses `stackalign=2`, but places sub-word values at
  the high-address end of the slot and uses 4-byte alignment on Linux/AROS.
- **m68k text peepholes**: Prog8's `AsmOptimizer` has 26 named rewrite helpers, including
  staged address folding, pointer-indexed lea folding, direct-memory push/pea
  optimizations, and branch-aware rewrites. Some helpers are grouped together, and most
  run in a fixpoint loop. FPC has m68k-specific rules as well as its shared
  `TAOptObj`/`aoptbase` optimizer passes. These are not directly comparable pass counts,
  so they do not establish which compiler's overall assembler optimization is stronger;
  that requires comparing generated output on matched programs and settings.
- **Shared IR with the virtual target/VM**: Prog8 reuses the IR infrastructure across
  targets; FPC has per-CPU codegen.

---

## 7. Recommended concrete experiments for Prog8, in priority order

Effort estimates are relative and assume one contributor familiar with the m68k
backend. They include implementation and focused tests, but not broad benchmarking.
Low means a localized change; medium means changes across a few components; high
means a cross-pipeline change or substantial correctness work.

1. **Implement register argument passing (plan item 5.6). Effort: medium-high. [DONE]**
   Caller and callee locations must agree across argument lowering, frame layout,
   parameter materialization, and immediate-argument forwarding; mixed register/stack
   signatures also need coverage.
   - Follow FPC's class-separated pools: up to 2 integer/bool/byte/word/long values in
     `d0/d1`, 2 pointers in `a0/a1`, 2 floats in `fp0/fp1`, rest on the stack.
   - Use `CallLocation.HardwareRegister` (already modeled in `IRCalls.kt:74`, lowered by
     `InstrControl.translateArgument` and `AsmGen.translateCall`), and
     `Opcode.LOADHR`/`STOREHR` (`InstrLoadStore.kt:223-289, 479-507`) for callee entry
     materialization.
   - Change `StackFrameLayout.rewriteCallArgumentLocations()` to split
     `HardwareRegister` vs `FrameSlot`, shrink `incomingSize` to stack-passed parameters
     only, and adapt the `pushedSize == incomingSizeByCallee[callee]` guard to the split.
   - Exclude address-taken/indirect-called subs, `%option noframe`, and legacy
     static-parameter subs (the existing frameability checks already exclude
     address-taken and indirect-call subs).
   - Update `optimizeCallArguments()`/`forwardedCallArgVregs()` because their
     immediate-forwarding logic currently assumes either all hardware-register arguments or
     all stack `FrameSlot` arguments.
   - Update tests: `codeGenM68k/test/TestStackFrameEmission.kt`,
     `codeGenM68k/test/TestM68kRegisterAllocator.kt`,
     `codeGenM68k/test/TestInstructionSelectionOptimizations.kt`,
     `compiler/test/codegeneration/TestM68k.kt`,
     `compiler/test/TestCompilerOnExamples.kt`, and `docs/source/technical.rst`.
   - Done in `StackFrameLayout.frameableSubroutine` / `rewriteCallArgumentLocations`,
     `RegisterAllocator.forwardedCallArgVregs`, `AsmGen.optimizeCallArguments`, and
     `InstrLoadStore` `LOADHR`. On amiga500, example sizes changed from 16956 to 16868
     bytes (`3d`) and 21300 to 21152 bytes (`beachballs`).

2. **Let the allocator use caller-saved registers for non-call-crossing values. Effort:
   medium-high.** This touches coloring, call-boundary liveness, scratch-register use,
   argument/result registers, and save/restore decisions.
   - Add `d0/d1/a0/a1/fp0/fp1` as allocatable for vregs whose live ranges do not cross
     a call or fixed-register boundary; mark them as clobbered at ordinary calls.
   - This should reduce `movem` save/restore in small functions and reduce spills.
     FPC's `rgobj.pas` plus `cgcpu.pas:252-280` is the reference implementation.

3. **Add move coalescing [DONE for `LOADR`] and execution-weight-guided spill costs.
   Effort: medium-high for either change; high combined.** Combining allocator changes
   makes interactions harder to validate.
   - Move coalescing [DONE]: coalesce same-class, width-compatible dead-source `LOADR`
     copies by omitting their copy interference edge and biasing coloring to the copy
     partner's register; `AsmOptimizer` removes the resulting data self-moves only when
     flags are proven dead without crossing calls or returns. Amiga1200 example sizes:
     444,676 -> 442,364 bytes (-2,312 across 39/40 files; 1,112 fewer asm instructions).
   - Use FPC's execution-weight heuristic (loop body x8, `if` branch /2, `case` /label
     count) to prefer keeping hot values in registers. [Still open]

4. **Add spill-to-operand folding in `AsmGen`. Effort: medium-high.** Each folded opcode
   needs legality checks for operand direction, size, and addressing mode, plus tests for
   big-endian byte/word offsets.
   - Use FPC's `rgcpu.do_spill_replace()` opcode list as a checklist (`TST`, `CLR`,
     `MOVE`, `ADD`, `SUB`, `AND`, `OR`, `CMP`, `ADDQ`, `SUBQ`, `MOV3Q`), including
     big-endian sub-word offsets (`+3`/`+2`) where partial loads/stores are involved.

5. **Add IR-level CFG optimizations. Effort: high per major pass.** These need control-flow
   and dataflow reasoning, with correctness constraints around aliases, calls, and loop
   exits. Small-loop unrolling is likely medium-high by itself.
   - Induction variable strength reduction for counted loops (replace `arr[i]` and
     `i * k` with pointer/additive induction temps).
   - Cross-chunk dead-store elimination using CFG liveness.
   - Tail recursion elimination for normal `sub`s.
   - Optionally loop unrolling with FPC's safety guards.

6. **Add cheap m68k peepholes. Effort: low per individual rewrite; medium for the full
   bundle and its validation.**

   The tables below replace the earlier broad bundle statement. Existing coverage was compared
   against FPC's m68k assembly optimizer (`aoptcpu.pas`) and m68k codegen (`cgcpu.pas`,
   `n68kadd.pas`). Occurrences were counted in the 37 `amiga500` and 40 `amiga1200` examples
   compiled to assembly with the current tree (225,715 and 236,594 instruction lines; the
   `amiga500`/`amiga1200` targets are M68000/M68020 below). Counts are dynamic sites in the
   generated assembly. Shared runtime/startup routines are copied into every example, so raw
   totals overstate distinct source sites. The move-folding counts are approximate lower
   bounds from a local dead-temp scan, not full CFG liveness.

   #### Existing Prog8 m68k peephole passes

   `AsmOptimizer.kt` runs these 26 named passes in a fixpoint loop:

   | Pass | Rewrite |
   |---|---|
   | `optimizeRedundantLea` | Drop `lea base,a0` when `a0` already holds that base. |
   | `optimizeMoveqLongForm` | `move.l #N,dK` to `moveq #N,dK` when N fits signed 8 bits. |
   | `optimizeAddSubQuick` | `add`/`sub #N,dst` to `addq`/`subq` for N in -8..8 (not `adda`/`suba`). |
   | `optimizeAddressArithmetic` | Fold `move`/`movea` plus `add`/`sub` into `lea`. |
   | `optimizeMoveqWordForm` | `move.w #N,dK` to `moveq #N,dK` when safe. |
   | `optimizeConstOperateFold` | Fold `move #N` plus an operation into the immediate form. |
   | `optimizeRedundantMovePair` | Drop duplicate or mirrored consecutive moves. |
   | `optimizeMoveSelfNoOps` | Drop `movea`/`exg` with identical operands, and data self-moves whose flags are dead (strict call/return barriers). |
   | `optimizeSwapBack` | Drop the second `move dA,dB` / `move dB,dA` pair. |
   | `optimizeStoreReloadToRegCopy` | Replace a store/reload from the same location with a register copy. |
   | `optimizeCmpZeroToTst` | `cmp #0`/`cmpi #0` to `tst`. |
   | `optimizeJmpToNextLabel` | Remove `bra`/`jmp` to the next label. |
   | `optimizeConditionalOverJump` | Invert a conditional branch over a `bra` to remove the `bra`. |
   | `optimizeTailCall` | `bsr`/`jsr LABEL` plus `rts` to `bra`/`jmp LABEL`. |
   | `optimizeRedundantTst` | Remove a `tst` after an instruction setting N/Z identically. |
   | `optimizeLslOneToDouble` | `lsl #1,dN` to `add dN,dN`. |
   | `optimizeRedundantStagedMove` | Drop the first of two pointer-stage `movea.l dK,aN` writes. |
   | `optimizeStagedAddCollapse` | Collapse `move aX,dY` / `move dY,d0` / `add d0,aN` to `add aX,aN`. |
   | `optimizeBranchToBranchChain` | Retarget `bra` through another `bra` to the terminal target. |
   | `optimizeStagingMoveFold` | General `move S,dK` / `move dK,D` to `move S,D` for register/memory/frame/symbol operands when `dK` is dead; preserves labels and checks addressing side-effect aliasing. |
   | `optimizeDeadZeroExtendWriteback` | Drop a dead `move.w d0,dK` home writeback after a zero-extended load. |
   | `optimizePeaForStackArgs` | Replace `move.l #sym,dK` / `move.l dK,-(sp)` with `pea sym`. |
   | `optimizeStagedAddPair` | Fold `move.l src,dY` / `add.l dY,aN` to `add.l src,aN` when `dY` dies. |
   | `optimizeLoadIntoCompare` | Fold a `move` into a following `cmp`/`cmpi` on the same register. |
   | `optimizeIndexedPointerLea` | Collapse pointer-indexed element address staging into a scaled/indexed `lea`. |
   | `optimizeRedundantExt` | Drop a duplicate `ext.w`/`ext.l` on the same register. |

   `IRPeepholeOptimizer.kt` also has IR-level passes: nop removal, `concat`/`ext` folding,
   adjacent memory-op folding, redundant indexed loads/stores, conversion collapsing, address
   computation deduplication, load/extend fusion, useless-arithmetic removal, CSE, compare and
   branch cleanup, push/pop cleanup, constant-return simplification, needless/redundant load
   removal, `LOADR` chain collapsing, dead-store removal, trivial-op simplification,
   pointer-inc/dec fusion, loop-counter optimization, and loop-body peepholes. Codegen also
   already special-cases `lsl.l #16` (`swap` plus `clr.w`), `cmpi #0`, `moveq` immediates,
   and emits predecrement/postincrement `movem` directly.

   #### FPC m68k peepholes: status and measured occurrences

   | Candidate | FPC reference | Prog8 status | Occurrences (a500 / a1200) | Importance | Effort |
   |---|---|---|---|---|---|
   | General `move X,tmp; move tmp,Y` copy folding | `TryToOptimizeMove` (`aoptcpu.pas:269-388`) | **Done**: `optimizeStagingMoveFold` handles register, memory, immediate, frame-slot, symbol and side-effecting addressing operands; return-sensitive deadness uses `rtsKills=false` and recognizes `movem.l` epilogue restores; side-effect address-register aliasing and invalid destinations are rejected | About 414 / 445 dead candidate pairs found before; compiled example sizes after: amiga500 454,700 -> 453,736 (-964 bytes, 32/37 files changed), amiga1200 445,736 -> 444,676 (-1,060 bytes, 38/40 files changed); asm instruction lines -505 / -551 | **Done**; removes one move per folded site (many shared-runtime and memory-copy windows) | Medium |
   | Long constant multiply via shift/add recipe, up to 5 terms on M68000 | `optimize_const_mul_to_shift_sub_add(maxops=5)` (`cgcpu.pas:2429-2489`) | Missing on M68000 LONG: `emitMulOp` sends every LONG multiply to the helper and never calls `tryEmitStrengthReducedMultiply`; WORD/BYTE already use it (maxTerms 3 on M68000, 2 on M68020) | 13 immediate helper calls in 6 examples (all a500; 0 a1200): 11 sites fit a <=3-term recipe (384, 996, 1000, 1010, 5632), 2 sites need 5 terms (1,000,000 in `adpcmbench`). 0 WORD/BYTE sites gain from 5 terms | **Medium**: the 68000 has no 32x32 multiply, so each site pays ~50-65 bytes for caller `movem.l d2-d7` save/restore plus the `bsr` wrapper (the software fallback does three 16x16 multiplies, roughly 300 cycles total; the Kickstart 2.0+ utility.library path still pays the caller save/restore and ROM call, roughly 150-250 cycles). Replacing this with 2-5 shift/add instructions is the largest per-site size/cycle win here, but mostly a code-size win on a500: heavy work like `adpcmbench` targets 68020 anyway (where it already emits `muls.l #imm,dN`), and the other sites are not hot 68000 loops. | Low-Medium |
   | `add`/`sub`/`adda`/`suba #imm,An` to `addq`/`subq` or `lea imm(An),An` | `PeepHoleOptPass1Cpu` (`aoptcpu.pas:495-521`) | **Done**: `optimizeAddSubQuick` handles `add`/`sub`/`adda`/`suba` #1..8 (long size for `An`), numeric expressions resolve in `parseImmediate` (`#4*3`), and `optimizeAddSubAddressLea` converts remaining signed-16 immediates after `optimizeAddressArithmetic` so move+add folding still wins | 207 / 228 lines before, 12 / 12 remaining (all `>signed16`, e.g. `add.l #14676352,a2`); compiled example binary sizes unchanged on both targets because vasm already encodes the same forms, but the generated asm is canonical | **Done**; size-neutral on current examples (vasm already folded `ADDA #imm,An` to `LEA`/`ADDQ`) | Low |
   | `clr.l dN` to `moveq #0,dN` on M68000 | `aoptcpu.pas:542-554` | **Not needed**: codegen never emits `clr.l dN` (data regs use `moveq`, address regs use `suba`, memory uses `clr`); embedded/library asm full clears were changed to `moveq #0,dN` | 0 / 0 remaining | **None**; no peephole needed | - |
   | Immediate shifts 9..15 split into 8 plus (n-8) | `cgcpu.pas:1311-1318` | **Done**: `InstrBitwise.shiftRegister` splits counts 9..15 in both direct-register and d0 paths instead of loading the count into `d1` | 12 / 12 sites before (10x `lsl.w #12`, 2x `asr.l #15` in `fractal-tree`); 0 remaining, amiga example binary sizes unchanged (same instruction byte count) | **Done**; low impact, avoids `d1` load/scratch pressure; speed roughly equal | Low |
   | Shift-by-16 special cases for `shr`/`sar`/`rol`/`ror` | `cgcpu.pas:1289-1305` | Partial: only `lsl.l #16` (`swap; clr.w`) done | 4 / 6 sites, all `asr.l #16` via `d1` (2 / 4 files); 0 `shr`/`rol`/`ror` | **Low**: `swap; ext.l` avoids `d1`, same size and faster; few sites | Trivial |
   | `fcmp #0.0,<ea>` to `ftst` | `aoptcpu.pas:591-603` | **Not applicable to generated code**: `fcomp` emits `fmovecr #$0f` + `fcmp reg,reg`, never `fcmp #0.0`; a codegen-level zero-compare optimization could use `ftst`, but that is separate from this peephole | 0 / 0 (no FPU instructions in the amiga examples; a float probe still shows `fmovecr` + `fcmp`) | **None** for current examples | - |
   | `movea #0,An` to `suba.l An,An` | `aoptcpu.pas:531-540` | **Not needed**: `LOAD 0` already emits `suba` for address-register destinations; vasm also rewrites `movea #0,An` to `suba` | 0 / 0 | **None**; no peephole needed | - |
   | `lea (An),An` removal | `aoptcpu.pas:390-407` | **Not needed**: codegen never emits self-`lea`; vasm removes it as a no-op anyway | 0 / 0 | **None**; no peephole needed | - |
   | Double `AND` immediate folding | `TryToFoldDoubleAND` (`aoptcpu.pas:225-245`) | **Not needed at asm level for generated code**: IR `removeUselessArithmetic` folds adjacent same-target/type `AND` immediates | 0 / 0 consecutive same-register pairs | **None** in examples; no asm peephole needed | - |
   | `lea -N(sp),sp; movem` / `movem (sp),regs; lea` stack adjustment folding | `OptPass1LEA`/`OptPass1MOVEM` (`aoptcpu.pas:390-457`) | **Not needed**: Prog8 emits predecrement/postincrement `movem` directly | 0 / 0 pairs | **None** | - |
   | Redundant `tst` before branch/`Scc` | `TryToRemoveTST` (`aoptcpu.pas:247-267`) | Covered by `optimizeRedundantTst` for N/Z-equivalent ops; FPC's `add`/`sub` case is not needed | 0 / 0 missing candidates (3 `sub.w;tst.w;bgt` are not FPC-eligible because `bgt` reads V) | **None**; no change | - |
   | `Scc` plus `neg.b`/`and #1` flag-to-register | `g_flags2reg()` (`cgcpu.pas:1742-1776`) | **Not applicable** to current output: different boolean model; 59 / 62 `Scc` instructions (`seq`, `smi`, `scs`, `sne`), none followed by `neg.b`/`and #1` | 0 / 0 matching | **None** for peephole work; separate codegen style choice | - |
   | FPU real-constant simplification (`MaybeRealConstOperSimplify`) | `aoptcpu.pas:125-173` | **Not applicable as an asm peephole**: codegen uses `fmovecr` or a constant pool rather than real-immediate FPU operands, except `fadd.s`/`fsub.s #1.0` which already uses the immediate form | 0 / 0 | **None** for current examples | - |

   Priority summary: general move folding, `add`/`sub` immediate on `An`, and shifts 9..15
   are done. The remaining meaningful item is the M68000 long constant-multiply recipe
   (medium code-size win, 13 a500 sites, mostly 2-3 term recipes; heavy 68000 workloads are
   not its target), followed by the small shift-by-16 `asr.l` case (4 / 6 sites). The other
   rows are either covered by codegen/IR/vasm, not emitted, or not applicable to generated
   output.

7. **Consider centralizing CPU/FPU capabilities. Effort: medium** if limited to the m68k
   backend; broader migration across targets would be larger. Use a data set (like FPC's
   `cpu_capabilities` and `fpu_capabilities` in `compiler/m68k/cpuinfo.pas`) instead of
   scattered `cpu >= CpuType.M68020` and target-name checks.

8. **Low priority: callee stack cleanup. Effort: high.** FPC's `RTD #N` on 68020+ saves
   an instruction at each call site, but changing Prog8's caller cleanup interacts with
   tail calls, frame omission, variable stack arguments, and `%option noframe`.

---

## Appendix: M9 promotion (Prog8 terminology)

M9 is the IR-level pass in `StackFrameLayout` (`codeGenIntermediate/src/prog8/codegen/intermediate/StackFrameLayout.kt:470-510, 702-710, 1322-1395`)
that promotes hot scalar locals and parameters from memory into IR virtual registers
so the m68k register allocator can keep them in CPU registers. It was added in commit
`119a49981` ("m68k: promote eligible locals and parameters to vregs"). Eligibility:

- The subroutine is not re-entrant and starts with an `IRCodeChunk`.
- The variable is a scalar (not an array) whose references are all plain direct symbol
  memory accesses (`MemoryReference.Direct` on `AddressBase.Symbol`, displacement 0) using
  supported memory opcodes (`LOADM`, `STOREM`, `STOREIM`, `STOREZM`, `INCM`/`DECM`/`NEGM`,
  `ADDM`/`SUBM`/`MULM`/`DIVM`/`ANDM`/`ORM`/`XORM`, `ADDIM`/`SUBIM`).
- It has at least `M9_PROMOTION_MIN_REFS = 6` references (`StackFrameLayout.kt:74`).
- If it is live across a call boundary, the pre-promotion baseline allocation must have
  headroom: fewer than 5 live data, 3 live address, or 6 live float vregs
  (`M9_DATA_REGISTER_CAPACITY = 5`, `M9_ADDRESS_REGISTER_CAPACITY = 3`,
  `M9_FLOAT_REGISTER_CAPACITY = 6`, lines 76-78, 1336-1343).

The pass allocates a new vreg for each promoted variable, rewrites its `LOADM`/`STOREM`/
arithmetic-in-memory instructions into register-form IR instructions (`LOADR`, `INC`,
`ADDR`, etc.), removes the variable from the static symbol table, and for promoted
parameters inserts a prologue copy-in from the incoming stack slot into the vreg
(`LOADM frameDirect(offset, 0)`, lines 702-710). Promoted pointer variables get
`AllocationHint.PREFER_ADDRESS`. Tests are in `compiler/test/TestStackFrameLocals.kt`
(e.g. "M9 promotes a hot scalar local to a virtual register", "M9 leaves a hot local in its
frame when it is live across a call").
