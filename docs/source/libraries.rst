*************************************
Library modules and builtin functions
*************************************
.. index:: pair: Standard Libraries; Overview

The compiler provides several library modules with useful subroutine and variables.
There are also a bunch of builtin functions.

Some of the libraries may be specific for a certain compilation target, or work slightly different,
but some effort is put into making them available across compilation targets.

This means that as long as your program is only using the subroutines from these
libraries and not using hardware- and/or system dependent code, and isn't hardcoding certain
assumptions like the screen size, the exact same source program can
be compiled for multiple different target platforms. Many of the example programs that come
with Prog8 are written like this.

You can ``%import`` and use these modules explicitly, but the compiler may also import one or more
of these library modules automatically as required.

.. note::
    For full details on what is available in the libraries, please study their source code here:
    :source:`compiler/res/prog8lib`

.. caution::
    The resulting compiled binary program *only works on the target machine it was compiled for*.
    You must recompile the program for every target you want to run it on.

.. note::
    Several algorithms and math routines in Prog8's assembly library files are adapted from
    code publicly available on https://www.codebase64.net/


.. _builtinfunctions:

Built-in Functions
------------------
.. index:: single: Standard Libraries; Built-in Functions

There's a set of predefined functions in the language. These are fixed and can't be redefined in user code.
You can use them in expressions and the compiler will evaluate them at compile-time if possible.


Array operations
^^^^^^^^^^^^^^^^

:index:`len` (x)
    Number of values in the array value x, or the number of characters in a string (excluding the 0-byte).
    Note: this can be different from the number of *bytes* in memory if the datatype isn't a byte. See sizeof().
    Note: lengths of strings and arrays are determined at compile-time! If your program modifies the actual
    length of the string during execution, the value of len(s) may no longer be correct!
    (use the ``strings.length`` routine if you want to dynamically determine the length by counting to the
    first 0-byte)

Math
^^^^
.. index:: pair: Standard Libraries; Math builtin

:index:`abs` (x)
    Returns the absolute value of a number (integer or floating point).

:index:`clamp` (value, minimum, maximum)
    Returns the value restricted to the given minimum and maximum.
    Supported for integer types only, for floats use ``floats.clampf()`` instead.

:index:`divmod` (dividend, divisor)
    Returns quotient and remainder of the division as two ubyte, uword, byte or word values.
    Performs the division only once. Using '/' and '%' separately
    would perform the division twice, so using divmod is much more efficient for this.
    Signed (``byte``/``word``) division truncates the quotient toward zero, and the remainder
    takes the sign of the dividend: ``divmod(-7, 3)`` returns -2 and -1, ``divmod(7, -3)`` returns -2 and 1.
    This is the same on all targets. Signed divmod is available on the 6502 targets, the m68k targets and the virtual target.
    **Clobbers:** ``cx16.r15`` (stores the remainder there, for the uword and word versions).
    The ``%`` operator on its own used to also clobber ``cx16.r15`` but now preserves it.

:index:`gcd` (a, b)
    Returns the GCD (greatest common divisor) of uwords a and b
    The routine is efficient and uses bit shifts instead of divisions.
    **Clobbers:** ``cx16.r0`` and ``cx16.r1``.

:index:`max` (x, y)
    Returns the largest of x and y. Supported for integer types only, for floats use ``floats.maxf()`` instead.

:index:`min` (x, y)
    Returns the smallest of x and y. Supported for integer types only, for floats use ``floats.minf()`` instead.

:index:`sgn` (x)
    Get the sign of the value (integer or floating point).
    The result is a byte: -1, 0 or 1 (negative, zero, positive).

:index:`sqrt` (x)
    Returns the square root of the number.
    (to do the reverse - squaring a number - just write ``x*x``).
    Accepts ubyte or uword value (result is ubyte). 
    Also accepts long (result is uword), but when the value is <0 the result is undefined and the program will crash or halt.
    Also accepts floating point numbers, but when the value is <0 the result is undefined and the program will likely terminate with an "illegal quantity" error.

CPU Stack
^^^^^^^^^
:index:`push` (value)
    pushes a byte value on the CPU hardware stack.
    Low-level function that is seldomly used in user code.

:index:`pushw` (value)
    pushes a 16-bit word value on the CPU hardware stack.
    Low-level function that is seldomly used in user code.
    Don't assume anything about the order in which the bytes are pushed - popw will make sense of them again.

:index:`pushp` (value)  **experimental, may change or be removed**
    pushes a pointer value on the CPU hardware stack.
    On 2-byte pointer targets this is the same as pushw, on 32-bit pointer targets it acts as pushl.
    Low-level function that is seldomly used in user code.
    Don't assume anything about the order in which the bytes are pushed - popp will make sense of them again.

:index:`pushl` (value)
    pushes a 32-bit value on the CPU hardware stack.
    Low-level function that is seldomly used in user code.
    Don't assume anything about the order in which the bytes are pushed - popl will make sense of them again.

:index:`pushf` (value)
    pushes a floating point value on the CPU hardware stack.
    Low-level function that is seldomly used in user code.
    Don't assume anything about the order in which the bytes are pushed - popf will make sense of them again.

:index:`pop` ()
    pops a byte value off the CPU hardware stack and returns it.
    Low-level function that is seldomly used in user code.

:index:`popw` ()
    pops a 16-bit word value off the CPU hardware stack that was pushed before by pushw, and returns it.
    Low-level function that is seldomly used in user code.

:index:`popp` ()   **experimental, may change or be removed**
    pops a pointer value off the CPU hardware stack that was pushed before by pushp, and returns it.
    On 2-byte pointer targets this is the same as popw, on 32-bit pointer targets it acts as popl.
    Low-level function that is seldomly used in user code.

:index:`popl` ()
    pops a 32-bit value off the CPU hardware stack that was pushed before by pushl, and returns it.
    Low-level function that is seldomly used in user code.

:index:`popf` ()
    pops a floating point value off the CPU hardware stack that was pushed before by pushl, and returns it.
    Low-level function that is seldomly used in user code.


Miscellaneous
^^^^^^^^^^^^^
.. index:: single: Standard Libraries; Miscellaneous built-ins

:index:`cmp` (x,y)
    Compare the integer value x to integer value y. Does not return a value; instead the result is conveyed via the CPU status flags (N, V, Z, C).
    This is a low-level operation: you must use conditional branches (``if_cs``, ``if_cc``, ``if_z``, ``if_nz``, etc.) to read the result.

    On the 6502 target, unsigned types use the ``CMP`` instruction (sets N, Z, C), while signed types use ``SEC | SBC`` (sets N, V, Z, C).
    The carry flag convention follows the 6502: C=1 means no borrow (x >= y unsigned), C=0 means borrow (x < y unsigned).
    Other CPU targets (e.g. 68000) may invert the carry flag meaning, so ``cmp()`` results are not portable across architectures.

    For most purposes, ``sgn(x - y)`` is easier to use: it returns -1 (x < y), 0 (x == y), or 1 (x > y) as a proper byte value
    that can be stored, passed to routines, or used in expressions.

:index:`lsb` (x)
    Get the least significant (lower) byte of the value x. Equivalent to ``x & 255`` or even ``x as ubyte``.

:index:`lsw` (x)
    Get the least significant (lower) word of the value x. Equivalent to ``x & 65535`` or even ``x as uword``.

:index:`msb` (x)
    Get the most significant (highest) byte of the word or long value
    (so for a long value, msb($11223344) is $11, not $33. To grab the bank byte of a long variable, you need to do this:
    ``lsb(msw(longvariable))`` or the equivalent ``@(&longvariable+2)``.)  But also look at the ``lmh`` function.

:index:`lmh` (x)
    Get the three low, mid and high (bank) bytes of the given long value. The upper byte (bits 24-31) of the long value is not considered.
    So this means lmh($11223344) returns the three bytes $44, $33, $22 in that order.
    For the Commander X16 a possible use of this function is to set the 24-bits Vera address in one assignment statement:
    ``cx16.VERA_ADDR_L, cx16.VERA_ADDR_M, cx16.VERA_ADDR_H = lmh(address)``

:index:`msw` (x)
    Get the most significant (higher) word of the value x. For all word and byte numbers this will always result in 0.
    For a long integer though, it returns the upper 16 bits of x as an uword.
    If x is a constant integer not greater than a 24 bit number ($ffffff), ``msw(x)`` will actually give you the bank byte of x (bits 16 to 23).
    You can treat this as an ubyte value, even if the function is normally returning a uword:
    ``msw($123456)`` is $0012, which you can treat as an ubyte.  ``msw($12345678)`` is $1234, an uword.
    ``msw`` of a *variable* will always be considered to be an uword, so to grab the bank byte of a long variable, you need to do this:
    ``lsb(msw(longvariable))`` or the equivalent ``@(&longvariable+2)``.

:index:`mkword` (msb, lsb)
    Efficiently create a word value from two bytes (the msb and the lsb). Avoids multiplication and shifting.
    So mkword($80, $22) results in $8022.

    .. note::
        The arguments are in 'natural' left to right reading order that is first the msb then the lsb.
        The system stores this 16-bit word value in memory in little-endian format on the 6502 targets
        (lsb first, then msb); the m68k targets store it big-endian (msb first).

:index:`mklong` (msb, b2, b1, lsb)
    Efficiently create a long value from four bytes (the msb, second, first and finally the lsb). Avoids multiplication and shifting.
    So mklong($12, $34, $56, $78) results in $12345678.

    .. note::
        The arguments are in 'natural' left to right reading order that is first the msb then the lsb.
        The system stores this 32-bit word value in memory in little-endian format on the 6502 targets
        (lsb first, then b1, b2 and finally the msb); the m68k targets store it big-endian (msb first).

:index:`mklong2` (msw, lsw)
    Efficiently create a long value from two words (the msw, and the lsw). Avoids multiplication and shifting.
    So mklong2($1234, $abcd) results in $1234abcd.

    .. note::
        The arguments are in 'natural' left to right reading order that is first the msw then the lsw.
        Don't get confused by how the system actually stores this 32-bit word value in memory (which is
        in little-endian format, so lsw first then the msw, on the 6502 targets; the m68k targets store
        it big-endian, msw first)

:index:`offsetof` (Struct.field)
    The offset in bytes of the given field in the struct. The first field will always have offset 0.
    Usually you just reference the fields directly but in some cases it might be useful to know how many
    bytes from the start of the structure a field is located at.

:index:`peek` (address)
    same as @(address) - reads the byte at the given address in memory.

:index:`peekbool` (address)
    Reads the boolean value (byte 0 or 1) at the given address in memory and returns it.
    If the memory location contains another value than 0 or 1, results are undefined.

:index:`peekw` (address)
    reads the word value at the given address in memory. Word is read in the target's native byte order:
    little-endian (lsb first) on the 6502 targets, big-endian (msb first) on the m68k targets.
    To read addresses or pointers portably, use ``peekp`` instead (addresses are 16-bit words on
    6502 targets but 32-bit longs on m68k targets).
    Caution: when using peekw to get words out of an array pointer, make sure the array is *not* a split word array
    (peekw requires the LSB and MSB of the word value to be consecutive in memory).
    On m68k targets the address must be even: a 68000 raises an address error on an odd address
    (a 68020 or later allows it, but slower). Use ``sys.read_be_uword`` if the address may be odd.

:index:`peekp` (address)  **experimental, may change or be removed**
    reads a pointer value at the given address in memory. This is the portable way to read an address:
    On 16-bit targets this reads 2 bytes (like peekw), on 32-bit targets this reads 4 bytes (like peekl).
    On m68k targets the address must be even (see ``peekl``).

:index:`peekl` (address)
    reads the signed long value at the given address in memory. Long is read in the target's native byte order:
    little-endian (lsb first) on the 6502 targets, big-endian (msb first) on the m68k targets.
    On m68k targets the address must be even: a 68000 raises an address error on an odd address
    (a 68020 or later allows it, but slower). Use ``sys.read_be_long`` if the address may be odd.

:index:`peekf` (address)
    reads the float value at the given address in memory. On CBM machines, this reads 5 bytes.

:index:`poke` (address, value)
    same as @(address)=value - writes the byte value at the given address in memory.

:index:`pokebool` (address, value)
    Writes the boolean value at the given address in memory, as byte 0 or 1.
    Can also be written as pokebowl(addres, value), just for fun.

:index:`pokew` (address, value)
    writes the word value at the given address in memory, in the target's native byte order:
    little-endian (lsb first) on the 6502 targets, big-endian (msb first) on the m68k targets.
    To write addresses or pointers portably, use ``pokep`` instead.
    On m68k targets the address must be even: a 68000 raises an address error on an odd address.

:index:`pokel` (address, value)
    writes the signed long value at the given address in memory, in the target's native byte order:
    little-endian (lsb first) on the 6502 targets, big-endian (msb first) on the m68k targets.
    On m68k targets the address must be even: a 68000 raises an error on an odd address.

:index:`pokef` (address, value)
    writes the float value at the given address in memory. On CBM machines, this writes 5 bytes.

:index:`pokep` (address, value)  **experimental, may change or be removed**
    writes the pointer value at the given address in memory.
    On 16-bit targets this writes 2 bytes (like pokew), on 32-bit targets this writes 4 bytes (like pokel).
    On m68k targets the address must be even (see ``pokel``).

:index:`pokemon` (address, value)
    Like poke(), but also returns the previous value in the given address.
    Also doesn't have anything to do with a certain video game.

:index:`rol` (x)
    Rotate the bits in x (byte or word) one position to the left.
    This uses the CPU's rotate semantics: bit 0 will be set to the current value of the Carry flag,
    while the highest bit will become the new Carry flag value.
    Essentially, it is a 9-bit or 17-bit rotation.
    On M68k targets, the extend (X) bit substitutes the carry flag for rotates, because M68k has
    separate C and X flags; ``set_carry`` and ``clear_carry`` manage both.
    Modifies in-place, doesn't return a value (so can't be used in an expression).
    You can rol a memory location directly by using the direct memory access syntax, so like ``rol(@($5000))``
    You can use ``if_cc`` or ``if_cs`` after a rol to act on the new carry bit, if required.

:index:`rol2` (x)
    Like ``rol`` but now as 8-bit or 16-bit rotation.
    It uses some extra logic to not consider the carry flag as extra rotation bit.
    Modifies in-place, doesn't return a value (so can't be used in an expression).
    You can rol a memory location directly by using the direct memory access syntax, so like ``rol2(@($5000))``

