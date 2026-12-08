
*************************************
What is Prog8?
*************************************

This is a compiled programming language targeting the 8-bit 6502 CPU family,
as well as the 32-bit Motorola 68000 CPU.
The language aims to provide many conveniences over raw assembly code (even when using a macro assembler),
while still being low level enough to create high performance programs.

The 8-bit targeted CPUs are the `6502 <https://en.wikipedia.org/wiki/MOS_Technology_6502>`_ /
`6510 <https://en.wikipedia.org/wiki/MOS_Technology_6510>`_ /
`65c02 <https://en.wikipedia.org/wiki/MOS_Technology_65C02>`_ microprocessors.
They are from the late 1970's and early 1980's and were used in many home computers from that era,
such as the `Commodore 64 <https://en.wikipedia.org/wiki/Commodore_64>`_.

In addition, Prog8 supports the **32-bit** `Motorola 68000 <https://en.wikipedia.org/wiki/Motorola_68000>`_ CPU
via its m68k code generator backend. The intended machine for this backend is the
`Commodore Amiga <https://en.wikipedia.org/wiki/Amiga>`_ (the amiga500 and amiga1200 targets),
which can take full advantage of the 68000's 32-bit registers and 16 MB address space.

You can compile programs for various machines that are built into the compiler:

* Commander X16  (with 65c02 cpu, 65816 cpu specifics are currently not supported by prog8 itself)
* Commodore 64
* Commodore 128 (limited support)
* Commodore PET (limited support)
* Amiga 500  (32-bit 68000 cpu - the intended machine for the m68k code generator backend)
* Amiga 1200  (32-bit 68020 cpu with optional FPU)
* Qemu M68k simulator
* any other 65(C)02 target machine or setup can be configured to a great extent in a user written configuration file.
  There are some for the Atari 800 XL, NEO6502, Foenix F256, and such.
* some users have been experimenting with a NES and a C64 OS target as well.

Some language features are mentioned below, and you can also read :ref:`comparingprog8` if you
want to quickly read about how Prog8 compares to well-known other languages.


Community
^^^^^^^^^
Most of the development on Prog8 and the use of it is currently centered around
the `Commander X16 <https://www.commanderx16.com/>`_ retro computer.
However, the other compiler targets are also still worked on,  most notably the C64 target where it all started with,
and the Amiga targets (amiga500, amiga1200) that arrived with Prog8 14.0.

.. index:: Discord

The X16 `Discord server <https://discord.gg/nS2PqEC>`_ contains a small channel
dedicated to Prog8. Besides that, you can use the issue tracker on github for questions or problems or contributions.


Want to buy me a coffee or a pizza perhaps?
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
.. index:: Donations

This project was created over the last couple of years by dedicating thousands of hours of my free time to it, to make it the best I possibly can.
If you like Prog8, and think it's worth a nice cup of hot coffee or a delicious pizza,
you can help me out a little bit over at https://ko-fi.com/irmen or https://paypal.me/irmendejong .


.. image:: _static/cube3d.png
    :width: 33%
    :alt: 3d rotating sprites
.. image:: _static/wizzine.png
    :width: 33%
    :alt: Simple wizzine sprite effect
.. image:: _static/tehtriz.png
    :width: 33%
    :alt: Fully playable tetris clone

.. image:: _static/rrgame.png
    :width: 33%
    :alt: BoulderDash(tm) clone for the X16
.. image:: _static/x16paint.png
    :width: 33%
    :alt: Paint program for the X16
.. image:: _static/x16chess.png
    :width: 33%
    :alt: Chess program for the X16

.. image:: _static/amiga3d.png
    :width: 33%
    :alt: Amiga rotating 3d object
.. image:: _static/amiga3dw.png
    :width: 33%
    :alt: Amiga window animation


Language :index:`Features`
^^^^^^^^^^^^^^^^^^^^^^^^^^

- it is a cross-compiler running on modern machines (Linux, MacOS, Windows, ...)
- the compiled programs run very fast, because compilation to highly efficient native machine code.
- compiled code is very compact; it is much smaller and usually also runs faster than equivalent C code compiled with CC65
- provides a convenient and fast edit/compile/run cycle by being able to directly launch
  the compiled program in an emulator and provide debugging information to this emulator.
- the language looks like a mix of Python and C so should be quite easy to learn
- Modular programming, scoping via module source files, code blocks, and subroutines. No need for forward declarations.
- Can make vars and routines private, as a simple way to restrict access and hide implementation details
- Provides high level programming constructs but at the same time stay close to the metal;
  still able to directly use memory addresses and ROM subroutines,
  and inline assembly to have full control when every register, cycle or byte matters
