*******************
Compiling a program
*******************

.. _building_compiler:

First, getting a working compiler
---------------------------------
.. index:: single: Installation; Getting the compiler

Before you can compile Prog8 programs, you'll have to download or build the compiler itself.
Then make sure you have installed the :ref:`requirements`.
Then you can choose a few ways to get a compiler:

**Download an official release version from Github:**

#. download a recent "fat-jar" (called something like "prog8c-all.jar") from `the releases on Github <https://github.com/irmen/prog8/releases>`_
#. run the compiler with "java -jar prog8c.jar" to see how you can use it (use the correct name and version of the jar file you've downloaded).

**Or, install via a Package Manager (takes care of dependencies for you):**

.. index:: single: Installation; Linux

Arch Linux:
    Currently, it's available on `AUR <https://wiki.archlinux.org/title/Arch_User_Repository>`_ for Arch Linux and derivative systems.
    The package is called `"prog8" <https://aur.archlinux.org/packages/prog8>`_. It pulls in the required dependencies
    for the 6502 targets (``tass64``); for the m68k targets you still need to install ``vasm`` (and ``vlink`` for ``qemu68k``) separately.

    This package, alongside the compiler itself, also globally installs syntax highlighting for ``vim`` and ``nano``.
    In order to run compiler, you can type ``prog8c``. The usage of those commands is exactly the same as with the ``java -jar`` method.

    In case you prefer to install AUR packages in a traditional manner, make sure to install `"tass64" package <https://aur.archlinux.org/packages/tass64>`_
    before installing prog8, as `makepkg <https://wiki.archlinux.org/title/Makepkg>`_ itself doesn't fetch AUR dependencies.

.. index:: single: Installation; macOS/Homebrew

Mac OS (and Linux, and WSL2 on Windows):
    Prog8 can be installed via `Homebrew <https://formulae.brew.sh/formula/prog8>`_ using the command ``brew install prog8``.
    It will make the ``prog8c`` command available and also installs the 6502 assembler (``64tass``) for you.
    For the m68k targets you still need to install ``vasm`` (and ``vlink`` for ``qemu68k``) separately.
    While Homebrew works on Linux, it's probably best to first check your distribution's native package manager.

**Or, download a bleeding edge development version from Github:**

.. index:: single: Installation; Development versions

#. find the latest CI build on  `the actions page on Github <https://github.com/irmen/prog8/actions>`_
#. download the zipped jar artifact from that build, and unzip it.
#. run the compiler with "java -jar prog8c.jar"  (use the correct name and version of the jar file you've downloaded).

**Or, use the Gradle build system to build it yourself from source:**

.. index:: single: Installation; Build from source

The Gradle build system is used to build the compiler. You will also need at least Java version 17 or higher to build it.
The most interesting gradle commands to run are probably the ones listed below.
If you have a recent Gradle installation already, you can probably replace the ``./gradlew`` wrapper commands
with the regular ``gradle`` command.

    ``./gradlew build``
        Builds the compiler code and runs all available checks and unit-tests.
        Also automatically runs the installDist and installShadowDist tasks.
        Read below at those tasks for where the resulting compiler jar file gets written.
    ``./gradlew installDist``
        Builds the compiler and installs it with scripts to run it, in the directory
        ``./compiler/build/install/prog8c``
    ``./gradlew installShadowDist``
        Creates a 'fat-jar' that contains the compiler and all dependencies, in a single
        executable .jar file, and includes few start scripts to run it.
        The output can be found in ``./compiler/build/install/prog8c-shadow/``
    ``./gradlew shadowDistZip``
        Creates a zipfile with the above in it, for easy distribution.
        This file can be found in ``./compiler/build/distributions/``

For normal use, the ``installDist`` task should suffice and after successful completion, you can start the compiler with:

    ``./compiler/build/install/prog8c/bin/prog8c <options> <sourcefile>``

(You should probably make an alias or link...)