:index:`ror` (x)
    Rotate the bits in x (byte or word) one position to the right.
    This uses the CPU's rotate semantics: the highest bit will be set to the current value of the Carry flag,
    while bit 0 will become the new Carry flag value.
    Essentially, it is a 9-bit or 17-bit rotation.
    On M68k targets, the extend (X) bit substitutes the carry flag for rotates, because M68k has
    separate C and X flags; ``set_carry`` and ``clear_carry`` manage both.
    Modifies in-place, doesn't return a value (so can't be used in an expression).
    You can ror a memory location directly by using the direct memory access syntax, so like ``ror(@($5000))``
    You can use ``if_cc`` or ``if_cs`` after a ror to act on the new carry bit, if required.

:index:`ror2` (x)
    Like ``ror`` but now as 8-bit or 16-bit rotation.
    It uses some extra logic to not consider the carry flag as extra rotation bit.
    Modifies in-place, doesn't return a value (so can't be used in an expression).
    You can ror a memory location directly by using the direct memory access syntax, so like ``ror2(@($5000))``

:index:`setlsb` (x, value)
    Sets the least significant byte of word or long variable x to a new value.

:index:`setmsb` (x, value)
    Sets the most significant byte of word or long variable x to a new value.

sizeof (name)  ;  sizeof(datatype)  ;  sizeof(&name)  ;  sizeof(&&name)  ;  sizeof(^^type)
    The constant number of bytes that the object 'name', the type 'datatype', or a pointer occupies in memory.
    For instance, for a variable of type uword, the sizeof is 2.
    For a 10 element array of floats, it is 50 (on the C64, where a float is 5 bytes).
    For a string, it returns the size of the string in memory (which includes the 0-byte terminator at the end).
    For address-of expressions like ``&variable`` or ``&&variable``, it returns the :ref:`pointer size <pointer_size>` for the target.
    For pointer types like ``^^float`` or ``^^MyStruct``, it returns the :ref:`pointer size <pointer_size>` for the target.
    Note: usually you will be interested in the number of elements in an array, or the number of characters in the string; use ``len()`` for that.

:index:`memory` (name, size, alignment)  ;  memory(name)
    Returns the address of the first location of a statically "reserved" block of memory with the given name.
    The 3-argument version reserves a block of the given size in bytes and optional alignment, and returns the address of it.
    The 1-argument version acts only as a reference to a block that must be reserved elsewhere in the program.
    The name must be a string literal, it cannot be empty or be a variable.
    This routine can be used to "reserve" parts of the memory where a normal byte array variable would
    not suffice; for instance if you need more than 256 consecutive bytes.
    The return value is an uword address, and you can use that like a pointer to the memory buffer.
    The block is *uninitialized memory*; unlike other variables in Prog8 it is *not* set to zero at the start of the program!
    (if that is required, you can do so yourself using ``memset``).
    No *dynamic* allocation is done; the block with this name is placed in memory only once!
    If you specify an alignment value >1, it means the block of memory will
    be aligned to such a dividable address in memory, for instance an alignment of $100 means the
    memory block is aligned on a page boundary, and $2 means word aligned (even addresses).
    Requesting the address of such a named memory block again later with
    the same name, will result in the same address as before.
    When reusing blocks in that way (using the 3-argument version), it is required that the size and alignment arguments are identical,
    otherwise you'll get a compilation error.  To avoid duplicating these details it's easier to use the 1-argument version and just refer to the name only.

:index:`call` (address) -> uword
    Calls a subroutine given by its memory address. You cannot pass arguments directly,
    although it is of course possible to do this via the global ``cx16.r0...`` registers for example.
    It is *not* possible to use cpu registers to pass arguments, because these are clobbered while performing the call!
    It is assumed the subroutine returns a word value (in AY), if it does not, just add void to the call to ignore the result value.
    This function effectively creates an "indirect JSR" if you use it on a ``uword`` pointer variable.
    But because it doesn't handle bank switching etcetera by itself,
    it is a lot faster than ``callfar``. And it works on other systems than just the Commander X16.

:index:`callfar` (bank, address, argumentword) -> uword
    Calls an assembly routine in another bank.
    Be aware that ram OR rom bank may be changed depending on the address it jumps to!
    The argumentword will be loaded into the A+Y registers before calling the routine.
    The uword value that the routine returns in the A+Y registers, will be returned.
    NOTE: this routine is very inefficient, so don't use it to call often. Set the bank yourself
    or even write a custom tailored trampoline routine that you reuse. Or use ``call`` if you can.

:index:`callfar2` (bank, address, argA, argX, argY, argCarry) -> uword
    Identical to ``callfar``, except here you can give arguments not only for AY,
    but for each of the A, X and Y registers (each an ubyte) and the Carry status bit as well (a boolean).

:index:`rsave`
    Saves all registers including status (or only X) on the stack
    Note: the 16 bit 'virtual' registers of the Commander X16 are *not* saved,
    but you can use ``cx16.save_virtual_registers()`` for that.

:index:`rrestore`
    Restore all registers including status (or only X) back from the cpu hardware stack
    Note: the 16 bit 'virtual' registers of the Commander X16 are *not* restored,
    but you can use ``cx16.restore_virtual_registers()`` for that.


Low-fi variable and subroutine definitions in all available library modules
---------------------------------------------------------------------------

These are auto generated and contain no documentation, but provide a view into what's available.
Grouped per compilation target.

* `c64 <_static/symboldumps/skeletons-c64.txt>`_
* `c128 <_static/symboldumps/skeletons-c128.txt>`_
* `cx16 <_static/symboldumps/skeletons-cx16.txt>`_
* `pet32 <_static/symboldumps/skeletons-pet32.txt>`_
* `virtual <_static/symboldumps/skeletons-virtual.txt>`_
* `amiga500 <_static/symboldumps/skeletons-amiga500.txt>`_
* `amiga1200 <_static/symboldumps/skeletons-amiga1200.txt>`_
* `qemu68k <_static/symboldumps/skeletons-qemu68k.txt>`_


Library modules
---------------

.. _library-adpcm:

adpcm  (cx16, m68k)
^^^^^^^^^^^^^^^^^^^
Routines to decode IMA-ADPCM compressed audio sample data. This is a lossy compression that reduces the
data size by a factor of 4. Reference info about the compression `here <https://wiki.multimedia.cx/index.php/IMA_ADPCM>`_ and
`here <https://wiki.multimedia.cx/index.php/Microsoft_IMA_ADPCM>`_ .

The decoder routines in this module support mono and stereo streams, *but only with 256 byte block size*
The standard allows for other block sizes but this decoder only accepts 256!
**NOTE:** for speed reasons this implementation doesn't guard against clipping errors.
If the sound playback sounds distorted, lower the volume of the source waveform a little bit and try again.

**How to create a compatible ADPCM audio file?**
Use ffmpeg or `adpcm-xq <https://github.com/dbry/adpcm-xq>`_ like so (example):
``ffmpeg -i source.mp3 -ar 16000 -ac 1 -c:a adpcm_ima_wav -block_size 256 -map_metadata -1 -bitexact out.wav``
or with adpcm_xq: ``adpcm-xq -4 -b8 -n  uncompressed.wav output.wav``

Possible pre-filter step to improve encoded sound quality (note that the filter parameters depend on the sample rate! Ask google what the correct parameters should be for different sample rates!):
``ffmpeg -i input.wav -af "highpass=f=50, lowpass=f=10000, acompressor=threshold=-12dB:ratio=3:attack=8:release=60, loudnorm=I=-16:TP=-1.5, aresample=22050" intermediate.wav```

On the cx16 target the decoded samples are written directly to the Vera's PCM FIFO buffer:

``sub decode_block_mono(uword nibblesptr)``
    Decodes one 256 byte block of adpcm data, into the Vera's PCM FIFO buffer.
    Decoded data is 16 bit mono PCM, 505 samples = 1010 bytes.

``sub decode_block_stereo(uword nibblesptr)``
    Decodes one 256 byte block of adpcm data, into the Vera's PCM FIFO buffer.
    Decoded data is 16 bit stereo PCM, 498 samples = 996 bytes.

On the m68k targets (amiga500, amiga1200, qemu68k) the decoded samples are written to a
caller-provided memory buffer instead:

``sub decode_block_mono(pointer nibblesptr, pointer outptr)``
    Decodes one 256 byte block of adpcm data into the memory buffer at ``outptr``.
    The output buffer must hold at least 1010 bytes; the decoder does not bounds-check its writes.
    Decoded data is 16 bit mono PCM, 505 samples = 1010 bytes (big-endian).

``sub decode_block_stereo(pointer nibblesptr, pointer outptr)``
    Decodes one 256 byte block of adpcm data into the memory buffer at ``outptr``.
    The output buffer must hold at least 996 bytes; the decoder does not bounds-check its writes.
    Decoded data is 16 bit stereo PCM, 498 samples = 996 bytes (big-endian, interleaved).

If you just want to decode the data in memory you can use a few low-level routines directly to decode single nibbles etc.
Look at the :source:`adpcm source code <compiler/res/prog8lib/cx16/adpcm.p8>` (cx16)
or :source:`m68k adpcm source code <compiler/res/prog8lib/shared_m68k_adpcm.p8>` to find out what other routines are available.

.. note::
    Libraries that only exist on the Amiga targets (``amiga500`` and ``amiga1200``)
    are documented separately in :doc:`amigalibraries`.


arena
^^^^^
.. index:: pair: Libraries; arena

Simple arena/bump allocator over caller-provided static memory slabs.
Each compilation target imports the same ``arena`` module name, but the
per-target implementation selects the appropriate size type and state API.

Typical use on a 6502 target::

    %import arena

    arena.init(memory("arena", 4000, 0), 4000)
    ^^Node node = arena.alloc(sizeof(Node))

On m68k and virtual targets the allocator state is caller-owned: every call
takes an ``arena.Arena`` struct pointer, so any number of independent slabs
can be managed at the same time::

    %import arena

    arena.Arena level_arena
    arena.init(&&level_arena, memory("levelarena", 4000, 0), 4000)
    ^^Node node = arena.alloc(&&level_arena, sizeof(Node))
    arena.reset(&&level_arena)

Use ``&&`` to get a typed ``^^Arena`` pointer to the state struct. An ordinary
``&`` also works on these targets, but produces an untyped ``long`` address
rather than a typed pointer, so ``&&`` is preferable. There are no state-less
calls on these targets, so source written for 6502 targets must pass an arena
here (see ``examples/pointers/fountain-virtual.p8`` for the pattern).

On 6502 targets:

``sub init(pointer base_addr, uword size)``
    Initializes the arena over the range ``[base_addr, base_addr + size)``.
    The slab and each allocation can be at most 64 KB. Odd sizes are
    allocated exactly as requested; no even-address rounding is performed.

``sub alloc(uword size) -> pointer``
    Allocates ``size`` bytes from the arena. It returns 0 when ``size``
    is 0 or the slab does not have enough space left.

``sub reset()``
    Discards all allocations and makes the slab available again from its start.
    The module tracks only one slab at a time; initializing it again replaces
    the previously tracked range.

On m68k and virtual targets:

``arena.Arena``
    State struct holding the ``base``, ``next`` and ``end`` pointers of one
    slab. Declare one instance per arena you want to manage.

``sub init(^^Arena state, pointer base_addr, long size)``
    Initializes the given arena over the range ``[base_addr, base_addr + size)``.
    The long size allows slabs larger than 64 KB.

``sub alloc(^^Arena state, long size) -> pointer``
    Allocates ``size`` bytes from the given arena. Odd sizes are rounded up to
    an even address so word, long, and struct accesses stay aligned. It returns
    0 when ``size`` is 0 or that slab does not have enough space left.

``sub reset(^^Arena state)``
    Discards all allocations in the given arena and makes its slab available
    again from its start. Other arenas are unaffected.

Read the :source:`word-sized arena source code <compiler/res/prog8lib/shared_word_arena.p8>`
and :source:`long-sized arena source code <compiler/res/prog8lib/shared_long_arena.p8>` for details.


bcd
^^^
.. index:: pair: Libraries; bcd

Decimal addition and subtraction routines using packed BCD values. For example,
``$0987 + $1111`` produces ``$2098`` rather than the usual binary result
``$1a98``. A BCD value can be printed directly as hexadecimal because each
hexadecimal digit represents one decimal digit.

The library uses the CPU's BCD instructions. It is not available on the ``virtual`` target.

Available value-returning routines:

- ``sub addb(byte a, byte b) -> byte``
- ``sub addub(ubyte a, ubyte b) -> ubyte``
- ``sub addw(word a, word b) -> word``
- ``sub adduw(uword a, uword b) -> uword``
- ``sub addl(long a, long b) -> long``
- ``sub addtol(^^long a, long b)``    (adds ``b`` in-place to ``a``)
- ``sub subb(byte a, byte b) -> byte``
- ``sub subub(ubyte a, ubyte b) -> ubyte``
- ``sub subuw(uword a, uword b) -> uword``
- ``sub subl(long a, long b) -> long``
- ``sub subfroml(^^long a, long b)``   (subtracts ``b`` in-place from ``a``)

The in-place long routines try to avoid copying values.


.. _library-bmx:

bmx  (cx16 only)
^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; bmx

Routines to load and save "BMX" files, the CommanderX16 bitmap file format:
`BMX file format specification <https://cx16forum.com/forum/viewtopic.php?t=6945>`_
Only the *uncompressed* bitmaps variant is supported in this library for now.
See :ref:`fileformats` for the header layout, the palette encoding, and the
``scripts/bmx.py`` converter.

The routines are designed to be fast and they bulk load/save the data directly into or from vram,
without the need to buffer something in main memory.

For details about what routines are available, have a look at
the :source:`bmx source code <compiler/res/prog8lib/cx16/bmx.p8>` .
There's also the "showbmx" example to look at.


buffers
^^^^^^^
.. index:: pair: Libraries; buffers

Provides few data buffer routines. These are available:

- ``smallstack``        a fast 256 byte stack (LIFO) that is independent of the CPU stack.
- ``smallringbuffer``   a fast 256 byte ringbuffer (FIFO).
- ``stack``             a stack (LIFO) with up to 8Kb of data.
- ``ringbuffer``        a ringbuffer (FIFO) with up to 8Kb of data.

