# Signed divmod on the 6502 targets: validated solution (record, not merged)

Record of a validated solution for signed `divmod()` support on the 6502
targets, kept for a future compiler version. The changes were implemented and
verified in a working session (December 2026) but have been reverted and are
not merged; this document preserves the design and the pitfalls that were
discovered, so the work does not have to be rediscovered.

Currently the state on master is:

- `prog8_math.divmod_b_asm` (compiler/res/prog8lib/math.asm) saves the
  remainder in its proc-local `_remainder` without sign-correcting it: only
  the quotient sign is fixed. The codegen never reads `_remainder`, so the bug
  is latent.
- `BuiltinFuncGen.funcDivmod` (codeGenIntermediate) rejects signed divmod on
  6502 targets ("no signed divmod support on 6502 yet"), so the backend
  opcodes are unreachable from source.
- `sdivModRegisters` (codeGenNew6502, InstrArithmetic.kt) is a bare `TODO()`
  that throws if reached.
- `sdivModImmediate` delegates to the unsigned `divModImmediate` path, so a
  runtime signed dividend with an immediate divisor gets incorrect results;
  fully constant calls such as `divmod__byte(-7, 3)` are folded separately.

## Semantics to implement

Truncating (C-style) semantics, matching what the virtual machine's
`InsSDIVMOD` / `InsSDIVMODR` instructions already do (`VirtualMachine.kt`,
using Kotlin `/` and `%` on `Byte`/`Short`):

- the quotient is truncated toward zero,
- the quotient is negated when the operand signs differ,
- the remainder takes the sign of the *dividend*.

Note the last two conditions are not the same: for `7 / -3` the quotient is
negated but the remainder stays positive. A routine that only tracks the
combined sign (dividend XOR divisor) cannot satisfy both - this is exactly why
`divmod_b_asm` needs a second saved sign (see below) rather than reusing its
existing `php` flag.

## 1. `prog8_math.divmod_b_asm` (compiler/res/prog8lib/math.asm)

Push the original dividend with `pha` before taking absolute values (a second
stack slot; the routine must stay balanced: two pushes, two pops). After the
unsigned division, store the remainder in `_remainder` as today, restore the
quotient sign flag with `plp` and negate the quotient when needed, then `pla`
the original dividend and use its N flag: when the dividend was negative,
negate `_remainder`. The existing negate idiom is `eor #$ff / sec / adc #0`.
Do not change the routine's register contract otherwise; generated code only
reads the quotient in `Y`.

## 2. new 6502 backend (codeGenNew6502, InstrArithmetic.kt)

- `sdivModRegisters`: take the absolute values of dividend and divisor, call
  the existing unsigned `prog8_math.divmod_ub_asm` / `divmod_uw_asm`, then
  apply the truncating-division signs.
  - Byte: keep the original dividend in `P8ZP_SCRATCH_B1`, push it with `pha`;
    `php` the quotient sign (dividend XOR divisor) before taking absolute
    values. After the unsigned call (quotient in `Y`, remainder in `A`), save
    the remainder into the remainder register, `plp` and fix the quotient in
    `Y`, then `pla` the original dividend; if its N flag is set, negate the
    saved remainder.
  - Word: `php` the dividend sign, negate the dividend in place, copy it to
    `P8ZP_SCRATCH_W1`, store the divisor sign bit (`and #128`) in
    `P8ZP_SCRATCH_REG` (the unsigned routine leaves it intact), negate the
    divisor in place, then `jsr prog8_math.divmod_uw_asm`. It returns the
    quotient in `A/Y` and the remainder in `P8ZP_SCRATCH_W2`; copy both back,
    `plp`, then negate quotient and/or remainder for the sign combination
    (dividend negative, divisor positive: both; dividend negative, divisor
    negative: remainder only; dividend positive, divisor negative: quotient
    only).
- `sdivModImmediate`: do NOT delegate to the unsigned `divModImmediate` path.
  The immediate divisor's sign is known at compile time, so use `abs(value)`,
  save the dividend sign with `php`, call `divmod_ub_asm` (byte, dividend in
  `A`, `ldy #abs(value)`) or `divmod_uw_asm` (word, dividend in `W1`, divisor
  in `A/Y`), save the remainder first, `plp`, and apply the same sign rules
  with separate label paths for a negative and a positive immediate divisor.
  Fully constant calls such as `divmod__byte(-7, 3)` are folded separately.
- Pitfall that cost a debugging round last time: in the word immediate path,
  the negative-dividend branch negated the destination register in place and
  jumped straight to the division, skipping the copy of the (now positive)
  dividend into `P8ZP_SCRATCH_W1` that `divmod_uw_asm` reads. The sequence
  must be: negate the destination in place if negative, then ALWAYS copy the
  destination into the scratch word before the call. The byte path divides
  from `A` directly and has no such copy.
- Note the codebase style avoids literal `$ff`/`$80` in Kotlin string
  literals (Kotlin interpolation trap); the codegen writes decimal operands
  such as `eor #255` / `and #128`.

## 3. Front end (codeGenIntermediate, BuiltinFuncGen.kt)

Remove the early `signed && cpu.is6502` error in `funcDivmod` so signed
divmod reaches the backend. The virtual and m68k targets were unaffected
either way (`CpuType.is6502` is false there).

## 4. Tests (compiler/test/codegeneration/TestSignedDivmod.kt, to recreate)

ksim65 execution tests via `compileText(Cx16Target(), optimize=true, ...,
newCodegen = true)` + `result.simulate()`, following the harness in
`TestNewCodegenLoopCounter` / `TestExecution6502` (`%zeropage basicsafe`,
`%option no_sysinit`, `%launcher none`, `%address $1000`). Cover all four
operand sign combinations for byte and word, with both an immediate divisor
(the generic `divmod()` call needs all arguments to infer the same type, so
declare `const byte`/`const word` divisors) and a variable divisor, asserting
quotient and remainder. One more test calls `prog8_math.divmod_b_asm` directly
from inline assembly and reads back `prog8_math.divmod_b_asm._remainder`
(fully qualified references to `.proc`-local labels do assemble in 64tass).

Test-authoring gotcha: on the cx16 target, memory-mapped variables placed at
`$02`-`$21` collide with the virtual registers `cx16.r0`-`cx16.r15`, which the
multi-value return machinery uses as scratch. Map result variables at `$c000`
and up.

## 5. Documentation when it lands

- `docs/source/libraries.rst`: extend the `divmod()` entry with the signed
  byte/word variants, their target availability, and the remainder
  sign convention.
- `docs/source/todo.rst`: remove the signed divmod bullets; keep the signed
  `%` item.