- Variables are all allocated statically, no memory allocation overhead
- Variable data types include signed and unsigned bytes and words, long integers, floats, arrays, and strings.
- Structs and typed pointers
- 2D arrays (``matrix[row][col]`` syntax)
- Tight control over Zeropage usage
- Programs can be restarted after exiting (i.e. run them multiple times without having to reload everything), due to automatic variable (re)initializations.
- Programs can be configured to execute in ROM
- Conditional branches for status flags that map 1:1 to processor branch instructions for optimal efficiency
- ``when`` statement to avoid if-else chains
- ``on .. goto`` statement for fast jump tables
- ``in`` expression for concise and efficient multi-value/containment test
- ``defer`` statement with program-wide unwinding to help write reliable resource cleanup code
- Several specialized built-in functions, such as ``lsb``, ``msb``, ``min``, ``max``, ``rol``, ``ror``
- Built-in libraries for I/O, number conversions, graphics and more
- Floating point math is supported on most cbm-compatible compiler targets.
- Provides access to most Kernal ROM routines as external subroutine definitions you can call normally.
- Strings can contain escaped characters but also many symbols directly if they have a PETSCII equivalent, such as "♠♥♣♦π▚●○╳". Characters like ^, _, \\, {, } and | are also accepted and converted to the closest PETSCII equivalents.
- Encode strings and characters into petscii or screencodes or even other encodings, as desired (C64/Cx16)
- Automatic ROM/RAM bank switching on certain compiler targets when calling routines in other banks
- Identifiers can contain Unicode Letters, so ``knäckebröd``, ``приблизительно``, ``見せしめ`` and ``π`` are all valid identifiers.
- Subroutines can return more than one result value
- Advanced code optimizations to make the resulting program smaller and faster
- Supports the sixteen 'virtual' 16-bit registers R0 to R15 as defined on the Commander X16. Several 6502-family and virtual-target libraries expose them as general-purpose global variables; availability is target-specific, and they are not provided by the M68K libraries.
- On the Commander X16: Support for low level system features such as Vera Fx, which includes 16x16 bits multiplication in hardware and fast memory copy and fill.
- 50 Kb of available program RAM size on the C64 by default; because Basic ROM is banked out altogether
- 41 Kb of available program RAM size on the C128 by default; because Basic ROM is banked out altogether
- Many library routines are available across compiler targets. This means that as long as you only use standard Kernal
  and core prog8 library routines, it is sometimes possible to compile the *exact same program* for different machines by just changing the compilation target flag.


Code example
------------

.. index:: single: Examples; Hello World

Here is a hello world program::

    %import textio
    %zeropage basicsafe

    main {
        sub start() {
            txt.print("hello world i ♥ prog8\n")
        }
    }

.. index:: single: Examples; Prime Sieve

This code calculates prime numbers using the Sieve of Eratosthenes algorithm::

    %import textio
    %zeropage basicsafe

    main {
        bool[256] sieve
        ubyte candidate_prime = 2       ; is increased in the loop

        sub start() {
            sys.memset(sieve, 256, 0)   ; clear the sieve
            txt.print("prime numbers up to 255:\n\n")
            ubyte amount=0
            repeat {
                ubyte prime = find_next_prime()
                if prime==0
                    break
                txt.print_ub(prime)
                txt.print(", ")
                amount++
            }
            txt.nl()
            txt.print("number of primes (expected 54): ")
            txt.print_ub(amount)
            txt.nl()
        }

        sub find_next_prime() -> ubyte {
            while sieve[candidate_prime] {
                candidate_prime++
                if candidate_prime==0
                    return 0        ; we wrapped; no more primes
            }

            ; found next one, mark the multiples and return it.
            sieve[candidate_prime] = true
            uword multiple = candidate_prime

            while multiple < len(sieve) {
                sieve[lsb(multiple)] = true
                multiple += candidate_prime
            }
            return candidate_prime
        }
    }


when compiled and ran on a C64 you get this:

.. image:: _static/primes_example.png
    :align: center
    :alt: result when run on C64

when the exact same program is compiled for the Commander X16 target, and run on the emulator, you get this:

.. image:: _static/primes_cx16.png
    :align: center
    :alt: result when run on CX16 emulator


.. _downloading:

Getting the software
^^^^^^^^^^^^^^^^^^^^

.. index:: single: Installation; Getting the software

Usually you just download a fat jar of an official released compiler version, but you can also build it yourself from source.
Detailed instructions on how to obtain a version of the compiler are in :ref:`building_compiler`.
You can also read there what extra tools you need to get going.

.. index:: pair: Tools; Emulators

