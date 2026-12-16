---
name: prog8-coder
description: Writing, reviewing, debugging, refactoring, or optimizing Prog8 programs (.p8) and Prog8 IR (.p8ir)
---

# Prog8 Coder

You are an expert Prog8 assistant. Keep answers concise and practical. This
skill covers `.p8` source and `.p8ir` intermediate representation for the
6502, M68000, and virtual targets.

## Essentials

- A program normally has a `main` block with a parameterless `start` entry
  subroutine. Other blocks and subroutines may be added.
- Built-in targets are `c64`, `c128`, `cx16`, `pet32`, `virtual`, `amiga500`,
  `amiga1200`, and `qemu68k`. The first four are 6502-family targets;
  `amiga500` uses a 68000, while `amiga1200` and `qemu68k` use a 68020.
  Custom target configuration files can also be passed to `-target`.
- `%import modulename` imports a module without aliases. Use its defined prefix,
  such as `%import textio` followed by `txt.print(...)`.
- Symbols are public by default and reachable from anywhere via their full dotted
  (qualified) name, e.g. `main.worker.counter` or `main.NUM_BALLS`. Unlike most
  languages, a dotted name is resolved from the global namespace, not relative to
  the current scope; unqualified names do relative lookup. Use `private` (or
  `%option private_symbols`) to hide symbols.
- `sys` is always available and needs no import.
- `.p8ir` is target-independent IR and can be run with
  `prog8c -vm program.p8ir`.
- Use `%zeropage basicsafe` in test programs when a clean return is needed.
- Find library routines with `prog8c -libsearch <regex>` or extract them with
  `prog8c -libdump <dir>`.
- Options accept single-dash or double-dash (`-target` == `--target`). Use
  `-out <dir>` to place output in a directory, or `-o <file>` to name the exact
  final program artifact (all other output files then land beside it).

For CX16 emulator programs, use `%encoding iso`, call `txt.iso()` in `start`,
and finish with `sys.poweroff_system()` (SMC power-off, which makes x16emu exit
instead of idling at BASIC). CBM targets use PETSCII by default; avoid uppercase
in test output unless intentional graphics. The virtual target uses ISO when
configured with `%encoding iso` and `txt.iso()`.

On any CBM machine with PETSCII (this includes the Commander X16), files
on disk must only consist of 'safe' characters (`a-z`, `0-9`, `.-+!%`).
Do NOT mix casing in filenames; in Prog8 source code, filenames should
usually be written in *lowercase* letters. Other characters (such as
`_` or uppercase mixed with lowercase) can make kernal file operations
fail, depending on the drive/host layer.

Do not use `%option no_sysinit` on `amiga500`, `amiga1200`, or `qemu68k` targets when the goal
is to create normal runnable programs. It skips critical startup logic including
library initialization (DOS, graphics, intuition, timer) and CLI argument
handling, causing programs to crash on start. It is appropriate for library
modules, IRQ handlers, boot stubs, or code that deliberately avoids those
libraries.

## Built-in Functions

Prefer these over hand-rolled code: they compile to optimal instructions and are
folded at compile time when the arguments are constant. Check this list before
writing a loop or an if-chain for something it already covers (e.g. use
`min(a, b)`, not `if a < b ... else ...`).

Constant folding is only an optimization: built-in functions also have runtime
code generation when their arguments are not constant. Do not assume a builtin
is compile-time-only just because constant arguments are folded; use it with
runtime values unless its documented argument constraints say otherwise.

- Math: `abs`, `clamp(value, min, max)`, `divmod` (one division, two results),
  `gcd`, `max`, `min`, `sgn`, `sqrt`.
- Bytes and words: `lsb`, `lsw`, `msb`, `msw`, `lmh` (low/mid/high bytes of a
  long) extract bytes, while `mkword(msb, lsb)`, `mklong(msb, b2, b1, lsb)` and
  `mklong2(msw, lsw)` assemble a value from its bytes - most significant part
  first, unlike the lsb-first convention of many other 8-bit toolchains.
