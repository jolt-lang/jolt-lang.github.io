Most Clojure runs at the same speed on Jolt whether or not you think about the runtime underneath. A
few shapes don't. They are cheap on the JVM or in JavaScript because of a representation trick those
runtimes have and Chez Scheme does not, and they show up as the whole cost of a program that is
otherwise fine. This page is the short list, each with the reason, the idiom that avoids it, and
what it measured. All numbers are one machine (Apple M1 Max) in one `--opt` binary; the ratios are
what matter.

Everything here is about speed only. None of it changes a result.

## Build strings with a `StringBuilder`, not `str` in a loop

A Chez string is one flat array of 32-bit code points. `(str a b)` allocates a new string of `(+ (count a) (count b))`
characters and copies both in. There is no rope, no shared tail, no in-place append. So an
accumulator that grows by `str` copies everything it has so far on every step, and building an
*n*-character string that way is O(n²) in bytes copied, at four bytes per character:

```clojure
;; O(n^2): each swap! copies the whole line so far
(swap! line-txt str token)

;; O(n): the builder keeps chunks and joins once when read
(.append line-txt token)          ; line-txt is a (StringBuilder.)
(.toString line-txt)
```

V8 hides this in JavaScript: `s += t` builds a cons-string (a rope) and flattens it once, on demand.
The JVM copies like Chez does, but at one or two bytes per character. On Jolt the copy is the whole
cost of a formatter's output loop. 57% of its time on an ordinary source file, 93% on a file that is
one 48 KB line.

Joining 2,000 six-character tokens into one 12 KB string:

| shape | time | allocated |
| --- | ---: | ---: |
| `(reduce str "" parts)` | 1,978 µs | 46.9 MB |
| `StringBuilder` `.append` + `.toString` | 115 µs | 266 KB |
| `(str/join parts)` / `(apply str parts)` | 120 µs | 425 KB |

`str/join` and `(apply str ...)` are fine. They size the result once. The trap is specifically an accumulator
that is *read back as a string between appends*. Jolt's `StringBuilder` is chunked (`append` is O(1) and the chunks are joined the first time
something reads the buffer), so `.length`, `.append` and a final `.toString` are the pattern. `.charAt`,
`.setLength` and `.toString` each force one join; a loop that reads `charAt` after every append is the O(n²)
shape again, so trim or inspect once per line, not per token.

## Match at a position with a region matcher, not `subs`

`(subs s i j)` copies its range: again four bytes per character. A tokenizer that tries a regex at a
position by slicing the remaining input first pays that copy on every attempt whether or not the
pattern matches. JavaScript's `substring` is a view onto the parent string, and a sticky `RegExp` matches
at `lastIndex` without any slice; the Jolt equivalent of a sticky regex is a `Matcher` with a region:

```clojure
(let [m (re-matcher re txt)]          ; once per input
  (.region m pos (count txt))         ; per attempt: no copy
  (re-find m))                        ; or (.lookingAt m), (.find m)
```