On the Commander X16 the 8Kb stack and ringbuffer implementations use a HIRAM bank instead of regular system memory.
You tell it which bank to use by calling ``init(bank)`` with the bank number as argument.

Read the :source:`buffers source code <compiler/res/prog8lib/buffers.p8>`
to see what's in there. Note that on the X16, the init() routines have that extra bank parameter.


cbm
^^^
.. index:: pair: Libraries; cbm

Commodore (CBM) common variables, vectors and kernal routines. This 'library' is part of syslib and as such is always available.
There's too much in this library to list in the docs here, but you can find things like:

- memory mapped variables such as ``TIME_HI``, ``TIME_MID`` and ``TIME_LO``  (the 3 bytes making up the jiffy clock)
- cbm kernal routine extsubs such as ``CHROUT`` and ``PLOT``
- helper routines such as ``GETIN2`` and ``RDTIML`` (convenience wrappers around existing kernal routines)

It has way too much to include here, you have to study the
:source:`syslib source code <compiler/res/prog8lib/c64/syslib.p8>`   to see what is there.
The version linked here is the C64 version itself - on other targets in the CBM family (PET, C128 etc)
it will contain different things based on what is available there. But the stuff common to the CBM family of compiler targets is there.


.. _library-compression:

compression
^^^^^^^^^^^
.. index:: pair: Libraries; compression

Routines for data compression and decompression.
For compression the 'ByteRun1' aka 'PackBits' RLE encoding is available, this is the compression that was used in old MacPaint and Amiga IFF images.
Decompressors are available for RLE, TSCrunch and ZX0 (Salvador).
See :ref:`fileformats` for the per-target availability and the compressor tools
you need to create the data.

``encode_rle (uword data, uword size, uword target, bool is_last_block) -> uword``
    Compress the given data block using ByteRun1 aka PackBits RLE encoding.
    Returns the size of the compressed RLE data. Worst case result storage size needed = (size + (size+126) / 127) + 1.
    'is_last_block' = usually true, but you can set it to false if you want to concatenate multiple
    compressed blocks (for instance if the source data is >64Kb)

``encode_rle_outfunc (uword data, uword size, uword output_function, bool is_last_block)``
    Like ``encode_rle`` but not with an output buffer, but with an 'output_function' argument.
    This is the address of a routine that gets a byte arg in A,
    which is the next RLE byte to write to the compressed output buffer or file.
    This avoids having to buffer the compressed result first.

``decode_rle (uword compressed, uword target, uword maxsize) -> uword``
    Decodes "ByteRun1" (aka PackBits) RLE compressed data. Control byte value 128 ends the decoding.
    Also stops decompressing if the maxsize has been reached. Returns the size of the decompressed data.

``decode_rle_srcfunc (uword source_function, uword target, uword maxsize) -> uword``
    Decodes "ByteRun1" (aka PackBits) RLE compressed data. Control byte value 128 ends the decoding.
    Also stops decompressing when the maxsize has been reached. Returns the size of the decompressed data.
    Instead of a source buffer, you provide a callback function that must return the next byte to compress in A.
    This is useful if the compressed data is read from a disk file for instance as this avoids having to buffer it first.
    Note: the callback routine MUST NOT MODIFY the prog8 scratch variables such as P8ZP_SCRATCH_W1 etc!

``decode_rle_vram (uword compressed, ubyte vbank, uword vaddr)``  (cx16 only)
    Decodes "ByteRun1" (aka PackBits) RLE compressed data directly into Vera VRAM, without needing an intermediate buffer.
    Control byte value 128 ends the decoding.
    While the X16 has pretty fast LZSA decompression in the kernal, RLE is still about 5 times faster to decode.
    However it also doesn't compress data nearly as well, but that's the usual tradeoff.
    There is a *compression* routine as well for RLE that you can run on the X16 itself,
    something that the lzsa compression lacks.

``decode_tscrunch (uword compressed, uword target)``
    Decompress a block of data compressed in the TSCrunch format.
    It has extremely fast decompression (approaching RLE speeds),
    better compression as RLE, but slightly worse compression ratio than LZSA.
    See https://github.com/tonysavon/TSCrunch for the compression format and compressor tool.
    **NOTE:** for speed reasons this decompressor is *not* bank-aware and *not* I/O register aware;
    it only outputs to a memory buffer somewhere in the active 64 Kb address range.

``decode_tscrunch_inplace (uword compressed)``
    Decompress a block of data compressed in the TSCrunch format *inplace*.
    This can save an extra memory buffer if you are reading crunched data from a file into a buffer.
    It has extremely fast decompression (approaching RLE speeds),
    better compression than RLE, but slightly worse compression ratio than LZSA.
    See https://github.com/tonysavon/TSCrunch for the compression format and compressor tool.
    **NOTE:** for speed reasons this decompressor is *not* bank-aware and *not* I/O register aware;
    it only outputs to a memory buffer somewhere in the 64 Kb main memory address range.

    .. note::
        The TSCrunch in-place format is a bit different than regular memory decompression.
        It works with PRG files (so with a 2 byte load-address header) for both the *source* and *compressed* data files.
        So if you want to compress and decompress a block of data from $a000-$c000 your source file has to start with
        the bytes $00 $0a, then followed by the 8192 data bytes, for a total of 8194 bytes.
        Then you need to call the compressor program with the '-i' argument to tell it to create an in-place compressed data file.
        The data file will *not* be loaded at $a000 but have its own load address closer to the end of the memory buffer.
        If all is well, you can then load and decompress it like so::

            uword tsi_start_addr = diskio.get_loadaddress("data8kb.tsi")
            cx16.rambank(2)     ; or whatever ram bank you want on the X16
            void diskio.load("data8kb.tsi", 0)      ; not load_raw!
            cx16.rambank(2)     ; make sure the ram bank is still the same
            compression.decode_tscrunch_inplace(tsi_start_addr)

``decode_zx0 (uword compressed, uword target)``
    Decompress a block of data compressed in the ZX0 format.
    This has faster decompression than LZSA, and a slightly better compression ratio as well.
    See https://github.com/einar-saukas/ZX0  for the compression format
    See https://github.com/emmanuel-marty/salvador for the compressor tool.
    **NOTE:** You have to use it with the "-classic" option to produce a data format that this decoder can handle!
    **NOTE:** for speed reasons this decompressor is *not* bank-aware and *not* I/O register aware;
    it only outputs to a memory buffer somewhere in the 64 Kb main memory address range.

.. note::
    On the m68k and ``virtual`` targets the data and target arguments of the RLE
    routines are ``^^ubyte`` pointers instead of uword addresses. On m68k
    ``decode_rle`` returns the end of the compressed input rather than the
    decoded size. The m68k and virtual ``encode_rle`` are the same plain-Prog8
    implementation; the 6502 targets have their own Prog8 version that takes
    uword addresses.


conv
^^^^
.. index:: pair: Libraries; conv

Routines to convert strings to numbers or vice versa.

- numbers to strings, in various formats (binary, hex, decimal)
- strings in decimal, hex and binary format into numbers (bytes, words, longs)

``str_ulhex(long value) -> str``
    Format the 32 bits of the value as 8 hexadecimal digits, without a sign.
    Use this to display a ``long`` as an unsigned 32-bit quantity. There is no
    unsigned decimal formatter; ``str_l`` prints the same value as signed decimal.

``str_l(long value) -> str``
    Format the value as signed decimal, with a minus sign when negative.

Read the :source:`conv source code <compiler/res/prog8lib/conv.p8>`
to see what's in there.


coroutines
^^^^^^^^^^
.. index:: pair: Libraries; coroutines

Provides a system to make cooperative multitasking programs via coroutines.
A 'coroutine' is a subroutine whose execution can be paused and resumed. This is done
in a cooperative way where the coroutine calls ``coroutines.yield`` to pause and yield control back to the
system (which then selects the next coroutine to run).
This way it can seem that your program is executing many subroutines at the same time (without the use of an interrupt routine).
This library handles the voodoo required to switch between such coroutines.

Read the :source:`coroutines source code <compiler/res/prog8lib/coroutines.p8>`
to see what's in there. And look at the ``multitasking`` example to see how it can be used.
Better docs will be written here in the manual, at some point, but until then: here is a minimal example::

    %import coroutines

    main {
        sub start() {
            coroutines.killall()
            void coroutines.add(&some_task, 1111)
            ; ... add more tasks here or later
            coroutines.run(0)
        }

        sub some_task() {
            repeat 100 {
                uword userdata = coroutines.yield()
                ; ... do something...
            }
        }
    }

.. index:: pair: Examples; Coroutines

cx16
^^^^
.. index:: pair: Libraries; cx16

Despite its name, this 'module' is available on *all targets*; it also is always available because it is a part of syslib.
On the Commander X16 this module contains a *whole bunch* of things specific to that machine
On the other targets, it only contains the definition of the 16 memory-mapped virtual registers
(cx16.r0 - cx16.r15) and the following utility routines:

``save_virtual_registers()``
    save the values of all 16 virtual registers r0 - r15 in a buffer. Might be useful in an IRQ handler to avoid clobbering them.

``restore_virtual_registers()``
    restore the values of all 16 virtual registers r0 - r15 from the buffer. Might be useful in an IRQ handler to avoid clobbering them.


For the Commander X16 version it has way too much to include here, you have to study the
:source:`syslib source code <compiler/res/prog8lib/cx16/syslib.p8>`   to see what is there.

cx16logo
^^^^^^^^
.. index:: pair: Libraries; cx16logo

Just a fun module that contains the Commander X16 logo in PETSCII graphics
and allows you to print it anywhere on the screen.

``logo ()``
    prints the logo at the current cursor position
``logo_at (column, row)``
    prints the logo at the given position


diskio
^^^^^^
.. index:: pair: Libraries; diskio

Provides several routines that deal with disk drive I/O, such as:

- list files on disk, optionally filtering by a simple pattern with ? and *
- show disk directory as-is
- display disk drive status
- load and save data from and to the disk
- delete and rename files on the disk
- send arbitrary CbmDos command to disk drive

For simplicity sake, this library is designed to work on a *single* open file
for reading, and a *single* open file for writing at any time only.
If you need to load or save to more than one file at a time, you'll have
to write your own I/O routines (or supplement the ones found here)

You can set the active *disk drive number*, so it supports multiple drives, just one at a time.
It does not support reading from more than one file or writing to more than one file at a time.

Commander X16 additions:
Headerless load and save routines are available (load_raw, save_raw).
On the Commander X16 it tries to use that machine's fast Kernal loading routines if possible.
Routines to directly load data into video ram are also present (vload and vload_raw).
Also contains a helper function to calculate the file size of a loaded file (although that is truncated
to 16 bits, 64Kb)
Also contains routines for operating on subdirectories (chdir, mkdir, rmdir), to relabel the disk,
and to seek in open files.

Read the :source:`diskio source code <compiler/res/prog8lib/cx16/diskio.p8>`
to see what's in there. (Note: slight variations for different compiler targets)

.. note::
    Opening a file using f_read() or f_read_w() doesn't set the default i/o channels to that file.
    In fact, after calling routines in diskio, it resets the input and output channels to their
    defaults (keyboard and screen).
    If you are going to do kernal I/O calls like CHRIN/CHROUT/(M)ACPTR yourself on the files opened via diskio,
    you must use reset_read_channel() or reset_write_channel() before doing so. This makes
    the correct file channel active. The diskio routines themselves do this as well internally.

.. note::
    If you are using the X16 emulator with HostFS, and are experiencing weird behavior with these
    routines, please first try again with an SD-card image instead of HostFs.
    It is possible that there are still small differences between HostFS and actual CBM DOS in the X16 emulator.

.. note::
    There is a **maximum length for path+filename** of **50 characters** (internal buffer size).
    This applies to all diskio routines that take a filename or path on the C64, C128, CX16,
    and PET32 targets. Commands that add a prefix (such as ``s:`` for save or ``cd:`` for chdir)
    consume 2-4 characters of that buffer, reducing the effective usable length accordingly.
    The virtual target has no such restriction since it delegates to the host operating system.

    **Tip:** Use ``chdir()`` to navigate into a subdirectory first, so that subsequent
    filename operations only need the short filename rather than the full path.

.. attention::
    Error handling is peculiar on CBM dos systems (C64, C128, cx16, PET). Read the
    descriptions for the various methods in this library for details and tips.
    PET support is limited, not all routines are available for this system.
    Also there are some weird cases in CBM dos when dealing with empty (0-byte) files. It's best to avoid such files altogether.


.. _library-emudbg:

emudbg  (cx16, virtual, amiga500, amiga1200)
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; emudbg

Emulator debug routines, for the Cx16, virtual, amiga500 and amiga1200 targets.
Allows you to interface with the emulator's debug routines/registers.
There's stuff like ``is_emulator`` to detect if running in the emulator,
and ``console_write`` to write a (iso) string to the emulator's console (stdout), etc.

On the amiga targets, ``console_write``, ``console_nl`` and ``exitemu()`` use the
WinUAE-compatible uaelib trap and work on both WinUAE and Copperline. The remaining routines
(``console_chrout``, ``console_value_*``, ``console_hex_*``, ``debug_arg``, ``debug_arg_str``,
``debug_printf``) use Copperline-specific debug ports and only work on Copperline.
``is_emulator()`` probes the uaelib trap area at $F0FF60; that probe can hang or crash
real Amiga hardware, so never run code using this module on a real machine.
Read the :source:`amiga emudbg source code <compiler/res/prog8lib/shared_amiga_emudbg.p8>`
and the `Copperline debugging documentation <https://copperline.dev/docs/run#debugging>`_
for details.

Commander X16 specifics:

*EOL (end of line) character handling:*
Writing ``iso:'\n'`` to the console doesn't produce a proper new line there, because prog8 encodes
the newline to character 13 on the X16 (this is what the X16 uses to print a newline on the screen).
You have to explicitly output a character 10 on the console to see a newline there. You can do that in several ways::

    emudbg.console_nl()
    emudbg.console_chrout(10)
    emudbg.console_write(iso:"hello\x0a")


Read the :source:`emudbg source code <compiler/res/prog8lib/cx16/emudbg.p8>` to see what's in there.
Information about the exposed debug registers is in the `emulator's documentation <https://github.com/X16Community/x16-emulator#debug-io-registers>`_.


floats
^^^^^^
.. index:: pair: Libraries; floats

