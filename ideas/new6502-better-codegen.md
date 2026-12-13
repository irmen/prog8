# New6502 (IR-based 6502) codegen: open correctness and quality items

Status: sections 1 and 2 are fixed (14.1): asmsub addresses in static
initializer data are kept, and `%jmptable` is a first-class IR structure
(`IRCodeChunk.isJumpTable`) that is excluded from SSA splitting, chunk
joining and peephole rules and acts as a reachability root. Section 4 is
still open. `-newcodegen` remains opt-in and is not production ready.

This file collects the defects and improvement work for the experimental
IR-based 6502 backend (`codeGenNew6502` + `codeGenIntermediate`). It is the
counterpart of `ideas/m68k-better-codegen.md`, but for correctness and library
support rather than register allocation.

Main source: GitHub issue #260 ("feedback on --newcodegen", tallLeRoy,
December 2026), https://github.com/irmen/prog8/issues/260, plus local
reproduction on commit `d8f88198d`. The issue
reported a banked cx16 Logo interpreter: a main program plus six RAM banks
that pass subroutine addresses through a compile-time struct, and expose each
bank through `%jmptable` at `$A000`. Three of the reported failure points were
reproduced with minimal programs (see "Reproduction" below); the fourth (a
bank over the size limit) needs the original sources and is only recorded as a
triage item.

Ordering: correctness first (1 and 2), then library/bank support (3), then the
size findings (4). The backend's size results are promising (issue reports a
60% reduction on one bank), but they are moot while the generated images do not
implement the library ABI.

## 1. Subroutine addresses in static data crash unused-code removal

### Symptom

Taking the address of an `asmsub` and storing it as static data (a struct
field or array element, as a bank bridge does) makes the compiler crash:

```
java.util.NoSuchElementException: no chunk with label 'p8b_stk.p8s_push8'
    at prog8.intermediate.IRProgram.getChunkWithLabel(IRProgram.kt:148)
    at prog8.codegen.intermediate.IRUnusedCodeRemover.removeUnreachable(IRUnusedCodeRemover.kt:247)
    ...
```

The classic 6502 backend compiles the same source without problems, so this is
a regression of a supported language pattern, not an invalid program.

### Cause

Two defects combine:

- `removeSimpleUnlinkedAsmsubs()` only treats an assembly subroutine as used
  when its label appears in another asm body or in an IR instruction. Static
  initializer data is not inspected, so an address-taken `asmsub` is removed
  as "unused".
- `IRUnusedCodeRemover.optimize()` runs in a loop (`IRPeepholeOptimizer`), and
  the next iteration reaches `removeUnreachable()`'s static-initializer
  handling. That code uses the throwing `irprog.getChunkWithLabel(...)` for
  both array and struct-instance initializers, so the now-missing asmsub chunk
  throws.

Regular subroutine addresses in static data happen to survive because
`removeSimpleUnlinked()` and `removeUnreachable()` both special-case array and
struct-instance initializers and add those targets as reachable. The asmsub
path has no such special case, and the lookup is fatal rather than tolerant.

### Fix sketch

- Collect static initializer references (`IRVariableInitializer.Array` and
  `structInstanceInitRefs()`) once, and use them as reachability roots for
  regular subs *and* asmsubs.
- In `removeSimpleUnlinkedAsmsubs()`, also mark asmsubs whose labels appear in
  static initializer data.
- Never throw from the remover for a dangling data reference. Use the safe
  `allLabeledChunks[name]` pattern already used in `removeSimpleUnlinked`, and
  report a proper error if the symbol really is unresolved.

### Tests

- Struct field seeded with `&asmsub`, `-target c64 -newcodegen`.
- Array of `uword` seeded with `&asmsub` and with regular `&sub` addresses.
- Assert the asmsub body is retained in the generated assembly and that the
  initializer word points at it.

## 2. `%jmptable` is not a first-class structure in the IR

