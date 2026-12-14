# m68k core library gaps

Status: planning notes, not implemented.

Scope: m68k targets (`amiga500`, `amiga1200`, `qemu68k`). This note tracks
cross-target core library gaps that look like incomplete porting rather than
intentional target differences. Out of scope: sorting, compression, conv,
textio, syslib, and 6502/VERA/PETSCII/CBM-specific routines.

Tip: do not base these fixes on AmigaOS `utility.library` string functions
(`Stricmp`, `Strnicmp`, `ToUpper`, `ToLower`, `Strncpy`, `Strncat`). They do not
exist on Kickstart 1.3, bare metal, or `qemu68k`, and they only cover a small
part of the missing `strings` API. The core module must stay portable across
m68k targets.

## 1. strings module

`compiler/res/prog8lib/shared_m68k_strings.p8` currently provides only:

- `isdigit`, `isxdigit`
- `lowerchar`, `upperchar` (plus `lowerchar_iso`, `upperchar_iso` aliases)
- `length`, `compare`, `hash`, `copy`, `ncopy`

The 6502 and virtual `strings` modules provide a much larger API. Missing on
m68k:

- Whole-string case conversion: `lower`, `lower_iso`, `upper`, `upper_iso`
- Search and copy helpers: `left`, `right`, `slice`, `find`, `find_eol`,
  `rfind`, `contains`, `findstr`, `append`, `nappend`
- Case-insensitive comparison: `compare_nocase`, `compare_nocase_iso`
- Character classification: `isupper`, `islower`, `isletter`, `isspace`,
  `isprint`
- Pattern matching: `pattern_match`, `pattern_match_nocase`
- Shared plain-Prog8 helpers from `shared_string_functions.p8`: `split`,
  `strip`, `rstrip`, `lstrip`, `trim`, `rtrim`, `ltrim`, `lstripped`,
  `ltrimmed`, `startswith`, `endswith`, `next_token`

Suggested implementation order:

1. Add the portable low-level helpers that the shared functions depend on:
   `isupper`, `islower`, `isletter`, `isspace`, `isprint`, `compare_nocase`,
   `compare_nocase_iso`, `find`, `find_eol`, `rfind`, `contains`, `findstr`,
   `left`, `right`, `slice`, `append`, `nappend`.
2. Add in-place `lower`/`upper` (ASCII/ISO semantics on m68k) and their
   `_iso` variants. Keep signatures compatible with the 6502/virtual API:
   modify in place and return the string length.
3. Reuse `shared_string_functions.p8` for `split`, `strip`/`trim` families,
   `startswith`, `endswith`, `next_token`. Check its use of `cx16.r0L`/`r1L`
   and named string dependency calls on m68k first; either make the shared
   file m68k-safe or provide an m68k-safe implementation.
4. Add `pattern_match` and `pattern_match_nocase` if a portable implementation
   is acceptable; the virtual target also lacks these, so they can stay lower
   priority.
5. Decide whether `lower`/`upper` and `lower_iso`/`upper_iso` are aliases on
   m68k (Amiga text is ISO/ASCII, not PETSCII), and preserve source
   portability where possible.

Notes:

- m68k text is ISO-8859-1/ASCII, so classification and case conversion must
  not copy the shifted-PETSCII behavior of the 6502 routines.
- The m68k module has no byte-range or PETSCII-only behavior to preserve;
  `_iso` semantics should be the canonical behavior.
- `docs/source/amigalibraries.rst` currently claims `strings` exposes the same
  API on m68k as on other targets. That is false today; correct it when the
  module is filled in, or update it earlier to describe the subset.
- `docs/source/libraries.rst` lists string routines without consistently
  noting target differences. Add m68k availability notes for routines that
  remain 6502/virtual-only.

## 2. math integer direction helpers

`compiler/res/prog8lib/shared_m68k_math.p8` already has the integer
`sin8`/`cos8`/`sin8u`/`cos8u`/`sinr8*`/`cosr8*` lookup tables, but lacks the
integer direction/angle helpers present on 6502 and virtual:

- `direction(x1, y1, x2, y2) -> ubyte`
- `direction_sc(x1, y1, x2, y2) -> ubyte`
- `direction_qd(quadrant, xdelta, ydelta) -> ubyte`
- `atan2(x1, y1, x2, y2) -> ubyte`

The existing implementations in `math.p8` and `virtual/math.p8` are table-based
and do not inherently depend on 6502 hardware. Port them to the shared m68k math
module (plain Prog8 or m68k-friendly code) and verify results match the 6502
and virtual implementations. The floating-point `floats.atan2(float, float)`
is a separate routine and not a replacement for the integer helper.

## 3. Verification and follow-up

- Add compiler/unit coverage that compiles representative calls on
  `amiga500`, `amiga1200`, and `qemu68k` (or asserts the generated symbols and
  basic behavior where an emulator/simulator is available).
- Regenerate `docs/source/_static/symboldumps/skeletons-amiga500.txt` and
  `skeletons-amiga1200.txt` after the new routines are added.
- Update `docs/source/libraries.rst` and `docs/source/amigalibraries.rst`
  target notes once the APIs are present.