.. note::
    Floating point support is available on most cbm-compatible targets (except the C128 for now), and the virtual target.
    On the X16, make sure rom bank 4 is still active before doing floating point operations (it's the bank that contains the fp routines).
    The Microsoft float multiplication used by the CBM rom routines can raise a false ``?OVERFLOW ERROR`` for products that do fit,
    when the mantissa product falls below 0.5 and the exponent check fires before normalisation. For example ``9.999999e21 * 1e16``
    fails on the C64 and the X16. ``floats.parse()`` is not affected. Prog8 does not work around this, to keep ordinary multiplication fast.
    On the C64, you have to make sure the Basic ROM is still banked in (same reason).
    On the ``qemu68k``, ``amiga500`` and ``amiga1200`` targets, floating point support requires a 68020 or better CPU with an 68881/68882 FPU.
    Every float operation, including the ``floats`` module's own ``print()`` and ``parse()``, is emitted as a direct FPU instruction,
    so a program that uses floats warns at compile time and crashes with an illegal instruction when run without an FPU.
    Use a 68020+ CPU with an 68881/68882 coprocessor, or an emulator configured with one.
    AmigaOS provides software floating-point libraries (``mathieee*.library``) that need no FPU, but Prog8 does not use them.
    For ``amiga500`` programs that use floats, the compiler automatically assembles with ``-m68020 -m68881``; the ``amiga1200`` target is
    already 68020 and is always assembled with ``-m68020 -m68881`` (this only enables assembling FPU instructions - a program
    that does not use floats still runs without an FPU).

Provides definitions for the ROM/Kernal subroutines and utility routines dealing with floating point variables.

``π`` and ``PI``
    float const for the number Pi, 3.141592653589793...

``TWOPI``
    float const for the number 2 times Pi

``E``
    float const for Euler's number, 2.718281828459045...

``EPSILON``
    float const for the smallest representable floating point value (about 2.94e-39 on CBM machines, 1.4e-45 on m68k targets, 4.9e-324 on the virtual target)

``atan (x)``
    Arctangent.

``atan2 (y, x)``
    Two-argument arctangent that returns an angle in the correct quadrant
    for the signs of x and y, normalized to the range [0, 2π]

``ceil (x)``
    Rounds the floating point up to an integer towards positive infinity.

``clampf (value, minimum, maximum)``
    returns the value restricted to the given minimum and maximum.

``cos (x)``
    Cosine.

``cot (x)``
    Cotangent: 1/tan(x)

``csc (x)``
    Cosecant: 1/sin(x)

``deg (x)``
    Radians to degrees.

``floor (x)``
    Rounds the floating point down to an integer towards minus infinity.

``ln (x)``
    Natural logarithm (base e).

``log2 (x)``
    Base 2 logarithm.

``minf (x, y)``
    returns the smallest of x and y.

``maxf (x, y)``
    returns the largest of x and y.

``mod (value, divisor)``
    Returns the modulo (remainder after division) of the two floating point numbers.

``parse (stringvalue)``
    Parses the string value as floating point number.
    Like BASIC's ``VAL``, spaces are skipped and parsing stops at the first character that is not part of
    the number, so ``"12a34"`` gives 12.0, and an empty string gives 0.0.

    The result keeps 9 significant digits: further digits only move the decimal point. A value above the
    largest float saturates to +-``MAX_FLOAT``, and a value below the smallest float gives 0.0. No error is
    raised in either case.

    This routine is available on the Commander X16, the Commodore 64 and the PET 32. The three targets share
    one implementation in the ``floats`` library code. It only uses the floating point routines of the
    machine and the zero page variables the compiler allocates for it. It does not use BASIC's ``VAL`` or
    ``FREADSTR``, nor the string heap, and it needs no particular ROM version.

    On the Amiga and QEMU 68k targets this is a native routine that uses the 68881/68882 FPU (the FPU
    requirement is described in the compiling chapter). On the virtual target the host's number conversion
    is used, so the digit count and the edge cases can differ from the 6502 targets.

``pow (base, power)``
    Raises the base to the given power.

``lerp (float v0, float v1, float t) -> float``
    Linear interpolation for t in the interval [0, 1]; guarantees the result is v1 when t is 1.

``lerp_fast (float v0, float v1, float t) -> float``
    Faster, less precise linear interpolation for t in the interval [0, 1]; does not guarantee the
    result is v1 when t is 1.

``print (x)``
    Prints the floating point number x as a string.
    There's no leading whitespace (unlike cbm BASIC when printing a floating point number)

``rad (x)``
    Degrees to radians.

``rnd ()``
    returns the next random float between 0.0 and 1.0 from the Pseudo RNG sequence.

``rndseed (seed)``
    Sets a new seed for the float pseudo-RNG sequence. Use a negative non-zero number as seed value.

``round (x)``
    Rounds the floating point to the closest integer.

``sin (x)``
    Sine.

``secant (x)``
    Secant: 1/cos(x)

``tan (x)``
    Tangent.

``tostr (x)``
    Converts the floating point number x to a string (returns address of the string buffer)
    There's no leading whitespace.


gfx_lores and gfx_hires (cx16 only)
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
.. index::
    pair: Libraries; gfx_lores
    pair: Libraries; gfx_hires

Full-screen multicolor bitmap graphics routines, available on the X16 machine only.

- gfx_lores: optimized routines for 320x240  256 color bitmap graphics mode. Compatible with X16 screen mode 128.
- gfx_hires: optimized routines for 640x480  4 color bitmap graphics mode
- enable bitmap graphics mode, also back to text mode
- drawing and reading individual pixels
- drawing lines, rectangles, filled rectangles, circles, discs
- flood fill
- drawing text inside the bitmap

Read the :source:`gfx_lores source code <compiler/res/prog8lib/cx16/gfx_lores.p8>`
or :source:`gfx_hires source code <compiler/res/prog8lib/cx16/gfx_hires.p8>`
to see what's in there.

They share the same routines.


graphics
^^^^^^^^
.. index:: pair: Libraries; graphics

Bitmap graphics routines:

- clearing the screen
- drawing individual pixels
- drawing lines, rectangles, filled rectangles, circles, discs

This library is available both on the C64 and the cx16.
It uses the ROM based graphics routines on the latter, and it is a very small library because of that.
On the X16 there's also various other graphics modules if you want more features and different screen modes. See below for those.

Read the :source:`graphics source code <compiler/res/prog8lib/c64/graphics.p8>`
to see what's in there. (Note: slight variations for different compiler targets)


lineclip
^^^^^^^^
.. index:: pair: Libraries; lineclip

Line clipping using the Elite-inspired two-stage algorithm (BBC Micro, 6502).
Based on the deep dive by Mark Moxon at https://elite.bbcelite.com/deep_dives/line-clipping.html

All coordinates are signed words (``word``). The clipping rectangle is set via ``set_cliprect``, then
``clip`` is called to clip a line segment. The algorithm handles lines that are fully inside,
fully outside, or partially crossing the clipping rectangle. With ``inside`` you can check a single pixel.

``sub set_cliprect(word x1, word y1, word x2, word y2)``
    Set the clipping rectangle coordinates, all inclusive. The rectangle must have x1 < x2 and y1 < y2.

``sub inside(word x, word y) -> bool``
    Returns true if (x,y) is inside the clipping rectangle set by ``set_cliprect``.

``sub clip(word x1, word y1, word x2, word y2) -> bool, word, word, word, word``
    Clip the line segment from (x1,y1) to (x2,y2) against the current clipping rectangle set by ``set_cliprect``.
    Returns ``visible`` (boolean), plus the clipped coordinates (or (0,0)-(0,0) if not visible).


lists
^^^^^
.. index:: pair: Libraries; lists

The ``lists`` module provides doubly linked lists on all targets. On ``amiga500`` and
``amiga1200`` it is a thin wrapper around ``exec.library`` and uses the actual Exec
``MinList``/``MinNode`` structures. Other targets use a portable implementation with
the same field names and sentinel convention for source compatibility; no AmigaOS
library is involved there. That portable layout is an implementation detail, not an
Amiga ABI guarantee for other targets.

Three struct types are provided:

- ``lists.Node`` - minimal node with ``Succ`` and ``Pred`` link pointers (``^^Node``)
- ``lists.List`` - list header with ``Head``, ``Tail`` and ``TailPred`` pointers
- ``lists.FullNode`` - extended node with ``Type``, ``Pri`` and ``Name`` fields for priority/name operations

On ``amiga500`` and ``amiga1200`` these are aliases: ``Node = exec.MinNode``, ``List = exec.MinList``, ``FullNode = exec.Node``.

At the Exec ABI level, ``List`` and ``MinList`` have the same first three pointer
fields. ``List`` then adds its type and padding bytes, while ``Node`` adds type,
priority and name fields after the two link pointers. The minimal variants omit
those extra fields and are intended for operations that do not need type checking.

A list header must be initialized once with ``init(listptr)`` (sets ``Head = &Tail``, ``Tail = 0``, ``TailPred = &Head``).
The list can then be manipulated with:

- ``init(listptr)``, ``is_empty(listptr) -> bool``
- ``add_head(listptr, node)``, ``add_tail(listptr, node)``, ``insert(listptr, node, pred)`` (``pred=0`` inserts at head)
- ``remove(node)``, ``remove_head(listptr) -> pointer``, ``remove_tail(listptr) -> pointer``
- ``enqueue(listptr, node)`` - priority-sorted insertion by ``Pri`` (requires ``FullNode`` layout, FIFO for equal priorities)
- ``find_name(listptr, name) -> pointer`` - linear search by ``Name`` (requires ``FullNode`` layout)

The Amiga Exec layout is sentinel-linked rather than null-terminated. The current
portable implementation mirrors this behavior for source compatibility. ``Tail`` remains zero,
but the last node's ``Succ`` points to the address of the ``Tail`` field (``&Tail``)
rather than to ``0``. ``&Tail`` is not a real node; when treated as one, its apparent
``Pred`` field overlays the header's ``TailPred`` field. Likewise, the first node's
``Pred`` points to ``&Head``. An empty list has ``Head == &Tail`` and ``TailPred == &Head``.
Therefore forward iteration must stop at ``&Tail`` and backward iteration at ``&Head``;
neither direction should use ``0`` as its loop terminator.

To visit every node, walk the links with a ``while`` loop. Start at ``Head`` and follow
``Succ`` until you reach ``&Tail``; or start at ``TailPred`` and follow ``Pred`` back
to the header::

    main {
        struct MyNode {
            ^^MyNode Succ       ; must be first field (offset 0)
            ^^MyNode Pred       ; must be second field
            ubyte    value      ; your own payload follows
        }
        struct MyList {
            ^^MyNode Head
            ^^MyNode Tail
            ^^MyNode TailPred
        }

        sub start() {
            ^^MyList mylist = []                ; zero-initialized header
            ^^MyNode n1 = [0, 0, 42]            ; Succ, Pred, value
            ^^MyNode n2 = [0, 0, 99]
            ^^MyNode n3 = [0, 0, 123]
            lists.init(mylist)
            lists.add_tail(mylist, n1)
            lists.add_tail(mylist, n2)
            lists.add_tail(mylist, n3)
            ^^MyNode cursor = mylist.Head
            while cursor != &mylist.Tail {
                txt.print_ub(cursor.value)
                txt.nl()
                cursor = cursor.Succ
            }
        }
    }

User-defined node structs work the same way as long as the link pointers are the first fields at
offset 0; add ``Type``/``Pri``/``Name`` after them if you need ``enqueue`` or
``find_name`` (the ``exec.Node``/``FullNode`` layout).

Allocator agnostic: the routines never allocate or free memory themselves,
they only link the ``pointer`` values you pass in. Nodes and headers can
come from static ``[]`` variables as above, from ``memory()`` slabs, or
from any arena/bump allocator. Just ensure the allocation is
suitably aligned (even address on 6502, long-aligned on m68k).

Read the :source:`lists source code <compiler/res/prog8lib/lists.p8>` and
:source:`amiga lists source code <compiler/res/prog8lib/shared_amiga_lists.p8>` for details.


.. _linked-list-iteration:

Linked-list iteration
~~~~~~~~~~~~~~~~~~~~~

Prog8 has some convenience syntax to iterate through a linked-list via a ``for`` loop.
The for loop's ``via .field`` clause selects which pointer field in the node struct to follow
from one node to the next (usually called 'next' or 'succ'). The ``until`` clause
gives the sentinel value where iteration stops (when 0, it can be omitted):: 

    ; iteration over an Amiga Exec list.
    
    main {
        ^^MyList mylist = []
        ^^MyNode n1 = [0, 0, 42]
        ^^MyNode n2 = [0, 0, 99]
        lists.init(mylist)
        lists.add_tail(mylist, n1)
        lists.add_tail(mylist, n2)

        ; forward iteration
        for node in mylist.Head via .Succ until &mylist.Tail {
            txt.print_ub(node.value)
            txt.nl()
        }

        ; backward iteration
        for node in mylist.TailPred via .Pred until &mylist.Head {
            txt.print_ub(node.value)
            txt.nl()
        }
    }

For simple null-terminated lists, ``until`` may be omitted and then the stop value defaults to ``0``::

    for node in head via .next {
        ; use node
    }


math
^^^^
.. index:: pair: Libraries; math

Low-level integer math routines (which you usually don't have to bother with directly, but they are used by the compiler internally).
Pseudo-Random number generators (byte and word).
Various 8-bit integer trig functions that use lookup tables to quickly calculate sine and cosines.
Not all routines are available on all targets.


checksumming
~~~~~~~~~~~~
.. index:: pair: Libraries; checksumming

``crc16 (uword data, uword length, uword initvalue, uword xorout) -> uword``
    Returns a CRC-16 checksum over the given data buffer, with configurable initialization value and final result xor value.
    For XMODEM type checksum, use initvalue=0 and xorout=0.
    For IBM-3740 type checksum, use initvalue=$ffff and xorout=0. (this is then equivalent to the cx16.memory_crc routine).
    Many other types are possible with different values...

``crc16_start(initvalue) / crc16_update(ubyte value) / crc16_end(xorout) -> uword``
    "streaming" crc16 calculation routines, when the data doesn't fit in a single buffer.
    Tracks the crc16 checksum in cx16.r15! If your code uses that, it must save/restore it before calling this routine!
    Call the start() routine first, feed it bytes with the update() routine, finalize with calling the end() routine which returns the crc16 value.

``crc32 (uword data, uword length) -> long``
    Calculates a CRC-32 (ISO-HDLC/PKZIP) checksum over the given data buffer.
    The 32 bits result is returned as a long value.  The routine clobbers R0/R1 and R12 through R15.

``crc32_start() / crc32_update(ubyte value) / crc32_end()``
    "streaming" crc32 calculation routines, when the data doesn't fit in a single buffer.
    Tracks the crc32 checksum in cx16.r14 and cx16.r15! If your code uses these, it must save/restore them before calling this routine!
    Call the start() routine first, feed it bytes with the update() routine, finalize with calling the end() routine that returns the result value as a long.

interpolation
~~~~~~~~~~~~~
.. index:: pair: Libraries; interpolation

The ``floats`` library also provides floating-point versions of ``lerp``, ``lerp_fast`` and ``interpolate``.

``lerp(v0, v1, t)``
    Linear interpolation routine for unsigned byte values.
    Returns an interpolation between two inputs (v0, v1) for a parameter t in the interval [0, 255]
    Guarantees v = v1 when t = 255. Also works if v0 > v1.
    **Clobbers:** X and Y (the result is returned in A).

``lerpw(v0, v1, t)``
    Linear interpolation routine for unsigned word values.
    Returns an interpolation between two inputs (v0, v1) for a parameter t in the interval [0, 65535]
    Guarantees v = v1 when t = 65535.  Also works if v0 > v1.
    **Clobbers:** A, X and Y (the result is returned in R0).

``interpolate(v, inputMin, inputMax, outputMin, outputMax)``
    Interpolate a value v in interval [inputMin, inputMax] to output interval [outputMin, outputMax]
    All values are unsigned bytes.   **Clobbers:** X and Y (the result is returned in A).

``interpolatew(v, inputMin, inputMax, outputMin, outputMax)``
    Interpolate a value v in interval [inputMin, inputMax] to output interval [outputMin, outputMax]
    All values are unsigned words.
    **Clobbers:** A, X and Y (the result is returned in R0).
    Also destroys cx16.r12 through cx16.r15 (used as multiply/division working registers), and cx16.r1, cx16.r2.

large multiplications
~~~~~~~~~~~~~~~~~~~~~
.. index:: pair: Libraries; large multiplications

``mul32 (uword a, uword b) -> long``
   Returns the full 32-bit product of two unsigned words, represented as a Prog8 ``long``.
   On the m68k cpus this even translates into a single multiplication instruction.

``mul16_last_upper () -> uword``
    Fetches the upper 16 bits of the previous 16*16 bit multiplication.
    To avoid corrupting the result, it is best performed immediately after the multiplication.
    Note: It is only for the regular 6502 cpu multiplication routine.
    It does not work for the verafx multiplication routines on the Commander X16!
    These have a different way to obtain the upper 16 bits of the result: just read cx16.r0.

    **NOTE:** the result is only valid if the multiplication was done with uword arguments (or two positive word arguments).
    As soon as a single negative word value (or both) was used in the multiplication, these upper 16 bits are not valid!
    Suggestion (if you are on the Commander X16): use ``verafx.muls()`` to get a hardware accelerated 32 bit signed multiplication.

miscellaneous
~~~~~~~~~~~~~
.. index:: pair: Libraries; miscellaneous

``direction (ubyte x1, ubyte y1, ubyte x2, ubyte y2)``
    From a pair of positive coordinates, calculate discrete direction between 0 and 23.
    This is a heavily optimized routine (small and fast).

``direction_sc (byte x1, byte y1, byte x2, byte y2)``
    From a pair of signed coordinates around the origin, calculate discrete direction between 0 and 23.
    This is a heavily optimized routine (small and fast).

``direction_qd (ubyte quadrant, ubyte xdelta, ubyte ydelta)``
    If you already know the quadrant and x/y deltas, calculate discrete direction between 0 and 23.
    This is a heavily optimized routine (small and fast).
    **Clobbers:** ``cx16.r0`` through ``cx16.r5`` (used as temporary variables).

``diff (ubyte b1, ubyte b2) -> ubyte``
    Returns the absolute difference, or distance, between the two byte values.
    (This routine is more efficient than doing a compare and a subtract separately, or using abs)

``diffw (uword w1, uword w2) -> uword``
    Returns the absolute difference, or distance, between the two word values.
    (This routine is more efficient than doing a compare and a subtract separately, or using abs)
    **Clobbers:** ``cx16.r0``

``diffl (long l1, long l2) -> long``
    Returns the absolute difference, or distance, between the two long values.


random numbers
~~~~~~~~~~~~~~
.. index:: pair: Libraries; random numbers

``rnd ()``
    Returns next random byte 0-255 from the pseudo-RNG sequence.
    Does not work in ROM code; use rnd_rom instead.

``rnd_rom ()``
    Returns next random byte 0-255 from the pseudo-RNG sequence.
    Works in ROM code, but make sure to initialize the seed values using rndseed_rom.

``rndw ()``
    Returns next random word 0-65535 from the pseudo-RNG sequence.
    Does not work in ROM code; use rndw_rom instead.

``rndw_rom ()``
    Returns next random word 0-65535 from the pseudo-RNG sequence.
    Works in ROM code, but make sure to initialize the seed values using rndseed_rom.

``randrange (ubyte n) -> ubyte``
    Returns random byte uniformly distributed from 0 to n-1 (compensates for divisibility bias)
    Does not work in ROM code; use randrange_rom instead.

``randrange_rom (ubyte n) -> ubyte``
    Returns random byte uniformly distributed from 0 to n-1 (compensates for divisibility bias)
    Works in ROM code, but make sure to initialize the seed values using rndseed_rom.

``randrangew (uword n) -> uword``
    Returns random word uniformly distributed from 0 to n-1 (compensates for divisibility bias)
    Does not work in ROM code; use randrangew_rom instead.

``randrangew_rom (uword n) -> uword``
    Returns random word uniformly distributed from 0 to n-1 (compensates for divisibility bias)
    Works in ROM code, but make sure to initialize the seed values using rndseed_rom.

``rndseed (uword seed1, uword seed2)``
    Sets a new seed for the pseudo-RNG sequence (both rnd and rndw). The seed consists of two words.
    Do not use zeros for either of the seed values!
    Does not work in ROM code; use rndseed_rom instead.

``rndseed_rom (uword seed1, uword seed2)``
    Sets a new seed for the pseudo-RNG sequence of the ROM version of the RNG (both rnd and rndw). The seed consists of two words.
    Do not use zeros for either of the seed values!

``log2 (ubyte v)``
    Returns the 2-Log of the byte value v.

``log2w (uword v)``
    Returns the 2-Log of the word value v.
    **Clobbers:** ``cx16.r0``

``log2l (long v)``
    Returns the 2-Log of the long value v.

``popcount (ubyte v)``
    Returns the number of set bits in the byte value v.

``popcount (long v)``
    Returns the number of set bits in the long value v.

``ctz (uword v)``
    Returns the number of trailing zero bits in the word value v.
    Returns 16 if v is 0.

``ctzl (long v)``
    Returns the number of trailing zero bits in the long value v.
    Returns 32 if v is 0.
    Available on m68k and virtual targets.

``reverse (uword v)``
    Returns the value v with its bit order reversed.

``reversel (long v)``
    Returns the value v with its bit order reversed.
    Available on m68k and virtual targets.

trigonometry
~~~~~~~~~~~~
.. index:: pair: Libraries; trigonometry

.. hint::
    This is a graph showing the various ranges of values mentioned in the integer sine and cosine
    routines that follow below.  (Note that the x input value never corresponds to an exact *degree*
    around the circle 0..359 as that exceeds a byte value. There's double-degrees though; 0...179)
    Only the sine function is shown, but the cosine function follows the same pattern.

.. image:: sinegraph.svg

``atan2 (ubyte x1, ubyte y1, ubyte x2, ubyte y2)``
    Fast arctan routine that uses more memory because of large lookup tables.
    Calculate the angle, in a 256-degree circle, between two points in the positive quadrant.
    **Clobbers:** ``cx16.r0`` through ``cx16.r4`` (used as temporary variables).

``sin8u (x)``
    Fast 8-bit ubyte sine using a lookup table.
    x = angle 0...2π scaled as 0...255. Result is unsigned, scaled as 0...255

``sin8 (x)``
    Fast 8-bit byte sine using a lookup table.
    x = angle 0...2π scaled as 0...255. Result is signed, scaled as -127...127

``sinr8u (x)``
    Fast 8-bit ubyte sine using a lookup table.
    x = angle 0...2π scaled as 0...179 (so each value increment is a 2° step). Result is unsigned, scaled as 0...255.
    Input values 180...255 lie outside of the valid input interval and will yield a garbage result!

``sinr8 (x)``
    Fast 8-bit byte sine using a lookup table.
    x = angle 0...2π scaled as 0...179 (so each value increment is a 2° step). Result is signed, scaled as -127...127.
    Input values 180...255 lie outside of the valid input interval and will yield a garbage result!

``cos8u (x)``
    Fast 8-bit ubyte cosine using a lookup table.
    x = angle 0...2π scaled as 0...255. Result is unsigned, scaled as 0...255

``cos8 (x)``
    Fast 8-bit byte cosine using a lookup table.
    x = angle 0...2π scaled as 0...255. Result is signed, scaled as -127...127

``cosr8u (x)``
    Fast 8-bit ubyte cosine using a lookup table.
    x = angle 0...2π scaled as 0...179 (so each value increment is a 2° step). Result is unsigned, scaled as 0...255.
    Input values 180...255 lie outside of the valid input interval and will yield a garbage result!

``cosr8 (x)``
    Fast 8-bit byte cosine using a lookup table.
    x = of angle 0...2π scaled as 0...179 (so each value increment is a 2° step). Result is signed, scaled as -127...127.
    Input values 180...255 lie outside of the valid input interval and will yield a garbage result!

There is no ``tan`` function in this library (there is a floating point ``tan`` though in the ``floats`` library).


monogfx  (cx16 and virtual)
^^^^^^^^^^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; monogfx

Full-screen lores or hires monochrome bitmap graphics routines for the X16 and virtual targets.

- two resolutions: lores 320*240 or hires 640*480 bitmap mode
- optimized routines for monochrome (2-color) graphics
- clearing screen, switching screen mode, also back to text mode
- doublebuffering option to avoid flicker
- drawing and reading individual pixels
- drawing lines, rectangles, filled rectangles, circles, discs
- flood fill
- drawing text inside the bitmap
- can draw using a stipple pattern (alternate black/white pixels) and in invert mode (toggle pixels)

Read the :source:`monogfx source code <compiler/res/prog8lib/cx16/monogfx.p8>`
and the `testmonogfx` example program, to see what's in there.


palette  (cx16 only)
^^^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; palette

Available for the Cx16 target. Various routines to set the display color palette.
There are also a few better looking Commodore 64 color palettes available here,
because the Commander X16's default colors for this (the first 16 colors) are too saturated
and are quite different than how they looked on a VIC-II chip in a C64.

Some routines may require a colors array as @nosplit (such as fade_step_colors), otherwise wrong colors come out.
(this is the same for some kernal routines such as cx16.FB_set_palette)

Read the :source:`palette source code <compiler/res/prog8lib/cx16/palette.p8>`
to see what's in there.


petsnd  (PET only)
^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; petsnd

Make sound on the Pet, without locking up the program in a busy loop: it uses the VIA timer as an oscillator.

``sub on()``
    enable sound

``sub off()``
    disable sound

``sub octaves(ubyte octs)``
    set octave(s), choice from range 1 to 3.   (1=octaves 4,5,6,  2=octaves 5,6,7, 3=octaves 6,7,8)

``sub note(ubyte note)``
    play the given note. Use ``REST`` (value 0) for a silence rest.
    Note constants are available in the module as well, such as A_4, A_5, F_SHARP_5 etc etc

For non-blocking sequenced playback (driven by an IRQ handler):

``sub song(^^ubyte notes, ^^ubyte durations, ubyte length)``
    Prepare a note/duration array pair for non-blocking sequenced playback.
    The ``durations`` array holds the total ticks per note slot (note-on + gap).
    Call this to set up the sequencer, then call ``update()`` periodically
    (e.g. from a vsync IRQ handler) to advance through the notes.

``sub set_gap(ubyte ticks)``
    Set the number of silence ticks between notes (default 1).
    ``0`` means no silence gap at all — notes flow into each other without a break.
    The note-on time is automatically adjusted: ``note = duration - gap``,
    minimum 1 tick. This means changing the gap does **not** affect the
    overall tempo. Call this before ``song()``.

``sub update() -> bool``
    Advance the sequencer by one tick. Always returns ``true`` to facilitate
    chaining to the system IRQ handler.
    The sequencer calls ``note()`` and ``off()`` internally as needed.
    See ``examples/pet/music.p8`` for a complete IRQ-driven example.

``sub is_playing() -> bool``
    Returns true if a song is currently being played back via the sequencer.

Blocking convenience helpers:

``sub play_note(ubyte note, ubyte ticks)``
    Play a single note for a given duration in jiffy ticks (blocking).
    Requires ``on()`` to have been called before.

``sub play_song(^^ubyte notes, ^^ubyte durations, ubyte length)``
    Play a sequence of notes with given durations (blocking).
    Uses ``song()`` + ``update()`` internally with vsync timing.
    Requires ``on()`` to have been called before.

petgfx  (PET, C64, C128, CX16)
^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; petgfx

To draw "graphics" at double the resolution of default text mode while using only Petscii block characters.
On the C128 this is only supported in 40-column mode.

``sub hline(ubyte x, ubyte y, ubyte length)``
    Plots a horizontal line starting at x,y and with given length

``sub vline(ubyte x, ubyte y, ubyte length)``
    Plots a vertical line starting at x,y and with given length

``sub plot(ubyte x, ubyte y)``
    Plots a "petscii subpixel" using petscii block characters at position x,y in the text screen
    where x and y can be double the size of the text screen (so 80 and 50, instead of 40 and 25).



prog8_lib
^^^^^^^^^
.. index:: pair: Libraries; prog8_lib

Low-level language support. You should not normally have to bother with this directly.
The compiler needs it for various built-in system routines.


psg  (cx16 only)
^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; psg

Available for the Cx16 target.
Contains an abstraction for the Vera's PSG (programmable sound generator) to play simple waveforms.
It includes an interrupt handler routine for handling automatic ASR volume envelopes as well.

Envelope timing (one tick = one call to ``update()``):

- Attack and Release are linear volume ramps: ``duration_ticks = ceil(256 / speed)``
- Higher speed = faster ramp (shorter duration)
- speed=1 -> 256 ticks; speed=4 -> 64 ticks; speed=255 -> 1 tick
- Even speed=255 applies on the *next* call to ``update()`` — there is always at least ~1 frame of delay if you depend on the normal update cycle.
- For truly immediate changes (0ms), set the voice struct fields and call ``update()`` directly.
- Sustain holds for ``speed`` ticks then transitions to Release
- speed=0 stalls at that phase (useful for infinite sustain)
- Actual real-time duration depends on how often ``update()`` is called.
  If called every vsync at 60Hz, each tick is ~16.7ms.

Available routines:

``init ()``
    Initialize the module, set all voices to default off state.

``off ()``
    Turn off all voices immediately, then call ``update`` automatically.

``voice (voice_num, channels, volume, waveform, pulsewidth)``
    Set all parameters for a voice (frequency unchanged). Disables any active envelope.

``frequency (voice_num, freq)``
    Set frequency word for the voice. This is the raw VERA PSG register value (no scaling, written directly to the hardware): ``freq = HERZ(Hz) / 0.3725290298461914``.

``volume (voice_num, vol)``
    Set volume directly (0-63). Disables any active envelope. Also sets the max volume for subsequent envelope use.

``envelope (voice_num, attack, sustain, release)``
    Start ASR envelope on the voice (volume starts from 0). ``attack`` and ``release`` are speeds 0-255, ``sustain`` is duration in ticks.
    Speed 255 means "instant".

``getvoice (voice_num) -> ^Voice``
    Return pointer to a voice's parameter struct (for direct field access).

``update () -> bool``
    Advance all active envelopes by one tick, then write all 16 voices to the VERA PSG registers. This call is IRQ-safe!

Waveform constants: ``PULSE``, ``SAWTOOTH``, ``TRIANGLE``, ``NOISE``
Channel constants: ``LEFT``, ``RIGHT``, ``BOTH``, ``DISABLED``

See the :source:`examples/cx16/bdmusic.p8` program for ideas how to use it.

Read the :source:`psg source code <compiler/res/prog8lib/cx16/psg.p8>` to see everything that's in there.


vera (C64 + Vera64X)
^^^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; vera

The C64 ``vera`` block provides register definitions and helpers for the Vera64X board. Its VERA registers have the same function as on the CX16, but are accessed through the C64 board's I/O window. The C64 ``verafx`` block is defined in the same source module.

``waitvsync ()``
    Wait for the next VERA vertical blank. Unlike ``sys.waitvsync()``, this synchronizes to VERA rather than the C64's VIC-II.

Read the :source:`C64 vera source code <compiler/res/prog8lib/c64/vera.p8>` and the :source:`Vera64X Bobs example <examples/c64/vera64-bobs.p8>` and :source:`Kefrenbars example <examples/c64/vera64-kefrenbars.p8>` to see it in use.


vera_psg (C64 + Vera64X)
^^^^^^^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; vera_psg

Available for the C64 target when using the Vera64X board. This module has the same API as ``psg`` above, including its voice parameters, ASR envelopes, and ``update()`` routine. It accesses the PSG through the C64 ``vera`` module.

Install ``vera_psg.update`` as the C64 IRQ handler with ``sys.set_irq(&vera_psg.update)`` to advance envelopes and apply voice changes regularly. The handler chains to the KERNAL IRQ, keeping the jiffy clock available for ``sys.wait``.

See the :source:`Vera64X PSG example <examples/c64/vera64-bdmusic.p8>` and the :source:`C64 vera_psg source code <compiler/res/prog8lib/c64/vera_psg.p8>`.


vera_gfx (C64 + Vera64X)
^^^^^^^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; vera_gfx

Available for the C64 target when using the Vera64X board. Optimized drawing routines for a single screen mode: 320x240, 256 colors (8bpp), with the bitmap starting at VRAM address $00000. It is the C64 counterpart of the cx16 ``gfx_lores`` module, and accesses VERA through the ``vera`` module.

``init ()``
    Enable the 320x240 8bpp bitmap on layer 1 and clear the screen. Vera64X always provides Vera FX, so ``clear_screen`` uses the accelerated cache writes.

The module provides ``plot``, ``pget``, ``line``, ``horizontal_line``, ``vertical_line``, ``rect``, ``fillrect``, ``circle``, ``disc``, ``fill`` and ``text``, most with a ``safe_*`` variant that does bounds checking. For sequential pixel writes there are ``position``, ``next_pixel``, ``next_pixels`` and ``set_8_pixels_from_bits``. ``drawmode_eor(bool)`` switches to non-destructive XOR drawing, and ``copy_petscii_charset()`` copies the C64 character ROM into VRAM so that ``text`` works.

Read the :source:`C64 vera_gfx source code <compiler/res/prog8lib/c64/vera_gfx.p8>` and the :source:`Vera64X demo <examples/c64/vera64-demo.p8>` and :source:`Kefrenbars example <examples/c64/vera64-kefrenbars.p8>` to see it in use.


vera_palette (C64 + Vera64X)
^^^^^^^^^^^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; vera_palette

Available for the C64 target when using the Vera64X board. Routines to read and write the VERA display palette. It is the C64 counterpart of the cx16 ``palette`` module and accesses VERA through the ``vera`` module.

``set_color(ubyte index, uword color)`` and ``get_color(ubyte index) -> uword``
    Read or write a single palette entry.

``set_rgb`` and its ``set_rgb8``, ``set_rgb_be``, ``set_rgb_nosplit`` and ``set_rgb_be_nosplit`` variants write a range of entries from a color table. The ``fade_step``, ``fade_step_multi`` and ``fade_step_colors`` routines fade entries towards a target color. Presets include ``set_default16()``, ``set_c64ntsc()``, ``set_c64pepto()``, ``set_grayscale()``, ``set_all_black()`` and ``set_all_white()``.

Note: routines in this module clobber the ``cx16.r0``, ``cx16.r1`` and ``cx16.r2`` virtual registers.

Read the :source:`C64 vera_palette source code <compiler/res/prog8lib/c64/vera_palette.p8>` and the :source:`Vera64X demo <examples/c64/vera64-demo.p8>` and :source:`Bobs example <examples/c64/vera64-bobs.p8>` to see it in use.


vera_sprites (C64 + Vera64X)
^^^^^^^^^^^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; vera_sprites

Available for the C64 target when using the Vera64X board. Simple routines to control VERA sprites. It has the same API as the cx16 ``sprites`` module, but accesses the sprite registers through the ``vera`` module.

They're not written for high performance, but for simplicity, so they control one sprite at a time. The exceptions are ``pos_batch`` and ``pos_batch_nosplit``, which update the positions of several sprites in one call.

``init(spritenum, databank, dataaddr, width_flag, height_flag, colors_flag, palette_offset)``
    Configure a sprite. Use the ``SIZE_8``, ``SIZE_16``, ``SIZE_32``, ``SIZE_64`` and ``COLORS_16``, ``COLORS_256`` constants for the dimension and color depth flags.

Other routines: ``data``, ``pos``, ``setx``, ``sety``, ``movex``, ``movey``, ``move``, ``getx``, ``gety``, ``getxy``, ``get_data_ptr``, ``hide``, ``show``, ``flipx``, ``flipy``, ``zdepth``, ``set_palette_offset`` and ``reset``. Sprites are always in front of all layers; collision masks are not supported.

Read the :source:`C64 vera_sprites source code <compiler/res/prog8lib/c64/vera_sprites.p8>` and the :source:`Vera64X demo <examples/c64/vera64-demo.p8>` to see it in use.


vera_text (C64 + Vera64X)
^^^^^^^^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; vera_text

Available for the C64 target when using the Vera64X board. Configures VERA layer 1 as an 80x60 text layer with an 8x8 tile set loaded from the C64 character ROM, using the same 128x64 text matrix layout as the CX16 text mode. The caller must call ``vera.reset()`` first; ``init()`` does not reset VERA.

``init ()``
    Set up the text layer, copy the C64 character ROM into VRAM, restore the default first 16 palette colors, clear the text matrix and home the cursor.

``clear_screen()``, ``home()`` and ``plot(col,row)``
    Clear the 128x60 text matrix, home the software cursor, or move the software cursor.

``chrout(ubyte)`` and ``print(str)``
    Output PETSCII at the software cursor, with wrapping at 80 columns and scrolling at the bottom. The control codes for return (13), home (19) and clear screen (147) are handled; other control codes are ignored. Use ``color(fg)`` and ``color2(fg,bg)`` to set the attribute used for output.

``setchr(col,row,character)``, ``setclr(col,row,colors)``, ``setcc(col,row,character,charcolor)`` and ``setcc2(col,row,character,colors)``
    Write directly to a screen cell. Characters are screencodes. ``setcc`` sets only the foreground color and preserves the background; ``setcc2`` and ``setclr`` take the full packed attribute byte (high nybble background, low nybble foreground), as on the CX16.

See the :source:`C64 vera_text source code <compiler/res/prog8lib/c64/vera_text.p8>` and the :source:`Vera64X Balloonflight example <examples/c64/vera64-balloonflight.p8>`.


serial  (cx16 only)
^^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; serial

Routines for the  serial/wifi card of the Commander X16.
Supports up to 2 UART chips. The wifi functionality is handled via the
ZiModem (ESP32) command set.

Generic UART routines:

``sub detect_uarts() -> uword, uword``
    Scans the I/O address range for UART chips and returns the addresses
    of up to two discovered UARTs (or 0 if none found).

``sub get_baud_string(uword baud) -> str``
    Returns a readable string representation of the given baud rate (use values from the BAUD enum).

``sub initialize_uart(uword uart_addr, uword baud_divisor)``
    Initializes the given UART with auto flow control and FIFOs enabled.
    'baud_divisor' is the divisor calculated based on the desired baud rate (use values from the BAUD enum).

``sub write(uword uart_addr, str data)``
    Writes the string data to the UART (terminated by 0 byte)

``sub read_until(uword uart_addr, str match, ^^ubyte buffer, uword max_size) -> uword``
    Reads bytes from the UART into buffer until the match string is
    found (the match string itself is also included in the buffer)
    or max_size bytes have been read. Returns the number of bytes read.

``sub discard_until(uword uart_addr, str match)``
    Reads and discards bytes from the UART until the match string is
    found (the match string itself is also discarded).

ZiModem wifi routines:

``sub zi_initialize(uword uart_addr, uword baud_divisor)``
    Initializes the ZiModem on the given UART address with the specified baud divisor.

``sub zi_reset()``
    Resets the ZiModem connection (``atz``).

``sub zi_write_cmd(str command)``
    Writes the given command to the ZiModem followed by CR/LF.

``sub zi_start_get_file(str filename) -> long``
    Starts a file download from the given URL and returns the file
    size. Use ``zi_get_file_chunk()`` repeatedly to download the data.
    Note: binary mode transfer can be unreliable; prefer hex mode.

``sub zi_start_get_file_hexmode(str filename) -> bool``
    Starts a file download in hex mode from the given URL.
    Returns true if the file was found, false otherwise.
    Use ``zi_get_file_chunk_hexmode()`` repeatedly to download chunks.
    Hex mode is more reliable than binary mode for file transfers.

``sub zi_get_file_chunk(^^ubyte buffer, uword buffer_size, long remaining_file_size) -> uword``
    Reads the next chunk of data (up to buffer_size bytes) from an
    active file download started with ``zi_start_get_file()``.
    Returns the number of bytes read, or 0 when done.

``sub zi_get_file_chunk_hexmode(^^ubyte buffer, uword buffer_size) -> uword``
    Reads the next chunk of hex-encoded data (up to buffer_size bytes)
    from an active file download started with ``zi_start_get_file_hexmode()``.
    Buffer must be at least 40 bytes. Returns the number of bytes decoded, or 0 when done.

``sub zi_end_get_file()``
    Consumes the trailing ``OK`` response after downloading a file
    with ``zi_start_get_file()`` / ``zi_get_file_chunk()``.

``sub zi_get_ip_address() -> str``
    Returns the IP address of the ZiModem wifi connection.

Read the :source:`serial source code <compiler/res/prog8lib/cx16/serial.p8>` to see what's in there.


sorting
^^^^^^^
.. index:: pair: Libraries; sorting

On 6502 targets, the module has gnome sort and shell sort variants for byte, word, and pointer arrays.
String-pointer arrays can be sorted with the pointer sorting routine and a string comparison callback.
**NOTE:** On 6502 targets, word and pointer arrays must be @nosplit; words and pointers need to be consecutive in memory.
**NOTE:** sorting is done in ascending order.
On the m68k targets (amiga500, amiga1200, qemu68k) the ``sorting`` module provides word (``uw``) and long (``ul``) variants
(gnome sort and shell sort, including the ``by_uw``/``by_ul`` key-value forms); there are no byte variants there.
Read the :source:`sorting source code <compiler/res/prog8lib/sorting.p8>` (6502 targets)
or the :source:`m68k sorting source code <compiler/res/prog8lib/shared_m68k_sorting.p8>` (m68k targets)
to see what's in there.   Also check out the :source:`sortingbench <examples/cx16/sortingbench.p8>` example.


sprites  (cx16 only)
^^^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; sprites

Available for the Cx16 target. Simple routines to manipulate sprites.
They're not written for high performance, but for simplicity.
That's why they control one sprite at a time. The exception is the ``pos_batch`` routine,
which is quite efficient to update sprite positions of multiple sprites in one go.
See the :source:`examples/cx16/sprites/dragon.p8` and :source:`dragons.p8 <examples/cx16/sprites/dragons.p8>` programs for ideas how to use it.

Read the :source:`sprites source code <compiler/res/prog8lib/cx16/sprites.p8>`
to see what's in there.


strings
^^^^^^^
.. index:: pair: Libraries; strings

Provides string manipulation routines.

conversion and classification
~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
.. index:: pair: Libraries; conversion and classification

``isdigit (char)``
    Returns boolean if the character is a numerical digit 0-9

``isxdigit (char)``
    Returns boolean if the character is a hexadecimal digit 0-9, a-f, or A-F.

``islower (char)``, ``isupper (char)``, ``isletter (char)``
    Returns true if the character is a shifted-PETSCII lowercase letter, uppercase letter, or any letter, respectively.

``isspace (char)``
    Returns true if the PETSCII character is a whitespace (tab, space, return, and shifted versions)

``isprint (char)``
    Returns true if the PETSCII character is a "printable" character (space or any visible symbol)

``lower (string)``
    Lowercases the PETSCII-string in place.

``lower_iso (string)``
    Lowercases the ISO-string in place.

``upper (string)``
    Uppercases the PETSCII-string in place.

``upper_iso (string)``
    Uppercases the ISO-string in place.

``lowerchar (char)``
    Returns lowercased PETSCII character.

``lowerchar_iso (char)``
    Returns lowercased ISO character.

``upperchar (char)``
    Returns uppercased PETSCII character.

``upperchar_iso (char)``
    Returns uppercased ISO character.


miscellaneous
~~~~~~~~~~~~~
.. index:: pair: Libraries; miscellaneous

``compare (string1, string2) -> byte result``
    Returns -1, 0 or 1 depending on whether string1 sorts before, equal or after string2 (case-sensitively)
    Note that you can also directly compare strings and string values with each other
    using ``==``, ``<`` etcetera (it will use strings.compare for you under water automatically).
    This even works when dealing with uword (pointer) variables when comparing them to a string type.

``compare_nocase (string1, string2) -> byte result``
    Returns -1, 0 or 1 depending on whether string1 sorts before, equal or after string2 (case-insensitively, for petscii strings).

``compare_nocase_iso (string1, string2) -> byte result``
    Returns -1, 0 or 1 depending on whether string1 sorts before, equal or after string2 (case-insensitively, for iso strings).

``length (str) -> ubyte length``
    Number of bytes in the string. This value is determined during runtime and counts upto
    the first terminating 0 byte in the string, regardless of the size of the string during compilation time.
    Don't confuse this with ``len`` and ``sizeof``!

``hash (string) -> ubyte``
    Returns a simple 8 bit hash value for the given string.
    The formula is: hash(-1)=179; clear carry; hash(i) = ROL hash(i-1) XOR string[i]
    (where ROL is the cpu ROL instruction)
    On the English word list in /usr/share/dict/words it seems to have a pretty even distribution.


manipulation
~~~~~~~~~~~~
.. index:: pair: Libraries; manipulation

``append (string, suffix) -> ubyte length``
    Appends the suffix string to the other string. Make sure the memory buffer is large enough to contain the combined strings.
    Returns the length of the combined string.

``copy (from, to) -> ubyte length``
    Copy a string to another, overwriting that one. Make sure it was large enough to contain the new string.
    Returns the length of the string that was copied.

``left (source, length, target)``
    Copies the left side of the source string of the given length to target string.
    It is assumed the target string buffer is large enough to contain the result (which includes a terminating 0 byte).
    Length must be smaller or equal to the length of the source string.
    Writes in-place; doesn't return a value (so can't be used in an expression).

``lstrip (string)``
    Gets rid of whitespace and other non-visible characters at the start of the string. (destructive)

``lstripped (string) -> str``
    Returns pointer to first non-whitespace and non-visible character at the start of the string (non-destructive lstrip)

``ltrim (string)``
    Gets rid of whitespace characters at the start of the string. (destructive)

``ltrimmed (string) -> str``
    Returns pointer to first non-whitespace character at the start of the string (non-destructive ltrim)

``nappend (string, suffix, maxlength) -> ubyte length``
    Appends the suffix string to the other string, up to the given maximum length of the combined string
    (excluding the terminating 0 byte).
    It is assumed the target string buffer is large enough to contain the result (which includes a terminating 0 byte),
    so it must be at least ``maxlength+1`` bytes long.
    If ``maxlength`` is smaller than the current length of ``string``, nothing is appended and the current length is returned.
    Returns the length of the combined string.

``ncopy (from, to, maxlength) -> ubyte length``
    Copy a string to another, overwriting that one, limited to at most ``maxlength`` characters
    (excluding the terminating 0 byte). The result is always 0-terminated, so it is assumed the target
    string buffer is large enough to contain the result, and must be at least ``maxlength+1`` bytes long.
    Returns the length of the string that was copied (the source length, or ``maxlength`` if the source is longer).

``next_token(str source, str delimiters) -> str``
    Tokenize the source string according to the list of delimiter characters. Like C's ``strtok`` function.
    You pass in the string to tokenize and the delimiters (make sure the delimiters end with a trailing 0 as well).
    The routine returns a pointer to the next token (or first token, if you pass in a new string).
    To get the next tokens, keep calling the routine but pass 0 for the source string (which tells it to continue
    processing the previous string).  It returns 0 when there are no more tokens.

``right (source, length, target)``
    Copies the right side of the source string of the given length to target string.
    It is assumed the target string buffer is large enough to contain the result (which includes a terminating 0 byte).
    Length must be smaller or equal to the length of the source string.
    Writes in-place; doesn't return a value (so can't be used in an expression).

``rstrip (string)``
    Gets rid of whitespace and other non-visible characters at the end of the string. (destructive)

``rtrim (string)``
    Gets rid of whitespace characters at the end of the string. (destructive)

``slice (source, start, length, target)``
    Copies a segment from the source string, starting at the given index, and of the given length, to the target string.
    It is assumed the target string buffer is large enough to contain the result (which includes a terminating 0 byte).
    Start and length must be within bounds of the source string.
    Writes in-place; doesn't return a value (so can't be used in an expression).

