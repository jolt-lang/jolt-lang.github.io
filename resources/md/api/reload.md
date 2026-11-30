`jolt.reload` reloads the namespaces whose files changed, and everything that depends on them, in
dependency order. It is a port of Nikita Prokopov's [clj-reload](https://github.com/tonsky/clj-reload) 1.0.0 and ships with
jolt, so there is nothing to add to `deps.edn`.

```clojure
(require '[jolt.reload :as reload])
```

## Reloading

`init` names the directories to watch. `reload` unloads every namespace whose file changed since
the last call, plus every namespace that requires one of those, then loads them back, dependencies first:

```clojure
(reload/init {:dirs ["src" "dev" "test"]})

;; edit src/app/db.clj, which app.core requires
(reload/reload)
;; Reloading 2 namespaces...
;; Reloaded 2 namespaces in 8 ms
;; => {:unloaded [app.core app.db], :loaded [app.db app.core]}
```

Unloading removes the namespace before it loads again, so a function deleted from the file is gone
afterwards, which re-evaluating the file over the old namespace does not do.

`init` is optional. Requiring `jolt.reload` initializes it over every source directory on the class
path except jolt's own, so in a project `(reload/reload)` works straight away.
`JOLT_RELOAD_AUTO_INIT=false` (or the system property `jolt.reload.auto-init` set to `"false"`) turns that
off.

`.jolt` files are watched along with `.clj` and `.cljc`. When `foo.jolt`, `foo.clj` and `foo.cljc` sit side
by side, the reload loads the same one `require` would pick.

## Options

`init` takes:

| key | meaning |
| --- | --- |
| `:dirs` | directories to watch (default: the class path's source directories) |
| `:files` | regex of file names to scan (default: `.clj`, `.cljc` and `.jolt` files) |
| `:no-reload` | namespaces never reloaded |
| `:no-unload` | namespaces loaded again on top of their old state, without unloading first |
| `:unload-hook` | fn name called in a namespace before it unloads (default `before-ns-unload`) |
| `:reload-hook` | fn name called in a namespace after it loads (default `after-ns-reload`) |
| `:output` | `:verbose`, `:quieter` (the default, one summary line) or `:quiet` |

`reload` takes:

| key | meaning |
| --- | --- |
| `:only` | `:changed` (the default), `:loaded` for every loaded namespace, `:all` for everything in the dirs, or a regex of namespace names |
| `:throw` | `false` returns a failure in the result instead of throwing |
| `:log-fn` | fn that prints the status lines |

`unload` is `reload` without the loading half, and `(reload/find-namespaces #"app\..*")` lists the
namespaces it knows of.

## When a reload fails

A namespace that fails to load stops the reload. By default `reload` throws an `ex-info` whose data says
what was unloaded, what was loaded, and which namespace failed. With `:throw false` the same map comes back
with the exception under `:exception`:

```clojure
(reload/reload {:throw false})
;; => {:unloaded [app.core], :loaded [], :failed app.core, :exception #error {...}}
```

Fix the file and call `reload` again. The failed namespace is still pending, so it loads on the next
call.

## Keeping state

A `defonce` survives a reload: the namespace is unloaded, but the var comes back holding its old value.
Any other top-level form marked `^:jolt.reload/keep` is kept the same way, `deftype`, `defrecord` and
`defprotocol` included, so instances made before the reload still satisfy the protocol after it:

```clojure
(ns app.db)

(defonce conn (atom (open-connection)))       ; opened once
(def ^:jolt.reload/keep cache (atom {}))      ; also kept
(defn query [] ...)                           ; reloaded
```

Metadata on the namespace name opts a whole namespace out:

```clojure
(ns ^:jolt.reload/no-reload app.system)   ; never reloaded
(ns ^:jolt.reload/no-unload app.dev)      ; reloaded without unloading first
```

Source already annotated for clj-reload works unchanged: the `:clj-reload/keep`, `:clj-reload/no-reload` and
`:clj-reload/no-unload` spellings are read too, as are `CLJ_RELOAD_AUTO_INIT` and `clj-reload.auto-init`. The
[clj-reload README](https://github.com/tonsky/clj-reload) covers the rest; every option there means the same here.
