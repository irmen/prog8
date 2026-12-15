# New6502 (IR-based 6502) codegen: open correctness and quality items

Status: sections 1 and 2 are fixed (14.1, commit `630eb3bd4`): asmsub addresses
in static initializer data are kept, and `%jmptable` is a first-class IR
structure (`IRCodeChunk.isJumpTable`) that is excluded from SSA splitting, chunk
joining and peephole rules and acts as a reachability root. Those sections and
their reproduction notes are removed; see git history and
`compiler/test/codegeneration/TestNewCodegenBugs.kt` for the record. The banked
build size item below is still open and unconfirmed. `-newcodegen` remains
opt-in and not production ready.

This file collects the remaining defects and improvement work for the
experimental IR-based 6502 backend (`codeGenNew6502` +
`codeGenIntermediate`). It is the counterpart of
`ideas/m68k-better-codegen.md`, but for correctness and library support rather
than register allocation.

Main source: GitHub issue #260 ("feedback on --newcodegen", tallLeRoy,
December 2026), https://github.com/irmen/prog8/issues/260, plus local
reproduction on commit `d8f88198d`. The issue reported a banked cx16 Logo
interpreter: a main program plus six RAM banks that pass subroutine addresses
through a compile-time struct, and expose each bank through `%jmptable` at
`$A000`.

## 1. Banked build size and undefined internal symbols (unconfirmed)

The issue reports a third failure mode for one bank: undefined symbols
`p8s_set_start_int`, `p8s_set_start_float`, `p8s_set_next`, `p8s_copy_corner`,
`p8_label_gen_128`/`129`, and "Program too long by $0b69" (2921 bytes over the
bank limit while the classic build fits with 275 bytes to spare).

This needs a reproducer to triage. Candidate causes, in order of likelihood:

1. Same reachability family as the now-fixed static-initializer and `%jmptable`
   bugs: bodies pruned while call sites (or `%jmptable` entries) survive, so
   the assembler sees undefined symbols. The `p8_label_gen_*` names point at
   compiler-generated loop/label chunks, which suggests the label renaming or
   chunk joining dropped them. Re-test against a current build first, since
   those reachability defects are fixed.
2. Missing peephole coverage in the IR backend, so generated code is larger
   than the classic backend's self-modifying-code tricks and lookup tables.
   The issue's other bank compiled 60% smaller, so this may be program-specific.
3. A bank-limit or `%option` interaction (`@bank`, `%address`, bank-specific
   zeropage config) that the IR backend does not honor.

Do not treat the 60% reduction as a general result until the banked build works.

## 2. Guard rails and follow-ups

- Add the library and banking examples to the newcodegen compile matrix
  (`examples/c64/library`, `examples/cx16/dynamicbanking`) now that jump tables
  and static-initializer addresses work.
- Consider a `-newcodegen` documentation note listing known unsupported or
  unverified features so users do not rediscover gaps through crashes.

## 3. Open questions

- Should `%output library` imply "every subroutine in every block is exported"
  in the IR, matching the classic backend's practical behavior? Jump table
  entries and address-taken symbols are now roots; a wider export contract would
  remove another class of pruning surprises for library builds.
- Does the bank size regression have a single cause, or is it the sum of
  smaller missing optimizations? Needs the reporter's sources or `.p8ir` to
  answer.

Related existing entries:

- `todo.rst`: `callfar`/`@bank` ROMable support in both 6502 backends, source
  line tracking in the new backends, new6502 peephole/optimization work, and
  m68k dead-code elimination via better IR reachability.
- `ideas/betterpointers.md`: notes that new6502 has `storex` but no register
  allocation and routes everything through a memory register file.