``split (string, parts, max_parts) -> ubyte``
    Splits string into parts separated by white space (destructive).
    Pointers to each part are stored in the given parts array (sequential uwords, for instance in a @nosplit uword array), up to the given maximum number of parts.
    Returns the number of parts stored.
    Leading and trailing whitespace has been stripped from each part.

``strip (string)``
    Gets rid of whitespace and other non-visible characters at the edges of the string. (destructive)

``trim (string)``
    Gets rid of whitespace characters at the edges of the string. (destructive)


searching
~~~~~~~~~
.. index:: pair: Libraries; searching

``contains (string, char) -> bool``
    Just returns true if the character is in the given string, or false if it's not.
    For string literals, you can use a containment check expression instead: ``char in "hello world"``.

``endswith (string, suffix) -> bool``
    Returns true if string ends with suffix, otherwise false

``find (string, char) -> ubyte index, bool found``
    Locates the first index of the given character in the string and returns whether it was found.
    If the character is not found, index 255 (and false) is returned. On 6502 targets the
    boolean is also available in the Carry flag.
    You can consider this a safer way of checking if a character occurs
    in a string than using an `in` containment check - because this find routine
    properly stops at the first 0-byte string terminator it encounters in case the string was modified.

``find_eol (string) -> ubyte index, bool found``
    Locates the first End Of Line character in the string and returns whether it was found.
    If no line ending is found, index 255 (and false) is returned. On 6502 targets the
    boolean is also available in the Carry flag.
    This is a convenience function that treats both CR (13) and LF (10) as a possible line ending.

