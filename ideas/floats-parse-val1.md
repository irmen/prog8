# Design doc: floats.parse() and the ROM VAL_1 workspace side effect

Status: section 5.4 (pure parser) implemented in `examples/cx16/floatparse.p8` as `parse()`, not yet in the library; sections 5.1, 5.2 and 5.3 unchanged (5.3 user manual and todo entries updated)
Date: 2026-12-09 (5.4 implementation status: 2026-12-10)
References:

- prog8 issue: <https://github.com/irmen/prog8/issues/259> ("floats.parse(str num) consumes memory in low ram with every call")
- x16-rom issue: <https://github.com/X16Community/x16-rom/issues/240> ("VAL_1 as written is the only MATH routine that requires BASIC ZP to be intact", open since 2023-12-18)
- x16-rom issue #242 comment on why the current implementation is problematic: <https://github.com/commanderx16/x16-rom/issues/242#issuecomment-1080256482>
- Existing pure-parser alternative in this repo: `examples/cx16/floatparse.p8` (parse at line 350)
- ROM source verified against the local checkout `~/Projects/cx16/x16-rom` (re-checked at master 7ed00bc, 2026-12-09: no changes to `math/code25.s`, `basic/code17.s`, `basic/code14.s`, `cfg/x16.cfginc` since the original check at fbe32a6; the VAL_1 / val_str code itself has not changed since Sep 2024, so it matches the R49 behaviour reported in the issue). All symbol addresses re-confirmed against `build/x16/basic.sym` at that revision.
- x16-rom issue #240 comment linking this repo's pure parser: <https://github.com/X16Community/x16-rom/issues/240#issuecomment-4101708331>

## 1. Summary

`floats.parse()` in `compiler/res/prog8lib/cx16/floats.p8` jumps to the KERNAL FP-library
entry `VAL_1` ($FE09). `VAL_1` is a thin shim into BASIC's `VAL`: it copies the input string
into the BASIC string heap and parses it there. As a consequence:

1. every call permanently consumes `length+1` bytes of the BASIC string heap, because the
   heap pointer `FRETOP` ($03E7:$03E8) is decremented and stored back and nothing ever
   restores it or runs garbage collection outside BASIC;
2. the copy is written into whatever RAM `FRETOP` currently points into, so a non-BASIC
   program that fills low RAM gets corrupted at a drifting address;
3. the whole path requires the BASIC zero page to be intact (`CHRGET`, `TXTPTR`, `FAC`,
   `INDEX/INDEX1`, `DSCTMP`, `GARBFL`), which is exactly what x16-rom issue #240 records.

prog8 issue #259 is correct about the observable behaviour and its address analysis checks
out against the ROM source, but it frames the mechanism as an "undocumented workspace
pointer" and proposes a fix (save/restore of the pointer around the call) that does not
actually remove the corruption, and it does not engage with the BASIC-zero-page dependency
that is the core of the known ROM issue.

This doc records the verified mechanism, the gaps in the issue analysis, one additional
prog8-side hazard found while checking it (zero page pool overlap), and a small library
workaround.

## 2. Verified ROM behaviour

Call chain (addresses from `build/x16/basic.sym`):

```
floats.parse(str) [cx16/floats.p8]
  -> prog8_lib.strlen, then X/Y = string ptr, A = length
  -> VAL_1     $FE09 -> $F52C  (math/code25.s val_1: X/Y -> index/index1, A==0 test, jmp val_str)
  -> val_str   $DF24  (basic/code17.s:12-50)
       save txtptr, index1
       A = length+1            (pha / inc at lines 23-24; length 255 takes the error path)
       jsr strspa $DBB6        (basic/code14.s:93)
         jsr getspa $DC35      (basic/code14.s:156-175)
             target = fretop - length-1        (eor #255 / sec / adc fretop)
             if target < strend -> garbag $DC5E (garbage collect, else BASIC error handler)
             fretop = target                    (strfre, lines 168-171: stored back, PERMANENT)
             frespc = target
         dsctmp = [length, target.lo, target.hi]   (dsctmp = fac = $C3)
       txtptr ($EE/$EF) = target               (the copy destination)
       copy length bytes from (index1) to (txtptr), then NUL terminator
       jsr chrgot; jsr finh -> fin             (float input, basic/code17.s:166+)
       restore txtptr
  -> result in FAC1 ($C3)
```

