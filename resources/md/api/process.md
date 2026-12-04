Jolt ships [babashka.process](https://github.com/babashka/process) as a built-in library for shelling out,
over the `java.lang.ProcessBuilder` / `Process` shims. Require `jolt.process`, the public surface, or
`babashka.process` directly; the two expose the same functions.

```clojure
(require '[jolt.process :as p])

(:out (p/sh "git" "status" "--porcelain"))   ; => a string: the tree's changes, "" when clean
(p/shell "ls" "-la")                         ; prints, throws on non-zero exit
(-> (p/process "echo" "abc")
    (p/process {:out :string} "tr" "a-z" "A-Z")
    deref :out)                              ; => "ABC\n"
```

## Running a command

Three entry points cover most uses. They take the same arguments: an optional options map first, then the
program and its arguments, one per form. Nothing goes through a shell, so a glob, a `~` or a `&&` reaches
the program as the literal string you wrote.

```clojure
(p/sh "echo" "hi")
;; => {:proc #object[java.lang.Process ...], :exit 0, :out "hi\n", :err "", :prev nil, :cmd ["echo" "hi"]}
```

**`sh`** blocks and captures. `:out` and `:err` come back as strings, `:exit` holds the exit code, and a
non-zero exit does not throw. This is `clojure.java.shell/sh` with the same defaults.

```clojure
(p/shell "cargo" "build" "--release")
```

**`shell`** is the one for a command whose output the user should see as it runs: stdin, stdout and
stderr are inherited, and a non-zero exit throws an `ex-info` whose message is the stderr, empty while
stderr is inherited. Pass `{:continue true}` to get the result map back instead. The `shell` a
[task](/docs/tools-deps.html#tasks) body calls is this function.

```clojure
(def build (p/process "cargo" "build" "--release"))
(p/alive? build)                             ; => true while it runs
(assoc (deref build) :out (slurp (:out build)))
```

**`process`** spawns without waiting. The returned record derefs to a map with `:exit`; until then `:out`
and `:err` are the child's streams, and reading them blocks until the child closes them (or fills the
pipe buffer, which is why a long-running child that is not read can stall).

The first argument is tokenized when it is a string with spaces, so these are equivalent:

```clojure
(p/sh "git log --oneline")
(p/sh "git" "log" "--oneline")
```

A string that names an existing file is not tokenized, so `./script.sh` runs as one program name.
Non-string arguments are stringified. To split a string yourself, `tokenize` honours single and double
quotes:

```clojure
(p/tokenize "git commit -m \"a b\"")          ; => ["git" "commit" "-m" "a b"]
```

A program that does not exist throws `java.io.IOException` at the spawn, from any entry point.

## Options

The options map goes first. These are the ones that come up:

```clojure
(p/sh {:dir "/tmp", :env {"PATH" "/usr/bin"}, :extra-env {"RUST_LOG" "debug"}}
      "sh" "-c" "pwd; echo $RUST_LOG")
;; => {:exit 0, :out "/tmp\ndebug\n", :err "", ...}
```

- `:out`, `:err`: `:string` (default for `sh`), `:bytes`, `:inherit` (default for `shell`), a file name
  to write to, `:discard`, or a `java.io.File`. With a bare process, `:out :string` leaves a future in
  `:out` until the process is deref'd. `:err :out` merges stderr into stdout.
- `:in`: anything `clojure.java.io/copy` accepts, a string included.
- `:dir`: working directory. `:env` replaces the child's environment, `:extra-env` adds to it.
- `:append true` with `:out-file`: append to the file instead of truncating it. (Also `:err-file`.)
- `:shutdown`: a function of the process record, run when jolt shuts down or the child exits, whichever
  comes first. `destroy-tree` is the usual choice.
- `:exit-fn`: a function called with the finished process map once the child has exited, on another
  thread, so it may run after `deref` returns. `:pre-start-fn`: called with `{:cmd [...]}` just before
  the spawn.

In a pipeline, the upstream process's stdout is wired to the next process's stdin, unless `:in` is set
on the receiving process, in which case that wins.

## Exit codes

`sh` never checks; `shell` always does. For a bare `process`, `check` waits and throws on a non-zero exit:

```clojure
(p/check (p/process "false"))
;; Unhandled exception:
;;   ex-data: #babashka.process.Process{:proc ..., :exit 1, :out ..., :prev nil, :cmd ["false"], :type :babashka.process/error}
```

The exception's `ex-data` is the result map plus `:type :babashka.process/error`, and its message is the
process's stderr.

## Pipelines

Thread the processes with `->`, options map before the command in each receiving form:

```clojure
(-> (p/process "cat" "project.clj")
    (p/process {:out :string} "grep" "defproject")
    deref :out)
;; => "(defproject jolt-docs ...\n"
```

`->>` puts the previous process last, where it is read as an argument rather than as the input source,
so it does not work here. For more than two stages, `pb` builds without starting and `pipeline` starts
the whole chain from the builders:

```clojure
(def procs (p/pipeline (p/pb "cat" "project.clj")
                       (p/pb "tr" "a-z" "A-Z")
                       (p/pb "wc" "-l")))
(slurp (:out (last procs)))
;; => "      16\n"
```

Given a single process, `pipeline` returns the vector of processes in its chain. `start` starts a `pb`.

Builders started through `pipeline` do not capture: `:out` on the last process is the child's stream even
with `:out :string` on the builder, so `slurp` it. To capture the end of a pipeline, thread with `->`
instead, where each `process` form honours its options.

## The `$` macro

`$` is `process` with `~` interpolation of Clojure values into the command. Deref the result to wait:

```clojure
(let [branch "main"]
  (deref (p/$ {:out :string} git log --oneline -n 5 ~branch)))
```

Each `~` contributes one argument, so compose one before the form rather than inside it:

```clojure
(let [n 5]
  (:cmd (deref (p/$ git log --oneline -n ~n))))
;; => ["git" "log" "--oneline" "-n" "5"]
```

## Killing

`destroy` sends a termination request and `destroy-tree` does the same to the child and every
descendant it has spawned. Both return the argument, so they thread:

```clojure
(def server (p/process "python3" "-m" "http.server" "8080"))
;; later
(p/destroy-tree server)
(deref server)                                ; => {:exit 143, ...}
```

## Gaps

`jolt.process` on 0.8.32 leaves out a few things upstream babashka.process has:

- `pid` is not re-exported, and `babashka.process/pid` is not present either.
- `destroy` and `destroy-tree` take one argument: the `{:force true}` option for a forcible kill is
  not available.
- `exec` (replacing the current image, GraalVM only) is left out on purpose, since it only throws here.
- `*defaults*` is not re-exported; reach it as `babashka.process/*defaults*`.
- `$` does not split a lone string command, and ignores metadata on its form. Pass an options map as
  the first argument, and the command as separate forms.
