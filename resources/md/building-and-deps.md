# Building and dependencies

How to run Jolt from source and how to pull Clojure libraries into a project.

## Running

```bash
git clone https://github.com/jolt-lang/jolt.git
cd jolt
git submodule update --init   # vendor/sci (used by the SCI bootstrap tests)
make seed                     # once: patched Chez + the bootstrap seed
bin/jolt -e '(println "hello")'
```

`bin/jolt` (`host/chez/cli.ss`) loads the bootstrap seed (`host/chez/seed/{prelude,image}.ss`) plus the spine and
compiles+evals on Chez (read → analyze → IR → emit → eval). The seed is generated, not checked in: `make seed`
fetches the pinned stage0 seed (`host/chez/stage0.lock`, checked against its sha256) and runs
`host/chez/bootstrap.ss` from it until a pass reproduces its input. The
whole `.clj` standard library (`clojure.string`/`set`/`walk`/`edn`/`pprint`/…) and `clojure.core` are part of
the overlay, so they're always available.

`bin/jolt` is both the runtime (REPL, file/expr runner) and the dependency front-end (`deps.edn`
resolution, see below). A run with no `deps.edn` never touches the resolver.

After changing a seed source (the reader (`host/chez/reader.ss`), the analyzer/IR/backend
(`jolt-core/jolt/*.clj`), or the `clojure.core` overlay (`jolt-core/clojure/core/*.clj`)) the seed has to be
re-minted. Every make target that loads it does that first: `make seed` compares a hash of the seed's inputs
with `host/chez/seed/.stamp` and re-mints from the current seed when they differ. A direct `bin/jolt` doesn't
check, so run `make seed` (or `make remint`, which forces it) before trying an edit that way. `make selfhost`
rebuilds from stage0 and checks that it reaches the same seed.

## How namespaces are found

`(require ...)` resolves a namespace to a file by searching an ordered list of source roots (the stdlib
first, then any extra roots), trying `<ns>.clj` then `<ns>.cljc` (dots become directories, dashes become
underscores). Extra roots come from:

- `JOLT_PATH`: a colon-separated list of directories (like a classpath), applied at runtime;
- the `:paths` option to `init` when embedding Jolt as a library.

If a namespace isn't found on any root, the loader falls back to the stdlib in the overlay; that's
how `clojure.string` and friends resolve when you run outside the source tree.

So you can point Jolt at a directory of Clojure source with no deps machinery at all:

```bash
JOLT_PATH=/path/to/lib/src jolt run myfile.clj
```

## Dependencies via deps.edn

`jolt` reads a `deps.edn` in the current directory, fetches its dependencies, and prepends the
resolved source directories to the source roots for the run. The CLI commands (`jolt.deps` + `jolt.main`):

```bash
jolt run -m NS [args]      # resolve deps.edn, load NS, call its -main
jolt run FILE              # resolve deps.edn, load a Clojure file
jolt FILE [args]           # the same with `run` left out — so a file whose
                           # first line is `#!/usr/bin/env jolt` is a script
jolt -f FILE [args]        # load FILE even when its name is a command or task
jolt script FILE [args]    # like run, compiling each fn on its first call
jolt script -m NS [args]   # (see "Load a large project lazily")
jolt -M:alias [args]       # run the alias's :main-opts
jolt -A:alias [args]       # add the alias's paths/deps, then run the rest
jolt -X:alias [k v ...]    # call the alias's :exec-fn with :exec-args
jolt -T:alias [k v ...]    # like -X, with the project's paths/deps replaced
jolt -Sdeps '<edn>' ...    # merge an extra deps.edn map, then run the rest
jolt repl                  # start a line REPL (project deps + native libs loaded)
jolt nrepl-server [port]   # start an nREPL server (default 7888) for editors
jolt path                  # print the resolved source roots (':'-joined)
jolt <task>                # run a deps.edn :tasks entry
```

### Inspecting a resolution

The report options answer something about the project and run nothing. Each takes the aliases around
it, so `-A:test -Spath` and `-Spath -M:test` both report on the resolution that run would use:

```bash
jolt -Spath                # the resolved source roots (':'-joined)
jolt -Stree                # the dependency tree, tools.deps format
jolt -Sgraph               # the dependency tree as an indented graph
jolt -Soutdated            # the same graph, marking available updates
jolt -Strace               # write the dependency expansion to trace.edn
jolt -Sdescribe            # the environment as an edn map
jolt -P                    # fetch every dependency, then stop
```

`-Stree` and `-Sgraph` answer different questions about the same resolution. `-Stree` prints what
`clojure -Stree` prints: the expansion trace, where every candidate appears and the ones that lost are marked
`X` with the reason:

```text
org.clojure/data.json 2.4.0
rewrite-clj/rewrite-clj 1.1.47
  X org.clojure/tools.reader 1.3.6 :use-top