Key facts:

- `FRETOP` ($03E7:$03E8) is BASIC's "top of string free space"; `STREND` ($03E5:$03E6) is
  the end of program variables/arrays. KERNAL init sets `FRETOP` to `memtop` ($9F00 by
  default, `kernal/drivers/x16/memory.s`). The heap grows downward from `FRETOP`.
- Each `VAL_1` call consumes `length+1` bytes permanently (allocation is `length+1` because
  of the `inc` before `strspa`; the copy writes `length` bytes plus the NUL).
- Outside BASIC nothing ever runs the garbage collector, so the pointer only ever walks
  down until `target < STREND`, at which point `getspa` enters `garbag`: it calls
  `garba2` (which calls `memtop` and walks BASIC's variable/array tables, i.e. reads
  garbage in a non-BASIC program) and finally lands in BASIC's error handler.
- The parse itself runs through `FIN`, which reads characters via the self-modifying
  `CHRGET/CHRGOT` code at $00E7-$00ED using `TXTPTR` at $00EE-$00F3, and clears/uses its
  working area in `qnum` ($F4-$FE). This is the "requires BASIC ZP" part of x16-rom #240.

BASIC-side zero page addresses used by the path (actual CX16 addresses):

| address | symbol | role |
|---|---|---|
| $03E5/$03E6 | strend | lower bound of the string heap |
| $03E7/$03E8 | fretop | top of string free space, decremented permanently per call |
| $03DA | garbfl (alias of `dores`) | GC flag examined by getspa |
| $C3-$C5 | fac / dsctmp | length + allocated target pointer |
| $A9/$AA | index | source string pointer (set by the VAL_1 front end) |
| $E1/$E2 | frespc | new-string pointer, written on every allocation |
| $E7-$ED | chrget/chrgot | self-modifying character fetch routine used by fin |
| $EE-$F3 | txtptr | copy destination during val_str, saved/restored by val_str |

Note: FIN's own working variables (deccnt $BF, tenexp $C0, dptflg $C1, expsgn $C2,
sgnflg $C9) live in the math package's zero page segment ZPMATH ($A9-$D3), not in
BASIC's `qnum` ($F4-$FE, a C64-layout leftover used only by BASIC's INPUT/READ number
parsing). So the path's BASIC zero page footprint is exactly $E1-$E2 plus $E7-$F3
(15 bytes); everything else it uses is already excluded from the compiler's FLOATSAFE
pool.

## 3. Assessment of prog8 issue #259

What the issue gets right (verified against ROM source):

- the full call chain and all quoted addresses ($FE09/$F52C/$DF24/$DBB6/$DC35, the
  $DC5E error path, $A9/$AA, $C3-$C5, $EE/$EF, $03DA);
- the permanent `length+1` consumption and the never-restored pointer;
- the drifting corruption target and the exhaustion window ($981A-$9F00 in their setup);
- FOUT / `floats.tostr` does not touch the heap (the other FP entries only use FAC etc.).

Where it falls short of the known issues in x16-rom #240:

1. **Misframed mechanism.** $03E7/$03E8 is not an undocumented scratch "workspace pointer";
   it is `FRETOP`, and the write is a real BASIC temporary-string allocation that BASIC
   reclaims via garbage collection. That framing matters: it explains why the pointer is
   never restored, why the bound is `STREND`, and what the error path does.
2. **The BASIC zero page dependency is not accounted for.** The report lists TXTPTR,
   INDEX and DSCTMP as incidental scratch, but never mentions that the parse runs through
   `FIN`/`CHRGET`, which is the actual reason x16-rom #240 exists and why the ROM issue's
   "refactor VAL_1 so it does not use any BASIC ZP" was deferred (the Microsoft float-input
   routine is built on CHRGET and cannot simply be lifted out).
