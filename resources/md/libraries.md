Two kinds of libraries run on Jolt. **Jolt libraries** are first-party packages from the [jolt-lang](https://github.com/orgs/jolt-lang/repositories) org; many bind
native code through Jolt's FFI to cover ground the JVM would get from `java.*`. **JVM libraries** are ordinary
Clojure/JVM libraries that load and pass their conformance checks on Jolt unchanged, a few leaning
on host shims Jolt provides. See the [examples repository](https://github.com/jolt-lang/examples) for runnable projects.

Community-maintained libraries and tooling live at [jlt-commons](https://jlt-commons.github.io): a community-led home, supported by the
core team, for adopted projects whose original maintainers moved on and for new libraries the core
team does not want to own.

## Jolt libraries

First-party libraries from the jolt-lang org.

- **[db](https://github.com/jolt-lang/db)**: Postgres and SQLite access (`jdbc.core`), binding libpq and libsqlite3 through the FFI.
- **[http-client](https://github.com/jolt-lang/http-client)**: HTTP client over POSIX sockets, OpenSSL (TLS), and zlib.
- **[xml](https://github.com/jolt-lang/xml)**: `clojure.xml/parse` (libxml2) plus a `clojure.data.xml` emit API.
- **[yaml](https://github.com/jolt-lang/yaml)**: YAML load/dump over the system libyaml (`jolt.yaml`, `clj-yaml.core` compat).
- **[crypto](https://github.com/jolt-lang/crypto)**: OpenSSL FFI for hashing, HMAC, and ciphers; backs ring-defaults' session/CSRF crypto.
- **[time](https://github.com/jolt-lang/time)**: the formatting and zone layer of `java.time` (`DateTimeFormatter`, `ZoneOffset`/`ZoneId`, `ZonedDateTime`/`OffsetDateTime`,
  localized formatting, `java.util.Locale`) plus [tick](https://github.com/juxt/tick)'s idiomatic API. The base value types (`Instant`,
  `LocalDate`, `Duration`, `Period`, `Year`/`YearMonth`, ...) are in core with no dependency; this library
  adds the rest (RFC 0008).
- **[transit-jolt](https://github.com/jolt-lang/transit-jolt)**: Transit (JSON) read/write.
- **[jolt-fressian](https://github.com/jolt-lang/jolt-fressian)**: [Fressian](https://github.com/Datomic/fressian) binary serialization, the format Datomic and `clojure.data.fressian` use. Wire-compatible both
  ways, gated against a real JVM Fressian reader and writer.
- **[router](https://github.com/jolt-lang/router)**: a routing trie that mirrors `reitit.Trie`, so reitit runs on Jolt.
- **[logging](https://github.com/jolt-lang/logging)**: logging API with a native backend (drives `clojure.tools.logging`).
- **[otel](https://github.com/jolt-lang/otel)**: OpenTelemetry SDK: tracing (`with-span`, W3C Trace Context propagation) and metrics
  (counters, histograms), exported over OTLP via [http-client](https://github.com/jolt-lang/http-client). Reads the standard `OTEL_*` environment
  variables; every API has a no-op fallback.
- **[nrepl](https://github.com/jolt-lang/nrepl)**: nREPL server and client for editor connections.
- **[glimmer](https://github.com/jolt-lang/glimmer)**: reactive UI toolkit: Reagent-style reactive atoms, components that return hiccup, and a
  reconciler that patches the live widget tree in place (positional and keyed). Widgets come from a
  backend, so the same components render as GTK widgets or as text in a terminal.
- **[glimmer-gtk](https://github.com/jolt-lang/glimmer-gtk)**: the GTK4 backend for glimmer: widget constructors, prop setters and `:on-*` signals bound
  through the FFI, Pango markup from hiccup, and the `g_application_run` app loop (including the main-thread
  marshalling that keeps nREPL-driven UI development safe).
- **[glimmer-tui](https://github.com/jolt-lang/glimmer-tui)**: the terminal backend for glimmer, over ncursesw: a widget set, box layout, painting, and
  an input loop with keyboard focus and mouse support. Binds only the ncurses 6.0 API, which macOS and
  Linux already ship, so a terminal UI needs nothing installed. A screen abstraction with an in-memory
  implementation lets an interactive app be mounted, typed into, and asserted on without a tty.
- **[glimmer-gl](https://github.com/jolt-lang/glimmer-gl)**: OpenGL primitives for glimmer: composable 3D geometry and shaders-as-data, plus `:gl-area`
  and `:scale` widgets registered into glimmer-gtk so a GL pane lives in the same reactive tree.
- **[multipart](https://github.com/jolt-lang/multipart)**: RFC 7578 `multipart/form-data` parsing (`multipart.core`), ported from [defnull/multipart](https://github.com/defnull/multipart): an incremental push parser or
  all-at-once `parse-form-data`, plus `application/x-www-form-urlencoded` bodies. Backs [ring-chez-adapter](https://github.com/jolt-lang/ring-chez-adapter)'s upload middleware; [http-client](https://github.com/jolt-lang/http-client) checks the
  bodies it builds against it.
- **[ring-chez-adapter](https://github.com/jolt-lang/ring-chez-adapter)**: Ring adapter for serving HTTP, with the middleware whose Ring originals need a JVM
  library: file uploads (via [multipart](https://github.com/jolt-lang/multipart)), gzip, and static files.

## Serving HTTP

[ring-chez-adapter](https://github.com/jolt-lang/ring-chez-adapter) serves a Ring handler over HTTP with no JVM or JVM HTTP server. A minimal app:

`deps.edn`:

```clojure
{:paths ["src"]
 :deps {jolt-lang/ring-chez-adapter
        {:git/url "https://github.com/jolt-lang/ring-chez-adapter"
         :git/tag "v0.13.2"
         :git/sha "f284f7a98ea7cb9ee9728bdb3e5022f329be4dcd"}}}
```

`src/hello/main.clj`:

```clojure
(ns hello.main
  (:require [ring-chez.adapter :as adapter]))

(defn -main [& _]
  (adapter/run-server
    (fn [{:keys [body]}]
      {:status 200
       :headers {"Content-Type" "text/plain"}
       :body (if body (str "hi, you sent: " (slurp body)) "hi")})
    {:port 3000}))
```

```bash
jolt run -m hello.main
curl http://127.0.0.1:3000/
curl -X POST --data 'x=1' http://127.0.0.1:3000/
```

A request's `:body` is a `java.io.InputStream` — the adapter buffers the body into a `java.io.ByteArrayInputStream` — not a byte array or a Jolt-specific value, so `(slurp body)` (or `io/reader`) reads it. A handler returns a Ring response map. With [ring-defaults](https://github.com/ring-clojure/ring-defaults), the `:params` middleware parses form bodies for you; `ring-defaults` also needs [time](https://github.com/jolt-lang/time) and [crypto](https://github.com/jolt-lang/crypto) as host-class providers for the `java.time` and `javax.crypto` classes it reaches for. For a full app (routing, templates, SQLite, Integrant), see [ring-app](https://github.com/jolt-lang/examples/tree/main/ring-app); for a small reloadable server, see [watch-example](https://github.com/jolt-lang/examples/tree/main/watch-example).

## Community libraries

Community-maintained libraries and tools from the [jlt-commons](https://jlt-commons.github.io) org.

- **[awesome-jolt](https://github.com/jlt-commons/awesome-jolt)**: the community's curated list of Jolt tools and libraries.
- **[aws-api-jolt](https://github.com/jlt-commons/aws-api-jolt)**: [cognitect aws-api](https://github.com/cognitect-labs/aws-api) running on Jolt, the unmodified Maven release against real AWS.
- **[duratom](https://github.com/jlt-commons/duratom)**: durable atoms that persist to disk, a port of [jimpil/duratom](https://github.com/jimpil/duratom).
- **[ebb](https://github.com/jlt-commons/ebb)**: a functional effect and streaming system, a port of [leonoel/missionary](https://github.com/leonoel/missionary).
- **[ensemble](https://github.com/jlt-commons/ensemble)**: lightweight Erlang-style actors with mailboxes and supervisors, a port of [puniverse/pulsar](https://github.com/puniverse/pulsar).
- **[ftxui-jolt](https://github.com/jlt-commons/ftxui-jolt)**: a functional terminal UI built on [FTXUI](https://github.com/ArthurSonzogni/FTXUI).
- **[glitter](https://github.com/jlt-commons/glitter)**: a [Replicant](https://github.com/cjohansen/replicant)-style GTK4 renderer: one state atom, a pure state-to-hiccup view, and event
  handlers as data.
- **[glitter-core](https://github.com/jlt-commons/glitter-core)**: the natives-free core of glitter: the reconciler and the IRender/IMemory protocol seam.
- **[glitter-gl](https://github.com/jlt-commons/glitter-gl)**: OpenGL for glitter: composable meshes, shaders as data, and a `:gl-area` GTK4 widget.
- **[glitter-uikit](https://github.com/jlt-commons/glitter-uikit)**: an AppKit renderer for glitter driving native macOS views; see [uikit-demo](https://github.com/jlt-commons/uikit-demo).
- **[instaparse](https://github.com/jlt-commons/instaparse)**: context-free grammars (EBNF/ABNF) turned into parsers, a port of [Engelberg/instaparse](https://github.com/Engelberg/instaparse): left-recursive
  and ambiguous grammars, PEG-style lookahead, hiccup and enlive output, detailed error reporting.
- **[lev](https://github.com/jlt-commons/lev)**: a Jolt implementation of Laya's non-autoregressive System 1 decision engine.
- **[mulog](https://github.com/jlt-commons/mulog)**: structured event logging and tracing, a port of [BrunoBonacci/mulog](https://github.com/BrunoBonacci/mulog): `log` events with
  global/lexical context, `trace` with flake trace IDs, duration, and error capture, buffered dispatch
  to publishers (console built in). The Java classes it bundles (flake event IDs, NanoClock, the timer
  pool) are supplied as portable Jolt registrations; flakes are bit-for-bit with the JVM's.
- **[nexus-jolt](https://github.com/jlt-commons/nexus-jolt)**: data-driven action, effect, and placeholder dispatch, a port of [cjohansen/nexus](https://github.com/cjohansen/nexus).
- **[raygui-jlt](https://github.com/jlt-commons/raygui-jlt)**: 24 [raygui](https://github.com/raysan5/raygui) examples: raylib's immediate-mode GUI called from Jolt over the C ABI.
- **[raylib-jlt](https://github.com/jlt-commons/raylib-jlt)**: 187 raylib examples binding libraylib 6.0 directly over its C ABI; the same scenes run on
  [iPhone](https://github.com/jlt-commons/raylib-ios) and [Android](https://github.com/jlt-commons/raylib-android) as native code.
- **[tapestry](https://github.com/jlt-commons/tapestry)**: structured concurrency: a `fiber` is a derefable handle to a unit of concurrent work on
  its own thread, and results, errors, timeouts, and cancellation all flow through that handle.
  Cancellation is cooperative, over `core.async`, since Jolt has no JVM thread interruption.
- **[writ](https://github.com/jlt-commons/writ)**: checks plain Clojure against a spec of what the code is for: signatures for the public
  functions and laws that say what the results mean. Built for LLM-written code, the spec is written
  first, the implementation second, and writ is the gate between them. Laws run on generated inputs
  and are proved by rewriting, induction, or a solver.

## JVM libraries

Third-party Clojure/JVM libraries confirmed to run on Jolt.

### Web and routing

- **[ring-core](https://github.com/ring-clojure/ring)**: via `:deps/root "ring-core"`, on the [ring-app example](https://github.com/jolt-lang/examples/tree/main/ring-app).
- **[ring-codec](https://github.com/ring-clojure/ring-codec)**: URL/form encoding.
- **[ring-defaults](https://github.com/ring-clojure/ring-defaults)**: the standard middleware stack (params, static resources + content-type, session, security
  headers); session/CSRF crypto via [crypto](https://github.com/jolt-lang/crypto).
- **[reitit-core](https://github.com/metosin/reitit)**: data-driven routing; the `reitit.Trie` Java class is mirrored by [router](https://github.com/jolt-lang/router).
- **[ruuter](https://github.com/askonomm/ruuter)**: a zero-dependency, runtime-agnostic router.
- **[integrant](https://github.com/weavejester/integrant)**: data-driven system configuration (`#ig/ref`), with its [dependency](https://github.com/weavejester/dependency) and [meta-merge](https://github.com/weavejester/meta-merge) deps.

### Data and schemas

- **[malli](https://github.com/metosin/malli)**: data schema validation, on the [malli-app example](https://github.com/jolt-lang/examples/tree/main/malli-app).
- **[honeysql](https://github.com/seancorfield/honeysql)**: SQL formatter and helpers.
- **[clojure.data.json](https://github.com/clojure/data.json)**: JSON reading and writing. Ships with Jolt; writing a `java.time.Instant` needs [time](https://github.com/jolt-lang/time).
- **[cheshire](https://github.com/dakrone/cheshire)**: ships with Jolt as `cheshire.core`, for babashka scripts and `bb.edn` tasks that use it. Written
  over the bundled `clojure.data.json` rather than Jackson, it covers parsing and generation (`parse-string`, `parse-string-strict`,
  `parse-stream`, `parsed-seq`, `generate-string`, `generate-stream`, `encode`/`decode`, `:pretty` and `create-pretty-printer`, `:date-format`, `:escape-non-ascii`,
  `:key-fn`) with output matching cheshire's. Custom encoders (`cheshire.generate`), factory options, Smile/CBOR
  and the Jackson generator API (`with-writer`, `write`, `create-generator`) are left out.
- **[jsonista](https://github.com/metosin/jsonista)**: ships with Jolt as `jsonista.core`, so libraries written against it load; muuntaja's JSON
  format (and with it reitit's default formats) is the main one. Real jsonista wraps Jackson; this one is written over the bundled
  `clojure.data.json`, with jsonista's API: `object-mapper` with its encoding options (`:pretty`, `:escape-non-ascii`, `:strip-nils`,
  `:order-by-keys`, `:date-format`, `:encode-key-fn`) and decoding options (`:decode-key-fn`, `:bigdecimals`), `default-object-mapper`,
  `keyword-keys-object-mapper`, `read-value`, `write-value`, `write-value-as-string`, `write-value-as-bytes`, the `ReadValue` and `WriteValue`
  protocols, and `java-collection-module`. Output matches jsonista 0.3.8's, and a mapper answers `instance?` for
  `com.fasterxml.jackson.databind.ObjectMapper`. Jackson's own options (`:factory`, `:encoders`, other modules and mappers) throw rather
  than being ignored. A jsonista jar a project pulls in does not shadow the bundled namespace.
- **[nrepl/bencode](https://github.com/nrepl/bencode)**: ships with Jolt as `bencode.core`, because babashka bundles it and scripts that speak
  nREPL's wire format (a small client driving a running REPL, say) name it. It is nrepl/bencode 1.2.0's own file, so `read-bencode`,
  `write-bencode`, `read-netstring` and `write-netstring` behave as the library does: strings come back as byte arrays. A project
  that declares `nrepl/bencode` itself still loads its own copy.
- **[clojure.core.reducers](https://clojure.org/reference/reducers)**: ships with Jolt, as with Clojure. `fold` runs its pieces one after another instead of on
  a fork/join pool, but splits a vector into the same pieces the JVM does, so `fold` and `foldcat` give
  the same results.
- **[clojure.spec.alpha](https://github.com/clojure/spec.alpha)**: data specs.
- **[core.match](https://github.com/clojure/core.match)**: pattern matching.
- **[core.cache](https://github.com/clojure/core.cache)**: caching (Basic/FIFO/LRU/LU/TTL/Soft + wrapped), over [data.priority-map](https://github.com/clojure/data.priority-map).
- **[core.memoize](https://github.com/clojure/core.memoize)**: function memoization over [core.cache](https://github.com/clojure/core.cache).
- **[core.async](https://github.com/clojure/core.async)**: CSP channels and `go` blocks (`<!`/`>!`/`alts!`, `pipeline`,
  `mult`/`mix`/`pub`/`sub`), on real OS threads or on [fibers](/docs/fibers.html).
- **[core.logic](https://github.com/clojure/core.logic)**: relational logic programming (unification, `run`/`fresh`/`conde`, finite domains).
- **[math.combinatorics](https://github.com/clojure/math.combinatorics)**: permutations, combinations, subsets, selections, cartesian products, partitions.
- **[core.contracts](https://github.com/clojure/core.contracts)**: programming by contract (`contract`/`with-constraints`/`provide`), over [core.unify](https://github.com/clojure/core.unify).
- **[data.zip](https://github.com/clojure/data.zip)**: zipper navigation, including `clojure.data.zip.xml`; XML via [xml](https://github.com/jolt-lang/xml).
- **[data.csv](https://github.com/clojure/data.csv)**: reading and writing CSV.
- **[data.codec](https://github.com/clojure/data.codec)**: base64 encode/decode over byte arrays.
- **[data.priority-map](https://github.com/clojure/data.priority-map)**: priority maps (keyfn / custom comparator), with `subseq`/`rsubseq`.
- - **[editscript](https://github.com/juji-io/editscript)**: diff and patch Clojure/ClojureScript data structures.
- **[tools.macro](https://github.com/clojure/tools.macro)**: local macros (`macrolet`/`symbol-macrolet`), `mexpand`/`mexpand-all`.
- **[algo.monads](https://github.com/clojure/algo.monads)**: monad macros and monads (maybe/seq/state/writer/reader/...), over [tools.macro](https://github.com/clojure/tools.macro).
- **[test.check](https://github.com/clojure/test.check)**: property-based testing (generators, `quick-check`, shrinking).
- **[tools.cli](https://github.com/clojure/tools.cli)**: command-line argument parsing.
- **[tools.reader](https://github.com/clojure/tools.reader)**: a Clojure reader in Clojure (edn + full reader, indexing/pushback reader types).
- **[rewrite-clj](https://github.com/clj-commons/rewrite-clj)**: parse/rewrite Clojure source while preserving whitespace and comments (nodes + zipper),
  over [tools.reader](https://github.com/clojure/tools.reader).
- **[edamame](https://github.com/borkdude/edamame)**: configurable EDN/Clojure parser with source locations (`parse-string`, `parse-next`, syntax quote,
  reader conditionals, auto-resolve).
- **[yamlstar](https://github.com/yaml/yamlstar)**: YAML load/dump (pure-Clojure parser, JSON-safe integer policy).
- **[medley](https://github.com/weavejester/medley)**: collection utilities.
- **[editscript](https://github.com/juji-io/editscript)**: diffing and patching Clojure data, through its `:clj` branches; its
  suite runs 63 tests with 291 assertions passing.
- **[ordered](https://github.com/clj-commons/ordered)**: insertion-ordered map and set (`ordered-map`/`ordered-set`), with transients and `#ordered/map` / `#ordered/set`
  reader tags.
- **[config](https://github.com/yogthos/config)**: environment configuration.
- **[aero](https://github.com/juxt/aero)**: EDN configuration with tag literals (`#ref`/`#env`/`#or`/`#profile`/`#long`/...).
- **[mount](https://github.com/tolitius/mount)**: application state lifecycle (`defstate`, start/stop/swap, restart-on-recompile).

### Databases

- **[clojure.jdbc](https://github.com/yogthos/clojure.jdbc)**: via [db](https://github.com/jolt-lang/db)'s `jdbc.core`, over built-in SQLite access (libsqlite3 through Chez's FFI).
- **[migratus](https://github.com/yogthos/migratus)**: database migrations over [db](https://github.com/jolt-lang/db).

### Templating, markup, text

- **[Selmer](https://github.com/yogthos/Selmer)**: Django-style templates.
- **[hiccup](https://github.com/weavejester/hiccup)**: HTML from Clojure data, on the [hiccup-app example](https://github.com/jolt-lang/examples/tree/main/hiccup-app).
- **[markdown-clj](https://github.com/yogthos/markdown-clj)**: Markdown to HTML, on the [markdown-app example](https://github.com/jolt-lang/examples/tree/main/markdown-app).
- **[cuerdas](https://github.com/funcool/cuerdas)**: string manipulation.
- **[camel-snake-kebab](https://github.com/clj-commons/camel-snake-kebab)**: word-case conversions.
- **[clj-rss](https://github.com/yogthos/clj-rss)**: RSS feed generation, over [xml](https://github.com/jolt-lang/xml)'s `clojure.data.xml` emit.
- **[text-diff](https://github.com/borkdude/text-diff)**: line-level diffing in `diff -u` unified format, with ANSI colorization.

### Date and time

- **[tick](https://github.com/juxt/tick)**: runs on Jolt through [time](https://github.com/jolt-lang/time), which adds the formatting/zone layer over core's base
  `java.time` and bundles tick and its `#time/...` literals.

### Logging

- **[tools.logging](https://github.com/clojure/tools.logging)**: runs verbatim over a native `clojure.tools.logging.impl` stderr backend.

---

Loading a JVM library is per-function: a namespace can load with most functions working and a few
not. If something is missing, it's usually a `clojure.core` function Jolt doesn't implement yet, a Java
class to shim, or a method missing from a class Jolt part-shims; the last two you can supply from
your own project without waiting for a release. See [Host Interop](/docs/host-interop.html).
