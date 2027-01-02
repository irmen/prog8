---
name: m68k-coder
description: Writing, reviewing, debugging, or optimizing classic Motorola M680x0 assembly in vasm mot syntax, standalone or embedded in Prog8 (including asmsub hot-path rewrites)
---

# M68K Assembly Coder

Use Motorola syntax for `vasm`, not Devpac or other assemblers. Keep answers
concise and practical.

## Syntax

- Labels begin in column 1. Instructions are indented at least four spaces.
- Use lowercase opcodes and operands, two spaces between opcode and operand,
  and two spaces before end-of-line comments.
- Use `.b`, `.w`, and `.l` for byte, word, and long operations. Do not rely on
  default sizes.
- Hex is `$1234`, binary is `%1010`, decimal is `123`, and characters use
  `#'A'`.
- Local labels start with `.`. Equates use `name = value`.
- Data directives are `dc.b`, `dc.w`, `dc.l`; allocation directives are
  `ds.b`, `ds.w`, `ds.l`.
- Sections use forms such as `SECTION .text,code` and `SECTION .bss,bss`.
- `align <bitcount>` aligns to `2^bitcount` bytes (`align 4` is 16 bytes), not a
  byte count. Use `cnop 0,<bytes>` for byte alignment (e.g. `cnop 0,4`), or
  `even` for 2 bytes.

```asm
        moveq   #0,d0
        move.w  value,d0
        add.l   d1,d0
.loop
        dbra    d0,.loop
```

## FPU Size Suffixes

FPU memory operands require `.s`, `.d`, or `.x`; without a suffix, vasm
defaults to `.x` (12 bytes). Register-to-register operations need no suffix.

## Architecture

- Consider only classic M680x0 CPUs: 68000, 68010, 68020, 68030, 68040, and
  68060. Fully ignore Dragonball and ColdFire variants, including their
  instruction sets, exception frames, and privilege rules.
- Never use, recommend, or rely on `CALLM` or `RTM`, even for 68020-targeted
  code. They are MC68020-only and unimplemented on later classic CPUs. Use
  ordinary `jsr`/`rts` calls instead.
- Registers `D0-D7` and `A0-A7` are 32-bit; `A7` is the stack pointer.
- Pointers are 32-bit and must normally be accessed with `.l`.
- Memory is big-endian: `$1234` is stored as `$12,$34` and a long's low byte
  is at offset `+3`.
- Word and long accesses must be even-aligned on 68000. 68020 permits
  misalignment but it is slower.
- Byte pre/post-increment on `A7` adjusts the stack by 2, not 1, preserving word alignment.
- The 68000 (`amiga500`) has only word multiply/divide and no scaled indexing,
  bit-field, or 32-bit multiply/divide instructions. The 68020 (`amiga1200`,
  `qemu68k`) adds those features and `extb.l`.
- On 68000, sign-extend a byte with `ext.w` followed by `ext.l`.
- `move.b` and `move.w` to a data register do not clear its upper bits. Like
  `move.w` only writes the lower 16 bits, `move.b` only writes the lower 8 bits;
  both leave all other bits of the register untouched. So zero-extending a byte
  to long requires `moveq #0,d0` first, then `move.b src,d0`, then `move.l d0,dst`
  (or mask with `and.l #$ff` / `and.l #$ffff`). Relying on `move.b` to clear the
  upper bits is a common bug that corrupts values.
- `movea` does not set condition codes; `move` does. Keep the stack word-aligned.

## Clearing and clr Hazards

- Zero a data register with `moveq #0,dN`, not `clr.l dN`: same size
  (2 bytes) and same flags, but faster on 68000 (4 vs 6 cycles). Note
  `clr.b` / `clr.w dN` only clear the low byte/word and preserve the upper
  bits, while `moveq` clears all 32 bits, so use `clr.b/w` only for
  deliberate partial clears.
- Never `clr` a memory-mapped hardware register (for example Amiga custom
  chips at `$dffxxx`): `clr` performs a dummy read before the write on the
  68000, which can trigger read side effects. Use `move.b/w/l #0,addr`
  instead. This applies to `clr` on any fixed absolute address that may be
  hardware, including strobe registers such as `COPJMP1`.