.. hint::
    Development and testing is done on Linux using the IntelliJ IDEA IDE,
    but the actual prog8 compiler should run on all operating systems that provide a Java runtime (version 17 or newer).
    If you do have trouble building or running the compiler on your operating system, please let me know!

    To successfully build and debug in IDEA, you have to do two things manually first:

    1. you have to generate the buildversion file, do this with the shell command:   ``gradle createVersionFile``
    2. manually generate the Antlr-parser classes first.

    The easiest way to build the parser classes this is the following:

    1. make sure you have the Antlr4 plugin installed in IDEA
    2. right click the grammar file Prog8ANTLR.g4 in the parser project, and choose "Generate Antlr Recognizer" from the menu.
    3. rebuild the full project.

    Alternatively you can also use the Makefile in the antlr directory to generate the parser, but for development the
    Antlr4 plugin provides several useful features so you'll probably want to have it installed anyway.

    .. image:: _static/antlrparser.png
       :alt: Generating the Antlr4 parser files

.. _requirements:

Required additional tools
-------------------------

.. index:: single: Installation; Additional requirements

For the **6502 targets** (``c64``, ``c128``, ``cx16``, ``pet32``, etc.):

`64tass <https://sourceforge.net/projects/tass64/>`_ - cross assembler. Install this program somewhere on your shell's search path.
It's easy to compile yourself, but a recent precompiled .exe (only for Windows) can be obtained from
`the files section <https://sourceforge.net/projects/tass64/files/binaries/>`_ in the official project on sourceforge.
*You need at least version 1.58.0 of this assembler.*
If you are on Linux, there's probably a "64tass" package in the repositories, but check if it is a recent enough version.

For the **m68k targets** (``amiga500``, ``amiga1200`` and ``qemu68k``):

`vasm <http://sun.hasenbraten.de/vasm/>`_ - cross assembler. Prog8 uses the ``vasmm68k_mot`` executable, which must be installed somewhere on your shell's search path.
*You need at least version 2.0c of this assembler.* Prog8 passes the ``-warnunaligned`` option, which was introduced in that release,
and older versions reject it as an unknown option. Version 2.0f or newer is recommended, because it no longer reports ``LEA`` and ``PEA``
as unaligned accesses.
If the author's site is unavailable, a backup copy of the vasm sources is available at
`https://github.com/irmen/vasm <https://github.com/irmen/vasm>`_.

`vlink <http://sun.hasenbraten.de/vlink/>`_ - linker. This is required for the ``qemu68k`` target, which produces ELF executables. The ``amiga500`` and ``amiga1200`` targets produce Amiga Hunk executables directly with vasm.
If the author's site is unavailable, a backup copy of the vlink sources is available at
`https://github.com/irmen/vlink <https://github.com/irmen/vlink>`_.

The ``-emu`` / ``-emu2`` options have these additional optional dependencies for the m68k targets:

`Copperline <https://copperline.dev/>`_ - install the ``copperline`` executable to run ``amiga500`` or ``amiga1200`` programs with ``-emu``.

`Amitools <https://github.com/cnvogelg/amitools>`_ - install the ``vamos`` executable to run ``amiga500`` or ``amiga1200`` programs with ``-emu2``.

`QEMU <https://www.qemu.org/>`_ - install the ``qemu-system-m68k`` executable to run ``qemu68k`` programs with ``-emu`` (``qemu68k`` has no ``-emu2``).

A **Java runtime (jre or jdk), version 17 or newer** is required to run the prog8 compiler itself.
If you're scared of Oracle's licensing terms, get one of the versions of another vendor. Even Microsoft provides their own version.
Other OpenJDK builds can be found at `Adoptium <https://adoptium.net/temurin/releases>`_ .
For MacOS you can also use the Homebrew system to install a recent version of OpenJDK.



Running the compiler
--------------------

.. index:: pair: Usage; Running the Compiler

You run the Prog8 compiler on a main source code module file.
Other modules that this code needs will be loaded and processed via imports from within that file.
The compiler will link everything together into one output program at the end.

If you start the compiler without arguments, it will print a short usage text.
For normal use the compiler can be invoked with the command:

    ``$ java -jar prog8c.jar -target cx16 sourcefile.p8``

    (Use the appropriate name and version of the jar file downloaded from one of the Git releases.
    Other ways to invoke the compiler are also available: see the introduction page about how
    to build and run the compiler yourself. The ``-target`` option is always required, in this case we
    tell it to compile a program for the Commander X16)


