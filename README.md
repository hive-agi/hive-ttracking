# hive-ttracking

<!-- hive-badges -->

[![Clojars Project](https://img.shields.io/clojars/v/io.github.hive-agi/hive-ttracking.svg)](https://clojars.org/io.github.hive-agi/hive-ttracking)
[![cljdoc](https://cljdoc.org/badge/io.github.hive-agi/hive-ttracking)](https://cljdoc.org/d/io.github.hive-agi/hive-ttracking/CURRENT)
[![release](https://github.com/hive-agi/hive-ttracking/actions/workflows/release.yml/badge.svg)](https://github.com/hive-agi/hive-ttracking/actions/workflows/release.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](https://opensource.org/licenses/MIT)

<!-- /hive-badges -->

**Time tracking, budgets and benchmarking for Clojure, as values.** Spans,
declarative budgets, statistical benchmarks and `:tt/*` events — every public
call returns a `Result`, and nothing in the domain layer reads the system clock
directly.

## Coordinates

```clojure
;; deps.edn
io.github.hive-agi/hive-ttracking {:mvn/version "0.1.10"}
```

Two modules are coordinates of their own, on Clojure and malli alone, for the
JVM, babashka and ClojureScript:

```clojure
io.github.hive-agi/hive-ttracking-time  {:mvn/version "0.1.2"}   ; time/:  days, months, periods, zones, a clock
io.github.hive-agi/hive-ttracking-trace {:mvn/version "0.1.1"}   ; trace/: spans, traceparent, OTLP, exporters
```

## Usage

```clojure
(require '[hive-ttracking.core :as tt]
         '[hive-ttracking.track :as track])

(tt/with-tracker (track/make-atom-tracker)
  (tt/track {:name :fetch} (fetch! url))
  (tt/track {:name :parse} (parse body)))   ;; both land in that tracker

(tt/track-race {:name :either} {:a a! :b b!})
```

## Bounded contexts

| Namespace | Provides |
|---|---|
| `hive-ttracking.core` | Thin facade — `with-tracker`, `track`, `track-race`. All fns return `Result` |
| `hive-ttracking.clock` | The clock facade domain code must route through |
| `hive-ttracking.budget` | Declarative budgets, policy and assertion. Pure — no I/O, no deps on hive-weave or hive-events |
| `hive-ttracking.span` | Span sink abstraction plus pure helpers over span values |
| `hive-ttracking.bench` | Warmup + N timed iterations, p50/p95/p99/min/max/mean/stddev, and a `defbench` macro wrapping `deftest` with a p95 threshold assertion |
| `hive-ttracking.events` | Pure builders for the `:tt/*` event namespace, with a defensive publish wrapper over `hive.events/dispatch` |
| `hive-ttracking.instrument` | Pass-through `defrecord`/`reify` wrappers for protocols — wrapped code is untouched, no call sites rewritten |
| `hive-ttracking.export` | Tracked spans to a telemetry backend, through any exporter of the trace module |
| `hive-ttracking.init` | `IAddon` init hook, invoked when the library is on the classpath and enabled by config |

## Traces: `hive-ttracking-trace`

The OpenTelemetry data model as plain maps. A library that wants to be traced
builds spans and hands them to an exporter that configuration chose; it needs
nothing else from here.

```clojure
(require '[hive-ttracking.trace.context :as ctx]
         '[hive-ttracking.trace.export :as export]
         '[hive-ttracking.trace.export.queued :as queued]
         '[hive-ttracking.trace.port :as port])

(def exporter
  (queued/queued (:ok (export/open {:exporter/kind :otlp-http      ; or :file, :memory
                                    :otlp/endpoint "http://localhost:4318/v1/traces"
                                    :otlp/service  "my-app"}))))

(port/-export! exporter
               [{:trace-id (ctx/new-trace-id) :span-id (ctx/new-span-id)
                 :name "GET /x" :type :http/server :start 1700000000000 :end 1700000000012
                 :status :ok :attrs {:http.request.method "GET"}}])

(port/-close! exporter 5000)   ; deliver what is held
```

| Namespace | Provides |
|---|---|
| `hive-ttracking.trace.context` | Trace and span ids, `traceparent` written and parsed |
| `hive-ttracking.trace.span` | The span and its attribute names (`semconv`) |
| `hive-ttracking.trace.read` | A trace as a tree, a summary, a timeline, findings, RED metrics, an outline |
| `hive-ttracking.trace.otlp`, `.json` | Spans as an OTLP/JSON request |
| `hive-ttracking.trace.port` | `ISpanExporter`, `IBuffered`, and the answer they give |
| `hive-ttracking.trace.export` | `make`, the open multimethod on `:exporter/kind` (JVM, babashka) |
| `hive-ttracking.trace.export.queued` | A bounded queue: the caller never waits, a full queue drops and counts |

An exporter answers `{:ok n}` or `{:error ...}` and never throws. A new backend
is a new method of `make`. The read side, querying Tempo, is `hive-observability`.

### Tracked work as spans

`hive-ttracking.export` sends every span a tracker closes to any exporter of the
trace module. Tracking code does not change.

```clojure
(require '[hive-ttracking.export :as export]
         '[hive-ttracking.track :as track])

(tt/with-tracker (export/tracker (track/make-atom-tracker) exporter
                                 {:trace-context current-trace})   ; optional
  (tt/track {:name :fetch :tags {:rows 3}} (fetch! url)))
```

Tags become attributes. The result of the work is never sent, and the message of
a failure only with `:error-text? true`. `:trace-context` is a fn that answers a
`hive-ttracking.tracecontext` context or nil: under one, the spans join the
caller's trace. An exporter that fails does not reach the tracked work.

## Two design constraints worth knowing

**Domain code must not call `java.time.*` or `System/currentTimeMillis`.** It
routes through `hive-ttracking.clock`, so a test can pin time without
`with-redefs` on a JVM static.

**Instrumentation is open-closed.** Wrapping a protocol implementation adds a
pass-through record around it; the wrapped code is not edited and no call site
changes.

## License

MIT.