`%jmptable` is the documented 6502 bank/library ABI (see
`docs/source/binlibrary.rst`): the block starts with `jmp start`, then one
fixed 3-byte `jmp` stub per entry at `block address + 3 + 3*n`. The IR
lowering turns it into a plain, unlabeled block-level `IRCodeChunk` containing
one `jump` per entry (`IRCodeGen.kt`, `is PtJmpTable`). That representation is
not understood by the peephole optimizer or the reachability analysis, which
produces two independent defects.

### 2.1 All entries after the first are deleted

`IRPeepholeOptimizer` contains a rule "replace subsequent opcodes that jump by
just the first": inside one chunk, every unconditional branch that follows
another unconditional branch is removed. This is correct for ordinary code
(dead fall-through after a `jump`), but a jump table is a chunk that consists
only of unconditional branches, so entries 2..N are always deleted.

Confirmed: a 4-entry table emits exactly one `jmp` stub, with no padding. The
resulting image silently breaks every caller that indexes the table.

### 2.2 Table targets are pruned as unused

The table chunk has no label and is not a subroutine entry, so it is not a
reachability root. `removeUnreachable()` starts from `main.start`, the global
inits, and static initializer refs, and follows `next` pointers and branch
targets only of chunks it already considers reachable. The table is reached
only when `linkChunks()` happened to chain `globalInits.next` to it (first
block, first child), which depends on block ordering.

When a table target is not otherwise reachable, it is reported as an unused
subroutine, removed, and the following re-link throws:

```
AssemblyError: Missing jump/call target: p8b_examplelib.p8s_message
```

Confirmed with the shipped `examples/c64/library/thelibrary.p8` (which builds
fine with the classic backend) and with a same-block two-entry table.

### 2.3 `%output library` has no export contract

`removeUnlinkedChunks()` keeps blocks marked `library` or `%option
force_output`, but `library` there means "defined in a library module", not
`%output library`. In a library program, subroutines in ordinary blocks are
therefore prunable even when they are exported through `%jmptable` or their
address is published as data.

### Fix sketch

Preferred: introduce a dedicated IR representation for a jump table (for
example `IRJumpTableChunk` or a block-level data directive) instead of a
normal code chunk. This immediately:

- makes every entry a reachability root,
- excludes the table from branch-dead-code peepholes,
- lets `AsmGen` emit `jmp` stubs verbatim and assert that each is exactly 3
  bytes,
- allows validation of the expected layout (`jmp start` at the block address,
  entries at +3+3n).

Cheaper interim option: special-case unlabeled block-level `IRCodeChunk`s in
both the peephole optimizer and the remover. That is fragile and will need to
be revisited, but it unblocks the backend sooner.

In addition, `%output library` should make exported subroutines roots: every
`%jmptable` entry, every address-taken symbol, and every subroutine reachable
from those. If that contract cannot be guaranteed yet, `-newcodegen` should
reject `%output library` and `%jmptable` with a clear error instead of emitting
a silently broken image.

### Tests

- `examples/c64/library/thelibrary.p8` must build under `-newcodegen`, and its
  listing must show `jmp start` at the block address followed by exactly
  `3 * entryCount` bytes of stubs.
- A 4-entry table in a `%output library` program at a fixed address: assert the
  emitted listing has four 3-byte jumps at the documented offsets and that
  every target body is present.
- A cx16 banked example (`examples/cx16/dynamicbanking` or a dedicated minimal
  one) loaded through `-newcodegen`, called through its table.

Place these in `compiler/test/codegeneration/TestNewCodegenBugs.kt` or a
dedicated `TestNewCodegenLibraries.kt`, and keep the classic-backend sizes out
of it.

## 3. `%jmptable` support is a prerequisite for other plans

`ideas/amiga-library.md` proposes stable LVO exports based on `%jmptable` and
states that the IR code generator already lowers `PtJmpTable` to jumps, with
`CallGraph.kt` keeping the entries alive. That is true in the AST and classic
backend, but not in the IR backend as described above. Fixing section 2 is
therefore a prerequisite for any plan that reuses the 6502 jump table.

Related existing entries, none of which cover these defects:

- `todo.rst` line 22-23: `callfar`/`@bank` ROMable support in both 6502
  backends. That covers the cross-bank call mechanism, not the table layout.