By default, assembly code is generated and written as ``sourcefile.asm`` in the current working directory
(the default output directory; the ``-out`` option selects a different location).
On the 6502 targets it is then (automatically) fed to the `64tass <https://sourceforge.net/projects/tass64/>`_ assembler tool
that creates the final runnable program.
On the m68k targets it is assembled with ``vasmm68k_mot`` (producing an Amiga Hunk executable with no filename
extension on ``amiga500``/``amiga1200``, or an object file linked with ``vlink`` into ``sourcefile.elf`` on ``qemu68k``).
Note that each m68k target only allows its own default ``%output`` type (``amigahunk`` or ``elf``).
For the ``virtual`` target no assembly code is generated: instead an IR program file named ``sourcefile.p8ir`` is written.


Command line options
^^^^^^^^^^^^^^^^^^^^

.. index:: pair: Usage; Command line options

Options accept either a single dash or a double dash. For example, ``-target c64``
and ``--target c64`` are equivalent. Some options have both a short and a long form
(such as ``-o`` and ``--output``); either spelling can be used.

One or more .p8 module files
    Specify the main module file(s) to compile.
    Every file specified is a separate program.

``-help``, ``-h``
    Prints short command line usage information.

``-asmlist``
    Also generate an assembler listing file  <program>.list

``-breakinstr <instruction>``
    (6502 targets only) Also output the specified CPU instruction for a ``%breakpoint``, as well as the entry in the vice monitor list file.
    This can be useful on emulators/systems that don't parse the breakpoint information in the list file,
    such as the X16Emu emulator for the Commander X16.
    Useful instructions to consider are ``brk`` and ``stp``.
    For example for the Commander X16 emulator, ``stp`` is useful because it can actually trigger
    a breakpoint halt in the debugger when this is enabled by running the emulator with -debug.
    On m68k targets, ``%breakpoint`` always emits an ``illegal`` instruction directly and this option is not used.

``-bytes2float <bytes>``
    convert a comma separated list of bytes from the specified target system to a float value.
    Also see -float2bytes

``-check``
    Quickly check the program for errors. No actual compilation will be performed.

``-compareir <baseline.p8ir>``
    Compare the generated IR file with a baseline IR file.
    Shows a summary of differences including instruction count, chunk count, register usage, and file size.
    Also displays the first 10 instruction differences to help identify what changed.
    Useful for comparing optimized vs non-optimized builds, or tracking changes between compiler versions.

``-D SYMBOLNAME=VALUE``
    Add this user-defined symbol directly to the beginning of the generated assembly file.
    Can be repeated to define multiple symbols.

``-daemon``
    Use the prog8c compilation daemon (auto-starts it if not running).
    This keeps the compiler running as a background server process, which greatly speeds up
    subsequent compilations by eliminating JVM startup overhead and allowing reuse of cached data.
    The daemon listens on a Unix domain socket and automatically shuts down after a period of inactivity.
    Unlike ``-watch``, the daemon does not monitor files for changes: you still invoke ``prog8c -daemon``
    each time you want to compile. The speedup comes from the warm JVM, not from automatic recompilation.
    Because each invocation is an individual compiler run, you can compile different source files or
    pass different options on each call — the daemon does not lock you into a single project or set of flags.

``-dumpsymbols``
    print a dump of the variable declarations and subroutine signatures

``-gendoc``
    Print AST nodes that have documentation comments.

``-dumpvars``
    print a dump of the variables in the program

``-emu``, ``-emu2``
    Auto-starts target system emulator after successful compilation.
    emu2 starts the alternative emulator if available.
    The compiled program and the symbol and breakpoint lists
    (for the machine code monitor) are immediately loaded into the emulator (if it supports them)

``-newcodegen``
    Use new 6502 code generation backend (*incomplete/experimental*). This generates 6502 assembly code based on IR instead of the AST.
    **Do not use for production code yet.**

``-float2bytes <number>``
    convert floating point number to a list of bytes for the specified target system.
    Also see -bytes2float