`^` anchors at the region start (the JVM's anchoring-bounds default), so an anchored pattern
tries exactly once at `pos`. `re-find` on the matcher returns the same groups vector `(re-find re s)` would;
`.start`/`.end`/`.group` read the match after `.lookingAt` or `.find`.

Trying an anchored pattern at 1,000 positions of a 12 KB string:

| shape | time | allocated |
| --- | ---: | ---: |
| `(re-find re (subs txt pos (+ pos 2048)))` | 850 µs | 8.4 MB |
| `(.region m pos len)` + `(re-find m)` | 463 µs | 940 KB |

A matcher is one small object per input that keeps its own match state, so repeated finds allocate
only the result; share it across attempts, not across threads (each holds its own cursor).

## Write `(?:…)` for a group you never read

On the JVM a capturing group costs nothing you can measure. On Jolt it chooses the engine: a pattern
with a capturing group runs irregex's backtracking matcher, because that is what gives `java.util.regex`'s
leftmost-first group semantics, while a group-free pattern compiles to a DFA. If the code only looks
at the whole match, `(?:…)` keeps the same result on the faster engine:

| pattern, trying a 4-char token at a position | time | allocated |
| --- | ---: | ---: |
| `#"^(##)?(tok)"`: capturing, backtracker | 482 ns | 1,344 B |
| `#"^(?:##)?(?:tok)"`: non-capturing, DFA | 351 ns | 512 B |

`re-find` on a capturing pattern also builds the groups vector; a group-free one returns the match
string.

## Prefer keyword keys and literal maps

Two things the compiler does for maps with **constant keyword keys**:

- A literal like `{:id id :name name :text text}` is built straight into its slot vector: 12 ns for ten keys. A map with a
  computed key, a non-keyword key, or more than 64 entries goes through the checked constructor, which
  also has to look for duplicate keys. 134 ns for the same ten. `(hash-map ...)` always builds the hashed form
  and is the slowest of the three; write it only when you mean a hash map.
- A lookup site `(:k m)` remembers which slot it found `:k` in last time. Maps built by the same
  literal put a key at the same slot, so the next lookup is one identity test and one vector read (2
  ns) where a scan of a ten-key map is 6-11 ns depending on the slot. Nothing is required of you
  beyond a keyword key in call position; `(get m :k)` and `(m :k)` take the ordinary scan.

Small maps are array maps (up to 8 keys of any kind, up to 64 when every key is a keyword), and
`assoc` on one copies its slot vector, exactly like `PersistentArrayMap` on the JVM. A loop that `assoc`es
several fields onto the same map one at a time copies it several times; build it in one literal, or
use `transient`/`persistent!` around a batch of updates.

## Run untraced when calls dominate

`jolt run`, `-m`, `-M` and the REPL compile your code with [tail-frame tracing](/docs/tools-deps.html#stack_traces) on, so an error report can
name every frame. Each call pays for that, which only shows in code that is almost nothing but small user-level calls. For
those, run with `--no-trace` as the first argument (or `JOLT_TRACE=0`):

```bash
jolt --no-trace run -m app.core
```

An untraced run also does **guarded inlining**. A small fn's body is spliced into each caller behind a test that the fn's var
still holds the fn the body came from, roughly `(if (identical? <the var's fn> <the fn at load>) <body> <call>)`. Redefining
the fn, `with-redefs` or `alter-var-root` makes the test fail, so the caller takes the ordinary call and sees the new
definition; the REPL keeps working as it does with calls. A fn read from the AOT cache is guarded the same way, so a cached
caller loaded after its callee was redefined at a REPL takes the call too.

```clojure
(defn clamp [x lo hi] (if (< x lo) lo (if (> x hi) hi x)))

(defn run [n]
  (loop [i 0 acc 0]
    (if (< i n) (recur (inc i) (+ acc (clamp (rem i 100) 10 90))) acc)))

(run 1000)                                   ; => 49600, clamp's body inlined
(with-redefs [clamp (fn [x _ _] 0)] (run 1000))   ; => 0, the guard takes the call
```

A loop like this one ran 52 ms with the splice off and 29 ms with it on. `^:dynamic` fns, protocol methods and bodies that
build a closure stay calls. `JOLT_GUARDED_INLINE=0` turns the splice off and leaves tracing off. A traced run keeps every
call, so the report can name each fn from its own frame. A `jolt build` binary decides tracing at build time; see
[`--no-trace`](/docs/building-and-deps.html#deps.edn_build_options) there.

Protocol calls get their own version of this at runtime. An untraced run counts the calls through each protocol
call site in a `deftype`, `defrecord` or `extend` method and samples which implementation each one reaches.
Once a site has seen one type for a while, the method holding it is recompiled with the callee's body
inlined behind a guard, and the inlined body reads and writes the callee's fields with no type check. The
guard falls back to the ordinary call when the type, the method or the protocol var is redefined, so a
REPL redefinition still takes effect. A chain of small reader types calling each other gains the most:
tools.reader's indexing reader reads a char in about two thirds of the time, and tools.reader `read-string`
and rewrite-clj `parse-string` run 10-15% faster. A traced run and `JOLT_GUARDED_INLINE=0` leave it off, `JOLT_SPECIALIZE=0` turns off just this, and `JOLT_SPEC_DEBUG=1` prints
a line for each recompile:

```bash
$ JOLT_SPEC_DEBUG=1 jolt --no-trace run reader.clj
spec: jfn$user/$1: generation 1, 1 site(s) inlined, installed in 1 vector(s)
```

## Load a large project lazily

A cold load compiles every top-level form in full as it reads it, even fns nothing ever calls. In a large code base most
of that work is wasted. `jolt script` runs a file or a namespace with the experimental **on-demand analyzer**, which
compiles a form only as far as running it needs:

- a fn's body is compiled on its first call, one arity at a time; at load only its parameter lists are read;
- an `if` (and `when`, `cond`, `and`, `or` and the other macros built on it) compiles its test up front and each branch the
  first time it is taken;
- a `try` compiles a `catch` clause only when that clause catches something.

```bash
jolt script tool.clj a b        # like jolt run tool.clj a b
jolt script -m app.core         # like jolt run -m app.core
```

`jolt script` turns the mode on, and the AOT cache off, for its own process only: a `jolt` it starts runs normally.
For other commands, set both in the environment: `JOLT_ON_DEMAND=1 JOLT_AOT_CACHE=0 jolt -M:dev`.

On a generated 200k-line project where most fns are never called, load plus the first call went from about 9 s to about
1.6 s. Requiring `sci.core` takes about 0.3 s, against 2 s for a cold `jolt run` and 1.2–1.9 s for one whose AOT cache
is already filled. A small script that requires little gains nothing. Calls after the first run at the same speed either way.
A program that calls most of its code at startup gains less. Anything the analyzer can't handle (FFI, native regions,
`*unchecked-math*` arithmetic, `^long`/`^double` hints, building a binary) goes through the normal compiler, so the result
is the same; only when the work happens changes.

The mode is off by default, and deferring the work changes what you see in ways that matter while developing:

- **Compile errors show up late, or not at all.** An unresolved symbol in a fn body is reported when the fn is first
  called, not when the file loads, and code that never runs is never checked. The
  [calls that can never succeed](/docs/getting-started.html#diagnostics) check doesn't run: `(+ "s" 1)` fails as a
  `ClassCastException` at run time instead of `analyze/type-error` at load.
- **Names resolve at the first call.** A forward reference to a var defined later in the file works, and a var redefined
  between a fn's definition and its first call is the one that fn sees, unlike the JVM and the default mode.
- **Error reports have no stack trace** for fns the analyzer compiled: the report gives the location but no `trace:`
  frames, with or without `--no-trace`.
- **Lazy sequences can be held longer.** The pass that clears a local after its last use doesn't run, so a fn that walks a
  large lazy seq may keep its head alive.
- **It skips the AOT cache.** While the cache records a load every form takes the normal path, so the mode runs with
  the cache off (`jolt script` turns it off for you), and nothing it loads is cached for later runs.
- **Uncalled code keeps its source.** Each deferred body holds on to its forms, so a large project uses somewhat more heap
  than a fully compiled one, though much less than the default mode allocates while loading.

Use it for scripts and tools that load a lot and call little, and run your tests with `jolt run` so compile
errors are caught at load.

## What is not a lever

- **GC settings.** The collector is generational and its cost is the survivors, not the nursery size. Raising
  the nursery from 16 MB to 256 MB on an allocation-heavy formatter (475 MB per run) left the wall
  clock flat while the process high-water mark went from 143 MB to 362 MB. Reduce allocation instead;
  the two idioms above are where most of it was.
- **Escape continuations.** `jolt.continuations/letcc` is 34 ns and 144 bytes per capture-and-escape; using it for early exit inside a
  parser is fine. See [Continuations](/docs/api/continuations.html).
- **`clojure.string/index-of`, `last-index-of`, `starts-with?`, `ends-with?` and `includes?`** are native scans on Jolt and allocate nothing, including the `from` arities.
- **`mapv`, `vec`, `into []` and `(apply vector …)` on large inputs** build the vector's trie in bulk (9 bytes per element past the tail); `mapv` over one
  collection is the transient fold, as in Clojure.

## Measuring

To find where a program spends its time, start with the sampler in [`jolt.profile`](/docs/api/profile.html#sampling), which needs no
recompilation. `(prof/measure body)` gives one expression's real and CPU time, bytes allocated and collector work.

Bytes allocated is the most useful single number, and it is deterministic where nanoseconds are not.
From Clojure:

```clojure
(require '[jolt.scheme :as scm])
(defn allocated [] (scm/eval-string "(sstats-bytes (statistics))"))

(let [b (allocated)] (f) (- (allocated) b))   ; bytes one call allocated
```

`jolt.host/gc-count`, `jolt.host/gc-cpu-nanos` and `jolt.host/maximum-memory-bytes` give the collector's share and the footprint. For time, `System/nanoTime` around
a warm loop of a few hundred iterations, minimum of several rounds: a single cold run of a built
binary includes the first collections and, for regexes, the first compile of each pattern.
