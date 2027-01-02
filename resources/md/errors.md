Every error Jolt raises carries a **kind**: a namespaced keyword
identifying what went wrong, independent of the wording. The kind is
what to search for, and what tooling should key on: the message beside
it is free to improve, the kind is not.

```
error[analyze/invalid-def]: First argument to def must be a Symbol
  --> ./src/app.clj:3:1
   |
 3 | (def :foo 2)
   |      ^^^^ the name must be a symbol
```

Set `JOLT_DIAG=edn` to get the same diagnostic as a single line of EDN
(kind, position, the offending token and the surrounding source)
for editors and other tooling.

The diagnostic's `ex-data` also carries the reference's spelling of its
phase and position (`:clojure.error/phase` (`:read-source`,
`:compile-syntax-check`, or for what a macro's own run raised
`:macro-syntax-check` / `:macroexpansion` with `:clojure.error/symbol`
naming the macro), `:clojure.error/line`, `:clojure.error/column` and
`:clojure.error/source` (the file, when there is one)), and `Throwable->map`
lifts the phase to a top-level `:phase`, so `clojure.main/ex-triage` and
everything built on it (REPL `:caught` hooks, test runners, editor
middleware) reads a Jolt error the way it reads a JVM one. What a macro's
own run threw is the diagnostic's `ex-cause`, so its class survives to the
triage. The `:read-source` phase belongs to whoever read the source: the
loader, `load-string`, `-e` and `clojure.main/repl` file a read error under
it; a program's own `read-string` raises the same positioned diagnostic
with no phase, an execution error of that program, as on the JVM.

