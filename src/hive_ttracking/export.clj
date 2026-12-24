(ns hive-ttracking.export
  "Tracked spans, sent to a telemetry backend through the trace module: any
   hive-ttracking.trace.port/ISpanExporter as a span sink, and a tracker that
   records every span it closes in one.

     (tt/with-tracker (export/tracker (track/make-atom-tracker) exporter)
       (tt/track {:name :fetch} (fetch! url)))

   Options of `sink` and `tracker`:
     :error-text?    send the message of a failure too (default false: it may
                     quote what the work was given)
     :flush-ms       how long `flush!` waits (default 5000)
     :trace-context  (fn [] ctx or nil), `tracker` only: the
                     hive-ttracking.tracecontext context work starts under, so
                     its spans join the caller's trace

   The result of the work is never sent. A slow exporter holds the work it
   measures: give one from hive-ttracking.trace.export.queued."
  (:require [clojure.string :as str]
            [hive-ttracking.clock :as clock]
            [hive-ttracking.span :as span]
            [hive-ttracking.trace.export :as export]
            [hive-ttracking.trace.port :as port]
            [hive-ttracking.tracecontext :as tc]
            [hive-ttracking.track :as track]))

;; ---------------------------------------------------------------------------
;; Pure: a closed Span as a hive-ttracking.trace.span/Span
;; ---------------------------------------------------------------------------

(defn- text [v]
  (if (keyword? v) (subs (str v) 1) (str v)))

(defn- ids
  "Where `span` stands in a trace: the one its tags name, with its parent;
   else a trace of its own, named by its uuid. nil when it has no usable id."
  [{:keys [id parent-id tags] :as span}]
  (let [span-id (span/w3c-span-id span)
        joined  (:w3c/trace-id tags)
        parent  (if (tc/span-id? parent-id) parent-id (span/w3c-span-id {:id parent-id}))]
    (cond
      (nil? span-id)        nil
      (tc/trace-id? joined) (cond-> {:trace-id joined :span-id span-id}
                              parent (assoc :parent-id parent))
      (uuid? id)            {:trace-id (str/replace (str id) "-" "") :span-id span-id})))

(defn- attrs [tags]
  (into {}
        (filter (fn [[k _]] (and (keyword? k) (not= "w3c" (namespace k)))))
        tags))

(defn- epoch-ms
  "Epoch milliseconds of nanoTime `t`, by an `anchor` that read both clocks."
  [{:keys [nano epoch-ms]} t]
  (- epoch-ms (/ (- nano t) 1e6)))

(defn ->span
  "Closed `span` of a tracker as a hive-ttracking.trace.span/Span, or nil when
   it is open or has no usable id. `anchor` is one reading of both clocks:
   {:nano nanoTime :epoch-ms epoch milliseconds}."
  [{:keys [name t0 t1 tags result] :as span} anchor {:keys [error-text?]}]
  (when-let [placed (and t0 t1 (ids span))]
    (let [failed? (false? (:ok result))]
      (cond-> (assoc placed
                     :name   (text name)
                     :type   :tt/track
                     :kind   :internal
                     :start  (epoch-ms anchor t0)
                     :end    (epoch-ms anchor t1)
                     :status (if failed? :error :ok)
                     :attrs  (attrs tags))
        (and failed? error-text? (:error result))
        (assoc :error {:message (str (:error result))})))))

(defn sampled?
  "False only when the caller `span` works for asked for no recording."
  [{:keys [tags]}]
  (let [flags (:w3c/flags tags)]
    (or (not (tc/flags? flags)) (tc/sampled? {:flags flags}))))

;; ---------------------------------------------------------------------------
;; Boundary
;; ---------------------------------------------------------------------------

(defn- anchor-now []
  {:nano (System/nanoTime) :epoch-ms (clock/now-epoch-ms)})

(defn- deliver! [exporter s]
  (get (export/export-all [[:sink exporter]] [s]) :sink))

(defrecord ExporterSink [exporter opts]
  span/ISpanSink
  (record! [_ s]
    (if (sampled? s)
      (if-let [out (->span s (anchor-now) opts)]
        (deliver! exporter out)
        (port/refusal :export/not-exportable "the span is open or has no uuid or :w3c/span-id"))
      (port/ok 0)))
  (flush! [_]
    (if (satisfies? port/IBuffered exporter)
      (port/-flush! exporter (:flush-ms opts 5000))
      (port/ok 0)))
  (query [_ _]
    (port/refusal :export/write-only "an exporter keeps no spans: query the backend it sends to")))

(defn sink
  "`exporter` as an ISpanSink. See the namespace for `opts`."
  ([exporter] (sink exporter {}))
  ([exporter opts] (->ExporterSink exporter opts)))

(defrecord ExportingTracker [inner sink trace-context]
  track/ITracker
  (start-span [_ span-name tags]
    (span/with-trace-parent (track/start-span inner span-name tags) (trace-context)))
  (end-span [_ s result]
    (let [closed (track/end-span inner s result)]
      (span/record! sink closed)
      closed))
  (record-sample [_ span-id k v]
    (track/record-sample inner span-id k v)))

(defn tracker
  "ITracker `inner`, with every span it closes sent to `exporter` too. See the
   namespace for `opts`."
  ([inner exporter] (tracker inner exporter {}))
  ([inner exporter opts]
   (->ExportingTracker inner (sink exporter opts) (:trace-context opts (constantly nil)))))