org.clojure/tools.reader 1.3.6
```

That tells you how the resolution got where it did. `-Sgraph` answers the other question (what does
this program actually depend on) over the edges that were selected. A library reached through two
parents is expanded once and marked `(already shown)` after that, and a coordinate that reaches itself is
marked `(cycle)`, so a wide graph stays readable:

```text
├── org.clojure/data.json 2.4.0
├── org.clojure/tools.reader 1.3.6
└── rewrite-clj/rewrite-clj 1.1.47
    └── org.clojure/tools.reader 1.3.6 (already shown)
```

`-Soutdated` renders that same graph and appends `-> VERSION` to every Maven library with a newer release
available:

```text
├── org.clojure/data.json 2.4.0 -> 2.5.2
└── rewrite-clj/rewrite-clj 1.1.47 -> 1.2.57
    └── org.clojure/tools.reader 1.3.6 -> 1.6.0
```

It is a separate option rather than a flag on `-Sgraph` because it is the only one that goes to the
network. It asks each library's repositories for their metadata, which costs a round-trip apiece,
while `-Sgraph` reads the resolution jolt already has. A lookup that fails warns on stderr and leaves
that library unmarked rather than failing the report, so one unreachable repository does not cost
you the rest of it. `:git/url` and `:local/root` coordinates are printed but have no newer version to report,
and the `org.clojure/clojure` branch is left out of both graphs.

Example `deps.edn`:

```clojure
{:paths ["src"]
 :deps {weavejester/medley {:git/url "https://github.com/weavejester/medley"
                            :git/sha "<full-sha>"}
        my/helpers          {:local/root "../helpers"}}}
```

```bash
jolt run -m myapp.main
```

### Running against a recorded classpath

`-Scp` runs the rest of the command line against the source roots you give it (`:`-joined) and expands no
dependencies, so a classpath recorded with `-Spath` can drive a run offline:

```bash
$ jolt -Spath
./src:./../lib/src
$ jolt -Scp "./src:./../lib/src" run -m app.main
```

The project's `deps.edn` is still read for aliases, `:main-opts` and tasks. Each library's declarations are read
too: the nearest `deps.edn` at or above a given root contributes its `:jolt/native` libraries, `:jolt/provides`
classes, `:jolt/min-version`, `:jolt/tree-shake` `:allow-dynamic` and `:deps/prep-lib`, when its `:paths` name that
root, as it would in a resolved run. A library whose `:jolt/min-version` the running jolt doesn't meet is refused
under `-Scp` the same way:

```bash
$ jolt -Scp "src:../lib/src" run -m app.main
Unhandled exception: this project needs jolt 99.0.0 or newer, and this is v0.8.32 (required by my/lib). ...
```

Each library's `:deps` still say which of the other roots' libraries it depends on (a `:local/root` by directory,
a git or Maven coordinate by the lib and version in its checkout path), so a `:jolt/provides` claim overrides one
from a library it depends on, as in a resolved run. Nothing is fetched.

### deps.edn keys at a glance

Every top-level key Jolt reads, and where each is covered in full:

| key | what it does |
| --- | --- |
| `:paths` | source directories for the project itself (default `["src"]`) |
| `:deps` | dependency coordinates (git, local, or Maven; [below](#what%27s_supported)) |
| `:aliases` | named argument maps selected with `-A`/`-M`/`-X`/`-T` ([below](#what%27s_supported)) |
| `:tasks` | named shell commands or Jolt invocations, run as `jolt <task>` ([below](#what%27s_supported)) |
| `:mvn/repos` | extra Maven repositories, consulted after Clojars and Central |
| `:mvn/local-repo` | relocate the local Maven repository (default `~/.m2/repository`) |
| `:jolt/native` | shared libraries a project or library needs, loaded before its code ([Native interop](/docs/native-interop.html)) |
| `:jolt/build` | `jolt build` options (`:opt`, `:direct-link`, `:closed-world`, `:boot`, `:jit`, `:eager`, `:lazy-ns`, `:embed`, `:exclude-resources`, `:dynamic-natives`; [below](#deps.edn_build_options)) |
| `:nrepl/middleware` | nREPL middleware a library contributes ([REPL-driven development](/docs/repl-driven-development.html)) |

A user-level `deps.edn` (`$CLJ_CONFIG`, else `$XDG_CONFIG_HOME/clojure`, else `~/.clojure`) is merged underneath the project's, and
`-Sdeps '{…}'` merges a map on top of both, the same chain tools.deps uses. `JOLT_NO_USER_DEPS=1` skips the user file.

`:deps/prep-lib` is recognized but not run: Jolt has no prep step, so a dependency declaring one is named in
a warning rather than silently contributing a half-built source root. A native library that has to
be compiled names its build task in its `:jolt/native` spec (`:build`), which Jolt does run; see [Native interop](/docs/native-interop.html#building_it_for_the_projects_that_use_it).

### Per-machine overrides with deps.local.edn

A `deps.local.edn` beside the project's `deps.edn` holds settings for this checkout only: where a
native library lives on this machine, a `:local/root` checkout of a dependency you are working on, an
extra alias or task. It merges over `deps.edn` the way `deps.edn` merges over the user file, so the
full chain is user file, project `deps.edn`, `deps.local.edn`, then `-Sdeps`. Keep it out of version
control; it is the file a [`jolt.configure`](/docs/native-interop.html#finding_libraries_on_this_machine)
task writes.

```clojure
;; deps.local.edn
{:deps {my/helpers {:local/root "../helpers"}}
 :jolt/native [{:name "sqlite3" :linux ["/opt/sqlite/lib/libsqlite3.so.0"]}]}
