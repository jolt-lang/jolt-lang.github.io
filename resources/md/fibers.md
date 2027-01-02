# Fibers: green threads for core.async

Jolt runs a `go` body on a **fiber**, a green thread scheduled inside the process, instead of on
an operating-system thread. Fibers are cheap enough to have hundreds of thousands of them, and
they share channels with ordinary threads, so the two kinds of process interoperate freely.

Since 0.8.33 this is the **default**. A parked `go` block holds no OS thread, which is also true
on the JVM, where `go` rewrites its body into a state machine that hands its pool thread back at
every park. Before 0.8.33 a `go` block ran on core.async's `:mixed` pool of OS threads and *held*
its thread while parked, so 10 000 go blocks waiting on replies meant 10 000 threads. That
backend is still there on request:

```clojure
(require '[clojure.core.async :as a])

;; the default: on a fiber
(a/go (a/<! ch))

;; on the :mixed pool of daemon OS threads named async-mixed-N
(binding [a/*go-backend* :thread]
  (a/go (a/<! ch)))
```

`*go-backend*` is read when a `go` spawns rather than when it is compiled, so the binding covers
every `go` that runs inside its scope along with the ones inside functions it calls. Setting
`JOLT_GO_BACKEND=thread` in the environment makes `:thread` the default for the whole process. A
program that names its own executor for go blocks through the `clojure.core.async.executor-factory`
system property keeps running them on that executor, as core.async 1.9.865 does.

The examples on this page bind `*go-backend*` to `:fiber` explicitly, so they behave the same on
releases before 0.8.33. On 0.8.33 and later the binding changes nothing.

A go block on a fiber is its own virtual thread: `(.isVirtual (Thread/currentThread))` answers
`true` inside one, where the JVM answers `false` from a pool thread that can change at each park.

## core.async on Jolt

The whole library is here: `chan` with the three buffer kinds, `go`/`go-loop`,
`<!`/`>!`/`<!!`/`>!!`, `alts!`/`alts!!`, `poll!`/`offer!`, `timeout`, `promise-chan`,
`close!`, `thread`, `pipe`, `pipeline`/`pipeline-blocking`/ `pipeline-async`, `split`,
`reduce`/`transduce`/`into`/`take`, `mult`/`tap`, `mix`, `pub`/`sub`, `map`,
`merge`, and the deprecated `map<`/`filter>`/… set. Everything below runs the same on either
backend. Since 0.8.38, `clojure.datafy/datafy` inspects channels and buffers (pending puts/takes,
closed state, buffer type, count, and capacity), matching `core.async` 1.9 and surfacing channel
fill in `clojure.core.async.flow` `ping`/`datafy`.

A squaring stage between two channels:

```clojure
(binding [a/*go-backend* :fiber]
  (let [in (a/chan 8), out (a/chan 8)]
    (a/go-loop []
      (when-let [v (a/<! in)]
        (a/>! out (* v v))
        (recur)))
    (a/go (doseq [i (range 5)] (a/>! in i))
          (a/close! in))
    (a/<!! (a/into [] (a/take 5 out)))))         ;=> [0 1 4 9 16]
```

`alts!`, with a timeout, a put spec, and a `:default` probe that never parks:

```clojure
(binding [a/*go-backend* :fiber]
  (let [ch (a/chan), out (a/chan 1)]
    (a/go (let [[v port] (a/alts! [ch (a/timeout 50)])]
            (if (= port ch) [:value v] :timed-out)))   ;=> :timed-out
    (a/<!! (a/go (a/alts! [[out :v]])))                ;=> [true #<channel>]
    (a/<!! (a/go (a/alts! [ch] :default :none)))))     ;=> [:none :default]
```

A parallel transform, fan-out to two consumers, and topic routing:

```clojure
(binding [a/*go-backend* :fiber]
  (let [out (a/chan 10)]
    (a/pipeline 4 out (map inc) (a/to-chan! (range 10)))
    (a/<!! (a/into [] out))))                    ;=> [1 2 3 ... 10]

(binding [a/*go-backend* :fiber]
  (let [src (a/chan 4), m (a/mult src), a1 (a/chan 4), a2 (a/chan 4)]
    (a/tap m a1)
    (a/tap m a2)
    (a/go (a/>! src :x) (a/close! src))
    [(a/<!! a1) (a/<!! a2)]))                    ;=> [:x :x]

(binding [a/*go-backend* :fiber]
  (let [src (a/chan 4), p (a/pub src :topic), evens (a/chan 4)]
    (a/sub p :even evens)
    (a/go (a/>! src {:topic :even :n 2})
          (a/>! src {:topic :odd  :n 3}))
    (a/<!! evens)))                              ;=> {:topic :even :n 2}
```