``-ignorefootguns``
    Don't print warnings for 'footgun' issues.
    Footgun issues are certain things you can do in Prog8 that may make your program blow up unexpectedly,
    for instance uncareful use of dirty variables, or reusing the R0-R15 registers for subroutine parameters.
    With this option you're basically saying: "Yes, I know I am treading on mighty thin ice here, but I don't want to be reminded about that".

``-ircomments``
    Keep IR instruction echo comments in the generated assembly code (m68k targets).
    Off by default: normal builds omit the per-instruction ``; load...`` / ``; call...`` traces
    to keep the ``.asm`` file small. Enable when debugging code generation issues to see
    which IR instruction each assembly sequence was generated from.

``-libsearch pattern``
    Search in the embedded library files for occurrences of the given regex pattern.
    If no exact matches are found, the compiler automatically attempts a "fuzzy" search
    by inserting wildcards between the characters of the search pattern.

``-libdump path``
    Extract all embedded library files into the given output directory.
    Note: the library source code belongs to the Prog8 project and is licensed under the GPL 3.0 software license.

``-noasm``
    Do not create assembly code and output program.
    Useful for debugging or doing quick syntax checks.

``-noopt``
    Don't perform any code optimizations, except removing unused code (subroutines, variables, blocks and modules).
    Useful for debugging or faster compilation cycles.

``-o <file>``
    Use the exact given file name and path for the final program artifact.
    The name is used verbatim: the compiler does not add or check an extension,
    and ``%output`` (or the compilation target's output type) still decides the content format of the file.
    All other output files (assembly, listing, vice monitor list, IR, etc.) are written in the same
    directory and use the stem of this file name: for example ``-o build/game.pgz`` also produces
    ``build/game.asm`` and, with ``-asmlist``, ``build/game.list``.
    A file name without an extension is allowed as well.
    On the ``virtual`` target the program artifact is the IR file, so ``.p8ir`` is always enforced there:
    ``-o build/game`` writes ``build/game.p8ir``.
    This option cannot be combined with ``-out``, and it only works when a single source file is compiled.
    It is silently ignored when no program artifact is produced anyway: with ``-noasm``, ``-check``,
    ``-dumpsymbols`` or ``-gendoc``.
    Without this option, output file naming and placement are unchanged.

``-out <directory>``
    Sets directory location for output files instead of current directory. Creates it if it doesn't exist yet.
    Cannot be combined with ``-o``.

``-plaintext``
    Prints output messages in plain text: no colors or fancy symbols.

``-printast1``
    Prints the "compiler AST" (the internal representation of the program) after all processing steps.

``-printast2``
    Prints the "simplified AST" which is the reduced representation of the program.
    This is what is used in the code generators, to generate the executable code from.

``-quiet``
    Don't print compiler and assembler messages.

``-quietasm``
    Don't print assembler messages

``-nosourcelines``
    (6502 targets only) Do not include the original prog8 source code lines as comments in the generated assembly code file,
    mixed in between the actual generated assembly code. The default behavior is to include the source lines.
    (On m68k targets, use ``-ircomments`` to include IR instruction comments instead.)

``-srcdirs <pathlist>``
    Specify a list of extra paths (separated with the system path separator, ':' on Linux/macOS, ';' on Windows), to search in for imported modules.
    These directories are prepended to the module search path, meaning they have the highest priority and will be searched
    before the neighboring directory, the current directory, and the standard library.
    Useful if you have library modules somewhere that you want to re-use,
    or to switch implementations of certain routines (performing a "complete overlay") via a command line switch.

``-nostripunused``
    Disable the compiler's unused-code removal. By default, for the ``virtual`` and m68k
    targets (``amiga500``, ``amiga1200``, ``qemu68k``), the compiler removes code that can
    never be executed from the generated program: subroutines, asmsubroutines and library
    assembly chunks that are not reachable from the program's entry point (directly, or
    through the address-taking mechanisms the compiler knows about). This typically
    shrinks the program by a quarter to a third, since otherwise every program embeds the
    complete library routines even when it uses only a few of them. Only code is removed;
    variables, constants and the symbol table are left untouched. The other targets never
    perform this removal (yet). Use this switch if you suspect something you actually
    need was removed - and please report such cases as bugs.

