# RFC 0006: Compile-time detection of provably-wrong code (success typing)

- **Status**: Implemented and on by default in every mode (`jolt run`, the REPL, `-e`, and `jolt build`).
  Covers ~200 functions across `clojure.core`, `clojure.string` and `clojure.set`, non-callable callees,
  local-fn arity mismatches, flow-sensitive narrowing (predicates, `instance?`, `=`, `identical?`, `case`,
  `condp`, `let`-bound tests, aliased locals, and calls that already returned), non-returning code (`throw`,
  `recur`, non-exiting loops), and — in `jolt build` — the program's own functions, constructors and protocol
  methods. Controlled by `JOLT_CHECK` (`0` disables; `1` enables warnings and lints in interactive/run modes).
- **Champions**: jolt maintainers
- **Depends on**: RFC 0005 (structural collection-type inference)

## Summary

Reuse the compiler's type inference as a **success-type checker**: at compile time, reject calls that can
*never* succeed, accept everything that is merely ambiguous, and produce no false positives. When every
possible runtime kind of an argument lies outside the kinds a call accepts — or a callee cannot be called or
takes no matching arity — report a compile error (`analyze/type-error`) at the offending call site. When a
value's type is `:any`, a union that includes an accepted kind, or beyond the inference's depth cap, accept
it silently.

## Principle: success typing, never a false positive