A `go` body that throws closes its channel like any other, so the reader cannot tell it
apart from one that returned `nil`, but a `go-monitor` can:

```clojure
(let [g (a/go (throw (ex-info "boom" {})))]
  (a/<!! g)                                    ;=> nil, like a body that returned nil
  (a/<!! (a/go-monitor g)))                    ;=> the throwable, or nil if it lived
```

It answers the same way on either backend, and on a `thread` block's channel too. Monitoring any
other channel gives `nil` rather than an error.

`(timeout ms)` is served by one shared timer thread, so `(<! (timeout 100))` parks the fiber and costs no thread.
Since 0.8.16 `(Thread/sleep 100)` on a fiber parks it too, with a deadline, and is interruptible mid-sleep;
see [what parks and what pins](#what_parks_and_what_pins) below.

## Callbacks, pools and pending operations

A `put!` on a full channel or a `take!` on an empty one waits as a registration on the channel and holds
no thread, so a program can leave as many pending as the channel allows. The callback runs where
core.async 1.9.865 runs it: with `on-caller?` true (the default) on the thread that completes the
operation, otherwise on the `:mixed` pool. A callback that blocks therefore holds up whoever completed its
operation, as on the JVM; pass `on-caller?` false to keep it off that thread.

```clojure
(let [c (a/chan) p (promise)]
  (a/put! c :v (fn [_] (deliver p (.getName (Thread/currentThread)))))
  (a/<!! c)
  @p)                                          ;=> "main", the thread that took

(let [c (a/chan) p (promise)]
  (a/take! c (fn [v] (deliver p (.getName (Thread/currentThread)))) false)
  (a/>!! c 1)
  @p)                                          ;=> "async-mixed-1"
```

`thread` bodies, callbacks that run off the caller, and go blocks on the `:thread` backend share the `:mixed` pool.
`(a/thread-call f :compute)` runs on a separate `async-compute-N` pool. The
`clojure.core.async.executor-factory` system property works as upstream's does: the fn it names is asked
once per workload, and an `Executor` it returns runs that workload.

A channel allows at most 1024 pending puts and 1024 pending takes, as on the JVM, and the next one throws
an `AssertionError` ("No more than 1024 pending puts are allowed on a single channel. ..."). Every waiting
operation counts: `put!`/`take!` callbacks, `alts!` registrations, parked go blocks and threads blocked in
`<!!` or `>!!`. Puts that fit in the buffer are not pending:

```clojure
(let [c (a/chan 1024)]
  (dotimes [i 2000] (a/put! c i))              ; 1024 buffered, 976 pending
  (count (a/<!! (a/into [] (a/take 2000 c))))) ;=> 2000
```

`alts!` with `:default` tries its ports in the same order it would without it (random unless
`:priority`), registering on each as it goes, and answers the default only if nothing landed on those
registrations by the end. A put that arrives on an earlier port during the scan wins, as on the JVM.

`count` on a buffer you passed to `chan` answers how many values it holds, so code that kept the
`buffer`, `dropping-buffer` or `sliding-buffer` can watch it fill.

### Ports you implement

The channel operations call the `ReadPort` and `WritePort` protocol methods with a `Handler`, as upstream
does, so a type of your own can stand in for a channel: `put!`, `take!`, `<!!`, `>!!`, `<!`, `>!`, `alts!` and
`alts!!` all accept it, mixed freely with ordinary channels. `clojure.core.async.impl.protocols` has
`Handler`, `ReadPort`, `WritePort` and `FnHandler`. A port that forwards to a channel can hand the handler on
unchanged:

```clojure
(require '[clojure.core.async.impl.protocols :as impl])

(defn forwarding [ch]
  (reify impl/ReadPort
    (take! [_ handler] (impl/take! ch handler))))

(let [ch (a/chan 1) port (forwarding ch)]
  (a/>!! ch :hello)
  (a/<!! port))                                ;=> :hello
```

## Parking works through function calls

On the JVM, `go` is a macro that rewrites its body into a state machine, and a parking
operation has to appear **lexically** inside the body. You cannot put `<!` in a helper function
and call it from a `go` block.

Jolt's fibers capture a continuation, so there is no such restriction:

```clojure
(defn read-one [ch] (a/<! ch))          ; parks, several frames deep
(defn read-two [ch] [(read-one ch) (read-one ch)])

(binding [a/*go-backend* :fiber]
  (a/go (read-two ch)))                  ; works
```

This is the main thing fibers buy you beyond cost, and it means ordinary functions can do
channel work without being written specially. A park reached through a callback, a higher-order
function, or `eval` works for the same reason.

## `<!` and `<!!` are the same thing on a fiber

Off a fiber they differ as always: `<!` is the parking take, `<!!` the blocking one. On a
fiber, **both park**. Parking preserves what a blocking take means (your code does not proceed until
a value arrives) without holding the OS thread, so there is no reason to make one of them
worse. The JVM throws if you use `<!!` in a `go` block; Jolt does not need to. The same
goes for `alts!` and `alts!!`.

## Two ways to park, picked for you

Capturing a continuation costs a stack segment, held for as long as the process is parked. Jolt
avoids it where it can see how: when a parking operation appears directly in the `go` body,
the compiler rewrites the rest of the body into a closure, and the channel operation stores
that closure instead of capturing anything. Such a process is about **5.5x smaller while parked**.

The choice is made per parking site, not per body, and it never changes what your code does:

```clojure
(binding [a/*go-backend* :fiber]
  (a/go (let [v (a/<! in)]      ; rewritten; no continuation captured
          (a/>! out (f v))))    ; rewritten

  (a/go (read-two ch)))         ; parks inside a call: captures, as before
```

A body can mix the two freely: the parks it can see get the cheap form, the rest keep working
exactly as they do today. Nothing needs annotating, and there is no case where you have to know
which one you got.

Parking still captures when it happens inside a called function, inside a `try`, inside a
nested `fn`, through `eval`, or in an `alts!`. `binding`, `dosync` and `locking` hand their body
over as a function, so a park inside one of those captures too. All of these cost memory to
preserve correctness.

## A compute-bound body does not starve its carrier

Fibers on one carrier take turns whether or not they reach a channel operation. The scheduler
is preemptive. Chez polls a timer at procedure calls and loop back edges, so even a tight
arithmetic loop yields, at a quantum of roughly 0.45 ms.

```clojure
(alter-var-root #'a/*fiber-carrier-count* (constantly 1))   ; one carrier, on purpose

(binding [a/*go-backend* :fiber]
  (let [done (a/chan 2)]
    (a/go (loop [i 0]                        ; pure computation, never parks
            (if (< i 80000000) (recur (inc i)) (a/>! done :spinner))))
    (a/go (a/>! done :queued-behind-it))
    (a/<!! done)))                           ;=> :queued-behind-it
```

The queued fiber runs while the spinner is still spinning. There is no value of the quantum
that turns preemption off: cooperative-only is an unbounded starvation window, because a fiber
cannot migrate to another carrier to escape one. Code that wants effectively cooperative
behaviour asks for a very long quantum instead.

Preemption stops at the runtime's edge. A fiber inside a blocking foreign call is not running
Scheme, so no timer fires for it.

## Locks work across a park

A lock is a lock. You can hold a monitor across a `<!`, run a transaction that parks in the
middle, and force a `delay` whose body waits on a channel; exclusion holds in every case,
because those locks carry ownership on the fiber rather than on the OS thread it happens to be
running on.

```clojure
(binding [a/*go-backend* :fiber]
  (let [lock (Object.), ch (a/chan), log (atom [])]
    (a/go (locking lock
            (swap! log conj :a-in)
            (a/<! ch)                        ; parks, still holding the monitor
            (swap! log conj :a-out)))
    (a/go (locking lock (swap! log conj :b)))
    ;; while the first fiber is parked inside the monitor: @log is [:a-in]
    ;; after it is resumed and leaves:                     @log is [:a-in :a-out :b]
    ))
```

## What parks and what pins

A fiber runs on a **carrier**, an OS thread shared by many fibers. Parking frees the carrier for
other fibers. Blocking does not. It holds the carrier, and Jolt cannot move the queued fibers
elsewhere, because a captured continuation can only be resumed on the thread that captured it.
Adding carriers does not help; the stranded fibers are already bound to the blocked one.

| operation | on a fiber |
| --- | --- |
| channel ops, `alts!`, `(<! (timeout ms))` | park |
| `Thread/sleep`, `Thread/yield` | park (since 0.8.16) |
| socket read / write / `accept` / `connect` | park (readiness goes through `kqueue`/`epoll`) |
| file IO, `slurp`, an FFI call | **pin the carrier** |

So real blocking work goes on a thread, and the fiber waits for it on a channel:

```clojure
;; wrong: pins the carrier and stalls every fiber behind it
(binding [a/*go-backend* :fiber]
  (a/go (slurp "big-file.txt")))

;; right
(binding [a/*go-backend* :fiber]
  (a/go (a/<! (a/thread (slurp "big-file.txt")))))
```

`thread` always runs its body on an OS thread from the `:mixed` pool, whatever `*go-backend*` says. It is the
documented escape, and it is the correct answer for anything genuinely blocking.

### Finding a pinned carrier

A pinned carrier fails quietly: the fibers behind it just stop making progress. To find one, set
`JOLT_TRACE_PINNED_FIBERS`, the counterpart of the JDK's `jdk.tracePinnedThreads`. It is off unless
set, and then the runtime watches each carrier and reports, on stderr and once per incident, a fiber
that has held its carrier past a threshold in a call that does not park while other fibers wait
behind it:

```
$ JOLT_TRACE_PINNED_FIBERS=100 jolt -M -m my.app
Fiber carrier 0 pinned for 101ms with 1 fiber(s) waiting behind it (a call that blocks the OS thread without parking).
```

| value | effect |
| --- | --- |
| unset, empty or `0` | off: no sampler thread runs and nothing is printed |
| a positive integer | report a carrier pinned for at least that many milliseconds |
| anything else (`short`, `true`, …) | report at 20 ms, the default threshold of the JDK's `jdk.VirtualThreadPinned` event |

The variable is read once, when the carrier pool starts. A busy fiber is never reported: preemption
switches it out within a quantum, so only a call that blocks the OS thread can hold a carrier that long.

Sockets need no such care: `jolt.socket` sets `O_NONBLOCK` and registers the fd with a per-process poller,
so a socket read parks the fiber when there is one and does a plain blocking wait when there is
not. The same socket code works either way.

## `jolt.fibers`: the fiber itself

Everything above reaches fibers through core.async. `jolt.fibers` is the same runtime one level down:
spawn a body on a fiber directly, join its value, watch its completion. No channel involved
unless you bring one.

```clojure
(require '[jolt.fibers :as fib])

(fib/join (fib/spawn (fn [] (+ 1 2))))         ;=> 3
```

`spawn` returns the fiber handle immediately; the body runs on the carrier pool, with the
caller's dynamic bindings conveyed (`*txn*` never is). `join` waits (parking when called on a
fiber, blocking on a thread) and returns the body's value; with a timeout, `(fib/join f 100 :not-yet)` gives up. A
body that throws kills its fiber, and `join` rethrows the original error:

```clojure
(def dead (fib/spawn (fn [] (throw (ex-info "boom" {:why :demo})))))
(try (fib/join dead)
     (catch clojure.lang.ExceptionInfo e (ex-data e)))    ;=> {:why :demo}
(fib/state dead)                                          ;=> :dead
```

`monitor!` observes a completion without waiting for it: the callback runs exactly once with
`nil` for a clean finish or the error for a death, and a fiber that already finished fires it
inline; registering can never race the completion. It runs on the fiber's carrier, so keep it
short and never block in it.

```clojure
(fib/monitor! (fib/spawn work) (fn [err] (when err (log-error err))))
```

The rest of the surface: `fiber?` (is this value a fiber handle), `current-fiber` / `in-fiber?` (where am
I), `state` (`:ready`/`:running`/`:parked`/`:done`/`:dead`), and `yield` (reschedule behind the other
fibers on this carrier; rarely needed, since preemption already time-slices).

`fibers` lists the fibers that haven't finished, across the default pool and named ones,
including those core.async starts itself (`io-thread`, a go block on the `:fiber` backend, a flow
process), so a tool can show what is running without wrapping `spawn`. It is a snapshot vector:
a fiber in it may finish before you look, and `state`, `interrupt!` and `kill!` work on each one.
The list holds fibers weakly, so a parked fiber nothing else can reach may drop out once the
collector runs.