``-target <compilation target>``
    Sets the target output of the compiler. This option is required.
    ``c64`` = Commodore 64, ``c128`` = Commodore 128, ``cx16`` = Commander X16, ``pet32`` - Commodore PET model 4032,
    ``qemu68k`` = Qemu M68k, ``amiga500`` = Amiga 500, ``amiga1200`` = Amiga 1200,
    ``virtual`` = builtin virtual machine.
    You can also specify a file name as target, prog8 will then try to read the target
    machine's configuration and properties from that configuration file instead of using one of the built-in targets.
    See :ref:`customizable_target` for details about this.

``-timings``
    Show a more detailed breakdown of the time taken in various compiler phases, for performance analysis of the compiler itself.
    The ``code generation`` stage is broken down further into the sub-phases that apply to the selected backend (indented below it):
    ``ir generation`` and ``ir optimize`` for the IR-based backends (m68k, the new 6502 code generator and the virtual target),
    ``vreg numbering``/``frame layout``/``reg alloc`` for the m68k targets, ``asm generation``, ``asm optimize`` for the old 6502
    code generator, and ``assembling`` for the external assembler (or writing the ``.p8ir`` file on the virtual target).

``-varsaddress <address>``
    (6502 targets only; not available on m68k targets) Put uninitialized non-zeropage variables and memory slabs (``memory()`` allocations) at the given raw address
    (e.g. ``$A000`` or ``40960``). Both segments are placed sequentially starting from this single address
    (variables first, slabs immediately after). This is the raw-address counterpart to the ``%varsaddress`` directive
    and the ``vars_address`` target config property. Mutually exclusive with ``-varsgolden`` and ``-varshigh``.

``-varsgolden``
    Like ``-varshigh``, but places the variables *and* memory slabs together in the "golden ram" area
    instead (e.g. $0400-$07FF on CX16, $1300-$1BDF on C128).
    Because this is in normal system memory, there are no bank switching issues.
    This mode is only available on the Commander X16 and the Commodore 128, and possibly on custom configured targets.
    Both segments share this same memory area: the variables are placed first and the slabs follow immediately after them.