3. **The proposed save/restore fix is insufficient.** Restoring `FRETOP` after the call
   stops the downward walk, but a single call still writes `length+1` bytes just below
   `FRETOP` - in a non-BASIC program that is inside the program's own RAM. The corruption
   remains, only at a fixed address instead of a drifting one. It also leaves the
   `STREND` bound check and the GC path intact, and does nothing about the CHRGET
   dependency, so it does not deliver a "pure conversion" contract.
4. Minor measurement inconsistency: a 1-character parse must move the pointer by 2
   (`length+1`), but the report shows $9F00 -> $9EFC (4 bytes) for the first parse of "1".
   The `length+1` rule itself is correct; the sample probably started from a pointer that
   had already moved.

Verdict: known mechanism, previously undocumented consequence, incomplete analysis.
What was already known and described is the *mechanism*: x16-rom #240 records that VAL_1
requires BASIC ZP, and the #242 comment it links (mist64, 2022-03-28) explains the design
intent - the X16 math package was deliberately separated from BASIC so that a
machine-code application can reuse the BASIC zero page as long as it avoids the math
library's area - and states the defect plainly: "VAL_1 ultimately relies on FIN, which
uses CHRGET, which uses a lot of BASIC zero page space". What was *not* described
anywhere before #259 is the string-heap consequence for non-BASIC callers: FRETOP
($03E7/$03E8) permanently walking down through the caller's RAM because nothing outside
BASIC ever runs the garbage collector, with the measured drifting-corruption signature.
#240 frames the problem as zero-page requirements; the heap leak is a new symptom
report of the same mechanism. However, #259 does not take the known issue into account:
it never mentions FIN or CHRGET, frames FRETOP as an undocumented "workspace pointer"
rather than the BASIC string heap, and proposes a save/restore fix that would not stop
the corruption even if implemented as written.

On the "library problem, not a KERNAL issue" framing: both sides are true. Within BASIC the
ROM is fine; but VAL_1 is published in the FP-library jump table for machine-language
callers, and requiring the whole BASIC environment under that contract is a genuine ROM
deficiency - which is what x16-rom #240 records and deliberately defers. Independently of
where the blame sits, the prog8 library currently ships VAL_1 as a pure conversion with no
warning, so the library has to work around it. The existing comment "Safer to use
floats.parse() instead" on the VAL_1 extsub is misleading, because `floats.parse()` is the
same VAL_1 path.

## 4. Additional prog8-side hazard: zero page pool overlap

With floats enabled, the compiler selects `ZeropageType.FLOATSAFE` by default
(`compiler/src/prog8/compiler/Compiler.kt`). For CX16,
`codeCore/src/prog8/code/target/zp/CX16Zeropage.kt` defines the
FLOATSAFE free pool as `$22-$7F` plus `$D4-$FF`. But `$D4-$FE` is BASIC's relocated zero
page (`cfg/x16.cfginc`: ZPBASIC start $00D4, size $002B), of which the VAL_1 path uses
15 bytes (frespc $E1-$E2, chrget $E7-$ED, txtptr $EE-$F3; see section 2).
`removeReservedFromFreePool()` only removes the prog8
scratch bytes and `%zpreserved` ranges (a `%zpallowed` range can only shrink the pool
further), so:

- a `@zp` / `@requirezp` variable allocated in $E1-$E2 (frespc) is silently clobbered by
  every parse (getspa writes it);
- a variable in $E7-$ED destroys the self-modifying CHRGET code, and `VAL_1` then executes
  garbage (program crash);
- a variable in $EE-$F3 (txtptr) is save/restored by `val_str` around the call, so it
  survives, but is used as the copy destination during the call.