```clojure
(map fib/state (fib/fibers))   ;=> (:parked :running)
```

Everything on the core.async page applies to a spawned body: channel ops and `deref` park it,
`alts!` works, blocking IO pins its carrier, `jolt.socket` parks. The two APIs share the one pool, so
fibers and `go` blocks interleave freely.

## Pools

The default pool is one carrier pool for everyone. `pool` makes more, of carriers of their own:

```clojure
(def io (fib/pool {:name :io :size 8}))
(fib/spawn poll-sockets {:pool io})
```

A fiber spawned into a pool runs on those carriers only, for life, so a fiber that pins its
carrier (a blocking foreign call, a long computation) holds up only the fibers of its own pool.
Channels, promises, `interrupt!` and `kill!` work across pools as within one. `:size` defaults to
the default pool's size, `:name` is any value, for `pool-name`. A spawn into a pool that has been shut
down throws.

`shutdown!` stops a pool taking fibers: a spawn into it throws from now on, and its carriers run
the fibers already in them to the end (parked ones included) before their threads end. It
returns at once, without waiting for them.

`pool-of` names a fiber's pool (`nil` for the default one), `pool?` tests for one, and `pool-size`
counts its carriers.

## Tuning

Both knobs are read **once, when the carrier pool starts**; set them before the first `go`. Neither is dynamic, so
`alter-var-root` rather than `binding`; a `binding` would be thread-local and the pool that reads them is on
another thread.