Success typing (Lindahl and Sagonas, "Practical Type Inference Based on Success Typings", 2006; the basis of
Erlang's Dialyzer) inverts the usual static type-checker stance. A sound-for-acceptance checker rejects what
it cannot prove valid; a success typer accepts everything that *could* succeed and rejects only what *cannot*
succeed under any execution. It is sound for **rejection**: every error it reports is a call that always
throws if reached. It is intentionally incomplete, and stays silent whenever an execution could return.

## Value kinds and the never type

Every runtime value belongs to exactly one of 16 disjoint **kinds** (`jolt.passes.types.kinds`), represented
as a bitmask:

- `:nil`, `:false`, `:true`
- `:double` (flonum), `:number` (any other number, `Float` included)
- `:char`, `:string`, `:keyword`, `:symbol`
- `:vector`, `:seq`, `:map`, `:set` (jolt's own collections)
- `:fn` (a function)
- `:record` (a `defrecord` instance)
- `:object` (everything else: a `deftype` instance whatever it implements, an array, an atom, a var, a
  regex, a class, a transient, ...)

Because a `deftype` can implement any interface, `:object` says only that a value is none of the other 15
kinds; functions that dispatch through an interface accept `:object` (and `:record` where applicable), while
functions that require a number or string do not.

Joining two branches is bitwise OR of their masks. A call's argument is rejected only when its mask has **no
bit in common** with the kinds that argument position accepts.

Code that never returns — `throw`, `recur`, or a `loop` with no exit — has the empty mask (`0`, bottom /
never). Joining a branch that returns a string or float with one that throws keeps the returning branch's
type rather than widening to `:any`, so `(inc (if c "a" (throw e)))` is rejected and `(if c 1.5 (throw e))`
keeps `:double`. Loops and `try` expressions keep the type their exits share, and nested loops are solved
together so inference cost stays polynomial in nesting depth.

## What is checked

### Per-form checking (every mode: REPL, `jolt run`, `-e`, `jolt build`)

Every form is checked on its own, using only what the form itself proves (literals, core return types,
narrowing, and local bindings — never type hints, var values, or callers):

- **Core-function argument domains** (`jolt.passes.types.signatures`): ~200 functions across `clojure.core`,
  `clojure.string` and `clojure.set` have curated accepted-kind masks per parameter. Lenient operations that
  return a default (`(get 5 :k)` -> `nil`, `(:k 5)` -> `nil`) accept everything and are never flagged;
  operations that throw (`(inc nil)`, `(+ 1 "x")`, `(subs 5 1)`, `(assoc 5 :a 1)`, `(swap! {} assoc :k 1)`,
  `(name 5)`, `(count :foo)`) reject arguments whose mask cannot satisfy them.
  A core function that the program has already replaced (`alter-var-root`, `with-redefs`) — or replaces
  within the same form — is not checked until the core function is back.
- **Non-callable callees**: calling a value whose kinds include no callable kind (e.g. a number, string,
  boolean, char, or nil) is rejected. Keywords, symbols, maps, vectors, sets, functions, records and objects
  may be callable.
- **Local function arities**: calling a local `fn` with an argument count none of its arities accepts, such
  as `(let [f (fn [a] a)] (f 1 2))`, is rejected.

### Flow-sensitive narrowing and use-site typing

- **Conditionals**: both arms of an `if` narrow the tested local(s) from type predicates (`nil?`, `some?`,
  `string?`, `number?`, `map?`, `vector?`, `fn?`, ...), `instance?`, `=`, `identical?`, `case`, `condp`,
  `cond->`, boolean locals bound by `let` (`(let [s? (string? x)] (if s? ...))`), and other locals known to
  hold the same value. Thus `(if (number? x) 0 (inc x))` is rejected.
- **Use-site typing**: once a call that requires a kind has returned, subsequent code knows the argument is
  of that kind. After `(inc x)` returns, `x` is a number, so `(do (println (inc x)) (count x))` is rejected
  and the diagnostic names the line of the first call.

### Whole-program checking in `jolt build`

`jolt build` sees every definition in the program (`jolt.passes.types.defs`), so it also checks calls to the
program's own functions, `defrecord`/`deftype` constructors, and protocol methods against their definitions:

- **Wrong arity** on a user function, constructor, or protocol method.
- **Unsatisfiable argument**: an argument whose kinds the callee's body (or a `^double` / `^long` parameter
  or field) cannot accept. The error explains why, naming the line in the callee that requires it (e.g.
  `` `app/half` requires a number (line 4 passes it to `/`), but argument 1 ("x") is a string ``).
- **Misused return value**: e.g. `(inc (label x))` where `label` is proved to return a string.
- **Unimplemented protocol method**: calling a protocol method on a value whose type does not implement it
  (taking `:extend-via-metadata` into account).

Only **definitions** feed this check, never what other callers pass or what constructors store in untyped
fields — so a bug is reported at the bad call site rather than blaming a valid callee. Vars the program can
redefine (`with-redefs`, `alter-var-root`, `intern`, `^:dynamic`, `^:redef`, or defined more than once) are
left alone.

With `--no-direct-link`, or in a program that can run code the build cannot see (`eval`, `load-string`,
etc.), whole-program findings are downgraded to **warnings** because runtime code may redefine those vars.

## Examples

```clojure
(inc "x")                            ; ERROR: `inc` requires a number, got a string
(inc nil)                            ; ERROR: `inc` requires a number, got nil
(assoc 5 :a 1)                       ; ERROR: `assoc` requires a map, vector, record or nil
(inc (if c "a" (throw (ex-info "" {})))) ; ERROR: throwing arm has never type; result is a string
(if (number? x) 0 (inc x))           ; ERROR: else-branch knows x is not a number
(do (println (inc x)) (count x))     ; ERROR: x is a number after line 1, `count` rejects numbers
(let [f (fn [a] a)] (f 1 2))         ; ERROR: wrong number of args (2) passed to f
(:k 5)                               ; accepted (returns nil, does not throw)
(inc (if c 1 "x"))                   ; accepted (union includes number)
(inc (rand-nth coll))                ; accepted (element type is :any)
```

## Diagnostic levels and `JOLT_CHECK`

Every diagnostic has one of three levels (`jolt.passes.types.check`):

- **`:error`** — the call can never succeed. Compilation stops with `analyze/type-error` at the call's
  `file:line:col` in every mode.
- **`:warn`** — a likely mistake that may have a valid runtime reason:
  - a mismatch implied only by a declared type hint (e.g. `^String`), which runtime values might not honor;
  - `min`/`max` beside an operand that may be `##NaN`;
  - a call inside a `try` that catches what it throws (such as a `thrown?` test assertion);
  - a call inside a `fn` literal handed to another call (directly, or inside a vector, map, or set), since
    the callee may catch what it throws;
  - whole-program definition findings under `--no-direct-link` or open-world builds.
  `jolt build` prints warnings once each. The REPL, `jolt run`, and `-e` stay quiet about warnings unless
  `JOLT_CHECK=1`.
- **`:lint`** — advice only, printed only when `JOLT_CHECK=1`:
  - inert or dead type hints that have no effect;
  - a call generated by a macro inside an arm of an `if` generated by the same macro when nothing settles the
    branch (for example `(log/infof fmt 42)`, which expands to an `if` with `(format 42)` in one arm).

Environment variable **`JOLT_CHECK`**:

- Unset (default): `:error` diagnostics fail compilation everywhere; `:warn` diagnostics print in
  `jolt build` and stay quiet in `jolt run` / REPL / `-e`.
- `JOLT_CHECK=1`: also prints `:warn` and `:lint` diagnostics in `jolt run`, the REPL, and `-e`.
- `JOLT_CHECK=0` (or `off` / `false` / `no`): disables the checker entirely, errors included.

## Verification

Soundness of rejection is gated directly against the runtime:

- `make rettype` verifies every predicate row, class test, and core-function domain against representative
  runtime values (every call the checker marks `:error` must actually throw).
- `make callcheck` holds `jolt build`'s whole-program diagnostics on user functions, constructors, and
  protocol methods against running the calls.
- `make typefuzz` generates random expressions and random multi-definition programs (`defn`, `defrecord`,
  `deftype`, `defprotocol`, `alter-var-root`) and checks that inferred types hold at runtime, no rejected
  call ever returns, and optimized code produces the same result as unoptimized code.

## Relationship to other systems

- **Dialyzer / success typing** (Erlang): the direct model — sound for rejection, no false positives, accepts
  the ambiguous.
- **Typed Clojure / core.typed**: opt-in sound gradual typing that rejects what it cannot prove valid; the
  opposite trade (false positives on dynamic code), which is why jolt does not follow it.
- **clj-kondo**: a syntactic Clojure linter; RFC 0006 complements it with flow- and kind-based checking
  driven by the compiler's own inference and whole-program definitions.