```

Its `:jolt/native` specs are not merged as a vector (that would replace the project's list). Each one
overrides, key by key, the spec of the same `:name` that the project or any dependency declares. The
spec above changes only the Linux path of `sqlite3`: its other platforms, its `:static` archive and its
`:build` task stay as declared, and a dependency's library still loads on the first require of that
dependency rather than at startup. A spec naming a library nobody declares adds it as the project's
own. A relative path in the file resolves against the directory the file is in.

`$JOLT_DEPS_LOCAL` names a different file, relative to the project directory unless it is absolute.
If the file it names does not exist, jolt warns and carries on without one. `-Srepro` leaves
`deps.local.edn` out along with the user file (`JOLT_NO_USER_DEPS=1` skips only the user file).
`-Sdescribe` shows the file under `:config-local` (and in `:config-files` when it exists), and
`-Sverbose` prints it as `local_deps`; both say `nil` / `(skipped)` under `-Srepro`.

### What's supported

- **git deps**: `{:git/url … :git/sha …}` with a full SHA, or `{:git/tag "v1.2" :git/sha "abc1234"}` where the tag resolves to its commit and the short
  SHA is verified as a prefix of it. An optional `:deps/root` selects a subdirectory. `:git/url` may be
  omitted when the lib name encodes a host: `io.github.OWNER/REPO`, `io.gitlab.…`, `io.bitbucket.…`, `ht.sr.~OWNER`. Transitive deps from
  each dependency's own `deps.edn` are resolved too.
- **local deps**: `{:local/root "../path"}`. The path may also be a `.jar`, which is extracted and used as a source root,
  its POM supplying transitive deps.
- **Maven deps**: `{:mvn/version "…"}`. A Clojure library's JAR carries its `.clj`/`.cljc` source, so the coordinate
  resolves by fetching the JAR (Clojars, then Maven Central, then any `:mvn/repos` you declare) and using
  its extracted source as a root; the POM supplies transitive deps. JARs live in the standard `~/.m2/repository`,
  shared with the JVM toolchain in both directions (`:mvn/local-repo` in `deps.edn` relocates it, `JOLT_LOCAL_REPO` overrides
  from the environment). A pure-Java JAR has no source to run and contributes nothing.
- **exclusions and version conflicts**: `:exclusions [some/lib]` on a coordinate prunes that dependency's subtree. When two dependencies want
  different versions of the same library, the newest wins (Maven versions compare by the usual
  ComparableVersion rules; git coordinates by commit ancestry), and a top-level coordinate always pins
  regardless of what transitive deps ask for.
- The project's own `:paths` (default `["src"]`) are included.
- **aliases**: selected with `-A:dev` (or several: `-A:dev:test`), combining with the same rules as tools.deps:

  | key | effect |
  | --- | --- |
  | `:extra-paths` / `:extra-deps` | added to the project's, accumulating across selected aliases |
  | `:replace-paths` / `:replace-deps` | used *instead of* the project's (`:paths`/`:deps` are accepted as the legacy spellings) |
  | `:override-deps` | pins a library's coordinate wherever it appears, including transitively |
  | `:default-deps` | supplies a coordinate where a dependency left one out |
  | `:main-opts` | last-wins across selected aliases; run with `-M:alias` |
  | `:exec-fn` / `:exec-args` | the function `-X:alias` calls and the map it receives |
  | `:ns-default` / `:ns-aliases` | qualify an unqualified or aliased `:exec-fn` symbol |

  Selecting an alias that isn't declared is an error rather than a silent no-op.
- **tasks**: `:tasks {clean "rm -rf target" test {:main-opts ["-m" "…"]}}`. A string task is a shell command; a map task runs jolt with its `:main-opts`. Run one
  with `jolt <taskname>`.

`deps.edn` files merge like tools.deps: a user-level file (`$CLJ_CONFIG`, else `$XDG_CONFIG_HOME/clojure`, else `~/.clojure`) sits
under the project's, and `-Sdeps '{…}'` merges an extra map on top of both. Set `JOLT_NO_USER_DEPS=1` to ignore the user
file; useful when it holds JVM-only aliases.

Git clones land in a global, sha-immutable cache shared across projects: `$JOLT_GITLIBS`, else `~/.jolt/gitlibs`.

### Running a function directly

`-X` calls a function with a single map argument, like `clj -X`:

```clojure
{:aliases {:build {:ns-default myapp.build
                   :exec-fn deploy
                   :exec-args {:env "staging"}}}}
