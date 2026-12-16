# Endian helpers plan

Status: the `sys` endian helpers are implemented (see "Implemented" below).
The WAV/ADPCM modules stay target-specific; they are not unified across backends.

Scope: all targets. File and network code must state the *file* order, not the host order.
Host is little-endian on 6502/virtual and big-endian on m68k.

Decision: do not add `peek_le/be_*` or `poke_le/be_*` wrappers. The existing
`peek`/`peekw`/`peekl`/`poke*` builtins keep their native-order behavior. Writes with an
explicit order are expressed as `bswap16/32` plus the existing poke builtins.

## Implemented API (in `sys`, not builtins)

The helpers live in `compiler/res/prog8lib/shared_endian_helpers.p8` (portable,
imported by the 6502 and virtual syslibs) and
`compiler/res/prog8lib/shared_m68k_endian_helpers.p8` (m68k assembly, imported by the
amiga500/amiga1200/qemu68k syslibs). Custom targets get them only if their own
library provides them, like every other `sys` routine.

- Values:
  - `sys.bswap16(uword value) -> uword`
  - `sys.bswap32(long value) -> long`
  - Named `bswap*` because `prog8_lib` already has `swap_words/swap_longs` (swap two
    variables) and user code uses `swap16(pointer)` for in-place swapping.
- Explicit-order reads:
  - `sys.read_le_uword(pointer addr) -> uword`
  - `sys.read_be_uword(pointer addr) -> uword`
  - `sys.read_le_long(pointer addr) -> long`
  - `sys.read_be_long(pointer addr) -> long`
- Bulk in-place swaps:
  - `sys.bswap16_array(pointer addr, uword count)`
  - `sys.bswap32_array(pointer addr, uword count)`
- Out of scope: string/number conversion (`conv`) and WAV-specific sign handling.
  `htons`/`ntohs` aliases are dropped unless a concrete need appears.

## Implementation notes

- m68k (`shared_m68k_endian_helpers.p8`): hand-written vasm assembly. The four scalar
  readers and `bswap16/32` are `inline asmsub` with `@A0`/`@D0` register conventions, so
  they expand at the call site without a `jsr`. The byte readers use byte accesses only,
  so they also work on unaligned addresses. The bulk swaps are ordinary `asmsub` loops
  and require a word-aligned address (same rule as `memsetw`). They only touch `D0`,
  `D1` and `A0` (parameters/returns), never `A5` or `A6`.
- 6502 and virtual (`shared_endian_helpers.p8`): plain Prog8 built on
  `peekw/peekl/pokew/pokel/mkword/mklong/mklong2/lsb/msb/msw/lsw`, which the compiler
  lowers to its optimal builtin instruction sequences. Hand-written `asmsub` code
  would not be faster: `peek` can keep an already-zero-page address as-is, while an
  asmsub always has to copy the pointer into the scratch pointer first, and `bswap16`
  already compiles to a two-register exchange. The array loops use an index variable
  instead of moving the pointer, which also avoids a known new-6502-codegen
  miscompilation of `*p = ...; p += 2` sequences (the pointer post-increment fusion
  can leave an extra increment behind).
- All helpers are covered by `compiler/test/codegeneration/TestEndianHelpers.kt`:
  the 6502 classic and new codegens and the virtual machine are executed and their
  results asserted, and the m68k targets are compiled and their generated assembly
  inspected (CI has no vasm). The m68k assembly was additionally executed on a
  68020 under QEMU during development.

## WAV and ADPCM: not unified

Decision: the target-specific `wavfile`/`adpcm` modules stay separate per CPU family; there
is no cross-backend unification.
- The ADPCM decoders (`cx16/adpcm.p8` vs `shared_m68k_adpcm.p8`) are different
  implementations, not endian variants of one another, so only their little-endian
  readers were relevant to the endian helpers.
- The WAV header parsers also stay separate per target, so each module keeps its own
  public types (`uword data_offset` on 6502, `long` on m68k) and the Paula-specific
  `convert_*` helpers remain in the Amiga module.
- The only change made in these modules: the m68k ones use `sys.read_le_uword` instead of
  their private little-endian readers.

## Verification

- Compile tests reading a known LE header (word + long) on c64/cx16 and
  amiga500/qemu68k, and the matching BE cases: done in `TestEndianHelpers`.
- Bulk test: byte-swap a 16-word palette buffer in place, check round trip: covered by
  the array swap checks.
- Existing WAV examples compile on both families (amiga500/amiga1200 and cx16).
- No emulator needed: static compile plus host-side value assertions.
