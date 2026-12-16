# Endian helpers plan

Status: revised plan, not implemented.

Scope: all targets. File and network code must state the *file* order, not the host order.
Host is little-endian on 6502/virtual and big-endian on m68k.

Decision: do not add `peek_le/be_*` or `poke_le/be_*` wrappers. The existing
`peek`/`peekw`/`peekl`/`poke*` builtins keep their native-order behavior. Writes with an
explicit order are expressed as `bswap16/32` plus the existing poke builtins. Revisit
dedicated write helpers only if a concrete need appears.

## Proposed API (in `sys`, not builtins)

These belong in the library. Builtins already cover the byte/word parts
(`lsb/msb/lsw/msw/lmh`, `mkword/mklong/mklong2`, `peek/poke`); a new builtin would need a
backend each (classic 6502, new6502, m68k, IR, VM) for almost no gain.

- Values:
  - `sys.bswap16(uword value) -> uword` (= `mkword(lsb(value), msb(value))`)
  - `sys.bswap32(long value) -> long`
  - Name them `bswap*`: `prog8_lib` already has `swap_words/swap_longs` (swap two
    variables), and user code such as AMIPLAY uses `swap16(pointer)` for in-place
    swapping. Different operations, do not reuse those names.
- Explicit-order reads:
  - `sys.read_le_uword(pointer addr) -> uword`
  - `sys.read_be_uword(pointer addr) -> uword`
  - `sys.read_le_long(pointer addr) -> long`
  - `sys.read_be_long(pointer addr) -> long`
  - The API is target-independent; callers never see the implementation. Prefer
    target-specific optimized assembly for all four, not a portable byte loop. On
    6502 the native-order case is just `peekw`/`peekl`, while the other order needs a
    handful of byte moves or a swap. On m68k the native-order case is a direct word
    or long load, while the other order needs byte loads or `bswap`.
  - Use `inline asmsub` when the body is only a few instructions and the argument and
    result map cleanly to the target's registers; otherwise use an ordinary `asmsub`.
    Declare every modified register in `clobbers`. On m68k never clobber `A5` (frame
    pointer) or `A6` (Amiga library base), and on 6502 use only the documented scratch
    bytes. Keep a plain-Prog8 fallback only for custom targets that have no assembly
    body.
- Bulk in-place swaps:
  - `sys.bswap16_array(pointer addr, uword count)`
  - `sys.bswap32_array(pointer addr, uword count)`
  - These are loops, so use ordinary target-specific `asmsub` bodies (`swap`/`ror #8`
    on m68k, byte moves on 6502), not `inline asmsub`. A plain-Prog8 loop is an
    acceptable first implementation or fallback only where no assembly body exists.
- Out of scope: string/number conversion (`conv`) and WAV-specific sign handling.
  Optional `htons`/`ntohs` aliases are dropped unless a concrete need appears.

## WAV and ADPCM unification

- Add `compiler/res/prog8lib/shared_wavfile.p8` containing the common `wavfile` block:
  enum, state fields, and `parse_header` using `sys.read_le_uword`. Use `pointer` for
  `data_offset` so it stays 2 bytes on 6502 and 4 bytes on m68k, matching today's API
  on both families. Check call sites such as `txt.print_l()`, `diskio.f_read()`,
  `dos.Seek()`, and pointer arithmetic, and add casts if the type checker requires it.
- `compiler/res/prog8lib/wavfile.p8` becomes an import-only wrapper for 6502/virtual.
  The m68k target wrappers (`amiga500`, `amiga1200`, `qemu68k`) import the common
  module. Amiga wrappers additionally import a trimmed `shared_m68k_wavfile.p8`
  holding only the Paula-specific `convert_*` routines, with `%option merge` so it
  extends the same `wavfile` block. qemu68k needs only the common part.
- ADPCM decoders stay target-specific: `cx16/adpcm.p8` and `shared_m68k_adpcm.p8` are
  different implementations, not endian variants of one another. Remove the local
  `read_le_uword` from `shared_m68k_adpcm.p8` and call `sys.read_le_uword` instead.

## Implementation order

1. Add the helper module (a `sys { %option merge, no_symbol_prefixing, ignore_unused }`
   block) and import it from every target's syslib, including the m68k syslibs.
2. Add `bswap16/32` and the two bulk loops with target-specific assembly bodies;
   inline only the scalar helpers whose bodies are a few instructions. Keep plain
   fallbacks for custom targets. Compile coverage on LE and BE targets.
3. Move the common WAV header parser into `shared_wavfile.p8` and convert the target
   wrappers.
4. Replace the ADPCM local LE reader.
5. Docs (`libraries.rst`, `variables.rst`, `amigalibraries.rst` where WAV/socket code
   is concerned) and regenerate `skeletons-*.txt` via `docs/Makefile symboldumps`.
   Keep `import-all-amiga*.p8` complete; they previously omitted several modules,
   which would hide new `sys` routines from the dumps.

## Verification

- Compile tests reading a known LE header (word + long) on c64/cx16 (identity byte
  loads) and amiga500/qemu68k (swapped byte order), and the matching BE cases.
- Inspect generated assembly: helpers declared inline must expand without a
  `jsr`/`bsr`, and m68k bodies must leave `A5`/`A6` untouched.
- Bulk test: byte-swap a 16-word palette buffer in place, check round trip.
- Compile the existing WAV examples for both families, for example
  `examples/cx16/pcmaudio/stream-wav.p8` and `examples/amiga/stream-wav.p8`.
- No emulator needed: static compile plus host-side value assertions.
