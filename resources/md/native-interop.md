Jolt has no JVM, so it has no `java.*` to lean on for talking to the outside world. Instead it ships
a foreign-function interface (`jolt.ffi`) that binds C shared libraries directly. This is how the real
libraries work: the [db](https://github.com/jolt-lang/db) library binds `libsqlite3`/`libpq`, and the [http-client](https://github.com/jolt-lang/http-client) binds POSIX sockets,
OpenSSL, and zlib. This page is the guide for writing your own.

The FFI is a thin, explicit layer. You declare the library, bind each C function with its argument
and return types, and marshal memory by hand. There is no automatic struct introspection and no
garbage collection of foreign memory; you manage it, the way you would in C.

This page is about calling C code someone else wrote. To write a hot numeric loop in Clojure and have
jolt compile it to C for you, see [Native Regions (jolt.native)](/docs/api/native.html). A
region can also call C functions you declare with `defextern`, which link from a `:static` library
described [below](#static_vs_dynamic_linking_in_a_built_binary).

## Declaring the native library

A library names the shared objects it needs in its `deps.edn` under `:jolt/native`. Jolt opens them before the
code that binds them runs, so the bindings resolve. From the db library:

```clojure
:jolt/native [{:name "sqlite3"
               :darwin ["libsqlite3.0.dylib" "libsqlite3.dylib"]
               :linux  ["libsqlite3.so.0" "libsqlite3.so"]}
              {:name "pq"
               :darwin ["libpq.5.dylib" "libpq.dylib"]
               :linux  ["libpq.so.5" "libpq.so"]
               :optional true}]
```

Each entry is a map:

- `:name`: a human-readable label, used only in the "library not found" error.
- `:darwin` / `:linux` / `:windows`: per-platform candidates, a string or a vector tried in order. Jolt
  picks the key for the host OS (`os.name`) and loads the first candidate that resolves. List the
  versioned name first (`libsqlite3.so.0`), the bare name as a fallback.

A candidate is a **name** or a **path**, and the difference is a separator: the same line `dlopen`
    draws. `libsqlite3.so.0` is searched for on the loader path; `native/libfoo.so` is a path, resolved **relative to the project** (the
    directory holding `deps.edn`), not to wherever you happened to run `jolt` from. Absolute paths are
    used as given. A name is also tried beside the `deps.edn` that declared it first, and looked for
    further when nothing opens it (see [Where a bare filename is looked for](#where_a_bare_filename_is_looked_for)).
- `:optional true`: a missing library is skipped instead of erroring. Use it for feature-gated drivers (the
  db library makes Postgres optional). Check `(jolt.ffi/loaded? "libpq.so.5")` before using such a binding: from code in the
  library itself, since a dependency's libraries are opened only when one of its namespaces is
  required (see [When the libraries load](#when_the_libraries_load)).
- `:eager true`: open the library at startup even when it is a dependency's (see below). Use it when the C
  has to be there before any of the library's namespaces load, such as a shim another library links
  against.
- `:build "task"`: the name of a task in the library's own `deps.edn` that produces the declared file. When the
  file is missing, jolt runs the task in the library's root and loads the result (see [Shipping your own C](#shipping_your_own_c) below).
- `:process true`: bind symbols already in the running process (libc, POSIX) rather than loading a file. The
  http-client uses this for `socket`/`connect`/`send`/`recv`:
- `:pkg-config`, `:brew`, `:search`: hints for finding the library when the candidates do not open
  (see [Finding libraries on this machine](#finding_libraries_on_this_machine)). Jolt ignores them
  when a candidate loads.

### Where a bare filename is looked for

A candidate with no separator in it, like `"libcrypto.3.dylib"`, names a library rather than a place,
so jolt looks for it in three steps and stops at the first file that opens:

1. beside the `deps.edn` that declared the spec, so a project that builds or ships the library into
   its own folder gets that copy;
2. wherever the platform's loader finds it (`dlopen` / `LoadLibrary` search rules);
3. **autodiscovery**: the same places [`jolt.configure`](#finding_libraries_on_this_machine) searches,
   for that exact filename. Those are the spec's `:search` directories, its pkg-config libdirs, Homebrew's
   `opt/<formula>/lib`, `$JOLT_LIBRARY_PATH` and the platform's library-path variables, the dynamic
   linker's configured directories (`/etc/ld.so.conf` and its includes), the usual system directories,
   and last every Homebrew formula's `lib`, so `libcrypto.3.dylib` is found under `openssl@3`.

Discovery runs only after every candidate has failed, so a library that already loads costs nothing
more, and it reads files and directories itself without running pkg-config, ldconfig or brew. It
looks for the filename as written: a spec that names only `libsqlite3.so.9` does not pick up a
`libsqlite3.so.0` it finds. When it finds nothing, the missing-library error says so and points at
`deps.local.edn` and `jolt.configure`. `JOLT_NATIVE_DISCOVER=0` turns the third step off. A `:static`
spec is not discovered, and a binary from `jolt build` loads its candidates as before.

### When two declarations name the same library

The project, its dependencies and theirs can all declare the same library (by `:name`). Jolt
loads it once, and reconciles the specs **key by key**, closest first: the project's declaration
wins over library A's, and A's over that of the library B it depends on. A key the closer spec leaves
out is filled in from the farther one. So a project that adds only the `:windows` candidates a
dependency is missing writes just that:

```clojure
:jolt/native [{:name "sqlite3" :windows ["sqlite3.dll"]}]
```

and keeps the dependency's `:darwin` and `:linux` lists, its `:static` archive and its `:build` task.
A path keeps resolving against the `deps.edn` that wrote it, and each `:build` task still runs only
for the files its own `deps.edn` declares, never for a path the project pinned somewhere else.
A [`deps.local.edn`](/docs/building-and-deps.html#per-machine_overrides_with_deps.local.edn) is closer
than all of them.

Before 0.8.31 the closer spec replaced the farther one whole, so a project that pinned one platform's
path dropped the dependency's `:static` and `:build` with it.

### Finding libraries on this machine

A `deps.edn` names a library portably. Where the file actually is differs per machine: a Homebrew
prefix, a Nix store path, `/opt`, a distro's multiarch directory, a library built into `~/.local`.
`jolt.configure` finds it and records the path in the project's
[`deps.local.edn`](/docs/building-and-deps.html#per-machine_overrides_with_deps.local.edn), the way
`./configure` does for a C project. Add a task:

```clojure
:tasks {configure {:exec-fn jolt.configure/configure!}}
```

```
$ jolt run configure
jolt.configure: 2 native libraries on darwin
  sqlite3              found    /opt/homebrew/opt/sqlite3/lib/libsqlite3.dylib (brew)
  z                    present  (a declared candidate opens)
wrote /path/to/project/deps.local.edn
```

It looks at every `:jolt/native` library the project resolves to, its own and its dependencies',
and for each one whose declared candidates do not open it searches, in order:

1. the libdir (and any `-L` directories) of the library's pkg-config `.pc` file, found on
   `$PKG_CONFIG_PATH` and the usual prefixes;
2. Homebrew's `opt/<formula>/lib` (macOS);
3. the spec's `:search` directories;
4. `$JOLT_LIBRARY_PATH`, `$LD_LIBRARY_PATH` / `$DYLD_LIBRARY_PATH` / `$DYLD_FALLBACK_LIBRARY_PATH`,
   `$LIBRARY_PATH` (and `$PATH` on Windows), `~/.local/lib`, `~/.nix-profile/lib`, the common prefixes,
   the dynamic linker's configured directories, then the system directories;
5. every Homebrew formula's `lib`.

It reads all of this itself, without running pkg-config, ldconfig or brew, so it gives the same answer
in a container with none of them installed. In each directory it matches the platform's names for the
library (`libfoo.so`, `libfoo.so.1`, `libfoo.1.dylib`, `foo.dll`), preferring a filename the spec
already lists, then the unversioned name, then the soname over the fully versioned file it links to,
so an upgrade keeps the recorded path working. A file counts only if it opens, so a library built
for another architecture, or one whose own dependencies are missing, is passed over.

The found paths are written as specs that set only this platform's key, merged into whatever
`deps.local.edn` already holds:

```clojure
{:jolt/native
 [{:name "sqlite3",
   :darwin ["/opt/homebrew/opt/sqlite3/lib/libsqlite3.dylib"]}]}
```

A spec can steer the search:

| key | meaning | default |
| --- | --- | --- |
| `:pkg-config` | a package name, or a list of them | the `:name`, then `lib<name>` |
| `:brew` | a Homebrew formula, or a list of them | the `:name` |
| `:search` | a directory or a list of them, relative to the declaring `deps.edn` | none |

```clojure
{:name "crypto" :pkg-config "libcrypto" :brew "openssl@3"
 :darwin ["libcrypto.3.dylib"] :linux ["libcrypto.so.3"]}
```

Flags, after the task name:

| flag | effect |
| --- | --- |
| `LIB ...` | look only for these libraries (by `:name`) |
| `--all` | look for libraries whose declared candidates already open, too |
| `--dry-run`, `-n` | report what it finds without writing |
| `--no-verify` | take the first matching file without opening it (for a library you cannot load on this machine) |
| `--file PATH` | write somewhere other than the project's `deps.local.edn` (or `$JOLT_DEPS_LOCAL`) |
| `--dir PATH` | configure the project in another directory |

It exits 1 when a required library is still missing (an `:optional` one is reported, not fatal), so a
task chain stops there. `:process` specs, and `:static` specs that declare no shared object for this
platform, are skipped. `jolt -m jolt.configure` with the same flags works without a task.

The pieces are callable too:

```clojure
(require '[jolt.configure :as configure])

(configure/find-library "sqlite3")
;; => {:path "/opt/homebrew/opt/sqlite3/lib/libsqlite3.dylib", :via :brew}

(configure/find-library {:name "pq" :brew "libpq"} {:verify? false})

(configure/discover [{:name "sqlite3" :darwin ["libsqlite3.9.dylib"]}] {:only #{"sqlite3"}})
;; => ({:name "sqlite3", :optional false, :status :found,
;;      :path "/opt/homebrew/opt/sqlite3/lib/libsqlite3.dylib", :via :brew})

(configure/pkg-config "libcrypto")
;; => {:file "/opt/homebrew/lib/pkgconfig/libcrypto.pc", :version "3.5.0",
;;     :libdir "/opt/homebrew/Cellar/openssl@3/3.5.0/lib", :includedir "...",
;;     :cflags ["-I..."], :libs ["-L..." "-lcrypto"]}
```

`find-library` takes a spec or a library name and answers `{:path :via}` (`:via` is `:pkg-config`,
`:brew`, `:search` or `:system`) or `nil`. `discover` answers one map per spec with `:status`
`:found`, `:present` (a declared candidate already opens; skipped unless `:all?`) or `:missing`.
`pkg-config` answers what `pkg-config` would for a package, read from its `.pc` file, or `nil`.

### When the libraries load

The project's own `:jolt/native` libraries, `:process` specs and `:eager` specs are opened at startup. A
**dependency's** other libraries are opened the first time one of that dependency's namespaces is required,
just before that namespace's code runs. A program that never requires the dependency never opens its
libraries, so a web app whose dependency tree carries an OpenSSL binding does not load OpenSSL
unless it uses it.

What that means in practice:

- A missing library fails at that `require`, and the error names the library, the dependency and the
  namespace.
- `(ffi/loaded? …)` answers false for a dependency's library until one of its namespaces has been required.
  `ffi/find-symbol` likewise looks only at what is already loaded.
- If an app binds a dependency's C functions itself without requiring any of its namespaces, the
  first call of such a binding loads the pending dependency libraries and looks the symbol up again.
- A library the project ships that links against one a dependency provides needs that dependency's
  spec to be `:eager true`, or the project restates the spec in its own `:jolt/native`.

### Shipping your own C

A shim you compile yourself is a path candidate, so it can live beside the source it is built from:

```
my-project/
  deps.edn
  native/shim.c              ← the source
  native/libshim.dylib       ← the artifact, named by :jolt/native
```

The artifact is a build product, so a fresh checkout does not have one. Put the compile step in a
[task](/docs/tools-deps.html#tasks) and it travels with the project, no makefile or shell script beside it:

```clojure
{:jolt/native [{:name "shim"
                :darwin ["native/libshim.dylib"]
                :linux  ["native/libshim.so"]}]

 :tasks
 {:requires ([babashka.fs :as fs])
  :init (def lib (str "native/libshim."
                      (if (re-find #"^Mac" (System/getProperty "os.name")) "dylib" "so")))

  native
  {:doc "compile native/shim.c"
   :task (when (seq (fs/modified-since lib ["native/shim.c"]))
           (shell "cc" "-O2" "-fPIC" "-shared" "native/shim.c" "-o" lib)
           (println "built:" lib))}}}
```

```bash
jolt native      # compiles it
jolt run -m app  # loads it
```

Running a **task** does not require the project's own libraries to be present. It warns and carries
on, because the task may be the very thing that builds one. Every other command still refuses to
start without a required library, so a missing artifact never reaches your code as a confusing
binding error.

### Building it for the projects that use it

Add `:build` to the spec, naming the task that produces it, and the library works as a plain
dependency too:

```clojure
{:jolt/native [{:name "shim"
                :darwin ["native/libshim.dylib"]
                :linux  ["native/libshim.so"]
                :build  "native"}]
 :tasks {native {:doc "compile native/shim.c" :task ...}}}
```

`:build` is the name of a task in the library's **own** `deps.edn`. A project that depends on the
library needs nothing beyond the dependency:

```clojure
{:deps {io.github.me/shim {:git/sha "..."}}}
```

On first use the gitlib checkout under `~/.jolt/gitlibs` holds only the sources. When jolt finds the library's
declared file missing, it runs `jolt run native` in the library's root, prints one line to stderr saying what
it is building and where, and loads the result. Later runs find the file and build nothing. The
task's output goes to stderr, so it never mixes into the program's stdout.

- The task runs **at most once** per jolt process, however many specs name it.
- Two jolt processes that need the same build don't both run it. A lock in the library's root
  (`.jolt-native-build.lock`) makes the second one wait, then load what the first built.
- A failed build stops startup with an error that names the library, the task, the directory and the
  task's exit status. A task that exits 0 without producing the file is reported as such.
- `jolt build` runs the task too, for a missing dynamic library or a missing `:static` archive (except when
  cross-compiling with `--target`), so the binary gets the built artifact.
- `JOLT_NATIVE_BUILD=0` turns auto-building off. The missing-library error then names the task that would build
  the library.
- The **project's own** libraries are not auto-built when you run one of its tasks: that task may be the build
  itself, or one that shouldn't trigger it, like `clean`. A task that needs the library can `:depends` on
  the build task. Other commands (`jolt run`, `-M`, `jolt build`) build the project's own library the same
  way they build a dependency's.

The machine using the library needs whatever the task does: a C compiler, and any headers it
includes. Jolt 0.8.25 and earlier ignore `:build`, so adding it doesn't break their users; on those
the library still has to be built by hand.

When the library is used as a **dependency** (a git dep, say), its checkout holds only the sources, and
nobody runs `jolt native` in it. Name the task in the spec and jolt runs it for you:

```clojure
{:jolt/native [{:name "shim"
                :darwin ["native/libshim.dylib"]
                :linux  ["native/libshim.so"]
                :build  "native"}]
 ...}
```

When the declared file is missing, jolt runs `jolt run native` in the library's root (saying on stderr what it
is building), then loads the result. The task runs at most once per process, and a lock in the
library's root makes a second jolt process wait instead of building into the same checkout; a lock
left by a killed build is broken automatically. `jolt build` runs the task too, for a missing `:static`
archive or for a shared library the binary may load. `JOLT_NATIVE_BUILD=0` turns this off, and the missing-library
error then names the task that would build it. The project's own libraries are left to its tasks.

Pass the compiler its arguments **separately**, as above, rather than as one command string: no shell sees
them, so an ELF rpath keeps its literal `$ORIGIN` (a single string would have the shell expand it
away).

```clojure
:jolt/native [{:name "libc (POSIX sockets)" :process true}
              {:name "z"   :darwin ["libz.dylib"]      :linux ["libz.so.1" "libz.so"]}
              {:name "ssl" :darwin ["libssl.dylib"]     :linux ["libssl.so.3" "libssl.so"]}]
```

If you're binding outside a `deps.edn` project, call `(jolt.ffi/load-library "libsqlite3.dylib")` (or `(jolt.ffi/load-library)` with no argument for the
process's own symbols) before the first call.

### Which library serves a symbol

Declared natives are loaded privately and registered; a `defcfn` looks its C symbol up in the
registered libraries first (in load order) and falls back to the process-global namespace only when
none of them export it. Two properties follow. A system library that happens to export the same
names as your declared native (macOS ships BoringSSL system-wide with OpenSSL's `EVP_*` symbol set)
can never intercept your bindings. And a library may bind symbols that another *declared* dependency's
native provides (glimmer-gl binds GTK symbols declared by glimmer-gtk), since every declared native
participates in the lookup. Plain libc symbols need no declaration; they resolve through the process
fallback.

### Static vs dynamic linking in a built binary

When you `run`/`repl`, the candidates above are loaded dynamically; the `.so`/`.dylib` has to be
present on the machine. When you `jolt build`, you can instead **link the library statically into the binary**, so the executable calls the C
code with no shared object present at runtime. Add a `:static` archive to the spec:

```clojure
:jolt/native [{:name "sqlite3"
               :static {:archive "/opt/homebrew/lib/libsqlite3.a"}  ; baked into the binary
               :darwin ["libsqlite3.0.dylib" "libsqlite3.dylib"]     ; still used by run/repl
               :linux  ["libsqlite3.so.0" "libsqlite3.so"]}]
```

A spec with `:static` is **statically linked by default** on `jolt build`. `:static {:archive PATH}` force-loads the whole `.a` and is the reliable
cross-platform form; `:static {:lib NAME :libdir DIR}` links `-lNAME` (with a `-Bstatic` preference on Linux, where an archive
path is safer on macOS). Keep the `:darwin`/`:linux` candidates too; `run`/`repl` have no static
binary and still load the shared object, as does a build passed `--dynamic` (or `:jolt/build {:dynamic-natives true}`), which keeps
the runtime-load behavior for every lib.

Static linking needs a C compiler (`cc`) on `PATH` at build time; the distributed `jolt`
bundles the Chez kernel and re-links its launcher with the archive baked in, so no external Chez is
required, just `cc`. The *produced* binary needs nothing: drop it on a machine and it runs, calling
the statically-linked C code, with only the standard system libraries present. (Like Go's cgo or
Rust, building against a C library needs a C toolchain; running the result does not.)

## Binding a function

`defcfn` defines a named binding; `foreign-fn` produces an anonymous one. The shape is the same:

```clojure
(require '[jolt.ffi :as ffi])

(ffi/defcfn name "c_symbol" [arg-types...] return-type [:blocking])
```

From the db library's SQLite bindings:

```clojure
(ffi/defcfn sqlite3-open         "sqlite3_open"         [:string :pointer] :int)
(ffi/defcfn sqlite3-prepare      "sqlite3_prepare_v2"   [:pointer :string :int :pointer :pointer] :int)
(ffi/defcfn sqlite3-step         "sqlite3_step"         [:pointer] :int)
(ffi/defcfn sqlite3-column-text  "sqlite3_column_text"  [:pointer :int] :string)
(ffi/defcfn sqlite3-column-int64 "sqlite3_column_int64" [:pointer :int] :int64)
(ffi/defcfn sqlite3-bind-text    "sqlite3_bind_text"    [:pointer :int :string :int :iptr] :int)
```

Each defined function is an ordinary Clojure fn you call with Jolt values; arguments and the return
value are marshaled according to the declared types.

A function the library hands you only as a **pointer**, such as a callback slot in a struct it fills in, has no symbol to
bind. `ffi/pointer-fn` takes the same signature without the symbol and answers a fn whose first argument is the
function pointer:

```clojure
;; typedef bool (*write_fn)(void *userdata, const uint8_t *data, size_t n);
(def call-write (ffi/pointer-fn [:pointer :pointer :size_t] :bool))

(call-write (ffi/read writer :pointer 0)   ; the struct's write slot
            (ffi/read writer :pointer 8)   ; its userdata
            data n)
```

A NULL pointer raises `NullPointerException` rather than jumping to address zero. See
[Calling a C function pointer](/docs/api/ffi.html#calling_a_c_function_pointer).

### `:blocking`

A trailing `:blocking` marks a call that may wait (network I/O, a lock, a sleep). The http-client marks
every socket call:

```clojure
(ffi/defcfn c-connect "connect" [:int :pointer :int] :int :blocking)
(ffi/defcfn c-recv    "recv"    [:int :pointer :size_t :int] :ssize_t :blocking)
```

This matters for correctness as much as speed: without `:blocking`, a thread parked inside a foreign
call pins the garbage collector for every thread. With it, Jolt releases the collector while the
call waits. Mark anything that can block; leave pure, fast calls unmarked.

### `:&` (variadic C functions)

A `:&` marker inside the argtype vector declares a **variadic** C function (`fcntl`, `ioctl`, `open`)
and marks the boundary: the types before it are the fixed (named) parameters, the types after it are
the concrete variadic arguments the binding always passes. `:varargs` is Jolt's older spelling of the
same marker and still works. `fcntl` is `int fcntl(int fd, int cmd, ...)`, so a binding that passes flags to `F_SETFL` is:

```clojure
(ffi/defcfn c-fcntl "fcntl" [:int :int :& :int] :int)
(c-fcntl fd F-SETFL O-NONBLOCK)
```

This is not optional decoration. On Apple arm64 variadic arguments are passed on the stack, not in
registers; a fixed-arity binding to a variadic function compiles, runs, and silently hands the
callee garbage for every argument after the named ones. The marker makes Jolt emit the variadic
calling convention so the arguments land where the callee's `va_list` reads them. Since 0.8.38,
the compiler checks 21 common variadic libc functions (`ioctl`, `fcntl`, `open`, `snprintf`, and
friends) and warns during `jolt build` (or under `JOLT_CHECK=1`) when a binding passes extra
arguments without `:&` or puts `:&` at the wrong position.

Two shapes are rejected at compile time with an error naming the rule: the marker first (C requires
at least one named parameter) and the marker last: babashka.ffi's bare `:&`, where each call
infers its own tail, which a compiled `foreign-procedure` cannot do because its types are fixed before any call.
The tail belongs to the binding: bind one signature per tail shape. The marker does not combine with
`:blocking`. A call that passes **no** variadic arguments (`fcntl(fd, F_GETFL)`) may use a plain fixed-arity
binding: named arguments travel identically in both conventions.

## Types at the boundary

The argument and return types are keywords. The full set:

| Keyword | C type | Jolt value |
|---|---|---|
| `:int` `:uint` | `int` / `unsigned` | number |
| `:long` `:ulong` | `long` / `unsigned long` | number |
| `:int64` `:uint64` | 64-bit integer | number |
| `:size_t` `:ssize_t` | `size_t` / `ssize_t` | number |
| `:iptr` `:uptr` | pointer-sized integer | number (handy for `NULL` sentinels) |
| `:double` `:float` | `double` / `float` | `java.lang.Double` / `java.lang.Float` |
| `:char` | `char` | number (code point) |
| `:uint8` (`:u8`, `:byte`) | `unsigned char` | number 0-255 |
| `:int8` (`:i8`) `:int16` (`:short`) `:uint16` (`:ushort`) `:int32` `:uint32` | exact-width integer | number |
| `:bool` | `bool` / `_Bool` (one byte) | `true` / `false` |
| `:pointer` (`:void*`) | any pointer | number (machine address) |
| `:string` | `char *` | string (marshaled both ways) |
| `:void` | `void` | return ignored (nil) |

A `:bool` reads only the low byte C defines for a `_Bool`, so a callee that leaves garbage above it
still reads right; binding a `bool` function as `:int` does not. Going out, `nil` and `false`
send 0 and any other non-number sends 1. A number throws `IllegalArgumentException`: 0 is truthy in
Clojure, so a C-style `0` for false, or `(if on? 1 0)`, would otherwise send true without a word.

```clojure
(set-enabled! 0)
;; IllegalArgumentException: jolt.ffi: :bool got the number 0, and 0 is truthy, so pass true or false
```

Pass `true` or `false`, or the value whose truthiness you mean. This holds for call arguments,
`write` and layout fields, and the result of a foreign-callable bound to return `:bool`; since 0.8.31
code that passed `1` for true has to change too. As a struct field a `:bool` is one byte at one-byte
alignment, as in C.

A `:string` argument is copied to a NUL-terminated C string for the call; a `:string` return reads a
NUL-terminated C string back, decoding UTF-8 (falling back to Latin-1). Pointers are plain integers;
you pass them around, offset them, and hand them back to C.

## Memory and strings

Foreign memory is manual. Allocate, use, free; there is no finalizer. `alloc` hands back **zeroed**
memory, so a struct you only partly fill has no leftovers in the rest of it:

```clojure
(ffi/alloc arena n)         ; -> pointer; the arena releases it (see Arenas)
(ffi/alloc nbytes)          ; -> pointer (address); you must free it
(ffi/free ptr)              ; release an arena-less allocation
(ffi/sizeof :pointer)       ; size of a type, for laying out structs/out-params

(ffi/read  ptr type [offset])      ; read a typed value at ptr (+ optional byte offset)
(ffi/write ptr type value [offset]) ; write a typed value — VALUE before offset

(ffi/string->ptr s)         ; alloc a C string from s (free it yourself)
(ffi/ptr->string ptr)       ; read a NUL-terminated C string back

(ffi/read-array ptr n)      ; n bytes -> byte-array (binary-faithful)
(ffi/write-array ptr arr)   ; byte-array -> memory
(ffi/read-bytes ptr n)      ; n bytes -> string (UTF-8)
(ffi/write-bytes ptr s)     ; string's UTF-8 bytes -> memory

(ffi/null)  (ffi/null? p)   ; the null pointer, and the test
(ffi/loaded? name)          ; was a library loaded?
```

Rather than pairing each `alloc` with a `free` on every path out (including the one an exception
takes), bind it for a scope:

```clojure
(ffi/with-alloc [p 64] ...)             ; freed however the body ends
(ffi/with-out [pp :pointer] ...)        ; one scalar, for an out-parameter
(ffi/with-layout [p a-layout] ...)      ; one instance of a layout
(ffi/with-c-string [s "SELECT 1"] ...)  ; a NUL-terminated UTF-8 copy
(ffi/with-c-string-array [argv 2] ["a" "b"] ...)
```

Each returns the body's value, and frees exactly what it allocated; a handle C gave you is still
yours to close. The pointer is valid only inside the body.

### Out-parameters

C functions that "return" through a pointer argument are the common case. Allocate a cell, pass its
address, read it back. From the db library opening a connection (`sqlite3_open(path, &db)`):

```clojure
(defn open [path]
  (let [pp (ffi/alloc (ffi/sizeof :pointer))]   ; space for a db*
    (try
      (let [rc (sqlite3-open path pp)            ; C writes the handle into pp
            db (ffi/read pp :pointer)]           ; read it out
        (when-not (= rc SQLITE-OK)
          (throw (ex-info (str "sqlite open failed: " path) {:rc rc})))
        db)
      (finally (ffi/free pp)))))
```

or, with the allocation scoped:

```clojure
(defn open [path]
  (ffi/with-out [pp :pointer]
    (let [rc (sqlite3-open path pp)]
      (when-not (= rc SQLITE-OK)
        (throw (ex-info (str "sqlite open failed: " path) {:rc rc})))
      (ffi/read pp :pointer))))
```

### Structs by layout

Declare the struct and let Chez work out the ABI (size, alignment and every field offset) instead of
counting bytes:

```clojure
(def date (ffi/layout [:struct [[:year :int32] [:month :uint8] [:day :uint8]]]))

(ffi/layout-size date)          ; => 8, the padding included
(ffi/field-offset date :month)  ; => 4

(ffi/with-layout [p date]                  ; allocated and freed for the body
  (ffi/write-field p date :year 2026)
  (ffi/read-field p date :year))
```

Fields nest, and a nested field is reached by path:

```clojure
(def event (ffi/layout [:struct [[:tag :uint8]
                                 [:when [:struct [[:year :int32] [:month :uint8]]]]
                                 [:seq :uint16]]]))
(ffi/read-field p event [:when :year])
```

A struct passed or returned **by value** uses the same descriptor, wrapped in `[:by-value ...]`. An argument is a
pointer to storage you own; an aggregate-returning call takes a destination pointer first, writes
the result there and returns it:

```clojure
;; the descriptor is read at compile time, so write it out at the call
(ffi/defcfn score "date_score"
  [[:by-value [:struct [[:year :int32] [:month :uint8] [:day :uint8]]]]] :int64)

(ffi/defcfn make-date "make_date" [:int32 :uint8 :uint8]
  [:by-value [:struct [[:year :int32] [:month :uint8] [:day :uint8]]]])
```

A **fixed array** field is `[:array element-type count]` (babashka.ffi's order), and elements may themselves be arrays or structs.
Indices are integer components in the path, mixed in with the keywords:

```clojure
(def frame (ffi/layout [:struct [[:tag    :int32]
                                 [:matrix [:array [:array :double 3] 2]]
                                 [:events [:array [:struct [[:code  :int32]
                                                            [:frame :int32]]] 4]]]]))

(ffi/field-offset frame :matrix)          ; the array's base offset — the pointer C wants
(ffi/field-offset frame [:matrix 1 2])    ; one element
(ffi/field-offset frame [:events 2 :frame])
```

Indexed offsets come from the ABI's element stride rather than a stored entry per element, so a
large array is no more expensive to describe than a small one.

A **union** is `[:union [[field type] ...]]` anywhere a nested struct goes, sized and aligned the way the C compiler does
it. It carries no tag, so `read` answers it as a pointer to its bytes and you read the member that
applies, `(ffi/read-field p msg [:data :result])`; `write` names the member as a pair, `{:data [:result 0]}`. A union is never passed by value;
declare `:pointer`.

Bitfields and explicit packing are still not modelled; for those, and for any struct whose shape you
cannot state literally, lay it out by offset as below.

#### Is this Chez placing stack arguments right?

`(ffi/stack-args-correct?)` says whether foreign calls put arguments past the argument registers where C reads them.
Chez 10.4.1 misplaces some of them once the registers are used up, structs by value above all
([cisco/ChezScheme#1091](https://github.com/cisco/ChezScheme/issues/1091)). Jolt's release binaries carry a patched Chez; a jolt built over a system Chez may not,
and looks the same otherwise. The answer is probed once per process: `true` or `false`, or `nil`
where jolt can't tell (a pb build, or a binary without the compiler). It comes from Chez's code
generator rather than the build, so a Chez release with the fix answers `true` unpatched. A library
that passes structs by value can refuse only the signatures that would be misplaced:

```clojure
(when (false? (ffi/stack-args-correct?))
  (refuse-stack-struct-signatures!))
```

### Structs by offset

Written out as byte offsets, using `ffi/read`/`ffi/write` directly. The http-client's zlib binding lays out
`z_stream` by hand:

```clojure
(def ^:private ZS 112)            ; sizeof(z_stream), LP64
(def ^:private O-next-in 0)
(def ^:private O-avail-in 8)
(def ^:private O-next-out 24)
(def ^:private O-avail-out 32)

(let [strm (ffi/alloc ZS)]                        ; ffi/alloc zeroes the block
  (ffi/write strm :pointer src-buf O-next-in)
  (ffi/write strm :uint    n       O-avail-in)
  ...)
```

Offsets and sizes are platform-specific. The http-client keeps a per-OS offset where macOS and Linux
disagree:

```clojure
(def ^:private macos?
  (str/includes? (str/lower-case (or (System/getProperty "os.name") "")) "mac"))
(def ^:private O-ai-addr (if macos? 32 24))      ; addrinfo.ai_addr
```

### Binary data

For bytes that aren't text, use the array helpers; they don't touch encoding. The http-client moves
ciphertext through OpenSSL's in-memory BIOs this way:

```clojure
(let [buf (ffi/alloc n)
      got (c-BIO-read wbio buf n)]
  (when (pos? got) (net/send-bytes sock (ffi/read-array buf got)))
  (ffi/free buf))
```

For a group of allocations with one lifetime (several blocks, a C string and a callback released
together) use an arena instead of a macro per pointer:

```clojure
(with-open [a (ffi/confined-arena)]
  (let [buf   (ffi/alloc a 4096)
        name  (ffi/string->ptr a "config.toml")
        on-ev (ffi/callback a handle-event [:pointer :int] :void)]
    ...))                                ; all three released here
```

Arenas also scope the pointer sizes `segment`, `slice` and `reinterpret` record. Called without an arena
those record for the life of the process, which is the wrong form in a loop: see [Pointer sizes](/docs/api/ffi.html#pointer_sizes) in the API
reference.

## errno

A syscall that fails reports *how* through `errno`, and `errno` is not a global: every modern libc
keeps a per-thread slot behind a function (`__error` on macOS, `__errno_location` on glibc, `__errno` on Android's
bionic, `_errno` on Windows). `jolt.ffi/errno` reads the calling thread's slot through the right one, so it is
correct under threads, and under fibers, whose syscall and errno read both run on the fiber's
carrier thread. `errno-message` renders a code (or the current errno) through `strerror`:

```clojure
(ffi/defcfn c-open "open" [:string :int :& :int] :int)

(let [fd (c-open path 0 0)]
  (when (neg? fd)
    (throw (ex-info (str "open " path ": " (ffi/errno-message))
                    {:path path :errno (ffi/errno)}))))
```

Read it **immediately** after the failing call. Anything that can enter the runtime between the call and the
read (an allocation, a park, another FFI call) may make a syscall of its own and overwrite the slot.

When "immediately" isn't good enough (a `:blocking` call, or anything where cleanup or the collector can
run before you get control back) bind the function with `{:capture-native-error true}` and the error code is read *inside*
the foreign-call return path, where nothing can get between:

```clojure
(ffi/defcfn c-open "open" [:string :int :& :int] :int
            {:capture-native-error true})

(let [[fd err] (c-open path 0 0)]
  (when (neg? fd)
    (throw (ex-info (str "open " path ": " (ffi/errno-message err))
                    {:path path :errno err}))))
```

The call returns `[native-result error-code]` instead of the bare result. It composes with blocking (`{:blocking true :capture-native-error true}`), and on
Windows the captured code is `GetLastError`. Capture needs a scalar result to pair the code with, so it is
rejected on `:void` and on by-value struct returns.

## Checklist for a binding

- Declare the library in `deps.edn` `:jolt/native` with per-OS candidates; mark optional drivers `:optional`,
  process symbols `:process`. A shim you compile yourself names its build task with `:build` so consumers
  can use the library as a plain dependency. Add a `:static` archive to link it into a built binary
  (keep the dynamic candidates for `run`/`repl`).
- Bind each C function with `defcfn`, exact argument/return types, and `:blocking` on anything that
  waits. Add `{:capture-native-error true}` where you need `errno` and can't guarantee an immediate read.
- Free every `ffi/alloc` and `ffi/string->ptr`; wrap allocation in `try`/`finally`. Leaked foreign memory is never
  reclaimed.
- Check C return codes and null pointers explicitly, and `throw` an `ex-info` on failure; `(ffi/errno-message)`
  makes the message say what went wrong.
- Keep struct offsets and type widths LP64-correct, and branch on `os.name` where macOS and Linux
  differ.

## Calling into Jolt from C

`jolt build --library` (see the README) produces a shared object whose entry points you reach through a C ABI
instead of JVM-style interop. The Jolt side uses `jolt.ffi/export!`; the C side uses `jolt_library_init` + `jolt_lookup`. This is
the inverse of `foreign-fn`: `foreign-fn` calls *out* of Jolt into C; `export!` lets C call *in*.

```clojure
(defn add [x y] (+ x y))
(jolt.ffi/export! "add" add [:int :int] :int)
```

The argtype/rettype keywords are the same set `foreign-fn`/`ffi-type->chez` accepts: `:int :uint :long :ulong :int64 :uint64 :size_t :ssize_t :iptr :uptr :double :float :pointer` (alias `:void*`)
`:string :void :uint8` (aliases `:u8`/`:byte`) `:char :bool`, and the exact widths `:int8 :int16 :uint16 :int32 :uint32`. A `:pointer`/`:void*` returns
an opaque address you pass back unchanged; `:string` copies a C string in/out. A struct passed or returned by value is
`[:by-value [:struct ...]]`, as for `foreign-fn`, and the same holds for `foreign-callable` and `callback`: a by-value argument
arrives as a pointer to C's bytes, valid until the call returns, and a by-value result hands the fn C's destination pointer
as its first argument to write into ([details](/docs/api/ffi.html#structs_by_value_in_callbacks)).

```c
typedef int (*init_fn)(int, char**);
typedef void* (*lookup_fn)(const char*);
typedef int (*add_fn)(int, int);

void* h = dlopen("./libadd.so", RTLD_NOW | RTLD_LOCAL);
((init_fn)dlsym(h, "jolt_library_init"))(0, NULL);
add_fn add = (add_fn)((lookup_fn)dlsym(h, "jolt_lookup"))("add");
add(2, 3);                          /* => 5 */
```

Rules that hold on both sides of the boundary:

- **Single thread.** The library carries its own GC. Call `jolt_library_init` exactly once, and make `jolt_lookup` and every
  exported-function call from that same thread; the callbacks are not registered as collect-safe, so
  entering them from another OS thread the runtime never activated is undefined behavior. If the
  embedder must call in from a thread it started itself, build that export with a trailing `:collect-safe`
  (`export!` accepts it; same rule as [`foreign-callable`](/docs/api/ffi.html)) so the entry activates the calling thread on the way in.
  Call `jolt_library_shutdown` to tear it down.
- **The init thread stays active until you release it.** After `jolt_library_init` returns, its thread is still an active runtime thread, and the collector
  waits for every active thread to reach a safe point. Parked in host code (a GUI run loop, a game's
  frame loop, a `pthread_join`), it never does, so the first `:collect-safe` call from another thread that needs to
  collect waits forever. Run with `JOLT_GC_STALL=1` and stderr says so after two seconds. Call `jolt_library_release_thread()` once
  after init to hand the thread back. From then on every call in, from that thread too, goes through a
  `:collect-safe` export. An embedder whose init thread keeps calling exports (an `update` every frame) reaches
  a safe point on each call and does not need it.
- **Pointer lifetimes.** A value returned as `:pointer`/`:void*` is not GC-tracked by the caller; if Jolt hands back a
  pointer into managed memory you must keep it alive on the Jolt side (e.g. hold it in a top-level
  ref) for as long as C uses it.
- **Linux needs a PIC kernel.** The link folds Chez's `libkernel.a` into the shared object. On Linux that archive must be
  position-independent; a kernel built without `-fPIC` fails the `-shared` link with a relocation error.
  macOS is always PIC. Build Chez from source with a PIC kernel if your distro's isn't.

### The ABI surface

Four C symbols are the whole documented ABI:

| Symbol | Signature | When |
|---|---|---|
| `jolt_library_init` | `int (int argc, char **argv)` | once, before anything else; returns 0 on success, non-zero if the runtime failed to come up. A `NULL` `argv` is fine and means no args. |
| `jolt_lookup` | `void *(const char *name)` | after a successful init; returns the entry point registered by `export!` under `name`, or `NULL` if there is none. |
| `jolt_library_release_thread` | `void (void)` | optional, after a successful init, from the init thread; deactivates it so host code there cannot stall other threads' collections. Afterwards call in only through `:collect-safe` exports. Repeating it is a no-op. |
| `jolt_library_shutdown` | `void (void)` | once, last, from the owner thread; reactivates that thread first if it was released. |

Everything else the shared object exports is an implementation detail. The link folds Chez's `libkernel.a`
into the object, so the symbol table also carries the Chez C API (`Sscheme_init`, `Sbuild_heap`, `Scompact_heap`, …)
alongside jolt's own stub internals (`jolt_set_lookup_addr`). Those are not part of the ABI. They are not
versioned, they are specific to the Chez backend, and calling them behind the runtime's back is
undefined. Reach the runtime through `jolt_lookup` and the exports you declared with `export!`; anything the
host needs that the four symbols above don't cover is an `export!` away.

### Collection and memory pressure

There is deliberately no `jolt_library_collect` in the ABI. Allocation-driven collection is the supported policy:
the embedded runtime collects on its own, and an embedder has to do nothing to keep it healthy.

If your host does want to ask (an Android `onTrimMemory`, a service going idle) export it yourself. It is
one line, and because it is an ordinary export it inherits the lifecycle and threading rules above
instead of inventing new ones:

```clojure
(jolt.ffi/export! "lib_collect" (fn [] (System/gc)) [] :void)
```

```c
typedef void (*collect_fn)(void);
((collect_fn)lookup("lib_collect"))();
```

`System/gc` requests a collection of every generation: the same call the JVM arm makes, with the same
strength: **it is a hint**. Chez refuses an explicit collection while another thread is active, and a live
jolt runtime always has service threads (the I/O poller, fiber carriers, the timer) that are
runnable for short stretches. jolt retries across a short window and then gives up quietly rather
than throwing, so a call made while a compute loop is running can return having done nothing. Never
make progress depend on it.

Two things it does not do:

- **It does not promise to return memory to the OS.** It reclaims garbage inside the runtime's heap. Whether RSS falls afterwards is up to the
  collector and the allocator. For the reading itself, `(Runtime/getRuntime)` answers `totalMemory` and `freeMemory`; `maxMemory`
  reports `Long/MAX_VALUE`, because Chez grows the heap on demand with no configured ceiling.
- **It is not compaction.** Chez's `Scompact_heap`, which does consolidate the heap into fewer OS chunks, is in the symbol
  table but is not supported here, and it is the wrong tool for a memory-pressure callback. It moves
  live objects into the *static* generation, which is never collected again. Called once at a quiescent
  point, that is merely irreversible; called on every pressure notification it ratchets the heap floor
  up to the high-water mark of whatever was live at each call, and none of it is ever given back.

The same reasoning applies to any future backend. `System/gc` routes through the [scheme-adapter](/docs/scheme-backends.html) capability
contract, whose documented degradation is that a collection request may be a no-op, so an export
written this way keeps working, with honest semantics, on a backend whose collector offers no
explicit entry point at all. A C symbol wired straight to a Chez primitive would not.