``-varshigh <rambank>``
    Places uninitialized non-zeropage variables *and* memory slabs together in a separate memory area, instead of inside the program itself.
    This increases the amount of system ram available for program code.
    The size of the increase depends on the program but can be several hundreds of bytes or more.
    The location of the memory area for these variables and slabs depends on the compilation target machine:

    c64: $C000 - $CFFF   ; 4 kB, and the specified rambank number is ignored

    cx16: $A000 - $BFFF  ; 8 kB in the specified HIRAM bank (note: no auto bank switching is done, you must make sure yourself that this HIRAM bank is active when accessing these variables!)

    At startup the compiler selects the specified bank while clearing this BSS area. Later variable accesses do not switch banks automatically; use ``cx16.rambank()`` or the push/pop helpers to select the bank when needed.

    If you use this option, you can no longer use the part of the above memory area that is
    allotted to the variables/slabs, for your own purposes. The output of the 64tass assembler step at the
    end of compilation shows precise details of where and how much memory is used by the variables
    and slabs (it's called 'BSS' section or Gap at the address mentioned above).
    Assembling the program will fail if there are too many variables/slabs to fit in a single high ram bank.
    Both segments share that bank's memory area: the variables are placed first and the slabs follow immediately after them.

``-version``
    Just print the compiler version and copyright message, and exit.

``-vm``
    load and run a 'p8ir' intermediate representation file in the internal VirtualMachine instead of compiling a prog8 program file.

``-vmtrace``
    Enable instruction-by-instruction tracing when running the virtual machine (use with ``-vm`` or ``-emu`` on the virtual target).
    Prints each executed IR instruction with its location (chunk name and instruction index).
    Useful for debugging program behavior and understanding control flow in the IR code.

``-traceimports``
    Prints a detailed trace of every module that the compiler is importing and loading.
    It shows if the module is loaded from a file or from an internal resource, the exact path,
    and which import caused the module to be loaded. It also shows the search location type
    (current directory, neighboring directory, configured in ``-srcdirs``, etc).

``-warnimplicitcasts``
    Give warnings for lines where a silent (implicit) type cast is done from a smaller to a larger type.
    Example: when a byte is assigned to a word variable.
    This may indicate a potential value evaluation issue because unlike most other programming languages, Prog8 doesn't do automatic type enlargement for expressions.
    This means that for example if a=50 and b=20,  a times b is *not* equal to 1000 if a and b are bytes. Only if one or both of them are explicitly casted to a word type,
    the calculation will result in the word value 1000. If you have code like this: `uword result = a * b` the compiler silently converted the *byte* result to a *word* variable,
    but maybe you expected the result to actually be 1000 here (and forgot to add a cast in the expression to make it words)

``-warnshadow``
    (6502 targets only) Tells the ``64tass`` assembler to issue warning messages about symbol shadowing.
    These *can* be problematic, but usually aren't because prog8 has different scoping rules
    than the assembler has.
    You may want to watch out for shadowing of builtin names though. Especially 'a', 'x' and 'y',
    as those are the cpu register names. If you shadow those, the assembler might interpret certain
    instructions differently and produce unexpected opcodes, like LDA X getting turned into TXA.
    Whether that actually happens depends on whether the symbol 'x' is defined in your own assembly code.

``-watch``
    Enables continuous compilation mode (watches for file changes).
    This greatly increases compilation speed on subsequent runs:
    almost instant compilation times (less than a second) can be achieved in this mode.
    The compiler will compile your program and then instead of exiting, it waits for any changes in the module source files.
    As soon as a change happens, the program gets compiled again.
    It is possible to use the watch mode with multiple modules as well, but it will
    recompile everything in that list even if only one of the files got updated.
    *Combined with the Emulator's Host-FS or real hardware Calypso's network drive:* this enables you to
    edit prog8 source files with an editor on the X16 itself (such as XVI, XEdit). When saving the source file,
    the compiler can sit in the background in watch mode, and recompile it for you immediately on save.
    Then you can directly run the new resulting PRG file in the X16!
    Unlike ``-daemon``, the watch mode keeps the process in the foreground and automatically
    recompiles on file changes, whereas ``-daemon`` is a background server that you invoke explicitly
    each time you want to compile.


Module source code files
------------------------

.. index:: single: Usage; Module files

A module source file is a text file with the ``.p8`` suffix, containing the program's source code.
It consists of compilation options and other directives, imports of other modules,
and source code for one or more code blocks.

Prog8 has various *LIBRARY* modules that are defined in special internal files provided by the compiler.
They are embedded into the compiler so you don't have to worry about where they are,
but their names are generally reserved for the standard library (although you can
override them if necessary, see below).


.. _import-search-path:

Importing other source files and specifying search location(s)
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
.. index::
   single: Usage; Importing Modules
   single: Import; Search path
   single: Modules; Search path
   single: Search path; Modules

You can create multiple source files yourself to modularize your programs.
You can also create "library" modules with handy routines that can be shared among programs.
By importing those module files, you can use them in other modules.

When the compiler encounters an ``%import mymodule`` directive, it searches for a file named
``mymodule.p8`` in the following locations (in this exact order):

* **User Source Directories**: Any directories specified with the ``-srcdirs`` command-line option, in the order they were provided.
* **Neighboring Directory**: The folder containing the source file that contains the ``%import`` directive.
* **Current Working Directory**: The directory where the compiler was started from (``.``).
* **Target Library Directories**: Target-specific library paths on the filesystem (only used by some targets or custom target configurations).
* **Internal Standard Library**: Built-in modules bundled with the compiler (embedded as internal resources).

This search order allows you to override standard library modules or neighbor modules
by placing a version with the same name in a higher priority location.
This can also be used as a "lo-fi" way to provide different source files for different
compilation targets, which is useful because the compiler currently lacks conditional
compilation like ``#ifdef``/``#endif`` in C.


.. _debugging:

Debugging
---------

.. index:: single: Usage; Debugging

On the **6502 targets**, there's support for using the monitor and debugging capabilities of the rather excellent
`VICE emulator <http://vice-emu.sourceforge.net/>`_.

The ``%breakpoint`` directive (see :ref:`directives`) in the source code instructs the compiler to put
a *breakpoint* at that position. Some systems use a BRK instruction for this, but
this will usually halt the machine altogether instead of just suspending execution.
Prog8 issues a NOP instruction instead and creates a 'virtual' breakpoint at this position.
All breakpoints are then written to a file called ``<stem>.vice-mon-list``,
which is meant to be used by the VICE and Box16 emulators.
The stem is the name of the output program file (without extension); the ``-o`` option changes it
to the stem of the given file name.
It contains a series of commands for VICE's monitor, including source labels and the breakpoint settings.
If you use the emulator autostart feature of the compiler, it will take care of this for you.
If you launch VICE manually, you'll have to use a command line option to load this file:

	``$ x64 -moncommands <stem>.vice-mon-list``

VICE will then use the label names in memory disassembly, and will activate any breakpoints as well.
If your running program hits one of the breakpoints, VICE will halt execution and drop you into the monitor.

Box16 is the alternative emulator for the Commander X16 and it also includes debugging facilities
that support these symbol and breakpoint lists.

On the **m68k targets**, no ``.vice-mon-list`` file is produced; ``%breakpoint`` emits an ``illegal``
CPU instruction directly. For ``amiga500`` and ``amiga1200``, `Copperline <https://copperline.dev/>`_
provides a built-in debugger, and the ``emudbg`` standard library module offers ``debug_printf`` and
related Copperline debug-port helpers (see :doc:`libraries`).


Troubleshooting
---------------

.. index:: single: Usage; Troubleshooting

Compilation errors or warnings
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
When there are warnings or errors during compilation of your program, no output files will be produced,
and the error messages will be printed on the screen like this:

.. code-block:: text

    ERROR file:///home/user/code/test.p8:13:9: undefined symbol: zzz

The severity is followed by the file and location in that source file where the error occurred
(editors and IDEs that show the compiler output usually make these links clickable).
The two numbers are the line number and column in the file.
There are a couple of message severities:

INFO
    informational messages that can be ignored if you want

WARNING
    things that may be a problem depending on circumstances. If there are no errors,
    a compiled program is still produced,  but it is a good idea to investigate the warnings that are printed.

ERROR
    unrecoverable problem that prevented successful compilation


Compiler doesn't run, complains about "UnsupportedClassVersionError"
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
You need to install and use JDK version 17 or newer to run the prog8 compiler. Check this with "java -version".
See :ref:`requirements`.

The computer resets after running my program (6502 targets)
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
In the default compiler configuration on the 6502/CBM targets, it is not safely possible to return back to the BASIC prompt when
your program exits. The only reliable thing to do is to reboot the system.
This is due to the fact that in this mode, prog8 will overwrite important BASIC and Kernal variables in zero page memory.
To avoid the reset from happening, use an empty ``repeat`` loop at the end of your program to keep it from exiting.
Alternatively, if you want your program to exit cleanly back to the BASIC prompt,
you have to use ``%zeropage basicsafe``, see :ref:`directives`.
The reason this is not the default is that it is very beneficial to have more zeropage space available to the program,
and programs that have to return cleanly to the BASIC prompt are considered to be the exception.
(This does not apply to the m68k targets, which have no BASIC or zero page.)


Odd text and screen colors at start (6502 targets)
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
On the 6502/CBM targets, Prog8 will reset the screen mode and colors to a uniform well-known state. If you don't like the
default text and screen colors, you can simply change them yourself to whatever you want at the
start of your program. It depends on the computer system how you do this but there are some
routines in the textio module to help you with this.
Alternatively you can choose to disable this re-initialization altogether
using ``%option no_sysinit``, see :ref:`directives`.

Floats error
^^^^^^^^^^^^
Are you getting an assembler error about undefined symbols such as ``not defined 'floats'``?
This happens when your program uses floating point values, and you forgot to import ``floats`` library.
If you use floating points, the compiler needs routines from that library.
Fix it by adding an ``%import floats``.

Floating point programs crash on the Amiga (m68k targets)
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
Using floats makes the compiler assemble with ``-m68020 -m68881``, so the program then requires
a 68020 CPU with a 68881/68882 FPU. Every floating-point operation (including ``floats.print()``
and ``floats.parse()``) is emitted as a direct FPU instruction, and without that hardware the program
crashes with an illegal instruction at its first float operation.
Run it on a 68020+ machine with an FPU, an upgraded system, or an emulator configured with an FPU
(the ``qemu68k`` target launches QEMU's ``m68020`` CPU model, which emulates an FPU).
AmigaOS does provide software floating-point libraries (``mathieee*.library``), but Prog8 does not use them.

Gradle error when building the compiler yourself
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
If you get a gradle build error containing the line "No matching toolchains found for requested specification"
or "Gradle requires JVM 17 or later to run", it means that the Gradle build tool can't locate the correct version of the JDK to use.
You will need a Java JDK version 17 or higher to build and run the compiler.

Strange assembler errors
^^^^^^^^^^^^^^^^^^^^^^^^
If the compilation of your program fails in the assembly step, please check that you have
the required assembler installed on your PATH: ``64tass`` (version 1.58.0 or newer) for 6502 targets,
or ``vasmm68k_mot`` (and ``vlink`` for ``qemu68k``) for m68k targets. See :ref:`requirements`.
On 6502 targets, also make sure that inside hand-written inlined assembly,
you don't use symbols named just a single letter (especially 'a', 'x' and 'y').
Sometimes these are interpreted as the CPU register of that name. To avoid such confusions,
always use 2 or more letters for symbols in your assembly code.

'shadowing' warnings from the assembler (6502 targets)
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
Avoid using 'a', 'x' or 'y' as symbols in your inlined 6502 assembly code.
Also avoid using 64tass' built-in function or type names as symbols in your inlined assembly code.
The 64tass manual contains `a list of those <https://tass64.sourceforge.net/#functions>`_.

Program loads but crashes immediately on startup
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
Assuming there are no programming errors in the code and the compiler has no code generation bugs, there can be various factors that cause this:

#. you are using ``%option no_sysinit`` but the program might depend on proper initialization of the system before it can run
   (for example, on ``amiga500``/``amiga1200``, ``no_sysinit`` skips opening the standard AmigaOS libraries and CLI argument setup).
   Try removing this directive to see if it helps.
#. (6502 targets) the ``main`` block is too large for default system RAM, causing the vital program startup routines that Prog8 requires
   to move outside of the default RAM area, making them inaccessible. For example on the C128 this can occur quite quickly
   because in the default memory configuration, the BASIC ROM already appears at $4000, leaving *very* little space for your
   program code by default. Prog8 attempts to reconfigure the memory but it can't because the routine doing that is not
   accessible anymore and the program will jump to random code, crashing the system.
   Make sure the startup logic appears "soon enough" in your program - if in doubt, check the generated assembly file listing
   to see how large the ``main`` block is and where the startup routines are placed. If this is in fact the problem,
   you need to modularize the code and move stuff out of the ``main`` block and into their own block(s).


Examples
--------

.. index:: single: Examples; Examples in source tree

A bunch of example programs can be found in the :source:`examples` directory of the source tree on Github.
(Or download the source archive from there to get all the files at once).

There are cross-platform examples that can be compiled for various systems unaltered,
and there are also examples specific to certain systems (C64, X16, Amiga in ``examples/amiga/``, QEMU m68k in ``examples/qemu68k/``, etcetera).
So for instance, to compile and run the Commodore 64 rasterbars example program, use this command:

.. code-block:: bash

    $ java -jar prog8c.jar -target c64 -emu examples/c64/rasterbars.p8

or:

.. code-block:: bash

    $ /path/to/prog8c -target c64 -emu examples/c64/rasterbars.p8

Or for an Amiga 500 example:

.. code-block:: bash

    $ /path/to/prog8c -target amiga500 -emu examples/amiga/circles.p8