| var | default | effect |
| --- | --- | --- |
| `a/*fiber-carrier-count*` | the processor count, at least 8 | how many OS threads carry fibers |
| `a/*fiber-preempt-ticks*` | ~0.45 ms | the preemption quantum, in Chez engine ticks |

```clojure
(alter-var-root #'a/*fiber-carrier-count* (constantly 1))
```

Since 0.8.33 the default pool has at least 8 carriers, the size of core.async's go pool for most of its
history; a machine with more processors gets one carrier per processor. A `go` body that does heavy work
inline holds its carrier for that long, and a fiber cannot move to another, so a pool of one carrier per
core left a small machine with little room. An idle carrier parks, so the extra ones cost a thread stack
and nothing else. The `clojure.core.async.pool-size` system property, the knob JVM core.async reads for
its go pool, sets the size when `*fiber-carrier-count*` is not set:

```clojure
(System/setProperty "clojure.core.async.pool-size" "16")   ; before the first go
```

`jolt.fibers` mirrors the knobs as functions (`set-carrier-count!` / `carrier-count`, `set-preempt-ticks!` / `preempt-ticks`) writing the same
settings, so either spelling works and they never disagree. There is no value that turns
preemption off: cooperative-only is an unbounded starvation window, so effectively-cooperative
wants a very large quantum instead.

Pinning the pool to one carrier is worth knowing about: two fibers ping-ponging on the same
carrier never leave the thread, which is the fastest channel handoff Jolt has.

Two environment variables complete the set:

| variable | default | effect |
| --- | --- | --- |
| `JOLT_GO_BACKEND` | unset (`:fiber`) | `thread` makes `:thread` the root value of `*go-backend*` |
| `JOLT_TRACE_PINNED_FIBERS` | unset (off) | report pinned carriers; see [finding a pinned carrier](#finding_a_pinned_carrier) |

## Choosing

Fibers are the default because most `go` code is **many mostly-idle processes doing channel or socket
work** (thousands of connections, a large pipeline, per-item processes). That is where the spawn
cost and the memory difference are decisive, and where fan-in throughput favours them. It is also
what JVM core.async code assumes: a parked go block costs no thread.

Move the blocking part of a `go` body onto `thread` when it **blocks on something the poller does not
cover** (file IO, FFI), and `<!` its result. `JOLT_TRACE_PINNED_FIBERS` shows where that is needed.
Bind `*go-backend*` to `:thread`, or set `JOLT_GO_BACKEND=thread`, only for code that relies on each
`go` body owning an OS thread.
