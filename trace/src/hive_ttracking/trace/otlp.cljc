(ns hive-ttracking.trace.otlp
  "Spans as an OTLP/JSON ExportTraceServiceRequest: the body an OpenTelemetry
   collector, Tempo and Jaeger accept at /v1/traces. Pure; answers data that
   hive-ttracking.trace.json writes."
  (:require [hive-ttracking.trace.span :as span]
            [malli.core :as m]))

(def ^:private kind-number
  "SpanKind as OTLP numbers it."
  {:internal 1 :server 2 :client 3 :producer 4 :consumer 5})

(defn attr-name
  "The OpenTelemetry attribute name of key `k`: :http.request.method is
   \"http.request.method\", :app/type is \"app.type\"."
  [k]
  (if (keyword? k)
    (str (when (namespace k) (str (namespace k) ".")) (name k))
    (str k)))

(defn- value [v]
  (cond
    (string? v)  {:stringValue v}
    (boolean? v) {:boolValue v}
    (integer? v) {:intValue (str v)}
    (number? v)  {:doubleValue v}
    (keyword? v) {:stringValue (if (namespace v) (str (namespace v) "/" (name v)) (name v))}
    :else        {:stringValue (pr-str v)}))

(defn- attributes [m]
  (mapv (fn [[k v]] {:key (attr-name k) :value (value v)}) (sort-by (comp str key) m)))

(defn- double-nanos
  "Built from the whole and fractional milliseconds separately, so the whole
   part never passes through a double of nanoseconds."
  [ms]
  (let [whole (long (Math/floor ms))
        frac  (long (Math/round (* 1000.0 (- ms whole))))
        [whole frac] (if (>= frac 1000) [(inc whole) 0] [whole frac])
        f     (str frac)]
    (str whole (subs "000" (count f)) f "000")))

(defn- exact? [n]
  #?(:clj  (or (integer? n) (ratio? n))
     :cljs false))

(defn nanos
  "Unix nanoseconds of epoch milliseconds `ms` (fractional allowed), as the
   decimal string OTLP JSON carries, to the microsecond (a double of epoch
   milliseconds holds no finer digit). A ratio keeps every nanosecond."
  [ms]
  (if (exact? ms)
    (str (long (* 1000000 ms)))
    (double-nanos (double ms))))

(defn- span-attrs
  "The attributes of span `s`: its own, its type and actor under the name of
   instrumentation scope `scope`, and its error as exception.*."
  [s scope]
  (let [{:keys [message class stack]} (:error s)]
    (cond-> (:attrs s)
      (:type s)  (assoc (keyword (str scope ".type")) (:type s))
      (:actor s) (assoc (keyword (str scope ".actor")) (:actor s))
      message    (assoc :exception.message message)
      class      (assoc :exception.type class)
      stack      (assoc :exception.stacktrace stack))))

(defn- wire-status [{:keys [status error]}]
  (case status
    :error (cond-> {:code 2} (:message error) (assoc :message (:message error)))
    :unset {}
    {:code 1}))

(defn- wire-span [scope s]
  (cond-> {:traceId           (:trace-id s)
           :spanId            (:span-id s)
           :name              (:name s)
           :kind              (kind-number (span/kind-of s) 1)
           :startTimeUnixNano (nanos (:start s))
           :endTimeUnixNano   (nanos (or (:end s) (:start s)))
           :attributes        (attributes (span-attrs s scope))
           :status            (wire-status s)}
    (:parent-id s)   (assoc :parentSpanId (:parent-id s))
    (:trace-state s) (assoc :traceState (:trace-state s))))

(defn request
  "The ExportTraceServiceRequest of `spans`, one resource per source app.
   opts: :service names the app of a span whose source has none; :scope names
   the library that recorded the spans, and prefixes the attributes that
   carry a span's type and actor; :as-given? keeps the spans of an app in the
   order given, where the default is oldest first."
  [spans {:keys [service scope as-given?]}]
  {:resourceSpans
   (->> (group-by #(str (or (get-in % [:source :target]) service)) spans)
        (sort-by key)
        (mapv (fn [[app ss]]
                {:resource   {:attributes (attributes {:service.name app})}
                 :scopeSpans [{:scope {:name scope}
                               :spans (mapv #(wire-span scope %) (if as-given? ss (span/chronological ss)))}]})))})

(m/=> attr-name [:=> [:cat :any] :string])
(m/=> nanos [:=> [:cat number?] :string])
(m/=> request [:=> [:cat [:sequential :map] [:map [:service :string] [:scope :string]
                                               [:as-given? {:optional true} [:maybe :boolean]]]]
               [:map [:resourceSpans [:vector :map]]]])