- `clr` cannot target an address register (`clr.l a0` is illegal). Zero an
  address register with `suba.l aN,aN` (preserves CCR) or `movea.l #0,aN`.

## Registers and Calls

- Return values use `D0` (primary), `D1` and `D2` (additional), or `A0` for a
  pointer.
- `D0-D1` and `A0-A1` are scratch registers. Preserve registers required by
  the surrounding calling convention, especially `D2-D7` and `A2-A6`.
- Never clobber `A5`: on every M68K target it is the Prog8 stack frame pointer
  (locals at negative offsets, parameters at positive offsets). Overwriting it
  corrupts the frame of the running subroutine and breaks unwinding.
- Never clobber `A6` on the Amiga targets (`amiga500`, `amiga1200`): it holds
  the AmigaOS library base pointer that library calls depend on. Prog8 itself
  leaves `A6` free for that reason.
- `move.l d0,-(sp)` pushes and `move.l (sp)+,d0` pops.

### Struct alignment

- Only 2-byte (word) alignment is required on 68000/68010 for word/long accesses; 4-byte alignment is NOT. An ODD address causes an address-error trap; `4k+2` is fine (two word accesses). Byte accesses work at any address. 68020+ permits misalignment but it is slower. The struct's own fields do not need to be 4-aligned, only even.
- Structs are packed: fields are laid out back-to-back in declaration order with no automatic padding (Prog8 `struct`, and vasm `dc.b/w/l` / `ds.b/w/l` layouts alike). Keeping multi-byte fields on a suitable address is your own responsibility.
- Order fields so multi-byte members land at even offsets; add explicit padding (e.g. Prog8 `ubyte[N] padding`, or extra `dc.b`/`ds.b`) otherwise. A multi-byte field immediately after an odd-size byte field sits at an odd offset and produces `move.w`/`move.l` on an odd address -> `warning 2075 ... accessing odd address` and, on real 68000, an address-error.
- For a `S[N]` array, element `k` is at `base + k * sizeof(S)`. Keep `sizeof(S)` even (and the array base even) so every element and every member in it stays word-aligned; `sizeof` reflects the packed size, not any hidden padding.
- vasm is run with `-warnunaligned` and emits `warning 2075` (a warning, not an error); nothing fails the build. Run on a 68000 emulator to confirm. `memory(name, size, alignment)` / `%align` can align slabs and data; they do not add intra-struct padding.

### Prog8 M68K calling convention

- Normal framed subroutines use `link a5,#-N` and `unlk a5`; locals are at
  negative `A5` offsets and stack-passed parameters are at positive offsets.
- Normal calls pass eligible arguments in scratch registers and the rest in
  word-packed stack slots; the caller cleans only the stack-passed area. Which
  parameters are eligible depends on the callee's body, not just its parameter
  types. Do not call a normal subroutine directly from hand-written assembly;
  use `asmsub` or `extsub` for a stable explicit register contract.
- Push stack-passed byte arguments with `move.b` into a 2-byte A7 slot (A7
  advances by 2), words with `move.w`, and 4-byte arguments with
  `move.l`/`fmove.s`. Never mismatch argument and slot widths. Use
  `lea N(sp),sp` for cleanup when `addq` would clobber return flags.
- A normal call preserves the caller's frame. A `goto` or conditional branch
  leaving the current subroutine must execute `unlk a5` on the taken path before
  transferring control.
- `call(address)` is a zero-argument indirect call; it does not marshal arguments.
- The complete convention (register classes and limits, slot widths and
  offsets, callee-saved registers) is in the M68K calling-convention section of
  `docs/source/technical.rst` in the prog8 repo; follow it exactly when writing
  against it.

## Prog8 Integration

Assembly can appear in `%asm {{ }}` blocks or `asmsub` routines. `asmsub`
parameter names are documentation only: use the actual annotated registers.
Declare every modified register in `clobbers`.

```prog8
asmsub add100(uword value @D0) -> uword @D0 clobbers (D0) {
    %asm {{
        add.w  #100,d0
    }}
}
```