``findstr (haystack, needle) -> ubyte index``
    Searches for the ``needle`` string in the ``haystack`` string.
    If found, returns the index in haystack where the needle first occurs. If the needle doesn't
    occur, returns 255 (an invalid index). An empty needle is considered to be found at index 0.
    On 6502 and virtual targets, the Carry flag also reports whether it was found; on m68k,
    the routine returns both the index and a boolean.

``pattern_match (string, pattern) -> bool`` (not on Virtual target)
    Returns true if the string matches the pattern, false if not.
    The matching is CASE-SENSITIVE. If you want to match case-insensitively, use pattern_match_nocase().
    '?' in the pattern matches any one character. '*' in the pattern matches any substring.
    An empty pattern matches nothing. If you need everything to match, use a single '*'.
    Note: this routine does not work when it is located in ROM.

``pattern_match_nocase (string, lowercase_pattern, iso_encoding) -> bool`` (not on Virtual target)
    Returns true if the string matches the pattern, false if not.
    The matching is CASE-INSENSITIVE (based on ISO encoding if iso_encoding is true, otherwise based on PETSCII encoding).
    If you want to match a bit faster but case-sensitively, use pattern_match().
    '?' in the pattern matches any one character. '*' in the pattern matches any substring.
    An empty pattern matches nothing. If you need everything to match, use a single '*'.
    Note: this routine does not work when it is located in ROM.

