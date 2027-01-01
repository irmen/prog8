# Pointer Dereference Grammar Improvements (open items)

Trimmed to the items still open. The implemented assignment forms
(`listarray[2].value = 123`, `l1^^.s[0] = 4242` and parenthesized bases like
`(p[0]^^).vals[1]`) and their tests have been removed; see git history for the
full record.

## Remaining limitations

The implementation covers the happy paths only; several patterns are still
unsupported and surface as errors or compiler `TODO`s:

- The explicit `^^` grammar allows only one array index per chain element, and the
  implicit form requires a trailing `.field`. `z[i]^^[j]` does not even parse
  (`parse error: no viable alternative at input`).
- Multiple array-indexed dereferences in one `derefchain` (e.g. `p[i]^^.q[j]^^`)
  hit `TODO("support multiple array indexed dereferencings")` in `CodeDesugarer`
  (`compiler/src/prog8/compiler/astprocessing/CodeDesugarer.kt:1913`), for reads and
  assignment targets. The compiler
  reports `internal error: missing feature/code` and throws
  `kotlin.NotImplementedError` with a stack trace.
- Non-numeric (e.g. struct-valued) `ArrayIndexedPtrDereference` assignment targets
  are not rewritten: `ps[1]^^ = val` reports "no support yet for assigning a struct
  instance by value"; reading `out = ps[1]^^` reports that error plus the
  `AstChecker` fallback error below.
- Patterns the desugarer does not rewrite are caught by a fallback error in
  `AstChecker` ("no support for getting the target value of pointer array indexing
  like this yet. Split the expression by using an intermediate variable."), for
  example `n2 = nodes[2]^^` in the `various miscellaneous pointer syntax tests` test.
- The `pointerdereference` grammar rule itself is still awkward (inline TODO in
  `parser/src/main/antlr/Prog8ANTLR.g4:416`).

## Comprehensive redesign (Option B)

Restructure `.`, `^^`, and `[]` as postfix operators with equal precedence:

```antlr
dottedChain : primary (('.' identifier) | ('[' expression ']') | POINTER)* ;
primary    : scoped_identifier | directmemory | '(' expression ')' ;
```

This lets the AST disambiguate scope resolution versus field access.

A minimal grammar tweak (making `POINTER` optional in `singlederef`) does not work
because of unresolved ambiguity with `scoped_identifier` in ANTLR 4:

- `a.b` matches both scope resolution and struct field access.
- `scoped_identifier` greedily matches `ptr.field`, leaving array indices stranded.
- `singlederef` places `POINTER` at the end, so `ptr^^.field` has nowhere to put
  the trailing `.field`.

Option B requires:

- Grammar redesign in `Prog8ANTLR.g4`.
- Unify `PtrDereference` and `ArrayIndexedPtrDereference` into a single chain
  representation (see the TODO in `AstExpressions.kt`, line 1998).
- Visitor and `SymbolTable` lookup updates.

The codegen backends (IR, 6502, m68k, new6502) receive `PtPointerDeref` unchanged
after desugaring, so no backend changes are required.
