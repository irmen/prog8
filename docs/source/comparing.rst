.. _comparingprog8:

****************************
Prog8 versus other languages
****************************

This chapter is meant for new Prog8 users coming with existing knowledge in another programming language such as C or Python.
It discusses some key design aspects of Prog8 and how it differs from what you may know from those languages.


The language
------------
.. index:: single: Features

- Prog8 is a structured imperative programming language. It looks like a mix of Python and C.
- It is meant to sit well above low level assembly code, but still allows that low level access to the system it runs on.
  Via language features, or even simply by using inline hand-written assembly code.
- Prog8 is targeting very CPU and memory constrained 8-bit systems, this reflects many design choices to work within those limitations
   (single digit Megahertz cpu clock speeds, and memory capacity counted in Kilobytes).
   In addition it also supports the 32-bit Motorola 68000 CPU (with the Amiga as the intended machine),
   where the 32-bit registers and 16 Mb address space lift most of those constraints.
- Identifiers and string literals can contain non-ASCII characters so for example ``knäckebröd`` and ``見せしめ`` are valid identifiers.
- There's usually a single statement per line. There is no statement separator.
- Semicolon ``;`` is used to start a line comment.  Multi-line comments are also possible by enclosing it all in ``/*`` and ``*/``.
- Ternary operator ``x ? value1 : value2`` is available in the form of an *if-expression*: ``if x [then] value1 else value2``
- There's a ``defer`` statement for delayed cleanup that unwinds locally on ``return`` and program-wide when the program exits or ``start()`` returns.
- Qualified names are searched from within the top level namespace (so you have to provide the full qualified name). Unqualified names are locally scoped.
- A trailing comma is allowed optionally in array literals:  [1,2,3,]  is a valid array of values 1, 2 and 3.


Building programs
-----------------
- Even though your programs can consist of many separate module files, the compiler combines them into one program. It is not generally possible to link arbitrary object files.
  An object file with a fixed load location and entry points can instead be loaded explicitly and accessed using ``extsub`` definitions.
- Assembling requires an external tool for native targets: 64tass for 6502 targets, and vasm for m68k targets (plus vlink for ``qemu68k``).
  The ``virtual`` target writes an IR file and does not need an external assembler.


Data types
----------
.. index:: single: Data Types; Overview

- There are byte, word (16 bits), long (32 bits) and float datatypes for numbers.
- Floating-point math is available on most CBM-compatible targets, M68K targets with an FPU, and the virtual target.
- **There is no automatic type enlargement:** all calculations remain within the data type of the operands. Any overflow silently wraps or truncates.
  You'll have to add explicit casts to increase the size of the value if required.
  For example when adding two byte variables having values 100 and 200, the result won't be 300, because that doesn't fit in a byte. It will be 44.
  You'll have to cast one or both of the *operands* to a word type first if you want to accommodate the actual result value of 300.
  Similarly, ``long v = w1 * w2`` doesn't automatically give you the full 32 bits multiplication result, instead it is still constrained in the word range.
  If you need the full 32 bits result you'll have to call a specialized routine such as ``math.mul32`` or ``math.mul16_last_upper()``.
- strings and arrays are allocated once, statically, and never resized.
- strings and arrays are mutable: you can change their contents, but always keep the original storage size in mind to avoid overwriting memory outside of the buffer.
- maximum string length is 255 characters + a trailing 0 byte.
- word arrays are split into 2 separate arrays by default (this is configurable): one for the LSBs and one for the MSBs of the words. This enables efficient 6502 instructions to access the words.
- On 6502 targets, regular arrays are limited to 256 bytes (512 bytes for split word arrays); the maximum number of elements depends on the element size.
  Memory-mapped arrays, including 2D fixed-address regions, can be up to 65535 bytes and accept 16-bit indices on 6502; word indexes use the fast absolute-indexed path when the index is known to fit in a byte.
  M68K arrays are limited to 32768 bytes and virtual-target arrays to 65535 bytes. You can use larger "arrays" via pointer indexing, see below at Pointers.
  One way of obtaining memory to store such an "array" is by using the ``memory()`` builtin function.
- There is support for structs and typed pointers, including direct struct instances, unions, named initializers and memory-mapped instances, see below at "Pointers and Structs".


Variables
---------
.. index:: single: Variables; Overview

- On the 6502-based and virtual targets there is no dynamic memory management in the language; all variables are statically allocated.
  (but user written libraries are possible that provide that indirectly).
- On the m68k targets (``amiga500``, ``amiga1200``, ``qemu68k``) ordinary subroutine locals and stack-passed parameters are allocated on the CPU stack; up to two integer, pointer and float parameters are passed in registers. Block-level, global, ``@shared`` and memory-slab variables remain statically allocated.
- Variables can be declared everywhere inside the code but all variable declarations in a subroutine
  are moved to the top of the subroutine. An implicitly declared for-loop variable is first inserted immediately
  before its loop and is then handled in the same way. A for loop, or if/else blocks do not introduce a new scope.
  A subroutine (also nested ones) *do* introduce a new scope.
- All variables are initialized at the start of the program. There is no random garbage in them: they are zero or any other initialization value you provide.
- This also means you can run a Prog8 program multiple times without having to reload it from disk, unlike programs produced by most other compilers targeting these 8 bit platforms.