```

```bash
jolt -X:build                       # (myapp.build/deploy {:env "staging"})
jolt -X:build :env '"prod"' :n 3    # k v pairs merge over :exec-args
jolt -X:build myapp.build/other     # an explicit ns/fn wins over :exec-fn
```

`-T` is the same, except the project's own `:paths` and `:deps` are replaced by the alias's, for
running a tool that shouldn't see your project's classpath.

### What's not

- **Pure `clj`/`cljc` only.** A library that needs the JVM (Java interop, host classes) or a `clojure.core` feature Jolt
  doesn't implement will fail to load or fail at a call. Coverage is per-function: a namespace can
  load with most functions working and a few not. This applies to Maven deps too; the JAR's Clojure
  source is what runs, and compiled `.class` files are ignored.

See [deps.edn internals](/docs/tools-deps.html) for the design rationale.

### Adding deps from a script

A single-file script can declare its dependencies inline with `jolt.deps/add-deps` (mirrors `babashka.deps/add-deps`) instead of a
`deps.edn`:

```clojure
(when (System/getProperty "jolt.version")
  ((requiring-resolve 'jolt.deps/add-deps)
   '{:deps {medley/medley {:mvn/version "1.4.0"}}}))

(ns main (:require [medley.core :as m]))
```

The `jolt.version` property guard makes the script portable: on jolt it's always set, elsewhere the form is
skipped; the same idiom babashka scripts use with `babashka.version`. See [Dependencies (jolt.deps)](/docs/api/deps.html) for the full API, and [Running a script](/docs/getting-started.html#running_a_script)
for shebang lines, arguments and exit codes.

## Building binaries

`jolt build` compiles a namespace and its dependencies into a standalone binary:

```bash
JOLT_PWD=/path/to/project jolt build -m my.app
```

The binary contains the runtime + app forms + native launcher, with no Jolt source or Chez install
needed on the target machine (a C compiler and Chez kernel dev files are needed at build time only).

### How AOT compilation works

`jolt build` does not bundle source or an interpreter. At build time each reachable namespace is taken
through the same `analyze → emit` pipeline the REPL uses, but the final `eval` is replaced by *accumulate-then-compile*: every
form is analyzed and emitted to Scheme, the emitted Scheme is concatenated into one program, and
that program is handed to Chez's native compiler and linked into a boot file embedded in the
executable. The result is compiled Chez native code (a fasl boot image + native launcher), not
Clojure source; at runtime there is nothing to read or recompile, and no source roots are consulted.
This is the same machinery `jolt` itself uses to bake its own runtime + compiler into the
distributed binary (that is why a built `jolt` boots in a fraction of a second instead of
recompiling its standard library every run).

The build pipeline runs four steps, in order:

1. **Assemble.** Starting from the entry namespace's `-main`, load the transitive `require` graph and
   collect every reachable top-level form, in dependency order, with its compile namespace. `--closed-world`
   (below) prunes unreachable forms in this step.
2. **Emit.** Run `analyze → emit` for each surviving form under the selected mode's optimization knobs (the
   `clojure.core` overlay prelude first, in tier order), emitting Scheme and concatenating it into a single
   program source. This step is *strict*: a form that fails to compile fails the build rather than being
   skipped.
3. **Inline the runtime.** Textually splice the compiler/stdlib runtime (the `cli.ss` load sequence, itself already
   cross-compiled) ahead of the emitted app forms, and append a launcher that calls the entry's
   `-main`.
4. **Compile and link.** Feed the emitted source to Chez's native compiler (`compile-file` → `make-boot-file`), convert the boot
   to Chez's vfasl format ([below](#the_boot_image)), embed the resulting boot as C bytes, and `cc`-link it against
   the Chez kernel (`libkernel.a`) into one self-contained executable. App libraries are baked in here, so
   the binary carries no on-disk source dependency. The runtime and each app namespace compile as
   separate units, which is what lets a rebuild reuse the ones that did not change ([below](#build_caches)).

Two consequences are worth knowing. First, an app that never reaches `eval`, `load-string`, `load-file`,
`compile`, an image restore, or a `require` whose argument the build cannot read ships *without* the
compiler image and boots from `petite.boot` alone: every build walks the program's call graph and takes
that verdict, whether or not it was asked to prune. A `require` the build can read (every `ns`
clause, every `(require 'a.b)`) is baked into the binary and no-ops at startup; `(require (symbol nm))`, a plugin loaded by
name, is a load from source at run time and keeps the compiler for it. Second, because the whole
program is visible at once, whole-program type inference runs across namespaces (field reads
specialize, protocol calls devirtualize), something the per-form REPL path can't do. The modes below
control how far that optimization goes.

The runtime half of the binary (`clojure.core`, the runtime, the loader) is compiled without Chez inspector
information in every mode. Nothing in a built binary reads it for those frames, and it was 57% of a
release binary. The app half keeps it in release (a frame's return-point source is what recovers
inlined frames and exact lines in an error report) and drops it under `--opt`.

### Build caches

A rebuild does not start from scratch. Three caches, all keyed on content, so a stale entry is never
served:

- **The AOT namespace cache** (`~/.jolt/aot-cache`, the one `jolt run` uses). The build loads the app before emitting it, and a
  namespace whose source is unchanged loads from its cached compiled form instead of being recompiled.
- **The runtime cache** (`~/.jolt/runtime-cache`). The runtime half of a binary is the same for every app a given jolt builds, so
  it is compiled and converted to vfasl once.
- **The unit cache** (`~/.jolt/build-cache`). Each app namespace is its own compile unit, cached on its emitted Scheme
  together with the compile settings and the jolt that built it. Editing one namespace recompiles that
  namespace, plus any other whose emitted code the edit changed (a caller of a function whose inferred
  type moved, say); the rest are copies. Units that do miss compile in parallel, in child processes of
  the running `jolt`.

A 231-namespace app went from 128s per build to 55s on a cold unit cache and 35-38s on a rebuild.
What remains of a rebuild is whole-program work that has to see every namespace: type inference and
emitting.

| variable | effect |
| --- | --- |
| `JOLT_BUILD_CACHE=0` | compile every unit, cache nothing |
| `JOLT_BUILD_CACHE_DIR` | where units are cached (default `~/.jolt/build-cache`) |
| `JOLT_BUILD_CACHE_MB` | the unit cache's size budget; the least recently used entries go first (default 2048) |
| `JOLT_BUILD_JOBS` | the most compile workers at once (default: the CPU count, at most 8); `1` compiles in the `jolt` process |
| `JOLT_RUNTIME_CACHE=0` | recompile the runtime half every build |
| `JOLT_BUILD_PROFILE=1` | print each build phase's time, including how many units were compiled |

On Windows, the `~` in these paths, and in `~/.m2` and the git cache, is `HOME` when it is set and not empty,
and otherwise the profile folder Windows reports (what `(System/getProperty "user.home")` answers). Before
0.8.32 an unset `HOME` put `.m2` and `.jolt` in the current directory, so each project grew its own copy.

Inlining (release and `--opt`) is bounded per top-level form: a form grows by at most 400 IR nodes
of spliced callee bodies, after which its remaining calls stay calls. A function that calls a
mid-size helper from hundreds of sites (a test full of `is` assertions) no longer multiplies into
megabytes of Scheme. `JOLT_INLINE_GROWTH=<nodes>` sets the bound at build time.

### The boot image

Since 0.8.5 the embedded boot ships in Chez's **vfasl** format. An ordinary boot is a fasl stream the
kernel walks object by object, allocating as it goes; a vfasl boot is a prebuilt image of what that
walk would have produced, loaded straight into the static generation. The load stops allocating and
the compaction that ends startup has far less to compact; together with no longer rebuilding the
embedded source into the heap on every run, that is what halved a built binary's startup in 0.8.5.

An image takes more room than the stream it replaces, so the default trades binary size for startup.
**`--boot`** chooses where on that trade to sit:

| `--boot` | boot image | for |
| --- | --- | --- |
| `fast` (default) | vfasl, LZ4-compressed | the fastest start |
| `small` | vfasl, gzip-compressed | the smallest binary that still loads as an image |
| `plain` | no vfasl | the pre-0.8.5 boot |

```bash
jolt build -m myapp.core --boot small
```

`JOLT_BOOT=small` in the environment and `:jolt/build {:boot :small}` in `deps.edn` do the same thing; the environment variable is the
one a CI job can set without editing the build command. `--no-vfasl` (with `JOLT_NO_VFASL=1` and `:jolt/build {:no-vfasl true}`) is an
alias for `--boot plain`.

Where more than one of them says something, the command line wins over `deps.edn`, which wins over the
environment, and within each of those the explicit `--boot` spelling wins over the `--no-vfasl` alias. A
blank environment variable reads as unset, so `JOLT_BOOT=` behaves as if it were not exported at all.

**For a mobile app, `small` is usually the one, not `plain`.** The size cost is mostly the compression codec's rather than vfasl's, so a gzip image is
smaller than the plain boot *and* still faster to start than one. Two apps, two machine types:
binary size and warm start, against the plain boot as the baseline:

| app / target | `plain` | `fast` | `small` |
| --- | --- | --- | --- |
| hello, host `ta6le` | 25,919,203 · 495 ms | +5.5% · 249 ms | **−35.7% · 429 ms** |
| build-app, host `ta6le` | 26,062,746 · 502 ms | +5.8% · 250 ms | **−35.5% · 434 ms** |
| hello, target `tpb64l` | 24,873,035 | +5.8% | **−38.1%** |

`plain` remains available because a target that cannot vfasl at all still needs it: not because it
is the size answer.

Measure your own app rather than quoting those ratios, because they are a property of what the image
holds rather than of the machine. The same three encodings applied to Chez's own boots, which carry
no jolt runtime, cost `fast` +37% and gain `small` only 3-4%, with `small` there *slower* than
`plain`.

#### The LZ4 entry ceiling

A Chez kernel cannot read back a large enough LZ4-compressed fasl entry: an integer overflow in its
length check, which jolt cannot patch, since the Chez it links against is the one on your machine.
It matters for boot images specifically: a vfasl entry is an image of a whole compile unit rather
than of one top-level form, and before builds split the app into one unit per namespace a large
enough program became a single oversized entry: for one release that produced a binary that built
cleanly and then died on startup.

Where the limit falls is undefined behaviour in the kernel, so it is not the same everywhere: 256
MiB on some platforms and 512 MiB on others, decided by what the C compiler did with an overflowed
multiplication. Builds re-encode at 256 MiB, the lower of the two, so nothing they leave on LZ4 can
fail to load. On a platform whose real limit is 512 MiB an image in between is re-encoded when it
did not have to be, which costs decompression speed and nothing else.

An over-ceiling image is re-encoded with gzip, which has no such limit, printing:

```
jolt build: note — the boot image is at or over Chez's LZ4 fasl ceiling;
  re-encoding it with gzip (slower to decompress, but it loads)
```

Nothing changes for an image under the ceiling. If you see that note, the binary is correct and
starts more slowly than it otherwise would: `--boot small` asks for the same encoding deliberately, and
`--boot plain` opts out of images entirely.

### Lazy namespace loading

Since 0.8.38, both `jolt run` and `jolt build` defer loading pure-definition namespaces until first
use by default, keeping startup fast when an invocation reaches only part of the program.

- **`jolt run` (AOT cache replay)**: cached namespaces whose top-level forms are pure definitions
  (no load-time side effects) are deferred on warm runs until one of their vars is dereferenced,
  resolved, or inspected via `ns-publics` / `ns-interns` / `ns-aliases`. Pass `--no-lazy-ns` (or
  `--eager-ns`, or set `JOLT_LAZY_NS=0`) to load all cached namespaces eagerly.
- **`jolt build` (lazy compiled units)**: pure-definition namespaces in the static require closure,
  `:include` namespaces, deferred class providers, and `:embed` resources are packed into a seekable
  blob inside the binary and loaded on first reference. Keep specific namespaces eager with
  `:jolt/build {:eager [my.ns ...]}` in `deps.edn`, or disable lazy units altogether with
  `--no-lazy-ns` / `--eager-ns` (or `:jolt/build {:lazy-ns false}`). Set `JOLT_DEBUG_LAZY_UNITS=1`
  at runtime to log each lazy unit as it loads.

### Build modes

Three modes control which optimization passes apply. A mode is selected by the CLI flag `--opt`,
`--dev`, or by the `:jolt/build {:opt true}` key in `deps.edn`; the default is `release`. CLI flags win over `deps.edn`.

| Mode | Release (default) | `--opt` / `{:opt true}` | `--dev` |
|------|-------------------|--------------------------|---------|
| const-fold | yes | yes | yes |
| numeric-annotate | yes | yes | yes |
| type inference (run-inference) | yes | yes | - |
| record-shape + protocol-method caches | yes | yes | - |
| app defs direct-linked, inline + scalar-replace fixpoint | yes | yes | - |
| Chez inspector information in the app half | yes | - | yes |

Release and `--opt` emit the same code; `--opt` only drops the app half's inspector information
(smaller, and an error report then places a frame on its `defn` line rather than the exact call
site).

#### Redefinition in built binaries

`with-redefs`, `alter-var-root` and `intern` reach every call in a built binary, in `release` and `--opt`
builds as well as `--dev`. Before typing or inlining anything, the build finds the vars the program gives
another root — and when such a call receives a var it cannot name statically, or the program runs code the
build cannot see (`eval`, `load-string`), any var taken as a value (`#'f`) or resolved by a literal name too.
Those vars are called plainly through their root and are neither inlined nor assumed by type inference,
protocol devirtualization, or record constructor lowering. Every other var keeps direct linking, inlining
and full inference.

Redefining a `defrecord` or `deftype` factory with `(defn ->Name …)` after the type definition is also what
a built binary calls. `clojure.core` itself is direct-linked in every mode (a core->core call applies the
callee's binding directly, as it does on the JVM), and stays redefinable: a `def`, `alter-var-root` or
`with-redefs` of a core fn writes through to the binding its callers apply.

`^:redef` and `^:dynamic` still opt a var out explicitly (for example when code loaded at runtime will
replace it). `--no-direct-link` keeps every app var indirect at runtime, giving up the inline +
scalar-replace fixpoint and turning `jolt build`'s whole-program call checks into warnings.

Three modes, then: `--dev` / `--no-direct-link` (every app var indirect), the default (app defs
direct-linked except those the program can replace, `^:redef` or `^:dynamic`), and `--closed-world` (below),
which also prunes every def `-main` cannot reach.

`--dev` produces a debug binary under `target/debug/` (const-fold + numeric annotate only), typically used
during development for faster build times.

### Closed-world builds and `:allow-dynamic`

`--closed-world` (`--tree-shake` is the older spelling, still accepted) walks the call graph across your app, its
libraries and `clojure.core`, drops everything unreachable from `-main`, and typically removes 1-2 MB. It
stays sound by bailing out (keeping everything, and naming the def responsible) when reachable code
resolves vars by name at run time (`eval`, `resolve`, `ns-resolve`, `requiring-resolve`, `ns-publics`, an image restore, a
`require` whose argument the build cannot read).

When the site it names is dead in a built binary and you can say why (spec's `res` only qualifies
a symbol for a description, spec.gen's `dynaload` sits behind a `delay` nothing forces) a `deps.edn` can
vouch for it and the shake proceeds past it, keeping nothing extra:

```clojure
:jolt/tree-shake {:allow-dynamic [clojure.spec.alpha/res
                                  clojure.spec.gen.alpha/dynaload]}
```

The key is read from the app's `deps.edn`, the user-level one, `-Sdeps`, and every library's, and the
lists union, so a library ships its list once for every app that uses it. The bail message ends with
the exact line to paste for the sites that remain; paste what it prints, because the def to name is
the one the lookup ended up in after inlining, which may be the caller of the fn that wrote it.

A vouch covers a *resolution* the graph cannot follow (`resolve`, `ns-publics`, `requiring-resolve`), and only that. A def
that runs the compiler (`eval`, `load-string`, an image restore, a computed `require`) bails whatever the
list says, because the compiler image is direct-linked against the whole of `clojure.core` and cannot run
over a pruned one. Vouching wrongly does not fail the build. It moves the failure into the binary,
where the lookup sees only what the shake kept: a `resolve` of a def the shake dropped answers `nil`
where the unshaken binary answers the var, silently. Name a site only when you can say why it is
dead.

### Signable binaries

A self-contained jolt's default executable output has most of its bytes outside its own
Mach-O/PE/ELF image: the boot is appended as raw data past the end of the launcher. That is fast to
produce, but a strict signature check (`codesign --verify --strict` on macOS) correctly refuses it, since nothing in the
file's structure describes the trailing data. `--signable` builds a structurally complete executable
instead, one a strict check accepts:

```bash
JOLT_PWD=/path/to/project jolt build -m my.app --signable
```

The flag forces the cc-linked build path. A self-contained jolt (the distributed binary, which
embeds the Chez boots, `scheme.h` and `libkernel.a`) compiles in process and needs only a C compiler at build
time (`JOLT_CC`, or `cc` on `PATH`; on macOS, `xcode-select --install`). A jolt without the embedded kernel, such
as a dev build from a source checkout, still spawns an external Chez install for the compile and
behaves as before.

`--library` output is always structurally complete, and a `--target` cross-compile already takes this path,
so the flag affects neither.

Signed with macOS's hardened runtime, which notarization asks for, the app needs the
`com.apple.security.cs.allow-jit` entitlement. jolt's code sits in memory of the kind that entitlement
allows, and without it the app dies as it starts:

```bash
codesign -s "$IDENTITY" --options runtime --entitlements entitlements.plist my-app
```

### Native regions and `--jit`

A program with [native regions](/docs/native-regions.html) has them compiled by the C compiler and linked
in. `--jit` also links in MIR, the compiler `jolt run` uses for regions, so the binary can make
regions while it runs (`jolt.native/native-fn`):

```bash
jolt build -m my.app --jit
```

Without a C compiler the build links MIR in for the regions the program already has, and warns that
they will be slower. `--no-jit` makes that build fail. In `deps.edn` these are `:jolt/build {:jit true}`
and `{:jit false}`. [Regions in a built binary](/docs/native-regions.html#regions_in_a_built_binary) has
the details.

### Profile-guided builds

A profile-guided build is two builds with runs of the program in between. The first, with `--profile-gen`,
counts how often every basic block of the app and of the runtime runs. The second, with `--profile-use`,
compiles the same sources with those counts, so Chez lays each function's hot blocks out first and
gives their variables the registers.

```bash
jolt build -m my.app -o target/my-app-gen --profile-gen
./target/my-app-gen < workload-1      # writes my-app-gen-PID.jpd
./target/my-app-gen < workload-2
jolt build -m my.app -o target/my-app --profile-use my-app-gen-*.jpd
```

- Each run writes its counts as it exits, to `NAME-PID.jpd` in the directory it ran in, or to `$JOLT_PROFILE_DATA`. Give
  `--profile-use` every run's file, and runs that exercise different paths are averaged.
- The profile fits only the code it was taken from. If a namespace changes, `--profile-use` fails and names
  it; run `--profile-gen` again. A profile from a release build does not fit an `--opt` build, and the build
  says so.
- Profiled and plain units never share a cache entry. A `--profile-use` build compiles more than a plain
  one: loading the runtime's block data takes Chez about 20 seconds, and the result is cached for the
  next build with the same profile.
- A `--profile-gen` binary runs slower than a plain one and starts slower, since it boots without the vfasl
  image. Use it for the runs and nothing else.
- Profile-guided builds compile in process, so they are available for executables built for the
  machine you are on: not with `--library`, `--target` or `--dev`.

Block-level profiles usually buy a few percent. Measure your own program before and after.

### Typed arithmetic and inference

Numeric code compiles to raw Chez flonum/fixnum operations (`fl*`, `fx+`) when the compiler can
prove every operand's type. Three things prove types, in order of preference:

1. **Inference.** Whole-program builds (`build`, or running a program with `-m`) infer types with no
   annotations: float literals and their arithmetic, `^double`/`^long` signatures across call sites,
   record fields whose every constructor site passes a flonum, protocol-method returns, and reduce/HOF
   accumulators all propagate. Most hot float code needs nothing else.
2. **`^double` / `^long` hints** on fn params, returns, loop bindings, and record fields. A hint is a contract enforced by
   coercion at the boundary: a `^double` param converts its argument on entry, a `^long` param is a
   fixnum promise; arithmetic on it raises on 61-bit overflow instead of promoting to bignum. Use
   `^long` only where overflow is impossible.
3. **`(double x)` / `(long x)` casts** where inference can't see (a value from I/O, an untyped map, a dynamic call). The cast
   keeps its full Clojure semantics (throws on non-numbers, `(long 1.5)` truncates) and types the result
   like a hint. Portable: the same code speeds up on the JVM.

Inference stays sound by widening: a conflicting, escaping, or unprovable type falls back to the
generic (boxed, correct) path, never a wrong answer. Interactive modes (`repl`, `-e`, `nrepl-server`)
skip whole-program passes so redefinition keeps working.

### deps.edn build options

The `:jolt/build` map in `deps.edn` accepts these keys:

- **`:opt true`**: build in optimized mode (like `--opt`)
- **`:direct-link true`**: closed-world direct linking (like `--direct-link`)
- **`:closed-world true`**: drop every def `-main` cannot reach, core included (like `--closed-world`); `:tree-shake true` is the older
  spelling
- **`:boot :fast|:small|:plain`**: how the boot image is encoded (like `--boot`) startup against binary size ([above](#the_boot_image)).
  `:no-vfasl true` is an alias for `:boot :plain`.
- **`:embed [dirs]`**: bake resource files into the binary so `io/resource` resolves with no files on disk
- **`:eager [ns ...]`**: keep named namespaces eager instead of packing them as lazy compiled units (since 0.8.38)
- **`:lazy-ns false`**: disable lazy compiled units and load every namespace eagerly at startup (like `--no-lazy-ns` / `--eager-ns`, since 0.8.38)
- **`:exclude-resources [globs]`**: leave dependency files out of the binary ([below](#leaving_dependency_files_out))
- **`:dynamic-natives true`**: load native shared objects at runtime instead of statically linking
- **`:trace false`**: build the binary without tail-frame tracing (like `--no-trace`, or `JOLT_TRACE=0` in the build's environment).
  A traced binary, the default, bakes a cheap frame history into the app so its error reports name the frames tail calls erased;
  an untraced one skips that cost and reports from the live stack alone. See [error traces](/docs/tools-deps.html#stack_traces).

Example:

```clojure
{:paths ["src"]
 :jolt/build {:opt true
              :direct-link true
              :closed-world true
              :embed ["resources"]}}
```

#### Leaving dependency files out

A built binary carries its dependencies' resources, the way an uberjar packs the classpath, so a
library that reads its own files at runtime still finds them. Compiled `.class` files and
ClojureScript sources are left out, since jolt loads neither. Anything else a dependency ships gets
baked in, including files no jolt program reads. ClojureScript externs are the usual case, and they
can be large: `com.widdindustries/cljs.java-time`, pulled in through tick, ships an 11 MB js-joda externs file.

`:exclude-resources` lists files to leave out. Each pattern is a glob matched against the path `io/resource` asks for:

| Pattern | Matches |
|---|---|
| `*` | any run of characters within one directory |
| `**` | any run of characters across directories (`**/` also matches the top level) |
| `?` | one character other than `/` |
| trailing `/` | everything under that directory |

```clojure
{:jolt/build {:exclude-resources ["**.ext.js"     ; ClojureScript externs
                                  "cljsjs/"]}}    ; a whole directory
```

An excluded file is gone from the binary, and `io/resource` answers `nil` for it, so exclude only what
nothing in the program reads. A `.js` file can be a resource the app serves, which is why jolt
doesn't skip `.js` on its own. Only the project's own `deps.edn` is read for this key, and it applies
to dependency files, not to the project's `:embed` dirs. A pattern that isn't a string fails the
build.
