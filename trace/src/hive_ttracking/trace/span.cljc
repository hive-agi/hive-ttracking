(ns hive-ttracking.trace.span
  "The span: one thing that happened, with a start and (usually) an end. The
   OpenTelemetry data model as a plain map, so any library can build one
   without this one. Pure.

   Language:
   Span      a request, a tool call, an eval, a click. An instant span starts
             and ends at once.
   Trace     every span that shares one :trace-id: one root cause and all it
             led to.
   Parent    the span that caused this one (:parent-id).
   Source    where a span was collected: {:target ...} names the app.
   Attrs     facts about the span. A key with an OpenTelemetry name is that
             name as a keyword (`semconv`)."
  (:require [hive-ttracking.trace.context :as ctx]
            [malli.core :as m]))

(def Status
  "How it ended. :unset claims nothing, as OpenTelemetry asks of a library that
   only knows it saw no error; an absent status is read as :ok."
  [:enum :unset :ok :error])

(def Kind
  "OpenTelemetry SpanKind: who is on which side of the work."
  [:enum :internal :server :client :producer :consumer])

(def semconv
  "Attribute names of the OpenTelemetry semantic conventions
   (https://opentelemetry.io/docs/specs/semconv/). Writers use these keys;
   readers (findings, outline, OTLP) look for them."
  {:http-method :http.request.method
   :http-status :http.response.status_code
   :url         :url.full
   :route       :http.route
   :error-type  :error.type
   :exc-message :exception.message
   :exc-type    :exception.type
   :exc-stack   :exception.stacktrace
   :service     :service.name})

(def Span
  "One span. :start and :end are epoch milliseconds, fractional allowed; a
   ratio keeps every nanosecond. :type says what happened to this library's
   readers; a span whose attributes already do needs none. :trace-state is the
   caller's `tracestate` header."
  [:map
   [:trace-id ctx/TraceId]
   [:span-id ctx/SpanId]
   [:parent-id {:optional true} [:maybe ctx/SpanId]]
   [:name :string]
   [:type {:optional true} :keyword]
   [:trace-state {:optional true} [:maybe :string]]
   [:kind {:optional true} Kind]
   [:start number?]
   [:end {:optional true} [:maybe number?]]
   [:status {:optional true} Status]
   [:actor {:optional true} [:maybe :string]]
   [:attrs {:optional true} [:map-of :keyword :any]]
   [:error {:optional true} [:maybe [:map [:message {:optional true} [:maybe :string]]]]]
   [:source {:optional true} [:map-of :keyword :any]]])

(defn kind-of
  "The SpanKind of span `s`: its own :kind, else the one its type implies
   (an HTTP client call is :client, a request served is :server)."
  [s]
  (or (:kind s)
      ({:http/client :client :http/server :server} (:type s))
      :internal))

(defn duration
  "Milliseconds span `s` took; 0 for an instant or unfinished span."
  [s]
  (if (:end s) (max 0 (- (:end s) (:start s))) 0))

(defn failed?
  "True when span `s` ended as an error."
  [s]
  (= :error (:status s)))

(defn chronological
  "`spans` oldest first (start, then the order they were recorded)."
  [spans]
  (sort-by (juxt :start #(:seq % 0)) spans))

(defn span-key
  "Identity of span `s` across collections: its trace and span ids."
  [s]
  [(:trace-id s) (:span-id s)])

(defn dedupe-spans
  "`spans` without repeats of the same span (first kept)."
  [spans]
  (first (reduce (fn [[out seen] s]
                   (let [k (span-key s)]
                     (if (seen k) [out seen] [(conj out s) (conj seen k)])))
                 [[] #{}] spans)))

(m/=> kind-of [:=> [:cat :map] Kind])
(m/=> duration [:=> [:cat [:map [:start number?]]] number?])
(m/=> failed? [:=> [:cat :map] :boolean])
(m/=> chronological [:=> [:cat [:sequential :map]] [:sequential :map]])
(m/=> span-key [:=> [:cat :map] [:tuple :any :any]])
(m/=> dedupe-spans [:=> [:cat [:sequential :map]] [:vector :map]])