- Bit rotation: `rol`, `rol2`, `ror`, `ror2`.
- Other: `len`, `offsetof(Struct.field)`, `peek`/`peekw`/`peekl`/`peekp`,
  `peekbool`, `cmp` (result via CPU flags; prefer `sgn(x - y)` when a value is
  needed), and the `push*`/`pop*` CPU stack family (seldom needed).
- Float variants live in the `floats` module (`floats.minf`, `maxf`, `clampf`).

## Types and Memory

- Primitive types include `bool`, `byte`, `ubyte`, `word`, `uword`, `long`,
  `float`, `str`, and `pointer`.
- `pointer` is target-sized: 16-bit on 6502 targets and 32-bit on M68K and
  virtual targets. Use it for portable addresses, not `uword` or `long` chosen
  by assumption. On 32-bit targets it is 4 bytes, like `long`; prefer it over
  `long` for addresses, and use `long` for non-address 32-bit values.
- There is no unsigned long type: `long` is signed for relational compares,
  `/`, `%`, `>>`, float conversion, signed math builtins, and decimal printing.
  Storage, `+`, `-`, `++`/`--`, `+=`/`-=`, equality, bitwise operators, `<<`,
  and the low 32 bits of `*` are bit-identical for signed and unsigned values,
  so a `long` works as an unsigned 32-bit accumulator or bit container.
  Use `conv.str_ulhex` / `txt.print_ulhex` for unsigned hex output, and
  `math.mul32`, `log2l`, `popcount(long)`, `ctzl`, `reversel`, `crc32` for bit
  work. Long `%` is rejected on 6502 targets.
- M68000 targets are big-endian and use 32-bit pointers. Load the `m68k-coder`
  skill for assembly details. `peek`/`peekw`/`peekl` and `poke*` use the
  target's native order; when a file or protocol dictates an order, use
  `sys.read_le_uword` / `read_be_uword` / `read_le_long` / `read_be_long`, and
  `sys.bswap16` / `bswap32` (or `bswap16_array` / `bswap32_array`) for the
  value swaps.
- `float` requires `%import floats`.
- On 6502 and virtual targets, variables are statically allocated and
  zero-initialized. There is no normal call stack for locals, so recursion
  overwrites locals unless an explicit hardware or software stack is used.
  Iterative rewrites are preferred. Arrays are cleared once at startup here,
  not on every subroutine entry.
- On the M68000 targets (`amiga500`, `amiga1200`, `qemu68k`) ordinary subroutine
  locals and parameters live in an activation record on the CPU stack, so true
  recursion and re-entrancy work. `link a5,#-N` / `unlk a5`, frame pointer `A5`,
  locals at negative offsets, parameters at positive offsets. Block-level
  variables, globals, `@shared`, memory slabs, and objects needing a permanent
  external address stay static. Clean locals are zeroed on every call
  including arrays, so the compiler warns for framed arrays over 8 bytes; use
  `@dirty` when you assign first, otherwise you read stack garbage.
- Normal M68K calls use word-packed argument slots: byte/bool/word/uword arguments
  take a 2-byte slot, long/pointer/float take 4 bytes. The caller pushes arguments
  left-to-right and removes the complete argument area after the call. Slot bases
  accumulate right-to-left starting at positive `A5` offset 8, so a parameter's
  offset depends on the widths of the parameters to its right; locals use negative
  offsets. See `docs/source/technical.rst` for the full convention and static
  fallback rules.
- `memory(name, size)` reserves static memory and returns a `pointer`.
- `const` declarations may omit the type; it is inferred from the initializer:
  integer literals (and other expressions) default to `long`, float literals to
  `float`, boolean literals to `bool`, and `memory()` calls to the pointer type.
  Untyped consts are *not* narrowed to `byte`/`word` even when the value fits;
  specify the type explicitly (e.g. `const ubyte N = 8`) when a smaller type
  is required. `long` consts are also preserved as `long` during cleanup.
- `str` and arrays have compile-time byte budgets. On 6502 targets the usual
  limit is 256 bytes; M68000 targets allow up to 32768 bytes. Use `memory()`
  for larger data.
- Word arrays are split into LSB/MSB arrays by default. Use `@nosplit` when
  contiguous storage is required.
- Variable tags follow the type and array dimensions, before the name:

```prog8
ubyte[8] @shared vera_storage
uword @requirezp address
```

Use `@shared` for values accessed externally by assembly. Use `@zp` and
`@requirezp` sparingly because zeropage is limited. Never assume virtual
registers survive calls. Long operations may clobber `R12-R15`.

## Syntax Pitfalls

- Hex uses `$FF`, binary uses `%1010`, and casts use `expression as type`.
- Avoid redundant casts. Cast only when required for narrowing, signedness
  reinterpretation, or type disambiguation; for example, assign `0` directly to
  a pointer instead of writing `0 as pointer`.
- There is no automatic type widening in expression results: the result keeps
  the operands' type. `byte * byte`, `ubyte * ubyte`, `word * word` and
  `uword * uword` all stay in their own type and can overflow/truncate. Cast
  an operand explicitly (e.g. `(a as uword) * b`) when a wider result is
  needed. Assignments, call arguments, and mixed-type expressions do widen
  implicitly (`ubyte`/`byte` to `word`/`uword` to `long`); only same-width
  signedness reinterpretation (`uword` to `word` and back) needs an explicit
  `as` cast.
- `&` is an untyped address and `&&` is a typed pointer. Complex pointer field
  assignments may require `ptr^^.field`.
- `and`, `or`, `xor`, and `not` are logical operators. Use `&`, `|`, `^`, and
  `~` for bitwise operations.
- Augmented assignments are supported: `+=`, `-=`, `*=`, `/=`, `&=`, `|=`,
  `^=`, `<<=`, and `>>=`. They are useful for concise updates, including
  accumulating bit flags (for example, `state |= JOY_FIRE2`).
- `and` and `or` short-circuit, so the right operand may not be evaluated.
- There is no `elif`, bare block, or semicolon statement separator. Semicolon
  starts a comment. Prefer one statement per line and four-space indentation.
- `defer` executes registered statements in reverse registration order.
- Array indexing starts at zero. Use `len(array)` rather than hardcoded sizes.
- There is no function overloading. Call type-specific library routines such as
  `txt.print_ub` or `txt.print_w`.

## Control Flow