This page is generated from
[`test/conformance/error-kinds.edn`](https://github.com/jolt-lang/jolt/blob/main/test/conformance/error-kinds.edn),
which the build gates against the compiler's actual raise sites.

## Reader

Raised while reading source text into forms, before anything is compiled.

### `read/duplicate-key`

The same key twice in a map literal, or the same element twice in a set
literal. An IllegalArgumentException on both runtimes.

### `read/eof`

The input ended inside a form: an unclosed collection, string, regex or
character literal, or a reader macro (`'`, `#_`, `^`, a `#tag`) with nothing
after it. A `RuntimeException` on both runtimes. Read from a
`LineNumberingPushbackReader`, it is the cause of a
`LispReader$ReaderException` that stands past the end of the input, and an
unclosed collection's message names the line it opened on.

### `read/invalid-character`

A character literal that names nothing: an unknown `\name`, or an octal escape
outside `[0, 377]`.

### `read/invalid-constituent`

An `@`, `` ` `` or `~` read as EDN (`clojure.edn`). EDN has no reader macros,
and those three are refused outright rather than ending the token they sit in:
inside or after a token it is an `Invalid constituent character`, where a form
should start an `Invalid leading character`. A `RuntimeException` on both
runtimes. Source reading is unaffected; there they are ordinary macro
characters.

### `read/invalid-data-reader`

A `#tag` literal whose reader function is not registered in `*data-readers*`.

### `read/invalid-number`

A token that starts like a number but is not one: `1a`, `08`, `0x2g`, `2r2`.
A `NumberFormatException` on both runtimes.

### `read/invalid-syntax`

A read error with no more specific kind yet: the default for the reader's
positioned raise. Narrowing one of these to its own kind is always an
improvement; nothing depends on it staying general.

### `read/invalid-token`

A token that is not a valid symbol or keyword: a leading or trailing slash, a
bare `:` or `::`, or a keyword name beginning with a colon (`:::c`).

### `read/invalid-unicode`

A \uXXXX escape that is not four hex digits, is not a valid code point, or is
an unpaired surrogate.

### `read/odd-entries-in-map`

A map literal with an odd number of forms, so some key has no value.

## Analysis

Raised while analyzing a form: the compile-time errors.

### `analyze/ambiguous-method`

A host method call on a receiver whose class the compiler knows, with
arguments that fit two of its overloads and neither more specifically: `More
than one matching method found: update` for `(.update crc nil)`, as the JVM's
Compiler.getMatchingParams refuses it.

### `analyze/duplicate-method`

A `deftype`, `defrecord` or `reify` that declares one method twice: the same
name, argument count and parameter type hints, in one protocol or across two.
The JVM refuses the class with a ClassFormatError; the message is its.

### `analyze/internal-failure`

Anything else raised while analyzing a form, carrying the position of the
innermost form under analysis. A diagnostic that reaches a user with this kind
is a gap in the list above, not a category of its own.

### `analyze/invalid-arity`

A special form applied to the wrong number of arguments.

### `analyze/invalid-binding`

A `let*`/`loop*`/`letfn*` whose bindings are not a vector of pairs, or a
binding whose left-hand side is not a symbol. Destructuring is a macro over
these, so a pattern that reaches the special form directly is one the desugarer
did not rewrite.

Also a class hint on a `let` or `loop` local whose initializer is primitive, as on the JVM:
`(let [^String x 2] ...)`, or `^String` over `(.length s)`, is "Can't type hint a local with a primitive
initializer". A numeric hint (`^long`, `^double`) over a primitive init still casts it.

### `analyze/invalid-def`

A `def` whose first argument is not a symbol, or one with too few or too many
arguments: a name, then an optional docstring and an optional value.

### `analyze/invalid-fn-arities`

A multi-arity `fn*` whose clauses cannot be told apart by argument count: more
than one variadic clause, two fixed clauses of the same count, or a fixed clause
taking more arguments than the variadic clause requires.

### `analyze/invalid-fn-parameters`

A `fn*` parameter list that is not a vector of symbols, or a rest parameter
that is not a symbol.

### `analyze/invalid-if`

An `if` with fewer than two or more than three arguments.

### `analyze/invalid-load-time-value`

A `jolt.host/load-time-value` form with other than one expression.

### `analyze/invalid-macro-value`

A macro's var used as a value. Macros exist only at compile time.

### `analyze/invalid-member-access`

A host interop form that does not parse: (. target member ...), (.method
target ...) or (.-field target) with a missing or non-symbol member.

### `analyze/invalid-native-region`

A jolt.native/__region form whose shape does not parse (the native macro emits it).

### `analyze/invalid-ns-form`

An `ns` form with something other than a symbol as its name, or, after the
optional docstring and attr-map, anything but a reference clause. An unescaped
quote in a docstring splits the docstring this way.

### `analyze/invalid-recur`

A `recur` that cannot reach its target: no enclosing loop or fn, the wrong
argument count, across a `try`, or outside tail position.

### `analyze/invalid-set`

A `set!` that is not (set! target val), or whose target is not an assignable
place: a local, a non-var, or a form that is neither a symbol nor a field
access.

### `analyze/invalid-throw`

A `throw` with no argument, or with more than one.

### `analyze/invalid-try`

A `try` whose clauses are out of order (a body form after a catch, a finally
that is not last) or a catch clause that does not parse.

### `analyze/invalid-var-reference`

A `var` special form whose argument is not a symbol.

### `analyze/no-such-var`

A qualified symbol whose namespace half, an alias or a namespace name, names a
loaded namespace that has no such var: `No such var: s/nope`, as the JVM's
Compiler.resolveIn reports it. Raised where a form runs as soon as it compiles
(load, require, eval, the REPLs). The walks that analyze without running (the
seed mint, `jolt build` inference) keep such a reference late-bound, since the
var may be defined before the code runs, and so does `jolt.host` everywhere:
which of its vars exist depends on the host files a boot loaded, and its
compile-time guard is the static one in `host/chez/jolt-host-manifest.txt`.
Carries :symbol, :namespace (the namespace the alias names) and :ns alongside
the position.

### `analyze/private-var`

A reference to another namespace's ^:private var, as a value, a call head or
a macro. (var ns/name) is exempt. Carries :symbol, the var's qualified name.

### `analyze/type-error`

A call that can never succeed: a core function handed an argument PROVEN to
be of a kind it throws on (`(+ "s" 1)`, `(count :a)`, a local a `string?`
test narrowed passed to `inc`), a value proven not to be a function called as
one, or a local function called with a wrong number of arguments. Only what
the form proves feeds it, never a type hint or what a caller passes, so it
rejects nothing that could run. `jolt build` has every definition of the
program, so there it covers the calls of the program's own functions,
constructors and protocol methods too. A call inside a `try` that catches is
a warning instead (a `thrown?` assertion is a valid reason to write it).
Carries :errors, one entry per such call in the form.

### `analyze/unknown-namespace`

A qualified symbol whose namespace half is namespace-shaped (dotted, with a
lowercase segment after the last dot) and names no loaded namespace at all: a
missing `require`, or a typo in the namespace part. The JVM reports the same
thing, as `No such namespace`. A LOADED namespace missing only the var is
:analyze/no-such-var instead. A Capitalized name with no dot (`Nope/foo`) is
deliberately NOT this error and reports at the call: it may be an
`:import`-ed class short name whose provider has not autoloaded yet. Carries
:symbol, :namespace and :ns alongside the position.

### `analyze/unresolved-symbol`

A symbol that names neither a local, an interned var, nor an imported class.
Carries :symbol, :suggestions and :ns alongside the position.

### `analyze/unresolved-var`

A `var` special form naming a var that does not exist.

### `analyze/unsupported-form`

A form the analyzer cannot classify at all: neither literal, symbol,
collection, nor list.

### `analyze/unsupported-special-form`

A special-form head jolt's analyzer has no arm for.

## Foreign interface

Raised while checking a jolt.ffi layout, type or signature. These are
compile-time like the analysis errors, but concern a foreign type description
rather than Clojure itself.

### `ffi/invalid-array`

A fixed array descriptor that is not `[:array element-type positive-count]`.

### `ffi/invalid-field`

A struct or union field that is not `[keyword type]`, whose name is not an
unqualified keyword, or that repeats a name already used.

### `ffi/invalid-layout`

A jolt.ffi layout that is not `[:struct [[field type] ...]]` or the `:union`
equivalent, or one declaring no fields at all.

### `ffi/invalid-option`

An unknown option key, an option key that is not an unqualified keyword, or an
option combination the backend cannot honour: :capture-native-error on a
:void or by-value return.

### `ffi/invalid-signature`

A foreign-fn or foreign-callable form whose shape does not parse.

### `ffi/invalid-type`

A field or parameter type that is not a fixed-size scalar, a nested struct or
union, or a fixed array.

## Native regions

Raised while compiling a jolt.native region, defnative helper or defextern
to C. These are compile-time too, and are reported in the REPL as soon as the form
is evaluated.

### `native/invalid-region`

A `jolt.native` region, `defnative` helper or `defextern` the region compiler
rejects: a form or call regions do not support, a type it cannot infer, an
array used after it was given away or let escape, a bad `:specialize` or
`:header`.