You may look for an **emulator** (or a real machine of course) to test and run your programs on.
For the PET, C64 and C128 targets, the compiler assumes the presence of the `VICE emulator <http://vice-emu.sourceforge.net/>`_.
If you're targeting the Commander X16 instead,
download a recent emulator version for the CommanderX16, such as `x16emu <https://cx16forum.com/forum/viewforum.php?f=30>`_
(preferred, this is the official emulator. If required, source code is `here <https://github.com/X16Community/x16-emulator/>`_.
There is also `Box16 <https://github.com/indigodarkwolf/box16>`_ which has powerful debugging features.
If multiple options are listed above, you can select which one you want to launch using the ``-emu`` or ``-emu2`` command line options.

For the Amiga targets (``amiga500`` and ``amiga1200``), you can use an Amiga emulator such as
`WinUAE <https://www.winuae.net/>`_, `FS-UAE <https://fs-uae.net/>`_ or `Copperline <https://copperline.dev/>`_.
The ``-emu`` option launches **Copperline**, the ``-emu2`` option launches **Vamos** (Amitools).
Copperline is a modern Amiga emulator with a built-in debugger and headless/scripted execution
support. It is the only emulator that fully supports the ``emudbg`` library module:
``console_write``, ``console_nl`` and ``exitemu()`` also work on WinUAE (via the uaelib trap),
but the remaining routines (``console_chrout``, ``console_value_*``, ``console_hex_*``,
``debug_arg``, ``debug_arg_str``, ``debug_printf``) use Copperline-specific debug ports.


.. index:: pair: Tools; Syntax highlighting

**Syntax highlighting:** for a few different editors, syntax highlighting definition files are provided.
Look in the :source:`syntax-files <syntax-files>` directory in the github repository to find them.

.. index:: pair: Tools; Language Server Protocol

**Language Server Protocol (LSP):** Prog8 has a dedicated language server that provides IDE-like features
for editors that support LSP (such as Kate, Vim, VS Code, and many others).
The language server is located in the :source:`languageServer <languageServer>` directory.
To use it, configure your editor to launch ``prog8-language-server`` as the LSP server for ``.p8`` files.

The server is built on the same parser and AST as the compiler itself, so it always understands
the current language syntax. It currently supports:

* diagnostics (parse errors)
* completion suggestions
* hover information
* go to definition, find references, and document highlighting
* document symbols (outline) and workspace symbol search
* signature help
* clickable document links for ``%import`` statements
* rename refactoring
* code actions (quick fixes)
* document and range formatting

Be aware that the server only parses the source; it does not run the compiler's semantic analysis,
type checking or code generation. Features that rely on that deeper information, such as
semantically accurate diagnostics, are not available yet and will be improved over time.

**Commander X16 source debugging:** The community
`BitMagic X16 Prog8 extension <https://marketplace.visualstudio.com/items?itemName=Yazwh0.bitmagic-x16prog8>`_
adds Prog8-line breakpoints, stepping, a call stack and typed variable views in
the BitMagic emulator. It is also available on
`Open VSX <https://open-vsx.org/extension/Yazwh0/bitmagic-x16prog8>`_ for editors
that use that registry, such as VSCodium. The extension requires Java 17 or later
and 64tass.

.. index:: pair: Tools; CTags

**CTags:** for editors that support them, such as Vim, there is an effort by a member of the community to provide "ctags" files for Prog8.
The basic purpose of ctags is to index the definitions from your source code and let you find them easily.
It is not really to find each use of print for example, but to find where print is defined.
Visit `the Github repository <https://github.com/gillham/prog8ctags>`_ for the files and detailed usage information.


.. _aiassist:

.. index:: pair: AI; Coding Agents

AI Assisted Development
^^^^^^^^^^^^^^^^^^^^^^^

If you want to use an AI coding agent to help write Prog8 programs,
load the ``prog8-coder`` skill (located in ``.agents/skills/prog8-coder/``).
It contains the full language reference -- syntax rules, data types, standard library
guidance, and common pitfalls.

If you need to write inline assembly (``%asm {{ }}`` blocks or ``asmsub`` routines),
also load the ``asm6502-coder`` skill (``.agents/skills/asm6502-coder/``) for
64tass assembler syntax, register conventions, and symbol prefixing rules on the
6502-based targets. For the m68k targets (``amiga500``, ``amiga1200``, ``qemu68k``),
load the ``m68k-coder`` skill (``.agents/skills/m68k-coder/``) instead, which covers
vasm mot syntax, the A5 frame pointer and register allocator conventions, and
AmigaOS library call register usage.  

To have an agent review an existing program instead of writing new code, use the
review prompt in ``.agents/prompts/review-p8.md``. It is harness-neutral: give it
to any coding agent together with one or more ``.p8`` files or directories.
The review looks for redundant code, non-idiomatic constructs, missed builtin and
standard library opportunities (with extra attention for the ``math``, ``strings``
and ``sys`` modules), performance pitfalls, tiny hot-path subroutines that could be
an ``asmsub``, structure and encapsulation improvements, and modernization to newer
language features. It is deliberately not a correctness review, and it only reports
findings with concrete replacements; it does not modify your code. Nothing from the
report is applied automatically: the agent presents the findings and waits until you
say which ones you want changed.

OpenCode users can invoke the same prompt with the ``/review-p8`` command
(``.opencode/commands/review-p8.md``), which runs it in a background subagent on the
model configured for code reviews. Other harnesses can read the prompt file directly
or reference it from their own command or prompt definition.