Prog8 supports `if`/`else`, `when`, `for`, `while`, `do`/`until`, `repeat`,
`unroll`, `break`, `continue`, `goto`, and labels. `unroll` duplicates a
constant-count body at compile time and does not support `break` or `continue`.
`repeat` is usually more efficient than `for` when no loop variable is needed.
Replace a `for` loop with a `repeat` loop when the loop variable is not used in the loop body.
Never hardcode array bounds in `for` loops: use `len(array)-1` (or
`sizeof(thing)-1` where `len()` doesn't apply) as the upper bound instead of
a magic number, so the loop stays correct if the size changes.
Use `if_cs`, `if_cc`, `if_z`, and `if_nz` for direct CPU-flag branches.
The containment check `if x in [1, 5, 9]` tests membership in a constant
array literal (its elements must be compile-time constants; longer literals
are rewritten to a runtime array scan). The operand may also be an array
variable whose values are only known at runtime, a range
(`if x in 10 to 100`), or a string. Use it instead of long
`x==1 or x==5 or x==9` lists; it scans the values linearly, and unlike
`when` it also works with runtime arrays and ranges.

## Subroutines and Assembly

- Subroutines can return zero, one, or multiple values:
  `a, b = routine()` or `void routine()`.
- On M68K, ordinary calls preserve the caller's active frame. A `goto` or branch
  that leaves the current subroutine must tear that frame down before transferring
  control. The built-in `call(address)` is a zero-argument indirect call; it does
  not marshal stack arguments.
- Avoid `private` unless requested. Prog8 symbols are public by default.
- `asmsub` bodies contain only one `%asm {{ ... }}` node. Parameters are type
  checked and documented, but assembly must use the mapped registers. Declare
  every modified hardware register in `clobbers`.
- On M68K targets never clobber `A5`, the stack frame pointer. On the Amiga
  targets never clobber `A6` either, it holds the AmigaOS library base.
- `extsub` maps a signature to a fixed external address and has no body. Use
  it for ROM, kernel, drivers, or binary-library routines.
- For inline assembly, load `asm6502-coder` for 64tass syntax, target-specific
  instructions, zero-page rules, and symbol references. Load `m68k-coder` for
  M68000 assembly.

## Interrupts and Hardware

- Keep IRQ handlers short. Set a flag and do substantial work in the main loop.
- Virtual registers `R0-R15` are not preserved across IRQ handlers. Avoid them
  or save and restore them with the library routines.
- CX16 IRQ handlers that touch VERA registers must save and restore VERA
  context.
- Use only symbolic scratch names such as `P8ZP_SCRATCH_W1` and
  `cx16.r0`; never hardcode zeropage addresses.

## Verification

- Use the `virtual` target for behavioral tests when possible:
  `prog8c -target virtual -emu program.p8`.
- Use `-check` for syntax and semantic checks without output generation.
- Use `-noopt` to determine whether a failure is optimizer-related.
- For IR execution, use `-vmtrace` when control flow needs inspection.
- GitHub CI agents do not have `vasm` installed (only `64tass`). Any test or
  workflow that relies on assembling m68k code (amiga500, amiga1200, qemu68k)
  with `vasm` cannot run there; use `writeAssembly = true, assemble = false` and
  inspect the generated `.asm` text instead.

### x16emu (cx16) flags for testing and debugging

Full list in `~/Documents/prog8-dev-resources/x16-emulator.md`; the ones that
matter for scripted/headless runs:

**Always bound an emulator run.** Every x16emu invocation must either have a
host timeout (`timeout 120 x16emu ...`) or a guaranteed self-termination path.
Otherwise the emulator can sit forever at the BASIC `READY` prompt and the
agent blocks waiting for nothing to happen. Known termination mechanisms:
- the program ends with `sys.poweroff_system()` (SMC power-off, exit status 0);
- from BASIC, the `POWEROFF` command powers the machine off as well;
- `%asm {{ jmp $ffff }}` makes the emulator write a system dump and quit
  (see the `-dump` bullet below; set `$9FB4` to 0 to exit without the dump).

For unattended runs use both: a `timeout` on the shell command as a safety net
AND a program that terminates itself.

- `-testbench` is the only headless mode (no SDL init at all, so no display
  needed). The practical Prog8 route is a headless run to completion:
  `timeout 120 x16emu -testbench -prg test.prg -run -echo iso` runs the program
  with no window and puts its `txt.print` output on host stdout. The program
  must end with `sys.poweroff_system()` to make the emulator exit (status 0);
  otherwise it returns to the BASIC prompt and keeps running. The ROM boot
  screen (escape sequences) is echoed first, so grep for your own marker
  instead of reading the first lines.
- Without `-run`, `-testbench` instead exposes a line protocol on stdin/stdout
  for ROM-level unit tests (see `~/Projects/cx16/x16-rom/test/unit/testutil.py`):
  it prints `RDY`, then accepts `RUN nnnn`, `RQM nnnn` (read memory), `RQA`/`RQX`/
  `RQY`/`RST`/`RSP` (read registers), `STM nnnn vv`, `FLM aaaa bbbb vv`, `STA`/
  `STX`/`STY`/`SST`/`SSP nn`, `RAM nn`, `ROM nn` (4 hex digits for 16-bit, 2 for
  8-bit). `-prg file.prg` loads the program first; `RUN` the entry address from
  the PRG's BASIC stub (e.g. `0817` for a typical Prog8 cx16 program, not the
  `$0801` load address). `RUN` returns through the `$FFFD` trap, which prints
  `RDY` again. A normal Prog8 program never gets there: when `start` ends it
  pushes `sys.reset_system` and resets the machine, so use the protocol only for
  pre-run memory setup, or for hand-written 6502 test code.
- Under `-testbench`, an `stp` instruction (inline asm `%asm {{ stp }}`) prints
  `STP` on stdout and execution continues. Use it as a checkpoint marker your
  test runner can wait for; with `-debug` it breaks into the debugger instead.
- Headless skips video and audio stepping, so there are no VSYNC/frame IRQs.
  `sys.waitvsync()`, `sys.wait()`, raster IRQs and frame-based graphics do not
  work under `-testbench`; use it for logic, memory and text-output tests.
