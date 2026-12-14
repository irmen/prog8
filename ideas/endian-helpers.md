# Endian helpers plan

Status: planning notes, not implemented.

Scope: all targets. File and network code must state the *file* order,
not the host order. Host is little-endian on 6502/virtual, big-endian
on m68k, so helpers are defined as LE/BE operations that adapt per
target. Out of scope: string/number conversion (`conv`), WAV-specific
sign handling (stays in `wavfile`).

## Proposed API (in `sys`, not builtins)

 builtins already cover the pieces (`lsb/msb/lsw/msw/lmh`,
 `mkword/mklong/mklong2`, `peek/peekw/peekl/poke...`). A new builtin
 would need a backend each (classic 6502, new6502, m68k, IR, VM) for
 almost no gain over an `inline asmsub`. Keep this in the library.

- Values (host-independent, plain Prog8 is enough):
  - `sys.bswap16(uword value) -> uword` (= `mkword(lsb(v), msb(v))`)
  - `sys.bswap32(long value) -> long`
  - Name them `bswap*`: `prog8_lib` already has `swap_words/swap_longs`
    (swap two variables), and user code like AMIPLAY uses `swap16(pointer)`
    for in-place memory. Different things, do not reuse the name.
- Memory loads/stores with explicit order:
  - `sys.peek_le_w(pointer) -> uword`, `sys.peek_le_l(pointer) -> long`
  - `sys.peek_be_w`, `sys.peek_be_l`
  - `sys.poke_le_w`, `sys.poke_le_l`, `sys.poke_be_w`, `sys.poke_be_l`
  - On LE hosts `le_*` is `peekw/pokew`, `be_*` swaps; on BE hosts the
    reverse. Callers name the stream order and never branch on target.
- Bulk (headers, palettes, sample buffers):
  - `sys.bswap16_array(pointer addr, uword count)`
  - `sys.bswap32_array(pointer addr, uword count)`
  - `wavfile.convert_16bit_mono` is exactly `bswap16_array`; keep it as
    an audio alias or thin wrapper, do not keep two loops.
- Optional socket aliases only if wanted: `htons/ntohs` (= BE store/load:
  identity on m68k, `bswap16` on 6502). Not the primary names.

## Implementation order

1. Plain-Prog8 `bswap16/32` in the shared `sys` code so all targets work
   on day one; add unit/compile coverage on LE and BE targets.
2. `peek/poke_le/be_*` on top of `peekw/peekw/pokew/pokel` + `bswap*`.
3. `bswap16/32_array` as a plain loop; add per-CPU-family `asmsub` fast
   paths later (`swap` / `ror #8` on m68k, byte moves on 6502) only if
   measured hot (palette/header swaps are not; sample buffers might be).
4. Rewire `wavfile.read_le_word` / `convert_16bit_mono` to delegate (or
   document as legacy aliases); same for `adpcm.read_le_uword` if it is
   the same one-word helper under another name.
5. Docs: `libraries.rst` (new `sys` entries), `variables.rst` endianness
   notes, `amigalibraries.rst` where WAV/socket code is concerned.
   Regenerate `skeletons-*.txt` via `docs/Makefile symboldumps`
   (note: `import-all-amiga*.p8` previously omitted several modules;
   keep them complete so new `sys` routines actually appear).

## Verification

- Compile tests reading a known LE header (words + long) on c64/cx16
  (identity path) and amiga500/qemu68k (swap path) and assert values.
- Bulk test: byte-swap a 16-word palette buffer in place, check round-trip.
- No emulator needed: static compile + host-side value assertions only.
