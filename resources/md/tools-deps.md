# deps.edn support: design notes

How Jolt loads pure-Clojure libraries from a `deps.edn`, and why it's built the way it is. For how to
*use* it, see [building-and-deps.md](/docs/building-and-deps.html).

Scope, decided up front:

- **source resolution only**: git, local, and Maven coordinates all resolve to Clojure *source* directories; compiled
  `.class` files are ignored.
- **pure `clj`/`cljc`**: anything needing the JVM won't load or run; expected.
- **no classpath abstraction**: `require` just needs to find a dep's namespaces; "the classpath" is an ordered list of
  source directories.
- **own resolver, own reader**: `deps.edn` is read by jolt's own reader. Git deps shell out to `git`; Maven artifacts are
  fetched over HTTPS by jolt itself (system OpenSSL via FFI, no `curl`) and unpacked with `unzip`. No
  external package manager, and no Java.
- **deps-agnostic runtime core**: resolution is a CLI front-end concern, not a runtime one. The runtime knows nothing about
  `deps.edn`; it only consumes a list of source roots. The CLI resolves a `deps.edn` into those roots before
  running.

## How resolution works

`jolt.deps` (`jolt-core/jolt/deps.clj`) reads `deps.edn` (jolt's own reader parses the EDN), then walks `:deps`:

- `:git/url` + `:git/sha` (+ optional `:deps/root`) → clone the sha into the git cache and contribute the
  checkout (or its `:deps/root` subdir). `:git/url` may be omitted when the lib name encodes a host the way
  tools.deps allows (`io.github.OWNER/REPO` (or `com.github.`), `io.gitlab.`/`com.gitlab.`, `io.bitbucket.`/`org.bitbucket.`, and `ht.sr.~OWNER`), in which
  case the clone URL is derived from the name;
- `:git/tag` + a short `:git/sha` → the tag is resolved to its commit with `git ls-remote` (preferring the peeled
  `^{}` ref of an annotated tag) and the short sha is verified as a prefix of it, exactly as
  tools.deps requires: a tag alone never pins a commit;
- `:local/root` → the path as-is, or, when it names a `.jar`, its extraction;
- `:mvn/version` → fetch the JAR and use its extracted Clojure source as a root (see below);
- anything else → reported as an unsupported coordinate.

Coordinate types are a small SPI (`jolt.deps.ext`) modelled on `clojure.tools.deps.extensions`: a type publishes its identifying
keys and implements `dep-id` / `coord-deps` / `coord-info` / `compare-versions`. That is what lets the expansion engine
below be shared across git, Maven, and local coordinates, and lets the test suite register a fake
in-memory type to exercise the engine without touching the network.

git resolution shells out to `git` through `jolt.host/sh`: `git init` + remote add + fetch + reset at the
requested sha. An existing `tools.gitlibs` checkout (`$GITLIBS`, else `~/.gitlibs`) is reused when the JVM toolchain
already fetched the sha; otherwise clones land in a global, sha-immutable cache (`$JOLT_GITLIBS`, else
`~/.jolt/gitlibs`) shared across projects.

Maven resolution works because a Clojure library's JAR ships its `.clj`/`.cljc` source alongside
bytecode: the JAR is fetched (Clojars, then Maven Central) into the standard local repository
(`~/.m2/repository`) at its standard path (so artifacts are shared with JVM Clojure/tools.deps in both
directions) and extracted once into a `<artifact>-<version>.jar.jolt/` directory beside it, whose source becomes the root.
The POM's `<dependency>` blocks supply transitive deps (test/provided/optional scopes skipped). A JAR with
no Clojure source (pure Java) contributes nothing; the ClojureScript compiler subtree is skipped
outright. `:mvn/local-repo` in `deps.edn` relocates the repository like tools.deps; `JOLT_LOCAL_REPO` overrides from the
environment.

Each resolved dependency contributes its own `:paths` (default `["src"]`) as source roots. The result
is a de-duplicated, ordered list of directories.

### Expansion

The tree expansion is tools.deps' own algorithm, ported: a **version map** records every version of every
library seen and which one is selected, an **exclusion tree** scopes `:exclusions` by dependency path (narrowing to
the intersection when the same library/version arrives by another path), and **orphan cutting** removes
libraries whose only parent paths went away when a newer version displaced them. Selection follows
the same rules (a top-level coordinate pins, otherwise the newest version wins) with `compare-versions` per
coordinate type: Maven versions order by ComparableVersion semantics (reimplemented, since there is
no JVM to ask), git coordinates by commit ancestry via `git merge-base`. Where no order exists, jolt warns
and keeps the already-selected coordinate rather than failing the whole resolution.

The alias args map is built by `jolt.deps.edn`: `merge-edns`, `merge-alias-maps`, `combine-aliases`, and `canonicalize` taken verbatim from
`clojure.tools.deps.edn`, so per-key merge behavior (maps merge, paths append uniquely, `:main-opts` is last-wins) is the
reference implementation's rather than a lookalike. Reading follows the same chain too: user
`deps.edn`, then project, then an optional `-Sdeps` map.

**Tasks** remain jolt's own: a string task is a shell command, a map task is `{:main-opts […]}`; bare Clojure
expressions aren't a separate task form.

### What's still missing

`:deps/prep-lib` is recognized but never run. Jolt has no prep step, so a library needing one is named in a
warning instead of silently producing a half-built root. A library whose prep step compiles a C shim
names the task that builds it in its `:jolt/native` spec instead (`:build "native"`), and jolt runs that task the
first time the shim is missing; see [Native interop](/docs/native-interop.html#building_it_for_the_projects_that_use_it). Maven `:classifier`/`:extension` coordinates, `pom.xml` as a project
manifest, and the `:deps/manifest` override are not implemented.

## How the CLI ties it together

`jolt.main` (`jolt-core/jolt/main.clj`) is the CLI dispatch. Driven by `cli.ss`, it resolves the project (`jolt.deps/resolve-project`),
prepends the resolved roots, and de-sugars the argv into a run:

- `run -m NS args` → load `NS`, call its `-main`;
- `run FILE` → load the file;
- `-M:alias` → run the alias's `:main-opts`. As with `clojure.main`, these (and any
  command-line args after them) are any number of init options, run in order, then at
  most one main option: `-i`/`--init PATH` loads a file (`@path` loads a classpath
  resource), `-e`/`--eval EXPR` evaluates and prints each non-nil value, then `-m NS`,
  `-r`, a script path (`-` reads stdin), or nothing. `*command-line-args*` is the args
  after the main option, and is already bound while the inits run, so
  `jolt -M -i dev.clj -e '(start)' -m app.core x y` works as it does on the JVM;
- `-A:alias` → add the alias's paths/deps, then run the rest (the selected aliases stay in effect for
  whatever command follows, so `-A:x path` and `-A:x -M:y` both see them);
