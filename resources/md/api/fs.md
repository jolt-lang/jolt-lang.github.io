`jolt.fs` is Jolt's built-in file-system library: paths, files, directories, globbing,
copy and move, timestamps, POSIX permissions, symbolic links, and zip/gzip archives. It
is the [babashka.fs](https://github.com/babashka/fs) API, vendored into the runtime and
running over a `java.nio.file` shim, so there is nothing to add to `deps.edn`.

```clojure
(require '[jolt.fs :as fs])

(fs/exists? "deps.edn")                 ; => true
(fs/create-dirs "target/classes")       ; => #object[Path ...]
(fs/glob "src" "**.clj")                ; => seq of Path under src ending .clj
(fs/which "sh")                         ; => #object[Path /bin/sh]
```

Path-valued results are `java.nio.file.Path` values, matching babashka. The [babashka.fs API docs](https://github.com/babashka/fs) describe every
function; the mental model transfers directly.

## babashka.fs

Code written against babashka.fs runs unchanged. The `babashka.fs` namespace is
available under its own name, and `jolt.fs` re-exports the same vars, so either require
works:

```clojure
(require '[babashka.fs :as fs])
```

Use `jolt.fs` in new Jolt code; keep `babashka.fs` in code that also runs on babashka or
the JVM.

## What's covered

The core surface works: coercion (`path`/`file`), predicates (`exists?`, `directory?`,
`regular-file?`, `sym-link?`, `readable?`/`writable?`/ `executable?`, `hidden?`), path pieces (`file-name`, `parent`,
`components`, `extension`, `strip-ext`, `absolutize`, `canonicalize`, `real-path`, `relativize`, `cwd`), tree
reading (`list-dir`, `walk-file-tree`, `glob`, `match`), creation and deletion (`create-dir(s)`,
`create-file`, `create-temp-file`/`-dir`, `create-sym-link`/`create-link`, `delete`, `delete-if-exists`, `delete-tree`), copy and
move (`copy`, `copy-tree`, `move`), times (`last-modified-time`/`set-last-modified-time`, `creation-time`), POSIX
permissions (`posix-file-permissions`/`set-posix-file-permissions`, `posix->str`/`str->posix`), and archives
(`zip`, `unzip`, `gzip`, `gunzip`, over the runtime's `java.util.zip`). Symbolic links, creation time, and
permissions work through the shim's `stat`, `realpath`, `symlink`, and `chmod` bindings.

## Gaps

A few edge cases around attribute preservation on copy remain. Everything else in
babashka.fs runs.