``rfind (string, char) -> ubyte index, bool found``
    Like ``find``, but now looking from the *right* of the string instead.

``startswith (string, prefix) -> bool``
    Returns true if string starts with prefix, otherwise false


sysargs  (cx16, c64)
^^^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; sysargs

Reads the parameters of a BASIC ``SYS`` statement, for a program started from BASIC with the
default ``%launcher basic``. For example, typing ``SYS 2071,123,"HELLO",1+2`` (the address is
the one ``LIST`` shows for your program) passes four arguments: the number 123, the string
``HELLO``, and the number 3, since BASIC evaluates ``1+2`` itself.

Call ``parse()`` first thing in ``start()``. It reads the arguments from the BASIC text, which is
only valid during the ``SYS`` call::

    %zeropage basicsafe
    %launcher basic
    %import textio
    %import sysargs

    main {
        sub start() {
            ubyte count = sysargs.parse()
            txt.print_ub(count)
            txt.nl()
            if sysargs.is_string(0) {
                txt.print("string argument")
            } else {
                txt.print_uw(sysargs.number(0))
            }
        }
    }

The routines are:

- ``parse() -> ubyte``: reads the arguments and returns how many there are.
- ``is_string(index) -> bool``: true when argument ``index`` is a quoted string.
- ``number(index) -> uword``: the value of argument ``index`` (0 to 65535), for numeric arguments.
- ``string(index) -> uword``: the address of argument ``index`` as a zero-terminated string, for
  string arguments. The bytes are the characters as typed (PETSCII codes on the Commodore machines).

Indexes run from 0 to ``count - 1``. At most 8 arguments are kept, and all strings together share a
128 byte buffer; a string is cut short when the buffer is full.

The library switches the BASIC ROM in while it parses, and restores the previous setting afterwards.
Interrupts are off during that part on the Commander X16.

Requirement: use ``%zeropage basicsafe`` on both targets. It keeps the compiler out of the BASIC
text pointer (``$ee`` on the Commander X16, ``$7a`` on the C64) and out of BASIC's CHRGET code.

This library is not available for the PET, C128 or other targets. Its ROM addresses
(``CHKCOM``, ``FRMNUM``, ``GETADR``, the text pointer) are specific to the C64 and Commander X16 BASIC
ROMs.


syslib
^^^^^^
.. index:: pair: Libraries; syslib

The "system library" for your target machine. It contains many system-specific definitions such
as ROM/Kernal subroutine definitions, memory location constants, and utility subroutines.


Many of these definitions overlap for the C64 and Commander X16 targets so it is still possible
to write programs that work on both targets without modifications.

This module is always imported automatically and can provide definitions in the ``sys``, ``cbm``, ``c64``, ``cx16``, ``c128`` blocks
depending on the chosen compilation target. Read the :source:`sys lib source code <compiler/res/prog8lib>` for the correct compilation target to see exactly what is there.


sys (part of syslib)
^^^^^^^^^^^^^^^^^^^^
.. index:: pair: Libraries; sys

This module is part of syslib and is always imported automatically; you never need to ``%import``
it to use its routines, which are available on all targets.

miscellaneous
~~~~~~~~~~~~~
.. index:: pair: Libraries; miscellaneous

``cpu_is_65816()``
    Returns true if the CPU in the computer is a 65816, false otherwise (6502 cpu).
    Note that Prog8 itself has no support yet for this CPU other than detecting its presence.

``cpuAtLeast68020()``   (m68k targets)
    Returns true if the machine's 680x0 CPU is a 68020 or newer (68020/68030/68040/68060),
    false if it is a plain 68000.

``disable_caseswitch()`` and ``enable_caseswitch()``
    Disable or enable the ability to switch character set case using a keyboard combination.

``exec_version ()``   (m68k targets)
    Returns the version number of ``exec.library`` as a uword, which on the Amiga targets is the
    Kickstart/ROM version (for example 34 = Kickstart 1.3, 39 = Kickstart 3.0, 40 = Kickstart 3.1).

``exit (returncode)``
    Immediately stops the program and exits it, with the returncode in the A register.
    Any active ``defer`` handlers are unwound first on all compiler targets.
    On the m68k targets (amiga500, amiga1200, qemu68k) the statuscode is a word passed in the D0 register.
    Note: custom interrupt handlers remain active unless manually cleared first!

``die (code, message)``
    On m68k targets, displays an Intuition alert containing the code (uword) and message string, then
    terminates the program. On 6502 targets, breaks into the debugger or monitor with the code in A and the message pointer in X/Y.

``exit2 (resultA, resultX, resultY)``
    Immediately stops the program and exits it, with the result values in the A, X and Y registers.
    Note: custom interrupt handlers remain active unless manually cleared first!

``exit3 (resultA, resultX, resultY, carry)``
    Immediately stops the program and exits it, with the result values in the A, X and Y registers, and the carry flag in the status register.
    Note: custom interrupt handlers remain active unless manually cleared first!

``memcopy (from, to, numbytes)``
    Efficiently copy a number of bytes from a memory location to another.
    *Warning:* can only copy *non-overlapping* memory areas correctly!
    Because this function imposes some overhead to handle the parameters,
    it is only faster if the number of bytes is larger than a certain threshold.
    Compare the generated code to see if it was beneficial or not.
    The most efficient will often be to write a specialized copy routine in assembly yourself!

``memset (address, numbytes, bytevalue)``
    Efficiently set a part of memory to the given (u)byte value.
    But the most efficient will always be to write a specialized fill routine in assembly yourself!
    Note that for clearing the screen, very fast specialized subroutines are
    available in the ``textio`` and ``graphics`` library modules.

``memsetw (address, numwords, wordvalue)``
    Efficiently set a part of memory to the given (u)word value.
    But the most efficient will always be to write a specialized fill routine in assembly yourself!
    Note: on m68k targets (amiga500, amiga1200, qemu68k), the address must be word-aligned (even).

``memsetl (address, numlongs, longvalue)``  (available on 32 bits targets only)
    Efficiently set a part of memory to the given (u)long value.
    But the most efficient will always be to write a specialized fill routine in assembly yourself!
    Note: on m68k targets (amiga500, amiga1200, qemu68k), the address must be longword-aligned (divisible by 4).