Subroutines
-----------
.. index:: single: Subroutines; Overview

- Subroutines can be nested. Inner subroutines can directly access variables from their parent.
- Subroutine parameters are just local variables in the subroutine. (you can access them directly as such via their scoped name, if you want)
- On the 6502-based and virtual targets there is no call stack for subroutine arguments: subroutine parameters are overwritten when called again. Thus recursion is not easily possible, but you can still do it with manual stack handling.
  There are a couple of example programs that show how to solve this in different ways, among which are fractal-tree.p8, maze.p8 and queens.p8
- On the m68k targets (``amiga500``, ``amiga1200``, ``qemu68k``) ordinary subroutine locals and stack-backed parameters live in stack frames, and up to two arguments of each class are passed in registers; subroutines *are* recursive and re-entrant by default.
- There is no function overloading (except for a couple of builtin functions).
- Subroutines can return multiple return values, and you can multi-assign those in a single statement.
- Because every declared variable allocates some memory, it might be beneficial to share the same variables over different subroutines
  instead of defining the same sort of variables in every subroutine.
  This reduces the memory needed for variables. A convenient way to do this is by using nested subroutines - these can easily access the
  variables declared in their parent subroutine(s).
- Everything in prog8 is by default publicly accessible from everywhere else (via fully scoped names). Use the ``private`` keyword to hide symbols.
- On the 6502-based and virtual targets, because there is no callstack for subroutine arguments, it becomes very easy to manipulate the return address that *does* get pushed on the stack by the cpu.
  With only a little bit of code it is possible to implement a simple cooperative multitasking system that runs multiple tasks simultaneously. See the "multitasking" example,
  which uses the "coroutines" library.  Each task is a subroutine and it simply has its state stored in the statically allocated variables so it can resume after yielding, without doing anything special.

Pointers and Structs
--------------------
.. index::
    single: Pointers; Overview
    single: Structs; Overview

.. index:: single: Pointers; Untyped

*Legacy 'untyped' pointers:*

- In Prog8 versions **before 12.0** there was no support for typed pointers, only 'untyped' ones:
  A variable that can hold a :ref:`pointer <pointer_size>` for the target can be used as a pointer to a memory location,
  so the value it points to is always a single byte. This is similar to ``uint8_t*`` from C.
  You have to deal with the pointer manually if the object it points to is something different.
- There is the ``peekw`` builtin function that *does* allow you to directly obtain the *word* value at the given memory location.
  So if you use this, you can use uword pointers as pointers to word values without much hassle.
- "dereferencing" an untyped pointer is done via array indexing ``ptr[index]`` or via the memory read operator ``@(ptr)``, or ``peek/peekw(ptr)``.
- Pointers don't have to be a variable, you can immediately access the value of a given memory location using ``@($d020)`` for instance.
  Reading is done by assigning it to a variable, writing is done by just assigning the new value to it.

*Typed pointers and structs:*

.. index::
    pair: Pointers; Data Types
    pair: Structs; Data Types

- Since **version 12.0**, prog8 supports struct types and typed pointers.
- Structs are a grouping of one or more fields, that together make up the struct type. Union types overlay all fields at offset zero instead.
- Typed pointers are just that: a pointer to a specific type (which can be a simple type such as float, or a struct type.)
- A struct instance can also be declared as a single direct variable (``Point p``) and copied by value on all targets including the 6502-based ones, initialized with named fields, or placed at a fixed address with ``&Point p = $c000``.
- Indexed struct-pointer dereferences can be parenthesized, such as ``(np[2]^^).field = 9999`` or ``value = (np[2]^^).s[0]``.
- On targets with 32-bit pointers (m68k and virtual), mixing pointers with ``uword`` values in assignments or comparisons requires explicit typecasts.


Foreign function interface (external/ROM calls)
-----------------------------------------------
.. index:: single: Subroutines; Foreign/ROM

- You can use the ``extsub`` keyword to define the call signature of foreign functions (ROM routines or external routines elsewhere in RAM) in a natural way.
  Calling those generates code that is as efficient or even more efficient as calling regular subroutines. No additional stubs are needed.
- High level support of memory banking: an ``extsub`` can be defined with the memory bank number (constant or variable) where the routine is located in,
  and then when you call it as usual, the compiler takes care of the required bank switching.

Optimizations
-------------
- Prog8 contains many compiler optimizations to generate efficient code, but also lacks many optimizations that modern compilers do have.
  While empirical evidence shows that Prog8 generates more efficient code than some C compilers that also target the same 8 bit systems,
  the optimizations it makes on your code aren't super sophisticated.
- For time critical code, it may be worth it to inspect the generated assembly code to see if you can write things differently
  to help the compiler generate more efficient code (or even replace it with hand written inline assembly altogether).
  For example, if you repeat an expression multiple times it will be evaluated every time, so maybe you should store it
  in a variable instead and reuse that variable::

    if board[i+1]==col or board[i+1]-j==col-row or board[i+1]+j==col+row {
        ...do something...
    }

    ; more efficiently written as:

    ubyte boardvalue = board[i+1]
    if boardvalue==col or boardvalue-j==col-row or boardvalue+j==col+row {
        ...do something...
    }
