`jolt watch` runs your program and keeps it running while you edit. Each time you save a file, jolt
reloads that namespace along with every namespace that depends on it. If the reload fails, jolt
reports the error and the program carries on with the code it had. There's no REPL to connect and no
editor integration to set up: you edit, save, and watch the program change.

```bash
jolt watch -m my.app              # run my.app's -main
jolt watch scripts/job.clj        # run a script, reload what it requires
jolt watch                        # a plain REPL, reloading as you edit
jolt watch --interval 200 -m my.app
```

jolt checks the project's source directories every 500 ms, or every `--interval` milliseconds.
Dependencies fetched into the cache aren't watched. A script run by path runs once: the project
namespaces it requires are reloaded as you edit them, but the script itself is not. To run a changed
script again, use `jolt run`. Each reload is reported on stderr:

```
jolt watch: reloaded app.handler app.system
```

A file that doesn't read, or a namespace that throws while loading, is reported once. Save a fix and
the reload goes through.

```
jolt watch: Failed to read ./src/app/handler.clj
java.lang.RuntimeException: Unmatched delimiter: ]
```

The [watch-example](https://github.com/jolt-lang/examples/tree/main/watch-example) project is a
small web server built this way, and the rest of this page uses its code.

## What a reload does

`jolt watch` reloads each namespace on top of itself, using [`jolt.reload`](/docs/api/reload.html).
The vars stay the same and get new values, so running code picks up a new definition on its next
call: a loop calling `step` calls the new `step` on its next pass. Three things follow from this:

- `defonce` keeps its value across reloads. Plain `def`s are evaluated again.
- A definition you delete from the file stays defined until the program restarts.
- Nothing is unloaded, so a `before-ns-unload` hook never runs. An `after-ns-reload` function in a
  namespace runs right after that namespace loads.

Reloading code doesn't touch data the old code already produced. An atom filled by the old code
keeps its contents. A thread started by the old code keeps running whatever function it was given. A
server keeps the handler it was started with. For the running program to match its source, it has to
be built so that it can be torn down and started again quickly.

## Designing for reload

This is the reloaded workflow Clojure programmers have used for years: make the running application
a value that you can throw away and build again, instead of a set of global vars that the code
changes.

1. **Keep state out of code.** Functions take what they need as arguments instead of reaching for a
   global atom, connection or server. The handler gets the database from its caller, not from a
   `def`.
2. **Create and release every resource in one place.** Whatever opens a socket, starts a thread or
   connects to a database has a matching function that closes it. Starting the system builds all of
   them, and stopping it releases all of them.
3. **Mark the state that has to outlive a reload.** Usually that's a single `defonce` holding the
   running system. A reload replaces the code around it, and the program uses that `defonce` to find
   the old system, stop it, and start a new one on the new code.

When a program follows these rules, a restart costs little: the old instance is stopped, the code
reloads, and a new instance starts, all within the process that is already running. Code can then
be reloaded freely, because none of the program's state lives in it.

## Integrant

[Integrant](https://github.com/weavejester/integrant) runs on jolt and fits this model well. The
system is declared as data, a map of components and the references between them. Integrant starts
the components in dependency order and stops them in reverse order:

```clojure
(ns app.system
  (:require [app.counter]
            [app.handler]
            [app.server]
            [integrant.core :as ig]))

(def config
  {:app/counter {:start 0}
   :app/handler {:counter (ig/ref :app/counter)}
   :app/server  {:port 3000 :handler (ig/ref :app/handler)}})
```

Each component is a pair of multimethods: `init-key` builds it from its config, and `halt-key!`
releases what it holds.

```clojure
(ns app.server
  (:require [integrant.core :as ig]
            [ring-chez.adapter :as adapter]))

(defmethod ig/init-key :app/server [_ {:keys [handler port]}]
  (adapter/run-server handler {:port port}))

(defmethod ig/halt-key! :app/server [_ server]
  (adapter/stop-server server))
```

The counter's state is an atom created by its component. The handler gets that atom from the
system, so no namespace holds a global:

```clojure
(defmethod ig/init-key :app/counter [_ {:keys [start]}]
  (atom start))

(defmethod ig/init-key :app/handler [_ {:keys [counter]}]
  (fn [request] (handle counter request)))
```

### Restarting on reload

The system namespace requires every component namespace. Whichever file you change, the system
namespace is reloaded too, and it is reloaded last. Its `after-ns-reload` hook restarts the system:

```clojure
(defonce system (atom nil))

(defn start! []
  (let [old @system]
    (reset! system nil)
    (reset! system (if old
                     (do (ig/suspend! old)
                         (build #(ig/resume config old) old))
                     (build #(ig/init config) nil)))))

(defn stop! []
  (some-> @system ig/halt!)
  (reset! system nil))

(defn after-ns-reload []
  (start!))

(defn -main [& _]
  (start!)
  (loop [] (Thread/sleep 3600000) (recur)))
```

This is the `reset` from [integrant-repl](https://github.com/weavejester/integrant-repl), run by
`jolt watch` instead of called by hand. `ig/suspend!` followed by `ig/resume` does a halt and a fresh
init for every component, unless a component defines how to carry itself over. Two components here
do:

```clojure
;; the count survives a restart, unless the counter's config changed
(defmethod ig/resume-key :app/counter [k opts old-opts counter]
  (if (= opts old-opts)
    counter
    (ig/init-key k opts)))

;; the server keeps its socket open and serves the new handler
(defmethod ig/suspend-key! :app/server [_ _server])

(defmethod ig/resume-key :app/server [k opts old-opts server]
  (if (= (:port opts) (:port old-opts))
    (adapter/swap-handler! server (:handler opts))
    (do (ig/halt-key! k server)
        (ig/init-key k opts))))
```

So editing the handler swaps the new code into the running server without closing a connection.
The visit count carries on, and changing the port in `config` moves the server to the new port.

### When a restart fails

If a component throws while starting, Integrant puts the part of the system it did build into the
exception's data. `build` halts that part, along with any piece of the old system that was never
resumed, so nothing is left holding a port. Then it rethrows, and `jolt watch` reports the error:

```clojure
(defn- build [f old]
  (try
    (f)
    (catch clojure.lang.ExceptionInfo e
      (let [built (:system (ex-data e))]
        (some-> built ig/halt!)
        (doseq [[k v] old :when (not (contains? built k))]
          (ig/halt-key! k v)))
      (throw e))))
```

The system stays down until the next save, and then `start!` builds it from scratch.

## Watch or a REPL

`jolt watch` suits programs that run continuously, such as servers, games and long-running jobs,
when you want to see each change take effect without managing a REPL session. Use
[REPL-driven development](/docs/repl-driven-development.html) when you want to evaluate single
expressions, inspect values, or try things out against the running program. The two work together:
`jolt watch` with no arguments starts a REPL that also reloads files as you save them.
