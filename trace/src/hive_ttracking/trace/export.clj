(ns hive-ttracking.trace.export
  "Span exporters, made from configuration by the open multimethod `make`: a
   new backend is a new method, and nothing here changes.

   Shipped providers, each {:exporter/kind ... :exporter/name ...}:

     :memory     keeps every batch in an atom (tests, a REPL)
     :file       hive-ttracking.trace.export.file: OTLP JSON, JSON Lines or
                 EDN under a directory
     :otlp-http  hive-ttracking.trace.export.otlp-http: OTLP/HTTP JSON to an
                 OpenTelemetry collector (/v1/traces), so Tempo, Jaeger,
                 Grafana and the rest read it

   Every one delivers on the caller's thread;
   hive-ttracking.trace.export.queued moves that to a thread of its own."
  (:require [hive-ttracking.trace.port :as port]
            [malli.core :as m]))

(defmulti make
  "An ISpanExporter for config {:exporter/kind ...}. Providers add a method."
  :exporter/kind)

(def ^:private provider-ns
  {:file      'hive-ttracking.trace.export.file
   :otlp-http 'hive-ttracking.trace.export.otlp-http})

(defn open
  "Load the namespace of the provider this module ships for `cfg`'s kind (a
   third party loads its own), then `make` it. Answers Ok of the exporter, or
   a refusal :export/unavailable."
  [cfg]
  (try
    (when-let [ns-sym (provider-ns (:exporter/kind cfg))] (require ns-sym))
    (port/ok (make cfg))
    (catch Exception e
      (port/refusal :export/unavailable
                    (str "span exporter " (pr-str (:exporter/kind cfg)) " cannot start: " (ex-message e))
                    {:exporter/kind (:exporter/kind cfg)}))))

(defn exporter-name
  "The name an exporter config is addressed by: :exporter/name, else its
   kind."
  [cfg]
  (or (:exporter/name cfg) (some-> (:exporter/kind cfg) name) "unnamed"))

(defrecord MemoryExporter [batches]
  port/ISpanExporter
  (-export! [_ spans]
    (swap! batches conj (vec spans))
    (port/ok (count spans))))

(defmethod make :memory [cfg]
  (->MemoryExporter (or (:memory/atom cfg) (atom []))))

(defmethod make :default [cfg]
  (throw (ex-info (str "no span exporter of kind " (pr-str (:exporter/kind cfg))
                       "; known: " (pr-str (sort (keys (dissoc (methods make) :default)))))
                  {:exporter/kind (:exporter/kind cfg)})))

(defn export-all
  "Hand `spans` to every exporter in `named` ([[name exporter] ...]).
   Answers {name answer}. An exporter that breaks its word and throws does
   not stop the others. Nothing is called for an empty batch."
  [named spans]
  (if (empty? spans)
    {}
    (into {}
          (map (fn [[nm e]]
                 [nm (try (port/-export! e spans)
                          (catch Exception ex
                            (port/refusal :export/threw (or (ex-message ex) (str ex)))))]))
          named)))

(def Config [:map [:exporter/kind {:optional true} [:maybe :keyword]]])

(m/=> open [:=> [:cat Config] port/Answer])
(m/=> exporter-name [:=> [:cat Config] :string])
(m/=> export-all [:=> [:cat [:sequential [:tuple :any :any]] [:sequential :map]] [:map-of :any port/Answer]])