- `-X:alias [ns/fn] [k v …]` → call `:exec-fn` (or the given symbol, qualified through `:ns-default`/`:ns-aliases`) with `:exec-args`
  merged under the trailing key/value pairs;
- `-T:alias …` → `-X` with the project's own paths and deps replaced by the alias's, for tools that
  shouldn't see the project classpath;
- `-Sdeps '<edn>'` → merge an extra `deps.edn` map, then run the rest;
- `repl` → a line REPL;
- `path` → print the resolved roots;
- the report options: `-Spath`, `-Stree`, `-Sgraph`, `-Soutdated`, `-Strace`, `-Sdescribe`, `-P` → answer
  something about the project and run nothing (see [Inspecting a resolution](/docs/building-and-deps.html#inspecting_a_resolution));
- `build -m NS [-o OUT] [--opt|--dev]` → AOT-compile the app into a standalone binary;
- `tasks` → list the project's tasks;
- `completions zsh|bash|fish` → print a shell completion function to source (see [Shell completion](#shell_completion));
- `<task> [args]` → run a `bb.edn` / `deps.edn` `:tasks` entry (see below).

The resolver lives in the overlay alongside the runtime, but the runtime's only dependency interface
is the list of source roots it's handed.

Scripts can also resolve deps at runtime with `jolt.deps/add-deps` (the `babashka.deps/add-deps` twin): same coordinates, roots
appended after the current ones so an added dep never shadows a loaded namespace. See [Dependencies (jolt.deps)](/docs/api/deps.html).

## Tasks

A project's tasks live in the `:tasks` map of its `bb.edn` or its `deps.edn`, and follow babashka's
semantics. **Either file works**: a project that has no `bb.edn` declares its tasks in `deps.edn` and loses nothing:

```clojure
;; deps.edn — no bb.edn needed
{:paths ["src"]
 :tasks {:requires ([babashka.fs :as fs])
         clean {:doc "remove build output" :task (fs/delete-tree "target")}
         build {:doc "build" :depends [clean] :task (shell "cc" "-O2" "-o" "target/app" "app.c")}
         test  {:doc "run the tests" :main-opts ["-m" "app.test-runner"]}}}
```

When a project has both, the two `:tasks` maps merge with `bb.edn` last, so a name in both is
babashka's.

```bash
jolt tasks                 # list them, with their :doc
jolt build                 # run one — `jolt run build` does the same
jolt run --parallel build  # …with independent :depends run concurrently
jolt test -v               # arguments after the name are *command-line-args*
```

A task's value is either a map or the body on its own. The map keys are `:doc`, `:task` (the body),
`:depends`, `:requires`, `:private` (kept out of the listing), `:extra-paths` / `:extra-deps` (roots and dependencies for
that task alone), and `:override-builtin` (take a jolt command's name deliberately: a task that shares a
command's name and does not claim it loses to the command, and jolt says so when that happens, since
the command answering in a project that declares the task otherwise reads like the task went
missing; `jolt run <task>` reaches it either way). A name beginning with `-` is babashka's other spelling
of `:private` and is hidden the same way. Both are hidden only from the listing: `jolt -dash` runs the
task, and only the first line of a `:doc` is shown, since the listing puts one task on one line.
The `:tasks` map itself takes `:init` (evaluated once before any task), `:requires` (for every task),
and `:enter` / `:leave` (around each one).

Bodies are evaluated in the `user` namespace with `clojure.core` and [`babashka.tasks`](https://book.babashka.org/#tasks) referred, so `shell`,
`jolt`, `clojure`, `run` and `current-task` need no require. A `shell` that exits non-zero fails the task,
and `jolt` exits with the child's status.

Everything after the task name reaches the body as `*command-line-args*`, every `--` included, as babashka
does: `jolt args -- a -b` gives `("--" "a" "-b")`, the same as `bb args -- a -b`. Before 0.8.27 jolt dropped the first standalone
`--`, so a task written against that rule now sees an extra `"--"` and should skip it itself. An
`:exec-fn` or `:cmd` task gets the same list (babashka.cli reads a `--` as the end of options), and
a `:main-opts` task is unchanged, since `-m` consumes a leading `--` the way `bb -m` does.

Each dependency runs at most once per invocation, and a cycle is an error rather than a hang.

Because a task can shell out and `deps.edn` already describes the project, a project that needs a build
step (compiling a C shim named by [`:jolt/native`](/docs/native-interop.html), generating a source file) can carry it here instead of in
a makefile or a script beside it. A task run does not require the project's `:jolt/native` libraries to be
loadable, precisely so that the task which builds one can run on a fresh checkout. Name that task in
the spec's `:build` key and projects that depend on the library get it built for them too.

Two forms are jolt's rather than babashka's. A **string** body is a shell command line (`{clean "rm -rf target"}`) where
babashka would evaluate it as an expression, which does nothing. And a map with **`:main-opts`** runs them
like an alias's, which is how a `deps.edn` task names a `-main` to call. Both work in either file.

`jolt` re-invokes this CLI: `(jolt "-M:test")`. `clojure` is the same function under babashka's name for it, so
a bb.edn that calls `(clojure "-M:test")` runs here: on this host jolt is the Clojure, and the point of the
exercise is not to need a JVM. Prefer `jolt` in new task maps; `(shell "clojure" "-M:test")` still reaches the real
Clojure CLI.

`:pods` are not supported and say so when a `bb.edn` declares them.

### Shell completion

`jolt completions SHELL` prints a completion function for zsh, bash or fish. `jolt <TAB>` then offers jolt's commands and
the project's tasks, and under zsh each task carries its `:doc`:

```bash
source <(jolt completions zsh)   # in ~/.zshrc, after compinit
```

Saving it as `_jolt` on `$fpath` works too. For bash, source `jolt completions bash` from `~/.bashrc`; for fish, save
`jolt completions fish` as `~/.config/fish/completions/jolt.fish`.

A snippet carries jolt's own commands directly, since those change only when the binary does. The
project's tasks it fetches with `jolt completions tasks`, and the zsh and bash snippets cache them against the mtimes
of `deps.edn` and `bb.edn` so a press costs nothing until one of those files moves: under zsh that path
forks no process at all. Fish's completion function stays loaded for the shell session, so it caches
in the shell's own variables, keyed on the directory it read them in; a task added mid-session wants
a new shell. `JOLT_COMPLETION_NO_CACHE=1` bypasses the cache everywhere.

`jolt completions tasks` is worth knowing on its own: one line per listable task, `name<TAB>doc`, the machine-readable form
of what `jolt tasks` prints for a person. Anything scripting over a project's tasks should read that
rather than parse the listing. One case differs from the listing on purpose: a task sharing a
built-in command's name is offered only when it wins that name with `:override-builtin`, because a completion's
description says what the word will do, and for a task that loses to a command the answer is the
command.

### bb.edn and deps.edn together

With no `deps.edn`, `bb.edn` **is** the project config: its `:paths` and `:deps` drive `run`, `repl`,
`path` and `build` like a `deps.edn` would.

With both files, `deps.edn` is the project (it alone answers every command), and `bb.edn` contributes
its `:tasks`. Its `:paths` and `:deps` join the resolution for a task run only, so a `bb.edn` `:paths ["script"]`
cannot displace the app's own source roots on every other command. A task name declared in both
files is babashka's.

## Declaring the Jolt a project needs

`:jolt/min-version` is the oldest Jolt a project, or a library: works on, and a runtime below it refuses to load
rather than run:

```clojure
{:paths ["src"]
 :jolt/min-version "0.8.0"}
```

Not every breaking change is visible at the call site. `jolt.ffi/write`'s argument order moved in 0.8.0, and
the old and new spellings are both integers, so an older runtime writes to the wrong place and
reports nothing. That is the shape of failure a declared floor turns into a message: though not that
particular one, which no floor can catch; see [What a floor cannot do](#what_a_floor_cannot_do) below.

A **library** is the natural declarer. It knows which Jolt its FFI bindings or host shims need, and the
application pulling it in does not. The floor is read from every dependency's `deps.edn` as well as the
project's, and an unmet one names what is needed, what is running, and which dependency asked. Where
several floors go unmet, the newest is the one reported.

### What a floor cannot do

The key is honoured by the Jolt that **reads** it, so it protects from 0.8.0 onward and not before: an
older Jolt ignores it, as it ignores every key it does not know.

That excludes 0.8.0's own breaking changes, including the `jolt.ffi/write` change above. `:jolt/min-version` landed in
the commit immediately after the one that moved those arguments, so the two sets do not overlap:
every runtime old enough to take the offset first is also too old to parse the key, and skips it. No
value of the floor closes that gap.

Declaring `:jolt/min-version "0.8.0"` on a project whose call sites use the new order therefore buys nothing on a 0.7.x
runtime, and what you get instead of a refusal is the untreated failure: a misdirected write, or a
namespace that fails to load. A test run under those conditions can drop whole namespaces and still
exit zero, which reads as a pass. **Pin the toolchain** if you need 0.7.x users to stop, rather than relying on
the floor.

What the floor does catch is every break of that shape from 0.8.0 on, where the runtime on both
sides of the change can read the key. Declaring it now is what makes the next one catchable.

### Runtimes that are never refused

A runtime that names no version is never refused: a source build answers `dev`, which reads as the
oldest possible version while in practice being the newest. `JOLT_SKIP_MIN_VERSION=1` runs anyway, for a released
runtime whose version string understates what it carries.

## Host classes a library provides

A library that emulates JDK classes (jolt-lang/time's `DateTimeFormatter` and `ZoneId`, jolt-lang/crypto's
`MessageDigest` and `Mac`) declares them under `:jolt/provides`, keyed by the namespace whose load installs them:

```clojure
{:paths ["src"]
 :jolt/provides {jolt.crypto ["java.security.MessageDigest"
                              "javax.crypto.Mac"
                              "javax.crypto.Cipher"]}}
```

A program reaches for `MessageDigest/getInstance` without requiring anything first, because on the JVM the class is
simply there. Jolt has no such class, so on the first reference it must load the library that
supplies one: before any of that library has loaded, which is why the library cannot register itself
as it loads and the mapping arrives as data instead. `jolt.deps` collects every dependency's declaration
through the same walk that collects `:jolt/native` and installs the table before user code compiles; on a
class miss the runtime loads the declared namespace once and retries. Names are fully qualified, and
the simple spelling is derived. Core declares only the classes it implements itself (the base
`java.time` value types, the `java.net` socket surface) and names no library.

A closer claim takes a class from a farther one, the same precedence `:jolt/native` specs follow: the
project's claim wins over any dependency's, and a library's over those of the libraries it depends on,
so an app can swap a library's shim for its own. Two unrelated libraries claiming one class, neither
depending on the other, is an error at resolve time naming both (whichever won would decide what
`java.sql.Connection` means for the whole program). A claim on a class the runtime already implements is
dropped, and `JOLT_WARNINGS=1` reports it; to add to such a class, claim
[the members](#members_added_to_a_class_jolt_has) instead. Before 0.8.31 every second claim was refused, the project's included. A class nothing provides says so:

```
No dependency provides java.time.ZoneOffset — a concrete implementation of the
JDK classes must be provided. A library supplies one by declaring :jolt/provides
in its deps.edn (RFC 0014).
```

Before 0.8.1 the runtime carried that table itself, so a pin of jolt-lang/time or jolt-lang/crypto
older than their declarations (time before v0.0.8, crypto before v0.0.5) hits that message on the
first class use that used to autoload the library. Bump the pin; a project that requires `jolt.time` or
`jolt.crypto` itself before the first use is unaffected. An older Jolt ignores the key, so a library can
declare it without dropping 0.8.0 users. The design is [RFC 0014](/docs/rfc/0014-host-class-providers.html).

### Members added to a class Jolt has

A library can also add a method or a static to a class Jolt already ships, with
[`extend-class!`](/docs/host-interop.html#extending_a_class_jolt_already_shims). Naming that class never loads the
library, because the class is already there. Since 0.8.36 the library can claim the member, written
`Class#member`:

```clojure
{:paths ["src"]
 :jolt/provides {acme.zones ["java.util.TimeZone#getDisplayName"]}}
```

```clojure
(ns acme.zones
  (:require [jolt.host :as host]))

(host/extend-class! "java.util.TimeZone"
  {:methods {"getDisplayName" (fn [tz] (str "Zone " (.getID tz)))}})
```

A program that depends on the library can call the method without requiring anything:

```clojure
(.getDisplayName (java.util.TimeZone/getTimeZone "UTC"))   ;=> "Zone UTC"
```

The first call that finds no such member loads `acme.zones` and looks again. Static fields and static
methods are claimed the same way, by name, and one entry covers every arity. Class and member claims can
sit in the same vector.

- A claim only matters when the member is missing. If Jolt has the member, its own answer is used and the library
  is not loaded.
- A claimed member the library never registers ends in the usual "No matching field found" error.
- If the library throws while loading, the first call gets that error, and later calls say the library failed to load.
- The precedence above applies to each member: a closer claim wins, and two unrelated libraries claiming one
  member is an error at resolve time.
- `jolt build` includes the library when the code names a claimed static or calls any method with a claimed name. The
  receiver's class isn't known at that point, so a method of the same name on another class also pulls it in.

A Jolt older than 0.8.36 ignores these entries, so declaring them doesn't raise a library's minimum version. There,
the program has to require the library's namespace itself. The Gambit backend doesn't load providers on demand.

## Extra reader features

Jolt reads `#?()` against `#{:jolt :clj :default}`. A project can widen that set for the whole program:

```clojure
{:paths ["src"]
 :jolt/features [:bb]}
```

The use for this is a script ported from babashka whose `:bb` branches are the ones you want; Jolt
does not match `:bb` on its own, because a `:bb` branch is written for babashka's host model and
not Jolt's. See [Cljc Interop](/docs/cljc-interop.html#jolt_does_not_satisfy_bb).

The key is additive. It can add a key Jolt does not carry, never remove one, so `:clj` still reads
and a `:jolt` clause still wins over both. Only the project may declare it: the feature set decides
which branch every library in the program is read through, the same reason `:jolt/provides` refuses two
claims on one class.

## Native libraries

A library that binds C declares the shared objects it needs under `:jolt/native`, so `jolt.main` loads them
before the library's namespace runs and its `foreign-fn` bindings resolve. Each entry is a map (`{:name "sqlite3" :darwin ["libsqlite3.0.dylib" …] :linux ["libsqlite3.so.0" …]}`)
with optional `:optional true` (absence is fine, a feature-gated dep) and `:process true` (use the running process's
own symbols, e.g. libc sockets, no external file). A project inherits its dependencies' `:jolt/native`, but
a dependency's libraries are opened on the first require of one of its namespaces, not at startup,
unless its spec says `:eager true`. A spec can also name a `:build` task that produces a missing library;
see [Native interop](/docs/native-interop.html#when_the_libraries_load).

Two specs with the same `:name` are reconciled key by key rather than one replacing the other. The
resolved libraries are ordered so each one precedes the libraries it depends on, with the project
first, and the first spec to state a key wins it: the project over library A, A over the library B it
depends on. A `deps.local.edn` spec is closer still. That order is also the order of the source roots,
so a project that lists B ahead of A in `:deps` now gets A's roots first. See
[Native interop](/docs/native-interop.html#when_two_declarations_name_the_same_library) and
[deps.local.edn](/docs/building-and-deps.html#per-machine_overrides_with_deps.local.edn).

### Static vs dynamic linking

When you `jolt build`, a native lib is **statically linked** into the binary by default if the spec carries a `:static`
archive, so the executable calls the C code with no shared object present at runtime. Add `:static`
alongside the runtime candidates:

```clojure
{:name "sqlite3"
 :static {:archive "/opt/homebrew/lib/libsqlite3.a"}  ; or {:lib "sqlite3" :libdir "/usr/lib"}
 :darwin ["libsqlite3.0.dylib"]   ; still used by `run`/`repl` and by --dynamic
 :linux  ["libsqlite3.so.0"]}
```

`:static {:archive PATH}` force-loads the whole `.a` and is the reliable cross-platform form. `:static {:lib NAME :libdir DIR}` links `-lNAME`
(with a `-Bstatic` preference on Linux); on macOS, which has no `-Bstatic`, prefer the archive form. A
spec with no `:static` (or a build passed `--dynamic`, or `:jolt/build {:dynamic-natives true}`) loads the shared object dynamically at
startup via `load-shared-object`.

Static linking needs a C compiler (`cc`) on `PATH` at build time (plus the C libs the Chez
kernel links: lz4, zlib, ncurses). The distributed `jolt` bundles the Chez kernel, so it re-links
the launcher stub with the archive baked in; no external Chez, just `cc`. Without a `cc`, a
`:static` lib fails with a message pointing you to install one or pass `--dynamic`. Keep a `:darwin`/`:linux`
candidate on any `:static` spec so `run`/`repl` (which have no static binary) can still load it.

## Standalone binaries

`jolt build -m NS` compiles the app and every library into one executable (the runtime + compiler are baked
in). Resolved `:jolt/native` libs are statically linked in (or loaded at startup; see [Native libraries](#native_libraries)), so an FFI
app (sockets, SQLite) runs with no jolt or Chez on the path.

Output goes under the project's `target/`, cargo-style: `target/release/<project>` by default and with `--opt`, `target/debug/<project>`
with `--dev` (the `<name>.build` scratch dir sits beside it). `-o PATH` overrides: absolute as-is, relative
against the project dir. Paths resolve against the project (`JOLT_PWD`), not the CLI's cwd, since
`bin/jolt` runs from the jolt repo.

`:jolt/build {:embed ["resources" …]}` bakes those directories' files into the binary; `io/resource` serves them from the image with no
files on disk. Resources not embedded resolve at runtime against `JOLT_PWD` (or the cwd), so the
ship-the-binary-with-its-`resources/`-dir model also works. Files read through `io/file` (e.g. a `config.edn` a
config library loads) stay external by design; edit them without rebuilding.

The embedded boot ships as a prebuilt heap image (Chez's vfasl format), which is what makes a built
binary start in a fraction of the time it takes to load an equivalent fasl stream. `--boot` trades
that against binary size: `small` (or `JOLT_BOOT=small`, or `:jolt/build {:boot :small}`) keeps the image but gzip-compresses it
(about a third smaller than a plain boot and still faster to start), and `plain` (alias `--no-vfasl`)
drops the image entirely. See [The boot image](/docs/building-and-deps.html#the_boot_image).

A standalone build needs Chez's kernel dev files (`libkernel.a`, `scheme.h`) and a C compiler; `JOLT_CHEZ_CSV`
overrides the auto-detected `csv<ver>/<machine>` dir. `--opt` turns on the inference/flatten/scalar-replace
passes; the default `release` mode is const-fold only.

`--direct-link` (or `:jolt/build {:direct-link true}`) opts into a closed world: a call between the app's own functions binds to its
target directly, skipping the var lookup and generic dispatch a runtime call pays, at the cost of
runtime redefinition of those vars and `eval`/`load-string`. It's off by default, so ordinary builds
(including `release` and `--opt`) stay dynamically linked. A var marked `^:redef` or `^:dynamic` stays
indirect even under `--direct-link`, and calls into `clojure.core` stay indirect in every mode.

## Tree-shaking

`--closed-world` (or `:jolt/build {:closed-world true}`; `--tree-shake` and `:tree-shake true` are the older spellings, still accepted) ships only the
code reachable from `-main`. The build constructs one call graph spanning the app, every resolved
library, and the `clojure.core`/stdlib prelude, then keeps `-main`, every side-effecting top-level form (so
a `defmethod`/`defrecord`/protocol registration keeps its targets live), and everything reachable from
those, dropping the rest. A reference counts whether it's a call or a value (`#'x`, a fn passed to
`map`, a fn stored in a map): any reference keeps its target live, so nothing reachable is ever
dropped. Typical savings are 1-2 MB; behaviour is unchanged. (Dropping the compiler from a binary
that never compiles at run time is not this flag's doing: every build takes that verdict; see
[Building](/docs/building-and-deps.html).)

**It bails (keeps everything) when reachable code resolves a var by name at runtime** (`eval`, `resolve`, `ns-resolve`, `requiring-resolve`, `find-var`, `intern`, `ns-publics` and its siblings, `load-string`,
`load-file`, an image restore, a `require` whose argument is computed). A static call graph can't follow
a runtime `resolve`, so dropping anything would be unsound. The build prints which definitions forced
the bail, and ends with the `:jolt/tree-shake {:allow-dynamic […]}` line to paste when you can say why a site is dead (see
[Closed-world builds](/docs/building-and-deps.html#closed_world_builds_and_allow_dynamic)):

```
jolt build: tree-shake skipped (reachable code resolves vars at runtime):
  selmer.filters/generate-json -> clojure.core/resolve
  clojure.tools.logging/call-str -> clojure.core/ns-resolve
```

These are almost always libraries, not your code. `resolve` is how mature Clojure libraries implement
plugin systems and optional integrations (a logging backend chosen at runtime, a template filter
that lazily loads an optional dependency). On the JVM that costs nothing; in a closed-world binary
it defeats reachability. To make an app tree-shakeable, keep runtime resolution off the *reachable*
path: a backend that's fixed on jolt can be referenced directly rather than resolved (the jolt
`tools.logging` port dropped the JVM's dynamic factory selection for exactly this), and an optional
integration you don't use can be dropped or hard-wired. Unreached `resolve`-using code is shaken away
like anything else; only resolution on the live path triggers the bail.

The closed-world soundness model follows Stalin's dead-code analysis: in a program with no `eval`,
a definition is live iff it is referenced (called or as a value) from a root, transitively.

## Limitations

- Pure `clj`/`cljc` only: JVM interop, host classes, and unimplemented `clojure.core` corners fail.
  Coverage is per-function: a namespace can load with most functions working and a few not.
- Source only; compiled `.class` files in a git dep are ignored.
- git `:git/sha` must be a full SHA (`git fetch` can't resolve a short one).

## Stack traces

An uncaught error prints the message, the top-level source location, and a `trace:` backtrace whose
frames map to `ns/name (file:line)`:

```
Unhandled exception: Divide by zero
  trace:
    app.core/boom (src/app/core.clj:3)
    app.core/-main (src/app/core.clj:6)
```

`.printStackTrace` on a caught exception prints the same backtrace, under a `class: message` header, to stderr or to a
`PrintWriter`/`PrintStream` given as its argument.

Each line is the one **reached inside that frame**: where the innermost function threw, and where every frame above it
made its call, the same thing a JVM stack trace reports per frame.

Two sources of frames sit behind this. Chez's live continuation gives the exact call spine, but
tail-call optimization erases tail-called frames from it, and `-main` tail-calling a function that
throws is the ordinary shape, which leaves nothing at all. So a **tail-frame history** recovers them: each compiled
function records itself on entry into a bounded ring-of-rings buffer, which keeps the TCO-erased
frames (including the immediate error site) while a tight tail loop stays bounded and its non-tail
caller context survives.

The per-frame line rides along with it. The compiler sets the current line before each call, and a
function's entry records whatever line its *caller* was on. A frame's own line is therefore the one
recorded by the frame below it, and the innermost frame's is the live line at the throw. Because the
buffer is a history rather than a stack, frames from an earlier call that already returned can still
appear below the current ones; the innermost frames are the accurate part.

The history is **on by default when running from source**: `jolt run`, `-m`, `-M`, `-e`, and a `repl` or nREPL session. Set
`JOLT_TRACE=0`, or pass `--no-trace` as the **first** argument, to opt out:

```bash
jolt --no-trace run -m app.core
jolt --no-trace -M:run
JOLT_TRACE=0 jolt -m app.core      # the same switch
```

The variable and the option go through one test, so they turn off exactly the same things. An untraced run also gets
[guarded inlining](/docs/performance-idioms.html#run_untraced_when_calls_dominate): small fns are spliced into their callers, which
a traced run cannot do because every call has to leave its own frame for the report.

Because the recording is baked in when a function is compiled, it covers code compiled at runtime,
which is your own namespaces; `clojure.core` ships precompiled and carries none. That is also why a
workload doing real work per call measures the same either way, while code that is almost nothing
but user-level calls pays for it; a `fib` microbenchmark runs about 7x slower, and that is the
case to turn tracing off for. In a live REPL session only code compiled *since* the session started is
traced, so reload a namespace to trace code loaded before it (an app's initial `-M:run` load, say,
before its nREPL started).

With the history off, each spliced call checks that the var still holds the function its body came from, and falls back
to the real call otherwise, so a redefinition, `with-redefs` or `alter-var-root` behaves exactly as before. The cost is
in the trace: a spliced function has no frame of its own, so an exception thrown inside it reports its caller's frame
instead, much as tail-call optimization erases a tail-called frame. Set `JOLT_GUARDED_INLINE=0` to keep tracing off but leave every call a call.

A `jolt build` binary has no runtime switch: whether it is traced is decided when it is built. By default the build bakes
in a cheaper form of the history (a store at native-call and throw sites, with each site carrying its own line), so a
deployed binary's report still names the frames tail calls erased. `jolt build --no-trace`, deps.edn
`:jolt/build {:trace false}`, or `JOLT_TRACE=0` in the build's environment produces an untraced binary, whose traces come
from the live continuation and the AOT source map alone.

## Conformance

The known-working libraries (see [libraries.md](/docs/libraries.html)) and the [examples](https://github.com/jolt-lang/examples) exercise real pure-`cljc` git libraries
end to end: resolving them from git, loading their namespaces, and running sample calls. A library
fails when it relies on something Jolt doesn't provide: JVM interop, or a regex feature like Unicode
property classes (`\p{…}`).