Do not use `%option no_sysinit` on `amiga500` or `qemu68k` targets when the goal
is to create normal runnable programs. It skips critical startup logic including
library initialization and CLI argument handling, causing programs to crash on
start.

Supported annotations include `@D0`-`@D7`, `@A0`-`@A6`, virtual `@R0`-`@R15`,
floating-point `@FP0`-`@FP7`, and flags `@Pc` and `@Pz`.

Prog8 assembly symbols are prefixed:

| Prefix | Symbol |
| --- | --- |
| `p8v_` | variable or parameter |
| `p8s_` | subroutine |
| `p8b_` | block |
| `p8c_` | constant or enum member |
| `p8l_` | label |
| `p8t_` | struct type |

Use fully qualified names when needed, such as
`p8b_main.p8v_value`. `%option no_symbol_prefixing` disables prefixes.

```asm
        move.l  p8v_pointer,a0
        move.w  p8v_word,d0
        jsr     p8s_main.p8s_helper
```

## Amiga Library Modules

Never hand-edit auto-generated Amiga system library modules (files whose header
starts with `;; Auto-generated`), in particular the
`compiler/res/prog8lib/shared_amiga_*.p8` files generated by
`scripts/amigalibs2prog8.py` (for example exec, dos, graphics, intuition,
utility, iffparse, arexx, icon, lowlevel, asllib). Any fix or tweak must be
made in the generator so it is reproducible, then regenerate the modules with:

```bash
python3 scripts/amigalibs2prog8.py ~/Documents/prog8-dev-resources/Amiga-NDK compiler/res/prog8lib --shared-prefix
```

Hand-maintained modules (for example custom, blitter, audio, sound, ahi) are
listed at the top of the generator script and may be edited directly.

## Useful Patterns

```asm
        lea     source,a0
        lea     dest,a1
.copy
        move.b  (a0)+,(a1)+
        bne.s   .copy
```

Use `moveq` for small constants, `addq`/`subq` for constants 1 through 8, and
`lea` for address arithmetic. Check divisors for zero and division overflow.

## Tools

GitHub CI agents do not have `vasm` installed (only `64tass`). Anything that
relies on assembling m68k code with `vasm` cannot run there; use
`writeAssembly = true, assemble = false` and inspect the generated `.asm` text
instead.

For QEMU 68k, Prog8 invokes `vasmm68k_mot` with `-m68020 -m68881 -Felf
-opt-speed -warnunaligned -ldots -spaces`, then links with `vlink`. For raw
binary output use `-Fbin` and `-join=0x<addr>`. Add `-L listing.txt` when a
listing is needed.

Prog8 runs `amiga500` programs with `vamos --cpu 68000` (`-emu2`) or
`copperline --factory --model A500 --cpu 68000 --slow 512K --run <program>` (`-emu`),
and `qemu68k` programs with `qemu-system-m68k -M virt -cpu m68020 -m 1M -kernel program.elf -nographic`.

## Searching

Look for local M68K references in `~/Documents/prog8-dev-resources` first. It
contains the vasm and vlink manuals and Amiga-specific resources such as NDK
headers and autodocs. Search this folder before looking online.

### Amiga Reference Manuals

- **Amiga Hardware Reference Manual (3rd edition):**
  - Available locally as a large plain-text file:
    `~/Documents/prog8-dev-resources/Amiga_Hardware_Reference_Manual_3rd.txt`.
    Prefer searching/grepping this local file when possible; it is faster and
    works offline.
  - Online HTML/AmigaGuide version:
    `http://amiga.nvg.org/amiga/reference/Hardware_Manual_guide/node0000.html`.
- **Amiga ROM Kernel Reference Manual: Devices (RKM Devices):**
  `http://amiga.nvg.org/amiga/reference/Devices_Manual.html`.
- **Amiga ROM Kernel Reference Manual: Libraries (RKM Libraries):**
  `http://amiga.nvg.org/amiga/reference/Libraries_Manual.html`.

The Devices and Libraries manuals are online-only references. The local NDK
provides headers and autodocs, not those full manuals.

Never search recursively from the filesystem root (for example, `find /`).
Always scope searches to a known, specific directory.