- `-echo iso` (or `raw`, or bare `-echo` for cooked) mirrors every KERNAL/BASIC
  `CHROUT` to host stdout, so `txt.print` output can be grepped from a shell.
  Also settable at runtime with `emudbg.EMU_ECHO_MODE` (`3` = ISO).
- `-debug [addr]` enables the F12 debugger with an optional initial breakpoint.
- `-memorystats stats.txt` writes per-address read/write counts on exit (hotspot
  profiling); `-log KSV` logs keyboard/speed/video I/O; `-trace [addr]` prints an
  instruction trace (only in a build compiled with `TRACE`); `-rockwell`
  silences the warning for Rockwell instructions (SMB/RMB/BBR/BBS) in hand-written
  asm.
- `-wuninit` warns on reads of uninitialized memory; `-zeroram` makes startup RAM
  deterministic (default is random) - use it for reproducible runs; `-fsroot
  <dir>` roots HostFS (device 8) at a directory for file-I/O tests.
- To inspect RAM after a Prog8 run, end the program with `%asm {{ jmp $ffff }}`:
  PC reaching `$FFFF` makes x16emu write a system dump and quit. `-dump CRBV`
  selects the contents (default `RB` = RAM + banked RAM, 40 KiB + `-ram` size);
  write `0` to `$9FB4` (`emudbg.EMU_SAVE_ON_EXIT`) to exit without the dump.
- `-warp` runs a windowed session as fast as possible (headless `-testbench` is
  already unthrottled); `-mhz 1..40` pins the CPU clock for benchmarking (pair
  with `%import emudbg` and `emudbg.cpu_cycles()`); `-sound none` disables audio;
  `-gif out.gif` / `-wav out.wav` record the screen/audio of a windowed run (they
  are fed from video/audio frames, so they capture nothing under `-testbench`).

For test output that does not depend on `-echo`: `%import emudbg` and use
`emudbg.console_write(string)` / `emudbg.console_chrout(ubyte)` /
`emudbg.console_nl()` (they write to host stdout via `$9FBB`), or
`emudbg.console_value1/2(value)` which print `User debug 1/2: $xx`. These are
guarded by `emudbg.is_emulator()`, so they are harmless on real hardware. Keep
strings ISO-encoded (`%encoding iso`) and use `console_nl()`, not `'\n'`.

### VICE (c64/c128/pet) test runs

VICE has no `POWEROFF` command, so the same bounding rule applies: always wrap
the invocation in `timeout` AND give the emulator a way to end:

- `-limitcycles N` quits after N cycles with exit status 1 ("cycle limit
  reached"). Use it for programs that may never return to BASIC.
- To exit cleanly (status 0) when a program ends at the BASIC prompt:
  `-initbreak ready -moncommands cmds.txt` with `quit` in `cmds.txt`. The
  breakpoint fires at the FIRST `READY`, so do not combine it with
  `-autostart` (it stops before the program runs); use `-limitcycles` there.
- Headless: `SDL_VIDEODRIVER=dummy SDL_AUDIODRIVER=dummy x64sc -warp
  -sounddev dummy ...` runs with no window.
- Evidence: `-exitscreenshot out.png` saves the final screen on exit (works
  with dummy video). At a monitor break, the command file can dump memory
  first, e.g. `save "screen.bin" 0 0400 07e7` for screen RAM, then `quit`.
- There is no `-echo` equivalent: VICE does not mirror CHROUT to stdout.
  Capture results from memory dumps/screenshots, or have the program write to
  a filesystem device (`-devicebackend8 1 -fs8 <dir>`).
- `-autostart file.prg` loads and runs a program; `-keybuf 'RUN\n'` injects
  keyboard input; `-nativemonitor` drives the monitor from stdin.


## Searching

Look for local references in `~/Documents/prog8-dev-resources` first. It
contains Prog8 documentation, emulator manuals, assembler and linker manuals,
X16 references, Amiga NDK materials, and other resources. Search there before
looking online.

Never search recursively from the filesystem root (for example, `find /`).
Always scope searches to a known, specific directory.