``memcmp (address1, address2, size)``
    Compares two blocks of memory of up to 65535 bytes in size.
    Returns -1 (255), 0 or 1, meaning: block 1 sorts before, equal or after block 2.

``progend ()``
    Returns the last address of the program in memory + 1. This means: the memory address directly after all the program code and variables,
    including the uninitialized ones ("BSS" variables) and the uninitialized memory blocks reserved by the `memory()` function.
    Can be used to load dynamic data after the program, instead of hardcoding something.
    On the assembly level: it returns the address of the symbol "``prog8_program_end``".

``progstart ()``
    Returns the first address of the program in memory. This usually is $0801 on the C64 and the X16, for example.
    On the assembly level: it returns the address of the symbol "``prog8_program_start``".

``reset_system ()``
    Soft-reset the system back to initial power-on BASIC prompt.
    (called automatically by Prog8 when the main subroutine returns and the program is not using basicsafe zeropage option)

``save_prog8_internals()`` and ``restore_prog8_internals()``
    Normally not used in user code, the compiler utilizes these for the internal interrupt logic.
    It stores and restores the values of the internal prog8 variables.
    This allows other code to run that might clobber these values temporarily.

``target``
    A constant ubyte value designating the target machine that the program is compiled for.
    Notice that this is a compile-time constant value and is not determined on the
    system when the program is running.
    The following return values are currently defined:

    - 7 = Neo6502
    - 8 = Atari 8 bits
    - 16 = Commander X16
    - 25 = Foenix F256 family
    - 32 = Commodore PET
    - 50 = Amiga 500
    - 64 = Commodore 64
    - 68 = Qemu m68k
    - 120 = Amiga 1200
    - 128 = Commodore 128
    - 255 = Virtual machine

``wait (uword jiffies)``
    wait approximately the given number of jiffies (1/60th seconds)
    Note: the regular system irq handler has run for this to work as it depends on the system jiffy clock.
    If this is is not possible (for instance because your program is running its own irq handler logic *and* no longer calls
    the kernal's handler routine), you'll have to write your own wait routine instead.

``waitirq ()``   (cx16 only)
    efficiently wait until the next interrupt has occurred (any source). It uses the 65C02 'wai' instruction for this.

``waitvsync ()``
    busy wait till the next vsync has occurred (approximately), without depending on custom irq handling.
    can be used to avoid screen flicker/tearing when updating screen contents.
    note: a more accurate way to wait for vsync is to set up a vsync irq handler instead.
    note for cx16: the regular system irq handler has to run for this to work (this is not required on C64 and C128)

``waitrastborder ()`` (c64/c128 targets only)
    busy wait till the raster position has reached the bottom screen border (approximately)
    can be used to avoid screen flicker/tearing when updating screen contents.
    note: a more accurate way to do this is by using a raster irq handler instead.


endian handling
~~~~~~~~~~~~~~~
.. index:: pair: Libraries; endian handling

These helpers read or convert values with an explicitly chosen byte order,
independent of the target's native order (6502-based targets and the virtual
machine are little-endian, the m68k targets are big-endian). Useful for file
formats and network data.

``bswap16 (value) -> uword``
    Swaps the two bytes of a 16-bit value.

``bswap32 (value) -> long``
    Reverses all four bytes of a 32-bit value.

``read_le_uword (address) -> uword`` and ``read_be_uword (address) -> uword``
    Read a 16-bit value from memory in little-endian or big-endian byte order.
    These use byte accesses only, so unlike ``peekw`` they also work on odd addresses.

``read_le_long (address) -> long`` and ``read_be_long (address) -> long``
    Read a 32-bit value from memory in little-endian or big-endian byte order.
    These use byte accesses only, so unlike ``peekl`` they also work on odd addresses.

``bswap16_array (address, count)``
    Swaps the bytes of ``count`` 16-bit words in place.
    Note: on m68k targets the address must be word-aligned (even).

``bswap32_array (address, count)``
    Reverses the bytes of ``count`` 32-bit longs in place.
    Note: on m68k targets the address must be word-aligned (even).

To write a value in a specific byte order, combine ``bswap16``/``bswap32``
with the regular ``pokew``/``pokel`` builtins.


processor status flags
~~~~~~~~~~~~~~~~~~~~~~
.. index:: pair: Libraries; processor status flags

``clear_carry ()``
    Clears the CPU status register Carry flag.
    On M68k targets, this also clears the X (extend) flag, because on such CPUs
    the rotate instructions (``rol``, ``ror``) use the X bit as the rotate-carry
    rather than the C bit.  On 6502-based targets this distinction does not exist
    (there is only a single carry flag).

``clear_irqd ()``
    Clears the CPU status register Interrupt Disable flag.

``irqsafe_set_irqd ()``
    Sets the CPU status register Interrupt Disable flag, in a way that is safe to be used inside a IRQ handler.
    Pair with ``irqsafe_clear_irqd()``.

``irqsafe_clear_irqd ()``
    Clears the CPU status register Interrupt Disable flag, in a way that is safe to be used inside a IRQ handler.
    Pair with ``irqsafe_set_irqd()``.   Inside an IRQ handler this makes sure it doesn't inadvertently
    clear the irqd status bit, and it can still be used inside normal code as well (where it *does* clear
    the irqd status bit if it was cleared before entering).

``read_flags () -> ubyte``
    Returns the current value of the CPU status register.

``set_carry ()``
    Sets the CPU status register Carry flag.
    On M68k targets, this also sets the X (extend) flag, because on such CPUs
    the rotate instructions (``rol``, ``ror``) use the X bit as the rotate-carry
    rather than the C bit.  On 6502-based targets this distinction does not exist
    (there is only a single carry flag).

``set_irqd ()``
    Sets the CPU status register Interrupt Disable flag.

processor stack
~~~~~~~~~~~~~~~
.. index:: pair: Libraries; processor stack

Pushing and popping values on the CPU hardware stack can be done via the stack related :ref:`builtinfunctions` (pop, push etc).
There is a very specialized function in the sys module here as well:

``push_returnaddress (address)``
    pushes a 16 bit memory address on the CPU hardware stack in the same byte order as a JSR instruction would,
    which means the next RTS instruction will jump to that address instead.
    You cannot use pushw() for this because the bytes pushed by JSR are different

``stack_size ()``   (m68k targets: amiga500, amiga1200, qemu68k)
    Returns the amount of CPU stack space still available, in bytes.
    Useful to check how much headroom remains before deep recursion or a large local frame could overflow the stack.



textio (txt.*)
^^^^^^^^^^^^^^
.. index:: pair: Libraries; textio

This will probably be the most used library module. It contains a whole lot of routines
dealing with text-based input and output (to the screen). Such as

- printing strings, numbers and booleans:  ``print``, ``chrout``, ``nl``, ``print_ub`` etc.
- reading text input from the user via the keyboard:  ``input_chars``
- filling or clearing the screen and colors
- scrolling the text on the screen
- placing individual characters on the screen
- convert petscii to screencode characters

For 32-bit values, ``print_ulhex`` prints the value as 8 hexadecimal digits (with an
optional ``$`` prefix), treating the ``long`` as an unsigned 32-bit quantity. ``print_l``
prints the same value as signed decimal. There is no unsigned decimal printer.

All routines work with Screencode character encoding, except ``print``, ``chrout`` and ``input_chars``, these work with PETSCII encoding instead.

There are *a lot of routines* in this module, many more than mentioned above.
Read the :source:`textio source code <compiler/res/prog8lib/cx16/textio.p8>`
to see what's in there. (Note: slight variations for different compiler targets)


verafx
^^^^^^
.. index:: pair: Libraries; verafx

Available for the CX16 target and for C64 programs using the VERA64X board.
These routines use VERA FX to accelerate certain operations.

``available`` (CX16 only)
    Returns true if Vera FX is available, false if not (that would be an older Vera chip).
    The Vera64X always provides Vera FX, so the C64 ``verafx`` block has no availability check.

``clear``
    Very quickly clear a piece of vram to a given byte value (it writes 4 bytes at a time).
    The routine is around 3 times faster as a regular unrolled loop to clear vram.

``copy``
    Very quickly copy a portion of the video memory to somewhere else in vram (4 bytes at a time)
    Sometimes this is also called "blitting".
    This routine is about 50% faster as a regular byte-by-byte copy.

``line``
    Very quickly draw a line between two points using the Vera FX line draw helper.
    It only works in the 320x240 256 color (8 bpp) bitmap screen mode (the default cx16 screen mode 128,
    as used by the ``gfx_lores`` module, with the bitmap at vram address 0).
    The hardware helper supports 8 bpp and 4 bpp (using nibble increments), but
    this Prog8 routine configures only 8 bpp. VERA firmware 48.0.1 has a line-helper
    bug in 4 bpp mode. The hardware documentation does not specify a 1 bpp mode.
    No bounds checking or clipping is performed, all coordinates must lie within the screen (0..319, 0..239).

``line_batch_begin``, ``line_batch_draw``, ``line_batch_end``
    Draw several lines while configuring and resetting the FX line helper only once per batch.
    Pair ``line_batch_begin`` with ``line_batch_end``. Do not use other VERA FX
    operations, such as ``muls``, inside a batch.
    ``line`` remains available as a single-line wrapper.

``muls``
    The VeraFX signed word 16*16 to 32 multiplier is accessible via the ``muls`` routine.
    It is about 4 to 5 times faster than the default 6502 cpu routine for word multiplication.
    But it depends on some Vera manipulation and 4 bytes in vram just below the PSG registers for storage.
    Note: there is a block level %option "verafxmuls" that automatically replaces all word multiplications in that block
    by calls to verafx, but be careful with it because it may interfere with other Vera operations or IRQs.
    The full 32 bits result value is returned as a long.

``muls16``
    Like ``muls`` but only returns the lower word of the result, which is sometimes useful if you're just interested in word values.

``mult16``
    VeraFX hardware multiplication of two unsigned words.
    NOTE: it only returns the lower 16 bits of the full 32 bits result, because the upper 16 bits are not valid for unsigned word multiplications here
    (the signed word multiplier ``muls`` does return the full 32 bits result).
    It is about 4 to 5 times faster than the default 6502 cpu routine for word multiplication.
    But it depends on some Vera manipulation and 4 bytes in vram just below the PSG registers for storage.
    Note: there is a block level %option "verafxmuls" that automatically replaces all word multiplications in that block
    by calls to verafx, but be careful with it because it may interfere with other Vera operations or IRQs.

``transparency``
    Set transparent write mode for VeraFX cached writes and also for normal writes to DATA0/DATA.
    If enabled, pixels with value 0 do not modify VRAM when written (so they are "transparent")

Read the :source:`CX16 verafx source code <compiler/res/prog8lib/cx16/verafx.p8>` or the :source:`C64 Vera and verafx source code <compiler/res/prog8lib/c64/vera.p8>` to see what's in there.


.. _library-wavfile:

wavfile
^^^^^^^
.. index:: pair: Libraries; wavfile

``sub parse_header(^^ubyte wav_data) -> bool``
    Parses the header of a .wav file. Returns true if it's a valid wav file, false if is invalid.

    These header fields can be read out afterwards::

        uword sample_rate
        ubyte bits_per_sample
        uword data_offset
        ubyte wavefmt           ; WAVE_FORMAT_PCM=1, WAVE_FORMAT_DVI_ADPCM=17, etc
        ubyte nchannels
        uword block_align
        long data_size

.. note::
    For the cx16 target, the sample rate in hertz can be converted to a vera
    rate value via::

        vera_rate = (wavfile.sample_rate as long * 65536 / 25000000) as ubyte + 1
        vera_rate_hz = (vera_rate as uword * 25000000 / 65536) as uword

        ; floating-point alternative::

        const float vera_freq_factor = 25e6 / 65536.0
        vera_rate = (wavfile.sample_rate as float / vera_freq_factor) + 1.0 as ubyte
        vera_rate_hz = (vera_rate as float) * vera_freq_factor as uword

.. note::
    For the amiga targets, the sample rate converts to a Paula period;
    ``sound.set_freqvol(channel, sample_rate, volume)`` does this conversion
    automatically using the machine's PAL or NTSC chip clock. Rates above
    about 28.8 kHz (the Paula DMA ceiling) should be resampled beforehand.

.. note::
    WAV PCM and Paula use different sample encodings. ``parse_header()``
    only reports ``bits_per_sample``; it never converts sample data, so
    the bytes in memory stay exactly as they are in the file:

    - 8-bit PCM WAV is *unsigned* offset binary (silence = ``$80``).
      Paula's 8-bit DMA plays *signed* two's-complement bytes, so every
      byte needs its sign bit flipped (``xori #$80``).
    - 16-bit PCM WAV is *signed* two's-complement in *little-endian* byte
      order, while m68k code (and the 14-bit playback path, which reads
      the high and low bytes as separate 8-bit signed samples) uses
      native big-endian order. 16-bit samples therefore need a byte swap,
      not a sign flip.
    - 24-bit and 32-bit PCM, IEEE float, A-law and mu-law have no helpers.
      Convert them yourself, or don't use them.

    The m68k ``wavfile`` helpers prepare PCM data for playback:

    - ``convert_8bit_mono(buf, len)`` sign-flips ``len`` bytes in place.
    - ``convert_8bit_stereo(src, dst_left, dst_right, nframes)`` splits an
      interleaved 8-bit stereo stream into two buffers and sign-flips both.
    - ``convert_16bit_mono(buf, nwords)`` byte-swaps ``nwords`` 16-bit
      samples in place, from little-endian WAV order to native big-endian
      m68k order (and back).
    - ``convert_16bit_stereo(src, dst_left, dst_right, nframes)`` splits
      interleaved 16-bit stereo and byte-swaps in the same pass.
    - ``deinterleave_16bit_stereo_be(src, dst_left, dst_right, nframes)``
      splits 16-bit stereo data that is already in native big-endian order
      (for example ADPCM decoder output) without byte-swapping.

    All sample data handed to Paula must live in CHIP RAM, sample lengths
    are passed as words (pad an odd-length sample with one byte), and a
    stereo (interleaved) wav must be de-interleaved into left and right
    buffers played by two voices in lockstep. The sample data must also
    start with a single zero word so looping one-shots end in silence -
    see the ``sound`` module description above.