- `todo.rst` line 35: source line tracking in the new backends.
- `todo.rst` line 54-55, 58: new6502 peephole/optimization work and the reason
  the classic backend stays the default.
- `todo.rst` line 59: m68k dead-code elimination via better IR reachability.
  The "address-taken symbols" criterion mentioned there is exactly what
  section 1 and 2.2 need, but the entry scopes it to m68k size optimization.
- `ideas/betterpointers.md`: notes that new6502 has `storex` but no register
  allocation and routes everything through a memory register file.

## 4. Banked build size and undefined internal symbols (unconfirmed)

The issue reports a third failure mode for one bank: undefined symbols
`p8s_set_start_int`, `p8s_set_start_float`, `p8s_set_next`, `p8s_copy_corner`,
`p8_label_gen_128`/`129`, and "Program too long by $0b69" (2921 bytes over the
bank limit while the classic build fits with 275 bytes to spare).

This needs a reproducer to triage. Candidate causes, in order of likelihood:

1. Same reachability family as sections 1 and 2: bodies pruned while call sites
   (or `%jmptable` entries) survive, so the assembler sees undefined symbols.
   The `p8_label_gen_*` names point at compiler-generated loop/label chunks,
   which suggests the label renaming or chunk joining dropped them.
2. Missing peephole coverage in the IR backend, so generated code is larger
   than the classic backend's self-modifying-code tricks and lookup tables.
   The issue's other bank compiled 60% smaller, so this may be program-specific.
3. A bank-limit or `%option` interaction (`@bank`, `%address`, bank-specific
   zeropage config) that the IR backend does not honor.

Do not treat the 60% reduction as a general result until the bank ABI is fixed;
the one bank that compiled was not callable through its jump table.

## 5. Guard rails until the above is fixed

- `-newcodegen` combined with `%output library` or `%jmptable`: reject with an
  explicit "not supported yet" error, or at minimum a build-breaking warning.
  Silently emitting a library that crashes on the first table call is worse
  than refusing.
- Add the library examples to the newcodegen compile matrix once sections 1
  and 2 are fixed (`examples/c64/library`, `examples/cx16/dynamicbanking`).
- Consider a `-newcodegen` documentation note listing known unsupported
  features (library output, jump tables, address-taken asmsubs) so users do not
  rediscover them through crashes.

## 6. Reproduction

Confirmed on `d8f88198d` (the commit named in the issue), with minimal
programs:

- Section 1 crash:

  ```prog8
  main {
      struct Bridge { uword init  uword clear }
      Bridge bridge = [&stk.push8, &foo]
      sub foo() { }
      sub start() { }
  }
  stk {
      asmsub push8(ubyte value @A) clobbers(A) { %asm {{ rts }} }
  }
  ```

  `prog8c -target c64 -newcodegen` -> `NoSuchElementException`.
  Adding a real call to `push8` hides the crash, which confirms the removal
  ordering described above.

- Section 2.1/2.2:

  ```prog8
  %output library
  %address $A000
  main {
      %jmptable (foo, bar, baz, qux)
      sub start() { foo() bar() baz() qux() }
      sub foo() { }
      sub bar() { }
      sub baz() { }
      sub qux() { }
  }
  ```

  `-newcodegen`: listing contains one `jmp` stub only. Classic backend:
  four. Removing the calls from `start` turns some variants into
  `Missing jump/call target`.

- `examples/c64/library/thelibrary.p8` with `-newcodegen` fails with
  `Missing jump/call target: p8b_examplelib.p8s_message`.

## 7. Open questions

- Dedicated jump-table IR node vs. special-casing block-level chunks in the
  existing passes? The former is cleaner, but changes `IRTextCodec`, the
  reader/writer, validation, the VM (which must at least tolerate it), and both
  code generators.
- Should `%output library` imply "every subroutine in every block is exported"
  in the IR, matching the classic backend's practical behavior? That would be
  a wider change than the jump table itself, but it removes a whole class of
  pruning bugs for library builds.
- Does the bank size regression have a single cause, or is it the sum of
  smaller missing optimizations? Needs the reporter's sources or `.p8ir` to
  answer.