Since the allocator fills the pool front-to-back, these addresses are only handed out
after `$22-$7F` is exhausted - a last-resort event. The hazard exists only while
`floats.parse()` goes through VAL_1: the pure parser (5.4) uses no BASIC zero page at all.
(KERNALSAFE has the same overlap of $D4-$FE, but programs without floats do not
reach into BASIC's ZP through the routines they normally call, so it is latent there.)

## 5. Proposed changes

### 5.1 Library fix (small): aim the string heap at a private scratch buffer

Status: shelved. The decision recorded on the issue is to advise against
`floats.parse()`/VAL_1 in the short term and replace it with the pure parser (5.4);
users who need string parsing now are pointed at `examples/cx16/floatparse.p8`. This
wrapper is kept here as the option if a library-side stopgap is ever needed anyway.

Redirect `FRETOP`/`STREND` around the VAL_1 call. `val_str` performs the string copy
itself, so the wrapper only has to save two zero-page words, point them at a private
buffer, call, and restore. Length is a ubyte, so 256 bytes always suffice.

```prog8
    ; module level: 256 bytes of BSS
    ubyte[256] parse_heap

asmsub parse(str value @AY) -> float @FAC1 {
    ; Requires kernal R47 or newer. Parses via ROM VAL_1, but aims BASIC's
    ; string heap (fretop/strend) at a private 256-byte buffer for the
    ; duration of the call, so no caller RAM is consumed or walked.
    %asm {{
        ldx  VAL_1
        cpx  #$4c           ; is there an implementation in VAL_1? (test for JMP)
        bne  _borked
        ; save fretop($03E7/8) and strend($03E5/6)
        ; ... (4 x lda/sta into scratch)
        ; strend = parse_heap, fretop = parse_heap+256
        ; ... (4 x lda/sta)
        pha                 ; save string pointer
        phy
        jsr  prog8_lib.strlen
        cmp  #255
        bne  +
        ; length 255 hits the ROM's val_strlong error path -> return 0.0 instead
        jmp  _faczero
+       ply
        plx
        jsr  VAL_1          ; X/Y = string ptr, A = length
        ; restore fretop/strend
        rts
_faczero:
        jsr  ZEROFC
        rts
_borked:
        ; existing "rom 47+ required" message path
    }}
}
```

Properties:

- cost: 256 bytes BSS + roughly 30 bytes of code;
- the 256-byte size is the worst case, not slack: length is a ubyte (max 255) and
  val_str allocates len+1 and writes len+1 bytes at [FRETOP-(len+1) .. FRETOP-1], so
  with FRETOP at the buffer end the writes stay inside the buffer iff size >= len+1;
- smaller buffers are possible only by capping the input length, which requires the
  wrapper to skip leading spaces/zeros first (a long leading-zero run is a valid input)
  and to reject the rest - a semantics change plus extra asm; a zero-buffer variant
  (point TXTPTR at the caller's NUL-terminated string and call the internal finh
  directly) avoids the heap entirely but depends on unexported ROM addresses;
- `getspa` computes `target = fretop - length-1 >= parse_heap`, so the bound check always
  passes and the garbage-collect / BASIC-error path is never entered;
- fixes the leak, the drift, the exhaustion window and the drifting corruption in one
  change; observable behaviour is otherwise unchanged (result in FAC1, R47 check kept);
- edge cases: length 0 returns 0.0 unchanged; length 255 must be guarded because it takes
  the ROM's "string too long" path into BASIC's error handler;
- still requires CHRGET/TXTPTR/qnum to be intact, hence 5.2.

A simpler variant is to do the redirection once at floats initialization and leave it
permanent (prog8 programs never run BASIC, and no KERNAL routine prog8 calls uses the
string heap). That saves the save/restore code but silently disables BASIC's own heap for
the whole session; the per-call version is the conservative default.

### 5.2 Compiler: keep VAL_1's zero page footprint out of the FLOATSAFE pool (interim only)

With floats enabled, the default FLOATSAFE pool for CX16 is `$22-$7F` plus `$D4-$FF`.
`$D4-$FE` is BASIC's relocated zero page (`cfg/x16.cfginc`: ZPBASIC start $00D4,
size $002B). The VAL_1 path uses only **15 bytes** of it:

| bytes | symbol | used by the VAL_1 path |
|---|---|---|
| $D4-$E0 | linnum, tempst, txttab | no |
| $E1-$E2 | frespc | yes, written on every allocation |
| $E3-$E6 | inpptr, forpnt | no |
| $E7-$F3 | chrget/chrgot, txtptr | yes, executed as code / copy destination and parse pointer |
| $F4-$FE | qnum | no (used only by BASIC's INPUT/READ parsing) |
| $FF | lofbuf | no (only BASIC's TI$ routine; FOUT does not use it) |

This is an interim concern only. Once the pure parser (5.4) replaces VAL_1, no
documented FP entry touches ZPBASIC at all (FOUT builds its string in the stack page
`fbuffr = $0100`; all other entries are pure ZPMATH), so the pool can stay exactly
as-is and the 5.2 mechanism is deleted. Since allocation fills the pool front-to-back,
`$D4-$FF` addresses are only handed out after `$22-$7F` is exhausted (~87 bytes of
`@zp`), so the interim hazard is a last-resort event. Options, cheapest capacity first:

1. **Warning only (0 bytes blocked):** emit a compile-time warning when a floats
   program's ZP allocation lands in `$D4-$FE`. No capacity loss; the rare crash
   becomes a visible compile-time decision.
2. **Minimal reservation (15 bytes):** exclude `$E1-$E2` and `$E7-$F3`, commented as
   needed by the VAL_1 path and to be reverted in the same change that lands the pure
   parser.
3. **Full `$D4-$FF` block (44 bytes):** simplest but blocks bytes that protect
   nothing; rejected as disproportionate.

### 5.3 Documentation

Library source comments (`cx16/floats.p8`), still to do:

- correct/extend the VAL_1 extsub comment in `cx16/floats.p8`: VAL_1 allocates a temporary
  BASIC string from the string heap (fretop $03E7/$03E8, bound strend $03E5/$03E6),
  consumes `length+1` bytes permanently, runs the parse through CHRGET/FIN, and is only
  safe for non-BASIC programs with heap redirection;
- drop or correct the "Safer to use floats.parse() instead" remark (it is the same path);
- note the R47+ requirement and the length-255 edge case.

User manual (`docs/source`), done:

- `libraries.rst`: the `parse (stringvalue)` entry now documents the VAL prefix semantics,
  the full VAL_1 mechanism (heap consumption, BASIC ZP requirement, R47+, the 255-character
  error path) as a warning, and points at `examples/cx16/floatparse.p8`; a C64 note records
  that `parse()` uses `FREADSTR` instead (the PET target has no `parse()` at all);
- `programming.rst`: the `%zeropage floatsafe` description no longer promises that all
  addresses floats need are reserved on the CX16; it states the `$E1-$E2`/`$E7-$F3` overlap
  with the free pool;
- `todo.rst`: a "Floats" section records the pure-parser replacement (5.4), the interim pool
  reservation or warning (5.2), and the open C64 `FREADSTR` audit.

### 5.4 Long term: pure parser

The durable fix is a pure software string->float parser that only uses documented FP
entry points (FMULT/FADD/FDIV/NEGOP etc.), with no ROM, zero page or heap dependency and
no R47 requirement. Implemented as `parse()` in `examples/cx16/floatparse.p8`, with the
range check, the digit cap and the power-of-ten table described below. The library
`floats.parse()` still uses VAL_1; it should be replaced by this routine once it has been
validated on hardware, and the heap-redirecting wrapper (5.1) is then not needed at all.

Measured in x16emu (`-testbench`, cycle counter, 8 MHz). On the 8-input benchmark in the
example (123.456, -0.001, 3.14159265358979, 1.5e20, 1e-38, 2147483647, 0.5, "  123  ") the
pure parser is 2.6x faster than `floats.parse()` overall (9960 vs 26300 cycles per parse).
That number is dominated by 1e-38 (ROM 102600 cycles, parser 11300) and the 15-digit input
(ROM 54900, parser 16300). Per input the parser is 0.75x to 9x the ROM's speed. For typical
short numbers it is about even: over 12, 3.5, -0.25, 100, 1234.5, 0.001, 42, 3.14159 the parser
is about 1.1x overall and 0.8x on plain integers and short decimals, because each digit costs
six FP library calls and a single scaling step costs a general FMULT/FDIVT.

The issue reporter also suggests a parser ("parse_num"), but it is a narrow subset
tailored to their tokenizer and not a general VAL replacement:

| feature | issue's parse_num | examples/cx16/floatparse.p8 | ROM VAL_1 |
|---|---|---|---|
| spaces (leading/embedded/trailing) | silently skipped | yes | prefix semantics |
| plus sign | no | yes | yes |
| leading zeros | incidental | yes (skipped) | yes |
| bare fraction (".5") | no, returns 0.0 | yes | yes |
| exponent (e/E, signed) | no; "1.5e20" silently parses as 152.0 | yes | yes |
| invalid characters | silently skipped ("12a34" -> 1234.0) | stops at first invalid char, like VAL's prefix semantics ("12a34" -> 12.0) | prefix semantics |
| underflow to zero | incidental | explicit (below 10^-39 directly, else in the scaling) | yes |
| overflow guard | none | magnitude checked before scaling, saturates to +-MAX_FLOAT | error path |
| tests | a few manual round-trips | 246 unit tests, 310-input range sweep against floats.parse(), benchmark | - |

Status of the gaps that the first version of this section listed for `floatparse.p8`:

- **overflow guard (required, like VAL_1): done.** The exponent is a word that saturates
  at 9999, and the decimal magnitude (`decimal_exp + digits`) is checked before any scaling.
  Above 10^39 the result is +-MAX_FLOAT, below 10^-39 it is 0.0, and the top decade is
  scaled by 10^(e-1) with a compare against 1.7014118345e37 before the last x10. The
  policy is saturation (strtod-like), not an error: BASIC's error handler is never reached.
- **digit cap: done.** At most 9 significant digits are accumulated (exact in MFLPT5). Further
  integer digits add to the decimal exponent, further fraction digits are dropped, and the
  first dropped digit rounds the mantissa.
- **power-of-ten table: done.** 10^1, 10^2, 10^4, 10^8, 10^16, 10^32 by binary decomposition
  of the exponent, at most 6 multiplies or divisions. The 10^16 and 10^32 entries are not
  exact (about 1 ulp), which is within the test tolerance.
- **ROM FMULT overflow (new finding, not in the first version):** `bfmultt` (`math/fmult.s`)
  raises `errov` when the two biased exponents sum to 384 or more, before normalisation, so a
  product whose mantissa product is below 0.5 can fail even though the true value fits
  (for example 9.999999e21 x 1e16 = 9.999999e37 fails). Two rules follow. Intermediate products
  of the table scaling must stay below about 1.7e37 (they are at most the final value, because
  all factors are at least 1). The last x10 must be `MUL10`, which handles the top decade
  correctly. `mantissa *= 10.0` in prog8 compiles to MUL10 anyway, but the parser calls it
  explicitly. Replacing the MUL10 call with `mantissa * pow10_table[0]` reproduces the overflow
  error in the test suite.
- no diagnostics on invalid input (prefix semantics only, matching VAL);
- size: the parser is a few hundred bytes plus six table constants. The example binary is
  13.9 KB because it also contains the test suite and the benchmark.

Two further notes on the algorithm:

**FIN itself is not usable.** FIN ($E039, `basic/code17.s`) is internal to the
BASIC/MATH ROM: it is not exported by the math package (`math/exports.s` exports the zero
page variables, the constants `zero`/`fone`/`addprc`, and the variables
`bits`/`rndx`/`tansgn`/`integr`, but no routine) and it has no slot in the $FE00 FP jump table.
It can only be called by raw address
(unstable across ROM releases) and it requires CHRGET ($E7-$ED), TXTPTR and its own working
area to be intact - exactly the dependency x16-rom #240 objects to. So `floatparse.p8`
re-implementing FIN's algorithm on top of the documented FP library entries is deliberate,
not an oversight. (A hybrid
is technically possible: copy the input into a private buffer, point TXTPTR at it, call
FIN, restore TXTPTR - this avoids the string heap because only `val_str` allocates, but
it keeps the CHRGET/TXTPTR/qnum dependency and the raw-address fragility, so it is not
recommended.)

**Premature overflow is a shared defect, and the fix is a digit cap.** Neither FIN nor
floatparse.p8 caps digit accumulation: both push every digit through mul10+add, so an
input whose *value* is perfectly representable but that is written with more than ~39
significant digits trips the FP package's overflow path mid-parse (fmult's exponent
check). VAL_1 exhibits exactly the same behaviour. The fix, now implemented in `parse()`,
stops accumulating after 9 significant digits (MFLPT5 keeps about 9 anyway), counts the
remaining integer digits toward the decimal point position, and rounds by the first dropped
digit. This bounds the accumulation cost regardless of input length. The scaling loop uses
a table of powers of ten with binary exponentiation, at most 6 multiplies or divisions
instead of one MUL10/DIV10 per exponent step (up to ~39 steps). 10^1 through 10^8 are exact
in MFLPT5; 10^16 and 10^32 are not, see the list above.

## 6. Alternatives considered

- **Save/restore FRETOP only** (issue #259 suggestion 2b): rejected. Stops the walk but not
  the per-call overwrite below FRETOP; leaves the STREND check, GC path and CHRGET
  dependency in place.
- **Redirection at init only** (issue #259 suggestion 2a, permanent): viable and slightly
  smaller than 5.1, but permanently disables BASIC's heap for the session; kept as an
  optional simplification of 5.1.
- **Upstream fix in x16-rom**: not actionable now; x16-rom #240 has been open and deferred
  since December 2023, and a CHRGET-free float input routine is a substantial rewrite.
- **Immediate switch to the pure parser**: the best end state but a larger change than the
  interim wrapper; do it as a follow-up with its own test coverage.

## 7. Test plan

1. Unit: compile a small CX16 program with `%option enable_floats` that calls
   `floats.parse("123.45")` in a loop N times; with the fix, `$03E7:$03E8` must be
   unchanged after every call (`x16emu -testbench -echo iso -run -prg`, dump via
   `%asm {{ jmp $ffff }}`).
2. Verify parse results for representative inputs ("12", "-3.5", "3.14", "1.5e20",
   ".5", "", long strings up to 254 chars) round-trip through `floats.tostr`.
3. Premature-overflow regression: inputs with more than ~39 significant digits whose
   value is representable must parse to the correct value. Done in `floatparse.p8`
   (e.g. 30-digit and 39-digit inputs, and the 130-zero exponent case). The cross-check
   against `floats.parse()` is limited to inputs in range, because VAL_1 raises an error
   on the cases that `parse()` saturates. The range sweep (every decade 1e-38 to 1e38)
   is in the same file.
4. ZP: compile with a `@zp` variable and confirm the allocator handles the `$D4-$FE`
   conflict as chosen in 5.2 (never places it there under option 2/3, or warns under
   option 1).
5. Regression: `TestCompilerOnExamples` expected sizes - relevant when the pure parser
   is promoted into the library (5.4); the shelved wrapper (5.1) would add code to
   every floats program if it is ever revived.

## 8. Open questions

- Should the length-255 input return 0.0 silently, or set an error flag / print a message?
  (Only relevant if the shelved wrapper in 5.1 is ever revived; the pure parser has its
  own overflow handling in 5.4.)
- Keep the raw `VAL_1` extsub exported as-is (for callers who manage the heap themselves),
  or hide it behind the wrapper entirely?
- The C64 and PET32 `floats.p8` blocks have their own `parse()` implementations going
  through BASIC (`FREADSTR` at $B7B5 on C64); the same class of audit should be done for
  them, including their ZP pools (the C64 FLOATSAFE pool currently still includes the
  CHRGET/TXTPTR region $73-$8F).
- Parser promotion (5.4): decided: overflow saturates to +/-MAX_FLOAT and underflow gives
  0.0, with no error flag and no ROM error handler. Open for the library version: whether to
  add an error flag or status return for callers who need to detect overflow.
